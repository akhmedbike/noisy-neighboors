package com.nightwatch.noise.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/** Определение локального IPv4, по которому к веб-архиву можно подключиться из Wi-Fi-сети. */
object NetworkUtils {

    fun serverUrl(context: Context, port: Int): String? =
        localIpv4(context)?.let { "http://$it:$port" }

    fun localIpv4(context: Context): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val networks = cm?.allNetworks.orEmpty()
        val ordered = networks.sortedBy { priority(cm, it) }
        for (network in ordered) {
            if (priority(cm, network) == PRIORITY_SKIP) continue
            val ip = ipv4Of(cm.getLinkProperties(network)) ?: continue
            return ip
        }
        // Запасной путь: перебираем интерфейсы напрямую (бывает, что LinkProperties ещё не обновился)
        return interfaceIpv4()
    }

    private fun priority(cm: ConnectivityManager, network: Network): Int {
        val caps = cm.getNetworkCapabilities(network) ?: return 2
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> PRIORITY_SKIP
            else -> 2
        }
    }

    private fun ipv4Of(lp: LinkProperties?): String? {
        if (lp == null) return null
        return lp.linkAddresses
            .asSequence()
            .mapNotNull { it.address as? Inet4Address }
            .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?.hostAddress
    }

    private fun interfaceIpv4(): String? {
        return try {
            Collections.list(NetworkInterface.getNetworkInterfaces())
                .asSequence()
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
                .flatMap { Collections.list(it.inetAddresses).asSequence() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                ?.hostAddress
        } catch (_: Exception) {
            null
        }
    }

    /** Следит за изменениями сети и возвращает URL веб-архива при каждом изменении. */
    fun watch(context: Context, port: () -> Int, onChange: (String?) -> Unit): ConnectivityManager.NetworkCallback {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onChange(NetworkUtils.serverUrl(context, port()))
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                onChange(NetworkUtils.serverUrl(context, port()))
            override fun onLost(network: Network) = onChange(NetworkUtils.serverUrl(context, port()))
        }
        cm.registerNetworkCallback(android.net.NetworkRequest.Builder().clearCapabilities().build(), callback)
        return callback
    }

    private const val PRIORITY_SKIP = 9
}
