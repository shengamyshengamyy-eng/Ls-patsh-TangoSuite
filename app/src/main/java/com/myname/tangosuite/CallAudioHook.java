package com.myname.tangosuite;

import android.app.AndroidAppHelper;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.os.Build;

import java.nio.ByteBuffer;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import android.media.AudioManager;

/**
 * Hooks AudioAttributes / AudioManager (to unlock screen-recorder internal audio capture),
 * AudioTrack.write (remote party voice), and AudioRecord.read (local microphone voice).
 */
public final class CallAudioHook {

    private static final Map<AudioTrack, TrackRecorder> TRACK_RECORDERS = new WeakHashMap<>();
    private static final Object TRACK_LOCK = new Object();

    private static final Map<AudioRecord, TrackRecorder> RECORD_RECORDERS = new WeakHashMap<>();
    private static final Object RECORD_LOCK = new Object();

    private static final ThreadLocal<Integer> WRITE_DEPTH = new ThreadLocal<Integer>() {
        @Override
        protected Integer initialValue() {
            return 0;
        }
    };

    private static final ThreadLocal<Integer> SAVED_TRACK_BB_POS = new ThreadLocal<Integer>() {
        @Override
        protected Integer initialValue() {
            return -1;
        }
    };

    private static final ThreadLocal<Integer> READ_DEPTH = new ThreadLocal<Integer>() {
        @Override
        protected Integer initialValue() {
            return 0;
        }
    };

    private static final AtomicBoolean POLICY_SET_ONCE = new AtomicBoolean(false);
    private static final AtomicBoolean IS_CALL_ACTIVE = new AtomicBoolean(false);

    private CallAudioHook() {}

    public static void hookApp() {
        if (ModuleConfig.ENABLE_CAPTURE_POLICY_REWRITE || ModuleConfig.ENABLE_USAGE_TO_MEDIA_REWRITE) {
            hookAudioAttributesBuilder();
            hookAudioManagerCapturePolicy();
        }
        hookAudioManagerMode();
        if (ModuleConfig.ENABLE_REMOTE_AUDIO_RECORDING) {
            hookAudioTrackLifecycle();
            hookAudioTrackWrites();
        }
        if (ModuleConfig.ENABLE_MIC_AUDIO_RECORDING) {
            hookAudioRecordLifecycle();
            hookAudioRecordReads();
        }
    }

    // -------------------------------------------------------------------------
    // 1. Unlock screen-recorder internal audio capture (Android 10+)
    // -------------------------------------------------------------------------

