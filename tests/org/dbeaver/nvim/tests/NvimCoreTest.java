package org.dbeaver.nvim.tests;

import org.dbeaver.nvim.nvim.NvimCore;
import org.dbeaver.nvim.nvim.NvimMode;

import java.util.concurrent.LinkedBlockingQueue;

/**
 * M4 headless tests for NvimCore: redraw demux (mode tracking) and the
 * editor-command bridge (:DBeaverCmd → rpcnotify → command sink).
 * Spawns a real nvim. Run by test.sh. Exit code 0 = pass.
 */
public final class NvimCoreTest {

    private static final String TAG = "[NvimCoreTest]";

    public static void main(String[] args) throws Exception {
        LinkedBlockingQueue<String> commands = new LinkedBlockingQueue<>();
        NvimCore core = NvimCore.get();
        core.setCommandSink(commands::add);

        var sessionFuture = core.ensureStarted();
        org.dbeaver.nvim.nvim.NvimSession session =
                sessionFuture.get(15, java.util.concurrent.TimeUnit.SECONDS);

        // mode demux: keys → mode_change redraw events → core state
        session.input("i");
        Object modeNow = session.call("nvim_get_mode");
        System.out.println(TAG + " nvim_get_mode after input: " + modeNow);
        waitUntil(() -> {
            core.pollMode();
            return core.mode() == NvimMode.INSERT;
        }, 5000, "mode -> INSERT after 'i'");
        System.out.println(TAG + " mode demux: INSERT ok");
        session.input("<Esc>");
        waitUntil(() -> {
            core.pollMode();
            return core.mode() == NvimMode.NORMAL;
        }, 5000, "mode -> NORMAL after <Esc>");
        System.out.println(TAG + " mode demux: NORMAL ok");

        // Insert-entry handoff: the cursor cached by the SAME poll must be
        // append col=1, not the old normal caret col=0 (`a` becoming `i`).
        session.bufSetLines(0, 0, -1, java.util.List.of("abc"));
        session.call("nvim_win_set_cursor", 0L, new Object[] { 1L, 0L });
        session.input("a");
        waitUntil(() -> {
            core.pollMode();
            var cur = core.polledInsertCursor();
            return core.mode() == NvimMode.INSERT && cur != null && cur.col() == 1;
        }, 5000, "polled append cursor after 'a'");
        var appendCursor = core.polledInsertCursor();
        if (appendCursor == null || appendCursor.row1() != 1 || appendCursor.col() != 1) {
            fail("polled append cursor mismatch: " + appendCursor);
        }
        System.out.println(TAG + " insert-entry polled cursor ok (a -> col 1)");
        session.input("<Esc>");
        waitUntil(() -> {
            core.pollMode();
            return core.mode() == NvimMode.NORMAL;
        }, 5000, "mode -> NORMAL after append test");

        // command bridge: :DBeaverCmd runs rpcnotify back to us
        session.execLua("vim.cmd('DBeaverCmd org.jkiss.dbeaver.test.cmd')", new Object[0]);
        String cmd = commands.poll(5000, java.util.concurrent.TimeUnit.MILLISECONDS);
        if (cmd == null) {
            fail("command bridge: no command received");
        }
        if (!"org.jkiss.dbeaver.test.cmd".equals(cmd)) {
            fail("command bridge: unexpected command '" + cmd + "'");
        }
        System.out.println(TAG + " command bridge ok: " + cmd);

        // :DRun user command exists (registered at startup)
        Object defined = session.execLua(
                "return vim.api.nvim_get_commands({})['DRun'] ~= nil", new Object[0]);
        if (!Boolean.TRUE.equals(defined)) {
            fail(":DRun not registered");
        }
        System.out.println(TAG + " user commands registered ok");

        // undo ownership: u / <C-r> mapped to :DUndo / :DRedo
        Object uMap = session.eval("maparg('u')");
        if (uMap == null || !String.valueOf(uMap).contains("DUndo")) {
            fail("'u' not mapped to :DUndo, got " + uMap);
        }
        Object crMap = session.eval("maparg('<C-r>')");
        if (crMap == null || !String.valueOf(crMap).contains("DRedo")) {
            fail("'<C-r>' not mapped to :DRedo, got " + crMap);
        }
        System.out.println(TAG + " undo ownership mappings ok (u→DUndo, C-r→DRedo)");

        System.out.println(TAG + " PASS");
        System.exit(0);
    }

    private interface Cond {
        boolean get() throws Exception;
    }

    private static void waitUntil(Cond cond, long timeoutMs, String what) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.get()) {
                return;
            }
            Thread.sleep(50);
        }
        fail(what + " (timed out)");
    }

    private static void fail(String message) {
        System.err.println(TAG + " FAIL: " + message);
        for (var en : Thread.getAllStackTraces().entrySet()) {
            if (en.getKey().getName().contains("nvim") || en.getKey().getName().contains("core")) {
                System.err.println("=== thread " + en.getKey().getName() + " ===");
                for (var f : en.getValue()) {
                    System.err.println("    at " + f);
                }
            }
        }
        System.exit(1);
    }
}
