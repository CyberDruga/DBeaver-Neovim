{
  description = "DBeaver-Neovim — DBeaver with embedded Neovim (vscode-neovim style)";

  inputs = {
    # Pinned to the author's NixOS generation (26.05); dbeaver-bin 26.2.0.
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-26.05";
  };

  outputs =
    { self, nixpkgs }:
    let
      systems = [
        "x86_64-linux"
        "aarch64-linux"
      ];
      forAllSystems = f: nixpkgs.lib.genAttrs systems (system: f system nixpkgs.legacyPackages.${system});
    in
    {
      overlays.default = final: prev: {
        dbeaverWithPlugins = args: final.callPackage ./dbeaver-with-plugins.nix args;
        dbeaver-nvim = final.callPackage ./dbeaver-with-plugins.nix {
          dbeaver = final.dbeaver-bin;
          plugins = [ (final.callPackage ./dummy-bundle/default.nix { dbeaver = final.dbeaver-bin; }) ];
          autostart = true;
        };
      };

      packages = forAllSystems (
        system: pkgs:
        let
          dbeaverWithPlugins = pkgs.callPackage ./dbeaver-with-plugins.nix { };
          dummyBundle = pkgs.callPackage ./dummy-bundle/default.nix { dbeaver = pkgs.dbeaver-bin; };
          # M1b dev loop: with `nix build .#dbeaver-nvim --impure` and
          # DBEAVER_NVIM_JAR=<abs path> set, the maven-built bundle is injected
          # instead of the dummy. Pure `nix build` (no env) falls back to dummy.
          pluginJarEnv = builtins.tryEval (builtins.getEnv "DBEAVER_NVIM_JAR");
          realOrDummyJar =
            if pluginJarEnv.success && pluginJarEnv.value != ""
            then pluginJarEnv.value
            else dummyBundle;
          dbeaver-nvim = dbeaverWithPlugins {
            dbeaver = pkgs.dbeaver-bin;
            plugins = [ realOrDummyJar ];
            autostart = true;
          };
        in
        {
          inherit dbeaverWithPlugins dummyBundle dbeaver-nvim;
          # stock DBeaver, untouched — A/B baseline for plugin testing
          dbeaver-vanilla = pkgs.dbeaver-bin;
          default = dbeaver-nvim;
        }
      );

      apps = forAllSystems (
        system: pkgs: {
          dbeaver-nvim = {
            type = "app";
            program = "${self.packages.${system}.dbeaver-nvim}/bin/dbeaver";
          };
          dbeaver-vanilla = {
            type = "app";
            program = "${self.packages.${system}.dbeaver-vanilla}/bin/dbeaver";
          };
          default = self.apps.${system}.dbeaver-nvim;
        }
      );

      devShells = forAllSystems (
        system: pkgs: {
          default = pkgs.mkShell {
            packages = with pkgs; [
              maven
              neovim
              openjdk21 # runtime target (matches dbeaver-bin 26.2.0)
              openjdk25 # build JDK: ce/latest P2 bundles resolve against JavaSE-25
            ];
            shellHook = ''
              export JAVA_HOME=${pkgs.openjdk25.home}
            '';
          };
        }
      );
    };
}
