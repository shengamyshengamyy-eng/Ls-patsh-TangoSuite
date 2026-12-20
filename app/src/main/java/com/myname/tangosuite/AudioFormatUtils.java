package com.myname.tangosuite;

import android.media.AudioFormat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XposedBridge;

/**
 * Converts PCM audio buffers (8-bit, 16-bit, float) into little-endian 16-bit PCM byte arrays.
 */
public final class AudioFormatUtils {

    private static final AtomicBoolean LOGGED_NON_PCM = new AtomicBoolean(false);

    private AudioFormatUtils() {}

    public static byte[] convertShortArrayToPcm16(short[] data, int offset, int length) {
        if (data == null || offset < 0 || length <= 0 || length > data.length - offset) {
            return null;
        }
        byte[] out = new byte[length * 2];
        for (int i = 0; i < length; i++) {
            short s = data[offset + i];
            out[i * 2] = (byte) (s & 0xFF);
            out[i * 2 + 1] = (byte) ((s >> 8) & 0xFF);
        }
        return out;
    }

    public static byte[] convertFloatArrayToPcm16(float[] data, int offset, int length) {
        if (data == null || offset < 0 || length <= 0 || length > data.length - offset) {
            return null;
        }
        byte[] out = new byte[length * 2];
        for (int i = 0; i < length; i++) {
            short s = floatToPcm16(data[offset + i]);
            out[i * 2] = (byte) (s & 0xFF);
            out[i * 2 + 1] = (byte) ((s >> 8) & 0xFF);
        }
        return out;
    }

    public static byte[] convertByteArrayToPcm16(byte[] data, int offset, int length, int encoding) {
        if (data == null || offset < 0 || length <= 0 || length > data.length - offset) {
            return null;
        }
        if (encoding == AudioFormat.ENCODING_PCM_16BIT) {
            int aligned = length & ~1;
            if (aligned <= 0) {
                return null;
            }
            byte[] out = new byte[aligned];
            System.arraycopy(data, offset, out, 0, aligned);
            return out;
        } else if (encoding == AudioFormat.ENCODING_PCM_8BIT) {
            byte[] out = new byte[length * 2];
            for (int i = 0; i < length; i++) {
                int s = ((data[offset + i] & 0xFF) - 128) << 8;
                out[i * 2] = (byte) (s & 0xFF);
                out[i * 2 + 1] = (byte) ((s >> 8) & 0xFF);
            }
            return out;
        } else if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
            int aligned = length & ~3;
            if (aligned <= 0) {
                return null;
            }
            ByteBuffer bb = ByteBuffer.wrap(data, offset, aligned).order(ByteOrder.nativeOrder());
            return convertFloatBufferToPcm16(bb.asFloatBuffer());
        } else {
            logUnsupportedOnce(encoding);
            return null;
        }
    }

    public static byte[] convertByteBufferToPcm16(ByteBuffer dup, int length, int encoding) {
        if (dup == null || length <= 0 || length > dup.remaining()) {
            return null;
        }
        if (encoding == AudioFormat.ENCODING_PCM_16BIT) {
            int aligned = length & ~1;
            if (aligned <= 0) {
                return null;
            }
            dup.limit(dup.position() + aligned);
            byte[] out = new byte[aligned];
            dup.get(out);
            return out;
        } else if (encoding == AudioFormat.ENCODING_PCM_8BIT) {
            byte[] raw = new byte[length];
            dup.limit(dup.position() + length);
            dup.get(raw);
            return convertByteArrayToPcm16(raw, 0, length, encoding);
        } else if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
            int aligned = length & ~3;
            if (aligned <= 0) {
                return null;
            }
            dup.limit(dup.position() + aligned);
            dup.order(ByteOrder.nativeOrder());
            return convertFloatBufferToPcm16(dup.asFloatBuffer());
        } else {
            logUnsupportedOnce(encoding);
            return null;
        }
    }

    private static byte[] convertFloatBufferToPcm16(FloatBuffer fb) {
        int count = fb.remaining();
        if (count <= 0) {
            return null;
        }
        byte[] out = new byte[count * 2];
        for (int i = 0; i < count; i++) {
            short s = floatToPcm16(fb.get());
            out[i * 2] = (byte) (s & 0xFF);
            out[i * 2 + 1] = (byte) ((s >> 8) & 0xFF);
        }
        return out;
    }

    public static short floatToPcm16(float sample) {
        if (Float.isNaN(sample)) {
            return 0;
        }
        if (sample > 1.0f) {
            sample = 1.0f;
        } else if (sample < -1.0f) {
            sample = -1.0f;
        }
        return (short) Math.round(sample * 32767.0f);
    }

    private static void logUnsupportedOnce(int encoding) {
        if (LOGGED_NON_PCM.compareAndSet(false, true)) {
            XposedBridge.log(ModuleConfig.TAG + "Skipping unsupported non-PCM encoding=" + encoding);
        }
    }
}
