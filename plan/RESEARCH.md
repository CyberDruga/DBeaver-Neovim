# Research notes — verified facts

Everything below was verified during planning (Dec 2026). Keep this file as
the reference for *why* the plan is shaped the way it is. Append new findings
(dated) as implementation discovers them.

## DBeaver internals (dbeaver/dbeaver@devel, Dec 2026)

- DBeaver is Eclipse RCP/OSGi: Java 21+ (product targets `JavaSE-21`, product
  vmArgs say `-Dosgi.requiredJavaVersion=25` — the CE 26.x product needs a
  recent JDK; nixpkgs dbeaver-bin uses openjdk21), SWT/JFace UI, Maven+Tycho
  build, bundles under `plugins/`, OSGi deps from P2 repos.
- SQL editor chain: `SQLEditor` → `SQLEditorBase` → `BaseTextEditor` →
  `AbstractDecoratedTextEditor`. Viewer is `SQLEditorSourceViewer` (extends
  `ProjectionViewer`), wrapped in `SQLEditorControl` (`FillLayout` composite).
  Paths:
  - `plugins/org.jkiss.dbeaver.ui.editors.sql/src/org/jkiss/dbeaver/ui/editors/sql/SQLEditor.java`
  - `.../SQLEditorBase.java`, `.../SQLEditorSourceViewer.java`, `.../SQLEditorControl.java`
  - `plugins/org.jkiss.dbeaver.ui.editors.base/src/org/jkiss/dbeaver/ui/editors/text/BaseTextEditor.java`
- Document access: `editor.getDocumentProvider().getDocument(input)` or
  `getSourceViewer().getDocument()`; listen via `IDocument.addDocumentListener`.
  (DBeaver's own auto-save hooks `StyledText.addModifyListener` — document
  listeners are the cleaner API.)
- `SQLEditorListener` is a query-lifecycle listener, not text changes.
- Official hook for external plugins: extension point
  `org.jkiss.dbeaver.sql.editorAddIns` (schema in
  `plugins/org.jkiss.dbeaver.ui.editors.sql/schema/`), implementing
  `org.jkiss.dbeaver.ui.editors.sql.addins.SQLEditorAddIn`
  (`init(SQLEditor)`, `cleanup(SQLEditor)`).
- Key interception precedent: `SQLEditor` itself uses
  `textWidget.addVerifyKeyListener` (inline suggestions);
  `SQLEditorBase` prepends `SQLSymbolInserter` via viewer extension.
  `SQLEditorSourceViewer` overrides `prepend/append/removeVerifyKeyListener`.
- Keybinding: no DBeaver-specific scheme; contexts
  `org.jkiss.dbeaver.ui.editors.sql` (+ `.script`, `.script.focused`).
- Run-query command IDs (in `SQLEditorCommands.java`):
  - `org.jkiss.dbeaver.ui.editors.sql.run.statement` — Ctrl+Enter
  - `org.jkiss.dbeaver.ui.editors.sql.run.script` — Alt+X
  - also `...run.statementNew`, `...run.scriptNew`, `...run.explain`,
    `...cancel.query`
  - invoke via `org.jkiss.dbeaver.ui.ActionUtils.runCommand(...)`
