package dev.yg.lancast;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Point;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Process;
import android.util.Log;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Foreground service that mirrors the display into an H.264 encoder, optionally captures system
 * playback audio, and streams both over the LanCast TCP protocol (port 27183).
 */
public class CaptureService extends Service {
    private static final String TAG = "LanCast";

    public static final String ACTION_START = "dev.yg.lancast.action.START";
    public static final String ACTION_STOP = "dev.yg.lancast.action.STOP";

    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_RESULT_DATA = "resultData";
    public static final String EXTRA_FPS = "fps";
    public static final String EXTRA_BITRATE_MBPS = "bitrateMbps";
    public static final String EXTRA_AUDIO = "audio";
    public static final String EXTRA_PAIRING_CODE = "pairingCode";

    public static final int PORT = StreamServer.DEFAULT_PORT;

    private static final String CHANNEL_ID = "lancast_stream";
    private static final int NOTIFICATION_ID = 27183;
    private static final long SIZE_CHECK_INTERVAL_MS = 250;
    private static final long REBUILD_COOLDOWN_MS = 800;

    private static final int AUDIO_SAMPLE_RATE = AudioCapture.SAMPLE_RATE;
    private static final int AUDIO_CHANNELS = AudioCapture.CHANNELS;

    /** Immutable snapshot of the service state, polled by MainActivity. */
    public static final class Snapshot {
        public boolean running;
        public boolean clientConnected;
        public String clientAddress;
        public int width;
        public int height;
        public int fps;
        public int bitrateMbps;
        public boolean audioRequested;
        public boolean audioActive;
        public String audioError;
        public long videoDropped;
        public long audioDropped;
        public String error;
        public String encoderName;
        public String sessionId;
        public long uptimeMs;
    }

    private static volatile Snapshot snapshot = new Snapshot();

    public static Snapshot getSnapshot() {
        return snapshot;
    }

    private static final class StreamConfig {
        final int width;
        final int height;
        final List<byte[]> sps;
        final List<byte[]> pps;

        StreamConfig(int width, int height, List<byte[]> sps, List<byte[]> pps) {
            this.width = width;
            this.height = height;
            this.sps = Collections.unmodifiableList(new ArrayList<>(sps));
            this.pps = Collections.unmodifiableList(new ArrayList<>(pps));
        }
    }

    // ---- configuration from the start intent ----
    private int resultCode;
    private Intent resultData;
    private int fps = 60;
    private int bitrateMbps = 16;
    private boolean audioRequested;
    private String pairingCode = "";

    // ---- lifecycle ----
    private final Object opLock = new Object();
    private HandlerThread mgrThread;
    private Handler mgrHandler;
    private volatile boolean running;
    private volatile boolean startInProgress;
    private volatile boolean destroyed;
    private volatile String lastError;
    private volatile String sessionId;
    private long startedAt;

    // ---- pipeline ----
    private volatile MediaProjection projection;
    private MediaProjection.Callback projectionCallback;
    /** 整个串流会话只创建一次；旋转/分辨率变化通过 resize + setSurface 切换编码器。 */
    private VirtualDisplay virtualDisplay;
    private volatile Encoder encoder;
    private volatile AudioCapture audio;
    private volatile StreamServer server;
    private PowerManager.WakeLock wakeLock;
    private PowerManager.WakeLock screenWakeLock;

    private volatile StreamConfig currentConfig;
    private int encWidth;
    private int encHeight;
    private int pendingWidth;
    private int pendingHeight;
    private long lastRebuildAttemptMs;

    private volatile boolean audioActive;
    private volatile String audioError;

    private final AtomicLong lastVideoPtsUs = new AtomicLong(0);

    // ------------------------------------------------------------------
    // Service lifecycle
    // ------------------------------------------------------------------

