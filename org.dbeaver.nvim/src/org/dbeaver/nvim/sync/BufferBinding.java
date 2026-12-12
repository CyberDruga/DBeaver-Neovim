package org.dbeaver.nvim.sync;

import org.dbeaver.nvim.nvim.NvimCore;
import org.dbeaver.nvim.nvim.NvimSession;
import org.eclipse.jface.text.DocumentEvent;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.IDocumentListener;
import org.eclipse.jface.text.IRegion;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One SQL editor document ↔ one nvim buffer. UI-free: UI-thread marshaling
 * goes through {@link SyncEnv}, so this is testable headlessly with
 * org.eclipse.text's {@code Document}.
 *
 * <p>Provenance: the direct document-delta/shadow model is adapted from
 * vscode-neovim's {@code document_change_manager.ts}
 * ({@code documentContentInNeovim}/{@code processTextDocumentChange}), and
 * changedtick echo suppression from its {@code bufferSkipTicks} design.
 * This is a JFace/CRLF-specific implementation, not a source port; see
 * README.md "Credits and provenance".</p>
 *
 * <p>Sync model — state reconciliation, not delta translation (the delta
 * approach died on pre-change vs post-change coordinate systems; see
 * plan/CHANGELOG.md M3):</p>
 *
 * <ul>
 *   <li>either side changing schedules a <em>reconcile</em>: the nvim buffer
 *       lines are read on the session executor, both sides are diffed at
 *       LINE granularity (common prefix/suffix), and the minimal line-range
 *       change is applied to the LAGGING side;</li>
 *   <li>the trigger tells the reconciler which side is the source of truth:
 *       a document change pushes doc→nvim ({@code nvim_buf_set_lines}), a
 *       {@code nvim_buf_lines_event} pulls nvim→doc ({@code IDocument.replace});</li>
 *   <li>echoes converge to no-ops: a push makes the buffer match the doc, so
 *       the echo's reconcile finds equality and does nothing;</li>
 *   <li>reconciles are serialized on the session executor and coalesced
 *       (~25 ms) so fast typing doesn't queue a round-trip per keystroke.</li>
 * </ul>
 */
public final class BufferBinding {

    private static final String TAG = "[DBeaver-Neovim]";
    private static final boolean DEBUG = "1".equals(System.getenv("DBEAVER_NVIM_DEBUG"));
    private static final long DEBOUNCE_MS = 25;

    private enum Trigger { DOC, NVIM }

    private final NvimSession session;
    private final IDocument doc;
    private final String name;
    private final SyncEnv env;
    private final ExecutorService executor;
    private final long bufId;
    private final IDocumentListener docListener = new IDocumentListener() {
        @Override
        public void documentAboutToBeChanged(DocumentEvent event) {
            // nothing; reconciliation is scheduled in documentChanged
        }

        @Override
        public void documentChanged(DocumentEvent event) {
            pushDocumentDelta(event); // direct delta push (no round-trip!)
        }
    };
    /** guard: replaces we apply FROM nvim must not be re-scheduled as DOC changes */
    private final AtomicBoolean applyingFromNvim = new AtomicBoolean(false);
    /**
     * changedtick of our last completed push. Echo events (tick <= this) are
     * our own pushes bouncing back — they must never trigger NVIM-triggered
     * reconciles (a stale echo would revert the user's newer typing).
     */
    private volatile long lastSelfTick = -1;
    /**
     * Mirror of what we believe nvim's buffer holds (line list). Verified
     * against the real buffer after every applied event; on divergence the
     * DOC is healed from the buffer (buffer = truth for nvim-side changes)
     * and the desync is logged loudly. This makes splice bugs self-healing
     * instead of silent desyncs.
     */
    private volatile java.util.List<String> shadowLines = null;
    /** the last changedtick OBSERVED in a lines_event (maintained per event) */
    private volatile long lastSeenTick = -1;

    private final AtomicBoolean reconcileQueued = new AtomicBoolean(false);
    private final AtomicReference<Trigger> pendingTrigger = new AtomicReference<>(Trigger.DOC);
    private volatile boolean ready;
    private volatile boolean disposed;
    /** optional callback (e.g. cursor pull) run on the UI thread after each reconcile */
    private volatile Runnable afterSync;

