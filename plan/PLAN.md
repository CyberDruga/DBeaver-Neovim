# DBeaver-Neovim — Master Plan

> **Status: living document.** Implementation changes must be recorded in
> [CHANGELOG.md](CHANGELOG.md) (see AGENTS.md). Milestone checkboxes live in
> [MILESTONES.md](MILESTONES.md).

## 0. Purpose & posture

Embed real Neovim into DBeaver as the editing engine, vscode-neovim style.
This is a **personal tool built by/for its author with AI assistance** on
NixOS. It is not a community project: no upstreaming, no support commitments,
no compatibility matrix. If it works for the author, it's done. The README
carries this disclaimer.

## 1. Architecture (vscode-neovim model)

A single shared **`nvim --embed` process** per DBeaver session is the editing
engine. DBeaver's SQL editor (a JFace `SourceViewer` / SWT `StyledText`)
remains the visible renderer. No grid rendering, no PTY.

```
┌─ DBeaver SQL Editor (SourceViewer / StyledText) ────────┐
│  visible buffer, syntax highlighting, content assist,   │
│  custom caret, visual selection, cmdline overlay        │
└──────┬──────────────────────▲───────────────────────────┘
   keys (normal/visual)      │ buffer deltas, mode/cmdline events
┌──────▼──────────────────────┴───────────────────────────┐
│  vendored thin msgpack-rpc client (zero 3rd-party deps) │
└──────┬──────────────────────▲───────────────────────────┘
┌──────▼──────────────────────┴───────────────────────────┐
│  one nvim --embed process per session                   │
│  one nvim buffer per SQL editor                         │
└─────────────────────────────────────────────────────────┘
```

### Sync rules

