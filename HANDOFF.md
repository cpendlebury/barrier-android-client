# Android Barrier Client — Handoff

## Project

- **Path**: `/home/chris/bin/opencodeexperiments/barrierandroid`
- **Goal**: an Android phone as a secondary screen for a computer running the Barrier server. The computer owns the keyboard and mouse; the phone takes input from it. Clipboard is shared in both directions. Video is out of scope.
- **Repository**: `github.com/cpendlebury/barrier-android-client` (branch `master`).
- **Documentation**: `README.md`, and `docs/` (usage, limitations, architecture, configuration, troubleshooting, installation, protocol reference). `docs/limitations.md` is the source of truth for what works and what doesn't.
- **Working plan** (outside the repo): `/home/chris/.opencode/plan/barrier-android-client.md`. Its phase notes are partly out of date; the repository docs take precedence.

## Current state (2026-12-02)

- **Release 0.1.4** is published: tag `0.1.4` (moved once, after the minSdk 24 commit), `versionCode` 6, `minSdk` 24, signed APK SHA-256 `0890d0474cf88ccb1c844b2149a2d9f63f426702b320f67f58d3b12e6567b986`. The first 0.1.4 APK (`minSdk` 22, SHA-256 `c52ce6c8…bdcd20`) was replaced in place. Anyone who downloaded it before the replacement has the old file, and its checksum no longer matches the published one. Release notes are on the GitHub release page. The previous release was 0.1.3 (`versionCode` 5, SHA-256 `a5e3352b12c95878f127317982007a7e20c671cd3fc88ac250602c95111998e6`). 0.1.2 was `versionCode` 4, SHA-256 `89ee1157…cb0`.
- **0.1.4 changes**: gestures use only APIs that exist on Android 7 (`buildGesture` guards `setDisplayId`, and held drags fall back to a tap on API 24 and 25); the connection form scrolls; the cursor overlay is a 28 dp window moved with `updateViewLayout`, with coalesced moves; the screen size sent in `DINF` and used for scroll clamps is `getRealMetrics`, which includes the navigation bar.
- **Confirmed on device for 0.1.4**: Nexus 4 (LineageOS 14.1, Android 7.1.2): no crash on click or scroll; cursor responsive; navigation bar buttons reachable. Pixel 8a (Android 17): no obvious regressions.
- **Tested devices**: Google Pixel 8a, GrapheneOS, Android 17 (build 2026100201), the primary device. Google Nexus 4 (mako), LineageOS 14.1, Android 7.1.2 (API 25), second device: connects, cursor, clicks, scrolling, and the navigation bar work as of 0.1.4. Held drag does nothing on this phone (documented as a limitation).
- **Confirmed on device** (0.1.2 session): cursor overlay follows the host pointer; left click; right click and the back button go back; wheel scrolls in both directions; host input wakes the screen; Print Screen and Meta+Ctrl+S screenshot; Meta+L lock; Meta+H Home; Alt+Tab and Meta+Tab recents; Meta+S quick settings; Meta+N notification shade. Earlier sessions confirmed the handshake over TLS with fingerprint pinning, clipboard copy and paste chords, and keystrokes through the Barrier keyboard.
- **Not yet validated on device**: horizontal wheel scroll; Ctrl+L, Ctrl+PageDown, and Alt+Left in a browser with a focused field; reconnect after a server drop; screensaver hide; wake on any other device or ROM.
- **Changes in 0.1.3** (not yet confirmed on device): wheel scroll is 20% of the display height per notch (was a fixed 200 px; 40% scrolled a full page); Ctrl+C, Ctrl+X, and Ctrl+V act on an editable field only, and otherwise reach the app as keys (so Termux gets `^C`); Ctrl+Shift+V pastes into any focused input; Page Up and Page Down scroll one page when no editable field has accessibility focus. The first choice is `ACTION_SCROLL_FORWARD`/`BACKWARD` on the deepest scrollable view under the cursor. The fallback is a 300 ms swipe over 40% of the display height. An 80% swipe at 100 ms flung to the end of the list. Requested by user feedback from a Galaxy S23 tester, who could not be asked to retest.
- **Known gaps** (see `docs/limitations.md`): no real system pointer, so taps, drags, and scrolls are accessibility gestures; scroll is a share of the screen per notch; the forward button is declined (no public API); Meta alone, Meta+A, and Meta+/ are unmapped; keystrokes need the Barrier keyboard; wake uses a deprecated flag; the stock Files app does not open folders from a tap on the test device.

