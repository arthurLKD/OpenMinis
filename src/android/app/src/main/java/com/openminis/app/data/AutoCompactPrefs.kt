package com.openminis.app.data

import android.content.Context
import android.content.SharedPreferences

/**
 * App-level persisted "auto-compact on threshold" toggle.
 *
 * Mirrors iOS `AIChatViewModel.autoCompactEnabled`, whose backing store is the
 * UserDefaults key `autoCompactOnThreshold` (AIChatViewModel.swift:853). The
 * key name is reused verbatim so the two platforms stay greppable as one
 * feature.
 *
 * Semantics, matching iOS:
 *   - false (the default — iOS uses a bare `UserDefaults.bool`, which is false
 *     when unset): crossing the compact threshold before a send PROMPTS the
 *     user.
 *   - true: the same crossing compacts silently and then sends.
 *
 * Global rather than per-session on purpose: iOS persists it so "future
 * conversations inherit it", which is the whole point of the one-tap opt-in
 * offered on the prompt.
 */
object AutoCompactPrefs {
    const val PREFS = "minis_auto_compact_prefs"
    private const val KEY_ENABLED = "autoCompactOnThreshold"
    private const val KEY_TURN_COMPACT_ENABLED = "autoCompactByTurnsEnabled"
    private const val KEY_TURN_THRESHOLD = "autoCompactTurnThreshold"

    const val DEFAULT_TURN_THRESHOLD = 95
    const val MIN_TURN_THRESHOLD = 1
    const val MAX_TURN_THRESHOLD = 500

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedEnabled: Boolean = false

    @Volatile
    private var cachedTurnCompactEnabled: Boolean = false

    @Volatile
    private var cachedTurnThreshold: Int = DEFAULT_TURN_THRESHOLD

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Capture the app context and warm the cache. Called from MinisApp.onCreate,
     * so [isEnabled] / [effectiveTurnThreshold] are safe from call sites that
     * have no Context — the same arrangement [FastModePrefs] uses.
     */
    fun prime(context: Context) {
        appContext = context.applicationContext
        val p = prefs(context)
        cachedEnabled = p.getBoolean(KEY_ENABLED, false)
        cachedTurnCompactEnabled = p.getBoolean(KEY_TURN_COMPACT_ENABLED, false)
        cachedTurnThreshold = clampTurnThreshold(p.getInt(KEY_TURN_THRESHOLD, DEFAULT_TURN_THRESHOLD))
    }

    private fun clampTurnThreshold(turns: Int): Int =
        turns.coerceIn(MIN_TURN_THRESHOLD, MAX_TURN_THRESHOLD)

    /** Context-free read. False before [prime] runs, matching a fresh install. */
    fun isEnabled(): Boolean = cachedEnabled

    fun setEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        cachedEnabled = enabled
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /**
     * Context-free write for the in-chat one-tap opt-in ("Compact & always
     * auto-compact"), which runs from the ViewModel where no Activity context
     * is at hand. No-ops the persist step if [prime] never ran, but still
     * updates the cache so the current process behaves as asked.
     */
    fun setEnabled(enabled: Boolean) {
        cachedEnabled = enabled
        appContext?.let { prefs(it).edit().putBoolean(KEY_ENABLED, enabled).apply() }
    }

    fun isTurnCompactEnabled(): Boolean = cachedTurnCompactEnabled

    fun isTurnCompactEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_TURN_COMPACT_ENABLED, false).also {
            cachedTurnCompactEnabled = it
        }

    fun setTurnCompactEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        cachedTurnCompactEnabled = enabled
        prefs(context).edit().putBoolean(KEY_TURN_COMPACT_ENABLED, enabled).apply()
    }

    fun setTurnCompactEnabled(enabled: Boolean) {
        cachedTurnCompactEnabled = enabled
        appContext?.let { prefs(it).edit().putBoolean(KEY_TURN_COMPACT_ENABLED, enabled).apply() }
    }

    fun turnThreshold(): Int = cachedTurnThreshold

    fun turnThreshold(context: Context): Int =
        clampTurnThreshold(prefs(context).getInt(KEY_TURN_THRESHOLD, DEFAULT_TURN_THRESHOLD)).also {
            cachedTurnThreshold = it
        }

    fun setTurnThreshold(context: Context, turns: Int) {
        val clamped = clampTurnThreshold(turns)
        appContext = context.applicationContext
        cachedTurnThreshold = clamped
        prefs(context).edit().putInt(KEY_TURN_THRESHOLD, clamped).apply()
    }

    fun setTurnThreshold(turns: Int) {
        val clamped = clampTurnThreshold(turns)
        cachedTurnThreshold = clamped
        appContext?.let { prefs(it).edit().putInt(KEY_TURN_THRESHOLD, clamped).apply() }
    }

    /** Active turn threshold when enabled, or null when turn-based auto-compact is off. */
    fun effectiveTurnThreshold(): Int? =
        if (cachedTurnCompactEnabled && cachedTurnThreshold > 0) cachedTurnThreshold else null
}
