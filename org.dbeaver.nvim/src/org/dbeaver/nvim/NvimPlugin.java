package org.dbeaver.nvim;

import org.osgi.framework.BundleActivator;
import org.osgi.framework.BundleContext;

/**
 * Bundle lifecycle. Kept minimal: everything else lives in feature classes
 * wired through plugin.xml (see plan/PLAN.md §1-2).
 */
public class NvimPlugin implements BundleActivator {

    public static final String PLUGIN_ID = "org.dbeaver.nvim";

    /** Every editor binding alive right now (for the global enable/disable). */
    private static final java.util.Set<org.dbeaver.nvim.integration.EditorVimBinding> LIVE =
            new java.util.concurrent.CopyOnWriteArraySet<>();

    public static void register(org.dbeaver.nvim.integration.EditorVimBinding b) {
        LIVE.add(b);
    }

    public static void unregister(org.dbeaver.nvim.integration.EditorVimBinding b) {
        LIVE.remove(b);
    }

    /** Returns the binding for a workbench editor, or null when unmanaged. */
    public static org.dbeaver.nvim.integration.EditorVimBinding bindingFor(Object editor) {
        for (org.dbeaver.nvim.integration.EditorVimBinding b : LIVE) {
            if (b.ownsEditor(editor)) {
                return b;
            }
        }
        return null;
    }

    /**
     * Vrapper-style master switch: flips the persistent preference, applies
     * it to every open editor (attach/detach the full UI wiring) and syncs
     * the toolbar toggle-button state.
     */
    public static void applyGlobalEnabled(boolean now) {
        org.dbeaver.nvim.settings.NvimPreferences.setEnabled(now);
        for (org.dbeaver.nvim.integration.EditorVimBinding b : LIVE) {
            try {
                b.applyEnabled(now);
            } catch (Exception e) {
                System.err.println("[" + PLUGIN_ID + "] applyEnabled failed: " + e);
            }
        }
        syncToggleState(now);
        System.out.println("[" + PLUGIN_ID + "] neovim editing "
                + (now ? "ENABLED" : "DISABLED") + " (global)");
    }

    /** Pushes the preference to the toolbar toggle button (idempotent). */
    public static void syncToggleState() {
        syncToggleState(org.dbeaver.nvim.settings.NvimPreferences.isNvimEnabled());
    }

    private static void syncToggleState(boolean now) {
        try {
            var workbench = org.eclipse.ui.PlatformUI.getWorkbench();
            var cmds = workbench.getService(org.eclipse.ui.commands.ICommandService.class);
            if (cmds == null) {
                return;
            }
            var state = cmds.getCommand("org.dbeaver.nvim.command.toggle")
                    .getState("org.eclipse.ui.commands.toggleState");
            if (state != null) {
                state.setValue(now);
            }
        } catch (Exception e) {
            // the workbench not up yet — the state syncs on the next toggle
        }
    }

    @Override
    public void start(BundleContext context) {
        org.dbeaver.nvim.nvim.NvimCore.get().configureLaunch(
                org.dbeaver.nvim.settings.NvimPreferences::nvimExecutable,
                org.dbeaver.nvim.settings.NvimPreferences::nvimArguments,
                org.dbeaver.nvim.settings.NvimPreferences::nvimClean);
        System.out.println("[" + PLUGIN_ID + "] bundle started");
    }

    @Override
    public void stop(BundleContext context) {
        org.dbeaver.nvim.nvim.NvimCore.get().shutdown();
        System.out.println("[" + PLUGIN_ID + "] bundle stopped");
    }
}
