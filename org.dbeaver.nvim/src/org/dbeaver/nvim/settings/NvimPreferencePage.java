package org.dbeaver.nvim.settings;

import org.eclipse.jface.preference.BooleanFieldEditor;
import org.eclipse.jface.preference.FieldEditorPreferencePage;
import org.eclipse.jface.preference.StringFieldEditor;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.widgets.Label;
import org.eclipse.ui.IWorkbench;
import org.eclipse.ui.IWorkbenchPreferencePage;

/**
 * Settings page (M5 v1): enable/disable neovim editing, passthrough
 * defaults on/off, extra passthrough chords (space-separated). The planned
 * full mapping-table UX is Vrapper-inspired (plan/PLAN.md §3.1); this page
 * itself is ordinary JFace FieldEditorPreferencePage implementation.
 */
public class NvimPreferencePage extends FieldEditorPreferencePage implements IWorkbenchPreferencePage {

    public NvimPreferencePage() {
        super(FieldEditorPreferencePage.GRID);
        setPreferenceStore(NvimPreferences.store());
    }

    @Override
    public void init(IWorkbench workbench) {
    }

    @Override
    protected void createFieldEditors() {
        addField(new BooleanFieldEditor(
                NvimPreferences.NVIM_ENABLED,
                "Enable &neovim editing in SQL editors",
                getFieldEditorParent()));
        addField(new StringFieldEditor(
                NvimPreferences.NVIM_EXECUTABLE,
                "Neovim e&xecutable (name or absolute path):",
                getFieldEditorParent()));
        addField(new BooleanFieldEditor(
                NvimPreferences.NVIM_CLEAN,
                "Start with --&clean (skip user config, plugins, and shada)",
                getFieldEditorParent()));

        var arguments = new StringFieldEditor(
                NvimPreferences.NVIM_ARGUMENTS,
                "Extra Neovim &arguments (space-separated):",
                getFieldEditorParent());
        arguments.setEmptyStringAllowed(true);
        addField(arguments);

        var launchHint = new Label(getFieldEditorParent(), SWT.WRAP);
        launchHint.setText("--embed is always added first; --clean is optional above.\n"
                + "Without --clean, your host's init.lua, plugins, and shada load.\n"
                + "Single/double quotes and backslash escapes are supported. Applies\n"
                + "to a NEW session: restart DBeaver after changing these values.");
        var launchGd = new GridData(SWT.FILL, SWT.TOP, true, false);
        launchGd.widthHint = 500;
        launchHint.setLayoutData(launchGd);

        addField(new BooleanFieldEditor(
                NvimPreferences.PASSTHROUGH_DEFAULTS,
                "Built-in &DBeaver shortcuts keep working (Ctrl+Enter, Ctrl+S, ...)",
                getFieldEditorParent()));

        var extra = new StringFieldEditor(
                NvimPreferences.PASSTHROUGH_EXTRA,
                "Extra passthrough &chords (space-separated):",
                getFieldEditorParent());
        extra.setEmptyStringAllowed(true);
        addField(extra);

        var hint = new Label(getFieldEditorParent(), SWT.WRAP);
        hint.setText("Chords use SWT names: C- = Ctrl, A- = Alt, S- = Shift, CR = Enter.\n"
                + "Example: 'C-k C-S-p'. Everything not listed here goes to neovim\n"
                + "in normal/visual mode. Insert mode always types natively.");
        var gd = new GridData(SWT.FILL, SWT.TOP, true, false);
        gd.widthHint = 500;
        hint.setLayoutData(gd);
    }
}
