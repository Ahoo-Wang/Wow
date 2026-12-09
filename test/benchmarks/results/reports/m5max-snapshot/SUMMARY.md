# m5max-snapshot: measurements

```text
## 01-single-node.sh 2026-12-08T20:09:57-0800
commit: d64fb61ad0aed5bdc21811d9956df5b8b9ebd131
server build: d64fb61ad0aed5bdc21811d9956df5b8b9ebd131 (<checkout>/test/benchmarks/server/build/install/benchmark-server)
load generator build: d64fb61ad0aed5bdc21811d9956df5b8b9ebd131
changed paths: 0
machine: Mac17,14, Apple M5 Max, 18 cores (6 Super + 12 Performance), 64 GB
macOS: 27.2.1 (26B131)
engine: OrbStack 2.2.5 (2020500)
docker: 29.8.2, 16 CPUs, 50498138112 bytes
jdk: OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS)
step JFR: off
allowed JVMs (pid, %cpu, rss KB, started, command):  16604 17270 54712 79240 87988
  16604   0.0 5236736 Tue Dec  8 19:17:50 2026     /Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home/bin/java --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.inv
  17270   0.0 1620288 Tue Dec  8 19:19:41 2026     /Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home/bin/java -cp ~/.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kot
  54712   0.0 1413824 Tue Dec  8 14:58:23 2026     /Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin/java --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.inv
  79240   0.0 2089632 Tue Dec  8 19:59:05 2026     /Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin/java -cp ~/.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kot
  87988   0.0 161520 Tue Dec  8 04:50:14 2026     /Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home/bin/java -cp <checkout>/examples/
## 02-three-nodes.sh 2026-12-08T20:59:24-0800
commit: d64fb61ad0aed5bdc21811d9956df5b8b9ebd131
server build: d64fb61ad0aed5bdc21811d9956df5b8b9ebd131 (<checkout>/test/benchmarks/server/build/install/benchmark-server)
load generator build: d64fb61ad0aed5bdc21811d9956df5b8b9ebd131
changed paths: 0
machine: Mac17,14, Apple M5 Max, 18 cores (6 Super + 12 Performance), 64 GB
macOS: 27.2.1 (26B131)
engine: OrbStack 2.2.5 (2020500)
docker: 29.8.2, 16 CPUs, 50498138112 bytes
jdk: OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS)
step JFR: off
allowed JVMs (pid, %cpu, rss KB, started, command):  16604 17270 54712 79240 87988
  16604   0.0 1410832 Tue Dec  8 19:17:50 2026     /Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home/bin/java --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.inv
  17270   0.0 1618704 Tue Dec  8 19:19:41 2026     /Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home/bin/java -cp ~/.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kot
  54712   0.0 1383680 Tue Dec  8 14:58:23 2026     /Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin/java --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.inv
  79240   0.0 2126752 Tue Dec  8 19:59:05 2026     /Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin/java -cp ~/.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kot
  87988   0.0 422976 Tue Dec  8 04:50:14 2026     /Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home/bin/java -cp <checkout>/examples/
```

