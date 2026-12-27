package dev.yg.lancast;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Pure-Java (no android.*) helpers for the LanCast v1 wire format.
 *
 * Frame: [type:1][payload length:4 BE][payload]
 * VIDEO payload: [pts_us:8 BE][flags:1][AVCC data: 4-byte BE length + NAL ...]
 * AUDIO payload: [pts_us:8 BE][PCM s16le]
 */
public final class ProtocolFrames {
    public static final int TYPE_VIDEO = 0x01;
    public static final int TYPE_CONFIG = 0x02;
    public static final int TYPE_AUDIO = 0x03;
    public static final int TYPE_CONTROL = 0x04;
    public static final int TYPE_STATUS = 0x05;

    /** Maximum length of a single frame payload accepted by the protocol. */
    public static final int MAX_PAYLOAD = 16 * 1024 * 1024;

    public static final int VIDEO_FLAG_KEYFRAME = 0x01;

    private ProtocolFrames() {
    }

    // ------------------------------------------------------------------
    // Annex-B scanning
    // ------------------------------------------------------------------

    private static int startCodeLength(byte[] d, int i, int end) {
        if (i + 3 < end && d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 0 && d[i + 3] == 1) {
            return 4;
        }
        if (i + 2 < end && d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
            return 3;
        }
        return 0;
    }

    private static void addRange(byte[] d, List<int[]> out, int start, int end) {
        int e = end;
        while (e > start && d[e - 1] == 0) {
            e--;
        }
        if (e > start) {
            out.add(new int[]{start, e});
        }
    }

    /**
     * Splits an Annex-B buffer into NAL ranges [start, end). Trailing zero bytes of each NAL
     * (including the leading zero of a 4-byte start code) are stripped.
     * If the buffer contains no start code at all it is treated as a single raw NAL.
     */
    public static List<int[]> findNalRanges(byte[] d, int off, int len) {
        if (d == null || off < 0 || len < 0 || off + len > d.length) {
            throw new IllegalArgumentException("bad buffer range");
        }
        List<int[]> out = new ArrayList<>();
        if (len == 0) {
            return out;
        }
        int end = off + len;
        int nalStart = -1;
        int i = off;
        while (i < end) {
            int sc = startCodeLength(d, i, end);
            if (sc > 0) {
                if (nalStart >= 0) {
                    addRange(d, out, nalStart, i);
                }
                i += sc;
                nalStart = i;
            } else {
                i++;
            }
        }
        if (nalStart >= 0) {
            addRange(d, out, nalStart, end);
        }
        if (out.isEmpty()) {
            out.add(new int[]{off, end});
        }
        return out;
    }

    private static boolean regionEquals(byte[] b, byte[] d, int off) {
        if (b.length != d.length) {
            return false;
        }
        for (int i = 0; i < b.length; i++) {
            if (b[i] != d[off + i]) {
                return false;
            }
        }
        return true;
    }

    /** Adds a copy of data[off, off+len) unless an identical NAL is already present. */
    public static boolean addUnique(List<byte[]> list, byte[] data, int off, int len) {
        for (byte[] b : list) {
            if (b.length == len) {
                boolean same = true;
                for (int i = 0; i < len; i++) {
                    if (b[i] != data[off + i]) {
                        same = false;
                        break;
                    }
                }
                if (same) {
                    return false;
                }
            }
        }
        list.add(Arrays.copyOfRange(data, off, off + len));
        return true;
    }

    /**
     * Parses codec-specific data (csd-0 / csd-1 or a config buffer) and collects SPS(7)/PPS(8) NALs.
     * Returns true if the SPS/PPS lists changed.
     */
    public static boolean parseCsd(byte[] data, int len, List<byte[]> sps, List<byte[]> pps) {
        boolean changed = false;
        for (int[] r : findNalRanges(data, 0, len)) {
            int type = data[r[0]] & 0x1f;
            if (type == 7) {
                changed |= addUnique(sps, data, r[0], r[1] - r[0]);
            } else if (type == 8) {
                changed |= addUnique(pps, data, r[0], r[1] - r[0]);
            }
        }
        return changed;
    }

    // ------------------------------------------------------------------
    // Frame builders
    // ------------------------------------------------------------------

