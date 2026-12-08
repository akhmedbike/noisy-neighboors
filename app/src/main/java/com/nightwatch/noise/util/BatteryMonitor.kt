package com.nightwatch.noise.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import com.nightwatch.noise.core.BatteryState
import com.nightwatch.noise.core.RecorderHub

/** Подписка на ACTION_BATTERY_CHANGED: заряд и факт подключения к сети питания. */
object BatteryMonitor {
    private var receiver: BroadcastReceiver? = null

    @Synchronized
    fun start(context: Context, hub: RecorderHub) {
        if (receiver != null) return
        val appContext = context.applicationContext
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                hub.battery.value = parse(intent)
            }
        }
        receiver = r
        // ACTION_BATTERY_CHANGED — sticky-рассылка: registerReceiver сразу возвращает текущее состояние
        val first = ContextCompat.registerReceiver(
            appContext,
            r,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        if (first != null) hub.battery.value = parse(first)
    }

    @Synchronized
    fun stop(context: Context) {
        val r = receiver ?: return
        receiver = null
        runCatching { context.applicationContext.unregisterReceiver(r) }
    }

    private fun parse(intent: Intent): BatteryState {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val present = intent.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)
        return BatteryState(
            level = if (level >= 0 && scale > 0) level * 100 / scale else -1,
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL,
            acPlugged = plugged and BatteryManager.BATTERY_PLUGGED_AC != 0,
            usbPlugged = plugged and BatteryManager.BATTERY_PLUGGED_USB != 0,
            present = present,
        )
    }
}
