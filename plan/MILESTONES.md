# Milestones — living checklist

Mark checkboxes as work completes. Acceptance criteria are the definition of
done; every milestone ends with something runnable through the flake harness
(`mvn package && nix run .#` where applicable).

## M1a — Nix injection harness (no plugin code)

- [x] `flake.nix` with inputs pinned to the author's nixpkgs (dbeaver-bin 26.2.0)
- [x] `dbeaverWithPlugins { dbeaver, plugins, jvmArgs }` derivation:
      tree copy → jar injection → `bundles.info` append → wrapper
- [x] Dummy OSGi bundle (hand-written MANIFEST + logging Activator),
      compiled with plain javac/jdk in a derivation
- [x] devShell (jdk21, maven, nvim)
- [x] Acceptance (historical M1a): the injection build succeeded;
      `bundles.info` contained the dummy line and the tree contained the
      dummy jar (the current dbeaver-nvim output uses the real plugin)
- [x] Bonus acceptance (historical M1a): `./result/bin/dbeaver -consoleLog` on the author's
      desktop shows `[DBeaver-Neovim] dummy bundle STARTED - injection works`
      as the first log line; DBeaver UI comes up functional

## M1b — Plugin skeleton (depends on M1a)

- [x] Tycho build + target platform pointing at `https://dbeaver.io/update/ce/latest/`
      (+ `download.eclipse.org/releases/latest` for platform bundles; build ee
      JavaSE-25, our BREE 21 — see CHANGELOG 2026-12-11 M1b)
- [x] Bundle `org.dbeaver.nvim` with `SQLEditorAddIn` extension that logs on
      every SQL editor attach
- [x] Flake consumes the plugin jar; initially via impure Maven-jar injection,
      now via a pure JDK 21 build against dbeaver-bin's own API jars (see
      CHANGELOG 2026-12-12 pure package)
- [x] Acceptance: `./dbeaver-dev.sh` boots DBeaver; `-consoleLog` shows
      `[org.dbeaver.nvim] bundle started` and
      `[DBeaver-Neovim] attached to SQL editor: Script.sql` when the workspace
      auto-opens a SQL console

## M2 — Nvim core

- [x] msgpack codec (nvim subset incl. ext semantics: vim.NIL + handle
      types 0/1/2) + RPC client, unit-tested (`tests/`, run via `test.sh`)
- [x] Process lifecycle: spawn `nvim --embed --clean`, handshake
      (`nvim_get_api_info` → `nvim_set_var('dbeaver', 1)` → `nvim_ui_attach`
      with `ext_cmdline` + `ext_messages`)
- [x] Detection contract implemented (`vim.g.dbeaver`, `DBEAVER_NVIM=1`,
      `User DBeaverReady` via pcall-guarded exec_lua)
- [x] Headless integration test: handshake, buffer round-trip,
      `nvim_buf_lines_event`, `nvim_input` pipeline, cmdline externalization
      (spawns real nvim; runs via `nix develop -c ./test.sh`)
- [x] Verified live inside DBeaver: add-in starts the shared session,
      contract verified, redraw notifications flow

## M3 — Buffer sync engine

- [x] Document → nvim sync + nvim → document sync — implemented as **state
      reconciliation** (line-diff applied to the lagging side; trigger tells
      which side is source of truth), replacing delta translation after two
      coordinate-system bugs (see CHANGELOG 2026-12-11 M3)
- [x] Echo suppression by construction: reconciles of echoed events are
      no-ops; verified by tests incl. a delete-once regression
- [x] One nvim buffer per SQL editor; activation switching
      (`nvim_set_current_buf` via part listener); `nvim_buf_delete` cleanup
- [x] Acceptance: BufferSyncTest (headless, real nvim + org.eclipse.text
      Document): initial push, doc→nvim insert/mid-line/delete, nvim→doc
      edit, echo suppression, delete-once, two bindings + switching, dispose
- [x] Live: DBeaver binds 'Script.sql' (66 lines) to nvim buffer 2

## M4 — Editor integration

- [x] Verify-key listener (prepended on viewer) with SWT→nvim key
      translation (KeyTranslator — unit-tested headlessly)
- [x] Mode tracking — POLL-based (`nvim_get_mode`, api-fast) because
      mode_change redraw delivery proved unreliable (see RESEARCH); custom
      caret block(thin in insert) installed on the StyledText
- [x] Mapping table with default passthroughs (KeyTranslator
      DEFAULT_PASSTHROUGH: `C-CR`, `C-S-CR`, `A-x`, `C-Space`, `C-s`, `C-z`,
      `C-y`, `C-f`, `C-/`, F1-F12)
- [x] Single-Esc fix implemented (popup-aware Esc in insert mode; two-stage
      behavior setting deferred to M5 preference page)
