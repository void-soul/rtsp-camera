package com.gld.rtsp_camera

import android.content.Context
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

object Utils {
    /** IPv4 addresses a player could use, as interface name to address; Wi-Fi and cable before mobile data. */
    fun addresses(): List<Pair<String, String>> {
        val result = ArrayList<Pair<String, String>>()
        try {
            for (intf in NetworkInterface.getNetworkInterfaces()) {
                if (!intf.isUp || intf.isLoopback) continue
                for (addr in intf.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) result.add(intf.name to (addr.hostAddress ?: continue))
                }
            }
        } catch (ex: Exception) { }
        val local = listOf("wlan", "ap", "swlan", "eth", "rndis", "usb")
        return result.sortedBy { (name, _) -> if (local.any { name.startsWith(it) }) 0 else 1 }
    }

    /** Address shown in the RTSP URL: the chosen one, otherwise the most likely LAN address. */
    fun getIPAddress(context: Context): String =
        SettingsManager.getInstance(context).bindAddress.ifEmpty { addresses().firstOrNull()?.second ?: "127.0.0.1" }

    /**
     * 根据用户语言设置创建对应的 Context，供 attachBaseContext 使用。
     * 提取自 MainActivity/SettingsActivity 中重复的语言切换逻辑。
     */
    fun applyLanguage(newBase: Context): Context {
        val sm = SettingsManager.getInstance(newBase)
        val lang = sm.language
        return if (lang != "auto") {
            val locale = Locale(lang)
            Locale.setDefault(locale)
            val config = newBase.resources.configuration
            config.setLocale(locale)
            newBase.createConfigurationContext(config)
        } else {
            newBase
        }
    }
}
