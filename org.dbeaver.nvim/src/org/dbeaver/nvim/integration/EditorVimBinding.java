package org.dbeaver.nvim.integration;

import org.dbeaver.nvim.nvim.NvimCore;
import org.dbeaver.nvim.nvim.NvimMode;
import org.dbeaver.nvim.nvim.NvimSession;
import org.dbeaver.nvim.sync.BufferBinding;
import org.dbeaver.nvim.sync.SyncEnv;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.events.KeyEvent;
import org.eclipse.swt.events.MouseAdapter;
import org.eclipse.swt.events.MouseEvent;
import org.eclipse.swt.events.SelectionAdapter;
import org.eclipse.swt.events.SelectionEvent;

import org.eclipse.swt.graphics.Color;
import org.eclipse.swt.graphics.Font;
import org.eclipse.swt.graphics.GC;
import org.eclipse.swt.graphics.Image;
import org.eclipse.swt.widgets.Caret;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Listener;
import org.eclipse.swt.widgets.Shell;
import org.jkiss.dbeaver.ui.editors.sql.SQLEditor;

import java.util.function.Consumer;

/**
 * Per-editor vscode-neovim wiring (M4):
 *
 * <ul>
 *   <li><b>Key forwarding</b> — a Display-level KeyDown filter: filters run
 *       before widget listeners and before the workbench's binding dispatch
 *       consumes chords (so Ctrl+V etc. reach us even when bound). Scoped to
 *       focus-in-our-editor. NORMAL/VISUAL modes: translate + forward via
 *       {@code nvim_input}, swallow. INSERT mode: native DBeaver typing
 *       (syntax highlight + content assist intact), except Esc handling.
 *       Cmdline open: everything goes to nvim.</li>
 *   <li><b>Caret</b> — custom block caret in NORMAL/VISUAL, thin in INSERT,
 *       positioned at nvim's cursor (pulled after each sync/mode change).</li>
 *   <li><b>Cursor sync</b> — one-direction-per-mode, no feedback loop:
 *       NORMAL moves originate from nvim (caret follows); INSERT moves and
 *       explicit user clicks (mouse) push the DBeaver caret into nvim.</li>
 * </ul>
 *
 * <p>Provenance: the host-renderer/Neovim-engine architecture and fake
 * cursor are adapted from vscode-neovim; workbench context activation and
 * catch-all key routing follow Vrapper's Eclipse integration. The painted
 * block-visual appearance is Vrapper-inspired. All SWT rendering, popup,
 * cursor-reveal, and completion code here is implementation-specific to
 * DBeaver, not copied from either project (README.md "Credits and
 * provenance").</p>
 */
public final class EditorVimBinding {

    private static final String TAG = "[DBeaver-Neovim]";
    private static final boolean DEBUG = "1".equals(System.getenv("DBEAVER_NVIM_DEBUG"));

    private final SQLEditor editor;
    private final StyledText text;
    private final Display display;
    private final SyncEnv env;
    private volatile BufferBinding binding;

    /** Display-level filter: sees keys before widget listeners/bindings. */
    private final Listener keyFilter = (Listener) this::handleKeyDown;

    private Caret caret;
    private Image blockImage;
    private Image thinImage;
    private org.eclipse.swt.widgets.Label cmdlineBar;
    private long lastSentCols = -1;
    private long lastSentRows = -1;
    /** our keybindings' context: active only when nvim owns the keys */
    private org.eclipse.ui.contexts.IContextActivation contextActivation;
    private org.eclipse.ui.contexts.IContextActivation insertContextActivation;
    /** block-visual overlay state (doc offsets), -1 = inactive */
    private volatile int blockVisualStart = -1;
    private volatile int blockVisualEnd = -1;
    private volatile int blockVisualStartColAdd;
    private volatile int blockVisualEndColAdd;
    /** the painted cursor: the doc offset of nvim's cursor (pulled state) */
    private volatile int nvimCursorOffset = -1;
    /** virtualedit displacement in screen columns from the real character. */
    private volatile int nvimCursorColAdd;
    /** True only when that displacement is beyond the physical EOL. */
    private volatile boolean virtualInsertPending;
    /** Mode changed to insert; the first native key still needs nvim's fresh caret. */
    private volatile boolean insertEntryPending;
    private volatile long cursorRow1 = 1;  // nvim's cursor (1-based row, 0-based col)
    private volatile long cursorCol = 0;
    /** guards the scrollbar listener against our own scroll adjustments */
    private volatile boolean ourScroll;
    private final org.eclipse.swt.events.PaintListener blockPainter;

    private boolean caretFromNvim;   // selection change we caused — don't push back
    private boolean expectUserMove;  // mouse down — next selection change is a user move
    private volatile boolean detached;

    private final Consumer<NvimMode> modeListener;

    private final SelectionAdapter selectionListener = new SelectionAdapter() {
        @Override
        public void widgetSelected(SelectionEvent e) {
            onCaretMoved();
        }
    };

    private final MouseAdapter mouseListener = new MouseAdapter() {
        @Override
        public void mouseDown(MouseEvent e) {
            expectUserMove = true;
        }

        @Override
        public void mouseUp(MouseEvent e) {
            // the selection has settled by mouse-up: push unconditionally
            // (the down-time selection event may fire before our flag is set)
            expectUserMove = true;
            pushCaretToNvim();
            pushVirtualMousePosition(e.x);
            // pushCaretToNvim defers via env.ui (asyncExec) — an immediate
            // pull read the STALE cursor, so every click rendered the
            // PREVIOUS click's position ("have to click twice"). Chain the
            // pull one UI turn after the push, then on the executor.
            env.ui(() -> NvimCore.get().executor()
                    .execute(() -> pullNvimCursor()));
        }
    };

    private final Listener wheelListener;
    private final Listener textResizeListener;
    private final Listener parentResizeListener;
    private boolean uiAttached;
    private org.eclipse.swt.graphics.Font cmdlineFont;
    private volatile int cmdlineCursorPos; // nvim's cmdline cursor (1-based; 0 = none)
    private org.eclipse.jface.action.StatusLineContributionItem modeStatusItem;
    private org.eclipse.jface.action.StatusLineContributionItem rulerItem;
    private Caret nativeCaret; // the editor's original caret, restored on detach