- [x] Editor commands bridge: `:DRun`, `:DRunScript`, `:DSave`, `:DClose`,
      `:DBeaverCmd <id>` via rpcnotify → command sink → `ActionUtils
      .runCommand` on the UI thread (tested headlessly in NvimCoreTest)
- [x] Live DBeaver: `key forwarding active for 'Script.sql' (mode NORMAL)`
- [x] USER CONFIRMED (live): movements work, leaving insert works,
      delete-once works ("it works better")
- [x] M5.1 batch (user's second live-test list) implemented — see
      CHANGELOG 2026-12-11 M5.1: caret-follows-selection (multi-line,
      active end), block-leave fix (setSelectionRange does NOT exit block
      mode — explicit setBlockSelection(false) everywhere), visual kinds via
      the polled raw mode string, mode indicator in DBeaver's STATUS LINE
      (IStatusLineManager), cmdline/messages as a transient popup,
      `:s` verified end-to-end in SwtVisualTest, desync hardening
      (activation resync + mismatch detector + echo-tick guard)
- [x] USER CONFIRMED: commands interact with the text (`:s` works)
- [x] M5.2 (third live-test round): forwarding moved to a Display filter
      (Ctrl+V reaches nvim — the workbench binding no longer eats it);
      visual caret-collapse fixed (setCaretOffset proven to collapse
      multi-line selections); mode → status line; cmdline = transient popup
- [x] M5.6: **the desync root cause fixed** (dd: the deletion splice added
      a trailing delimiter → lines were emptied not deleted = the D-behavior
      + the desync) + the self-healing shadow (buffer verified against a
      shadow mirror after every event; divergence heals doc-from-buffer +
      logs loudly) + regressions for both
- [x] M5.7 (round 6): `:q` no-op; line-model normalization (the trailing
      newline off-by-one reproduced + fixed); grid resize synced to the
      editor's visible area (the j/k/G drift)
- [ ] USER CONFIRMATION round 5: no desyncs; dd/ciw sane; j/k/G scroll in
      lockstep with the editor; :q does nothing; :w saves

## M5 — Visual + cmdline + messages + mapping UI

- [x] Visual selection rendering (mark `'v'` + cursor →
      `setSelectionRange`, ordered; rendered from the same cursor pull
      as the caret)
- [x] Virtualedit normal/all + Visual Block block/all cursor coordinates
      (coladd), virtual clicks, and beyond-EOL space materialization on insert
      entry; arbitrary virtual movement during native insert is out of scope
- [x] Cmdline/messages strip at the editor's bottom edge (cmdline_show/
      msg_show demuxed to text; hidden on cmdline_hide) — NOTE: depends on
      redraw delivery (see the stall open-question in RESEARCH.md)
- [x] `:w`/`:q` via the command bridge (`:DSave`/`:DClose` map to
      org.eclipse.ui.file.save/close; `:w`/`:q` NOT remapped — vim's own
      :w writes an nvim buffer, DBeaver-side save is `:DSave`)
- [x] Mapping UI v1: preference page "Neovim" (enable toggle, passthrough
      defaults on/off, extra passthrough chords) + `org.dbeaver.nvim
      .command.toggle` handler
- [x] Preference page v1 (nvim path/args/`--clean` + esc_closes_popup_only
      deferred: current behavior = Esc always leaves insert, popup
      dismissed in the same press)
- [ ] Vrapper-style FULL mapping table (key capture, mode column, JSON
      import/export) + editor context menu — deferred to M5.5 (post-review)
- [x] Acceptance (automated): all 6 test classes pass; live run: forwarding
      active, mode tracking works
- [ ] USER CONFIRMATION (interactive): visual selection visible, cmdline
      visible while typing :, mode strip always visible, single-press u

## M6 — Packaging & docs

- [x] Pure flake package builds/injects the real plugin, resolves the host's
      Neovim/configuration from PATH, and installs the normal DBeaver desktop
      launcher/icons
- [x] Flake acceptance: `nix build .#dbeaver-nvim` succeeds and
      `result/bin/dbeaver --help` starts/stops org.dbeaver.nvim
- [ ] p2 feature + update site (non-Nix users)
- [ ] README: AI-built disclaimer, install (flake + p2), plugin-taming
      recipe, Lua/command API reference, troubleshooting
- [ ] Edge cases: large buffers (delta-only sync), read-only editors
      (`:w` errors), nvim crash → graceful degrade, DBeaver shutdown cleanup
- [ ] Acceptance: fresh install works from flake and from update site

## M7 — Post-v1: float overlay renderer

- [ ] `ext_multigrid` float grids → SWT overlay canvas over the SQL editor
      (position from `win_float_pos`, cells + 24-bit colors, mouse via
      `nvim_input_mouse`)
- [ ] Covers telescope / which-key / nvim-notify / hover floats
- [ ] Not covered: window-replacing views (`:help`, quickfix, `:terminal`)
