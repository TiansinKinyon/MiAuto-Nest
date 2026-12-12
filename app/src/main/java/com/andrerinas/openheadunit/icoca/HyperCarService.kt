package com.andrerinas.openheadunit.icoca

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.view.PixelCopy
import android.view.SurfaceView
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.connection.IcocaLinkState
import com.andrerinas.openheadunit.connection.NativeStack
import com.ucar.vehiclesdk.UCarCommon.CallState
import com.ucar.vehiclesdk.UCarCommon.KeyCodeType
import io.github.hypercar.bridge.CarLinkBridge as Wire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Bound for one CarPlay source session. Never exposes data to an arbitrary Binder caller. */
class HyperCarService : Service() {
    private val main = Handler(Looper.getMainLooper(), ::receive)
    private val endpoint = Messenger(main)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val bridge by lazy { App.provide(this).icocaBridge }
    private var peer: Messenger? = null
    private var observer: Job? = null
    private var death: IBinder.DeathRecipient? = null
    private var night: Boolean? = null
    private var audioTaken: Boolean? = null
    private var micTimestampUs = 0L
    private var copying = false
    private var linkGeneration = 0L
    private val controllerKeys = Mutex()
    private var controllerSession = Job()

    companion object {
        private var active: HyperCarService? = null
        internal fun captureCluster(view: SurfaceView) { active?.capture(view) }
    }