| Measurement | Peak (failed 1% or less) or result | Sustainable | Failed more than 1% | Last step or provenance | Disturbed steps | Void steps | Generator-bound steps | Load before | Load after | Builds |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-S-mongo/e1-hot-sweep | 10,337.7/s at 1,024 | 9,727.9/s at 256 | 4,096: 52.0% (352,196 × 429 wow.command.busy, 320 × 504 wow.wait.timeout) | 10,853.5/s at 4,096, errors 352,196 × http-429-wow.command.busy, 320 × http-504-wow.wait.timeout | none | none | none | 20.46 13.73 11.92 | 18.09 10.23 10.09 | server d64fb61ad0, load d64fb61ad0 |
| 1-S-mongo/e1-sweep | 14,709.1/s at 256 | 14,709.1/s at 256 | none | 12,488.0/s at 4,096, errors 0 | none | none | none | 12.96 11.71 9.31 | 22.41 13.75 10.50 | server d64fb61ad0, load d64fb61ad0 |
| 1-S-mongo/e1-top | 12,474.7/s at 4,096 | none | 8,192: 68.2% (610,271 × 429 wow.command.busy) | 9,494.6/s at 8,192, errors 610,271 × http-429-wow.command.busy | none | none | none | 22.41 13.75 10.50 | 25.94 16.33 11.79 | server d64fb61ad0, load d64fb61ad0 |
| 1-S-mongo/e1-zipf-sweep | 14,921.7/s at 1,024 | 14,243.3/s at 256 | 4,096: 14.9% (91,534 × 429 wow.command.busy) | 17,494.9/s at 4,096, errors 91,534 × http-429-wow.command.busy | none | none | none | 16.70 14.11 11.85 | 20.46 13.73 11.92 | server d64fb61ad0, load d64fb61ad0 |
| 1-S-mongo/e3-sweep | 5,482.5/s at 256 | 5,482.5/s at 256 | 4,096: 71.9% (297,196 × 429 wow.command.busy, 2,778 × 504 wow.wait.timeout) | 3,903.5/s at 4,096, errors 297,196 × http-429-wow.command.busy, 2,778 × http-504-wow.wait.timeout | none | none | none | 24.99 16.30 11.80 | 16.70 14.11 11.85 | server d64fb61ad0, load d64fb61ad0 |
| 1-S-postgres/e1-hot-sweep | 10,295.7/s at 1,024 | 10,085.1/s at 256 | 4,096: 46.9% (548,970 × 429 wow.command.busy) | 20,740.4/s at 4,096, errors 548,970 × http-429-wow.command.busy | none | none | none | 19.59 11.78 8.74 | 25.64 13.08 9.59 | server d64fb61ad0, load d64fb61ad0 |
| 1-S-postgres/e1-sweep | 40,793.0/s at 1,024 | 38,888.5/s at 4,096 | none | 38,888.5/s at 4,096, errors 0 | none | none | none | 8.87 5.25 4.56 | 13.64 9.27 6.39 | server d64fb61ad0, load d64fb61ad0 |
| 1-S-postgres/e1-top | 38,737.9/s at 4,096 | 38,737.9/s at 4,096 | 8,192: 3.2% (21,743 × 429 wow.command.busy) | 21,879.5/s at 8,192, errors 21,743 × http-429-wow.command.busy | none | none | none | 13.64 9.27 6.39 | 14.46 10.97 7.34 | server d64fb61ad0, load d64fb61ad0 |
| 1-S-postgres/e1-zipf-sweep | 18,694.6/s at 256 | 18,694.6/s at 256 | 4,096: 14.7% (126,740 × 429 wow.command.busy) | 24,514.9/s at 4,096, errors 126,740 × http-429-wow.command.busy | none | none | none | 9.82 9.23 7.45 | 19.59 11.78 8.74 | server d64fb61ad0, load d64fb61ad0 |
| 1-S-postgres/e3-sweep | 8,837.8/s at 1,024 | 8,436.3/s at 256 | 4,096: 69.4% (422,730 × 429 wow.command.busy, 488 × 504 wow.wait.timeout) | 6,222.6/s at 4,096, errors 422,730 × http-429-wow.command.busy, 488 × http-504-wow.wait.timeout | none | none | none | 14.46 10.97 7.34 | 9.82 9.23 7.45 | server d64fb61ad0, load d64fb61ad0 |
| 3-N-mongo/e1-c1024 | 12,106.9/s at 1,024 (one step) | none | none | 12,106.9/s at 1,024, errors 0 | none | none | none | 34.88 30.61 26.43 | 41.55 33.28 27.79 | server d64fb61ad0, load d64fb61ad0 |
| 3-N-mongo/e1-sweep | 12,970.1/s at 256 | 12,970.1/s at 256 | 4,096: 12.0% (47,135 × 429 wow.command.busy) | 11,566.0/s at 4,096, errors 47,135 × http-429-wow.command.busy | none | none | none | 30.11 35.34 25.38 | 42.76 32.29 25.92 | server d64fb61ad0, load d64fb61ad0 |
| 3-N-mongo/e3-c1024 | 4,182.8/s at 1,024 (one step) | none | none | 4,182.8/s at 1,024, errors 0 | none | none | none | 41.55 33.28 27.79 | 41.17 35.21 29.01 | server d64fb61ad0, load d64fb61ad0 |
| 3-N-mongo/e3-sweep | 4,415.9/s at 256 | 4,415.9/s at 256 | 4,096: 5.6% (5,629 × 429 wow.command.busy, 1,298 × 504 wow.wait.timeout) | 3,913.7/s at 4,096, errors 5,629 × http-429-wow.command.busy, 1,298 × http-504-wow.wait.timeout | none | none | none | 42.76 32.29 25.92 | 34.88 30.61 26.43 | server d64fb61ad0, load d64fb61ad0 |
| 3-N-postgres/e1-c1024 | 23,253.3/s at 1,024 (one step) | 23,253.3/s at 1,024 | none | 23,253.3/s at 1,024, errors 0 | none | none | none | 42.81 29.98 20.04 | 63.39 38.58 24.14 | server d64fb61ad0, load d64fb61ad0 |
| 3-N-postgres/e1-sweep | 24,635.2/s at 1,024 | 24,635.2/s at 1,024 | 4,096: 8.3% (68,773 × 429 wow.command.busy) | 25,176.9/s at 4,096, errors 68,773 × http-429-wow.command.busy | none | none | none | 15.40 10.75 10.28 | 49.41 25.00 15.96 | server d64fb61ad0, load d64fb61ad0 |
| 3-N-postgres/e3-c1024 | 6,437.0/s at 1,024 (one step) | none | none | 6,437.0/s at 1,024, errors 0 | none | none | none | 63.39 38.58 24.14 | 53.66 40.42 26.08 | server d64fb61ad0, load d64fb61ad0 |
| 3-N-postgres/e3-sweep | 8,116.2/s at 1,024 | 7,111.7/s at 256 | 4,096: 7.1% (14,812 × 429 wow.command.busy, 1,177 × 504 wow.wait.timeout) | 6,999.9/s at 4,096, errors 14,812 × http-429-wow.command.busy, 1,177 × http-504-wow.wait.timeout | none | none | none | 49.41 25.00 15.96 | 42.81 29.98 20.04 | server d64fb61ad0, load d64fb61ad0 |

The allowed JVMs (environment.txt) over 18 measurements, 354 samples: mean 0.6%, max 77.4% of one core; a step is void with two samples in a row at 5% or more, or a build request in a daemon's log (allowed-jvms.txt).

Other JVMs seen during the measurements: none.
