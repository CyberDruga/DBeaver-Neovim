package org.dbeaver.nvim.sync;

/**
 * Marshaling environment for sync code. The editor integration supplies a
 * SWT implementation (Display.asyncExec); tests use DIRECT. See the
 * threading rules in plan/PLAN.md §1: everything that touches the document
 * or listeners must run on the UI thread.
 */
public interface SyncEnv {

    void ui(Runnable r);

    SyncEnv DIRECT = Runnable::run;
}
