# dbeaverWithPlugins — the eclipseWithPlugins analog for DBeaver.
#
# DBeaver CE disables org.eclipse.update.configurator (dropins scanner), so
# plugins cannot be dropped into dropins/. The authoritative bundle list is
# configuration/org.eclipse.equinox.simpleconfigurator/bundles.info, which
# this function patches (see plan/PLAN.md §4).
#
# Usage:
#   dbeaverWithPlugins {
#     dbeaver = pkgs.dbeaver-bin;      # any derivation with <dbeaver>/opt/dbeaver
#     plugins = [ someOsgiJar ];       # OSGi bundle jars (derivation or path)
#     autostart = false;               # startLevel 4 + autostart for injected jars
#     jvmArgs = [ "-Xmx4096m" ];       # appended to the -vmargs section of dbeaver.ini
#     runtimePackages = [ pkgs.neovim ]; # extra binaries available on PATH
#   }
{
  lib,
  stdenvNoCC,
  makeWrapper,
  wrapGAppsHook3,
  openjdk21,
  gtk3,
  glib,
  webkitgtk_4_1,
  glib-networking,
  unzip,
}:
{
  dbeaver,
  plugins ? [ ],
  autostart ? false,
  jvmArgs ? [ ],
  runtimePackages ? [ ],
}:
let
  jvmArgsStr = lib.concatStringsSep "\n" jvmArgs;
in
stdenvNoCC.mkDerivation {
  pname = "dbeaver-with-plugins";
  version = lib.getVersion dbeaver;

  nativeBuildInputs = [
    makeWrapper
    wrapGAppsHook3
    unzip
  ];

  # List attrs are exported space-joined to the builder shell; plugin store
  # paths contain no spaces, so no passAsFile is needed.
  plugins = map toString plugins;

  inherit jvmArgsStr;

  buildCommand = ''
    # NOTE: no `set -u` here — options persist into later phases (fixup),
    # where wrapGAppsHook3's makeCWrapper reads an intentionally-unset
    # variable and aborts under -u (see plan/RESEARCH.md).
    set -e

    # 1. Copy the DBeaver install tree (config area and plugins dir are
    #    modified in place, so a full copy of the read-only store path).
    mkdir -p $out/opt
    cp -rL ${dbeaver}/opt/dbeaver $out/opt/dbeaver
    # store paths are read-only (555); the copied tree must be writable for
    # jar injection and bundles.info patching
    chmod -R u+w $out/opt/dbeaver

    # 2. Inject plugin jars and append them to bundles.info.
    bundlesInfo=$out/opt/dbeaver/configuration/org.eclipse.equinox.simpleconfigurator/bundles.info
    for plugin in $plugins; do
      jarName=$(stripHash "$plugin")
      cp "$plugin" "$out/opt/dbeaver/plugins/$jarName"

      # Parse Bundle-SymbolicName / Bundle-Version from the OSGi manifest
      # (unwrapping manifest continuation lines, which start with a space).
      manifest=$(unzip -p "$out/opt/dbeaver/plugins/$jarName" META-INF/MANIFEST.MF | sed 's/^ //' | tr -d '\r')
      # Keep everything after the first colon (singleton:=true contains
      # another one), then remove OSGi directives from the symbolic name.
      symName=$(echo "$manifest" | grep -m1 '^Bundle-SymbolicName:' | cut -d: -f2- | awk '{print $1}')
      symName=''${symName%%;*}
      version=$(echo "$manifest" | grep -m1 '^Bundle-Version:' | cut -d: -f2- | tr -d ' ')

      [ -n "$symName" ] || { echo "no Bundle-SymbolicName in $jarName" >&2; exit 1; }
      [ -n "$version" ] || { echo "no Bundle-Version in $jarName" >&2; exit 1; }

      echo "$symName,$version,plugins/$jarName,4,${lib.boolToString autostart}" >> "$bundlesInfo"
      echo "injected: $symName $version -> plugins/$jarName"
    done

    # 3. Extra JVM args: dbeaver.ini ends with the -vmargs list, so plain
    #    appends extend it.
    if [ -n "$jvmArgsStr" ]; then
      printf '%s\n' "$jvmArgsStr" >> $out/opt/dbeaver/dbeaver.ini
    fi

  # 4. Wrapper (same env treatment as dbeaver-bin: JAVA bits + GTK bits
  #    via wrapGAppsHook3, which wraps this script afterwards).
    mkdir -p $out/bin
    makeWrapper $out/opt/dbeaver/dbeaver $out/bin/dbeaver \
      --prefix PATH : ${lib.makeBinPath ([ openjdk21 ] ++ runtimePackages)} \
      --set JAVA_HOME ${openjdk21.home} \
      --add-flags "-nosplash" \
      --prefix LD_LIBRARY_PATH : ${
        lib.makeLibraryPath [
          gtk3
          glib
          webkitgtk_4_1
          glib-networking
        ]
       }

    # 5. Keep normal DBeaver desktop integration, but launch this wrapped
    # installation (with plugins) instead of the unwrapped base package.
    cp -rL ${dbeaver}/share $out/share
    chmod -R u+w $out/share
    substituteInPlace $out/share/applications/dbeaver.desktop \
      --replace-fail "${dbeaver}/bin/dbeaver" "$out/bin/dbeaver"

  '';

  # wrapGAppsHook3 re-wraps $out/bin/dbeaver during fixupPhase, adding the
  # GDK pixbuf loaders / GSettings schemas / GIO modules env on top.

  meta.mainProgram = "dbeaver";
}
