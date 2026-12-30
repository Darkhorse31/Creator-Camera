package com.creatorcamera

// Only consider Wi-Fi and soft AP devices, never cellular or VPN adapters.
internal fun isWifiInterface(name: String): Boolean =
    Regex("""(?:wlan|swlan|softap|ap|wifi|sap|bridge_softap|br_softap|ap_br_wlan)[0-9_]*""").matches(name)
