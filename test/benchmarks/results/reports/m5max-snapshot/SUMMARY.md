# m5max-snapshot: measurements

```text
## 01-single-node.sh 2026-12-03T04:24:30-0800
commit: 103c8abfcafffffc5bcfabbc2529a3ee834629e1
server build: 103c8abfcafffffc5bcfabbc2529a3ee834629e1 (/Users/ahoowang/.gemini/antigravity/worktrees/Wow/frozen_beta_performance_snapshot/test/benchmarks/server/build/install/benchmark-server)
load generator build: 103c8abfcafffffc5bcfabbc2529a3ee834629e1
changed paths: 0
machine: Mac17,14, Apple M5 Max, 18 cores (6 Super + 12 Performance), 64 GB
macOS: 27.2.1 (26B131)
engine: OrbStack 2.2.5 (2020500)
docker: 29.8.2, 16 CPUs, 50498138112 bytes
jdk: OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS)
step JFR: off
allowed JVMs (pid, %cpu, rss KB, started, command): none
## 02-three-nodes.sh 2026-12-03T05:12:05-0800
commit: 103c8abfcafffffc5bcfabbc2529a3ee834629e1
server build: 103c8abfcafffffc5bcfabbc2529a3ee834629e1 (/Users/ahoowang/.gemini/antigravity/worktrees/Wow/frozen_beta_performance_snapshot/test/benchmarks/server/build/install/benchmark-server)
load generator build: 103c8abfcafffffc5bcfabbc2529a3ee834629e1
changed paths: 0
machine: Mac17,14, Apple M5 Max, 18 cores (6 Super + 12 Performance), 64 GB
macOS: 27.2.1 (26B131)
engine: OrbStack 2.2.5 (2020500)
docker: 29.8.2, 16 CPUs, 50498138112 bytes
jdk: OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS)
step JFR: off
allowed JVMs (pid, %cpu, rss KB, started, command): none
```

