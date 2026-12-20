package com.myname.tangosuite;

/**
 * Central configuration switches for TangoSuite.
 * Edit values below and rebuild via GitHub Actions if you want to customize behavior.
 */
public final class ModuleConfig {

    private ModuleConfig() {}

    public static final String TAG = "[TangoSuite] ";
    public static final String MODULE_PKG = "com.myname.tangosuite";
    public static final String OUTPUT_SUBDIR = "TangoCallRec";

    // --- Screen Protection Bypass (from MyDisableSecure) ---
    public static final boolean ENABLE_DISABLE_FLAG_SECURE = true;

    // --- Screen Recorder Internal Audio Unlock (from TangoCallAudio) ---
    public static final boolean ENABLE_CAPTURE_POLICY_REWRITE = true;
    // Set to false if you notice speaker echo bleeding into your mic track
    // and only want direct WAV recording without Android screen recorder capture.
    public static final boolean ENABLE_USAGE_TO_MEDIA_REWRITE = true;

    // --- Direct Two-Way Call Audio WAV Recording ---
    public static final boolean ENABLE_REMOTE_AUDIO_RECORDING = true; // AudioTrack.write (other person)
    public static final boolean ENABLE_MIC_AUDIO_RECORDING = true;    // AudioRecord.read (your mic)

    // Automatically mixes Remote + Mic into a single playable *_both.wav file
    public static final boolean ENABLE_MIXED_BOTH_FILE = true;
    // false = mono centered mix (both voices in both ears, best for normal listening)
    // true  = stereo split (Left = Mic, Right = Remote, best for audio editing)
    public static final boolean STEREO_SPLIT_BOTH = false;

    // Keep separate *_remote.wav and *_mic.wav files in Downloads alongside *_both.wav
    public static final boolean SAVE_SEPARATE_TRACKS = true;
    // Delete internal app-folder copy after confirming copy to Downloads succeeded
    public static final boolean DELETE_INTERNAL_AFTER_EXPORT = true;

    // Optional mixing gains (1.0f = original volume)
    public static final float REMOTE_MIX_GAIN = 1.0f;
    public static final float MIC_MIX_GAIN = 1.0f;

    // Minimum duration to keep a recording (filters out UI clicks/beeps)
    public static final long MIN_DURATION_MS = 1000L;
    // Maximum alignment offset when mixing remote and mic tracks
    public static final long MAX_ALIGN_DELAY_MS = 15000L;
    // Wait window after stop()/pause() before auto-finalizing an idle stream
    public static final long PAUSE_FINALIZE_DELAY_MS = 4000L;
    // Wait window after all streams close to catch late-closing pair tracks
    public static final long SESSION_BOTH_GRACE_MS = 2000L;
    public static final long SESSION_SOLO_GRACE_MS = 3500L;

    // Show short on-screen Toast messages on start/save
    public static final boolean ENABLE_TOAST_ALERTS = true;
}