    private static void hookAudioAttributesBuilder() {
        try {
            if (ModuleConfig.ENABLE_USAGE_TO_MEDIA_REWRITE) {
                XposedHelpers.findAndHookMethod(
                        AudioAttributes.Builder.class,
                        "setUsage",
                        int.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                int usage = (int) param.args[0];
                                if (usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
                                        || usage == AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING) {
                                    param.args[0] = AudioAttributes.USAGE_MEDIA;
                                    XposedBridge.log(ModuleConfig.TAG + "Usage rewritten " + usage + " -> USAGE_MEDIA");
                                }
                            }
                        }
                );

                XposedHelpers.findAndHookMethod(
                        AudioAttributes.Builder.class,
                        "setLegacyStreamType",
                        int.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                int streamType = (int) param.args[0];
                                if (streamType == AudioManager.STREAM_VOICE_CALL) {
                                    param.args[0] = AudioManager.STREAM_MUSIC;
                                    XposedBridge.log(ModuleConfig.TAG + "Legacy stream rewritten STREAM_VOICE_CALL -> STREAM_MUSIC");
                                }
                            }
                        }
                );
            }

            if (ModuleConfig.ENABLE_CAPTURE_POLICY_REWRITE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                XposedHelpers.findAndHookMethod(
                        AudioAttributes.Builder.class,
                        "setAllowedCapturePolicy",
                        int.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                int policy = (int) param.args[0];
                                if (policy != AudioAttributes.ALLOW_CAPTURE_BY_ALL) {
                                    param.args[0] = AudioAttributes.ALLOW_CAPTURE_BY_ALL;
                                    XposedBridge.log(ModuleConfig.TAG + "Capture policy forced to ALLOW_CAPTURE_BY_ALL");
                                }
                            }
                        }
                );

                XposedHelpers.findAndHookMethod(
                        AudioAttributes.Builder.class,
                        "build",
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                AudioAttributes.Builder builder = (AudioAttributes.Builder) param.thisObject;
                                if (builder != null) {
                                    builder.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_ALL);
                                }
                            }
                        }
                );
            }
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "hookAudioAttributesBuilder failed: " + t.getMessage());
        }
    }

    private static void hookAudioManagerCapturePolicy() {
        if (!ModuleConfig.ENABLE_CAPTURE_POLICY_REWRITE || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(
                    AudioManager.class,
                    "setAllowedCapturePolicy",
                    int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            int policy = (int) param.args[0];
                            if (policy != AudioAttributes.ALLOW_CAPTURE_BY_ALL) {
                                param.args[0] = AudioAttributes.ALLOW_CAPTURE_BY_ALL;
                            }
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "hookAudioManagerCapturePolicy failed: " + t.getMessage());
        }
    }

    private static void ensureProcessCapturePolicy() {
        if (!ModuleConfig.ENABLE_CAPTURE_POLICY_REWRITE || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return;
        }
        if (!POLICY_SET_ONCE.compareAndSet(false, true)) {
            return;
        }
        try {
            Context ctx = AndroidAppHelper.currentApplication();
            if (ctx != null) {
                AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
                if (am != null) {
                    am.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_ALL);
                    XposedBridge.log(ModuleConfig.TAG + "Process AudioManager ALLOW_CAPTURE_BY_ALL applied");
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "ensureProcessCapturePolicy failed: " + t.getMessage());
        }
    }

    private static void hookAudioManagerMode() {
        try {
            XposedHelpers.findAndHookMethod(
                    AudioManager.class,
                    "setMode",
                    int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            int mode = (int) param.args[0];
                            boolean active = (mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_IN_CALL);
                            if (IS_CALL_ACTIVE.get() != active) {
                                IS_CALL_ACTIVE.set(active);
                                XposedBridge.log(ModuleConfig.TAG + "Call state changed: " + active + " (mode=" + mode + ")");
                            }
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "hookAudioManagerMode failed: " + t.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 2. Remote party voice via AudioTrack.write
    // -------------------------------------------------------------------------

    private static void hookAudioTrackLifecycle() {
        try {
            XposedBridge.hookAllConstructors(AudioTrack.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable() || !(param.thisObject instanceof AudioTrack)) {
                        return;
                    }
                    ensureProcessCapturePolicy();
                    AudioTrack track = (AudioTrack) param.thisObject;
                    XposedBridge.log(ModuleConfig.TAG + "AudioTrack created: sr=" + safeTrackSampleRate(track)
                            + ", ch=" + safeTrackChannels(track)
                            + ", fmt=" + safeTrackFormat(track)
                            + ", usage=" + safeTrackUsage(track));
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "AudioTrack constructor hook failed: " + t.getMessage());
        }

        try {
            XposedHelpers.findAndHookMethod(AudioTrack.class, "pause", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.thisObject instanceof AudioTrack) {
                        pauseTrackRecorder((AudioTrack) param.thisObject);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "AudioTrack.pause hook failed: " + t.getMessage());
        }

        try {
            XposedHelpers.findAndHookMethod(AudioTrack.class, "stop", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.thisObject instanceof AudioTrack) {
                        pauseTrackRecorder((AudioTrack) param.thisObject);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "AudioTrack.stop hook failed: " + t.getMessage());
        }

        try {
            XposedHelpers.findAndHookMethod(AudioTrack.class, "release", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.thisObject instanceof AudioTrack) {
                        releaseTrackRecorder((AudioTrack) param.thisObject);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "AudioTrack.release hook failed: " + t.getMessage());
        }
    }

    private static void hookAudioTrackWrites() {
        XC_MethodHook byteWriteHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                enterDepth(WRITE_DEPTH);
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!exitDepth(WRITE_DEPTH) || param.hasThrowable()) {
                    return;
                }
                if (!(param.thisObject instanceof AudioTrack) || !(param.getResult() instanceof Integer)) {
                    return;
                }
                int written = (int) param.getResult();
                if (written <= 0 || !(param.args[0] instanceof byte[])) {
                    return;
                }
                AudioTrack track = (AudioTrack) param.thisObject;
                byte[] pcm16 = AudioFormatUtils.convertByteArrayToPcm16(
                        (byte[]) param.args[0], (int) param.args[1], written, safeTrackFormat(track));
                if (pcm16 != null && pcm16.length > 0) {
                    enqueueRemote(track, pcm16);
                }
            }
        };

        XC_MethodHook shortWriteHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                enterDepth(WRITE_DEPTH);
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!exitDepth(WRITE_DEPTH) || param.hasThrowable()) {
                    return;
                }
                if (!(param.thisObject instanceof AudioTrack) || !(param.getResult() instanceof Integer)) {
                    return;
                }
                int writtenShorts = (int) param.getResult();
                if (writtenShorts <= 0 || !(param.args[0] instanceof short[])) {
                    return;
                }
                byte[] pcm16 = AudioFormatUtils.convertShortArrayToPcm16(
                        (short[]) param.args[0], (int) param.args[1], writtenShorts);
                if (pcm16 != null && pcm16.length > 0) {
                    enqueueRemote((AudioTrack) param.thisObject, pcm16);
                }
            }
        };

        XC_MethodHook floatWriteHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                enterDepth(WRITE_DEPTH);
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!exitDepth(WRITE_DEPTH) || param.hasThrowable()) {
                    return;
                }
                if (!(param.thisObject instanceof AudioTrack) || !(param.getResult() instanceof Integer)) {
                    return;
                }
                int writtenFloats = (int) param.getResult();
                if (writtenFloats <= 0 || !(param.args[0] instanceof float[])) {
                    return;
                }
                byte[] pcm16 = AudioFormatUtils.convertFloatArrayToPcm16(
                        (float[]) param.args[0], (int) param.args[1], writtenFloats);
                if (pcm16 != null && pcm16.length > 0) {
                    enqueueRemote((AudioTrack) param.thisObject, pcm16);
                }
            }
        };

        XC_MethodHook bufferWriteHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                int depth = enterDepth(WRITE_DEPTH);
                if (depth == 0 && param.args[0] instanceof ByteBuffer) {
                    SAVED_TRACK_BB_POS.set(((ByteBuffer) param.args[0]).position());
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!exitDepth(WRITE_DEPTH)) {
                    return;
                }
                int startPos = SAVED_TRACK_BB_POS.get();
                SAVED_TRACK_BB_POS.set(-1);
                if (param.hasThrowable() || startPos < 0) {
                    return;
                }
                if (!(param.thisObject instanceof AudioTrack) || !(param.getResult() instanceof Integer)) {
                    return;
                }
                int writtenBytes = (int) param.getResult();
                if (writtenBytes <= 0 || !(param.args[0] instanceof ByteBuffer)) {
                    return;
                }
                ByteBuffer dup = ((ByteBuffer) param.args[0]).duplicate();
                if (startPos > dup.limit() || writtenBytes > dup.limit() - startPos) {
                    return;
                }
                dup.position(startPos);
                dup.limit(startPos + writtenBytes);
                AudioTrack track = (AudioTrack) param.thisObject;
                byte[] pcm16 = AudioFormatUtils.convertByteBufferToPcm16(dup, writtenBytes, safeTrackFormat(track));
                if (pcm16 != null && pcm16.length > 0) {
                    enqueueRemote(track, pcm16);
                }
            }
        };

        safeHookMethod(AudioTrack.class, "write", byteWriteHook, byte[].class, int.class, int.class);
        safeHookMethod(AudioTrack.class, "write", byteWriteHook, byte[].class, int.class, int.class, int.class);
        safeHookMethod(AudioTrack.class, "write", shortWriteHook, short[].class, int.class, int.class);
        safeHookMethod(AudioTrack.class, "write", shortWriteHook, short[].class, int.class, int.class, int.class);
        safeHookMethod(AudioTrack.class, "write", floatWriteHook, float[].class, int.class, int.class, int.class);
        safeHookMethod(AudioTrack.class, "write", bufferWriteHook, ByteBuffer.class, int.class, int.class);
        safeHookMethod(AudioTrack.class, "write", bufferWriteHook, ByteBuffer.class, int.class, int.class, long.class);
    }

    // -------------------------------------------------------------------------
    // 3. Local microphone voice via AudioRecord.read
    // -------------------------------------------------------------------------

    private static void hookAudioRecordLifecycle() {
        try {
            XposedBridge.hookAllConstructors(AudioRecord.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable() || !(param.thisObject instanceof AudioRecord)) {
                        return;
                    }
                    AudioRecord record = (AudioRecord) param.thisObject;
                    XposedBridge.log(ModuleConfig.TAG + "AudioRecord created: sr=" + safeRecordSampleRate(record)
                            + ", ch=" + safeRecordChannels(record)
                            + ", fmt=" + safeRecordFormat(record)
                            + ", src=" + safeRecordSource(record));
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "AudioRecord constructor hook failed: " + t.getMessage());
        }

        try {
            XposedHelpers.findAndHookMethod(AudioRecord.class, "stop", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.thisObject instanceof AudioRecord) {
                        pauseMicRecorder((AudioRecord) param.thisObject);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "AudioRecord.stop hook failed: " + t.getMessage());
        }

        try {
            XposedHelpers.findAndHookMethod(AudioRecord.class, "release", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.thisObject instanceof AudioRecord) {
                        releaseMicRecorder((AudioRecord) param.thisObject);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "AudioRecord.release hook failed: " + t.getMessage());
        }
    }

    private static void hookAudioRecordReads() {
        XC_MethodHook byteReadHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                enterDepth(READ_DEPTH);
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!exitDepth(READ_DEPTH) || param.hasThrowable()) {
                    return;
                }
                if (!(param.thisObject instanceof AudioRecord) || !(param.getResult() instanceof Integer)) {
                    return;
                }
                int readBytes = (int) param.getResult();
                if (readBytes <= 0 || !(param.args[0] instanceof byte[])) {
                    return;
                }
                AudioRecord record = (AudioRecord) param.thisObject;
                byte[] pcm16 = AudioFormatUtils.convertByteArrayToPcm16(
                        (byte[]) param.args[0], (int) param.args[1], readBytes, safeRecordFormat(record));
                if (pcm16 != null && pcm16.length > 0) {
                    enqueueMic(record, pcm16);
                }
            }
        };

        XC_MethodHook shortReadHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                enterDepth(READ_DEPTH);
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!exitDepth(READ_DEPTH) || param.hasThrowable()) {
                    return;
                }
                if (!(param.thisObject instanceof AudioRecord) || !(param.getResult() instanceof Integer)) {
                    return;
                }
                int readShorts = (int) param.getResult();
                if (readShorts <= 0 || !(param.args[0] instanceof short[])) {
                    return;
                }
                byte[] pcm16 = AudioFormatUtils.convertShortArrayToPcm16(
                        (short[]) param.args[0], (int) param.args[1], readShorts);
                if (pcm16 != null && pcm16.length > 0) {
                    enqueueMic((AudioRecord) param.thisObject, pcm16);
                }
            }
        };

        XC_MethodHook floatReadHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                enterDepth(READ_DEPTH);
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!exitDepth(READ_DEPTH) || param.hasThrowable()) {
                    return;
                }
                if (!(param.thisObject instanceof AudioRecord) || !(param.getResult() instanceof Integer)) {
                    return;
                }
                int readFloats = (int) param.getResult();
                if (readFloats <= 0 || !(param.args[0] instanceof float[])) {
                    return;
                }
                byte[] pcm16 = AudioFormatUtils.convertFloatArrayToPcm16(
                        (float[]) param.args[0], (int) param.args[1], readFloats);
                if (pcm16 != null && pcm16.length > 0) {
                    enqueueMic((AudioRecord) param.thisObject, pcm16);
                }
            }
        };

        XC_MethodHook bufferReadHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                enterDepth(READ_DEPTH);
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!exitDepth(READ_DEPTH) || param.hasThrowable()) {
                    return;
                }
                if (!(param.thisObject instanceof AudioRecord) || !(param.getResult() instanceof Integer)) {
                    return;
                }
                int readBytes = (int) param.getResult();
                if (readBytes <= 0 || !(param.args[0] instanceof ByteBuffer)) {
                    return;
                }
                AudioRecord record = (AudioRecord) param.thisObject;
                ByteBuffer src = (ByteBuffer) param.args[0];
                int fmt = safeRecordFormat(record);
                byte[] pcm16 = null;

                // Android AudioRecord.read(ByteBuffer, ...) writes at offset 0 for direct buffers
                // or arrayOffset() for heap-backed buffers without modifying position/limit.
                if (src.hasArray()) {
                    byte[] arr = src.array();
                    int offset = src.arrayOffset();
                    if (offset >= 0 && readBytes <= arr.length - offset) {
                        pcm16 = AudioFormatUtils.convertByteArrayToPcm16(arr, offset, readBytes, fmt);
                    }
                } else if (src.isDirect()) {
                    ByteBuffer dup = src.duplicate();
                    dup.clear();
                    if (readBytes <= dup.capacity()) {
                        dup.limit(readBytes);
                        pcm16 = AudioFormatUtils.convertByteBufferToPcm16(dup, readBytes, fmt);
                    }
                }

                if (pcm16 != null && pcm16.length > 0) {
                    enqueueMic(record, pcm16);
                }
            }
        };

        safeHookMethod(AudioRecord.class, "read", byteReadHook, byte[].class, int.class, int.class);
        safeHookMethod(AudioRecord.class, "read", byteReadHook, byte[].class, int.class, int.class, int.class);
        safeHookMethod(AudioRecord.class, "read", shortReadHook, short[].class, int.class, int.class);
        safeHookMethod(AudioRecord.class, "read", shortReadHook, short[].class, int.class, int.class, int.class);
        safeHookMethod(AudioRecord.class, "read", floatReadHook, float[].class, int.class, int.class, int.class);
        safeHookMethod(AudioRecord.class, "read", bufferReadHook, ByteBuffer.class, int.class);
        safeHookMethod(AudioRecord.class, "read", bufferReadHook, ByteBuffer.class, int.class, int.class);
    }

    // -------------------------------------------------------------------------
    // 4. Recorder lifecycle routing
    // -------------------------------------------------------------------------

    private static void enqueueRemote(AudioTrack track, byte[] pcm16) {
        int sr = safeTrackSampleRate(track);
        int ch = safeTrackChannels(track);
        if (sr <= 0 || ch <= 0 || ch > 8) {
            return;
        }
        TrackRecorder rec;
        synchronized (TRACK_LOCK) {
            rec = TRACK_RECORDERS.get(track);
            if (rec == null || rec.isStopRequested()) {
                if (!IS_CALL_ACTIVE.get()) {
                    return;
                }
                Context ctx = AndroidAppHelper.currentApplication();
                if (ctx == null) {
                    return;
                }
                rec = CallAudioSessionManager.getInstance()
                        .createAndStartRecorder(ctx, TrackRecorder.TrackKind.REMOTE, sr, ch);
                if (rec == null) {
                    return;
                }
                TRACK_RECORDERS.put(track, rec);
            }
        }
        rec.offer(pcm16);
    }

    private static void enqueueMic(AudioRecord record, byte[] pcm16) {
        int sr = safeRecordSampleRate(record);
        int ch = safeRecordChannels(record);
        if (sr <= 0 || ch <= 0 || ch > 8) {
            return;
        }
        TrackRecorder rec;
        synchronized (RECORD_LOCK) {
            rec = RECORD_RECORDERS.get(record);
            if (rec == null || rec.isStopRequested()) {
                if (!IS_CALL_ACTIVE.get()) {
                    return;
                }
                Context ctx = AndroidAppHelper.currentApplication();
                if (ctx == null) {
                    return;
                }
                rec = CallAudioSessionManager.getInstance()
                        .createAndStartRecorder(ctx, TrackRecorder.TrackKind.MIC, sr, ch);
                if (rec == null) {
                    return;
                }
                RECORD_RECORDERS.put(record, rec);
            }
        }
        rec.offer(pcm16);
    }

    private static void pauseTrackRecorder(final AudioTrack track) {
        final TrackRecorder rec;
        synchronized (TRACK_LOCK) {
            rec = TRACK_RECORDERS.get(track);
        }
        if (rec == null) {
            return;
        }
        final long genAtPause = rec.requestFlushAndMarkPaused();
        CallAudioSessionManager.getInstance().scheduleIdleCheck(new Runnable() {
            @Override
            public void run() {
                if (rec.isPaused() && rec.getWriteGeneration() == genAtPause) {
                    releaseTrackRecorderIfMatches(track, rec);
                }
            }
        }, ModuleConfig.PAUSE_FINALIZE_DELAY_MS);
    }

    private static void releaseTrackRecorder(AudioTrack track) {
        TrackRecorder rec;
        synchronized (TRACK_LOCK) {
            rec = TRACK_RECORDERS.remove(track);
        }
        if (rec != null) {
            rec.requestStop();
        }
    }

    private static void releaseTrackRecorderIfMatches(AudioTrack track, TrackRecorder expected) {
        TrackRecorder removed = null;
        synchronized (TRACK_LOCK) {
            if (TRACK_RECORDERS.get(track) == expected) {
                removed = TRACK_RECORDERS.remove(track);
            }
        }
        if (removed != null) {
            removed.requestStop();
        }
    }

    private static void pauseMicRecorder(final AudioRecord record) {
        final TrackRecorder rec;
        synchronized (RECORD_LOCK) {
            rec = RECORD_RECORDERS.get(record);
        }
        if (rec == null) {
            return;
        }
        final long genAtPause = rec.requestFlushAndMarkPaused();
        CallAudioSessionManager.getInstance().scheduleIdleCheck(new Runnable() {
            @Override
            public void run() {
                if (rec.isPaused() && rec.getWriteGeneration() == genAtPause) {
                    releaseMicRecorderIfMatches(record, rec);
                }
            }
        }, ModuleConfig.PAUSE_FINALIZE_DELAY_MS);
    }

    private static void releaseMicRecorder(AudioRecord record) {
        TrackRecorder rec;
        synchronized (RECORD_LOCK) {
            rec = RECORD_RECORDERS.remove(record);
        }
        if (rec != null) {
            rec.requestStop();
        }
    }

    private static void releaseMicRecorderIfMatches(AudioRecord record, TrackRecorder expected) {
        TrackRecorder removed = null;
        synchronized (RECORD_LOCK) {
            if (RECORD_RECORDERS.get(record) == expected) {
                removed = RECORD_RECORDERS.remove(record);
            }
        }
        if (removed != null) {
            removed.requestStop();
        }
    }

    // -------------------------------------------------------------------------
    // 5. Helpers
    // -------------------------------------------------------------------------

    private static void safeHookMethod(Class<?> target, String method, XC_MethodHook callback, Class<?>... argTypes) {
        try {
            Object[] params = new Object[argTypes.length + 1];
            System.arraycopy(argTypes, 0, params, 0, argTypes.length);
            params[argTypes.length] = callback;
            XposedHelpers.findAndHookMethod(target, method, params);
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + target.getSimpleName() + "." + method
                    + " (" + argTypes.length + " args) skipped: " + t.getMessage());
        }
    }

    private static int enterDepth(ThreadLocal<Integer> depth) {
        int prev = depth.get();
        depth.set(prev + 1);
        return prev;
    }

    private static boolean exitDepth(ThreadLocal<Integer> depth) {
        int next = depth.get() - 1;
        if (next <= 0) {
            depth.set(0);
            return true;
        }
        depth.set(next);
        return false;
    }

    private static int safeTrackSampleRate(AudioTrack track) {
        try { return track.getSampleRate(); } catch (Throwable ignored) { return 0; }
    }

    private static int safeTrackChannels(AudioTrack track) {
        try { return track.getChannelCount(); } catch (Throwable ignored) { return 0; }
    }

    private static int safeTrackFormat(AudioTrack track) {
        try { return track.getAudioFormat(); } catch (Throwable ignored) { return AudioFormat.ENCODING_INVALID; }
    }

    private static int safeTrackUsage(AudioTrack track) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                AudioAttributes attrs = track.getAudioAttributes();
                if (attrs != null) {
                    return attrs.getUsage();
                }
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private static int safeRecordSampleRate(AudioRecord record) {
        try { return record.getSampleRate(); } catch (Throwable ignored) { return 0; }
    }

    private static int safeRecordChannels(AudioRecord record) {
        try { return record.getChannelCount(); } catch (Throwable ignored) { return 0; }
    }

    private static int safeRecordFormat(AudioRecord record) {
        try { return record.getAudioFormat(); } catch (Throwable ignored) { return AudioFormat.ENCODING_INVALID; }
    }

    private static int safeRecordSource(AudioRecord record) {
        try { return record.getAudioSource(); } catch (Throwable ignored) { return -1; }
    }
}