| Measurement | Peak (failed 1% or less) or result | Sustainable | Failed more than 1% | Last step or provenance | Disturbed steps | Void steps | Generator-bound steps | Load before | Load after | Builds |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-S-mongo/e1-hot-sweep | 9,311.3/s at 256 | 9,311.3/s at 256 | 4,096: 49.4% (611,662 × 429 wow.command.busy) | 20,867.2/s at 4,096, errors 611,662 × http-429-wow.command.busy | none | none | none | 18.38 13.53 11.96 | 21.95 12.44 11.26 | server 103c8abfca, load 103c8abfca |
| 1-S-mongo/e1-sweep | ≥ 23,903.0/s at 4,096 | 22,187.6/s at 1,024 | none | 23,903.0/s at 4,096, errors 0 | none | none | none | 18.71 13.29 10.39 | 20.11 13.11 10.78 | server 103c8abfca, load 103c8abfca |
| 1-S-mongo/e1-top | 23,864.8/s at 4,096 | none | 8,192: 5.9% (35,073 × 429 wow.command.busy) | 18,491.9/s at 8,192, errors 35,073 × http-429-wow.command.busy | none | none | none | 20.11 13.11 10.78 | 17.90 14.51 11.56 | server 103c8abfca, load 103c8abfca |
| 1-S-mongo/e1-zipf-sweep | 14,312.2/s at 1,024 | 13,636.3/s at 256 | 4,096: 14.6% (87,450 × 429 wow.command.busy) | 17,106.0/s at 4,096, errors 87,450 × http-429-wow.command.busy | none | none | none | 16.42 13.95 11.90 | 18.38 13.53 11.96 | server 103c8abfca, load 103c8abfca |
| 1-S-mongo/e3-sweep | 8,537.3/s at 1,024 | 6,104.9/s at 256 | 4,096: 72.7% (429,266 × 429 wow.command.busy, 2,118 × 504 wow.wait.timeout) | 5,401.6/s at 4,096, errors 429,266 × http-429-wow.command.busy, 2,118 × http-504-wow.wait.timeout | none | none | none | 17.90 14.51 11.56 | 16.42 13.95 11.90 | server 103c8abfca, load 103c8abfca |
| 1-S-postgres/e1-hot-sweep | 12,528.2/s at 256 | 12,528.2/s at 256 | 4,096: 46.8% (523,437 × 429 wow.command.busy) | 19,834.5/s at 4,096, errors 523,437 × http-429-wow.command.busy | none | none | none | 19.57 14.12 9.94 | 22.64 13.06 10.15 | server 103c8abfca, load 103c8abfca |
| 1-S-postgres/e1-sweep | 35,786.9/s at 1,024 | 34,316.4/s at 4,096 | none | 34,316.4/s at 4,096, errors 0 | none | none | none | 5.99 3.40 2.07 | 15.98 10.37 5.49 | server 103c8abfca, load 103c8abfca |
| 1-S-postgres/e1-top | 34,334.8/s at 4,096 | none | 8,192: 1.8% (12,150 × 429 wow.command.busy) | 21,831.6/s at 8,192, errors 12,150 × http-429-wow.command.busy | none | none | none | 15.98 10.37 5.49 | 19.89 13.20 7.04 | server 103c8abfca, load 103c8abfca |
| 1-S-postgres/e1-zipf-sweep | 17,406.2/s at 256 | 17,406.2/s at 256 | 4,096: 14.3% (104,008 × 429 wow.command.busy) | 20,776.3/s at 4,096, errors 104,008 × http-429-wow.command.busy | none | none | none | 12.89 12.45 8.30 | 19.57 14.12 9.94 | server 103c8abfca, load 103c8abfca |
| 1-S-postgres/e3-sweep | 9,253.6/s at 1,024 | 8,699.7/s at 256 | 4,096: 65.5% (349,415 × 429 wow.command.busy, 2,557 × 504 wow.wait.timeout) | 6,185.8/s at 4,096, errors 349,415 × http-429-wow.command.busy, 2,557 × http-504-wow.wait.timeout | none | none | none | 19.89 13.20 7.04 | 12.89 12.45 8.30 | server 103c8abfca, load 103c8abfca |
| 3-N-mongo/e1-c1024 | 15,352.9/s at 1,024 (one step) | none | none | 15,352.9/s at 1,024, errors 0 | none | none | none | 28.70 25.51 23.08 | 30.83 27.53 24.09 | server 103c8abfca, load 103c8abfca |
| 3-N-mongo/e1-sweep | 16,356.4/s at 1,024 | 16,356.4/s at 1,024 | 4,096: 8.6% (46,304 × 429 wow.command.busy) | 16,482.4/s at 4,096, errors 46,304 × http-429-wow.command.busy | none | none | none | 30.31 31.22 23.56 | 36.34 27.52 23.29 | server 103c8abfca, load 103c8abfca |
| 3-N-mongo/e3-c1024 | 4,969.6/s at 1,024 (one step) | none | none | 4,969.6/s at 1,024, errors 0 | none | none | none | 30.83 27.53 24.09 | 28.74 26.94 24.13 | server 103c8abfca, load 103c8abfca |
| 3-N-mongo/e3-sweep | 5,338.3/s at 1,024 | 4,686.3/s at 256 | 4,096: 5.1% (4,469 × 429 wow.command.busy, 2,441 × 504 wow.wait.timeout) | 4,315.2/s at 4,096, errors 4,469 × http-429-wow.command.busy, 2,441 × http-504-wow.wait.timeout | none | none | none | 36.34 27.52 23.29 | 28.70 25.51 23.08 | server 103c8abfca, load 103c8abfca |
| 3-N-postgres/e1-c1024 | 19,476.6/s at 1,024 (one step) | 19,476.6/s at 1,024 | none | 19,476.6/s at 1,024, errors 0 | none | none | none | 38.60 28.95 20.24 | 40.74 31.79 22.06 | server 103c8abfca, load 103c8abfca |
| 3-N-postgres/e1-sweep | 20,588.8/s at 1,024 | 20,588.8/s at 1,024 | 4,096: 8.7% (60,845 × 429 wow.command.busy) | 21,381.2/s at 4,096, errors 60,845 × http-429-wow.command.busy | none | none | none | 22.58 14.11 11.94 | 46.81 25.55 16.92 | server 103c8abfca, load 103c8abfca |
| 3-N-postgres/e3-c1024 | 5,896.3/s at 1,024 (one step) | none | none | 5,896.3/s at 1,024, errors 0 | none | none | none | 40.74 31.79 22.06 | 40.57 33.92 23.74 | server 103c8abfca, load 103c8abfca |
| 3-N-postgres/e3-sweep | 6,941.6/s at 1,024 | 6,017.3/s at 256 | 4,096: 7.5% (12,962 × 429 wow.command.busy, 1,068 × 504 wow.wait.timeout) | 5,774.7/s at 4,096, errors 12,962 × http-429-wow.command.busy, 1,068 × http-504-wow.wait.timeout | none | none | none | 46.81 25.55 16.92 | 38.60 28.95 20.24 | server 103c8abfca, load 103c8abfca |

Other JVMs seen during the measurements: none.
