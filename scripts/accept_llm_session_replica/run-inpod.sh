#!/bin/sh
# Runs INSIDE the app pod: synthetic upstream + two real gateway JVMs + the HTTP driver on ONE database.
# Reads generated credentials from /secrets (a mounted Kubernetes Secret) and never echoes them.
#
# The DRIVER is the authority on success: it asserts every phase's invariants and exits non-zero on
# any violation. This script only (a) runs the driver, (b) prints its output, and (c) reports one
# STEP line per phase by trusting the driver's non-zero exit. It never re-parses driver stdout with
# substring/sed checks that could mask a failure, and it declares no success it did not observe.
#
# Usage: run-inpod.sh <postgresql|mysql> <postgres-pod-ip> <mysql-pod-ip>
set -eu
WORKDIR=$(cd "$(dirname "$0")" && pwd)
export SCENARIO_WORK_DIR="${WORKDIR}"
DIALECT="$1"
PGHOST="$2"
MYSQLHOST="$3"
ADMIN=$(cat /secrets/admin)
JWT=$(cat /secrets/jwt)
ENC=$(cat /secrets/enc)
if [ "${DIALECT}" = "postgresql" ]; then
  DBPW=$(cat /secrets/postgres)
else
  DBPW=$(cat /secrets/mysql)
fi
DBUSER="clever"
if [ "${DIALECT}" = "postgresql" ]; then
  DBURL="jdbc:postgresql://${PGHOST}:5432/clever_test"
else
  DBURL="jdbc:mysql://${MYSQLHOST}:3306/clever_test?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC"
fi
export DBTEST_URL="${DBURL}" DBTEST_USER="${DBUSER}" DBTEST_PASS="${DBPW}" ADMIN_PW="${ADMIN}"
CP="app:classes:libs/*"
LOG="${WORKDIR}/run.log"
: > "${LOG}"
say() { echo "$@" | tee -a "${LOG}"; }
fail() { say "FAILFAIL $*"; exit 1; }

# Tear down the background processes this script started, on every exit path.
GW1=""; GW2=""; MOCK_PID=""
cleanup() {
  rc=$?
  [ -n "${GW1}" ] && kill "${GW1}" 2>/dev/null || true
  [ -n "${GW2}" ] && kill "${GW2}" 2>/dev/null || true
  [ -n "${MOCK_PID}" ] && kill "${MOCK_PID}" 2>/dev/null || true
  return "${rc}"
}
trap cleanup EXIT INT TERM

# Run one driver mode. The driver writes a named verdict; its exit status IS the verdict. We mirror
# its output to the log and fail the whole script on a non-zero exit. No stdout substring parsing.
# Guarded with if/else so `set -e` never aborts before we mirror the driver's own FAILFAIL line.
run() {
  mode=$1
  shift
  if java -cp "${CP}" Http436 "${mode}" "$@" > "${WORKDIR}/phase-${mode}.out" 2>&1; then
    rc=0
  else
    rc=$?
  fi
  cat "${WORKDIR}/phase-${mode}.out" | tee -a "${LOG}"
  return "${rc}"
}

# ---- wait for the database with the real driver, then initialise schema once ----
java -cp "${CP}" Http436 dbwait 180 >> "${LOG}" 2>&1 || fail "database not reachable"
grep -q '^DB_READY ' "${LOG}" || fail "database readiness not confirmed"
say "STEP db_ready = $(grep -E '^DB_READY ' "${LOG}" | tail -1 | sed 's/^DB_READY //') [PASS]"
java -cp "${CP}" Http436 dbinit >> "${LOG}" 2>&1 || fail "schema init failed"
grep -q '^DBINIT_OK ' "${LOG}" || fail "schema init did not report DBINIT_OK"
say "STEP schema_init = $(grep -E '^DBINIT_OK ' "${LOG}" | tail -1 | sed 's/^DBINIT_OK //') [PASS]"

launch() { # port logfile
  port=$1
  logf=$2
  env -i PATH="$PATH" HOME="$HOME" \
    CLEVER_HOST=127.0.0.1 CLEVER_PORT="$port" CLEVER_HTTP3_ENABLED=false \
    CLEVER_DB_DIALECT="${DIALECT}" CLEVER_DB_URL="${DBURL}" CLEVER_DB_USER="${DBUSER}" CLEVER_DB_PASSWORD="${DBPW}" \
    CLEVER_JWT_SECRET="${JWT}" CLEVER_ENCRYPTION_KEY="${ENC}" \
    CLEVER_BOOTSTRAP_ADMIN_USERNAME=smoke CLEVER_BOOTSTRAP_ADMIN_PASSWORD="${ADMIN}" \
    CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS=127.0.0.1 \
    CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS=300 \
    java -Xmx448m -cp "${CP}" icu.funkye.clever.CleverApplication > "${logf}" 2>&1 &
  echo $!
}

# ---- synthetic upstream (counts are read back atomically through /control/status) ----
java -cp "${CP}" MockUpstream > "${WORKDIR}/upstream.log" 2>&1 &
MOCK_PID=$!
i=0
while [ $i -lt 50 ]; do
  grep -q READY "${WORKDIR}/upstream.log" 2>/dev/null && break
  sleep 0.2
  i=$((i+1))
