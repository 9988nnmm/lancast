package dev.yg.lancast;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JVM integration test for StreamServer (handshake, framing, takeover, ping, drop policy).
 * Compiled against minimal android/org.json stubs; see test/run.sh.
 */
public final class ServerTest {
    private static int passed;
    private static int failed;

    private static final String PAIR = "ABCDEFGHIJ";
    private static final String CONFIG = "{\"v\":1,\"session\":\"c0ffee42\",\"codec\":\"h264\","
            + "\"width\":1080,\"height\":2400,\"fps\":60,\"bitrate\":16000000,"
            + "\"sps\":[\"AAAA\"],\"pps\":[\"BBBB\"],\"audio\":true,"
            + "\"sampleRate\":48000,\"channels\":2,\"audioFormat\":\"s16le\"}";

    private static void check(boolean cond, String msg) {
        if (cond) {
            passed++;
            System.out.println("PASS " + msg);
        } else {
            failed++;
            System.out.println("FAIL " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        FakeListener listener = new FakeListener();
        StreamServer server = new StreamServer(PAIR, 0, listener);
        int port = -1;
        for (int p = 27383; p < 27483 && port < 0; p++) {
            StreamServer candidate = new StreamServer(PAIR, p, listener);
            try {
                candidate.start();
                server = candidate;
                port = p;
            } catch (IOException e) {
                // port busy, try the next one
            }
        }
        if (port < 0) {
            throw new IllegalStateException("no free port for test server");
        }
        System.out.println("test server port: " + port);

        try {
            testHandshakeAndFraming(server, port, listener);
            testSplitAudioChannel(server, port);
            testBadHandshakeDoesNotAffectClient(server, port);
            testControlAndMalformedJson(server, port, listener);
            testTakeover(server, port);
            testDropPolicy(server, port);
        } finally {
            server.stop();
        }

        System.out.println();
        System.out.println("passed=" + passed + " failed=" + failed);
        if (failed != 0) {
            System.exit(1);
        }
    }

    private static void testSplitAudioChannel(StreamServer server, int port) throws Exception {
        Client primary = new Client(port);
        check("OK".equals(primary.handshake(PAIR, "a2")), "v2 client authenticates with a2 capability");
        check(primary.readFrame(2000) != null, "v2 client gets initial CONFIG");

        Client badAudio = new Client(port);
        check("ERR AUTH".equals(badAudio.audioHandshake("WRONGCODE1")),
                "audio role with wrong HMAC rejected");
        badAudio.close();

        byte[] pcm = {1, 2, 3, 4, 5, 6, 7, 8};
        byte[] audioFrame = ProtocolFrames.buildAudioFrame(1_000_000L, pcm, 0, pcm.length);
        server.sendAudio(audioFrame); // 尚无音频通道：应直接丢弃，不能出现在主连接上
        byte[] annexB = {0, 0, 0, 1, 0x41, 0x11};
        server.sendVideo(ProtocolFrames.buildVideoFrame(1_000_000L, false, annexB, 0, annexB.length,
                null, null), false);
        Frame primaryFrame = primary.readFrame(2000);
        check(primaryFrame != null && primaryFrame.type == ProtocolFrames.TYPE_VIDEO,
                "split-v2 primary connection carries video, audio no longer shares its queue");

        Client audio = new Client(port);
        check("OK".equals(audio.audioHandshake(PAIR)), "AUDIO role authenticates on separate TCP connection");
        server.sendAudio(audioFrame);
        Frame a = audio.readFrame(2000);
        check(a != null && a.type == ProtocolFrames.TYPE_AUDIO
                        && java.util.Arrays.equals(a.payload, java.util.Arrays.copyOfRange(audioFrame, 5, audioFrame.length)),
                "audio arrives on the dedicated audio connection");

        byte[] annexB2 = {0, 0, 0, 1, 0x41, 0x22};
        server.sendVideo(ProtocolFrames.buildVideoFrame(2_000_000L, false, annexB2, 0, annexB2.length,
                null, null), false);
        Frame pv = primary.readFrame(2000);
        check(pv != null && pv.type == ProtocolFrames.TYPE_VIDEO,
                "primary keeps receiving only non-audio frames after split audio attaches");

        primary.close();
        waitUntil(() -> !server.hasClient(), 2000);
        check(audio.isClosedByPeer(), "primary disconnect closes the dedicated audio channel");
        audio.close();
    }

    private static void testHandshakeAndFraming(StreamServer server, int port, FakeListener listener) throws Exception {
        Client bad = new Client(port);
        String greeting = bad.readLine();
        check(greeting != null && greeting.startsWith("LANCAST/1 ")
                && greeting.substring(10).matches("[0-9a-f]{32}"), "server greets with LANCAST/1 + 32 hex nonce");
        String nonce = greeting.substring(10);
        bad.out.write(("AUTH " + AuthCrypto.hmacHex("WRONGCODE1", nonce) + "\n")
                .getBytes(StandardCharsets.US_ASCII));
        bad.out.flush();
        check("ERR AUTH".equals(bad.readLine()), "wrong HMAC gets ERR AUTH");
        check(bad.isClosedByPeer(), "wrong HMAC connection is closed");
        bad.close();

        Client c = new Client(port);
        check("OK".equals(c.handshake(PAIR)), "correct HMAC gets OK");
        Frame cfg = c.readFrame(2000);
        check(cfg != null && cfg.type == ProtocolFrames.TYPE_CONFIG, "CONFIG is sent first after OK");
        check(cfg != null && CONFIG.equals(new String(cfg.payload, StandardCharsets.UTF_8)),
                "CONFIG payload matches listener JSON");

        // VIDEO
        byte[] annexB = {0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1f, 0, 0, 0, 1, 0x68, (byte) 0xce, 0x3c, (byte) 0x80,
                0, 0, 0, 1, 0x65, (byte) 0x88, (byte) 0x84, 0x00, 0x33};
        byte[] video = ProtocolFrames.buildVideoFrame(1_500_000L, true, annexB, 0, annexB.length, null, null);
        server.sendVideo(video, true);
        Frame v = c.readFrame(2000);
        check(v != null && v.type == ProtocolFrames.TYPE_VIDEO, "VIDEO frame delivered");
        if (v != null) {
            check(ProtocolFrames.getLongBE(v.payload, 0) == 1_500_000L, "VIDEO pts us preserved");
            check((v.payload[8] & 0xff) == 1, "VIDEO keyframe flag set");
            check(ProtocolFrames.getIntBE(v.payload, 9) == 4, "first NAL length prefix (SPS) is 4 bytes");
        }

        // AUDIO
        byte[] pcm = new byte[3840];
        pcm[0] = 1;
        pcm[3839] = 2;
        server.sendAudio(ProtocolFrames.buildAudioFrame(2_000_000L, pcm, 0, pcm.length));
        Frame a = c.readFrame(2000);
        check(a != null && a.type == ProtocolFrames.TYPE_AUDIO, "AUDIO frame delivered");
        if (a != null) {
            check(ProtocolFrames.getLongBE(a.payload, 0) == 2_000_000L, "AUDIO pts us preserved");
            check(a.payload.length == 8 + 3840, "AUDIO payload length = pts(8) + PCM(3840)");
        }

        // direct sendStatus (as CaptureService does for notices)
        server.sendStatus("{\"t\":\"notice\",\"level\":\"info\",\"msg\":\"hi\"}");
        Frame s = c.readFrame(2000);
        check(s != null && s.type == ProtocolFrames.TYPE_STATUS, "STATUS frame delivered");
        c.close();
        waitUntil(() -> !server.hasClient(), 2000);
        check(!server.hasClient(), "server detects client disconnect");
    }

    private static void testBadHandshakeDoesNotAffectClient(StreamServer server, int port) throws Exception {
        Client good = new Client(port);
        check("OK".equals(good.handshake(PAIR)), "connect good client");
        Frame cfg = good.readFrame(2000);
        check(cfg != null && cfg.type == ProtocolFrames.TYPE_CONFIG, "good client gets CONFIG");

        Client bad = new Client(port);
        check("ERR AUTH".equals(bad.handshake("WRONGCODE1")), "second client with wrong code rejected");
        bad.close();

        byte[] annexB = {0, 0, 0, 1, 0x41, 0x11, 0x22};
        server.sendVideo(ProtocolFrames.buildVideoFrame(10L, false, annexB, 0, annexB.length, null, null), false);
        Frame v = good.readFrame(2000);
        check(v != null && v.type == ProtocolFrames.TYPE_VIDEO, "existing client still receives video after failed handshake");
        good.close();
        waitUntil(() -> !server.hasClient(), 2000);
    }

    private static void testControlAndMalformedJson(StreamServer server, int port, FakeListener listener) throws Exception {
        Client c = new Client(port);
        check("OK".equals(c.handshake(PAIR)), "connect for control test");
        c.readFrame(2000); // CONFIG

        c.sendControl("{\"t\":\"ping\"}");
        Frame pong = c.readFrame(2000);
        check(pong != null && pong.type == ProtocolFrames.TYPE_STATUS
                && "{\"t\":\"pong\"}".equals(new String(pong.payload, StandardCharsets.UTF_8)), "ping -> STATUS pong");

        int before = listener.keyframeRequests.get();
        c.sendControl("{\"t\":\"keyframe\"}");
        check(waitUntil(() -> listener.keyframeRequests.get() == before + 1, 2000), "keyframe control invokes listener");

        c.sendControl("{\"t\":\"text\",\"text\":\"hello\"}");
        Frame notice = c.readFrame(2000);
        check(notice != null && notice.type == ProtocolFrames.TYPE_STATUS
                && new String(notice.payload, StandardCharsets.UTF_8).contains("no editable focus"),
                "text control -> STATUS notice via session.sendNotice");

        // unknown control type is ignored (connection stays usable)
        c.sendControl("{\"t\":\"nope\"}");
        c.sendControl("{\"t\":\"ping\"}");
        Frame pong2 = c.readFrame(2000);
        check(pong2 != null && new String(pong2.payload, StandardCharsets.UTF_8).contains("pong"),
                "unknown control type ignored, connection still alive");

        // valid frame header with non-object JSON payload closes the connection
        c.sendControl("not-json");
        check(c.isClosedByPeer(), "malformed CONTROL JSON closes the connection");
        c.close();
        waitUntil(() -> !server.hasClient(), 2000);

        // oversized length header closes the connection without allocating 2 GiB
        Client c2 = new Client(port);
        check("OK".equals(c2.handshake(PAIR)), "connect for oversized-length test");
        c2.readFrame(2000);
        c2.out.write(ProtocolFrames.TYPE_CONTROL);
        c2.out.write(new byte[]{0x7f, (byte) 0xff, (byte) 0xff, (byte) 0xff});
        c2.out.flush();
        check(c2.isClosedByPeer(), "length > 16 MiB closes the connection");
        c2.close();
        waitUntil(() -> !server.hasClient(), 2000);

        // an unknown outbound type from the client is discarded, the next control still works
        Client c3 = new Client(port);
        check("OK".equals(c3.handshake(PAIR)), "connect for unknown-type test");
        c3.readFrame(2000);
        c3.out.write(ProtocolFrames.TYPE_VIDEO);
        c3.out.write(new byte[]{0, 0, 0, 2, 0x11, 0x22});
        c3.out.flush();
        c3.sendControl("{\"t\":\"ping\"}");
        Frame pong3 = c3.readFrame(2000);
        check(pong3 != null && pong3.type == ProtocolFrames.TYPE_STATUS, "unknown inbound type skipped, control still works");
        c3.close();
        waitUntil(() -> !server.hasClient(), 2000);
    }

    private static void testTakeover(StreamServer server, int port) throws Exception {
        Client old = new Client(port);
        check("OK".equals(old.handshake(PAIR)), "old client connects");
        check(old.readFrame(2000) != null, "old client gets CONFIG");

        Client fresh = new Client(port);
        check("OK".equals(fresh.handshake(PAIR)), "new client connects");
        Frame cfg = fresh.readFrame(2000);
        check(cfg != null && cfg.type == ProtocolFrames.TYPE_CONFIG, "new client gets CONFIG");
        check(old.isClosedByPeer(), "old client socket is closed by takeover");

        byte[] annexB = {0, 0, 0, 1, 0x41, 0x33};
        server.sendVideo(ProtocolFrames.buildVideoFrame(20L, false, annexB, 0, annexB.length, null, null), false);
        Frame v = fresh.readFrame(2000);
        check(v != null && v.type == ProtocolFrames.TYPE_VIDEO, "new client receives frames after takeover");
        check(server.clientAddress() != null && server.clientAddress().startsWith("127.0.0.1:"), "clientAddress reflects active client");
        fresh.close();
        waitUntil(() -> !server.hasClient(), 2000);
    }

    private static void testDropPolicy(StreamServer server, int port) throws Exception {
        Client slow = new Client(port);
        check("OK".equals(slow.handshake(PAIR)), "slow client connects");
        check(slow.readFrame(2000) != null, "slow client gets CONFIG");

        // 64 KiB NAL payload, non-key frames. The client does not read while we push 400 frames,
        // so the server-side socket buffer fills, the writer blocks, and the bounded queue overflows.
        byte[] big = new byte[64 * 1024];
        java.util.Arrays.fill(big, (byte) 0x11);
        byte[] annexB = new byte[5 + big.length];
        annexB[0] = 0;
        annexB[1] = 0;
        annexB[2] = 0;
        annexB[3] = 1;
        annexB[4] = 0x41;
        System.arraycopy(big, 0, annexB, 5, big.length);

        long pts = 1_000_000L;
        for (int i = 0; i < 400; i++) {
            server.sendVideo(ProtocolFrames.buildVideoFrame(pts, false, annexB, 0, annexB.length, null, null), false);
            pts += 1000;
        }
        Thread.sleep(300);
        long droppedAfterFlood = server.stats().videoDropped;
        check(droppedAfterFlood > 0, "video queue overflow drops non-key frames (dropped=" + droppedAfterFlood + ")");

        byte[] keyAnnexB = {0, 0, 0, 1, 0x65, (byte) 0x88, 0x01};
        server.sendVideo(ProtocolFrames.buildVideoFrame(pts, true, keyAnnexB, 0, keyAnnexB.length, null, null), true);

        int received = 0;
        boolean receivedKey = false;
        for (int i = 0; i < 1000; i++) {
            Frame f = slow.readFrame(400);
            if (f == null) {
                break;
            }
            if (f.type == ProtocolFrames.TYPE_VIDEO) {
                received++;
                if ((f.payload[8] & 0xff) == 1) {
                    receivedKey = true;
                }
            }
        }
        check(received < 400, "slow client did not receive all 400 frames (received " + received + ")");
        check(receivedKey, "latest keyframe survived queue overflow");
        check(received > 50, "queue kept a reasonable backlog for the slow client (received " + received + ")");

        long statsDropped = server.stats().videoDropped;
        check(statsDropped > 0, "server stats report dropped video frames (" + statsDropped + ")");
        slow.close();
        waitUntil(() -> !server.hasClient(), 2000);
    }

    private static boolean waitUntil(Condition c, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (c.ok()) {
                return true;
            }
            Thread.sleep(20);
        }
        return c.ok();
    }

    private interface Condition {
        boolean ok();
    }

    private static final class FakeListener implements StreamServer.Listener {
        final AtomicInteger keyframeRequests = new AtomicInteger();

        @Override
        public String buildConfigJson() {
            return CONFIG;
        }

        @Override
        public void onClientConnected(StreamServer.Session session) {
        }

        @Override
        public void onClientDisconnected(StreamServer.Session session) {
        }

        @Override
        public void onControl(StreamServer.Session session, JSONObject message) {
            String t = message.optString("t", "");
            if ("ping".equals(t)) {
                session.sendStatus("{\"t\":\"pong\"}");
            } else if ("keyframe".equals(t)) {
                keyframeRequests.incrementAndGet();
            } else if ("text".equals(t)) {
                session.sendNotice("no editable focus");
            }
        }
    }

    private static final class Frame {
        final int type;
        final byte[] payload;

        Frame(int type, byte[] payload) {
            this.type = type;
            this.payload = payload;
        }
    }

    private static final class Client implements Closeable {
        final Socket sock;
        final DataInputStream in;
        final OutputStream out;

        Client(int port) throws IOException {
            sock = new Socket();
            sock.setReceiveBufferSize(8 * 1024);
            sock.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            sock.setSoTimeout(2000);
            in = new DataInputStream(new BufferedInputStream(sock.getInputStream()));
            out = sock.getOutputStream();
        }

        String readLine() throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            while (true) {
                int c = in.read();
                if (c < 0) {
                    return b.size() == 0 ? null : new String(b.toByteArray(), StandardCharsets.US_ASCII);
                }
                if (c == '\n') {
                    return new String(b.toByteArray(), StandardCharsets.US_ASCII);
                }
                b.write(c);
            }
        }

        String handshake(String pair) throws IOException {
            return handshake(pair, null);
        }

        String handshake(String pair, String caps) throws IOException {
            String line = readLine();
            if (line == null || !line.startsWith("LANCAST/1 ")) {
                return "BAD-GREETING:" + line;
            }
            String nonce = line.substring(10);
            String auth = "AUTH " + AuthCrypto.hmacHex(pair, nonce)
                    + (caps != null && !caps.isEmpty() ? " " + caps : "");
            out.write((auth + "\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return readLine();
        }

        String audioHandshake(String pair) throws IOException {
            String line = readLine();
            if (line == null || !line.startsWith("LANCAST/1 ")) {
                return "BAD-GREETING:" + line;
            }
            String nonce = line.substring(10);
            out.write(("AUDIO " + AuthCrypto.hmacHex(pair, nonce) + "\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return readLine();
        }

        void sendControl(String json) throws IOException {
            byte[] p = json.getBytes(StandardCharsets.UTF_8);
            out.write(ProtocolFrames.TYPE_CONTROL);
            out.write((p.length >>> 24) & 0xff);
            out.write((p.length >>> 16) & 0xff);
            out.write((p.length >>> 8) & 0xff);
            out.write(p.length & 0xff);
            out.write(p);
            out.flush();
        }

        Frame readFrame(int timeoutMs) throws IOException {
            sock.setSoTimeout(timeoutMs);
            try {
                int type = in.readUnsignedByte();
                int len = in.readInt();
                if (len < 0 || len > ProtocolFrames.MAX_PAYLOAD) {
                    throw new IOException("bad length " + len);
                }
                byte[] payload = new byte[len];
                in.readFully(payload);
                return new Frame(type, payload);
            } catch (SocketTimeoutException e) {
                return null;
            }
        }

        /** True if the peer closed the connection (EOF or reset) while we try to read. */
        boolean isClosedByPeer() {
            try {
                sock.setSoTimeout(2000);
                int b;
                // Skip any queued frames until EOF/reset or timeout.
                long deadline = System.currentTimeMillis() + 2000;
                while (System.currentTimeMillis() < deadline) {
                    if (in.available() > 0) {
                        b = in.read();
                        if (b < 0) {
                            return true;
                        }
                    } else {
                        b = in.read();
                        return b < 0;
                    }
                }
                return false;
            } catch (SocketTimeoutException e) {
                return false;
            } catch (IOException e) {
                return true;
            }
        }

        @Override
        public void close() {
            try {
                sock.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
    }
}