    public EditorVimBinding(SQLEditor editor, SyncEnv env) {
        this.editor = editor;
        this.text = editor.getViewer().getTextWidget();
        this.display = text.getDisplay();
        this.env = env;
        this.modeListener = mode -> env.ui(() -> onModeChanged(mode));
        this.textResizeListener = e -> syncGridSize();
        this.parentResizeListener = e -> positionCmdlineBar();
        this.wheelListener = e -> {
            if (text.isDisposed() || detached) {
                return;
            }
            if (!text.isFocusControl()
                    || NvimCore.get().mode() == NvimMode.INSERT) {
                return;
            }
            NvimSession session = NvimCore.get().sessionIfRunning();
            if (session == null || !session.isAlive()) {
                return;
            }
            int notches = e.count; // the wheel rotation in notches (±)
            String action = notches < 0 ? "down" : "up";
            int units = Math.min(Math.abs(notches), 10);
            // grid 0: nvim picks the window; row/col = the mouse cell position
            int cellRow = Math.max(0, e.y / Math.max(1, text.getLineHeight()));
            int cellCol = Math.max(0, e.x / Math.max(1, charWidth()));
            // Neovim owns wheel semantics. Letting SWT scroll as well would
            // apply every notch twice and make cursor-only reveal fight the
            // nvim viewport, so suppress the native default when forwarding.
            e.doit = false;
            for (int i = 0; i < units; i++) {
                // nvim's modifier argument is a string; empty means none.
                // "0" is rejected (Invalid modifier: 0).
                session.callNoThrow("nvim_input_mouse", "wheel", action,
                        "", 0L, (long) cellRow, (long) cellCol);
            }
            pullNvimWheelView(session);
        };
        this.blockPainter = e -> {
            try {
                // Vrapper-inspired block appearance; the translucent SWT
                // overlay itself is local code, not Vrapper's painter.
                int start = blockVisualStart;
                int end = blockVisualEnd;
                if (start >= 0 && end >= start) {
                    var p1 = text.getLocationAtOffset(start);
                    var p2 = text.getLocationAtOffset(end);
                    p1.x += blockVisualStartColAdd * charWidth();
                    p2.x += blockVisualEndColAdd * charWidth();
                    int x = Math.min(p1.x, p2.x);
                    int y = Math.min(p1.y, p2.y);
                    int w = Math.abs(p2.x - p1.x) + charWidth();
                    int h = Math.abs(p2.y - p1.y) + text.getLineHeight();
                    e.gc.setBackground(display.getSystemColor(SWT.COLOR_LIST_SELECTION));
                    e.gc.setAlpha(140); // close to the solid selection blue
                    e.gc.fillRectangle(x, y, w, h);
                    e.gc.setAlpha(255);
                }
                // THE FAKE CURSOR (all modes): the native caret is hidden —
                // it cannot coexist with a selection and its position fights
                // StyledText's internal repositioning. NORMAL/VISUAL: a solid
                // block at nvim's pulled cursor; INSERT: a thin bar at the
                // widget's own caret offset (natively tracked = instant).
                NvimMode m = NvimCore.get().mode();
                int cur = m == NvimMode.INSERT ? text.getCaretOffset() : nvimCursorOffset;
                if (cur >= 0 && !text.isDisposed()) {
                    var c = m == NvimMode.INSERT
                            ? text.getLocationAtOffset(cur)
                            : virtualCursorLocation(cur, nvimCursorColAdd);
                    e.gc.setBackground(display.getSystemColor(SWT.COLOR_LIST_FOREGROUND));
                    if (m == NvimMode.INSERT) {
                        e.gc.setAlpha(210);
                        e.gc.fillRectangle(c.x, c.y, 2, text.getLineHeight());
                    } else {
                        e.gc.setAlpha(160);
                        e.gc.fillRectangle(c.x, c.y, charWidth(), text.getLineHeight());
                    }
                    e.gc.setAlpha(255);
                }
            } catch (Exception ignored) {
                // offsets out of view — nothing to draw this pass
            }
        };
    }

    /** Installs listeners + caret. UI thread. Idempotent. */
    public void attach(BufferBinding binding) {
        if (uiAttached || text.isDisposed()) {
            return;
        }
        uiAttached = true;
        this.binding = binding;
        binding.setAfterSync(this::afterSync);
        // (the keys-forwarded hook is routed via NvimCore's ACTIVE binding —
        // do not set it per-editor here; it would run afterSync unmarshaled
        // on the executor thread = Invalid Thread Access on every poll)
        display.addFilter(SWT.KeyDown, keyFilter);
        text.addSelectionListener(selectionListener);
        text.addListener(SWT.MouseWheel, wheelListener);
        text.addMouseListener(mouseListener);
        text.addPaintListener(blockPainter);
        installCaret();
        installCmdlineBar();
        installModeStatusItem();
        syncGridSize(); // the nvim window must match the editor's visible area
        text.addListener(SWT.Resize, textResizeListener);
        updateContextActivation(NvimCore.get().mode());
        NvimCore.get().addModeListener(modeListener);
        NvimCore.get().addCmdlineListener(() -> env.ui(() -> updateCmdlineBar()));
        updateCmdlineBar();
        // where the user left the REAL caret while disabled = nvim's cursor
        // (a bare pull here rendered nvim's STALE position instead)
        pushCaretToNvim();
        env.ui(() -> NvimCore.get().executor().execute(() -> pullNvimCursor()));
        System.out.println(TAG + " key forwarding active for '" + binding.name()
                + "' (mode " + NvimCore.get().mode() + ")");
    }

    /** UI thread. Removes listeners; the binding (buffer) is disposed separately. */
    public void detach() {
        if (!uiAttached) {
            return;
        }
        uiAttached = false;
        NvimCore.get().removeModeListener(modeListener);
        try {
            text.removePaintListener(blockPainter);
            display.removeFilter(SWT.KeyDown, keyFilter);
            text.removeSelectionListener(selectionListener);
            text.removeListener(SWT.MouseWheel, wheelListener);
            text.removeListener(SWT.Resize, textResizeListener);
            text.removeMouseListener(mouseListener);
        } catch (Exception ignored) {
            // widget may be disposed
        }
        try {
            // the parent-resize listener from installCmdlineBar
            if (!text.getParent().isDisposed()) {
                text.getParent().removeListener(SWT.Resize, parentResizeListener);
            }
        } catch (Exception ignored) {
            // parent gone
        }
        if (cmdlineBar != null && !cmdlineBar.isDisposed()) {
            cmdlineBar.dispose();
            cmdlineBar = null;
        }
        if (cmdlineFont != null && !cmdlineFont.isDisposed()) {
            cmdlineFont.dispose();
            cmdlineFont = null;
        }
        // our status items leave the status line
        if (modeStatusItem != null || rulerItem != null) {
            try {
                var bars = editor.getEditorSite().getActionBars();
                if (bars != null) {
                    var mgr = bars.getStatusLineManager();
                    mgr.remove(modeStatusItem);
                    mgr.remove(rulerItem);
                    mgr.remove("dbeaver.nvim.sep");
                    bars.updateActionBars();
                }
            } catch (Exception ignored) {
                // site gone
            }
            modeStatusItem = null;
            rulerItem = null;
        }
        if (caret != null && !caret.isDisposed()) {
            caret.dispose();
            caret = null;
        }
        if (!text.isDisposed()) {
            // revert to stock DBeaver editing: the native caret back and
            // visible, any fake selection cleared
            if (nativeCaret != null && !nativeCaret.isDisposed()) {
                text.setCaret(nativeCaret);
                nativeCaret.setVisible(true);
            }
            try {
                text.setBlockSelection(false);
                // the native caret appears where the virtual one was
                int off = nvimCursorOffset >= 0 ? nvimCursorOffset : text.getCaretOffset();
                text.setSelectionRange(off, 0);
            } catch (Exception ignored) {
                // widget state raced
            }
            nativeCaret = null;
        }
        // our key-bindings contexts must not survive the toggle-off
        deactivateContexts();
    }

