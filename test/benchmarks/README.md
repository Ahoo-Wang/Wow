# Benchmarks

The end-to-end benchmark of Wow, its harness and the committed results. A claim about performance comes only from requests that enter through HTTP and complete when the client can see the result it waits for, with the service, its store and the bus in processes of their own. Wow is measured against itself, a change against the code before it; [Axon](#the-industry-comparison) is the one other framework.

This page says what to run, where, and how to read it. The details stand once, beside their code: `harness/bench.sh` without arguments prints every command and option, `answers` in `.github/scripts/bench.mjs` and the `bench-*.mjs` beside it says what each suite measures, and a report prints its own method.

## Where to measure

| To learn | Run | Where |
| --- | --- | --- |
| What a change costs | `bench.yml`: head against baseline, paired on one runner | GitHub Actions |
| A figure the documentation quotes; several machines; replicated stores | `.github/gcp-ci/bench-cluster/cluster-bench.sh` ([its guide](../../.github/gcp-ci/bench-cluster/README.md)) | The GCP C3 cluster |
| What a build, an option or an idle node costs, while you work on it | `bench.sh abba`, `bench.sh idle`, a session; `lease-storm.sh`; `gateway-affinity.sh full` | The Apple M5 Max, under the batch lock |
| Whether a scenario or a script works | Any of them, briefly | Any machine; none of its figures is quoted |

- **No other local machine measures.** Figures of two machines do not compare, and what is on record locally is the M5 Max's.
- **The tiers never run locally.** Sessions share that machine, and on it the load generator, the servers and the stores take each other's CPU, so a local result gives a direction and says so.
- **A page quotes only a committed report**, never an Actions run. [`results/reports/`](results/reports/README.md) says what a report records and how its figures reach a page, which `docs-performance.mjs` checks.
- **Services and load generator run on JDK 25**, the runtime Wow recommends; `bench.sh` refuses an older `JAVA_HOME`. The build still compiles for 21. Only the `jdk` suites put a server on 21, to measure the runtime.
- The cluster costs money by the hour: run `cluster-bench.sh down` as soon as the measurement is read.

## Before a run

- **Size it from the decision.** Say which decision waits for it and how small a difference would change that decision, then take the smallest tier and the fewest rounds that can show it. Stop when the answer is clear. A run of hours says first why nothing smaller will do; tell the owner before one that holds the M5 Max for an hour or more.
- **Take the run that passes through the changed code**, and name the scenario that does: E1 says nothing of a saga. [CONTRIBUTING.md](../../CONTRIBUTING.md#opening-a-pull-request) says which pull requests need one.
- **Set the threshold before the first run** when a mechanism exists only to be fast, and measure it alone. `gateway-affinity.sh` shows how. What misses its threshold does not stay.
- **A pure move needs no load.** Compare the compiled classes at the merge base and at the head with `javap -c -p`: the same allocating instructions in each moved function and its callers, the same fields in each continuation and lambda class. That takes minutes and answers directly what a benchmark only samples.
- **The shared server gains no backend for one suite.** Every suite's arms run that distribution, and the comparison with Axon reads its start-up and memory. A suite that needs another store gets a server of its own, as `search-server/` is.

## Reading a result

- **Compare within a run, never across runs.** The two arms of a pair ran on one machine, minutes apart. An absolute figure is its machine's: one micro-benchmark differed by 1.5 to 1.9 times between two CPU models. Name the CPU beside an absolute figure that a decision rests on.
- **A difference needs a band.** The report calls a latency ratio higher or lower only when its whole 95% interval clears the suite's A/A threshold, which `bench-noise.mjs` takes from runs of identical code; without a threshold it is `uncalibrated`. One L3 run can show only a large change: a median of about 83% at p50 and 51% at p99. For 10 to 20%, raise `repeats`. The CPU per operation has no threshold; more than 5% more bytes allocated per operation is flagged.
- **In the component suites (L1), read the allocated bytes per operation first**: they are the steadiest figure. Two arms of identical code have still differed by about 4% on E1, 2% on E3 and 3% on E1-large, so one row past the 5% bound decides nothing: a cost the change added shows in every row, in the same direction. A row that went down needs no second run. Every L1 run is a fixed 20,000 operations, so their count explains nothing, and its timings only indicate.
- **Store round trips differ by up to 5%** between two arms of identical code, and more between runs. Read a flagged difference by command first. When it lies only in commands the change does not issue, it is the run. When neither that nor the compiled classes settle it, repeat the run once, beside a pair with one commit as both arms: it is a finding only when it comes back and exceeds that pair's spread.
- **Do not explain a difference with a pattern seen in a few arms.** "Round trips follow throughput" held in three runs, and the fourth contradicted it.
- **An invalid run gives no figure.** `generator-bound` means that the load generator was measured, not the servers. Explain or fix each anomaly at the head of the report before you read a ratio below it.
- **Quote a PostgreSQL figure with its connection pool**, 10 unless the run sets another, and with its CPU layout. The report's runners table gives both.
- `bench.pipeline.enabled=true` costs the node something, and `--mode=diagnostic` reads while it measures: never compare such a run with one without them.

## On GitHub Actions

`.github/workflows/bench.yml` never runs on a pull request by itself and is no merge signal. Dispatch it on your own branch, or push a run branch and delete it afterwards:

```bash
gh workflow run bench.yml --ref <your-branch> -f head_ref=<your-branch> -f base_ref=main
git push origin HEAD:bench-run/<name>          # settings: test/benchmarks/bench-run.json in that commit
```

```json
{ "tier": "L2", "base_ref": "main", "repeats": 4 }
```

**One ref keeps one run going and one waiting**, whoever started them: a third replaces the one that waits. So one run at a time on a ref, and the second of two that are to be read together only after the first has started. Runs on different refs go side by side.

Without `base_ref` the baseline is the newest `v10.*` release tag that has the server. Take the smallest tier that answers the question:

| Tier | Runs | For |
| --- | --- | --- |
| L1 | `component-*` at 1k accounts: round trips and bytes per operation, in one JVM, no HTTP | The cost of the kernel or a store |
| L2, the default | E1 and E3 on each store at 100k | A change on a hot path |
| L3 | Every `ab` suite at 1k and 100k | Before a release candidate, after a major merge |
| L4 | Sustainable rates, overload steps, three nodes with a hand-over, a million cold accounts | Capacity, and behaviour under overload |

`suites` takes suites or groups in place of a tier:

| Group | Answers |
| --- | --- |
| `ab`, `component`, `head` | What the tiers run |
| `curve` | Head against base at 16 to 512 clients, not at one peak |
| `jdk`, `jdk-saturation` | What the runtime alone changes, JDK 21 against 25 |
| `access`, `access-dataset`, `access-walk` | What access policies cost commands, dataset queries, and live commands while old streams are stamped |
| `sink`, `codecs` | What the ClickHouse and Elasticsearch sinks write, and what the codecs cost |
| `raw` | What the store alone can do with the writes Wow asks of it |
| `idle` | What idle nodes cost their store |
| `axon`, `axon-diag` | The industry comparison and its diagnostics |

`"aa": true` measures the head against itself. Add its entries with `node .github/scripts/bench-noise.mjs add <noise-history-entries.json>`, which rewrites `noise.json`; never edit that file by hand. `"profile": true` adds a run with a flight recording per arm, after the timed rounds. From 100k accounts up, a run first touches every account once, so that it does not measure the caches filling; the cold suites do not.

## On the M5 Max

From the repository root, with Docker and a JDK 25:

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
test/benchmarks/harness/bench.sh build
test/benchmarks/harness/bench.sh run --backend=postgres --scenario=E3 --rate=200       # one run on empty stores
test/benchmarks/harness/bench.sh saturate --scenario=E1 --max-concurrency=256          # where throughput levels off

test/benchmarks/harness/bench.sh up --backend=postgres --accounts=100000 --prime       # a session: seeded once
test/benchmarks/harness/bench.sh run --reuse --backend=postgres --accounts=100000 --scenario=E1 --rate=1900
test/benchmarks/harness/bench.sh down

# Two builds in turn, A B B A; an arm without an install is this tree's
test/benchmarks/harness/bench.sh abba --backend=postgres --scenario=E1 --concurrencies=1024,4096 --tmpfs \
  --arm='main|<main checkout>/test/benchmarks/server/build/install/benchmark-server|' --arm='branch||'
test/benchmarks/harness/bench.sh idle --backend=mongo --nodes=3                        # reads and CPU of idle nodes
```

- Runs of one session write on each other's data: compare them with each other only.
- `--tmpfs` keeps the disk image's stalls out of a comparison of two arms. A figure of its own keeps the disk.
- A run rebuilds an install that is not this tree's commit, and names the builds it measured in `install.txt`.
- Results go to `results/e2e/`, which git ignores. Evidence that is to stay becomes a report.

**The batch lock is the machine's quiet window**, one for all worktrees, so nobody is asked to pause and nobody announces an end:

- Put `test/benchmarks/harness/quiet.sh` before every heavy command on that machine: a Gradle build or test, `pnpm test` or `build`, a Storybook or dev server, any `docker` command. While a batch holds the machine it says who and since when, waits, then runs the command. Leave it waiting in the background and do what runs nothing.
- A batch takes the lock with `bench.sh lock --owner=<name> --wait`, exports `WOW_BENCH_OWNER=<name>` for its rounds, and ends with `bench.sh unlock --owner=<name>`; `abba` does so itself. It waits up to 600 s for heavy work already running, then fails and names what still runs. One batch at a time: the next queues with `--wait`.
- Never remove a living holder's lock, stop another session's process to get it, or run a heavy command around `quiet.sh`: the batch would measure your work. A dead holder's lock is taken over by itself.
- CI and the build scripts never call `quiet.sh`.

## What is measured

The domain is an account and a transfer saga (`server/`, `me.ahoo.wow.benchmark.transfer`): a withdrawal reads the balance and may be refused, a transfer runs over two accounts and is compensated.

| Scenario | Operation | Complete when |
| --- | --- | --- |
| E1 write | `Deposit` | committed; the Kafka publication runs afterwards |
| E2 read your write | `Deposit`, then a read of the state | the snapshot is stored and the read shows its version |
| E3 saga chain | `Prepare` from one account to another | the saga's `Entry` is stored on the target |
| E4 read | one state by id, or a list of ten | answered |
| E5 cluster | E1 and E3 on three nodes, round robin | as E1 and E3 |

- **Open loop** (`run`): each operation is due at its time whatever the earlier ones do, and its latency counts from then, so a slow server cannot slow the arrivals. This gives latency at a rate.
- **Closed loop** (`saturate`): clients double until throughput gains less than 5% twice or more than 1% fails. This gives the saturation point; its latencies only locate the knee.
- Keys are `uniform`, `zipf`, `hot` or `single`, from a seeded generator, so both arms see the same sequence.
- A run records the CPU, memory and allocation of every process, the stores' own counters and how far the published stream lags. In the default `clean` mode it reads nothing between the edges of the measured phase.
- The report flags a paused partition, a tail that fell back to the store, a snapshot load given up, errors above 1%, an unstable phase and a saturated load generator, from the `bench-signals` lines each node logs (`BenchSignals.kt`, `BenchQueryLimits.kt`; `BenchPipeline.kt` for where a chain queues).

## Lease storm and takeover

`harness/lease-storm/lease-storm.sh run` answers two questions on a MongoDB replica set and three eShop catalog nodes. What do the nodes do to a lease store that has lost its majority and cannot acknowledge a write: lease writes in flight, longest wait, time to recover? How long do the partitions of a killed node take to move? `--install` takes another build for the comparison; the head of the script says the rest.

A node may keep one probe in flight while the store cannot answer, and no lease call may outlast the lease (#6675). Run it after a change to leases, to the acquisition gate or to a store's timeouts.

## The industry comparison

Axon Framework 4 on PostgreSQL, without Axon Server, against Wow without a bus (`--wow.transport=none`), one node each, on E1 and E3. The figures are in [`gcp-axon.md`](results/reports/gcp-axon.md); the `axon` suites on Actions only guard them.

- **Each side runs as its documentation configures production.** A change that helps one side alone says so in the report. `axon-server/` explains each choice beside its code: the cache of strong references, the snapshot threads, the platform threads that send commands, the 16 segments, the retry of a failed reaction.
- **What still differs is written in the report**: Axon 4 needs Spring Boot 3, so Spring, Reactor and Netty differ in version. In the published runs Wow also answered commands ahead of WebFlux, on a path it no longer has; a run now has both sides on WebFlux.
- **Why Axon 4 and not 5.** On one PostgreSQL with open-source modules only, Axon 5.4 has a JPA event store that calls a sequence for every event, no cache, and snapshots in memory alone; its PostgreSQL store and persistent snapshots need a commercial licence ([modules](https://docs.axoniq.io/axon-framework-reference/5.4/modules/)). Measured so, it would be neither at its best nor treated fairly. Look again when the open-source modules gain a JDBC or PostgreSQL store, or an entity cache.

## Layout

| Path | What it is |
| --- | --- |
| `server/` | The domain, its specs and the server; also the L1, raw-driver and access-walk programs |
| `search-server/`, `subscriptions-server/` | The server with an Elasticsearch store; with 0 to 16 no-op projections ([README](subscriptions-server/README.md)) |
| `axon-server/` | The Axon server, a build of its own: `./gradlew -p test/benchmarks/axon-server installDist` |
| `load/` | The load generator: a JVM of its own, on the JDK alone |
| `harness/` | `bench.sh` and the files it sources, the stores' compose files, `quiet.sh`, `gateway-affinity.sh`, `lease-storm/` |
| `results/reports/` | The committed reports, the latest of each kind |
| `noise-history.json`, `noise.json` | The A/A runs, and the thresholds taken from them |

None of it is published or counted in coverage. The 9.x server for a comparison with 9.x is on the branch `v10-9x-baseline`.
