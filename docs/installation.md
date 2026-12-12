# Installation

This page covers installing the current release APK, building/installing the debug APK, and running unit tests. The app connects to a Barrier server and reaches `CONNECTED`, but input injection is limited to discrete gestures and clipboard-based text. Read [Status and limitations](limitations.md) first.

The current public release is 0.1.3, published on GitHub: [GitHub release](https://github.com/cpendlebury/barrier-android-client/releases/tag/0.1.3).

## Release APK — 0.1.3

- Release version: `0.1.3` (`versionCode` 5)
- APK: [`barrier-android-0.1.3.apk`](https://github.com/cpendlebury/barrier-android-client/releases/download/0.1.3/barrier-android-0.1.3.apk)
- SHA-256: `a5e3352b12c95878f127317982007a7e20c671cd3fc88ac250602c95111998e6`

Install the release APK directly on the Android device:

1. Open the browser on your Android device and download [`barrier-android-0.1.3.apk`](https://github.com/cpendlebury/barrier-android-client/releases/download/0.1.3/barrier-android-0.1.3.apk).
2. When the download completes, open the notification shade or Downloads and tap the APK, then confirm installation.
3. If Android prompts, allow installing unknown apps from the browser; on Android 11+ you may need to grant that permission.

## Requirements

- JDK 17 or newer. The project is compiled for Java 11 (`sourceCompatibility` / `jvmTarget`) and has been built with JDK 21.
- Android SDK platform 35 (`compileSdk` 35). Set `ANDROID_HOME` or `ANDROID_SDK_ROOT` to the SDK, or put an `sdk.dir` line in `local.properties` (that file is machine-local and is not part of the project contract).
- Network access for the first build, so the Gradle wrapper (8.11.1) and dependencies can be downloaded.

Do not pass `--offline` unless you already know every dependency is in the local Gradle cache. A fresh clone will fail offline.

Android Gradle Plugin 8.9.0 and Kotlin 2.0.21 come from `gradle/libs.versions.toml`. You do not install them separately.

## Build

```bash
git clone https://github.com/cpendlebury/barrier-android-client.git
cd barrier-android-client
./gradlew :app:assembleDebug
```

Debug APK:

```text
app/build/outputs/apk/debug/app-debug.apk
```

Release packaging (`:app:assembleRelease`) uses the release signing config when the release keystore is present; otherwise it produces an unsigned release build, which is what F-Droid builds. The official distribution APK is the GitHub release asset described above. Minify is off.

## Install on a device

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The launcher label is **BarrierAndroid**. The application id is `com.crrpendlebury.barrierandroid`.

Declared `minSdk` is 22 (Android 5.1), but the app needs Android 7.0 (API 24) at least, because the pointer and scroll paths call `dispatchGesture`, which is API 24. On Android 5.1 and 6.x the first click or scroll is expected to fail. Those releases are not tested. Held drag needs Android 8.0 (API 26); on Android 7.x, drag does nothing and a press is a tap (see [troubleshooting](troubleshooting.md#hold-and-drag-does-nothing)). A future release may raise `minSdk` to 24 to match what the code needs.

Tested on:

- Google Pixel 8a, GrapheneOS, Android 17 (build 2026100201). Primary device.
- Google Nexus 4 (mako), LineageOS 14.1, Android 7.1.2 (API 25). Connection, cursor, clicks, and scrolling were checked. The navigation bar buttons and held drag do not work on this phone (see [troubleshooting](troubleshooting.md#the-navigation-bar-buttons-cannot-be-reached)).

The manifest declares the foreground-service subtype that Android 14 requires. See [limitations](limitations.md).

### Pixel 8a with GrapheneOS

The primary test device is a Google Pixel 8a running GrapheneOS on Android 17 (build 2026100201). Notes for that setup:

- Install the APK the same way as on stock Android: open it from the browser's download, and allow installs from that browser when asked.
- The accessibility toggle and the Barrier keyboard are set in the normal Settings screens. If the accessibility toggle is greyed out, use the restricted-settings steps in [troubleshooting](troubleshooting.md#app-was-denied-access-android-13).
- Battery optimization: the app asks to be exempted on resume. Allow it if you want the session to survive long idle periods.
- Screen wake, screenshots, lock screen, and the shade and quick-settings shortcuts were confirmed on this device. Other GrapheneOS or Pixel models have not been tested.

## Tests

```bash
./gradlew :app:testDebugUnitTest
```

That runs the JVM unit tests only. There are no instrumented tests that talk to a Barrier server or an accessibility service. Expected result with the current tree: 49 tests, 0 failures.

## Names you will see

| Name | Value | Meaning |
|------|--------|---------|
| Launcher label | BarrierAndroid | `app_name` in `strings.xml` |
| Application id | `com.crrpendlebury.barrierandroid` | Install id |
| Gradle project name | BarrierAndroid | Set in `settings.gradle.kts`. Informational only; not the app id or label |