    /** Vrapper-style master switch: full UI wiring on/off for this editor. */
    public void applyEnabled(boolean now) {
        env.ui(() -> {
            if (now && !uiAttached) {
                attach(binding);
            } else if (!now && uiAttached) {
                detach();
            }
        });
    }

    // ------------------------------------------------------------------
    // key forwarding
    // ------------------------------------------------------------------

    private void handleKeyDown(Event event) {
        if (event.type != SWT.KeyDown || text.isDisposed() || detached) {
            return;
        }
        // scope: only when our editor has focus (typing in dialogs/grids is
        // none of our business)
        if (!text.isFocusControl()) {
            return;
        }
        if (!org.dbeaver.nvim.settings.NvimPreferences.isNvimEnabled()) {
            return; // toggled off — stock DBeaver editing
        }
        NvimCore core = NvimCore.get();
        NvimSession session = core.sessionIfRunning();
        if (session == null || !session.isAlive()) {
            return; // nvim not running — stock DBeaver editing
        }
        KeyTranslator.Translated t = KeyTranslator.translate(event.character, event.keyCode, event.stateMask);
        if (t == null) {
            return; // unmappable — pass through
        }
        // chords with registered ECLIPSE bindings are delivered via those
        // bindings (the workbench consumes them before this filter in FIFO
        // order anyway); skipping here avoids double-forwarding
        if (NvimSendHandler.BOUND_CHORDS.contains(t.chordId)) {
            if (DEBUG) {
                System.out.println(TAG + " filter: " + t.chordId + " skipped (bound chord)");
            }
            return;
        }
        if (core.isCmdlineOpen() || core.mode() == NvimMode.CMDLINE) {
            // intercept the submission of file-level commands (:w/:q/...):
            // nvim's own :w is meaningless here (no file) and :q would KILL
            // our headless session — translate them to DBeaver actions
            if ("<CR>".equals(t.nvimKeys)) {
                String cmd = core.cmdlineText().replaceFirst("^[\\/:?]", "").trim();
                if (cmd.matches("^(w|write)$")) {
                    forward(session, "<Esc>"); // cancel nvim's own :w
                    NvimCore.get().runDbeaverCommand("org.eclipse.ui.file.save");
                    event.doit = false;
                    return;
                }
                if (cmd.matches("^(q|quit|q!|quit!)$")) {
                    // :q = intentional no-op (the user prefers it over closing;
                    // it must also never reach nvim — :q would kill the session)
                    forward(session, "<Esc>");
                    event.doit = false;
                    return;
                }
                if (cmd.matches("^(wq|x|exit|wq!)$")) {
                    forward(session, "<Esc>");
                    NvimCore.get().runDbeaverCommand("org.eclipse.ui.file.save");
                    event.doit = false;
                    return;
                }
            }
            if (!forward(session, t.nvimKeys)) {
                return; // nvim gone — let DBeaver have the key
            }
            event.doit = false;
            return;
        }
        // terminal-style clipboard (C-S-c / C-S-v) — ALL modes, including
        // insert (this used to sit after the insert-return = dead there)
        if ("C-S-c".equals(t.chordId)) {
            if (!text.getSelectionText().isEmpty()) {
                text.copy();
            } else {
                copyCurrentLine();
            }
            event.doit = false;
            return;
        }
        if ("C-S-v".equals(t.chordId)) {
            pasteClipboard();
            event.doit = false;
            return;
        }
        if (core.mode() == NvimMode.INSERT) {
            // Apply the exact cursor captured by the mode poll before native
            // typing. If redraw announced insert before that poll/document
            // sync, keep this key on nvim's side rather than typing at the
            // stale host position; the next poll completes the handoff.
            if (!finishInsertEntry()) {
                if (forward(session, t.nvimKeys)) {
                    event.doit = false;
                }
                return;
            }
            // Neovim-style completion navigation: Ctrl+N/P drive the HOST
            // completion popup through its native Down/Up keys.
            if (completionPopupOpen()
                    && ("C-n".equals(t.chordId) || "C-p".equals(t.chordId))) {
                if (deliverCompletionArrow("C-n".equals(t.chordId)
                        ? SWT.ARROW_DOWN : SWT.ARROW_UP)) {
                    event.doit = false;
                }
                return;
            }
            if ("<Esc>".equals(t.nvimKeys)) {
                // Esc ALWAYS leaves insert mode (vim behavior); when the
                // completion popup is open it ALSO dismisses it (single press)
                if (completionPopupOpen()) {
                    dismissCompletionPopup();
                }
                // Flush the exact insert-end caret BEFORE Esc, on this UI
                // turn. Otherwise nvim can leave insert at its entry cursor.
                pushCaretToNvim();
                if (forward(session, "<Esc>")) {
                    event.doit = false;
                }
            }
            return; // native DBeaver typing
        }
        if (org.dbeaver.nvim.settings.NvimPreferences.isPassthrough(t.chordId)) {
            if (DEBUG) {
                System.out.println(TAG + " filter: " + t.chordId + " skipped (passthrough)");
            }
            return; // curated DBeaver chords win
        }
        if (completionPopupOpen()) {
            dismissCompletionPopup(); // popups must not survive outside insert
        }
        if (DEBUG) {
            System.out.println(TAG + " forward " + t.chordId + " -> " + t.nvimKeys
                    + " (mode " + core.mode() + ")");
        }
        if (forward(session, t.nvimKeys)) {
            event.doit = false;
        }
    }

    /** Sends keys to nvim; returns false if the connection is gone. */
    private boolean forward(NvimSession session, String keys) {
        try {
            // nvim_input parses <...> as keycodes: a literal "<" must be escaped
            // (vscode-neovim's normalizeInputString) — otherwise <<indent> breaks
            if (keys.equals("<")) {
                keys = "<LT>";
            }
            session.input(keys);
            NvimCore.get().pollMode(); // mode may have changed
            pullNvimCursor(); // movement keys change no buffer content —
                              // the caret must still follow the nvim cursor
            return true;
        } catch (java.io.IOException e) {
            System.err.println(TAG + " nvim_input failed: " + e);
            return false;
        }
    }

    /** C-S-c with no selection: copy the line under the cursor. */
    private void copyCurrentLine() {
        try {
            int off = text.getCaretOffset();
            int line = text.getLineAtOffset(off);
            int len = text.getLine(line).length();
            int start = text.getOffsetAtLine(line);
            text.setSelectionRange(start, line < text.getLineCount() - 1 ? len + 1 : len);
            text.copy();
            text.setSelectionRange(off, 0); // restore the collapsed caret
        } catch (Exception ignored) {
            // offsets raced a doc change — skip this copy
        }
    }

