/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { spawnSync } from 'node:child_process';
import {
  appendFileSync,
  existsSync,
  mkdirSync,
  readFileSync,
  readdirSync,
  writeFileSync,
} from 'node:fs';
import { dirname, join } from 'node:path';
import { pathToFileURL } from 'node:url';
import {
  anomalyTable,
  bench,
  labelOf,
  ms,
  layoutOf,
  num,
  operationsOver,
  poolsText,
  propsText,
  readJson,
  readJsonIfThere,
  roundOrder,
  spread,
  withRecorded,
  withProps,
} from './bench-common.mjs';
import {
  measureAnomalies,
  programOf,
  renderMeasure,
  runMeasure,
} from './bench-measure.mjs';
import { measureSuites } from './bench-measure-suites.mjs';

// bench-common's bench.sh call, by a name runSuite's own (which adds the suite's mode) does not hide.
const runBench = bench;
import {
  POOL,
  judgedAgainst,
  noiseEntries,
  pooled,
  thresholdsOf,
} from './bench-noise.mjs';
import {
  curveAnomalies,
  curveSection,
  curveSuites,
  renderCurve,
  ratioVerdict,
  runCurve,
  samplesTable,
  saturationSamples,
} from './bench-curves.mjs';
import {
  CALIBRATED,
  AA_ROUNDS,
  calibratedGeneratorBound,
  drifted,
  EQUAL,
  equalRate,
  GENERATOR_BOUND,
  GENERATOR_BUSY,
  generatorBound,
  inFlightRateCap,
  median,
  modeOf,
  nextProbeRate,
  OVERLOAD,
  PROBE,
  probeHeld,
  refusedByGenerator,
  SATURATION,
  saturationOutlier,
  saturationRatioBound,
  sharesText,
  signalAnomalies,
  SIGNIFICANCE_METRICS,
  significanceSection,
  sustainable,
} from './bench-calibration.mjs';

// The steps of bench.yml, the timed end-to-end benchmark of decision
// D224 (test/benchmarks/README.md) on GitHub's runners:
//
//   node .github/scripts/bench.mjs plan            (plan job: the settings)
//   node .github/scripts/bench.mjs matrix          (plan job: the suites and builds that can run)
//   node .github/scripts/bench.mjs suite <name>    (one matrix job per suite)
//   node .github/scripts/bench.mjs report <dir>    (report job)
//
// `plan` validates the dispatch inputs and lists the suites to run. `suite`
// drives test/benchmarks/harness/bench.sh on one runner: it finds each
// arm's saturation point (closed loop, short steps), then runs the arms
// alternately, open loop at `fraction` of their saturation, so that every
// comparison is a pair measured on the same machine minutes apart; the
// relative result survives the variance between runners, the absolute numbers
// do not. Rounds alternate which arm goes first (ABBA), so drift over the job cancels too. An arm's calibrated
// rounds are read by their median, which of two runs is their mean: when they differ by more than DRIFT in throughput
// or p99, a third round runs (of three or more, the median already outvotes one). bench.sh starts every run on fresh
// containers and servers. `report` combines the suites' results.

// The arms: a build (`install`: `head`, the pushed or dispatched V10 ref; `base`, the V10 baseline ref) on a backend,
// and the server properties it runs with (handed to the servers as SPRING_APPLICATION_JSON, which bench.sh's servers
// inherit). Every run also turns on the benchmark server's BenchSignals (SIGNALS), which count the node's overload and
// fallback signals for the anomaly checks.
const arm = (install, backend) => ({ id: install, backend, install });
const HEAD_MONGO = arm('head', 'mongo');
const BASE_MONGO = arm('base', 'mongo');
const HEAD_PG = arm('head', 'postgres');
const BASE_PG = arm('base', 'postgres');
// Measured ON against OFF on one build (#8665: MongoDB pinned at 7,629.2/s, clean mode, 3 rounds ABBA): node CPU per
// operation 1.000, allocation per operation 1.001, store CPU per commit 0.983, p50 0.978 [0.762–1.290], every sign
// mixed. So they stay on in both modes, and the report says what they cost.
export const SIGNALS = { 'bench.signals.enabled': true };
// The industry comparison's arms (test/benchmarks/README.md): Wow with no bus (`--wow.transport=none`, X-33), as the
// Axon server has none, and Axon Framework 4 (`test/benchmarks/axon-server`), each on the one PostgreSQL. The `axon`
// build is made by the suite's own job (axonInstall). `sql`: what the store holds after a session (bench.sh inspect).
const WOW_NO_BUS = {
  id: 'wow',
  backend: 'postgres',
  install: 'head',
  serverArgs: '--wow.transport=none',
  sql: 'test/benchmarks/server/inspect.sql',
};
// The same server before and after a change, on one runner (a sessions suite of the two): the baseline's build and
// the head's (wow-pg-same-rate-ab).
const WOW_BASE_NO_BUS = { ...WOW_NO_BUS, id: 'base', install: 'base' };
const WOW_HEAD_NO_BUS = { ...WOW_NO_BUS, id: 'head' };
const AXON = {
  id: 'axon',
  backend: 'postgres',
  install: 'axon',
  sql: 'test/benchmarks/axon-server/inspect.sql',
};
/**
 * Whether an arm's servers use Kafka: not Axon's, which has no bus, nor a Wow node without a topic transport
 * (`--wow.transport=none`). bench.sh starts Kafka only for an arm that does (`--no-bus` otherwise).
 */
export const usesBus = arm =>
  arm.install !== 'axon' &&
  !/(^|\s)--wow\.transport=none(\s|$)/.test(arm.serverArgs ?? '');
// Axon's transfer reactions in its tracking processor of 16 segments and threads, axon-server's own, against 2, the
// server's CPUs on a runner, set when the session starts: the segments suite.
const AXON_16 = {
  ...AXON,
  id: 'axon-16',
  props: { 'benchmark.axon.segments': 16 },
};
const AXON_2 = {
  ...AXON,
  id: 'axon-2',
  props: { 'benchmark.axon.segments': 2 },
};
// The diagnostics of Axon's E3 under closed loop (axon-diag): its 10 connections (Spring Boot's) against 32, and the
// transfer's reactions nested in the processor's unit of work against units of work of their own.
const AXON_POOL_32 = {
  ...AXON,
  id: 'axon-pool-32',
  props: { 'spring.datasource.hikari.maximum-pool-size': 32 },
};
const AXON_SEPARATE = {
  ...AXON,
  id: 'axon-separate',
  props: { 'benchmark.axon.reactions': 'separate' },
};
// The runtime calibration (D393), the one place a server runs on a JDK other than 25 on purpose: the head's server on
// JDK 21 against 25 on one runner, the load generator on 25 in both, so a ratio is the runtime's alone and the evidence
// for running on 25. `java`: the server's JDK, by its major version (javaHome, bench.sh --server-java).
const onJava = (arm, java) => ({ ...arm, id: `jdk${java}`, java });
const JDK21_PG = onJava(HEAD_PG, 21);
const JDK25_PG = onJava(HEAD_PG, 25);
const JDK21_MONGO = onJava(HEAD_MONGO, 21);
const JDK25_MONGO = onJava(HEAD_MONGO, 25);
// The write path's cost under an access policy: the head's server with every request a teller's caller
// (`benchmark.access`), without a policy of the account and with one the teller passes, paired on one runner.
const ACCESS_CLAIMS_PG = withProps(HEAD_PG, 'claims', {
  'benchmark.access': 'claims',
});
const ACCESS_POLICY_PG = withProps(HEAD_PG, 'policy', {
  'benchmark.access': 'policy',
});
const ACCESS_CLAIMS_MONGO = withProps(HEAD_MONGO, 'claims', {
  'benchmark.access': 'claims',
});
const ACCESS_POLICY_MONGO = withProps(HEAD_MONGO, 'policy', {
  'benchmark.access': 'policy',
});
// The dataset read path's cost under an access policy (bench.sh measure): with one an analyst's claims pass for a tenth
// of the accounts, whose dataset rows ClickHouse then reads by a semi-join on the accounts' current access records.
const ACCESS_DATASET_PG = withProps(HEAD_PG, 'policy', {
  'benchmark.access': 'dataset',
});
// Same-join wide-table baseline (no hidden access columns, outer semi-join on `_state FINAL`, #10382).
const ACCESS_DATASET_JOINED_PG = {
  ...withProps(HEAD_PG, 'semi-join', {
    'benchmark.access': 'dataset',
  }),
  args: ['--dataset=account_rows_joined'],
};
// Same wide-table view carrying hidden `__access_a_*` columns evaluated directly without a second `_state FINAL` read (#10382).
const ACCESS_DATASET_INLINED_PG = {
  ...withProps(HEAD_PG, 'inlined', {
    'benchmark.access': 'dataset-inlined',
  }),
  args: ['--dataset=account_rows_inlined'],
};
// The `jdk-saturation` suites' closed-loop searches an arm, in turn (ABBA), each from empty stores: the arm's
// saturation is their median, and their spread its A/A band on the runner (saturationSamples).
const SATURATION_SAMPLES = 4;

// The mixed suites' operations: writes while point reads and lists run (the query bulkheads, the write priority).
const MIX = 'E1:50,E4-state:40,E4-list:10';

// The data set sizes: how many accounts a run seeds and draws its keys from. 1k fits every cache (hot); 100k, the
// default from L2 up, does not; 1M is cold. Seeding opens the accounts over HTTP, more at once for the larger sets.
export const DATASETS = {
  '1k': { accounts: 1000, seedConcurrency: 32 },
  '100k': { accounts: 100000, seedConcurrency: 256 },
  '1M': { accounts: 1000000, seedConcurrency: 512 },
};

// Priming (D224 note ⑤): from PRIME_FROM accounts up, every run touches each seeded account once before its warm-up
// (bench.sh --prime), untimed, so the measured window is not still filling the caches; at uniform keys and a few
// hundred operations a second, a warm-up alone touches only a small share of 100k aggregates. A suite marked `cold`
// is never primed. After the prime, bench.sh waits until the nodes are quiet again (`settle`): the closed-loop prime
// leaves them a backlog that a 10 s warm-up does not absorb on a 4-core runner.
// Unless `wow.state-cache.capacity` is set, the node's state caches hold a tenth of its heap in estimated bytes, a
// state of few recent requests at about 1 KB (B.O-4): STATE_CACHE states at the harness's 1 GB heap, fewer as their
// rings grow. Above that, the steady state a run reaches, primed or not, is a full cache with evictions, which the
// report says.
export const PRIME_FROM = 100000;
export const STATE_CACHE = 104857;

// The E3 latency suspects on MongoDB (H1 to H5 of the E3 analysis): a rate
// sweep, then one key toggled at a time at the middle rate.
const DIAG_RATE = 20;

// Suite groups: `ab` compares the V10 baseline with the head (they need a baseline ref, and are skipped without one),
// `head` measures the head alone, `axon` the head against Axon Framework 4, `jdk` the head's server on JDK 21 against
// JDK 25 (the runtime's calibration, D393), `jdk-saturation` their closed-loop saturations alone, several an arm (a
// paired suite's `saturations`). `noiseFrom`: the suite whose A/A thresholds (noise.json) a suite takes, a
// `jdk` suite its `ab` twin's (the same scenario, backend and layout, paired on the same kind of runner).
//
// kind `paired`: saturation of each arm, open-loop calibration, then rounds of one run per arm; the ratio is
// arms[1] / arms[0] (head/base).
// kind `fixed`: the listed runs once each, at fixed rates. kind `steps`: the cliff steps (CLIFF). kind `capacity`:
// the sustainable rate of each scenario by bisection (CAPACITY). kind `cluster`: three nodes, steady and with a node
// stopped and restarted mid-measurement (CLUSTER). kind `sessions`: the arms in sessions ABBA, each with fixed rates
// and closed-loop sweeps (SESSIONS).
// The CPUs of a suite's processes (D224 note ③): the load generator on the last CPUs of the runner, the servers and
// their containers on the others. Both arms of a paired suite get the same layout, so its ratios compare.
// - A paired PostgreSQL suite gives the generator two: on one core it reached 0.91–0.98 of it before the servers
//   saturated (2026-10-27, ABAB runs 40469058083 and 40486803393), so those suites measured the generator. The Axon
//   comparison (kind `sessions`, on PostgreSQL) takes the same layout.
// - A paired MongoDB suite gives the generator, Kafka, the store and the node one CPU each. On a shared two (the
//   generator on the other two, 2026-10-28, A/A runs 40721764669 and 40743082112) the node, mongod and Kafka used all
//   of them (about 0.6 + 0.95 + 0.45 cores), so a ratio measured whichever took the CPU first; the generator, its
//   samplers counted, used at most 0.78 of a core.
// - The other suites give the generator one and the servers the rest.
export const PAIRED_LOAD_CPUS = 2;

/**
 * The CPU lists of a runner of `total` CPUs: the last `load` to the load generator, the others to the servers and
 * the containers, as taskset lists; none below four CPUs, where a split would starve one side.
 */
export function cpuSplit(total, load = 1) {
  if (!(total >= 4) || !(load >= 1) || load > total - 2) return {};
  const first = total - load;
  return {
    load: load === 1 ? `${first}` : `${first}-${total - 1}`,
    server: `0-${first - 1}`,
  };
}

function cpuRange(start, count) {
  const end = start + count - 1;
  return count === 1 ? `${start}` : `${start}-${end}`;
}

/**
 * The CPU layout of a suite of `definition` on a runner of `total` CPUs: `load` and `server`, and for a paired
 * MongoDB suite `bus` (Kafka) and `store` (mongod) on CPUs of their own; none below four CPUs. On 8+ vCPU runners
 * (e.g. GCP `c3d-standard-8-lssd` / `16-lssd`), scales `load`, `store`, and `bus` proportionally so the load
 * generator and database never starve while keeping the 4-vCPU `ubuntu-latest` layout unchanged.
 */
export function cpuLayout(definition, total) {
  if (!(total >= 4)) return {};
  if (total >= 8) {
    const loadCount = Math.floor(total / 4);
    if (!['paired', 'sessions'].includes(definition.kind)) {
      return cpuSplit(total, loadCount);
    }
    const storeCount = Math.floor(total / 4);
    const hasBus = definition.arms.some(usesBus);
    const busCount = hasBus ? Math.max(1, Math.floor(total / 8)) : 0;
    const serverCount = total - loadCount - storeCount - busCount;
    const layout = {
      load: cpuRange(total - loadCount, loadCount),
      server: cpuRange(0, serverCount),
      store: cpuRange(serverCount, storeCount),
    };
    if (busCount > 0) {
      layout.bus = cpuRange(serverCount + storeCount, busCount);
    }
    return layout;
  }
  if (!['paired', 'sessions'].includes(definition.kind))
    return cpuSplit(total, 1);
  // Kafka, when an arm uses it, on the generator's CPUs rather than the servers'; neither server of the Axon comparison
  // uses it, so it does not run there.
  if (definition.kind === 'sessions') {
    const split = cpuSplit(total, PAIRED_LOAD_CPUS);
    return split.load && definition.arms.some(usesBus)
      ? { ...split, bus: split.load }
      : split;
  }
  if (!definition.arms.every(arm => arm.backend === 'mongo'))
    return cpuSplit(total, PAIRED_LOAD_CPUS);
  const servers = total - 3;
  return {
    load: `${total - 1}`,
    bus: `${total - 2}`,
    store: `${total - 3}`,
    server: servers === 1 ? '0' : `0-${servers - 1}`,
  };
}

export const SUITES = {
  'e1-mongo-uniform': {
    group: 'ab',
    kind: 'paired',
    scenario: 'E1',
    distribution: 'uniform',
    arms: [BASE_MONGO, HEAD_MONGO],
    answers:
      'E1 write on MongoDB, uniform keys: the head against the V10 baseline (regression guard), throughput as the closed-loop saturation of each arm, latency and CPU at one rate.',
  },
  'e1-mongo-zipf': {
    group: 'ab',
    kind: 'paired',
    scenario: 'E1',
    distribution: 'zipf',
    arms: [BASE_MONGO, HEAD_MONGO],
    answers:
      'E1 write on MongoDB, Zipf keys (hot accounts, lane and cache contention): head against baseline.',
  },
  'e1-pg-uniform': {
    group: 'ab',
    kind: 'paired',
    scenario: 'E1',
    distribution: 'uniform',
    arms: [BASE_PG, HEAD_PG],
    answers: 'E1 write on PostgreSQL: head against baseline.',
  },
  'e2-mongo': {
    group: 'ab',
    kind: 'paired',
    scenario: 'E2',
    distribution: 'uniform',
    arms: [BASE_MONGO, HEAD_MONGO],
    answers: 'E2 read-your-write on MongoDB: head against baseline.',
  },
  'e3-mongo': {
    group: 'ab',
    kind: 'paired',
    scenario: 'E3',
    distribution: 'uniform',
    arms: [BASE_MONGO, HEAD_MONGO],
    answers:
      "E3 saga chain on MongoDB (completion: the target's Entry stored): head against baseline.",
  },
  'e3-pg': {
    group: 'ab',
    kind: 'paired',
    scenario: 'E3',
    distribution: 'uniform',
    arms: [BASE_PG, HEAD_PG],
    answers: 'E3 saga chain on PostgreSQL: head against baseline.',
  },
  'mixed-mongo': {
    group: 'ab',
    kind: 'paired',
    scenario: 'mixed',
    mix: MIX,
    distribution: 'uniform',
    arms: [BASE_MONGO, HEAD_MONGO],
    answers:
      'Reads and writes together on MongoDB (E1 deposits 50%, E4 point reads 40%, E4 lists 10%): whether the query bulkheads keep the writes fast. Head against baseline.',
  },
  'mixed-pg': {
    group: 'ab',
    kind: 'paired',
    scenario: 'mixed',
    mix: MIX,
    distribution: 'uniform',
    arms: [BASE_PG, HEAD_PG],
    answers: 'Reads and writes together on PostgreSQL, as mixed-mongo.',
  },
  'large-mongo': {
    group: 'ab',
    kind: 'paired',
    scenario: 'E1-large',
    distribution: 'uniform',
    arms: [BASE_MONGO, HEAD_MONGO],
    answers:
      'E1 with a large payload on MongoDB (D224 note ⑥): five events of about 2 KB per command. Head against baseline.',
  },
  'large-pg': {
    group: 'ab',
    kind: 'paired',
    scenario: 'E1-large',
    distribution: 'uniform',
    arms: [BASE_PG, HEAD_PG],
    answers: 'E1 with a large payload on PostgreSQL, as large-mongo.',
  },
  'component-mongo': {
    group: 'component',
    kind: 'component',
    arm: HEAD_MONGO,
    baseArm: BASE_MONGO,
    scenarios: ['E1', 'E3', 'E1-large', 'E1-key'],
    answers:
      "L1 on MongoDB: the domain on the kernel and the store in one JVM, no HTTP; each operation's store round trips by command and bytes allocated, head against baseline when there is one.",
  },
  'component-pg': {
    group: 'component',
    kind: 'component',
    arm: HEAD_PG,
    baseArm: BASE_PG,
    scenarios: ['E1', 'E3', 'E1-large', 'E1-key'],
    answers:
      'L1 on PostgreSQL, as component-mongo (statements, commits and rollbacks).',
  },
  'cold-mongo': {
    group: 'head',
    kind: 'fixed',
    dataset: '1M',
    cold: true,
    distribution: 'uniform',
    runs: [
      { arm: HEAD_MONGO, rate: 200, scenario: 'E1' },
      { arm: HEAD_MONGO, rate: 500, scenario: 'E4-state' },
    ],
    answers:
      'A million accounts on MongoDB, uniform keys, so the caches miss (cold): E1 writes and E4 point reads at fixed rates.',
  },
  'cold-pg': {
    group: 'head',
    kind: 'fixed',
    dataset: '1M',
    cold: true,
    distribution: 'uniform',
    runs: [
      { arm: HEAD_PG, rate: 200, scenario: 'E1' },
      { arm: HEAD_PG, rate: 500, scenario: 'E4-state' },
    ],
    answers: 'A million accounts on PostgreSQL, as cold-mongo.',
  },
  'sustainable-mongo': {
    group: 'head',
    kind: 'capacity',
    distribution: 'uniform',
    arm: HEAD_MONGO,
    scenarios: ['E1', 'E2', 'E3'],
    answers:
      'Capacity guidance on MongoDB: per scenario, the highest open-loop rate with at most 1% errors and p99 within the limit, by bisection.',
  },
  'sustainable-pg': {
    group: 'head',
    kind: 'capacity',
    distribution: 'uniform',
    arm: HEAD_PG,
    scenarios: ['E1', 'E3'],
    answers:
      'Capacity guidance on PostgreSQL: per scenario, the highest open-loop rate with at most 1% errors and p99 within the limit, by bisection.',
  },
  'e5-mongo': {
    group: 'head',
    kind: 'cluster',
    distribution: 'uniform',
    arm: HEAD_MONGO,
    answers:
      'E5 cluster of three nodes on MongoDB, requests round-robin: E1 and E3 steady, then with one node stopped and restarted mid-measurement (its partitions handed over and back).',
  },
  'e5-pg': {
    group: 'head',
    kind: 'cluster',
    distribution: 'uniform',
    arm: HEAD_PG,
    answers: 'E5 cluster of three nodes on PostgreSQL, as e5-mongo.',
  },
  'e3-mongo-diag': {
    group: 'head',
    kind: 'fixed',
    // A diagnostic by name: its runs keep the samplers' series (#8669).
    measurement: 'diagnostic',
    scenario: 'E3',
    distribution: 'uniform',
    runs: [
      { arm: HEAD_MONGO, rate: 5 },
      { arm: HEAD_MONGO, rate: DIAG_RATE },
      { arm: HEAD_MONGO, rate: 40 },
      {
        arm: withProps(HEAD_MONGO, 'head-max-poll-5s', {
          'wow.log.max-poll-interval': '5s',
        }),
        rate: DIAG_RATE,
      },
    ],
    answers:
      'E3 latency on MongoDB: a rate sweep (a median falling at 5/s means load, a flat one a fixed delay), then a 5 s longest poll at 20/s.',
  },
  'cliff-e3-pg': cliff(
    HEAD_PG,
    'E3 on PostgreSQL in fixed open-loop steps: where completions stop following the rate, and whether the tails fell back to the store (a cliff) or the node refused work (overload).',
  ),
  'cliff-e3-mongo': cliff(
    HEAD_MONGO,
    'E3 on MongoDB in fixed open-loop steps, as cliff-e3-pg.',
  ),
  // A sessions suite's plan: the same-rate runs (`rates`), the closed-loop sweeps (`sweeps`, each a scenario and its
  // keys) and whether the own-share runs follow them (`own`); `scenarios` are those its sessions check.
  'axon-pg': {
    group: 'axon',
    kind: 'sessions',
    scenarios: ['E1', 'E3'],
    distribution: 'uniform',
    // As the local compare.sh seeds and primes.
    seedConcurrency: 128,
    arms: [WOW_NO_BUS, AXON],
    // About half of the slower arm's sustainable rate on a runner (SESSIONS).
    rates: [
      { scenario: 'E1', rate: 1000 },
      { scenario: 'E3', rate: 300 },
    ],
    sweeps: [{ scenario: 'E1' }, { scenario: 'E3' }],
    own: true,
    answers:
      'The industry comparison: Wow with no bus (wow.transport=none) against Axon Framework 4 on one PostgreSQL, one node each, as the local compare.sh runs it: per session E1 and E3 at one rate for both, closed-loop sweeps of E1 and E3 to their peaks, then each at half of its own sustainable rate.',
  },
  'axon-pg-contention': {
    group: 'axon',
    kind: 'sessions',
    scenarios: ['E1', 'E3'],
    distribution: 'uniform',
    seedConcurrency: 128,
    arms: [WOW_NO_BUS, AXON],
    rates: [],
    sweeps: [
      { scenario: 'E1', distribution: 'zipf' },
      { scenario: 'E3', distribution: 'zipf' },
      { scenario: 'E1', distribution: 'hot' },
    ],
    own: false,
    answers:
      "Contention in the industry comparison: closed-loop sweeps to their peaks with Zipf keys (E1, E3) and the harness's hot keys (E1), Wow with no bus against Axon Framework 4, as axon-pg.",
  },
  'axon-pg-segments': {
    group: 'axon',
    kind: 'sessions',
    scenarios: ['E1', 'E3'],
    distribution: 'uniform',
    seedConcurrency: 128,
    arms: [AXON_16, AXON_2],
    rates: [{ scenario: 'E3', rate: 300 }],
    sweeps: [{ scenario: 'E1' }, { scenario: 'E3' }],
    own: false,
    answers:
      "Axon's tracking processor on a runner: 16 segments and threads, axon-server's own, against 2, the server's CPUs, by their peaks and E3 at one rate.",
  },
  // A diagnostic suite (`dumpEvery`) dumps each sweep's threads and PostgreSQL sessions every so many seconds.
  'axon-pg-e3-pool': {
    group: 'axon-diag',
    kind: 'sessions',
    scenarios: ['E1', 'E3'],
    distribution: 'uniform',
    seedConcurrency: 128,
    arms: [AXON, AXON_POOL_32],
    rates: [],
    sweeps: [{ scenario: 'E3' }],
    own: false,
    dumpEvery: 15,
    answers:
      "A diagnostic of Axon's E3 in closed loop: its 10 connections (Spring Boot's) against 32, each sweep's threads and PostgreSQL sessions dumped every 15 s.",
  },
  'axon-pg-e3-reactions': {
    group: 'axon-diag',
    kind: 'sessions',
    scenarios: ['E1', 'E3'],
    distribution: 'uniform',
    seedConcurrency: 128,
    arms: [AXON, AXON_SEPARATE],
    rates: [],
    sweeps: [{ scenario: 'E3' }],
    own: false,
    dumpEvery: 15,
    answers:
      "A diagnostic of Axon's E3 in closed loop: the transfer's reactions nested in the processor's unit of work (axon-server's) against units of work of their own, each sweep's threads and PostgreSQL sessions dumped every 15 s.",
  },
  // The same-rate view's latency alone (X-72): in axon-pg on a runner, Wow's p50 at E1 1,000/s and E3 300/s went from
  // 1 ms to 177 ms second by second and differed by session (17.5 against 3.7 ms), Axon's stayed at 1–4 ms. Each
  // session runs both rates twice, so its runs compare with each other as well as with the other sessions'. With
  // `profile`, every server records a flight recording, and each run keeps its servers' recording and PostgreSQL's
  // statements and checkpoints (bench.sh up --jfr).
  'axon-pg-same-rate': {
    group: 'axon-diag',
    kind: 'sessions',
    scenarios: ['E1', 'E3'],
    distribution: 'uniform',
    seedConcurrency: 128,
    arms: [WOW_NO_BUS, AXON],
    rates: [
      { scenario: 'E1', rate: 1000 },
      { scenario: 'E3', rate: 300 },
      { scenario: 'E1', rate: 1000 },
      { scenario: 'E3', rate: 300 },
    ],
    sweeps: [],
    own: false,
    answers:
      "A diagnostic of the same-rate view's latency: Wow with no bus and Axon at E1 1,000/s and E3 300/s, each twice a session, nothing else; with profile, every run's flight recording and PostgreSQL's statements.",
  },
  // The same on a slower disk: PostgreSQL's writes capped at 1,400 a second (bench.sh --store-write-iops). Each WAL
  // flush is a write of its page; on a runner whose flushes took 0.15–0.2 ms, Wow flushed about 1,800 times a second
  // at E1 1,000/s (its append and its snapshot, each a transaction) and Axon about 1,000 (its one write), so the cap
  // binds one and leaves the other headroom, as the runner of axon-pg's slow sessions did with 0.5–0.7 ms flushes.
  'axon-pg-same-rate-slow-disk': {
    group: 'axon-diag',
    kind: 'sessions',
    scenarios: ['E1', 'E3'],
    distribution: 'uniform',
    seedConcurrency: 128,
    arms: [WOW_NO_BUS, AXON],
    rates: [
      { scenario: 'E1', rate: 1000 },
      { scenario: 'E3', rate: 300 },
      { scenario: 'E1', rate: 1000 },
      { scenario: 'E3', rate: 300 },
    ],
    sweeps: [],
    own: false,
    storeWriteIops: 1400,
    answers:
      "axon-pg-same-rate with PostgreSQL's disk writes capped at 1,400 a second: whether the same-rate latency follows the store's flushes.",
  },
  // A change of the same-rate view's latency, before against after on one runner, W A A W (X-72): Wow with no bus,
  // the baseline's build against the head's, at E1 1,000/s and E3 300/s twice a session, then each sweep to its peak,
  // each sweep's part on a runner of its own; so the same rates and the peaks compare with their A/A spreads.
  'wow-pg-same-rate-ab': {
    group: 'axon-diag',
    kind: 'sessions',
    scenarios: ['E1', 'E3'],
    distribution: 'uniform',
    seedConcurrency: 128,
    arms: [WOW_BASE_NO_BUS, WOW_HEAD_NO_BUS],
    rates: [
      { scenario: 'E1', rate: 1000 },
      { scenario: 'E3', rate: 300 },
      { scenario: 'E1', rate: 1000 },
      { scenario: 'E3', rate: 300 },
    ],
    sweeps: [{ scenario: 'E1' }, { scenario: 'E3' }],
    own: false,
    answers:
      "Wow with no bus before and after a change on one runner: the baseline's build against the head's at E1 1,000/s and E3 300/s, each twice a session, then each sweep to its peak.",
  },
  // The same rates on a slower disk, PostgreSQL's writes capped at 1,200 a second: before X-72's fix Wow flushed its
  // WAL about 1,800 times a second at E1 1,000/s, after it about 900, so the cap binds the one and not the other.
  'wow-pg-same-rate-ab-slow-disk': {
    group: 'axon-diag',
    kind: 'sessions',
    scenarios: ['E1', 'E3'],
    distribution: 'uniform',
    seedConcurrency: 128,
    arms: [WOW_BASE_NO_BUS, WOW_HEAD_NO_BUS],
    rates: [
      { scenario: 'E1', rate: 1000 },
      { scenario: 'E3', rate: 300 },
      { scenario: 'E1', rate: 1000 },
      { scenario: 'E3', rate: 300 },
    ],
    sweeps: [],
    own: false,
    storeWriteIops: 1200,
    answers:
      "wow-pg-same-rate-ab's same rates with PostgreSQL's disk writes capped at 1,200 a second, no sweep.",
  },
  'jdk-e1-pg': {
    group: 'jdk',
    kind: 'paired',
    noiseFrom: 'e1-pg-uniform',
    scenario: 'E1',
    distribution: 'uniform',
    arms: [JDK21_PG, JDK25_PG],
    answers:
      "The runtime's share of a change (D393): E1 on PostgreSQL, the head's server on JDK 21 against JDK 25.",
  },
  'jdk-e3-pg': {
    group: 'jdk',
    kind: 'paired',
    noiseFrom: 'e3-pg',
    scenario: 'E3',
    distribution: 'uniform',
    arms: [JDK21_PG, JDK25_PG],
    answers: 'E3 on PostgreSQL, as jdk-e1-pg.',
  },
  'jdk-e1-mongo': {
    group: 'jdk',
    kind: 'paired',
    noiseFrom: 'e1-mongo-uniform',
    scenario: 'E1',
    distribution: 'uniform',
    arms: [JDK21_MONGO, JDK25_MONGO],
    answers: 'E1 on MongoDB, as jdk-e1-pg.',
  },
  'access-e1-pg': {
    group: 'access',
    kind: 'paired',
    noiseFrom: 'e1-pg-uniform',
    scenario: 'E1',
    distribution: 'uniform',
    arms: [ACCESS_CLAIMS_PG, ACCESS_POLICY_PG],
    answers:
      "What an access policy costs a command (D390): E1 on PostgreSQL, the head's server with every request a teller's caller, without a policy of the account and with one the teller passes.",
  },
  'access-e3-pg': {
    group: 'access',
    kind: 'paired',
    noiseFrom: 'e3-pg',
    scenario: 'E3',
    distribution: 'uniform',
    arms: [ACCESS_CLAIMS_PG, ACCESS_POLICY_PG],
    answers:
      "E3 on PostgreSQL, as access-e1-pg: the root command is checked, the saga's derived ones are trusted.",
  },
  'access-e1-mongo': {
    group: 'access',
    kind: 'paired',
    noiseFrom: 'e1-mongo-uniform',
    scenario: 'E1',
    distribution: 'uniform',
    arms: [ACCESS_CLAIMS_MONGO, ACCESS_POLICY_MONGO],
    answers: 'E1 on MongoDB, as access-e1-pg.',
  },
  'access-e3-mongo': {
    group: 'access',
    kind: 'paired',
    noiseFrom: 'e3-mongo',
    scenario: 'E3',
    distribution: 'uniform',
    arms: [ACCESS_CLAIMS_MONGO, ACCESS_POLICY_MONGO],
    answers: 'E3 on MongoDB, as access-e3-pg.',
  },
  ...curveSuites({ BASE_PG, HEAD_PG, BASE_MONGO, HEAD_MONGO }),
  ...measureSuites({
    HEAD_PG,
    BASE_PG,
    HEAD_MONGO,
    BASE_MONGO,
    ACCESS_CLAIMS_PG,
    ACCESS_DATASET_PG,
    ACCESS_DATASET_JOINED_PG,
    ACCESS_DATASET_INLINED_PG,
  }),
  'jdk-e1-pg-saturation': {
    group: 'jdk-saturation',
    kind: 'paired',
    scenario: 'E1',
    distribution: 'uniform',
    arms: [JDK21_PG, JDK25_PG],
    saturations: SATURATION_SAMPLES,
    answers:
      "Whether jdk-e1-pg's closed-loop saturation differs between JDK 21 and 25 beyond its A/A band: four searches an arm, ABBA, nothing else.",
  },
  'jdk-e3-pg-saturation': {
    group: 'jdk-saturation',
    kind: 'paired',
    scenario: 'E3',
    distribution: 'uniform',
    arms: [JDK21_PG, JDK25_PG],
    saturations: SATURATION_SAMPLES,
    answers: 'E3 on PostgreSQL, as jdk-e1-pg-saturation.',
  },
};

