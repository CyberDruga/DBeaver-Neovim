package org.dbeaver.nvim.tests;

import org.dbeaver.nvim.rpc.MsgPack;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Plain-Java unit tests for the msgpack codec (no JUnit — see CHANGELOG;
 * run by test.sh). Exit code 0 = pass.
 */
public final class MsgPackTest {

    private static int failures;

    public static void main(String[] args) throws Exception {
        // exact byte encodings (canonical, from the msgpack spec)
        assertBytes(0xc0, null);
        assertBytes(0xc2, false);
        assertBytes(0xc3, true);
        assertBytes(0x00, 0L);
        assertBytes(0x7f, 127L);
        assertBytes(0xe0, -32L);
        assertBytes(0xff, -1L);
        assertBytes(new int[] { 0xcc, 0x80 }, 128L);
        assertBytes(new int[] { 0xd0, 0x80 }, -128L);
        assertBytes(new int[] { 0xcd, 0x01, 0x00 }, 256L);
        assertBytes(new int[] { 0xd1, 0x80, 0x00 }, -32768L);
        assertBytes(new int[] { 0xce, 0x00, 0x01, 0x00, 0x00 }, 65536L);
        assertBytes(new int[] { 0xd2, 0x80, 0x00, 0x00, 0x00 }, Integer.MIN_VALUE * 1L);
        assertBytes(new int[] { 0xcf, 0x7f, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff }, Long.MAX_VALUE);
        assertBytes(new int[] { 0xd3, 0x80, 0, 0, 0, 0, 0, 0, 0 }, Long.MIN_VALUE);
        assertBytes(new int[] { 0xa3, 'f', 'o', 'o' }, "foo");
        assertBytes(new int[] { 0x90 }, new Object[0]);
        assertBytes(new int[] { 0x80 }, Map.of());
        // [1, 2, 3] fixarray
        assertBytes(new int[] { 0x93, 1, 2, 3 }, new Object[] { 1L, 2L, 3L });
        // {"bar": [1,2,3]} spec example
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bar", new Object[] { 1L, 2L, 3L });
        assertBytes(new int[] { 0x81, 0xa3, 'b', 'a', 'r', 0x93, 1, 2, 3 }, m);

        // round-trips
        roundTrip((Object) null);
        roundTrip(true, false);
        roundTrip(0L, 127L, 128L, 255L, 256L, 65535L, 65536L, Long.MAX_VALUE, Long.MIN_VALUE,
                -1L, -32L, -33L, -128L, -129L, -32768L, Integer.MIN_VALUE * 1L);
        roundTrip(3.25d, -0.0d, 1.0e300d);
        roundTrip("", "a", "hello world", "héllo", "→ unicode ß文", "x".repeat(300));
        roundTrip(new byte[0], new byte[] { 1, 2, 3 }, new byte[300]);
        roundTrip(new Object[0], new Object[] { 1L, "two", new Object[] { 3L } });
        roundTrip(Map.of("k", 1L));
        roundTrip(Map.of("nested", new Object[] { Map.of("deep", true), 42L, null }));

        // unicode boundary: fixstr is BYTE length, not char length ("é" = 2 bytes)
        byte[] enc = encode("é");
        check(enc.length == 3 && (enc[0] & 0xff) == 0xa2, "fixstr uses byte length: " + enc.length);
        check(decode(enc).equals("é"), "fixstr round trip");

        // ext decoding: vim.NIL (ext type -1) -> null; unknown ext -> opaque Ext
        check(decode(new byte[] {(byte)0xc7, 0x00, (byte)0xff}) == null, "ext -1 decodes to null");
        Object ext = decode(new byte[] {(byte)0xd4, 0x03, 0x2a});
        check(ext instanceof MsgPack.Ext e && e.type == 3 && e.payload.length == 1
                        && e.payload[0] == 42, "unknown ext is opaque Ext");
        // Buffer/Window/Tabpage handles: ext types 0/1/2, payload = msgpack int
        Object bufHandle = decode(new byte[] {(byte)0xd4, 0x00, 0x2a});
        check(Long.valueOf(42L).equals(bufHandle), "Buffer handle decodes to long, got " + bufHandle);

        System.out.println("[MsgPackTest] " + (failures == 0 ? "PASS" : failures + " FAILURES"));
        if (failures > 0) {
            System.exit(1);
        }
    }

    private static byte[] encode(Object v) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        MsgPack.write(bos, v);
        return bos.toByteArray();
    }

    private static Object decode(byte[] bytes) throws Exception {
        return MsgPack.read(new ByteArrayInputStream(bytes));
    }

    private static void assertBytes(int firstByte, Object v) throws Exception {
        assertBytes(new int[] { firstByte }, v);
    }

    private static void assertBytes(int[] expected, Object v) throws Exception {
        byte[] enc = encode(v);
        byte[] want = new byte[expected.length];
        for (int i = 0; i < expected.length; i++) {
            want[i] = (byte) expected[i];
        }
        check(java.util.Arrays.equals(enc, want),
                v + ": expected " + hex(want) + " got " + hex(enc));
        Object back = decode(enc);
        check(deepEquals(v, back), v + ": round trip mismatch: " + back);
    }

    private static void roundTrip(Object... values) throws Exception {
        for (Object v : values) {
            byte[] enc = encode(v);
            Object back = decode(enc);
            check(deepEquals(v, back), "round trip mismatch for " + describe(v) + ": " + describe(back));
        }
    }

    private static boolean deepEquals(Object a, Object b) {
        if (a instanceof byte[] ba && b instanceof byte[] bb) {
            return java.util.Arrays.equals(ba, bb);
        }
        if (a instanceof Object[] aa && b instanceof Object[] ab) {
            if (aa.length != ab.length) {
                return false;
            }
            for (int i = 0; i < aa.length; i++) {
                if (!deepEquals(aa[i], ab[i])) {
                    return false;
                }
            }
            return true;
        }
        if (a instanceof java.util.List<?> la && b instanceof java.util.List<?> lb) {
            return la.size() == lb.size() && java.util.stream.IntStream
                    .range(0, la.size()).allMatch(i -> deepEquals(la.get(i), lb.get(i)));
        }
        if (a instanceof Map<?, ?> ma && b instanceof Map<?, ?> mb) {
            if (ma.size() != mb.size()) {
                return false;
            }
            for (Map.Entry<?, ?> e : ma.entrySet()) {
                if (!mb.containsKey(e.getKey()) || !deepEquals(e.getValue(), mb.get(e.getKey()))) {
                    return false;
                }
            }
            return true;
        }
        return java.util.Objects.equals(a, b);
    }

    private static String describe(Object o) {
        if (o instanceof byte[] b) {
            return "bin[" + b.length + "]";
        }
        if (o instanceof Object[] a) {
            return java.util.Arrays.deepToString(a);
        }
        return String.valueOf(o);
    }

    private static void check(boolean cond, String message) {
        if (!cond) {
            failures++;
            System.err.println("[MsgPackTest] FAIL: " + message);
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            sb.append(String.format("%02x ", x));
        }
        return sb.toString().trim();
    }
}
