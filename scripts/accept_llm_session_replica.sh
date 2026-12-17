#!/bin/bash
# Issue #436 acceptance — HTTP 409 policy_changed on an unrelated new administrator login.
#
# An interactive administrator session created mid-flight must NOT fence an in-flight LLM
# request that is authenticated with a pre-existing human-delegated, team-scoped API token;
# a real revocation still must (explicit unknown-outcome, no retry, zero upstream calls next,
# exactly-once usage settlement). This script reproduces the scenario end to end on real
# PostgreSQL 16 and real MySQL 8 with TWO independent gateway JVMs per database and a
# synthetic upstream whose response can be deterministically frozen.
#
# It builds the run bundle from THIS checkout (compiles the driver under
# scripts/accept_llm_session_replica against freshly built core classes and the Maven dependency
# classpath) and then runs two throwaway-database scenarios in ONE temporary namespace that it
# creates and deletes itself. All credentials are generated at run time and passed to the pods only
# through a Kubernetes Secret; nothing secret is ever printed or written to disk outside the
# read-only Secret mount (the app work volume is memory-backed, so tokens never persist on the node).
#
# Prerequisites:
#   * GraalVM JDK 25 (verified at startup) and Maven with offline dependencies (mvn -o).
#   * kubectl access to an amd64 cluster able to pull the images named below.
#
# Environment / options (all optional except cluster access):
#   CLEVER_KUBECTL_SSH       "user@host" to run kubectl over ssh (omit to use local kubectl)
#   CLEVER_KUBECTL_SSH_PORT  ssh port for CLEVER_KUBECTL_SSH (default 22)
#   ACCEPT_EVIDENCE_DIR      where logs/evidence are written (default build/accept-llm-session-replica/<label>)
#   LABEL                    evidence label / log prefix (default accept436)
#   CLEVER_ACCEPT_APP_IMAGE  app pod image (default ghcr.io/graalvm/jdk-community:25i4-25.0.4.1.1)
#   CLEVER_ACCEPT_PG_IMAGE   PostgreSQL image (default postgres:16)
#   CLEVER_ACCEPT_MYSQL_IMAGE MySQL image (default mysql:8.0)
#
# Exit status is non-zero if any step or check fails. Every check prints its own "STEP ..." line.
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_DIR=$(cd "${SCRIPT_DIR}/.." && pwd)
ASSET_DIR="${SCRIPT_DIR}/accept_llm_session_replica"

LABEL="${LABEL:-accept436}"
OUT="${ACCEPT_EVIDENCE_DIR:-${REPO_DIR}/build/accept-llm-session-replica/${LABEL}}"
RUN_ID="$(openssl rand -hex 6)"
NS="clever-436-${RUN_ID}"
SSH_PORT="${CLEVER_KUBECTL_SSH_PORT:-22}"
APP_IMAGE="${CLEVER_ACCEPT_APP_IMAGE:-ghcr.io/graalvm/jdk-community:25i4-25.0.4.1.1}"
PG_IMAGE="${CLEVER_ACCEPT_PG_IMAGE:-postgres:16}"
MY_IMAGE="${CLEVER_ACCEPT_MYSQL_IMAGE:-mysql:8.0}"

if [ -n "${CLEVER_KUBECTL_SSH:-}" ]; then
  # Re-quote every argument so shell metacharacters inside `sh -c '...'` survive the ssh re-join.
  kube() { ssh -o BatchMode=yes -o ConnectTimeout=8 -o LogLevel=ERROR -p "${SSH_PORT}" "${CLEVER_KUBECTL_SSH}" "$(printf '%q ' "$@")"; }
else
  kube() { "$@"; }
fi
log() { echo "$*" | tee -a "${OUT}/${LABEL}.log"; }
fail() { log "FAILFAIL $*"; exit 1; }

