#!/usr/bin/env bash
# Sync a fresh Tessera build into the isolated ATM10 sandbox.
#
#   ./sync_test_env.sh              sync the newest build
#   ./sync_test_env.sh --run        sync, then start the server
#
# ----------------------------------------------------------------------------------------------
# WHAT MAY BE DELETED, AND WHAT MAY NOT
#
# libraries/ is NOT ours. It holds vanilla Minecraft, the ModLauncher, FML and every third party
# library the installer downloaded — roughly 130 MB with nothing to do with this build. An earlier
# version of this script removed the whole tree "to avoid stale artifacts" and took Minecraft with
# it; the server then failed at mod sorting with
#
#     Mod ID: 'minecraft' ... Actual version: '[MISSING]'
#
# which reads like a mod conflict and is not one. The only thing here that can go stale is our own
# engine, and it lives in exactly one place:
#
#     libraries/net/neoforged/neoforge/<version>-server-engine-stage-0/
#
# So: install, verify it landed, and only then remove OTHER versions of ours. Nothing outside that
# directory is ever touched.
#
# Requires JDK 21 for the installer, same as every other build step here.
set -euo pipefail

FORK="$(cd "$(dirname "$0")" && pwd)"
COMPANION="C:/Users/Admin/IdeaProjects/Server Engine 1.21.1 Neoforge/.claude/worktrees/tessera-phase-3-onboarding-158143"
ENV_DIR="C:/Users/Admin/Desktop/TESSERA_TEST_ENV"
ENGINE_DIR="$ENV_DIR/libraries/net/neoforged/neoforge"
JAVA="${JAVA_HOME:-}/bin/java"

if [ ! -x "$JAVA" ] && [ ! -x "$JAVA.exe" ]; then
  echo "JAVA_HOME must point at JDK 21. Try:" >&2
  echo '  export JAVA_HOME="/c/Program Files/Eclipse Adoptium/jdk-21.0.9.10-hotspot"' >&2
  exit 1
fi
if [ ! -d "$COMPANION" ]; then
  echo "Companion worktree not found: $COMPANION" >&2
  echo "The worktree was renamed or removed. Fix the path at the top of this file." >&2
  exit 1
fi

# Newest, never a fixed name. The version increments on every fork build.
INSTALLER=$(ls -t "$FORK/projects/neoforge/build/libs/"*installer.jar 2>/dev/null | head -1 || true)
if [ -z "$INSTALLER" ]; then
  echo "No installer jar. Build it first:  ./gradlew :neoforge:installerJar" >&2
  exit 1
fi
VERSION=$(basename "$INSTALLER" | sed 's/^neoforge-//; s/-installer\.jar$//')

COMPANION_JAR=$(ls -t "$COMPANION/build/libs/"*.jar 2>/dev/null | grep -v sources | head -1 || true)
if [ -z "$COMPANION_JAR" ]; then
  echo "No companion mod jar in $COMPANION/build/libs. Build it first: ./gradlew build" >&2
  exit 1
fi

echo
echo "  Tessera $VERSION  ->  $ENV_DIR"
echo "  engine     $(basename "$INSTALLER")"
echo "  companion  $(basename "$COMPANION_JAR")"
echo "             from $COMPANION"
echo

# Counted, not assumed. If this changes across the install, the installer touched the shared tree.
count_vanilla() { find "$ENV_DIR/libraries/net/minecraft" -name '*.jar' 2>/dev/null | wc -l | tr -d ' '; }
VANILLA_BEFORE=$(count_vanilla)

# mods/, config/, world/, user_jvm_args.txt and every library that is not ours all survive.
mkdir -p "$ENV_DIR/mods"
rm -f "$ENV_DIR"/neoforge-*-installer.jar "$ENV_DIR"/neoforge-*-installer.jar.log
cp "$INSTALLER" "$ENV_DIR/"

echo "  --- installer output ---------------------------------------------------------------"
# Output is NOT swallowed. The previous version sent this to /dev/null, which is why a failed
# install looked identical to a successful one until the server would not boot.
( cd "$ENV_DIR" && "$JAVA" -jar "$(basename "$INSTALLER")" --installServer )
echo "  ------------------------------------------------------------------------------------"
echo

# --- verify before removing anything ---------------------------------------------------------
if [ ! -f "$ENGINE_DIR/$VERSION/win_args.txt" ] && [ ! -f "$ENGINE_DIR/$VERSION/unix_args.txt" ]; then
  echo "The installer produced no args file for $VERSION. Nothing was pruned." >&2
  exit 1
fi

VANILLA_AFTER=$(count_vanilla)
if [ "$VANILLA_AFTER" = "0" ]; then
  echo "libraries/net/minecraft holds no jars. Vanilla Minecraft is missing and the server will" >&2
  echo "fail at mod sorting with \"Mod ID: 'minecraft' ... [MISSING]\"." >&2
  exit 1
fi

# --- now, and only now, remove OUR older versions ----------------------------------------------
if [ -d "$ENGINE_DIR" ]; then
  for dir in "$ENGINE_DIR"/*; do
    [ -d "$dir" ] || continue
    if [ "$(basename "$dir")" != "$VERSION" ]; then
      echo "  pruning stale engine $(basename "$dir")"
      rm -rf "$dir"
    fi
  done
fi

# One companion jar, always under the same name, so an old build cannot linger beside a new one.
rm -f "$ENV_DIR/mods/tessera-companion"*.jar
cp "$COMPANION_JAR" "$ENV_DIR/mods/tessera-companion.jar"

if [ ! -f "$ENV_DIR/user_jvm_args.txt" ]; then
  cat > "$ENV_DIR/user_jvm_args.txt" <<'ARGS'
-Xms6G
-Xmx10G
-Dneoforge.tessera.parallel=true
# Ownership defaults to LOG, which inventories every violating path in one run.
# STRICT throws on the first one and shows you exactly one per boot.
# -Dneoforge.tessera.ownership=STRICT
# Tracker shadow is OFF here on purpose. ATM10 is for finding mod conflicts; leave the index
# comparison to a small pack where a crash means the index and not a mixin fight.
# -Dneoforge.tessera.trackerShadow=true
ARGS
  echo "  wrote a starting user_jvm_args.txt — read it before the first run"
fi
[ -f "$ENV_DIR/eula.txt" ] || echo "eula=true" > "$ENV_DIR/eula.txt"

echo
echo "  --- what is now in the sandbox ---"
echo "  [ok] engine $VERSION installed"
echo "  [ok] vanilla jars under libraries/net/minecraft: $VANILLA_BEFORE before, $VANILLA_AFTER after"
echo "  [ok] companion jar   $(ls -l "$ENV_DIR/mods/tessera-companion.jar" | awk '{print $5}') bytes"
echo "  [ok] engine versions present:"
for dir in "$ENGINE_DIR"/*; do [ -d "$dir" ] && echo "       $(basename "$dir")"; done
echo
echo "  Tessera flags in user_jvm_args.txt:"
grep 'neoforge\.tessera' "$ENV_DIR/user_jvm_args.txt" || echo "  (none — parallel ticking will be OFF)"
echo
echo "  synced."
echo

if [ "${1:-}" = "--run" ]; then
  ARGS_FILE="libraries/net/neoforged/neoforge/$VERSION/win_args.txt"
  [ -f "$ENV_DIR/$ARGS_FILE" ] || ARGS_FILE="libraries/net/neoforged/neoforge/$VERSION/unix_args.txt"
  ( cd "$ENV_DIR" && exec "$JAVA" @user_jvm_args.txt @"$ARGS_FILE" --nogui )
fi