    @Override
    public void onCreate() {
        super.onCreate();
        mgrThread = new HandlerThread("LanCast-mgr", Process.THREAD_PRIORITY_DISPLAY);
        mgrThread.start();
        mgrHandler = new Handler(mgrThread.getLooper());
        createNotificationChannel();
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        synchronized (opLock) {
            running = false;
            cleanupLocked();
        }
        publish();
        HandlerThread t = mgrThread;
        if (t != null) {
            t.quitSafely();
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            mgrHandler.post(() -> {
                stopStreaming();
                stopSelf();
            });
            return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(action)) {
            return START_NOT_STICKY;
        }
        if (running || startInProgress) {
            Log.w(TAG, "ignoring duplicate start request");
            return START_NOT_STICKY;
        }

        // Android 14+: the mediaProjection FGS type must be active before getMediaProjection().
        try {
            startForeground(NOTIFICATION_ID, buildNotification("准备中…"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } catch (Exception e) {
            Log.e(TAG, "startForeground failed", e);
            lastError = "前台服务启动失败：" + e;
            publish();
            stopSelf();
            return START_NOT_STICKY;
        }

        resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        //noinspection deprecation
        resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        int wantFps = intent.getIntExtra(EXTRA_FPS, 60);
        fps = wantFps == 30 ? 30 : 60;
        int wantBitrate = intent.getIntExtra(EXTRA_BITRATE_MBPS, 16);
        bitrateMbps = (wantBitrate == 8 || wantBitrate == 16 || wantBitrate == 24) ? wantBitrate : 16;
        audioRequested = intent.getBooleanExtra(EXTRA_AUDIO, true);
        String code = intent.getStringExtra(EXTRA_PAIRING_CODE);
        pairingCode = code != null ? code : "";
        if (pairingCode.length() != 10) {
            pairingCode = LanCastPrefs.getPairingCode(this);
        }

        startInProgress = true;
        mgrHandler.post(this::startStreaming);
        return START_NOT_STICKY;
    }

    private void startStreaming() {
        try {
            synchronized (opLock) {
                if (running || destroyed) {
                    return;
                }
                lastError = null;
                audioError = null;
                audioActive = false;
                startedAt = System.currentTimeMillis();
                sessionId = AuthCrypto.randomHex(4);

                if (resultData == null || resultCode == 0) {
                    throw new IllegalStateException("缺少屏幕捕获授权");
                }
                MediaProjectionManager mpm =
                        (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
                if (mpm == null) {
                    throw new IllegalStateException("MediaProjectionManager 不可用");
                }
                MediaProjection mp = mpm.getMediaProjection(resultCode, resultData);
                if (mp == null) {
                    throw new IllegalStateException("MediaProjection 授权无效（可能已过期）");
                }
                resultData = null;
                projection = mp;
                projectionCallback = new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        Log.i(TAG, "MediaProjection stopped by system/user");
                        mgrHandler.post(() -> {
                            stopStreaming();
                            stopSelf();
                        });
                    }
                };
                mp.registerCallback(projectionCallback, mgrHandler);

                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LanCast:stream");
                    wakeLock.setReferenceCounted(false);
                    wakeLock.acquire();
                    // 保持屏幕常亮（变暗但不自动熄灭），否则主机息屏后画面与注入都会中断。
                    // 不设置 ACQUIRE_CAUSES_WAKEUP：用户手动锁屏时不会强行点亮。
                    try {
                        //noinspection deprecation
                        screenWakeLock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "LanCast:screen");
                        screenWakeLock.setReferenceCounted(false);
                        screenWakeLock.acquire();
                    } catch (Exception e) {
                        Log.w(TAG, "screen wake lock unavailable: " + e);
                        screenWakeLock = null;
                    }
                }

                StreamServer srv = new StreamServer(pairingCode, PORT, serverListener);
                srv.start();
                server = srv;

                if (audioRequested) {
                    startAudioLocked();
                } else {
                    audioActive = false;
                }

                Point size = DisplayUtil.getRealSize(this);
                encWidth = align(size.x);
                encHeight = align(size.y);
                running = true;

                Encoder e = new Encoder(encWidth, encHeight);
                if (!e.prepare()) {
                    String err = e.lastError != null ? e.lastError : "编码器启动失败";
                    running = false;
                    throw new IllegalStateException(err);
                }
                encoder = e;
                int density = getResources().getDisplayMetrics().densityDpi;
                int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
                        | DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC;
                VirtualDisplay vd = projection.createVirtualDisplay("LanCast",
                        encWidth, encHeight, density, flags, e.inputSurface, null, mgrHandler);
                if (vd == null) {
                    running = false;
                    throw new IllegalStateException("创建虚拟屏幕失败");
                }
                virtualDisplay = vd;
                e.startOutput();
                e.requestSyncFrame();

                pendingWidth = 0;
                pendingHeight = 0;
                lastRebuildAttemptMs = 0;
                mgrHandler.postDelayed(sizeCheck, SIZE_CHECK_INTERVAL_MS);
                Log.i(TAG, "streaming started: " + encWidth + "x" + encHeight + " @" + fps
                        + "fps " + bitrateMbps + "Mbps audio=" + audioActive);

                if (audioRequested && !audioActive && audioError != null) {
                    srv.sendStatus(noticeJson("warn", "音频未开启：" + audioError));
                }
                srv.sendStatus(noticeJson("info", "已开始串流"));
                publish();
            }
        } catch (Exception ex) {
            Log.e(TAG, "startStreaming failed", ex);
            lastError = ex.getMessage() != null ? ex.getMessage() : ex.toString();
            synchronized (opLock) {
                running = false;
                cleanupLocked();
            }
            publish();
            stopSelf();
        } finally {
            startInProgress = false;
        }
    }

    private void startAudioLocked() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            audioError = "未授予录音权限";
            audioActive = false;
            return;
        }
        AudioCapture a = new AudioCapture(projection, (ptsUs, data, len) -> {
            StreamServer srv = server;
            if (srv != null && srv.hasClient()) {
                srv.sendAudio(ProtocolFrames.buildAudioFrame(ptsUs, data, 0, len));
            }
        }, this::onAudioStopped);
        String err = a.start();
        if (err != null) {
            audioError = err;
            audioActive = false;
            a.release();
            Log.w(TAG, "audio disabled: " + err);
        } else {
            audio = a;
            audioActive = true;
            audioError = null;
        }
    }

    private void stopStreaming() {
        synchronized (opLock) {
            boolean anything = running || startInProgress || projection != null
                    || encoder != null || server != null;
            running = false;
            cleanupLocked();
            if (anything) {
                publish();
            }
        }
    }

    /** Releases every pipeline component. Idempotent. Caller holds opLock (or is onDestroy). */
    private void cleanupLocked() {
        Handler h = mgrHandler;
        if (h != null) {
            h.removeCallbacks(sizeCheck);
        }
        VirtualDisplay vd = virtualDisplay;
        virtualDisplay = null;
        if (vd != null) {
            try {
                vd.setSurface(null);
            } catch (Exception ignored) {
                // ignore
            }
            try {
                vd.release();
            } catch (Exception ignored) {
                // ignore
            }
        }
        Encoder e = encoder;
        encoder = null;
        if (e != null) {
            e.release();
        }
        AudioCapture a = audio;
        audio = null;
        if (a != null) {
            a.release();
        }
        StreamServer srv = server;
        server = null;
        if (srv != null) {
            srv.stop();
        }
        MediaProjection mp = projection;
        MediaProjection.Callback cb = projectionCallback;
        projection = null;
        projectionCallback = null;
        if (mp != null) {
            try {
                if (cb != null) {
                    mp.unregisterCallback(cb);
                }
            } catch (Exception ignored) {
                // ignore
            }
            try {
                mp.stop();
            } catch (Exception ignored) {
                // ignore
            }
        }
        PowerManager.WakeLock wl = wakeLock;
        wakeLock = null;
        if (wl != null) {
            try {
                if (wl.isHeld()) {
                    wl.release();
                }
            } catch (Exception ignored) {
                // ignore
            }
        }
        PowerManager.WakeLock swl = screenWakeLock;
        screenWakeLock = null;
        if (swl != null) {
            try {
                if (swl.isHeld()) {
                    swl.release();
                }
            } catch (Exception ignored) {
                // ignore
            }
        }
        currentConfig = null;
        audioActive = false;
    }

    // ------------------------------------------------------------------
    // Display size polling / rotation
    // ------------------------------------------------------------------

    private final Runnable sizeCheck = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            try {
                Point p = DisplayUtil.getRealSize(CaptureService.this);
                int w = align(p.x);
                int h = align(p.y);
                if (w != encWidth || h != encHeight) {
                    // 连续两次看到同一个新尺寸才切换，避开旋转过程中的瞬时尺寸。
                    if (w == pendingWidth && h == pendingHeight) {
                        long now = System.currentTimeMillis();
                        if (now - lastRebuildAttemptMs >= REBUILD_COOLDOWN_MS) {
                            Log.i(TAG, "display size stable: " + encWidth + "x" + encHeight
                                    + " -> " + w + "x" + h);
                            pendingWidth = 0;
                            pendingHeight = 0;
                            rebuildEncoder(w, h);
                        }
                    } else {
                        pendingWidth = w;
                        pendingHeight = h;
                    }
                } else {
                    pendingWidth = 0;
                    pendingHeight = 0;
                    if (server != null && server.hasClient()) {
                        publish();
                    }
                }
            } catch (Exception ex) {
                Log.w(TAG, "size check failed", ex);
            }
            if (running) {
                mgrHandler.postDelayed(this, SIZE_CHECK_INTERVAL_MS);
            }
        }
    };

    /**
     * 仅由 manager 线程调用。只复用同一个 VirtualDisplay：
     * 新建编码器 → resize + setSurface 切换 → 旧编码器停止。
     * 这样不会因为旋转而重建 MediaProjection 虚拟屏；失败时保留旧编码器并返回，
     * 由 sizeCheck 在冷却后重试，而不是结束串流。
     */
    private void rebuildEncoder(int w, int h) {
        synchronized (opLock) {
            if (!running) {
                return;
            }
            VirtualDisplay vd = virtualDisplay;
            if (vd == null) {
                return;
            }
            Encoder old = encoder;
            Encoder e = new Encoder(w, h);
            lastRebuildAttemptMs = System.currentTimeMillis();
            if (!e.prepare()) {
                String msg = e.lastError != null ? e.lastError : "编码器初始化失败";
                Log.w(TAG, "encoder rebuild prepare failed for " + w + "x" + h + ": " + msg);
                lastError = msg;
                notifyWarn("切换画幅暂时失败，保留原画面并自动重试：" + msg);
                publish();
                return;
            }
            // 先切换引用：旧编码器此后即使再吐出帧也会被 handleOutput 丢弃。
            encoder = e;
            boolean resized = false;
            try {
                if (w != encWidth || h != encHeight) {
                    int density = getResources().getDisplayMetrics().densityDpi;
                    vd.resize(w, h, density);
                    resized = true;
                }
                vd.setSurface(e.inputSurface);
            } catch (Exception ex) {
                Log.w(TAG, "virtual display surface/rotation switch failed", ex);
                // 回滚到旧编码器：恢复引用、旧 surface 和旧尺寸。
                encoder = old;
                try {
                    if (old != null && old.inputSurface != null) {
                        vd.setSurface(old.inputSurface);
                        if (resized) {
                            vd.resize(encWidth, encHeight,
                                    getResources().getDisplayMetrics().densityDpi);
                        }
                        old.requestSyncFrame();
                    }
                } catch (Exception rollbackEx) {
                    Log.w(TAG, "rollback virtual display failed", rollbackEx);
                }
                e.release();
                String msg = ex.getMessage() != null ? ex.getMessage() : ex.toString();
                lastError = "切换画幅失败：" + msg;
                notifyWarn("切换画幅失败，保留原画面并自动重试：" + msg);
                publish();
                return;
            }
            encWidth = w;
            encHeight = h;
            lastError = null;
            e.startOutput();
            e.requestSyncFrame();
            if (old != null) {
                old.release();
            }
            Log.i(TAG, "encoder rebuilt: " + w + "x" + h + " (shared VirtualDisplay kept)");
            publish();
        }
    }

    private void notifyWarn(String msg) {
        StreamServer srv = server;
        if (srv != null) {
            srv.sendStatus(noticeJson("warn", msg));
        }
    }

    private static int align(int v) {
        int a = (v / 8) * 8;
        return Math.max(16, a);
    }

    // ------------------------------------------------------------------
    // Server callbacks
    // ------------------------------------------------------------------

    private final StreamServer.Listener serverListener = new StreamServer.Listener() {
        @Override
        public String buildConfigJson() {
            return CaptureService.this.buildConfigJson();
        }

        @Override
        public void onClientConnected(StreamServer.Session session) {
            requestKeyframe();
            publish();
        }

        @Override
        public void onClientDisconnected(StreamServer.Session session) {
            publish();
        }

        @Override
        public void onControl(StreamServer.Session session, JSONObject message) {
            handleControl(session, message);
        }
    };

    private void handleControl(StreamServer.Session session, JSONObject o) {
        String t = o.optString("t", "");
        switch (t) {
            case "ping":
                session.sendStatus("{\"t\":\"pong\"}");
                break;
            case "keyframe":
                requestKeyframe();
                break;
            case "down":
            case "move":
            case "up":
            case "cancel":
            case "key":
            case "text": {
                InputAccessibilityService svc = InputAccessibilityService.getInstance();
                boolean isKeyOrText = "key".equals(t) || "text".equals(t);
                if (svc == null) {
                    if (isKeyOrText) {
                        session.sendNotice("无障碍服务未开启，请在主机端设置中启用“LanCast 远程输入”");
                    }
                    break;
                }
                svc.handle(o, session::sendNotice);
                break;
            }
            default:
                break;
        }
    }

    private void requestKeyframe() {
        Encoder e = encoder;
        if (e != null) {
            e.requestSyncFrame();
        }
    }

    private void onEncoderConfig(Encoder from, int w, int h, List<byte[]> sps, List<byte[]> pps) {
        if (from != encoder) {
            return;
        }
        currentConfig = new StreamConfig(w, h, sps, pps);
        String json = buildConfigJson();
        Log.i(TAG, "encoder config: " + w + "x" + h + " sps=" + sps.size() + " pps=" + pps.size());
        StreamServer srv = server;
        if (srv != null) {
            srv.updateConfig(json);
        }
        // CONFIG 之后立刻保证有一个 IDR：首次连接、旋转切换和 SPS/PPS 变化都需要。
        from.requestSyncFrame();
        publish();
    }

    private void onEncoderDied(Encoder from, String message) {
        Handler h = mgrHandler;
        if (h == null) {
            return;
        }
        h.post(() -> {
            synchronized (opLock) {
                if (!running || encoder != from) {
                    return;
                }
                Log.e(TAG, "encoder died, rebuilding: " + message);
                lastError = "编码器异常，正在重建：" + message;
                // 复用同一个 VirtualDisplay 重建编码器；失败会保留错误并允许后续重试，
                // 不因为一次编码器错误就结束整个串流会话。
                rebuildEncoder(encWidth, encHeight);
                notifyWarn("编码器异常，已尝试自动恢复：" + message);
            }
        });
        // 若重建失败（encoder 仍指向已死的旧实例），冷却后继续尝试（最多 10 次）。
        retryDeadEncoder(from, h, 0);
    }

    private void retryDeadEncoder(Encoder from, Handler h, int attempt) {
        if (attempt >= 10) {
            return;
        }
        h.postDelayed(() -> {
            synchronized (opLock) {
                if (!running || encoder != from) {
                    return;
                }
                lastRebuildAttemptMs = 0;
                rebuildEncoder(encWidth, encHeight);
                if (encoder == from) {
                    retryDeadEncoder(from, h, attempt + 1);
                }
            }
        }, 1500);
    }

    private void onAudioStopped(String reason) {
        Handler h = mgrHandler;
        if (h == null) {
            return;
        }
        h.post(() -> {
            synchronized (opLock) {
                AudioCapture a = audio;
                audio = null;
                if (a != null) {
                    a.release();
                }
                if (audioActive) {
                    audioActive = false;
                    audioError = reason;
                    Log.w(TAG, "audio stopped: " + reason);
                    StreamServer srv = server;
                    if (srv != null) {
                        srv.sendStatus("{\"t\":\"audio\",\"enabled\":false}");
                    }
                    publish();
                }
            }
        });
    }

    private String buildConfigJson() {
        StreamConfig cfg = currentConfig;
        String sid = sessionId;
        if (cfg == null || sid == null) {
            return null;
        }
        try {
            JSONObject o = new JSONObject();
            o.put("v", 1);
            o.put("session", sid);
            o.put("codec", "h264");
            o.put("width", cfg.width);
            o.put("height", cfg.height);
            o.put("fps", fps);
            o.put("bitrate", bitrateMbps * 1_000_000);
            JSONArray spsArr = new JSONArray();
            for (byte[] b : cfg.sps) {
                spsArr.put(Base64.getEncoder().encodeToString(b));
            }
            JSONArray ppsArr = new JSONArray();
            for (byte[] b : cfg.pps) {
                ppsArr.put(Base64.getEncoder().encodeToString(b));
            }
            o.put("sps", spsArr);
            o.put("pps", ppsArr);
            o.put("audio", audioActive);
            o.put("sampleRate", AUDIO_SAMPLE_RATE);
            o.put("channels", AUDIO_CHANNELS);
            o.put("audioFormat", "s16le");
            return o.toString();
        } catch (JSONException e) {
            Log.e(TAG, "buildConfigJson failed", e);
            return null;
        }
    }

    private static String noticeJson(String level, String msg) {
        try {
            JSONObject o = new JSONObject();
            o.put("t", "notice");
            o.put("level", level);
            o.put("msg", msg);
            return o.toString();
        } catch (JSONException e) {
            return "{\"t\":\"notice\",\"level\":\"info\",\"msg\":\"\"}";
        }
    }

    private static void sendNotice(StreamServer.Session session, String level, String msg) {
        if (session != null) {
            session.sendStatus(noticeJson(level, msg));
        }
    }

    private void publish() {
        Snapshot s = new Snapshot();
        StreamServer srv = server;
        StreamServer.Stats st = srv != null ? srv.stats() : null;
        StreamConfig cfg = currentConfig;
        Encoder e = encoder;
        s.running = running;
        s.clientConnected = srv != null && srv.hasClient();
        s.clientAddress = srv != null ? srv.clientAddress() : null;
        s.width = cfg != null ? cfg.width : encWidth;
        s.height = cfg != null ? cfg.height : encHeight;
        s.fps = fps;
        s.bitrateMbps = bitrateMbps;
        s.audioRequested = audioRequested;
        s.audioActive = audioActive;
        s.audioError = audioError;
        s.videoDropped = st != null ? st.videoDropped : 0;
        s.audioDropped = st != null ? st.audioDropped : 0;
        s.error = lastError;
        s.encoderName = e != null ? e.codecName : null;
        s.sessionId = sessionId;
        s.uptimeMs = running ? Math.max(0, System.currentTimeMillis() - startedAt) : 0;
        snapshot = s;
    }

    // ------------------------------------------------------------------
    // Notification
    // ------------------------------------------------------------------

    private void createNotificationChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "LanCast 串流",
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("LanCast 屏幕与音频串流服务");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, piFlags);
        Intent stop = new Intent(this, CaptureService.class);
        stop.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop, piFlags);
        Notification.Action stopAction = new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat_lancast),
                "停止串流", stopPi).build();
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_lancast)
                .setContentTitle("LanCast 正在串流")
                .setContentText(text + " · 端口 " + PORT)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(pi)
                .addAction(stopAction)
                .setShowWhen(false)
                .build();
    }

    // ------------------------------------------------------------------
    // Encoder (one per resolution generation)
    // ------------------------------------------------------------------

    private final class Encoder {
        final int width;
        final int height;

        MediaCodec codec;
        Surface inputSurface;
        Thread thread;
        volatile boolean active = true;
        String lastError;
        volatile String codecName = "";

        private final List<byte[]> sps = new ArrayList<>();
        private final List<byte[]> pps = new ArrayList<>();
        private List<byte[]> sentSps = new ArrayList<>();
        private List<byte[]> sentPps = new ArrayList<>();
        private boolean configSent;
        private boolean ptsDecided;
        private long ptsOffsetUs;

        Encoder(int width, int height) {
            this.width = width;
            this.height = height;
        }

        /** 只创建编码器与输入 Surface，不接触 VirtualDisplay。 */
        boolean prepare() {
            try {
                codec = createConfiguredCodec();
                try {
                    codecName = codec.getName();
                } catch (Exception ignored) {
                    // name is only informational
                }
                inputSurface = codec.createInputSurface();
                codec.start();
                return true;
            } catch (Exception e) {
                Log.e(TAG, "encoder prepare failed", e);
                lastError = e.getMessage() != null ? e.getMessage() : e.toString();
                release();
                return false;
            }
        }

        /** VirtualDisplay 已切到本编码器的 inputSurface 后再启动输出线程。 */
        void startOutput() {
            if (thread != null || codec == null) {
                return;
            }
            thread = new Thread(this::loop, "LanCast-video");
            thread.setDaemon(true);
            thread.start();
        }

        private MediaCodec createConfiguredCodec() throws Exception {
            MediaCodec c = createSurfaceEncoder();
            Exception last = null;
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    MediaFormat format = buildFormat(attempt);
                    if (attempt > 0) {
                        c.reset();
                    }
                    c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    return c;
                } catch (Exception e) {
                    last = e;
                    Log.w(TAG, "encoder configure attempt " + attempt + " failed: " + e.getMessage());
                }
            }
            try {
                c.release();
            } catch (Exception ignored) {
                // ignore
            }
            throw last != null ? last : new IllegalStateException("encoder configure failed");
        }

        /** Picks the first AVC encoder that advertises Surface input; falls back to the platform default. */
        private MediaCodec createSurfaceEncoder() {
            try {
                MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
                for (MediaCodecInfo info : list.getCodecInfos()) {
                    if (!info.isEncoder()) {
                        continue;
                    }
                    for (String type : info.getSupportedTypes()) {
                        if (!MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(type)) {
                            continue;
                        }
                        MediaCodecInfo.CodecCapabilities cap = info.getCapabilitiesForType(type);
                        for (int color : cap.colorFormats) {
                            if (color == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) {
                                return MediaCodec.createByCodecName(info.getName());
                            }
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "encoder enumeration failed, using default: " + e);
            }
            try {
                return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            } catch (Exception e) {
                throw new IllegalStateException("没有可用的 H.264 编码器", e);
            }
        }

        /**
         * Attempt 0: Baseline profile + level, CBR, repeat-previous-frame.
         * Attempt 1: same without profile (some encoders reject profile/level).
         * Attempt 2: minimal format (colour format, bitrate, fps, I-frame interval).
         */
        private MediaFormat buildFormat(int attempt) {
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            f.setInteger(MediaFormat.KEY_BIT_RATE, bitrateMbps * 1_000_000);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            if (attempt <= 1) {
                f.setInteger(MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
                f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L); // static screen: 10 fps repeats
                if (Build.VERSION.SDK_INT >= 30) {
                    f.setInteger(MediaFormat.KEY_PRIORITY, 0); // realtime
                }
            }
            if (attempt == 0) {
                f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
                f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel51);
            }
            return f;
        }

        void requestSyncFrame() {
            MediaCodec c = codec;
            if (!active || c == null) {
                return;
            }
            try {
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                c.setParameters(b);
            } catch (Exception e) {
                Log.w(TAG, "requestSyncFrame failed: " + e);
            }
        }

        private void loop() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            String failure = null;
            while (active) {
                MediaCodec c = codec;
                if (c == null) {
                    break;
                }
                try {
                    int idx = c.dequeueOutputBuffer(info, 10_000);
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        continue;
                    }
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        onOutputFormat(c.getOutputFormat());
                        continue;
                    }
                    if (idx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED || idx < 0) {
                        continue;
                    }
                    try {
                        handleOutput(c, idx, info);
                    } finally {
                        try {
                            c.releaseOutputBuffer(idx, false);
                        } catch (Exception ignored) {
                            // ignore
                        }
                    }
                } catch (IllegalStateException e) {
                    if (active) {
                        failure = e.getMessage() != null ? e.getMessage() : "IllegalStateException";
                    }
                    break;
                } catch (Exception e) {
                    if (active) {
                        failure = e.getMessage() != null ? e.getMessage() : e.toString();
                    }
                    break;
                }
            }
            if (active && failure != null) {
                Log.e(TAG, "encoder loop failed: " + failure);
                onEncoderDied(this, failure);
            }
        }

        private void onOutputFormat(MediaFormat format) {
            List<byte[]> csps = new ArrayList<>();
            List<byte[]> cpps = new ArrayList<>();
            byte[] csd0 = getByteBufferBytes(format, "csd-0");
            byte[] csd1 = getByteBufferBytes(format, "csd-1");
            if (csd0 != null) {
                ProtocolFrames.parseCsd(csd0, csd0.length, csps, cpps);
            }
            if (csd1 != null) {
                ProtocolFrames.parseCsd(csd1, csd1.length, csps, cpps);
            }
            synchronized (this) {
                if (!csps.isEmpty()) {
                    sps.clear();
                    sps.addAll(csps);
                }
                if (!cpps.isEmpty()) {
                    pps.clear();
                    pps.addAll(cpps);
                }
                if (!sps.isEmpty() && !pps.isEmpty()) {
                    publishConfigLocked();
                }
            }
        }

        private void handleOutput(MediaCodec c, int index, MediaCodec.BufferInfo info) {
            // 旋转切换后，旧编码器可能还有最后一两帧在途；直接丢弃。
            if (Encoder.this != CaptureService.this.encoder) {
                return;
            }
            if (info.size <= 0) {
                return;
            }
            ByteBuffer buf = c.getOutputBuffer(index);
            if (buf == null) {
                return;
            }
            byte[] data = new byte[info.size];
            try {
                buf.position(info.offset);
                buf.limit(info.offset + info.size);
                buf.get(data);
            } catch (Exception e) {
                Log.w(TAG, "cannot read output buffer: " + e);
                return;
            }
            boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
            boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;

            if (isConfig) {
                List<byte[]> fsps = new ArrayList<>();
                List<byte[]> fpps = new ArrayList<>();
                ProtocolFrames.parseCsd(data, data.length, fsps, fpps);
                synchronized (this) {
                    mergeNals(sps, fsps);
                    mergeNals(pps, fpps);
                    if (!sps.isEmpty() && !pps.isEmpty()) {
                        publishConfigLocked();
                    }
                }
                return;
            }

            // --- timestamp anchoring: per codec generation, unify into System.nanoTime() domain ---
            if (!ptsDecided) {
                long nowUs = System.nanoTime() / 1000L;
                long diff = nowUs - info.presentationTimeUs;
                if (diff > -5_000_000L && diff < 5_000_000L) {
                    // Encoder PTS already lives on the System.nanoTime() timeline.
                    ptsOffsetUs = 0;
                } else {
                    // Arbitrary encoder origin: anchor it to now so audio and video share one clock.
                    ptsOffsetUs = diff;
                }
                ptsDecided = true;
            }
            long ptsUs = info.presentationTimeUs + ptsOffsetUs;
            long prev = lastVideoPtsUs.get();
            if (ptsUs <= prev) {
                ptsUs = prev + 1;
            }
            lastVideoPtsUs.set(ptsUs);

            List<byte[]> fsps = new ArrayList<>();
            List<byte[]> fpps = new ArrayList<>();
            byte[] frame = ProtocolFrames.buildVideoFrame(ptsUs, isKey, data, 0, data.length, fsps, fpps);

            synchronized (this) {
                boolean changed = mergeNals(sps, fsps);
                changed |= mergeNals(pps, fpps);
                if (!configSent || changed) {
                    if (!sps.isEmpty() && !pps.isEmpty()) {
                        publishConfigLocked();
                    }
                }
                if (!configSent) {
                    // Never send video before its CONFIG.
                    return;
                }
            }
            StreamServer srv = server;
            if (srv != null) {
                sentAnyFrame = true;
                srv.sendVideo(frame, isKey);
            }
        }

        /** Caller holds {@code this} monitor. */
        private void publishConfigLocked() {
            boolean changed = !configSent
                    || !sameNals(sentSps, sps) || !sameNals(sentPps, pps);
            if (!changed) {
                return;
            }
            sentSps = copyList(sps);
            sentPps = copyList(pps);
            configSent = true;
            onEncoderConfig(this, width, height, sentSps, sentPps);
        }

        volatile boolean sentAnyFrame;

        void release() {
            active = false;
            Thread t = thread;
            thread = null;
            if (t != null && t != Thread.currentThread()) {
                try {
                    t.interrupt();
                    t.join(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            Surface s = inputSurface;
            inputSurface = null;
            if (s != null) {
                try {
                    s.release();
                } catch (Exception ignored) {
                    // ignore
                }
            }
            MediaCodec c = codec;
            codec = null;
            if (c != null) {
                try {
                    c.stop();
                } catch (Exception ignored) {
                    // ignore
                }
                try {
                    c.release();
                } catch (Exception ignored) {
                    // ignore
                }
            }
        }
    }

    private static byte[] getByteBufferBytes(MediaFormat format, String key) {
        try {
            ByteBuffer b = format.getByteBuffer(key);
            if (b == null) {
                return null;
            }
            ByteBuffer dup = b.duplicate();
            byte[] out = new byte[dup.remaining()];
            dup.get(out);
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    private static List<byte[]> copyList(List<byte[]> src) {
        List<byte[]> out = new ArrayList<>(src.size());
        for (byte[] b : src) {
            out.add(Arrays.copyOf(b, b.length));
        }
        return out;
    }

    private static boolean mergeNals(List<byte[]> dst, List<byte[]> add) {
        boolean changed = false;
        for (byte[] a : add) {
            boolean found = false;
            for (byte[] b : dst) {
                if (Arrays.equals(a, b)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                dst.add(Arrays.copyOf(a, a.length));
                changed = true;
            }
        }
        return changed;
    }

    private static boolean sameNals(List<byte[]> a, List<byte[]> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (!Arrays.equals(a.get(i), b.get(i))) {
                return false;
            }
        }
        return true;
    }
}