mkdir -p "${OUT}"
BUILD_DIR=""
CP_FILE=""
NS_CREATED=0
cleanup() {
  rc=$?
  log "cleanup starting (trigger rc=${rc})"
  deleted="no (this run did not create it)"
  # Delete ONLY the namespace this run created and can prove it owns via its label.
  if [ "${NS_CREATED}" -eq 1 ]; then
    if label=$(kube kubectl get namespace "${NS}" --ignore-not-found -o jsonpath='{.metadata.labels.clever-436-run-id}'); then
      if [ "${label}" = "${RUN_ID}" ]; then
        if kube kubectl delete namespace "${NS}" --wait=true --timeout=180s 2>&1 | tee "${OUT}/${LABEL}-cleanup.log"; then
          deleted="yes (owned label ${RUN_ID})"
          # Confirm the namespace is actually gone. A failed check is a cleanup failure, NOT evidence
          # that it is gone: capture output and status separately and require an empty result + zero.
          if remaining_ns=$(kube kubectl get namespace "${NS}" --ignore-not-found -o name --request-timeout=10s 2>/dev/null); then
            if [ -n "${remaining_ns}" ]; then
              log "FAILFAIL cleanup could not confirm namespace ${NS} is gone"
              [ "${rc}" -eq 0 ] && rc=1
              deleted="no (delete returned but namespace still present)"
            fi
          else
            log "FAILFAIL cleanup could not verify namespace ${NS} is gone (verification query failed)"
            [ "${rc}" -eq 0 ] && rc=1
            deleted="no (verification failed)"
          fi
        else
          log "FAILFAIL namespace delete failed for ${NS}"
          [ "${rc}" -eq 0 ] && rc=1
          deleted="no (delete command failed)"
        fi
      else
        log "FAILFAIL namespace ${NS} is not owned by this run (label '${label}' != run '${RUN_ID}'); left untouched"
        [ "${rc}" -eq 0 ] && rc=1
        deleted="no (ownership not confirmed)"
      fi
    else
      log "FAILFAIL cannot read namespace ${NS} label to confirm ownership"
      [ "${rc}" -eq 0 ] && rc=1
      deleted="no (ownership check failed)"
    fi
  fi
  { echo "deleted-namespace=${NS}: ${deleted}"; } | tee -a "${OUT}/${LABEL}-cleanup.log"
  if [ -n "${BUILD_DIR}" ]; then rm -rf "${BUILD_DIR}"; fi
  # Removed here as well, so a classpath file left by a failed build does not outlive the run.
  if [ -n "${CP_FILE:-}" ] && [ -f "${CP_FILE}" ]; then rm -f "${CP_FILE}"; fi
  # A trap's return value is discarded, so the status is passed by an explicit exit. Exiting inside the EXIT
  # trap does not run the trap again.
  exit "${rc}"
}
trap cleanup EXIT

# ------------------------------------------------------------------ toolchain check
log "STEP toolchain = verifying GraalVM JDK 25"
JAVA_PROPS=$(java -XshowSettings:properties -version 2>&1)
JAVA_SPEC=$(echo "${JAVA_PROPS}" | sed -n 's/.*java.specification.version = //p' | head -1)
JAVA_VV=$(echo "${JAVA_PROPS}" | sed -n 's/.*java.vendor.version = //p' | head -1)
[ "${JAVA_SPEC}" = "25" ] || fail "java specification version is not 25: '${JAVA_SPEC}'"
echo "${JAVA_VV}" | grep -qi 'graalvm' || fail "java is not GraalVM (java.vendor.version='${JAVA_VV}')"
log "STEP toolchain = GraalVM JDK ${JAVA_SPEC} (${JAVA_VV}) [PASS]"

# ------------------------------------------------------------------ build the bundle from source
log "STEP build = assembling bundle from ${REPO_DIR}"
CP_FILE=$(mktemp)
# Both Maven runs work on the checkout this script belongs to, wherever the caller started it.
( cd "${REPO_DIR}" && mvn -o -B -ntp -q -pl core dependency:build-classpath -Dmdep.includeScope=runtime \
    -Dmdep.outputFile="${CP_FILE}" ) >> "${OUT}/${LABEL}-build.log" 2>&1 \
  || fail "dependency:build-classpath failed (see ${OUT}/${LABEL}-build.log)"
# Always build the current checkout so stale core/target/classes cannot mask a source change.
log "STEP build = compiling current core sources (main) offline"
( cd "${REPO_DIR}" && mvn -o -B -ntp -pl core -am -Dskip.installnodenpm -Dskip.npm \
    -Dspotless.check.skip=true -DskipTests compile ) >> "${OUT}/${LABEL}-build.log" 2>&1 \
  || fail "offline compile failed (see ${OUT}/${LABEL}-build.log)"
[ -f "${REPO_DIR}/core/target/classes/icu/funkye/clever/CleverApplication.class" ] \
  || fail "core/target/classes is not built"

