# m5max-snapshot: measurements

```text
## 01-single-node.sh 2026-12-07T11:07:39-0800
commit: 385f3accbf51ef253547ae51a687a1b44f2e87f0
server build: 385f3accbf51ef253547ae51a687a1b44f2e87f0 (/Users/ahoowang/.gemini/antigravity/worktrees/6136d06f-55d4-47dc-a250-e980b36946f7/swarm-backends-fixer-096c0e8d/test/benchmarks/server/build/install/benchmark-server)
load generator build: 385f3accbf51ef253547ae51a687a1b44f2e87f0
changed paths: 0
machine: Mac17,14, Apple M5 Max, 18 cores (6 Super + 12 Performance), 64 GB
macOS: 27.2.1 (26B131)
engine: OrbStack 2.2.5 (2020500)
docker: 29.8.2, 16 CPUs, 50498138112 bytes
jdk: OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS)
step JFR: off
allowed JVMs (pid, %cpu, rss KB, started, command): none
## 02-three-nodes.sh 2026-12-07T11:57:48-0800
commit: 385f3accbf51ef253547ae51a687a1b44f2e87f0
server build: 385f3accbf51ef253547ae51a687a1b44f2e87f0 (/Users/ahoowang/.gemini/antigravity/worktrees/6136d06f-55d4-47dc-a250-e980b36946f7/swarm-backends-fixer-096c0e8d/test/benchmarks/server/build/install/benchmark-server)
load generator build: 385f3accbf51ef253547ae51a687a1b44f2e87f0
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
| 1-S-mongo/e1-hot-sweep | 9,204.7/s at 1,024 | 8,317.0/s at 256 | 4,096: 51.0% (324,537 × 429 wow.command.busy, 160 × 504 wow.wait.timeout) | 10,412.8/s at 4,096, errors 324,537 × http-429-wow.command.busy, 160 × http-504-wow.wait.timeout | none | none | none | 17.12 14.80 13.81 | 18.13 12.28 12.25 | server 385f3accbf, load 385f3accbf |
| 1-S-mongo/e1-sweep | 14,022.2/s at 256 | 14,022.2/s at 256 | none | 11,645.5/s at 4,096, errors 0 | none | none | none | 13.40 12.22 11.27 | 22.05 14.19 12.05 | server 385f3accbf, load 385f3accbf |
| 1-S-mongo/e1-top | 11,400.1/s at 4,096 | none | 8,192: 65.6% (515,370 × 429 wow.command.busy) | 9,021.3/s at 8,192, errors 515,370 × http-429-wow.command.busy | none | none | none | 22.05 14.19 12.05 | 33.71 19.64 14.35 | server 385f3accbf, load 385f3accbf |
| 1-S-mongo/e1-zipf-sweep | 14,040.0/s at 1,024 | 13,643.2/s at 256 | 4,096: 14.5% (84,922 × 429 wow.command.busy) | 16,733.7/s at 4,096, errors 84,922 × http-429-wow.command.busy | none | none | none | 20.01 16.68 14.20 | 17.12 14.80 13.81 | server 385f3accbf, load 385f3accbf |
| 1-S-mongo/e3-sweep | 5,263.7/s at 256 | 5,263.7/s at 256 | 4,096: 79.2% (408,247 × 429 wow.command.busy, 2,493 × 504 wow.wait.timeout) | 3,585.9/s at 4,096, errors 408,247 × http-429-wow.command.busy, 2,493 × http-504-wow.wait.timeout | none | none | none | 33.71 19.64 14.35 | 20.01 16.68 14.20 | server 385f3accbf, load 385f3accbf |
| 1-S-postgres/e1-hot-sweep | 11,486.1/s at 256 | 11,486.1/s at 256 | 4,096: 46.4% (486,249 × 429 wow.command.busy) | 18,727.5/s at 4,096, errors 486,249 × http-429-wow.command.busy | none | none | none | 19.37 15.21 12.12 | 21.57 13.22 11.50 | server 385f3accbf, load 385f3accbf |
| 1-S-postgres/e1-sweep | 37,677.5/s at 1,024 | 37,677.5/s at 1,024 | none | 36,409.0/s at 4,096, errors 0 | none | none | none | 8.83 5.82 5.72 | 23.43 12.23 8.29 | server 385f3accbf, load 385f3accbf |
| 1-S-postgres/e1-top | 37,471.8/s at 4,096 | 37,471.8/s at 4,096 | none | 20,565.5/s at 8,192, errors 2,952 × http-429-wow.command.busy | none | none | none | 23.43 12.23 8.29 | 23.65 14.95 9.70 | server 385f3accbf, load 385f3accbf |
| 1-S-postgres/e1-zipf-sweep | 17,561.9/s at 256 | 17,561.9/s at 256 | 4,096: 14.4% (111,931 × 429 wow.command.busy) | 22,198.3/s at 4,096, errors 111,931 × http-429-wow.command.busy | none | none | none | 21.40 16.43 11.59 | 19.37 15.21 12.12 | server 385f3accbf, load 385f3accbf |
| 1-S-postgres/e3-sweep | 9,491.7/s at 1,024 | 8,651.8/s at 256 | 4,096: 68.8% (417,117 × 429 wow.command.busy, 770 × 504 wow.wait.timeout) | 6,321.5/s at 4,096, errors 417,117 × http-429-wow.command.busy, 770 × http-504-wow.wait.timeout | none | none | none | 23.65 14.95 9.70 | 21.40 16.43 11.59 | server 385f3accbf, load 385f3accbf |
| 3-N-mongo/e1-c1024 | 12,887.0/s at 1,024 (one step) | none | none | 12,887.0/s at 1,024, errors 0 | none | none | none | 52.28 31.77 24.43 | 50.16 35.54 26.49 | server 385f3accbf, load 385f3accbf |
| 3-N-mongo/e1-sweep | 13,204.0/s at 1,024 | 11,569.6/s at 256 | 4,096: 10.1% (44,381 × 429 wow.command.busy) | 13,215.4/s at 4,096, errors 44,381 × http-429-wow.command.busy | none | none | none | 3.52 10.09 18.31 | 33.25 20.27 20.09 | server 385f3accbf, load 385f3accbf |
| 3-N-mongo/e1-sweep.void-1 | 13,085.1/s at 1,024 | 13,085.1/s at 1,024 | 4,096: 10.1% (43,742 × 429 wow.command.busy) | 13,031.7/s at 4,096, errors 43,742 × http-429-wow.command.busy | 256 | none (an attempt set aside: void by the rule in force when it was measured, the script's log) | none | 33.73 38.84 29.09 | 45.28 34.66 29.02 | server 385f3accbf, load 385f3accbf |
| 3-N-mongo/e3-c1024 | 4,193.6/s at 1,024 (one step) | none | none | 4,193.6/s at 1,024, errors 0 | none | none | none | 50.16 35.54 26.49 | 38.70 34.96 27.06 | server 385f3accbf, load 385f3accbf |
| 3-N-mongo/e3-sweep | 4,160.6/s at 256 | 4,160.6/s at 256 | 4,096: 7.2% (4,758 × 429 wow.command.busy, 3,989 × 504 wow.wait.timeout) | 3,731.8/s at 4,096, errors 4,758 × http-429-wow.command.busy, 3,989 × http-504-wow.wait.timeout | none | none | none | 33.25 20.27 20.09 | 52.28 31.77 24.43 | server 385f3accbf, load 385f3accbf |
| 3-N-postgres/e1-c1024 | 20,435.7/s at 1,024 (one step) | 20,435.7/s at 1,024 | none | 20,435.7/s at 1,024, errors 0 | none | none | none | 64.41 38.58 25.26 | 58.32 42.44 27.85 | server 385f3accbf, load 385f3accbf |
| 3-N-postgres/e1-sweep | 21,417.7/s at 1,024 | 21,417.7/s at 1,024 | 4,096: 8.5% (61,296 × 429 wow.command.busy) | 22,038.9/s at 4,096, errors 61,296 × http-429-wow.command.busy | none | none | none | 23.89 15.03 13.27 | 59.68 30.68 19.80 | server 385f3accbf, load 385f3accbf |
| 3-N-postgres/e3-c1024 | 6,087.9/s at 1,024 (one step) | none | none | 6,087.9/s at 1,024, errors 0 | none | none | none | 58.32 42.44 27.85 | 52.71 44.14 29.78 | server 385f3accbf, load 385f3accbf |
| 3-N-postgres/e3-sweep | 7,221.8/s at 1,024 | 6,180.0/s at 256 | 4,096: 8.2% (17,087 × 429 wow.command.busy, 148 × 504 wow.wait.timeout) | 6,422.9/s at 4,096, errors 17,087 × http-429-wow.command.busy, 148 × http-504-wow.wait.timeout | none | none | none | 59.68 30.68 19.80 | 64.41 38.58 25.26 | server 385f3accbf, load 385f3accbf |

Other JVMs seen during the measurements: none.
