# Status and limitations

This page states what the app does today, what has been confirmed on a real phone, and what it cannot do. The release notes for each version are on the [GitHub releases page](https://github.com/cpendlebury/barrier-android-client/releases).

## Status

The app is a working Barrier client for Android. It connects to a Barrier server (protocol 1.6, Barrier 2.4.0 and newer) and reaches `CONNECTED`. The phone then acts as a secondary input target for the computer's keyboard and mouse, and the clipboard is shared.

The phone does not show the computer's screen. Video is out of scope.

The app has been tested on two phones:

- A Google Pixel 8a running GrapheneOS on Android 17 (build 2026100201). This is the primary test device.
- A Google Nexus 4 (mako) running LineageOS 14.1, which is Android 7.1.2 (API 25). Connecting, cursor movement, clicks, and scrolling were checked on this phone. The app no longer crashes on the first click. The navigation bar and held drag do not work on this phone (see below).

Behaviour on other phones, other Android versions, and other ROMs is not verified. Screen wake in particular depends on the device.

## Confirmed on a real phone

Confirmed by the maintainer on a Google Pixel 8a running GrapheneOS, over a live Barrier server, in the 0.1.2 testing session unless noted:

- Connection and handshake to a server speaking protocol 1.6 (confirmed in earlier sessions; the TLS path was rewritten after that and exercised on the same connection). Reconnect with backoff is implemented but not separately confirmed on device.
- Mouse movement shows a visible cursor overlay that follows the host pointer.
- Left click; right click and the back side button go back.
- Mouse wheel scrolling in both directions.
- Host input wakes the screen (with the caveats under Screen wake below).
- Host shortcuts: Print Screen and Meta+Ctrl+S (screenshot), Meta+L (lock), Meta+H (Home), Alt+Tab and Meta+Tab (recent apps), Meta+S (quick settings), and Meta+N (notification shade).
- Clipboard: server clipboard is stored on the phone; host Ctrl+C, Ctrl+X, and Ctrl+V work in a focused field (confirmed in the 0.1.0 session).
- Keystrokes reach a focused text field through the Barrier keyboard (IME) when it is enabled and selected (confirmed in earlier sessions).

## Known limitations

### Pointer and gestures

- **There is no real system pointer.** Taps, drags, and scrolls are accessibility gestures (`dispatchGesture`). The framework cannot hold a real button down across calls, so a drag is approximated with a chain of short continuing strokes.
- **Hold and drag need Android 8.0 (API 26).** The chained strokes use `StrokeDescription` with `willContinue` and `continueStroke`, which do not exist before API 26. On Android 7.x a button press is a tap at the press point, and holding the button does not drag. Clicks still work. This was confirmed on the Nexus 4 (Android 7.1.2).
- **The navigation bar buttons cannot be reached on Android 7.x.** On the Nexus 4 the cursor does not reach the three software buttons (Back, Home, and Recents) at the bottom of the screen. The app sends the screen size from `DisplayMetrics.heightPixels`, which on Android 7 leaves out the navigation bar. The server then maps its bottom edge to the top of the bar, so the bar is outside the area it can point at. This explanation comes from reading the code and has not been confirmed on the device. Use the host shortcuts instead: Right click or the back side button for Back, Meta+H for Home, and Alt+Tab or Meta+Tab for Recents. See [troubleshooting](troubleshooting.md#the-navigation-bar-buttons-cannot-be-reached).
- **Scroll distance is a share of the screen.** Each wheel event is a swipe over 100 ms covering 20% of the display height, whatever the size of the host's wheel delta. Horizontal wheel events (`xDelta`) cover 20% of the width. This replaced a fixed 200 px swipe in 0.1.2; the change is not yet confirmed on device.
- **Page Up and Page Down** scroll one page at the cursor when no editable field has accessibility focus. The first choice is `ACTION_SCROLL_FORWARD` or `ACTION_SCROLL_BACKWARD` on the deepest scrollable view under the cursor, so the app sets the distance. If no such view accepts the action, a 300 ms swipe over 40% of the display height is used. This is not yet confirmed on device. With a field focused they are forwarded as keys. The text input connection is not used for this decision, because it stays open in apps with no focused field. Not yet confirmed on device.
- **Empty server clipboard is ignored.** A `DCLP` with no data does not overwrite the phone clipboard. The server sends one on screen switches when its own clipboard is empty.
- **Some apps ignore injected scroll gestures**, so they may not scroll at all.
- **Stock Files does not open folders from a tap.** Observed on the test device (Pixel 8a, GrapheneOS, Android 17) in the stock Android Files app (`com.android.documentsui`): tapping a folder shows press feedback, but the folder does not open. Fossify File Manager works from the same tap. Experiments with press duration, node-click on release, and a Files-only `ACTION_CLICK` did not fix it. Whether other devices show it is not known. See [troubleshooting](troubleshooting.md#stock-files-app-does-not-open-folders).

### Buttons

- **Forward (button 5) is declined.** Android has no public forward-navigation action on this SDK. A real forward button would need the hidden input-injection route, which is not implemented.
- **Middle button** is a plain tap at the tracked position.

### Keyboard

- **Keystrokes need the Barrier keyboard.** Keystrokes reach a focused field only while the Barrier input method (IME) is enabled and selected. Without it, ordinary key presses are dropped. Escape still goes Back, and the host shortcuts below still work.
- **Host shortcuts** (`ime/HostShortcuts.kt`) run as Android global actions and do not need a focused field: Meta+H or Meta+Enter (Home), Alt+Tab or Meta+Tab (recent apps), Meta+N (notification shade), Meta+S (quick settings), Meta+L (lock screen, Android 9+), and Meta+Ctrl+S or Print Screen (screenshot, Android 9+).
- **Unmapped chords:** the Meta key alone (app drawer), Meta+A (assistant), and Meta+/ (keyboard shortcuts). Android has no public action for them.
- **App shortcuts need a focused field.** Ctrl, Alt, and Meta chords with a letter or digit (Ctrl+L, Alt+Left) are delivered as key events through the IME's `InputConnection`. With no focused text field there is no connection, so they are not delivered. Whether a given app honours synthetic key events with Ctrl or Alt state is app-specific and not verified.

### Clipboard and text

- **Server clipboard is stored, not pasted.** When the server pushes clipboard data, the phone stores it in the device clipboard. Nothing is typed into a field. A host Ctrl+V pastes it into the focused field, and Ctrl+Shift+V pastes it into any focused input, terminals included.
- **Host Ctrl+C and Ctrl+X** read or clear the focused editable field through the accessibility service. With no editable field focused they are forwarded to the app as keys, so a terminal receives `^C` and `^X`. Ctrl+V does the same when no field is focused. Ctrl+Shift+C copies from a field and is forwarded otherwise.
- **Copying out of a terminal is not supported from the host.** Termux and similar apps select text on the phone by touch. The host cannot make that selection, and the accessibility tree is not checked for terminal text.
- `injectText` replaces a field's whole contents (`ACTION_SET_TEXT`). It is not used by the clipboard path. Appending would need the current text read and rewritten.

### Screen wake

- **The wake lock is deprecated.** Waking the screen uses `SCREEN_BRIGHT_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP`, deprecated since API 33. Android says the flag will require the `TURN_SCREEN_ON` permission in future releases. A later Android version may stop waking the screen this way.
- **Secure lock screens still need unlocking.** The wake lock turns the screen on but does not dismiss the keyguard.
- **Each input event holds the screen on for 5 seconds.** The lock is timed, so it releases on its own, and a new event re-acquires it.

### Accessibility service

- The accessibility service must be enabled by the user. On Android 13+, sideloaded apps need **Allow restricted settings** first (see [troubleshooting](troubleshooting.md)).
- Pointer, scroll, button, and global-action injection depend on it. Keystrokes do not (they use the IME).

### Options and protocol

- `CLPS` (clipboard sharing) is honoured. `HART` (heartbeat) is honoured. `SSVR` (screensaver sync) is stored but does not lock or unlock the phone. `MDLT` (relative mouse moves) is declared but not read.
- The screensaver callback (`CSEC`) updates the status line and hides the cursor. It does not lock the device.
- File transfer (`DFTR`) and drag information (`DDRG`) packets are decoded and ignored.

### Network and TLS

- The UI always requests TLS. There is no plaintext toggle in the app, although `SocketBarrierTransport` supports plaintext.
- TLS uses Barrier's `ENCRYPTED_AUTHENTICATED` model: the server's self-signed certificate is pinned by SHA-256 fingerprint, trust on first use. A regenerated server certificate is reported as a connection failure until the stored fingerprint is cleared.
- Hostname verification is disabled, matching Barrier's client for self-signed LAN certificates.

### Foreground service

- The service runs as a foreground service with a notification and a partial wake lock while a session is active. Disconnect stops it.
- Battery optimization exemption is requested on resume. The app does not require it to keep running, but it helps on aggressive battery managers.

## Tests

The JVM unit tests are the tested surface. There are 49 of them:

| Suite | Tests | Covers |
|-------|-------|--------|
| `PacketCodecTest` | 18 | Framing, packet encode and decode, including signed wheel and relative-move deltas |
| `BarrierClientTest` | 12 | Handshake, keepalive, input and clipboard events, options, reconnect, using `FakeBarrierTransport` |
| `BarrierServerTrustManagerTest` | 7 | Fingerprint pinning and trust on first use |
| `HostShortcutsTest` | 8 | Host chord matching for system actions |
| `BarrierKeyMapTest` | 4 | Printable key id to Android key code; Page Up and Page Down ids |

The unit tests do not open a socket, start the service, or enable an accessibility service. They do not prove the app works on a device. The device checks above do.

## Intended product

A computer running an unmodified Barrier server should be able to treat the phone as another screen: move the pointer onto it, scroll, type, use the phone's navigation keys and shortcuts, and share the clipboard. The phone is the client; it does not turn into a keyboard or mouse for the computer.
