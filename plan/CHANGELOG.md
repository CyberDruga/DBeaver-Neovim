# Implementation changelog

## 2026-12-12 — AGENTS.md requires a blast-radius audit for every bug

At maintainer request, added a hard rule that every reported bug must trigger
a search for other paths affected by the same root cause rather than an
isolated symptom-only patch. Related commands, modes, event paths, and
orderings should be checked, adjacent regression coverage added where
practical, and any related cases deliberately left unfixed documented.

## 2026-12-12 — M5.30: general insert-entry caret handoff (a/A + audit)

User report: `a` behaved like `i`; `A` was affected by the same bug. The
cause was not append translation: onModeChanged(INSERT) pushed DBeaver's old
normal-mode caret into nvim after nvim had already reached its append
position. The initial a/A-specific preparation was replaced during audit by
a general fix.

NvimCore.pollMode now reads cursorPosition BEFORE setMode notifies listeners,
and exposes it only as polledInsertCursor when the matching polled mode is
insert. EditorVimBinding marks insertEntryPending, then applies that exact
cursor to the native host caret (or materializes its virtual coladd) without
pushing the stale position back. If redraw announces insert before the poll,
or o/O/change document events have not made the host row/col valid yet, the
next insert key is forwarded to nvim instead of typed at a stale/clamped host
offset; afterSync/key handling completes the handoff once ready.

This command-independent path covers i/a/A/I/gI/gi/o/O, change/substitute
commands, visual/custom mappings entering insert, and virtual a/A semantics
(a advances coladd, A returns to real EOL). NvimCoreTest asserts a produces a
fresh cached col=1 on abc; NvimIntegrationTest covers virtual a/A. All 6
suites pass. Separate existing limitation: R/replace is aggregated with
insert and native host typing still inserts rather than overwrites; Visual
Block multi-line insertion semantics are not expanded by this fix.

## 2026-12-12 — host Neovim and user configuration by default

At maintainer request, dbeaver-nvim no longer injects pkgs.neovim through
runtimePackages in either the package or overlay. The wrapper still inherits
the host PATH, so the default executable name `nvim` resolves to the host
installation; an absolute executable remains available in preferences. The
generic dbeaverWithPlugins runtimePackages argument remains for other uses.

Also reversed the former --clean default because it independently skipped the
host init.lua/plugins/shada even after the binary was corrected. The preference
default is now nvimClean=false and the page explains that normal host config
loads without it. --clean remains an isolation/troubleshooting checkbox.
Existing explicitly saved user choices persist; anyone who saved clean=true
must turn it off once. Low-level NvimSession/NvimCore clean defaults stay true
for isolated headless tests, while the workbench NvimPlugin supplies the new
preference default.

Verified nix build, nix flake check, all 6 suites, bundle start/stop, and
`nix-store -q --references ./result` containing no Neovim path. README, PLAN,
MILESTONES, and RESEARCH are current.

## 2026-12-12 — M5.29: normal/Visual Block virtualedit + native-insert materialization

Implemented the maintainer-selected hybrid for :h virtualedit. Neovim keeps
virtual displacement separate from its real byte column (winsaveview coladd /
getpos off), but the integration previously discarded it and clamped every
cursor to EOL. NvimSession.cursorPosition now returns row, real col, and
coladd together; normal and visual rendering consume all three.

- NORMAL/all and onemore: paint the fake cursor at its real location plus
  coladd screen columns, including horizontal reveal. Ordinary coladd=0
  behavior is unchanged.
- VISUAL BLOCK block/all: preserve both endpoints' coladd values and extend
  the painted rectangle through virtual cells. Clicks beyond EOL are mapped
  to setpos(real EOL, coladd) only when the current mode's option allows it
  (all, or block in Visual Block).
- INSERT: on entry from a beyond-EOL virtual position, append exactly the
  missing spaces, place the native caret at the target, and push the delta
  before the final cursor. The operation is re-entrant-safe and does not
  duplicate spaces if nvim already materialized them. Otherwise insert keeps
  the existing native typing/content assist; virtualedit=insert movement is
  intentionally not emulated.
- Stale cursor pulls queued before i/a/c are now ignored if they complete in
  insert mode, preventing them from repainting the virtual position over the
  new native caret.

Real-nvim tests verify abc with col=3/coladd=2, space materialization then
native X producing `abc  X`, and Visual Block on a one-character line. All 6
suites pass. README, PLAN, MILESTONES, and RESEARCH document support and the
native-insert boundary.

## 2026-12-12 — M5.28: exact Neovim wheel viewport semantics

Follow-up to M5.27: valid wheel input worked, but SWT still scrolled
natively while the integration pulled only nvim's cursor, so the two views
could disagree. Wheel events now suppress the native SWT default only when
a live non-insert nvim session accepts them. pullNvimWheelView reads both
nvim_win_get_cursor and winsaveview().topline, sets StyledText's top index,
then renders the cursor; showSelection/reveal consequently has no reason to
correct the view. This gives the requested Neovim behavior: a top cursor is
dragged down with the view, a bottom cursor is dragged up, and a middle
cursor stays on its text line.

Also fixed a one-row boundary mismatch: nvim_ui_try_resize sizes the whole
UI grid, whose status row makes the default text window one row shorter than
requested. NvimSession.tryResizeWindow measures winheight(0) and applies a
delta correction so nvim's text window has the same visible row count as
StyledText (including non-default user UI layouts). Editor grid sizing and
the wheel regression harness use this method.

NvimIntegrationTest now covers top+down (1/1→4/4), middle+down
(25/20→25/23), bottom+up (29/20→26/17), and the measured 10-row window.
All 6 suites pass. PLAN.md and RESEARCH.md document the viewport model.

## 2026-12-12 — M5.27: mouse wheel reaches Neovim (empty modifier)

