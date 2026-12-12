package org.dbeaver.nvim.rpc;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * msgpack-rpc connection to a Neovim instance over stdio.
 *
 * <p>Threading contract (plan/PLAN.md §1): a single daemon reader thread
 * parses messages and dispatches — responses complete their futures,
 * notifications are handed to {@link NotificationListener} and requests from
 * nvim to {@link RequestHandler} <em>on the reader thread</em>. Listeners and
 * handlers must never touch SWT/UI state directly; the integration layer is
 * responsible for marshaling to the UI thread. Outbound writes are
 * synchronized.</p>
 *
 * <p>Message envelopes follow Neovim's public MessagePack-RPC/API protocol;
 * this client was implemented for this bundle rather than ported from
 * neovim-java or vscode-neovim.</p>
 */
public final class NvimRpc implements Closeable {

    /**
     * Called on the reader thread for nvim notifications (e.g. "redraw").
     */
    public interface NotificationListener {
        void onNotification(String method, Object[] args);
    }

    /**
     * Called on the reader thread when nvim makes a blocking request to us.
     * Return the result value, or throw to report an error back to nvim.
     */
    public interface RequestHandler {
        Object handle(String method, Object[] args) throws Exception;
    }

    /** Called on the reader thread when the connection/process is gone. */
    public interface DisconnectListener {
        void onDisconnect(String reason);
    }

    private static final String TAG = "[DBeaver-Neovim]";
    private static final boolean WIRE_DEBUG = "2".equals(System.getenv("DBEAVER_NVIM_WIRELOG"));

    private final InputStream in;
    private final OutputStream out;
    private final Process process;
    private final NotificationListener notificationListener;
    private final RequestHandler requestHandler;
    private final DisconnectListener disconnectListener;
    private final Object writeLock = new Object();
    private final AtomicLong nextMsgId = new AtomicLong(1);
    private final Map<Long, CompletableFuture<Object[]>> pending = new ConcurrentHashMap<>();
    private final Thread readerThread;
    private volatile boolean closed;

