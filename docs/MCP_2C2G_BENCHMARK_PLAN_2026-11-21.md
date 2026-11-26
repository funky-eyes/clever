# MCP 2 CPU / 2 GiB benchmark plan — not yet executed

This is a test design, not performance evidence. The transport EOF investigation,
its JVM regression tests, the real PostgreSQL/MySQL checks and a frozen JVM
candidate must pass before any formal run. Native compilation is out of scope.

## Resource and topology contract

The candidate JAR digest, source tree, JVM version/flags, effective config and
database contents must be identical in both experiments. Run one Clever Pod on
node A for the single-instance case; run one each on node A and node B for
the two-instance case. Each Clever Pod has exactly one container with CPU
requests **and** limits of 2 and memory requests **and** limits of 2 GiB. No
sidecars, init containers or ephemeral containers are included in this measurement contract. Use
node selection and required anti-affinity, then confirm actual placement.

Each Pod must be `Running`, `Ready`, `Guaranteed` and stable. Sample its cgroup
v2 `cpu.max`, `memory.max`, `memory.current`, `memory.peak`, and the `usage_usec`,
`nr_periods`, `nr_throttled`, and `throttled_usec` counters in `cpu.stat` before
and after each measured interval. Check ancestor limits separately. Record
container CPU, throttling, RSS/working set, heap/GC, and background node load;
100% CPU is one core. Two CPU quota is not exclusive ownership of two physical
cores. `memory.peak` is a container-lifetime high-water mark, not an interval
peak; use time-series samples for interval peaks.

Use an isolated PostgreSQL instance on node C. Place the load
generator and synthetic HTTP upstream in separately metered containers on that
node, with explicit requests/limits, and monitor each independently. Their
combined placement is not physical isolation; if their CPU, network, database
or existing workloads bottleneck the run, mark the run inconclusive and use
additional capacity. Never draw a server-capacity conclusion from a saturated
load generator. Record each component's actual image, node, cgroup quota,
CPU/memory use, restarts, network, and PostgreSQL connection/query activity.
On the initial read-only check, the nodes each had four allocatable CPUs and
approximately 7.5 GiB. Existing Pod CPU requests were node C: 1.15, node A: 1.75,
node B: 1.55 CPUs; limits were already 100%, 125%, and 87% of those nodes,
respectively. This is a point-in-time scheduling observation and must be
rechecked before running. Do not change existing workloads or cluster policy.

Expose a private Kubernetes Service with both TCP and UDP for the same target
port. Record Service spec, EndpointSlices, endpoint IPs, TLS and actual route.
Each worker reuses one client object. The HTTP/1.1 and HTTP/2 client may
reconnect internally, and the driver does not count those connections or TLS
handshakes; HTTP/3 uses a QUIC client object per worker. This does not prove
continuous connection reuse or measure HTTP/2/3 multiplexing. Kubernetes connection/UDP-flow affinity can make
distribution uneven; measure it, never assume round robin. Direct per-Pod
`/metrics` requests must use verified TLS with each Pod IP in the certificate
SAN and an isolated administrator credential carrying `admin.overview`.
Do not retain tokens, private keys, credentials or unsanitized Pod specs.

## Per-method measurements

After the upstream transport fix is validated, run each of HTTP/1.1, HTTP/2
and HTTP/3 against `tools/list` and a no-side-effect `tools/call`, both single
and dual replica. Include a single-worker latency baseline and a documented
load sweep, with at least three independently reported runs per cell. Record
actual protocol negotiation, warm-up, sample count, elapsed time, requests,
successful RPS, mean, P50/P95/P99/P99.9, error rate/kinds, generator CPU/RSS,
the full resource samples above, and actual per-replica distribution. High
percentiles require sufficient successful samples: 2,000 successes leave only
about two samples above P99.9. Count invalid JSON-RPC, wrong fixture output,
timeouts and transport failures as errors; successful latency distributions
must be labeled as excluding errors. Include direct-upstream measurements with
matching payload and connection configuration, but do not subtract unrelated
percentiles to claim gateway-only latency.

`scripts/benchmark_k3s_protocols.py` is a closed-loop per-method driver. Its
warm-up barrier samples `clever_mcp_requests_total{method,outcome}` separately
from each Pod, starts the timed interval, waits for every worker to finish,
and takes the second sample before closing workers. Counts are invalid if a
replica handles no requests or the total cannot reconcile with client results.
Concurrent unrelated MCP requests make this evidence inconclusive. The driver
validates protocol negotiation, JSON-RPC ID, fixture Tool presence and expected
Tool text, records observed protocol counts in warm-up and measurement, and
accepts test and metrics credentials only through environment
variables. It does not run or provision the cluster. It is not a mixed Locust
workload and has not yet received real k3s end-to-end validation.