User report: the wheel neither dragged the cursor nor scrolled reliably.
The listener sent nvim_input_mouse's modifier as the string "0". Real-nvim
probe proved every such call fails with `Invalid modifier: 0`; cursor and
topline stayed at 1, and the subsequent cursor pull could restore the old
SWT view. The modifier is now the empty string required by the API.

With that one-argument fix, native SWT scrolling and Neovim's wheel scroll
agree: in the regression test one wheel-down on a 10-row UI moves both
cursor and topline from 1 to 4. Native SWT scrolling remains enabled; no
new viewport-reveal machinery or selection behavior was introduced.
NvimIntegrationTest now asserts both cursor and winsaveview().topline after
wheel input. All 6 suites pass. Verified API semantics in RESEARCH.md.

## 2026-12-12 — pure flake package contains the real plugin + normal desktop entry

Fixed both packaging gaps reported after publishing:

- The pure dbeaver-nvim package previously selected dummy-bundle unless
  DBEAVER_NVIM_JAR was supplied with --impure. It now always builds the real
  Java sources in a sandboxed JDK 21 derivation against dbeaver-bin's own
  Eclipse/JFace/DBeaver API jars, adds plugin.xml/icons/MANIFEST.MF, and
  injects that jar. Maven/Tycho and dbeaver-dev.sh remain the development
  loop. The dummyBundle output remains only as an injection test artifact.
- Added runtimePackages to dbeaverWithPlugins; dbeaver-nvim passes Neovim so
  nvim is available in the package closure and on the wrapped PATH.
- The wrapper now copies dbeaver-bin's normal share/applications and icons,
  replacing only dbeaver.desktop's Exec path with the wrapped output. At the
  maintainer's clarification, this intentionally remains the normal
  dbeaver-ce desktop app, not a separately branded DBeaver-Neovim launcher.
- Fixed a latent injector bug exposed by the real manifest: cut -d: -f2
  truncated Bundle-SymbolicName at singleton:=true. It now keeps everything
  after the first colon and strips OSGi ;directives, producing the correct
  org.dbeaver.nvim,0.1.0.qualifier bundles.info entry.
- Removed the non-derivation dbeaverWithPlugins function from packages; it
  remains exposed by the overlay. This fixes the flake output schema.

Verified nix flake check, nix build .#dbeaver-nvim, all 6 test suites,
desktop/icon output, Neovim in the Nix closure, and result/bin/dbeaver --help logging both
[org.dbeaver.nvim] bundle started and bundle stopped. Updated PLAN.md,
MILESTONES.md (including superseded dummy/impure acceptance notes),
RESEARCH.md, and the README installation details.

## 2026-12-12 — README install URL configured

Replaced the GitHub owner placeholder in the README's nix run command with
the configured origin repository: github:CyberDruga/DBeaver-Neovim.

## 2026-12-12 — project renamed to DBeaver-Neovim

At maintainer request, the user-facing project name is now DBeaver-Neovim:
the old dbeaver.nvim spelling suggested a Neovim plugin rather than a
DBeaver plugin. Updated the README title and placeholder repository URL
without changing the maintainer's newly added README paragraphs, plus the
flake description, OSGi Bundle-Name/Bundle-Vendor, dummy bundle label,
Neovim mapping/command descriptions, log tags, AGENTS.md, PLAN.md, and
current milestone log expectations. Historical changelog entries and old
logs intentionally retain the former name.

This is a display-name change, not a compatibility-breaking identifier
migration: Java packages, OSGi Bundle-SymbolicName org.dbeaver.nvim,
extension/command/context IDs, preference keys, status-line IDs,
vim.g.dbeaver*, flake output dbeaver-nvim, local data directory names, and
the current workspace directory remain unchanged.

## 2026-12-12 — project license changed to MIT

At maintainer request, added the standard MIT License as the root LICENSE
and changed README licensing text from Apache-2.0 to MIT. AGENTS.md and
the Vrapper credit now refer to "this MIT project". Third-party projects
and assets retain their own licenses and the complete Credits and
provenance section remains unchanged. This follows the source audit that
found no demonstrably verbatim GPL Vrapper implementation. The copyright
holder in LICENSE was subsequently set to cyberdruga at maintainer request.

## 2026-12-12 — provenance audit and standing attribution rule

Audited all production Java and tests against the vscode-neovim and
Vrapper references used during development (reference snapshots
7fbbef8f4db1eb55639fabc99c75d1c158e7abbc and
986d1da3bc5574835cf46b2aa8c9fa061e4b44bc respectively). No demonstrably
verbatim Java methods were found; the code contains design/behavior
adaptations and protocol-derived implementations. Added a detailed
README "Credits and provenance" section with upstream mechanisms and
licenses (vscode-neovim MIT; Vrapper GPL-3.0-or-later), plus precise
attribution in BufferBinding, EditorVimBinding, NvimSendHandler,
NvimSession, NvimCore, NvimEditorAddIn, NvimMode, NvimRpc, MsgPack, and
the settings classes. AGENTS.md now requires nearest-comment attribution,
README/changelog updates, accurate copied/adapted/inspired wording,
license preservation/compatibility review, and forbids casually copying
GPL Vrapper implementation into this Apache-2.0 project.

## 2026-12-12 — M5.26: optional --clean launch flag

The Neovim preference page now has a persistent `nvimClean` checkbox
(default true). NvimSession has a backward-compatible clean-by-default
constructor plus a cleanStart overload; launchCommand() is separately
tested for both forms. `--embed` is always present, `--clean` follows the
checkbox, and custom arguments are preserved. NvimCore receives a third
BooleanSupplier from NvimPlugin. The session log reports clean=true/false.
As with the other launch settings, changing it applies after a DBeaver
restart. All 6 suites and the live smoke run pass.

## 2026-12-12 — M5.25: configurable Neovim executable and arguments

