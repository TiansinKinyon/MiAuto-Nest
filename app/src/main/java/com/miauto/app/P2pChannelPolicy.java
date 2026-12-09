package com.miauto.app;

/** Sends the preferred group-owner channel first in the ICCOA capabilities. */
final class P2pChannelPolicy {
    // Exclude channel 36: some drivers reject a P2P group owner at 5180 MHz with ICCOA error 10003.
    private static final int[] DEFAULT_CHANNELS = {149, 153, 157, 161, 165};

    private P2pChannelPolicy() {}

    static int[] preferredChannels(int configured, int connectedFrequencyMhz) {
        if (configured >= 36 && configured <= 165) return new int[]{configured};
        int[] channels = DEFAULT_CHANNELS.clone();
        for (int index = 1; index < channels.length; index++) {
            if (5000 + 5 * channels[index] == connectedFrequencyMhz) {
                int preferred = channels[index];
                System.arraycopy(channels, 0, channels, 1, index);
                channels[0] = preferred;
                break;
            }
        }
        return channels;
    }
}
