package org.dbeaver.nvim.nvim;

import org.dbeaver.nvim.rpc.NvimRpc;
import org.dbeaver.nvim.sync.BufferBinding;
import org.dbeaver.nvim.sync.SyncEnv;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Shared single-session owner: buffer-event dispatcher (M3), mode/cmdline
 * state demuxed from redraw events, and the nvim→DBeaver command bridge (M4).
 *
 * <p>Threading (plan/PLAN.md §1): the rpc reader thread only routes;
 * {@code modeListener} callbacks run on the reader thread too (the caret
 * manager marshals itself); the {@code commandSink} marshals to the UI
 * thread in the integration layer.</p>
 *
 * <p>Provenance: redraw/event shapes implement Neovim's :h ui-events and
 * API documentation; the host-command bridge follows the general
 * vscode-neovim host-integration model with DBeaver-specific commands.</p>
 */
public final class NvimCore {

    private static final String TAG = "[DBeaver-Neovim]";
    private static final boolean DEBUG_EVENTS = "1".equals(System.getenv("DBEAVER_NVIM_DEBUG"));

    private static final NvimCore INSTANCE = new NvimCore();

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "dbeaver-nvim-core");
        t.setDaemon(true);
        return t;
    });

    private volatile NvimSession session;
    private volatile CompletableFuture<NvimSession> sessionFuture;
    private volatile java.util.function.Supplier<String> executableSupplier = () -> "nvim";
    private volatile java.util.function.Supplier<java.util.List<String>> argumentsSupplier = List::of;
    private volatile java.util.function.BooleanSupplier cleanSupplier = () -> true;
    private final Map<Long, BufferBinding> bindingsByBuf = new ConcurrentHashMap<>();
    /** the binding of the ACTIVE editor — the hook routes to it */
    private volatile BufferBinding activeBinding;
    private final CopyOnWriteArrayList<Consumer<NvimMode>> modeListeners = new CopyOnWriteArrayList<>();

    private volatile NvimMode mode = NvimMode.NORMAL;
    private volatile String rawMode = "n";
    /** Cursor read in the SAME poll as rawMode, before listeners are fired. */
    private volatile NvimSession.CursorPosition polledCursor =
            new NvimSession.CursorPosition(1, 0, 0);
    private volatile String polledRawMode = "n";
    private volatile boolean cmdlineOpen = false;
    private volatile String cmdlineText = "";
    private volatile String messageText = "";
    private final CopyOnWriteArrayList<Runnable> cmdlineListeners = new CopyOnWriteArrayList<>();
    /** set by the integration layer; runs on the reader thread */
    private volatile Consumer<String> commandSink = cmd -> { };
    /** runs after every mode poll (key forwards) — cursor re-sync hook */
    private volatile Runnable keysForwardedHook = () -> { };

    /** DBeaver commands exposed to nvim as user commands (:DRun, :DRunScript, ...). */
    private static final Map<String, String> NVIM_USER_COMMANDS = Map.of(
            "DRun", "org.jkiss.dbeaver.ui.editors.sql.run.statement",
            "DRunScript", "org.jkiss.dbeaver.ui.editors.sql.run.script",
            "DSave", "org.eclipse.ui.file.save",
            "DClose", "org.eclipse.ui.file.close",
            "DUndo", "org.eclipse.ui.edit.undo",
            "DRedo", "org.eclipse.ui.edit.redo");

    private final java.util.List<Object[]> pendingRedrawBatches = new java.util.ArrayList<>();

    private final NvimRpc.NotificationListener notificationConsumer = (method, args) -> {
        if (DEBUG_EVENTS) {
            System.out.println(TAG + " NOTIF " + method);
        }
        // reader thread: route only, never touch UI state directly (plan §1)
        if ("nvim_buf_lines_event".equals(method)) {
            if (args.length >= 5 && args[0] instanceof Long bufId) {
                BufferBinding binding = bindingsByBuf.get(bufId);
                if (binding != null) {
                    binding.onLinesEvent(args);
                }
            }
            return;
        }
        if ("dbeaver:cmd".equals(method)) {
            // nvim user command bridge (:DRun etc. — rpcnotify, non-blocking)
            if (args.length >= 1 && args[0] instanceof String cmdId) {
                commandSink.accept(cmdId);
            }
            return;
        }
        if ("redraw".equals(method) && args.length >= 1 && args[0] instanceof Object[] batch) {
            // Batch = array of event groups: group = [name, params, params, ...]
            // (same-kind events are coalesced: one name, 1..n param sets;
            // verified on the wire, :h ui-events).
            for (Object g : batch) {
                if (!(g instanceof Object[] ev) || ev.length < 1 || !(ev[0] instanceof String evName)) {
                    continue;
                }
                for (int i = 1; i < ev.length; i++) {
                    if (!(ev[i] instanceof Object[] p)) {
                        continue;
                    }
                    if (DEBUG_EVENTS) {
                        System.out.println(TAG + " redraw event: " + evName
                                + " params=" + java.util.Arrays.toString(p));
                    }
                    switch (evName) {
                        case "mode_change" -> {
                            // [mode, modeStyle]
                            if (p.length >= 1) {
                                setMode(NvimMode.fromNvim(String.valueOf(p[0])));
                            }
                        }
                        case "cmdline_show" -> {
                            // [content(=[text,hl] chunks), pos, firstc, prompt, indent, level]
                            cmdlineOpen = true;
                            cmdlineText = (p.length >= 3 ? String.valueOf(p[2]) : "") + chunks(p.length >= 1 ? p[0] : null);
                            fireCmdline();
                        }
                        case "cmdline_hide" -> {
                            cmdlineOpen = false;
                            cmdlineText = "";
                            fireCmdline();
                        }
                        case "msg_show" -> {
                            // [kind, content, append, ...] — show latest message
                            cmdlineText = chunks(p.length >= 2 ? p[1] : null);
                            fireCmdline();
                        }
                        default -> { /* grid events etc. — not rendered */ }
                    }
                }
            }
            return;
        }
        if (DEBUG_EVENTS) {
            System.out.println(TAG + " nvim notification: " + method);
        }
    };

    NvimCore() {
    }

    public static NvimCore get() {
        return INSTANCE;
    }

    /** Bundle-side launch configuration; used by the NEXT session only. */
    public void configureLaunch(java.util.function.Supplier<String> executable,
            java.util.function.Supplier<java.util.List<String>> arguments,
            java.util.function.BooleanSupplier clean) {
        this.executableSupplier = executable;
        this.argumentsSupplier = arguments;
        this.cleanSupplier = clean;
    }

    /** Starts the shared session once, asynchronously. Safe from the UI thread. */
    public synchronized CompletableFuture<NvimSession> ensureStarted() {
        if (sessionFuture == null) {
            sessionFuture = CompletableFuture.supplyAsync(() -> {
                try {
                    NvimSession s = new NvimSession(
                            executableSupplier.get(), argumentsSupplier.get(), cleanSupplier.getAsBoolean(),
                            notificationConsumer,
                            (method, args) -> null, // we accept no requests from nvim (bridge uses rpcnotify)
                            reason -> {
                                System.out.println(TAG + " nvim disconnected: " + reason);
                                session = null;
                                bindingsByBuf.clear();
                                cmdlineOpen = false;
                                setMode(NvimMode.NORMAL);
                            });
                    session = s;
                    Object v = s.verifyDetectionContract();
                    registerNvimCommandBridge(s);
                    System.out.println(TAG + " detection contract verified: vim.g.dbeaver = " + v);
                    return s;
                } catch (Exception e) {
                    sessionFuture = null;
                    System.err.println(TAG + " failed to start nvim session: " + e);
                    throw new IllegalStateException("nvim session failed to start", e);
                }
            }, executor);
        }
        return sessionFuture;
    }

    /**
     * Registers the editor-command bridge inside nvim (:DRun, :DRunScript,
     * :DSave, :DClose, :DBeaverCmd). Each command rpcnotify's us on
     * 'dbeaver:cmd' with the DBeaver command id (see PLAN.md §3.5).
     */
    private void registerNvimCommandBridge(NvimSession s) throws Exception {
        // read the channel INSIDE the callback (vim.g is definitely set by call time)
        StringBuilder lua = new StringBuilder();
        for (Map.Entry<String, String> e : NVIM_USER_COMMANDS.entrySet()) {
            lua.append("vim.api.nvim_create_user_command('").append(e.getKey())
                    .append("', function() vim.rpcnotify(vim.g.dbeaver_channel, 'dbeaver:cmd', '")
                    .append(e.getValue()).append("') end, { desc = 'DBeaver-Neovim' })\n");
        }
        lua.append("vim.api.nvim_create_user_command('DBeaverCmd', function(o) ")
                .append("vim.rpcnotify(vim.g.dbeaver_channel, 'dbeaver:cmd', o.args) end, { nargs = 1, desc = 'DBeaver-Neovim' })\n");
        s.execLua(lua.toString(), new Object[0]);
        System.out.println(TAG + " editor command bridge registered ("
                + NVIM_USER_COMMANDS.size() + " commands + :DBeaverCmd)");
    }

    private void processRedrawBatch(Object[] batch) {
        // Batch = array of event groups: group = [name, params, params, ...]
        // (same-kind events are coalesced: one name, 1..n param sets;
        // verified on the wire, :h ui-events).
        for (Object g : batch) {
            if (!(g instanceof Object[] ev) || ev.length < 1 || !(ev[0] instanceof String evName)) {
                continue;
            }
            for (int i = 1; i < ev.length; i++) {
                if (!(ev[i] instanceof Object[] p)) {
                    continue;
                }
                if (DEBUG_EVENTS) {
                    System.out.println(TAG + " redraw event: " + evName
                            + " params=" + java.util.Arrays.toString(p));
                }
                switch (evName) {
                    case "mode_change" -> {
                        // long name, kind-less ("visual") — the precise kind
                        // arrives via the poll; do not touch rawMode here
                        if (p.length >= 1) {
                            setMode(NvimMode.fromNvim(String.valueOf(p[0])), null);
                        }
                    }
                    case "cmdline_show" -> {
                        cmdlineOpen = true;
                        cmdlineText = (p.length >= 3 ? String.valueOf(p[2]) : "") + chunks(p.length >= 1 ? p[0] : null);
                        fireCmdline();
                    }
                    case "cmdline_hide" -> {
                        cmdlineOpen = false;
                        cmdlineText = "";
                        fireCmdline();
                    }
                    case "msg_show" -> {
                        cmdlineText = chunks(p.length >= 2 ? p[1] : null);
                        fireCmdline();
                    }
                    default -> { /* grid events etc. — not rendered */ }
                }
            }
        }
    }

    private void setMode(NvimMode newMode) {
        setMode(newMode, null); // redraw events: kind-less — keep the last raw
    }

    private void setMode(NvimMode newMode, String raw) {
        NvimMode old = mode;
        mode = newMode;
        rawMode = raw == null || raw.isEmpty() ? rawMode : raw;
        if (old != newMode) {
            if (DEBUG_EVENTS) {
                System.out.println(TAG + " mode: " + old + " -> " + newMode);
            }
            for (Consumer<NvimMode> l : modeListeners) {
                l.accept(newMode);
            }
        }
    }

    public NvimMode mode() {
        return mode;
    }

    /** The raw nvim mode string (short codes: n/i/v/V/\u16a0/c/...). */
    public String rawMode() {
        return rawMode;
    }

    /**
     * Fresh insert cursor from the latest mode poll, or null when the latest
     * polled mode was not insert. Redraw-only mode events cannot manufacture
     * a fresh value, so callers must wait for the poll rather than use a stale
     * normal-mode caret.
     */
    public NvimSession.CursorPosition polledInsertCursor() {
        return NvimMode.fromNvim(polledRawMode) == NvimMode.INSERT
                ? polledCursor : null;
    }

    /**
     * Polls nvim_get_mode (api-fast, non-deferred) and updates mode +
     * cmdline state. Runs on the core executor. Polling (not the
     * mode_change redraw event) is the primary mode source for now —
     * see plan/RESEARCH.md (redraw delivery stall, open question).
     */
    public void pollMode() {
        NvimSession s = session;
        if (s == null || !s.isAlive()) {
            return;
        }
        executor.execute(() -> {
            try {
                // let queued (async) input settle before reading the mode
                Thread.sleep(20);
                Object raw = s.call("nvim_get_mode");
                if (raw instanceof java.util.Map<?, ?> m) {
                    String modeStr = String.valueOf(m.get("mode"));
                    boolean wasOpen = cmdlineOpen;
                    cmdlineOpen = NvimMode.fromNvim(modeStr) == NvimMode.CMDLINE;
                    if (cmdlineOpen) {
                        // poll the cmdline content (getcmdline() is valid while
                        // cmdline mode is active) — more reliable than the
                        // cmdline_show redraw event
                        Object type = s.eval("getcmdtype()");
                        Object line = s.eval("getcmdline()");
                        cmdlineText = String.valueOf(type) + String.valueOf(line);
                    } else if (wasOpen) {
                        cmdlineText = "";
                    }
                    // Cache the cursor BEFORE mode listeners/afterSync run:
                    // insert entry must hand off this exact position, not the
                    // host's stale normal-mode caret (a/A/I/gi/o/c/...).
                    polledCursor = s.cursorPosition();
                    polledRawMode = modeStr;
                    setMode(NvimMode.fromNvim(modeStr), modeStr);
                    keysForwardedHook.run(); // cursor re-sync after forwarded keys
                    if (cmdlineOpen || wasOpen) {
                        fireCmdline();
                    }
                }
            } catch (Exception e) {
                System.err.println(TAG + " mode poll failed: " + e);
            }
        });
    }

    public boolean isCmdlineOpen() {
        return cmdlineOpen;
    }

    private static String chunks(Object content) {
        // content = array of [text, hl] chunks → plain text
        if (!(content instanceof Object[] arr)) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Object chunk : arr) {
            if (chunk instanceof Object[] pair && pair.length >= 1) {
                sb.append(pair[0]);
            }
        }
        return sb.toString();
    }

    private void fireCmdline() {
        for (Runnable r : cmdlineListeners) {
            r.run(); // reader thread; listeners marshal themselves
        }
    }

    public String cmdlineText() {
        return cmdlineText;
    }

    public void addCmdlineListener(Runnable l) {
        cmdlineListeners.add(l);
    }

    public void removeCmdlineListener(Runnable l) {
        cmdlineListeners.remove(l);
    }

    public void addModeListener(Consumer<NvimMode> l) {
        modeListeners.add(l);
    }

    public void removeModeListener(Consumer<NvimMode> l) {
        modeListeners.remove(l);
    }

    public void setCommandSink(Consumer<String> sink) {
        this.commandSink = sink;
    }

    public void setKeysForwardedHook(Runnable hook) {
        this.keysForwardedHook = hook;
    }

    /** Called by bindings on activation: the hook re-syncs the ACTIVE editor. */
    public void setActiveBinding(BufferBinding binding) {
        this.activeBinding = binding;
        keysForwardedHook = () -> {
            BufferBinding b = activeBinding;
            if (b != null) {
                b.runAfterSync();
            }
        };
    }

    /** Runs a DBeaver command through the registered sink (nvim-side commands + intercepts). */
    public void runDbeaverCommand(String commandId) {
        commandSink.accept(commandId);
    }

    /**
     * Binds a document to a new nvim buffer (async). {@code env} supplies
     * UI-thread marshaling for the document side.
     */
    public CompletableFuture<BufferBinding> bind(IDocumentHolder holder, SyncEnv env) {
        return ensureStarted().thenCompose(s ->
                BufferBinding.create(s, holder.document(), holder.name(), env, executor)
        ).thenApply(binding -> {
            bindingsByBuf.put(binding.bufId(), binding);
            binding.activateListener();
            return binding;
        });
    }

    /** Marker for the thing being bound: a document plus a display name. */
    public interface IDocumentHolder {
        org.eclipse.jface.text.IDocument document();

        String name();
    }

    public void unbind(BufferBinding binding) {
        if (binding != null) {
            bindingsByBuf.remove(binding.bufId());
            binding.dispose();
        }
    }

    public NvimSession sessionIfRunning() {
        return session;
    }

    public ExecutorService executor() {
        return executor;
    }

    public void shutdown() {
        executor.shutdownNow();
        NvimSession s = session;
        if (s != null) {
            s.close();
            session = null;
        }
        bindingsByBuf.clear();
    }
}
