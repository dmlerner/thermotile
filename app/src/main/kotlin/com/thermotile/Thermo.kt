package com.thermotile

import org.json.JSONObject
import kotlin.math.roundToInt

/** Everything the tile shows, read from three HA entities. */
data class ThermoState(
    /** input_number.target_temperature: the target the AppDaemon controller works toward. */
    val target: Int?,
    val min: Int = 60,
    val max: Int = 80,
    val step: Int = 1,
    /** Indoor temperature from the Trane. */
    val indoor: Int? = null,
    /** climate hvac_action: heating / cooling / idle / off. */
    val action: String? = null,
    /** sensor.temp_schedule_status state, e.g. "Override until 10:30pm" or "Day (73°F)". */
    val schedule: String? = null,
    val nextTarget: Int? = null,
    val nextTime: String? = null,
    /** switch.oil_heater (living-room oil heater plug); null when unknown or unavailable. */
    val heaterOn: Boolean? = null,
    /** Why the AppDaemon oil_heater controller wants it the way it is (sensor.oil_heater_controller). */
    val heaterReason: String? = null,
    /** climate state, the Trane's hvac mode: heat / cool / off (heat_cool, auto only by hand). */
    val mode: String? = null,
    /** climate fan_mode: Auto / On / Circulate. The fan button toggles Auto / On. */
    val fanMode: String? = null,
)

/**
 * The row of four buttons: Heat / Cool / Off (the Pixel 8 home-screen shortcuts) and Fan. Fan is not
 * an hvac mode: it toggles the blower Auto / On ([fanScript]) and leaves mode and target alone.
 */
enum class Mode(val id: String, val script: String, val label: String) {
    HEAT("heat", "script.thermostat_force_heat", "Heat"),
    COOL("cool", "script.thermostat_force_cool", "Cool"),
    OFF("off", "script.thermostat_off", "Off"),
    FAN("fan", "script.thermostat_fan_on", "Fan");

    companion object {
        fun byId(id: String?): Mode? = entries.firstOrNull { it.id == id }
    }
}

object Thermo {
    fun parse(
        targetJson: String, climateJson: String?, scheduleJson: String?,
        heaterJson: String? = null, heaterStatusJson: String? = null,
    ): ThermoState {
        val t = JSONObject(targetJson)
        val ta = t.optJSONObject("attributes") ?: JSONObject()
        val c = climateJson?.let { JSONObject(it) }
        val ca = c?.optJSONObject("attributes")
        val s = scheduleJson?.let { JSONObject(it) }
        val sa = s?.optJSONObject("attributes")
        return ThermoState(
            target = t.optString("state").toDoubleOrNull()?.roundToInt(),
            min = ta.optDouble("min", 60.0).roundToInt(),
            max = ta.optDouble("max", 80.0).roundToInt(),
            step = ta.optDouble("step", 1.0).roundToInt().coerceAtLeast(1),
            indoor = ca?.optDouble("current_temperature")?.takeIf { !it.isNaN() }?.roundToInt(),
            action = ca?.optString("hvac_action")?.takeIf { it.isNotEmpty() && it != "null" },
            schedule = s?.optString("state")?.takeIf { it.isNotEmpty() && it != "unavailable" && it != "unknown" },
            // next_step_* counts the presence-gated morning ("when up"); next_* (when a hold ends)
            // skips it, so it read "Next 70° at 10:30pm" ~23 h a day. Older AppDaemon: fall back.
            nextTarget = (sa?.attr("next_step_target") ?: sa?.attr("next_target"))?.toDoubleOrNull()?.roundToInt(),
            nextTime = sa?.attr("next_step_time") ?: sa?.attr("next_time"),
            heaterOn = heaterJson?.let { JSONObject(it).optString("state") }?.let { when (it) { "on" -> true; "off" -> false; else -> null } },
            heaterReason = heaterStatusJson?.let { JSONObject(it).optJSONObject("attributes")?.optString("reason") }
                ?.takeIf { it.isNotEmpty() && it != "null" },
            mode = c?.attr("state")?.takeIf { it != "unavailable" && it != "unknown" },
            fanMode = ca?.attr("fan_mode"),
        )
    }

