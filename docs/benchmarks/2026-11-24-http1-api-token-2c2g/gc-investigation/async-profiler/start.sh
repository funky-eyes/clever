#!/bin/sh
set -eu
cd /tmp/bench
export CLEVER_CONFIG_FILE=/tmp/bench/clever.properties CLEVER_HOST=0.0.0.0 CLEVER_PORT=6011 CLEVER_H2C_ENABLED=true CLEVER_HTTP3_ENABLED=false CLEVER_TCP_TLS_ENABLED=false
export CLEVER_DB_DIALECT=h2 CLEVER_DB_URL='jdbc:h2:mem:h1diag;DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_LOWER=TRUE'
export CLEVER_JWT_SECRET="$(cat jwt)" CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN="$(cat bootstrap)"
export CLEVER_BOOTSTRAP_ADMIN_USERNAME=bench_admin CLEVER_BOOTSTRAP_ADMIN_PASSWORD="$(cat password)"
export CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS=10.42.0.226 CLEVER_SNAPSHOT_ENABLED=true CLEVER_WORKER_THREADS=2 CLEVER_AUTH_REQUIRED=true
exec java ${GC_FLAG:?} -XX:+UnlockDiagnosticVMOptions -XX:+DebugNonSafepoints -XX:+PreserveFramePointer -XX:+PrintCompilation -XX:+PrintInlining -Xlog:gc*,safepoint:file=/tmp/bench/gc.log:time,uptime,level,tags -XX:ActiveProcessorCount=2 -XX:MaxRAMPercentage=70 -jar /tmp/bench/candidate.jar
