# Controlled LLM accounting measurements

These two experiments address separate questions in [#429](https://github.com/funky-eyes/clever/issues/429) and [#438](https://github.com/funky-eyes/clever/issues/438). Each used synthetic traffic, disposable PostgreSQL databases and isolated GraalVM JDK 25 processes with G1, `-Xmx1300m`, two active processors and no initial heap override. Timing depends on the topology and load. None of the numbers are production estimates or measurements of a frozen 0.4.0 installer.

## Budget balances and ledger growth

The comparison substituted separately compiled accounting classes from [the baseline](https://github.com/funky-eyes/clever/tree/cee5cf96830897df650d4d22e06d63cb8f8d5f4f) and [the balance change](https://github.com/funky-eyes/clever/tree/c38455f079fbaef7844666ad6f1c76140ad1c428) on the same remaining class path. The five candidate source files matched the merged revision by SHA-256. See the [balance rollout and rebuild procedure](llm-budget-balances.md).

With 100,000 and 1,000,000 settled charges, both custom and generic PostgreSQL plans for the measured warm admission visited one usage row, 128 spend tuples and five balances. The 128 tuple visits included selecting and updating the same 64 entries. This result applies to the tested policy set. Ledger reconciliation included the balances, pending spend, team subtotal and token usage.

Cold admission still scans the ledger. After removing the five derived balances in an isolated transaction, one rebuild per plan took 2.19 and 5.24 seconds at 100,000 charges and 10.77 and 36.76 seconds at one million. These observations exclude acquiring the initial lock, settlement and commit. A rollback can force the next admission to pay the cost again. Allow for cold starts when planning a migration or policy update.

### HTTP experiment

One JVM hosted two gateways with separate pools. Eight closed-loop workers used independent callers and models on a single team. Every leg used a fresh database and process, 512 warm-ups and four measured windows of 1,024 requests. Order was AB, BA, BA, AB. Each cell compares medians across the four completed runs of each variant. Latencies are nearest-rank percentiles in milliseconds. Drained throughput includes waiting for the ledger.

| Measured window | HTTP requests/s | Drained requests/s | P50 | P95 | P99 |
| --- | ---: | ---: | ---: | ---: | ---: |
| First 2,048 | 62.78 → 92.75 | 62.77 → 92.73 | 118.27 → 77.27 | 202.37 → 143.09 | 253.21 → 220.37 |
| Last 2,048 | 39.85 → 104.42 | 39.84 → 104.38 | 193.65 → 70.52 | 310.78 → 120.19 | 378.91 → 163.87 |
| All 4,096 | 48.91 → 98.19 | 48.91 → 98.16 | 149.00 → 73.77 | 291.63 → 132.06 | 353.62 → 194.28 |

All four completed pairs improved throughput and P99 in the second half. We reconciled 32,768 measured requests and 4,096 warm-ups by request ID, upstream dispatch count, quota, tokens and money. An earlier first pair stopped on a 500 during a registration read. We excluded that entire pair and repeated both legs. Its 1,509 recorded candidate requests reconciled, but the interrupted HTTP window could not be fully matched. An independent check reconciled 2,560 requests and completed 4,096 registration reads without reproducing the failure. The cause remains unresolved.

### Database contention experiment

Using PostgreSQL 16.16, each ABBA leg started a new JVM and database. After 256 warm-ups, each ran the same 30 layouts and worker counts in shuffled order with 384 requests per group. Threads alternated between two independent pools of 34. Each request reserved and settled three input and two output tokens at one USD per million tokens. Caller budgets and model quotas were enabled without a common team budget. The first four layouts share a team. The last assigns distinct teams, callers and models.

Each cell gives baseline → candidate. Times show P50/P95/P99 in milliseconds. Accounting adds the admission and settlement times per request before calculating percentiles. Team, quota and other are average waiting sessions per sample grouped by statement, sampled about every five milliseconds plus observer time. Other includes budget locks. Waiting session counts do not measure wait duration.

| Layout | Workers | Drained req/s | Admission ms | Settlement ms | Accounting ms | Team | Quota | Other |
|---|---:|---:|---|---|---|---:|---:|---:|
| both-shared | 1 | 160.90 → 191.60 | 3.75/6.14/8.84 → 2.57/3.99/7.98 | 1.89/3.25/7.23 → 2.13/3.23/5.31 | 5.63/9.07/15.98 → 4.75/7.10/12.40 | 0.00 → 0.00 | 0.00 → 0.00 | 0.00 → 0.00 |
| both-shared | 4 | 168.00 → 178.45 | 11.44/22.73/33.85 → 9.67/17.29/28.82 | 10.01/20.83/31.31 → 9.79/18.64/33.09 | 22.06/39.90/49.17 → 19.43/32.71/173.07 | 0.00 → 0.00 | 2.72 → 2.70 | 0.00 → 0.00 |
| both-shared | 8 | 139.45 → 173.00 | 20.71/60.64/107.61 → 16.92/48.52/78.63 | 23.94/67.17/89.88 → 19.25/55.69/78.57 | 51.16/102.48/149.56 → 40.44/86.12/119.29 | 0.00 → 0.00 | 6.41 → 6.45 | 0.00 → 0.00 |
| both-shared | 16 | 154.60 → 161.95 | 30.36/125.57/206.40 → 28.19/133.48/214.14 | 36.48/142.34/226.02 → 34.71/148.50/226.63 | 84.77/214.67/308.46 → 79.69/221.40/298.50 | 0.00 → 0.00 | 13.53 → 13.51 | 0.01 → 0.01 |
| both-shared | 32 | 120.25 → 131.40 | 81.96/312.42/503.89 → 77.54/312.85/528.55 | 104.10/366.25/540.47 → 83.52/343.81/529.75 | 207.91/570.25/819.86 → 200.84/519.44/702.57 | 0.00 → 0.00 | 26.47 → 27.24 | 0.02 → 0.02 |
| both-shared | 64 | 106.25 → 125.75 | 195.18/811.88/1169.09 → 186.30/734.06/1108.49 | 200.66/749.43/1250.90 → 150.00/608.57/923.60 | 447.52/1302.45/1825.47 → 400.84/1060.00/1407.74 | 0.00 → 0.00 | 50.10 → 49.03 | 0.04 → 0.04 |
| caller-shared | 1 | 166.00 → 205.45 | 3.83/6.16/8.73 → 2.42/3.77/5.84 | 1.81/2.88/5.76 → 2.01/3.18/5.97 | 5.70/8.88/15.56 → 4.46/6.89/10.98 | 0.00 → 0.00 | 0.00 → 0.00 | 0.00 → 0.00 |
| caller-shared | 4 | 199.55 → 270.00 | 10.58/18.36/21.79 → 7.12/11.35/15.51 | 8.29/14.82/18.22 → 6.90/10.68/15.80 | 19.68/28.42/33.29 → 14.20/20.51/24.02 | 0.00 → 0.00 | 0.00 → 0.00 | 2.24 → 2.02 |
| caller-shared | 8 | 211.80 → 276.15 | 18.88/32.92/42.74 → 14.08/21.70/34.98 | 16.87/29.79/41.13 → 13.83/20.82/31.65 | 37.08/57.19/72.43 → 28.04/40.07/53.57 | 0.00 → 0.00 | 0.00 → 0.00 | 6.17 → 6.04 |
| caller-shared | 16 | 187.05 → 238.90 | 44.06/63.17/75.40 → 32.41/49.02/64.14 | 41.43/58.01/72.16 → 32.49/52.32/64.91 | 85.51/112.33/121.30 → 65.18/97.33/105.01 | 0.01 → 0.01 | 0.00 → 0.01 | 13.92 → 13.68 |
| caller-shared | 32 | 184.55 → 241.20 | 86.72/121.59/135.53 → 63.38/121.07/140.21 | 83.36/116.20/129.14 → 62.13/110.53/138.46 | 166.44/223.41/231.26 → 128.06/198.19/211.69 | 0.01 → 0.01 | 0.00 → 0.00 | 29.30 → 28.87 |
| caller-shared | 64 | 161.45 → 202.15 | 193.38/310.39/371.67 → 165.76/274.86/359.25 | 186.95/282.15/292.34 → 159.48/222.73/242.81 | 389.24/544.40/580.94 → 317.58/483.84/548.41 | 0.01 → 0.01 | 0.01 → 0.01 | 57.83 → 58.31 |
| model-shared | 1 | 165.75 → 186.80 | 3.80/5.69/11.33 → 2.63/3.98/7.55 | 1.84/2.90/5.28 → 2.19/3.41/6.15 | 5.71/8.52/14.78 → 4.84/7.74/16.28 | 0.00 → 0.00 | 0.00 → 0.00 | 0.00 → 0.00 |
| model-shared | 4 | 150.50 → 205.00 | 12.72/23.89/35.42 → 9.09/17.22/25.21 | 10.96/21.36/37.56 → 8.65/17.07/22.72 | 24.27/41.71/93.49 → 17.83/30.72/58.41 | 0.00 → 0.00 | 2.68 → 2.72 | 0.00 → 0.00 |
| model-shared | 8 | 143.80 → 162.05 | 19.99/57.69/87.59 → 18.48/52.07/78.22 | 23.21/68.29/97.29 → 21.38/51.10/73.45 | 49.00/102.48/148.03 → 43.55/89.01/128.30 | 0.00 → 0.00 | 6.34 → 6.31 | 0.00 → 0.00 |
| model-shared | 16 | 140.85 → 169.35 | 32.47/127.26/196.81 → 26.77/112.02/179.85 | 44.66/162.27/227.67 → 33.54/135.71/199.62 | 91.96/240.74/304.16 → 74.56/203.39/276.38 | 0.00 → 0.00 | 13.57 → 13.52 | 0.01 → 0.02 |
| model-shared | 32 | 131.80 → 146.90 | 73.07/295.04/436.75 → 66.01/294.98/490.13 | 83.36/326.43/581.59 → 71.78/297.23/465.80 | 188.45/483.76/787.12 → 171.47/459.49/662.19 | 0.00 → 0.00 | 26.91 → 26.80 | 0.03 → 0.03 |
| model-shared | 64 | 121.50 → 141.50 | 155.70/671.27/1080.19 → 146.44/579.63/805.86 | 167.11/681.12/1008.21 → 131.75/560.99/841.38 | 391.44/1042.21/1466.39 → 349.18/906.78/1200.89 | 0.00 → 0.00 | 49.69 → 49.87 | 0.04 → 0.04 |
| neither-shared | 1 | 162.55 → 195.70 | 3.86/6.13/9.18 → 2.55/4.26/7.55 | 1.86/2.94/5.45 → 2.13/3.20/5.09 | 5.80/8.77/12.54 → 4.72/7.34/11.80 | 0.00 → 0.00 | 0.00 → 0.00 | 0.00 → 0.00 |
| neither-shared | 4 | 303.60 → 462.20 | 5.63/32.70/51.15 → 3.26/8.79/32.68 | 2.59/7.46/43.23 → 2.81/7.13/28.68 | 8.40/45.18/56.27 → 6.20/21.45/37.12 | 0.00 → 0.00 | 0.00 → 0.00 | 0.00 → 0.00 |
| neither-shared | 8 | 291.65 → 401.95 | 10.83/50.31/60.50 → 6.73/38.12/47.10 | 5.59/41.85/64.12 → 5.47/35.53/45.71 | 18.04/64.08/81.57 → 13.04/48.68/60.54 | 0.00 → 0.00 | 0.00 → 0.00 | 0.00 → 0.00 |
| neither-shared | 16 | 302.90 → 377.95 | 20.62/75.61/87.64 → 15.44/56.38/71.17 | 10.57/57.16/62.79 → 11.92/50.26/60.69 | 37.55/95.86/122.45 → 31.68/76.15/101.21 | 0.00 → 0.00 | 0.00 → 0.00 | 0.00 → 0.00 |
| neither-shared | 32 | 251.30 → 273.90 | 69.33/150.82/261.00 → 49.90/160.49/352.73 | 26.88/86.81/130.77 → 36.40/112.10/162.90 | 103.40/236.66/294.39 → 90.40/254.89/433.50 | 0.00 → 0.00 | 0.00 → 0.00 | 0.00 → 0.02 |
| neither-shared | 64 | 270.75 → 292.15 | 142.31/273.04/328.20 → 103.34/210.96/258.62 | 59.52/111.99/153.47 → 85.69/157.47/238.02 | 206.68/355.71/402.54 → 194.26/318.84/424.00 | 0.00 → 0.00 | 0.00 → 0.01 | 0.01 → 0.00 |
| separate-teams | 1 | 170.45 → 186.25 | 3.69/5.96/8.19 → 2.70/4.44/7.87 | 1.81/2.81/4.79 → 2.21/3.29/5.71 | 5.54/8.60/11.33 → 4.95/7.63/12.78 | 0.00 → 0.00 | 0.00 → 0.00 | 0.00 → 0.00 |
| separate-teams | 4 | 332.65 → 356.35 | 6.21/12.05/21.59 → 4.80/11.83/26.78 | 3.97/9.01/16.65 → 3.82/8.60/15.24 | 10.68/19.38/31.32 → 8.84/19.49/45.28 | 0.00 → 0.00 | 0.00 → 0.00 | 0.00 → 0.00 |
| separate-teams | 8 | 432.05 → 414.45 | 8.60/24.58/33.17 → 7.24/34.11/52.05 | 5.40/20.01/30.20 → 5.59/21.84/49.58 | 15.33/36.29/44.96 → 13.72/48.30/62.93 | 0.00 → 0.00 | 0.00 → 0.00 | 0.00 → 0.00 |
| separate-teams | 16 | 432.10 → 381.25 | 15.19/48.03/60.36 → 16.26/54.25/73.39 | 10.34/38.11/53.99 → 11.94/48.15/58.38 | 28.20/68.07/83.55 → 32.50/71.88/104.27 | 0.00 → 0.00 | 0.00 → 0.00 | 0.00 → 0.00 |
| separate-teams | 32 | 426.70 → 382.15 | 34.30/79.90/107.43 → 32.42/75.88/98.62 | 20.36/62.26/77.83 → 22.73/69.32/85.00 | 72.24/111.45/148.73 → 75.40/123.16/158.02 | 0.00 → 0.00 | 0.00 → 0.00 | 0.00 → 0.00 |
| separate-teams | 64 | 350.40 → 262.40 | 89.45/194.98/239.46 → 99.17/274.74/335.14 | 59.70/144.63/194.41 → 79.96/208.22/227.02 | 146.51/313.26/400.35 → 184.31/438.01/528.17 | 0.00 → 0.00 | 0.00 → 0.00 | 0.02 → 0.01 |

All 46,080 measured requests reconciled. Throughput increased in 26 of 30 groups. At 64 workers with separate teams it dropped 25.11%. With one team and independent callers and models at 64 workers, settlement P99 rose from 153.47 to 238.02 ms. When the same layout instead started with 2,048 charges and ran 4,096 requests per leg, throughput rose from 44.3 to 293.0 requests/s and settlement P99 fell from 302.99 to 271.76 ms. The four additional legs reconciled 16,384 measured requests. Short-window regressions and cold rebuild cost remain rollout considerations.

## Historical accounting strategy comparison

We rebuilt [6cffe5fa3](https://github.com/funky-eyes/clever/commit/6cffe5fa3d1c75058f239256eed8cf890b8c85a3) and [85ad5e68a](https://github.com/funky-eyes/clever/commit/85ad5e68ac09ab23fd13530bb19edc7a69a79cd5) once each. The original JARs were unavailable. The JDK distribution, load driver toolchain and candidate file count differ from the historical run. Rebuilt JAR SHA-256 values were `f9858ae3bc6bd41ded68dc779f65ae48eb73bdb1e5c3df8366c3a060b2033586` and `b8335b7d1f079dc47e6d8557dad3c5346dee4bad5bb3520eacfa2143a85809c6`.

Each phase put one JVM on each of two nodes, PostgreSQL on the first and the load generator and controlled upstream on the second. Eight closed-loop workers sent 512 warm-up requests and four windows of 1,000 requests. Orders were ABBA and BAAB. For each block we compared the means of the two phases for each revision. The table reports the median relative change across blocks.

| Mode | Teams | Blocks | Throughput | Drained throughput | P95 | P99 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Database | 8 | 4 | −0.52% | −0.53% | +1.53% | +4.09% |
| Local | 8 | 2 | −0.41% | −0.50% | +1.39% | +2.17% |
| Database | 1 | 2 | +0.07% | +0.07% | −1.14% | −3.14% |

All 128,000 measured and 16,384 warm-up requests in the eight completed blocks reconciled. The first attempt at block five stopped on a routing 500. We checked the 2,511 successful requests separately and repeated the entire block. The changes in the eight-team runs also occur with local accounting. The one-team database runs move in the opposite direction. This evidence cannot isolate an accounting strategy as the cause.
