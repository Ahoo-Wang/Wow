# m5max-clean-20261209: measurements

```text
## 01-single-node.sh 2026-12-09T09:59:26-0800
commit: 505f3948f32dcf39a8498957a61ff3ed6282a8c9
server build: d64fb61ad0aed5bdc21811d9956df5b8b9ebd131 (<checkout>/test/benchmarks/results/e2e/installs/d64fb61ad0/benchmark-server)
load generator build: 505f3948f32dcf39a8498957a61ff3ed6282a8c9
changed paths: 0
machine: Mac17,14, Apple M5 Max, 18 cores (6 Super + 12 Performance), 64 GB
macOS: 27.2.1 (26B131)
engine: OrbStack 2.2.5 (2020500)
docker: 29.8.2, 16 CPUs, 50498138112 bytes
jdk: OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS)
mode: clean
step JFR: off
allowed JVMs (pid, %cpu, rss KB, started, command): 37488 8705 62036 87988 91415
   8705   0.0 926864 Wed Dec  9 08:46:56 2026     /Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home/bin/java -cp ~/.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotl
  37488   0.1 2137104 Wed Dec  9 00:10:26 2026     /Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home/bin/java --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.inv
  62036   0.0 5170448 Wed Dec  9 01:50:00 2026     /Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin/java --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.inv
  87988   0.0 440272 Tue Dec  8 04:50:14 2026     /Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home/bin/java -cp <another checkout>/examples/
  91415   0.0 1348096 Wed Dec  9 08:33:57 2026     /Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin/java -cp ~/.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kot
## 02-three-nodes.sh 2026-12-09T10:48:39-0800
commit: 505f3948f32dcf39a8498957a61ff3ed6282a8c9
server build: d64fb61ad0aed5bdc21811d9956df5b8b9ebd131 (<checkout>/test/benchmarks/results/e2e/installs/d64fb61ad0/benchmark-server)
load generator build: 505f3948f32dcf39a8498957a61ff3ed6282a8c9
changed paths: 0
machine: Mac17,14, Apple M5 Max, 18 cores (6 Super + 12 Performance), 64 GB
macOS: 27.2.1 (26B131)
engine: OrbStack 2.2.5 (2020500)
docker: 29.8.2, 16 CPUs, 50498138112 bytes
jdk: OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS)
mode: clean
step JFR: off
allowed JVMs (pid, %cpu, rss KB, started, command): 37488 8705 62036 87988 91415
  37488   0.0 1701664 Wed Dec  9 00:10:26 2026     /Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home/bin/java --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.inv
  62036   0.0 3055552 Wed Dec  9 01:50:00 2026     /Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin/java --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.inv
  87988   0.0 438608 Tue Dec  8 04:50:14 2026     /Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home/bin/java -cp <another checkout>/examples/
  91415   0.0 1221504 Wed Dec  9 08:33:57 2026     /Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin/java -cp ~/.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kot
```