/** The suites of a group. */
export const suitesOf = group =>
  Object.keys(SUITES).filter(name => SUITES[name].group === group);

// The tiers of D224's benchmark ladder that this workflow runs: run the smallest one that answers the question. L2, an
// end-to-end point (one scenario on one backend, head against baseline), is the default and never the whole grid;
// L3 is the end-to-end grid (before an rc or after a major merge); L4 the special runs: sustainable rates, overload
// cliffs and the three-node cluster. V10 has no L0 (in-process JMH) level. `suites` given by name replaces the tier's list.
// The data sets each tier runs its suites at (the `dataset` setting replaces them).
export const TIER_DATASETS = {
  L1: ['1k'],
  L2: ['100k'],
  L3: ['1k', '100k'],
  L4: ['100k'],
};

export const TIERS = {
  L1: ['component-mongo', 'component-pg'],
  L2: ['e1-mongo-uniform', 'e1-pg-uniform', 'e3-mongo', 'e3-pg'],
  L3: suitesOf('ab'),
  L4: [
    'sustainable-mongo',
    'sustainable-pg',
    'cliff-e3-mongo',
    'cliff-e3-pg',
    'e5-mongo',
    'e5-pg',
    'cold-mongo',
    'cold-pg',
  ],
};

// kind `steps` (the cliff suites): one arm in open loop at rising fixed rates, each step on fresh containers, a
// minute measured, until two steps in a row are not sustained.
export const CLIFF = {
  rates: [50, 100, 200, 300, 400, 500],
  warmUp: 10,
  measure: 60,
};

function cliff(arm, answers) {
  return {
    group: 'head',
    kind: 'steps',
    scenario: 'E3',
    distribution: 'uniform',
    arm,
    answers,
  };
}

// kind `component` (L1): per scenario, one run of each arm through bench.sh's `component` command.
export const COMPONENT = { ops: 20000, warmUpOps: 2000, concurrency: 64 };

// The views of a flight recording the profile summarizes, and how many of each view's lines it keeps.
export const JFR_VIEWS = [
  'hot-methods',
  'allocation-by-class',
  'contention-by-site',
  'gc-pauses',
  'safepoints',
  'latencies-by-type',
  'socket-reads-by-host',
];

// The recording's settings: the JDK's `profile`, plus the safepoint events (off there) and socket reads, writes and
// thread parks from 1 ms, so a tail can be told apart as GC pauses, safepoints, store latency or lock and pool waits.
const JFR_SETTINGS = [
  '+jdk.SafepointBegin#enabled=true',
  '+jdk.SafepointEnd#enabled=true',
  '+jdk.SocketRead#threshold=1 ms',
  '+jdk.SocketWrite#threshold=1 ms',
  '+jdk.ThreadPark#threshold=1 ms',
];

/** Writes the profile's .jfc into `dir` with the JDK's `jfr configure`; its path, or undefined when that fails. */
export function jfrSettings(dir) {
  const file = join(dir, 'profile.jfc');
  const jfr = process.env.JAVA_HOME
    ? join(process.env.JAVA_HOME, 'bin', 'jfr')
    : 'jfr';
  const result = spawnSync(
    jfr,
    ['configure', '--input', 'profile', ...JFR_SETTINGS, '--output', file],
    {
      encoding: 'utf8',
    },
  );
  return result.status === 0 && existsSync(file) ? file : undefined;
}
const JFR_LINES = 16;

/** The JDK's `jfr view` of each JFR_VIEWS over node-1.jfr in `dir`, its first lines each; empty without a recording. */
export function jfrViews(dir) {
  const recording = join(dir, 'node-1.jfr');
  if (!existsSync(recording)) return {};
  const jfr = process.env.JAVA_HOME
    ? join(process.env.JAVA_HOME, 'bin', 'jfr')
    : 'jfr';
  const views = Object.fromEntries(
    JFR_VIEWS.map(view => {
      const result = spawnSync(
        jfr,
        ['view', '--width', '160', view, recording],
        { encoding: 'utf8' },
      );
      const text =
        result.status === 0
          ? result.stdout
          : `jfr view ${view} failed: ${result.stderr}`;
      writeFileSync(join(dir, `jfr-${view}.txt`), text);
      return [
        view,
        text
          .split('\n')
          .filter(line => line.trim())
          .slice(0, JFR_LINES)
          .join('\n'),
      ];
    }),
  );
  // A PostgreSQL run's store side, when bench.sh dumped it (top statements, checkpoints, waits).
  const postgres = join(dir, 'postgres-stats.txt');
  if (existsSync(postgres)) {
    views['postgres-stats'] = readFileSync(postgres, 'utf8')
      .split('\n')
      .slice(0, 40)
      .join('\n');
  }
  return views;
}

// kind `capacity`: per scenario, the closed-loop saturation bounds a bisection over the open-loop rate; a probe holds
// when at most 1% fails, at least 97% of the rate completes and p99 is within `p99_limit_ms`. The bisection stops
// when the bracket is within 5% of its top or after `probes` probes; the capacity is the highest rate that held. Each
// probe warms up 30 s, as a timed run does: near the limit a 10 s warm-up left a queue the measured phase began with.
export const CAPACITY = { warmUp: 30, measure: 30, probes: 6, tolerance: 0.05 };

// kind `cluster`: three nodes (bench.sh --nodes=3), requests round-robin, each scenario at a fixed rate a minute and
// a half, once steady and once with node 2 stopped (SIGTERM, its partitions hand over) `stopAfter` seconds into the
// measured phase and restarted `down` seconds later with its own command line.
export const CLUSTER = {
  nodes: 3,
  warmUp: 15,
  measure: 90,
  stopAfter: 25,
  down: 20,
  nodePort: 18081,
  scenarios: [
    { scenario: 'E1', rate: 150 },
    { scenario: 'E3', rate: 50 },
  ],
};

/** The last `bench-signals {json}` line of a server log: the node's cumulative signal counts, or undefined. */
export function lastSignals(log) {
  const lines = log
    .split('\n')
    .filter(line => line.includes('bench-signals {'));
  const last = lines.at(-1);
  if (!last) return undefined;
  try {
    return JSON.parse(
      last.slice(last.indexOf('bench-signals {') + 'bench-signals '.length),
    );
  } catch {
    return undefined;
  }
}

/** Every `bench-signals {json}` line of a server log with its log time (epoch milliseconds), in order. */
function signalLines(log) {
  const lines = [];
  for (const line of log.split('\n')) {
    const at = line.indexOf('bench-signals {');
    const time =
      /^(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?(?:Z|[+-]\d\d:?\d\d))/.exec(
        line,
      );
    if (at < 0 || !time) continue;
    try {
      lines.push({
        time: Date.parse(time[1]),
        signals: JSON.parse(line.slice(at + 'bench-signals '.length)),
      });
    } catch {
      // A line cut short: the next second's line counts again.
    }
  }
  return lines;
}

/**
 * The signals a server log counted in [from, to] (epoch milliseconds): its last line by `to` less its last line before
 * `from`, per kind and key, nothing that did not grow. A node's counts are cumulative from its start, so its last line
 * alone holds the seeding and priming too, which run flat out. A node started within the window (restarted in a
 * hand-over) counts from zero; one stopped within it, up to its last line. Undefined when no line falls by `to`.
 */
export function signalsWithin(log, from, to) {
  const lines = signalLines(log);
  const end = lines.filter(line => line.time <= to).at(-1);
  if (!end) return undefined;
  const base = lines.filter(line => line.time < from).at(-1)?.signals ?? {};
  const within = { t: end.signals.t };
  for (const [kind, counts] of Object.entries(end.signals)) {
    if (kind === 't' || typeof counts !== 'object') continue;
    for (const [key, count] of Object.entries(counts)) {
      const grown = count - (base[kind]?.[key] ?? 0);
      if (grown > 0) {
        within[kind] ??= {};
        within[kind][key] = grown;
      }
    }
  }
  return within;
}

/** The measured phase of a load generator's `result.json`, in epoch milliseconds; undefined without its times. */
export function measuredWindow(result) {
  const started = Date.parse(result?.startedAt ?? '');
  const warmUp = result?.load?.warmUpSeconds;
  const measure = result?.load?.measureSeconds;
  if (Number.isNaN(started) || warmUp === undefined || measure === undefined)
    return undefined;
  const from = started + warmUp * 1000;
  // The node logs its counts once a second: a second's grace takes the line that closes the phase.
  return { from, to: from + measure * 1000 + 1000 };
}

/** The signals of several nodes' logs, summed per kind and key (a cluster's nodes, a restarted node's log). */
export function mergeSignals(all) {
  const present = all.filter(Boolean);
  if (present.length === 0) return undefined;
  const merged = { t: Math.max(...present.map(signals => signals.t ?? 0)) };
  for (const signals of present) {
    for (const [kind, counts] of Object.entries(signals)) {
      if (kind === 't') continue;
      merged[kind] ??= {};
      for (const [key, count] of Object.entries(counts)) {
        merged[kind][key] = (merged[kind][key] ?? 0) + count;
      }
    }
  }
  return merged;
}

// A query its store's bulkhead refused: answered 429 `wow.query.busy`, whatever the adaptive bound was then. The load
// generator's error kind ends with the code (`E4-list:read-http-429-wow.query.busy`); the report counts these on
// their own, beside the bound that refused them, never as a silent error count.
export const BUSY = 'wow.query.busy';

/** How many of `errors` (kind → count) a store's bulkhead refused. */
export function busyOf(errors) {
  return Object.entries(errors ?? {})
    .filter(([kind]) => kind.endsWith(`-${BUSY}`))
    .reduce((sum, [, count]) => sum + count, 0);
}

/**
 * The query bounds a server log's `bench-query-limits {json}` lines show in [from, to] (epoch milliseconds), per
 * store: the lowest and highest bound, the ceiling, how often the adaptation lowered it, and the seconds it pressed.
 * Undefined when no line falls in the window.
 */
export function queryLimitsWithin(log, from, to) {
  const lines = [];
  let before;
  for (const line of log.split('\n')) {
    const at = line.indexOf('bench-query-limits {');
    const time =
      /^(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?(?:Z|[+-]\d\d:?\d\d))/.exec(
        line,
      );
    if (at < 0 || !time) continue;
    let limits;
    try {
      limits = JSON.parse(line.slice(at + 'bench-query-limits '.length));
    } catch {
      continue;
    }
    const when = Date.parse(time[1]);
    if (when < from) before = limits;
    else if (when <= to) lines.push(limits);
  }
  if (lines.length === 0) return undefined;
  const stores = {};
  for (const store of Object.keys(lines.at(-1)).filter(key => key !== 't')) {
    const seen = lines.map(limits => limits[store]).filter(Boolean);
    const bounds = seen.map(limit => limit.limit);
    const decreases = seen.at(-1).decreases;
    stores[store] = {
      min: Math.min(...bounds),
      max: Math.max(...bounds),
      ceiling: seen.at(-1).ceiling,
      ...(decreases === undefined
        ? {}
        : {
            lowered:
              decreases - (before?.[store]?.decreases ?? seen[0].decreases),
            pressedSeconds: seen.filter(limit => limit.pressure).length,
          }),
    };
  }
  return stores;
}

/** The query bounds of a run in words: `mongo 12–25 of 50, lowered 3, pressed 8 s`, or `-`. */
export function queryLimitsText(stores) {
  const parts = Object.entries(stores ?? {}).map(([store, it]) => {
    const bound = it.min === it.max ? `${it.min}` : `${it.min}–${it.max}`;
    const adaptive =
      it.lowered === undefined
        ? ''
        : `, lowered ${it.lowered}, pressed ${it.pressedSeconds} s`;
    return `${store} ${bound} of ${it.ceiling}${adaptive}`;
  });
  return parts.join(' · ') || '-';
}

// The anomaly checks of a run, so a run surfaces defects and not only numbers. `overload` marks a run that went past
// what the node keeps up with by design (a calibration or capacity probe, a cliff step that did not keep up), where
// errors are expected; signals are flagged there too, since a pause or a store fallback is worth a look either way.
export const ANOMALY = {
  errorPercent: 1,
  tailToMedian: 10,
  // Unstable: the halves of the measured phase differ by more than the wider of these and the suite's A/A threshold
  // (noise.json), in throughput, p50 or, with enough tail samples, p99.
  stability: { throughput: 0.05, p50: 0.25, p99: 0.5 },
  // The load generator used this share of the CPUs it had: the run measured the generator, not the servers.
  generatorBusy: GENERATOR_BUSY,
  // A component count of the head above the baseline's by more than this.
  componentGrowth: 0.05,
  // p99 > 10× p50 is flagged only above this p99, so a 2 ms median with a 30 ms p99 does not count.
  minTailMs: 50,
};

/** The anomalies of one run: `{ kind, detail }` each; `noise` is its suite's A/A thresholds, when there are any. */
export function anomaliesOf(run, { overload = false, noise } = {}) {
  const found = [];
  const s = run.signals ?? {};
  const sum = counts => Object.values(counts ?? {}).reduce((a, b) => a + b, 0);
  if (sum(s.partitionPaused) > 0) {
    found.push({
      kind: 'partition paused',
      detail: Object.entries(s.partitionPaused)
        .map(([key, count]) => `${key} ×${count}`)
        .join(', '),
    });
  }
  found.push(...signalAnomalies(s));
  // A clean run's edges, as its load generator named them (a start edge read late, a container's CPU not read).
  for (const { kind, detail } of run.metrics?.edgeAnomalies ?? [])
    found.push({ kind, detail });
  if (run.status !== 'ok') {
    found.push({
      kind: 'run failed',
      detail: 'bench.sh failed; see the job log',
    });
    return found;
  }
  // A published stream asked for and never read: the run's catch-up and the sink's lag are unknown, and a sampler
  // that ran but failed may still have cost the store (Resources.kt).
  if (run.metrics?.published === 'missing') {
    found.push({
      kind: 'published stream not sampled',
      detail:
        run.metrics.publishedMissing ??
        'no read of the published stream answered',
    });
  }
  if (overload) return found;
  const m = run.metrics;
  if (
    m.loadGeneratorCpus > 0 &&
    m.loadGeneratorCores >= ANOMALY.generatorBusy * m.loadGeneratorCpus
  ) {
    found.push({
      kind: 'load generator saturated',
      detail: `${num(m.loadGeneratorCores, 2)} of ${m.loadGeneratorCpus} cores: the run measured the generator`,
    });
  }
  const st = m.stability;
  if (st) {
    // The wider of the suite's A/A threshold and the default: a pooled threshold can sit at the 2% floor (A/A
    // intervals that span 1), which is no limit for one run's halves.
    const limit = metric =>
      Math.max(noise?.[metric] ?? 0, ANOMALY.stability[metric]);
    const drifted = [
      ['throughput', st.throughputChange],
      ['p50', Number.isFinite(st.p50Ratio) ? st.p50Ratio - 1 : undefined],
      ['p99', Number.isFinite(st.p99Ratio) ? st.p99Ratio - 1 : undefined],
    ].filter(
      ([metric, change]) =>
        Number.isFinite(change) && Math.abs(change) > limit(metric),
    );
    if (drifted.length > 0) {
      found.push({
        kind: 'unstable',
        detail: `second half against first, beyond ${noise ? 'the wider of the A/A noise and the default limits' : 'the default limits'}: ${drifted
          .map(
            ([metric, change]) =>
              `${metric} ${change >= 0 ? '+' : ''}${num(change * 100)}% (±${num(limit(metric) * 100)}%)`,
          )
          .join(', ')}`,
      });
    }
  }
  const total = m.ok + m.failed;
  const refused = refusedByGenerator(m);
  if (total > 0 && (refused * 100) / total > ANOMALY.errorPercent) {
    found.push({
      kind: 'generator-bound',
      detail: `${refused} of ${total} not sent: the load generator's in-flight cap (${m.inFlightCap ?? '?'}, ${m.inFlightBoundBy ?? '?'}) was full, not the node's error; the round is left out of the intervals`,
    });
  }
  if (
    total > 0 &&
    ((m.failed - refused) * 100) / total > ANOMALY.errorPercent
  ) {
    const overloaded = refused > 0;
    const cap =
      overloaded && Number.isFinite(m.inFlightCap)
        ? `; ${OVERLOAD}: ${m.inFlightCap} in flight at most (${m.inFlightBoundBy})`
        : '';
    // The bulkhead's refusals are named as such, beside the bound that refused them: not the adaptive limit shedding
    // unless the bound shows it lowered.
    const busy =
      m.busy > 0
        ? `; ${m.busy} ${BUSY} (bulkhead), bound ${queryLimitsText(run.queryLimits)}`
        : '';
    found.push({
      kind: 'error spike',
      detail: `${m.failed} of ${total} failed: ${errorsText(m.errors)}${cap}${busy}`,
    });
  }
  if (m.weakSeconds > 0) {
    found.push({
      kind: 'throughput dip',
      detail: `${m.weakSeconds} s below half the rate (lowest ${m.minSecondOk}/s)`,
    });
  }
  if (
    m.p99 >= ANOMALY.minTailMs &&
    m.p50 > 0 &&
    m.p99 > ANOMALY.tailToMedian * m.p50
  ) {
    found.push({
      kind: 'p99 > 10× p50',
      detail: `p50 ${ms(m.p50)}, p99 ${ms(m.p99)}`,
    });
  }
  return found;
}

