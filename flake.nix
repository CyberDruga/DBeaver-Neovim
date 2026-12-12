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

      # Pure production bundle build. Tycho remains the development build,
      # but its moving P2 target platform cannot be resolved by a sandboxed
      # flake without a dependency mirror. The plugin has no external Java
      # dependencies, so compile against the exact API jars in dbeaver-bin.
      dbeaverNvimPlugin =
        pkgs:
        pkgs.stdenvNoCC.mkDerivation {
          name = "org.dbeaver.nvim_0.1.0.jar";
          src = ./org.dbeaver.nvim/src;
          nativeBuildInputs = [ pkgs.openjdk21 ];
          buildCommand = ''
            set -euo pipefail
            classpath=$(printf '%s:' ${pkgs.dbeaver-bin}/opt/dbeaver/plugins/*.jar)
            mkdir classes
            find "$src" -name '*.java' > sources
            javac --release 21 -proc:none -classpath "$classpath" \
              -d classes @sources
            cp ${./org.dbeaver.nvim/plugin.xml} classes/plugin.xml
            cp -r ${./org.dbeaver.nvim/icons} classes/icons
            jar cfm $out ${./org.dbeaver.nvim/META-INF/MANIFEST.MF} -C classes .
          '';
        };
    in
    {
      # Do not inject pkgs.neovim: the wrapper inherits the host PATH, so the
      # default executable "nvim" and the user's normal configuration belong
      # to the host installation. An absolute executable remains a preference.
      overlays.default = final: prev: {
        dbeaverWithPlugins = args: final.callPackage ./dbeaver-with-plugins.nix args;
        dbeaver-nvim = final.callPackage ./dbeaver-with-plugins.nix {
          dbeaver = final.dbeaver-bin;
          plugins = [ (dbeaverNvimPlugin final) ];
          autostart = true;
        };
      };

      packages = forAllSystems (
        system: pkgs:
        let
          dbeaverWithPlugins = pkgs.callPackage ./dbeaver-with-plugins.nix { };
          dummyBundle = pkgs.callPackage ./dummy-bundle/default.nix { dbeaver = pkgs.dbeaver-bin; };
          # Pure builds always compile and inject the real plugin. Maven and
          # dbeaver-dev.sh remain the fast development loop, not a package
          # prerequisite. dummyBundle is kept only as an injection test output.
          pluginJar = dbeaverNvimPlugin pkgs;
          dbeaver-nvim = dbeaverWithPlugins {
            dbeaver = pkgs.dbeaver-bin;
            plugins = [ pluginJar ];
            autostart = true;
          };
        in
        {
          # dbeaverWithPlugins is a function, exposed via the overlay rather
          # than packages (whose values must be derivations).
          inherit dummyBundle dbeaver-nvim;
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
