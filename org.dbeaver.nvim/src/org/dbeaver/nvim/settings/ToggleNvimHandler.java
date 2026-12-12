package org.dbeaver.nvim.settings;

import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.commands.ExecutionException;
import org.eclipse.core.commands.Command;
import org.eclipse.core.commands.State;
import org.dbeaver.nvim.NvimPlugin;

/**
 * Global master switch inspired by Vrapper's toolbar toggle (UX/behavior
 * reference only). Flips the workbench toggle-state, then applies it
 * globally: every open SQL editor is attached/detached and the preference
 * is persisted. The implementation uses Eclipse command toggleState.
 */
public class ToggleNvimHandler extends AbstractHandler {

    @Override
    public Object execute(ExecutionEvent event) throws ExecutionException {
        boolean now;
        try {
            Command cmd = event.getCommand();
            State st = cmd.getState("org.eclipse.ui.commands.toggleState");
            if (st != null) {
                now = !((Boolean) st.getValue());
                st.setValue(now);
            } else {
                now = !NvimPreferences.isNvimEnabled(); // state not registered
            }
        } catch (Exception e) {
            now = !NvimPreferences.isNvimEnabled();
            System.err.println("[DBeaver-Neovim] toggle-state error: " + e);
        }
        System.out.println("[DBeaver-Neovim] toolbar toggle -> "
                + (now ? "ENABLED" : "DISABLED"));
        NvimPlugin.applyGlobalEnabled(now);
        return null;
    }
}
