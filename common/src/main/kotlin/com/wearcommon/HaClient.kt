package com.wearcommon

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** One HTTP response. */
data class HttpResponse(val code: Int, val body: String)

/** The network, behind an interface so tests can fake it. */
fun interface Transport {
    @Throws(IOException::class)
    fun request(method: String, url: String, token: String, body: String?, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponse
}

/**
 * One entity for [HaClient.getStates] to read: its [attributes], and, if [onlyOn] is set, whether that member is the
 * only one of the group's members (its `entity_id` attribute) that is on.
 */
data class Want(val entity: String, val attributes: List<String> = emptyList(), val onlyOn: String? = null)

/**
 * The request reached HA's side (the connection was up) but the answer never came or broke. The command may or may not
 * have gone through, so it is never repeated, on another URL or later: the carmaker cloud caps remote commands per day.
 */
class MaybeSentException(cause: IOException) : IOException(cause.message ?: "no reply", cause)

/** HA answered, but not with success. Not retried on another URL (it is the same HA). */
class HaHttpException(val code: Int, message: String) : IOException(message)

/**
 * Minimal Home Assistant REST client. Tries each base URL in turn (LAN first, then Nabu Casa),
 * starting with the one that answered last time, so away from home a tap pays the LAN timeout once.
 */
class HaClient(
    private val baseUrls: List<String>,
    private val token: String,
    private val transport: Transport = UrlConnectionTransport,
    /** Gets one record per attempt (`ha.<op>.<lan|nabu>.<warm|cold>`, ms, ok): the on-watch perf log, todo 6sg2. */
    private val perf: PerfSink = PerfSink.NONE,
    private val warmth: Warmth = Warmth.PROCESS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    init {
        require(baseUrls.isNotEmpty()) { "no Home Assistant URLs" }
    }

    @Volatile
    var preferred: Int = 0
        private set

    fun getState(entityId: String): String = call("GET", "/api/states/$entityId", null)

    /**
     * Several entities in one request (HA renders a template), instead of one GET each: from the
     * watch every extra request is another TLS handshake over Bluetooth. The result has one
     * `{"state":…,"attributes":{…},"changed":epoch-seconds}` JSON object per [Want], in order (a missing entity reads as
     * state "unknown", attributes null), plus `"only_on"` for a want that names one.
     */
    fun getStates(wanted: List<Want>): List<String> {
        val reply = JSONArray(call("POST", "/api/template", JSONObject().put("template", statesTemplate(wanted)).toString()))
        if (reply.length() != wanted.size) throw JSONException("expected ${wanted.size} entities, got ${reply.length()}")
        return List(reply.length()) { reply.getJSONObject(it).toString() }
    }

    fun setNumber(entityId: String, value: Int) {
        call("POST", "/api/services/input_number/set_value", """{"entity_id":"$entityId","value":$value}""")
    }

    fun setSwitch(entityId: String, on: Boolean) {
        call("POST", "/api/services/switch/turn_${if (on) "on" else "off"}", """{"entity_id":"$entityId"}""")
    }

    /** Fires a Home Assistant event (`POST /api/events/<name>`); [json] is the event data. */
    fun postEvent(name: String, json: String) {
        call("POST", "/api/events/$name", json)
    }

    /**
     * Sends one car command: `POST <path>` with [json]. At most one request is made: a connection failure falls
     * through to the next URL (nothing was sent), but a failure after the connection was up ([MaybeSentException])
     * is thrown at once instead of trying the next URL.
     */
    fun postOnce(path: String, json: String) {
        call("POST", path, json, repeatable = false)
    }

    /** Starts a script without waiting for it to finish. [origin] (if given) reaches the script as `variables.origin`, for HA's logbook. */
    fun runScript(entityId: String, origin: String? = null) {
        val vars = origin?.let { ""","variables":{"origin":${JSONObject.quote(it)}}""" } ?: ""
        call("POST", "/api/services/script/turn_on", """{"entity_id":"$entityId"$vars}""")
    }

    private fun call(method: String, path: String, body: String?, repeatable: Boolean = true): String {
        var last: IOException? = null
        for (i in order()) {
            val base = baseUrls[i].trimEnd('/')
            val lan = isLan(base)
            val start = clock()
            val metric = haMetric(method, path, lan, warmth.isWarm(base, start))
            val resp = try {
                transport.request(method, base + path, token, body, if (lan) 1_500 else 6_000, if (lan) 4_000 else 8_000)
            } catch (e: IOException) {
                warmth.failed(base)
                perf.record(metric, clock() - start, false)
                if (e is MaybeSentException && !repeatable) throw e
                last = e
                continue
            }
            val end = clock()
            warmth.ok(base, end) // an HTTP error still leaves the socket open
            perf.record(metric, end - start, resp.code in 200..299)
            preferred = i
            if (resp.code !in 200..299) throw HaHttpException(resp.code, "HA HTTP ${resp.code}")
            return resp.body
        }
        throw last ?: IOException("unreachable")
    }

    private fun order(): List<Int> = listOf(preferred) + baseUrls.indices.filter { it != preferred }

    companion object {
        /** Jinja that renders [wanted] as a JSON list of `{"state", "attributes"[, "only_on"]}` objects. */
        fun statesTemplate(wanted: List<Want>): String {
            val list = wanted.joinToString(",", "[", "]") { w ->
                "[" + JSONObject.quote(w.entity) + "," + w.attributes.joinToString(",", "[", "]") { JSONObject.quote(it) } +
                    "," + (w.onlyOn?.let { JSONObject.quote(it) } ?: "none") + "]"
            }
            return "{%- set ns = namespace(out=[]) -%}{%- for id, keys, solo in $list -%}" +
                "{%- set a = namespace(d={}) -%}{%- for k in keys -%}{%- set a.d = dict(a.d, **{k: state_attr(id, k)}) -%}{%- endfor -%}" +
                "{%- set o = {'state': states(id), 'attributes': a.d, 'changed': (states[id].last_changed.timestamp() if states[id] else none)} -%}" +
                "{%- if solo -%}{%- set o = dict(o, only_on=((state_attr(id, 'entity_id') or []) | select('is_state', 'on') | list) == [solo]) -%}{%- endif -%}" +
                "{%- set ns.out = ns.out + [o] -%}{%- endfor -%}{{ ns.out | tojson }}"
        }

        fun isLan(url: String): Boolean {
            val host = url.substringAfter("://").substringBefore('/').substringBefore(':')
            return host.startsWith("192.168.") || host.startsWith("10.") || host == "localhost" ||
                host.startsWith("127.") || host.matches(Regex("""172\.(1[6-9]|2\d|3[01])\..*"""))
        }
    }
}

object UrlConnectionTransport : Transport {
    override fun request(
        method: String, url: String, token: String, body: String?, connectTimeoutMs: Int, readTimeoutMs: Int,
    ): HttpResponse {
        val c = URL(url).openConnection() as HttpURLConnection
        // No disconnect() after a good answer: it closes the socket, so every call paid a new TCP (and, to
        // Nabu Casa, TLS) handshake. Reading the body to the end and closing the stream hands the socket back
        // to Android's pool, so a tap's send reuses the socket the tile's redraw just opened
        // (todo pevd, ../volume-complication/docs/latency.md rule 4). A failed call drops its socket.
        var ok = false
        var connected = false
        try {
            c.requestMethod = method
            c.connectTimeout = connectTimeoutMs
            c.readTimeout = readTimeoutMs
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Content-Type", "application/json")
            if (body != null) c.doOutput = true
            c.connect() // a failure up to here (DNS, TCP, TLS) sent nothing
            connected = true
            if (body != null) {
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            ok = true
            return HttpResponse(code, text)
        } catch (e: IOException) {
            throw if (connected) MaybeSentException(e) else e
        } finally {
            if (!ok) c.disconnect()
        }
    }
}