`scripts/verify_k3s_benchmark_evidence.py` validates sanitized Pod/cgroup and
per-Pod metric snapshots offline: requested/effective limits, QoS, identity,
unchanged JAR hash, distinct placement, counter deltas, request accounting,
zero warm-up/measurement errors and actual protocol counts for every request.
Use only the minimal needed Pod fields, excluding all `env`, Secrets and
configuration. Each replica supplies `pod_start`, `pod_end`, `metrics_url`,
`metrics_start`, `metrics_end`, `jar_sha256_start`, `jar_sha256_end`,
`cgroup_start` and `cgroup_end`. This verifier cannot establish ancestor
limits, background interference, candidate source provenance or correctness of
the benchmark client. Do not use its exit status as a GA verdict.

The read-only `scripts/capture_k3s_2c2g_snapshot.py` retrieves a sanitized Pod
snapshot and cgroup counters and hashes the JAR inside the container; it
retrieves the Pod again and refuses a changed identity. Capture each replica
before the driver and after it, and use
`scripts/assemble_k3s_2c2g_evidence.py --run RUN.json --start POD0-BEFORE.json
--start POD1-BEFORE.json --end POD0-AFTER.json --end POD1-AFTER.json` to join
them with the driver's measurement-barrier metric snapshots. Omit the second
start/end for one replica. With this procedure cgroup deltas include warm-up,
metric scraping and the short periods between captures, whereas MCP dispatch
counts exclude warm-up. Record those windows explicitly; use a separately
timestamped resource sampler to calculate interval-only CPU/RSS/throttling.
The scripts themselves have not yet been verified against live k3s.

## Context Forge reference and unresolved comparability

The preselected published reference is IBM's [OCP PGO report, source revision
`a97ef7df7e4f1326aaf5b8da641f8677eac458d0`](https://github.com/IBM/mcp-context-forge/blob/a97ef7df7e4f1326aaf5b8da641f8677eac458d0/docs/docs/deployment/openshift-pgo.md).
Its OCP 4.20 rows report 292 RPS / 59 ms average / 44 ms median / 0% errors
with no plugins, and 288 RPS / 57 ms / 44 ms / 0% with three enforce plugins.
These are mixed workload aggregates, not individual MCP methods. The report
also includes separate OCP Large ranges; do not invent pairings between them.
The declared setup has three gateway Pods, three NGINX Pods, PGO PostgreSQL,
125 users, 30 users/s spawn, and 60 seconds. It does not establish that the
published results came from version 1.1.1 or document P95/P99/P99.9.

The actual [pinned OCP Locust script](https://github.com/IBM/mcp-context-forge/blob/a97ef7df7e4f1326aaf5b8da641f8677eac458d0/charts/mcp-stack/files/ocp/locustfile_mcp_protocol.py)
defines the following user classes. Weights are class/task selection weights,
not percentages of HTTP requests; multi-step tasks issue multiple requests and
resource/prompt tasks may skip when the discovered dataset is empty.

| Class | Class weight | Delay after each task | Task weights |
| --- | ---: | --- | --- |
| Agent | 10 | uniform 50–300 ms | call 15, 2–3 serial calls 8, tools/list 5, resources/list 2, prompts/list 2, resources/read 1, prompts/get 1, ping 1 |
| ToolCaller | 5 | uniform 20–100 ms | call 20, tools/list 1 |
| Discovery | 3 | uniform 50–200 ms | tools/list 10, resources/list 8, prompts/list 8, resources/templates/list 5, resources/read 3, prompts/get 3 |
| SessionChurn | 2 | uniform 100–300 ms | initialize, tools/list, optional tools/call in each lifecycle (task weight 10) |
| Stress | 1 | `constant_throughput(5)` | call 10, tools/list 3, ping 1 |
| RESTBaseline | 0 | uniform 50–200 ms | REST/RPC baseline, described as opt-in |

The upstream document describes Stress as opt-in. The pinned Helm template
uses Locust `--class-picker`, while the pinned benchmark playbook's `/swarm`
request does not explicitly specify a class selection. The published results
do not retain enough evidence here to determine which classes participated;
do not assume all class weights were active. Preserve actual selected classes,
Locust version, seed, discovered Tool schemas and names, resource/prompt
contents, per-task counts, measured wait and request mix in any reproduction.

The pinned workload calls `/servers/{id}/mcp`, carries Bearer and session IDs,
and initializes MCP `2024-11-05`. Clever's supported downstream protocol is
`2026-07-28`; an adaptation is required and must be disclosed. The published
test used a different topology, NGINX, database/connection pooling, plugins,
and an HTTP Locust-to-NGINX route. Missing class selection, dataset, exact
candidate version and other setup details are unresolved. Under the requested
strict comparison policy, these incompatibilities and unknowns mean the
Context Forge comparison is **not satisfied**; a faster per-method 2c2g number
cannot close it. See [the GA comparison criteria](MCP_PERFORMANCE_BASELINE_2026-11-20.md).
