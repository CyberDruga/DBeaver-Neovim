#!/usr/bin/env bash
# M1b dev loop: run the flake-built DBeaver against the maven-built plugin
# jar WITHOUT rebuilding any nix derivation. Equinox reads bundles.info from
# the configuration area; we seed a writable per-user config area from the
# store tree and point it at the freshly built jar with an absolute path.
#
#   nix build .#dbeaver-nvim          # once (result/ tree)
#   mvn -q package                    # rebuild the plugin
#   ./dbeaver-dev.sh                  # run with the new plugin
#
# Every run's full output is collected under ~/.local/share/dbeaver-nvim/logs/
# (run-<timestamp>.log; 'latest' always points at the newest) for later
# analysis of intermittent bugs. Extra args are passed to dbeaver, e.g.:
#   ./dbeaver-dev.sh -console
set -e
ROOT="$(cd "$(dirname "$0")" && pwd)"
DB="$ROOT/result/opt/dbeaver"
[ -d "$DB" ] || { echo "run 'nix build .#dbeaver-nvim' first (missing $DB)" >&2; exit 1; }

DATA="$HOME/.local/share/dbeaver-nvim"
CFG="$DATA/dev-configuration"

# Seed a writable configuration area (once)
if [ ! -d "$CFG" ]; then
  mkdir -p "$CFG"
  cp -rL "$DB/configuration/." "$CFG/"
  chmod -R u+w "$CFG"
fi
# p2 data area is referenced as @config.dir/../p2 in config.ini
[ -e "$DATA/p2" ] || cp -rL "$DB/p2" "$DATA/p2"
chmod -R u+w "$DATA/p2" 2>/dev/null || true

# Inject the maven-built jar (idempotent: replace our line each run)
JAR=$(ls "$ROOT"/org.dbeaver.nvim/target/org.dbeaver.nvim-*.jar 2>/dev/null | head -1)
[ -n "$JAR" ] || { echo "no plugin jar; run 'mvn -q package' first" >&2; exit 1; }
JAR=$(realpath "$JAR")
VERSION=$(unzip -p "$JAR" META-INF/MANIFEST.MF | sed 's/^ //' | tr -d '\r' | grep -m1 '^Bundle-Version:' | cut -d: -f2 | tr -d ' ')

INFO="$CFG/org.eclipse.equinox.simpleconfigurator/bundles.info"
grep -v '^org.dbeaver.nvim,' "$INFO" > "$INFO.tmp" || true
echo "org.dbeaver.nvim,$VERSION,$JAR,4,true" >> "$INFO.tmp"
mv "$INFO.tmp" "$INFO"

# Drop the OSGi bundle cache so a rebuilt jar (same version) is re-read
rm -rf "$CFG/org.eclipse.osgi/.manager" 2>/dev/null || true

echo "[dbeaver-dev] plugin: $JAR (version $VERSION)"
export DBEAVER_NVIM_DEBUG=1   # always collect the forward-chain traces

# log collection: every run saved + latest symlink
LOGS="$DATA/logs"
mkdir -p "$LOGS"
TS=$(date +%Y%m%d-%H%M%S)
LOGFILE="$LOGS/run-$TS.log"
ln -sfn "$LOGFILE" "$LOGS/latest"
echo "[dbeaver-dev] logging to $LOGFILE (and $LOGS/latest)"

# live view + collected file (tee); propagate dbeaver's exit code
set +e
"$ROOT/result/bin/dbeaver" -configuration "file:$CFG" -consoleLog "$@" 2>&1 | tee -a "$LOGFILE"
exit ${PIPESTATUS[0]}