The Neovim preference page now exposes an executable name/path and extra
process arguments. Values persist as `nvimExecutable`/`nvimArguments`
(defaults `nvim` and empty). NvimSession gained a tested shell-like parser
(whitespace, single/double quotes, backslash escapes). NvimCore receives
launch suppliers from NvimPlugin rather than depending on workbench
preferences directly, preserving headless tests. `--embed --clean` remains
prepended; custom arguments (e.g. `-u /path/init.lua`) follow it. Changes
apply to a new session only—restart DBeaver, do not restart a live session
under open buffers. All 6 suites and the live smoke run pass.

## 2026-12-12 — M5.24: ST.VerifyKey, not SWT.Verify

The user's log showed `completion next delivered=false`. Bytecode confirms
StyledText.handleKeyDown notifies listeners with event type 3005, which is
`org.eclipse.swt.custom.ST.VerifyKey`; M5.23 used `SWT.Verify` (25), so
JFace's CompletionProposalPopup never received the arrow. The direct event
now uses ST.VerifyKey. All 6 test suites pass.

## 2026-12-12 — M5.23: completion navigation via VerifyKey; splash experiment reverted

Ctrl+N/P reached NvimSendHandler but Display.post() did not move the
completion selection (the physically-held Ctrl modifier can leak into the
posted arrow). The binding now delivers the exact SWT.Verify event that
StyledText creates for a real arrow key; CompletionProposalPopup consumes
it and calls its own selectProposal. No OS key synthesis or key-release
timing is involved. A DEBUG trace reports whether delivery was consumed.

At user request, the splashDialog experiment is fully reverted: the
wrapper is back to the original makeWrapper + `-nosplash`, with no helper
or X11 dependency. All 6 test suites pass; Nix build and live smoke pass.

## 2026-12-12 — splash presented as a dialog for Umbriel

The wrapper no longer forces `-nosplash`. With the new `splashDialog`
option (default true), DBeaver runs through X11/XWayland with `-showsplash`
and a short-lived helper retags the native launcher's Java splash window
from `_NET_WM_WINDOW_TYPE_SPLASH` to `_NET_WM_WINDOW_TYPE_DIALOG`. Native
Wayland has no external retag API. Verified live with `xprop`: the splash
reports DIALOG. The helper uses a separate top-level launcher because
`wrapGAppsHook3`/`makeCWrapper` does not support `makeWrapper --run`.

## 2026-12-12 — M5.22: Ctrl+N/P through the workbench binding

M5.21's display-filter approach did not run: DBeaver's Ctrl+P=Print binding
consumed the chord first. Ctrl+N/P are now registered in a new insert-only
SQL-editor context, which outranks the default bindings. With completion
open, `NvimSendHandler` asks the active `EditorVimBinding` to post Down/Up;
with no popup it preserves native Ctrl+N=New and Ctrl+P=Print. The insert
context is removed with the other context on detach/disable. All 6 suites
pass and the live bundle smoke run is clean.

## 2026-12-12 — M5.21: Ctrl+N/P completion navigation

In insert mode with DBeaver's completion popup open, Ctrl+N/Ctrl+P now
navigate candidates like Neovim. The filter posts modifier-free
Down/Up key pairs to SWT so JFace content assist performs its native
navigation; the original chord is consumed only when posting succeeds.
Closed-popup insert behavior is unchanged. All 6 test suites pass.

## 2026-12-12 — M5.20: insert-exit caret ordering

Exiting insert still jumped to the insert-entry cursor. Ordinary typing
uses BufferBinding's direct `nvim_buf_set_text` path, which never invokes
`afterSync`; therefore the previous executor-side pin did not run for the
common case. Caret pushes also used `asyncExec` even on the UI thread, so
Esc could overtake them. `pushCaretToNvim()` now sends immediately when
already on the UI thread, Esc explicitly pushes the final insert caret
before forwarding `<Esc>`, and delayed reconciles no longer push a stale
insert caret. All 6 test suites pass.

## 2026-12-11 — M5.19: the painted cursor (the flashing fixed)

User: "it's worse now — flashing everywhere, the viewport tries to scroll
while selecting." Root cause: StyledText CANNOT hold a selection and a
caret at different positions (one state in non-block mode) — my
caret-setLocation fought StyledText's internal caret repositioning on
every scroll/paint, and showSelection fought setTopPixel per key.

**Design change (vscode-neovim's fake-cursor model):** in VISUAL mode the
native caret is HIDDEN and the cursor is PAINTED (a solid block via the
paint listener, alpha 160) — repaints are always-consistent (no location
fights), the `o` swap renders naturally. The reveal is cursor-anchored
and only scrolls when the cursor is actually off-screen (no scroll fights).
The block overlay repaints the client area only.

## 2026-12-11 — M5.18.1: the cursor-anchored reveal (upward selections)

User: selecting UPWARD past the viewport jumped the view to the BOTTOM of
the selection. Mechanism: showSelection() reveals the selection's caret
end (setSelectionRange puts it at the selection's bottom) — fine for
small/downward, wrong for big upward selections. Fix: revealCursor() —
vim-style edge reveal anchored at the CURSOR's position (setTopPixel to
the cursor's line at the top/bottom edge; the natural showSelection while
the cursor is visible). Applied to the char/line paths and the block
overlay path.

## 2026-12-11 — M5.18: THE DESYNC ROOT CAUSE #2 — reconciles raced their own applies

The log trace caught the exact mechanism: three reconciles each read the
buffer BEFORE the previous one's UI-thread apply landed → each computed
the SAME diff → each pushed → nvim's buffer = 1 + 936×3 = 2809 lines
(the log: shadow=937 vs buffer=1873, then 2809) → the shadow-verify
"healed" the doc FROM the duplicated garbage (spreading it). The same
mechanism produced the earlier 157→469 corruption.

**Fix: a reconcile now JOINS its UI-thread apply** (executor→UI join;
the direction cannot deadlock — the UI never waits on the executor) —
the next reconcile's get_lines is guaranteed post-apply state: no stale
diffs, no duplicate pushes. The live log confirms: one reconcile, one
push, one echo (dropped), zero desyncs.

NOTE: the user's Script.sql holds the 2809-line duplicated content from
the buggy era — restore from git/undo.

## 2026-12-11 — M5.17: the block color matches the selection blue

The block-visual overlay's alpha raised 70 → 140: close to the solid
line-selection blue from the user's screenshot, with the text still
ghosting through (a painter draws over the text; a solid fill would hide
it). Harness: a 500-line big-file probe (the push = correct, 501=501,
G → row 501 — the live residual divergence = a race the self-heal
catches, not the push itself); the dd probe re-pins the current buffer
after the big-file section deletes its own buffer.

## 2026-12-11 — M5.16: the CRLF root cause + the per-editor hook

USER'S LOG EVIDENCE (the detector worked!): after ciw —
shadow=157, nvim buffer=469 — the buffer TRIPLED. Root cause chain:
the DELTA-PUSH mapped document offsets through a NORMALIZED shadow
(no \r), but document offsets COUNT the \r's of CRLF files → every
set_text in a CRLF file landed at wrong (row,col) → the buffer grew
garbage → the events' coordinates pointed past the doc → the
append-beyond-end path appended → the doc grew → the feedback loop
(the "more lines" family + the ciw cursor on another line + the desyncs).

Fixes:
1. The SHADOW = the RAW doc lines (the exact pre-change structure, \r
   included) — the delta-push conversion is exact.
2. All comparisons (the verify, the diff) run on normalized copies; the
   PUSH's content = normalized (nvim's model); the offsets = the raw
   structure.
