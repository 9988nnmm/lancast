package dev.yg.lancast;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.os.Process;
import android.util.Log;

/**
 * Captures system playback audio via AudioPlaybackCapture as 48 kHz stereo PCM16, 960-frame
 * (~20 ms) blocks, and hands each block to the sink with a microsecond timestamp on the
 * System.nanoTime()/CLOCK_MONOTONIC domain.
 *
 * The capture loop never does network I/O; the sink must be non-blocking (bounded queue).
 */
final class AudioCapture {
    private static final String TAG = "LanCast";

    static final int SAMPLE_RATE = 48000;
    static final int CHANNELS = 2;
    static final int BYTES_PER_FRAME = CHANNELS * 2;
    static final int FRAMES_PER_BLOCK = 960; // 20 ms
    static final int BLOCK_BYTES = FRAMES_PER_BLOCK * BYTES_PER_FRAME; // 3840

    interface Sink {
        void offerAudio(long ptsUs, byte[] data, int len);
    }

    interface Listener {
        void onAudioStopped(String reason);
    }

    private final MediaProjection projection;
    private final Sink sink;
    private final Listener listener;

    private AudioRecord record;
    private Thread thread;
    private volatile boolean running;

    AudioCapture(MediaProjection projection, Sink sink, Listener listener) {
        this.projection = projection;
        this.sink = sink;
        this.listener = listener;
    }

    /**
     * Creates and starts the AudioRecord. Returns null on success, or a short user-facing error
     * description (audio is then disabled and video continues).
     */
    @SuppressLint("MissingPermission")
    String start() {
        AudioRecord r = null;
        try {
            AudioPlaybackCaptureConfiguration config =
                    new AudioPlaybackCaptureConfiguration.Builder(projection)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                            .build();
            AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build();
            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            int bufferBytes = Math.max(BLOCK_BYTES * 4, (minBuf > 0 ? minBuf : BLOCK_BYTES) * 2);
            r = new AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferBytes)
                    .setAudioPlaybackCaptureConfig(config)
                    .build();
            if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                r.release();
                return "AudioRecord 未初始化（可能缺少录音权限）";
            }
            r.startRecording();
            if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                r.release();
                return "AudioRecord 启动录音失败";
            }
        } catch (Exception e) {
            Log.w(TAG, "audio capture init failed", e);
            if (r != null) {
                try {
                    r.release();
                } catch (Exception ignored) {
                    // ignore
                }
            }
            return "系统音频捕获不可用（" + e.getClass().getSimpleName()
                    + (e.getMessage() != null ? ": " + e.getMessage() : "") + "）";
        }

        record = r;
        running = true;
        thread = new Thread(this::loop, "LanCast-audio");
        thread.start();
        Log.i(TAG, "audio capture started: " + SAMPLE_RATE + " Hz stereo PCM16");
        return null;
    }

    private void loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        final byte[] buf = new byte[BLOCK_BYTES];
        // 只锚定一次采集起点，之后严格按采样计数推进时间线。
        // AudioRecord.getTimestamp()/framePosition 在不少设备的 playback-capture 路径上
        // 与 read() 返回的帧数并不同步，逐块用它换算会让 PTS 忽前忽后；iOS 按 PTS
        // 绝对排程时表现为“电音/延迟越来越大”。采样计数时钟与采样内容天然一致。
        long basePtsUs = -1L;
        long framesTotal = 0;
        String reason = null;
        try {
            while (running) {
                int n = record.read(buf, 0, BLOCK_BYTES, AudioRecord.READ_BLOCKING);
                if (n <= 0) {
                    if (running) {
                        reason = "AudioRecord 读取错误（" + n + "）";
                    }
                    break;
                }
                int frames = n / BYTES_PER_FRAME;
                if (frames <= 0) {
                    continue;
                }
                n = frames * BYTES_PER_FRAME;
                if (basePtsUs < 0) {
                    // 第一块 read 返回时，该块正好采完；回推其块首的 CLOCK_MONOTONIC 时间。
                    basePtsUs = System.nanoTime() / 1000L
                            - (frames * 1_000_000L) / SAMPLE_RATE;
                }
                long ptsUs = basePtsUs + (framesTotal * 1_000_000L) / SAMPLE_RATE;
                framesTotal += frames;
                sink.offerAudio(ptsUs, buf, n);
            }
        } catch (Exception e) {
            if (running) {
                Log.w(TAG, "audio capture loop failed", e);
                reason = "音频捕获异常（" + e.getClass().getSimpleName() + "）";
            }
        } finally {
            if (running) {
                running = false;
                if (reason == null) {
                    reason = "音频捕获已结束";
                }
                try {
                    listener.onAudioStopped(reason);
                } catch (Exception ignored) {
                    // ignore
                }
            }
        }
    }

    /** Stops capture (no listener callback) and releases the recorder. Idempotent. */
    void release() {
        running = false;
        AudioRecord r = record;
        if (r != null) {
            try {
                r.stop();
            } catch (Exception ignored) {
                // ignore
            }
        }
        Thread t = thread;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (r != null) {
            try {
                r.release();
            } catch (Exception ignored) {
                // ignore
            }
        }
        record = null;
        thread = null;
    }
}
