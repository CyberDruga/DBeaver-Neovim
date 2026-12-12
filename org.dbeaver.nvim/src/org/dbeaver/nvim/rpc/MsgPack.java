package org.dbeaver.nvim.rpc;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal MessagePack codec covering the subset the Neovim RPC API uses:
 * nil, booleans, integers, floats, strings, binary, arrays and maps
 * (string-keyed). Zero third-party dependencies — see plan/PLAN.md §3.6.
 *
 * <p>Decoded representation: nil → {@code null}, bool → {@link Boolean},
 * int → {@link Long}, float → {@link Double}, string → {@link String},
 * binary → {@code byte[]}, array → {@link Object[]}, map → {@link LinkedHashMap}.
 * Unsigned 64-bit values with the high bit set come back as the two's
 * complement long (never occurs in the APIs we use).</p>
 *
 * <p>Wire formats follow the public MessagePack specification
 * (https://github.com/msgpack/msgpack/blob/master/spec.md); Neovim ext
 * handle semantics follow its API "Special types" documentation.</p>
 */
public final class MsgPack {

    private static final int MAX_LENGTH = 1 << 30;

    private MsgPack() {
    }

    // ------------------------------------------------------------------
    // Encoding
    // ------------------------------------------------------------------

    public static void write(OutputStream out, Object value) throws IOException {
        if (value == null) {
            out.write(0xc0);
        } else if (value instanceof Boolean b) {
            out.write(b ? 0xc3 : 0xc2);
        } else if (value instanceof Integer || value instanceof Long
                || value instanceof Short || value instanceof Byte) {
            writeLong(out, ((Number) value).longValue());
        } else if (value instanceof Float || value instanceof Double) {
            out.write(0xcb);
            long bits = Double.doubleToLongBits(((Number) value).doubleValue());
            out.write((int) (bits >>> 56));
            out.write((int) (bits >>> 48));
            out.write((int) (bits >>> 40));
            out.write((int) (bits >>> 32));
            out.write((int) (bits >>> 24));
            out.write((int) (bits >>> 16));
            out.write((int) (bits >>> 8));
            out.write((int) bits);
        } else if (value instanceof String s) {
            byte[] utf = s.getBytes(StandardCharsets.UTF_8);
            writeStrHeader(out, utf.length);
            out.write(utf);
        } else if (value instanceof byte[] bin) {
            writeBinHeader(out, bin.length);
            out.write(bin);
        } else if (value instanceof Object[] arr) {
            writeArrayHeader(out, arr.length);
            for (Object o : arr) {
                write(out, o);
            }
        } else if (value instanceof List<?> list) {
            writeArrayHeader(out, list.size());
            for (Object o : list) {
                write(out, o);
            }
        } else if (value instanceof Map<?, ?> map) {
            writeMapHeader(out, map.size());
            for (Map.Entry<?, ?> e : map.entrySet()) {
                write(out, e.getKey());
                write(out, e.getValue());
            }
        } else {
            throw new IOException("cannot encode " + value.getClass());
        }
    }

    public static void writeLong(OutputStream out, long v) throws IOException {
        if (v >= 0) {
            if (v < 0x80L) {
                out.write((int) v);
            } else if (v < 0x100L) {
                out.write(0xcc);
                out.write((int) v);
            } else if (v < 0x10000L) {
                out.write(0xcd);
                out.write((int) (v >>> 8));
                out.write((int) v);
            } else if (v < 0x100000000L) {
                out.write(0xce);
                out.write((int) (v >>> 24));
                out.write((int) (v >>> 16));
                out.write((int) (v >>> 8));
                out.write((int) v);
            } else {
                out.write(0xcf);
                writeLongBits(out, v);
            }
        } else {
            if (v >= -32L) {
                out.write((int) (0x100 + v));
            } else if (v >= Byte.MIN_VALUE) {
                out.write(0xd0);
                out.write((int) v);
            } else if (v >= Short.MIN_VALUE) {
                out.write(0xd1);
                out.write((int) (v >>> 8));
                out.write((int) v);
            } else if (v >= Integer.MIN_VALUE) {
                out.write(0xd2);
                out.write((int) (v >>> 24));
                out.write((int) (v >>> 16));
                out.write((int) (v >>> 8));
                out.write((int) v);
            } else {
                out.write(0xd3);
                writeLongBits(out, v);
            }
        }
    }

    private static void writeLongBits(OutputStream out, long v) throws IOException {
        for (int shift = 56; shift >= 0; shift -= 8) {
            out.write((int) (v >>> shift));
        }
    }

    public static void writeArrayHeader(OutputStream out, int len) throws IOException {
        if (len < 16) {
            out.write(0x90 | len);
        } else if (len < 0x10000) {
            out.write(0xdc);
            out.write(len >>> 8);
            out.write(len);
        } else {
            out.write(0xdd);
            out.write(len >>> 24);
            out.write(len >>> 16);
            out.write(len >>> 8);
            out.write(len);
        }
    }

    public static void writeMapHeader(OutputStream out, int len) throws IOException {
        if (len < 16) {
            out.write(0x80 | len);
        } else if (len < 0x10000) {
            out.write(0xde);
            out.write(len >>> 8);
            out.write(len);
        } else {
            out.write(0xdf);
            out.write(len >>> 24);
            out.write(len >>> 16);
            out.write(len >>> 8);
            out.write(len);
        }
    }

    private static void writeStrHeader(OutputStream out, int len) throws IOException {
        if (len < 32) {
            out.write(0xa0 | len);
        } else if (len < 0x100) {
            out.write(0xd9);
            out.write(len);
        } else if (len < 0x10000) {
            out.write(0xda);
            out.write(len >>> 8);
            out.write(len);
        } else {
            out.write(0xdb);
            out.write(len >>> 24);
            out.write(len >>> 16);
            out.write(len >>> 8);
            out.write(len);
        }
    }

    private static void writeBinHeader(OutputStream out, int len) throws IOException {
        if (len < 0x100) {
            out.write(0xc4);
            out.write(len);
        } else if (len < 0x10000) {
            out.write(0xc5);
            out.write(len >>> 8);
            out.write(len);
        } else {
            out.write(0xc6);
            out.write(len >>> 24);
            out.write(len >>> 16);
            out.write(len >>> 8);
            out.write(len);
        }
    }

    // ------------------------------------------------------------------
    // Decoding
    // ------------------------------------------------------------------

    public static Object read(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) {
            throw new EOFException();
        }
        if (b <= 0x7f) {
            return (long) b;
        }
        if (b >= 0xe0) {
            return (long) (b - 0x100);
        }
        if (b >= 0xa0 && b <= 0xbf) {
            return new String(readFully(in, b & 0x1f), StandardCharsets.UTF_8);
        }
        if (b >= 0x90 && b <= 0x9f) {
            return readArray(in, b & 0x0f);
        }
        if (b >= 0x80 && b <= 0x8f) {
            return readMap(in, b & 0x0f);
        }
        switch (b) {
            case 0xc0:
                return null;
            case 0xc2:
                return Boolean.FALSE;
            case 0xc3:
                return Boolean.TRUE;
            case 0xc4:
                return readFully(in, u8(in));
            case 0xc5:
                return readFully(in, u16(in));
            case 0xc6:
                return readFully(in, (int) u32(in));
            case 0xca:
                return Float.intBitsToFloat((int) u32(in));
            case 0xcb:
                return Double.longBitsToDouble(u64(in));
            case 0xcc:
                return (long) u8(in);
            case 0xcd:
                return (long) u16(in);
            case 0xce:
                return u32(in) & 0xFFFFFFFFL;
            case 0xcf:
                return u64(in);
            case 0xd0:
                return (long) (signedByte(in));
            case 0xd1:
                return (long) (short) u16(in);
            case 0xd2:
                return (long) (int) u32(in);
            case 0xd3:
                return u64(in);
            case 0xd9:
                return new String(readFully(in, u8(in)), StandardCharsets.UTF_8);
            case 0xda:
                return new String(readFully(in, u16(in)), StandardCharsets.UTF_8);
            case 0xdb:
                return new String(readFully(in, (int) u32(in)), StandardCharsets.UTF_8);
            case 0xdc:
                return readArray(in, u16(in));
            case 0xdd:
                return readArray(in, (int) u32(in));
            case 0xde:
                return readMap(in, u16(in));
            case 0xdf:
                return readMap(in, (int) u32(in));
            case 0xc7: { // ext8: nvim encodes nil params as ext type -1 (vim.NIL)
                int len = u8(in);
                return readExt(in, len);
            }
            case 0xc8: { // ext16
                int len = u16(in);
                return readExt(in, len);
            }
            case 0xc9: { // ext32
                int len = (int) u32(in);
                return readExt(in, len);
            }
            case 0xd4:
                return readExt(in, 1);
            case 0xd5:
                return readExt(in, 2);
            case 0xd6:
                return readExt(in, 4);
            case 0xd7:
                return readExt(in, 8);
            case 0xd8:
                return readExt(in, 16);
            default:
                throw new IOException("unsupported msgpack format: 0x" + Integer.toHexString(b));
        }
    }

    /**
     * Neovim special values travel as msgpack ext (api docs "Special types"):
     * type -1 = vim.NIL → {@code null}; types 0/1/2 = Buffer/Window/Tabpage
     * handles — payload is an embedded msgpack integer, decoded to
     * {@link Long} (handles may be treated as opaque integers everywhere).
     * Any other ext type decodes as an opaque {@link Ext} — per the nvim
     * api-contract, clients must tolerate/ignore extensions they do not
     * understand (e.g. win_viewport internals in redraw events).
     */
    public static final class Ext {
        public final int type;
        public final byte[] payload;

        public Ext(int type, byte[] payload) {
            this.type = type;
            this.payload = payload;
        }

        @Override
        public String toString() {
            return "Ext(type=" + type + ", len=" + payload.length + ")";
        }
    }

    private static Object readExt(InputStream in, int len) throws IOException {
        int type = signedByte(in);
        byte[] payload = readFully(in, len);
        if (type == -1) {
            return null; // vim.NIL
        }
        if (type >= 0 && type <= 2) { // Buffer, Window, Tabpage handle
            return read(new ByteArrayInputStream(payload));
        }
        return new Ext(type, payload);
    }

    private static Object[] readArray(InputStream in, int len) throws IOException {
        Object[] out = new Object[len];
        for (int i = 0; i < len; i++) {
            out[i] = read(in);
        }
        return out;
    }

    private static Map<Object, Object> readMap(InputStream in, int len) throws IOException {
        Map<Object, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < len; i++) {
            Object key = read(in);
            Object val = read(in);
            out.put(key, val);
        }
        return out;
    }

    private static int signedByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) {
            throw new EOFException();
        }
        return (byte) b; // sign-extend
    }

    private static int u8(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) {
            throw new EOFException();
        }
        return b;
    }

    private static int u16(InputStream in) throws IOException {
        int hi = u8(in);
        int lo = u8(in);
        return (hi << 8) | lo;
    }

    private static long u32(InputStream in) throws IOException {
        long hi = u16(in);
        long lo = u16(in);
        return (hi << 16) | lo;
    }

    private static long u64(InputStream in) throws IOException {
        long hi = u32(in);
        long lo = u32(in);
        return (hi << 32) | lo;
    }

    private static byte[] readFully(InputStream in, int len) throws IOException {
        if (len < 0 || len > MAX_LENGTH) {
            throw new IOException("unreasonable msgpack length: " + len);
        }
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                throw new EOFException();
            }
            off += n;
        }
        return buf;
    }
}
