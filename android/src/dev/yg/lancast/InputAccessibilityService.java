package dev.yg.lancast;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.accessibilityservice.GestureDescription.StrokeDescription;
import android.content.Context;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONObject;

/**
 * Injects remote control events (single finger touch, global keys, volume, text) into the phone.
 *
 * Touch: a DOWN is dispatched immediately as a stroke with willContinue=true; moves are
 * continuations (throttled ~80 Hz); UP/CANCEL end the stroke with willContinue=false. If the
 * initial DOWN is rejected by the system, the whole gesture (tap / short swipe / long press) is
 * replayed as one stroke on UP, so basic gestures still work. Gestures idle for ~2 s are ended.
 */
public class InputAccessibilityService extends AccessibilityService {
    private static final String TAG = "LanCast";

    public interface NoticeSink {
        void notice(String message);
    }

    private static volatile InputAccessibilityService instance;

    public static InputAccessibilityService getInstance() {
        return instance;
    }

    private final Handler main = new Handler(Looper.getMainLooper());

    // ---- touch state (main thread only) ----
    private boolean touching;
    private boolean downInjected;   // a DOWN was accepted and the stroke is still alive
    private int touchId = Integer.MIN_VALUE;
    private long downUptimeMs;
    private float downX, downY;       // physical pixels, where the gesture started
    private float lastX, lastY;       // last point successfully handed to the framework
    private float pendingX, pendingY; // latest client position
    private StrokeDescription stroke;
    private long lastMoveUptimeMs;
    private int gestureGen;
    private int touchSlopPx;

    private static final long MOVE_INTERVAL_MS = 12;   // ~80 Hz
    private static final long SEGMENT_MS = 12;
    // iOS 客户端每 0.5s 会发一次同坐标 move 作为按住心跳；空闲超时留足余量。
    private static final long IDLE_TIMEOUT_MS = 4000;
    private static final long LONG_PRESS_THRESHOLD_MS = 300;
    private static final int MAX_TEXT_CHARS = 4096;

    private final Runnable idleTimeout = new Runnable() {
        @Override
        public void run() {
            if (touching) {
                Log.i(TAG, "touch idle timeout, ending gesture");
                finishTouch(lastX, lastY);
            }
        }
    };

    private final Runnable flushMove = new Runnable() {
        @Override
        public void run() {
            if (touching && downInjected) {
                dispatchMove(pendingX, pendingY);
            }
        }
    };