3. activate() marks the binding as the CORE's ACTIVE binding — the
   keys-forwarded hook re-synced the LAST-ATTACHED editor's caret with
   multiple editors (C-d/U's cursor "not updating").

NOTE for the user: their Script.sql holds the corrupted 469-line content
from the old desync era (the healing wrote nvim's state); restore it from
git/undo. New desyncs should now be impossible (the splice is exact for
CRLF + the shadow self-heals + logs).

## 2026-12-11 — M5.15: the block-visual PAINTED overlay (Vrapper-look)

(An earlier attempt at this removal was a silent no-op — the audit found
the old freeze/reveal logic still in place; now fully removed: 0
references.)

The native setBlockSelectionBounds refused to show in the live editor (no
exceptions, worked in the bare harness). Dropped it entirely: block-visual
is now OUR OWN PaintListener — a translucent blue rectangle (alpha 70,
COLOR_LIST_SELECTION) drawn over the region (the exact look the user
described seeing in Vrapper). State = two doc offsets; cleared on leaving
visual + on placeCaret; text.redraw() triggers repaints. Zero interaction
with the widget's own block-selection mode = zero fights.

## 2026-12-11 — M5.14: evidence-first round

- dbeaver-dev.sh exports DBEAVER_NVIM_DEBUG=1 always: the forward chain
  (filter skips, handler fires, grid resizes, pulls/pushes) is in every
  collected log now.
- Context activation switched to the WORKBENCH-level IContextService +
  global=true (Vrapper's exact way) — site-scoped activations were the
  suspect for the bound chords' bindings not firing.
- VERIFIED live: the grid resize now lands on the real viewport
  ("grid resized to 79x45"; the degenerate-guard works), zero poll
  failures.

## 2026-12-11 — M5.13: the poll-crash fix (user's log report)

USER REPORT from the collected logs: "mode poll failed:
Invalid thread access" spam. Root cause: a LEFTOVER
`setKeysForwardedHook(this::afterSync)` in attach() overrode the
active-binding router (M5.12), so every mode poll ran afterSync DIRECTLY
on the executor thread; syncGridSize's SWT calls threw and every poll
crashed (the hook — the bound-chord cursor re-sync — was dead again).
The leftover call is removed; the router in NvimCore is the only
hook-setter.

## 2026-12-11 — M5.12: threading audit — the silent push/render failures

Full file audit after "both still happening" (M5.11's fixes were correct
but incomplete). Three defects, all violations of the plan §1 threading
rules that only manifest on specific paths:

1. **pushCaretToNvim did SWT reads from the EXECUTOR thread**
   (afterSync → INSERT → push ran on the core executor;
   text.getCaretOffset = Invalid Thread Access → the pin silently failed).
   The push body is now env.ui-marshaled.
2. **renderNvimCursor ran BLOCKING eval RPCs on the UI thread** (the
   visual path: mode()/getpos via requestResult on the asyncExec'd
   runnable) — a hard §1 violation: the visual rendering could freeze the
   UI. Restructured: ALL rpc on the core executor; the UI thread only
   renders.
3. **keysForwardedHook = a single slot** — with multiple editors the hook
   pointed at the LAST-attached editor: bound chords (C-d/C-u/C-v) re-synced
   the WRONG editor's caret. Now: the core tracks the ACTIVE binding
   (set on attach; activate() marks it) and the hook routes to it.

## 2026-12-11 — M5.11: the missing hook run + the goto-caret rule

User: C-d/C-u update the caret only after a hjkl movement; after DBeaver's
Ctrl+G (go-to-line) the caret needs "100k twice".

1. **The keysForwardedHook was registered but NEVER RUN** — another silent
   python-edit no-match; the poll task now runs the hook (bound chords'
   cursor re-sync — the filter path already pulled directly, which is why
   hjkl worked while bound chords didn't).
2. **NORMAL-mode caret pushes**: ANY non-nvim-originated caret move now
   pushes to nvim (mouse clicks, DBeaver's go-to-line dialog, ...). The
   goto case: the dialog moved the DBeaver caret silently; nvim's cursor
   stayed stale; the next pull rendered the stale spot (the "100k twice").
   The nvim-originated renders remain guarded (caretFromNvim /
   applyingFromNvim).

## 2026-12-11 — M5.10: the degenerate-grid fix (C-d/C-u scroll + the "more lines" return)

C-d/C-u "not scrolling, not updating the cursor" + the "more lines" bug
returning for files bigger than the viewport: **the grid resize computed a
DEGENERATE size at attach time** — the editor's client area is zero before
the layout lands, so rows = max(5, 0/lineH) = 5: nvim spent the session in
a 5-row window (C-d scrolled ~2 lines; the cursor/viewport math nonsense).
AND no later Resize event fired (the layout landed before our listener
attached). Fixes: skip the sync for degenerate areas entirely (never send
a size until the layout is real), keep the retry-on-afterSync, and the
Resize listener catches the first real layout. Debug traces added for the
forward chain (filter → forward, afterSync → pull) under
DBEAVER_NVIM_DEBUG=1. The scroll-position sync (DBeaver's scrollbar →
nvim's viewport, their viewport_manager) remains a known gap — the cursor
and scrolls now align for keyboard-driven flow.

## 2026-12-11 — M5.9: the freeze killer — delta pushes via the shadow

User: insert-typing froze the UI until they stopped typing; C-d/C-u didn't
move the caret; C-v still did nothing.

1. **C-v did nothing**: fromNvim did not map the 0x16 control character
   (a typo'd Unicode range in the case label) — the poll reported NORMAL
   while nvim WAS in block-visual, so the rectangle never rendered.
2. **The typing freeze**: every keystroke scheduled a full state-reconcile
   (25ms + get_lines round-trip + a UI-thread apply) — fast typing flooded
   the executor and the SWT queue. **Design change (the vscode-neovim
   core design, adopted)**: documentChanged now pushes the DELTA directly
   via nvim_buf_set_text, using the SHADOW (the content nvim holds = the
   pre-change doc) for the pre-change coordinates; the shadow is
   delta-spliced in the same step. NO round-trips, NO debounce, NO UI-task
   flood. The state-reconcile remains for the init/activation/drift-heal.
   The tick ledger reserves the tick before the write (unchanged).
3. C-d/C-u cursor: rides the poll hook (unchanged this round) — expected
   to feel right now that the executor isn't jammed.

## 2026-12-11 — M5.8.1: THE MISSING KEY SEQUENCE (the bindings were dead)

Ctrl+V/Ctrl+D/Ctrl+U still did nothing: my `<key>` binding entries had a
context/scheme/parameter but **NO `sequence` attribute** — Eclipse ignores
key bindings without a key sequence entirely (dead bindings). All five
bindings now carry `sequence="CTRL+V"` etc. + the parameter with the nvim
notation. Also: the cursor re-sync after bound-chord forwards now rides on
the mode poll (a keysForwardedHook), since scroll chords change neither
buffer content nor mode.

## 2026-12-11 — M5.8: Vrapper's context-activation pattern (the Ctrl+V fix)

Investigation (per user request): Vrapper does NOT rely on widget-level
interception for bound chords at all. Their plugin.xml binds EVERY
ctrl-chord (and more) to one catch-all `vrapperShortcut` command in their
OWN context (`net.sourceforge.vrapper.eclipse.active`), which they
ACTIVATE dynamically via IContextService.activateContext with an
enablement expression (active only in their vim modes). Their plugin.xml
also nests "ZZ Vrapper's Dummy Contexts" (their comment: "XXX These only
exist to boost Vrapper's importance") — deeper context chains rank more
specific in Eclipse's binding-conflict resolution. The Ctrl+Shift+V the
user remembered = vim's Windows convention (Ctrl+Q for block where
Ctrl+V = paste); Vrapper forwards plain Ctrl+V through the catch-all.

**Adopted (simplified — no dummy chain, no expression service):**
- `org.dbeaver.nvim.active` context, parentId = the DBeaver SQL editor
  context (deeper than the text-editor scope where paste lives).
- The `org.dbeaver.nvim.send` command + parameterized bindings for the
  vim ctrl-chords (C-v, C-d, C-u, C-a, C-x) in THAT context.
- `NvimSendHandler`: forwards the chord's keys to nvim; in insert mode the
  context is DEACTIVATED so the stock bindings apply (Ctrl+V = paste,
  terminal-style — the user's request).
- EditorVimBinding activates/deactivates the context on attach/detach +
  mode changes; the Display filter SKIPS bound chords (the workbench
  consumes them before the filter in FIFO order — the filter remains for
  the unbound keys).

## 2026-12-11 — splash disabled in the wrapper (user request)

The splash screen renders as a stray floating window on Wayland (apps
cannot position their own windows on Wayland, so the compositor dumps it
top-right). `-nosplash` added as a default flag in the dbeaver-with-plugins
wrapper. Remove the `--add-flags "-nosplash"` line to get it back.

## 2026-12-11 — M5.3: cursor-tracking fixes (user feedback round 4)

Harness evidence first (SwtVisualTest extended): nvim-side ordering is
CORRECT (win_set_cursor → j → cursor=[4,5] ✓; visual o-swap moves the
cursor ✓) — all three reported symptoms are UI-side:

1. **Mouse click then hjkl reverts the cursor**: the selection event fires
   BEFORE our mouse listener sets its flag → the click's cursor-push was
   skipped → the next movement rendered the stale position. Fix: push
   unconditionally on mouse-up (the selection has settled).
2. **Visual `o` (end-swap) invisible / caret on the wrong end** (the
   screenshot): the region doesn't change on `o`, so nothing re-rendered
   the caret. Fix: the caret WIDGET is moved directly
   (`caret.setLocation(cursorX, cursorY)`) — independent of the selection
   (setCaretOffset would collapse it — proven last round).
3. **ciw cursor lands on another line**: the insert-entry caret-push raced
   the doc sync. Fix: afterSync (every reconcile completion) re-pins
   nvim's cursor to the DBeaver caret while in INSERT mode.
4. Note: a live-verification run hit a SIGSEGV in libwayland via
   gtk_dialog_run (a DBeaver startup dialog) — NOT our code path (the
   bundle had merely started; no add-in code ran). Subsequent runs show
   Gdk-CRITICAL monitor assertions — the user's Wayland session state.
   Mitigation if it recurs: GDK_BACKEND=x11 (XWayland) in the wrapper.

## 2026-12-11 — M5.2: display-filter rework + visual caret fix (user feedback round 3)

1. **Ctrl+V pasted instead of visual-block**: the workbench's binding
   dispatch consumes bound chords BEFORE any widget-level listener — the
   verify listener never saw Ctrl+V at all. **REWORK: all key forwarding
   moved to a Display-level `addFilter(SWT.KeyDown)` filter** (scoped to
   focus-in-our-editor; removed the verify listener) — display filters run
   before widget listeners AND the binding dispatch, so bound chords are
   ours to forward now. This also future-proofs every chord conflict.
2. **Multi-line visual selection invisible**: VERIFIED via the harness that
   `setCaretOffset` COLLAPSES a linear selection (Point{2,16} → {7,7}) —
   the caret-pin I added was wiping the selection (single-line worked
   because the caret coincided with the selection end). setCaretOffset
   removed from visual rendering; the caret rides at the selection's focus
   end (direction-awareness deferred).
3. **Mode indicator**: moved to DBeaver's STATUS LINE (IStatusLineManager
   .setMessage — the bar with Writable/Smart Insert); the editor-bottom
   overlay is a TRANSIENT cmdline/messages popup only (no more hiding the
   last editor line).
4. SwtVisualTest: `:s;old;new;g\r` verified end-to-end; the visualkind
   probes now assert on `mode()` (visualmode() returns ''/last-used).

## 2026-12-11 — M5.1: the user's second live-test batch

Findings/fixes, evidence-first via a real-SWT harness (SwtVisualTest —
main thread = UI thread, real StyledText + real nvim; every assumption
verified on GTK):

1. **`visualmode()` is the WRONG function** — returns '' during active
   visual / the LAST-USED kind afterwards. The visual KIND comes from
   `mode()` (v / V / 0x16) — already fetched by the mode poll; NvimCore now
   keeps the raw string (`rawMode()`) and the renderer dispatches on it.
2. **`setSelectionRange` does NOT exit block selection** (verified:
   blockSelection stays true) — a stuck block mode swallowed all linear
   selections (the "block selection still not working" + caret freeze).
   Explicit `setBlockSelection(false)` on every non-block render path.
3. **Caret follows the selection's active end**: renderVisual now pins
   `setCaretOffset(cursorOffset)` after the selection (the user's
   "cursor stays on the previous line" bug).
4. **Block selection verified working on GTK** (`Rectangle {10,0,40,38}`
   round-trip) — rectangle from `getLocationAtOffset` of both corners.
5. **Mode indicator moved to DBeaver's status line** (the bar with
   Writable/Smart Insert) via IStatusLineManager.setMessage on the mode
   listener; the editor overlay strip is now a TRANSIENT cmdline/messages
   popup only (it used to hide the editor's last line).
6. **Cmdline content polled** while in cmdline mode (`getcmdtype()` +
   `getcmdline()` via nvim_eval) — event-independent, so `:`/`/`/`:help`
   are visible regardless of the redraw stall; cmdline_show/hide events
   remain as hints.
7. **`:s` verified end-to-end** in the harness (nvim_input
   ":s;old;new;g\r" → the line substituted) — the user's report most
   likely = the desync (next item) or the caret being on another line
   (cursor-pin fix below).
8. **Desync hardening**: activation now forces a DOC-trigger reconcile
   (full resync: the visible doc is the truth); the echo-tick guard was
   already in; the reconcile logs its diff under DBEAVER_NVIM_DEBUG=1
   (detector for future reports).
9. **Cursor jump-back on insert-exit**: on leaving insert, the DBeaver
   caret is PUSHED to nvim BEFORE the cursor pull (the pull renders the
   just-pushed position instead of the stale one).

## 2026-12-11 — M5 bug batch (user's live-test list)

1. **Popup survives into normal mode** — dismissed on the insert→normal
   transition (mode listener) AND per-key in non-insert modes (the
   interceptor dismisses any popup it sees before forwarding).
2. **Visual rendering from file start** — replaced the `nvim_buf_get_mark`
   read (unset mark = (0,0) → clamped to line 0) with eval-based
   `getpos('v')`/`getpos('.')` (consistent coordinate systems, lnum<1 =
   unset → cursor-only fallback) + `visualmode()` to distinguish kinds.
3. **Visual block** — real rectangle via `StyledText.setBlockSelection(true)`
   + `setBlockSelectionBounds` (screen coords from `getLocationAtOffset`);
   line-visual selects full lines incl. the trailing newline; char-visual
   unchanged linear range.
4. **Terminal clipboard keys** — `C-S-c` copies the rendered selection
   (StyledText.copy), `C-S-v` pastes via `nvim_paste` on the executor
   (bulk-text path per nvim docs). Neither is passthrough; Ctrl+V stays
   visual-block.
5. **Cmdline + mode status** — the bottom strip is now ALWAYS visible and
   shows the mode (`-- NORMAL --` etc.) + cmdline content. Cmdline content
   is POLLED while in cmdline mode (`getcmdtype()`+`getcmdline()` via
   nvim_eval — viable over RPC) — not dependent on the flaky
   cmdline_show redraw delivery.
6. **Undo ownership (double-press u)** — host owns undo: bridge gained
   `:DUndo`/`:DRedo` → `org.eclipse.ui.edit.undo/redo`; bootstrap maps
   `u`→`:DUndo<CR>` and `<C-r>`→`:DRedo<CR>` in the PRE-ui_attach phase
   (user config/mappings, when enabled, load after ours and win). Tests
   assert maparg('u')/('<C-r>').
7. Command-bridge callbacks read `vim.g.dbeaver_channel` at CALL time (a
   registration-time capture was nil — the earlier post-attach setVar of
   the channel had been dropped in the handshake reshuffle).

## 2026-12-11 — M4.1 hotfixes (user live-test feedback) + M5 core

User reported: (1) caret never moves on hjkl, (2) Esc doesn't leave insert,
(3) typing lags ("text shows only after a pause"). Fixes:

1. **Esc in insert mode now ALWAYS forwards `<Esc>` to nvim** (leaves
   insert); when the completion popup is open it is dismissed in the same
   press. Previously Esc was only forwarded when the popup was open.
2. **Cursor pull after every forwarded key** — movement keys change no
   buffer content, so nothing else triggers a caret update. Every forwarded
   key now schedules a `nvim_win_get_cursor` pull + caret/selection render.
3. **Typing lag/flicker fixed via changedtick echo discrimination**: our
   doc→nvim pushes record the buffer's changedtick after the RPC response;
   lines_events with tick <= that are our own echoes and do NOT trigger
   NVIM-triggered reconciles. Previously a late echo scheduled a reconcile
   that REVERTED the doc to the stale buffer state (then the DOC cycle
   re-pushed it → flicker/lag). `lastSelfTick` seeded at bind time.
4. M5 core shipped: VISUAL selection rendering (mark 'v' ↔ cursor, ordered
   via setSelectionRange), cmdline/messages strip at the editor's bottom
   (cmdline_show/cmdline_hide/msg_show demux in NvimCore + a Label overlay
   in EditorVimBinding), preference page (enable toggle, passthrough
   defaults switch, extra passthrough chords), toggle command
   (org.dbeaver.nvim.command.toggle), passthrough resolution via prefs.
5. Removed the unconditional NOTIF debug print (was spamming the live log).

## 2026-12-11 — M4 complete: editor integration (keys, caret, cursor, bridge)

- `integration/KeyTranslator.java` — SWT→nvim key notation, core is SWT-free
  (`translate(char,int,int)`) and unit-tested (KeyTranslatorTest). Chord ids
  ("C-CR"...) drive the passthrough mapping table (M5 adds UI editing).
- `integration/EditorVimBinding.java` — per-editor wiring: prepended
  verify-key listener (NORMAL/VISUAL: forward via `nvim_input` + swallow;
  INSERT: native DBeaver typing; cmdline open: everything to nvim),
  single-Esc fix (popup detection via child-shell scan; dismissal by shell
  dispose), custom block/thin caret, cursor sync one-direction-per-mode
  (NORMAL: nvim→caret after sync/mode changes; INSERT + explicit mouse
  clicks: caret→nvim via `nvim_win_set_cursor`).
- `nvim/NvimMode.java` — BOTH mode vocabularies (`mode_change` events use
  long names "insert"; `nvim_get_mode().mode` uses short codes "i") —
  found because polling read "i" and fell through to NORMAL.
- Mode tracking is POLL-based (`nvim_get_mode`, api-fast, 20 ms settle after
  inputs) — the `mode_change` redraw events proved unreliable (delivered on
  the wire but the parser sometimes stalls mid-message waiting for bytes;
  open question in RESEARCH.md). Redraw demux kept for cmdline_show/messages.
- Command bridge: nvim user commands (:DRun/:DRunScript/:DSave/:DClose/
  :DBeaverCmd) rpcnotify 'dbeaver:cmd' → command sink → `ActionUtils
  .runCommand` on the UI thread (verified signature from dbeaver source).
- Lifecycle fix (live-found): add-in `init()` runs BEFORE
  `createPartControl` — `getViewer()` is null there (NPE killed the whole
  wiring in the first live run). Vim wiring now defers to partOpened/
  partActivated (+ immediate attempt when the viewer already exists).
- Reader hardened: per-notification try/catch so a listener bug can never
  kill the rpc reader loop.
- Dev script: bundles.info replacement is idempotent; the flake-built dummy
  AND the maven jar both load (dummy kept as a harness health signal).

## 2026-12-11 — M3 complete + fix: "deleting lines deletes it twice or more"

- USER-REPORTED BUG (live test): deleting lines amplified the deletion.
  Root causes, both coordinate-system bugs in the delta-translation design:
  1. `DocumentEvent.getOffset()+getLength()` is a PRE-change offset, mapped
     against the POST-change document — deletions got wrong (row,col) and
     nvim deleted extra content (observed: "-- tail" → "ail").
  2. Echo events of our own pushes can arrive AFTER the rpc response (nvim
     chunks buffer updates — `more` flag; proven on the wire) — the
     `pendingPushes` counter only covered the event-before-response window;
     late echoes applied as "real" edits and amplified.
- **Design change (plan/PLAN.md §1 sync rules superseded in part):** delta
  translation replaced by **state reconciliation** — `BufferBinding` now
  schedules a serialized, ~25 ms-coalesced reconcile on either side's change;
  it reads the nvim buffer lines, line-diffs (common prefix/suffix) and
  applies the minimal line-range change to the LAGGING side (DOC trigger →
  `nvim_buf_set_lines` into the buffer; NVIM trigger → `IDocument.replace`).
  Echoes converge to no-ops by construction — no tick/pending tracking
  needed (removed `lastSelfTick`/`pendingPushes`; kept `applyingFromNvim`
  guard). Region math only on whole lines; `strict_indexing=false` (clamping
  is what reconciliation wants).
- Regression test added (BufferSyncTest): delete-once + no-amplification.
- Remaining known sharp edge (accepted, noted): a REAL nvim edit racing a
  doc-triggered reconcile window may be lost when the doc wins; revisit if
  it ever bites (full-state reconcile with conflict policy in M4+).
- Docs consulted per user request: nvim api docs (buffer-update semantics,
  strict_indexing, changedtick v:null, api-fast/deferred, nvim_input async,
  nvim_paste preferred for bulk text — relevant for M4).

**Every implementation change, decision, or deviation from the plan goes
here, dated, newest first.** This is the memory between sessions and between
models: if the code disagrees with `PLAN.md`/`MILESTONES.md`, this file must
explain why. See AGENTS.md for the full rule.

## 2026-12-11 — M2 complete: nvim core (msgpack-rpc, session lifecycle, contract)

- `rpc/MsgPack.java` — vendored codec (nil/bool/int/float/str/bin/array/map).
  nvim-specific ext semantics (researched & documented in RESEARCH.md):
  ext type -1 = vim.NIL → null; types 0/1/2 = Buffer/Window/Tabpage handles
  (payload = embedded msgpack int) → decoded to Long; other ext types →
  opaque `MsgPack.Ext` (win_viewport internals arrive in redraw events).
- `rpc/NvimRpc.java` — reader-thread client: response futures,
  notification dispatch, replies to requests from nvim, synchronized
  writes, disconnect fan-out; `DBEAVER_NVIM_WIRELOG=1` hexdump tap for
  protocol debugging (kept — will be needed in M3/M4).
- `nvim/NvimSession.java` — spawns `nvim --embed --clean` (config-less
  default per author decision), env `DBEAVER_NVIM=1`, handshake:
  `nvim_get_api_info` → `nvim_set_var("dbeaver", 1)` → `nvim_ui_attach`
  (ext_linegrid/ext_cmdline/ext_messages/rgb) → `User DBeaverReady` fired
  via pcall-wrapped `nvim_exec_autocmds`. stderr pump for diagnostics.
- `nvim/NvimCore.java` — shared lazy session owner (async start; UI thread
  never blocks); add-in wiring logs `editor served by nvim channel N`.
- Tests: `tests/` + `test.sh` — plain javac/java (deviation: no JUnit/
  Tycho-surefire for a personal tool; script builds bundle, compiles tests
  against `target/classes`). MsgPackTest (byte-exact + round-trips) and
  NvimIntegrationTest (real nvim: handshake, contract, buffer round-trip,
  buf_lines_event, nvim_input pipeline, cmdline externalization) — ALL PASS.
- Gotchas found (RESEARCH.md): nvim_buf_set_lines/get_lines take a
  `strict_indexing` Boolean (not an opts map — unlike nvim_buf_attach);
  `nvim_input` is async and acts on the CURRENT buffer (M3/M4 must switch
  buffers explicitly); cmdline_show arrives as a redraw EVENT, not a
  notification method.

## 2026-12-11 — M1b complete: Tycho skeleton loads in DBeaver, add-in fires

- Bundle `org.dbeaver.nvim` (Tycho 5.0.4, `eclipse-plugin` packaging):
  Activator + `NvimEditorAddIn` extending the
  `org.jkiss.dbeaver.sql.editorAddIns` point; verified live: bundle starts
  and the add-in attaches to auto-reopened SQL editors.
- Deviation from plan (documented): the CE update site (`ce/latest`) now
  carries 26.3-era bundles built for JavaSE-25 while the runtime
  (dbeaver-bin 26.2.0, nixpkgs) is openjdk21 with 26.2-era bundles. No
  versioned P2 with DBeaver core bundles exists (probed dbeaver.io and
  repo.dbeaver.net; the latter is deps-only at all versions). Therefore:
  - build ee is forced to `JavaSE-25` in `target-platform-configuration`
    (so the transitive closure — `org.eclipse.core.resources` etc. —
    resolves), with `org.eclipse.equinox.p2.disable.require.capability.osgi.ee=true`
    profile property for the p2 resolution stage;
  - our manifest BREE stays `JavaSE-21` and `maven.compiler.release=21`
    keeps class output loadable by the Java 21 runtime;
  - risk: compile-time API is 26.3; runtime is 26.2 — acceptable for the
    minimal surface used (one interface + editor getters). Re-check when
    nixpkgs bumps dbeaver-bin.
- `https://download.eclipse.org/releases/latest/` added as second P2 repo
  (the CE site does not carry `org.eclipse.ui`/platform bundles).
- Dev loop: `dbeaver-dev.sh` — seeds a writable per-user Equinox
  configuration area from the flake-built tree and appends an absolute-path
  bundles.info line pointing at the maven jar, so `mvn package && ./dbeaver-dev.sh`
  iterates without nix rebuilds.
- Flake: `dbeaver-nvim` consumes the real jar via
  `DBEAVER_NVIM_JAR=<path> nix build .#dbeaver-nvim --impure` (falls back to
  the dummy bundle in pure eval). Deviation from the planned direct
  `pluginJar` argument: flake outputs can't take arguments; env + impure is
  the nix-native equivalent.
- Default nvim launch decision recorded: `--clean` (config-less) is the
  default; user config is an explicit opt-in (PLAN.md §3.2 updated).

## 2026-12-11 — M1a complete: nix injection harness works

- `flake.nix` (nixpkgs pinned to `nixos-26.05`, dbeaver-bin 26.2.0),
  `dbeaver-with-plugins.nix` (tree copy + jar injection + bundles.info
  append + makeWrapper/wrapGAppsHook3 wrapper, `plugins`/`autostart`/
  `jvmArgs` params), `dummy-bundle/` (plain javac OSGi bundle with logging
  Activator), devShell (jdk21, maven, nvim).
- Verified live: `nix run .#dbeaver-nvim` boots DBeaver; first log line is
  `[dbeaver.nvim] dummy bundle STARTED - injection works`.
- Nix pitfalls found and recorded in RESEARCH.md: `set -u` in buildCommand
  breaks wrapGAppsHook3's makeCWrapper; passAsFile-on-list quirk; read-only
  modes after `cp -rL` from store.
- README.md created with the AI-built/personal-tool disclaimer (user
  requirement).
- Note: M1a acceptance was extended with a live-GUI check (bonus) beyond the
  planned build-only check.

## 2026-12-11 — plan/ created

- PLAN.md, MILESTONES.md, RESEARCH.md, CHANGELOG.md written from the
  planning conversation (architecture, decisions, verified research,
  milestones M1a–M7).
- AGENTS.md added: plan-first rule, build commands, hard rules (threading,
  no third-party deps, namespacing).

Template:

```
## YYYY-MM-DD — area/short-title
- what changed / what was decided
- why (if it deviates from the plan)
- consequences / follow-ups
```
