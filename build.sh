#!/bin/sh
set -eu

fail() {
    printf '%s\n' "$1" >&2
    exit 1
}

CDPATH= cd -P -- "$(dirname -- "$0")"
home=${JAVA8_HOME:-${JAVA_HOME:-}}
if [ -z "$home" ] && [ -x /usr/libexec/java_home ]; then
    home=$(/usr/libexec/java_home -F -v 1.8 2>/dev/null || true)
fi
if [ -n "$home" ]; then
    [ -x "$home/bin/java" ] && [ -x "$home/bin/javac" ] ||
        fail 'Set JAVA8_HOME to an installed JDK 8 directory.'
    export JAVA_HOME="$home"
    export PATH="$JAVA_HOME/bin:$PATH"
fi

# Check the runtime, compiler and Maven JVM before modifying build outputs.
jvm=$(java -version 2>&1) || fail 'Cannot run java. Set JAVA8_HOME to a JDK 8 directory.'
compiler=$(javac -version 2>&1) || fail 'Cannot run javac. Set JAVA8_HOME to a JDK 8 directory.'
printf '%s\n%s\n' "$jvm" "$compiler"
case "$jvm" in
    *'version "1.8.'*) ;;
    *) fail 'Java 8 is required. Set JAVA8_HOME to a JDK 8 directory.' ;;
esac
case "$compiler" in
    *'javac 1.8.'*) ;;
    *) fail 'The compiler must be javac 8. Check JAVA8_HOME and PATH.' ;;
esac
mvn=${INSIGHT_MAVEN:-mvn}
report=$("$mvn" -version 2>&1) || fail 'Cannot run Maven. Set INSIGHT_MAVEN to the full path of mvn.'
printf '%s\n' "$report"
case "$report" in
    *'Java version: 1.8.'*) ;;
    *) fail 'Maven must run on Java 8. Check JAVA_HOME and the Maven launcher.' ;;
esac
command -v npm >/dev/null 2>&1 && command -v node >/dev/null 2>&1 ||
    fail 'Install Node.js and npm before building the frontend.'
(
    cd frontend
    npm ci --ignore-scripts --no-audit --no-fund
    node --test tests/*.test.js
    npm run build
)
"$mvn" clean package
cp target/codex-insight.jar codex-insight.jar
printf '%s\n' 'Build complete. Run sh start.sh to launch Codex Insight.'