- **Normal/visual/operator modes**: keys are intercepted via
  `ITextViewerExtension.prependVerifyKeyListener` (first in line, before
  Eclipse command dispatch and before JFace `ContentAssistant`'s handler),
  translated to nvim key notation, sent via `nvim_input()`, and swallowed
  (`event.doit = false`).
- **Insert mode**: DBeaver handles typing natively (keeps syntax
  highlighting + content assist). An `IDocumentListener` pushes deltas to
  nvim via `nvim_buf_set_text`; nvim-side changes arrive via
  `nvim_buf_lines_event` and are applied with `IDocument.replace()`.
- **Cursor**: custom `Caret` on the StyledText (block in normal mode, thin in
  insert), driven by `mode_change` + cursor redraw events. Cursor reads retain
  `winsaveview().coladd` so normal/visual-block virtual columns can be painted
  beyond EOL. Entering insert from beyond EOL materializes exactly the missing
  spaces, then returns to the native host-caret/content-assist path. Every
  mode poll caches the cursor BEFORE firing mode listeners; insert entry uses
  that fresh position instead of pushing the old host caret back into nvim.
  Until the poll/document event supplies a valid host offset, insert keys stay
  on nvim's side, covering a/A/I/gi/o/O/change commands and user mappings.
- **Visual selection**: read `getpos('v')` + cursor after each redraw batch →
  `StyledText.setSelection`.
- **Mouse wheel**: forward `nvim_input_mouse` and suppress the duplicate SWT
  scroll while a session is available. Pull `nvim_win_get_cursor` together
  with `winsaveview().topline`, set StyledText's top index first, then paint
  the cursor. Resize by measured `winheight(0)` so nvim and StyledText have
  the same top/bottom boundaries.
- **Cmdline/messages**: `nvim_ui_attach` with `ext_cmdline` + `ext_messages`;
  a small overlay composite at the bottom of `SQLEditorControl` renders
  `:`, `/`, `?` and `msg_show`. `:w` → `editor.doSave()`, `:q` → close editor.
- **Undo**: nvim owns `u` / `Ctrl+r` in normal mode; nvim-driven document
  changes are applied atomically so DBeaver's undo stack is not corrupted.

### Threading rules (hard requirements, from day one)

1. All nvim notifications arrive on the RPC reader thread; they are **only
   queued** there. All `StyledText` / `IDocument` mutation happens on the SWT
   UI thread (`Display.asyncExec` / `syncExec`).
2. The plugin may answer blocking requests from nvim (nvim → plugin), running
   the target code on the UI thread — but the plugin must **never** make a
   synchronous request to nvim from the UI thread. This asymmetry prevents
   deadlock.

## 2. Integration points (verified against dbeaver/dbeaver@devel)

| Concern | Mechanism |
|---|---|
| Hook every SQL editor | `org.jkiss.dbeaver.sql.editorAddIns` extension point → `SQLEditorAddIn.init(SQLEditor)` |
| Text access | `editor.getSourceViewer().getDocument()` / `getTextWidget()`; editor class chain: `SQLEditor` → `SQLEditorBase` → `BaseTextEditor` → `AbstractDecoratedTextEditor`; viewer is `SQLEditorSourceViewer` (a `ProjectionViewer`) |
| Key interception | `ITextViewerExtension.prependVerifyKeyListener` (precedent: DBeaver's own `SQLSymbolInserter`) |
| Passthrough commands | `ActionUtils.runCommand("org.jkiss.dbeaver.ui.editors.sql.run.statement")` etc.; run-statement is `Ctrl+Enter`, run-script `org.jkiss.dbeaver.ui.editors.sql.run.script` (`Alt+X`) |
| Keybinding contexts | `org.jkiss.dbeaver.ui.editors.sql` / `...script.focused` (we don't rely on these; verify-listener is the mechanism) |
| Compile target | Tycho target platform → `https://dbeaver.io/update/ce/latest/` (contains all `org.jkiss.dbeaver.*` bundles) |
| Distribution | p2 feature / update site (Help → Install New Software or p2 director). Dropping jars into `plugins/` or `dropins/` is silently ignored by DBeaver CE. On NixOS the flake harness is the distribution (see §4) |

## 3. Feature decisions

### 3.1 Keybind remapping UI (Vrapper-style)

One mapping table feeds the key interceptor; entries are `{key, mode, target}`
where target is one of:

| Target | Behavior |
|---|---|
| Nvim keys | Forwarded as a key sequence to `nvim_input` |
| DBeaver command | Runs any DBeaver command by ID (picker UI of registered commands) — the default "passthrough list" is just pre-seeded entries |
| Plugin action | Built-ins: toggle nvim mode, sync buffer, etc. |

Surfaces: (a) preferences page with a full mapping-table editor, key-capture
input, mode column, import/export JSON; (b) "Neovim" section in the SQL
editor context menu + toolbar dropdown (quick toggle, open mappings);
(c) nvim stays authoritative for nvim-idiomatic keys via `:map` in user
config. Defaults pre-seeded with the safe passthrough set
(`Ctrl+Enter`, `Ctrl+Shift+Enter`, `Alt+X`, `Ctrl+Space`, `Ctrl+S`).

### 3.2 Nvim-side detection contract

The plugin performs all three so user config can adapt:

1. **`vim.g.dbeaver = 1`** — set via `nvim_set_var()` during the embed
   handshake, *before* `nvim_ui_attach()`, so it is guaranteed visible in
   `init.lua` (documented ui-startup protocol).
2. **`DBEAVER_NVIM=1`** env var on the spawned process (fallback usable
   before the RPC handshake completes).
3. **`User DBeaverReady` autocmd** fired once buffer sync is wired, so users
   can lazily attach DBeaver-specific mappings.

Preference page: nvim binary path, extra nvim args, font, etc. **Default
launch resolves `nvim` from the host PATH and loads the user's normal
init/plugins/shada**. The flake does not bundle Neovim. `--clean` is an
explicit isolation/troubleshooting opt-in; existing saved preferences are
respected. README will include a "tame your plugins" recipe (disable
UI-rendering plugins like noice/lualine/telescope and buffer-owning plugins
like format-on-save/session managers) for problematic user configurations.

### 3.3 Single-Esc behavior

While DBeaver's completion popup is open, Esc exits insert mode AND dismisses
the popup in one press (matching real nvim), implemented in our
popup-aware verify listener: forward `<Esc>` to nvim *and* dismiss the popup
programmatically via the assistant reference from
`SQLEditorSourceViewerConfiguration` (exact dismissal call pinned
empirically in M4; SWT shell detection is the fallback). In insert mode with
popup open, `Enter`/`Tab` still accept the proposal and arrows navigate it.
A setting (`esc_closes_popup_only`) restores the two-stage Eclipse behavior.

### 3.4 Floating-window plugins — deferred

Telescope, which-key, nvim-notify etc. render in floating windows
(`ext_multigrid` separate grids) which v1 does not render — same limitation
as vscode-neovim. They are disabled via the detection contract.
**Milestone 7** adds a float overlay renderer (ext_multigrid → SWT overlay
canvas over the SQL editor, cells + 24-bit colors from `hl_attr_define`,
mouse via `nvim_input_mouse`). It would cover all float-based plugins but
not windows that replace the editor view (`:help`, quickfix-as-window,
`:terminal`).

### 3.5 Editor commands bridge (nvim → DBeaver)

At attach time the plugin registers namespaced nvim **user commands** backed
by requests over the RPC channel: `:DRun`, `:DRunScript`, `:DSave`,
`:DClose`, and a generic `:DBeaverCmd <command-id>`. Plus a Lua surface for
keymap authors, e.g. `vim.fn.DBeaverNotify('org.jkiss.dbeaver.ui.editors.sql.run.statement')`
— enabling `vim.keymap.set('n', '<leader>r', ':DRun<CR>')`. Threading rule
(§1) applies to these requests. Documented in the README.

### 3.6 RPC layer

Vendored thin msgpack codec + RPC client (zero third-party dependencies, so
the OSGi bundle stays clean). Covers only the nvim subset: nil/bool/int/
float/string/bin/array/map + the startup handshake.

## 4. Nix layer (flake)

NixOS is the author's platform; the flake **is** the test harness and the
distribution mechanism.

Key facts (verified):
- nixpkgs `dbeaver-bin` (26.2.0) installs the standard Eclipse tree at
  `$out/opt/dbeaver` (launcher `dbeaver`, `plugins/`, `configuration/`,
  `features/`) with a wrapper `bin/dbeaver` (openjdk21, GTK libs).
- DBeaver CE's product sets `org.eclipse.update.configurator`
  `autoStart="false"` (simpleconfigurator conflict) → `dropins/` is dead.
  The bundle list is `configuration/org.eclipse.equinox.simpleconfigurator/bundles.info`,
  format: `symbolicName,version,relative-or-absolute-path,startLevel,autoStart`.

**`dbeaverWithPlugins { dbeaver, plugins ? [], autostart ? false, jvmArgs ? [],
runtimePackages ? [] }`** — the `eclipseWithPlugins` analog:

1. Copy `dbeaver-bin`'s `opt/dbeaver` tree into the new derivation.
2. Copy each plugin jar into `plugins/`.
3. Append one line per jar to
   `configuration/org.eclipse.equinox.simpleconfigurator/bundles.info`.
4. Wrap `bin/dbeaver` like dbeaver-bin does (+ `jvmArgs` and optional runtime
   packages such as Neovim on PATH).
5. Preserve the normal DBeaver desktop file/icons, rewriting only its Exec
   path to launch the wrapped plugin-enabled installation.

Trade-off: the store is read-only, so runtime p2 installs (Help → Install
New Software) won't work in the flake build — the flake is the declarative
replacement.

Plugin jar source: the pure flake compiles the checked-in Java sources with
JDK 21 against the exact Eclipse/JFace/DBeaver API jars shipped by
`dbeaver-bin`, then adds plugin.xml, icons, and the OSGi manifest. This avoids
network/P2 resolution in Nix and matches the runtime API version. Maven/Tycho
remains the development build used by `dbeaver-dev.sh`; the former impure
`DBEAVER_NVIM_JAR` fallback-to-dummy mechanism is retired.

## 5. Milestones

See [MILESTONES.md](MILESTONES.md) for the living checklist with acceptance
criteria. Summary:

1. **Runnable harness** — M1a: flake + `dbeaverWithPlugins` + dummy bundle
   injection (no plugin code). M1b: Tycho skeleton plugin (`SQLEditorAddIn`
   logs on SQL editor open), built by maven, injected by the flake.
2. **Nvim core** — msgpack codec + RPC client, process lifecycle,
   `ui_attach(ext_cmdline, ext_messages)`, detection contract; headless
   integration tests.
3. **Buffer sync engine** — bidirectional delta sync, buffer-per-editor,
   activation switching.
4. **Editor integration** — key forwarding + translation, mode tracking,
   custom caret, mapping table + defaults, single-Esc fix, editor commands
   bridge.
5. **Visual + cmdline + messages + mapping UI** — selection rendering,
   cmdline overlay, `:w`/`:q`/search, Vrapper-style mapping UI.
6. **Packaging** — p2 feature + update site, README (with AI disclaimer +
   plugin-taming recipe + Lua/command API docs), edge cases.
7. **Post-v1: float overlay renderer.**

## 6. Risks / known v1 limitations

- Folding disabled while nvim active (`ProjectionViewer` offset divergence
  under folded regions).
- DBeaver undo stack vs nvim undo interplay.
- Key translation edge cases (keypad, non-Latin layouts — test with a second
  layout in M4).
- Version pinning: Tycho target pinned to a dated P2 snapshot matching the
  flake's `dbeaver-bin` version; loose `Require-Bundle` ranges (`[1.0,2)`).
- Large buffers: delta-based sync end-to-end, batched per redraw event.
- Read-only editors: `:w` surfaces an error, never silently no-ops.
- Nvim crash mid-session degrades to stock DBeaver editing; closed editors
  get `nvim_buf_delete` cleanup.
- Everything registered in the nvim instance (user commands, autocmds,
  events) is namespaced to avoid collisions with user config.
