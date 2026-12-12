package org.dbeaver.nvim.settings;

/** The built-in passthrough chord set (kept separate from prefs access). */
final class KeyTranslatorDefaults {

    private KeyTranslatorDefaults() {
    }

    static boolean contains(String chordId) {
        return KeyTranslatorHolder.DEFAULTS.contains(chordId);
    }

    private static final class KeyTranslatorHolder {
        private static final java.util.Set<String> DEFAULTS = java.util.Set.of(
                "C-CR", "C-S-CR", "A-x", "C-Space", "C-s", "C-z", "C-y", "C-f", "C-/",
                "F1", "F2", "F3", "F4", "F5", "F6", "F7", "F8", "F9", "F10", "F11", "F12");
    }
}
