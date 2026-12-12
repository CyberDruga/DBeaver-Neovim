package org.dbeaver.nvim.tests;

import org.dbeaver.nvim.nvim.NvimSession;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Headless integration test against a real `nvim --embed` process (run by
 * test.sh; requires nvim on PATH). Verifies the M2 acceptance items:
 * handshake, detection contract, buffer round-trip, buf_lines_event
 * notification, and the nvim_input pipeline. Exit code 0 = pass.
 */
public final class NvimIntegrationTest {

    private static final String TAG = "[IntegrationTest]";
    private static final BlockingQueue<Object[]> notifications = new LinkedBlockingQueue<>();

    public static void main(String[] args) throws Exception {
        // launch-argument parsing (preferences -> ProcessBuilder)
        expect(List.of(), NvimSession.parseArguments(null), "null arguments");
        expect(List.of("--clean", "-u", "/tmp/my config/init.lua"),
                NvimSession.parseArguments(" --clean -u \"/tmp/my config/init.lua\" "),
                "quoted arguments");
        expect(List.of("--cmd", "set number", "a b", "c"),
                NvimSession.parseArguments("--cmd 'set number' a\\ b c"),
                "escaped arguments");
        expect(List.of("tail\\"), NvimSession.parseArguments("tail\\"),
                "trailing backslash");
        expect(List.of("nvim", "--embed", "--clean", "-u", "init.lua"),
                NvimSession.launchCommand("nvim", List.of("-u", "init.lua"), true),
                "clean launch command");
        expect(List.of("nvim", "--embed", "-u", "init.lua"),
                NvimSession.launchCommand("nvim", List.of("-u", "init.lua"), false),
                "non-clean launch command");

        NvimSession session = new NvimSession(
                args.length > 0 ? args[0] : "nvim",
                List.of(),
                (method, a) -> notifications.add(new Object[] { method, a }),
                (method, a) -> null,
                reason -> System.out.println(TAG + " disconnected: " + reason));

        try {
            // 1. detection contract
            Object dbeaver = session.verifyDetectionContract();
            expect(1L, dbeaver, "vim.g.dbeaver");
            System.out.println(TAG + " detection contract: vim.g.dbeaver = " + dbeaver);

            // 2. buffer round-trip + lines_event
            long buf = session.createBuf(false, true);
            session.bufAttach(buf, true);
            session.bufSetLines(buf, 0, -1, List.of("SELECT 1;", "SELECT 2;"));
            drainNotification("nvim_buf_lines_event", 5000);
            List<Object> lines = session.bufGetLines(buf, 0, -1);
            expect(List.of("SELECT 1;", "SELECT 2;"), lines, "buffer round-trip");
            System.out.println(TAG + " buffer round-trip ok: " + lines);

            // 3. input pipeline: keys through nvim_input land in the buffer.
            // nvim_input is async (queued into nvim's loop) and acts on the
            // CURRENT buffer — switch first, then poll for the effect.
            session.setCurrentBuf(buf);
            session.input("ggdG"); // clear via normal-mode keys
            session.input("ihello from nvim<Esc>");
            lines = pollBufLines(session, buf, List.of("hello from nvim"), 5000);
            expect(List.of("hello from nvim"), lines, "input pipeline");
            System.out.println(TAG + " input pipeline ok: " + lines);

            // 4. Mouse wheel: modifier must be EMPTY, and the host mirrors
            // nvim's exact cursor/topline behavior in all three edge cases.
            List<String> wheelLines = new ArrayList<>();
            for (int i = 1; i <= 100; i++) {
                wheelLines.add("line " + i);
            }
            session.bufSetLines(buf, 0, -1, wheelLines);
            session.tryResizeWindow(80, 10);
            expect(10L, session.eval("winheight(0)"), "visible text window height");

            setWheelView(session, 1, 1); // cursor at top, scrolling down
            wheel(session, "down");
            expectWheelView(session, 4, 4, "top cursor dragged down");

            setWheelView(session, 20, 25); // cursor in the middle
            wheel(session, "down");
            expectWheelView(session, 25, 23, "middle cursor stays on its line");

            setWheelView(session, 20, 29); // cursor at bottom, scrolling up
            wheel(session, "up");
            expectWheelView(session, 26, 17, "bottom cursor dragged up");
            System.out.println(TAG + " wheel view semantics ok (top/middle/bottom)");

            // 5. virtualedit: real byte col clamps at EOL; coladd carries the
            // virtual suffix. Insert materialization appends exactly the
            // missing spaces, then native typing lands at the virtual column.
            session.bufSetLines(buf, 0, -1, List.of("abc"));
            session.call("nvim_set_option_value", "virtualedit", "all", Map.of());
            session.call("nvim_win_set_cursor", 0L, new Object[] { 1L, 0L });
            session.input("0lllll");
            NvimSession.CursorPosition virtual = pollVirtualCursor(session, 2, 5000);
            expect(3, virtual.col(), "virtualedit real column clamps at EOL");
            expect(2, virtual.colAdd(), "virtualedit coladd preserved");
            session.input("i");
            expect("i", pollMode(session, "i", 5000), "enter virtual insert");
            session.call("nvim_buf_set_text", buf, 0L, 3L, 0L, 3L, List.of("  "));
            session.call("nvim_win_set_cursor", 0L, new Object[] { 1L, 5L });
            session.input("X<Esc>");
            lines = pollBufLines(session, buf, List.of("abc  X"), 5000);
            expect(List.of("abc  X"), lines, "virtual insert materializes spaces");
            System.out.println(TAG + " virtualedit normal + insert materialization ok");

            session.input("<Esc>");
            session.bufSetLines(buf, 0, -1, List.of("abc"));
            session.call("nvim_win_set_cursor", 0L, new Object[] { 1L, 0L });
            session.input("0llllla");
            expect("i", pollMode(session, "i", 5000), "virtual a enters insert");
            virtual = session.cursorPosition();
            expect(3, virtual.col(), "virtual a keeps real EOL col");
            expect(3, virtual.colAdd(), "virtual a advances coladd");

            session.input("<Esc>");
            session.bufSetLines(buf, 0, -1, List.of("abc"));
            session.call("nvim_win_set_cursor", 0L, new Object[] { 1L, 0L });
            session.input("0lllllA");
            expect("i", pollMode(session, "i", 5000), "virtual A enters insert");
            virtual = session.cursorPosition();
            expect(3, virtual.col(), "virtual A appends at real EOL");
            expect(0, virtual.colAdd(), "virtual A clears coladd");
            System.out.println(TAG + " virtualedit a/A append positions ok");

            session.input("<Esc>");
            session.bufSetLines(buf, 0, -1, List.of("a", "abcdef", "x"));
            session.call("nvim_set_option_value", "virtualedit", "block", Map.of());
            session.call("nvim_win_set_cursor", 0L, new Object[] { 1L, 0L });
            session.input("0<C-v>lll");
            virtual = pollVirtualCursor(session, 2, 5000);
            expect(1, virtual.col(), "block virtual real EOL column");
            expect(2, virtual.colAdd(), "block virtual coladd");
            session.input("<Esc>");
            session.call("nvim_set_option_value", "virtualedit", "", Map.of());
            System.out.println(TAG + " virtualedit block positions ok");

            // 6. ext_cmdline: ":" opens cmdline → cmdline_show is a REDRAW
            // EVENT inside the "redraw" notification (not its own method)
            session.input(":");
            drainRedrawEvent("cmdline_show", 5000);
            System.out.println(TAG + " cmdline externalized ok");

            System.out.println(TAG + " PASS");
        } finally {
            session.close();
        }
        System.exit(0);
    }

