package org.dbeaver.nvim.nvim;

/**
 * Coarse nvim mode, aggregated from mode_change redraw events.
 * Drives key-forwarding policy (only NORMAL/VISUAL forward keys) and caret
 * rendering (block in NORMAL/VISUAL, thin in INSERT).
 */
public enum NvimMode {
    NORMAL,
    INSERT,
    VISUAL,
    CMDLINE;

    /**
     * Maps BOTH vocabularies from Neovim's :h mode()/ui-events references:
     * mode_change EVENTS use long names ("insert", "visual",
     * "cmdline_normal", ...), while nvim_get_mode().mode returns short
     * mode() codes ("i", "n", "v", "V", "c", "no", "R", ...).
     */
    public static NvimMode fromNvim(String mode) {
        if (mode == null || mode.isEmpty()) {
            return NORMAL;
        }
        switch (mode) {
            case "i", "ic", "ix", "R", "Rc", "Rx": // insert & replace (typing) modes
                return INSERT;
            case "v", "V", "\u16a0", "\u0016": // visual / V-line / ^V-block
                return VISUAL;
            case "c", "cv", "ce", "cr": // cmdline family
                return CMDLINE;
            default:
                break;
        }
        if (mode.startsWith("insert") || mode.startsWith("replace")) {
            return INSERT;
        }
        if (mode.indexOf('\u0016') >= 0 || mode.startsWith("visual") || mode.startsWith("select")) {
            return VISUAL;
        }
        if (mode.startsWith("cmdline")) {
            return CMDLINE;
        }
        return NORMAL; // normal, operator-pending ("no*"), prompt*, term*, ...
    }
}
