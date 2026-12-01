#!/usr/bin/env bash
# Tessera — VPS launcher. Run under screen or tmux, not nohup: the console banner and
# colours need a terminal, and a redirected stdout deliberately turns them off.
set -e
cd "$(dirname "$0")"

VERSION=21.1.273-server-engine-stage-0
ARGS="libraries/net/neoforged/neoforge/${VERSION}/unix_args.txt"

if [ ! -f "$ARGS" ]; then
  echo "No $ARGS — run the installer first:" >&2
  echo "  java -jar neoforge-${VERSION}-installer.jar --installServer" >&2
  exit 1
fi

exec java @user_jvm_args.txt @"$ARGS" --nogui
