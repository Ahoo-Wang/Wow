# rc5-snapshot-20261210-0444: measurements

```text
## 01-single-node.sh 2026-12-09T20:44:11-0800
commit: 1e79800e1fbe164e2cb2c5ee35fbcb8684ced761
server build: 1e79800e1fbe164e2cb2c5ee35fbcb8684ced761 (<checkout>/test/benchmarks/server/build/install/benchmark-server)
load generator build: 1e79800e1fbe164e2cb2c5ee35fbcb8684ced761
changed paths: 0
machine: Mac17,14, Apple M5 Max, 18 cores (6 Super + 12 Performance), 64 GB
macOS: 27.2.1 (26B131)
engine: OrbStack 2.2.5 (2020500)
docker: 29.8.2, 16 CPUs, 50498138112 bytes
jdk: OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS)
mode: clean
step JFR: off
allowed JVMs (pid, %cpu, rss KB, started, command): 11109 11158 12447 
  11109   0.1 5068960 Wed Dec  9 20:20:01 2026     /Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin/java --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.inv
  11158   0.0 914768 Wed Dec  9 20:20:38 2026     /Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin/java -cp ~/.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotl
## 02-three-nodes.sh 2026-12-09T21:33:16-0800
commit: 1e79800e1fbe164e2cb2c5ee35fbcb8684ced761
server build: 1e79800e1fbe164e2cb2c5ee35fbcb8684ced761 (<checkout>/test/benchmarks/server/build/install/benchmark-server)
load generator build: 1e79800e1fbe164e2cb2c5ee35fbcb8684ced761
changed paths: 0
machine: Mac17,14, Apple M5 Max, 18 cores (6 Super + 12 Performance), 64 GB
macOS: 27.2.1 (26B131)
engine: OrbStack 2.2.5 (2020500)
docker: 29.8.2, 16 CPUs, 50498138112 bytes
jdk: OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS)
mode: clean
step JFR: off
allowed JVMs (pid, %cpu, rss KB, started, command): 11109 11158 12447 
  11109   0.0 1637968 Wed Dec  9 20:20:01 2026     /Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin/java --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.inv
  11158   0.0 894736 Wed Dec  9 20:20:38 2026     /Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin/java -cp ~/.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotl
```

