package dev.yg.lancast;

import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * TCP server on 0.0.0.0:27183 implementing the LanCast v1 handshake and framing.
 *
 * One active client at a time: a newly authenticated connection takes over and the old socket
 * is closed. Failed handshakes never touch the current client. Each session has its own writer
 * thread and bounded queues so a slow network never blocks the encoder or the audio capture.
 */
public final class StreamServer {
    private static final String TAG = "LanCast";

    public static final int DEFAULT_PORT = 27183;
    private static final int HANDSHAKE_TIMEOUT_MS = 10_000;
    private static final int MAX_HANDSHAKE_CONNECTIONS = 8;
    private static final int MAX_LINE_BYTES = 128;

    private static final int MAX_VIDEO_PACKETS = 120;          // ~2 s at 60 fps
    private static final long MAX_VIDEO_BYTES = 8L * 1024 * 1024;
    private static final int MAX_AUDIO_PACKETS = 100;          // ~2 s at 20 ms blocks
    private static final int MAX_AUDIO_LINK_PACKETS = 24;      // 独立音频通道：最多约 0.48 s
    private static final int MAX_STATUS_PACKETS = 64;

    private static final int KIND_VIDEO = 0;
    private static final int KIND_AUDIO = 1;
    private static final int KIND_CONFIG = 2;
    private static final int KIND_STATUS = 3;

    public interface Listener {
        /** Current CONFIG JSON built from live encoder/audio state, or null if no encoder config yet. */
        String buildConfigJson();

        void onClientConnected(Session session);

        void onClientDisconnected(Session session);

        /** Called on the session reader thread. Never block. */
        void onControl(Session session, JSONObject message);
    }

    /** Immutable stats snapshot. */
    public static final class Stats {
        public final long videoDropped;
        public final long audioDropped;
        public final long statusDropped;
        public final long framesQueued;

        Stats(long videoDropped, long audioDropped, long statusDropped, long framesQueued) {
            this.videoDropped = videoDropped;
            this.audioDropped = audioDropped;
            this.statusDropped = statusDropped;
            this.framesQueued = framesQueued;
        }
    }

    private final String pairingCode;
    private final int port;
    private final Listener listener;
    private final Object sessionLock = new Object();
    private final AtomicLong videoDropped = new AtomicLong();
    private final AtomicLong audioDropped = new AtomicLong();
    private final AtomicLong statusDropped = new AtomicLong();
    private final AtomicLong framesQueued = new AtomicLong();
    private volatile AudioLink audioLink;

    private volatile boolean running;
    private volatile Session active;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private ExecutorService workers;

    public StreamServer(String pairingCode, int port, Listener listener) {
        this.pairingCode = pairingCode;
        this.port = port;
        this.listener = listener;
    }

    public int getPort() {
        return port;
    }

