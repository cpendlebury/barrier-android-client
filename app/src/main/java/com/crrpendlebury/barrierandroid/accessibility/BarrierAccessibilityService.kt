package com.crrpendlebury.barrierandroid.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Accessibility service that applies Barrier pointer, button, wheel, and
 * shortcut input on the phone, and hosts the debug log sink.
 *
 * Direction of control: the computer's keyboard and mouse are the source.
 * This service is the sink. It does not capture the phone's own input to send
 * upstream. [onKeyEvent] and [onMotionEvent] return without consuming events.
 *
 * The system starts an accessibility service only after the user enables it.
 * The manifest registers this class with the `android.accessibilityservice`
 * meta-data resource pointing at `res/xml/accessibility_service_config.xml`
 * (canRetrieveWindowContent and canPerformGestures enabled), so Android lists
 * it in Settings → Accessibility. [isEnabled] only reads
 * `ENABLED_ACCESSIBILITY_SERVICES`; it cannot enable the service.
 *
 * Injection uses only public API. Pointer and scroll work through
 * `dispatchGesture`, and system actions through `performGlobalAction`. The
 * compileSdk 35 surface has no `dispatchKeyEvent`, so keystrokes go through the
 * Barrier input method instead (see `ime/BarrierIME`). Read each method's KDoc
 * before calling it from new code.
 *
 * Pointer injection renders a visible cursor. [showCursor] and [hideCursor]
 * add or remove a translucent overlay window that draws a standard arrow; the
 * overlay mirrors injected position but is a rendering surface only. [injectPointer]
 * is the sole place that turns Barrier pointer traffic into framework
 * gestures, translating signed host wheel deltas for
 * [android.view.MotionEvent.ACTION_SCROLL] into a scroll gesture. The cursor is
 * hidden when the client disconnects or the screensaver starts, and subsequent
 * injected input re-shows it.
 */
