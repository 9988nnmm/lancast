package dev.yg.lancast;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

/**
 * JVM-only protocol tests for the pure-Java helpers (no android.jar / no third-party deps).
 * Run with ../test/run.sh
 */
public final class ProtocolTest {
    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        testAnnexBConversion();
        testMixedStartCodesAndTrailingZeros();
        testRawNalWithoutStartCode();
        testCscParsingAndDedupe();
        testAudioFrame();
        testConfigAndStatusFrames();
        testAuthCrypto();
        testHmacRfc4231();
        testLengthBounds();

        System.out.println();
        System.out.println("passed=" + passed + " failed=" + failed);
        if (failed != 0) {
            System.exit(1);
        }
    }

    private static void check(boolean cond, String msg) {
        if (cond) {
            passed++;
            System.out.println("PASS " + msg);
        } else {
            failed++;
            System.out.println("FAIL " + msg);
        }
    }

    private static void checkEq(long actual, long expected, String msg) {
        check(actual == expected, msg + " (expected " + expected + ", got " + actual + ")");
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.write(p, 0, p.length);
        }
        return out.toByteArray();
    }

    private static final byte[] START4 = {0, 0, 0, 1};
    private static final byte[] START3 = {0, 0, 1};
    private static final byte[] SPS = {0x67, 0x42, (byte) 0xc0, 0x1f, (byte) 0xda, 0x01, 0x40, 0x16};
    private static final byte[] PPS = {0x68, (byte) 0xce, 0x3c, (byte) 0x80};
    private static final byte[] IDR = {0x65, (byte) 0x88, (byte) 0x84, 0x00, 0x33, 0x12};
    private static final byte[] NON_IDR = {0x41, (byte) 0x9a, 0x22, 0x11, 0x00};

    private static void testAnnexBConversion() {
        byte[] annexB = concat(START4, SPS, START4, PPS, START4, IDR);
        List<byte[]> spsOut = new ArrayList<>();
        List<byte[]> ppsOut = new ArrayList<>();
        long pts = 123_456_789_012L;
        byte[] frame = ProtocolFrames.buildVideoFrame(pts, true, annexB, 0, annexB.length, spsOut, ppsOut);

        check(frame[0] == ProtocolFrames.TYPE_VIDEO, "video frame type=0x01");
        checkEq(ProtocolFrames.getIntBE(frame, 1), frame.length - 5, "video frame length field");
        checkEq(ProtocolFrames.getLongBE(frame, 5), pts, "video pts big-endian int64");
        check((frame[13] & 0xff) == 1, "video keyframe flag bit0");

        int p = 14;
        int[] types = new int[3];
        byte[][] nals = new byte[3][];
        for (int i = 0; i < 3; i++) {
            int len = ProtocolFrames.getIntBE(frame, p);
            p += 4;
            nals[i] = Arrays.copyOfRange(frame, p, p + len);
            types[i] = nals[i][0] & 0x1f;
            p += len;
        }
        checkEq(p, frame.length, "AVCC data consumes payload exactly");
        check(types[0] == 7 && types[1] == 8 && types[2] == 5, "NAL order SPS(7)/PPS(8)/IDR(5)");
        check(Arrays.equals(nals[0], SPS), "SPS bytes preserved without start code");
        check(Arrays.equals(nals[1], PPS), "PPS bytes preserved without start code");
        check(Arrays.equals(nals[2], IDR), "IDR bytes preserved");
        check(spsOut.size() == 1 && Arrays.equals(spsOut.get(0), SPS), "SPS collected from keyframe");
        check(ppsOut.size() == 1 && Arrays.equals(ppsOut.get(0), PPS), "PPS collected from keyframe");

        for (int i = 0; i < frame.length - 3; i++) {
            if (frame[i] == 0 && frame[i + 1] == 0 && frame[i + 2] == 0 && frame[i + 3] == 1) {
                check(false, "frame must not contain a 4-byte Annex-B start code");
                return;
            }
        }
        check(true, "frame contains no 4-byte Annex-B start code");

        byte[] nonKey = ProtocolFrames.buildVideoFrame(1L, false, concat(START4, NON_IDR), 0,
                4 + NON_IDR.length, null, null);
        check((nonKey[13] & 0xff) == 0, "non-keyframe flags=0");
    }

    private static void testMixedStartCodesAndTrailingZeros() {
        // 3-byte start code + extra zero before next 4-byte code (trailing_zero_8bits style)
        byte[] annexB = concat(START3, SPS, new byte[]{0, 0}, START4, PPS, new byte[]{0, 0}, START3, IDR, new byte[]{0, 0});
        List<int[]> ranges = ProtocolFrames.findNalRanges(annexB, 0, annexB.length);
        checkEq(ranges.size(), 3, "mixed start codes: 3 NALs");
        check(Arrays.equals(Arrays.copyOfRange(annexB, ranges.get(0)[0], ranges.get(0)[1]), SPS), "3-byte SPS extracted");
        check(Arrays.equals(Arrays.copyOfRange(annexB, ranges.get(1)[0], ranges.get(1)[1]), PPS), "4-byte PPS extracted");
        check(Arrays.equals(Arrays.copyOfRange(annexB, ranges.get(2)[0], ranges.get(2)[1]), IDR), "3-byte IDR extracted");
    }

    private static void testRawNalWithoutStartCode() {
        byte[] raw = {0x68, (byte) 0xee, 0x3c, (byte) 0x80};
        List<int[]> ranges = ProtocolFrames.findNalRanges(raw, 0, raw.length);
        check(ranges.size() == 1 && ranges.get(0)[0] == 0 && ranges.get(0)[1] == raw.length,
                "raw NAL without start code is treated as one NAL");
        List<byte[]> sps = new ArrayList<>();
        List<byte[]> pps = new ArrayList<>();
        check(ProtocolFrames.parseCsd(raw, raw.length, sps, pps), "parseCsd(raw PPS) reports change");
        check(sps.isEmpty() && pps.size() == 1 && Arrays.equals(pps.get(0), raw), "raw PPS parsed");
    }

    private static void testCscParsingAndDedupe() {
        byte[] csd0 = concat(START4, SPS, START4, PPS);
        List<byte[]> sps = new ArrayList<>();
        List<byte[]> pps = new ArrayList<>();
        check(ProtocolFrames.parseCsd(csd0, csd0.length, sps, pps), "csd parsed first time");
        check(sps.size() == 1 && pps.size() == 1, "csd yields one SPS + one PPS");
        check(!ProtocolFrames.parseCsd(csd0, csd0.length, sps, pps), "duplicate csd reports no change");
        check(sps.size() == 1 && pps.size() == 1, "duplicate SPS/PPS not appended");

        byte[] csd1 = concat(START4, PPS);
        List<byte[]> sps2 = new ArrayList<>();
        List<byte[]> pps2 = new ArrayList<>();
        ProtocolFrames.parseCsd(START4, 4, sps2, pps2);
        ProtocolFrames.parseCsd(csd1, csd1.length, sps2, pps2);
        check(sps2.isEmpty() && pps2.size() == 1, "csd-1-only PPS parsed");
    }

    private static void testAudioFrame() {
        byte[] pcm = new byte[3840];
        for (int i = 0; i < pcm.length; i++) {
            pcm[i] = (byte) (i * 31);
        }
        long pts = 9_876_543_210L;
        byte[] frame = ProtocolFrames.buildAudioFrame(pts, pcm, 0, pcm.length);
        check(frame[0] == ProtocolFrames.TYPE_AUDIO, "audio frame type=0x03");
        checkEq(ProtocolFrames.getIntBE(frame, 1), 8 + 3840, "audio frame length");
        checkEq(ProtocolFrames.getLongBE(frame, 5), pts, "audio pts");
        check(Arrays.equals(Arrays.copyOfRange(frame, 13, frame.length), pcm), "audio PCM s16le bytes intact at offset 13");

        byte[] part = ProtocolFrames.buildAudioFrame(7L, pcm, 100, 300);
        check(Arrays.equals(Arrays.copyOfRange(part, 13, part.length), Arrays.copyOfRange(pcm, 100, 400)),
                "audio frame honors offset/length");
    }

    private static void testConfigAndStatusFrames() {
        String json = "{\"v\":1,\"session\":\"c0ffee42\",\"codec\":\"h264\",\"width\":1080,\"height\":2400,"
                + "\"fps\":60,\"bitrate\":16000000,\"sps\":[\"" + Base64.getEncoder().encodeToString(SPS) + "\"],"
                + "\"pps\":[\"" + Base64.getEncoder().encodeToString(PPS) + "\"],\"audio\":true,"
                + "\"sampleRate\":48000,\"channels\":2,\"audioFormat\":\"s16le\"}";
        byte[] cfg = ProtocolFrames.buildConfigFrame(json);
        check(cfg[0] == ProtocolFrames.TYPE_CONFIG, "config frame type=0x02");
        checkEq(ProtocolFrames.getIntBE(cfg, 1), json.getBytes(StandardCharsets.UTF_8).length, "config length");
        check(json.equals(new String(cfg, 5, cfg.length - 5, StandardCharsets.UTF_8)), "config UTF-8 payload intact");

        byte[] st = ProtocolFrames.buildStatusFrame("{\"t\":\"pong\"}");
        check(st[0] == ProtocolFrames.TYPE_STATUS, "status frame type=0x05");
        check("{\"t\":\"pong\"}".equals(new String(st, 5, st.length - 5, StandardCharsets.UTF_8)), "status payload");
    }

    private static void testAuthCrypto() {
        String nonce = AuthCrypto.newNonce();
        check(nonce.matches("[0-9a-f]{32}"), "nonce is 32 lowercase hex chars");
        String code = "ABCDEFGHIJ";
        String mac = AuthCrypto.hmacHex(code, nonce);
        check(mac.matches("[0-9a-f]{64}"), "HMAC is 64 lowercase hex chars");
        check(AuthCrypto.verify(code, nonce, mac), "verify accepts correct lowercase HMAC");
        check(AuthCrypto.verify(code, nonce, mac.toUpperCase()), "verify tolerates uppercase hex");
        check(!AuthCrypto.verify(code, nonce, mac.substring(0, 63) + (mac.charAt(63) == '0' ? '1' : '0')),
                "verify rejects single-character change");
        check(!AuthCrypto.verify("abcdefghij", nonce, mac), "verify rejects wrong pairing code");
        check(!AuthCrypto.verify(code, nonce, null), "verify rejects null");
        check(!AuthCrypto.verify(code, nonce, ""), "verify rejects empty");
        String nonce2 = AuthCrypto.newNonce();
        check(!nonce.equals(nonce2), "nonces differ");
    }

    private static void testHmacRfc4231() {
        // RFC 4231 test case 2
        String expected = "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8";
        String got = AuthCrypto.hmacHex("key", "The quick brown fox jumps over the lazy dog");
        check(expected.equals(got), "HMAC-SHA256 RFC 4231 case 2");
    }

    private static void testLengthBounds() {
        boolean threw = false;
        try {
            ProtocolFrames.buildAudioFrame(1L, new byte[ProtocolFrames.MAX_PAYLOAD], 0, ProtocolFrames.MAX_PAYLOAD);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check(threw, "audio frame above 16 MiB payload is rejected");
        checkEq(ProtocolFrames.MAX_PAYLOAD, 16 * 1024 * 1024, "MAX_PAYLOAD is 16 MiB");

        byte[] hdr = new byte[8];
        ProtocolFrames.putLongBE(hdr, 0, -1L);
        checkEq(ProtocolFrames.getLongBE(hdr, 0), -1L, "putLongBE/getLongBE round-trip negative");
        ProtocolFrames.putIntBE(hdr, 0, 0x89abcdef);
        checkEq(ProtocolFrames.getIntBE(hdr, 0) & 0xffffffffL, 0x89abcdefL, "putIntBE/getIntBE round-trip");
    }
}
