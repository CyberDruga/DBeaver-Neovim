package org.dbeaver.nvim.tests;

import org.dbeaver.nvim.integration.KeyTranslator;
import org.eclipse.swt.SWT;

/**
 * KeyTranslator unit tests (headless — KeyEvent is a plain data object).
 * Run by test.sh. Exit code 0 = pass.
 */
public final class KeyTranslatorTest {

    private static final String TAG = "[KeyTranslatorTest]";
    private static int failures;

    public static void main(String[] args) {
        // plain typing: raw character, chord reflects it
        check(key('d', 0, 0).nvimKeys.equals("d"), "plain letter");
        check(key('D', 0, SWT.SHIFT).nvimKeys.equals("D"), "shift letter = raw char");
        check(key('1', 0, 0).nvimKeys.equals("1"), "digit");
        check(key(';', 0, 0).nvimKeys.equals(";"), "punctuation");

        // ctrl chords
        expect(key('d', 'd' | SWT.CTRL, SWT.CTRL).nvimKeys, "<C-d>", "ctrl+d");
        expect(key('d', 'd' | SWT.CTRL, SWT.CTRL).chordId, "C-d", "ctrl+d chord");
        expect(key('d', 'd' | SWT.CTRL | SWT.SHIFT, SWT.CTRL | SWT.SHIFT).nvimKeys, "<C-S-d>", "ctrl+shift+d");
        expect(key(' ', ' ' | SWT.CTRL, SWT.CTRL).nvimKeys, "<C-Space>", "ctrl+space");
        expect(key(' ', ' ' | SWT.CTRL, SWT.CTRL).chordId, "C-Space", "ctrl+space chord");
        expect(key('x', 'x' | SWT.ALT, SWT.ALT).nvimKeys, "<A-x>", "alt+x");
        expect(key('x', 'x' | SWT.ALT, SWT.ALT).chordId, "A-x", "alt+x chord");

        // specials
        expect(key('\0', SWT.ESC, 0).nvimKeys, "<Esc>", "esc");
        expect(key('\r', SWT.CR, 0).nvimKeys, "<CR>", "enter");
        expect(key('\r', SWT.CR | SWT.CTRL, SWT.CTRL).chordId, "C-CR", "ctrl+enter chord");
        expect(key('\r', SWT.CR | SWT.CTRL | SWT.SHIFT, SWT.CTRL | SWT.SHIFT).chordId, "C-S-CR",
                "ctrl+shift+enter chord");
        expect(key('\t', SWT.TAB | SWT.SHIFT, SWT.SHIFT).nvimKeys, "<S-Tab>", "shift+tab");
        expect(key('\0', SWT.ARROW_LEFT | SWT.CTRL, SWT.CTRL).nvimKeys, "<C-Left>", "ctrl+left");
        expect(key('\0', SWT.F5, 0).chordId, "F5", "f5 chord");

        // passthrough defaults
        check(KeyTranslator.isPassthrough("C-CR"), "C-CR passthrough");
        check(KeyTranslator.isPassthrough("C-S-CR"), "C-S-CR passthrough");
        check(KeyTranslator.isPassthrough("A-x"), "A-x passthrough");
        check(KeyTranslator.isPassthrough("C-Space"), "C-Space passthrough");
        check(!KeyTranslator.isPassthrough("C-d"), "C-d NOT passthrough (nvim scroll)");
        check(!KeyTranslator.isPassthrough("d"), "plain d NOT passthrough");

        System.out.println(TAG + " " + (failures == 0 ? "PASS" : failures + " FAILURES"));
        if (failures > 0) {
            System.exit(1);
        }
        System.exit(0);
    }

    private static KeyTranslator.Translated key(char character, int keyCode, int stateMask) {
        return KeyTranslator.translate(character, keyCode, stateMask);
    }

    private static void expect(String got, String want, String what) {
        if (!want.equals(got)) {
            failures++;
            System.err.println(TAG + " FAIL: " + what + " — want=" + want + " got=" + got);
        }
    }

    private static void check(boolean cond, String what) {
        if (!cond) {
            failures++;
            System.err.println(TAG + " FAIL: " + what);
        }
    }
}
