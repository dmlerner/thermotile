# ThermoTile

A Wear OS **tile** for Alex's Pixel Watch that sets the house target temperature in Home Assistant.
Built 2026-11-13 for magic-todo task `xzja` ("Make app for wearos that lets me control target temp
home assistant. Oh widget actually.").

```
   (🔥)(❄)(⏻)(fan)
   (−)   72°   (+)
   Inside 72° · heating
   Hold until 10:30pm
     [ Heater off ]
```

- **− / +** set `input_number.target_temperature` one step (1°F, range 60-80 from the helper).
  That is the number the AppDaemon thermostat controller works toward, and the controller treats a
  change as a **manual hold until the next schedule step**, same as changing it on the HA dashboard.
  The tile does not write the Trane's setpoint (`climate.thermostat_1_nativezone`) directly: the
  controller owns that and parks it above/below the target on purpose (see
  `~/homeassistant/THERMOSTAT_SETPOINT_BAND.md`).
- The big number is orange while heating, blue while cooling.
- Line 2: indoor temperature from the Trane and what it is doing.
- Line 3: the hold from `sensor.temp_schedule_status` ("Hold until 10:30pm"), or the next step
  ("Next 70° at 10:30pm", or "Next 73° when up" overnight: the sensor's `next_step_*`, which counts
  the presence-gated morning; plain `next_*` skips it and read 10:30pm all day). Errors show here in amber.
- **Heater on / off** (added 2026-11-15, task `n14z`) switches the living-room oil heater plug
  `switch.oil_heater` (`switch.turn_on` / `turn_off`); the pill is orange while it is on. AppDaemon
  `oil_heater` treats that as switching it by hand: it leaves the plug alone for 2 h unless a hard
  rule says off (overnight after 22:30, cool mode, AC running, vacation). If it switches it straight
  back, the line above the pill says why for 2 min, from `sensor.oil_heater_controller`'s `reason`
  ("Heater off: overnight (after 22:30)"). Screenshot: `docs/tile-heater.png`.
- **Heat / Cool / Off / Fan only** (added 2026-11-19, task `msrm`: "needs a button to turn on fan only
  mode … give me all the buttons I have on my Pixel 8 home screen"). The phone's home-screen thermostat
  buttons are HTTP Shortcuts hitting HA webhooks (`~/homeassistant/webhook_urls.txt`, `automations/hvac.yaml`);
  the ones in use (HA trigger history, Nov 2026) are Temp + / − (already the tile's − / +), Heat, Cool and
  Off, which run `script.thermostat_force_heat` / `_force_cool` / `script.thermostat_off`. The tile runs the
  same scripts (`script.turn_on`), plus the new `script.thermostat_fan_only`: controller stop (Trane off,
  controller disabled so it doesn't start heating/cooling again as the house drifts) and Trane `fan_mode`
  On. Heat, Cool and Off now also put the fan back to Auto (`script.thermostat_fan_auto`), so any of them
  ends Fan only; so does 07:00 (controller resume + the "air handler fan auto at 7am" automation).
  The lit button is what the Trane is in: Fan only = mode off + fan On. A tap lights its button at once and
  trusts it for 30 s (Nexia is slow to report). Icons: Material flame / snowflake / power and MDI fan
  (`res/drawable/ic_mode_*.xml`); the HTTP Shortcuts icons on the phone weren't visible from here, so
  these are the closest standard ones. Buttons are 28 dp (24 dp below 200 dp screens). Screenshot:
  `docs/tile-modes.png` (192 dp emulator, live HA) and `docs/tile-modes-watch.png` (the Pixel Watch 5,
  2026-11-20: all four fit, Heat lit while the Trane was heating).
- **Fan is a plain Auto / On toggle** (0.4, 2026-11-25, task `822a`: "should not change the temperature
  or the mode"). The fan button no longer runs `script.thermostat_fan_only`; it runs
  `script.thermostat_fan_on` when the fan is Auto (or Circulate) and `script.thermostat_fan_auto` when it
  is On. Mode, target and the controller are left alone, so fan On while heating keeps heating. The Fan
  button is lit while `fan_mode` is On, independently of the lit Heat / Cool / Off button. Heat, Cool and
  Off still put the fan back to Auto (unchanged), and a mode tap cancels an unsent fan tap. Fan On still
  ends at 07:00 via the "air handler fan auto at 7am" automation. `thermostat_fan_only` stays in HA,
  unused by the tile.
- Tap anywhere else on the tile to re-read HA. It also re-reads when you swipe to it and the last read
  is over a minute old, and every 10 minutes.
- **Taps draw at once** (2026-11-16, task `tjdq` "Thermostat tile is laggy"): + / − and the heater
  pill redraw from the last read without waiting on HA; one background sender posts the last value
  ~0.35 s after a burst of taps, then re-reads 4 s later to show what stuck (the sender is
  `SendWorker` since 0.3, see below). Only when the last read is over a minute old does a
  tap wait for a fresh read first, so it never steps from a stale target. Before this, every tap
  waited for the POST plus five GETs (each a TLS handshake over the watch's Bluetooth link), behind
  any re-read already running.
- **A tap is never dropped silently** (2026-11-23, task `1vw8`): each tap is written to disk
  (`TapStore`) and sent by an expedited WorkManager job (`SendWorker`), not a coroutine in the tile's
  process. That process is "empty" once the tile host has its redraw, and Wear kills empty processes
  all the time, which could drop a tap in the middle of a POST. While a tap is on its way the bottom
  line reads "Sending Cool…". If a tap never shows that, the watch never registered it. Network
  errors and 5xx retry for 2 minutes (10 s, 20 s, 30 s… backoff). After that, or at once on a 4xx,
  the tile shows "Cool not sent: Can't reach HA" in amber and the watch buzzes twice. Tested on the
  watch: a − tap followed straight away by `am crash com.thermotile` still reached HA once the
  process came back (~1 min, with the screen off).
- A read is one `POST /api/template` that returns all five entities (`HaClient.getStates`), falling
  back to one GET each if HA refuses the template.

## How it reaches HA

`HA_URLS` (BuildConfig) lists `http://192.168.0.10:8123` (LAN) then the Nabu Casa remote URL, so it
works at home and away (watch on LTE or bridged through the phone). Whichever answered last is tried
first. LAN has a 1.5 s connect timeout. Successful calls leave the socket open (no `disconnect()`),
so a tap's send reuses the connection the tile's redraw just opened instead of paying a new TCP/TLS
handshake (`../volume-complication/docs/latency.md` rule 4).

The token is a dedicated HA long-lived token named **"thermotile (Pixel Watch tile)"** (created
2026-11-13, 10 years). It lives at `~/.config/thermotile/ha_token` (600) and is baked into the APK at
build time; it is never committed. Revoke it in HA (Profile → Security → Long-lived access tokens) if
the watch is lost. To make a new one, see `tools/mktoken.py`.

Overrides go in `local.properties` (not committed): `ha.tokenFile`, `ha.urls`,
`ha.targetEntity`, `ha.climateEntity`, `ha.scheduleEntity`, `ha.heaterEntity`, `ha.heaterStatusEntity`.

## Build, test, install

```bash
./gradlew :app:testDebugUnitTest          # unit tests (HA client fallback, parsing, clamping)
./gradlew :app:assembleRelease            # app/build/outputs/apk/release/app-release.apk
W=$(adb devices | awk '/WATCHSERIAL0|192.168.0.11/{print $1; exit}')   # watch (connect-watch skill)
adb -s "$W" install -r app/build/outputs/apk/release/app-release.apk
```

Then on the watch: long-press the watch face's tile carousel → **+** → **Thermostat**. Over adb (first install only; never on reinstall; the carousel is Alex's (todo x41j); emulators fine):
`adb -s "$W" shell am broadcast -a com.google.android.wearable.app.DEBUG_SURFACE --es operation add-tile --ecn component com.thermotile/.ThermoTileService`.

Release is signed with `~/.android/debug.keystore` (`gradle.properties`, copied from noisedose).

## Perf log

The app times what it does and keeps it on the watch (`PerfLog.kt`; same format as `../volume-complication`, todo 6sg2).
Recorded, as milliseconds and ok/fail: `ha.<op>.<lan|nabu>.<warm|cold>` per HA attempt (`op` = `get`, `states`,
`set`, `switch`, `script`, `other`; warm = a call to that URL worked in the last 60 s), `tile.tap` (tap request to
answer), `tile.redraw` (redraw request to tile built; fail = error or offline), `tile.enter` (count), `tile.send`
(one SendWorker attempt), `tile.send.dropped` (a tap given up on).

Files: `/sdcard/Android/data/com.thermotile/files/perf/` (`days.tsv` daily counters and ms buckets, 30 days;
`events.tsv` the last 500 events). Read it with `adb -s "$W" pull /sdcard/Android/data/com.thermotile/files/perf/ DIR`;
`../volume-complication/tools/perf.py` (or `./run perf` there) summarises both apps.
