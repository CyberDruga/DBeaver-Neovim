package org.dbeaver.nvim.tests;

import org.dbeaver.nvim.nvim.NvimSession;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;

import java.util.List;

/**
 * Real-SWT harness (a display IS available on this machine): main thread =
 * UI thread (standard SWT pattern), real StyledText + real nvim through the
 * same API surface the editor integration uses. Every SWT/nvim API
 * assumption is verified here on GTK before the integration relies on it.
 * Run by test.sh. Exit 0 = pass.
 */
public final class SwtVisualTest {

    private static final String TAG = "[SwtVisualTest]";

    public static void main(String[] args) throws Exception {
        Display display = new Display();
        Shell shell = new Shell(display);
        shell.setLayout(new FillLayout());
        StyledText text = new StyledText(shell, SWT.BORDER);
        shell.setBounds(50, 50, 600, 400);
        shell.open();

        NvimSession session = null;
        try {
            // ---- 1. block-selection API on GTK ------------------------------
            text.setText("alpha\nbeta\ngamma\ndelta\nepsilon\nzeta\neta\ntheta\niota\nkappa");
            pumpAndSleep(display, 100);
            text.setBlockSelection(true);
            text.setBlockSelectionBounds(new Rectangle(10, 5, 40, 30));
            Rectangle got = text.getBlockSelectionBounds();
            assertTrue(got != null && got.width > 0 && got.height > 0,
                    "StyledText block selection works on GTK (got " + got + ")");
            System.out.println(TAG + " block selection API ok: " + got);

            // does a plain setSelectionRange exit block mode? (leave-visual path)
            text.setSelectionRange(0, 2);
            pumpAndSleep(display, 50);
            System.out.println(TAG + " after setSelectionRange: blockSelection="
                    + text.getBlockSelection() + " selection=" + text.getSelection());
            text.setBlockSelection(false); // our leave-visual fix: explicit exit
            pumpAndSleep(display, 50);
            System.out.println(TAG + " after setBlockSelection(false): blockSelection="
                    + text.getBlockSelection() + " selection=" + text.getSelection());

            // PROBE: selection/scroll behavior for upward selections
            StringBuilder hundred = new StringBuilder();
            for (int i = 1; i <= 100; i++) {
                hundred.append("line ").append(i).append('\n');
            }
            text.setText(hundred.toString());
            pumpAndSleep(display, 50);
            text.setTopIndex(50); // the view at lines 51+
            pumpAndSleep(display, 50);
            int off20 = text.getText().indexOf("line 20");
            int off30 = text.getText().indexOf("line 30");
            text.setSelectionRange(off20, off30 - off20);
            pumpAndSleep(display, 50);
            System.out.println(TAG + " view@50, selection above (20-30): after setSelectionRange topIndex="
                    + text.getTopIndex() + " caret=" + text.getCaretOffset());
            text.showSelection();
            pumpAndSleep(display, 50);
            System.out.println(TAG + " after showSelection: topIndex=" + text.getTopIndex());

            // PROBE: does setCaretOffset collapse a linear selection?
            text.setText("0123456789\nABCDEFGHIJ\n0123456789");
            text.setSelectionRange(2, 14); // spans two lines
            pumpAndSleep(display, 50);
            System.out.println(TAG + " multi-line selection set: " + text.getSelection());
            text.setCaretOffset(7);
            pumpAndSleep(display, 50);
            System.out.println(TAG + " after setCaretOffset(7): " + text.getSelection()
                    + " (collapsed?)");
            System.out.flush();

            // ---- 2. nvim: visual modes + mark/getpos semantics --------------
            session = new NvimSession(args.length > 0 ? args[0] : "nvim", List.of(),
                    (m, a) -> { }, (m, a) -> null, r -> { });

            text.setText("SELECT one;\nSELECT two;\nSELECT three;\nSELECT four;\nSELECT five;\n");
            pumpAndSleep(display, 50);

            long buf = (Long) session.call("nvim_create_buf", false, true);
            session.bufAttach(buf, true);
            session.call("nvim_buf_set_lines", buf, 0L, -1L, Boolean.TRUE,
                    List.of("SELECT one;", "SELECT two;", "SELECT three;", "SELECT four;", "SELECT five;"));
            session.call("nvim_set_current_buf", buf);

            // line-wise visual: gg V j — probed step by step
            session.input("gg");
            pumpAndSleep(display, 200);
            System.out.println(TAG + " after gg: mode=" + session.eval("mode()") + " vm=" + session.eval("visualmode()")); System.out.flush();
            session.input("V");
            pumpAndSleep(display, 200);
            System.out.println(TAG + " after V: mode=" + session.eval("mode()") + " vm=" + session.eval("visualmode()")); System.out.flush();
            session.input("j");
            pumpAndSleep(display, 200);
            System.out.println(TAG + " after j: mode=" + session.eval("mode()") + " vm=" + session.eval("visualmode()")); System.out.flush();
            Object vm = session.eval("mode()"); // mode() = the visual kind while visual is active
            Object posV = session.eval("getpos('v')");
            Object posDot = session.eval("getpos('.')");
            System.out.println(TAG + " line-visual: visualmode=" + vm
                    + " v=" + java.util.Arrays.toString(asArray(posV))
                    + " dot=" + java.util.Arrays.toString(asArray(posDot)));
        System.out.flush();
            assertTrue(vm instanceof String s && s.equals("V"), "line-visual active (mode() = V)");
            assertTrue(asArray(posV).length >= 3 && asArray(posV)[1] instanceof Long l && l >= 1,
                    "getpos('v') lnum >= 1 in line-visual");

            // block-wise visual: Esc <C-v> j l — notation vs raw 0x16 probe
            session.input("<Esc>");
            pumpAndSleep(display, 200);
            session.input("\u0016jl"); // RAW ^V byte + j + l
            pumpAndSleep(display, 300);
            System.out.println(TAG + " block probe (raw 0x16): mode=" + session.eval("mode()")); System.out.flush();
            session.input("<Esc>");
            pumpAndSleep(display, 200);
            session.input("<C-v>jl");
            pumpAndSleep(display, 400);
            Object vmBlock = session.eval("visualmode()");
            Object pvBlock = session.eval("getpos('v')");
            System.out.println(TAG + " block-visual: visualmode="
                    + (vmBlock instanceof String s ? s.codePointAt(0) + " (0x" + Integer.toHexString(s.codePointAt(0)) + ")" : vmBlock)
                    + " v=" + java.util.Arrays.toString(asArray(pvBlock)));
            assertTrue(vmBlock instanceof String s && s.charAt(0) == 0x16, "block-visual active (^V = 0x16)");
            assertTrue(asArray(pvBlock)[1] instanceof Long l && l >= 1, "getpos('v') lnum >= 1 in block-visual");

            // char-wise visual: Esc gg 3j v 3l
            session.input("<Esc>");
            pumpAndSleep(display, 200);
            session.input("gg3jv3l");
            pumpAndSleep(display, 400);
            Object vmChar = session.eval("mode()"); // same rule: mode() carries the kind
            Object pvChar = session.eval("getpos('v')");
            System.out.println(TAG + " char-visual: visualmode=" + vmChar
                    + " v=" + java.util.Arrays.toString(asArray(pvChar)));
            assertTrue(vmChar instanceof String s && s.equals("v"), "char-visual active (mode() = v)");
            assertTrue(asArray(pvChar)[1] instanceof Long l && l >= 1, "getpos('v') lnum >= 1 in char-visual");

            // ---- 2b. cursor probes: set_cursor -> move ordering, o-swap -------
            session.input("<Esc>");
            pumpAndSleep(display, 200);
            session.call("nvim_win_set_cursor", 0L, new Object[] { 3L, 5L }); // "click" to line 3 col 5
            pumpAndSleep(display, 150);
            session.input("j"); // one movement
            pumpAndSleep(display, 300);
            Object[] cur1 = (Object[]) session.call("nvim_win_get_cursor", 0L);
            System.out.println(TAG + " after click(line3,col5)+j: cursor=" + java.util.Arrays.toString(cur1));
            assertTrue(cur1[0] instanceof Long r && r == 4L, "cursor = line 4 after j (push-then-move ordering)");

            // visual o-swap: enter char-visual, move, then o — the cursor jumps to the anchor
            session.input("<Esc>");
            pumpAndSleep(display, 200);
            session.input("gg2jv2l"); // visual from line 3, 3 chars
            pumpAndSleep(display, 300);
            Object[] before = (Object[]) session.eval("getpos('.')");
            session.input("o");
            pumpAndSleep(display, 300);
            Object[] after = (Object[]) session.eval("getpos('.')");
            System.out.println(TAG + " o-swap: before=" + java.util.Arrays.toString(before)
                    + " after=" + java.util.Arrays.toString(after));
            assertTrue(!java.util.Arrays.equals(before, after), "o swaps the cursor to the other end");

            session.input("<Esc>");
            pumpAndSleep(display, 200);

            // ---- 3. ex command on the current line (:s) ----------------------
            session.input("<Esc>");
            pumpAndSleep(display, 200);
            session.call("nvim_set_current_line", "SELECT old_value;");
            pumpAndSleep(display, 100);
            session.input(":s;old_value;new_value;g\r");
            pumpAndSleep(display, 500);
            Object line = session.call("nvim_get_current_line");
            System.out.println(TAG + " after :s = " + line);
            assertTrue("SELECT new_value;".equals(String.valueOf(line)), ":s substituted the line");

            // ---- 3b. "nvim thinks there are more lines" probes ----------------
            // fresh binding-ish state: count buffer lines vs doc lines
            Object[] bufLinesNow = (Object[]) session.call("nvim_buf_get_lines", buf, 0L, -1L, Boolean.TRUE);
            String[] docLinesAll = text.getText().split("\n", -1);
            // line-model normalization: the doc's trailing empty line = nvim's eol
            int docLineCount = docLinesAll.length
                    - (docLinesAll.length > 1 && docLinesAll[docLinesAll.length - 1].isEmpty() ? 1 : 0);
            System.out.println(TAG + " line counts: nvim buffer=" + bufLinesNow.length
                    + " doc(effective)=" + docLineCount
                    + " lastBufLine=" + (bufLinesNow.length > 0 ? bufNow_last(bufLinesNow) : ""));
            assertTrue(bufLinesNow.length == docLineCount, "buffer/doc line counts match (effective)");

            // G: cursor -> the buffer's LAST line
            session.input("<Esc>");
            pumpAndSleep(display, 200);
            session.input("G");
            pumpAndSleep(display, 300);
            Object[] curG = (Object[]) session.call("nvim_win_get_cursor", 0L);
            System.out.println(TAG + " after G: cursor=" + java.util.Arrays.toString(curG)
                    + " (expect row=" + docLineCount + ")");
            assertTrue(curG[0] instanceof Long r && r == docLineCount, "G goes to the last line");

            // j/k asymmetry probe: at the last line, j should stay put
            session.input("j");
            pumpAndSleep(display, 200);
            Object[] curJ = (Object[]) session.call("nvim_win_get_cursor", 0L);
            assertTrue(curJ[0] instanceof Long r && r == docLineCount, "j at the last line stays");
            session.input("k");
            pumpAndSleep(display, 200);
            Object[] curK = (Object[]) session.call("nvim_win_get_cursor", 0L);
            System.out.println(TAG + " j-then-k at the end: " + java.util.Arrays.toString(curJ)
                    + " -> " + java.util.Arrays.toString(curK));

            // ---- 3c. BIG-file probe: the initial push with a file bigger than
            // the viewport (the "nvim thinks there are more lines" residual) ----
            {
                StringBuilder big = new StringBuilder();
                for (int i = 1; i <= 500; i++) {
                    big.append("-- line ").append(i).append('\n');
                }
                text.setText(big.toString());
                pumpAndSleep(display, 100);
                List<String> bigLines = List.of(text.getText().split("\n", -1));
                long bigBuf = (Long) session.call("nvim_create_buf", false, true);
                session.bufAttach(bigBuf, true);
                session.call("nvim_buf_set_lines", bigBuf, 0L, -1L, Boolean.TRUE, bigLines);
                session.call("nvim_set_current_buf", bigBuf);
                pumpAndSleep(display, 400);
                Object[] bigNow = (Object[]) session.call("nvim_buf_get_lines", bigBuf, 0L, -1L, Boolean.TRUE);
                System.out.println(TAG + " big file: pushed=" + bigLines.size()
                        + " nvim=" + bigNow.length
                        + " last=<" + (bigNow.length > 0 ? bigNow[bigNow.length - 1] : "") + ">");
                assertTrue(bigNow.length == bigLines.size() - 1
                                || bigNow.length == bigLines.size(),
                        "big-file push: nvim's count within one (eol normalization)");
                // events from a big push: how many ticks did it consume?
                session.input("G");
                pumpAndSleep(display, 300);
                Object[] curBig = (Object[]) session.call("nvim_win_get_cursor", 0L);
                System.out.println(TAG + " big G: cursor=" + java.util.Arrays.toString(curBig));
                session.input("<Esc>");
                pumpAndSleep(display, 200);
                session.call("nvim_buf_delete", bigBuf, new Object[0]);
                text.setText("SELECT one;\nSELECT two;\nSELECT three;\nSELECT four;\nSELECT five;\n");
                pumpAndSleep(display, 100);
            }

            // ---- 4. nvim-side dd: the LINE must vanish (not just its text) ----
            // (this exact splice bug emptied the line instead: dd behaved like
            // D and desynced doc vs buffer)
            session.input("<Esc>");
            pumpAndSleep(display, 200);
            session.call("nvim_set_current_buf", buf); // the big-file probe switched it
            pumpAndSleep(display, 150);
            session.input("gg");            // top line
            pumpAndSleep(display, 200);
            long linesBefore = session.call("nvim_buf_line_count", buf) instanceof Long lb ? lb : -1L;
            session.input("dd");
            pumpAndSleep(display, 500);
            Object[] bufNow = (Object[]) session.call("nvim_buf_get_lines", buf, 0L, -1L, Boolean.TRUE);
            System.out.println(TAG + " nvim dd: lines " + linesBefore + " -> " + bufNow.length
                    + " first=<" + (bufNow.length > 0 ? bufNow[0] : "") + ">");
            assertTrue(bufNow.length == linesBefore - 1, "nvim dd deletes the whole line (buffer side)");

            System.out.println(TAG + " PASS");
        } finally {
            if (session != null) {
                session.close();
            }
            shell.dispose();
            display.dispose();
        }
        System.exit(0);
    }

    private static String bufNow_last(Object[] lines) {
        return lines.length > 0 ? String.valueOf(lines[lines.length - 1]) : "";
    }

    private static Object[] asArray(Object o) {
        return o instanceof Object[] a ? a : new Object[0];
    }

    /** Drains the SWT event queue. */
    private static void pump(Display display) {
        while (display.readAndDispatch() && !display.isDisposed()) {
            // keep draining
        }
    }

    private static void pumpAndSleep(Display display, long ms) throws InterruptedException {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline && !display.isDisposed()) {
            display.readAndDispatch();
            Thread.sleep(20);
        }
        pump(display);
    }

    private static void assertTrue(boolean cond, String what) {
        if (!cond) {
            System.err.println(TAG + " FAIL: " + what);
            System.exit(1);
        }
    }
}