| Measurement | Peak (failed 1% or less) or result | Sustainable | Failed more than 1% | Last step or provenance | Disturbed steps | Void steps | Generator-bound steps | Load before | Load after | Builds |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-S-mongo/e1-hot-sweep | 9,835.4/s at 256 | 9,835.4/s at 256 | 4,096: 47.3% (503,703 × 429 wow.command.busy) | 18,741.9/s at 4,096, errors 503,703 × http-429-wow.command.busy | none | none | none | 17.82 14.59 12.82 | 18.04 12.31 11.59 | server d64fb61ad0, load 505f3948f3 |
| 1-S-mongo/e1-sweep | ≥ 28,406.1/s at 4,096 | 27,929.6/s at 1,024 | none | 28,406.1/s at 4,096, errors 0 | none | none | none | 17.18 13.14 9.38 | 26.64 16.17 11.29 | server d64fb61ad0, load 505f3948f3 |
| 1-S-mongo/e1-top | 27,652.5/s at 4,096 | none | none | 18,385.3/s at 8,192, errors 1,052 × http-429-wow.command.busy | none | none | none | 26.64 16.17 11.29 | 23.41 18.05 12.51 | server d64fb61ad0, load 505f3948f3 |
| 1-S-mongo/e1-zipf-sweep | 15,803.6/s at 1,024 | 14,561.2/s at 256 | 4,096: 14.6% (93,598 × 429 wow.command.busy) | 18,201.0/s at 4,096, errors 93,598 × http-429-wow.command.busy | none | none | none | 19.03 16.26 12.93 | 17.82 14.59 12.82 | server d64fb61ad0, load 505f3948f3 |
| 1-S-mongo/e3-sweep | 9,145.7/s at 1,024 | 6,442.0/s at 256 | 4,096: 74.1% (554,318 × 429 wow.command.busy, 501 × 504 wow.wait.timeout) | 6,448.7/s at 4,096, errors 554,318 × http-429-wow.command.busy, 501 × http-504-wow.wait.timeout | none | none | none | 23.41 18.05 12.51 | 19.03 16.26 12.93 | server d64fb61ad0, load 505f3948f3 |
| 1-S-postgres/e1-hot-sweep | 10,971.7/s at 256 | 10,971.7/s at 256 | 4,096: 47.7% (566,876 × 429 wow.command.busy) | 20,710.3/s at 4,096, errors 566,876 × http-429-wow.command.busy | none | none | none | 16.66 10.60 7.54 | 26.60 13.74 9.35 | server d64fb61ad0, load 505f3948f3 |
| 1-S-postgres/e1-sweep | 39,220.2/s at 1,024 | 39,220.2/s at 1,024 | none | 37,432.3/s at 4,096, errors 0 | none | none | none | 9.54 3.20 2.02 | 14.79 8.56 4.60 | server d64fb61ad0, load 505f3948f3 |
| 1-S-postgres/e1-top | 37,600.2/s at 4,096 | none | 8,192: 3.4% (22,255 × 429 wow.command.busy) | 20,884.9/s at 8,192, errors 22,255 × http-429-wow.command.busy | none | none | none | 14.79 8.56 4.60 | 15.39 10.44 5.71 | server d64fb61ad0, load 505f3948f3 |
| 1-S-postgres/e1-zipf-sweep | 18,299.3/s at 256 | 18,299.3/s at 256 | 4,096: 14.7% (118,158 × 429 wow.command.busy) | 22,811.0/s at 4,096, errors 118,158 × http-429-wow.command.busy | none | none | none | 9.55 9.16 6.39 | 17.85 10.73 7.56 | server d64fb61ad0, load 505f3948f3 |
| 1-S-postgres/e3-sweep | 9,109.9/s at 1,024 | 8,888.0/s at 256 | 4,096: 67.4% (425,578 × 429 wow.command.busy, 2,260 × 504 wow.wait.timeout) | 6,889.4/s at 4,096, errors 425,578 × http-429-wow.command.busy, 2,260 × http-504-wow.wait.timeout | none | none | none | 14.48 10.33 5.70 | 9.55 9.16 6.39 | server d64fb61ad0, load 505f3948f3 |
| 3-N-mongo/e1-c1024 | 17,688.3/s at 1,024 (one step) | 17,688.3/s at 1,024 | none | 17,688.3/s at 1,024, errors 0 | none | none | none | 36.31 27.64 24.41 | 40.11 31.05 26.00 | server d64fb61ad0, load 505f3948f3 |
| 3-N-mongo/e1-sweep | 18,382.3/s at 1,024 | 18,382.3/s at 1,024 | 4,096: 8.6% (54,296 × 429 wow.command.busy) | 19,133.7/s at 4,096, errors 54,296 × http-429-wow.command.busy | none | none | none | 28.43 31.26 23.75 | 48.70 32.14 25.30 | server d64fb61ad0, load 505f3948f3 |
| 3-N-mongo/e3-c1024 | 5,880.7/s at 1,024 (one step) | none | none | 5,880.7/s at 1,024, errors 0 | none | none | none | 40.11 31.05 26.00 | 44.99 35.27 28.10 | server d64fb61ad0, load 505f3948f3 |
| 3-N-mongo/e3-sweep | 6,216.8/s at 1,024 | 5,427.9/s at 256 | 4,096: 5.5% (7,182 × 429 wow.command.busy, 2,286 × 504 wow.wait.timeout) | 5,473.6/s at 4,096, errors 7,182 × http-429-wow.command.busy, 2,286 × http-504-wow.wait.timeout | none | none | none | 48.70 32.14 25.30 | 39.21 28.06 24.53 | server d64fb61ad0, load 505f3948f3 |
| 3-N-postgres/e1-c1024 | 22,035.0/s at 1,024 (one step) | 22,035.0/s at 1,024 | none | 22,035.0/s at 1,024, errors 0 | none | none | none | 50.43 31.28 20.78 | 48.25 35.28 23.30 | server d64fb61ad0, load 505f3948f3 |
| 3-N-postgres/e1-sweep | 23,664.4/s at 1,024 | 23,664.4/s at 1,024 | 4,096: 8.5% (67,421 × 429 wow.command.busy) | 24,344.1/s at 4,096, errors 67,421 × http-429-wow.command.busy | none | none | none | 14.29 12.16 11.57 | 40.08 22.86 15.89 | server d64fb61ad0, load 505f3948f3 |
| 3-N-postgres/e3-c1024 | 6,475.4/s at 1,024 (one step) | none | none | 6,475.4/s at 1,024, errors 0 | none | none | none | 48.25 35.28 23.30 | 34.13 34.27 24.01 | server d64fb61ad0, load 505f3948f3 |
| 3-N-postgres/e3-sweep | 7,904.7/s at 1,024 | 6,888.4/s at 256 | 4,096: 7.6% (16,314 × 429 wow.command.busy, 227 × 504 wow.wait.timeout) | 6,673.9/s at 4,096, errors 16,314 × http-429-wow.command.busy, 227 × http-504-wow.wait.timeout | none | none | none | 40.08 22.86 15.89 | 50.43 31.28 20.78 | server d64fb61ad0, load 505f3948f3 |

The allowed JVMs (environment.txt) over 18 measurements, 358 samples: mean 0.7%, max 72.3% of one core; a step is void with two samples in a row at 5% or more, or a build request in a daemon's log (allowed-jvms.txt).

Other JVMs seen during the measurements: none.