# The classpath file is ':'-separated and may or may not end with a newline; do NOT trust `cat`/read
# loops that drop a final line lacking a newline. Enumerate non-empty fields with awk (portable to
# bash 3.2), which emits each jar on its own line whether or not the last one is newline-terminated,
# and require the jar count == entry count.
CP_ENTRIES=$(awk -F: '{for (i=1;i<=NF;i++) if ($i!="") n++} END{print n+0}' "${CP_FILE}")
DEP_JARS=()
while IFS= read -r jar; do DEP_JARS+=("${jar}"); done \
  < <(awk -F: '{for (i=1;i<=NF;i++) if ($i!="") print $i}' "${CP_FILE}")
[ "${#DEP_JARS[@]}" -eq "${CP_ENTRIES}" ] \
  || fail "classpath split into ${#DEP_JARS[@]} jars but file records ${CP_ENTRIES} entries"

BUILD_DIR=$(mktemp -d)
BUNDLE="${BUILD_DIR}/bundle"
mkdir -p "${BUNDLE}/app" "${BUNDLE}/classes" "${BUNDLE}/libs"
# Only what the scenario needs: application classes, the driver classes and the resolved dependency
# jars. Test classes are NOT uploaded.
cp -R "${REPO_DIR}/core/target/classes/." "${BUNDLE}/app/"
javac -d "${BUNDLE}/classes" -cp "$(cat "${CP_FILE}"):${REPO_DIR}/core/target/classes" \
  "${ASSET_DIR}/Http436.java" "${ASSET_DIR}/MockUpstream.java" >> "${OUT}/${LABEL}-build.log" 2>&1 \
  || fail "driver compilation failed (see ${OUT}/${LABEL}-build.log)"
missing=0
for jar in "${DEP_JARS[@]}"; do
  if [ -f "${jar}" ]; then cp "${jar}" "${BUNDLE}/libs/"; else missing=$((missing + 1)); fi