    /** Terminal-style paste: clipboard → nvim_paste (bulk-text path). */
    private void pasteClipboard() {
        var clipboard = new org.eclipse.swt.dnd.Clipboard(display);
        try {
            Object content = clipboard.getContents(
                    org.eclipse.swt.dnd.TextTransfer.getInstance());
            if (!(content instanceof String txt) || txt.isEmpty()) {
                return;
            }
            BufferBinding b = binding;
            NvimSession session = NvimCore.get().sessionIfRunning();
            if (b == null || session == null) {
                return;
            }
            NvimCore.get().executor().execute(() -> {
                try {
                    session.paste(txt);
                    pullNvimCursor();
                } catch (Exception e) {
                    System.err.println(TAG + " paste failed: " + e);
                }
            });
        } finally {
            clipboard.dispose();
        }
    }

    /** JFace content-assist popups are child shells of the editor shell. */
    private boolean completionPopupOpen() {
        Shell editorShell = text.getShell();
        for (Shell s : display.getShells()) {
            if (s.isVisible() && !s.equals(editorShell) && s.getParent() == editorShell
                    && !s.isDisposed()) {
                return true;
            }
        }
        return false;
    }

    /** Identity used by workbench handlers to find the active editor binding. */
    public boolean ownsEditor(Object other) {
        return editor == other;
    }

    /** Called by the workbench completion binding (Ctrl+N/P). */
    public boolean navigateCompletion(boolean next) {
        if (!completionPopupOpen()) {
            return false;
        }
        boolean delivered = deliverCompletionArrow(next ? SWT.ARROW_DOWN : SWT.ARROW_UP);
        if (DEBUG) {
            System.out.println(TAG + " completion " + (next ? "next" : "previous")
                    + " delivered=" + delivered);
        }
        return delivered;
    }

    /**
     * Delivers the same ST.VerifyKey event StyledText creates for a real
     * arrow. CompletionProposalPopup consumes it and moves its own selection.
     * Unlike Display.post(), the physically-held Ctrl modifier cannot leak.
     */
    private boolean deliverCompletionArrow(int keyCode) {
        Event arrow = new Event();
        arrow.widget = text;
        arrow.display = display;
        arrow.keyCode = keyCode;
        arrow.stateMask = 0;
        arrow.doit = true;
        text.notifyListeners(org.eclipse.swt.custom.ST.VerifyKey, arrow);
        return !arrow.doit;
    }

