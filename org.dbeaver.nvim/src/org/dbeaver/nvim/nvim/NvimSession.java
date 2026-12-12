package org.dbeaver.nvim.nvim;

import org.dbeaver.nvim.rpc.NvimRpc;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Owns one headless Neovim process and the handshake that puts it into the
 * state the integration expects (the "detection contract", plan/PLAN.md §3.2):
 *
 * <ul>
 *   <li>spawned with {@code --clean} (config-less) by default — user config
 *       is an explicit opt-in because the author's config interferes;</li>
 *   <li>{@code DBEAVER_NVIM=1} in the process env;</li>
 *   <li>{@code vim.g.dbeaver = 1} set before user config could load
 *       (documented ui-startup protocol: an embedder may set g: vars before
 *       {@code nvim_ui_attach()});</li>
 *   <li>{@code nvim_ui_attach()} with ext_cmdline/ext_messages;</li>
 *   <li>{@code User DBeaverReady} autocmd fired once ready.</li>
 * </ul>
 */
public final class NvimSession implements AutoCloseable {

    private static final String TAG = "[DBeaver-Neovim]";
    private static final long RPC_TIMEOUT_MS = 10_000;

    private final NvimRpc rpc;
    private final Process process;
    private final long channel;

    /** Cursor position including virtualedit's screen-column displacement. */
    public record CursorPosition(int row1, int col, int colAdd) { }

    /**
     * Spawns and handshakes. Blocking; intended to be called off the UI thread.
     *
     * @param notificationListener receives nvim notifications on the rpc reader thread
     * @param requestHandler       answers blocking requests from nvim on the reader thread
     * @param disconnectListener   called when the process/connection dies
     */
    public NvimSession(String nvimBinary,
                       List<String> extraArgs,
                       NvimRpc.NotificationListener notificationListener,
                       NvimRpc.RequestHandler requestHandler,
                       NvimRpc.DisconnectListener disconnectListener) throws IOException, InterruptedException {
        this(nvimBinary, extraArgs, true, notificationListener, requestHandler, disconnectListener);
    }

    public NvimSession(String nvimBinary,
                       List<String> extraArgs,
                       boolean cleanStart,
                       NvimRpc.NotificationListener notificationListener,
                       NvimRpc.RequestHandler requestHandler,
                       NvimRpc.DisconnectListener disconnectListener) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(launchCommand(nvimBinary, extraArgs, cleanStart));
        pb.environment().put("DBEAVER_NVIM", "1");
        process = pb.start();
        pumpStderr(process);

        rpc = new NvimRpc(process, notificationListener, requestHandler, disconnectListener);

        // --- handshake -----------------------------------------------------
        // 1. api info (also proves the msgpack layer speaks to this nvim)
        Object[] info = (Object[]) rpc.requestResult("nvim_get_api_info", RPC_TIMEOUT_MS);
        this.channel = (Long) info[0];

        // 2. detection contract + host-owns-undo mappings, set BEFORE user
        // config would load (ui_attach resumes startup): user mappings
        // registered later (init.lua) override ours. Host-owned undo is a
        // vscode-neovim design reference; these DBeaver mappings are local.
        rpc.requestResult("nvim_set_var", RPC_TIMEOUT_MS, "dbeaver", 1L);
        rpc.requestResult("nvim_set_var", RPC_TIMEOUT_MS, "dbeaver_channel", this.channel);
        rpc.requestResult("nvim_exec_lua", RPC_TIMEOUT_MS,
                "vim.keymap.set('n', 'u', ':DUndo<CR>', { silent = true, desc = 'DBeaver-Neovim undo' })\n"
                + "vim.keymap.set('n', '<C-r>', ':DRedo<CR>', { silent = true, desc = 'DBeaver-Neovim redo' })",
                new Object[0]);

        // 3. attach as a UI: semantic cmdline/messages events, no grid rendering
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("ext_linegrid", Boolean.TRUE);
        options.put("ext_cmdline", Boolean.TRUE);
        options.put("ext_messages", Boolean.TRUE);
        options.put("rgb", Boolean.TRUE);
        rpc.requestResult("nvim_ui_attach", RPC_TIMEOUT_MS, 100L, 40L, options);

