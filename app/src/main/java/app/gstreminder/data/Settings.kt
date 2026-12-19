package app.gstreminder.data

import android.content.Context
import android.content.SharedPreferences
import app.gstreminder.BuildConfig
import app.gstreminder.core.MessageBuilder
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

class Settings(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Stored choice; see [sendMode] for what actually applies. */
    var sendModeChoice: SendMode
        get() = runCatching { SendMode.valueOf(prefs.getString("sendMode", null) ?: "") }.getOrDefault(SendMode.AUTO)
        set(v) = prefs.edit().putString("sendMode", v.name).apply()

    /** The Play edition has no SMS permission, so it is always one-tap. */
    val sendMode: SendMode get() = if (BuildConfig.AUTO_SMS) sendModeChoice else SendMode.ONE_TAP

    var dailyLimit: Int
        get() = prefs.getInt("dailyLimit", 100)
        set(v) = prefs.edit().putInt("dailyLimit", v.coerceAtLeast(1)).apply()

    var template: String
        get() = prefs.getString("template", null) ?: MessageBuilder.DEFAULT_TEMPLATE
        set(v) = prefs.edit().putString("template", v).apply()

    var sender: String
        get() = prefs.getString("sender", null) ?: MessageBuilder.DEFAULT_SENDER
        set(v) = prefs.edit().putString("sender", v).apply()

    var autoSend: Boolean
        get() = prefs.getBoolean("autoSend", true)
        set(v) = prefs.edit().putBoolean("autoSend", v).apply()

    /** Minutes after midnight for the daily automatic batch. */
    var sendAtMinutes: Int
        get() = prefs.getInt("sendAt", 10 * 60)
        set(v) = prefs.edit().putInt("sendAt", v).apply()

    /** Automatic sending only between these hours (manual sending ignores them). */
    var startHour: Int
        get() = prefs.getInt("startHour", 9)
        set(v) = prefs.edit().putInt("startHour", v).apply()

    var endHour: Int
        get() = prefs.getInt("endHour", 20)
        set(v) = prefs.edit().putInt("endHour", v).apply()

    var gapSeconds: Int
        get() = prefs.getInt("gapSeconds", 4)
        set(v) = prefs.edit().putInt("gapSeconds", v.coerceIn(1, 60)).apply()

    // ------------------------------------------------------------ SIM cards & limits
    // Operators count the daily SMS limit per SIM card. Usage is stored per SIM slot
    // (0 = SIM 1, 1 = SIM 2).

    /** Spread sending over both SIM cards, each with its own daily limit. */
    var dualSim: Boolean
        get() = prefs.getBoolean("dualSim", false)
        set(v) = prefs.edit().putBoolean("dualSim", v).apply()

    var sim1Limit: Int
        get() = prefs.getInt("sim1Limit", 100)
        set(v) = prefs.edit().putInt("sim1Limit", v.coerceAtLeast(0)).apply()

    var sim2Limit: Int
        get() = prefs.getInt("sim2Limit", 100)
        set(v) = prefs.edit().putInt("sim2Limit", v.coerceAtLeast(0)).apply()

    /** Single-SIM mode: -1 = phone's default SMS SIM, 0 = SIM 1, 1 = SIM 2. */
    var simSlot: Int
        get() = prefs.getInt("simSlot", -1)
        set(v) = prefs.edit().putInt("simSlot", v.coerceIn(-1, 1)).apply()

    /** SIM slots that can send today. */
    val slots: List<Int> get() = if (dualSim) listOf(0, 1).filter { limitFor(it) > 0 } else listOf(simSlot.coerceAtLeast(0))

    fun limitFor(slot: Int): Int = if (dualSim) (if (slot == 0) sim1Limit else sim2Limit) else dailyLimit

    val totalLimit: Int get() = slots.sumOf { limitFor(it) }

    /** Which physical SIM to send from for a usage slot (-1 = default SMS SIM). */
    fun sendSlot(slot: Int): Int = if (dualSim) slot else simSlot

    // ------------------------------------------------------------ batch watchdog
    // While a batch is sending, the worker writes a heartbeat. If the phone kills it, the heartbeat
    // goes stale and the watchdog restarts sending (and tells the user).

    var batchActive: Boolean
        get() = prefs.getBoolean("batchActive", false)
        set(v) = prefs.edit().putBoolean("batchActive", v).apply()

    var batchManual: Boolean
        get() = prefs.getBoolean("batchManual", true)
        set(v) = prefs.edit().putBoolean("batchManual", v).apply()

    var heartbeat: Long
        get() = prefs.getLong("heartbeat", 0)
        set(v) = prefs.edit().putLong("heartbeat", v).apply()

    var resumeCount: Int
        get() = prefs.getInt("resumeCount", 0)
        set(v) = prefs.edit().putInt("resumeCount", v).apply()

    /** Human readable result of the last batch, shown on the dashboard. */
    var lastRun: String
        get() = prefs.getString("lastRun", null) ?: ""
        set(v) = prefs.edit().putString("lastRun", v).apply()

    /** Emits whenever any setting changes (and once immediately). */
    val changes: Flow<Unit> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(Unit) }
        trySend(Unit)
        prefs.registerOnSharedPreferenceChangeListener(listener)
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}

enum class SendMode(val label: String) {
    /** The app sends each SMS itself from the SIM (personal edition only). */
    AUTO("Automatic"),
    /** The app opens the Messages app with the text ready; you tap Send. */
    ONE_TAP("One-tap"),
}