    private void dismissCompletionPopup() {
        Shell editorShell = text.getShell();
        for (Shell s : display.getShells()) {
            if (s.isDisposed() || !s.isVisible() || s.equals(editorShell)) {
                continue;
            }
            // the javadoc/info popup is a GRANDCHILD shell (its parent is the
            // completion shell) — a direct-children check left it alive and
            // it ate the second Esc. Dispose any shell whose parent chain
            // touches the editor shell.
            for (org.eclipse.swt.widgets.Composite p = s; p != null; p = p.getParent()) {
                if (p.equals(editorShell)) {
                    s.dispose(); // ContentAssistant hides itself on shell dispose
                    break;
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // caret + cursor sync
    // ------------------------------------------------------------------

    private void installCaret() {
        // Fake-cursor model adapted from vscode-neovim; SWT implementation:
        // the native caret is hidden while neovim owns editing and the
        // cursor is painted (see blockPainter).
        // The editor's own caret is saved and restored on detach, so the
        // toggled-off editor behaves like stock DBeaver.
        nativeCaret = text.getCaret();
        caret = new Caret(text, SWT.NULL);
        text.setCaret(caret);
        caret.setVisible(false);
    }

    /** The mode indicator lives IN the editor's status line (BRT/en_US row). */
    private void installModeStatusItem() {
        try {
            var bars = editor.getEditorSite().getActionBars();
            if (bars == null) {
                return;
            }
            var mgr = bars.getStatusLineManager();
            mgr.add(new org.eclipse.jface.action.Separator(
                    "dbeaver.nvim.sep")); // division before our group
            modeStatusItem = new org.eclipse.jface.action.StatusLineContributionItem(
                    "dbeaver.nvim.mode", 12); // the width fits "-- INSERT --"
            modeStatusItem.setText(modeText(NvimCore.get().mode()));
            rulerItem = new org.eclipse.jface.action.StatusLineContributionItem(
                    "dbeaver.nvim.ruler", 10);
            rulerItem.setText(" 1:1 ");
            mgr.add(rulerItem);
            bars.updateActionBars();
        } catch (Exception e) {
            System.err.println(TAG + " status line item failed: " + e);
        }
    }

    /** line:col ruler — nvim's pulled cursor position (1-based, vim-style). */
    private void updateRuler() {
        if (rulerItem == null || text.isDisposed()) {
            return;
        }
        long col = Math.max(1, cursorCol + 1);
        rulerItem.setText(" " + cursorRow1 + ":" + col + " ");
    }

    private static String modeText(NvimMode mode) {
        return "-- " + mode + " --";
    }

    private void onModeChanged(NvimMode newMode) {
        if (text.isDisposed()) {
            return;
        }
        if (newMode != NvimMode.INSERT && completionPopupOpen()) {
            dismissCompletionPopup(); // never carry the popup out of insert
        }
        updateCmdlineBar();
        updateStatusLine(newMode);
        updateContextActivation(newMode);
        if (newMode == NvimMode.INSERT) {
            // Do NOT push the old host caret back into nvim: a/A/I/gi/o/c and
            // friends may already have moved it. The poll's fresh cursor wins.
            insertEntryPending = true;
            finishInsertEntry();
        } else {
            pullNvimCursor(); // normal mode: nvim cursor is the truth
        }
    }

    private void onCaretMoved() {
        if (text.isDisposed()) {
            return;
        }
        if (caretFromNvim) {
            caretFromNvim = false;
            return;
        }
        if (applyingFromNvim()) {
            return; // our own doc.replace moved the caret — the position is transient
        }
        boolean userMove = expectUserMove;
        expectUserMove = false;
        // NORMAL mode: ANY non-nvim-originated caret move (mouse clicks,
        // DBeaver's go-to-line dialog, ...) must reach nvim — otherwise the
        // next pull renders the stale position (the "cursor goes back" bug)
        if (NvimCore.get().mode() == NvimMode.INSERT || userMove
                || NvimCore.get().mode() == NvimMode.NORMAL) {
            pushCaretToNvim();
        }
    }

    /**
     * Completes insert entry from the cursor captured by the latest mode poll.
     * Returns false while redraw knows the mode but the poll/document event
     * has not supplied a usable position yet. UI thread.
     */
    private boolean finishInsertEntry() {
        if (!insertEntryPending) {
            return true;
        }
        NvimSession.CursorPosition cur = NvimCore.get().polledInsertCursor();
        BufferBinding b = binding;
        if (cur == null || b == null || text.isDisposed() || detached) {
            return false;
        }
        try {
            var doc = b.document();
            int row = cur.row1() - 1;
            if (row < 0 || row >= doc.getNumberOfLines()) {
                return false; // o/O's buffer event has not landed yet
            }
            int lineLength = doc.getLineInformation(row).getLength();
            if (cur.col() > lineLength) {
                return false; // change/delete event has not landed yet
            }
            int offset = docOffset(b, row, cur.col());
            updateVirtualCursorState(b, row, cur.col(), cur.colAdd(), offset);
            boolean materialize = virtualInsertPending;
            insertEntryPending = false;
            if (materialize) {
                if (!materializeVirtualInsert()) {
                    insertEntryPending = true;
                    return false;
                }
            } else if (text.getCaretOffset() != offset || text.getSelectionCount() != 0) {
                // Nvim is already at cur; only move the host caret, never push
                // it back. Guard the selection event to preserve that ordering.
                caretFromNvim = true;
                text.setSelectionRange(offset, 0);
            }
            return true;
        } catch (org.eclipse.jface.text.BadLocationException e) {
            System.err.println(TAG + " insert-entry caret sync failed: " + e);
            return false;
        }
    }

    /**
     * UI thread, insert entry: turn a beyond-EOL virtual cursor into a real
     * native caret by appending exactly the missing spaces. The document
     * listener pushes that delta before pushCaretToNvim sends the final
     * cursor. If nvim already padded the line, no duplicate text is added.
     *
     * @return true when a virtual position was handled
     */
    private boolean materializeVirtualInsert() {
        if (!virtualInsertPending || nvimCursorColAdd <= 0) {
            return false;
        }
        BufferBinding b = binding;
        if (b == null || text.isDisposed() || detached) {
            return false;
        }
        try {
            var doc = b.document();
            int offset = nvimCursorOffset;
            if (offset < 0 || offset > doc.getLength()) {
                return false;
            }
            int target = offset + nvimCursorColAdd;
            int line = doc.getLineOfOffset(offset);
            var info = doc.getLineInformation(line);
            int lineEnd = info.getOffset() + info.getLength();
            int missing = Math.max(0, target - lineEnd);

            // Clear first: document/selection listeners are re-entrant.
            virtualInsertPending = false;
            nvimCursorColAdd = 0;
            if (missing > 0) {
                doc.replace(lineEnd, 0, " ".repeat(missing));
            }
            int nativeOffset = Math.min(target, doc.getLength());
            text.setSelectionRange(nativeOffset, 0);
            nvimCursorOffset = nativeOffset;
            pushCaretToNvim();
            return true;
        } catch (org.eclipse.jface.text.BadLocationException e) {
            System.err.println(TAG + " virtual insert materialization failed: " + e);
            return false;
        }
    }

    /** INSERT mode / user clicks: DBeaver caret is the truth → nvim. */
    private void pushCaretToNvim() {
        if (text.isDisposed() || detached) {
            return;
        }
        // Widget reads MUST run on the UI thread. When already there, send
        // immediately: asyncExec let Esc overtake the final caret push.
        Runnable push = () -> {
            BufferBinding b = binding;
            NvimSession session = NvimCore.get().sessionIfRunning();
            if (b == null || session == null || text.isDisposed()) {
                return;
            }
            try {
                int offset = text.getCaretOffset();
                int line = b.document().getLineOfOffset(offset);
                int col = offset - b.document().getLineInformation(line).getOffset();
                // nvim_win_set_cursor is 1-based row, 0-based col
                session.callNoThrow("nvim_win_set_cursor", 0L,
                        new Object[] { (long) (line + 1), (long) col });
            } catch (Exception e) {
                System.err.println(TAG + " cursor push failed: " + e);
            }
        };
        if (display.getThread() == Thread.currentThread()) {
            push.run();
        } else {
            env.ui(push);
        }
    }

    /**
     * Maps a click beyond EOL to nvim's real EOL byte column + coladd. The
     * ordinary click has already followed the native path; this is a second,
     * ordered correction only when the active virtualedit mode allows it.
     */
    private void pushVirtualMousePosition(int x) {
        BufferBinding b = binding;
        NvimSession session = NvimCore.get().sessionIfRunning();
        if (b == null || session == null || text.isDisposed()
                || NvimCore.get().mode() == NvimMode.INSERT) {
            return;
        }
        try {
            int offset = text.getCaretOffset();
            int row = b.document().getLineOfOffset(offset);
            var info = b.document().getLineInformation(row);
            int lineLength = info.getLength();
            int desiredCol = Math.max(0, (x + text.getHorizontalPixel())
                    / Math.max(1, charWidth()));
            int colAdd = desiredCol - lineLength;
            if (colAdd <= 0) {
                return;
            }
            NvimCore.get().executor().execute(() -> {
                try {
                    String ve = String.valueOf(session.eval("&virtualedit"));
                    String mode = String.valueOf(session.eval("mode()"));
                    boolean allowed = ve.contains("all")
                            || (ve.contains("block") && mode.contains("\u0016"));
                    if (!allowed) {
                        return;
                    }
                    session.eval("setpos('.', [0, " + (row + 1) + ", "
                            + (lineLength + 1) + ", " + colAdd + "])");
                    pullNvimCursor();
                } catch (Exception e) {
                    System.err.println(TAG + " virtual mouse position failed: " + e);
                }
            });
        } catch (Exception e) {
            System.err.println(TAG + " virtual mouse coordinates failed: " + e);
        }
    }

    /** Runs after every reconcile: keep the cursor honest for the current mode. */
    private void afterSync() {
        syncGridSize(); // the first syncs run before the session existed — retry
        if (NvimCore.get().mode() == NvimMode.INSERT) {
            // A document event may be what makes o/O/change-command cursor
            // offsets valid. This is a no-op once insert entry is complete;
            // delayed reconciles never push an old insert caret back.
            finishInsertEntry();
        } else {
            if (DEBUG) {
                System.out.println(TAG + " afterSync -> pull cursor");
            }
            pullNvimCursor();
        }
    }

    private boolean applyingFromNvim() {
        BufferBinding b = binding;
        return b != null && b.isApplyingFromNvim();
    }

    /** NORMAL/VISUAL mode: nvim cursor is the truth → DBeaver caret (and view). */
    private void pullNvimCursor() {
        if (NvimCore.get().mode() == NvimMode.INSERT) {
            return; // insert mode: the DBeaver caret leads
        }
        NvimSession session = NvimCore.get().sessionIfRunning();
        BufferBinding b = binding;
        if (session == null || b == null || text.isDisposed()) {
            return;
        }
        NvimCore.get().executor().execute(() -> {
            try {
                NvimSession.CursorPosition cur = session.cursorPosition();
                renderNvimCursor(cur.row1(), cur.col(), cur.colAdd());
            } catch (Exception e) {
                System.err.println(TAG + " cursor pull rpc failed: " + e);
            }
        });
    }

    /**
     * Wheel scroll: apply nvim's cursor AND topline as one view. Nvim moves
     * the cursor only when it would otherwise leave the viewport (top while
     * scrolling down, bottom while scrolling up); mirroring both values
     * preserves that behavior exactly instead of independently scrolling SWT.
     */
    private void pullNvimWheelView(NvimSession session) {
        BufferBinding b = binding;
        if (b == null || text.isDisposed() || detached) {
            return;
        }
        NvimCore.get().executor().execute(() -> {
            try {
                NvimSession.CursorPosition cur = session.cursorPosition();
                Object rawView = session.eval("winsaveview()");
                if (!(rawView instanceof java.util.Map<?, ?> view)
                        || !(view.get("topline") instanceof Number top)) {
                    return;
                }
                int topIndex = Math.max(0, top.intValue() - 1);
                env.ui(() -> {
                    if (text.isDisposed() || detached) {
                        return;
                    }
                    ourScroll = true;
                    try {
                        text.setTopIndex(Math.min(topIndex, text.getLineCount() - 1));
                    } finally {
                        ourScroll = false;
                    }
                    // paintCursorAt's showSelection is now a no-op: nvim has
                    // already guaranteed that its cursor is inside this view.
                    renderNvimCursor(cur.row1(), cur.col(), cur.colAdd());
                });
            } catch (Exception e) {
                System.err.println(TAG + " wheel view pull failed: " + e);
            }
        });
    }

    /** UI thread; the editor side is gone. */
    public void detached() {
        detached = true;
    }

    // ------------------------------------------------------------------
    // cmdline / messages overlay (a slim strip over the editor's bottom edge)
    // ------------------------------------------------------------------

    private void installCmdlineBar() {
        var parent = text.getParent();
        cmdlineBar = new org.eclipse.swt.widgets.Label(parent, SWT.LEFT);
        cmdlineBar.setVisible(false);
        cmdlineBar.moveAbove(text);
        // a notch bigger than the code font so the cmdline reads clearly
        var fd = text.getFont().getFontData()[0];
        cmdlineFont = new Font(display, fd.getName(), fd.getHeight() + 2, fd.getStyle());
        cmdlineBar.setFont(cmdlineFont);
        // the cmdline cursor: a painted bar at nvim's getcmdpos() position
        cmdlineBar.addPaintListener(e -> {
            NvimCore core = NvimCore.get();
            if (!core.isCmdlineOpen() || cmdlineCursorPos <= 0) {
                return;
            }
            try {
                // getcmdpos() is 1-based over the TYPED text (no prompt),
                // while cmdlineText includes the ':' — so this index is used
                // as-is (no -1), or the bar lands one char left
                String content = core.cmdlineText();
                int pos = Math.min(cmdlineCursorPos, content.length());
                e.gc.setFont(cmdlineFont);
                var ext = e.gc.stringExtent(" " + content.substring(0, pos));
                var size = cmdlineBar.getSize();
                e.gc.setBackground(display.getSystemColor(SWT.COLOR_WIDGET_FOREGROUND));
                e.gc.fillRectangle(ext.x, 1, 2, size.y - 2);
            } catch (Exception ignored) {
                // content raced a redraw — skip this pass
            }
        });
        parent.addListener(SWT.Resize, parentResizeListener);
        positionCmdlineBar();
    }

    private void positionCmdlineBar() {
        if (cmdlineBar == null || cmdlineBar.isDisposed() || text.isDisposed()) {
            return;
        }
        var parent = text.getParent();
        var size = parent.getSize();
        int h = text.getLineHeight() + 6;
        GC gc = new GC(cmdlineBar);
        try {
            if (cmdlineFont != null) {
                gc.setFont(cmdlineFont);
                h = gc.getFontMetrics().getHeight() + 6;
            }
        } finally {
            gc.dispose();
        }
        cmdlineBar.setBounds(0, size.y - h, size.x, h);
    }

    /**
     * Keeps nvim's window sized to the editor's VISIBLE rows/cols — without
     * this, nvim scrolls its own (100x40) viewport on different lines than
     * the editor shows, and cursor/scroll semantics drift (the j/k/G bugs).
     */
    private void syncGridSize() {
        if (text.isDisposed() || detached) {
            return;
        }
        var area = text.getClientArea();
        // DEGENERATE-SIZE GUARD: at attach time the editor may not be laid
        // out yet (a zero client area) — sending that size pins nvim to a
        // tiny window for the whole session (C-d scrolled ~2 lines; the
        // cursor/scroll semantics went nonsense). Wait for a real layout.
        if (area.width < 100 || area.height < 40) {
            return;
        }
        GC gc = new GC(text);
        try {
            long cols = Math.max(20, area.width / Math.max(1, gc.getFontMetrics().getAverageCharWidth()));
            long rows = Math.max(10, area.height / Math.max(1, text.getLineHeight()));
            if (cols != lastSentCols || rows != lastSentRows) {
                lastSentCols = cols;
                lastSentRows = rows;
                NvimCore.get().executor().execute(() -> {
                    NvimSession s = NvimCore.get().sessionIfRunning();
                    if (s == null) {
                        return;
                    }
                    try {
                        s.tryResizeWindow(cols, rows);
                        if (DEBUG) {
                            System.err.println(TAG + " grid resized to " + cols + "x" + rows
                                    + " text rows");
                        }
                    } catch (Exception e) {
                        System.err.println(TAG + " resize failed: " + e);
                    }
                });
            }
        } finally {
            gc.dispose();
        }
    }

    /** Transient cmdline/messages popup: visible only while relevant. */
    private void updateCmdlineBar() {
        if (cmdlineBar == null || cmdlineBar.isDisposed() || text.isDisposed()) {
            return;
        }
        NvimCore core = NvimCore.get();
        String content = core.cmdlineText(); // cmdline content or last message
        // the mode indicator moved to the status line — the strip shows only
        // the transient stuff (the cmdline itself, real messages)
        boolean modeLine = content.startsWith("--") && content.endsWith("--");
        boolean show = !modeLine && (core.isCmdlineOpen() || !content.isEmpty());
        if (!show) {
            cmdlineBar.setVisible(false);
            return;
        }
        cmdlineBar.setText(" " + content);
        cmdlineBar.setBackground(display.getSystemColor(SWT.COLOR_WIDGET_BACKGROUND));
        cmdlineBar.setForeground(display.getSystemColor(SWT.COLOR_WIDGET_FOREGROUND));
        cmdlineBar.setVisible(true);
        cmdlineBar.moveAbove(text);
        positionCmdlineBar();
        if (core.isCmdlineOpen()) {
            var session = core.sessionIfRunning();
            if (session != null && session.isAlive()) {
                core.executor().execute(() -> {
                    try {
                        Object r = session.call("nvim_eval", "getcmdpos()");
                        long pos = ((Number) r).longValue();
                        env.ui(() -> {
                            if (detached) {
                                return;
                            }
                            cmdlineCursorPos = (int) pos;
                            if (cmdlineBar != null && !cmdlineBar.isDisposed()) {
                                cmdlineBar.redraw();
                            }
                        });
                        // LIVE SEARCH COUNT: nvim draws "/pat [n/m]" on its
                        // own cmdline, but getcmdline() returns just the
                        // pattern — recompute it and enrich our strip
                        try {
                            String ctype = (String) session.eval("getcmdtype()");
                            if (ctype.startsWith("/")) {
                                Object sc = session.eval(
                                        "searchcount(#{maxcount: 100000, recompute: 1})");
                                if (sc instanceof java.util.Map<?, ?> m
                                        && m.get("current") instanceof Number cur
                                        && m.get("total") instanceof Number tot) {
                                    String shown = content + " [" + cur.longValue()
                                            + "/" + tot.longValue() + "]";
                                    env.ui(() -> {
                                        if (detached || cmdlineBar == null
                                                || cmdlineBar.isDisposed()) {
                                            return;
                                        }
                                        cmdlineBar.setText(" /" + shown);
                                        cmdlineBar.redraw();
                                    });
                                }
                            }
                        } catch (Exception ignored) {
                            // searchcount errors when nothing was searched yet
                        }
                    } catch (Exception ex) {
                        // session gone mid-cmdline — ignore
                    }
                });
            }
        } else {
            cmdlineCursorPos = 0;
        }
    }

    // ------------------------------------------------------------------
    // visual selection
    // ------------------------------------------------------------------

    /**
     * Renders nvim's cursor: NORMAL → caret at the cursor; VISUAL →
     * selection between mark 'v' and the cursor with the CARET at the
     * cursor (the active end), kind from the polled raw mode string
     * (v = char, V = line, \u16a0 = block rectangle). An unset mark
     * (lnum 0) falls back to cursor-only rendering — never file-start.
     * Runs on the core executor (rpc) then on the UI thread (render).
     */
    private void renderNvimCursor(int row1, int col, int colAdd) {
        // ALWAYS via the executor: the visual path needs BLOCKING eval RPCs,
        // which must never run on the UI thread (plan/PLAN.md §1)
        NvimCore.get().executor().execute(() -> {
            NvimSession session = NvimCore.get().sessionIfRunning();
            BufferBinding b = binding;
            if (session == null || b == null || text.isDisposed() || detached) {
                return;
            }
            try {
                // A pull queued before i/a/c may complete after the mode
                // change. Insert is host-caret-led; never repaint that stale
                // virtual position over materialization/native typing.
                if (NvimCore.get().mode() == NvimMode.INSERT) {
                    return;
                }
                if (NvimCore.get().mode() != NvimMode.VISUAL) {
                    env.ui(() -> paintCursorAt(b, row1, col, colAdd));
                    return;
                }
                // the KIND must come from mode() AT RENDER TIME: the polled raw
                // string goes stale (the mode_change redraws carry kind-less
                // long names), which rendered line-visual as char-visual
                Object kind = session.eval("mode()");
                Object posV = session.eval("getpos('v')");   // [bufnum, lnum, col(1-based), off]
                Object posDot = session.eval("getpos('.')"); // same tuple, cursor
                if (!(kind instanceof String kindStr)
                        || !(posV instanceof Object[] pv) || !(posDot instanceof Object[] pd)
                        || pv.length < 4 || pd.length < 4
                        || !(pv[1] instanceof Long vRow) || vRow < 1) {
                    env.ui(() -> paintCursorAt(b, row1, col, colAdd)); // mark unset → cursor only
                    return;
                }
                int aRow = ((Number) pv[1]).intValue() - 1;
                int aCol = ((Number) pv[2]).intValue() - 1;
                int aColAdd = ((Number) pv[3]).intValue();
                int cRow = ((Number) pd[1]).intValue() - 1;
                int cCol = ((Number) pd[2]).intValue() - 1;
                int cColAdd = ((Number) pd[3]).intValue();
                env.ui(() -> renderVisual(kindStr, b, aRow, aCol, aColAdd,
                        cRow, cCol, cColAdd));
            } catch (Exception e) {
                System.err.println(TAG + " visual render rpc failed: " + e);
            }
        });
    }

    /** UI thread: renders the three visual kinds; caret at the cursor end. */
    private void renderVisual(String vm, BufferBinding b,
            int aRow, int aCol, int aColAdd, int cRow, int cCol, int cColAdd) {
        if (text.isDisposed() || detached) {
            return;
        }
        try {
            var doc = b.document();
            int startOff = docOffset(b, Math.min(aRow, cRow), aRow <= cRow ? aCol : cCol);
            int endOff = docOffset(b, Math.max(aRow, cRow), aRow <= cRow ? cCol : aCol);
            int caretOff = docOffset(b, cRow, cCol); // the active end
            int startColAdd = aRow <= cRow ? aColAdd : cColAdd;
            int endColAdd = aRow <= cRow ? cColAdd : aColAdd;
            switch (vm.startsWith("V") ? "V" : vm.indexOf("\u0016") >= 0 ? "B" : "v") {
                case "V" -> { // line-wise: full lines including the trailing newline
                    int firstLine = Math.min(aRow, cRow);
                    int lastLine = Math.max(aRow, cRow);
                    startOff = doc.getLineInformation(firstLine).getOffset();
                    var lastInfo = doc.getLineInformation(lastLine);
                    endOff = lastInfo.getOffset() + lastInfo.getLength();
                    if (endOff < doc.getLength()) {
                        endOff += 1;
                    }
                }
                case "B" -> { // block-wise: painted rectangle incl. virtual cells
                    setBlockRegion(startOff, endOff, startColAdd, endColAdd);
                    updateVirtualCursorState(b, cRow, cCol, cColAdd, caretOff);
                    revealCursorLine(caretOff);
                    revealVirtualCursor(caretOff, cColAdd);
                    return;
                }
                default -> { } // char-wise: linear range
            }
            setBlockRegion(-1, -1, 0, 0); // no block overlay
            updateVirtualCursorState(b, cRow, cCol, cColAdd, caretOff);
            // the selection highlight only; the cursor = painted (no caret
            // moves = no collapse, no fights, the o-swap renders naturally)
            caretFromNvim = true;
            text.setSelectionRange(startOff, endOff - startOff);
            revealCursorLine(caretOff);
            revealVirtualCursor(caretOff, cColAdd);
        } catch (org.eclipse.jface.text.BadLocationException e) {
            System.err.println(TAG + " visual render failed: " + e);
        }
    }

    /**
     * Activates/deactivates our keybinding context: ACTIVE in normal/visual
     * (our chord bindings — Ctrl+V etc. — win over the stock DBeaver ones),
     * INACTIVE in insert (the stock bindings apply: Ctrl+V = paste,
     * terminal-style). Vrapper's pattern, minus the dummy-context chain.
     */
    private void updateContextActivation(NvimMode mode) {
        try {
            // the WORKBENCH-level service + global activation (Vrapper's way):
            // site-scoped activations may not participate in the global
            // binding resolution — the chords' bindings never fired
            var window = editor.getSite().getWorkbenchWindow();
            var service = window != null
                    ? window.getService(org.eclipse.ui.contexts.IContextService.class)
                    : null;
            if (service == null) {
                return;
            }
            boolean shouldBeActive = mode != NvimMode.INSERT;
            if (shouldBeActive && contextActivation == null) {
                contextActivation = service.activateContext(
                        "org.dbeaver.nvim.active", null, true);
            } else if (!shouldBeActive && contextActivation != null) {
                service.deactivateContext(contextActivation);
                contextActivation = null;
            }
            if (mode == NvimMode.INSERT && insertContextActivation == null) {
                insertContextActivation = service.activateContext(
                        "org.dbeaver.nvim.insert", null, true);
            } else if (mode != NvimMode.INSERT && insertContextActivation != null) {
                service.deactivateContext(insertContextActivation);
                insertContextActivation = null;
            }
        } catch (Exception e) {
            System.err.println(TAG + " context activation failed: " + e);
        }
    }

    private void deactivateContexts() {
        try {
            var window = editor.getSite().getWorkbenchWindow();
            var service = window != null
                    ? window.getService(org.eclipse.ui.contexts.IContextService.class)
                    : null;
            if (service != null) {
                if (contextActivation != null) {
                    service.deactivateContext(contextActivation);
                    contextActivation = null;
                }
                if (insertContextActivation != null) {
                    service.deactivateContext(insertContextActivation);
                    insertContextActivation = null;
                }
            }
        } catch (Exception e) {
            System.err.println(TAG + " context deactivation failed: " + e);
        }
    }

    /** The mode lives in DBeaver's status bar (next to Writable / Smart Insert). */
    private void updateStatusLine(NvimMode mode) {
        try {
            var bars = editor.getEditorSite().getActionBars();
            if (bars != null) {
                bars.getStatusLineManager().setMessage(switch (mode) {
                    case INSERT -> "-- INSERT --";
                    case VISUAL -> "-- VISUAL --";
                    case CMDLINE -> "-- COMMAND --";
                    case NORMAL -> "-- NORMAL --";
                });
            }
        } catch (Exception e) {
            System.err.println(TAG + " status line update failed: " + e);
        }
    }

    /** Sets the block-visual region, including virtual columns; repaints. */
    private void setBlockRegion(int start, int end, int startColAdd, int endColAdd) {
        blockVisualStart = start;
        blockVisualEnd = end;
        blockVisualStartColAdd = startColAdd;
        blockVisualEndColAdd = endColAdd;
        if (text.isDisposed()) {
            return;
        }
        var size = text.getClientArea();
        text.redraw(0, 0, size.width, size.height, false);
    }

    /**
     * Visual-mode reveal: follows the CURSOR's line (the active end) when it
     * leaves the viewport — line-wise, one correction per key, no
     * oscillation. showSelection() alone can't do this: it reveals the
     * selection's caret end, which for an UPWARD selection is the bottom
     * (the anchor side), so the view stopped following the cursor upward.
     */
    private void revealCursorLine(int caretOff) {
        if (text.isDisposed()) {
            return;
        }
        int curLine = text.getLineAtOffset(caretOff);
        int first = text.getTopIndex();
        int rows = Math.max(1, text.getClientArea().height
                / Math.max(1, text.getLineHeight()));
        if (curLine < first) {
            text.setTopIndex(curLine);                  // upward: the cursor at the top
        } else if (curLine >= first + rows) {
            text.setTopIndex(curLine - rows + 1);       // downward: the cursor at the bottom
        }
        // in view: NOTHING — showSelection() reveals the selection's caret
        // end (the bottom), which dragged the view back down after every
        // cursor-anchored scroll (the user's flicker/"brings it back down")
    }

    /** SWT offsets cannot exceed EOL; paint the virtual suffix explicitly. */
    private org.eclipse.swt.graphics.Point virtualCursorLocation(int offset, int colAdd) {
        var point = text.getLocationAtOffset(offset);
        point.x += Math.max(0, colAdd) * charWidth();
        return point;
    }

    /** Reveals the painted suffix, which showSelection() cannot know about. */
    private void revealVirtualCursor(int offset, int colAdd) {
        if (colAdd <= 0 || text.isDisposed()) {
            return;
        }
        var point = virtualCursorLocation(offset, colAdd);
        int width = text.getClientArea().width;
        int delta = 0;
        if (point.x < 0) {
            delta = point.x;
        } else if (point.x + charWidth() > width) {
            delta = point.x + charWidth() - width;
        }
        if (delta != 0) {
            text.setHorizontalPixel(Math.max(0, text.getHorizontalPixel() + delta));
        }
    }

    private int charWidth() {
        GC gc = new GC(text);
        try {
            return gc.getFontMetrics().getAverageCharWidth();
        } finally {
            gc.dispose();
        }
    }

    private int docOffset(BufferBinding b, int lineIdx, int col)
            throws org.eclipse.jface.text.BadLocationException {
        var doc = b.document();
        lineIdx = Math.min(Math.max(lineIdx, 0), doc.getNumberOfLines() - 1);
        var info = doc.getLineInformation(lineIdx);
        return info.getOffset() + Math.min(col, info.getLength());
    }

    /** Updates real + virtual cursor state; virtualInsertPending is EOL-only. */
    private void updateVirtualCursorState(BufferBinding b, int row, int col,
            int colAdd, int offset) throws org.eclipse.jface.text.BadLocationException {
        var doc = b.document();
        int line = Math.min(Math.max(row, 0), doc.getNumberOfLines() - 1);
        int lineLength = doc.getLineInformation(line).getLength();
        nvimCursorOffset = offset;
        nvimCursorColAdd = Math.max(0, colAdd);
        virtualInsertPending = colAdd > 0 && col >= lineLength;
        cursorRow1 = row + 1;
        cursorCol = col + colAdd;
        updateRuler();
    }

    /** NORMAL mode: the painted cursor moves to nvim's cursor (the native
     * caret stays hidden forever — no collapse, no location fights). */
    private void paintCursorAt(BufferBinding b, int row1, int col, int colAdd) {
        if (text.isDisposed() || detached) {
            return;
        }
        try {
            int offset = docOffset(b, row1 - 1, col);
            updateVirtualCursorState(b, row1 - 1, col, colAdd, offset);
            boolean hadVisual = blockVisualStart != -1;
            blockVisualStart = blockVisualEnd = -1;
            blockVisualStartColAdd = blockVisualEndColAdd = 0;
            // the WIDGET's caret = our cursor: its native scrolling takes
            // over (smooth, no setTopPixel fights); zero-width selection =
            // no collapse risk in normal mode
            ourScroll = true;
            try {
                text.setSelection(offset);
                text.showSelection();
                revealVirtualCursor(offset, colAdd);
            } finally {
                ourScroll = false;
            }
            if (hadVisual) {
                text.redraw(); // drop the block overlay
            }
            text.redraw();
        } catch (org.eclipse.jface.text.BadLocationException e) {
            System.err.println(TAG + " caret place failed: " + e);
        }
    }
}