    /** Polls the buffer until it equals `want` (nvim_input is async). */
    private static List<Object> pollBufLines(NvimSession session, long buf, List<Object> want, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        List<Object> lines = null;
        while (System.currentTimeMillis() < deadline) {
            lines = session.bufGetLines(buf, 0, -1);
            if (want.equals(lines)) {
                return lines;
            }
            Thread.sleep(50);
        }
        return lines; // last state; caller's expect() will report the mismatch
    }

    private static NvimSession.CursorPosition pollVirtualCursor(NvimSession session,
            int wantColAdd, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        NvimSession.CursorPosition cursor = null;
        while (System.currentTimeMillis() < deadline) {
            cursor = session.cursorPosition();
            if (cursor.colAdd() == wantColAdd) {
                return cursor;
            }
            Thread.sleep(50);
        }
        return cursor;
    }

    private static String pollMode(NvimSession session, String want, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        String mode = null;
        while (System.currentTimeMillis() < deadline) {
            mode = String.valueOf(session.eval("mode()"));
            if (want.equals(mode)) {
                return mode;
            }
            Thread.sleep(50);
        }
        return mode;
    }

    private static void setWheelView(NvimSession session, long topLine, long cursorRow)
            throws Exception {
        session.call("nvim_win_set_cursor", 0L, new Object[] { cursorRow, 0L });
        session.eval("winrestview({'topline': " + topLine + "})");
    }

