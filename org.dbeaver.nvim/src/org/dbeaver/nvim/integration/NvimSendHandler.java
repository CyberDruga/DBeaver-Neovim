package org.dbeaver.nvim.integration;

import org.dbeaver.nvim.nvim.NvimCore;
import org.dbeaver.nvim.nvim.NvimMode;
import org.dbeaver.nvim.nvim.NvimSession;
import org.jkiss.dbeaver.ui.ActionUtils;
import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.commands.ExecutionException;


/**
 * The binding-backed key forwarding (the vscode-neovim package.json
 * equivalent): bound chords (Ctrl+V, Ctrl+D, ...) are dispatched here by
 * the workbench BEFORE the default DBeaver bindings, because our bindings
 * live in the more-specific SQL-editor context. The parameter is the nvim
 * key notation to forward.
 *
 * In INSERT mode this handler defers to the native DBeaver behavior for the
 * bound action (e.g. Ctrl+V = paste, terminal-style).
 *
 * <p>The parameterized send command is the vscode-neovim package.json
 * analog; the Eclipse catch-all command + activated context arrangement is
 * adapted from Vrapper's plugin.xml/VrapperPlugin. This handler body is a
 * DBeaver-specific implementation, not a port of either project.</p>
 */
public class NvimSendHandler extends AbstractHandler {

    /** Chords with registered bindings — the Display filter lets them through. */
    public static final java.util.Set<String> BOUND_CHORDS =
            java.util.Set.of("C-v", "C-d", "C-u", "C-a", "C-x");

    @Override
    public Object execute(ExecutionEvent event) throws ExecutionException {
        String keys = event.getParameter("keys");
        System.out.println("[DBeaver-Neovim] binding fired: send " + keys
                + " (mode " + NvimCore.get().mode() + ")");
        if (keys == null || keys.isEmpty()) {
            return null;
        }
        NvimCore core = NvimCore.get();
        NvimSession session = core.sessionIfRunning();

        if (!org.dbeaver.nvim.settings.NvimPreferences.isNvimEnabled()
                || session == null || !session.isAlive()
                || core.mode() == NvimMode.INSERT) {
            // Insert-mode Ctrl+N/P are workbench-bound because DBeaver's
            // Print/New bindings would otherwise consume them before our
            // Display filter. With completion open, translate to Down/Up.
            if (core.mode() == NvimMode.INSERT
                    && ("<C-n>".equals(keys) || "<C-p>".equals(keys))) {
                var active = org.eclipse.ui.handlers.HandlerUtil.getActiveEditor(event);
                var binding = org.dbeaver.nvim.NvimPlugin.bindingFor(active);
                if (binding != null && binding.navigateCompletion("<C-n>".equals(keys))) {
                    return null;
                }
            }
            // insert mode (or disabled): run the native DBeaver behavior for
            // this chord (e.g. Ctrl+V = paste, terminal-style)
            String nativeCmd = nativeCommandFor(keys);
            if (nativeCmd != null) {
                ActionUtils.runCommand(nativeCmd, org.eclipse.ui.PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage().getActiveEditor().getSite());
            }
            return null;
        }
        try {
            session.input(keys);
            core.pollMode(); // its completion re-syncs the cursor (the hook)
        } catch (Exception e) {
            System.err.println("[DBeaver-Neovim] send '" + keys + "' failed: " + e);
        }
        return null;
    }

    private String nativeCommandFor(String keys) {
        return switch (keys) {
            case "<C-v>" -> "org.eclipse.ui.edit.paste";
            case "<C-a>" -> "org.eclipse.ui.edit.selectAll"; // insert-mode C-a = select all (terminal-style)
            case "<C-n>" -> "org.eclipse.ui.newWizard";
            case "<C-p>" -> "org.eclipse.ui.file.print";
            default -> null;
        };
    }
}
