package com.miauto.app

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class P2pChannelPolicyTest {
    @Test fun compatibleStationChannelIsAdvertisedFirstWithoutRemovingAlternatives() {
        assertArrayEquals(intArrayOf(157, 149, 153, 161, 165), P2pChannelPolicy.preferredChannels(0, 5785))
    }

    @Test fun unsupportedStationChannelsKeepTheDefaultOrder() {
        for (frequency in listOf(0, 2412, 5180)) {
            assertArrayEquals(intArrayOf(149, 153, 157, 161, 165), P2pChannelPolicy.preferredChannels(0, frequency))
        }
    }

    @Test fun explicitChannelWins() {
        assertArrayEquals(intArrayOf(161), P2pChannelPolicy.preferredChannels(161, 5785))
    }
}