/**
 * The anomalies of a suite: every run's and probe's, with where they were found; `noise` from noise.json. Runs of one
 * suite measured in different modes come first (#8669): they are not compared.
 */
export function anomalies(suite, noise = {}) {
  const refusal = measurementRefusal(
    (suite.runs ?? []).filter(run => run.status === 'ok'),
    `${labelOf(suite)}'s runs`,
  );
  return [
    ...checkpointPairs(suite),
    ...storeLatencyPairs(suite),
    ...(refusal
      ? [
          {
            suite: labelOf(suite),
            run: '-',
            context: 'pairs',
            kind: 'modes differ',
            detail: refusal,
          },
        ]
      : []),
    ...suiteAnomalies(suite, noise),
  ];
}

/** A run's store checkpoints inside its measured window (storeMaintenance), PostgreSQL's or MongoDB's. */
const checkpointsOf = run =>
  Object.entries(run.metrics?.storeMaintenance ?? {})
    .filter(([key]) => key.includes('checkpoints'))
    .reduce((sum, [, n]) => sum + n, 0);

/**
 * The pairs of a suite whose arms differ in store checkpoints inside the measured window (#8666): one arm's window held
 * one and the other's did not, which can decide the pair's ratio. Checkpoints both or neither, and autovacuums and
 * autoanalyzes (in every window under load), are shown in the run table, never an anomaly.
 */
export function checkpointPairs(suite) {
  return armPairs(suite).flatMap(([first, second]) => {
    const [x, y] = [checkpointsOf(first), checkpointsOf(second)];
    return x > 0 === y > 0
      ? []
      : [
          {
            suite: labelOf(suite),
            run: `${first.name}/${second.name}`,
            context: 'pairs',
            kind: "store checkpoint in one arm's window",
            detail: `${first.name} ${x} checkpoint(s), ${second.name} ${y}`,
          },
        ];
  });
}

/**
 * The runs of a suite's two arms bound by what they are (#8743, #9083): a run's round, mode, view and scenario, and its
 * ordinal among its arm's runs of those, counted in recorded order over every run, a failed one included. So a rate a
 * session runs twice (`-e1`, `-e1-2`) pairs each arm's first with the other's first and its second with the other's
 * second, a failed first run leaves its arm's second paired with the other's second, and an own-share run never meets
 * the other arm's same-rate run. The offered rate is not part of what a run is: an own-share run's is its arm's own by
 * design, and storeLatencyPairs reads only pairs at one rate. `pairs`: both sides ok, in the first arm's order.
 * `unpaired`: each ok run whose counterpart failed or never ran, with that counterpart (undefined when none ran), in
 * recorded order; a run of a third arm is unpaired too, the checks pairing two arms.
 */
function armBinding(suite) {
  const ids = (suite.arms ?? []).map(arm => arm.id);
  const [a, b] = ids;
  const runs = suite.runs ?? [];
  if (!a || !b) return { pairs: [], unpaired: [] };
  const counted = new Map();
  const slotOf = new Map();
  for (const run of runs) {
    const key = JSON.stringify([
      run.round ?? null,
      run.mode ?? '',
      run.view ?? '',
      run.scenario ?? '',
    ]);
    const ordinal = (counted.get(`${run.arm}\n${key}`) ?? 0) + 1;
    counted.set(`${run.arm}\n${key}`, ordinal);
    slotOf.set(run, `${key}\n${ordinal}`);
  }
  const bySlot = arm =>
    new Map(
      runs.filter(run => run.arm === arm).map(run => [slotOf.get(run), run]),
    );
  const sides = { [a]: bySlot(b), [b]: bySlot(a) };
  const pairs = runs
    .filter(run => run.arm === a && run.status === 'ok')
    .flatMap(first => {
      const second = sides[a].get(slotOf.get(first));
      return second?.status === 'ok' ? [[first, second]] : [];
    });
  const unpaired = runs
    .filter(run => run.status === 'ok')
    .flatMap(run => {
      if (run.arm !== a && run.arm !== b) return [{ run, third: true }];
      const other = sides[run.arm].get(slotOf.get(run));
      return other?.status === 'ok'
        ? []
        : [{ run, other, arm: run.arm === a ? b : a }];
    });
  return { pairs, unpaired };
}

const armPairs = suite => armBinding(suite).pairs;

/** The heading of the runs without a pair (unpairedLines), in a suite's summary and the report. */
export const UNPAIRED_NOTE =
  'Runs without a pair (a note, not an anomaly: the pair checks had nothing to read them against):';

/**
 * The ok runs of a paired or sessions suite that the pair checks (checkpointPairs, storeLatencyPairs) had no pair to read
 * against (#9083), in words: the counterpart that failed, or that the other arm never ran. A note, not an anomaly: it
 * is in no anomaly table or count and changes no verdict.
 */
export function unpairedLines(suite) {
  if (!['paired', 'sessions'].includes(suite.kind)) return [];
  return armBinding(suite).unpaired.map(({ run, other, arm, third }) =>
    third
      ? `- ${labelOf(suite)} ${run.name}: no pair in the other arm (a third arm; the checks pair the first two).`
      : other
        ? `- ${labelOf(suite)} ${run.name}: no pair in the other arm (its counterpart ${other.name} ${other.status}).`
        : `- ${labelOf(suite)} ${run.name}: no pair in the other arm (${arm} ran no counterpart).`,
  );
}

/**
 * How far apart a pair's arms may run in the store's own latency before the pair is flagged (#8714): one build on the
 * M5 Max moved 1.35–1.71× in its time per write command and 1.41–1.50× in its time per sync over an hour (MongoDB on one
 * CPU, 26 runs), while two runs in one mode were 1.01–1.09× apart. A pair whose arms ran at different store latencies
 * compares the store's modes, not the builds.
 */
export const STORE_LATENCY_BOUND = 1.25;

/**
 * The pairs of a suite whose arms ran at store latencies more than [STORE_LATENCY_BOUND] apart (#8714): the store's
 * time per sync or per write command over the measured window, wherever both arms have it. Only pairs at one offered
 * rate are read (#8743): the store's latency moves with its load, so arms at rates of their own (an own-share run, each
 * arm at half its own sustainable rate; a calibrated round, each at its own calibration) differ in it by design.
 */
export function storeLatencyPairs(suite) {
  return armPairs(suite).flatMap(([first, second]) => {
    if (first.rate !== second.rate) return [];
    const x = first.metrics?.storeLatency ?? {};
    const y = second.metrics?.storeLatency ?? {};
    const apart = ['syncMs', 'writeMs'].filter(
      key =>
        x[key] > 0 &&
        y[key] > 0 &&
        Math.max(x[key], y[key]) / Math.min(x[key], y[key]) >
          STORE_LATENCY_BOUND,
    );
    return apart.length === 0
      ? []
      : [
          {
            suite: labelOf(suite),
            run: `${first.name}/${second.name}`,
            context: 'pairs',
            kind: 'store latency differs between the arms',
            detail: apart
              .map(
                key =>
                  `${STORE_LATENCY_NAMES[key]}: ${first.name} ${x[key].toFixed(2)} ms, ${second.name} ${y[key].toFixed(2)} ms`,
              )
              .join('; '),
          },
        ];
  });
}

const STORE_LATENCY_NAMES = {
  syncMs: 'per sync',
  writeMs: 'per write command',
};

function suiteAnomalies(suite, noise) {
  const thresholds = noise[noiseLabel(suite)];
  const rows = [];
  if (suite.kind === 'measure') return measureAnomalies(suite);
  if (suite.curve) return curveAnomalies(suite);
  if (suite.kind === 'component') {
    for (const run of suite.runs.filter(it => it.failedCommands)) {
      rows.push({
        suite: labelOf(suite),
        run: run.name,
        context: 'counts',
        kind: 'commands failed',
        detail: `${Object.entries(run.failedCommands)
          .map(([kind, count]) => `${kind} ${count}`)
          .join(', ')} of ${COMPONENT.ops}: its counts are no result`,
      });
    }
    // More store round trips or allocations per operation than the baseline: a regression of the core path's cost.
    for (const head of suite.runs.filter(
      run => run.arm === 'head' && run.status === 'ok',
    )) {
      const base = suite.runs.find(
        run =>
          run.arm === 'base' &&
          run.scenario === head.scenario &&
          run.status === 'ok',
      );
      if (!base) continue;
      for (const [key, label] of [
        ['storeRoundTripsPerOp', 'more store round trips'],
        ['allocatedBytesPerOp', 'more allocation'],
      ]) {
        const ratioValue = head.component[key] / base.component[key];
        if (ratioValue > 1 + ANOMALY.componentGrowth) {
          rows.push({
            suite: labelOf(suite),
            run: head.name,
            context: 'counts',
            kind: label,
            detail: `${num(head.component[key], 2)} against ${num(base.component[key], 2)} per operation (×${num(ratioValue, 2)})`,
          });
        }
      }
    }
    return rows;
  }
  if (suite.kind === 'sessions') {
    // A session whose store does not hold what its runs asked of it: that arm's numbers do not compare.
    for (const session of suite.sessions ?? []) {
      if (session.status === 'ok' && session.inspected === 'failed') {
        rows.push({
          suite: labelOf(suite),
          run: session.name,
          context: 'store',
          kind: 'not inspected',
          detail: 'bench.sh inspect failed; see the job log',
        });
      }
      for (const check of session.correctness?.checks ?? []) {
        if (check.ok !== false) continue;
        rows.push({
          suite: labelOf(suite),
          run: session.name,
          context: 'store',
          kind: 'store does not match the runs',
          detail: `${check.name}: ${check.stored} stored, ${check.expected} expected`,
        });
      }
    }
  }
  if (suite.kind === 'paired' && suite.arms?.length === 2 && !suite.aa) {
    // The second arm (the head) allocating more per operation than the first, in the median of the equal-rate pairs:
    // a node's background allocation per second is spread over the operations, so bytes per operation fall as the
    // rate rises, and pairs at unequal rates would compare the rates. Suites without equal rounds use the calibrated.
    const equal = pairs(suite, EQUAL);
    const mode = equal.length > 0 ? EQUAL : CALIBRATED;
    const growth = median(
      (equal.length > 0 ? equal : pairs(suite)).map(
        pair => pair.ratios.allocatedBytesPerOp,
      ),
    );
    if (growth > 1 + ANOMALY.componentGrowth) {
      const [a, b] = suite.arms.map(arm => arm.id);
      rows.push({
        suite: labelOf(suite),
        run: `${b} against ${a}`,
        context: 'cost',
        kind: 'more allocation',
        detail: `${b} allocates ×${num(growth, 2)} the bytes per operation of ${a} (median of the ${mode === EQUAL ? 'equal-rate' : 'calibrated'} pairs)`,
      });
    }
  }
  for (const run of suite.runs ?? []) {
    const overload = suite.kind === 'steps' && run.sustained === false;
    const context = overload
      ? 'overload (cliff step)'
      : run.handover
        ? 'hand-over'
        : 'steady';
    for (const found of anomaliesOf(run, { overload, noise: thresholds })) {
      rows.push({ suite: labelOf(suite), run: run.name, context, ...found });
    }
  }
  for (const probe of suite.probes ?? []) {
    for (const found of anomaliesOf(probe, { overload: true })) {
      rows.push({
        suite: labelOf(suite),
        run: probe.name,
        context: 'overload (probe)',
        ...found,
      });
    }
  }
  return rows;
}

// kind `sessions` (the Axon comparison), as the local compare.sh runs it: one session per arm and round, ABBA (W A A W
// for two rounds). `bench.sh up` seeds and primes the data set, and the session answers three questions, in this order:
// - same rate: both arms at one fixed rate in open loop (20 s warm-up, 40 s measured), about half of the slower arm's
//   sustainable rate on a runner's two server CPUs, so both run loaded (the suite's `rates`): for the same work, whose
//   latency and cost are lower. Axon's sweeps there kept p99 within 200 ms with no failure up to 1,776–1,969/s (E1) and
//   515–655/s (E3) (EPYC 9V45, run 41568172064, whose fixed rates were 500/s and 150/s, a quarter of that).
// - peak: each scenario's closed-loop sweep, the concurrency growing fourfold from 1 to 4,096 (V10
//   still gained past 1,024 on GitHub's 4-core runners), then on a step at a time while the top step still rises
//   (sweepNext): how much each handles at most. The sweep also gives the arm's sustainable rate, the most a step did
//   with p99 within the limit and no failure (sustainableStep). Coarse then fine: short steps (`locate`, the paired
//   suites' search's 3 s warm-up and 8 s measured) locate the peak and the sustainable rate, then full-length steps,
//   10 s warm-up and 30 s measured, measure the steps around them (fineSteps, fineMore), which are what the views
//   report. A failing full-length step ends once it has measured `failAfter` s (the load generator's stopsEarly).
// - own share: each arm in open loop at `share` of its own sustainable rate from this session's sweep, as long as the
//   same-rate runs: with the same headroom, each one's latency and cost per command.
// then `down`.
export const SESSIONS = {
  share: 0.5,
  warmUp: 20,
  measure: 40,
  sweep: {
    warmUp: 10,
    step: 30,
    locate: { warmUp: SATURATION.warmUp, step: SATURATION.step },
    failAfter: 10,
    growth: 4,
    // The sessions' sweeps go past the paired suites' ceiling to find V10's peak, on to `limit`.
    maxConcurrency: 4096,
    // A step gaining at most this over the one before has levelled off: the closed loop's own minimum gain.
    gain: 0.05,
    // Each client of a step holds a connection to the one node: 16,384 stay within Linux's ephemeral ports to one
    // address (about 28,000).
    limit: 16384,
  },
};
/**
 * A sessions suite's sweeps, each with its keys (the suite's unless named), its label in the report (`E1`, `E1 zipf`)
 * and its key in run names (`e1`, `e1-zipf`).
 */
export function sweepPlanOf(definition) {
  return definition.sweeps.map(({ scenario, distribution }) => {
    const keys = distribution ?? definition.distribution;
    const own = keys === definition.distribution;
    return {
      scenario,
      distribution: keys,
      label: own ? scenario : `${scenario} ${keys}`,
      key: own ? scenario.toLowerCase() : `${scenario.toLowerCase()}-${keys}`,
    };
  });
}

/**
 * A sessions suite's parts, one a sweep, each in a job of its own on a runner of its own, in fresh sessions, the full
 * ABBA: its sweep (`key`, `label`: sweepPlanOf's), the same-rate runs of its scenario (with the first sweep of that
 * scenario) and the own-share run it sets. So each sweep's ratios and A/A spread are one runner's, and its views run
 * in parallel with the others'. Undefined for a suite of one sweep or of another kind.
 */
export function partsOf(definition) {
  if (definition?.kind !== 'sessions' || definition.sweeps.length < 2)
    return undefined;
  const plans = sweepPlanOf(definition);
  return plans.map(plan => ({
    key: plan.key,
    label: plan.label,
    sweeps: [plan],
    rates: (definition.rates ?? []).filter(
      ({ scenario }) => plans.find(p => p.scenario === scenario) === plan,
    ),
  }));
}

/**
 * The parts of one sessions suite (partsOf), each a suite.json of its own job, as one suite: their sessions, runs and
 * sweeps in the parts' order, each session named with its part's sweep, and each part's runner (`parts`).
 */
export function mergeParts(parts) {
  const order = (partsOf(SUITES[parts[0].name]) ?? []).map(part => part.key);
  const sorted = [...parts].sort(
    (a, b) => order.indexOf(a.part) - order.indexOf(b.part),
  );
  const labelOfPart = suite => suite.sweepPlan?.[0]?.label ?? suite.part;
  const times = key =>
    sorted
      .map(suite => suite[key])
      .filter(Boolean)
      .sort();
  return {
    ...sorted[0],
    part: undefined,
    parts: sorted.map(suite => ({
      part: suite.part,
      label: labelOfPart(suite),
      runner: suite.runner,
      cpus: suite.cpus,
      failures: suite.failures,
    })),
    fixedRates: sorted.flatMap(suite => suite.fixedRates ?? []),
    sweepPlan: sorted.flatMap(suite => suite.sweepPlan ?? []),
    sessions: sorted.flatMap(suite =>
      (suite.sessions ?? []).map(session => ({
        ...session,
        name: `${session.name} (${labelOfPart(suite)})`,
      })),
    ),
    runs: sorted.flatMap(suite => suite.runs ?? []),
    sweeps: sorted.flatMap(suite => suite.sweeps ?? []),
    failures: sorted.reduce((sum, suite) => sum + (suite.failures ?? 0), 0),
    startedAt: times('startedAt')[0],
    finishedAt: times('finishedAt').at(-1),
  };
}

/** The views of a sessions suite's open-loop runs: one rate for both arms, or each at a share of its own. */
export const SAME = 'same-rate';
export const OWN = 'own-share';

/** Whether at most 1% of a saturation.json's step failed: the load generator's bound on a saturation point. */
const withinErrorBound = step => {
  const failed = Object.values(step.errors ?? {}).reduce((a, b) => a + b, 0);
  return failed <= (ANOMALY.errorPercent / 100) * ((step.ok ?? 0) + failed);
};

/**
 * The load generator's searches of one sweep (saturation.json, the cap's and the steps past it) as one. The
 * saturation point is the best step within the error bound, as the generator's own; none when every step is past it.
 */
export function mergeSaturations(parts) {
  const steps = parts.flatMap(part => part.steps ?? []);
  const best = steps
    .filter(withinErrorBound)
    .reduce(
      (a, b) => (a === undefined || b.throughput > a.throughput ? b : a),
      undefined,
    );
  return {
    steps,
    saturationThroughput: best?.throughput,
    saturationConcurrency: best?.concurrency,
    generatorCores: best?.generatorCores,
    availableProcessors: parts[0].availableProcessors,
  };
}

/**
 * Whether a sweep (sweepOf's steps) goes on past its top step: `{ next }`, the concurrency of the step to run, or
 * `{ end }`, why it stops. It stops when the top step failed more than 1% (`errors`), when the load generator, on
 * `cpus` CPUs, bound it (`generator`), when its peak was at an earlier step (`peaked`), when it gained at most
 * `gain` over the step before (`levelled`), or at `limit` (`limit`).
 */
export function sweepNext(steps, cpus, sweep = SESSIONS.sweep) {
  const last = steps.at(-1);
  const before = steps.at(-2);
  if (!last) return { end: 'failed' };
  if (last.errors > (ANOMALY.errorPercent / 100) * (last.ok + last.errors))
    return { end: 'errors' };
  if (generatorBound(last.generatorCores, cpus)) return { end: 'generator' };
  if (steps.some(step => step.throughput > last.throughput))
    return { end: 'peaked' };
  if (before && last.throughput <= before.throughput * (1 + sweep.gain))
    return { end: 'levelled' };
  const next = last.concurrency * sweep.growth;
  return next <= sweep.limit ? { next } : { end: 'limit' };
}

/**
 * An arm's sustainable rate from its sweep: the step with the most throughput among those with p99 within `p99LimitMs`
 * and no failure, or undefined when none. At the sweep's top step (`top`, its steps' highest unless given) it is a
 * lower bound.
 */
export function sustainableStep(
  steps,
  p99LimitMs,
  top = Math.max(...steps.map(step => step.concurrency)),
) {
  const held = steps.filter(step => holds(step, p99LimitMs));
  if (held.length === 0) return undefined;
  const best = held.reduce((a, b) => (b.throughput > a.throughput ? b : a));
  return {
    throughput: best.throughput,
    concurrency: best.concurrency,
    p99: best.p99,
    lowerBound: best.concurrency >= top,
  };
}

/** Whether a sweep's step held: no failure and p99 within `p99LimitMs`. */
const holds = (step, p99LimitMs) => step.errors === 0 && step.p99 <= p99LimitMs;

/**
 * Coarse then fine, the full-length steps a sweep measures once its short steps (`located`, sweepOf's) found its peak
 * and sustainable rate, in order: the located peak's concurrency and its better neighbour's, so a flat top is measured
 * on both sides of the knee; the located sustainable step's and the one above it, so the rate is the most a full-length
 * step held. A located sweep that held nowhere measures its lowest step for the sustainable rate.
 */
export function fineSteps(located, p99LimitMs) {
  const grid = [...new Set(located.map(step => step.concurrency))].sort(
    (a, b) => a - b,
  );
  const at = concurrency =>
    located.find(step => step.concurrency === concurrency);
  const peak = located.reduce((a, b) => (b.throughput > a.throughput ? b : a));
  const index = grid.indexOf(peak.concurrency);
  const better = [grid[index - 1], grid[index + 1]]
    .filter(concurrency => concurrency !== undefined)
    .map(at)
    .reduce(
      (a, b) => (a === undefined || b.throughput > a.throughput ? b : a),
      undefined,
    );
  const sustainable = sustainableStep(located, p99LimitMs);
  const held = sustainable ? grid.indexOf(sustainable.concurrency) : 0;
  return [
    ...new Set(
      [
        peak.concurrency,
        better?.concurrency,
        grid[held],
        sustainable ? grid[held + 1] : undefined,
      ].filter(concurrency => concurrency !== undefined),
    ),
  ].sort((a, b) => a - b);
}

/**
 * Coarse then fine, once the full-length steps (`measured`) ran: `{ next }`, one more full-length step the sweep
 * needs, `{ end }` when it stops past its located top (sweepNext's why), or `{}` when it has all it needs. The
 * sustainable rate goes down the located steps while no full-length step held, and up while the highest that held has
 * one above it not measured. The peak goes on past the located top a step at a time while a full-length step there
 * still rises (sweepNext, on `cpus` CPUs).
 */
export function fineMore(
  located,
  measured,
  p99LimitMs,
  cpus,
  sweep = SESSIONS.sweep,
) {
  const grid = [...new Set(located.map(step => step.concurrency))].sort(
    (a, b) => a - b,
  );
  const steps = [...measured].sort((a, b) => a.concurrency - b.concurrency);
  const done = new Set(steps.map(step => step.concurrency));
  const held = steps.filter(step => holds(step, p99LimitMs));
  if (held.length === 0) {
    const below = grid.filter(c => c < steps[0].concurrency).at(-1);
    if (below !== undefined) return { next: below };
  } else {
    const above = grid.find(c => c > held.at(-1).concurrency);
    if (
      above !== undefined &&
      !done.has(above) &&
      above < steps.at(-1).concurrency
    )
      return { next: above };
  }
  const peak = steps.reduce((a, b) => (b.throughput > a.throughput ? b : a));
  if (peak !== steps.at(-1) || peak.concurrency < grid.at(-1)) return {};
  return sweepNext(steps, cpus, sweep);
}

/**
 * A coarse-then-fine sweep from its short steps (`located`, sweepOf's) and its full-length ones (`swept`): the
 * full-length steps and their peak, the short steps beside them, and the sweep's top step, the highest of either. A
 * peak there, or one the load generator bound, is a lower bound.
 */
export function fineOf(located, swept) {
  const top = Math.max(
    ...[...located.steps, ...swept.steps].map(step => step.concurrency),
  );
  const peak = { ...swept.peak, top: swept.peak.concurrency >= top };
  return {
    steps: swept.steps,
    located: located.steps,
    top,
    peak: {
      ...peak,
      lowerBound:
        peak.top || generatorBound(peak.generatorCores, peak.generatorCpus),
    },
  };
}

/**
 * A sweep's steps and its peak from the load generator's saturation.json. A peak at the highest step the sweep ran
 * (`top`) or one the load generator bound is a lower bound.
 */
export function sweepOf(saturation) {
  const steps = (saturation.steps ?? []).map(step => ({
    concurrency: step.concurrency,
    // Short of the step's length when a failing step ended early (the load generator's --fail-after).
    seconds: step.seconds,
    throughput: step.throughput,
    ok: step.ok,
    errors: Object.values(step.errors ?? {}).reduce((a, b) => a + b, 0),
    sentOk: step.sentOk,
    sentFailed: step.sentFailed,
    p50: step.p50Ms,
    p99: step.p99Ms,
    generatorCores: step.generatorCores,
  }));
  const top = Math.max(...steps.map(step => step.concurrency));
  const peak = {
    throughput: saturation.saturationThroughput,
    concurrency: saturation.saturationConcurrency,
    top: saturation.saturationConcurrency >= top,
    generatorCores: saturation.generatorCores,
    generatorCpus: saturation.availableProcessors,
  };
  return {
    steps,
    peak: {
      ...peak,
      lowerBound:
        peak.top || generatorBound(peak.generatorCores, peak.generatorCpus),
    },
  };
}

/**
 * The ratio of a sessions suite's first arm's closed-loop peaks in sweep `label` (`E1`, `E1 zipf`) to its second's (`key` `sustainable`:
 * their sustainable rates): from the lowest first over the highest second to the highest over the lowest. A ratio
 * from a lower-bound peak of the first arm is a lower bound too (`≥`), from one of the second an upper bound (`≤`),
 * and from both neither (`~`).
 */
