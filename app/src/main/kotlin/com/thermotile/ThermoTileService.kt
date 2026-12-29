package com.thermotile

import com.wearcommon.*
import android.content.Context
import android.util.Log
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.sp
import androidx.wear.protolayout.DimensionBuilders.wrap
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.LayoutElementBuilders.Box
import androidx.wear.protolayout.LayoutElementBuilders.Column
import androidx.wear.protolayout.LayoutElementBuilders.FontStyle
import androidx.wear.protolayout.LayoutElementBuilders.Row
import androidx.wear.protolayout.LayoutElementBuilders.Text
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.EventBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import java.io.IOException

/**
 * Tile: the house target temperature with − and + buttons. A tap sets
 * input_number.target_temperature in Home Assistant (the AppDaemon controller treats that as a
 * manual hold until the next schedule step) and redraws with what HA reports back.
 * Above it, Heat / Cool / Off run the same HA scripts as the phone's home-screen buttons; Fan
 * toggles the blower Auto / On and leaves mode and target alone.
 */
class ThermoTileService : TileService() {

    override fun onCreate() {
        super.onCreate()
        appContext = applicationContext
    }

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        requestParams.deviceConfiguration.screenWidthDp.takeIf { it > 0 }?.let { screenDp = it }
        val t0 = System.currentTimeMillis()
        val perf = PerfLog.get(this)
        val clicked = requestParams.currentState.lastClickableId
        if (clicked != ID_UP && clicked != ID_DOWN && clicked != ID_HEATER && Mode.byId(clicked) == null) {
            // tile.redraw = request to tile built; ok=false when it shows an error or offline.
            return scope.future {
                val view = lock.withLock { refresh() }
                val built = tile(view)
                perf.record("tile.redraw", System.currentTimeMillis() - t0, view.error == null && view.state != null)
                built
            }
        }
        // A tap redraws at once from what the tile already knows; HA is told by SendWorker, so the
        // number moves under the finger instead of after a POST and a re-read (seconds from the
        // watch). Only with nothing recent to step from does it wait for HA first, as before.
        // Either way the tile is answered only once the tap is on disk and its send is queued:
        // until then the tile host keeps the process bound, so it can't be killed holding the tap.
        val known = cached?.takeIf { fresh() }
        return scope.future {
            val view = if (known != null) {
                tap(clicked, known)
            } else {
                lock.withLock {
                    if (!fresh()) runCatching { cached = withPending(fetch()) }
                    cached?.let { tap(clicked, it) } ?: View(cached, "Can't reach HA")
                }
            }
            if (view.queued) queueSend()
            val built = tile(view)
            // tile.tap = request to answer (our side; the watch's own draw time is not visible to the app).
            perf.record("tile.tap", System.currentTimeMillis() - t0, view.state != null && view.error == null)
            built
        }
    }

    /** Queues the stored taps for SendWorker and waits (briefly) until WorkManager has them. */
    private suspend fun queueSend() {
        try {
            withTimeoutOrNull(QUEUE_WAIT_MS) { SendWorker.enqueue(this@ThermoTileService).result.await() }
        } catch (e: Exception) {
            // Without WorkManager the tap would sit unsent: say so instead of drawing it as done.
            Log.e("ThermoTile", "could not queue send", e)
            TapStore.setError(this, "Not sent: ${e.javaClass.simpleName}")
        }
    }

    @Suppress("OVERRIDE_DEPRECATION") // the replacement (recent interaction events) is batched, not live
    override fun onTileEnterEvent(requestParams: EventBuilders.TileEnterEvent) {
        // Swiping to the tile shows a fresh indoor temperature if the last read is old.
        PerfLog.get(this).record("tile.enter", 0, true)
        if (!fresh()) redraw(this)
    }

    override fun onTileResourcesRequest(requestParams: RequestBuilders.ResourcesRequest): ListenableFuture<ResourceBuilders.Resources> {
        val res = ResourceBuilders.Resources.Builder().setVersion(RES_VERSION)
        for ((mode, drawable) in ICONS) {
            res.addIdToImageMapping(
                mode.id,
                ResourceBuilders.ImageResource.Builder()
                    .setAndroidResourceByResId(ResourceBuilders.AndroidImageResourceByResId.Builder().setResourceId(drawable).build())
                    .build(),
            )
        }
        return Futures.immediateFuture(res.build())
    }

    /**
     * What to draw: the latest state (maybe cached) and an error to show, if any. [queued]: this
     * draw is a tap that still has to go to HA.
     */
    private data class View(val state: ThermoState?, val error: String?, val queued: Boolean = false)

    /** Applies a tap to [base] locally and stores it for SendWorker. Returns what to draw now. */
    private fun tap(clicked: String, base: ThermoState): View {
        synchronized(tapLock) { return tapLocked(clicked, base) }
    }

    private fun tapLocked(clicked: String, base: ThermoState): View {
        val mode = Mode.byId(clicked)
        val now = System.currentTimeMillis()
        val change: (Pending) -> Pending
        when {
            mode == Mode.FAN -> {
                val on = !Thermo.fanOn(base)
                change = { it.copy(fan = on, tappedAt = now) }
                fanWanted = on
                fanWantedAt = now
                cached = Thermo.withFan(base, on)
            }
            mode != null -> {
                // Heat / Cool / Off put the fan back to Auto: that undoes an earlier fan tap.
                change = { it.copy(mode = mode, fan = null, tappedAt = now) }
                fanWanted = null
                modeWanted = mode
                modeWantedAt = now
                cached = Thermo.withMode(base, mode)
            }
            clicked == ID_HEATER -> {
                val on = base.heaterOn ?: return View(base, "Can't reach heater")
                change = { it.copy(heater = !on, tappedAt = now) }
                heaterWanted = !on
                heaterWantedAt = now
                cached = base.copy(heaterOn = !on)
            }
            else -> {
                val next = Thermo.stepped(base, if (clicked == ID_UP) 1 else -1) ?: return View(base, "Can't reach HA")
                if (next == base.target) return View(base, null) // at the limit
                change = { it.copy(target = next, tappedAt = now) }
                cached = base.copy(target = next)
            }
        }
        TapStore.update(this, change)
        TapStore.setError(this, null) // a new tap replaces an old "not sent"
        return View(cached, null, queued = true)
    }

    /** Re-reads HA. Taps not yet sent stay drawn the way they were tapped. */
    private suspend fun refresh(): View {
        var error = TapStore.takeError(this)
        val pending = TapStore.pending(this)
        if (!pending.isEmpty) {
            if (System.currentTimeMillis() - pending.tappedAt > Send.STUCK_MS) {
                // No sender ever took these (SendWorker gives up well before this): drop them, say so.
                TapStore.remove(this, pending)
                PerfLog.get(this).record("tile.send.dropped", 0, true)
                error = error ?: Send.notSentLine(pending, "never sent")
            } else {
                queueSend() // in case the queued send was lost; one that finds nothing pending is a no-op
            }
        }
        try {
            cached = withPending(fetch())
        } catch (e: IOException) {
            if (error == null) error = Send.reason(e)
        }
        if (error == null) {
            // A heater tap HA may not show yet is drawn as tapped; after that, say if the controller undid it.
            val wanted = heaterWanted.takeIf { System.currentTimeMillis() - heaterWantedAt in HEATER_SETTLE_MS until HEATER_CHECK_MS }
            error = cached?.let { Thermo.heaterRefused(it, wanted) }
        }
        return View(cached, error)
    }

    private fun fresh() = System.currentTimeMillis() - fetchedAt < STALE_MS

    private suspend fun fetch(): ThermoState {
        val json = try {
            client.getStates(ENTITIES.map { (id, keys) -> Want(id, keys) })
        } catch (e: HaHttpException) {
            if (e.code == 401) throw e
            fetchEach() // e.g. an HA that will not render templates for this token
        } catch (e: JSONException) {
            fetchEach()
        }
        val state = try {
            Thermo.parse(json[0]!!, json[1], json[2], json[3], json[4])
        } catch (e: JSONException) {
            throw IOException("bad reply from HA", e)
        }
        fetchedAt = System.currentTimeMillis()
        return state
    }

    /** The old way, one GET per entity; only the target is required. */
    private suspend fun fetchEach(): List<String?> = coroutineScope {
        val target = async { client.getState(ENTITIES[0].first) }
        val rest = ENTITIES.drop(1).map { (id, _) -> async { runCatching { client.getState(id) }.getOrNull() } }
        listOf(target.await()) + rest.map { it.await() }
    }

    private fun tile(view: View): TileBuilders.Tile =
        TileBuilders.Tile.Builder()
            .setResourcesVersion(RES_VERSION)
            .setFreshnessIntervalMillis(FRESHNESS_MS)
            .setTileTimeline(TimelineBuilders.Timeline.fromLayoutElement(layout(view)))
            .build()

    private fun layout(view: View): LayoutElementBuilders.LayoutElement {
        val s = view.state
        val targetText = s?.target?.let { "$it°" } ?: "--"
        val targetColor = when (s?.action) { "heating" -> HEAT; "cooling" -> COOL; else -> WHITE }

        val controls = Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(button(ID_DOWN, "−", enabled = s?.target?.let { it > s.min } ?: true))
            .addContent(
                Box.Builder().setWidth(dp(86f)).setHeight(wrap())
                    .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                    .addContent(text(targetText, 44f, targetColor, bold = true))
                    .build(),
            )
            .addContent(button(ID_UP, "+", enabled = s?.target?.let { it < s.max } ?: true))
            .build()

        // An error first; else, while taps are on their way, say so (a tap that never shows
        // "Sending" did not reach the tile); else the schedule.
        val bottom = view.error ?: Send.sendingLine(TapStore.pending(this)) ?: s?.let { Thermo.scheduleLine(it) } ?: ""
        val content = Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(modeRow(s?.let { Thermo.activeMode(it) }, s?.let { Thermo.fanOn(it) } == true))
            .addContent(spacer(4f))
            .addContent(controls)
            .addContent(spacer(6f))
            .addContent(text(s?.let { Thermo.indoorLine(it) } ?: "Inside --", 14f, WHITE))
            .addContent(spacer(2f))
            .addContent(text(bottom, 12f, if (view.error != null) AMBER else DIM, maxLines = 2))
            .addContent(spacer(6f))
            .addContent(heaterButton(s?.heaterOn))
            .build()

        // Tapping anywhere outside the buttons re-reads HA.
        return Box.Builder()
            .setWidth(expand()).setHeight(expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(ModifiersBuilders.Modifiers.Builder().setClickable(load(ID_REFRESH)).build())
            .addContent(content)
            .build()
    }

    private fun load(id: String) = ModifiersBuilders.Clickable.Builder()
        .setId(id)
        .setOnClick(ActionBuilders.LoadAction.Builder().build())
        .build()

    private fun button(id: String, label: String, enabled: Boolean): LayoutElementBuilders.LayoutElement {
        val mods = ModifiersBuilders.Modifiers.Builder()
            .setBackground(
                ModifiersBuilders.Background.Builder()
                    .setColor(argb(if (enabled) BUTTON else BUTTON_OFF))
                    .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(BUTTON_DP / 2)).build())
                    .build(),
            )
            .setClickable(load(id))
            .setSemantics(ModifiersBuilders.Semantics.Builder().setContentDescription(if (id == ID_UP) "Warmer" else "Cooler").build())
            .build()
        return Box.Builder()
            .setWidth(dp(BUTTON_DP)).setHeight(dp(BUTTON_DP))
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(mods)
            .addContent(text(label, 30f, if (enabled) WHITE else DIM, bold = true))
            .build()
    }

    /** Heat / Cool / Off, the lit one being the Trane's mode now, and Fan, lit while the blower is On. */
    private fun modeRow(active: Mode?, fanOn: Boolean): LayoutElementBuilders.LayoutElement {
        // Round screen: the top row must fit the chord. 28 dp on the Pixel Watch 5 (213 dp), less if smaller.
        val size = if (screenDp >= 200) 28f else 24f
        val row = Row.Builder().setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
        Mode.entries.forEachIndexed { i, mode ->
            if (i > 0) row.addContent(LayoutElementBuilders.Spacer.Builder().setWidth(dp(MODE_GAP_DP)).setHeight(dp(1f)).build())
            row.addContent(modeButton(mode, if (mode == Mode.FAN) fanOn else mode == active, size))
        }
        return row.build()
    }

    private fun modeButton(mode: Mode, on: Boolean, size: Float): LayoutElementBuilders.LayoutElement {
        val mods = ModifiersBuilders.Modifiers.Builder()
            .setBackground(
                ModifiersBuilders.Background.Builder()
                    .setColor(argb(if (on) MODE_ON.getValue(mode) else BUTTON))
                    .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(size / 2)).build())
                    .build(),
            )
            .setClickable(load(mode.id))
            .setSemantics(
                ModifiersBuilders.Semantics.Builder()
                    .setContentDescription(if (mode != Mode.FAN) mode.label else if (on) "Fan back to auto" else "Fan on")
                    .build(),
            )
            .build()
        val icon = LayoutElementBuilders.Image.Builder()
            .setResourceId(mode.id)
            .setWidth(dp(size * 0.64f)).setHeight(dp(size * 0.64f))
            .setColorFilter(LayoutElementBuilders.ColorFilter.Builder().setTint(argb(if (on) WHITE else DIM)).build())
            .build()
        return Box.Builder()
            .setWidth(dp(size)).setHeight(dp(size))
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(mods)
            .addContent(icon)
            .build()
    }

    /** A pill that switches the oil heater; orange while it is on. */
    private fun heaterButton(on: Boolean?): LayoutElementBuilders.LayoutElement {
        val mods = ModifiersBuilders.Modifiers.Builder()
            .setBackground(
                ModifiersBuilders.Background.Builder()
                    .setColor(argb(if (on == true) HEATER_ON else BUTTON))
                    .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(PILL_H_DP / 2)).build())
                    .build(),
            )
            .setClickable(load(ID_HEATER))
            .setSemantics(
                ModifiersBuilders.Semantics.Builder()
                    .setContentDescription(if (on == true) "Turn oil heater off" else "Turn oil heater on").build(),
            )
            .build()
        return Box.Builder()
            .setWidth(dp(PILL_W_DP)).setHeight(dp(PILL_H_DP))
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(mods)
            .addContent(text(Thermo.heaterLabel(on), 14f, if (on == null) DIM else WHITE, bold = on == true))
            .build()
    }

    private fun spacer(h: Float) = LayoutElementBuilders.Spacer.Builder().setHeight(dp(h)).setWidth(dp(1f)).build()

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false, maxLines: Int = 1) = Text.Builder()
        .setText(s)
        .setMaxLines(maxLines)
        .setMultilineAlignment(LayoutElementBuilders.TEXT_ALIGN_CENTER)
        .setFontStyle(
            FontStyle.Builder()
                .setSize(sp(size))
                .setColor(argb(color))
                .apply { if (bold) setWeight(LayoutElementBuilders.FONT_WEIGHT_BOLD) }
                .build(),
        )
        .build()

    internal companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val lock = Mutex()
        val client = HaClient(
            BuildConfig.HA_URLS.split(',').map { it.trim() }.filter { it.isNotEmpty() }, BuildConfig.HA_TOKEN,
            // appContext is set by the tile's onCreate or SendWorker before any call; the client itself is built at class load.
            perf = PerfSink { m, ms, ok -> appContext?.let { PerfLog.get(it).record(m, ms, ok) } },
        )
        @Volatile var cached: ThermoState? = null
        @Volatile var fetchedAt = 0L
        // The last heater tap: what it asked for and when, to say so if the controller undid it.
        @Volatile var heaterWanted: Boolean? = null
        @Volatile var heaterWantedAt = 0L

        // Taps not yet sent to HA are in TapStore (on disk); this orders a tap's read-step-store.
        val tapLock = Any()
        // The last mode tap, drawn as tapped until HA has had time to show it.
        @Volatile var modeWanted: Mode? = null
        @Volatile var modeWantedAt = 0L
        // The last fan tap (true = On), drawn as tapped until HA has had time to show it.
        @Volatile var fanWanted: Boolean? = null
        @Volatile var fanWantedAt = 0L
        @Volatile var screenDp = 213
        @Volatile var appContext: Context? = null
        private var followUpJob: Job? = null

        /** Each entity the tile reads, and the attributes it uses (in Thermo.parse's order). */
        val ENTITIES = listOf(
            BuildConfig.TARGET_ENTITY to listOf("min", "max", "step"),
            BuildConfig.CLIMATE_ENTITY to listOf("current_temperature", "hvac_action", "fan_mode"),
            BuildConfig.SCHEDULE_ENTITY to listOf("next_step_target", "next_step_time", "next_target", "next_time"),
            BuildConfig.HEATER_ENTITY to emptyList(),
            BuildConfig.HEATER_STATUS_ENTITY to listOf("reason"),
        )

        /** Asks the tile host for a redraw. */
        fun redraw(ctx: Context) = getUpdater(ctx).requestUpdate(ThermoTileService::class.java)

        /**
         * After a send went through: AppDaemon rewrites the schedule sensor a moment after the
         * target changes, and may switch the heater straight back off (overnight, cool mode), so
         * redraw a moment later to show what stuck. Best effort: lost if the process dies first.
         */
        fun followUp(ctx: Context) {
            followUpJob?.cancel()
            followUpJob = scope.launch {
                delay(FOLLOW_UP_MS)
                fetchedAt = 0L
                redraw(ctx)
            }
        }

        /** [s] as HA reported it, with taps not yet sent (or not yet showing in HA) drawn as tapped. */
        fun withPending(s: ThermoState): ThermoState = synchronized(tapLock) {
            var r = s
            val pending = appContext?.let { TapStore.pending(it) } ?: Pending()
            pending.target?.let { r = r.copy(target = it) }
            val heater = pending.heater
                ?: heaterWanted.takeIf { System.currentTimeMillis() - heaterWantedAt < HEATER_SETTLE_MS }
            heater?.let { r = r.copy(heaterOn = it) }
            // AppDaemon and the Trane's cloud take a few seconds to show a mode change.
            val mode = pending.mode ?: modeWanted.takeIf { System.currentTimeMillis() - modeWantedAt < MODE_SETTLE_MS }
            mode?.let { r = Thermo.withMode(r, it) }
            val fan = pending.fan ?: fanWanted.takeIf { System.currentTimeMillis() - fanWantedAt < MODE_SETTLE_MS }
            fan?.let { r = Thermo.withFan(r, it) }
            r
        }

        const val ID_UP = "up"
        const val ID_DOWN = "down"
        const val ID_REFRESH = "refresh"
        const val ID_HEATER = "heater"
        const val RES_VERSION = "2"
        val ICONS = mapOf(
            Mode.HEAT to R.drawable.ic_mode_heat,
            Mode.COOL to R.drawable.ic_mode_cool,
            Mode.OFF to R.drawable.ic_mode_off,
            Mode.FAN to R.drawable.ic_mode_fan,
        )
        /** Lit colour of each mode button. */
        val MODE_ON = mapOf(
            Mode.HEAT to 0xFFC2410C.toInt(),
            Mode.COOL to 0xFF0277BD.toInt(),
            Mode.OFF to 0xFF5F6B76.toInt(),
            Mode.FAN to 0xFF00897B.toInt(),
        )
        const val FRESHNESS_MS = 10 * 60_000L
        const val STALE_MS = 60_000L
        const val BUTTON_DP = 48f
        const val PILL_W_DP = 112f
        const val PILL_H_DP = 32f
        const val HEATER_CHECK_MS = 2 * 60_000L
        /** After a heater switch, HA's plug state may lag; until then trust the tap. */
        const val HEATER_SETTLE_MS = 3_000L
        /** How long a tap waits for WorkManager to store its send before redrawing anyway. */
        const val QUEUE_WAIT_MS = 2_000L
        const val FOLLOW_UP_MS = 4_000L
        const val MODE_SETTLE_MS = 30_000L
        const val MODE_GAP_DP = 6f

        const val WHITE = 0xFFFFFFFF.toInt()
        const val DIM = 0xFFB0B0B0.toInt()
        const val AMBER = 0xFFFFC107.toInt()
        const val HEAT = 0xFFFF8A50.toInt()
        const val COOL = 0xFF4FC3F7.toInt()
        const val BUTTON = 0xFF333B44.toInt()
        const val BUTTON_OFF = 0xFF1C1C1C.toInt()
        const val HEATER_ON = 0xFFC2410C.toInt()
    }
}