## Build, test, release

```bash
# Debug build and unit tests (offline works on this machine)
./gradlew :app:testDebugUnitTest :app:assembleDebug --offline

# Release APK, lint excluded because lint-gradle is not cached offline
./gradlew :app:assembleRelease --offline -x lintVitalRelease -x lintVitalAnalyzeRelease -x lintVitalReportRelease
```

- Unit tests: 49, all passing. `PacketCodecTest` 18, `BarrierClientTest` 12, `BarrierServerTrustManagerTest` 7, `HostShortcutsTest` 8, `BarrierKeyMapTest` 4.
- Signing: release builds use the keystore at `/home/chris/Android/keystore/barrier-release.jks` (alias `barrier`), which lives outside the repo. The keystore password is read from the Gradle property `barrierReleaseStorePassword` in `~/.gradle/gradle.properties`, never from a tracked file. Without the keystore or the property, the release build is unsigned, which is what F-Droid expects.
- **Never commit secrets.** Keystores, passwords, and `gradle.properties` or `local.properties` files stay out of git. The check in step 5 must pass before any push. A password was committed in the 0.1.0 history and was scrubbed from every ref after 0.1.3, which changed the commit IDs of `master` and the tags.
- Check the signer with `apksigner verify --print-certs`. It should show `CN=BarrierAndroid`.

### Cutting a release

