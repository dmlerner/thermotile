package com.tilehost

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.wear.protolayout.DeviceParametersBuilders
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.StateBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.connection.DefaultTileClient
import androidx.wear.tiles.renderer.TileRenderer
import androidx.wear.tiles.timeline.TilesTimelineCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Shows one of this app's own TileServices full-screen, drawn by the same ProtoLayout renderer the tile carousel
 * uses, so the meta tile (devtools/wear/metatile) can open "the tile" with a LaunchAction.
 *
 * It plays the tile host's part: binds the service (allowed although the service demands BIND_TILE_PROVIDER, because
 * the caller is the same app), asks for the tile, draws it, and on a LoadAction tap asks again with the tapped id.
 * It also listens for the service's own `getUpdater(ctx).requestUpdate(...)` (a package-internal broadcast), honours
 * the freshness interval, and sends tile enter / leave events.
 *
 * Which tile: the `tile` string extra (a TileService class name in this package), else the app's first tile service.
 */
class TileHostActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private val lock = Mutex()
    private lateinit var parent: FrameLayout
    private var client: DefaultTileClient? = null
    private var renderer: TileRenderer? = null
    private var resources: ResourceBuilders.Resources? = null
    private var resourcesVersion: String? = null
    private var visible = false

    private val updateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = request(null)
    }
    private val freshness = Runnable { request(null) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        parent = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(parent, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        bind()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val before = component()
        setIntent(intent)
        if (component() != before) {
            // Another tile of the same app: start over with a clean renderer.
            parent.removeAllViews()
            bind()
            if (visible) request(null)
        }
    }

    private fun bind() {
        val component = component()
        resources = null
        resourcesVersion = null
        if (component == null) {
            Log.e(TAG, "no tile service in $packageName")
            finish()
            return
        }
        client = DefaultTileClient(this, component, scope, Dispatchers.IO)
        // A LoadAction tap: the renderer hands over the state (the tapped id); ask the tile again with it.
        renderer = TileRenderer(this, mainExecutor) { state -> request(state) }
    }

    /** The tile to show: only ever a service of this app. */
    private fun component(): ComponentName? {
        intent.getStringExtra(EXTRA_TILE)?.let { name ->
            return ComponentName(packageName, if (name.startsWith(".")) packageName + name else name)
        }
        val services = packageManager.queryIntentServices(Intent(ACTION_BIND_TILE).setPackage(packageName), 0)
        return services.firstOrNull()?.serviceInfo?.let { ComponentName(it.packageName, it.name) }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        // ContextCompat: the flag-taking registerReceiver only exists from API 33; the compat call is safe from API 30.
        ContextCompat.registerReceiver(this, updateReceiver, IntentFilter(ACTION_REQUEST_TILE_UPDATE), ContextCompat.RECEIVER_NOT_EXPORTED)
        client?.sendOnTileEnterEvent()
        request(null)
    }

    override fun onStop() {
        visible = false
        unregisterReceiver(updateReceiver)
        handler.removeCallbacks(freshness)
        client?.sendOnTileLeaveEvent()
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Asks the service for the tile and draws it. [state] is what a tap produced; anything else (first draw, an
     * update request, freshness) sends an empty state, so a tap is never delivered twice.
     */
    private fun request(state: StateBuilders.State?) {
        val client = client ?: return
        val renderer = renderer ?: return
        scope.launch {
            try {
                lock.withLock {
                    val device = deviceParameters()
                    val tile = client.requestTile(
                        RequestBuilders.TileRequest.Builder()
                            .setCurrentState(state ?: StateBuilders.State.Builder().build())
                            .setDeviceConfiguration(device)
                            .build(),
                    ).await()
                    if (resources == null || tile.resourcesVersion != resourcesVersion) {
                        resources = client.requestTileResourcesAsync(
                            RequestBuilders.ResourcesRequest.Builder()
                                .setVersion(tile.resourcesVersion)
                                .setDeviceConfiguration(device)
                                .build(),
                        ).await()
                        resourcesVersion = tile.resourcesVersion
                    }
                    val timeline = tile.tileTimeline
                    if (timeline != null) {
                        val now = System.currentTimeMillis()
                        val cache = TilesTimelineCache(timeline)
                        val entry = cache.findTileTimelineEntryForTime(now) ?: cache.findClosestTileTimelineEntry(now)
                        val layout: LayoutElementBuilders.Layout? = entry?.layout
                        if (layout != null && this@TileHostActivity.renderer === renderer) {
                            // One renderer for the activity's life: a redraw is diffed into the views, as on the carousel.
                            renderer.inflateAsync(layout, resources!!, parent).await()
                        }
                    }
                    handler.removeCallbacks(freshness)
                    val interval = tile.freshnessIntervalMillis
                    if (visible && interval > 0) handler.postDelayed(freshness, maxOf(interval, MIN_FRESHNESS_MS))
                }
            } catch (e: Exception) {
                Log.e(TAG, "tile request failed", e)
            }
        }
    }

    private fun deviceParameters(): DeviceParametersBuilders.DeviceParameters {
        val config = getResources().configuration
        return DeviceParametersBuilders.DeviceParameters.Builder()
            .setScreenWidthDp(config.screenWidthDp)
            .setScreenHeightDp(config.screenHeightDp)
            .setScreenDensity(getResources().displayMetrics.density)
            .setFontScale(config.fontScale)
            .setScreenShape(
                if (config.isScreenRound) DeviceParametersBuilders.SCREEN_SHAPE_ROUND else DeviceParametersBuilders.SCREEN_SHAPE_RECT,
            )
            .setDevicePlatform(DeviceParametersBuilders.DEVICE_PLATFORM_WEAR_OS)
            .build()
    }

    companion object {
        /** String extra: the TileService class to show (full name, or ".Name" relative to the package). */
        const val EXTRA_TILE = "tile"
        private const val TAG = "TileHost"
        private const val ACTION_BIND_TILE = "androidx.wear.tiles.action.BIND_TILE_PROVIDER"
        /** What `TileService.getUpdater(ctx).requestUpdate(...)` broadcasts inside the app's own package. */
        private const val ACTION_REQUEST_TILE_UPDATE = "androidx.wear.tiles.action.REQUEST_TILE_UPDATE"
        /** The tile carousel also refuses to refresh more often than about once a minute. */
        private const val MIN_FRESHNESS_MS = 60_000L
    }
}
