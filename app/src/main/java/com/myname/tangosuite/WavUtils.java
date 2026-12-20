package com.myname.tangosuite;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import de.robv.android.xposed.XposedBridge;

/**
 * Shared WAV header helpers, MediaStore Downloads export, and safe Toast notifications.
 */
public final class WavUtils {

    public static final int HEADER_SIZE = 44;
    public static final long MAX_WAV_DATA_BYTES = 0x7FFFFFD0L; // ~2 GB RIFF safety limit

    private WavUtils() {}

    public static void writeWavHeader(RandomAccessFile raf, long dataSize, int sampleRate, int channels) throws IOException {
        int byteRate = sampleRate * channels * 2;
        int blockAlign = channels * 2;
        ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        header.put(new byte[]{'R', 'I', 'F', 'F'});
        header.putInt((int) (36L + dataSize));
        header.put(new byte[]{'W', 'A', 'V', 'E'});
        header.put(new byte[]{'f', 'm', 't', ' '});
        header.putInt(16); // PCM subchunk size
        header.putShort((short) 1); // PCM format = 1
        header.putShort((short) channels);
        header.putInt(sampleRate);
        header.putInt(byteRate);
        header.putShort((short) blockAlign);
        header.putShort((short) 16); // bits per sample
        header.put(new byte[]{'d', 'a', 't', 'a'});
        header.putInt((int) dataSize);
        raf.seek(0L);
        raf.write(header.array());
    }

    public static void updateWavHeader(RandomAccessFile raf, long dataSize) throws IOException {
        long pos = raf.getFilePointer();
        ByteBuffer sizeBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        sizeBuf.putInt((int) (36L + dataSize));
        raf.seek(4L);
        raf.write(sizeBuf.array());
        sizeBuf.clear();
        sizeBuf.putInt((int) dataSize);
        raf.seek(40L);
        raf.write(sizeBuf.array());
        raf.seek(pos);
        raf.getFD().sync();
    }

    public static boolean copyToDownloads(Context ctx, File src) {
        if (ctx == null || src == null || !src.exists() || src.length() <= HEADER_SIZE) {
            return false;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return false;
        }
        ContentResolver resolver = ctx.getContentResolver();
        Uri uri = null;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, src.getName());
            values.put(MediaStore.MediaColumns.MIME_TYPE, "audio/wav");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/" + ModuleConfig.OUTPUT_SUBDIR);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);

            uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                return false;
            }

            try (FileInputStream in = new FileInputStream(src);
                 OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) {
                    resolver.delete(uri, null, null);
                    return false;
                }
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                out.flush();
            }

            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
            return true;
        } catch (Throwable t) {
            XposedBridge.log(ModuleConfig.TAG + "copyToDownloads failed: " + t.getMessage());
            if (uri != null) {
                try {
                    resolver.delete(uri, null, null);
                } catch (Throwable ignored) {
                }
            }
            return false;
        }
    }

    public static void safeDelete(File file) {
        if (file != null && file.exists()) {
            try {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            } catch (Throwable ignored) {
            }
        }
    }

    public static void showToast(final Context ctx, final String msg) {
        if (!ModuleConfig.ENABLE_TOAST_ALERTS || ctx == null) {
            return;
        }
        try {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    try {
                        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }
}
