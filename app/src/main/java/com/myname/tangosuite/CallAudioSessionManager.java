package com.myname.tangosuite;

import android.content.Context;
import android.os.SystemClock;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import de.robv.android.xposed.XposedBridge;

/**
 * Coordinates remote (AudioTrack) and mic (AudioRecord) TrackRecorders into a single call session,
 * merges them into a unified *_both.wav file when both sides are present, and exports to Downloads.
 */
public final class CallAudioSessionManager {

    private static final CallAudioSessionManager INSTANCE = new CallAudioSessionManager();

    private final Object lock = new Object();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();

    private CallSession activeSession = null;
    private ScheduledFuture<?> finalizeFuture = null;

    private CallAudioSessionManager() {}

    public static CallAudioSessionManager getInstance() {
        return INSTANCE;
    }

    public TrackRecorder createAndStartRecorder(
            Context ctx,
            TrackRecorder.TrackKind kind,
            int sampleRate,
            int channels
    ) {
        if (ctx == null || sampleRate <= 0 || channels <= 0 || channels > 8) {
            return null;
        }
        final Context appCtx = ctx.getApplicationContext();
        try {
            File baseDir = appCtx.getExternalFilesDir(null);
            if (baseDir == null) {
                baseDir = appCtx.getFilesDir();
            }
            File outDir = new File(baseDir, ModuleConfig.OUTPUT_SUBDIR);
            if (!outDir.exists() && !outDir.mkdirs()) {
                XposedBridge.log(ModuleConfig.TAG + "Could not create directory: " + outDir.getAbsolutePath());
                return null;
            }

            long nowElapsed = SystemClock.elapsedRealtime();
            String sessionStamp;
            final CallSession session;
            synchronized (lock) {
                cancelFinalizeTimerLocked();
                if (activeSession == null) {
                    String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                    activeSession = new CallSession(appCtx, outDir, stamp);
                }
                session = activeSession;
                session.activeRecorders++;
                sessionStamp = session.stamp;
            }

            String uniqueSuffix = new SimpleDateFormat("HHmmss_SSS", Locale.US).format(new Date());
            String sideTag = (kind == TrackRecorder.TrackKind.REMOTE) ? "remote" : "mic";
            String fileName = "tango_" + sessionStamp + "_" + sideTag + "_" + uniqueSuffix
                    + "_" + sampleRate + "Hz_" + channels + "ch.wav";
            File wavFile = new File(outDir, fileName);

            TrackRecorder recorder = new TrackRecorder(
                    appCtx,
                    kind,
                    wavFile,
                    sampleRate,
                    channels,
                    nowElapsed,
                    new TrackRecorder.CompletionListener() {
                        @Override
                        public void onTrackFinished(TrackRecorder.RecordedTrackInfo info, boolean kept) {
                            onRecorderFinished(session, info, kept);
                        }
                    }
            );
            recorder.start();
            XposedBridge.log(ModuleConfig.TAG + "Started " + sideTag + " recording: " + wavFile.getName());
            return recorder;
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "createAndStartRecorder failed: " + t.getMessage());
            synchronized (lock) {
                if (activeSession != null && activeSession.activeRecorders > 0) {
                    activeSession.activeRecorders--;
                }
            }
            return null;
        }
    }

    public void scheduleIdleCheck(final Runnable task, long delayMs) {
        try {
            executor.schedule(task, delayMs, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
        }
    }

    private void onRecorderFinished(CallSession session, TrackRecorder.RecordedTrackInfo info, boolean kept) {
        synchronized (lock) {
            if (session.activeRecorders > 0) {
                session.activeRecorders--;
            }
            if (kept && info != null) {
                if (info.kind == TrackRecorder.TrackKind.REMOTE) {
                    session.remoteTracks.add(info);
                } else {
                    session.micTracks.add(info);
                }
            }

            if (session == activeSession && session.activeRecorders == 0) {
                cancelFinalizeTimerLocked();
                boolean hasBoth = !session.remoteTracks.isEmpty() && !session.micTracks.isEmpty();
                boolean hasAny = !session.remoteTracks.isEmpty() || !session.micTracks.isEmpty();
                if (!hasAny) {
                    activeSession = null;
                    return;
                }
                long graceMs = hasBoth ? ModuleConfig.SESSION_BOTH_GRACE_MS : ModuleConfig.SESSION_SOLO_GRACE_MS;
                final CallSession target = session;
                finalizeFuture = executor.schedule(new Runnable() {
                    @Override
                    public void run() {
                        finalizeSessionIfIdle(target);
                    }
                }, graceMs, TimeUnit.MILLISECONDS);
            }
        }
    }

    private void finalizeSessionIfIdle(CallSession target) {
        List<TrackRecorder.RecordedTrackInfo> remotes;
        List<TrackRecorder.RecordedTrackInfo> mics;
        Context appCtx;
        File outDir;
        String stamp;

        synchronized (lock) {
            if (target != activeSession || target.activeRecorders > 0) {
                return;
            }
            remotes = new ArrayList<>(target.remoteTracks);
            mics = new ArrayList<>(target.micTracks);
            appCtx = target.appContext;
            outDir = target.outDir;
            stamp = target.stamp;
            activeSession = null;
            finalizeFuture = null;
        }

        exportSession(appCtx, outDir, stamp, remotes, mics);
    }

    private void exportSession(
            Context appCtx,
            File outDir,
            String stamp,
            List<TrackRecorder.RecordedTrackInfo> remotes,
            List<TrackRecorder.RecordedTrackInfo> mics
    ) {
        try {
            boolean mixedOk = false;
            TrackRecorder.RecordedTrackInfo bestRemote = findLongest(remotes);
            TrackRecorder.RecordedTrackInfo bestMic = findLongest(mics);

            if (ModuleConfig.ENABLE_MIXED_BOTH_FILE && bestRemote != null && bestMic != null) {
                String modeSuffix = ModuleConfig.STEREO_SPLIT_BOTH ? "both_stereo" : "both";
                File mixedFile = new File(outDir, "tango_" + stamp + "_" + modeSuffix + ".wav");
                mixedOk = WavMixer.mixTwoTracks(
                        bestRemote,
                        bestMic,
                        mixedFile,
                        ModuleConfig.STEREO_SPLIT_BOTH,
                        ModuleConfig.REMOTE_MIX_GAIN,
                        ModuleConfig.MIC_MIX_GAIN
                );
                if (mixedOk) {
                    boolean copied = WavUtils.copyToDownloads(appCtx, mixedFile);
                    if (copied) {
                        XposedBridge.log(ModuleConfig.TAG + "Saved mixed file to Downloads/"
                                + ModuleConfig.OUTPUT_SUBDIR + "/" + mixedFile.getName());
                        if (ModuleConfig.DELETE_INTERNAL_AFTER_EXPORT) {
                            WavUtils.safeDelete(mixedFile);
                        }
                    }
                }
            }

            int separateExported = 0;
            boolean shouldExportSeparate = ModuleConfig.SAVE_SEPARATE_TRACKS || !mixedOk;

            for (TrackRecorder.RecordedTrackInfo info : remotes) {
                if (shouldExportSeparate) {
                    if (WavUtils.copyToDownloads(appCtx, info.file)) {
                        separateExported++;
                        if (ModuleConfig.DELETE_INTERNAL_AFTER_EXPORT) {
                            WavUtils.safeDelete(info.file);
                        }
                    }
                } else if (ModuleConfig.DELETE_INTERNAL_AFTER_EXPORT) {
                    WavUtils.safeDelete(info.file);
                }
            }

            for (TrackRecorder.RecordedTrackInfo info : mics) {
                if (shouldExportSeparate) {
                    if (WavUtils.copyToDownloads(appCtx, info.file)) {
                        separateExported++;
                        if (ModuleConfig.DELETE_INTERNAL_AFTER_EXPORT) {
                            WavUtils.safeDelete(info.file);
                        }
                    }
                } else if (ModuleConfig.DELETE_INTERNAL_AFTER_EXPORT) {
                    WavUtils.safeDelete(info.file);
                }
            }

            if (mixedOk) {
                WavUtils.showToast(appCtx, "تم حفظ تسجيل المكالمة (الطرفين) في Downloads/" + ModuleConfig.OUTPUT_SUBDIR);
            } else if (separateExported > 0) {
                String label = (!remotes.isEmpty() && !mics.isEmpty())
                        ? "تم حفظ مساري الطرفين منفصلين في Downloads/" + ModuleConfig.OUTPUT_SUBDIR
                        : (!remotes.isEmpty()
                            ? "تم حفظ صوت الطرف الآخر في Downloads/" + ModuleConfig.OUTPUT_SUBDIR
                            : "تم حفظ صوت الميكروفون في Downloads/" + ModuleConfig.OUTPUT_SUBDIR);
                WavUtils.showToast(appCtx, label);
            } else {
                WavUtils.showToast(appCtx, "تم حفظ التسجيل داخل مجلد بيانات التطبيق");
            }
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "exportSession failed: " + t.getMessage());
        }
    }

    private static TrackRecorder.RecordedTrackInfo findLongest(List<TrackRecorder.RecordedTrackInfo> list) {
        TrackRecorder.RecordedTrackInfo best = null;
        for (TrackRecorder.RecordedTrackInfo info : list) {
            if (best == null || info.durationMs > best.durationMs) {
                best = info;
            }
        }
        return best;
    }

    private void cancelFinalizeTimerLocked() {
        if (finalizeFuture != null) {
            finalizeFuture.cancel(false);
            finalizeFuture = null;
        }
    }

    private static final class CallSession {
        final Context appContext;
        final File outDir;
        final String stamp;
        final List<TrackRecorder.RecordedTrackInfo> remoteTracks = new ArrayList<>();
        final List<TrackRecorder.RecordedTrackInfo> micTracks = new ArrayList<>();
        int activeRecorders = 0;

        CallSession(Context appContext, File outDir, String stamp) {
            this.appContext = appContext;
            this.outDir = outDir;
            this.stamp = stamp;
        }
    }
}