class BarrierAccessibilityService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?): Unit = Unit

    override fun onInterrupt() = Unit

    override fun onGesture(gestureId: Int): Boolean = false

    override fun onKeyEvent(event: KeyEvent?): Boolean = false

    override fun onMotionEvent(event: MotionEvent): Unit { }

    override fun onDestroy() {
        // Release the cursor overlay window if it was attached.
        hideCursor()
        super.onDestroy()
    }

    override fun onServiceConnected() {
        instance = this
    }

    private val handler = Handler(Looper.getMainLooper())

    private val gestureResultCallback = object : AccessibilityService.GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription) {
            gestureInFlight = false
            // Chain the next segment if the drag is still active.
            drag.onSegmentDone()?.let { segment -> dispatchSegment(segment) }
        }

        override fun onCancelled(gestureDescription: GestureDescription) {
            gestureInFlight = false
            drag.onCancelled()
            synchronized(drag) { dragStroke = null }
        }
    }

    /** Dispatches one segment of an in-flight drag, chaining via continueStroke. */
    private fun dispatchSegment(segment: DragCoalescer.Segment) {
        val stroke = dragStroke ?: return
        val path = Path().apply {
            moveTo(segment.fromX, segment.fromY)
            lineTo(segment.toX, segment.toY)
        }
        val newStroke = try {
            stroke.continueStroke(path, 0L, SEGMENT_DURATION_MS, !segment.last)
        } catch (t: Throwable) {
            BarrierAccessibilityService.log(this, "drag continueStroke failed ${t.javaClass.simpleName}: ${t.message}")
            drag.onCancelled()
            dragStroke = null
            return
        }
        dragStroke = if (segment.last) null else newStroke
        gestureInFlight = !segment.last
        dispatchGesture(buildGesture(newStroke), gestureResultCallback, handler)
    }

    /**
     * Wraps one stroke in a gesture. `setDisplayId` is API 30, so it is only
     * called there. Display 0 is the default display, which the app uses on
     * every release.
     */
    private fun buildGesture(stroke: GestureDescription.StrokeDescription): GestureDescription {
        val builder = GestureDescription.Builder().addStroke(stroke)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setDisplayId(DISPLAY_ID)
        }
        return builder.build()
    }

    private var windowManager: WindowManager? = null

    private var cursorView: CursorOverlayView? = null
    private var cursorParams: WindowManager.LayoutParams? = null

    @Volatile
    private var pendingCursorX = 0f

    @Volatile
    private var pendingCursorY = 0f
    private val cursorUpdateQueued = AtomicBoolean(false)
    private val cursorUpdate = Runnable {
        cursorUpdateQueued.set(false)
        applyCursor(pendingCursorX, pendingCursorY)
    }

    /**
     * Tracks the last injected pointer position so relative moves and tap
     * gestures have a sensible origin. Updated on every call.
     */
    private var lastX = 0f
    private var lastY = 0f

    /**
     * Drag coalescer (Input Leaf pattern) plus the in-flight stroke. A button
     * press starts a continuing stroke; moves append segments via
     * `continueStroke`; release ends it. Only one segment is in flight at a
     * time; moves that arrive meanwhile update the target and are dispatched
     * when the current segment completes (see [DragCoalescer.onSegmentDone]).
     */
    private val drag = DragCoalescer()
    private var dragStroke: GestureDescription.StrokeDescription? = null
    @Volatile
    private var gestureInFlight = false

    /**
     * Dispatches a gesture for the requested pointer action.
     *
     * `dispatchGesture` creates discrete, fire-and-forget gestures. It cannot
     * hold a button down across calls or track a continuous drag the way a
     * real mouse does. What this does:
     *
     * - [android.view.MotionEvent.ACTION_DOWN]: a tap ([TAP_DURATION_MS] stroke) at (x, y).
     * - [android.view.MotionEvent.ACTION_UP]: no gesture. The tap was already
     *   dispatched on press; a second tap here made every click a double press
     *   (9 became 99, a checkbox toggled twice). The framework has no "release
     *   held button" gesture, so a real hold needs [android.view.InputManager]
     *   injection, which is not public. This only hides the cursor.
     * - [android.view.MotionEvent.ACTION_MOVE]: no gesture. It only updates the
     *   tracked position and moves the cursor. Movement strokes were removed:
     *   they caused side effects (phantom keystrokes, accidental scrolls), and
     *   clicks already land on the tracked position.
     * - [android.view.MotionEvent.ACTION_SCROLL]: a scroll gesture. The host
     *   wheel deltas arrive as [scrollXDelta] / [scrollYDelta] and select the
     *   direction: a positive `yDelta` (wheel forward) moves the finger down so
     *   the page scrolls up, and a negative `yDelta` (wheel back) scrolls down.
     *   The distance is [WHEEL_SCROLL_FRACTION] of the display size per scroll event;
     *   [GestureDescription] carries no axis or delta data, so the signed delta
     *   is expressed as the direction of the stroke. A both-zero delta is a
     *   no-op and dispatches nothing.
     * - anything else: treated as a tap at (x, y).
     *
     * [action] is now consulted. Earlier versions ignored it, and the scroll
     * path ignored the wheel deltas entirely (it always swiped down).
     *
     * @return whatever [dispatchGesture] returns, or false when no gesture was
     * dispatched (movement and release, and scroll with both deltas zero).
     * True means the framework accepted the gesture object, not that a
     * pointer event was delivered to an app.
     *
     * The injected motion is also mirrored onto the visible cursor overlay via
     * [showCursor] / [hideCursor]. The overlay is a render surface for position,
     * not a gesture source. Button-down, movement, and scroll show the cursor;
     * button-up hides it.
     */
    fun injectPointer(
        x: Float,
        y: Float,
        action: Int,
        scrollXDelta: Float = 0f,
        scrollYDelta: Float = 0f,
    ): Boolean {
        // Mirror injected pointer motion onto the visible cursor overlay. The
        // overlay is a render surface only; dispatchGesture below remains the
        // sole gesture-producing path. Movement and button-up hide/show here.
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                BarrierAccessibilityService.log(this, "injectPointer ACTION_DOWN x=$x y=$y")
                showCursor(x, y)
            }
            MotionEvent.ACTION_MOVE -> {
                showCursor(x, y)
            }
            MotionEvent.ACTION_SCROLL -> {
                logVerbose(
                    this,
                    "injectPointer ACTION_SCROLL x=$x y=$y xDelta=$scrollXDelta yDelta=$scrollYDelta",
                )
                showCursor(x, y)
            }
            MotionEvent.ACTION_UP -> {
                BarrierAccessibilityService.log(this, "injectPointer ACTION_UP lastX=$lastX lastY=$lastY")
                hideCursor()
            }
            else -> Unit
        }

        lastX = x
        lastY = y

        return when (action) {
            MotionEvent.ACTION_DOWN -> startDrag(x, y)
            MotionEvent.ACTION_MOVE -> continueDrag(x, y)
            MotionEvent.ACTION_UP -> endDrag(x, y)
            MotionEvent.ACTION_SCROLL -> {
                val gesture = scrollGesture(x, y, scrollXDelta, scrollYDelta)
                gesture?.let { dispatchGesture(it, gestureResultCallback, handler) } ?: false
            }
            else -> {
                val gesture = tapGesture(x, y)
                dispatchGesture(gesture, gestureResultCallback, handler)
            }
        }
    }

    /**
     * Begins a held-button drag: a continuing stroke starting at (x, y) with
     * `willContinue = true`. Subsequent moves append segments via
     * [continueDrag]; release ends it via [endDrag]. A tap with no movement
     * becomes a short stroke from down to up at the same point.
     */
    private fun startDrag(x: Float, y: Float): Boolean {
        if (gestureInFlight) {
            // A previous gesture is still running; skip. Position is tracked
            // by the caller; the next event retries.
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // Held strokes (willContinue and continueStroke) are API 26. Before
            // that, a press is a tap at the press point, as in earlier releases.
            // Drags do nothing on these releases because no drag is started.
            BarrierAccessibilityService.log(this, "drag start x=$x y=$y: held drag needs API 26, tapping")
            return dispatchGesture(tapGesture(x, y), gestureResultCallback, handler)
        }
        // Opening stroke: a zero-duration-ish tap at the press point, marked
        // willContinue so moves can extend it.
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, SEGMENT_DURATION_MS, true)
        gestureInFlight = true
        dragStroke = stroke
        drag.onDown(x, y)
        BarrierAccessibilityService.log(this, "drag start x=$x y=$y")
        return dispatchGesture(buildGesture(stroke), gestureResultCallback, handler)
    }

    private fun continueDrag(x: Float, y: Float): Boolean {
        if (!drag.isActive()) {
            // No active drag: nothing to do.
            return false
        }
        val segment = drag.onMove(x, y) ?: return false
        if (gestureInFlight) {
            // Coalesced: segment queued; position tracked by DragCoalescer.
            return false
        }
        dispatchSegment(segment)
        return true
    }

    private fun endDrag(x: Float, y: Float): Boolean {
        if (!drag.isActive()) {
            hideCursor()
            return false
        }
        val segment = drag.onUp(x, y)
        if (segment != null) {
            dispatchSegment(segment)
        } else {
            // Release is pending on the in-flight segment; it will be dispatched
            // from onSegmentDone when that segment completes.
            gestureInFlight = gestureInFlight // unchanged
        }
        BarrierAccessibilityService.log(this, "drag end x=$x y=$y")
        hideCursor()
        return true
    }

    private fun tapGesture(x: Float, y: Float): GestureDescription {
        val path = Path().apply { moveTo(x, y) }
        return buildGesture(GestureDescription.StrokeDescription(path, 0L, TAP_DURATION_MS))
    }

    /**
     * Builds the scroll gesture for one host wheel event.
     *
     * The host's wheel deltas follow Barrier's convention (`XWindowsScreen`):
     * a positive `yDelta` is wheel forward (away from the user, page scrolls up),
     * a negative one is wheel back. A positive `xDelta` is wheel right. The page
     * content moves opposite to the finger, so a wheel-forward event needs the
     * finger to move down (stroke ends below its start). [GestureDescription]
     * carries no axis or delta data, so the signed delta sets the direction of a
     * straight stroke of [WHEEL_SCROLL_FRACTION] of the display per event. A both-zero delta means
     * there is nothing to scroll and no gesture is produced.
     *
     * The stroke start is clamped so both ends lie on the display. An anchor near
     * an edge would otherwise put the end off-screen and the gesture would be
     * dropped silently, which looked like scrolling in one direction only.
     *
     * @return the scroll gesture, or null when both deltas are zero (no scroll).
     */
    private fun scrollGesture(x: Float, y: Float, scrollXDelta: Float, scrollYDelta: Float): GestureDescription? {
        if (scrollXDelta == 0f && scrollYDelta == 0f) {
            return null
        }
        val metrics = realDisplayMetrics(this)
        val distanceX = metrics.widthPixels * WHEEL_SCROLL_FRACTION
        val distanceY = metrics.heightPixels * WHEEL_SCROLL_FRACTION
        val startX = x.coerceIn(distanceX, metrics.widthPixels - distanceX)
        val startY = y.coerceIn(distanceY, metrics.heightPixels - distanceY)
        val endX = startX - distanceX * sign(scrollXDelta)
        val endY = startY + distanceY * sign(scrollYDelta)
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        return buildGesture(GestureDescription.StrokeDescription(path, 0L, SCROLL_STROKE_DURATION_MS))
    }

    /**
     * Scrolls one page at (x, y) for Page Up and Page Down, when no editable
     * field has focus.
     *
     * The preferred route asks the deepest scrollable view under (x, y) to scroll
     * one page with `ACTION_SCROLL_FORWARD` (Page Down) or
     * `ACTION_SCROLL_BACKWARD` (Page Up). The app decides how far that is, so it
     * does not fling. When no scrollable view is found, or it refuses the action,
     * this falls back to a swipe ([gesturePageScroll]), which is less exact.
     *
     * Runs on the caller's thread. Reads the window tree, which needs
     * `canRetrieveWindowContent`.
     *
     * @return true when either route was accepted.
     */
    fun pageScroll(x: Float, y: Float, down: Boolean): Boolean {
        val root = getRootInActiveWindow()
        val node = root?.let { findScrollableAt(it, x.toInt(), y.toInt()) }
        if (node != null) {
            val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            val accepted = node.performAction(action)
            log(this, "pageScroll node class=${node.className} down=$down accepted=$accepted")
            if (accepted) return true
        } else {
            log(this, "pageScroll no scrollable node at x=$x y=$y; using swipe")
        }
        return gesturePageScroll(x, down)
    }

    /**
     * Returns the deepest scrollable node whose screen bounds contain (x, y), or
     * null. Children are searched before their parent, so a list inside a page
     * is preferred to the page. The walk stops at [MAX_SCROLL_NODE_SEARCH_DEPTH];
     * a web view can be deeper than the editable-field search needs. Nodes are not
     * recycled, matching the other tree walks in this file.
     */
    private fun findScrollableAt(node: AccessibilityNodeInfo, x: Int, y: Int, depth: Int = 0): AccessibilityNodeInfo? {
        if (depth > MAX_SCROLL_NODE_SEARCH_DEPTH) return null
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (!bounds.contains(x, y)) return null
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            findScrollableAt(child, x, y, depth + 1)?.let { return it }
        }
        return if (node.isScrollable) node else null
    }

    /**
     * Page scroll by swipe, used when no scrollable view accepted the action.
     * The swipe covers [PAGE_SCROLL_FRACTION] of the display height, centred
     * vertically, so both ends stay on screen. A short stroke would scroll a
     * fraction of a page, and a fast one flings past it, which is why the
     * duration is [PAGE_STROKE_DURATION_MS].
     *
     * Page Down moves the content up (finger swipes up), and Page Up moves it
     * down. Runs on the caller's thread; `dispatchGesture` is asynchronous.
     *
     * @return true when the framework accepted the gesture object.
     */
    private fun gesturePageScroll(x: Float, down: Boolean): Boolean {
        val metrics = realDisplayMetrics(this)
        val distance = metrics.heightPixels * PAGE_SCROLL_FRACTION
        val centreY = metrics.heightPixels / 2f
        val startX = x.coerceIn(0f, metrics.widthPixels.toFloat())
        val startY = if (down) centreY + distance / 2 else centreY - distance / 2
        val endY = if (down) centreY - distance / 2 else centreY + distance / 2
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(startX, endY)
        }
        val gesture = buildGesture(GestureDescription.StrokeDescription(path, 0L, PAGE_STROKE_DURATION_MS))
        val accepted = dispatchGesture(gesture, gestureResultCallback, handler)
        log(this, "pageScroll swipe down=$down x=$x startY=$startY endY=$endY accepted=$accepted")
        return accepted
    }

    /**
     * Maps three Android key codes onto global actions. Everything else returns false.
     *
     * [keyCode] is compared to [android.view.KeyEvent.KEYCODE_BACK],
     * [android.view.KeyEvent.KEYCODE_HOME], and
     * [android.view.KeyEvent.KEYCODE_APP_SWITCH]. [BarrierInputEvent.KeyDown.keyId]
     * is a Barrier key id, not one of those constants, so server key traffic
     * takes the `else` branch. [action] is ignored: down, repeat, and up would
     * fire the same global action if a code ever matched. Global actions are
     * not key-down/key-up pairs.
     *
     * There is no public discrete-key injection API on this compileSdk. Do not
     * add a call to `dispatchKeyEvent`; it is not on [AccessibilityService].
     * Arbitrary key injection would require reflection on the hidden
     * `android.hardware.input.InputManager` / `IInputManager` binder, which
     * is version-dependent and may require system signature. This is not
     * implemented.
     *
     * @return true only when [performGlobalAction] accepts one of the three
     * mapped codes.
     */
    fun injectKey(keyCode: Int, action: Int): Boolean {
        val globalAction = when (keyCode) {
            KeyEvent.KEYCODE_BACK -> AccessibilityService.GLOBAL_ACTION_BACK
            KeyEvent.KEYCODE_HOME -> AccessibilityService.GLOBAL_ACTION_HOME
            KeyEvent.KEYCODE_APP_SWITCH -> AccessibilityService.GLOBAL_ACTION_RECENTS
            else -> return false
        }
        return performGlobalAction(globalAction)
    }

    /**
     * Injects a framework global action (back / home / recents / quick settings /
     * notification shade / dpad / screenshot) via the accessibility service.
     *
     * @return true when the framework accepted the action.
     */
    fun injectGlobalAction(globalAction: Int): Boolean = performGlobalAction(globalAction)

    /**
     * Injects the host Back mouse button as an Android Back navigation action.
     *
     * The accessibility dispatch surface has no discrete back-button event, so
     * the Back navigation is performed through the BACK global action, the same
     * action the host Back key already uses via [injectKey]. A Back button press
     * therefore navigates back; the matching release is a no-op (no second action
     * fires).
     *
     * @return true when [performGlobalAction] accepted BACK.
     */
    fun injectBack(): Boolean = injectGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

    /**
     * Injects the host Forward mouse button as a forward navigation action.
     *
     * There is no public forward navigation action on this compile SDK (the
     * public global-action set covers back / home / recents / notifications /
     * quick settings / lock / snapshot and a few others, but not forward), so
     * this returns false and logs; real forward injection would need the hidden
     * `InputManager` / `IInputManager` binder path, which is not implemented.
     *
     * @return always false on this compile SDK; no forward action exists.
     */
    fun injectForward(): Boolean {
        BarrierAccessibilityService.log(this, "injectForward: no public forward action on this SDK; not injected")
        return false
    }

    /**
     * Shows the on-screen pointer cursor at (x, y) by adding a translucent
     * overlay window to the accessibility window manager. The window is hosted
     * here (the Red Moon `AccessibilityFilterService` pattern) so the cursor
     * outlives the activity and the foreground service. The overlay draws a
     * standard arrow; it mirrors position but is not a source of pointer events.
     *
     * The window is sized to the arrow ([cursorSizePx]), not the display, and
     * the arrow tip is placed at the injected position. Typed
     * `TYPE_ACCESSIBILITY_OVERLAY` while the service is enabled (application
     * overlay on newer APIs, system overlay below), flagged `NOT_TOUCHABLE |
     * NOT_FOCUSABLE | LAYOUT_NO_LIMITS | LAYOUT_IN_SCREEN`, translucent format,
     * and cutout mode. A full-display window was redrawn on every move, which
     * was slow on older GPUs. Moves now change only the window origin through
     * [android.view.WindowManager.updateViewLayout].
     *
     * Only the latest position is kept. Moves that arrive while a main-thread
     * update is queued are coalesced into that update.
     *
     * Window adds and moves run on the main thread via the service handler,
     * because [android.view.WindowManager.addView] must be called there. A
     * failed add is logged as `cursor overlay addView failed` and skipped. It
     * never throws, because an exception here would crash the app on the main
     * looper.
     *
     * The overlay view and its window manager are hosted on the service
     * context; the application context does not carry the window token the
     * accessibility overlay requires (the add then fails with
     * BadTokenException: token null is not valid).
     */
    fun showCursor(x: Float, y: Float) {
        pendingCursorX = x
        pendingCursorY = y
        if (cursorUpdateQueued.compareAndSet(false, true)) {
            handler.post(cursorUpdate)
        }
    }

    private fun applyCursor(x: Float, y: Float) {
        val view = cursorView
        val params = cursorParams
        if (view != null && params != null) {
            moveCursorWindow(view, params, x, y)
            return
        }
        val wm = resolveWindowManager()
        val newParams = createCursorLayoutParams(x, y)
        val overlay = CursorOverlayView(this)
        try {
            wm.addView(overlay, newParams)
        } catch (t: Throwable) {
            // Logged and skipped, not rethrown: this runs on the main
            // looper, so a rethrow would crash the whole app and drop the
            // Barrier connection. cursorView stays null, so the next
            // movement or click retries the add.
            BarrierAccessibilityService.log(
                this,
                "cursor overlay addView failed ${t.javaClass.simpleName}: ${t.message}",
            )
            return
        }
        cursorView = overlay
        cursorParams = newParams
        overlay.setVisibility(View.VISIBLE)
        BarrierAccessibilityService.log(
            this,
            "cursor overlay addView ok attached=${overlay.isAttachedToWindow} type=${newParams.type} flags=${newParams.flags} visibility=${overlay.visibility}",
        )
    }

    private fun moveCursorWindow(view: View, params: WindowManager.LayoutParams, x: Float, y: Float) {
        val inset = cursorInsetPx().roundToInt()
        params.x = x.roundToInt() - inset
        params.y = y.roundToInt() - inset
        runCatching { resolveWindowManager().updateViewLayout(view, params) }
            .onFailure {
                BarrierAccessibilityService.log(this, "cursor overlay move failed ${it.javaClass.simpleName}: ${it.message}")
            }
    }

    /**
     * Hides the on-screen pointer cursor by removing its overlay window.
     * Runs on the main thread via the service handler. Called from
     * [injectPointer] when a button is released, from the client state listener
     * on disconnect, and from the screensaver callback.
     *
     * A queued position update is dropped first, so a show issued after this
     * hide is not swallowed by the coalesced update.
     */
    fun hideCursor() {
        handler.removeCallbacks(cursorUpdate)
        cursorUpdateQueued.set(false)
        handler.post {
            val view = cursorView
            if (view != null) {
                val wm = resolveWindowManager()
                runCatching { wm.removeView(view) }
            }
            cursorView = null
            cursorParams = null
            BarrierAccessibilityService.log(this, "cursor overlay hide")
        }
    }

    /** Width and height of the cursor window, in dp. Covers the arrow and its outline. */
    private fun cursorSizePx(): Float = CURSOR_SIZE_DP * resources.displayMetrics.density

    /** Gap between the window edge and the arrow tip, in px, so the outline is not clipped. */
    private fun cursorInsetPx(): Float = CURSOR_OUTLINE_DP * resources.displayMetrics.density

    private fun resolveWindowManager(): WindowManager {
        val existing = windowManager
        if (existing != null) {
            return existing
        }
        val created = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = created
        return created
    }

    /**
     * Builds the cursor overlay window params for a window whose origin is
     * placed so the arrow tip sits at (x, y). Mirrors Red Moon's shipped overlay
     * window (`Overlay.mLayoutParams`) in its type, flags, format, and cutout
     * mode, but sizes the window to the arrow. Typed
     * `TYPE_ACCESSIBILITY_OVERLAY` while the service is enabled (application
     * overlay on newer APIs, system overlay below). Uses the no-argument
     * constructor plus field assignment, as Red Moon does, because the
     * convenience constructors shift their arguments.
     */
    private fun createCursorLayoutParams(x: Float, y: Float): WindowManager.LayoutParams {
        val size = cursorSizePx().roundToInt()
        val inset = cursorInsetPx().roundToInt()
        return WindowManager.LayoutParams().apply {
            width = size
            height = size
            this.x = x.roundToInt() - inset
            this.y = y.roundToInt() - inset
            type = cursorWindowType()
            flags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                .or(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
                .or(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
                .or(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
            format = PixelFormat.TRANSLUCENT
            // Anchor to the top-left so x and y are absolute window offsets.
            // With the default centre gravity the system shifts the window by
            // (display - window) / 2, which put it at -3000 instead of -1000 on
            // device and pushed the arrow off the left and top edges.
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    /**
     * Red Moon's overlay window type ladder: accessibility overlay when the
     * service is enabled (API >= 23), application overlay on newer APIs, system
     * overlay below that. While this service is bound and enabled, the
     * accessibility branch is the live path.
     */
    private fun cursorWindowType(): Int {
        val accessibilityOverlayAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
        val applicationOverlayAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
        return when {
            accessibilityOverlayAvailable && BarrierAccessibilityService.isEnabled(this) ->
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            applicationOverlayAvailable ->
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else ->
                WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
        }
    }

    /**
     * Replaces the text of the focused editable node with [text].
     *
     * This is not keystroke injection. `ACTION_SET_TEXT` sets the field
     * contents. There is no public "insert text at cursor" action, so
     * appending requires reading the current text, concatenating, and
     * setting the whole string. This method does not append; it replaces.
     * It is not invoked by the clipboard receive path — received clipboard
     * data is stored, not injected — and remains available for explicit
     * paste delivery.
     * It requires `getRootInActiveWindow()` to return a tree, which requires
     * `canRetrieveWindowContent` in the service config (now declared).
     *
     * The walk stops at depth [MAX_EDITABLE_NODE_SEARCH_DEPTH] and does not
     * recycle [AccessibilityNodeInfo] instances. A match must be both
     * [AccessibilityNodeInfo.isEditable] and [AccessibilityNodeInfo.isFocused].
     * A focused field deeper than that, or an editable field that is not
     * focused, is a miss and returns false.
     *
     * @return true when [AccessibilityNodeInfo.performAction] reports that the
     * node accepted `ACTION_SET_TEXT`.
     */
    fun injectText(text: CharSequence): Boolean {
        val root = getRootInActiveWindow() ?: return false
        val node = findEditableFocusedNode(root) ?: return false
        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
    }

    private fun findEditableFocusedNode(
        node: AccessibilityNodeInfo,
        depth: Int = 0,
    ): AccessibilityNodeInfo? {
        if (depth > MAX_EDITABLE_NODE_SEARCH_DEPTH) {
            return null
        }
        if (node.isEditable && node.isFocused) {
            return node
        }
        val childCount = node.childCount
        for (index in 0 until childCount) {
            val child = node.getChild(index) ?: continue
            findEditableFocusedNode(child, depth + 1)?.let { return it }
        }
        return null
    }

    /**
     * True when an editable node has accessibility focus in the active window.
     * Used to decide whether host Ctrl+C, Ctrl+X, and Ctrl+V act on a field or
     * are forwarded to the app as key events (for example a terminal's `^C`).
     * Returns false when the window tree is unavailable.
     */
    fun hasFocusedEditableField(): Boolean {
        val root = getRootInActiveWindow() ?: return false
        return findEditableFocusedNode(root) != null
    }

    /**
     * Copies the focused editable node's text into the Android clipboard via
     * [android.content.ClipboardManager]. Returns the copied text, or null when
     * no focused editable field is present. Used by the host Ctrl+C chord.
     */
    fun copyFocusedEditableText(): CharSequence? {
        val root = getRootInActiveWindow() ?: return null
        val node = findEditableFocusedNode(root) ?: return null
        val text = node.text ?: return null
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("barrier", text))
        log(this, "copyFocusedEditableText: copied ${text.length} chars")
        return text
    }

    /**
     * Cuts the focused editable node's text into the Android clipboard and
     * clears the field (no selection-capable action exists, so clearing uses
     * ACTION_SET_TEXT with an empty string). Returns the cut text, or null when
     * no focused editable field is present. Used by the host Ctrl+X chord.
     */
    fun cutFocusedEditableText(): CharSequence? {
        val root = getRootInActiveWindow() ?: return null
        val node = findEditableFocusedNode(root) ?: return null
        val text = node.text ?: return null
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("barrier", text))
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
        }
        val cleared = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        log(this, "cutFocusedEditableText: cleared=$cleared chars=${text.length}")
        return text
    }

    /**
     * Translucent overlay window that draws the visible pointer cursor. Added
     * via [WindowManager.addView] from the service and removed via
     * [WindowManager.removeView]; added/removed on the main thread via the
     * service handler. [FLAG_NOT_TOUCHABLE] lets touches fall through to the
     * app beneath, and [FLAG_NOT_FOCUSABLE] keeps the window out of the focus
     * path.
     */
    private inner class CursorOverlayView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val arrow = Path().apply {
            val scale = CURSOR_SCALE * density
            val points = CURSOR_OUTLINE_POINTS
            moveTo(points[0] * scale, points[1] * scale)
            var index = 2
            while (index < points.size) {
                lineTo(points[index] * scale, points[index + 1] * scale)
                index += 2
            }
            close()
        }

        init {
            cursorOutlinePaint.strokeWidth = CURSOR_OUTLINE_DP * density
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            BarrierAccessibilityService.log(this@BarrierAccessibilityService, "cursor overlay attached to window")
        }

        override fun onDetachedFromWindow() {
            BarrierAccessibilityService.log(this@BarrierAccessibilityService, "cursor overlay detached from window")
            super.onDetachedFromWindow()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            BarrierAccessibilityService.log(
                this@BarrierAccessibilityService,
                "cursor overlay size w=$w h=$h",
            )
        }

        /**
         * Draws the arrow once per attach. Moves change only the window origin,
         * so this is not called per pointer move. Not logged.
         */
        override fun onDraw(canvas: Canvas) {
            if (DEBUG_OVERLAY_FILL) {
                canvas.drawColor(DEBUG_OVERLAY_FILL_COLOR)
            }
            val inset = cursorInsetPx()
            canvas.save()
            canvas.translate(inset, inset)
            canvas.drawPath(arrow, cursorFillPaint)
            canvas.drawPath(arrow, cursorOutlinePaint)
            canvas.restore()
        }
    }

    companion object {
        /**
         * Barrier mouse button 4 (`kButtonExtra0`), carried by the `DMDN` /
         * `DMUP` `button` field. The server sends it for the mouse's back
         * button (X11 button 8). Maps to the BACK navigation global action via
         * [injectBack]. Confirmed against Barrier's `ButtonTypes` and
         * `XWindowsScreen::mapButtonFromX`.
         */
        const val BACK_MOUSE_BUTTON = 4

        /**
         * Barrier mouse button 3 (`kButtonRight`). This host maps its Back
         * action to the right mouse button, so right-click performs [injectBack].
         * Barrier numbers buttons 1 = left, 2 = middle, 3 = right; an earlier
         * build used 2 here, which is the middle button, and right-click clicked.
         */
        const val RIGHT_MOUSE_BUTTON = 3

        /**
         * Barrier mouse button 5 (`kButtonExtra1`), the mouse's forward button
         * (X11 button 9). Maps to [injectForward], which declines because no
         * public forward navigation action exists on this SDK.
         */
        const val FORWARD_MOUSE_BUTTON = 5

        private const val DISPLAY_ID = 0
        private const val MAX_EDITABLE_NODE_SEARCH_DEPTH = 8
        private const val MAX_SCROLL_NODE_SEARCH_DEPTH = 40
        /**
         * Duration of a tap gesture. `StrokeDescription` rejects a non-positive
         * duration with `IllegalArgumentException: Duration must be positive`, so
         * a zero-length tap crashed the app on the first click. Keep this above 0.
         */
        private const val TAP_DURATION_MS = 100L
        private const val SEGMENT_DURATION_MS = 10L
        private const val SCROLL_STROKE_DURATION_MS = 100L
        /**
         * Share of the display size that one wheel notch scrolls. A fixed
         * 200 px was too slow on a 2340 px tall phone. 40% scrolled a full page
         * per notch in user testing, so this is 20%, about 2.3 times the old
         * distance on a 2340 px display. Clamped starts need this to stay below
         * 0.5 so both ends fit on the display.
         */
        private const val WHEEL_SCROLL_FRACTION = 0.2f

        /** Share of the display height that one Page Up or Page Down scrolls. */
        private const val PAGE_SCROLL_FRACTION = 0.4f

        /**
         * Duration of a page swipe. A 100 ms swipe over this distance is a fling,
         * and the app scrolled to the end of the list. 300 ms moves at a speed
         * closer to a drag, so the distance tracks the stroke.
         */
        private const val PAGE_STROKE_DURATION_MS = 300L
        private const val CURSOR_SIZE_DP = 28f
        /**
         * Classic pointer outline in design units (tip at the origin, about 12 by
         * 19 units), as x, y pairs. Scaled by [CURSOR_SCALE] and display density.
         */
        private val CURSOR_OUTLINE_POINTS = floatArrayOf(
            0f, 0f,
            0f, 16f,
            4.2f, 12.4f,
            7f, 18.8f,
            9.4f, 17.8f,
            6.6f, 11.6f,
            11.6f, 11.6f,
        )
        private const val CURSOR_SCALE = 1.3f
        private const val CURSOR_OUTLINE_DP = 1.5f

        /**
         * Diagnostic only. When true, the overlay fills its whole window with a
         * translucent red colour on every draw, so a visible result proves the
         * window reaches the screen and the arrow's position is the remaining
         * question. Must be set to false once the cursor is confirmed visible.
         */
        private const val DEBUG_OVERLAY_FILL = false
        private const val DEBUG_OVERLAY_FILL_COLOR = 0x80FF0000.toInt()

        /**
         * Debug logging is controlled by the user-facing toggle persisted as
         * `debug_logging_enabled`; it defaults to false.
         */
        private const val DEBUG_LOGGING_ENABLED_KEY = "debug_logging_enabled"

        fun isDebugLoggingEnabled(context: Context): Boolean =
            context.getSharedPreferences("barrier_settings", Context.MODE_PRIVATE)
                .getBoolean(DEBUG_LOGGING_ENABLED_KEY, false)

        private fun logVerbose(context: Context, message: String) {
            // Verbose (per-event / per-draw) logging only while the user-facing
            // debug toggle is on; lifecycle lines go through [log] directly.
            if (isDebugLoggingEnabled(context)) {
                log(context, message)
            }
        }

        /**
         * Cursor fill is white and the outline is black, as on a desktop pointer,
         * so the arrow stays visible on both light and dark content. A white-only
         * arrow disappeared on white backgrounds.
         */
        private val cursorFillPaint = Paint().apply {
            isAntiAlias = true
            style = Paint.Style.FILL
            color = Color.WHITE
        }

        private val cursorOutlinePaint = Paint().apply {
            isAntiAlias = true
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            color = Color.BLACK
        }

        private const val LOG_FILE_NAME = "barrier_debug.log"

        /**
         * Appends one timestamped line to the in-app debug log file. The file
         * lives in the app's external files directory so it can be read without
         * adb. A write failure is swallowed because the debug sink must never
         * take down the pointer injection path.
         */
        fun log(context: Context, message: String) {
            if (!isDebugLoggingEnabled(context)) return
            try {
                val dir = context.getExternalFilesDir(null) ?: return
                val file = File(dir, LOG_FILE_NAME)
                FileOutputStream(file, true).use { stream ->
                    stream.write(("$message\n").toByteArray(Charsets.UTF_8))
                }
            } catch (t: Throwable) {
                // Debug sink only: a log write failure must not interrupt input.
            }
        }

        /**
         * Deletes the debug log file. Called when the user unchecks Debug logging,
         * so a log from an earlier session is not left behind and mistaken for
         * current output. [log] itself writes nothing while the toggle is off.
         */
        fun clearDebugLog(context: Context) {
            runCatching {
                context.getExternalFilesDir(null)?.let { File(it, LOG_FILE_NAME).delete() }
            }
        }

        var instance: BarrierAccessibilityService? = null
            private set

        /**
         * True when secure settings list this component as an enabled
         * accessibility service.
         *
         * The manifest registers this class with the `android.accessibilityservice`
         * meta-data resource pointing at `res/xml/accessibility_service_config.xml`,
         * so Android can list it in Settings → Accessibility. [isEnabled] only
         * reads `ENABLED_ACCESSIBILITY_SERVICES`; it cannot enable the service.
         * A true result does not mean [instance] is non-null: the setting can be
         * stale relative to process death, and this method does not bind
         * the service.
         */
        /**
         * Full display size in pixels, including the navigation bar. On Android 7
         * `resources.displayMetrics` leaves the bar out, so the server's screen
         * ended above the bar and its Back, Home, and Recents buttons could not
         * be reached. Used for the `DINF` screen size and for the scroll clamps.
         */
        fun realDisplayMetrics(context: Context): DisplayMetrics {
            val metrics = DisplayMetrics()
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                .defaultDisplay
                .getRealMetrics(metrics)
            return metrics
        }

        fun isEnabled(context: Context): Boolean {
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            val expected = ComponentName(context, BarrierAccessibilityService::class.java).flattenToString()
            return enabledServices.split(":").any { it.equals(expected, ignoreCase = true) }
        }

        /** Launches the system accessibility settings so the user can enable this service. */
        fun openSettings(context: Context) {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}