done
UP_PORT=$(sed -n 's/^READY //p' "${WORKDIR}/upstream.log")
[ -n "${UP_PORT}" ] || fail "upstream did not start"
UP_BASE="http://127.0.0.1:${UP_PORT}/v1"
CTL_BASE="http://127.0.0.1:${UP_PORT}"
say "STEP upstream = port ${UP_PORT} [PASS]"

# ---- two independent gateway JVMs, started serially so built-in role seeding cannot race ----
GW1=$(launch 19111 "${WORKDIR}/gw1.log")
java -cp "${CP}" Http436 wait "http://127.0.0.1:19111" 180 >> "${LOG}" 2>&1 || { tail -40 "${WORKDIR}/gw1.log" >> "${LOG}"; fail "gateway 1 not ready"; }
GW2=$(launch 19112 "${WORKDIR}/gw2.log")
java -cp "${CP}" Http436 wait "http://127.0.0.1:19112" 180 >> "${LOG}" 2>&1 || { tail -40 "${WORKDIR}/gw2.log" >> "${LOG}"; fail "gateway 2 not ready"; }
grep -m1 "Clever started" "${WORKDIR}/gw1.log" | sed 's/^/gw1: /' | tee -a "${LOG}"
grep -m1 "Clever started" "${WORKDIR}/gw2.log" | sed 's/^/gw2: /' | tee -a "${LOG}"
say "STEP gateways = gw1(19111) gw2(19112) storage=jdbc/${DIALECT} [PASS]"

# ===================== setup =====================
run setup "http://127.0.0.1:19111" "${UP_BASE}" 100000 || fail "setup failed"
SETUP=$(grep '^SETUP ' "${WORKDIR}/phase-setup.out" | tail -1) || fail "setup did not report"
TEAM=$(echo "${SETUP}" | sed -n 's/.*team=\([^ ]*\).*/\1/p')
[ -n "${TEAM}" ] || fail "setup did not return a team id"
say "STEP setup = team ${TEAM} (delegated token + unrelated principals + pricing + budget read back) [PASS]"

# ===================== 2a: unrelated admin login mid-flight =====================
# Proves: a fresh session on the peer gateway is accepted by that gateway's JDBC management auth
# (/auth/sessions) WHILE an LLM request is in flight on gateway 1, and the in-flight request stays
# 200 (not 409). It does NOT observe LLM snapshot publication on the peer; the driver prints that
# limitation explicitly (LLM_SNAPSHOT_PUBLICATION_ON_PEER observed=false). The driver asserts the
# per-phase invariants (all 200, upstream hits==requests, ledger==requests) itself.
run inflight-login "http://127.0.0.1:19111" "http://127.0.0.1:19112" "${CTL_BASE}" || fail "2a inflight-login failed (driver assertion)"
say "STEP 2a_inflight_login_mgmt_auth = gateway2 session accepted by gateway1 management auth while an LLM request was in flight; in-flight stayed 200 (no 409); LLM snapshot publication on peer NOT directly observed [PASS]"

# ===================== 2b: real cross-replica revocation =====================
# The driver asserts: pre-revoke 200; in-flight request returns 409/policy_changed/unknown with
# x-should-retry=false (already sent, not retried); both gateways then refuse with 401 and zero
# upstream dispatch; and the ledger settles usage==attempts==success==spend==2 exactly.
run revoke "http://127.0.0.1:19111" "http://127.0.0.1:19112" "${CTL_BASE}" || fail "2b revoke failed (driver assertion)"
say "STEP 2b_cross_replica_revoke = in-flight 409 policy_changed/unknown x_should_retry=false; both gateways 401; zero upstream dispatch; ledger exactly 2 settled [PASS]"

# ===================== 2c: performance, with/without unrelated session activity =====================
run budget "http://127.0.0.1:19111" 100000 || fail "budget top-up (without) failed"
run traffic "http://127.0.0.1:19111" "http://127.0.0.1:19112" "${CTL_BASE}" 16 without || fail "traffic (without) failed (driver assertion)"
say "STEP 2c_no_session = steady load, all 200, upstream==requests==settled ledger [PASS]"

run budget "http://127.0.0.1:19111" 100000 || fail "budget top-up (with) failed"
run traffic "http://127.0.0.1:19111" "http://127.0.0.1:19112" "${CTL_BASE}" 16 with || fail "traffic (with) failed (driver assertion)"
say "STEP 2c_with_session = steady load during repeated unrelated admin logins, all 200, logins>0, upstream==requests==settled ledger [PASS]"

# ===================== 2d: concurrency load with UNRELATED principal changes =====================
# Steady LLM load on both gateways on the delegated token begins first; only once requests are in
# flight does the driver change OTHER principals (a second admin logs in on both replicas; a
# dedicated other user's team role is round-tripped viewer<->developer). It never touches the
# caller's own user, token or grants. If any 409 policy_changed is observed the driver prints the
# full report (count, coinciding changes, status distribution, upstream count, ledger) AND exits
# non-zero; the load is not tuned to hide it.
run budget "http://127.0.0.1:19111" 100000 || fail "budget top-up (unrelated) failed"
run traffic "http://127.0.0.1:19111" "http://127.0.0.1:19112" "${CTL_BASE}" 16 unrelated || fail "2d unrelated traffic failed: unrelated role changes fenced in-flight LLM requests (see UNRELATED_409_DETAIL); not presented as passed"
say "STEP 2d_unrelated_no_policy_change = unrelated role changes concurrent with LLM load, all 200, changes>0, upstream==requests==settled ledger [PASS]"

say "RUN COMPLETE"