    private static void wheel(NvimSession session, String direction) {
        session.callNoThrow("nvim_input_mouse", "wheel", direction, "",
                0L, 5L, 1L);
    }

    /** Polls both values; a stationary cursor must not satisfy the poll early. */
    private static void expectWheelView(NvimSession session, long wantRow, long wantTop,
            String what) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        Object[] cursor = null;
        Object rawView = null;
        Long top = null;
        while (System.currentTimeMillis() < deadline) {
            cursor = (Object[]) session.call("nvim_win_get_cursor", 0L);
            rawView = session.eval("winsaveview()");
            if (rawView instanceof Map<?, ?> view
                    && view.get("topline") instanceof Number n) {
                top = n.longValue();
            }
            if (Objects.equals(wantRow, cursor[0]) && Objects.equals(wantTop, top)) {
                return;
            }
            Thread.sleep(50);
        }
        failIf(true, what + " expected cursor/topline " + wantRow + "/" + wantTop
                + " got " + (cursor == null ? null : cursor[0]) + "/" + top
                + " view=" + rawView);
    }

    /** Polls until the wanted notification arrives, logging interleaved ones. */
    private static void drainNotification(String method, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            long remaining = deadline - System.currentTimeMillis();
            Object[] n = notifications.poll(remaining, TimeUnit.MILLISECONDS);
            failIf(n == null, "timed out waiting for " + method);
            if (method.equals(n[0])) {
                return;
            }
            System.out.println(TAG + " (interleaved: " + n[0] + ")");
        }
    }

    /**
     * Polls notifications until a redraw batch containing the wanted event
     * arrives. Redraw notification args: [ batch ] where batch is an array
     * of [eventName, params...] groups (see `:h ui-events`).
     */
    private static void drainRedrawEvent(String eventName, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            long remaining = deadline - System.currentTimeMillis();
            Object[] n = notifications.poll(remaining, TimeUnit.MILLISECONDS);
            failIf(n == null, "timed out waiting for redraw event " + eventName);
            if ("redraw".equals(n[0]) && n.length > 0 && n[1] instanceof Object[] batch) {
                for (Object g : batch) {
                    if (g instanceof Object[] ev && ev.length > 0 && eventName.equals(ev[0])) {
                        return;
                    }
                }
            }
        }
    }

    private static void expect(Object want, Object got, String what) {
        failIf(!Objects.equals(want, got), what + " expected " + want + " got " + got);
    }

    private static void failIf(boolean cond, String message) {
        if (cond) {
            System.err.println(TAG + " FAIL: " + message);
            System.exit(1);
        }
    }
}
