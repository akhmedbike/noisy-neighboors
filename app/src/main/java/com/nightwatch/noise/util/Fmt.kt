package com.nightwatch.noise.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Fmt {
    private val timeFormat = ThreadLocal.withInitial { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    private val dateTimeFormat = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }
    private val dateFormat = ThreadLocal.withInitial { SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()) }

    fun time(ms: Long): String = timeFormat.get()!!.format(Date(ms))
    fun dateTime(ms: Long): String = dateTimeFormat.get()!!.format(Date(ms))
    fun date(ms: Long): String = dateFormat.get()!!.format(Date(ms))
    fun minuteOfDay(minute: Int): String = String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60)

    fun duration(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%02d:%02d", m, s)
    }

    fun bytes(v: Long): String {
        if (v < 1024) return "$v ${interfaceText("B", "Б")}"
        val units = interfaceText("KB MB GB TB", "КБ МБ ГБ ТБ").split(' ')
        var value = v.toDouble() / 1024
        var i = 0
        while (value >= 1024 && i < units.lastIndex) {
            value /= 1024
            i++
        }
        return String.format(Locale.US, if (value >= 100) "%.0f %s" else "%.1f %s", value, units[i])
    }

    fun db(v: Float?): String =
        if (v == null || v.isNaN()) "—" else String.format(Locale.US, "%.1f dBFS", v).replace('-', MINUS)

    private const val MINUS = '−'
}
