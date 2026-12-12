# DBeaver-Neovim

> **⚠️ Personal tool — built entirely with AI, for one person.**
> This plugin was written by AI on my behalf, for my own use on NixOS.
> It is **not** a supported project: I make no promises to fix bugs for
> anyone else, review patches, or keep it compatible with other setups.
> If it works for me, it's good. Use at your own risk, or fork it.
> 
> The two main reasons I've vibecoded this project was because: 
> 1. Vrapper is so old you have to do some gymnastics to make it work;
> 2. I actually don't like DBeaver, but it's honestly the best database
>    Application out there. And I really don't wanna learn how to write a plugin
>    This complex for something I don't actually like.
> 
> I guess another thing that could be attributed to this is the fact that 
> DBeaver accepts plugins in the same manner as Eclipse, but on Nixpkgs only Eclipse
> has the `eclipseWithPlugins` function. And when I asked on NixOS Discourse
> absolutely nobody answered me. I know I'm not entitled to a response from an OSS project,
> but it still feels really bad.
> 
> I've tried my best to make the AI attribute code to the rightful projects,
> mainly [VSCode Neovim](https://github.com/vscode-neovim/vscode-neovim) which also embeds neovim but on vscode which is where 
> I got this idea in the first place.
> 
> If you think you can build this in a better way, or even without AI/less AI, please go ahead.
> 
> Also, I've build this entirely with GLM 5.3-Flash and Kimi K3.1 
> because Fuck Anthropic and OpenAI! 

Embeds real Neovim into [DBeaver](https://dbeaver.io)'s SQL editor,
vscode-neovim style: a headless `nvim --embed` instance is the editing
engine (your config, your keymaps, your plugins), while DBeaver's SQL editor
stays the visible renderer — syntax highlighting, content assist and query
execution all keep working.

Status: **early development** — see [plan/MILESTONES.md](plan/MILESTONES.md).

## Install (NixOS / flakes)

```sh
nix run github:CyberDruga/DBeaver-Neovim
```

The flake builds and installs the real plugin automatically—no separate
Maven build or environment variable is needed. It uses `nvim` from the host
PATH (Neovim is not bundled) and loads your normal configuration by default.
The package provides the normal DBeaver desktop launcher with the plugin
already installed. For an isolated factory-default session, enable
**Start with --clean** in the Neovim preferences and restart DBeaver.

or in a NixOS configuration:

```nix
environment.systemPackages = [
  dbeaver-nvim.packages.${system}.dbeaver-nvim
];
```

Non-Nix install (p2 update site) is planned for milestone 6.

## Virtualedit

Normal-mode `virtualedit=all` and `onemore`, and Visual Block
`virtualedit=block`/`all`, are supported. The fake cursor and block
selection can extend beyond the physical end of a line, including clicks
where Neovim permits virtual placement.

Entering insert from a virtual position beyond end-of-line appends exactly
the missing spaces and moves the native caret there. After that, insert mode
keeps the usual DBeaver typing and content-assist behavior. Arbitrary virtual
movement while already in insert (`virtualedit=insert`) is not emulated.

## Documentation

- Architecture, decisions, risks: [plan/PLAN.md](plan/PLAN.md)
- Progress: [plan/MILESTONES.md](plan/MILESTONES.md)
- Verified research: [plan/RESEARCH.md](plan/RESEARCH.md)
- For AI models: [AGENTS.md](AGENTS.md)

## License

MIT — see [LICENSE](LICENSE). No warranty. Third-party projects and assets
retain their own licenses; see "Credits and provenance" below.

## Credits and provenance

This project was built with AI assistance using the following projects,
documentation, and behavior references. The implementation was audited in
December 2026: it adapts the designs below to DBeaver/SWT; no demonstrably
verbatim Java methods from vscode-neovim or Vrapper were found.

- **[vscode-neovim](https://github.com/vscode-neovim/vscode-neovim)** —
  Alexey Svetliakov and contributors, [MIT](https://github.com/vscode-neovim/vscode-neovim/blob/master/LICENSE).
  Architectural reference for using a real embedded Neovim as the editing
  engine while the host editor renders and handles native insert typing.
  Specific adaptations: document delta pushes and the document shadow
  (`document_change_manager.ts`), changedtick echo suppression
  (`bufferSkipTicks`), cursor-direction rules and the fake-cursor model,
  literal `<` → `<LT>` input normalization, visual-mode cancellation on
  editor switches (issue #1577), and host-owned undo.
- **[Vrapper](https://github.com/vrapper/vrapper)** — Vrapper Team,
  [GPL-3.0-or-later](https://github.com/vrapper/vrapper/blob/master/LICENSE.md).
  Reference for Eclipse workbench context activation and catch-all command
  key routing, the global toolbar enable/disable toggle, block-visual
  appearance, and the planned mapping-table UX. These are design/behavior
  adaptations, not vendored Vrapper source. Do not copy GPL Vrapper code
  into this MIT project without an explicit licensing decision.
- **[Neovim](https://neovim.io)** and its contributors —
  `:h ui-protocol`, `:h ui-events`, `:h api`, `:h keycodes`, `:h mode()`,
  buffer-update/changedtick semantics, and the MessagePack-RPC API are the
  protocol references for session startup, mode handling, cursor sync,
  command-line/search status, paste, and buffer synchronization.
- **[Eclipse Platform / JFace](https://www.eclipse.org/eclipse/)** — SWT
  `StyledText`, `ST.VerifyKey`, `IContextService`, and JFace
  `CompletionProposalPopup` behavior informed key routing and completion
  navigation; integration code uses those public APIs rather than vendoring
  their implementations.
- **[DBeaver](https://dbeaver.io)** — the SQL editor add-in and command
  integration points (`SQLEditorAddIn`, `ActionUtils.runCommand`) were
  checked against the upstream DBeaver source.
- **[MessagePack specification](https://github.com/msgpack/msgpack/blob/master/spec.md)** —
  reference for the wire codec and its canonical encodings; Neovim's API
  documentation supplies the special ext-type semantics.
- **Neovim logo** (toolbar toggle button) by **Jason Long**,
  [CC BY 3.0](https://creativecommons.org/licenses/by/3.0).
