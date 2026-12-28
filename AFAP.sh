#!/usr/bin/env bash
# Launch an existing Faster Rendering Java argument file without editing it.
set -euo pipefail
mod=$(cd -- "$(dirname -- "$0")" && pwd -P)
root=$(cd "$mod/../.." && pwd -P)
core=$root
if [[ -d "$root/starsector-core" ]]; then core="$root/starsector-core"; fi
source_file=${AFAP_ARGS:-"$core/Miko_Simple.txt"}
agent="$mod/agent/AFAPAgent.jar"
[[ -s $source_file && -s $agent ]] || {
    echo 'Missing agent or argument file. Set AFAP_ARGS to your Faster Rendering Java argument file.' >&2
    exit 1
}
case "$agent" in *'"'*|*\\*|*$'\n'*) echo 'Unsupported character in agent path.' >&2; exit 1 ;; esac
args=$(mktemp "$mod/.afap-launch.XXXXXXXX")
trap 'rm -f -- "$args"' EXIT
AFAP_AGENT="$agent" awk '
    /^[[:space:]]*"?-javaagent:.*AFAPAgent[.]jar/ { exit 1 }
    /^[[:space:]]*"?-javaagent:.*StarsectorPrepatcherAgent[.]jar/ && !fr { exit 1 }
    /^[[:space:]]*"?-javaagent:(.*\/)?fr(-linux)?[.]jar"?[[:space:]]*$/ {
        print
        print "\"-javaagent:" ENVIRON["AFAP_AGENT"] "\""
        fr++
        next
    }
    { print }
    END { if (fr != 1) exit 1 }
' "$source_file" > "$args" || {
    echo 'Expected one fr.jar or fr-linux.jar agent on its own line, before Prepatcher. Remove existing AFAP entries.' >&2
    exit 1
}
cd -- "$core"
java=${JAVA_HOME:+$JAVA_HOME/bin/}java
status=0
"$java" --enable-native-access=ALL-UNNAMED "@$args" "$@" || status=$?
if [[ $status == 79 ]]; then
    echo 'AFAP restore failed. Starting once with AFAP disabled.' >&2
    "$java" --enable-native-access=ALL-UNNAMED -Dafap.enabled=false "@$args" "$@"
else
    exit "$status"
fi
