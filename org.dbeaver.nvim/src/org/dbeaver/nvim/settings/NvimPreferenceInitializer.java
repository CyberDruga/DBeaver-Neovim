package org.dbeaver.nvim.settings;

import org.eclipse.core.runtime.preferences.AbstractPreferenceInitializer;
import org.eclipse.jface.preference.IPreferenceStore;
import org.dbeaver.nvim.NvimPlugin;

/** Default preference values. */
public class NvimPreferenceInitializer extends AbstractPreferenceInitializer {

    @Override
    public void initializeDefaultPreferences() {
        IPreferenceStore store = NvimPreferences.store();
        store.setDefault(NvimPreferences.NVIM_ENABLED, true);
        store.setDefault(NvimPreferences.NVIM_EXECUTABLE, "nvim");
        store.setDefault(NvimPreferences.NVIM_ARGUMENTS, "");
        // Use the host's normal config by default; --clean is an explicit
        // troubleshooting/isolation opt-in. Existing user choices persist.
        store.setDefault(NvimPreferences.NVIM_CLEAN, false);
        store.setDefault(NvimPreferences.PASSTHROUGH_DEFAULTS, true);
        store.setDefault(NvimPreferences.PASSTHROUGH_EXTRA, "");
    }
}