export function peakRatio(suite, label, key = 'peak') {
  const peaksOf = id =>
    (suite.sweeps ?? [])
      .filter(
        run =>
          run.arm === id &&
          (run.label ?? run.scenario) === label &&
          run.status === 'ok' &&
          run[key],
      )
      .map(run => run[key]);
  const [first, second] = suite.arms.map(arm => peaksOf(arm.id));
  if (first.length === 0 || second.length === 0) return undefined;
  const values = peaks => peaks.map(peak => peak.throughput);
  const lower = first.some(peak => peak.lowerBound);
  const upper = second.some(peak => peak.lowerBound);
  return {
    lo: Math.min(...values(first)) / Math.max(...values(second)),
    hi: Math.max(...values(first)) / Math.min(...values(second)),
    bound: lower && upper ? '~' : lower ? '≥' : upper ? '≤' : '',
  };
}

/**
 * The A/A spread of a sessions suite's sweep `label` (`key`: `peak` or `sustainable`): each arm's sessions against
 * each other (the most over the least, less 1), the larger of the two arms'. A job runs on one runner, and the next on
 * another, so the spread holds within its job alone. Undefined unless each arm has two sessions or more.
 */
export function aaSpread(suite, label, key = 'peak') {
  const spreads = suite.arms.map(arm => {
    const values = (suite.sweeps ?? [])
      .filter(
        run =>
          run.arm === arm.id &&
          (run.label ?? run.scenario) === label &&
          run.status === 'ok' &&
          run[key],
      )
      .map(run => run[key].throughput);
    return values.length >= 2 ? spread(values) : undefined;
  });
  return spreads.every(Number.isFinite) ? Math.max(...spreads) : undefined;
}

/**
 * Whether a session's store holds what its runs asked of it, from the events it stored once the nodes were quiet
 * (bench.sh inspect): every seeded account opened; between the deposits (E1 and the prime) that reached their
 * completion point and those sent, as many stored, since one that timed out may still commit, and the same for the
 * transfers (E3); every transfer's amount locked; and every transfer through, entered or refused, an entered one
 * confirmed and a refused one unlocked. `up`'s check sent one of each, and `prime` is its prime.json. A count the
 * runs do not give (a failed run, a load generator without them) leaves its check unknown. `comparable` is false when a
 * check failed: that arm's numbers do not compare.
 */
export function correctnessOf({
  accounts,
  events = {},
  prime,
  runs = [],
  sweeps = [],
}) {
  const sentOf = scenario => {
    const sends = [
      ...runs
        .filter(run => run.scenario === scenario)
        .map(run => [run.metrics?.sentOk, run.metrics?.sentFailed]),
      ...sweeps
        .filter(run => run.scenario === scenario)
        .flatMap(run =>
          run.status === 'ok'
            ? [...run.steps, ...(run.located ?? [])].map(step => [
                step.sentOk,
                step.sentFailed,
              ])
            : [[undefined, undefined]],
        ),
    ];
    if (!sends.every(pair => pair.every(Number.isFinite))) return undefined;
    // `up`'s check: one of each, and it passed.
    return sends.reduce(
      (sum, [ok, failed]) => ({ ok: sum.ok + ok, failed: sum.failed + failed }),
      { ok: 1, failed: 0 },
    );
  };
  const stored = name => events[name] ?? 0;
  const deposits = sentOf('E1');
  const primed =
    deposits && Number.isFinite(prime?.failed)
      ? {
          ok: deposits.ok + accounts - prime.failed,
          failed: deposits.failed + prime.failed,
        }
      : undefined;
  const transfers = sentOf('E3');
  const within = (sent, name) => ({
    expected: sent ? `${sent.ok}–${sent.ok + sent.failed}` : 'unknown',
    stored: stored(name),
    ok: sent
      ? stored(name) >= sent.ok && stored(name) <= sent.ok + sent.failed
      : undefined,
  });
  const equal = (expected, name) => ({
    expected: `${expected}`,
    stored: stored(name),
    ok: stored(name) === expected,
  });
  const checks = [
    { name: 'accounts opened', ...equal(accounts, 'AccountOpened') },
    { name: 'deposits stored', ...within(primed, 'Deposited') },
    { name: 'transfers stored', ...within(transfers, 'Prepared') },
    {
      name: 'transfer amounts locked',
      ...equal(stored('Prepared'), 'AmountLocked'),
    },
    {
      name: 'transfers entered or refused',
      expected: `${stored('Prepared')}`,
      stored: stored('AmountEntered') + stored('EntryFailed'),
      ok:
        stored('AmountEntered') + stored('EntryFailed') === stored('Prepared'),
    },
    {
      name: 'entries confirmed',
      ...equal(stored('AmountEntered'), 'Confirmed'),
    },
    {
      name: 'refusals unlocked',
      ...equal(stored('EntryFailed'), 'AmountUnlocked'),
    },
  ];
  return { checks, comparable: !checks.some(check => check.ok === false) };
}

/**
 * The Spring Boot version the Wow side of [suites] ran, as each measuring job recorded it with its arms (`springBoot`,
 * withRecorded): the versions of every arm but Axon's, once each, joined; undefined when none recorded one. The report
 * reads no file of the repository for it, so the Report job needs only its own checkout (#8740).
 */
export function recordedSpringBoot(suites) {
  const versions = [
    ...new Set(
      suites.flatMap(suite =>
        (suite.arms ?? [])
          .filter(arm => arm.install !== 'axon' && arm.springBoot)
          .map(arm => arm.springBoot),
      ),
    ),
  ];
  return versions.length > 0 ? versions.join(', ') : undefined;
}

/**
 * What each server of the Axon comparison does for a command, side by side (the report's feature parity): Wow's
 * benchmark server (`test/benchmarks/server`, `--wow.transport=none`) and the Axon server (`test/benchmarks/axon-server`),
 * as their code configures them. What a run measures of it, such as PostgreSQL's transactions per command, is in the
 * tables.
 */
export const axonParity = springBoot => [
  [
    'Event store',
    'Its PostgreSQL log: a row per command, its events in one jsonb array, 64 partitions',
    'The JDBC event storage engine: a row per event (domainevententry), the payload JSON in bytea',
  ],
  [
    'Unit of work',
    "A command's events committed with one append; an aggregate's commands queued behind it committed with it (up to 32), and appends of several partitions merged into one statement",
    "A unit of work and a Spring transaction per command, an INSERT per event; the transfer handler's command joins the processor's unit of work",
  ],
  [
    'Idempotency',
    'Each command stored with its request id under a unique key (tenant, request id), a new id per request here',
    'None: a command sent again is handled again',
  ],
  [
    'Aggregate cache',
    'The state cache: strong references, a tenth of the heap in estimated bytes (about 105,000 accounts at 1 GB)',
    'BoundedCache: strong references, 131,072 aggregates, the first put out first',
  ],
  [
    'Snapshots',
    "The built-in snapshot subscription keeps every account's latest state, on its partition's owner, after the commit",
    'Every 100 events of an account, on two snapshotter threads, after the commit',
  ],
  [
    'Concurrency of commands',
    "Coroutines: one lane per aggregate in arrival order, a bound on the commands waiting in a lane and on the node's commands in flight (429 past them)",
    "The command bus handles a command on its sender's thread, one of 200 platform threads (Tomcat's default), an aggregate locked while it is handled; past them commands queue, no bound",
  ],
  [
    'Transfer (E3)',
    "TransferSaga, the built-in subscription of the account's state events, on the partition owners, from the log's tail",
    "An event handler in a tracking processor of 16 segments and threads, sized by its reactions' PostgreSQL round trips, not by the CPUs (axon-pg-segments compares 2), its tokens in PostgreSQL; a reaction that fails is retried (PropagatingErrorHandler)",
  ],
  [
    'Answer',
    "The wait of the request (`Wow-Wait`): E1 `committed`, E3 the target's entry committed; 504 after 10 s",
    "The command's result: E1 once its unit of work committed, E3 once the target's entry committed with the processor's unit of work; 504 after 10 s",
  ],
  [
    'Serialization',
    'Jackson, events and snapshots as JSON (jsonb)',
    'Jackson for every message and snapshot (JSON in bytea)',
  ],
  [
    'Connections',
    "HikariCP at Spring Boot's default, 10",
    "HikariCP at Spring Boot's default, 10",
  ],
  [
    'Metrics and tracing',
    "None: wow-observability is not on the server's classpath (D174)",
    "None: neither axon-micrometer nor Axon's tracing modules are on its classpath, so its monitors and spans are no-ops",
  ],
  ['Bus', 'None (wow.transport=none)', 'None (no Axon Server)'],
  [
    'HTTP',
    springBoot
      ? `Spring Boot ${springBoot}, WebFlux on Reactor Netty`
      : 'Spring Boot (its version not recorded with these results), WebFlux on Reactor Netty',
    'Spring Boot 3.5.16, WebFlux on Reactor Netty (Axon Framework 4 runs on Spring Boot 3): other Spring, Reactor and Netty versions',
  ],
];

/**
 * What a sessions suite's same-rate runs were set against: each rate beside the lowest sustainable rate a sweep of its
 * scenario found in the suite, the slower arm's, and whether the rate is above it. A rate is fixed beforehand, from an
 * earlier run (the suite's `rates`), so this tells whether this runner held it as that run did.
 */
export function sameRateBasis(suite) {
  return (suite.fixedRates ?? []).map(({ scenario, rate }) => {
    const held = (suite.sweeps ?? [])
      .filter(
        run =>
          run.status === 'ok' &&
          (run.label ?? run.scenario) === scenario &&
          run.sustainable,
      )
      .map(run => ({ arm: run.arm, throughput: run.sustainable.throughput }));
    if (held.length === 0) return { scenario, rate };
    const lowest = held.reduce((a, b) => (b.throughput < a.throughput ? b : a));
    return {
      scenario,
      rate,
      lowest,
      share: rate / lowest.throughput,
      above: rate > lowest.throughput,
    };
  });
}

/** The load generator's cores and Kafka's together past which a sessions suite's report flags them (2 CPUs). */
export const GENERATOR_WITH_KAFKA = 1.6;

/**
 * A sessions suite's load generator at its sweeps' peaks with Kafka on the same CPUs: the generator's most cores at
 * a peak, Kafka's most in an open-loop run (no sweep measures it), and their sum, or no Kafka when no open-loop run ran.
 * Without a bus (`bus` false: no arm uses Kafka, usesBus) the generator alone.
 */
export function generatorWithKafka(suite) {
  const peaks = (suite.sweeps ?? []).filter(run => run.status === 'ok');
  if (peaks.length === 0) return undefined;
  const generator = Math.max(...peaks.map(run => run.peak.generatorCores ?? 0));
  if (!suite.arms.some(usesBus)) {
    return {
      generator,
      cpus: peaks[0].peak.generatorCpus,
      bus: false,
      total: generator,
      over: generator > GENERATOR_WITH_KAFKA,
    };
  }
  const runs = (suite.runs ?? []).filter(run => run.status === 'ok');
  const kafka =
    runs.length > 0
      ? Math.max(...runs.map(run => (run.metrics.containers?.kafka ?? 0) / 100))
      : undefined;
  const total = generator + (kafka ?? 0);
  return {
    generator,
    cpus: peaks[0].peak.generatorCpus,
    kafka,
    total: kafka === undefined ? undefined : total,
    over: kafka !== undefined && total > GENERATOR_WITH_KAFKA,
  };
}

const saturationText = s =>
  s?.throughput
    ? `${s.capped ? '≥ ' : ''}${num(s.throughput)}/s${generatorBound(s.generatorCores, s.generatorCpus) ? ` (${GENERATOR_BOUND}, ${num(s.generatorCores, 2)} of ${s.generatorCpus} cores)` : ''}${againText(s)}`
    : `**${s?.status ?? 'missing'}**`;

/** A saturation probed again: what the first search found, or that the second failed. */
const againText = s => {
  if (s.again === 'failed') return ' (probed again: failed)';
  if (!s.first) return '';
  return ` (probed again; first ${num(s.first.throughput)}/s at concurrency ${s.first.concurrency})`;
};

const integer = (name, value, min, max) => {
  const text = String(value ?? '').trim();
  const number = Number(text);
  if (!/^\d+$/.test(text) || number < min || number > max) {
    throw new Error(
      `${name} must be an integer from ${min} to ${max}: ${value}`,
    );
  }
  return number;
};

// The run's settings when a push to `bench-run/**` starts it: the defaults, over which
// test/benchmarks/bench-run.json at the pushed commit may set any of these keys.
export const DEFAULTS = {
  tier: 'L2',
  suites: '',
  dataset: '',
  aa: 'false',
  profile: 'false',
  warm_up: '30',
  measure: '40',
  repeats: '2',
  fraction: '0.8',
  p99_limit_ms: '200',
  base_ref: '',
  // Server properties (a JSON object) for the last arm of every paired suite: the head, or in an A/A run its
  // second arm, so `"aa": true` with properties puts the head's defaults against the changed head, paired.
  properties: '',
  // The measurement mode of every suite (#8669): empty, each suite's own (clean but for the diagnostics and a
  // profile's runs); `clean` or `diagnostic` for all. The run job reads it from the run file in its harness tree.
  mode: '',
};

/** The measurement modes a run can take (#8669); a result that names none is from before them, so diagnostic. */
export const MEASUREMENTS = ['clean', 'diagnostic'];

/** A result's measurement mode: what its load generator or its bench.sh recorded, else diagnostic (#8669). */
export function measurementOf(result) {
  return result?.resources?.mode ?? result?.meta?.mode ?? 'diagnostic';
}

/**
 * A suite's measurement mode: the run's `mode` when given, else the suite's own (`measurement`), else clean; a
 * profile makes a sessions suite's every run a recorded one, and periodic thread dumps (`dumpEvery`) read inside
 * the measured phase, so both are diagnostic; a measure suite's readings are its result, `measure`.
 */
export function suiteMeasurement(definition, { mode, profile = false } = {}) {
  if (definition?.kind === 'measure') return 'measure';
  if (mode) {
    if (!MEASUREMENTS.includes(mode))
      throw new Error(`mode must be clean or diagnostic: ${mode}`);
    return mode;
  }
  if (profile && definition?.kind === 'sessions') return 'diagnostic';
  // A suite that dumps the servers' threads while it measures is a diagnostic one.
  if (definition?.dumpEvery) return 'diagnostic';
  return definition?.measurement ?? 'clean';
}

/**
 * Why runs measured in different modes cannot be compared, naming each run and its mode, or null when they share
 * one (#8669): a pair, a guard against stored figures or a table across sessions compares one mode.
 */
export function measurementRefusal(runs, what = 'these runs') {
  const named = runs.map(run => [
    run.name ?? run.label ?? '?',
    run.measurement ?? 'diagnostic',
  ]);
  if (new Set(named.map(([, mode]) => mode)).size <= 1) return null;
  return `${what} were measured in different modes (${named.map(([name, mode]) => `${name} ${mode}`).join(', ')}): not compared`;
}

/** The settings of a run: the dispatch inputs, or for a push the defaults with the run file's keys over them. */
export function runSettings({ event, inputs = {}, config }) {
  if (event !== 'push') {
    const given = Object.entries(inputs).filter(
      ([, value]) => value !== undefined && value !== '',
    );
    return { ...DEFAULTS, ...Object.fromEntries(given) };
  }
  const unknown = Object.keys(config ?? {}).filter(key => !(key in DEFAULTS));
  if (unknown.length > 0) {
    throw new Error(
      `Unknown key(s) in bench-run.json: ${unknown.join(', ')}; known: ${Object.keys(DEFAULTS).join(', ')}`,
    );
  }
  const settings = { ...DEFAULTS };
  for (const [key, value] of Object.entries(config ?? {})) {
    settings[key] = Array.isArray(value)
      ? value.join(',')
      : value !== null && typeof value === 'object'
        ? JSON.stringify(value)
        : String(value);
  }
  return settings;
}

/**
 * The settings, checked. `suites` is `all` (every suite), names separated by commas or spaces, or the group names
 * `ab`, `head`, `component`, `axon` and `axon-diag` among them.
 */
export function resolveInputs({
  tier = DEFAULTS.tier,
  suites,
  dataset,
  aa = DEFAULTS.aa,
  profile = DEFAULTS.profile,
  warmUp,
  measure,
  repeats,
  fraction,
  p99LimitMs = DEFAULTS.p99_limit_ms,
  properties,
  mode = DEFAULTS.mode,
}) {
  // Each suite group by its name, and `all`, every group: as the suites name them.
  const groupNames = [
    ...new Set(Object.values(SUITES).map(suite => suite.group)),
  ];
  const groups = {
    all: groupNames,
    ...Object.fromEntries(groupNames.map(name => [name, [name]])),
  };
  if (!suites?.trim() && !TIERS[tier]) {
    throw new Error(
      `Unknown tier: ${tier}; known: ${Object.keys(TIERS).join(', ')}`,
    );
  }
  const names = [
    ...new Set(
      (suites?.trim() ? suites : TIERS[tier].join(','))
        .split(/[\s,]+/)
        .filter(Boolean)
        .flatMap(name =>
          groups[name] ? groups[name].flatMap(suitesOf) : [name],
        ),
    ),
  ];
  const unknown = names.filter(name => !(name in SUITES));
  if (unknown.length > 0 || names.length === 0) {
    throw new Error(
      `Unknown suite(s): ${unknown.join(', ') || '(none)'}; known: ${Object.keys(SUITES).join(', ')}`,
    );
  }
  const share = Number(fraction);
  if (
    !/^\d*\.?\d+$/.test(String(fraction).trim()) ||
    !(share > 0 && share <= 1)
  ) {
    throw new Error(`fraction must be in (0, 1]: ${fraction}`);
  }
  return {
    suites: names,
    warmUp: integer('warm_up', warmUp, 0, 600),
    measure: integer('measure', measure, 5, 600),
    repeats: integer('repeats', repeats, 1, 5),
    fraction: share,
    p99LimitMs: integer('p99_limit_ms', p99LimitMs, 1, 60000),
    tier: suites?.trim() ? 'custom' : tier,
    datasets: datasetsOf(dataset, suites?.trim() ? undefined : tier),
    aa: String(aa) === 'true',
    profile: String(profile) === 'true',
    ...(propertiesOf(properties)
      ? { properties: propertiesOf(properties) }
      : {}),
    ...(mode ? { mode: suiteMeasurement(undefined, { mode }) } : {}),
  };
}

/** The `properties` setting: a JSON object of server properties, or none. */
export function propertiesOf(text) {
  if (!String(text ?? '').trim()) return undefined;
  let value;
  try {
    value = JSON.parse(text);
  } catch {
    throw new Error(`properties must be a JSON object: ${text}`);
  }
  if (value === null || typeof value !== 'object' || Array.isArray(value)) {
    throw new Error(`properties must be a JSON object: ${text}`);
  }
  return Object.keys(value).length > 0 ? value : undefined;
}

/** The data sets: `dataset` (names separated by commas or spaces), else the tier's, else 100k. */
function datasetsOf(dataset, tier) {
  const names = dataset?.trim()
    ? [...new Set(dataset.split(/[\s,]+/).filter(Boolean))]
    : (TIER_DATASETS[tier] ?? ['100k']);
  const unknown = names.filter(name => !(name in DATASETS));
  if (unknown.length > 0) {
    throw new Error(
      `Unknown data set(s): ${unknown.join(', ')}; known: ${Object.keys(DATASETS).join(', ')}`,
    );
  }
  return names;
}

/** The key of a suite's A/A thresholds in noise.json: its own label, or its `noiseFrom` suite's. */
export const noiseLabel = suite =>
  labelOf({ ...suite, name: SUITES[suite.name]?.noiseFrom ?? suite.name });

/** A job of the matrix: a suite at a data set, `e1-mongo-uniform.100k`, and one part of it (partsOf), `axon-pg.100k.e1`. */
export const jobId = (suite, dataset, part) =>
  `${suite}.${dataset}${part ? `.${part}` : ''}`;
export function parseJob(id) {
  const [suite, dataset = '100k', part] = id.split('.');
  return part ? { suite, dataset, part } : { suite, dataset };
}

/**
 * Whether a sessions or measure suite runs the baseline's build beside the head's: an arm of it. A baseline suite
 * (group `ab`) has its own rule, its A/A runs needing none.
 */
export const usesBase = name =>
  (['sessions', 'measure'].includes(SUITES[name]?.kind) ||
    Boolean(SUITES[name]?.curve)) &&
  SUITES[name].arms.some(arm => arm.install === 'base');

/**
 * The jobs of a run: the suites that can run (those of group `ab`, and those with an arm of the baseline's build
 * (usesBase), need a baseline commit), the ones skipped and why, and the builds they need, one per side.
 */
export function planMatrix({
  suites,
  datasets = ['100k'],
  aa = false,
  headSha,
  baseSha,
}) {
  const skipped = [];
  const runnable = suites.filter(name => {
    const group = SUITES[name].group;
    // An A/A run measures the head against itself: it needs no baseline.
    if (group === 'ab' && !baseSha && !aa) {
      skipped.push(
        `${name} (no V10 baseline: set base_ref; no v10.* release tag has the benchmark yet)`,
      );
      return false;
    }
    if (usesBase(name) && !baseSha) {
      skipped.push(`${name} (an arm runs the baseline's build: set base_ref)`);
      return false;
    }
    return true;
  });
  const groups = new Set(runnable.map(name => SUITES[name].group));
  const builds = [
    { side: 'head', sha: headSha },
    // The baseline build serves the baseline suites, and the component suites when a baseline is given.
    ...((groups.has('ab') && !aa) ||
    (groups.has('component') && baseSha && !aa) ||
    runnable.some(usesBase)
      ? [{ side: 'base', sha: baseSha }]
      : []),
  ];
  // A sessions suite of several sweeps runs a job a sweep (partsOf).
  const jobs = runnable.flatMap(name =>
    datasets.flatMap(dataset =>
      (partsOf(SUITES[name]) ?? [undefined]).map(part =>
        jobId(name, dataset, part?.key),
      ),
    ),
  );
  return { suites: runnable, jobs, skipped, builds };
}

/** The numbers of one run's result.json that the summaries use. */
export function metrics(result) {
  const results = result?.results ?? {};
  const latency = results.latencyMs ?? {};
  const resources = result?.resources ?? {};
  const serverCores = Object.values(resources.processes ?? {}).reduce(
    (sum, process) => sum + (process.averageCores ?? 0),
    0,
  );
  const containers = Object.fromEntries(
    Object.entries(resources.containers ?? {}).map(([name, container]) => [
      name.replace(/^wow-e2e-bench-/, ''),
      container.cpuPercentAverage ?? 0,
    ]),
  );
  const containerCores =
    Object.values(containers).reduce((sum, percent) => sum + percent, 0) / 100;
  const throughput = results.throughput ?? 0;
  const rate = result?.load?.rate;
  const perSecond = results.perSecond ?? [];
  const seconds = perSecond.map(second => second.ok ?? 0);
  const p99s = perSecond.map(second => second.p99Ms);
  const loadGenerator = resources.loadGenerator;
  // Who worked hardest: the servers, a container, or the load generator (in cores).
  const consumers = {
    server: serverCores,
    ...Object.fromEntries(
      Object.entries(resources.containers ?? {}).map(([name, container]) => [
        name.replace(/^wow-e2e-bench-/, ''),
        (container.cpuPercentAverage ?? 0) / 100,
      ]),
    ),
    ...(loadGenerator ? { 'load generator': loadGenerator.averageCores } : {}),
  };
  const bottleneck = Object.entries(consumers).sort((a, b) => b[1] - a[1])[0];
  // The servers' heap allocation per operation, when every server JVM's counter was read at start and stop.
  // Each delta is divided by the operations of its own span (operationsOver): a clean run's starts before the phase.
  const processes = Object.values(resources.processes ?? {});
  const operations = (results.ok ?? 0) + (results.failed ?? 0);
  const allocated = processes.map(
    process =>
      process.allocatedBytes / operationsOver(result, process, operations),
  );
  const allocatedBytesPerOp =
    processes.every(process => Number.isFinite(process.allocatedBytes)) &&
    allocated.length > 0 &&
    operations > 0
      ? allocated.reduce((a, b) => a + b, 0)
      : undefined;
  // PostgreSQL's transactions committed and WAL bytes written, per operation.
  const postgres = resources.stores?.postgres;
  const commits = postgres?.delta?.xact_commit;
  const walBytes = postgres?.delta?.wal_bytes;
  const storeOperations = operationsOver(result, postgres, operations);
  // The servers' collection time (jstat's GCT) as a share of the seconds it was read over, and their largest RSS.
  const gcShares = processes.map(
    process =>
      process.gc?.delta?.GCT /
      (process.toSecond - process.fromSecond || resources.seconds),
  );
  return {
    rate,
    throughput,
    // The per-second series the bootstrap resamples, and the halves the stability check compares.
    okSeries: seconds,
    p50Series: perSecond.map(second => second.p50Ms),
    p99Series: p99s,
    stability: halves(
      seconds,
      p99s,
      perSecond.map(second => second.p50Ms),
    ),
    loadGeneratorCores: loadGenerator?.averageCores,
    loadGeneratorCpus: loadGenerator?.availableProcessors,
    bottleneck: bottleneck
      ? { side: bottleneck[0], cores: bottleneck[1] }
      : undefined,
    byScenario: results.byScenario
      ? Object.fromEntries(
          Object.entries(results.byScenario).map(([label, scenario]) => [
            label,
            {
              throughput: scenario.throughput,
              failed: scenario.failed,
              p50: scenario.latencyMs?.p50,
              p99: scenario.latencyMs?.p99,
            },
          ]),
        )
      : undefined,
    // The measured seconds that completed less than half the rate: a dip (a stall, a hand-over).
    weakSeconds: Number.isFinite(rate)
      ? seconds.filter(ok => ok < rate / 2).length
      : 0,
    minSecondOk: seconds.length > 0 ? Math.min(...seconds) : undefined,
    ok: results.ok ?? 0,
    failed: results.failed ?? 0,
    errors: results.errors ?? {},
    busy: busyOf(results.errors),
    // The bound on the operations outstanding, and what set it: a run counting `generator-overload` hit it.
    inFlightCap: result?.load?.inFlightCap,
    inFlightBoundBy: result?.load?.inFlightBoundBy,
    p50: latency.p50,
    p95: latency.p95,
    p99: latency.p99,
    // p99.9 only with at least P999_TAIL samples beyond it, else undefined (shown n/a).
    p999: (results.ok ?? 0) * 0.001 >= P999_TAIL ? latency.p999 : undefined,
    primed: result?.meta?.primed === 'true',
    primeSeconds: Number(result?.meta?.primeSeconds) || undefined,
    settleSeconds: Number(result?.meta?.settleSeconds) || undefined,
    worstSecondP99: results.worstSecondP99Ms,
    serverCores,
    containers,
    containerCores,
    cpuMsPerOp:
      throughput > 0
        ? ((serverCores + containerCores) * 1000) / throughput
        : undefined,
    allocatedBytesPerOp,
    commitsPerOp:
      Number.isFinite(commits) && operations > 0
        ? commits / storeOperations
        : undefined,
    // Every operation the run sent, its warm-up's too: those that reached their completion point and those that failed.
    sentOk: results.sent?.ok,
    sentFailed: results.sent?.failed,
    walBytesPerOp:
      Number.isFinite(walBytes) && operations > 0
        ? walBytes / storeOperations
        : undefined,
    gcShare:
      processes.length > 0 &&
      gcShares.every(Number.isFinite) &&
      resources.seconds > 0
        ? gcShares.reduce((a, b) => a + b, 0) / processes.length
        : undefined,
    rssMaxMb:
      processes.length > 0
        ? Math.max(...processes.map(process => process.rssMaxMb ?? 0)) ||
          undefined
        : undefined,
    // Whether the published stream the run asked for was sampled: 'sampled', 'missing' (its session read nothing,
    // publishedMissing says why), undefined when none was asked for (--no-bus).
    ...publishedOf(resources.publishedStream),
    // A clean run's edges, as its load generator named them: a start edge read late, a container's CPU not read.
    edgeAnomalies: resources.anomalies ?? [],
    // The stores' own maintenance between the measured phase's edges (#8666): checkpoints, autovacuums, autoanalyzes.
    storeMaintenance: maintenanceOf(resources.stores),
    // The store's own latency over the measured window (#8714): its time per sync and per write command.
    storeLatency: storeLatencyOf(resources.stores),
  };
}

