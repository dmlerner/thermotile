package com.thermotile

import com.wearcommon.*
import java.io.IOException

/**
 * Taps drawn on the tile that HA has not confirmed yet. Kept on disk ([TapStore]) and sent by
 * [SendWorker], so a tap survives the tile's process being killed before or during the send.
 */
data class Pending(
    val target: Int? = null,
    val mode: Mode? = null,
    val heater: Boolean? = null,
    /** Fan button: true = On, false = back to Auto. */
    val fan: Boolean? = null,
    /** When the latest of these taps happened (epoch ms). */
    val tappedAt: Long = 0L,
) {
    val isEmpty: Boolean get() = target == null && mode == null && heater == null && fan == null

    /** What a tap of each kind is called on the tile: "71°", "Cool", "Heater on". */
    fun labels(): List<String> = listOfNotNull(
        target?.let { "$it°" },
        mode?.label,
        heater?.let { if (it) "Heater on" else "Heater off" },
        fan?.let { Thermo.fanLabel(it) },
    )

    /** What is left after the parts in [sent] went through (a newer tap of the same kind stays). */
    fun minus(sent: Pending): Pending {
        val r = Pending(
            target = target.takeIf { it != sent.target },
            mode = mode.takeIf { it != sent.mode },
            heater = heater.takeIf { it != sent.heater },
            fan = fan.takeIf { it != sent.fan },
            tappedAt = tappedAt,
        )
        return if (r.isEmpty) Pending() else r
    }
}

object Send {
    /** A send that keeps failing is given up this long after the tap, and the tile says so. */
    const val GIVE_UP_MS = 2 * 60_000L

    /** Taps still pending this long after the tap mean no sender ran at all: drop them and say so. */
    const val STUCK_MS = 5 * 60_000L

    /**
     * Whether a send that failed with [e], [sinceTapMs] after the tap, is worth trying again.
     * No network or a 5xx (HA restarting) is; a 4xx (bad token, bad request) never gets better.
     */
    fun shouldRetry(e: IOException, sinceTapMs: Long): Boolean {
        if (e is HaHttpException && e.code < 500) return false
        return sinceTapMs < GIVE_UP_MS
    }

    /** The tile's bottom line while taps are on their way: "Sending Cool…". */
    fun sendingLine(p: Pending): String? = p.labels().takeIf { it.isNotEmpty() }?.let { "Sending ${it.joinToString(", ")}…" }

    /** The tile's error after giving up: "Cool not sent: Can't reach HA". */
    fun notSentLine(failed: Pending, reason: String): String =
        "${failed.labels().joinToString(", ").ifEmpty { "Tap" }} not sent: $reason"

    fun reason(e: IOException): String = when (e) {
        is HaHttpException -> if (e.code == 401) "HA token rejected" else "HA error ${e.code}"
        else -> "Can't reach HA"
    }
}
