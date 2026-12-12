# Builds the M1a dummy OSGi bundle jar with plain javac/jar (no Tycho).
# The output path IS the jar; consumed by dbeaverWithPlugins. The manifest
# must be handwritten — this bundle deliberately has no build system.
{
  lib,
  stdenvNoCC,
  openjdk21,
  dbeaver, # only used to locate an org.osgi.framework API jar for javac
}:

stdenvNoCC.mkDerivation {
  name = "org.dbeaver.nvim.dummy_1.0.0.jar";

  nativeBuildInputs = [ openjdk21 ];

  src = ./src;

  buildCommand = ''
    set -euo pipefail
    osgiJar=$(echo ${dbeaver}/opt/dbeaver/plugins/org.eclipse.osgi_*.jar)

    mkdir classes
    javac -cp "$osgiJar" -d classes $(find $src -name '*.java')

    cat > MANIFEST.MF <<EOF
Manifest-Version: 1.0
Bundle-ManifestVersion: 2
Bundle-Name: DBeaver-Neovim dummy
Bundle-SymbolicName: org.dbeaver.nvim.dummy
Bundle-Version: 1.0.0
Bundle-Activator: org.dbeaver.nvim.dummy.Activator
Import-Package: org.osgi.framework
EOF

    jar cfm $out MANIFEST.MF -C classes .
  '';
}
