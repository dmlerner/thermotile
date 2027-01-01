package com.wearcommon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.ConnectException

class HaClientTest {
    private val lan = "http://192.168.0.10:8123"
    private val cloud = "https://example.ui.nabu.casa"

    private class Fake(val handler: (method: String, url: String, body: String?) -> HttpResponse) : Transport {
        val calls = mutableListOf<String>()
        val timeouts = mutableListOf<Int>()
        override fun request(method: String, url: String, token: String, body: String?, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponse {
            assertEquals("tok", token)
            calls += "$method $url"
            timeouts += connectTimeoutMs
            return handler(method, url, body)
        }
    }

    @Test fun usesLanWhenItAnswers() {
        val f = Fake { _, _, _ -> HttpResponse(200, "{}") }
        HaClient(listOf(lan, cloud), "tok", f).getState("input_number.x")
        assertEquals(listOf("GET $lan/api/states/input_number.x"), f.calls)
        assertEquals(listOf(1_500), f.timeouts)
    }

    @Test fun fallsBackToCloudAndRemembersIt() {
        val f = Fake { _, url, _ -> if (url.startsWith(lan)) throw ConnectException("timeout") else HttpResponse(200, "{}") }
        val c = HaClient(listOf(lan, cloud), "tok", f)
        c.getState("a")
        assertEquals(1, c.preferred)
        c.getState("b")
        assertEquals(listOf("GET $lan/api/states/a", "GET $cloud/api/states/a", "GET $cloud/api/states/b"), f.calls)
    }

    @Test fun getStatesReadsAllEntitiesInOneTemplateCall() {
        var sent: String? = null
        val reply = """[{"state":"68.0","attributes":{"min":60.0}},{"state":"off","attributes":{}}]"""
        val f = Fake { _, _, body -> sent = body; HttpResponse(200, reply) }
        val got = HaClient(listOf(lan), "tok", f).getStates(listOf(Want("input_number.t", listOf("min")), Want("light.g", onlyOn = "light.g_1")))
        assertEquals(listOf("POST $lan/api/template"), f.calls)
        val template = org.json.JSONObject(sent!!).getString("template")
        assertTrue(template, template.contains("""[["input_number.t",["min"],none],["light.g",[],"light.g_1"]]"""))
        assertTrue(template, template.contains("only_on"))
        assertEquals(2, got.size)
        assertEquals("68.0", org.json.JSONObject(got[0]).getString("state"))
        assertEquals("off", org.json.JSONObject(got[1]).getString("state"))
    }

    @Test fun getStatesRejectsAShortReply() {
        val f = Fake { _, _, _ -> HttpResponse(200, """[{"state":"68.0"}]""") }
        try {
            HaClient(listOf(lan), "tok", f).getStates(listOf(Want("a.a"), Want("b.b")))
            fail("short reply accepted")
        } catch (e: org.json.JSONException) {
            // fetch falls back to one GET per entity
        }
    }

    @Test fun setNumberPostsService() {
        var sent: String? = null
        val f = Fake { _, _, body -> sent = body; HttpResponse(200, "[]") }
        HaClient(listOf(lan), "tok", f).setNumber("input_number.target_temperature", 71)
        assertEquals(listOf("POST $lan/api/services/input_number/set_value"), f.calls)
        assertEquals("""{"entity_id":"input_number.target_temperature","value":71}""", sent)
    }

    @Test fun runScriptPostsScriptTurnOn() {
        var sent: String? = null
        val f = Fake { _, _, body -> sent = body; HttpResponse(200, "[]") }
        HaClient(listOf(lan), "tok", f).runScript("script.thermostat_fan_only")
        assertEquals(listOf("POST $lan/api/services/script/turn_on"), f.calls)
        assertEquals("""{"entity_id":"script.thermostat_fan_only"}""", sent)
    }

    @Test fun runScriptWithOriginSendsItAsAVariable() {
        var sent: String? = null
        val f = Fake { _, _, body -> sent = body; HttpResponse(200, "[]") }
        HaClient(listOf(lan), "tok", f).runScript("script.x", "pixel watch t")
        assertEquals("""{"entity_id":"script.x","variables":{"origin":"pixel watch t"}}""", sent)
    }

