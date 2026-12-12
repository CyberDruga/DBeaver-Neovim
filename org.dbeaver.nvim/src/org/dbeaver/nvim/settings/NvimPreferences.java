package org.dbeaver.nvim.settings;

import org.eclipse.core.runtime.preferences.InstanceScope;
import org.eclipse.jface.preference.IPreferenceStore;
import org.eclipse.ui.preferences.ScopedPreferenceStore;
import org.dbeaver.nvim.NvimPlugin;

/**
 * Plugin preferences (M5). The Vrapper-style mapping-table UI grows here:
 * for now — the enable toggle, the passthrough defaults switch, and extra
 * passthrough chords (one per line).
 */
public final class NvimPreferences {

    public static final String NVIM_ENABLED = "nvimEnabled";
    public static final String NVIM_EXECUTABLE = "nvimExecutable";
    public static final String NVIM_ARGUMENTS = "nvimArguments";
    public static final String NVIM_CLEAN = "nvimClean";
    public static final String PASSTHROUGH_DEFAULTS = "passthroughDefaults";
    public static final String PASSTHROUGH_EXTRA = "passthroughExtra";

    private NvimPreferences() {
    }

    public static IPreferenceStore store() {
        return new ScopedPreferenceStore(InstanceScope.INSTANCE, NvimPlugin.PLUGIN_ID);
    }

    /** Master switch: set + persist (the toolbar toggle button funnels here). */
    public static void setEnabled(boolean now) {
        var store = store();
        store.setValue(NVIM_ENABLED, now);
        if (store instanceof ScopedPreferenceStore sc) {
            try {
                sc.save();
            } catch (Exception e) {
                System.err.println("[DBeaver-Neovim] pref save failed: " + e);
            }
        }
    }

    public static boolean isNvimEnabled() {
        return store().getBoolean(NVIM_ENABLED);
    }

    /** Executable path/name for the next session; blank falls back to PATH. */
    public static String nvimExecutable() {
        String value = store().getString(NVIM_EXECUTABLE).trim();
        return value.isEmpty() ? "nvim" : value;
    }

    /** Extra arguments for the next session, after --embed and optional --clean. */
    public static java.util.List<String> nvimArguments() {
        return org.dbeaver.nvim.nvim.NvimSession.parseArguments(
                store().getString(NVIM_ARGUMENTS));
    }

    /** Whether the next session starts with factory-default --clean. */
    public static boolean nvimClean() {
        return store().getBoolean(NVIM_CLEAN);
    }

    /** Effective passthrough decision (defaults + user extras). */
    public static boolean isPassthrough(String chordId) {
        IPreferenceStore store = store();
        if (store.getBoolean(PASSTHROUGH_DEFAULTS) && KeyTranslatorDefaults.contains(chordId)) {
            return true;
        }
        for (String chord : store.getString(PASSTHROUGH_EXTRA).split("[\\s,]+")) {
            if (chord.equals(chordId)) {
                return true;
            }
        }
        return false;
    }
}
