package org.dbeaver.nvim.integration;

import org.dbeaver.nvim.NvimPlugin;
import org.dbeaver.nvim.nvim.NvimCore;
import org.dbeaver.nvim.sync.BufferBinding;
import org.dbeaver.nvim.sync.SyncEnv;
import org.eclipse.jface.text.IDocument;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.IPartListener;
import org.eclipse.ui.IWorkbenchPart;
import org.jkiss.dbeaver.ui.ActionUtils;
import org.jkiss.dbeaver.ui.editors.sql.SQLEditor;
import org.jkiss.dbeaver.ui.editors.sql.addins.SQLEditorAddIn;

import java.io.PrintWriter;
import java.util.concurrent.CompletableFuture;

/**
 * Attached by DBeaver to every SQL editor instance. Thin wiring: binds the
 * document (M3), installs the vscode-neovim editor integration (M4), and
 * registers the global command sink for nvim user commands (:DRun etc.).
 * DBeaver's upstream SQLEditorAddIn lifecycle and ActionUtils.runCommand
 * integration points were used as source references (README.md credits).
 */
public class NvimEditorAddIn implements SQLEditorAddIn {

    private static final String TAG = "[DBeaver-Neovim]";

    private SQLEditor editor;
    private Display display;
    private SyncEnv env = SyncEnv.DIRECT;
    private CompletableFuture<BufferBinding> bindingFuture;
    private final CompletableFuture<EditorVimBinding> vimBindingFuture = new CompletableFuture<>();
    private volatile EditorVimBinding vimBinding;
    private volatile boolean commandSinkRegistered = false;

    private final IPartListener partListener = new IPartListener() {
        @Override
        public void partActivated(IWorkbenchPart part) {
            if (part == editor && bindingFuture != null) {
                bindingFuture.thenAccept(b -> {
                    b.activate();
                    ensureVimAttached(b);
                });
            }
        }

        @Override
        public void partOpened(IWorkbenchPart part) {
            partActivated(part); // editor fully created (viewer exists) — attach now
        }

        @Override
        public void partBroughtToTop(IWorkbenchPart part) {
            partActivated(part);
        }

        @Override
        public void partClosed(IWorkbenchPart part) {
        }

        @Override
        public void partDeactivated(IWorkbenchPart part) {
        }
    };

    @Override
    public void init(SQLEditor editor) {
        this.editor = editor;
        System.out.println(TAG + " attached to SQL editor: " + editorTitle(editor));
        display = Display.getCurrent();
        env = display == null ? SyncEnv.DIRECT : display::asyncExec;
        editor.getSite().getPage().addPartListener(partListener);
        registerCommandSink(env);

        IDocument doc = editor.getDocument();
        bindingFuture = NvimCore.get().bind(new NvimCore.IDocumentHolder() {
            @Override
            public IDocument document() {
                return doc;
            }

            @Override
            public String name() {
                return editorTitle(editor);
            }
        }, env).whenComplete((b, err) -> {
            if (err != null) {
                System.err.println(TAG + " binding failed for " + editorTitle(editor)
                        + ": " + err.getMessage());
                return;
            }
            // the viewer may not exist yet (add-in init runs before
            // createPartControl) — the vim wiring waits for it
            ensureVimAttached(b);
        });
    }

    /** UI thread: attach key forwarding + caret once the SourceViewer exists. */
    private void ensureVimAttached(BufferBinding b) {
        env.ui(() -> {
            if (vimBinding != null || editor == null || editor.getViewer() == null) {
                return;
            }
            vimBinding = new EditorVimBinding(editor, env);
            NvimPlugin.register(vimBinding);
            if (org.dbeaver.nvim.settings.NvimPreferences.isNvimEnabled()) {
                vimBinding.attach(b);
            } else {
                System.out.println(TAG + " neovim disabled globally (toolbar toggle) — editor left stock");
            }
            NvimPlugin.syncToggleState(); // the toolbar state matches the pref
            vimBindingFuture.complete(vimBinding);
        });
    }

    /**
     * The nvim→DBeaver command bridge (:DRun, :DBeaverCmd ...) — registered
     * once; commands run in the editor context on the UI thread (see §3.5).
     */
    private void registerCommandSink(SyncEnv env) {
        if (commandSinkRegistered) {
            return;
        }
        commandSinkRegistered = true;
        NvimCore.get().setCommandSink(cmdId -> env.ui(() -> {
            try {
                System.out.println(TAG + " nvim command: " + cmdId);
                // run against the ACTIVE editor's site — a captured first-editor
                // site ran commands in the wrong project context ("Node from
                // another project" errors)
                var window = org.eclipse.ui.PlatformUI.getWorkbench()
                        .getActiveWorkbenchWindow();
                var activeEditor = window != null && window.getActivePage() != null
                        ? window.getActivePage().getActiveEditor()
                        : null;
                var site = activeEditor != null ? activeEditor.getSite() : editor.getSite();
                ActionUtils.runCommand(cmdId, site);
            } catch (Exception e) {
                System.err.println(TAG + " nvim command '" + cmdId + "' failed: " + e);
            }
        }));
    }

    @Override
    public void cleanup(SQLEditor editor) {
        System.out.println(TAG + " detached from SQL editor: " + editorTitle(editor));
        try {
            editor.getSite().getPage().removePartListener(partListener);
        } catch (Exception ignored) {
            // site may already be disposed
        }
        EditorVimBinding vb = vimBinding;
        if (vb != null) {
            vb.detached();
            vb.detach();
            NvimPlugin.unregister(vb);
            vimBinding = null;
        }
        vimBindingFuture.complete(null); // unblock any waiter
        if (bindingFuture != null) {
            bindingFuture.thenAccept(NvimCore.get()::unbind);
            bindingFuture = null;
        }
        editor = null;
        display = null;
    }

    @Override
    public PrintWriter getServerOutputConsumer() {
        return null;
    }

    private static String editorTitle(SQLEditor editor) {
        try {
            return editor.getEditorInput().getName();
        } catch (Exception e) {
            return "<unknown>";
        }
    }
}
