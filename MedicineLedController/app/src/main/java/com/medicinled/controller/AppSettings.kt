package com.medicinled.controller

import android.content.Context
import java.util.UUID

object AppSettings {
    private const val PREFS = "settings"
    const val DEFAULT_HOST = "io.adafruit.com"
    const val DEFAULT_PORT = 8883

    data class Connection(val host: String, val port: Int, val username: String, val key: String) {
        val isComplete get() = host.isNotBlank() && port in 1..65535 && username.isNotBlank() && key.isNotBlank()

        /** Adafruit IO uses TLS on 8883 and plain MQTT on 1883. */
        val serverUri get() = "${if (port == 8883 || port == 443) "ssl" else "tcp"}://$host:$port"
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context): Connection {
        val p = prefs(context)
        return Connection(
            p.getString("host", DEFAULT_HOST) ?: DEFAULT_HOST,
            p.getInt("port", DEFAULT_PORT),
            p.getString("username", "") ?: "",
            p.getString("key", "") ?: "",
        )
    }

    fun save(context: Context, c: Connection) {
        prefs(context).edit()
            .putString("host", c.host)
            .putInt("port", c.port)
            .putString("username", c.username)
            .putString("key", c.key)
            .apply()
    }

    /** Adafruit IO drops older sessions with the same client id, so keep one stable id per install. */
    fun clientId(context: Context): String {
        val p = prefs(context)
        p.getString("client_id", null)?.let { return it }
        val id = "medled-android-" + UUID.randomUUID().toString().take(8)
        p.edit().putString("client_id", id).apply()
        return id
    }

    /** LibreLinkUp follower account (not the patient's own LibreView account): its email and password. */
    data class Libre(val email: String, val password: String) {
        val isComplete get() = email.isNotBlank() && password.isNotBlank()
    }

    fun loadLibre(context: Context): Libre {
        val p = prefs(context)
        return Libre(p.getString("libre_email", "") ?: "", p.getString("libre_password", "") ?: "")
    }

    fun saveLibre(context: Context, l: Libre) {
        prefs(context).edit().putString("libre_email", l.email).putString("libre_password", l.password).apply()
    }

    fun glucoseChartExpanded(context: Context) = prefs(context).getBoolean("glucose_chart", true)

    fun setGlucoseChartExpanded(context: Context, expanded: Boolean) {
        prefs(context).edit().putBoolean("glucose_chart", expanded).apply()
    }

    /** How long the patient's sensor lasts: 15 days (FreeStyle Libre 2 Plus, the one in use) or 14 (Libre 2). LibreLinkUp does not say. */
    fun sensorDays(context: Context) = prefs(context).getInt("sensor_days", 15)

    fun setSensorDays(context: Context, days: Int) {
        prefs(context).edit().putInt("sensor_days", days).apply()
    }

    /** Set just before an update replaces the app: tells the new version to bring the floating button back. */
    fun setUpdating(context: Context, overlayWasRunning: Boolean) {
        // commit, not apply: the process is killed as soon as the update is installed.
        prefs(context).edit().putBoolean("updating_overlay", overlayWasRunning).commit()
    }

    /** Clears and returns what [setUpdating] saved, or null when no update was under way. */
    fun takeUpdating(context: Context): Boolean? {
        val p = prefs(context)
        if (!p.contains("updating_overlay")) return null
        val overlayWasRunning = p.getBoolean("updating_overlay", false)
        p.edit().remove("updating_overlay").commit()
        return overlayWasRunning
    }

    fun bubblePosition(context: Context): Pair<Int, Int>? {
        val p = prefs(context)
        if (!p.contains("bubble_x")) return null
        return p.getInt("bubble_x", 0) to p.getInt("bubble_y", 0)
    }

    fun saveBubblePosition(context: Context, x: Int, y: Int) {
        prefs(context).edit().putInt("bubble_x", x).putInt("bubble_y", y).apply()
    }
}
