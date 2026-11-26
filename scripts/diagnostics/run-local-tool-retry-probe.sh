#!/bin/sh
# Diagnostic for a JVM built from the current source; no Maven or native build.
set -eu
if [ "$#" -ne 1 ]; then
    printf '%s\n' 'usage: run-local-tool-retry-probe.sh <shaded-core-jar>' >&2
    exit 2
fi
case "$1" in /*) jar=$1 ;; *) jar=$(pwd)/$1 ;; esac
if [ ! -f "$jar" ] || [ -L "$jar" ]; then
    printf '%s\n' 'a regular shaded core jar is required' >&2
    exit 2
fi
: "${JAVA_HOME:?JAVA_HOME must point to GraalVM JDK 25}"
if ! "$JAVA_HOME/bin/java" -version 2>&1 | grep -q 'Oracle GraalVM 25'; then
    printf '%s\n' 'Oracle GraalVM JDK 25 is required' >&2
    exit 2
fi
root=$(CDPATH= cd -- "$(dirname -- "$0")/../.." && pwd)
tmp=$(mktemp -d "${TMPDIR:-/tmp}/clever-retry-probe.XXXXXXXX")
trap 'rm -rf "$tmp"' EXIT HUP INT TERM
# The shaded JAR supplies all runtime dependencies. core/target/classes, when
# present, takes precedence so this detects the currently compiled product code.
cp="$root/core/target/classes:$jar"
"$JAVA_HOME/bin/javac" -cp "$cp" -d "$tmp" "$root/scripts/diagnostics/icu/funkye/clever/localcatalog/LocalToolRetryProbe.java"
"$JAVA_HOME/bin/java" -cp "$tmp:$cp" icu.funkye.clever.localcatalog.LocalToolRetryProbe