    private fun capture(view: SurfaceView) {
        val client = peer ?: return
        val generation = linkGeneration
        if (copying || bridge.navigation.value?.isNavigating != true ||
            bridge.state.value.phase != IcocaLinkState.Phase.Connected ||
            !view.holder.surface.isValid || view.width <= 0 || view.height <= 0) return
        val scale = minOf(1f, 640f / view.width, 360f / view.height)
        val bitmap = Bitmap.createBitmap((view.width * scale).toInt().coerceAtLeast(1),
            (view.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        copying = true
        try {
            PixelCopy.request(view, bitmap, { result ->
                if (result != PixelCopy.SUCCESS || peer !== client || generation != linkGeneration) {
                    bitmap.recycle()
                    copying = false
                } else {
                    scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        try {
                            val jpeg = withContext(Dispatchers.Default) {
                                ByteArrayOutputStream().use {
                                    if (bitmap.compress(Bitmap.CompressFormat.JPEG, 75, it) &&
                                        it.size() in 1..Wire.MAX_ARTWORK) it.toByteArray() else null
                                }
                            }
                            if (jpeg != null && peer === client && generation == linkGeneration &&
                                bridge.navigation.value?.isNavigating == true &&
                                bridge.state.value.phase == IcocaLinkState.Phase.Connected) {
                                send(Wire.CLUSTER_FRAME, data = Bundle().apply { putByteArray("jpeg", jpeg) })
                            }
                        } finally {
                            bitmap.recycle()
                            copying = false
                        }
                    }
                }
            }, main)
        } catch (_: IllegalArgumentException) {
            bitmap.recycle()
            copying = false
        }
    }
    private val hyperCarUid by lazy {
        runCatching { packageManager.getApplicationInfo(Wire.HYPERCAR, 0).uid }.getOrDefault(-1)
    }

    override fun onBind(intent: Intent): IBinder? {
        if (NativeStack.missingLibraries(this).isNotEmpty() ||
            runCatching { Class.forName("com.ucar.vehiclesdk.UCarAdapter", false, classLoader) }.isFailure) return null
        return endpoint.binder
    }

    private fun receive(msg: Message): Boolean {
        if (hyperCarUid < 0 || msg.sendingUid != hyperCarUid) return true
        val reply = msg.replyTo ?: return true
        if (msg.what == Wire.ATTACH && msg.arg1 == Wire.VERSION) {
            attach(reply, msg.arg2)
            return true
        }
        if (peer?.binder != reply.binder) return true
        val connected = bridge.state.value.phase == IcocaLinkState.Phase.Connected
        when (msg.what) {
            Wire.DETACH -> detach()
            Wire.KEY -> if (connected) sendKey(msg.arg1)
            Wire.VEHICLE_GPS -> if (connected) sendVehicleGps(msg.data)
            Wire.AUDIO_TAKE -> {
                val taken = msg.arg1 != 0
                audioTaken = taken
                if (connected) bridge.manager.setCarAudioTaken(taken)
            }
            Wire.NIGHT -> {
                night = msg.arg1 != 0
                if (connected) bridge.manager.setCarNightMode(msg.arg1 != 0)
            }
            Wire.MIAUTO_ASSISTANT_ROUTE -> bridge.manager.setSeparateAssistantAudio(msg.arg1 != 0)
            Wire.MICROPHONE -> if (connected) {
                if (msg.arg2 != 0) {
                    micTimestampUs = 0L
                } else if (bridge.recording.value != null && msg.arg1 in 8000..48000) {
                    val data = msg.data.getByteArray("pcm")
                    val sentAt = msg.data.getLong("sentAtMs", Long.MIN_VALUE)
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (data != null && data.size in 2..Wire.MAX_PCM && data.size % 2 == 0 &&
                        sentAt in (now - 500)..now) {
                        val pcm = ShortArray(data.size / 2)
                        ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
                        bridge.manager.sendExternalMic(pcm, msg.arg1, micTimestampUs)
                        micTimestampUs += pcm.size * 1_000_000L / msg.arg1
                    }
                }
            }
        }
        return true
    }

    private fun attach(client: Messenger, capabilities: Int) {
        detach()
        val recipient = IBinder.DeathRecipient { main.post { if (peer?.binder == client.binder) detach() } }
        if (runCatching { client.binder.linkToDeath(recipient, 0) }.isFailure) return
        peer = client
        active = this
        death = recipient
        bridge.useExternalAudio(true)
        send(Wire.READY, Wire.VERSION)
        val linked = MutableStateFlow(false)
        observer = scope.launch {
            if (capabilities and Wire.CAP_RETURN_TO_CAR != 0) launch {
                bridge.returnToCar.collect {
                    if (bridge.state.value.phase == IcocaLinkState.Phase.Connected) send(Wire.RETURN_TO_CAR)
                }
            }
            launch {
                bridge.state.map { it.phase == IcocaLinkState.Phase.Connected }.distinctUntilChanged().collect { connected ->
                    linkGeneration++
                    send(Wire.LINK, if (connected) 1 else 0)
                    linked.value = connected
                    if (connected) {
                        night?.let(bridge.manager::setCarNightMode)
                        audioTaken?.let(bridge.manager::setCarAudioTaken)
                    } else {
                        resetControllerSession()
                        micTimestampUs = 0L
                        send(Wire.NAVIGATION)
                        send(Wire.MUSIC)
                        send(Wire.RECORDING)
                        send(Wire.CALL)
                        if (capabilities and Wire.CAP_MIAUTO_STATE != 0) send(Wire.MIAUTO_PHONE_STATE)
                    }
                }
            }
            launch {
                combine(bridge.navigation, linked) { nav, connected ->
                    nav.takeIf { connected }
                }.collect { nav ->
                    val navigating = nav?.isNavigating == true
                    val data = Bundle()
                    if (navigating && nav != null) {
                        data.putString("instruction", nav.operation.orEmpty().ifBlank { nav.title1.orEmpty() }.take(128))
                        data.putString("detail", nav.title2.orEmpty().take(128))
                        data.putString("road", nav.where.orEmpty().take(128))
                        data.putString("distance", nav.distance.orEmpty().take(32))
                        data.putString("unit", nav.distanceUnit.orEmpty().take(16))
                    }
                    send(Wire.NAVIGATION, if (navigating) 1 else 0, data)
                }
            }
            launch {
                combine(bridge.music, linked) { music, connected ->
                    music.takeIf { connected }
                }.collect { music ->
                    val data = Bundle()
                    val available = music != null
                    if (available && music != null) {
                        data.putString("title", music.title)
                        data.putString("artist", music.artist)
                        data.putString("album", music.album)
                        data.putLong("duration", music.duration)
                        data.putLong("elapsed", music.elapsed)
                        data.putBoolean("playing", music.playing)
                        data.putString("composer", music.composer)
                        data.putBoolean("favorite", music.favorite)
                        data.putByteArray("artwork", music.cover)
                    }
                    send(Wire.MUSIC, if (available) 1 else 0, data)
                }
            }
            launch {
                combine(bridge.call, linked) { call, connected ->
                    call.takeIf { connected }
                }.collect { call ->
                    val state = callStatus(call?.state)
                    val data = Bundle()
                    if (state != 0 && call != null) {
                        data.putString("number", call.number)
                        data.putString("name", call.name)
                    }
                    send(Wire.CALL, state, data)
                }
            }
            launch {
                combine(bridge.recording, linked) { recording, connected ->
                    recording.takeIf { connected }
                }.distinctUntilChanged().collect { recording ->
                    if (recording == null) micTimestampUs = 0L
                    send(Wire.RECORDING, if (recording != null) 1 else 0)
                }
            }
            if (capabilities and Wire.CAP_MIAUTO_STATE != 0) {
                launch {
                    combine(bridge.phoneState, bridge.recording, linked) { phone, mic, connected ->
                        if (!connected) return@combine 0 to 0
                        val flags = (if (phone?.assistant == true) Wire.MIAUTO_ASSISTANT_ACTIVE else 0) or
                            (if (phone?.micInUse == true) Wire.MIAUTO_PHONE_MIC_IN_USE else 0) or
                            (if (phone?.voip == true) Wire.MIAUTO_VOIP_CALL else 0) or
                            when (mic) {
                                true -> Wire.MIAUTO_RECORDING_ASSISTANT
                                false -> Wire.MIAUTO_RECORDING_CALL
                                null -> 0
                            }
                        flags to callStatus(phone?.modemCall)
                    }.distinctUntilChanged().collect { (flags, call) ->
                        send(Wire.MIAUTO_PHONE_STATE, flags, Bundle().apply { putInt("modemCall", call) })
                    }
                }
                launch {
                    combine(bridge.audioFocus, linked) { focus, connected ->
                        if (connected) focus else emptyMap()
                    }.collect { focus ->
                        send(Wire.MIAUTO_AUDIO_FOCUS, data = Bundle().apply {
                            focus.forEach { (lane, change) -> putInt(lane.toString(), change) }
                        })
                    }
                }
            }
        }
    }

    private fun callStatus(state: CallState?) = when (state) {
        CallState.DIALING -> 1
        CallState.INCOMING -> 2
        CallState.ALERTING -> 3
        CallState.ACTIVE -> 4
        CallState.HOLDING -> 5
        else -> 0
    }

    private fun sendVehicleGps(data: Bundle) {
        val age = android.os.SystemClock.elapsedRealtime() - data.getLong("sentAtMs")
        if (age !in 0 until Wire.GPS_MAX_AGE_MS) return
        bridge.manager.sendVehicleGps(
            data.getDouble("latitude", Double.NaN), data.getDouble("longitude", Double.NaN),
            data.getDouble("altitudeMeters", Double.NaN), data.getDouble("speedMetersPerSecond", Double.NaN),
            data.getDouble("headingDegrees", Double.NaN), data.getInt("satellitesUsed"),
            data.getLong("timestampMs"),
        )
    }

    private fun sendKey(usage: Int) {
        val key = when (usage) {
            0xb0020, 0xb0026 -> {
                bridge.manager.sendCarCall(usage == 0xb0020)
                return
            }
            0x31001 -> KeyCodeType.KEY_CODE_NAVI
            0x31002 -> KeyCodeType.KEY_CODE_MEDIA
            0x31003 -> KeyCodeType.KEY_CODE_TEL
            0x30001 -> KeyCodeType.KEY_CODE_BACK
            0x30002 -> KeyCodeType.KEY_CODE_DPAD_CENTER
            0x30003 -> KeyCodeType.KEY_CODE_DPAD_LEFT
            0x30004 -> KeyCodeType.KEY_CODE_DPAD_RIGHT
            0x30005 -> KeyCodeType.KEY_CODE_DPAD_UP
            0x30006 -> KeyCodeType.KEY_CODE_DPAD_DOWN
            0x30007 -> KeyCodeType.KEY_CODE_PRE_FOCUS
            0x30008 -> KeyCodeType.KEY_CODE_NEXT_FOCUS
            0xb0, 0xb9 -> KeyCodeType.KEY_CODE_MEDIA_PLAY
            0xb1, 0xb7 -> KeyCodeType.KEY_CODE_MEDIA_PAUSE
            0xb5 -> KeyCodeType.KEY_CODE_MEDIA_NEXT
            0xb6 -> KeyCodeType.KEY_CODE_MEDIA_PREVIOUS
            0xcd -> if (bridge.music.value?.playing == true) KeyCodeType.KEY_CODE_MEDIA_PAUSE
                else KeyCodeType.KEY_CODE_MEDIA_PLAY
            0xe2 -> KeyCodeType.KEY_CODE_VOLUME_MUTE
            0xcf, 0x100cf -> {
                val start = usage == 0xcf
                if (!bridge.manager.sendCarVoice(start)) {
                    bridge.manager.sendCarKey(if (start) KeyCodeType.KEY_CODE_VR_START else KeyCodeType.KEY_CODE_VR_STOP)
                }
                return
            }
            else -> return
        }
        val needsKeyEdges = usage in 0x30001..0x30008 || when (key) {
            KeyCodeType.KEY_CODE_MEDIA_PLAY, KeyCodeType.KEY_CODE_MEDIA_PAUSE,
            KeyCodeType.KEY_CODE_MEDIA_NEXT, KeyCodeType.KEY_CODE_MEDIA_PREVIOUS -> true
            else -> false
        }
        if (needsKeyEdges) {
            scope.launch(controllerSession) {
                controllerKeys.withLock {
                    if (bridge.state.value.phase == IcocaLinkState.Phase.Connected) {
                        bridge.manager.tapCarKey(key)
                    }
                }
            }
        } else {
            bridge.manager.sendCarKey(key)
        }
    }

    private fun resetControllerSession() {
        controllerSession.cancel()
        controllerSession = Job()
    }

    private fun send(what: Int, arg: Int = 0, data: Bundle = Bundle()) {
        val client = peer ?: return
        val msg = Message.obtain(null, what, arg, 0).apply { this.data = data }
        if (runCatching { client.send(msg) }.isFailure) detach()
    }

    private fun detach() {
        observer?.cancel()
        observer = null
        val client = peer ?: return
        peer = null
        resetControllerSession()
        if (active === this) active = null
        death?.let { runCatching { client.binder.unlinkToDeath(it, 0) } }
        death = null
        night = null
        audioTaken = null
        micTimestampUs = 0L
        bridge.useExternalAudio(false)
        bridge.manager.setSeparateAssistantAudio(false)
    }

    override fun onUnbind(intent: Intent): Boolean {
        detach()
        return false
    }

    override fun onDestroy() {
        detach()
        scope.cancel()
        super.onDestroy()
    }
}

internal suspend fun com.miauto.app.IccoaManager.tapCarKey(key: KeyCodeType) {
    if (!sendCarKey(key, true)) return
    try {
        delay(32)
    } finally {
        sendCarKey(key, false)
    }
}
