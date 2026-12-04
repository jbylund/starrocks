#!/usr/bin/env bash
# Watch the two upstream methods that fe-pg mirrors or drives:
#   MySQLReadListener.handleRequest(RequestPackage)  (fe-pg's read loop mirrors it)
#   ConnectProcessor.processOnce(RequestPackage)
# Lists the upstream commits in OLD..NEW that touched either method body (git log -L, so unrelated edits to the
# same files are not reported). Exit 0 and prints nothing special when unchanged; exit 3 when something changed,
# so the nightly job can file an issue for WS2 even when the build is green.
#
#   watch_entrypoints.sh OLD NEW      e.g. OLD=the upstream commit merged last night, NEW=upstream/main
set -euo pipefail
OLD=${1:?usage: watch_entrypoints.sh OLD NEW}
NEW=${2:?usage: watch_entrypoints.sh OLD NEW}

READ_LISTENER=fe/fe-core/src/main/java/com/starrocks/mysql/nio/MySQLReadListener.java
PROCESSOR=fe/fe-core/src/main/java/com/starrocks/qe/ConnectProcessor.java
# -L takes POSIX regexes: parentheses are written as [(].
changed=$(
    git log -L "/void handleRequest[(]RequestPackage/,/^    }\$/:$READ_LISTENER" -s --format='MySQLReadListener.handleRequest: %h %s' "$OLD..$NEW"
    git log -L "/public void processOnce[(]RequestPackage/,/^    }\$/:$PROCESSOR" -s --format='ConnectProcessor.processOnce(RequestPackage): %h %s' "$OLD..$NEW"
)
if [ -n "$changed" ]; then
    echo "upstream changed a watched entry point between $OLD and $NEW:"
    echo "$changed"
    exit 3
fi
echo "watched entry points unchanged between $OLD and $NEW"