    /**
     * Builds a complete VIDEO frame from an Annex-B buffer. SPS(7)/PPS(8) NALs found in the
     * buffer are also collected into spsOut/ppsOut (may be null).
     */
    public static byte[] buildVideoFrame(long ptsUs, boolean keyframe, byte[] annexB, int off, int len,
                                         List<byte[]> spsOut, List<byte[]> ppsOut) {
        List<int[]> nals = findNalRanges(annexB, off, len);
        long avccSize = 0;
        for (int[] r : nals) {
            int nlen = r[1] - r[0];
            avccSize += 4L + nlen;
            int type = annexB[r[0]] & 0x1f;
            if (type == 7 && spsOut != null) {
                addUnique(spsOut, annexB, r[0], nlen);
            } else if (type == 8 && ppsOut != null) {
                addUnique(ppsOut, annexB, r[0], nlen);
            }
        }
        long payloadLen = 9L + avccSize;
        if (payloadLen > MAX_PAYLOAD) {
            throw new IllegalArgumentException("video payload too large: " + payloadLen);
        }
        byte[] frame = new byte[5 + (int) payloadLen];
        frame[0] = (byte) TYPE_VIDEO;
        putIntBE(frame, 1, (int) payloadLen);
        putLongBE(frame, 5, ptsUs);
        frame[13] = (byte) (keyframe ? VIDEO_FLAG_KEYFRAME : 0);
        int p = 14;
        for (int[] r : nals) {
            int nlen = r[1] - r[0];
            putIntBE(frame, p, nlen);
            p += 4;
            System.arraycopy(annexB, r[0], frame, p, nlen);
            p += nlen;
        }
        return frame;
    }

    /** Builds a complete AUDIO frame from PCM s16le bytes: [type][len][pts_us:8][pcm]. */
    public static byte[] buildAudioFrame(long ptsUs, byte[] pcm, int off, int len) {
        long payloadLen = 8L + len;
        if (len < 0 || payloadLen > MAX_PAYLOAD) {
            throw new IllegalArgumentException("audio payload too large");
        }
        byte[] frame = new byte[5 + (int) payloadLen];
        frame[0] = (byte) TYPE_AUDIO;
        putIntBE(frame, 1, (int) payloadLen);
        putLongBE(frame, 5, ptsUs);
        System.arraycopy(pcm, off, frame, 13, len);
        return frame;
    }

    /** Builds a CONFIG (0x02) or STATUS (0x05) frame carrying UTF-8 JSON. */
    public static byte[] buildTextFrame(int type, String json) {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_PAYLOAD) {
            throw new IllegalArgumentException("text payload too large");
        }
        byte[] frame = new byte[5 + bytes.length];
        frame[0] = (byte) type;
        putIntBE(frame, 1, bytes.length);
        System.arraycopy(bytes, 0, frame, 5, bytes.length);
        return frame;
    }

    public static byte[] buildConfigFrame(String json) {
        return buildTextFrame(TYPE_CONFIG, json);
    }

    public static byte[] buildStatusFrame(String json) {
        return buildTextFrame(TYPE_STATUS, json);
    }

    // ------------------------------------------------------------------
    // Primitive writers (network byte order)
    // ------------------------------------------------------------------

    public static void putIntBE(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    public static void putLongBE(byte[] b, int off, long v) {
        b[off] = (byte) (v >>> 56);
        b[off + 1] = (byte) (v >>> 48);
        b[off + 2] = (byte) (v >>> 40);
        b[off + 3] = (byte) (v >>> 32);
        b[off + 4] = (byte) (v >>> 24);
        b[off + 5] = (byte) (v >>> 16);
        b[off + 6] = (byte) (v >>> 8);
        b[off + 7] = (byte) v;
    }

    public static int getIntBE(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16)
                | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    public static long getLongBE(byte[] b, int off) {
        return (((long) (b[off] & 0xff)) << 56) | (((long) (b[off + 1] & 0xff)) << 48)
                | (((long) (b[off + 2] & 0xff)) << 40) | (((long) (b[off + 3] & 0xff)) << 32)
                | (((long) (b[off + 4] & 0xff)) << 24) | (((long) (b[off + 5] & 0xff)) << 16)
                | (((long) (b[off + 6] & 0xff)) << 8) | ((long) (b[off + 7] & 0xff));
    }
}
