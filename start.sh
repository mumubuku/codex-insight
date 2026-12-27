#!/bin/sh
# Run in the foreground. The JVM receives Ctrl+C directly.
set -eu

fail() {
    printf '%s\n' "$1" >&2
    exit 1
}

CDPATH= cd -P -- "$(dirname -- "$0")"
port=${INSIGHT_PORT:-17836}
case "$port" in
    *[!0-9]*|0*|??????*) fail 'Set INSIGHT_PORT to a number between 1 and 65535.' ;;
esac
[ "$port" -le 65535 ] || fail 'Set INSIGHT_PORT to a number between 1 and 65535.'
export INSIGHT_PORT="$port"
export INSIGHT_TRAY="${INSIGHT_TRAY:-true}"
# The application resolves CODEX_HOME and INSIGHT_DATA from the environment.
[ -n "${CODEX_HOME:-}" ] || unset CODEX_HOME
[ -n "${INSIGHT_DATA:-}" ] || unset INSIGHT_DATA

jar="$PWD/codex-insight.jar"
[ -r "$jar" ] || fail 'Missing codex-insight.jar. Download the runtime ZIP or run sh build.sh first.'
java_bin=${INSIGHT_JAVA:-}
if [ -z "$java_bin" ]; then
    home=${JAVA8_HOME:-${JAVA_HOME:-}}
    if [ -z "$home" ] && [ -x /usr/libexec/java_home ]; then
        home=$(/usr/libexec/java_home -F -v 1.8 2>/dev/null || true)
    fi
    java_bin=${home:+"$home/bin/"}java
fi
command -v "$java_bin" >/dev/null 2>&1 || fail 'Java was not found. Set INSIGHT_JAVA to the full path of the Java executable.'
printf 'Codex Insight   http://127.0.0.1:%s/\nPress Ctrl+C to stop.\n' "$port"
exec "$java_bin" -Xms32m -Xmx320m -Dfile.encoding=UTF-8 -jar "$jar"
