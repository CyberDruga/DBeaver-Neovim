# AGENTS.md — instructions for AI models working on this repo

## What this is

`DBeaver-Neovim` — a DBeaver plugin that embeds real Neovim into DBeaver's SQL
editor, vscode-neovim style (headless `nvim --embed` is the editing engine,
the DBeaver editor is the renderer). Built by/for its author with AI
assistance on NixOS. It is a personal tool, not a community project: no
upstreaming, no support commitments.

## The plan is the source of truth — and you must keep it true

- **`plan/`** contains the master plan: `PLAN.md` (architecture, decisions,
  risks), `MILESTONES.md` (living checklist with acceptance criteria),
  `RESEARCH.md` (verified facts + open questions), `CHANGELOG.md`
  (implementation log).
- **Rule: any implementation change, deviation, or non-obvious decision you
  make MUST be recorded in `plan/CHANGELOG.md`** (dated, newest first, one
  entry per logical change). If the code and the plan ever disagree, the
  changelog entry must explain why.
- **Rule: when you complete (or partially complete) milestone items, tick
  the boxes in `plan/MILESTONES.md`.** Do not restructure milestones without
  a changelog entry.
- **Rule: new verified facts discovered while implementing go into
  `plan/RESEARCH.md`** (append under the appropriate section, with the open
  question resolved).
- Read `plan/PLAN.md` before writing any code. Read `plan/CHANGELOG.md`
  before assuming anything about the current state of the code.

## Attribution and provenance (required)

- When copying, translating, or adapting code, algorithms, behavior, or a
  bug fix from another project, **credit it at the nearest code comment**
  with the exact project and the most precise reference available
  (file/method, issue/PR, or commit). Also keep `README.md` → "Credits and
  provenance" current and record the change in `plan/CHANGELOG.md`.
- State the relationship accurately: "copied/vendored", "adapted from", or
  "inspired by". Do not claim an implementation is original when it is
  derived, and do not invent a source when no specific upstream exists.
- Preserve all copyright/license notices required by copied or vendored
  material and check license compatibility **before** copying. In
  particular, Vrapper is GPL-3.0-or-later: do not paste its implementation
  into this MIT project without an explicit maintainer decision and
  licensing review. Design/behavior references are not permission to copy.
- Never remove or weaken existing attribution. Public protocol/specification
  references (Neovim, MessagePack, Eclipse/JFace, DBeaver) are credit too.

## Build & development

- Platform is NixOS. Use `nix`/`nixpkgs`; do not assume apt/brew.
- Dev shell: `nix develop` (jdk21, maven, nvim).
- Nix harness (M1a): `nix build .#dbeaver-nvim` then `./result/bin/dbeaver`.
- Plugin jar (M1b onward): built with Maven/Tycho, consumed by the flake.
- GUI smoke tests: `-consoleLog` (bundle/log output to stdout), `-console`
  (OSGi console: `ss`, `start <id>`, ...). A display is available on this
  machine.

## Hard rules for this codebase

- Bug fixes: whenever a bug is reported, audit what else might be affected by
  the same root cause instead of patching only the single reported symptom.
  Check related commands, modes, event paths, and orderings; add regression
  coverage for adjacent cases where practical. Fix related instances found,
  or explicitly document any that remain out of scope in `plan/CHANGELOG.md`.
- Threading: RPC reader thread only queues events; all StyledText/IDocument
  mutation on the SWT UI thread. Never make a synchronous RPC to nvim from
  the UI thread (see plan/PLAN.md §1).
- Zero third-party Java dependencies in the OSGi bundle (vendored msgpack
  codec) unless a changelog entry justifies otherwise.
- Everything registered in the nvim instance is namespaced
  (`vim.g.dbeaver`, `User DBeaverReady`, `:DBeaver*` commands).
- Do not commit: no secrets, no `result`/`result-*` (nix outputs), no
  `target/` (maven/tycho outputs).
