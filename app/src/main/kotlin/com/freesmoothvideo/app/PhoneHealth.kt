package com.freesmoothvideo.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import java.util.Locale

/** Heat and battery readings. The calls can be slow, so keep them off the GL thread. */
class PhoneHealth(private val context: Context) {
    class Reading(val thermalStatus: Int, val thermalHeadroom: Float, val batteryCelsius: Float)

    private val power = context.getSystemService(PowerManager::class.java)

    /** The same in words, for a report. */
    fun heat() = read().run {
        "battery %.1f C, heat level %d".format(Locale.US, batteryCelsius, thermalStatus) +
            if (thermalHeadroom.isNaN()) "" else ", %.2f of the limit".format(Locale.US, thermalHeadroom)
    }

    fun read() = Reading(
        power.currentThermalStatus,
        if (Build.VERSION.SDK_INT >= 30) power.getThermalHeadroom(10) else Float.NaN,
        (battery()?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f,
    )

    fun describe(): String {
        val battery = battery()
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val charging = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        return "Battery $level%, ${if (charging) "CHARGING" else "not charging"}, power saver ${if (power.isPowerSaveMode) "ON" else "off"}"
    }

    private fun battery(): Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

    companion object {
        const val TOO_HOT = PowerManager.THERMAL_STATUS_SEVERE
    }
}