1. Bump `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Update the 0.1.x references in `README.md`, `docs/installation.md` (APK link, SHA-256, `versionCode`), and `docs/limitations.md` (version line).
3. Add `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`.
4. Build the release APK, copy it to `/tmp/opencode/barrier-android-<version>.apk`, and record its SHA-256.
5. Secret check. Each command must print nothing. Stop and fix if any prints a line:
   ```bash
   git ls-files | grep -E '\.(jks|keystore|p12)$|(^|/)local\.properties$'
   git grep -nE '(storePassword|keyPassword|Password)[[:space:]]*=[[:space:]]*"' HEAD
   git diff --cached | grep -nE 'Password[[:space:]]*='
   ```
   The third command runs against the staged release diff, before the commit.
6. Commit ("Release: <version>"), tag `<version>` with an annotated tag, push `master` and the tag.
7. `gh release create <version> <apk> --repo cpendlebury/barrier-android-client --title "Barrier Android Client <version>" --notes-file <notes>`, then confirm the asset digest matches the docs.

## Architecture in one paragraph

`MainActivity` is the connection form and the input router. `BarrierForegroundService` owns the `BarrierClient`, the notification, the wake locks, and the network callback. `BarrierClient` (in `protocol/`) runs the Barrier handshake, keepalive, and reconnect, and emits input events. Pointer, button, wheel, and global-action injection go through `accessibility/BarrierAccessibilityService`. Keystrokes go through `ime/BarrierIME`, selected by `ImeSwitcher`. Host shortcut chords are matched by `ime/HostShortcuts` (pure Kotlin, tested). The debug log sink is `BarrierAccessibilityService.log`, which writes `barrier_debug.log` only while Debug logging is on. `docs/architecture.md` has the full flow.

## Protocol facts this client relies on (Barrier 2.4.0, protocol 1.6)

- Frame: u32 big-endian length, then a payload with a 4-character command. The greeting is the 7-character `Barrier` followed by version fields.
- Handshake: server `Hello` → client `HelloBack` → server `QINF` → client `DINF` → server `CIAK` and `DSOP` → `CONNECTED`. The client does not send `Hello` first.
- Keepalive: `CALV` every 3 s. Nine seconds of silence closes the transport. `HART` can change the interval.
- Mouse buttons (`DMDN`/`DMUP`, one unsigned byte): 1 left, 2 middle, 3 right, 4 and 5 extra (back and forward). Source: Barrier `ButtonTypes`.
- Wheel (`DMWM`) and relative move (`DMRM`): signed 16-bit deltas (`%2i`). +120 is wheel forward. Use `readSInt16`, not `readInt16`.
- Modifier mask bits: Shift `0x1`, Control `0x2`, Alt `0x4`, Meta `0x8`, Super `0x10`. Print Screen is key id `0xEF61`, and Escape is `0xEF1B`. Source: Barrier `KeyTypes.h` (keysym minus `0x1000`).
- Key packets: `DKDN`, `DKRP`, `DKUP`. Key ids are Barrier ids, not Android key codes.
- Clipboard: `CCLP` (grab) → `DCLP` (reply); server `DCLP` (push) is stored in the device clipboard, not typed.
- Options: `CLPS` and `HART` are applied. `SSVR` is stored only. `MDLT` is not read.
- TLS: the server's self-signed certificate is pinned by SHA-256 fingerprint, trust on first use (Barrier `ENCRYPTED_AUTHENTICATED`). Hostname verification is off.

## Gotchas

- **Unsigned vs signed reads.** `readInt16` is unsigned. Signed Barrier fields must use `readSInt16`. A regression in this area produced a one-way scroll bug in 0.1.1.
- **`ACQUIRE_CAUSES_WAKEUP` does not combine with `PARTIAL_WAKE_LOCK`.** The screen-wake lock is `SCREEN_BRIGHT_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP` with a 5 s timeout. Both constants are deprecated since API 33.
- **`GestureDescription` durations must be positive.** A zero-length stroke throws `IllegalArgumentException` and kills the process. `TAP_DURATION_MS` is 100 ms.
- **Keep gesture endpoints on screen.** Scroll start points are clamped so both ends stay inside the display.
- **Overlay window gravity** must be `TOP or START`. With the default centre gravity the cursor is drawn off screen.
- **The overlay must not throw.** A failed `addView` is logged and retried on the next event. A rethrow on the main looper kills the app.
- **Public API limits on compileSdk 35.** `AccessibilityService` has `dispatchGesture` and `performGlobalAction` only; there is no `dispatchKeyEvent`, so keystrokes go through the IME. There is no public forward-navigation global action, and no public force-wake API.
- **Kotlin nested classes** need parentheses at construction, e.g. `BarrierPacket.KeepAlivePacket()`.
- **`android.jar` for android-35** lacks `SSLSocketFactory.createSSLSocket`, so TLS uses a plain `SSLSocket` with a fingerprint-pinning trust manager.
- **`androidx.appcompat` is not cached.** Do not depend on it, or build online.
- **The debug log is gated.** Every writer goes through `BarrierAccessibilityService.log`. Unchecking Debug logging deletes the file.

## Open work

1. Validate on device: horizontal wheel scroll; app shortcuts in a browser with a focused field; reconnect after a server drop; screensaver hide.
2. Wake: if `SCREEN_BRIGHT_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP` stops working on a future Android release, the replacement is an activity using `setTurnScreenOn` launched from a full-screen-intent notification.
3. Forward button: needs real input injection (a hidden `InputManager` route with system privileges). Not planned until a route is confirmed.
4. Plaintext TLS toggle in the UI. The transport supports plaintext; the UI always passes `useTls = true`.
5. F-Droid: the recipe `metadata/com.crrpendlebury.barrierandroid.yml` still targets 0.1.1. The earlier submission (`fdroid/fdroiddata!58615`) was closed by the reviewer because the template was not followed and the app did not meet the three-month maintenance expectation. Resubmit only when the app has a maintenance history and the MR follows the template.
6. Phone screenshots for F-Droid and the store listing.
7. Navigation bar on Android 7.x: closed in 0.1.4. The screen size comes from `getRealMetrics` (`BarrierAccessibilityService.realDisplayMetrics`), and the Nexus 4 confirmed the bottom buttons work.
8. Held drag before API 26: no working path. The stroke-chaining API is API 26, so this needs a different injection approach or an accepted limitation.
9. `minSdk` is 24, set in 0.1.4 (since `dispatchGesture` needs API 24). The F-Droid recipe does not declare `minSdk`, so it needs no change.
