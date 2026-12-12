package org.dbeaver.nvim.tests;

import org.dbeaver.nvim.nvim.NvimSession;
import org.dbeaver.nvim.sync.BufferBinding;
import org.dbeaver.nvim.sync.SyncEnv;
import org.eclipse.jface.text.Document;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * M3 acceptance, headless (real nvim, real org.eclipse.text Document —
 * no SWT): document → nvim deltas, nvim → document deltas, echo-loop
 * suppression, two bindings + activation switching, dispose. Run by test.sh.
 */
public final class BufferSyncTest {

    private static final String TAG = "[BufferSyncTest]";

    public static void main(String[] args) throws Exception {
        // minimal dispatcher like NvimCore: route lines events by buffer id
        Map<Long, BufferBinding> byBuf = new ConcurrentHashMap<>();
        java.util.concurrent.ExecutorService executor =
                java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "test-reconcile");
                    t.setDaemon(true);
                    return t;
                });

        NvimSession session = new NvimSession(
                args.length > 0 ? args[0] : "nvim",
                List.of(),
                (method, a) -> {
                    if ("nvim_buf_lines_event".equals(method)) {
                        System.out.println(TAG + " event: buf=" + a[0]
                                + " range=[" + a[2] + "," + a[3] + ")");
                        if (a.length >= 5 && a[0] instanceof Long bufId) {
                            BufferBinding b = byBuf.get(bufId);
                            if (b != null) {
                                b.onLinesEvent(a);
                            } else {
                                System.out.println(TAG + " (no binding for buf " + bufId + ")");
                            }
                        }
                    }
                },
                (method, a) -> null,
                reason -> System.out.println(TAG + " disconnected: " + reason));

        try {
            // --- binding 1: document → nvim --------------------------------
            // doc ops run on the executor (mirrors production: the document
            // belongs to one thread — the UI thread)
            java.util.function.Consumer<ThrowingDocOp> docOp = op -> {
                try {
                    executor.submit(() -> {
                        op.run();
                        return null;
                    }).get(5, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            };
            Document doc1 = new Document("SELECT 1;\nSELECT 2;");
            BufferBinding b1 = BufferBinding.create(session, doc1, "editor1", SyncEnv.DIRECT, executor)
                    .get(10, TimeUnit.SECONDS);
            byBuf.put(b1.bufId(), b1);
            b1.activateListener();

            // wait until nvim shows the initial content
            List<Object> nvimLines = pollBuf(session, b1, List.of("SELECT 1;", "SELECT 2;"), 5000);
            expect(nvimLines, List.of("SELECT 1;", "SELECT 2;"), "initial push");
            System.out.println(TAG + " initial push ok");

            // document edit (insert a line at the top)
            docOp.accept(() -> doc1.replace(0, 0, "-- header\n"));
            nvimLines = pollBuf(session, b1, List.of("-- header", "SELECT 1;", "SELECT 2;"), 5000);
            expect(nvimLines, List.of("-- header", "SELECT 1;", "SELECT 2;"), "doc→nvim insert");
            System.out.println(TAG + " doc→nvim insert ok");

            // document edit mid-line (nvim_buf_set_text row/col path)
            int[] selIdx = new int[1];
            docOp.accept(() -> {
                selIdx[0] = doc1.get().indexOf("SELECT 2;");
                doc1.replace(selIdx[0] + 8, 0, "42"); // after the '2' -> SELECT 242;
            });
            nvimLines = pollBuf(session, b1, List.of("-- header", "SELECT 1;", "SELECT 242;"), 5000);
            expect(nvimLines, List.of("-- header", "SELECT 1;", "SELECT 242;"), "doc→nvim set_text");
            System.out.println(TAG + " doc→nvim set_text ok");

            // document deletion
            docOp.accept(() -> doc1.replace(0, "-- header\n".length(), ""));
            nvimLines = pollBuf(session, b1, List.of("SELECT 1;", "SELECT 242;"), 5000);
            expect(nvimLines, List.of("SELECT 1;", "SELECT 242;"), "doc→nvim delete");
            System.out.println(TAG + " doc→nvim delete ok");

            // --- nvim → document --------------------------------------------
            session.setCurrentBuf(b1.bufId());
            session.input("Go-- tail<Esc>"); // append a line via real nvim editing
            waitUntil(() -> doc1.get().endsWith("\n-- tail"), 5000, "nvim→doc edit");
            expect(doc1.get(), "SELECT 1;\nSELECT 242;\n-- tail", "nvim→doc full text");
            System.out.println(TAG + " nvim→doc edit ok: " + doc1.get().replace("\n", "\\n"));

            // --- echo loop: nvim event for our own doc push must not loop ---
            int[] before = new int[1];
            docOp.accept(() -> {
                before[0] = doc1.get().length();
                doc1.replace(doc1.get().length(), 0, "\n-- pushed");
            });
            pollBuf(session, b1, List.of("SELECT 1;", "SELECT 242;", "-- tail", "-- pushed"), 5000);
            Thread.sleep(300); // give any echo loop a chance to corrupt
            assertTrue(doc1.get().length() == before[0] + "\n-- pushed".length(), "echo loop suppression");
            System.out.println(TAG + " echo loop suppressed ok");

            // --- regression: deleting a line must delete it exactly once ---
            // (late echo chunks of a delete push must not delete again)
            int[] lenBefore = new int[1];
            docOp.accept(() -> {
                lenBefore[0] = doc1.get().length();
                doc1.replace(10, "SELECT 242;\n".length(), ""); // delete line 2
            });
            pollBuf(session, b1, List.of("SELECT 1;", "-- tail", "-- pushed"), 5000);
            Thread.sleep(500); // late echo chunks settle
            assertTrue(doc1.get().length() == lenBefore[0] - "SELECT 242;\n".length(),
                    "delete applied exactly once, doc=<" + doc1.get() + ">");
            System.out.println(TAG + " delete-once regression ok");

            // --- regression: nvim-side DELETION splice (the dd bug) ------------
            // a lines_event with EMPTY linedata must remove the whole line —
            // NOT just empty it (the old bug: dd behaved like D + desynced).
            // Runs on a throwaway binding so the synthetic event can't pollute
            // the main doc/buffer pairing.
            Document doc3 = new Document("one\ntwo\nthree\n");
            BufferBinding b3 = BufferBinding.create(session, doc3, "throwaway", SyncEnv.DIRECT, executor)
                    .get(10, TimeUnit.SECONDS);
            byBuf.put(b3.bufId(), b3);
            b3.activateListener();
            pollBuf(session, b3, List.of("one", "two", "three"), 5000); // nvim normalizes the trailing newline (endofline)
            // nvim reports: lines [1,2) replaced by NOTHING (deleted "two")
            b3.onLinesEvent(new Object[] { b3.bufId(), 999L, 1L, 2L, new Object[0], Boolean.FALSE });
            assertTrue(doc3.get().equals("one\nthree\n"),
                    "deletion splice removes the whole line, doc=<" + doc3.get().replace("\n", "\\n") + ">");
            System.out.println(TAG + " nvim-side deletion splice ok");
            b3.dispose();
            byBuf.remove(b3.bufId());

            // --- second binding + activation switching -----------------------
            // (the per-event direct apply path is exercised by every real nvim
            // edit below; undo granularity is an Eclipse-side property that has
            // no headless test surface)
            Document doc2 = new Document("UPDATE x SET y = 1;");
            BufferBinding b2 = BufferBinding.create(session, doc2, "editor2", SyncEnv.DIRECT, executor)
                    .get(10, TimeUnit.SECONDS);
            byBuf.put(b2.bufId(), b2);
            b2.activateListener();
            pollBuf(session, b2, List.of("UPDATE x SET y = 1;"), 5000);

            // edit doc1 (not current in nvim) → must still push
            docOp.accept(() -> doc1.replace(doc1.get().length(), 0, "\n-- again"));
            pollBuf(session, b1, List.of("SELECT 1;", "-- tail", "-- pushed", "-- again"), 5000);
            expect(doc2.get(), "UPDATE x SET y = 1;", "doc2 untouched");

            // activate b2, edit in nvim → doc2 changes, doc1 unchanged
            session.setCurrentBuf(b2.bufId());
            session.input("Go-- nvim was here<Esc>");
            waitUntil(() -> doc2.get().endsWith("\n-- nvim was here"), 5000, "nvim→doc2 after activation");
            assertTrue(doc1.get().contains("-- again") && !doc2.get().contains("-- again"),
                    "bindings independent");
            System.out.println(TAG + " two bindings + switching ok");

            // --- dispose ------------------------------------------------------
            b1.dispose();
            b2.dispose();
            System.out.println(TAG + " PASS");
        } finally {
            session.close();
        }
        System.exit(0);
    }

    private static List<Object> pollBuf(NvimSession session, BufferBinding b, List<Object> want, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        List<Object> lines = null;
        while (System.currentTimeMillis() < deadline) {
            lines = session.bufGetLines(b.bufId(), 0, -1);
            if (want.equals(lines)) {
                return lines;
            }
            Thread.sleep(50);
        }
        expect(lines, want, "nvim buffer state (timeout)");
        return lines;
    }

    private static void waitUntil(BooleanSupplier cond, long timeoutMs, String what) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        fail(what + " (timed out)");
    }

    private static void expect(Object got, Object want, String what) {
        if (!java.util.Objects.equals(got, want)) {
            fail(what + " — want=" + want + " got=" + got);
        }
    }

    private static void assertTrue(boolean cond, String what) {
        if (!cond) {
            fail(what);
        }
    }

    private static void fail(String message) {
        System.err.println(TAG + " FAIL: " + message);
        System.exit(1);
    }

    private interface BooleanSupplier {
        boolean getAsBoolean() throws Exception;
    }

    private interface ThrowingDocOp {
        void run() throws Exception;
    }
}
