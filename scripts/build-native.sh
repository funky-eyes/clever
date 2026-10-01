#!/usr/bin/env sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
JAVA_BIN=${JAVA_HOME:+$JAVA_HOME/bin/java}
NATIVE_IMAGE=${JAVA_HOME:+$JAVA_HOME/bin/native-image}
if [ -z "${JAVA_BIN:-}" ] || [ ! -x "$JAVA_BIN" ]; then JAVA_BIN=$(command -v java || true); fi
if [ -z "${NATIVE_IMAGE:-}" ] || [ ! -x "$NATIVE_IMAGE" ]; then NATIVE_IMAGE=$(command -v native-image || true); fi
if [ -z "${JAVA_BIN:-}" ] || [ -z "${NATIVE_IMAGE:-}" ]; then
  echo "GraalVM java/native-image is required" >&2; exit 2
fi
VENDOR=$($JAVA_BIN -XshowSettings:properties -version 2>&1 | awk -F'= ' '/java.vendor =/{print $2; exit}')
VERSION=$($JAVA_BIN -XshowSettings:properties -version 2>&1 | awk -F'= ' '/java.specification.version =/{print $2; exit}')
MAJOR=${VERSION#1.}; MAJOR=${MAJOR%%.*}
case "$VENDOR" in *GraalVM*|*Oracle*) ;; *)
  if ! "$NATIVE_IMAGE" --version 2>&1 | grep -qi graal; then echo "GraalVM toolchain is required (vendor=$VENDOR)" >&2; exit 2; fi;;
esac
if [ "$MAJOR" -lt 23 ]; then
  echo "Strict native gate requires GraalVM JDK 23+ for exact reachability metadata (found $VERSION)" >&2; exit 2
fi
MVN=$(command -v mvn || true)
if [ -z "$MVN" ]; then echo "Maven 3.6+ is required" >&2; exit 2; fi
cd "$ROOT"
./scripts/check-native-image-metadata.sh
./scripts/check-native-image-dynamic-features.py

set -- -B -ntp -Pnative
if [ "${CLEVER_REUSE_JVM_TEST_OUTPUT:-0}" = "1" ]; then
  if [ ! -d console/target/frontend-dist ]; then
    echo "CLEVER_REUSE_JVM_TEST_OUTPUT=1 requires prior JVM test output under console/target/frontend-dist" >&2
    exit 2
  fi
  # The preceding JVM gate already ran the test lifecycle and frontend generate/process-resources phases.
  # Reuse those outputs during the native package pass instead of rebuilding npm assets and test classes.
  set -- "$@" -Dmaven.test.skip=true -Dskip.installnodenpm -Dskip.npm
else
  set -- "$@" -DskipTests
fi
exec "$MVN" "$@" package