        // 4. announce readiness (no-op when nobody listens — pcall-guarded)
        rpc.requestResult("nvim_exec_lua", RPC_TIMEOUT_MS,
                "pcall(function() vim.api.nvim_exec_autocmds('User', {pattern='DBeaverReady'}) end)",
                new Object[0]);

        System.out.println(TAG + " nvim session ready (channel " + channel
                + ", clean=" + cleanStart + ")");
    }

    private static void pumpStderr(Process process) {
        Thread t = new Thread(() -> {
            try (InputStream err = process.getErrorStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = err.read(buf)) >= 0) {
                    System.err.print(TAG + " nvim-stderr: " + new String(buf, 0, n).trim());
                }
            } catch (IOException ignored) {
                // process gone — fine
            }
        }, "nvim-stderr-pump");
        t.setDaemon(true);
        t.start();
    }

    /** Builds the exact process command; --embed is mandatory, --clean optional. */
    public static List<String> launchCommand(String nvimBinary, List<String> extraArgs,
            boolean cleanStart) {
        Path nvimPath = Path.of(nvimBinary);
        List<String> cmd = new java.util.ArrayList<>();
        cmd.add(Files.isExecutable(nvimPath) ? nvimPath.toString() : "nvim");
        cmd.add("--embed");
        if (cleanStart) {
            cmd.add("--clean");
        }
        if (extraArgs != null) {
            cmd.addAll(extraArgs);
        }
        return cmd;
    }

    /**
     * Splits preference text into process arguments. Whitespace separates
     * arguments; single/double quotes and backslash escapes preserve spaces.
     */
    public static List<String> parseArguments(String input) {
        List<String> out = new java.util.ArrayList<>();
        if (input == null || input.isBlank()) {
            return out;
        }
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean started = false;
        boolean escaped = false;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (escaped) {
                current.append(c);
                escaped = false;
                started = true;
            } else if (c == '\\' && quote != '\'') {
                escaped = true;
                started = true;
            } else if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else {
                    current.append(c);
                }
                started = true;
            } else if (c == '\'' || c == '"') {
                quote = c;
                started = true;
            } else if (Character.isWhitespace(c)) {
                if (started) {
                    out.add(current.toString());
                    current.setLength(0);
                    started = false;
                }
            } else {
                current.append(c);
                started = true;
            }
        }
        if (escaped) {
            current.append('\\');
        }
        if (started) {
            out.add(current.toString());
        }
        return out;
    }

    // ------------------------------------------------------------------
    // API sugar (all blocking; call off the UI thread)
    // ------------------------------------------------------------------

    /** Returns the result of a raw nvim function call. */
    public Object call(String fn, Object... args) throws IOException, InterruptedException {
        return rpc.requestResult(fn, RPC_TIMEOUT_MS, args);
    }

    /**
     * Fire-and-forget request (async future, never blocks the caller).
     * Legal from the UI thread — see plan/PLAN.md §1. Errors are logged.
     */
    /**
     * Fire-and-forget request (async future, never blocks the caller).
     * Legal from the UI thread — see plan/PLAN.md §1. Errors are logged;
     * the future still completes so callers can react.
     */
    public CompletableFuture<Object[]> callAsync(String fn, Object... args) {
        return rpc.request(fn, args).whenComplete((res, err) -> {
            if (err != null) {
                System.err.println(TAG + " nvim call " + fn + " failed: " + err.getMessage());
            } else if (res[0] != null) {
                System.err.println(TAG + " nvim call " + fn + " error: " + rpc.describe(res[0])
                        + " args=" + safeArgs(args));
            }
        });
    }

    public void callNoThrow(String fn, Object... args) {
        callAsync(fn, args);
    }

    private static String safeArgs(Object[] args) {
        StringBuilder sb = new StringBuilder("[");
        for (Object a : args) {
            if (sb.length() > 1) {
                sb.append(", ");
            }
            if (a instanceof List<?> l) {
                sb.append("list(").append(l.size()).append(")");
            } else {
                sb.append(a);
            }
        }
        return sb.append(']').toString();
    }

    public Object getVar(String name) throws IOException, InterruptedException {
        return call("nvim_get_var", name);
    }

    public void setVar(String name, Object value) throws IOException, InterruptedException {
        call("nvim_set_var", name, value);
    }

    public Object execLua(String code, Object[] args) throws IOException, InterruptedException {
        return call("nvim_exec_lua", code, args);
    }

    /** Evaluates a vimscript expression (nvim_eval). */
    public Object eval(String expr) throws IOException, InterruptedException {
        return call("nvim_eval", expr);
    }

    /**
     * Pastes text into the buffer through nvim's paste machinery (bulk-text
     * path, correct undo/register handling). phase -1 = single chunk.
     */
    public void paste(String text) throws IOException, InterruptedException {
        call("nvim_paste", text, Boolean.FALSE, -1L);
    }

    public long createBuf(boolean listed, boolean scratch) throws IOException, InterruptedException {
        return (Long) call("nvim_create_buf", listed, scratch);
    }

    public void bufAttach(long buf, boolean sendBuffer) throws IOException, InterruptedException {
        call("nvim_buf_attach", buf, sendBuffer, Map.of());
    }

    public List<Object> bufGetLines(long buf, long start, long end) throws IOException, InterruptedException {
        // signature: nvim_buf_get_lines(buf, start, end, strict_indexing);
        // the codec decodes msgpack arrays as Object[]
        Object[] arr = (Object[]) call("nvim_buf_get_lines", buf, start, end, Boolean.TRUE);
        List<Object> out = new java.util.ArrayList<>(arr.length);
        for (Object o : arr) {
            out.add(o);
        }
        return out;
    }

    public void bufSetLines(long buf, long start, long end, List<String> lines)
            throws IOException, InterruptedException {
        // signature: nvim_buf_set_lines(buf, start, end, strict_indexing, replacement)
        call("nvim_buf_set_lines", buf, start, end, Boolean.TRUE, lines);
    }

    public void bufDelete(long buf) throws IOException, InterruptedException {
        call("nvim_buf_delete", buf, Map.of());
    }

    public void setCurrentBuf(long buf) throws IOException, InterruptedException {
        call("nvim_set_current_buf", buf);
    }

    /**
     * Reads the cursor without losing virtualedit's coladd. The API byte
     * column stops at the real character/EOL; winsaveview().coladd is the
     * displacement in screen columns from that character (:h getpos()).
     * Blocking: call on the session executor, never the SWT UI thread.
     */
    public CursorPosition cursorPosition() throws IOException, InterruptedException {
        Object[] cur = (Object[]) call("nvim_win_get_cursor", 0L);
        int colAdd = 0;
        if (eval("winsaveview()") instanceof Map<?, ?> view
                && view.get("coladd") instanceof Number n) {
            colAdd = n.intValue();
        }
        return new CursorPosition(((Number) cur[0]).intValue(),
                ((Number) cur[1]).intValue(), colAdd);
    }

    /** Resizes the attached UI grid to the editor's visible rows/cols. */
    public void tryResize(long cols, long rows) throws IOException, InterruptedException {
        call("nvim_ui_try_resize", cols, rows);
    }

    /**
     * Resizes the attached UI so winheight(0) equals the host's visible text
     * rows. UI rows also contain status/tab lines (the default UI needs one
     * more row than the window), so using nvim_ui_try_resize's row count
     * directly makes nvim's top/bottom wheel boundaries one line different
     * from StyledText's. One measured correction covers the user's UI layout.
     */
    public void tryResizeWindow(long cols, long rows) throws IOException, InterruptedException {
        long uiRows = Math.max(2, rows + 1);
        tryResize(cols, uiRows);
        if (eval("winheight(0)") instanceof Number actual && actual.longValue() != rows) {
            tryResize(cols, Math.max(2, uiRows + rows - actual.longValue()));
        }
    }

    /** Sends key sequence to the nvim input queue (fire-and-forget). */
    public void input(String keys) throws IOException {
        rpc.notifyNvim("nvim_input", keys);
    }

    /**
     * Verifies the detection contract from the outside and returns the value
     * of {@code vim.g.dbeaver} (should be 1).
     */
    public Object verifyDetectionContract() throws IOException, InterruptedException {
        return getVar("dbeaver");
    }

    public long channel() {
        return channel;
    }

    public boolean isAlive() {
        return rpc.isAlive();
    }

    @Override
    public void close() {
        rpc.close();
    }

    /** Convenience: wait for the process to exit (used by tests). */
    public boolean awaitExit(long ms) throws InterruptedException {
        return process.waitFor(ms, TimeUnit.MILLISECONDS);
    }
}