    public void start() throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress("0.0.0.0", port), 8);
        serverSocket = ss;
        running = true;
        // 有界握手线程池：慢速/恶意握手最多占满这几个线程，后续连接立即关闭，
        // 避免无限创建线程和堆积未鉴权的 Socket。
        workers = new ThreadPoolExecutor(0, MAX_HANDSHAKE_CONNECTIONS,
                30, TimeUnit.SECONDS, new SynchronousQueue<Runnable>(), new ThreadFactory() {
            private int n;

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "LanCast-conn-" + (n++));
                t.setDaemon(true);
                return t;
            }
        });
        acceptThread = new Thread(() -> acceptLoop(ss), "LanCast-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "listening on 0.0.0.0:" + port);
    }

    public void stop() {
        running = false;
        closeQuietly(serverSocket);
        serverSocket = null;
        Session s;
        AudioLink a;
        synchronized (sessionLock) {
            s = active;
            active = null;
            a = audioLink;
            audioLink = null;
        }
        if (a != null) {
            a.close();
        }
        if (s != null) {
            s.close();
        }
        ExecutorService ex = workers;
        if (ex != null) {
            ex.shutdownNow();
        }
        Thread t = acceptThread;
        if (t != null) {
            t.interrupt();
            try {
                t.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        acceptThread = null;
    }

    public boolean hasClient() {
        Session s = active;
        return s != null && !s.isClosed();
    }

    public String clientAddress() {
        Session s = active;
        return s != null ? s.remote : null;
    }

    public Stats stats() {
        return new Stats(videoDropped.get(), audioDropped.get(), statusDropped.get(), framesQueued.get());
    }

    // ------------------------------------------------------------------
    // Outbound helpers (thread safe, non blocking)
    // ------------------------------------------------------------------

    /** Sends the latest CONFIG to the active client (and drops already queued video frames). */
    public void updateConfig(String configJson) {
        if (configJson == null) {
            return;
        }
        // 与 adopt() 使用同一把锁：保证“新会话安装 + 初始 CONFIG”和配置更新不会互相丢。
        synchronized (sessionLock) {
            Session s = active;
            if (s != null) {
                s.flushVideoAndEnqueueConfig(configJson);
            }
        }
    }

    public void sendVideo(byte[] frame, boolean keyframe) {
        Session s = active;
        if (s == null) {
            return;
        }
        if (s.isClosed()) {
            clearActive(s);
            return;
        }
        s.offerVideo(frame, keyframe);
    }

    public void sendAudio(byte[] frame) {
        Session s = active;
        if (s == null || s.isClosed()) {
            return;
        }
        if (s.splitAudio) {
            // v2 客户端：音频走独立 TCP 连接，不再与视频共享队列和 socket 缓冲。
            AudioLink a = audioLink;
            if (a != null && a.ownerSession == s) {
                a.offer(frame);
            } else {
                audioDropped.incrementAndGet();
            }
        } else {
            // 兼容旧客户端：音频仍复用主连接。
            s.offerAudio(frame);
        }
    }

    public void sendStatus(String json) {
        Session s = active;
        if (s != null && !s.isClosed()) {
            s.offerStatus(json);
        }
    }

    private void clearActive(Session s) {
        synchronized (sessionLock) {
            if (active == s) {
                active = null;
            }
        }
    }

    // ------------------------------------------------------------------
    // Handshake / accept
    // ------------------------------------------------------------------

    private void acceptLoop(ServerSocket ss) {
        while (running) {
            try {
                Socket sock = ss.accept();
                try {
                    workers.execute(() -> handleConnection(sock));
                } catch (RuntimeException rejected) {
                    closeQuietly(sock);
                }
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "accept failed: " + e.getMessage());
                } else {
                    break;
                }
            }
        }
    }

    private void handleConnection(Socket sock) {
        try {
            if (!running) {
                closeQuietly(sock);
                return;
            }
            long deadlineNanos = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(HANDSHAKE_TIMEOUT_MS);
            sock.setTcpNoDelay(true);
            sock.setKeepAlive(true);
            sock.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            try {
                sock.setSendBufferSize(1024 * 1024);
            } catch (Exception ignored) {
                // best effort
            }
            BufferedInputStream bis = new BufferedInputStream(sock.getInputStream(), 16 * 1024);
            OutputStream os = sock.getOutputStream();

            String nonce = AuthCrypto.newNonce();
            os.write(("LANCAST/1 " + nonce + "\n").getBytes(StandardCharsets.US_ASCII));
            os.flush();

            String line = readLine(bis, MAX_LINE_BYTES, sock, deadlineNanos);
            boolean ok = false;
            boolean audioRole = false;
            boolean splitAudio = false;
            if (line != null && line.startsWith("AUTH ")) {
                // AUTH <hmac> [caps]。caps 包含 a2 表示客户端支持独立音频通道。
                String[] parts = line.substring(5).trim().split("\\s+");
                if (parts.length >= 1) {
                    ok = AuthCrypto.verify(pairingCode, nonce, parts[0]);
                }
                for (int i = 1; i < parts.length; i++) {
                    if ("a2".equals(parts[i])) {
                        splitAudio = true;
                    }
                }
            } else if (line != null && line.startsWith("AUDIO ")) {
                audioRole = true;
                ok = AuthCrypto.verify(pairingCode, nonce, line.substring(6).trim());
            }
            if (!ok) {
                Log.w(TAG, "handshake rejected from " + sock.getInetAddress());
                try {
                    os.write("ERR AUTH\n".getBytes(StandardCharsets.US_ASCII));
                    os.flush();
                } catch (IOException ignored) {
                    // client already gone
                }
                closeQuietly(sock);
                return;
            }
            if (!running) {
                closeQuietly(sock);
                return;
            }
            if (audioRole) {
                handleAudioConnection(sock, bis, os);
                return;
            }
            os.write("OK\n".getBytes(StandardCharsets.US_ASCII));
            os.flush();

            // 音频通道不需要大发送缓冲；主通道给视频留 256 KiB 左右即可，
            // 避免 1 MiB 应用层积压把视频本身延迟推高。
            try {
                sock.setSendBufferSize(256 * 1024);
            } catch (Exception ignored) {
                // best effort
            }
            sock.setSoTimeout(0);
            Session session = new Session(this, sock, bis, os, splitAudio);
            adopt(session);
        } catch (SocketTimeoutException e) {
            Log.w(TAG, "handshake timeout");
            closeQuietly(sock);
        } catch (Exception e) {
            Log.w(TAG, "handshake error: " + e);
            closeQuietly(sock);
        }
    }

    /** 客户端已通过 AUDIO <hmac> 鉴权；把这条连接绑定到当前支持独立音频的主会话。 */
    private void handleAudioConnection(Socket sock, InputStream in, OutputStream os) {
        try {
            sock.setSendBufferSize(64 * 1024);
        } catch (Exception ignored) {
            // best effort
        }
        Session owner;
        AudioLink link;
        AudioLink old = null;
        synchronized (sessionLock) {
            owner = active;
            if (!running || owner == null || owner.isClosed() || !owner.splitAudio) {
                owner = null;
                link = null;
            } else {
                link = new AudioLink(owner, sock, in, os);
                old = audioLink;
                audioLink = link;
            }
        }
        if (link == null) {
            try {
                os.write("ERR NO_SESSION\n".getBytes(StandardCharsets.US_ASCII));
                os.flush();
            } catch (IOException ignored) {
                // ignore
            }
            closeQuietly(sock);
            return;
        }
        try {
            os.write("OK\n".getBytes(StandardCharsets.US_ASCII));
            os.flush();
            sock.setSoTimeout(0);
            if (old != null) {
                old.close();
            }
            link.start();
        } catch (IOException e) {
            Log.w(TAG, "audio link handshake failed: " + e);
            link.close();
        }
    }

    private void detachAudioLink(AudioLink link) {
        synchronized (sessionLock) {
            if (audioLink == link) {
                audioLink = null;
            }
        }
    }

    private void adopt(Session session) {
        Session old = null;
        boolean installed = false;
        synchronized (sessionLock) {
            // stop() 之后到达的“已鉴权”连接不得重新成为活动会话。
            if (running) {
                String config = listener.buildConfigJson();
                session.start(config);
                if (!session.isClosed()) {
                    old = active;
                    active = session;
                    installed = true;
                }
            }
        }
        if (!installed) {
            session.close();
            return;
        }
        if (old != null) {
            old.close();
        }
        if (session.isClosed()) {
            return;
        }
        Log.i(TAG, "client authenticated: " + session.remote);
        try {
            listener.onClientConnected(session);
        } catch (Exception e) {
            Log.w(TAG, "onClientConnected failed: " + e);
        }
    }

    /** Reads one CR/LF terminated line of at most maxBytes bytes (excluding line end). */
    private static String readLine(InputStream in, int maxBytes, Socket sock, long deadlineNanos)
            throws IOException {
        StringBuilder sb = new StringBuilder();
        int count = 0;
        while (true) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0) {
                return null;
            }
            // SO_TIMEOUT 每次读都会重置，所以这里每次读取前都按总截止时间重新设置，
            // 防止客户端逐字节慢速发送无限续命。
            long remainingMs = Math.max(1L,
                    TimeUnit.NANOSECONDS.toMillis(remainingNanos) + 1L);
            sock.setSoTimeout((int) Math.min(Integer.MAX_VALUE, remainingMs));
            int b = in.read();
            if (b < 0) {
                return null;
            }
            if (b == '\n') {
                break;
            }
            if (b == '\r') {
                continue;
            }
            if (count >= maxBytes) {
                return null;
            }
            sb.append((char) (b & 0xff));
            count++;
        }
        return sb.toString();
    }

    void dispatchControl(Session session, String json) {
        try {
            JSONObject msg = new JSONObject(json);
            listener.onControl(session, msg);
        } catch (JSONException e) {
            Log.w(TAG, "invalid CONTROL JSON, closing session");
            session.close();
        } catch (Exception e) {
            Log.w(TAG, "onControl failed: " + e);
        }
    }

    void recordVideoDrop() {
        videoDropped.incrementAndGet();
    }

    void recordAudioDrop() {
        audioDropped.incrementAndGet();
    }

    void recordStatusDrop() {
        statusDropped.incrementAndGet();
    }

    void recordFrameQueued() {
        framesQueued.incrementAndGet();
    }

    void onSessionClosed(Session session) {
        boolean wasActive;
        AudioLink link = null;
        synchronized (sessionLock) {
            wasActive = active == session;
            if (wasActive) {
                active = null;
            }
            if (audioLink != null && audioLink.ownerSession == session) {
                link = audioLink;
                audioLink = null;
            }
        }
        if (link != null) {
            link.close();
        }
        if (wasActive) {
            Log.i(TAG, "client disconnected: " + session.remote);
            try {
                listener.onClientDisconnected(session);
            } catch (Exception e) {
                Log.w(TAG, "onClientDisconnected failed: " + e);
            }
        }
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
                // ignore
            }
        }
    }

    private static void closeQuietly(ServerSocket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
                // ignore
            }
        }
    }

    // ------------------------------------------------------------------
    // Session
    // ------------------------------------------------------------------

    public static final class Session {
        private final StreamServer owner;
        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;
        final String remote;
        final boolean splitAudio;

        private final Object qLock = new Object();
        private final ArrayDeque<Packet> queue = new ArrayDeque<>();
        private int videoCount;
        private long videoBytes;
        private int audioCount;
        private int statusCount;
        private boolean ready;
        private volatile boolean closed;

        private Thread rxThread;
        private Thread txThread;

        Session(StreamServer owner, Socket socket, InputStream in, OutputStream out, boolean splitAudio) {
            this.owner = owner;
            this.socket = socket;
            this.in = in;
            this.out = out;
            this.splitAudio = splitAudio;
            this.remote = socket.getInetAddress().getHostAddress() + ":" + socket.getPort();
        }

        public String remote() {
            return remote;
        }

        public boolean isClosed() {
            return closed;
        }

        /** Enqueues a STATUS frame (non-blocking; never blocks the caller). */
        public void sendStatus(String json) {
            offerStatus(json);
        }

        /** Sends a STATUS notice with level=warn. */
        public void sendNotice(String message) {
            try {
                JSONObject o = new JSONObject();
                o.put("t", "notice");
                o.put("level", "warn");
                o.put("msg", message == null ? "" : message);
                offerStatus(o.toString());
            } catch (Exception ignored) {
                // ignore
            }
        }

        /** Queues the initial CONFIG (if any), marks the session ready and starts rx/tx threads. */
        void start(String configJson) {
            synchronized (qLock) {
                if (closed) {
                    return;
                }
                if (configJson != null) {
                    queue.addLast(new Packet(KIND_CONFIG, ProtocolFrames.buildConfigFrame(configJson), false));
                }
                ready = true;
                qLock.notifyAll();
            }
            txThread = new Thread(this::writeLoop, "LanCast-tx");
            txThread.setDaemon(true);
            txThread.start();
            rxThread = new Thread(this::readLoop, "LanCast-rx");
            rxThread.setDaemon(true);
            rxThread.start();
        }

        // ---------------- queue producers ----------------

        void offerVideo(byte[] frame, boolean keyframe) {
            if (frame == null) {
                return;
            }
            int len = frame.length;
            if (len > ProtocolFrames.MAX_PAYLOAD + 5) {
                return;
            }
            synchronized (qLock) {
                if (closed || !ready) {
                    return;
                }
                boolean full = videoCount >= MAX_VIDEO_PACKETS || videoBytes + len > MAX_VIDEO_BYTES;
                if (full) {
                    if (!keyframe) {
                        owner.recordVideoDrop();
                        return;
                    }
                    // Keyframes are kept if at all possible: evict oldest non-key video frames first.
                    while (videoCount > 0
                            && (videoCount >= MAX_VIDEO_PACKETS || videoBytes + len > MAX_VIDEO_BYTES)) {
                        boolean removed = evictOldestVideo(true);
                        if (!removed) {
                            removed = evictOldestVideo(false);
                        }
                        if (!removed) {
                            break;
                        }
                        owner.recordVideoDrop();
                    }
                    if (videoCount >= MAX_VIDEO_PACKETS || videoBytes + len > MAX_VIDEO_BYTES) {
                        owner.recordVideoDrop();
                        return;
                    }
                }
                queue.addLast(new Packet(KIND_VIDEO, frame, keyframe));
                videoCount++;
                videoBytes += len;
                qLock.notifyAll();
            }
        }

        void offerAudio(byte[] frame) {
            if (frame == null) {
                return;
            }
            synchronized (qLock) {
                if (closed || !ready) {
                    return;
                }
                if (audioCount >= MAX_AUDIO_PACKETS) {
                    if (evictOldest(KIND_AUDIO)) {
                        owner.recordAudioDrop();
                    } else {
                        owner.recordAudioDrop();
                        return;
                    }
                }
                queue.addLast(new Packet(KIND_AUDIO, frame, false));
                audioCount++;
                qLock.notifyAll();
            }
        }

        void offerStatus(String json) {
            if (json == null) {
                return;
            }
            byte[] frame;
            try {
                frame = ProtocolFrames.buildStatusFrame(json);
            } catch (RuntimeException e) {
                return;
            }
            synchronized (qLock) {
                if (closed || !ready) {
                    return;
                }
                if (statusCount >= MAX_STATUS_PACKETS) {
                    // Drop the oldest STATUS (never CONFIG/video/audio ordering).
                    if (evictOldest(KIND_STATUS)) {
                        owner.recordStatusDrop();
                    } else {
                        owner.recordStatusDrop();
                        return;
                    }
                }
                queue.addLast(new Packet(KIND_STATUS, frame, false));
                statusCount++;
                qLock.notifyAll();
            }
        }

        /** Drops all queued video (old resolution) and queues a new CONFIG, atomically wrt the queue. */
        void flushVideoAndEnqueueConfig(String json) {
            byte[] frame;
            try {
                frame = ProtocolFrames.buildConfigFrame(json);
            } catch (RuntimeException e) {
                return;
            }
            synchronized (qLock) {
                if (closed) {
                    return;
                }
                Iterator<Packet> it = queue.iterator();
                while (it.hasNext()) {
                    Packet p = it.next();
                    if (p.kind == KIND_VIDEO) {
                        it.remove();
                        videoCount--;
                        videoBytes -= p.data.length;
                    }
                }
                queue.addLast(new Packet(KIND_CONFIG, frame, false));
                qLock.notifyAll();
            }
        }

        private boolean evictOldestVideo(boolean nonKeyOnly) {
            Iterator<Packet> it = queue.iterator();
            while (it.hasNext()) {
                Packet p = it.next();
                if (p.kind == KIND_VIDEO && (!nonKeyOnly || !p.keyframe)) {
                    it.remove();
                    videoCount--;
                    videoBytes -= p.data.length;
                    return true;
                }
            }
            return false;
        }

        private boolean evictOldest(int kind) {
            Iterator<Packet> it = queue.iterator();
            while (it.hasNext()) {
                Packet p = it.next();
                if (p.kind == kind) {
                    it.remove();
                    if (kind == KIND_AUDIO) {
                        audioCount--;
                    } else if (kind == KIND_STATUS) {
                        statusCount--;
                    }
                    return true;
                }
            }
            return false;
        }

        // ---------------- writer ----------------

        private void writeLoop() {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
            try {
                DataOutputStream dos = new DataOutputStream(new BufferedOutputStream(out, 64 * 1024));
                while (true) {
                    Packet p;
                    synchronized (qLock) {
                        while (!closed && queue.isEmpty()) {
                            qLock.wait(1000);
                        }
                        if (closed) {
                            break;
                        }
                        p = takeNextPriorityLocked();
                        if (p == null) {
                            continue;
                        }
                    }
                    dos.write(p.data);
                    dos.flush();
                    owner.recordFrameQueued();
                }
            } catch (Exception e) {
                if (!closed) {
                    Log.d(TAG, "tx ended (" + remote + "): " + e.getMessage());
                }
            } finally {
                close();
            }
        }

        /**
         * 从队列中选下一帧：AUDIO > CONFIG > STATUS > VIDEO。
         * 音频包很小；即便仍走主连接（旧客户端），也不应排在大视频帧后面等队头。
         * 调用者必须持有 qLock。
         */
        private Packet takeNextPriorityLocked() {
            Packet p = pollKindLocked(KIND_AUDIO);
            if (p == null) {
                p = pollKindLocked(KIND_CONFIG);
            }
            if (p == null) {
                p = pollKindLocked(KIND_STATUS);
            }
            if (p == null && !queue.isEmpty()) {
                p = queue.pollFirst();
            }
            if (p != null) {
                if (p.kind == KIND_VIDEO) {
                    videoCount--;
                    videoBytes -= p.data.length;
                } else if (p.kind == KIND_AUDIO) {
                    audioCount--;
                } else if (p.kind == KIND_STATUS) {
                    statusCount--;
                }
            }
            return p;
        }

        private Packet pollKindLocked(int kind) {
            Iterator<Packet> it = queue.iterator();
            while (it.hasNext()) {
                Packet p = it.next();
                if (p.kind == kind) {
                    it.remove();
                    return p;
                }
            }
            return null;
        }

        // ---------------- reader ----------------

        private void readLoop() {
            try {
                DataInputStream din = new DataInputStream(new BufferedInputStream(in, 16 * 1024));
                while (!closed) {
                    int type = din.readUnsignedByte();
                    int len = din.readInt();
                    if (len < 0 || len > ProtocolFrames.MAX_PAYLOAD) {
                        throw new IOException("bad frame length " + len);
                    }
                    if (type == ProtocolFrames.TYPE_CONTROL) {
                        byte[] payload = new byte[len];
                        din.readFully(payload);
                        String json = new String(payload, StandardCharsets.UTF_8);
                        owner.dispatchControl(this, json);
                    } else {
                        skipFully(din, len);
                    }
                }
            } catch (Exception e) {
                if (!closed) {
                    Log.d(TAG, "rx ended (" + remote + "): " + e.getMessage());
                }
            } finally {
                close();
            }
        }

        private static void skipFully(DataInputStream in, int len) throws IOException {
            int remaining = len;
            byte[] scratch = null;
            while (remaining > 0) {
                long skipped = in.skip(remaining);
                if (skipped > 0) {
                    remaining -= (int) skipped;
                } else {
                    if (scratch == null) {
                        scratch = new byte[8192];
                    }
                    int n = in.read(scratch, 0, Math.min(scratch.length, remaining));
                    if (n < 0) {
                        throw new IOException("unexpected EOF");
                    }
                    remaining -= n;
                }
            }
        }

        void close() {
            boolean first = false;
            synchronized (qLock) {
                if (!closed) {
                    closed = true;
                    queue.clear();
                    videoCount = 0;
                    videoBytes = 0;
                    audioCount = 0;
                    statusCount = 0;
                    ready = false;
                    first = true;
                    qLock.notifyAll();
                }
            }
            if (!first) {
                return;
            }
            try {
                socket.close();
            } catch (Exception ignored) {
                // ignore
            }
            Thread t = txThread;
            if (t != null) {
                t.interrupt();
            }
            owner.onSessionClosed(this);
        }

        private static final class Packet {
            final int kind;
            final byte[] data;
            final boolean keyframe;

            Packet(int kind, byte[] data, boolean keyframe) {
                this.kind = kind;
                this.data = data;
                this.keyframe = keyframe;
            }
        }
    }

    /**
     * 独立音频输出通道（仅服务端 -> 客户端）。
     * 音频 20 ms 一块、约 1.5 Mbps，不需要视频那样的大缓冲；小队列 + 小 socket 缓冲
     * 保证网络抖动时优先丢旧音频，而不是积压成几秒延迟或堵住视频。
     */
    private final class AudioLink {
        final Session ownerSession;
        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;
        private final ArrayBlockingQueue<byte[]> queue =
                new ArrayBlockingQueue<>(MAX_AUDIO_LINK_PACKETS);
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private Thread txThread;
        private Thread rxThread;

        AudioLink(Session ownerSession, Socket socket, InputStream in, OutputStream out) {
            this.ownerSession = ownerSession;
            this.socket = socket;
            this.in = in;
            this.out = out;
        }

        void start() {
            if (closed.get()) {
                return;
            }
            txThread = new Thread(this::writeLoop, "LanCast-audio-tx");
            txThread.setDaemon(true);
            txThread.start();
            rxThread = new Thread(this::readLoop, "LanCast-audio-rx");
            rxThread.setDaemon(true);
            rxThread.start();
        }

        void offer(byte[] frame) {
            if (frame == null || closed.get()) {
                return;
            }
            if (queue.offer(frame)) {
                return;
            }
            // 满了：丢最旧的一块，保留最新音频。
            if (queue.poll() != null) {
                recordAudioDrop();
            }
            if (!queue.offer(frame)) {
                recordAudioDrop();
            }
        }

        private void writeLoop() {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
            try {
                while (!closed.get()) {
                    byte[] frame = queue.take();
                    out.write(frame);
                    out.flush();
                    recordFrameQueued();
                }
            } catch (Exception e) {
                if (!closed.get()) {
                    Log.d(TAG, "audio tx ended (" + ownerSession.remote + "): " + e.getMessage());
                }
            } finally {
                close();
            }
        }

        private void readLoop() {
            try {
                byte[] scratch = new byte[64];
                while (!closed.get()) {
                    int n = in.read(scratch);
                    if (n < 0) {
                        break;
                    }
                }
            } catch (Exception ignored) {
                // socket 关闭或被对端断开
            } finally {
                close();
            }
        }

        void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            queue.clear();
            try {
                socket.close();
            } catch (Exception ignored) {
                // ignore
            }
            if (txThread != null) {
                txThread.interrupt();
            }
            if (rxThread != null) {
                rxThread.interrupt();
            }
            detachAudioLink(this);
        }
    }
}