/**
 * The stores' maintenance a run's measured window held, from their counters at its edges (#8666): PostgreSQL's
 * checkpoints (by time and on request), autovacuums and autoanalyzes, MongoDB's checkpoints; only the non-zero ones,
 * none from a result before these counters.
 */
/**
 * The store's own latency over a run's measured window, from its counters at the edges (#8714): MongoDB's journal
 * sync time per sync and write latency per write command (`wiredTiger.log`, `opLatencies.writes`); PostgreSQL's WAL
 * sync time per sync (`pg_stat_wal`), whose edge counters give no time per commit. Milliseconds; null where a counter
 * is absent or counted nothing.
 */
export function storeLatencyOf(stores) {
  const per = (time, count, scale) =>
    count > 0 && Number.isFinite(time) ? time / count / scale : null;
  const mongo = stores?.mongo?.delta;
  const pg = stores?.postgres?.delta;
  if (mongo)
    return {
      syncMs: per(mongo.log_sync_time_us, mongo.log_sync, 1000),
      writeMs: per(mongo.write_latency_us, mongo.write_ops, 1000),
    };
  if (pg)
    return { syncMs: per(pg.wal_sync_time, pg.wal_sync, 1), writeMs: null };
  return {};
}

export function maintenanceOf(stores) {
  const found = {};
  const pg = stores?.postgres?.delta ?? {};
  const mongo = stores?.mongo?.delta ?? {};
  for (const [key, value] of [
    ['PostgreSQL checkpoints (timed)', pg.checkpoints_timed],
    ['PostgreSQL checkpoints (requested)', pg.checkpoints_requested],
    ['PostgreSQL autovacuums', pg.autovacuums],
    ['PostgreSQL autoanalyzes', pg.autoanalyzes],
    ['MongoDB checkpoints', mongo.checkpoints],
  ])
    if (value > 0) found[key] = value;
  return found;
}

/** A result's publishedStream as `published` ('sampled' or 'missing') and, when missing, `publishedMissing`. */
function publishedOf(stream) {
  if (!stream) return {};
  return stream.missing
    ? { published: 'missing', publishedMissing: stream.missing }
    : {
        published: 'sampled',
        ...(stream.everyRounds
          ? {
              publishedEvery: stream.everyRounds,
              publishedHeadsEveryRound: stream.headsEveryRound !== false,
            }
          : {}),
      };
}

/**
 * The measured phase's first half against its second: the change in mean throughput, and the ratios of the halves'
 * median per-second p50 and p99. p99 is compared only when each half has at least P99_TAIL samples beyond it (a
 * hundred thousand operations a half): with fewer, half a run's tail is noise, and a stable system would trip it.
 */
export function halves(okSeries, p99Series, p50Series = []) {
  const half = Math.floor(okSeries.length / 2);
  if (half < 2) return undefined;
  const sum = values => values.reduce((a, b) => a + b, 0);
  const first = sum(okSeries.slice(0, half)) / half;
  const second = sum(okSeries.slice(half)) / (okSeries.length - half);
  const ratioOf = series => {
    const a = median(series.slice(0, half));
    const b = median(series.slice(half));
    return a > 0 ? b / a : undefined;
  };
  const tailed =
    Math.min(sum(okSeries.slice(0, half)), sum(okSeries.slice(half))) * 0.01 >=
    P99_TAIL;
  return {
    throughputChange: first > 0 ? second / first - 1 : undefined,
    p50Ratio:
      p50Series.length === okSeries.length ? ratioOf(p50Series) : undefined,
    p99Ratio: tailed ? ratioOf(p99Series) : undefined,
  };
}

/** The tail samples a p99 comparison of two halves needs: a thousand beyond it in each. */
export const P99_TAIL = 1000;

/** The tail samples p99.9 needs to be reported: a thousand beyond it, so a run of a million operations. */
export const P999_TAIL = 1000;

/** The metrics compared between the two arms of a pair, and whether higher is better. */
export const RATIO_METRICS = [
  ['throughput', 'Throughput', true],
  ['p50', 'p50', false],
  ['p95', 'p95', false],
  ['p99', 'p99', false],
  ['p999', 'p999', false],
  ['worstSecondP99', 'Worst-second p99', false],
  ['cpuMsPerOp', 'CPU ms/op', false],
  ['allocatedBytesPerOp', 'Alloc/op', false],
];

/** b / a of every ratio metric. */
export function ratios(a, b) {
  return Object.fromEntries(
    RATIO_METRICS.map(([key]) => [
      key,
      Number.isFinite(a?.[key]) && Number.isFinite(b?.[key]) && a[key] > 0
        ? b[key] / a[key]
        : undefined,
    ]),
  );
}

/** The pairs of a paired suite: per round, the two arms' runs and their ratios. */
export function pairs(suite, mode = CALIBRATED) {
  // A component suite has a head and a baseline too, but no rounds, and a sessions suite runs several scenarios a
  // round: each compares in a table of its own.
  if (
    ['component', 'sessions', 'measure'].includes(suite.kind) ||
    suite.arms.length < 2
  )
    return [];
  const [a, b] = suite.arms.map(arm => arm.id);
  const runs = suite.runs.filter(run => modeOf(run) === mode);
  // A pair compares one measurement mode (#8669); anomalies() names the runs that differ.
  if (measurementRefusal(runs.filter(run => run.status === 'ok'))) return [];
  const rounds = [...new Set(runs.map(run => run.round))].sort((x, y) => x - y);
  return rounds.flatMap(round => {
    const first = runs.find(run => run.round === round && run.arm === a);
    const second = runs.find(run => run.round === round && run.arm === b);
    if (first?.status !== 'ok' || second?.status !== 'ok') return [];
    return [{ round, ratios: ratios(first.metrics, second.metrics) }];
  });
}

/** min, median and max of finite values, or undefined. */
export function range(values) {
  const finite = values.filter(Number.isFinite);
  if (finite.length === 0) return undefined;
  return {
    min: Math.min(...finite),
    median: median(finite),
    max: Math.max(...finite),
    n: finite.length,
  };
}

/** Bytes in KB from 1 KB up. */
const bytes = value =>
  Number.isFinite(value)
    ? value >= 1024
      ? `${(value / 1024).toFixed(1)} KB`
      : `${value.toFixed(0)} B`
    : '-';
const ratio = value => (Number.isFinite(value) ? value.toFixed(3) : '-');
const ratioRange = r =>
  r ? `${ratio(r.median)} (${ratio(r.min)}–${ratio(r.max)}, n=${r.n})` : '-';

/** The errors of a run other than the bulkhead's refusals, which a column of their own shows. */
const otherErrors = errors =>
  Object.fromEntries(
    Object.entries(errors ?? {}).filter(([kind]) => !kind.endsWith(`-${BUSY}`)),
  );

const errorsText = errors =>
  Object.entries(errors ?? {})
    .sort((a, b) => b[1] - a[1])
    .map(([kind, count]) => `${kind} ${count}`)
    .join(' · ') || '-';

/** An arm's open-loop rate as a share of its saturation, flagged when no probe sustained it. */
const shareText = (suite, id) => {
  const c = suite.calibration?.[id];
  if (!c) return '-';
  return `${(c.share * 100).toFixed(0)}%${c.sustainable ? '' : ' (**not sustained**)'}`;
};

const signalsText = signals =>
  signals
    ? Object.entries(signals)
        .filter(([kind]) => kind !== 't')
        .map(
          ([kind, counts]) =>
            `${kind} ${Object.entries(counts)
              .map(([key, count]) => `${key}=${count}`)
              .join(',')}`,
        )
        .join(' · ') || 'none'
    : '-';

/** The steps of a cliff suite: completions against the rate, errors and the node's signals. */
function cliffTable(suite) {
  const lines = [
    '| Step | Rate | Throughput | Kept up | Failed | p50 | p99 | Worst-second p99 | Errors | Node signals (measured phase) |',
    '| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |',
  ];
  for (const run of suite.runs) {
    const m = run.metrics;
    lines.push(
      run.status === 'ok'
        ? `| ${run.name} | ${num(run.rate)}/s | ${num(m.throughput)}/s | ${run.sustained ? 'yes' : '**no**'} | ${m.failed} | ${ms(m.p50)} | ${ms(m.p99)} | ${ms(m.worstSecondP99)} | ${errorsText(m.errors)} | ${signalsText(run.signals)} |`
        : `| ${run.name} | ${num(run.rate)}/s | **${run.status}** | | | | | | | |`,
    );
  }
  return lines;
}

/** A component suite's counts per scenario and arm, and the head's against the baseline's. */
function componentTable(suite) {
  const lines = [
    '| Suite | Scenario | Arm | Store round trips/op | By command | Allocated/op | Throughput (indicative) | p50 | p99 |',
    '| --- | --- | --- | --- | --- | --- | --- | --- | --- |',
  ];
  for (const run of suite.runs) {
    const c = run.component;
    lines.push(
      run.status === 'ok'
        ? `| ${labelOf(suite)} | ${run.scenario} | ${run.arm} | ${num(c.storeRoundTripsPerOp, 2)} | ${Object.entries(
            c.storeRoundTripsByCommand ?? {},
          )
            .map(([command, count]) => `${command} ${num(count, 2)}`)
            .join(
              ' · ',
            )} | ${num((c.allocatedBytesPerOp ?? 0) / 1024, 0)} KiB | ${num(c.throughput, 0)}/s | ${ms(c.latencyMs?.p50)} | ${ms(c.latencyMs?.p99)} |`
        : `| ${labelOf(suite)} | ${run.scenario} | ${run.arm} | **${run.status}** | | | | | |`,
    );
  }
  return lines;
}

/** The sustainable rate of each scenario of a capacity suite. */
function capacityTable(suite) {
  const lines = [
    `| Scenario | Sustainable rate (≤1% errors, p99 ≤ ${suite.p99LimitMs} ms) | p50 | p99 | CPU ms/op | Saturation (closed loop) | Bracket |`,
    '| --- | --- | --- | --- | --- | --- | --- |',
  ];
  for (const [scenario, c] of Object.entries(suite.capacity ?? {})) {
    lines.push(
      `| ${scenario} | ${c.rate ? `**${num(c.rate)}/s**` : '**none held**'} | ${ms(c.p50)} | ${ms(c.p99)} | ${num(c.cpuMsPerOp, 2)} | ${saturationText(suite.saturation?.[scenario])} | ${num(c.rate ?? 0)}–${num(c.upper)}/s |`,
    );
  }
  return lines;
}

/** The runs of a cluster suite: steady against hand-over. */
function clusterTable(suite) {
  const lines = [
    '| Run | Rate | Throughput | Failed | p50 | p99 | Worst-second p99 | Seconds below half the rate | Lowest second | Errors | Node signals (all nodes, measured phase) |',
    '| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |',
  ];
  for (const run of suite.runs) {
    const m = run.metrics;
    lines.push(
      run.status === 'ok'
        ? `| ${run.name} | ${num(run.rate)}/s | ${num(m.throughput)}/s | ${m.failed} | ${ms(m.p50)} | ${ms(m.p99)} | ${ms(m.worstSecondP99)} | ${m.weakSeconds} | ${m.minSecondOk ?? '-'}/s | ${errorsText(m.errors)} | ${signalsText(run.signals)} |`
        : `| ${run.name} | ${num(run.rate)}/s | **${run.status}** | | | | | | | | ${signalsText(run.signals)} |`,
    );
  }
  return lines;
}

function runTable(runs) {
  const lines = [
    `| Run | Arm | Rate | Throughput | OK | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | Server CPU | Container CPU | Load generator | Busiest | CPU ms/op | Alloc/op | ${BUSY} (bulkhead) | Query bound | Published stream | Store maintenance | Store latency | Errors |`,
    '| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |',
  ];
  for (const run of runs) {
    if (run.status !== 'ok') {
      lines.push(
        `| ${run.name} | ${run.arm} | ${num(run.rate)}/s | **${run.status}** | | | | | | | | | | | | | | | | | |`,
      );
      continue;
    }
    const m = run.metrics;
    const containers = Object.entries(m.containers)
      .map(([name, percent]) => `${name} ${percent.toFixed(0)}%`)
      .join(' · ');
    lines.push(
      `| ${run.name} | ${run.arm} | ${num(run.rate)}/s | ${num(m.throughput)}/s | ${m.ok} | ${m.failed} | ` +
        `${ms(m.p50)} | ${ms(m.p95)} | ${ms(m.p99)} | ${Number.isFinite(m.p999) ? ms(m.p999) : 'n/a'} | ${ms(m.worstSecondP99)} | ` +
        // A hand-over run's server CPU is not measured: the sampler's ps fails once the stopped node is gone.
        `${run.handover ? '-' : `${num(m.serverCores, 2)} cores`} | ${containers || '-'} | ` +
        `${Number.isFinite(m.loadGeneratorCores) ? `${num(m.loadGeneratorCores, 2)} of ${m.loadGeneratorCpus}` : '-'} | ` +
        `${m.bottleneck && !run.handover ? `${m.bottleneck.side} ${num(m.bottleneck.cores, 2)}` : '-'} | ` +
        `${run.handover ? '-' : num(m.cpuMsPerOp, 2)} | ${bytes(m.allocatedBytesPerOp)} | ${m.busy || '-'} | ` +
        `${queryLimitsText(run.queryLimits)} | ${PUBLISHED_TEXT[m.published] ?? '-'} | ${maintenanceText(m.storeMaintenance)} | ${latencyText(m.storeLatency)} | ${errorsText(otherErrors(m.errors))} |`,
    );
  }
  return lines;
}

/**
 * Under a run table whose runs sampled a published stream: how often its lag in seconds was read, and that the
 * store answered the reads in every arm alike (#8659).
 */
export function publishedNote(runs) {
  const m = runs.find(run => run.metrics?.publishedEvery)?.metrics;
  if (!m) return [];
  const every = m.publishedEvery;
  const cadence = m.publishedHeadsEveryRound
    ? `its heads and checkpoints are read every second, its lag in seconds every ${every} s in the measured phase`
    : `its checkpoints are read every second, its heads and its lag in seconds every ${every} s in the measured phase (so its lag in entries and its appended and published series are ${every} s steps there)`;
  return [
    `Published stream: ${cadence}, and everything every second from the drain; the store answers the reads in every arm alike, and their clients run in containers beside it, outside its CPUs and its figures.`,
    '',
  ];
}

// A run's store maintenance inside its measured window in the run table: '-' for none.
// A run's store latency in the run table: per sync and per write command, '-' for none.
const latencyText = latency =>
  [
    latency?.syncMs != null ? `${latency.syncMs.toFixed(2)} ms/sync` : null,
    latency?.writeMs != null ? `${latency.writeMs.toFixed(2)} ms/write` : null,
  ]
    .filter(Boolean)
    .join(', ') || '-';

const maintenanceText = maintenance =>
  Object.entries(maintenance ?? {})
    .map(([key, n]) => `${key} ${n}`)
    .join(', ') || '-';

// A run's published stream in the run table: '-' where none was asked for.
const PUBLISHED_TEXT = { sampled: 'sampled', missing: '**not sampled**' };

/** A sweep's peak, `≥` when it is a lower bound, and why it is one. */
const peakText = peak =>
  `${peak.lowerBound ? '≥ ' : ''}${num(peak.throughput, 0)}/s at ${peak.concurrency}` +
  (peak.top ? ' (top step)' : '') +
  (generatorBound(peak.generatorCores, peak.generatorCpus)
    ? ` (generator-bound, ${num(peak.generatorCores, 2)} of ${peak.generatorCpus} cores)`
    : '');

/** A sweep's sustainable rate: its step's throughput, clients and p99, `≥` at the sweep's top step. */
const sustainableText = s =>
  s
    ? `${s.lowerBound ? '≥ ' : ''}${num(s.throughput, 0)}/s at ${s.concurrency} (p99 ${ms(s.p99)})`
    : '**none within the limits**';

const ratioText = r =>
  r ? `${r.bound ? `${r.bound} ` : ''}${num(r.lo, 2)}–${num(r.hi, 2)}` : '-';

// Why a sweep stopped where it did (sweepNext).
const SWEEP_ENDS = {
  peaked: 'peaked below its top step',
  levelled: 'levelled off',
  errors: 'more than 1% failed',
  generator: 'the load generator bound it',
  limit: 'the concurrency limit',
  failed: 'a step past the cap failed',
};

/** Milliseconds of CPU per operation from the average cores a run used at its throughput. */
const perOp = (cores, throughput) =>
  throughput > 0 && Number.isFinite(cores)
    ? (cores * 1000) / throughput
    : undefined;

// What a sessions suite compares in open loop, from each run's metrics and the run.
const SESSION_METRICS = [
  ['Rate', (m, run) => `${num(run.rate, 0)}/s`],
  ['Throughput', m => `${num(m.throughput)}/s`],
  ['Kept up', (m, run) => (sustainable(m, run.rate) ? 'yes' : '**no**')],
  ['Failed', m => `${m.failed}`],
  ['p50', m => `${num(m.p50, 2)} ms`],
  ['p99', m => ms(m.p99)],
  ['Node CPU ms/op', m => num(perOp(m.serverCores, m.throughput), 3)],
  [
    'PostgreSQL CPU ms/op',
    m => num(perOp(m.containers?.postgres / 100, m.throughput), 3),
  ],
  ['PostgreSQL transactions/op', m => num(m.commitsPerOp, 2)],
  ['PostgreSQL WAL bytes/op', m => bytes(m.walBytesPerOp)],
  ['Node alloc/op', m => bytes(m.allocatedBytesPerOp)],
  [
    'Node GC time',
    m => (Number.isFinite(m.gcShare) ? `${num(m.gcShare * 100)}%` : '-'),
  ],
  [
    'Node RSS max',
    m => (Number.isFinite(m.rssMaxMb) ? `${num(m.rssMaxMb, 0)} MB` : '-'),
  ],
];

/**
 * One arm's entries of [items] (runs or sweeps of one scenario or sweep, every arm's) in session order (#9083): each of
 * its sessions keeps a place as wide as the most entries any arm's session has, `-` for each it lacks (a session whose
 * `up` failed, an own-share run its sweep found no sustainable rate for), so the n-th entry of each arm is the same
 * one of its sessions. A round its entries name and its sessions do not comes after them. Empty when the arm has none.
 */
function sessionSlots(suite, id, items, text, separator) {
  const own = items.filter(item => item.arm === id);
  if (own.length === 0) return '';
  const counts = new Map();
  for (const item of items) {
    const key = `${item.arm}\n${item.round}`;
    counts.set(key, (counts.get(key) ?? 0) + 1);
  }
  const width = Math.max(...counts.values());
  const rounds = [
    ...new Set([
      ...(suite.sessions ?? [])
        .filter(session => session.arm === id)
        .map(session => session.round),
      ...own.map(item => item.round),
    ]),
  ];
  return rounds
    .flatMap(round => {
      const found = own.filter(item => item.round === round).map(text);
      return [...found, ...Array(width - found.length).fill('-')];
    })
    .join(separator);
}

/**
 * A sessions suite's open-loop runs of one view, per scenario and metric, the arms side by side in session order, each
 * session in its place (sessionSlots).
 */
function viewTable(suite, view) {
  const ids = suite.arms.map(arm => arm.id);
  const runs = suite.runs.filter(run => run.view === view);
  if (runs.length === 0) return ['None ran.'];
  const lines = [
    `| Scenario | Metric | ${ids.join(' | ')} |`,
    `| --- | --- | ${ids.map(() => '---').join(' | ')} |`,
  ];
  for (const scenario of [...new Set(runs.map(run => run.scenario))]) {
    const values = (id, format) =>
      sessionSlots(
        suite,
        id,
        runs.filter(run => run.scenario === scenario),
        run =>
          run.status === 'ok' ? format(run.metrics, run) : `**${run.status}**`,
        ', ',
      ) || '-';
    for (const [label, format] of SESSION_METRICS) {
      lines.push(
        `| ${scenario} | ${label} | ${ids.map(id => values(id, format)).join(' | ')} |`,
      );
    }
  }
  return lines;
}

/**
 * A sessions suite's views: the peaks and sustainable rates of its sweeps, the first arm's over the second's with
 * what they say beyond the A/A spread, then its open-loop runs at one rate for both and at each arm's own share.
 */
