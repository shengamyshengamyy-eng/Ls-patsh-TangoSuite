package com.myname.tangosuite;

import android.content.Context;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XposedBridge;

/**
 * Asynchronous off-thread WAV recorder for a single AudioTrack (remote) or AudioRecord (mic).
 */
public final class TrackRecorder implements Runnable {

    public enum TrackKind {
        REMOTE,
        MIC
    }

    public static final class RecordedTrackInfo {
        public final TrackKind kind;
        public final File file;
        public final int sampleRate;
        public final int channels;
        public final long startElapsedMs;
        public final long dataBytes;
        public final long durationMs;

        public RecordedTrackInfo(TrackKind kind, File file, int sampleRate, int channels,
                                 long startElapsedMs, long dataBytes, long durationMs) {
            this.kind = kind;
            this.file = file;
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.startElapsedMs = startElapsedMs;
            this.dataBytes = dataBytes;
            this.durationMs = durationMs;
        }
    }

    public interface CompletionListener {
        void onTrackFinished(RecordedTrackInfo info, boolean kept);
    }

    private static final int MAX_QUEUE_CHUNKS = 500;
    private static final byte[] FLUSH_SENTINEL = new byte[0];
    private static final byte[] STOP_SENTINEL = new byte[0];

    private final Context appContext;
    private final TrackKind kind;
    private final File wavFile;
    private final int sampleRate;
    private final int channels;
    private final long startElapsedMs;
    private final long bytesPerSecond;
    private final long minSaveBytes;
    private final long flushIntervalBytes;
    private final CompletionListener listener;

    private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>(MAX_QUEUE_CHUNKS);
    private final AtomicBoolean notifiedStart = new AtomicBoolean(false);
    private final AtomicBoolean stopRequested = new AtomicBoolean(false);
    private final AtomicLong writeGeneration = new AtomicLong(0L);
    private volatile boolean paused = false;

    public TrackRecorder(Context appContext, TrackKind kind, File wavFile, int sampleRate,
                         int channels, long startElapsedMs, CompletionListener listener) {
        this.appContext = appContext;
        this.kind = kind;
        this.wavFile = wavFile;
        this.sampleRate = sampleRate;
        this.channels = channels;
        this.startElapsedMs = startElapsedMs;
        this.listener = listener;
        this.bytesPerSecond = (long) sampleRate * channels * 2L;
        this.minSaveBytes = Math.max(1L, (bytesPerSecond * ModuleConfig.MIN_DURATION_MS) / 1000L);
        this.flushIntervalBytes = Math.max(4096L, bytesPerSecond * 2L);
    }

    public TrackKind getKind() {
        return kind;
    }

    public long getWriteGeneration() {
        return writeGeneration.get();
    }

    public boolean isPaused() {
        return paused;
    }

    public boolean isStopRequested() {
        return stopRequested.get();
    }

    public void start() {
        Thread worker = new Thread(this, "TangoSuite-" + kind.name());
        worker.setDaemon(false);
        worker.start();
    }

    public void offer(byte[] pcm16) {
        if (stopRequested.get() || pcm16 == null || pcm16.length == 0) {
            return;
        }
        paused = false;
        writeGeneration.incrementAndGet();
        queue.offer(pcm16);
    }

    public long requestFlushAndMarkPaused() {
        paused = true;
        queue.offer(FLUSH_SENTINEL);
        return writeGeneration.get();
    }

    public void requestStop() {
        if (!stopRequested.compareAndSet(false, true)) {
            return;
        }
        if (!queue.offer(STOP_SENTINEL)) {
            queue.poll();
            queue.offer(STOP_SENTINEL);
        }
    }

    @Override
    public void run() {
        RandomAccessFile raf = null;
        long totalDataBytes = 0L;
        long bytesSinceFlush = 0L;

        try {
            raf = new RandomAccessFile(wavFile, "rw");
            WavUtils.writeWavHeader(raf, 0L, sampleRate, channels);

            while (true) {
                byte[] chunk = queue.take();
                if (chunk == STOP_SENTINEL) {
                    break;
                }
                if (chunk == FLUSH_SENTINEL) {
                    WavUtils.updateWavHeader(raf, totalDataBytes);
                    bytesSinceFlush = 0L;
                    continue;
                }
                if (totalDataBytes >= WavUtils.MAX_WAV_DATA_BYTES) {
                    continue;
                }
                long remaining = WavUtils.MAX_WAV_DATA_BYTES - totalDataBytes;
                int toWrite = (int) Math.min(chunk.length, remaining);
                raf.write(chunk, 0, toWrite);
                totalDataBytes += toWrite;
                bytesSinceFlush += toWrite;

                if (totalDataBytes >= minSaveBytes && notifiedStart.compareAndSet(false, true)) {
                    String sideLabel = (kind == TrackKind.REMOTE) ? "صوت الطرف الآخر" : "صوت الميكروفون";
                    WavUtils.showToast(appContext, "TangoSuite: جاري تسجيل " + sideLabel);
                }

                if (bytesSinceFlush >= flushIntervalBytes) {
                    WavUtils.updateWavHeader(raf, totalDataBytes);
                    bytesSinceFlush = 0L;
                }
            }

            WavUtils.updateWavHeader(raf, totalDataBytes);
        } catch (InterruptedException ignored) {
            if (raf != null) {
                try {
                    WavUtils.updateWavHeader(raf, totalDataBytes);
                } catch (Throwable ignored2) {
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + kind.name() + " writer error: " + t.getMessage());
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (Throwable ignored) {
                }
            }
        }

        boolean kept = totalDataBytes >= minSaveBytes;
        long durationMs = (bytesPerSecond > 0L) ? (totalDataBytes * 1000L) / bytesPerSecond : 0L;

        if (!kept) {
            WavUtils.safeDelete(wavFile);
            XposedBridge.log(ModuleConfig.TAG + "Discarded short " + kind.name()
                    + " stream (" + durationMs + "ms): " + wavFile.getName());
        } else {
            XposedBridge.log(ModuleConfig.TAG + "Finished " + kind.name()
                    + " stream (" + durationMs + "ms, " + sampleRate + "Hz, " + channels + "ch): "
                    + wavFile.getName());
        }

        RecordedTrackInfo info = new RecordedTrackInfo(
                kind, wavFile, sampleRate, channels, startElapsedMs, totalDataBytes, durationMs
        );
        if (listener != null) {
            listener.onTrackFinished(info, kept);
        }
    }
}
