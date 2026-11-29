package com.thermotile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermoTest {
    // Shapes copied from the live HA on 2026-11-13.
    private val target = """{"entity_id":"input_number.target_temperature","state":"72.0","attributes":{"min":60.0,"max":80.0,"step":1.0}}"""
    private val climate = """{"entity_id":"climate.thermostat_1_nativezone","state":"heat","attributes":{"current_temperature":72,"temperature":72,"hvac_action":"heating"}}"""
    private val schedule = """{"entity_id":"sensor.temp_schedule_status","state":"Override until 10:30pm","attributes":{"current_target":73,"next_event":"evening","next_target":70,"next_time":"10:30PM"}}"""

    @Test fun parsesAllThree() {
        val s = Thermo.parse(target, climate, schedule)
        assertEquals(ThermoState(72, 60, 80, 1, 72, "heating", "Override until 10:30pm", 70, "10:30PM", mode = "heat"), s)
    }

    @Test fun climateAndScheduleOptional() {
        val s = Thermo.parse(target, null, null)
        assertEquals(72, s.target)
        assertNull(s.indoor)
        assertEquals("Inside --", Thermo.indoorLine(s))
        assertNull(Thermo.scheduleLine(s))
    }

    @Test fun unavailableTargetIsNull() {
        val s = Thermo.parse("""{"state":"unavailable","attributes":{}}""", null, null)
        assertNull(s.target)
        assertNull(Thermo.stepped(s, 1))
    }

    @Test fun steppingClampsToRange() {
        val s = ThermoState(target = 72)
        assertEquals(73, Thermo.stepped(s, 1))
        assertEquals(71, Thermo.stepped(s, -1))
        assertEquals(80, Thermo.stepped(s.copy(target = 80), 1))
        assertEquals(60, Thermo.stepped(s.copy(target = 60), -1))
        assertEquals(74, Thermo.stepped(s.copy(step = 2), 1))
    }

    @Test fun indoorLine() {
        assertEquals("Inside 72° · heating", Thermo.indoorLine(ThermoState(72, indoor = 72, action = "heating")))
        assertEquals("Inside 74° · cooling", Thermo.indoorLine(ThermoState(72, indoor = 74, action = "cooling")))
        assertEquals("Inside 72°", Thermo.indoorLine(ThermoState(72, indoor = 72, action = "idle")))
    }

    // Shapes copied from the live HA on 2026-11-15.
    private val heater = """{"entity_id":"switch.oil_heater","state":"off","attributes":{"device_class":"outlet","friendly_name":"Oil Heater"}}"""
    private val heaterStatus = """{"entity_id":"sensor.oil_heater_controller","state":"off","attributes":{"reason":"heat pump is heating: waiting for it to finish","window_open":"True"}}"""

    @Test fun parsesHeater() {
        val s = Thermo.parse(target, climate, schedule, heater, heaterStatus)
        assertEquals(false, s.heaterOn)
        assertEquals("heat pump is heating: waiting for it to finish", s.heaterReason)
        assertEquals(true, Thermo.parse(target, null, null, heater.replace("\"off\"", "\"on\""), null).heaterOn)
    }

    @Test fun heaterOptionalAndUnavailableIsNull() {
        assertNull(Thermo.parse(target, null, null).heaterOn)
        val s = Thermo.parse(target, null, null, """{"state":"unavailable","attributes":{}}""", """{"state":"off","attributes":{}}""")
        assertNull(s.heaterOn)
        assertNull(s.heaterReason)
        assertEquals("Heater --", Thermo.heaterLabel(s.heaterOn))
    }

    @Test fun heaterLabel() {
        assertEquals("Heater on", Thermo.heaterLabel(true))
        assertEquals("Heater off", Thermo.heaterLabel(false))
    }

    @Test fun heaterRefusedExplainsAControllerVeto() {
        val s = ThermoState(72, heaterOn = false, heaterReason = "overnight (after 22:30)")
        assertEquals("Heater off: overnight (after 22:30)", Thermo.heaterRefused(s, wanted = true))
        assertEquals("Heater stayed off", Thermo.heaterRefused(s.copy(heaterReason = null), wanted = true))
        assertNull(Thermo.heaterRefused(s, wanted = false))
        assertNull(Thermo.heaterRefused(s, wanted = null))
        assertNull(Thermo.heaterRefused(s.copy(heaterOn = null), wanted = true))
    }

    @Test fun scheduleLine() {
        val s = Thermo.parse(target, climate, schedule)
        assertEquals("Hold until 10:30pm", Thermo.scheduleLine(s))
        assertEquals("Next 70° at 10:30pm", Thermo.scheduleLine(s.copy(schedule = "Day (73°F)")))
        assertEquals("Day (73°F)", Thermo.scheduleLine(s.copy(schedule = "Day (73°F)", nextTime = null)))
    }

    /** At night next_* skips the presence-gated morning; next_step_* names it. */
    @Test fun nextStepPreferredOverNextEvent() {
        val night = """{"state":"Night (67°F)","attributes":{"next_target":70,"next_time":"10:30PM",""" +
            """"next_step":"day","next_step_target":73,"next_step_time":"when up"}}"""
        val s = Thermo.parse(target, climate, night)
        assertEquals("Next 73° when up", Thermo.scheduleLine(s))
        val day = """{"state":"Day (73°F)","attributes":{"next_target":70,"next_time":"10:30PM",""" +
            """"next_step":"evening","next_step_target":70,"next_step_time":"10:30PM"}}"""
        assertEquals("Next 70° at 10:30pm", Thermo.scheduleLine(Thermo.parse(target, climate, day)))
    }

    @Test fun readsModeAndFan() {
        // Shape from the live HA on 2026-11-19 (Trane via Nexia).
        val fanOnly = """{"state":"off","attributes":{"current_temperature":72,"hvac_action":"fan","fan_mode":"On"}}"""
        val s = Thermo.parse(target, fanOnly, null)
        assertEquals("off", s.mode)
        assertEquals("On", s.fanMode)
        // Fan is lit on its own; the mode button shows the mode.
        assertEquals(Mode.OFF, Thermo.activeMode(s))
        assertTrue(Thermo.fanOn(s))
        assertEquals("Inside 72° · fan only", Thermo.indoorLine(s))
        assertEquals(Mode.HEAT, Thermo.activeMode(Thermo.parse(target, climate, null)))
        assertFalse(Thermo.fanOn(s.copy(fanMode = "Auto")))
        assertFalse(Thermo.fanOn(s.copy(fanMode = "Circulate")))
        assertEquals(Mode.COOL, Thermo.activeMode(s.copy(mode = "cool")))
        assertTrue(Thermo.fanOn(s.copy(mode = "cool")))
        assertNull(Thermo.activeMode(Thermo.parse(target, null, null)))
    }

    @Test fun modeTapDrawsTheResult() {
        val heating = Thermo.parse(target, climate, null)
        val back = Thermo.withMode(Thermo.withFan(heating, true), Mode.COOL)
        assertEquals(Mode.COOL, Thermo.activeMode(back))
        assertEquals("Auto", back.fanMode) // Heat / Cool / Off put the fan back to Auto
        assertEquals(Mode.OFF, Thermo.activeMode(Thermo.withMode(back, Mode.OFF)))
        assertEquals(Mode.FAN, Mode.byId("fan"))
        assertNull(Mode.byId("up"))
    }

    @Test fun fanTogglesOnlyTheFan() {
        val heating = Thermo.parse(target, climate, null)
        val on = Thermo.withFan(heating, true)
        assertEquals("On", on.fanMode)
        assertEquals(heating.copy(fanMode = "On"), on) // mode, target, action untouched
        assertEquals(Mode.HEAT, Thermo.activeMode(on))
        val auto = Thermo.withFan(on, false)
        assertEquals(heating.copy(fanMode = "Auto"), auto)
        // With the Trane off, the indoor line follows the blower.
        val off = heating.copy(mode = "off", action = "off", fanMode = "Auto")
        assertEquals("fan", Thermo.withFan(off, true).action)
        assertEquals("off", Thermo.withFan(Thermo.withFan(off, true), false).action)
        assertEquals("off", Thermo.withFan(off, true).mode)
        // The scripts: neither is the old Fan only (which turned the Trane off).
        assertEquals("script.thermostat_fan_on", Thermo.fanScript(true))
        assertEquals("script.thermostat_fan_auto", Thermo.fanScript(false))
    }

    @Test fun fanTapIsPendingOnItsOwn() {
        val p = Pending(mode = Mode.HEAT, fan = true, tappedAt = 1)
        assertEquals(listOf("Heat", "Fan on"), p.labels())
        assertEquals(Pending(fan = true, tappedAt = 1), p.minus(Pending(mode = Mode.HEAT)))
        assertTrue(p.minus(Pending(mode = Mode.HEAT, fan = true)).isEmpty)
        assertEquals(listOf("Fan auto"), Pending(fan = false).labels())
    }
}
