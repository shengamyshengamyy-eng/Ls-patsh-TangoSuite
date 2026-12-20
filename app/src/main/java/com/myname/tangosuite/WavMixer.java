package com.myname.tangosuite;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;

import de.robv.android.xposed.XposedBridge;

/**
 * Streaming, low-memory WAV mixer that aligns remote and mic PCM16 WAV files by start timestamp,
 * resamples mismatched sample rates (e.g. 16kHz mic + 48kHz remote), and applies soft limiting.
 */
public final class WavMixer {

    private WavMixer() {}

    public static boolean mixTwoTracks(
            TrackRecorder.RecordedTrackInfo remote,
            TrackRecorder.RecordedTrackInfo mic,
            File outFile,
            boolean stereoSplit,
            float remoteGain,
            float micGain
    ) {
        if (remote == null || mic == null || outFile == null) {
            return false;
        }
        if (!remote.file.exists() || !mic.file.exists()) {
            return false;
        }

        int targetRate = Math.max(remote.sampleRate, mic.sampleRate);
        if (targetRate < 8000) {
            targetRate = 8000;
        } else if (targetRate > 48000) {
            targetRate = 48000;
        }
        int outChannels = stereoSplit ? 2 : 1;

        long minStart = Math.min(remote.startElapsedMs, mic.startElapsedMs);
        long remoteDelayMs = Math.min(ModuleConfig.MAX_ALIGN_DELAY_MS, Math.max(0L, remote.startElapsedMs - minStart));
        long micDelayMs = Math.min(ModuleConfig.MAX_ALIGN_DELAY_MS, Math.max(0L, mic.startElapsedMs - minStart));

        long remoteDelayFrames = (remoteDelayMs * targetRate) / 1000L;
        long micDelayFrames = (micDelayMs * targetRate) / 1000L;

        MonoResamplerReader remoteReader = null;
        MonoResamplerReader micReader = null;
        BufferedOutputStream out = null;
        long dataBytesWritten = 0L;

        try {
            remoteReader = new MonoResamplerReader(remote, targetRate, remoteDelayFrames);
            micReader = new MonoResamplerReader(mic, targetRate, micDelayFrames);

            byte[] zeroHeader = new byte[WavUtils.HEADER_SIZE];
            out = new BufferedOutputStream(new FileOutputStream(outFile), 16384);
            out.write(zeroHeader);

            byte[] outBuf = new byte[8192];
            int outPos = 0;

            float[] remoteSample = new float[1];
            float[] micSample = new float[1];

            while (dataBytesWritten < WavUtils.MAX_WAV_DATA_BYTES) {
                boolean hasR = remoteReader.nextSample(remoteSample);
                boolean hasM = micReader.nextSample(micSample);
                if (!hasR && !hasM) {
                    break;
                }

                float r = hasR ? (remoteSample[0] * remoteGain) : 0.0f;
                float m = hasM ? (micSample[0] * micGain) : 0.0f;

                if (stereoSplit) {
                    short leftMic = floatToPcm16Soft(m);
                    short rightRemote = floatToPcm16Soft(r);
                    outBuf[outPos++] = (byte) (leftMic & 0xFF);
                    outBuf[outPos++] = (byte) ((leftMic >> 8) & 0xFF);
                    outBuf[outPos++] = (byte) (rightRemote & 0xFF);
                    outBuf[outPos++] = (byte) ((rightRemote >> 8) & 0xFF);
                    dataBytesWritten += 4L;
                } else {
                    short mixed = floatToPcm16Soft(r + m);
                    outBuf[outPos++] = (byte) (mixed & 0xFF);
                    outBuf[outPos++] = (byte) ((mixed >> 8) & 0xFF);
                    dataBytesWritten += 2L;
                }

                if (outPos >= outBuf.length - 4) {
                    out.write(outBuf, 0, outPos);
                    outPos = 0;
                }
            }

            if (outPos > 0) {
                out.write(outBuf, 0, outPos);
            }
            out.flush();
            out.close();
            out = null;

            if (dataBytesWritten <= 0L) {
                WavUtils.safeDelete(outFile);
                return false;
            }

            try (RandomAccessFile raf = new RandomAccessFile(outFile, "rw")) {
                WavUtils.writeWavHeader(raf, dataBytesWritten, targetRate, outChannels);
                raf.getFD().sync();
            }

            XposedBridge.log(ModuleConfig.TAG + "Mixed both tracks successfully: "
                    + outFile.getName() + " (" + targetRate + "Hz, " + outChannels + "ch, "
                    + "rDelay=" + remoteDelayMs + "ms, mDelay=" + micDelayMs + "ms)");
            return true;
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "WavMixer error: " + t.getMessage());
            WavUtils.safeDelete(outFile);
            return false;
        } finally {
            if (remoteReader != null) {
                remoteReader.close();
            }
            if (micReader != null) {
                micReader.close();
            }
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Smooth soft-knee limiter: linear up to 0.8 (keeps normal single-speaker audio loud and untouched),
     * smoothly compresses overlapping peaks so the sum never hard-clips past [-1.0, 1.0].
     */
    private static short floatToPcm16Soft(float x) {
        if (Float.isNaN(x)) {
            return 0;
        }
        float abs = Math.abs(x);
        float limited;
        if (abs <= 0.8f) {
            limited = x;
        } else {
            float excess = abs - 0.8f;
            float compressed = 0.8f + 0.2f * (excess / (excess + 0.2f));
            limited = x < 0.0f ? -compressed : compressed;
        }
        return (short) Math.round(limited * 32767.0f);
    }

    private static final class MonoResamplerReader {
        private final InputStream in;
        private final int channels;
        private final int frameBytes;
        private final double step;
        private final long totalSrcFrames;

        private final byte[] frameBuf;
        private long delayRemaining;
        private long outIndex = 0L;

        private long loadedIndex = -1L;
        private float currSample = 0.0f;
        private float nextSample = 0.0f;
        private boolean hasCurr = false;
        private boolean hasNext = false;
        private long srcFramesRead = 0L;

        MonoResamplerReader(TrackRecorder.RecordedTrackInfo info, int targetRate, long delayFrames) throws IOException {
            this.channels = info.channels;
            this.frameBytes = channels * 2;
            this.step = ((double) info.sampleRate) / ((double) targetRate);
            long fileDataBytes = Math.max(0L, info.file.length() - WavUtils.HEADER_SIZE);
            this.totalSrcFrames = fileDataBytes / frameBytes;
            this.frameBuf = new byte[frameBytes];
            this.delayRemaining = Math.max(0L, delayFrames);

            this.in = new BufferedInputStream(new FileInputStream(info.file), 16384);
            skipExact(this.in, WavUtils.HEADER_SIZE);

            // Prime first two frames for linear interpolation
            if (readNextFrameFromDisk(0)) {
                currSample = bytesToMonoFloat(frameBuf, channels);
                hasCurr = true;
                loadedIndex = 0L;
                if (readNextFrameFromDisk(1)) {
                    nextSample = bytesToMonoFloat(frameBuf, channels);
                    hasNext = true;
                } else {
                    nextSample = currSample;
                    hasNext = false;
                }
            }
        }

        boolean nextSample(float[] out) throws IOException {
            if (delayRemaining > 0L) {
                delayRemaining--;
                out[0] = 0.0f;
                return true;
            }
            if (!hasCurr) {
                return false;
            }

            double srcPos = outIndex * step;
            long baseIdx = (long) Math.floor(srcPos);
            double frac = srcPos - baseIdx;

            if (baseIdx >= totalSrcFrames) {
                return false;
            }

            while (loadedIndex < baseIdx) {
                if (!advanceOneFrame()) {
                    return false;
                }
            }

            if (hasNext) {
                out[0] = (float) (currSample + frac * (nextSample - currSample));
            } else {
                out[0] = currSample;
            }
            outIndex++;
            return true;
        }

        private boolean advanceOneFrame() throws IOException {
            if (!hasNext) {
                hasCurr = false;
                return false;
            }
            currSample = nextSample;
            loadedIndex++;
            if (readNextFrameFromDisk(loadedIndex + 1L)) {
                nextSample = bytesToMonoFloat(frameBuf, channels);
                hasNext = true;
            } else {
                nextSample = currSample;
                hasNext = false;
            }
            return true;
        }

        private boolean readNextFrameFromDisk(long expectedIdx) throws IOException {
            if (srcFramesRead >= totalSrcFrames || expectedIdx >= totalSrcFrames) {
                return false;
            }
            int read = 0;
            while (read < frameBytes) {
                int n = in.read(frameBuf, read, frameBytes - read);
                if (n <= 0) {
                    return false;
                }
                read += n;
            }
            srcFramesRead++;
            return true;
        }

        private static float bytesToMonoFloat(byte[] frame, int channels) {
            int sum = 0;
            for (int c = 0; c < channels; c++) {
                int lo = frame[c * 2] & 0xFF;
                int hi = frame[c * 2 + 1]; // signed
                short s = (short) ((hi << 8) | lo);
                sum += s;
            }
            return (sum / (float) channels) / 32768.0f;
        }

        private static void skipExact(InputStream in, long count) throws IOException {
            long skipped = 0L;
            while (skipped < count) {
                long n = in.skip(count - skipped);
                if (n <= 0L) {
                    if (in.read() == -1) {
                        break;
                    }
                    skipped++;
                } else {
                    skipped += n;
                }
            }
        }

        void close() {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
