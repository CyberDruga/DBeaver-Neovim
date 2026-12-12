package org.dbeaver.nvim.integration;

import org.eclipse.swt.SWT;
import org.eclipse.swt.events.KeyEvent;

/**
 * Translates SWT key events to nvim key notation (:h keycodes). Pure
 * functions, unit-testable without SWT display (tests construct KeyEvent
 * shells — see KeyTranslatorTest).
 *
 * <p>{@code translate} returns the nvim key string to send, or null when the
 * key should pass through to DBeaver untranslated (plain printable characters
 * are returned raw; nvim_input accepts them directly).</p>
 */
public final class KeyTranslator {

    /** Result of a translation: chord id for mapping lookup + nvim keys. */
    public static final class Translated {
        /** normalized chord id, e.g. "C-CR", "C-S-CR", "A-X", "C-Space", "F5" */
        public final String chordId;
        /** nvim key notation to send via nvim_input; null = raw/none */
        public final String nvimKeys;

        public Translated(String chordId, String nvimKeys) {
            this.chordId = chordId;
            this.nvimKeys = nvimKeys;
        }
    }

    private KeyTranslator() {
    }

    /** Passthrough chord ids (DBeaver wins even in normal mode). M5 adds UI editing. */
    public static final java.util.Set<String> DEFAULT_PASSTHROUGH = java.util.Set.of(
            "C-CR", "C-S-CR", // run statement / run script
            "A-x", // execute sql script (alt+x)
            "C-Space", // content assist
            "C-s", "C-z", "C-y", "C-f", "C-/", // save, undo, redo, find, comment
            "F1", "F2", "F3", "F4", "F5", "F6", "F7", "F8", "F9", "F10", "F11", "F12");

    public static boolean isPassthrough(String chordId) {
        return DEFAULT_PASSTHROUGH.contains(chordId);
    }

    /** The built-in set (for the preference defaults). */
    public static java.util.Set<String> defaultPassthrough() {
        return DEFAULT_PASSTHROUGH;
    }

    /** SWT entry point. */
    public static Translated translate(KeyEvent e) {
        return translate(e.character, e.keyCode, e.stateMask);
    }

    /**
     * Pure core: SWT-free so tests can exercise it headlessly.
     * Translates a key (character + keyCode + stateMask); null = pass through.
     */
    public static Translated translate(char cArg, int keyCodeArg, int stateMaskArg) {
        boolean ctrl = (stateMaskArg & SWT.CTRL) != 0 || (keyCodeArg & SWT.CTRL) != 0;
        boolean alt = (stateMaskArg & SWT.ALT) != 0 || (keyCodeArg & SWT.ALT) != 0;
        boolean shift = (stateMaskArg & SWT.SHIFT) != 0 || (keyCodeArg & SWT.SHIFT) != 0;

        int base = keyCodeArg & SWT.KEY_MASK;
        StringBuilder chord = new StringBuilder();
        if (ctrl) {
            chord.append("C-");
        }
        if (alt) {
            chord.append("A-");
        }
        if (shift) {
            chord.append("S-");
        }

        // special (non-character) keys first
        String special = specialName(base);
        if (special != null) {
            String id = chord.toString() + shortName(special);
            return new Translated(id, wrap(special, ctrl, alt, shift, special));
        }

        // character-producing keys
        char c = cArg;
        if (c == 0) {
            return null; // no character and no known special key — pass through
        }
        if (!ctrl && !alt) {
            // plain typing: character already reflects shift/layout — raw
            if (c == '\r' || c == '\n') {
                return new Translated(chord.toString() + "CR", "<CR>");
            }
            if (c == '\t') {
                return new Translated(chord.toString() + "Tab", shift ? "<S-Tab>" : "<Tab>");
            }
            if (c == 0x1b) {
                return new Translated(chord.toString() + "Esc", "<Esc>");
            }
            if (c == '\b') {
                return new Translated(chord.toString() + "BS", "<BS>");
            }
            if (c == 0x7f) {
                return new Translated(chord.toString() + "Del", "<Del>");
            }
            if (c >= 32) {
                return new Translated(chord.toString() + c, String.valueOf(c));
            }
            return null; // other control chars — pass through
        }

        // ctrl and/or alt held: build notation from the base key
        if (base == ' ') {
            return new Translated(chord + "Space", wrap("Space", ctrl, alt, shift, null));
        }
        if (base >= 'a' && base <= 'z') {
            return new Translated(chord.toString() + (char) base, wrap(String.valueOf((char) base), ctrl, alt, shift, null));
        }
        if (base >= 'A' && base <= 'Z') {
            return new Translated(chord.toString() + (char) (base + 32), wrap(String.valueOf((char) (base + 32)), ctrl, alt, shift, null));
        }
        if (base >= '0' && base <= '9') {
            return new Translated(chord.toString() + (char) base, wrap(String.valueOf((char) base), ctrl, alt, shift, null));
        }
        return null; // unmappable — pass through
    }

    private static String specialName(int base) {
        return switch (base) {
            case SWT.ARROW_LEFT -> "Left";
            case SWT.ARROW_RIGHT -> "Right";
            case SWT.ARROW_UP -> "Up";
            case SWT.ARROW_DOWN -> "Down";
            case SWT.HOME -> "Home";
            case SWT.END -> "End";
            case SWT.PAGE_UP -> "PageUp";
            case SWT.PAGE_DOWN -> "PageDown";
            case SWT.INSERT -> "Insert";
            case SWT.DEL -> "Del";
            case SWT.BS -> "BS";
            case SWT.CR, SWT.KEYPAD_CR -> "CR";
            case SWT.TAB -> "Tab";
            case SWT.ESC -> "Esc";
            case SWT.F1 -> "F1";
            case SWT.F2 -> "F2";
            case SWT.F3 -> "F3";
            case SWT.F4 -> "F4";
            case SWT.F5 -> "F5";
            case SWT.F6 -> "F6";
            case SWT.F7 -> "F7";
            case SWT.F8 -> "F8";
            case SWT.F9 -> "F9";
            case SWT.F10 -> "F10";
            case SWT.F11 -> "F11";
            case SWT.F12 -> "F12";
            default -> null;
        };
    }

    private static String shortName(String special) {
        return switch (special) {
            case "CR" -> "CR";
            case "BS" -> "BS";
            case "Del" -> "Del";
            default -> special;
        };
    }

    /** Wraps a key name in <> notation with modifiers, e.g. <C-Left>. */
    private static String wrap(String name, boolean ctrl, boolean alt, boolean shift, String bareRaw) {
        // bareRaw: keys nvim treats specially even unwrapped (Esc etc.)
        if (bareRaw != null && !ctrl && !alt && !shift) {
            return "<" + bareRaw + ">";
        }
        StringBuilder sb = new StringBuilder("<");
        if (ctrl) {
            sb.append("C-");
        }
        if (alt) {
            sb.append("A-");
        }
        if (shift) {
            sb.append("S-");
        }
        sb.append(name).append('>');
        return sb.toString();
    }
}