    /**
     * Callback bound to a dispatch generation. A cancellation callback is only trusted while it
     * still refers to the most recently dispatched gesture; stale callbacks are ignored.
     */
    private GestureResultCallback callbackFor(final int gen) {
        return new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                // expected after the final (willContinue=false) stroke
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                main.post(() -> {
                    if (touching && downInjected && gen == gestureGen) {
                        Log.w(TAG, "gesture cancelled by system");
                        downInjected = false;
                        stroke = null;
                    }
                });
            }
        };
    }

    /** Increments and returns the dispatch generation. */
    private int nextGestureGen() {
        gestureGen++;
        return gestureGen;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        touchSlopPx = Math.max(4, ViewConfiguration.get(this).getScaledTouchSlop());
        Log.i(TAG, "accessibility service connected");
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (instance == this) {
            instance = null;
        }
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (instance == this) {
            instance = null;
        }
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // No event-driven behavior.
    }

    @Override
    public void onInterrupt() {
        // Nothing to interrupt.
    }

    /** Entry point from the network thread. All work is posted to the main thread. */
    public void handle(final JSONObject msg, final NoticeSink sink) {
        main.post(() -> handleOnMain(msg, sink));
    }

    private void handleOnMain(JSONObject msg, NoticeSink sink) {
        String t = msg.optString("t", "");
        switch (t) {
            case "down":
                onDown(msg);
                break;
            case "move":
                onMove(msg);
                break;
            case "up":
                onUp(msg);
                break;
            case "cancel":
                onCancel();
                break;
            case "key":
                handleKey(msg.optString("key", ""), sink);
                break;
            case "text":
                handleText(msg.optString("text", ""), msg.optString("mode", "append"), sink);
                break;
            default:
                break;
        }
    }

    // ------------------------------------------------------------------
    // Coordinates
    // ------------------------------------------------------------------

    private Point screenSize() {
        Point p = new Point();
        try {
            DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
            if (d != null) {
                //noinspection deprecation
                d.getRealSize(p);
            }
        } catch (Exception ignored) {
            // fall through
        }
        if (p.x <= 0 || p.y <= 0) {
            p.set(getResources().getDisplayMetrics().widthPixels,
                    getResources().getDisplayMetrics().heightPixels);
        }
        return p;
    }

    private float[] toPixels(JSONObject o) {
        Point s = screenSize();
        double nx = o.optDouble("x", 0);
        double ny = o.optDouble("y", 0);
        if (Double.isNaN(nx)) {
            nx = 0;
        }
        if (Double.isNaN(ny)) {
            ny = 0;
        }
        nx = Math.max(0, Math.min(1, nx));
        ny = Math.max(0, Math.min(1, ny));
        float px = (float) Math.round(nx * (s.x - 1));
        float py = (float) Math.round(ny * (s.y - 1));
        return new float[]{px, py};
    }

    // ------------------------------------------------------------------
    // Touch
    // ------------------------------------------------------------------

    private void onDown(JSONObject o) {
        if (touching) {
            finishTouch(lastX, lastY);
        }
        float[] p = toPixels(o);
        touchId = o.optInt("id", 0);
        downUptimeMs = SystemClock.uptimeMillis();
        downX = lastX = pendingX = p[0];
        downY = lastY = pendingY = p[1];
        lastMoveUptimeMs = downUptimeMs;
        touching = true;
        downInjected = false;
        stroke = null;
        main.removeCallbacks(idleTimeout);
        main.removeCallbacks(flushMove);
        startHoldStroke(downX, downY);
        main.postDelayed(idleTimeout, IDLE_TIMEOUT_MS);
    }

    /** Injects a DOWN at (x,y) as a willContinue stroke. */
    private void startHoldStroke(float x, float y) {
        int gen = nextGestureGen();
        Path path = new Path();
        path.moveTo(x, y);
        StrokeDescription sd = new StrokeDescription(path, 0, 1, true);
        GestureDescription gd = new GestureDescription.Builder().addStroke(sd).build();
        boolean ok = dispatchGesture(gd, callbackFor(gen), main);
        if (ok) {
            downInjected = true;
            stroke = sd;
            lastX = x;
            lastY = y;
            lastMoveUptimeMs = SystemClock.uptimeMillis();
        } else {
            downInjected = false;
            stroke = null;
            Log.w(TAG, "dispatchGesture(DOWN) rejected; gesture will be replayed on UP");
        }
    }

    private void onMove(JSONObject o) {
        if (!touching) {
            return;
        }
        int id = o.optInt("id", touchId);
        if (id != touchId) {
            return;
        }
        float[] p = toPixels(o);
        pendingX = p[0];
        pendingY = p[1];
        touchIdlePing();
        if (!downInjected) {
            // Fallback mode: the gesture is replayed as a whole on UP.
            return;
        }
        long now = SystemClock.uptimeMillis();
        long since = now - lastMoveUptimeMs;
        main.removeCallbacks(flushMove);
        if (since >= MOVE_INTERVAL_MS) {
            dispatchMove(pendingX, pendingY);
        } else {
            main.postDelayed(flushMove, MOVE_INTERVAL_MS - since);
        }
    }

    private void dispatchMove(float x, float y) {
        if (!touching || !downInjected || stroke == null) {
            return;
        }
        lastMoveUptimeMs = SystemClock.uptimeMillis();
        if (x == lastX && y == lastY) {
            return;
        }
        Path path = new Path();
        path.moveTo(lastX, lastY);
        path.lineTo(x, y);
        StrokeDescription next = stroke.continueStroke(path, 0, SEGMENT_MS, true);
        GestureDescription gd = new GestureDescription.Builder().addStroke(next).build();
        if (dispatchGesture(gd, callbackFor(nextGestureGen()), main)) {
            stroke = next;
            lastX = x;
            lastY = y;
        } else {
            // The previous gesture is no longer continuable. Re-acquire with a fresh DOWN.
            Log.w(TAG, "continueStroke rejected; re-acquiring touch at " + x + "," + y);
            downInjected = false;
            stroke = null;
            startHoldStroke(x, y);
        }
    }

    private void onUp(JSONObject o) {
        if (!touching) {
            return;
        }
        float[] p = toPixels(o);
        if (downInjected) {
            finishTouch(p[0], p[1]);
            return;
        }
        // Fallback: the DOWN was never accepted, replay the complete gesture now so that taps,
        // short swipes and long presses still work.
        long elapsed = Math.max(0, SystemClock.uptimeMillis() - downUptimeMs);
        float sx = downX;
        float sy = downY;
        float ex = p[0];
        float ey = p[1];
        float dist = (float) Math.hypot(ex - sx, ey - sy);
        long duration;
        if (elapsed < LONG_PRESS_THRESHOLD_MS && dist < touchSlopPx) {
            duration = Math.max(1, elapsed); // tap
        } else {
            duration = Math.max(1, Math.min(elapsed, 60_000)); // hold / swipe
        }
        Path path = new Path();
        path.moveTo(sx, sy);
        if (ex != sx || ey != sy) {
            path.lineTo(ex, ey);
        }
        StrokeDescription sd = new StrokeDescription(path, 0, duration, false);
        GestureDescription gd = new GestureDescription.Builder().addStroke(sd).build();
        boolean ok = dispatchGesture(gd, callbackFor(nextGestureGen()), main);
        if (!ok) {
            Log.w(TAG, "fallback gesture rejected");
        }
        clearTouchState();
    }

    private void onCancel() {
        if (!touching) {
            return;
        }
        if (downInjected) {
            finishTouch(lastX, lastY);
        } else {
            clearTouchState();
        }
    }

    private void finishTouch(float x, float y) {
        main.removeCallbacks(idleTimeout);
        main.removeCallbacks(flushMove);
        if (touching && downInjected && stroke != null) {
            Path path = new Path();
            path.moveTo(lastX, lastY);
            if (x != lastX || y != lastY) {
                path.lineTo(x, y);
            }
            StrokeDescription next = stroke.continueStroke(path, 0, SEGMENT_MS, false);
            GestureDescription gd = new GestureDescription.Builder().addStroke(next).build();
            if (!dispatchGesture(gd, callbackFor(nextGestureGen()), main)) {
                Log.w(TAG, "final stroke rejected");
            }
        }
        clearTouchState();
    }

    private void clearTouchState() {
        main.removeCallbacks(idleTimeout);
        main.removeCallbacks(flushMove);
        touching = false;
        downInjected = false;
        stroke = null;
        nextGestureGen(); // invalidate pending cancellation callbacks
    }

    private void touchIdlePing() {
        main.removeCallbacks(idleTimeout);
        main.postDelayed(idleTimeout, IDLE_TIMEOUT_MS);
    }

    // ------------------------------------------------------------------
    // Keys / volume / text
    // ------------------------------------------------------------------

    private void handleKey(String key, NoticeSink sink) {
        switch (key) {
            case "back":
                performGlobalAction(GLOBAL_ACTION_BACK);
                break;
            case "home":
                performGlobalAction(GLOBAL_ACTION_HOME);
                break;
            case "recents":
                performGlobalAction(GLOBAL_ACTION_RECENTS);
                break;
            case "notifications":
                performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS);
                break;
            case "volume_up":
                adjustVolume(AudioManager.ADJUST_RAISE);
                break;
            case "volume_down":
                adjustVolume(AudioManager.ADJUST_LOWER);
                break;
            case "volume_mute":
                adjustVolume(AudioManager.ADJUST_TOGGLE_MUTE);
                break;
            case "enter":
                handleEnter(sink);
                break;
            case "delete":
                handleDelete(sink);
                break;
            default:
                break;
        }
    }

    private void adjustVolume(int direction) {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0);
            }
        } catch (Exception e) {
            Log.w(TAG, "adjustVolume failed: " + e);
        }
    }

    /** Returns the currently focused editable node, or null. */
    private AccessibilityNodeInfo findEditableFocus() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) {
                return null;
            }
            AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (f == null) {
                f = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
            }
            if (f != null && f.isEditable()) {
                return f;
            }
        } catch (Exception e) {
            Log.w(TAG, "findEditableFocus failed: " + e);
        }
        return null;
    }

    private void handleEnter(NoticeSink sink) {
        if (Build.VERSION.SDK_INT < 30) {
            notice(sink, "Android 11 以下不支持回车注入");
            return;
        }
        AccessibilityNodeInfo f = findEditableFocus();
        if (f == null) {
            notice(sink, "没有获得焦点的输入框");
            return;
        }
        if (!f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())) {
            notice(sink, "输入框不支持回车");
        }
    }

    private void handleText(String text, String mode, NoticeSink sink) {
        AccessibilityNodeInfo f = findEditableFocus();
        if (f == null) {
            notice(sink, "没有可编辑的焦点输入框");
            return;
        }
        if (text == null) {
            text = "";
        }
        if (text.length() > MAX_TEXT_CHARS) {
            text = text.substring(0, MAX_TEXT_CHARS);
        }
        CharSequence current = f.getText();
        String base = current == null ? "" : current.toString();
        String next = "set".equals(mode) ? text : base + text;
        if (!setText(f, next)) {
            notice(sink, "输入框拒绝写入文本");
        }
    }

    private void handleDelete(NoticeSink sink) {
        AccessibilityNodeInfo f = findEditableFocus();
        if (f == null) {
            notice(sink, "没有可编辑的焦点输入框");
            return;
        }
        CharSequence current = f.getText();
        if (current == null || current.length() == 0) {
            return;
        }
        String s = current.toString();
        int cut;
        try {
            cut = s.offsetByCodePoints(s.length(), -1);
        } catch (Exception e) {
            cut = s.length() - 1;
        }
        String next = s.substring(0, Math.max(0, cut));
        if (!setText(f, next)) {
            notice(sink, "输入框拒绝写入文本");
        }
    }

    /** ACTION_SET_TEXT then move the cursor to the end of the text. */
    private boolean setText(AccessibilityNodeInfo node, String text) {
        try {
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return false;
            }
            try {
                Bundle sel = new Bundle();
                int end = text.length();
                sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, end);
                sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end);
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel);
            } catch (Exception ignored) {
                // cursor placement is best effort
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "setText failed: " + e);
            return false;
        }
    }

    private static void notice(NoticeSink sink, String message) {
        if (sink != null) {
            sink.notice(message);
        }
    }
}