done
[ "${missing}" -eq 0 ] || fail "${missing} dependency jar(s) from the classpath were not found"
copied=$(ls "${BUNDLE}/libs"/*.jar 2>/dev/null | wc -l | tr -d ' ')
[ "${copied}" -eq "${CP_ENTRIES}" ] || fail "copied ${copied} jars but the classpath lists ${CP_ENTRIES}"
tar -C "${BUNDLE}" -czf "${BUILD_DIR}/bundle.tgz" .
rm -f "${CP_FILE}"
log "STEP build = bundle $(du -h "${BUILD_DIR}/bundle.tgz" | cut -f1), $(find "${BUNDLE}/classes" -name '*.class' -type f | wc -l | tr -d ' ') driver classes, ${copied} dependency jars [PASS]"

# ------------------------------------------------------------------ one owned throwaway namespace
log "STEP namespace = ${NS} (run-id ${RUN_ID})"
EXISTING=$(kube kubectl get namespace "${NS}" --ignore-not-found -o name --request-timeout=10s) \
  || fail "could not query namespace ${NS}"
[ -z "${EXISTING}" ] || fail "namespace ${NS} already exists; refusing to reuse or delete it"
python3 - "${NS}" "${RUN_ID}" <<'PY' | kube kubectl create -f - >> "${OUT}/${LABEL}.log" 2>&1 || fail "create namespace failed"
import sys,json
name,run=sys.argv[1],sys.argv[2]
print(json.dumps(dict(apiVersion='v1',kind='Namespace',metadata=dict(name=name,labels={'clever-436-run-id':run}))))
PY
NS_CREATED=1
# Confirm this run owns the namespace before doing any work in it.
OWNED=$(kube kubectl get namespace "${NS}" -o jsonpath='{.metadata.labels.clever-436-run-id}') \
  || fail "could not read namespace ${NS} label"
[ "${OWNED}" = "${RUN_ID}" ] || fail "namespace ${NS} is not owned by this run (label '${OWNED}')"
log "STEP namespace = ${NS} created and labelled ${RUN_ID} [PASS]"

# ------------------------------------------------------------------ credentials -> Secret from stdin
PG_PW="$(openssl rand -hex 20)"; MY_PW="$(openssl rand -hex 20)"; MY_ROOT="$(openssl rand -hex 20)"
JWT_SECRET="$(openssl rand -base64 48 | tr -d '\n')"; ENC_KEY="$(openssl rand -base64 32 | tr -d '\n')"
ADMIN_PW="$(openssl rand -hex 16)"

# The Secret is built from stdin; the passwords are passed via env, never as python argv and never in a
# Pod spec. The pods mount it read-only at /secrets and read each value from a file.
PG_PW="${PG_PW}" MY_PW="${MY_PW}" MY_ROOT="${MY_ROOT}" JWT_SECRET="${JWT_SECRET}" ENC_KEY="${ENC_KEY}" ADMIN_PW="${ADMIN_PW}" \
python3 - "${NS}" <<'PY' | kube kubectl create -f - >> "${OUT}/${LABEL}.log" 2>&1 || fail "create secret"
import os,sys,json,base64
ns=sys.argv[1]
data={k:base64.b64encode(os.environ[k].encode()).decode()
      for k in ('PG_PW','MY_PW','MY_ROOT','JWT_SECRET','ENC_KEY','ADMIN_PW')}
names={'PG_PW':'postgres','MY_PW':'mysql','MY_ROOT':'mysql-root','JWT_SECRET':'jwt','ENC_KEY':'enc','ADMIN_PW':'admin'}
secret={names[k]:v for k,v in data.items()}
print(json.dumps(dict(apiVersion='v1',kind='Secret',metadata=dict(name='db-passwords',namespace=ns),
  type='Opaque',data=secret)))
PY

# Pods reference the Secret only by name; no credential value appears in any spec.
python3 - "${NS}" "${PG_IMAGE}" <<'PY' | kube kubectl create -f - >> "${OUT}/${LABEL}.log" 2>&1 || fail "create postgres pod"
import sys,json
ns,image=sys.argv[1],sys.argv[2]
spec=dict(name='postgres',image=image,
  env=[dict(name='POSTGRES_USER',value='clever'),dict(name='POSTGRES_DB',value='clever_test'),
       dict(name='POSTGRES_PASSWORD',valueFrom=dict(secretKeyRef=dict(name='db-passwords',key='postgres')))],
  resources=dict(requests=dict(cpu='100m',memory='256Mi'),limits=dict(cpu='2',memory='1Gi')),
  readinessProbe=dict(tcpSocket=dict(port=5432),periodSeconds=2))
print(json.dumps(dict(apiVersion='v1',kind='Pod',metadata=dict(name='postgres',namespace=ns),
  spec=dict(automountServiceAccountToken=False,activeDeadlineSeconds=5400,containers=[spec]))))
PY
python3 - "${NS}" "${MY_IMAGE}" <<'PY' | kube kubectl create -f - >> "${OUT}/${LABEL}.log" 2>&1 || fail "create mysql pod"
import sys,json
ns,image=sys.argv[1],sys.argv[2]
spec=dict(name='mysql',image=image,
  env=[dict(name='MYSQL_USER',value='clever'),dict(name='MYSQL_DATABASE',value='clever_test'),
       dict(name='MYSQL_PASSWORD',valueFrom=dict(secretKeyRef=dict(name='db-passwords',key='mysql'))),
       dict(name='MYSQL_ROOT_PASSWORD',valueFrom=dict(secretKeyRef=dict(name='db-passwords',key='mysql-root')))],
  resources=dict(requests=dict(cpu='100m',memory='256Mi'),limits=dict(cpu='2',memory='1Gi')),
  args=['--max-connections=200'],readinessProbe=dict(tcpSocket=dict(port=3306),periodSeconds=2))
print(json.dumps(dict(apiVersion='v1',kind='Pod',metadata=dict(name='mysql',namespace=ns),
  spec=dict(automountServiceAccountToken=False,activeDeadlineSeconds=5400,containers=[spec]))))
PY
# The app work volume is memory-backed (medium: Memory) so the bearer tokens the driver writes there
# exist only in pod memory and never persist on the node's disk.
python3 - "${NS}" "${APP_IMAGE}" <<'PY' | kube kubectl create -f - >> "${OUT}/${LABEL}.log" 2>&1 || fail "create app pod"
import sys,json
ns,image=sys.argv[1],sys.argv[2]
print(json.dumps(dict(apiVersion='v1',kind='Pod',metadata=dict(name='app',namespace=ns),spec=dict(
 automountServiceAccountToken=False,activeDeadlineSeconds=5400,restartPolicy='Never',
 containers=[dict(name='app',image=image,command=['sleep','5400'],workingDir='/work',
   resources=dict(requests=dict(cpu='800m',memory='1Gi'),limits=dict(cpu='3',memory='3Gi')),
   volumeMounts=[dict(name='work',mountPath='/work'),dict(name='secrets',mountPath='/secrets',readOnly=True)])],
 volumes=[dict(name='work',emptyDir=dict(medium='Memory',sizeLimit='3Gi')),
           dict(name='secrets',secret=dict(secretName='db-passwords'))]))))
PY

kube kubectl -n "${NS}" wait --for=condition=Ready pod/postgres --timeout=300s >> "${OUT}/${LABEL}.log" 2>&1 || fail "postgres not ready"
kube kubectl -n "${NS}" wait --for=condition=Ready pod/mysql --timeout=300s >> "${OUT}/${LABEL}.log" 2>&1 || fail "mysql not ready"
kube kubectl -n "${NS}" wait --for=condition=Ready pod/app --timeout=600s >> "${OUT}/${LABEL}.log" 2>&1 || fail "app not ready"
PGIP=$(kube kubectl -n "${NS}" get pod postgres -o jsonpath='{.status.podIP}') || fail "could not read postgres pod IP"
MYIP=$(kube kubectl -n "${NS}" get pod mysql -o jsonpath='{.status.podIP}') || fail "could not read mysql pod IP"
[ -n "${PGIP}" ] && [ -n "${MYIP}" ] || fail "pod IPs not resolved"
log "STEP pods_ready = postgres ${PGIP}, mysql ${MYIP} [PASS]"

kube kubectl -n "${NS}" exec -i app -- sh -c 'cat > /tmp/bundle.tgz' < "${BUILD_DIR}/bundle.tgz" || fail "bundle upload failed"
kube kubectl -n "${NS}" exec -i app -- sh -c 'cat > /work/run-inpod.sh' < "${ASSET_DIR}/run-inpod.sh" || fail "in-pod script upload failed"
kube kubectl -n "${NS}" exec app -- sh -c 'cd /work && tar -xzf /tmp/bundle.tgz && rm /tmp/bundle.tgz && ls' 2>&1 | tee -a "${OUT}/${LABEL}.log" \
  || fail "bundle extraction failed"

# ------------------------------------------------------------------ run both databases
# Run BOTH scenarios even if the first fails, so an unrelated-409 (or any failure) is reported in
# full for BOTH databases before the script exits non-zero. Record a failure and keep going.
FAILED=0
for DB in postgresql mysql; do
  log "==================== SCENARIO ${DB} ===================="
  dbout="${OUT}/${LABEL}-${DB}.log"
  : > "${dbout}"
  # Capture the in-pod exit status; the driver inside run-inpod.sh asserts every phase and exits
  # non-zero on any violation, so a zero exit means all hard checks passed.
  if ! kube kubectl -n "${NS}" exec app -- sh /work/run-inpod.sh "${DB}" "${PGIP}" "${MYIP}" 2>&1 | tee -a "${OUT}/${LABEL}.log" "${dbout}"; then
    grep -E "^STEP |^FAILFAIL|^UNRELATED_" "${dbout}" | sed "s/^/[${DB}] /" | tee -a "${OUT}/${LABEL}.log" || true
    log "FAILFAIL scenario ${DB} exited non-zero (driver assertion failed)"
    FAILED=1
    continue
  fi
  if ! grep -q "RUN COMPLETE" "${dbout}"; then
    log "FAILFAIL scenario ${DB} did not complete"
    FAILED=1
    continue
  fi
  # Surface the unrelated-principal verdict explicitly so a residual 409 is visible for this database.
  if grep -q "^UNRELATED_POLICY_CHANGED=" "${dbout}"; then
    grep -E "^UNRELATED_POLICY_CHANGED=|^UNRELATED_409_DETAIL " "${dbout}" | sed "s/^/[${DB}] /" | tee -a "${OUT}/${LABEL}.log"
  fi
  grep -E "^STEP " "${dbout}" | sed "s/^/[${DB}] /" | tee -a "${OUT}/${LABEL}.log"
done
[ "${FAILED}" -eq 0 ] || fail "at least one scenario failed its driver-asserted hard checks (see per-database logs above)"
log "STEP scenarios = postgresql + mysql completed the scenario and all hard checks [PASS]"
log "ALL-SCENARIOS-OK"