function sessionTables(suite) {
  const ids = suite.arms.map(arm => arm.id);
  const labels = (suite.sweepPlan ?? []).map(plan => plan.label);
  const header = [
    `| Sweep | ${ids.join(' | ')} | ${ids[0]}/${ids[1]} | A/A spread | Verdict |`,
    `| --- | ${ids.map(() => '---').join(' | ')} | --- | --- | --- |`,
  ];
  const row = (label, key, text) => {
    const cells = ids.map(
      id =>
        sessionSlots(
          suite,
          id,
          (suite.sweeps ?? []).filter(
            run => (run.label ?? run.scenario) === label,
          ),
          run => (run.status === 'ok' ? text(run[key]) : `**${run.status}**`),
          '; ',
        ) || '-',
    );
    const ratio = peakRatio(suite, label, key);
    const noise = aaSpread(suite, label, key);
    const verdict =
      incomparable.length > 0
        ? `not comparable (${incomparable.join(', ')}: the store check)`
        : ratioVerdict(ratio, noise, ids);
    return `| ${label} | ${cells.join(' | ')} | ${ratioText(ratio)} | ${Number.isFinite(noise) ? `${num(noise * 100)}%` : '-'} | ${verdict} |`;
  };
  const incomparable = incomparableArms(suite);
  const generator = generatorWithKafka(suite);
  const lines = [
    `**Peak**: how much each handles at most. Each sweep's closed-loop peak and the clients it was at, in session order; ${ids[0]}/${ids[1]} from the lowest ${ids[0]} peak over the highest ${ids[1]} peak to the highest over the lowest. \`≥\` marks a lower bound: a peak at the sweep's top step or at the load generator's limit, and a ratio from such a peak. The A/A spread is the larger of the two arms' spreads between their own sessions on this runner; a ratio within it is level.`,
    '',
    ...header,
    ...labels.map(label => row(label, 'peak', peakText)),
    '',
  ];
  if (generator) {
    lines.push(
      generator.bus === false
        ? `The load generator used at most ${num(generator.generator, 2)} of its ${generator.cpus} CPUs at a peak${generator.over ? `, **more than ${GENERATOR_WITH_KAFKA}**` : ''}; no Kafka ran, as neither server uses one.`
        : generator.kafka === undefined
          ? `The load generator used at most ${num(generator.generator, 2)} of its ${generator.cpus} CPUs at a peak; Kafka, on the same CPUs, was not measured (no open-loop run in this suite).`
          : `The load generator used at most ${num(generator.generator, 2)} of its ${generator.cpus} CPUs at a peak, and Kafka, idle on the same CPUs, at most ${num(generator.kafka, 2)} cores in an open-loop run: ${num(generator.total, 2)} cores together${generator.over ? `, **more than ${GENERATOR_WITH_KAFKA}**` : ''}.`,
      '',
    );
  }
  lines.push(
    `Sustainable rates, apart from the peaks: the most a sweep's step did with p99 within ${suite.p99LimitMs} ms and no failure (\`≥\` at the sweep's top step).`,
    '',
    ...header,
    ...labels.map(label => row(label, 'sustainable', sustainableText)),
  );
  if ((suite.fixedRates ?? []).length > 0) {
    lines.push(
      '',
      `**Same rate**: for the same work, whose latency and cost are lower. Both arms at one rate, before the sweeps (${suite.warmUp} s warm-up, ${suite.measure} s measured), in session order; kept up: at most 1% failed and at least 97% of the rate completed.`,
      '',
      ...sameRateBasis(suite).map(basis =>
        basis.lowest
          ? `- ${basis.scenario} at ${num(basis.rate, 0)}/s: ${num(basis.share * 100, 0)}% of the lowest sustainable rate a sweep found here (${basis.lowest.arm}, ${num(basis.lowest.throughput, 0)}/s)${basis.above ? ', **above it**' : ''}.`
          : `- ${basis.scenario} at ${num(basis.rate, 0)}/s: no sweep here found a sustainable rate to set it against.`,
      ),
      '',
      ...viewTable(suite, SAME),
    );
  }
  if (suite.own) {
    lines.push(
      '',
      `**Own share**: with the same headroom, each one's latency and cost per command. Each arm at ${num((suite.share ?? 0) * 100, 0)}% of the sustainable rate its own sweep found in the session, after the sweeps, in session order.`,
      '',
      ...viewTable(suite, OWN),
    );
  }
  lines.push(
    '',
    `**Correctness**: what each session's store held once its runs were done and the nodes quiet, against what the runs asked of it (stored, then expected: a range between the operations that reached their completion point and those sent, as one that timed out may still commit).${incomparable.length > 0 ? ` **Not comparable: ${incomparable.join(', ')}.**` : ''}`,
    '',
    ...correctnessTable(suite),
    '',
    "**Storage**: the store's tables after each session, their indexes and TOAST included.",
    '',
    ...storageTable(suite),
    '',
    "**Startup**: each node from its launch to its first answer (the harness probes five times a second), its RSS then, and after the session's runs.",
    '',
    ...startupTable(suite),
  );
  return lines;
}

/** The arms of a sessions suite with a session whose store did not hold what its runs asked of it. */
export function incomparableArms(suite) {
  return [
    ...new Set(
      (suite.sessions ?? [])
        .filter(session => session.correctness?.comparable === false)
        .map(session => session.arm),
    ),
  ];
}

const megabytes = value =>
  Number.isFinite(value) ? `${(value / 1024 / 1024).toFixed(1)} MB` : '-';

/** Each session's store checks (correctnessOf): stored, and what the runs make expected. */
function correctnessTable(suite) {
  const sessions = (suite.sessions ?? []).filter(s => s.status === 'ok');
  const names =
    sessions.find(s => s.correctness)?.correctness.checks.map(c => c.name) ??
    [];
  if (names.length === 0) return ['No session was inspected.'];
  return [
    `| Session | ${names.join(' | ')} |`,
    `| --- | ${names.map(() => '---').join(' | ')} |`,
    ...sessions.map(session => {
      if (!session.correctness) {
        return `| ${session.name} | ${names.map(() => '**not inspected**').join(' | ')} |`;
      }
      const cells = session.correctness.checks.map(check => {
        const text = `${check.stored} (${check.expected})`;
        return check.ok === false ? `**${text}**` : text;
      });
      return `| ${session.name} | ${cells.join(' | ')} |`;
    }),
  ];
}

/** Each session's store: its event and snapshot tables, per event and per snapshot, and the rest. */
function storageTable(suite) {
  const sessions = (suite.sessions ?? []).filter(s => s.store?.tables);
  if (sessions.length === 0) return ['No session was inspected.'];
  const sum = (tables, kind) =>
    tables
      .filter(table => table.kind === kind)
      .reduce((total, table) => total + table.totalBytes, 0);
  return [
    '| Session | Event rows | Events | Event table | Bytes per event | Snapshots | Snapshot table | Bytes per snapshot | Other tables |',
    '| --- | --- | --- | --- | --- | --- | --- | --- | --- |',
    ...sessions.map(session => {
      const { tables, records, snapshots } = session.store;
      const events = Object.values(session.store.events ?? {}).reduce(
        (a, b) => a + b,
        0,
      );
      const eventBytes = sum(tables, 'events');
      const snapshotBytes = sum(tables, 'snapshots');
      return `| ${session.name} | ${records} | ${events} | ${megabytes(eventBytes)} | ${events > 0 ? num(eventBytes / events, 0) : '-'} | ${snapshots} | ${megabytes(snapshotBytes)} | ${snapshots > 0 ? num(snapshotBytes / snapshots, 0) : '-'} | ${megabytes(sum(tables, 'other'))} |`;
    }),
  ];
}

/** Each session's node: how long it took to answer, and its RSS then and after the session's runs. */
function startupTable(suite) {
  const sessions = (suite.sessions ?? []).filter(s => s.status === 'ok');
  if (sessions.length === 0) return ['No session started.'];
  return [
    '| Session | Ready after | RSS at ready | RSS after the runs |',
    '| --- | --- | --- | --- |',
    ...sessions.map(session => {
      const node = session.startup?.[0];
      const after = session.rssKb?.[0];
      return `| ${session.name} | ${Number.isFinite(node?.readyMs) ? `${num(node.readyMs / 1000, 1)} s` : '-'} | ${megabytes(node?.rssKb * 1024)} | ${megabytes(after * 1024)} |`;
    }),
  ];
}

/**
 * A sessions suite's sweeps step by step: each step's throughput and p99, or its errors when it failed some (and how
 * long it measured when it ended early). `located`: the short steps that located them instead (coarse then fine).
 */
function sweepTable(suite, located = false) {
  const sweeps = suite.sweeps ?? [];
  const stepsOf = run => (located ? run.located : run.steps) ?? [];
  const concurrencies = [
    ...new Set(
      sweeps.flatMap(run => stepsOf(run).map(step => step.concurrency)),
    ),
  ].sort((a, b) => a - b);
  if (concurrencies.length === 0) return [];
  const head = located ? '' : ' Peak | Stopped |';
  return [
    `| Sweep | Arm |${head} ${concurrencies.map(c => `${c} clients`).join(' | ')} |`,
    `| --- | --- |${located ? '' : ' --- | --- |'} ${concurrencies.map(() => '---').join(' | ')} |`,
    ...sweeps.map(run => {
      if (run.status !== 'ok') {
        return `| ${run.name} | ${run.arm} |${located ? '' : ` **${run.status}** | |`} ${concurrencies.map(() => '').join(' | ')} |`;
      }
      const cells = concurrencies.map(concurrency => {
        const step = stepsOf(run).find(s => s.concurrency === concurrency);
        if (!step) return '-';
        const early =
          !located && step.seconds < suite.sweep?.step
            ? ` in ${step.seconds} s`
            : '';
        return `${num(step.throughput, 0)}/s, ${step.errors > 0 ? `${step.errors} errors${early}` : `p99 ${ms(step.p99)}`}`;
      });
      return `| ${run.name} | ${run.arm} |${located ? '' : ` ${peakText(run.peak)} | ${SWEEP_ENDS[run.end] ?? '-'} |`} ${cells.join(' | ')} |`;
    }),
  ];
}

/** The closed-loop samples of the suites that took them (saturationSamples), a row a suite. */
function saturationTable(suite) {
  if (
    suite.kind === 'capacity' ||
    !suite.saturation ||
    Object.keys(suite.saturation).length === 0 ||
    !suite.arms?.some(arm => Object.hasOwn(suite.saturation, arm.id))
  )
    return [];
  const lines = [
    '| Arm | Saturation (closed loop) | Concurrency | Open-loop rate | Share of saturation |',
    '| --- | --- | --- | --- | --- |',
  ];
  for (const arm of suite.arms) {
    const s = suite.saturation[arm.id] ?? {};
    lines.push(
      `| ${arm.id} | ${saturationText(s)} | ${s.concurrency ?? '-'} | ${num(suite.rates?.[arm.id])}/s | ${shareText(suite, arm.id)} |`,
    );
  }
  return lines;
}

function pairTable(suite, mode) {
  const rows = pairs(suite, mode);
  if (rows.length === 0) return [];
  const [a, b] = suite.arms.map(arm => arm.id);
  return [
    `| Round | ${RATIO_METRICS.map(([, label]) => `${label} ${b}/${a}`).join(' | ')} |`,
    `| --- | ${RATIO_METRICS.map(() => '---').join(' | ')} |`,
    ...rows.map(
      row =>
        `| ${row.round + 1} | ${RATIO_METRICS.map(([key]) => ratio(row.ratios[key])).join(' | ')} |`,
    ),
  ];
}

/** What a suite's runs started from: primed or not, and whether its accounts fit the node's state cache. */
function primingLines(suite) {
  if (!suite.accounts || suite.kind === 'component') return [];
  const runs = [...(suite.runs ?? []), ...(suite.probes ?? [])];
  const seconds = range(runs.map(run => run.metrics?.primeSeconds));
  const settled = range(runs.map(run => run.metrics?.settleSeconds));
  const primedText = seconds
    ? ` (${num(seconds.min, 0)}–${num(seconds.max, 0)} s)`
    : '';
  const settledText = settled
    ? ` (${num(settled.min, 0)}–${num(settled.max, 0)} s)`
    : '';
  const lines = [
    suite.primed && suite.kind === 'sessions'
      ? `Primed: each session touched each of the ${suite.accounts} accounts once after seeding, untimed${primedText}; every run on it first waited until the nodes were quiet${settledText}.`
      : suite.primed
        ? `Primed: every run touched each of the ${suite.accounts} accounts once before its warm-up, untimed${primedText}, then waited until the nodes were quiet again${settledText}.`
        : suite.cold
          ? `Cold: not primed on purpose; the caches start empty and the keys are uniform over ${suite.accounts} accounts.`
          : `Not primed: ${suite.accounts} accounts, below ${PRIME_FROM}.`,
  ];
  if (suite.storeWriteIops) {
    lines.push(
      `The store's disk writes capped at ${suite.storeWriteIops} a second (\`bench.sh --store-write-iops\`): a diagnostic of a slower disk.`,
    );
  }
  if (suite.profiled) {
    lines.push(
      "Profiled: every session's servers ran with a flight recording (`up --jfr`), so the runs carry its cost; each run's recording and PostgreSQL's statements are beside its result.",
    );
  }
  if (suite.accounts > STATE_CACHE) {
    lines.push(
      `The accounts exceed the node's state cache (a tenth of the 1 GB heap, about ${STATE_CACHE} states of few requests): the steady state is a full cache with evictions.`,
    );
  }
  return [...lines, ''];
}

/** The Markdown summary of one suite. */
export function renderSuite(suite) {
  const definition = SUITES[suite.name];
  if (suite.kind === 'measure') return renderMeasure(suite, definition);
  if (suite.curve) return renderCurve(suite, definition);
  const lines = [
    `## ${labelOf(suite)}${suite.aa ? ' (A/A: head against head)' : ''}`,
    '',
    definition?.answers ?? '',
    '',
    `Mode: ${suite.measurement ?? 'diagnostic'}${suite.profiles?.length ? ' (its recorded runs, diagnostic)' : ''}.`,
    '',
    `${suite.scenario ?? suite.scenarios?.join(' and ') ?? 'scenarios below'}${definition?.mix ? ` (${definition.mix})` : ''}, ${suite.distribution} keys over ${suite.accounts ?? '?'} accounts; warm-up ${suite.warmUp} s, measured ${suite.measure} s` +
      (suite.kind === 'paired' && !suite.saturations
        ? `, ${suite.fraction * 100}% of saturation, ${suite.repeats} round(s)`
        : '') +
      (suite.saturations
        ? `; closed-loop searches alone, ${SUITES[suite.name]?.saturations ?? '?'} an arm in turn (ABBA), each from empty stores`
        : '') +
      (suite.kind === 'sessions'
        ? ` in open loop, sweeps of ${suite.sweep.step} s steps after ${suite.sweep.warmUp} s, the concurrency ×${suite.sweep.growth} a step to ${suite.sweep.maxConcurrency} and on while it rises, to ${suite.sweep.limit} at most` +
          (suite.sweep.locate
            ? `, located first with ${suite.sweep.locate.step} s steps after ${suite.sweep.locate.warmUp} s and measured at full length around the peak and the sustainable rate, a failing step ending after ${suite.sweep.failAfter} s`
            : '') +
          `; ${suite.repeats} round(s) of one session per arm, ABBA`
        : '') +
      (suite.extraRound
        ? ' + 1 (two runs of one arm differed by more than 5%)'
        : '') +
      (suite.parts
        ? `. Each sweep in fresh sessions on a runner of its own, the full ABBA: ${suite.parts.map(part => `${part.label} on ${part.runner?.cpu ?? '?'}, ${part.runner?.cores ?? '?'} cores`).join('; ')}.`
        : `. Runner: ${suite.runner?.cpu ?? '?'}, ${suite.runner?.cores ?? '?'} cores.`),
    '',
    ...primingLines(suite),
  ];
  const arms = suite.arms.filter(arm => arm.props || arm.jdk || arm.build);
  if (arms.length > 0) {
    lines.push(
      ...arms.map(
        arm =>
          `- \`${arm.id}\`: ${[arm.build ? `build ${arm.build}` : '', arm.jdk ? `the server on JDK ${arm.jdk}` : '', arm.props ? propsText(arm.props) : ''].filter(Boolean).join('; ')}`,
      ),
      '',
    );
  }
  const saturation = saturationTable(suite);
  if (saturation.length > 0) lines.push(...saturation, '');
  const samples = saturationSamples(suite);
  if (samples) lines.push(...samplesTable([suite]), '');
  if (suite.probes?.length > 0) {
    lines.push(
      'Open-loop calibration probes (not part of the results):',
      '',
      ...runTable(suite.probes),
      '',
    );
  }
  if (suite.kind === 'steps') lines.push(...cliffTable(suite), '');
  if (suite.kind === 'capacity') lines.push(...capacityTable(suite), '');
  if (suite.kind === 'component') lines.push(...componentTable(suite), '');
  for (const run of suite.profiles ?? []) {
    lines.push(`Profile of ${run.arm} (${run.name}, not a timed round):`, '');
    for (const [view, text] of Object.entries(run.profile ?? {})) {
      lines.push(`\`${view}\`:`, '', '```', text, '```', '');
    }
  }
  if (suite.kind === 'cluster') {
    lines.push(
      `Three nodes, requests round-robin, ${CLUSTER.measure} s measured; in the hand-over runs node 2 is stopped ${CLUSTER.stopAfter} s into the measured phase and restarted ${CLUSTER.down} s later.`,
      '',
      ...clusterTable(suite),
      '',
    );
  }
  if (suite.kind === 'sessions') {
    lines.push(
      `Sessions, in order: ${(suite.sessions ?? []).map(s => (s.status === 'ok' ? s.name : `${s.name} (**up ${s.status}**)`)).join(', ') || 'none'}.`,
      '',
      ...sessionTables(suite),
      '',
      "The sweeps' steps (throughput, and p99 or the errors):",
      '',
      ...sweepTable(suite),
      '',
    );
    const located = sweepTable(suite, true);
    if (located.length > 0) {
      lines.push(
        `The short steps that located them (${suite.sweep.locate.warmUp} s warm-up, ${suite.sweep.locate.step} s measured), not part of the results:`,
        '',
        ...located,
        '',
      );
    }
  }
  if (suite.kind !== 'component' && !suite.saturations) {
    lines.push(...runTable(suite.runs), '');
    lines.push(...publishedNote(suite.runs));
  }
  const mixed = suite.runs.filter(run => run.metrics?.byScenario);
  if (mixed.length > 0) {
    const labels = Object.keys(mixed[0].metrics.byScenario);
    lines.push(
      'Each scenario of the mix (the writes under the reads):',
      '',
      `| Run | Arm | ${labels.map(label => `${label} p50 | ${label} p99 | ${label} failed`).join(' | ')} |`,
      `| --- | --- | ${labels.map(() => '--- | --- | ---').join(' | ')} |`,
      ...mixed.map(
        run =>
          `| ${run.name} | ${run.arm} | ${labels
            .map(label => {
              const x = run.metrics.byScenario[label] ?? {};
              return `${ms(x.p50)} | ${ms(x.p99)} | ${x.failed ?? '-'}`;
            })
            .join(' | ')} |`,
      ),
      '',
    );
  }
  const calibratedPairs = pairTable(suite, CALIBRATED);
  if (calibratedPairs.length > 0 && calibratedGeneratorBound(suite)) {
    lines.push(
      `Pairs at the calibrated rates: **${GENERATOR_BOUND}**: a run of an arm used nearly all of the load generator's cores (see the runs), so its rate and its throughput were the generator's.`,
      '',
    );
  } else if (calibratedPairs.length > 0) {
    const shares = sharesText(suite);
    lines.push(
      "Pairs at the calibrated rates (each arm at its own rate: an open loop's throughput is its offered rate, so the throughput ratio is the calibrations'; CPU and latency are at unequal loads):",
      '',
      ...calibratedPairs,
      '',
      ...(shares ? [shares, ''] : []),
    );
  }
  const equalPairs = pairTable(suite, EQUAL);
  if (equalPairs.length > 0) {
    lines.push(
      `Pairs at one rate for both arms${suite.equalRate ? `, ${num(suite.equalRate)}/s` : ''} (latencies compare; lower is better):`,
      '',
      ...equalPairs,
      '',
    );
  }
  const found = anomalyTable(anomalies(suite));
  if (found.length > 0) lines.push('Anomalies:', '', ...found, '');
  const unpaired = unpairedLines(suite);
  if (unpaired.length > 0) lines.push(UNPAIRED_NOTE, '', ...unpaired, '');
  if (suite.failures > 0)
    lines.push(`**${suite.failures} step(s) failed**; see the job log.`, '');
  return `${lines.join('\n')}\n`;
}

/**
 * The JDK at `home` as its release file names it, its vendor and full runtime version (`Eclipse Adoptium
 * 25.0.1+8-LTS`); undefined without one.
 */
export function javaRelease(home) {
  const path = home ? join(home, 'release') : undefined;
  if (!path || !existsSync(path)) return undefined;
  const release = readFileSync(path, 'utf8');
  const value = key => release.match(new RegExp(`^${key}="(.*)"$`, 'm'))?.[1];
  const version = value('JAVA_RUNTIME_VERSION') ?? value('JAVA_VERSION');
  return version
    ? [value('IMPLEMENTOR'), version].filter(Boolean).join(' ')
    : undefined;
}

/**
 * The home of the JDK of major version `major` (21, 25): setup-java's `JAVA_HOME_<major>_X64` (or `_ARM64`) on a
 * runner, else `JAVA_HOME_<major>`.
 */
export function javaHome(major, env = process.env) {
  const home = [
    `JAVA_HOME_${major}_X64`,
    `JAVA_HOME_${major}_ARM64`,
    `JAVA_HOME_${major}`,
  ]
    .map(name => env[name])
    .find(Boolean);
  if (!home) {
    throw new Error(
      `No JDK ${major}: set JAVA_HOME_${major} (bench.yml's measure job installs 21 and 25)`,
    );
  }
  return home;
}

function runnerInfo() {
  const read = path => (existsSync(path) ? readFileSync(path, 'utf8') : '');
  const cpuinfo = read('/proc/cpuinfo');
  const meminfo = read('/proc/meminfo');
  const cpu = cpuinfo.match(/^model name\s*:\s*(.+)$/m)?.[1]?.trim();
  const cores = (cpuinfo.match(/^processor\s*:/gm) ?? []).length || undefined;
  const memKb = Number(meminfo.match(/^MemTotal:\s*(\d+)/m)?.[1]);
  return {
    cpu: cpu ?? process.env.RUNNER_CPU ?? 'unknown',
    cores,
    memoryGb: memKb ? Math.round(memKb / 1024 / 1024) : undefined,
    runner: process.env.RUNNER_NAME,
    // The JDK of the load generator and, unless an arm names its own, the servers (D393).
    jdk: javaRelease(process.env.JAVA_HOME),
  };
}

// What the hand-over helper does to the host's processes, as shell functions: `node_pid <port>` prints the pid of the
// node serving the port, `node_argv <pid>` reads its command line into ARGV, `node_cwd <pid>` prints its working
// directory, `signal <TERM|0> <pid>` signals it (0: whether it is still there). These are the real ones (Linux,
// /proc); a test passes its own to runSuite (`processes`), and hostProcesses refuses to give these to one.
export const HOST_PROCESSES = `
node_pid() { pgrep -f -- "--server.port=$1" | head -1; }
node_argv() { mapfile -d '' ARGV < "/proc/$1/cmdline"; }
node_cwd() { readlink "/proc/$1/cwd"; }
signal() { kill "-$1" "$2"; }
`;

/**
 * The host's processes for the hand-over helper (HOST_PROCESSES), refused under Node's test runner, which sets
 * NODE_TEST_CONTEXT for every test process and its children: a test that ran the real ones on a shared machine
 * stopped a node another measurement was running on port 18081 (X-66).
 */
export function hostProcesses(env = process.env) {
  if (env.NODE_TEST_CONTEXT) {
    throw new Error(
      "A test must not find or signal the host's processes: give runSuite `processes` of its own (X-66).",
    );
  }
  return HOST_PROCESSES;
}

/** Where `installDist` puts the Axon server, under the repository. */
export const AXON_INSTALL =
  'test/benchmarks/axon-server/build/install/axon-server';

/**
 * The measurement mode the run file in [root]'s tree (test/benchmarks/bench-run.json) sets, or '' (#8669): the run
 * job reads it there, so bench.yml passes nothing new.
 */
export function runFileMode(root) {
  const file = join(root, 'test/benchmarks/bench-run.json');
  if (!existsSync(file)) return '';
  return String(readJson(file).mode ?? '');
}

/**
 * The Axon server's distribution in `repo`, built unless it is there. bench.yml's build job makes Wow's server and the
 * load generator; the Axon server is a build of its own (Axon Framework 4 runs on Spring Boot 3), so a suite that runs
 * it builds it in its own job, before it measures anything, with the repository's Gradle wrapper, its unit tests
 * first (no other job builds it). The measure job checks out `test/benchmarks` alone, sparse and with its other
 * files fetched when wanted, so the wrapper's directory is checked out first. No Gradle or Kotlin daemon outlives the
 * build to take the runner's CPUs. `run` runs a command in `repo`.
 */
export function axonInstall(
  repo,
  run = command =>
    spawnSync(command[0], command.slice(1), {
      cwd: repo,
      stdio: 'inherit',
      // Built on JDK 21, as the build job builds Wow's server: the measure job's own JDK is 25, the runtime (D393).
      env: {
        ...process.env,
        JAVA_HOME: process.env.JAVA_HOME_21_X64 ?? process.env.JAVA_HOME,
      },
    }),
) {
  const install = join(repo, AXON_INSTALL);
  if (existsSync(join(install, 'bin', 'axon-server'))) return install;
  const commands = [
    ...(existsSync(join(repo, 'gradle', 'wrapper'))
      ? []
      : [['git', 'sparse-checkout', 'add', 'gradle']]),
    [
      './gradlew',
      '--no-daemon',
      '--console=plain',
      '-Pkotlin.compiler.execution.strategy=in-process',
      '-p',
      'test/benchmarks/axon-server',
      'test',
      'installDist',
    ],
  ];
  for (const command of commands) {
    const result = run(command);
    if (result.status !== 0) {
      throw new Error(
        `Building the Axon server failed: ${command.join(' ')} (${result.status ?? result.signal})`,
      );
    }
  }
  return install;
}

/**
 * The server's install bench.sh at [benchPath] runs when no `--install` names another: the checkout's own build, the
 * head's in bench.yml's measure job.
 */
export const headInstall = benchPath =>
  join(dirname(benchPath), '../server/build/install/benchmark-server');