    @Test fun setSwitchPostsTurnOnOrOff() {
        val sent = mutableListOf<String?>()
        val f = Fake { _, _, body -> sent += body; HttpResponse(200, "[]") }
        val c = HaClient(listOf(lan), "tok", f)
        c.setSwitch("switch.oil_heater", true)
        c.setSwitch("switch.oil_heater", false)
        assertEquals(listOf("POST $lan/api/services/switch/turn_on", "POST $lan/api/services/switch/turn_off"), f.calls)
        assertEquals(List(2) { """{"entity_id":"switch.oil_heater"}""" }, sent)
    }

    @Test fun httpErrorIsNotRetriedElsewhere() {
        val f = Fake { _, _, _ -> HttpResponse(401, "") }
        try {
            HaClient(listOf(lan, cloud), "tok", f).getState("a")
            fail()
        } catch (e: HaHttpException) {
            assertEquals(401, e.code)
        }
        assertEquals(1, f.calls.size)
    }

    @Test fun allDownThrowsIOException() {
        val f = Fake { _, _, _ -> throw ConnectException("no") }
        try {
            HaClient(listOf(lan, cloud), "tok", f).getState("a")
            fail()
        } catch (e: IOException) {
        }
        assertEquals(2, f.calls.size)
    }

    @Test fun lanDetection() {
        assertTrue(HaClient.isLan(lan))
        assertTrue(HaClient.isLan("http://10.0.0.2:8123/"))
        assertTrue(HaClient.isLan("http://172.20.1.1"))
        assertFalse(HaClient.isLan(cloud))
        assertFalse(HaClient.isLan("http://172.40.1.1"))
    }
}

class HaClientCommandTest {
    private val lan = "http://192.168.0.10:8123"
    private val cloud = "https://example.ui.nabu.casa"

    private class Fake(val handler: (url: String) -> HttpResponse) : Transport {
        val calls = mutableListOf<String>()
        override fun request(method: String, url: String, token: String, body: String?, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponse {
            calls += "$method $url $body"
            return handler(url)
        }
    }

    @Test fun commandFallsBackWhenNothingWasSent() {
        val f = Fake { u -> if (u.startsWith(lan)) throw ConnectException("refused") else HttpResponse(200, "[]") }
        HaClient(listOf(lan, cloud), "t", f).postOnce("/api/services/lock/lock", "{}")
        assertEquals(2, f.calls.size) // LAN never connected, so Nabu Casa gets the one real request
    }

    @Test fun commandIsNotRepeatedWhenItMayHaveGone() {
        val f = Fake { _ -> throw MaybeSentException(java.net.SocketTimeoutException("read timed out")) }
        try {
            HaClient(listOf(lan, cloud), "t", f).postOnce("/api/services/lock/lock", "{}")
            fail("no exception")
        } catch (e: MaybeSentException) {
            assertEquals(1, f.calls.size) // not tried on Nabu Casa too
        }
    }

    @Test fun readsStillFallBackOnMaybeSent() {
        val f = Fake { u -> if (u.startsWith(lan)) throw MaybeSentException(java.net.SocketTimeoutException("slow")) else HttpResponse(200, "[]") }
        HaClient(listOf(lan, cloud), "t", f).getState("x.y")
        assertEquals(2, f.calls.size)
    }

    @Test fun acceptedCommandIsOneRequest() {
        val f = Fake { _ -> HttpResponse(200, "[]") }
        HaClient(listOf(lan, cloud), "t", f).postOnce("/api/events/carmaker_cabin_command", """{"command":"precondition_now"}""")
        assertEquals(listOf("""POST $lan/api/events/carmaker_cabin_command {"command":"precondition_now"}"""), f.calls)
    }

    @Test fun haErrorIsNotTriedOnTheOtherUrl() {
        val f = Fake { _ -> HttpResponse(500, "HT_534") }
        try {
            HaClient(listOf(lan, cloud), "t", f).postOnce("/api/services/lock/lock", "{}")
            fail("no exception")
        } catch (e: HaHttpException) {
            assertEquals(1, f.calls.size)
        }
    }
}
