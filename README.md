# Starchart

A native Android app (Kotlin) that runs entirely on the phone: habit goals with
pace bars and a home-screen widget, plus local location tracking and a
day-by-day map. There is no server, no login and no MCP — nothing about you
leaves the phone. Released as APKs on GitHub releases so it can be installed
via [Obtainium](https://github.com/ImranR98/Obtainium).

The only network use is map tiles (OpenFreeMap, no API key) and the one-time
import below.

## Android app

A placeholder star chart: a few hardcoded goals you can award stars to, plus
the plumbing that actually matters right now — install/launch, notification
permission, an immediate test notification, a "remind me in a minute" scheduled
notification (WorkManager), and a daily reminder toggle.

Since then it has grown a tilt-ball screen overlay, ~1/minute location
tracking into a local SQLite DB, a native day-by-day explorer map (MapLibre on
OpenFreeMap tiles, no API key), and a "Permissions & reliability"
panel that shows every permission the app wants with tap-to-grant rows.
Tracking auto-resumes when the app is opened and, with all-the-time location,
after reboots and updates.

The app is three bottom tabs: **Star chart** (goals), **Map** (explorer) and
**Settings** (map style, permissions, tracking, notification tests,
overlay). Each tab is a Fragment hosted by `MainActivity`.

### Installing via Obtainium

1. In Obtainium: **Add App**, and use this repo's URL:
   `https://github.com/jerome3o/starchart`
2. Obtainium picks the latest GitHub release and installs the attached APK.
   New releases show up in Obtainium as updates.

### Cutting a release

Push a tag like `v0.1.0` (or create a GitHub release with such a tag):

```sh
git tag v0.2.0 && git push origin v0.2.0
```

The `Android Release` workflow builds the APK, names the app version after the
tag, and attaches `starchart-v0.2.0.apk` to a GitHub release. The `Android CI`
workflow also builds the APK on every push touching `android/` as a smoke test.

### Signing

The APK is signed with the keystore committed at
`android/keystore/starchart-release.jks` (passwords in
`android/app/build.gradle.kts`). This is deliberate: Obtainium requires every
release to be signed with the same key, and this key's only job is to let your
phone accept updates for a personal sideloaded app — it guards no data or
accounts. Don't reuse it for anything that matters (e.g. a Play Store app).

### Local build

```sh
cd android && ./gradlew assembleRelease
# APK at android/app/build/outputs/apk/release/app-release.apk
```

Requires an Android SDK (set `sdk.dir` in `android/local.properties`).

## Goals (the actual star chart)

Goals live in `goals.db` on the phone (`GoalsDb.kt`, maths in `GoalsApi.kt`).
Each goal has a name, emoji, a target number of completions per period (14
days by default, or 7), and an optional grace period in hours. Periods are
anchored to Sunday 2020-01-05 in the phone's timezone, and "target by now"
moves smoothly through the day.

- **Star chart tab:** goals with a pace bar, the charge slider to log, undo,
  and add/edit/archive.
- **Widget:** reads a cached snapshot, recomputed on every change and every
  30 minutes so the pace line and period resets keep moving.
- **Nothing is deleted:** undo soft-deletes a completion; archive hides a goal.
- **Backups:** `goals.db`, `locations.db` and the app prefs are excluded from
  Android cloud backup and device transfer, so they stay on this phone only.

## Moving off the old server (one time)

Earlier builds kept goals on a Fly.io server with an MCP endpoint. On the first
launch of a local-only build, `ServerImport.kt`:

1. copies every active goal and its full completion history from
   `starchart.fly.dev` into `goals.db`, if the phone was still linked;
2. revokes the phone's device token on the server and deletes it locally;
3. cancels the old sync jobs and drops the server-set alarms.

If the phone is offline it retries on the next launch. Location history was
always kept on the phone, so there is nothing to import for it. Once the import
has run, the Fly app (and its volume) can be destroyed.

## Gemini on the phone (Android App Functions)

The app exposes [App Functions](https://developer.android.com/ai/appfunctions)
(Android 16+) that on-device agents like Gemini can discover and call —
`BaseStarchartAppFunctionService` (KSP generates the concrete service and
`assets/starchart_app_function_service.xml` from the KDoc):

- `getGoals` — every goal's count, target, pace and days left.
- `openGoalSlider(goalName)` — returns a PendingIntent for the slider card;
  goals are still only logged by finishing the slide.

Caveats: only callers holding `EXECUTE_APP_FUNCTIONS` (a privileged,
system-granted permission) can call them, and Gemini's third-party App
Functions support is a private preview — apps are admitted via Google's
[Early Access Program form](https://forms.gle/GN5ybjQFhzHRCguM7). Check
registration with `adb shell cmd app_function list-app-functions`.
Requires AGP 9.1+ and compileSdk 37 (targetSdk stays 34).