    public NvimRpc(Process process,
                   NotificationListener notificationListener,
                   RequestHandler requestHandler,
                   DisconnectListener disconnectListener) {
        this.process = process;
        boolean wireLog = "1".equals(System.getenv("DBEAVER_NVIM_WIRELOG"));
        this.in = new BufferedInputStream(
                wireLog ? new WireTap(process.getInputStream()) : process.getInputStream(), 1 << 16);
        this.out = new BufferedOutputStream(process.getOutputStream(), 1 << 16);
        this.notificationListener = notificationListener;
        this.requestHandler = requestHandler;
        this.disconnectListener = disconnectListener;

        readerThread = new Thread(this::readerLoop, "nvim-rpc-reader");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    private void readerLoop() {
        String reason;
        try {
            long msgNum = 0;
            while (!closed) {
                Object msg = MsgPack.read(in);
                if (WIRE_DEBUG) {
                    System.err.println(TAG + " MSG#" + (msgNum++) + " parsed: "
                            + (msg instanceof Object[] p ? "type=" + p[0]
                                    + (p.length > 1 ? " id/m=" + p[1] : "") : msg));
                }
                if (!(msg instanceof Object[] parts) || parts.length < 3) {
                    System.err.println(TAG + " malformed rpc message: " + java.util.Arrays.toString(msg instanceof Object[] p ? p : new Object[] { msg }));
                    continue;
                }
                try {
                    switch ((int) (long) (Long) parts[0]) {
                        case 0 -> { // request FROM nvim: [0, id, method, args]
                            long id = (Long) parts[1];
                            String method = (String) parts[2];
                            Object[] args = (Object[]) parts[3];
                            replyToNvim(id, method, args);
                        }
                        case 1 -> { // response: [1, id, error, result]
                            long id = (Long) parts[1];
                            CompletableFuture<Object[]> f = pending.remove(id);
                            if (f != null) {
                                f.complete(new Object[] { parts[2], parts[3] });
                            } else {
                                System.err.println(TAG + " response for unknown id " + id);
                            }
                        }
                        case 2 -> { // notification: [2, method, args]
                            String method = (String) parts[1];
                            Object[] args = (Object[]) parts[2];
                            if (notificationListener != null) {
                                notificationListener.onNotification(method, args);
                            }
                        }
                        default -> System.err.println(TAG + " unknown rpc type: " + parts[0]);
                    }
                } catch (RuntimeException e) {
                    // a listener/handler bug must never kill the reader loop
                    System.err.println(TAG + " dispatch error (reader survives): " + e);
                }
            }
            reason = "closed";
        } catch (IOException e) {
            reason = closed ? "closed" : ("io error: " + e.getMessage());
        } catch (RuntimeException e) {
            reason = "decode error: " + e;
        }
        if (!closed && disconnectListener != null) {
            disconnectListener.onDisconnect(reason);
        }
        // fail all in-flight requests
        for (CompletableFuture<Object[]> f : pending.values()) {
            f.completeExceptionally(new IOException("nvim connection lost (" + reason + ")"));
        }
        pending.clear();
    }

    private void replyToNvim(long id, String method, Object[] args) {
        Object result = null;
        String error = null;
        if (requestHandler != null) {
            try {
                result = requestHandler.handle(method, args);
            } catch (Throwable t) {
                error = t.getMessage() != null ? t.getMessage() : t.toString();
                System.err.println(TAG + " error handling nvim request '" + method + "': " + t);
            }
        } else {
            error = "client does not accept requests";
        }
        try {
            synchronized (writeLock) {
                MsgPack.writeArrayHeader(out, 4);
                MsgPack.write(out, 1L);
                MsgPack.write(out, id);
                MsgPack.write(out, error);
                MsgPack.write(out, result);
                out.flush();
            }
        } catch (IOException e) {
            System.err.println(TAG + " failed to send rpc reply: " + e);
        }
    }

    /**
     * Sends a request and returns a future of {@code [error, result]}.
     * The future completes on the reader thread.
     */
    public CompletableFuture<Object[]> request(String method, Object... args) {
        CompletableFuture<Object[]> f = new CompletableFuture<>();
        long id = nextMsgId.getAndIncrement();
        pending.put(id, f);
        try {
            synchronized (writeLock) {
                MsgPack.writeArrayHeader(out, 4);
                MsgPack.write(out, 0L);
                MsgPack.write(out, id);
                MsgPack.write(out, method);
                MsgPack.write(out, args);
                out.flush();
            }
        } catch (IOException e) {
            pending.remove(id);
            f.completeExceptionally(e);
        }
        return f;
    }

    /**
     * Blocking request; returns the result value or throws with the nvim error.
     */
    public Object requestResult(String method, long timeoutMs, Object... args)
            throws IOException, InterruptedException {
        try {
            Object[] errRes = request(method, args).get(timeoutMs, TimeUnit.MILLISECONDS);
            if (errRes[0] != null) {
                throw new IOException("nvim error from " + method + ": " + describe(errRes[0]));
            }
            return errRes[1];
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException("nvim request " + method + " failed", e);
        }
    }

    /** Renders nvim error payloads ([type, message] arrays, strings, ...) readably. */
    public String describe(Object o) {
        if (o instanceof Object[] arr) {
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < arr.length; i++) {
                if (i > 0) {
                    sb.append("; ");
                }
                sb.append(describe(arr[i]));
            }
            return sb.append(']').toString();
        }
        return String.valueOf(o);
    }

    public void notifyNvim(String method, Object... args) throws IOException {
        synchronized (writeLock) {
            MsgPack.writeArrayHeader(out, 3);
            MsgPack.write(out, 2L);
            MsgPack.write(out, method);
            MsgPack.write(out, args);
            out.flush();
        }
    }

    public boolean isAlive() {
        return !closed && process.isAlive();
    }

    /** Hexdumps the wire stream to stderr as it is read; DBEAVER_NVIM_WIRELOG=1. */
    private static final class WireTap extends java.io.FilterInputStream {
        private final StringBuilder line = new StringBuilder();

        WireTap(InputStream src) {
            super(src);
        }

        private void tap(byte b) {
            line.append(String.format("%02x ", b));
            if (line.length() >= 64) {
                System.err.println(TAG + " WIRE: " + line);
                line.setLength(0);
            }
        }

        @Override
        public int read() throws IOException {
            int v = super.read();
            if (v >= 0) {
                tap((byte) v);
            }
            return v;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            for (int i = 0; i < n; i++) {
                tap(b[off + i]);
            }
            return n;
        }

        @Override
        public void close() throws IOException {
            if (line.length() > 0) {
                System.err.println(TAG + " WIRE: " + line);
            }
            super.close();
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        process.destroy();
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }
}