- Installing into released DBeaver CE: p2 only (Help → Install New Software,
  or `dbeaver -application org.eclipse.equinox.p2.director ...`). Dropping
  jars into `plugins/` or `dropins/` is silently ignored because the product
  sets `org.eclipse.update.configurator` `autoStart="false"` (verified in
  `product/community/DBeaver.product`: "simpleconfigurator conflicts with
  update.configurator"). The bundle list lives in
  `configuration/org.eclipse.equinox.simpleconfigurator/bundles.info`.
- DBeaver P2 repos:
  - `https://dbeaver.io/update/ce/latest/` — full CE repo (contains
    `org.jkiss.dbeaver.*` bundles; usable as Tycho target platform)
  - `https://repo.dbeaver.net/p2/ce/latest/` — third-party deps only
    (jsqlparser, guava, shaded bundles; no dbeaver core)
  - `https://p2.dev.dbeaver.com/eclipse-repo/` — Eclipse platform deps for
    dev environment

## Neovim embedding

- UI protocol (`:h ui-protocol`): embedders start `nvim --embed`; startup
  pauses before user config so the client can set `g:` vars before
  `init.lua` runs; then `nvim_ui_attach()` with options
  (`ext_cmdline`, `ext_messages`, `ext_linegrid`, `ext_multigrid`,
  `ext_popupmenu`, `rgb`, ...). Redraw events arrive as `redraw`
  notifications; `flush` marks commit points.
- vscode-neovim model (the chosen architecture): nvim is the editing engine;
  host editor renders. Normal-mode keys → `nvim_input`; insert mode handled
  natively by the host with buffer deltas synced both directions; cursor,
  mode, cmdline, messages handled via semantic events. Floating windows
  (telescope etc.) are NOT supported by vscode-neovim — known limitation.
- `neovim-java` (codeberg.org/neovim-java/neovim-java) exists (msgpack-rpc,
  RxJava-based) — rejected for OSGi bundling complexity; vendored thin codec
  chosen instead.

## Nix packaging (verified Dec 2026)

- nixpkgs `eclipses.eclipseWithPlugins { eclipse, plugins, jvmArgs }` builds
  Eclipse-with-plugins by dropping plugin derivations into `dropins/` —
  works because Eclipse keeps update.configurator enabled. Helpers:
  `buildEclipsePlugin` (feature+plugin jars), `buildEclipseUpdateSite`
  (`pkgs/applications/editors/eclipse/plugins.nix`).
- nixpkgs `dbeaver-bin` (`pkgs/by-name/db/dbeaver-bin/package.nix`, 26.2.0 in
  nixpkgs-unstable as of Dec 2026): CE tarball unpacked to
  `$out/opt/dbeaver`, wrapper `bin/dbeaver` with openjdk21 + GTK libs.
  Linux tarball: `dbeaver-ce-<version>-linux-x86_64.tar.gz` (no bundled JRE).
  Comment in nixpkgs: DBeaver itself is not feasible to package from source
  (PR #311888).
- DBeaver CE product (`product/community/DBeaver.product`):
  `org.eclipse.equinox.simpleconfigurator` autostart level 1;
  `org.eclipse.update.configurator` autostart **false**. → plugin injection
  via `bundles.info` append, not dropins.
- `bundles.info` line format:
  `symbolicName,version,path,startLevel,autoStart` where path is relative to
  the install root (or an absolute file: URL).
- NixOS Discourse thread "DBeaver with plugins" (Feb 2025) asks for exactly
  this (`eclipseWithPlugins` for DBeaver) — unanswered; no existing solution
  found.
- Author's environment (Dec 2026): NixOS 26.05 (Yarara), nix 2.34.9,
  dbeaver-bin 26.2.0, nvim 0.13 nightly, GUI available (Wayland + X11).

## Open questions / to verify during implementation

- [x] **Key interception precedence (M5.8)**: widget-level listeners (even
      prepended verify listeners + Display filters) NEVER see chords that
      the workbench binds — the binding dispatch runs first and consumes
      them. The Eclipse-native fix = bindings in OUR OWN CONTEXT activated
      only while nvim owns the keys (Vrapper's exact pattern: a catch-all
      command + an activated context + dummy-context depth boosting).
- [x] **vscode-neovim pitfall audit (M5.4)**: their mechanisms map 1:1 to
      ours — echo ledgers per direction (changedtick for nvim→editor,
      doc version for editor→nvim), cursor debounces (5-10ms) + ordering
      locks (cursor applies only after text changes complete), the
      insert-cursor gate (wantInsertCursorUpdate ≈ our mode-based
      direction rule), host-owned undo (u/C-r remapped), `<LT>` escaping,
      flush discipline, visual-carry-over Esc, and cmdline QuickPick echo
      machinery (we poll instead — simpler). Dot-repeat replay for
      insert-typing = the one big feature they have that we lack.
- [ ] **Wayland/GTK instability** (live, M5.3): DBeaver crashed SIGSEGV in
      libwayland-client via GTK3 gtk_dialog_run during startup (a dialog!),
      and other runs show gdk_monitor assertions + garbage widget widths.
      Environment-level (SWT on Wayland), not plugin code. Mitigation if
      it recurs: `GDK_BACKEND=x11` (XWayland) in the wrapper. The user's
      interactive runs have been fine — this hit the automated runs.

- [ ] **Redraw delivery stall (M4)**: `mode_change` redraws appear ON THE
      WIRE (tap) but the parser sometimes stalls mid-message waiting for
      bytes that never come (reader blocked in read; nvim alive and the mode
      DID change per `nvim_get_mode`). Workaround in place: mode/cmdline
      state is POLL-based (`nvim_get_mode` is api-fast). Hypotheses: an
      oversized coalesced redraw message + pipe backpressure, or nvim
      pausing UI flushes. Investigate if buffer events ever stall the same
      way (they have not so far).
- [x] **visualmode() vs mode()**: `visualmode()` returns '' during the
      FIRST-ever visual / lags behind; the CURRENT visual kind = `mode()`
      ("v" char / "V" line / 0x16 block). Verified on the wire+eval.
- [x] **StyledText block selection (GTK)**: works; `setSelectionRange`
      does NOT exit block mode — `setBlockSelection(false)` is required;
      `setBlockSelectionBounds` normalizes y to line boundaries (fine).
- [x] **getpos('v')** returns [bufnum(0=current), lnum(1-based), col(1-based
      BYTE index), off]; lnum=0 = unset. get_mark('v') may return (0,0) —
      prefer getpos + lnum<1 fallback.
- [ ] **Redraw delivery stall** `new KeyEvent(Event)` calls
      `TypedEvent(Event)` → `super(e.widget)` = null → EventObject throws
      "null source". Use the `TypedEvent(Object)` path (non-null Object) or
      keep the translator core SWT-free (chosen: `translate(char,int,int)`).

- [x] Exact bundles.info content of the dbeaver-bin 26.2.0 tree — verified:
      369 entries, format `symName,version,plugins/<file>.jar,4,false`
      (relative paths, `false` autostart for all bundles; the product's own
      autostart entries live in `DBeaver.product` `<configurations>` instead).
- [x] Whether Equinox tolerates the read-only patched configuration area —
      verified: yes, DBeaver boots and works fine from the patched store tree
      (no writable config area needed; user data lives in
      `~/.local/share/DBeaverData`).
- [ ] `SQLEditorAddIn` instantiation: one instance per editor or singleton —
      check `SQLEditor`'s add-in lifecycle code in M1b.
- [ ] ContentAssistant popup dismissal API available in DBeaver's JFace
      version (M4; SWT shell detection fallback).
- [x] Versioned P2 repos: **do not exist for DBeaver core bundles**. Probed
      (Dec 11 2026): `dbeaver.io/update/ce/{26.2.0,26.2}` → 404;
      `repo.dbeaver.net/p2/ce/{26.2.0}` → exists but deps-only (31 IUs, same
      as `p2/ce/latest`). Consequence: build against `ce/latest` with the
      ee/workarounds in CHANGELOG 2026-12-11 M1b.
- [x] `ce/latest` currently carries 26.3-era bundles (202611301703 builds,
      BREE JavaSE-25) while nixpkgs dbeaver-bin = 26.2.0 (20260830 builds,
      openjdk21 runtime). Product vmArgs in devel say
      `-Dosgi.requiredJavaVersion=25`, but the released 26.2.0 `dbeaver.ini`
      says 21 — nixpkgs pairs it with openjdk21.
- [x] `SQLEditorAddIn` interface (verified source):
      `init(SQLEditor)`, `cleanup(SQLEditor)`, `getServerOutputConsumer()`
      (nullable PrintWriter). Extension XML: `<addIn id="..." class="..."/>`
      — `id` is REQUIRED per the exsd schema.
- [x] Whether add-in `init()` runs once per editor instance: yes — one log
      line per editor open (verified live; cleanup observed on editor close).

## Neovim msgpack specifics (verified against nvim 0.12.4/0.13 nightly, M2)

- **Ext types on the wire** (nvim api docs "Special types" +
  `src/nvim/api/private/defs.h`): ext type -1 = vim.NIL (empty payload) →
  nil; ext types 0/1/2 = Buffer/Window/Tabpage handles — `type = ObjectType -
  EXT_OBJECT_TYPE_SHIFT` (shift = kObjectTypeBuffer), payload = a msgpack-
  encoded int64 handle. They can be treated as opaque ints; we decode the
  payload → Long, and we may pass plain integers for handle parameters.
  Unknown ext types must be tolerated (api-contract) — nvim 0.12 sends some
  in redraw events (e.g. `win_viewport` internals). Verified on the wire.
- `nvim_buf_set_lines(buf, start, end, strict_indexing: Boolean, lines)` and
  `nvim_buf_get_lines(buf, start, end, strict_indexing: Boolean)` — plain
  Boolean, NOT an opts map (`nvim_buf_attach` DOES take an opts map).
- `nvim_input` is fire-and-forget (notification); the keys are processed
  asynchronously and act on the **current buffer/window** — integrations
  must switch buffers explicitly (`nvim_set_current_buf`) before feeding keys.
- `nvim_input_mouse("wheel", action, modifier, grid, row, col)` takes a
  STRING modifier; no modifiers is `""`, not `"0"`. The latter returns
  `Invalid modifier: 0` and performs no scrolling. Verified with a 10-row
  text window and 100-line buffer: top cursor + down gives cursor/topline
  4/4; middle cursor 25/topline 20 gives 25/23; bottom cursor 29/topline 20
  + up gives 26/17. NvimIntegrationTest covers all three.
- `nvim_ui_try_resize(cols, rows)` sizes the whole UI grid, not the text
  window: the default 10-row UI has winheight(0)=9 because of the status row.
  `tryResizeWindow` starts at visibleRows+1, measures winheight(0), and
  applies one delta correction; this also covers user UI layouts instead of
  hardcoding a statusline assumption. Matching window heights is required
  for Neovim's wheel boundaries to coincide with StyledText's.
- **Virtualedit cursor representation (`:h virtualedit`, `:h getpos()`)**:
  `block`, `insert`, and `all` permit positions with no actual character;
  `onemore` permits only one position past EOL. getpos()/winsaveview() report
  `off`/`coladd` in screen columns from the real character. On line `abc`,
  normal `0lllll` with `ve=all` gives nvim_win_get_cursor col=3 (real EOL),
  getpos `[0,1,4,2]`, and winsaveview coladd=2. Thus the host must paint the
  virtual suffix separately rather than clamp and discard it. The regression
  test also verifies that appending two spaces and setting insert col=5 makes
  native `X` produce `abc  X`; Visual Block is covered on a one-character line.
- **Insert-entry ordering (verified in code + NvimCoreTest)**: mode polling
  previously announced INSERT and let the host push its old caret before the
  cursor hook ran, rewinding a/A and any other command that moves before
  insert. The poll now reads cursorPosition before setMode; polledInsertCursor
  is non-null only for the matching polled insert mode. NvimCoreTest verifies
  `a` yields cached col=1 on `abc`; real-nvim virtualedit probes verify `a`
  increments coladd while `A` returns to the real EOL.
- UI-externalized widgets arrive as **redraw events inside the "redraw"
  notification**: `[["event_name", [params...]], ...]` batches — e.g.
  `cmdline_show`, `mode_change`, `win_viewport`. Buffer events
  (`nvim_buf_lines_event`) are SEPARATE notifications with their own method
  names. nvim sends `["mouse_on"/"mouse_off", vim.NIL]` (zero-param events
  get a NIL param in 0.12+).
- `--embed --clean` works: startup pauses, handshake proceeds, no user
  config/plugins/shada load. EOF on stdin terminates nvim.
- nvim error responses: `error` field is `[errorType(Long), message(String)]`.

## Nix lessons learned (M1a)

- **`set -u` in a `buildCommand` breaks `wrapGAppsHook3`**: phase commands
  and later phases (fixup) run in the *same* shell, so `set -u` persists.
  `makeBinaryWrapper`'s `makeCWrapper` (nixpkgs
  `pkgs/by-name/ma/makeBinaryWrapper/make-binary-wrapper.sh`) declares
  `local main` without initializing it and reads `$main` in flag branches;
  under `-u` the first flag aborts generation and the empty C file fails
  with `ISO C forbids an empty translation unit`. Use `set -e` only.
- **`passAsFile` on a list attr** does not produce a single `<name>Path`
  file usable as a line stream; simply export the list as a derivation attr
  (space-joined in the builder shell) and `for plugin in $plugins`.
- **`cp -rL` from a store path** copies the 555 read-only modes; run
  `chmod -R u+w` on the copied tree before modifying it.
- `dbeaver-bin`'s final wrapper = `makeWrapper` (JAVA env) + automatic
  re-wrap by `wrapGAppsHook3` during fixup (GTK env). Doing the same
  (and *not* calling `wrapGApp` manually) reproduces it; double-wrapping
  explicitly fails.
- **Splash window type (verified live, Dec 2026)**: DBeaver's native
  launcher creates a Java-owned splash with `_NET_WM_WINDOW_TYPE_SPLASH`
  under `GDK_BACKEND=x11`. Retagging it with `xprop -f _NET_WM_WINDOW_TYPE
  32a -set _NET_WM_WINDOW_TYPE _NET_WM_WINDOW_TYPE_DIALOG` works and is
  visible to X11 window managers; native Wayland has no equivalent external
  retag API. `makeCWrapper` rejects `makeWrapper --run`, so the retag helper
  is launched by a tiny separate `$out/bin/dbeaver` script.
- **Pure production bundle build (verified Dec 2026)**: all production Java
  compiles with JDK 21 `--release 21` using
  `dbeaver-bin/opt/dbeaver/plugins/*.jar` as the classpath. Adding the source
  manifest, plugin.xml, and icons with `jar cfm` produces a bundle that Nix
  injects and DBeaver starts/stops successfully (`result/bin/dbeaver --help`).
  Thus the package does not need Maven, Tycho, network P2 resolution, or the
  former dummy fallback.
- **Manifest parsing pitfall**: `cut -d: -f2` truncates
  `Bundle-SymbolicName: org.dbeaver.nvim;singleton:=true` at the directive's
  colon. Use `cut -d: -f2-` and then strip `;...`; bundles.info must contain
  `org.dbeaver.nvim`, not `org.dbeaver.nvim;singleton`.
- **Desktop integration**: dbeaver-bin supplies
  `share/applications/dbeaver.desktop` and `share/icons`. Copying that share
  tree and replacing only the desktop Exec's base-package path preserves the
  normal DBeaver launcher while pointing it at the plugin-enabled wrapper.
- **Host Neovim resolution (verified Dec 2026)**: `makeWrapper --prefix PATH`
  prepends entries but inherits the caller's existing PATH. Therefore no
  runtimePackages entry is needed for nvim; omitting pkgs.neovim lets the
  default `nvim` executable resolve to the host and preserves the user's
  config. The built package's direct closure was checked to contain no
  Neovim path. `--clean` is independent of binary selection and skips the
  host init/plugins/shada, so its workbench preference now defaults false.
