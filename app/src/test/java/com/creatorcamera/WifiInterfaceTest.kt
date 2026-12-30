package com.creatorcamera

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiInterfaceTest {
    @Test fun wifiAndHotspotOnly() {
        for (name in listOf("wlan0", "wlan1", "ap0", "swlan0", "softap0", "ap_br_wlan2"))
            assertTrue(name, isWifiInterface(name))
        for (name in listOf("rmnet_data0", "lo", "tun0", "eth0", "p2p0", "wlan0-vpn"))
            assertFalse(name, isWifiInterface(name))
    }
}