/** Drives one suite through bench.sh; writes suite.json and summary.md to `out`. */
export function runSuite(name, options) {
  const definition = SUITES[name];
  if (!definition) throw new Error(`Unknown suite: ${name}`);
  const {
    benchPath,
    out,
    warmUp,
    measure,
    repeats,
    fraction,
    p99LimitMs = Number(DEFAULTS.p99_limit_ms),
    installs = {},
    refs = {},
    cluster = CLUSTER,
    aa = false,
    cpus = {},
    profile = false,
    properties,
    mode,
    // The hand-over helper's process functions (HOST_PROCESSES); a test passes its own.
    processes,
    // Where an arm's JDK is found (javaHome).
    env = process.env,
    // A sessions suite's part (partsOf), its key: that sweep alone, with its same-rate and own-share runs.
    part: partKey,
  } = options;
  const part = partKey
    ? partsOf(definition)?.find(candidate => candidate.key === partKey)
    : undefined;
  if (partKey && !part) throw new Error(`${name} has no part ${partKey}`);
  // Before anything runs: a cluster suite's hand-overs signal the node they stop.
  const handoverProcesses =
    definition.kind === 'cluster' ? (processes ?? hostProcesses()) : undefined;
  // A suite with a data set of its own (the cold suites) runs at it whatever the job's.
  // The CPUs of the generator, the servers and the containers: the suite's own layout on a runner of `cpus.total`,
  // else those given.
  const cpuset = cpus.total ? cpuLayout(definition, cpus.total) : cpus;
  const dataset = definition.dataset ?? options.dataset ?? '100k';
  mkdirSync(out, { recursive: true });
  const data = DATASETS[dataset];
  if (!data) throw new Error(`Unknown data set: ${dataset}`);
  // An A/A run puts the head against itself in a baseline suite, at least AA_ROUNDS rounds: the width of its
  // equal-rate ratios' intervals is the suite's noise.
  const aaRun = aa && definition.group === 'ab';
  const rounds = aaRun ? Math.max(repeats, AA_ROUNDS) : repeats;
  const primed = data.accounts >= PRIME_FROM && !definition.cold;
  const pairedArms = aaRun
    ? [
        { ...definition.arms[1], id: 'a' },
        { ...definition.arms[1], id: 'b' },
      ]
    : definition.arms;
  const arms =
    definition.kind === 'paired'
      ? properties
        ? [
            pairedArms[0],
            {
              ...pairedArms[1],
              props: { ...pairedArms[1].props, ...properties },
            },
          ]
        : pairedArms
      : definition.kind === 'sessions' || definition.kind === 'measure'
        ? definition.arms
        : definition.kind === 'component'
          ? installs.base && !aa
            ? [definition.baseArm, definition.arm]
            : [definition.arm]
          : ['steps', 'capacity', 'cluster'].includes(definition.kind)
            ? [definition.arm]
            : [
                ...new Map(
                  definition.runs.map(run => [run.arm.id, run.arm]),
                ).values(),
              ];
  const sessions = definition.kind === 'sessions';
  const suite = {
    schema: 'wow-e2e-bench/suite/1',
    name,
    kind: definition.kind,
    ...programOf(definition),
    scenario: definition.scenario,
    ...(sessions ? { scenarios: definition.scenarios } : {}),
    distribution: definition.distribution,
    // A sessions suite's fixed rates run as compare.sh's, its sweeps as SESSIONS.sweep says.
    warmUp: sessions ? SESSIONS.warmUp : warmUp,
    measure: sessions ? SESSIONS.measure : measure,
    ...(part ? { part: part.key } : {}),
    ...(sessions
      ? {
          fixedRates: part ? part.rates : definition.rates,
          sweepPlan: part ? part.sweeps : sweepPlanOf(definition),
          own: definition.own,
          share: SESSIONS.share,
          sweep: SESSIONS.sweep,
          sessions: [],
        }
      : {}),
    repeats,
    fraction,
    p99LimitMs,
    dataset,
    accounts: data.accounts,
    primed,
    cold: definition.cold === true,
    aa: aaRun,
    ...(properties && definition.kind === 'paired' ? { properties } : {}),
    // An arm on a JDK of its own records which (its release; the major version without one); its pool, tuning, and
    // the build it runs: the install bench.yml names for it, the head's being the checkout's own (headInstall).
    arms: arms.map(arm =>
      withRecorded(
        arm.java
          ? {
              ...arm,
              jdk: javaRelease(javaHome(arm.java, env)) ?? `${arm.java}`,
            }
          : arm,
        installs[arm.install] ??
          (arm.install === 'head' ? headInstall(benchPath) : undefined),
      ),
    ),
    refs,
    runner: runnerInfo(),
    // The taskset lists the processes ran on: load, server, and for a paired MongoDB suite store and bus.
    ...(Object.keys(cpuset).length > 0 ? { cpus: cpuset } : {}),
    saturation: {},
    rates: {},
    runs: [],
    failures: 0,
    startedAt: new Date().toISOString(),
    measurement: suiteMeasurement(definition, { mode, profile }),
  };
  const save = () => {
    writeFileSync(
      join(out, 'suite.json'),
      `${JSON.stringify(suite, null, 2)}\n`,
    );
    writeFileSync(join(out, 'summary.md'), renderSuite(suite));
  };
  // An arm's servers: its backend, its build (`--install`, when the build is not the one in the harness's own tree),
  // its server arguments and its JDK (`--server-java`, when it names one), which a run on a session names again
  // (bench.sh refuses one that differs from `up`'s).
  const server = arm => [
    `--backend=${arm.backend}`,
    ...(installs[arm.install] ? [`--install=${installs[arm.install]}`] : []),
    ...(arm.serverArgs ? [`--server-args=${arm.serverArgs}`] : []),
    ...(arm.java ? [`--server-java=${javaHome(arm.java, env)}`] : []),
    ...(usesBus(arm) ? [] : ['--no-bus']),
  ];
  // Every bench.sh call of the suite that starts or measures names its measurement mode (#8669), last, unless the call
  // names its own (a recorded run's diagnostic).
  const bench = (path, args, ...rest) =>
    runBench(
      path,
      !['run', 'saturate', 'up', 'inspect'].includes(args[0]) ||
        args.some(arg => arg.startsWith('--mode=')) ||
        !MEASUREMENTS.includes(suite.measurement)
        ? args
        : [...args, `--mode=${suite.measurement}`],
      ...rest,
    );
  const seedConcurrency = definition.seedConcurrency ?? data.seedConcurrency;
  const pins = [
    ...(cpuset.load ? [`--load-cpus=${cpuset.load}`] : []),
    ...(cpuset.server ? [`--server-cpus=${cpuset.server}`] : []),
    ...(cpuset.store ? [`--store-cpus=${cpuset.store}`] : []),
    ...(cpuset.bus ? [`--bus-cpus=${cpuset.bus}`] : []),
  ];
  // The options every bench.sh call of an arm takes: its servers, the scenario and the keys, and the seeding unless
  // it runs on a session (`reuse`), which seeded and primed.
  // A mixed suite names its scenarios in --mix (the --scenario only labels the run's directory).
  const common = (
    arm,
    scenario = definition.scenario,
    reuse = false,
    distribution = definition.distribution,
  ) => [
    ...server(arm),
    ...(reuse ? ['--reuse'] : []),
    `--scenario=${scenario}`,
    ...(definition.mix && scenario === definition.scenario
      ? [`--mix=${definition.mix}`]
      : []),
    `--distribution=${distribution}`,
    `--accounts=${data.accounts}`,
    ...(reuse
      ? []
      : [
          `--seed-concurrency=${seedConcurrency}`,
          ...(primed ? ['--prime'] : []),
        ]),
    ...pins,
  ];
  const propsOf = arm => ({ ...SIGNALS, ...arm.props });
  const measureRun = (
    runName,
    arm,
    rate,
    round,
    phase = { warmUp, measure, into: suite.runs, mode: CALIBRATED },
  ) => {
    const dir = join(out, runName);
    const ok =
      bench(
        benchPath,
        [
          'run',
          ...common(arm, phase.scenario, phase.reuse),
          ...(phase.extra ?? []),
          `--rate=${rate.toFixed(1)}`,
          `--warm-up=${phase.warmUp}`,
          `--measure=${phase.measure}`,
          `--label=${name}-${runName}`,
          `--out=${dir}`,
        ],
        // A run on a session starts no server: the session's took their properties at `up`.
        phase.reuse ? undefined : propsOf(arm),
        phase.handover && { ...phase.handover, dir },
      ) === 0;
    const file = join(dir, 'result.json');
    const run = {
      name: runName,
      arm: arm.id,
      round,
      rate,
      dir: runName,
      status: 'failed',
      ...(phase.mode === EQUAL ? { mode: EQUAL } : {}),
      ...(phase.view ? { view: phase.view } : {}),
      ...(phase.scenario ? { scenario: phase.scenario } : {}),
      ...(phase.handover ? { handover: true } : {}),
      measurement: (phase.extra ?? []).includes('--mode=diagnostic')
        ? 'diagnostic'
        : suite.measurement,
    };
    if (ok && existsSync(file)) {
      run.status = 'ok';
      const result = readJson(file);
      run.measurement = measurementOf(result);
      run.metrics = metrics(result);
    } else {
      suite.failures++;
    }
    // Every node's signals, a restarted node's included, summed: what the measured phase counted when the run has
    // its result, else each node's last line (a failed run: its logs stay), which also holds the seeding and priming.
    if (existsSync(dir)) {
      const window =
        run.status === 'ok' ? measuredWindow(readJson(file)) : undefined;
      const signals = mergeSignals(
        readdirSync(dir)
          .filter(file => /^node-.*\.log$/.test(file))
          .map(file => readFileSync(join(dir, file), 'utf8'))
          .map(log =>
            window
              ? signalsWithin(log, window.from, window.to)
              : lastSignals(log),
          ),
      );
      if (signals) run.signals = signals;
      // The stores' query bounds over the measured phase, by the first node that logged them.
      const limits = window
        ? readdirSync(dir)
            .filter(file => /^node-.*\.log$/.test(file))
            .sort()
            .map(file =>
              queryLimitsWithin(
                readFileSync(join(dir, file), 'utf8'),
                window.from,
                window.to,
              ),
            )
            .find(Boolean)
        : undefined;
      if (limits) run.queryLimits = limits;
    }
    phase.into.push(run);
    save();
    return run;
  };

  // The closed-loop saturation of an arm in a scenario, recorded under `key`.
  const saturate = (arm, key, scenario, again = false) => {
    const dir = join(out, `saturation-${key}${again ? '-again' : ''}`);
    const ok =
      bench(
        benchPath,
        [
          'saturate',
          ...common(arm, scenario),
          `--warm-up=${SATURATION.warmUp}`,
          `--step=${SATURATION.step}`,
          `--max-concurrency=${SATURATION.maxConcurrency}`,
          `--label=${name}-saturation-${key}${again ? '-again' : ''}`,
          `--out=${dir}`,
        ],
        propsOf(arm),
      ) === 0;
    const file = join(dir, 'saturation.json');
    const saturation = ok && existsSync(file) ? readJson(file) : undefined;
    const first = again ? suite.saturation[key] : undefined;
    if (saturation?.saturationThroughput > 0) {
      suite.saturation[key] = {
        status: 'ok',
        ...(first ? { first } : {}),
        throughput: saturation.saturationThroughput,
        concurrency: saturation.saturationConcurrency,
        capped: saturation.saturationConcurrency >= SATURATION.maxConcurrency,
        // The load generator's cores at the saturation step, of those it had.
        generatorCores: saturation.generatorCores,
        generatorCpus: saturation.availableProcessors,
      };
    } else if (first) {
      // A second search that failed leaves the first standing.
      suite.saturation[key] = { ...first, again: 'failed' };
    } else {
      suite.saturation[key] = { status: 'failed' };
      suite.failures++;
    }
    save();
    return suite.saturation[key];
  };

  if (definition.kind === 'paired' && definition.curve) {
    runCurve(definition, suite, {
      benchPath,
      out,
      name,
      arms,
      common,
      propsOf,
      save,
    });
  } else if (definition.kind === 'paired' && definition.saturations) {
    // Closed-loop samples alone: `saturations` searches an arm in turn (ABBA); the arm's saturation is their median.
    suite.saturations = Object.fromEntries(arms.map(arm => [arm.id, []]));
    for (let index = 0; index < definition.saturations; index++) {
      for (const arm of roundOrder(arms, index)) {
        const key = `${arm.id}-${index + 1}`;
        suite.saturations[arm.id].push(saturate(arm, key));
        delete suite.saturation[key];
      }
    }
    for (const arm of arms) {
      const ok = suite.saturations[arm.id].filter(
        sample => sample.status === 'ok',
      );
      if (ok.length > 0) {
        // The search whose load generator worked hardest: one it bound makes the arm's figure the generator's.
        const busiest = ok.reduce((most, sample) =>
          (sample.generatorCores ?? 0) > (most.generatorCores ?? 0)
            ? sample
            : most,
        );
        suite.saturation[arm.id] = {
          status: 'ok',
          throughput: median(ok.map(sample => sample.throughput)),
          samples: ok.length,
          capped: ok.some(sample => sample.capped),
          ...(busiest.generatorCores === undefined
            ? {}
            : {
                generatorCores: busiest.generatorCores,
                generatorCpus: busiest.generatorCpus,
              }),
        };
      }
    }
    save();
  } else if (definition.kind === 'paired') {
    for (const arm of arms) saturate(arm, arm.id);
    const outlier = saturationOutlier(
      suite.saturation,
      arms.map(arm => arm.id),
    );
    if (outlier)
      saturate(
        arms.find(arm => arm.id === outlier),
        outlier,
        undefined,
        true,
      );
    suite.probes = [];
    suite.calibration = {};
    for (const arm of arms) {
      const saturation = suite.saturation[arm.id]?.throughput;
      if (!saturation) continue;
      let rate = saturation * fraction;
      let kept = false;
      let lastProbe;
      for (let attempt = 1; attempt <= PROBE.attempts; attempt++) {
        const probe = measureRun(`probe${attempt}-${arm.id}`, arm, rate, 0, {
          warmUp: PROBE.warmUp,
          measure: PROBE.measure,
          into: suite.probes,
        });
        lastProbe = probe;
        if (probe.status === 'ok' && probeHeld(probe.metrics, rate)) {
          kept = true;
          break;
        }
        if (attempt < PROBE.attempts) {
          rate = nextProbeRate(
            rate,
            probe.status === 'ok' ? probe.metrics : undefined,
          );
        }
      }
      if (!kept && lastProbe?.status === 'ok') {
        const byCap = inFlightRateCap(lastProbe.metrics);
        if (Number.isFinite(byCap) && byCap < rate) rate = byCap;
      }
      suite.rates[arm.id] = rate;
      suite.calibration[arm.id] = {
        sustainable: kept,
        share: rate / saturation,
      };
      save();
    }
    const runnable = arms.filter(arm => suite.rates[arm.id]);
    const round = (index, mode, rateOf, prefix) => {
      for (const arm of roundOrder(runnable, index)) {
        measureRun(`${prefix}${index + 1}-${arm.id}`, arm, rateOf(arm), index, {
          warmUp,
          measure,
          into: suite.runs,
          mode,
        });
      }
    };
    const own = arm => suite.rates[arm.id];
    if (runnable.length > 0) {
      for (let index = 0; index < repeats; index++)
        round(index, CALIBRATED, own, 'r');
      if (repeats === 2 && !aaRun && drifted(suite.runs, runnable)) {
        suite.extraRound = true;
        round(repeats, CALIBRATED, own, 'r');
      }
    }
    // The equal-rate rounds: both arms at the lower calibrated rate, so their latencies compare.
    const equal = equalRate(suite.rates, arms);
    if (arms.length === 2 && equal) {
      suite.equalRate = equal;
      save();
      for (let index = 0; index < rounds; index++)
        round(index, EQUAL, () => equal, 'e');
    }
    // Profiling (D224 note ⑧: never in a timed round): one more run per arm with a flight recording, at the rate the
    // latencies compare at, summarized with the JDK's `jfr view`.
    if (profile) {
      suite.profiles = [];
      const settings = jfrSettings(out);
      for (const arm of runnable) {
        const run = measureRun(
          `profile-${arm.id}`,
          arm,
          suite.equalRate ?? suite.rates[arm.id],
          0,
          {
            warmUp,
            measure,
            into: suite.profiles,
            extra: [
              '--jfr',
              ...(settings ? [`--jfr-settings=${settings}`] : []),
              // A recorded run is a diagnostic one (#8669), beside the suite's own.
              '--mode=diagnostic',
            ],
          },
        );
        run.profile = jfrViews(join(out, run.dir));
        save();
      }
    }
  } else if (definition.kind === 'measure') {
    runMeasure(definition, suite, {
      benchPath,
      installs,
      out,
      data,
      cpuset,
      rounds,
      arms,
      save,
    });
  } else if (definition.kind === 'component') {
    for (const [index, scenario] of definition.scenarios.entries()) {
      for (const arm of roundOrder(arms, index)) {
        const runName = `${scenario.toLowerCase()}-${arm.id}`;
        const dir = join(out, runName);
        const status = bench(
          benchPath,
          [
            'component',
            `--backend=${arm.backend}`,
            ...(installs[arm.install]
              ? [`--install=${installs[arm.install]}`]
              : []),
            `--scenario=${scenario}`,
            `--accounts=${data.accounts}`,
            `--ops=${COMPONENT.ops}`,
            `--warm-up-ops=${COMPONENT.warmUpOps}`,
            `--concurrency=${COMPONENT.concurrency}`,
            ...(cpuset.server ? [`--server-cpus=${cpuset.server}`] : []),
            `--out=${dir}`,
          ],
          arm.props,
        );
        const file = join(dir, 'component.json');
        const run = { name: runName, arm: arm.id, scenario, status: 'failed' };
        const component = existsSync(file) ? readJson(file) : undefined;
        // Commands that failed: the counts are over them too, and one that fails early costs less, so the run is no
        // result. Read from the file as well, since a baseline's ComponentBench may exit 0 with them.
        const failed = Object.entries(component?.failed ?? {});
        if (failed.length > 0) {
          run.failedCommands = Object.fromEntries(failed);
          suite.failures++;
        } else if (status === 0 && component) {
          run.status = 'ok';
          run.component = component;
        } else if (status === 3) {
          // A build older than ComponentBench: nothing to compare, not a failure.
          run.status = 'unavailable';
        } else {
          suite.failures++;
        }
        suite.runs.push(run);
        save();
      }
    }
  } else if (definition.kind === 'capacity') {
    suite.probes = [];
    suite.capacity = {};
    for (const scenario of definition.scenarios) {
      const top = saturate(definition.arm, scenario, scenario)?.throughput;
      if (!top) continue;
      let lo = 0;
      let hi = top;
      let best;
      for (let probe = 1; probe <= CAPACITY.probes; probe++) {
        const rate = (lo + hi) / 2;
        const run = measureRun(
          `${scenario.toLowerCase()}-probe${probe}`,
          definition.arm,
          rate,
          probe - 1,
          {
            warmUp: CAPACITY.warmUp,
            measure: CAPACITY.measure,
            into: suite.probes,
            scenario,
          },
        );
        run.held =
          run.status === 'ok' &&
          sustainable(run.metrics, rate) &&
          run.metrics.p99 <= p99LimitMs;
        if (run.held) {
          lo = rate;
          best = run;
        } else {
          hi = rate;
        }
        save();
        if ((hi - lo) / top <= CAPACITY.tolerance) break;
      }
      suite.capacity[scenario] = {
        saturation: top,
        rate: best ? lo : undefined,
        run: best?.name,
        p50: best?.metrics.p50,
        p99: best?.metrics.p99,
        cpuMsPerOp: best?.metrics.cpuMsPerOp,
        upper: hi,
      };
      save();
    }
  } else if (definition.kind === 'cluster') {
    for (const { scenario, rate } of cluster.scenarios) {
      for (const handover of [false, true]) {
        measureRun(
          `${scenario.toLowerCase()}-${handover ? 'handover' : 'steady'}`,
          definition.arm,
          rate,
          0,
          {
            warmUp: cluster.warmUp,
            measure: cluster.measure,
            into: suite.runs,
            scenario,
            extra: [`--nodes=${cluster.nodes}`],
            handover: handover && {
              stopAfter: cluster.stopAfter,
              down: cluster.down,
              nodePort: cluster.nodePort,
              processes: handoverProcesses,
            },
          },
        );
      }
    }
  } else if (definition.kind === 'steps') {
    let unsustained = 0;
    for (const [index, rate] of CLIFF.rates.entries()) {
      const run = measureRun(
        `s${index + 1}-${rate}`,
        definition.arm,
        rate,
        index,
        {
          warmUp: CLIFF.warmUp,
          measure: CLIFF.measure,
          into: suite.runs,
        },
      );
      run.sustained = run.status === 'ok' && sustainable(run.metrics, rate);
      save();
      unsustained = run.sustained ? 0 : unsustained + 1;
      if (unsustained >= 2) break;
    }
  } else if (sessions) {
    suite.sweeps = [];
    // With `profile`, every session's servers record (bench.sh up --jfr), the profile's settings with the safepoints
    // and the socket reads and writes (jfrSettings): each run on the session keeps their recording over its warm-up
    // and measured phase and, on PostgreSQL, its statements and checkpoints. The runs then carry the recording's cost.
    const settings = profile ? jfrSettings(out) : undefined;
    const recording = profile
      ? ['--jfr', ...(settings ? [`--jfr-settings=${settings}`] : [])]
      : [];
    if (profile) suite.profiled = true;
    if (definition.storeWriteIops)
      suite.storeWriteIops = definition.storeWriteIops;
    // One closed-loop search on the session: every step from 1 (or `from` alone) to the cap (or `from`), or the steps
    // `concurrencies`, short ones when `locate` (SESSIONS.sweep.locate) and full-length ones otherwise, a failing one
    // ending once it measured `failAfter` s.
    const saturateOn = (
      arm,
      plan,
      runName,
      { from, concurrencies, locate },
    ) => {
      const dir = join(out, runName);
      const lengths = locate ? SESSIONS.sweep.locate : SESSIONS.sweep;
      const ok =
        bench(benchPath, [
          'saturate',
          ...common(arm, plan.scenario, true, plan.distribution),
          ...(concurrencies
            ? [`--concurrencies=${concurrencies.join(',')}`]
            : [
                ...(from ? [`--start-concurrency=${from}`] : []),
                `--max-concurrency=${from ?? SESSIONS.sweep.maxConcurrency}`,
                '--sweep',
                `--growth=${SESSIONS.sweep.growth}`,
              ]),
          ...(definition.dumpEvery
            ? [`--dump-every=${definition.dumpEvery}`]
            : []),
          `--step=${lengths.step}`,
          `--warm-up=${lengths.warmUp}`,
          ...(locate ? [] : [`--fail-after=${SESSIONS.sweep.failAfter}`]),
          `--label=${name}-${runName}`,
          `--out=${dir}`,
        ]) === 0;
      const file = join(dir, 'saturation.json');
      const saturation = ok && existsSync(file) ? readJson(file) : undefined;
      return saturation?.steps?.length > 0 ? saturation : undefined;
    };
    // Coarse then fine. Short steps locate the peak and the sustainable rate: the sweep to the cap, then a step at a
    // time past it while it still rises (sweepNext). Full-length steps then measure around them (fineSteps), and on
    // as each needs (fineMore): those are the sweep's steps, its peak and its sustainable rate.
    const sweep = (arm, session, plan, round) => {
      const runName = `${session}-${plan.key}-sweep`;
      const run = {
        name: runName,
        arm: arm.id,
        round,
        scenario: plan.scenario,
        distribution: plan.distribution,
        label: plan.label,
        dir: runName,
      };
      const failed = () => {
        run.status = 'failed';
        suite.failures++;
      };
      const locating = `${runName}-locate`;
      const parts = [saturateOn(arm, plan, locating, { locate: true })];
      let located;
      let end;
      while (parts[0]) {
        located = sweepOf(mergeSaturations(parts));
        const decision = sweepNext(located.steps, located.peak.generatorCpus);
        end = decision.end;
        const next = decision.next;
        if (!next) break;
        const more = saturateOn(arm, plan, `${locating}-${next}`, {
          from: next,
          locate: true,
        });
        if (!more) {
          end = 'failed';
          suite.failures++;
          break;
        }
        parts.push(more);
        run.locatedPast = [...(run.locatedPast ?? []), `${locating}-${next}`];
      }
      const fine = located && [
        saturateOn(arm, plan, runName, {
          concurrencies: fineSteps(located.steps, p99LimitMs),
        }),
      ];
      if (!fine?.[0]) {
        failed();
      } else {
        for (;;) {
          const swept = sweepOf(mergeSaturations(fine));
          const more = fineMore(
            located.steps,
            swept.steps,
            p99LimitMs,
            swept.peak.generatorCpus,
          );
          const extra =
            more.next &&
            saturateOn(arm, plan, `${runName}-${more.next}`, {
              from: more.next,
            });
          if (extra) {
            fine.push(extra);
            run.extended = [...(run.extended ?? []), `${runName}-${more.next}`];
            continue;
          }
          if (swept.peak.throughput === undefined) {
            // Every full-length step failed more than the bound: the sweep has no peak.
            failed();
            break;
          }
          if (more.next) suite.failures++;
          Object.assign(
            run,
            {
              status: 'ok',
              end: more.next ? 'failed' : (more.end ?? end),
            },
            fineOf(located, swept),
          );
          run.sustainable = sustainableStep(run.steps, p99LimitMs, run.top);
          break;
        }
      }
      suite.sweeps.push(run);
      save();
      return run;
    };
    // A session once its runs are done (bench.sh inspect, after the nodes are quiet): how it started, the servers' RSS,
    // the store's tables and events, and whether the store holds what the runs asked of it (correctnessOf).
    const repo = join(dirname(benchPath), '..', '..', '..');
    const inspect = (arm, record) => {
      const dir = `${record.name}-inspect`;
      const ok =
        bench(benchPath, [
          'inspect',
          ...server(arm),
          '--reuse',
          `--accounts=${data.accounts}`,
          ...(arm.sql ? [`--sql=${join(repo, arm.sql)}`] : []),
          `--out=${join(out, dir)}`,
        ]) === 0;
      const up = join(out, record.dir);
      record.startup = readJsonIfThere(join(up, 'startup.json'))?.nodes;
      const inspection = ok
        ? readJsonIfThere(join(out, dir, 'inspect.json'))
        : undefined;
      if (!inspection) suite.failures++;
      record.inspected = inspection ? 'ok' : 'failed';
      record.rssKb = inspection?.rssKb;
      record.store = inspection?.store ?? undefined;
      if (record.store) {
        record.correctness = correctnessOf({
          accounts: data.accounts,
          events: record.store.events ?? {},
          prime: readJsonIfThere(join(up, 'prime.json')),
          runs: suite.runs.filter(
            run => run.round === record.round && run.arm === arm.id,
          ),
          sweeps: suite.sweeps.filter(
            run => run.round === record.round && run.arm === arm.id,
          ),
        });
      }
      save();
    };
    for (let index = 0; index < repeats; index++) {
      for (const arm of roundOrder(arms, index)) {
        const session = `${index + 1}-${arm.id}`;
        // `up` checks the suite's scenarios alone: the Axon server serves no other.
        const up =
          bench(
            benchPath,
            [
              'up',
              ...server(arm),
              `--mix=${definition.scenarios.join(',')}`,
              `--accounts=${data.accounts}`,
              `--seed-concurrency=${seedConcurrency}`,
              ...(primed ? ['--prime'] : []),
              ...recording,
              ...(definition.storeWriteIops
                ? [`--store-write-iops=${definition.storeWriteIops}`]
                : []),
              ...pins,
              `--out=${join(out, `${session}-up`)}`,
            ],
            arm.props,
          ) === 0;
        const record = {
          name: session,
          arm: arm.id,
          round: index,
          dir: `${session}-up`,
          status: up ? 'ok' : 'failed',
        };
        suite.sessions.push(record);
        if (!up) {
          // A failed `up` stops what it started.
          suite.failures++;
          save();
          continue;
        }
        const fixed = (runName, scenario, rate, view) =>
          measureRun(runName, arm, rate, index, {
            warmUp: SESSIONS.warmUp,
            measure: SESSIONS.measure,
            into: suite.runs,
            scenario,
            reuse: true,
            view,
          });
        try {
          // The same-rate view: both arms at one rate; a rate given twice runs twice (`-e1`, `-e1-2`).
          const times = {};
          for (const { scenario, rate } of suite.fixedRates) {
            const key = scenario.toLowerCase();
            times[key] = (times[key] ?? 0) + 1;
            fixed(
              `${session}-${key}${times[key] > 1 ? `-${times[key]}` : ''}`,
              scenario,
              rate,
              SAME,
            );
          }
          const swept = suite.sweepPlan.map(plan =>
            sweep(arm, session, plan, index),
          );
          // The own-share view: each arm at a share of the sustainable rate its own sweep in this session found (a
          // sweep with no step within the limits has none, which its table says).
          for (const run of swept.filter(
            run => definition.own && run.sustainable,
          )) {
            fixed(
              `${session}-${run.scenario.toLowerCase()}-own`,
              run.scenario,
              SESSIONS.share * run.sustainable.throughput,
              OWN,
            );
          }
          inspect(arm, record);
        } finally {
          bench(benchPath, ['down']);
        }
      }
    }
  } else {
    definition.runs.forEach((run, index) => {
      suite.rates[`${run.arm.id}@${run.rate}`] = run.rate;
      measureRun(
        `d${index + 1}-${run.arm.id}-${run.scenario ? `${run.scenario.toLowerCase()}-` : ''}${run.rate}`,
        run.arm,
        run.rate,
        index,
        { warmUp, measure, into: suite.runs, scenario: run.scenario },
      );
    });
  }
  suite.finishedAt = new Date().toISOString();
  save();
  return suite;
}

