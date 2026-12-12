#!/usr/bin/env bash
# M2 test runner: msgpack unit tests + headless nvim integration test.
# Plain javac/java against the bundle's target/classes (see CHANGELOG:
# no Tycho test infra for a personal tool).
set -e
cd "$(dirname "$0")"

CLASSES=org.dbeaver.nvim/target/classes

echo "=== build bundle ==="
nix develop -c mvn -q package
[ -d "$CLASSES" ] || { echo "bundle build failed" >&2; exit 1; }

rm -rf tmp/test-classes
mkdir -p tmp/test-classes

# org.eclipse.text provides a headless IDocument implementation (Document)
# for the sync tests; jars come from the flake-built DBeaver tree.
TEXT_JAR=$(echo result/opt/dbeaver/plugins/org.eclipse.text_*.jar)
COMMON_JAR=$(echo result/opt/dbeaver/plugins/org.eclipse.equinox.common_*.jar)
OSGI_JAR=$(echo result/opt/dbeaver/plugins/org.eclipse.osgi_*.jar)
SWT_JAR=$(echo result/opt/dbeaver/plugins/org.eclipse.swt.gtk.linux.*.jar)
[ -f "$TEXT_JAR" ] || { echo "run 'nix build .#dbeaver-nvim' first (missing $TEXT_JAR)" >&2; exit 1; }
SYNC_CP="$TEXT_JAR:$COMMON_JAR:$OSGI_JAR:$SWT_JAR"

javac -cp "$CLASSES:$SYNC_CP" -d tmp/test-classes $(find tests -name '*.java')

echo "=== MsgPackTest ==="
java -cp "$CLASSES:tmp/test-classes" org.dbeaver.nvim.tests.MsgPackTest

echo "=== NvimIntegrationTest ==="
java -cp "$CLASSES:tmp/test-classes" org.dbeaver.nvim.tests.NvimIntegrationTest "${1:-nvim}"

echo "=== BufferSyncTest ==="
java -cp "$CLASSES:$SYNC_CP:tmp/test-classes" org.dbeaver.nvim.tests.BufferSyncTest "${1:-nvim}"

echo "=== KeyTranslatorTest ==="
java -cp "$CLASSES:$SYNC_CP:tmp/test-classes" org.dbeaver.nvim.tests.KeyTranslatorTest

echo "=== SwtVisualTest ==="
java -cp "$CLASSES:$SYNC_CP:tmp/test-classes" org.dbeaver.nvim.tests.SwtVisualTest "${1:-nvim}"

echo "=== NvimCoreTest ==="
java -cp "$CLASSES:$SYNC_CP:tmp/test-classes" org.dbeaver.nvim.tests.NvimCoreTest "${1:-nvim}"

echo "=== ALL TESTS PASS ==="
