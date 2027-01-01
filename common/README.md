# Watch apps (Pixel Watch, Wear OS)

Each folder is its own Sapling repo with its own README/CLAUDE.md. **New watch apps start from `common/`.**

## common/: shared code

`common/` is an Android library (`com.wearcommon`, own repo) plus the one version catalog and shared tools:

| What | Where |
|---|---|
| `HaClient` (Home Assistant REST: LAN first, then Nabu Casa, last-good first; `getStates` via one template call; `postOnce` for never-repeated commands), `Transport`, `Want`, `MaybeSentException` | `common/src/main/kotlin/com/wearcommon/HaClient.kt` |
| `PerfLog` / `PerfSink` / `Warmth` / `haMetric` (on-watch perf log, pulled with the app's `tools/perf.py`) | `.../PerfLog.kt` |
| Unit tests for both (run with any app's gradlew: `./gradlew :common:testDebugUnitTest`) | `common/src/test/` |
| Plugin and library versions (AGP, Kotlin, tiles, coroutines, work, test libs) | `common/gradle/libs.versions.toml` |
| `mktoken.py`: mint a 10-year HA long-lived token for an app | `common/tools/mktoken.py` |

### Adding common to an app

In the app's `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement.versionCatalogs { create("libs") { from(files("common/gradle/libs.versions.toml")) } }
include(":common")
project(":common").projectDir = file("common")
```

Root `build.gradle.kts`: `plugins { alias(libs.plugins.android.application) apply false; alias(libs.plugins.kotlin.android) apply false; alias(libs.plugins.android.library) apply false }`.
App `build.gradle.kts`: `alias(libs.plugins.android.application)`, `implementation(project(":common"))`, libraries as `libs.*`.
Then `import com.wearcommon.*`, and `HaClient(urls, token, perf = PerfSink { m, ms, ok -> PerfLog.get(ctx).record(m, ms, ok) })`.
This is the same pattern the apps already use for `metatile/tilehost` (a shared module included by `projectDir`, not a
Gradle composite build: it needs no publishing and builds with each app's own SDK settings).
`./gradlew --offline` works once the dependencies are cached.

Not shared: `SendWorker`/`TapStore` look alike in cartile, lightstile and thermotile, but each is tied to that app's
command model (`Cmd`, `Tap`, its tile service), so they stay per app. `volume-complication` keeps its own `HaClient`
(per-call time budgets) on top of the shared transport and perf log.

## Apps

| Folder | What | Uses common |
|---|---|---|
| `cartile` | Tile: EV controls via HA | yes |
| `lightstile` | Tiles: Hue wall-switch buttons, TV 77" via HA | yes |
| `thermotile` | Tile: HA target temperature | yes |
| `volume-complication` | Complication + tile: soundbar volume via HA | PerfLog, transport (own HaClient) |
| `metatile` | One tile that is a grid of buttons opening the other tiles; owns `tilehost` | no |
| `brightnesstile` | Tile: calibrate auto-brightness by hand | no |
| `battery` | Battery percent and time left (complication, tile, app; watch and phone) | no |
| `chargedebug` | Keeps Wireless debugging on while charging | no |
| `dense-face`, `watchface` | Watch faces | no |
| `stopwatch-complication` | Stopwatch complication | no |
| `wearinterval2` | Interval timer (current); `interval-timer`, `wearinterval` retired | no |
| `samples-wear-os` | Google's samples, reference only | no |

Other notes here: `new-watch-setup.md`, `pixel-watch-brightness.md`, `pixel-watch-bottom-pill.md`.

Watch installs: take `flock ~/.local/state/wear-adb/lock` around adb (see the connect-watch skill).