/** Every suite.json under `dir` (the report job's downloaded artifacts). */
export function readSuites(dir) {
  const suites = [];
  const walk = (path, depth) => {
    if (depth > 3 || !existsSync(path)) return;
    for (const entry of readdirSync(path, { withFileTypes: true })) {
      const child = join(path, entry.name);
      if (entry.isDirectory()) walk(child, depth + 1);
      else if (entry.name === 'suite.json') suites.push(readJson(child));
    }
  };
  walk(dir, 0);
  // The parts of a sessions suite (partsOf), one job each, as one suite.
  const parts = new Map();
  const whole = suites.filter(suite => {
    if (!suite.part) return true;
    const key = labelOf(suite);
    parts.set(key, [...(parts.get(key) ?? []), suite]);
    return false;
  });
  const order = Object.keys(SUITES);
  return [...whole, ...[...parts.values()].map(mergeParts)].sort(
    (a, b) => order.indexOf(a.name) - order.indexOf(b.name),
  );
}

/**
 * The report's line of measurement modes (#8669): each suite's, and how a regression is read. A suite from before the
 * modes is diagnostic.
 */
export function measurementLines(suites) {
  if (suites.length === 0) return [];
  const byMode = new Map();
  for (const suite of suites) {
    const mode = suite.measurement ?? 'diagnostic';
    byMode.set(mode, [...(byMode.get(mode) ?? []), labelOf(suite)]);
  }
  return [
    `Measurement modes: ${[...byMode].map(([mode, labels]) => `${mode}: ${labels.join(', ')}`).join('; ')}. A clean run reads nothing beside its measurement in the warm-up and the measured phase but its edges; a diagnostic one runs the samplers each second. In both, every arm's servers count their overload and fallback signals and their query bounds once a second (bench.signals); measured on and off on one build, they cost nothing beyond noise (node CPU and allocation per operation within 1%). A ratio beyond its threshold in a clean run is repeated with \`"mode": "diagnostic"\` in bench-run.json on the same refs before its causes are read.`,
    '',
  ];
}

/**
 * Where a suite's A/A thresholds (noise.json) were measured in another mode than the suite ran in (#8669): they say
 * the other mode's noise, so they are named, not silently applied. An entry without a mode is from before the modes.
 */
export function thresholdModeLines(suites, noise) {
  const lines = suites.flatMap(suite => {
    const entry = noise[noiseLabel(suite)];
    const mode = suite.measurement ?? 'diagnostic';
    const theirs = entry?.mode ?? 'diagnostic';
    return entry && MEASUREMENTS.includes(mode) && theirs !== mode
      ? [
          `- ${labelOf(suite)}: its A/A thresholds are from ${theirs} runs and it ran ${mode}; they stand until an A/A in ${mode} mode replaces them.`,
        ]
      : [];
  });
  return lines.length > 0 ? [...lines, ''] : [];
}

/** The combined report of every suite. */
export function renderReport(suites, meta = {}) {
  const lines = [
    '# V10 end-to-end benchmark (D224) on GitHub Actions',
    '',
    `Head: \`${meta.headRef ?? '?'}\` ${meta.headSha ?? ''}; V10 baseline: ${meta.baseSha ? `\`${meta.baseRef}\` ${meta.baseSha}` : 'none'}; ` +
      `harness and load generator from ${meta.harness ?? '?'}.`,
    '',
    `Tier: ${meta.tier ?? '?'}; coverage: ${suites.map(labelOf).join(', ') || 'none'}.`,
    '',
    ...measurementLines(suites),
    "Each suite ran on one runner of its own (a sessions suite of several sweeps, each sweep in fresh sessions on one of its own), so only its ratios compare across suites; absolute numbers are that runner's. Ratios are b/a per pair (head/base): median (min–max, n pairs). Lower is better except throughput.",
    '',
  ];
  if (meta.skipped?.length > 0) {
    lines.push(`**Skipped:** ${meta.skipped.join('; ')}.`, '');
  }
  if (suites.length === 0) {
    lines.push('No suite left results; see the jobs.', '');
    return `${lines.join('\n')}\n`;
  }
  const found = suites.flatMap(suite => anomalies(suite, meta.noise ?? {}));
  lines.push('## Anomalies', '');
  if (found.length === 0) {
    lines.push(
      'None: no partition paused, no tail read the store after a gap or an overflow, no published stream left unsampled, no error spike, dip or p99 above 10× p50, no head allocating more than its baseline.',
      '',
    );
  } else {
    lines.push(
      `Checks: a partition paused (D243), a tail read the store after a gap or an overflow (D249), a published stream asked for and never read, more than ${ANOMALY.errorPercent}% errors, a measured second below half the rate, p99 above ${ANOMALY.tailToMedian}× p50 (when p99 ≥ ${ANOMALY.minTailMs} ms), a head allocating more than ${num(ANOMALY.componentGrowth * 100)}% more bytes per operation than its baseline. Errors, dips and tails are not checked where a run went past what the node keeps up with by design (probes, cliff steps that did not keep up).`,
      '',
      ...anomalyTable(found),
      '',
    );
  }
  const unpaired = suites.flatMap(unpairedLines);
  if (unpaired.length > 0) lines.push(UNPAIRED_NOTE, '', ...unpaired, '');
  lines.push(...significanceSection(suites, meta.noise ?? {}, noiseLabel));
  lines.push(...thresholdModeLines(suites, meta.noise ?? {}));
  const aaSuites = suites.filter(s => s.aa);
  if (aaSuites.length > 0) {
    lines.push(
      '## A/A noise',
      '',
      `The head against itself at one rate, ${AA_ROUNDS} rounds or more: per metric, the half-width of this run's 95% bootstrap interval of the ratio, at least how far it reached from 1 and at least 2% (a suite's threshold is the largest of these over its last ${POOL} A/A runs). The report writes these as noise-history-entries.json; add it with \`node .github/scripts/bench-noise.mjs add\` to test/benchmarks/noise-history.json, which noise.json is written from. An unprimed suite (1k) is not pooled: its calibration probes measure a fresh node's start.`,
      '',
      `| Suite | ${SIGNIFICANCE_METRICS.map(([metric]) => metric).join(' | ')} |`,
      `| --- | ${SIGNIFICANCE_METRICS.map(() => '---').join(' | ')} |`,
      ...aaSuites.map(suite => {
        const [entry] = noiseEntries([suite]);
        const t = entry && thresholdsOf([entry]);
        const empty = pooled(suite) ? 'no data' : 'not pooled';
        return `| ${labelOf(suite)} | ${SIGNIFICANCE_METRICS.map(([metric]) => (t ? `±${num(t[metric] * 100)}%` : empty)).join(' | ')} |`;
      }),
      '',
    );
  }
  const components = suites.filter(s => s.kind === 'component');
  if (components.length > 0) {
    lines.push(
      '## L1 component counts',
      '',
      "The domain on the kernel and one store in one JVM, no HTTP: each operation's store round trips (the node's background work over the measured phase included) and bytes allocated. Counts compare anywhere; the timings only indicate.",
      '',
      ...components
        .flatMap(componentTable)
        .filter(
          (line, index) =>
            index < 2 ||
            (!line.startsWith('| Suite') && !line.startsWith('| ---')),
        ),
      '',
    );
  }
  const comparisons = suites.filter(s => s.kind === 'sessions');
  if (comparisons.length > 0) {
    lines.push(
      '## The industry comparison',
      '',
      'What each server does for a command:',
      '',
      '| | Wow | Axon |',
      '| --- | --- | --- |',
      ...axonParity(recordedSpringBoot(comparisons)).map(
        ([what, wow, axon]) => `| ${what} | ${wow} | ${axon} |`,
      ),
      '',
    );
    for (const suite of comparisons) {
      lines.push(
        `### ${labelOf(suite)}`,
        '',
        SUITES[suite.name]?.answers ?? '',
        '',
        ...sessionTables(suite),
        '',
      );
    }
  }
  const capacities = suites.filter(s => s.kind === 'capacity');
  if (capacities.length > 0) {
    lines.push('## Sustainable rates (capacity guidance)', '');
    for (const suite of capacities) {
      lines.push(`### ${labelOf(suite)}`, '', ...capacityTable(suite), '');
    }
  }
  const clusters = suites.filter(s => s.kind === 'cluster');
  if (clusters.length > 0) {
    lines.push('## E5 cluster: steady and hand-over', '');
    for (const suite of clusters) {
      lines.push(`### ${labelOf(suite)}`, '', ...clusterTable(suite), '');
    }
  }
  lines.push(
    '## Runners',
    '',
    '| Suite | CPU | Cores | Memory | JDK | CPU layout | JDBC pool |',
    '| --- | --- | --- | --- | --- | --- | --- |',
  );
  // A suite of parts (mergeParts): a runner a sweep.
  for (const suite of suites) {
    for (const { label, runner, cpus } of suite.parts ?? [
      { runner: suite.runner, cpus: suite.cpus },
    ]) {
      lines.push(
        `| ${labelOf(suite)}${label ? ` ${label}` : ''} | ${runner?.cpu ?? '?'} | ${runner?.cores ?? '?'} | ${runner?.memoryGb ?? '?'} GB | ${runner?.jdk ?? '?'} | ${layoutOf(cpus)} | ${poolsText(suite)} |`,
      );
    }
  }
  lines.push(...curveSection(suites));
  const sampled = suites.filter(suite => saturationSamples(suite));
  if (sampled.length > 0) {
    lines.push(
      '',
      '## Saturation samples (closed loop)',
      '',
      "Closed-loop searches alone, several an arm in turn (ABBA), each from empty stores. The range runs from the lowest b over the highest a to the highest over the lowest; the A/A spread is the larger of the two arms' (their most over their least, less 1), and a range within it is level. A search at the ceiling of clients is a lower bound, so the range is marked: `≥` with one of b's, `≤` with one of a's, `~` with both. A search the load generator bound has no ratio.",
      '',
      ...samplesTable(sampled),
    );
  }
  lines.push(
    '',
    '## Saturation points (closed loop)',
    '',
    '| Suite | Arm | Saturation | Concurrency | Open-loop rate | Share of saturation |',
    '| --- | --- | --- | --- | --- | --- |',
  );
  for (const suite of suites.filter(s => s.kind === 'paired' && !s.curve)) {
    for (const arm of suite.arms) {
      const s = suite.saturation?.[arm.id] ?? {};
      lines.push(
        `| ${labelOf(suite)} | ${arm.id} | ${saturationText(s)} | ${s.concurrency ?? '-'} | ${num(suite.rates?.[arm.id])}/s | ${shareText(suite, arm.id)} |`,
      );
    }
  }
  const compared = suites.filter(
    s => s.kind === 'paired' && s.arms.length === 2,
  );
  if (compared.length > 0) {
    lines.push(
      '',
      '## Paired ratios',
      '',
      "`calibrated`: each arm at its own calibrated rate, so the throughput ratio is the ratio of the calibrations (an open loop's throughput is its offered rate) and CPU and latencies are at **unequal loads**. `equal rate`: both arms at the lower of the two calibrated rates; read the latency and cost ratios from these rows. A latency here is each run's whole-run percentile, from its whole histogram; the Significance section judges a typical second's instead.",
      '',
      `| Suite | b/a | Rounds | Saturation | ${RATIO_METRICS.map(([, label]) => label).join(' | ')} |`,
      `| --- | --- | --- | --- | ${RATIO_METRICS.map(() => '---').join(' | ')} |`,
    );
    for (const suite of compared) {
      const [a, b] = suite.arms.map(arm => arm.id);
      const sa = suite.saturation?.[a];
      const sb = suite.saturation?.[b];
      const saturation = saturationRatioBound(suite)
        ? GENERATOR_BOUND
        : sa?.throughput && sb?.throughput
          ? `${sb.capped || sa.capped ? '~' : ''}${ratio(sb.throughput / sa.throughput)}`
          : '-';
      for (const [mode, label] of [
        [CALIBRATED, 'calibrated (unequal load)'],
        [
          EQUAL,
          `equal rate${suite.equalRate ? ` ${num(suite.equalRate)}/s` : ''}`,
        ],
      ]) {
        const rows = pairs(suite, mode);
        if (rows.length === 0) continue;
        const bound = mode === CALIBRATED && calibratedGeneratorBound(suite);
        lines.push(
          `| ${labelOf(suite)} | ${b}/${a} | ${label} | ${saturation} | ` +
            `${RATIO_METRICS.map(([key]) => (bound ? GENERATOR_BOUND : ratioRange(range(rows.map(row => row.ratios[key]))))).join(' | ')} |`,
        );
      }
    }
  }
  const solo = suites.filter(s => s.kind === 'paired' && s.arms.length === 1);
  if (solo.length > 0) {
    lines.push(
      '',
      '## Reported on their own (V10 on PostgreSQL)',
      '',
      '| Suite | Runs | Throughput | p50 | p99 | p999 | Worst-second p99 | CPU ms/op | Alloc/op |',
      '| --- | --- | --- | --- | --- | --- | --- | --- | --- |',
    );
    for (const suite of solo) {
      const runs = suite.runs
        .filter(run => run.status === 'ok')
        .map(run => run.metrics);
      const cell = (key, format) => {
        const r = range(runs.map(m => m[key]));
        return r
          ? `${format(r.median)} (${format(r.min)}–${format(r.max)})`
          : '-';
      };
      lines.push(
        `| ${labelOf(suite)} | ${runs.length} | ${cell('throughput', v => `${num(v)}/s`)} | ${cell('p50', ms)} | ${cell('p99', ms)} | ` +
          `${cell('p999', ms)} | ${cell('worstSecondP99', ms)} | ${cell('cpuMsPerOp', v => num(v, 2))} | ${cell('allocatedBytesPerOp', bytes)} |`,
      );
    }
  }
  const diag = suites.find(s => s.name === 'e3-mongo-diag');
  if (diag) {
    const armOf = new Map(diag.arms.map(arm => [arm.id, arm]));
    lines.push(
      '',
      '## E3 on MongoDB: diagnostics',
      '',
      SUITES['e3-mongo-diag'].answers,
      '',
      '| Run | Arm | Properties | Rate | Throughput | Failed | p50 | p95 | p99 | p999 | Worst-second p99 | MongoDB CPU | Kafka CPU | Server CPU |',
      '| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |',
    );
    for (const run of diag.runs) {
      const arm = armOf.get(run.arm) ?? {};
      const m = run.metrics;
      lines.push(
        run.status === 'ok'
          ? `| ${run.name} | ${arm.id} | ${propsText(arm.props)} | ${num(run.rate)}/s | ${num(m.throughput)}/s | ${m.failed} | ${ms(m.p50)} | ${ms(m.p95)} | ` +
              `${ms(m.p99)} | ${ms(m.p999)} | ${ms(m.worstSecondP99)} | ${num(m.containers.mongo, 0)}% | ${num(m.containers.kafka, 0)}% | ${num(m.serverCores, 2)} cores |`
          : `| ${run.name} | ${arm.id} | ${propsText(arm.props)} | ${num(run.rate)}/s | **${run.status}** | | | | | | | | | |`,
      );
    }
  }
  const cliffs = suites.filter(s => s.kind === 'steps');
  if (cliffs.length > 0) {
    lines.push(
      '',
      '## E3 cliff steps',
      '',
      'Fixed open-loop steps, a minute each on fresh containers. "Kept up": at most 1% failed and at least 97% of the rate completed. V10 signals count from the server start (seeding included): `tailRead` reasons other than `start` mean the tails fell back to the store, `refused wow.command.busy` that the node shed load.',
    );
    for (const suite of cliffs)
      lines.push('', `### ${labelOf(suite)}`, '', ...cliffTable(suite));
  }
  const failed = suites.filter(s => s.failures > 0);
  if (failed.length > 0) {
    lines.push(
      '',
      `**Failed steps:** ${failed.map(s => `${s.name} (${s.failures})`).join(', ')}.`,
    );
  }
  lines.push(
    '',
    '---',
    '',
    ...suites.map(suite => renderSuite(suite).replace(/^## /m, '### ')),
  );
  return `${lines.join('\n')}\n`;
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const command = process.argv[2];
  const env = process.env;
  const output = pairsToWrite => {
    const text = Object.entries(pairsToWrite)
      .map(([key, value]) => `${key}=${value}`)
      .join('\n');
    console.log(text);
    if (env.GITHUB_OUTPUT) appendFileSync(env.GITHUB_OUTPUT, `${text}\n`);
  };
  const settingsOf = () => {
    const config =
      env.CONFIG && existsSync(env.CONFIG) ? readJson(env.CONFIG) : undefined;
    if (config && env.EVENT === 'push')
      console.log(`bench-run.json: ${JSON.stringify(config)}`);
    return runSettings({
      event: env.EVENT,
      config,
      inputs: {
        tier: env.TIER,
        suites: env.SUITES,
        dataset: env.DATASET,
        aa: env.AA,
        profile: env.PROFILE,
        warm_up: env.WARM_UP,
        measure: env.MEASURE,
        repeats: env.REPEATS,
        fraction: env.FRACTION,
        p99_limit_ms: env.P99_LIMIT_MS,
        base_ref: env.BASE_REF,
        properties: env.PROPERTIES,
      },
    });
  };
  try {
    if (command === 'plan') {
      // The settings, checked, and which commits the suites need resolved.
      const settings = settingsOf();
      const inputs = resolveInputs({
        tier: settings.tier,
        suites: settings.suites,
        dataset: settings.dataset,
        aa: settings.aa,
        profile: settings.profile,
        warmUp: settings.warm_up,
        measure: settings.measure,
        repeats: settings.repeats,
        fraction: settings.fraction,
        p99LimitMs: settings.p99_limit_ms,
        properties: settings.properties,
      });
      const groups = new Set(inputs.suites.map(name => SUITES[name].group));
      output({
        suites: JSON.stringify(inputs.suites),
        'warm-up': inputs.warmUp,
        measure: inputs.measure,
        repeats: inputs.repeats,
        fraction: inputs.fraction,
        'p99-limit-ms': inputs.p99LimitMs,
        tier: inputs.tier,
        datasets: JSON.stringify(inputs.datasets),
        aa: inputs.aa,
        profile: inputs.profile,
        properties: inputs.properties ? JSON.stringify(inputs.properties) : '',
        'base-ref': settings.base_ref,
        // The component suites take a baseline when there is one, and run the head alone otherwise.
        'needs-base':
          ((groups.has('ab') || groups.has('component')) && !inputs.aa) ||
          inputs.suites.some(usesBase),
      });
    } else if (command === 'matrix') {
      const plan = planMatrix({
        suites: JSON.parse(env.SUITES_JSON),
        datasets: JSON.parse(env.DATASETS_JSON ?? '["100k"]'),
        aa: env.AA === 'true',
        headSha: env.HEAD_SHA,
        baseSha: env.BASE_SHA,
      });
      for (const skipped of plan.skipped)
        console.log(`::warning::Skipped ${skipped}`);
      if (plan.suites.length === 0) throw new Error('No suite can run.');
      output({
        suites: JSON.stringify(plan.suites),
        jobs: JSON.stringify(plan.jobs),
        builds: JSON.stringify(plan.builds),
        skipped: JSON.stringify(plan.skipped),
      });
    } else if (command === 'suite') {
      const job = parseJob(process.argv[3]);
      const inputs = resolveInputs({
        suites: job.suite,
        dataset: job.dataset,
        aa: env.AA,
        profile: env.PROFILE,
        warmUp: env.WARM_UP,
        measure: env.MEASURE,
        repeats: env.REPEATS,
        fraction: env.FRACTION,
        p99LimitMs: env.P99_LIMIT_MS,
        properties: env.PROPERTIES,
        // From the run file in the harness's tree (DEFAULTS.mode), so bench.yml passes nothing new.
        mode: runFileMode(join(dirname(env.BENCH), '../../..')),
      });
      // A suite with an Axon arm builds the Axon server from the measured head, the harness's repository.
      const axon = SUITES[inputs.suites[0]].arms?.some(
        arm => arm.install === 'axon',
      )
        ? env.INSTALL_AXON || axonInstall(join(dirname(env.BENCH), '../../..'))
        : undefined;
      const suite = runSuite(inputs.suites[0], {
        benchPath: env.BENCH,
        out: env.OUT,
        ...inputs,
        dataset: job.dataset,
        part: job.part,
        cpus: { total: Number(env.CPUS) || undefined },
        installs: Object.fromEntries(
          [
            ['head', env.INSTALL_HEAD],
            ['base', env.INSTALL_BASE],
            ['axon', axon],
          ].filter(([, dir]) => dir),
        ),
        refs: {
          headRef: env.HEAD_REF,
          headSha: env.HEAD_SHA,
          baseRef: env.BASE_REF,
          baseSha: env.BASE_SHA,
          harness: env.HARNESS,
          tier: env.TIER,
        },
      });
      process.exitCode = suite.failures > 0 ? 1 : 0;
    } else if (command === 'report') {
      const suites = readSuites(process.argv[3]);
      const committed =
        env.NOISE && existsSync(env.NOISE) ? readJson(env.NOISE) : {};
      // This run's A/A draws: they widen what it judges its paired suites against, never narrow it.
      const entries = noiseEntries(suites, {
        run: env.GITHUB_RUN_ID,
        attempt: env.GITHUB_RUN_ATTEMPT,
      });
      const meta = {
        ...(suites[0]?.refs ?? {}),
        skipped: env.SKIPPED ? JSON.parse(env.SKIPPED) : [],
        noise: judgedAgainst(committed, entries),
      };
      const report = renderReport(suites, meta);
      const file = process.argv[4] ?? 'report.md';
      writeFileSync(file, report);
      if (entries.length > 0) {
        writeFileSync(
          join(dirname(file), 'noise-history-entries.json'),
          `${JSON.stringify(entries, null, 2)}\n`,
        );
      }
      if (env.GITHUB_STEP_SUMMARY)
        appendFileSync(env.GITHUB_STEP_SUMMARY, report);
    } else {
      throw new Error(
        `usage: bench.mjs plan | matrix | suite <name> | report <dir> [report.md]`,
      );
    }
  } catch (error) {
    console.log(`::error::${error.message}`);
    process.exitCode = 1;
  }
}