    private BufferBinding(NvimSession session, IDocument doc, String name, SyncEnv env,
                          ExecutorService executor, long bufId) {
        this.session = session;
        this.doc = doc;
        this.name = name;
        this.env = env;
        this.executor = executor;
        this.bufId = bufId;
    }

    /**
     * Creates the nvim buffer, attaches with sendBuffer, and schedules the
     * initial content push (as a DOC-triggered reconcile). Async.
     */
    public static CompletableFuture<BufferBinding> create(NvimSession session,
                                                          IDocument doc,
                                                          String name,
                                                          SyncEnv env,
                                                          ExecutorService executor) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                long buf = (Long) session.call("nvim_create_buf", false, true);
                BufferBinding binding = new BufferBinding(session, doc, name, env, executor, buf);
                session.bufAttach(buf, true);
                binding.lastSelfTick = (Long) session.call("nvim_buf_get_changedtick", buf);
                // the shadow = the RAW doc lines (WITH \r): it must mirror the
                // pre-change DOCUMENT structure exactly — the delta-push maps
                // document offsets through it (a normalized shadow mis-pointed
                // every set_text in CRLF files = the desync/ciw root cause)
                binding.shadowLines = new ArrayList<>(List.of(
                        doc.get().split("\n", -1)));
                System.out.println(TAG + " bound '" + name + "' -> nvim buffer " + buf);
                return binding;
            } catch (Exception e) {
                throw new IllegalStateException("failed to bind " + name + " to nvim", e);
            }
        });
    }

    /** Marks the binding live and registers the document listener (UI thread). */
    public void activateListener() {
        env.ui(() -> doc.addDocumentListener(docListener));
        ready = true;
        scheduleReconcile(Trigger.DOC); // initial content push
    }

    public long bufId() {
        return bufId;
    }

    public IDocument document() {
        return doc;
    }

    public String name() {
        return name;
    }

    /** True while we're applying an nvim change to the document (UI thread). */
    public boolean isApplyingFromNvim() {
        return applyingFromNvim.get();
    }

    /** Callback run on the UI thread after each reconcile apply (cursor pull etc.). */
    public void setAfterSync(Runnable r) {
        this.afterSync = r;
    }

    /** Runs the after-sync hook (the cursor re-sync), if set. */
    public void runAfterSync() {
        Runnable r = afterSync;
        if (r != null && !disposed) {
            env.ui(r);
        }
    }

    /** Makes this binding's buffer the current nvim buffer (editor activation). */
    public void activate() {
        if (!ready || disposed) {
            return;
        }
        NvimCore.get().setActiveBinding(this); // the hook must re-sync THIS editor
        // visual state must not carry across editors — behavior reference:
        // https://github.com/vscode-neovim/vscode-neovim/issues/1577
        if (NvimCore.get().mode() == org.dbeaver.nvim.nvim.NvimMode.VISUAL) {
            session.callNoThrow("nvim_input", "<Esc>");
        }
        session.callNoThrow("nvim_set_current_buf", bufId);
        scheduleReconcile(Trigger.DOC); // full resync on activation: the DOC is
        // the user's visible truth — any drift heals toward it
    }

    /** Removes the document listener and deletes the nvim buffer. */
    public void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        ready = false;
        env.ui(() -> doc.removeDocumentListener(docListener));
        session.callNoThrow("nvim_buf_delete", bufId, java.util.Map.of());
        System.out.println(TAG + " unbound '" + name + "' (buffer " + bufId + " deleted)");
    }

    // ------------------------------------------------------------------
    // reconciliation
    // ------------------------------------------------------------------

    /** Called on the rpc reader thread for this buffer's lines events. */
    public void onLinesEvent(Object[] args) {
        if (!ready || disposed) {
            return;
        }
        // args[1] = changedtick (Long, or null = display-only change: skip)
        if (!(args[1] instanceof Long tick)) {
            return;
        }
        lastSeenTick = tick;
        if (DEBUG) {
            System.out.println(TAG + " lines_event '" + name + "': tick=" + tick
                    + " range=[" + args[2] + "," + args[3] + ") linedata="
                    + (args[4] instanceof Object[] ld ? ld.length + " lines" : "?")
                    + " (selfTick=" + lastSelfTick + ")");
        }
        if (tick <= lastSelfTick) {
            return; // our own push's echo — the doc already has this content.
            // without this guard, late echoes trigger NVIM-triggered
            // reconciles that REVERT the user's newer typing (the
            // "text shows after a pause" lag/flicker)
        }
        // NVIM events apply DIRECTLY, one doc.replace per event: each nvim
        // change must remain its OWN undo unit in DBeaver (O,O + u must undo
        // ONE line). The coalesced state-reconcile would merge them into one
        // replace = one undo unit = wrong granularity.
        // (echoes converge: our doc-side pushes go through the reconciler,
        // whose result is compared before replace)
        env.ui(() -> applyLinesEventDirect(args));
    }

    /**
     * UI thread: direct splice of ONE lines_event into the document —
     * [buf, tick, firstline, lastline, linedata, more] (:h api-buffer-updates).
     * Region math: whole lines only, with the trailing-delimiter splice and
     * the append-beyond-end case.
     */
    private void applyLinesEventDirect(Object[] args) {
        if (disposed) {
            return;
        }
        try {
            long firstLine = (Long) args[2];
            long lastLine = (Long) args[3];
            Object[] linedata = (Object[]) args[4];

            if (lastLine < 0) {
                return; // initial update after attach — content already pushed by us
            }
            String delim = lineDelimiter();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < linedata.length; i++) {
                if (i > 0) {
                    sb.append(delim);
                }
                sb.append((String) linedata[i]);
            }
            String joined = sb.toString();

            int docLines = doc.getNumberOfLines();
            int startOffset;
            int endOffset;
            String replacement;
            if (firstLine >= docLines) {
                // appending beyond the document's last line: empty region at
                // the end; a leading delimiter is needed unless the doc is
                // empty or already ends with one
                startOffset = doc.getLength();
                endOffset = doc.getLength();
                boolean needsLeadingDelim = doc.getLength() > 0
                        && !doc.get(doc.getLength() - 1, 1).equals(delim)
                        && !doc.get(doc.getLength() - 1, 1).equals("\n");
                replacement = (needsLeadingDelim ? delim : "") + joined;
            } else {
                startOffset = doc.getLineInformation((int) firstLine).getOffset();
                endOffset = lastLine >= docLines
                        ? doc.getLength()
                        : doc.getLineInformation((int) lastLine).getOffset();
                // the doc region includes the delimiter after the last replaced
                // line when one follows (region ends at a line start); splice it
                // back — BUT ONLY when there IS a last new line: a DELETION
                // (empty linedata) removes the line together with its newline
                // (this exact bug made dd behave like D and desync the buffers)
                replacement = joined + (lastLine < docLines && linedata.length > 0 ? delim : "");
            }

            String current = doc.get(startOffset, endOffset - startOffset);
            if (!normalize(current).equals(normalize(replacement))) {
                applyingFromNvim.set(true);
                try {
                    doc.replace(startOffset, endOffset - startOffset, replacement);
                } catch (org.eclipse.jface.text.BadLocationException e) {
                    System.err.println(TAG + " failed to apply nvim lines to '" + name + "': " + e);
                } finally {
                    applyingFromNvim.set(false);
                }
            }
            // splice the SHADOW identically (line-list land — trivial), then
            // verify against the real buffer: any divergence self-heals + logs
            shadowLines = splicedShadow(firstLine, lastLine, linedata);
            verifyAgainstBuffer();
        } catch (org.eclipse.jface.text.BadLocationException e) {
            System.err.println(TAG + " event splice region invalid for '" + name + "': " + e);
        }
    }

    /** Shadow splice in list-land: replace shadow lines [f, l) with linedata. */
    private java.util.List<String> splicedShadow(long f, long l, Object[] linedata) {
        java.util.List<String> shadow = shadowLines;
        if (shadow == null) {
            return null;
        }
        java.util.List<String> out = new ArrayList<>(shadow);
        int from = (int) Math.max(0, Math.min(f, out.size()));
        int to = (int) Math.max(from, Math.min(l, out.size()));
        out.subList(from, to).clear();
        for (int i = linedata.length - 1; i >= 0; i--) {
            out.add(from, (String) linedata[i]);
        }
        return out;
    }

    /** Executor: pull the real buffer and compare with our shadow. */
    private void verifyAgainstBuffer() {
        executor.execute(() -> {
            try {
                Object[] raw = (Object[]) session.call("nvim_buf_get_lines", bufId, 0L, -1L, Boolean.TRUE);
                List<String> real = new ArrayList<>(raw.length);
                for (Object o : raw) {
                    real.add((String) o);
                }
                env.ui(() -> {
                    List<String> shadow = shadowLines;
                    List<String> shadowNorm = new ArrayList<>();
                    for (String l : shadow) { shadowNorm.add(normalize(l)); }
                    List<String> realNorm = new ArrayList<>();
                    for (String l : real) { realNorm.add(normalize(l)); }
                    if (disposed || shadow == null || !effectiveLines(shadowNorm).equals(realNorm)) {
                        if (shadow != null && !java.util.Objects.equals(shadow, real)) {
                            System.err.println(TAG + " !!! DESYNC detected on '" + name
                                    + "': shadow=" + shadow.size() + " lines, nvim buffer="
                                    + real.size() + " lines — healing doc from nvim buffer");
                        }
                        shadowLines = real;
                        scheduleReconcile(Trigger.NVIM); // heal: the buffer is the truth
                    }
                });
            } catch (Exception e) {
                System.err.println(TAG + " shadow verify failed for '" + name + "': " + e);
            }
        });
    }

    /**
     * UI thread (document listener): pushes the TYPING delta straight to
     * nvim via nvim_buf_set_text, using the SHADOW (the content nvim holds =
     * the pre-change document) for the pre-change coordinates. No executor
     * round-trip per keystroke — the vscode-neovim design (their
     * documentContentInNeovim + set_text); the state-reconcile remains only
     * for the init/activation/heal paths.
     */
    private void pushDocumentDelta(DocumentEvent event) {
        if (!ready || disposed || applyingFromNvim.get()) {
            return;
        }
        List<String> shadow = shadowLines;
        if (shadow == null) {
            scheduleReconcile(Trigger.DOC); // no shadow yet — full reconcile
            return;
        }
        int offset = event.getOffset();
        int length = event.getLength(); // the REMOVED span (pre-change coords = the shadow!)
        String text = event.getText() == null ? "" : event.getText();

        int[] start = shadowToRowCol(shadow, offset);
        int[] end = shadowToRowCol(shadow, offset + length);
        if (start == null || end == null) {
            // the shadow is out of range (drift) — fall back to a full reconcile
            scheduleReconcile(Trigger.DOC);
            return;
        }
        List<String> repl = new ArrayList<>();
        for (String line : normalize(text).split("\n", -1)) {
            repl.add(line);
        }
        // Echo ledger adapted from vscode-neovim's bufferSkipTicks design;
        // this local variant reserves max(seen, self)+1 for one set_text.
        long reservedTick = Math.max(lastSeenTick, lastSelfTick) + 1;
        if (reservedTick > lastSelfTick) {
            lastSelfTick = reservedTick;
        }
        session.callNoThrow("nvim_buf_set_text", bufId,
                (long) start[0], (long) start[1], (long) end[0], (long) end[1], repl);
        spliceShadowDelta(start[0], start[1], end[0], end[1], repl);
    }

    /** Maps a PRE-change char offset to (row, col) within the shadow. */
    private int[] shadowToRowCol(List<String> shadow, int offset) {
        int remaining = offset;
        for (int i = 0; i < shadow.size(); i++) {
            int len = shadow.get(i).length();
            if (remaining <= len) {
                return new int[] { i, remaining };
            }
            remaining -= len + 1; // the newline between lines
        }
        return null; // out of the shadow's range = drift
    }

    /** Applies a delta-splice to the shadow (line-list land). */
    private void spliceShadowDelta(int sr, int sc, int er, int ec, List<String> repl) {
        List<String> shadow = shadowLines;
        if (shadow == null || sr >= shadow.size() || er >= shadow.size()) {
            return;
        }
        List<String> out = new ArrayList<>();
        for (int i = 0; i < sr; i++) {
            out.add(shadow.get(i));
        }
        String prefix = shadow.get(sr).substring(0, Math.min(sc, shadow.get(sr).length()));
        String suffix = shadow.get(er).substring(Math.min(ec, shadow.get(er).length()));
        for (int i = 0; i < repl.size(); i++) {
            out.add(i == 0 ? prefix + repl.get(i) : repl.get(i));
        }
        if (repl.isEmpty()) {
            out.add(suffix); // the lines merged: the suffix line survives
        } else {
            int last = out.size() - 1;
            out.set(last, out.get(last) + suffix);
        }
        for (int i = er + 1; i < shadow.size(); i++) {
            out.add(shadow.get(i));
        }
        shadowLines = out;
    }

    private void scheduleReconcile(Trigger trigger) {
        if (!ready || disposed) {
            return;
        }
        pendingTrigger.set(trigger);
        if (reconcileQueued.compareAndSet(false, true)) {
            executor.execute(() -> {
                try {
                    Thread.sleep(DEBOUNCE_MS);
                    if (disposed || !reconcileQueued.compareAndSet(true, false)) {
                        return; // a newer cycle is queued
                    }
                    reconcile(pendingTrigger.get());
                } catch (Exception e) {
                    System.err.println(TAG + " reconcile failed for '" + name + "': " + e);
                }
            });
        }
    }

    /** Runs on the session executor: read buffer, diff, apply to the lagging side. */
    private void reconcile(Trigger trigger) throws Exception {
        if (disposed) {
            return;
        }
        Object[] raw = (Object[]) session.call("nvim_buf_get_lines", bufId, 0L, -1L, Boolean.TRUE);
        List<String> bufLines = new ArrayList<>(raw.length);
        for (Object o : raw) {
            bufLines.add((String) o);
        }
        // The apply MUST complete before the next reconcile reads the buffer:
        // a stale read produced the same diff twice → DUPLICATE pushes → the
        // buffer doubled/tripled → the desync (the log: 937→1873→2809).
        // Executor→UI join: safe (the UI thread never blocks on the executor).
        var done = new java.util.concurrent.CompletableFuture<Void>();
        env.ui(() -> {
            try {
                applyReconciled(trigger, bufLines);
            } catch (Exception e) {
                done.completeExceptionally(e);
                return;
            }
            done.complete(null);
        });
        done.get(5, java.util.concurrent.TimeUnit.SECONDS);
    }

    /** UI thread: diff doc vs buffer lines, apply to the lagging side. */
    private void applyReconciled(Trigger trigger, List<String> bufLines) {
        if (disposed) {
            return;
        }
        List<String> rawDocLines = readDocLines();
        // the diff = the NORMALIZED lines (nvim's model: no \r); the region
        // offsets still come from the raw line structure (lineStart etc.)
        List<String> normLines = new ArrayList<>();
        for (String l : rawDocLines) { normLines.add(normalize(l)); }
        List<String> docLines = effectiveLines(normLines);

        int n = Math.min(docLines.size(), bufLines.size());
        int p = 0;
        while (p < n && docLines.get(p).equals(bufLines.get(p))) {
            p++;
        }
        int s = 0;
        while (s < n - p && docLines.get(docLines.size() - 1 - s).equals(bufLines.get(bufLines.size() - 1 - s))) {
            s++;
        }
        // differing middle: doc lines [p, docLines.size()-s) vs buffer [p, bufLines.size()-s)
        // (docLines = the EFFECTIVE model; the real doc may have one trailing
        // empty line more — nvim's 'endofline' equivalent — handled below)
        List<String> realDocLines = rawDocLines;
        int docEndLine = docLines.size() - s;
        int bufEndLine = bufLines.size() - s;
        boolean trailingEmpty = realDocLines.size() > docLines.size();

        if (p == docEndLine && p == bufEndLine) {
            return; // equal — nothing to do (echo converged)
        }
        if (DEBUG) {
            System.out.println(TAG + " reconcile '" + name + "': docLines="
                    + docLines.size() + " bufLines=" + bufLines.size()
                    + " diff=[" + p + "," + docEndLine + ") vs [" + p + "," + bufEndLine + ")"
                    + " trigger=" + trigger);
        }

        String delim = lineDelimiter();
        boolean trailingEmptyFinal = trailingEmpty;
        if (trigger == Trigger.DOC) {
            // doc is the source of truth; replace BUFFER lines [p, bufEndLine)
            // with the DOC's middle lines (region in the lagging side's coords!)
            List<String> middle = new ArrayList<>(docLines.subList(p, docEndLine));
            // strict_indexing=false: clamps the range — reconciliation always
            // targets the LAGGING side, whose line count legitimately differs.
            //
            // Echo ledger (vscode-neovim's bufferSkipTicks pattern): our one
            // set_lines call bumps the tick exactly once, so optimistically
            // reserve that tick BEFORE sending — any event at or below it is
            // our echo, and a REAL nvim edit racing us has a strictly higher
            // tick and is never swallowed. No extra RPC needed.
            long reservedTick = Math.max(lastSeenTick, lastSelfTick) + 1;
            if (reservedTick > lastSelfTick) {
                lastSelfTick = reservedTick;
            }
            // the push makes nvim's buffer mirror the doc — advance the shadow
            // to the doc's current lines (the doc is the truth on this path)
            shadowLines = new ArrayList<>(effectiveLines(readDocLines()));
            session.callAsync("nvim_buf_set_lines", new Object[] { bufId,
                    (long) p, (long) bufEndLine, Boolean.FALSE, middle })
                    .whenComplete((res, err) -> {
                        if (err == null) {
                            verifyAgainstBuffer(); // a lost push heals instantly
                        }
                    });
        } else {
            // buffer is the source of truth; replace doc lines [p, docEndLine)
            List<String> middle = bufLines.subList(p, bufEndLine);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < middle.size(); i++) {
                if (i > 0) {
                    sb.append(delim);
                }
                sb.append(middle.get(i));
            }
            String joined = sb.toString();

            int startOffset;
            int endOffset;
            String replacement;
            if (p >= docLines.size()) {
                // appending beyond the document's last line
                startOffset = doc.getLength();
                endOffset = doc.getLength();
                boolean needsLeadingDelim = doc.getLength() > 0 && !endsWithDelim();
                replacement = (needsLeadingDelim ? delim : "") + joined;
        } else {
            try {
                startOffset = doc.getLineInformation(p).getOffset();
                endOffset = docEndLine >= docLines.size()
                        ? doc.getLength()
                        : doc.getLineInformation(docEndLine).getOffset();
            } catch (org.eclipse.jface.text.BadLocationException e) {
                System.err.println(TAG + " reconcile region invalid for '" + name
                        + "': p=" + p + " docEndLine=" + docEndLine + " docLines=" + docLines.size());
                return;
            }
            // the doc region includes the delimiter after the last replaced
            // line when one follows (region ends at a line start); linedata
            // never carries it — splice it back
            replacement = joined + (docEndLine < docLines.size() ? delim : "");
        }
        try {
            String current = doc.get(startOffset, endOffset - startOffset);
            if (normalize(current).equals(normalize(replacement))) {
                return; // equivalent content — nothing to do
            }
            applyingFromNvim.set(true);
            try {
                doc.replace(startOffset, endOffset - startOffset, replacement);
            } catch (org.eclipse.jface.text.BadLocationException e) {
                System.err.println(TAG + " failed to apply nvim lines to '" + name + "': " + e);
            } finally {
                applyingFromNvim.set(false);
            }
        } catch (org.eclipse.jface.text.BadLocationException e) {
            System.err.println(TAG + " reconcile region invalid for '" + name + "': " + e);
        }
        } // trigger-else
        Runnable r = afterSync;
        if (r != null && !disposed) {
            r.run();
        }
    }

    private boolean endsWithDelim() {
        try {
            String last = doc.get(doc.getLength() - 1, 1);
            return last.equals("\n") || last.equals("\r");
        } catch (Exception e) {
            return false;
        }
    }

    private List<String> readDocLines() {
        List<String> out = new ArrayList<>();
        try {
            int lines = doc.getNumberOfLines();
            for (int i = 0; i < lines; i++) {
                IRegion r = doc.getLineInformation(i);
                out.add(doc.get(r.getOffset(), r.getLength()));
            }
        } catch (org.eclipse.jface.text.BadLocationException e) {
            System.err.println(TAG + " failed to read doc lines for '" + name + "': " + e);
        }
        return out;
    }

    private String lineDelimiter() {
        try {
            String d = org.eclipse.jface.text.TextUtilities.getDefaultLineDelimiter(doc);
            return d == null ? "\n" : d;
        } catch (Exception e) {
            return "\n";
        }
    }

    private static String normalize(String s) {
        return s.replace("\r\n", "\n").replace('\r', '\n');
    }

    /**
     * LINE-MODEL normalization: Eclipse counts a doc trailing newline as a
     * final EMPTY line; nvim normalizes it away ('endofline'). The diff must
     * compare EQUIVALENT line models: drop the doc's trailing empty line
     * (the doc's own trailing delimiter is nvim's eol flag, not a line).
     */
    private static List<String> effectiveLines(List<String> lines) {
        if (lines.size() > 1 && lines.get(lines.size() - 1).isEmpty()) {
            return lines.subList(0, lines.size() - 1);
        }
        return lines;
    }
}
