package com.thermotile

import android.content.Context
import android.content.SharedPreferences

/**
 * The taps not yet sent to HA and the last send error, on disk so a killed process loses neither.
 * Written with commit(), not apply(): a tap is only answered once it is stored.
 */
object TapStore {
    @Volatile private var prefs: SharedPreferences? = null

    private fun prefs(ctx: Context): SharedPreferences =
        prefs ?: ctx.applicationContext.getSharedPreferences("taps", Context.MODE_PRIVATE).also { prefs = it }

    @Synchronized
    fun pending(ctx: Context): Pending {
        val p = prefs(ctx)
        return Pending(
            target = if (p.contains(TARGET)) p.getInt(TARGET, 0) else null,
            mode = Mode.byId(p.getString(MODE, null))?.takeIf { it != Mode.FAN }, // 0.3 stored Fan only as a mode
            heater = if (p.contains(HEATER)) p.getBoolean(HEATER, false) else null,
            fan = if (p.contains(FAN)) p.getBoolean(FAN, false) else null,
            tappedAt = p.getLong(TAPPED_AT, 0L),
        )
    }

    /** Applies [change] to what is pending and stores the result. */
    @Synchronized
    fun update(ctx: Context, change: (Pending) -> Pending): Pending {
        val next = change(pending(ctx))
        write(ctx, next)
        return next
    }

    /** Drops the parts of the pending taps that went through (or were given up) as [done]. */
    @Synchronized
    fun remove(ctx: Context, done: Pending) {
        write(ctx, pending(ctx).minus(done))
    }

    @Synchronized
    fun setError(ctx: Context, error: String?) {
        prefs(ctx).edit().apply { if (error == null) remove(ERROR) else putString(ERROR, error) }.commit()
    }

    /** The error to show once, cleared as it is read. */
    @Synchronized
    fun takeError(ctx: Context): String? {
        val e = prefs(ctx).getString(ERROR, null) ?: return null
        setError(ctx, null)
        return e
    }

    private fun write(ctx: Context, p: Pending) {
        prefs(ctx).edit().apply {
            if (p.target == null) remove(TARGET) else putInt(TARGET, p.target)
            if (p.mode == null) remove(MODE) else putString(MODE, p.mode.id)
            if (p.heater == null) remove(HEATER) else putBoolean(HEATER, p.heater)
            if (p.fan == null) remove(FAN) else putBoolean(FAN, p.fan)
            if (p.isEmpty) remove(TAPPED_AT) else putLong(TAPPED_AT, p.tappedAt)
        }.commit()
    }

    private const val TARGET = "target"
    private const val MODE = "mode"
    private const val HEATER = "heater"
    private const val FAN = "fan"
    private const val TAPPED_AT = "tapped_at"
    private const val ERROR = "error"
}