    /** Which of Heat / Cool / Off is lit (the Fan button is lit by [fanOn] on its own). */
    fun activeMode(state: ThermoState): Mode? = when {
        state.mode == "heat" -> Mode.HEAT
        state.mode == "cool" -> Mode.COOL
        state.mode == "off" -> Mode.OFF
        else -> null
    }

    /** [state] as it will be once the [mode] button's script has run, to draw before HA says so. */
    fun withMode(state: ThermoState, mode: Mode): ThermoState = when (mode) {
        Mode.HEAT -> state.copy(mode = "heat", fanMode = "Auto")
        Mode.COOL -> state.copy(mode = "cool", fanMode = "Auto")
        Mode.OFF -> state.copy(mode = "off", fanMode = "Auto", action = "off")
        Mode.FAN -> withFan(state, !fanOn(state))
    }

    /** Whether the blower is forced on (fan_mode On), which lights the Fan button. */
    fun fanOn(state: ThermoState): Boolean = state.fanMode == "On"

    /** The script that puts the fan [on] (On) or back to Auto. Neither touches mode or target. */
    fun fanScript(on: Boolean): String = if (on) Mode.FAN.script else FAN_AUTO_SCRIPT

    const val FAN_AUTO_SCRIPT = "script.thermostat_fan_auto"

    /** [state] with the fan [on] or Auto, to draw before HA says so. Mode and target stay. */
    fun withFan(state: ThermoState, on: Boolean): ThermoState {
        val action = when {
            state.mode != "off" -> state.action
            on -> "fan"
            state.action == "fan" -> "off"
            else -> state.action
        }
        return state.copy(fanMode = if (on) "On" else "Auto", action = action)
    }

    fun fanLabel(on: Boolean): String = if (on) "Fan on" else "Fan auto"

    private fun JSONObject.attr(name: String): String? =
        optString(name).takeIf { it.isNotEmpty() && it != "null" }

    fun heaterLabel(on: Boolean?): String = when (on) {
        true -> "Heater on"
        false -> "Heater off"
        null -> "Heater --"
    }

    /**
     * After a tap asked for the heater [wanted] on/off, the controller may switch it straight back
     * (a hard rule: overnight, cool mode, AC running, vacation). Says why, or null if it held.
     */
    fun heaterRefused(state: ThermoState, wanted: Boolean?): String? {
        val on = state.heaterOn ?: return null
        if (wanted == null || on == wanted) return null
        val now = if (on) "on" else "off"
        return state.heaterReason?.let { "Heater $now: $it" } ?: "Heater stayed $now"
    }

    /** The target after pressing + (delta 1) or - (delta -1), kept inside the helper's range. */
    fun stepped(state: ThermoState, delta: Int): Int? {
        val t = state.target ?: return null
        return (t + delta * state.step).coerceIn(state.min, state.max)
    }

    /** "72° · heating", or just "72°" when idle. */
    fun indoorLine(state: ThermoState): String {
        val temp = state.indoor?.let { "Inside $it°" } ?: "Inside --"
        val act = when (state.action) {
            "heating" -> "heating"
            "cooling" -> "cooling"
            "off" -> "off"
            "fan" -> "fan only"
            else -> null
        }
        return if (act == null) temp else "$temp · $act"
    }

    /** One short line about the schedule: the hold, or what comes next. */
    fun scheduleLine(state: ThermoState): String? {
        val s = state.schedule ?: return null
        if (s.startsWith("Override", ignoreCase = true)) return s.replaceFirst("Override", "Hold", ignoreCase = true)
        if (state.nextTarget != null && state.nextTime != null) {
            val time = state.nextTime.lowercase()
            // "when up" (the presence-gated morning) has no clock time to put "at" before.
            val whenText = if (time.first().isDigit()) "at $time" else time
            return "Next ${state.nextTarget}° $whenText"
        }
        return s
    }
}