| Measurement | Peak (failed 1% or less) or result | Sustainable | Failed more than 1% | Last step or provenance | Disturbed steps | Void steps | Generator-bound steps | Load before | Load after | Builds |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1-S-mongo/e1-hot-sweep | 10,332.7/s at 256 | 10,332.7/s at 256 | 4,096: 47.1% (514,265 × 429 wow.command.busy) | 19,223.4/s at 4,096, errors 514,265 × http-429-wow.command.busy | none | none | none | 19.43 12.99 11.21 | 24.76 12.95 10.98 | server 1e79800e1f, load 1e79800e1f |
| 1-S-mongo/e1-sweep | ≥ 28,764.4/s at 4,096 | 27,726.5/s at 1,024 | none | 28,764.4/s at 4,096, errors 0 | none | none | none | 13.01 10.81 8.99 | 22.22 13.40 10.30 | server 1e79800e1f, load 1e79800e1f |
| 1-S-mongo/e1-top | 27,597.1/s at 4,096 | none | none | 18,442.9/s at 8,192, errors 0 | none | none | none | 22.22 13.40 10.30 | 15.47 13.60 10.69 | server 1e79800e1f, load 1e79800e1f |
| 1-S-mongo/e1-zipf-sweep | 15,722.9/s at 1,024 | 14,539.0/s at 256 | 4,096: 14.7% (95,420 × 429 wow.command.busy) | 18,425.1/s at 4,096, errors 95,420 × http-429-wow.command.busy | none | none | none | 14.84 12.80 10.92 | 19.43 12.99 11.21 | server 1e79800e1f, load 1e79800e1f |
| 1-S-mongo/e3-sweep | 9,143.4/s at 1,024 | 6,496.1/s at 256 | 4,096: 67.4% (411,774 × 429 wow.command.busy, 1,848 × 504 wow.wait.timeout) | 6,664.9/s at 4,096, errors 411,774 × http-429-wow.command.busy, 1,848 × http-504-wow.wait.timeout | none | none | none | 15.47 13.60 10.69 | 14.84 12.80 10.92 | server 1e79800e1f, load 1e79800e1f |
| 1-S-postgres/e1-hot-sweep | 11,124.2/s at 256 | 11,124.2/s at 256 | 4,096: 47.1% (545,353 × 429 wow.command.busy) | 20,422.2/s at 4,096, errors 545,353 × http-429-wow.command.busy | none | none | none | 20.25 12.91 9.02 | 16.04 10.89 8.91 | server 1e79800e1f, load 1e79800e1f |
| 1-S-postgres/e1-sweep | 40,240.4/s at 1,024 | 40,240.4/s at 1,024 | none | 38,691.8/s at 4,096, errors 0 | none | none | none | 7.39 3.08 2.07 | 18.43 9.52 5.03 | server 1e79800e1f, load 1e79800e1f |
| 1-S-postgres/e1-top | 38,808.4/s at 4,096 | 38,808.4/s at 4,096 | 8,192: 3.5% (22,753 × 429 wow.command.busy) | 21,160.6/s at 8,192, errors 22,753 × http-429-wow.command.busy | none | none | none | 18.43 9.52 5.03 | 15.93 11.18 6.13 | server 1e79800e1f, load 1e79800e1f |
| 1-S-postgres/e1-zipf-sweep | 18,145.0/s at 1,024 | 18,069.0/s at 256 | 4,096: 14.8% (121,758 × 429 wow.command.busy) | 23,392.1/s at 4,096, errors 121,758 × http-429-wow.command.busy | none | none | none | 12.40 11.52 7.63 | 20.25 12.91 9.02 | server 1e79800e1f, load 1e79800e1f |
| 1-S-postgres/e3-sweep | 9,023.6/s at 1,024 | 8,946.7/s at 256 | 4,096: 70.3% (465,984 × 429 wow.command.busy, 2,294 × 504 wow.wait.timeout) | 6,593.0/s at 4,096, errors 465,984 × http-429-wow.command.busy, 2,294 × http-504-wow.wait.timeout | none | none | none | 15.93 11.18 6.13 | 13.04 11.63 7.65 | server 1e79800e1f, load 1e79800e1f |
| 3-N-mongo/e1-c1024 | 19,199.3/s at 1,024 (one step) | 19,199.3/s at 1,024 | none | 19,199.3/s at 1,024, errors 0 | none | none | none | 40.94 32.50 26.96 | 39.91 33.95 28.01 | server 1e79800e1f, load 1e79800e1f |
| 3-N-mongo/e1-sweep | 18,831.4/s at 1,024 | 18,831.4/s at 1,024 | 4,096: 8.7% (55,854 × 429 wow.command.busy) | 19,416.1/s at 4,096, errors 55,854 × http-429-wow.command.busy | none | none | none | 22.46 31.38 24.17 | 50.18 32.77 25.86 | server 1e79800e1f, load 1e79800e1f |
| 3-N-mongo/e3-c1024 | 6,488.6/s at 1,024 (one step) | none | none | 6,488.6/s at 1,024, errors 0 | none | none | none | 39.91 33.95 28.01 | 44.33 36.14 29.34 | server 1e79800e1f, load 1e79800e1f |
| 3-N-mongo/e3-sweep | 6,186.8/s at 1,024 | 5,518.5/s at 256 | 4,096: 4.0% (5,383 × 429 wow.command.busy, 1,672 × 504 wow.wait.timeout) | 5,696.9/s at 4,096, errors 5,383 × http-429-wow.command.busy, 1,672 × http-504-wow.wait.timeout | none | none | none | 50.18 32.77 25.86 | 40.94 32.50 26.96 | server 1e79800e1f, load 1e79800e1f |
| 3-N-postgres/e1-c1024 | 22,140.0/s at 1,024 (one step) | 22,140.0/s at 1,024 | none | 22,140.0/s at 1,024, errors 0 | none | none | none | 47.88 32.39 21.62 | 39.00 33.01 22.85 | server 1e79800e1f, load 1e79800e1f |
| 3-N-postgres/e1-sweep | 23,721.9/s at 1,024 | 23,721.9/s at 1,024 | 4,096: 8.5% (68,176 × 429 wow.command.busy) | 24,509.8/s at 4,096, errors 68,176 × http-429-wow.command.busy | none | none | none | 17.72 12.86 11.07 | 55.57 27.51 17.25 | server 1e79800e1f, load 1e79800e1f |
| 3-N-postgres/e3-c1024 | 6,528.3/s at 1,024 (one step) | none | none | 6,528.3/s at 1,024, errors 0 | none | none | none | 39.00 33.01 22.85 | 47.95 37.22 25.36 | server 1e79800e1f, load 1e79800e1f |
| 3-N-postgres/e3-sweep | 8,003.1/s at 1,024 | 6,971.3/s at 256 | 4,096: 6.2% (10,473 × 429 wow.command.busy, 3,030 × 504 wow.wait.timeout) | 6,810.3/s at 4,096, errors 10,473 × http-429-wow.command.busy, 3,030 × http-504-wow.wait.timeout | none | none | none | 51.20 27.07 17.15 | 47.88 32.39 21.62 | server 1e79800e1f, load 1e79800e1f |

The allowed JVMs (environment.txt) over 18 measurements, 358 samples: mean 0.4%, max 61.1% of one core; a step is void with two samples in a row at 5% or more, or a build request in a daemon's log (allowed-jvms.txt).

Other JVMs seen during the measurements: none.
