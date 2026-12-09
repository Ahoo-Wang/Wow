# m5max-diag-20261209: measurements

```text
## diag.sh 2026-12-09T11:21:23-0800
commit: 3a5f39a7dbf2fae927f3abb13c8e36101b9ba451
server build: d64fb61ad0aed5bdc21811d9956df5b8b9ebd131 (<checkout>/test/benchmarks/results/e2e/installs/d64fb61ad0/benchmark-server)
load generator build: 505f3948f32dcf39a8498957a61ff3ed6282a8c9
changed paths: 0
machine: Mac17,14, Apple M5 Max, 18 cores (6 Super + 12 Performance), 64 GB
macOS: 27.2.1 (26B131)
engine: OrbStack 2.2.5 (2020500)
docker: 29.8.2, 16 CPUs, 50498138112 bytes
jdk: OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS)
mode: diagnostic
step JFR: off
allowed JVMs (pid, %cpu, rss KB, started, command): 37488 8705 62036 87988 91415
  37488   0.0 1663552 Wed Dec  9 00:10:26 2026     /Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home/bin/java --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.inv
  62036   0.0 3186512 Wed Dec  9 01:50:00 2026     /Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin/java --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.inv
  87988   0.0 437648 Tue Dec  8 04:50:14 2026     /Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home/bin/java -cp <another checkout>/examples/
  91415   0.0 988336 Wed Dec  9 08:33:57 2026     /Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin/java -cp ~/.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotl
```

| Measurement | Peak (failed 1% or less) or result | Sustainable | Failed more than 1% | Last step or provenance | Disturbed steps | Void steps | Generator-bound steps | Load before | Load after | Builds |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-S-mongo/e1-hot-sweep | 10,169.9/s at 256 | 10,169.9/s at 256 | 4,096: 46.4% (495,971 × 429 wow.command.busy) | 19,067.0/s at 4,096, errors 495,971 × http-429-wow.command.busy | none | none | none | 17.82 15.51 18.12 | 12.90 11.90 15.51 | server d64fb61ad0, load 3a5f39a7db |
| 1-S-postgres/e1-sweep | 39,400.0/s at 1,024 | 39,400.0/s at 1,024 | none | 38,757.2/s at 4,096, errors 0 | none | none | none | 9.26 12.88 19.20 | 25.64 16.33 18.56 | server d64fb61ad0, load 3a5f39a7db |
| 3-N-postgres/e1-c1024 | 23,180.8/s at 1,024 (one step) | 23,180.8/s at 1,024 | none | 23,180.8/s at 1,024, errors 0 | none | none | none | 45.77 23.69 18.70 | 48.57 29.64 21.42 | server d64fb61ad0, load 3a5f39a7db |
| 3-N-postgres/e1-sweep | 23,268.2/s at 1,024 | 23,268.2/s at 1,024 | 4,096: 8.5% (68,381 × 429 wow.command.busy) | 24,489.1/s at 4,096, errors 68,381 × http-429-wow.command.busy | none | none | none | 12.85 11.88 15.19 | 45.77 23.69 18.70 | server d64fb61ad0, load 3a5f39a7db |

The allowed JVMs (environment.txt) over 4 measurements, 79 samples: mean 0.2%, max 4.0% of one core; a step is void with two samples in a row at 5% or more, or a build request in a daemon's log (allowed-jvms.txt).

Other JVMs seen during the measurements: none.
