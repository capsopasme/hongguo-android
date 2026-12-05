package com.hongguo.android

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Network
import android.os.Build
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import com.hongguo.account.AccountRepository
import com.hongguo.api.service.AppSource
import com.hongguo.api.util.Config
import java.security.SecureRandom

class HongguoApplication : Application() {
    /** The media and account requesters share lifecycle, never credentials or device identity. */
    val accountRepository: AccountRepository by lazy { AccountRepository(this) }

    override fun onCreate() {
        super.onCreate()
        val preferences = getSharedPreferences("installation", MODE_PRIVATE)
        val deviceId = preferences.getString("device_id", null) ?: run {
            val random = SecureRandom()
            val number = (random.nextLong().ushr(1) % 9_000_000_000_000_000L) + 1_000_000_000_000_000L
            number.toString().also { preferences.edit().putString("device_id", it).apply() }
        }
        val config = assets.open("upstream.json").bufferedReader().use { it.readText() }
        Config.initialize(config, cacheDir.resolve("media").absolutePath, deviceId)
        // Offline copies live under files/, not cache/, so neither the system nor 清理缓存 evicts them.
        OfflineDownloads.install(OfflineDownloads(
            dir = filesDir.resolve("offline"),
            conditions = ::offlineWaitReason,
            fetch = { id, quality, seriesId -> AppSource.fetch(id, quality, seriesId) },
            describe = { readableFailure(it, "下载") },
        ))
        watchOfflineConditions()
    }

    /**
     * Waiting downloads resume by themselves when a network arrives, Wi-Fi replaces mobile data or battery saver ends.
     * Both are system pushes, not polling; kick() returns at once when nothing waits.
     */
    private fun watchOfflineConditions() {
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        runCatching {
            connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                private var unmetered: Boolean? = null
                override fun onAvailable(network: Network) { OfflineDownloads.sharedOrNull()?.kick() }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    // Signal-strength updates arrive often; only a change between metered and unmetered matters.
                    val now = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    if (now != unmetered) { unmetered = now; OfflineDownloads.sharedOrNull()?.kick() }
                }
            })
        }
        val saver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { OfflineDownloads.sharedOrNull()?.kick() }
        }
        val filter = IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(saver, filter, Context.RECEIVER_NOT_EXPORTED)
            else registerReceiver(saver, filter)
        }
    }

    /** Downloads run only on an unmetered network (unless allowed) and never in battery saver. */
    private fun offlineWaitReason(allowMetered: Boolean): String? {
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivity.activeNetwork ?: return "等待网络"
        val caps = connectivity.getNetworkCapabilities(network) ?: return "等待网络"
        // INTERNET, not VALIDATED: on mainland networks the stock connectivity probe often fails although the network works.
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return "等待网络"
        if (!allowMetered && connectivity.isActiveNetworkMetered) return "等待 Wi-Fi"
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (power.isPowerSaveMode) return "省电模式下暂停"
        return null
    }
}
