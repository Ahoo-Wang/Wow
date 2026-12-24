/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import {
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import {
  ACTIVE_ENVIRONMENT,
  GCP_CPU,
  M5MAX,
  NOT_RECORDED,
  REPORTS,
  REPORTS_DIR,
  REPORT_SETS,
  SCHEMA,
  axonComparison,
  cpuPerCommand,
  haReport,
  headlineOf,
  idleReport,
  jdkOf,
  m5maxCapacity,
  m5maxSnapshot,
  readEnvironmentMetadata,
  reportSet,
  reportsIn,
  storeCountersPerCommand,
  windowVerdicts,
  recovery,
  reportModes,
  REHEARSAL_IMAGE,
  writeHeadlines,
} from './bench-headline.mjs';

const ROOT = process.cwd();

/** A root with `files` (path under the reports' directory to content) written, for a reader to read. */
function rootWith(files) {
  const root = mkdtempSync(join(tmpdir(), 'bench-headline-'));
  for (const [path, content] of Object.entries(files)) {
    const file = join(root, REPORTS_DIR, path);
    mkdirSync(join(file, '..'), { recursive: true });
    writeFileSync(
      file,
      typeof content === 'string' ? content : JSON.stringify(content),
    );
  }
  return root;
}

test("the M5 Max snapshot's sweeps are summarize.py's, each step kept, an attempt set aside left out", () => {
  const root = rootWith({
    'm5max-snapshot/environment.txt':
      'machine: Mac17,14\ncommit: d9b0781205aa5749bf7e3941dfcbb622c2eaac36\njdk: OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS)\n',
    'm5max-snapshot/summary.json': {
      measurements: {
        '1-S-postgres/e1-sweep': {
          kind: 'sweep',
          scenario: 'E1',
          keys: 'uniform',
          nodes: 1,
          backend: 'postgres',
          peak: {
            throughput: 37713.6,
            clients: 4096,
            lowerBound: true,
            single: false,
          },
          sustainable: {
            throughput: 23030.13,
            clients: 1024,
            p50Ms: 20.1,
            p99Ms: 74.8,
          },
          steps: [
            {
              clients: 8192,
              throughput: 21273,
              p50Ms: 9,
              p99Ms: 900,
              failedShare: 0.04,
              errors: { 'http-429-wow.command.busy': 26600 },
            },
          ],
          disturbed: [],
          void: [],
          setAside: false,
        },
        '1-S-postgres.void-1/e1-sweep': {
          kind: 'sweep',
          backend: 'postgres',
          setAside: true,
        },
      },
    },
  });
  const figures = m5maxSnapshot(root, 'm5max-snapshot');
  assert.equal(figures.length, 1);
  assert.equal(figures[0].id, 'sweep.postgres.1.e1-sweep');
  assert.equal(figures[0].lowerBound, true);
  assert.equal(figures[0].sustainable.value, 23030.1);
  assert.deepEqual(figures[0].steps[0], {
    clients: 8192,
    value: 21273,
    p50Ms: 9,
    p99Ms: 900,
    failedShare: 0.04,
    refused: 26600,
  });
  assert.equal(figures[0].commit, 'd9b0781205');
  assert.equal(figures[0].cpu, M5MAX);
  assert.equal(figures[0].jdk, '25.0.5+8');
});

test("the M5 Max snapshot's build is its server's, another commit's when the harness ran on a newer checkout", () => {
  const sweep = {
    kind: 'sweep',
    scenario: 'E1',
    keys: 'uniform',
    nodes: 1,
    backend: 'mongo',
    peak: { throughput: 28406.1, clients: 4096, lowerBound: true },
    sustainable: null,
    steps: [],
    disturbed: [],
    void: [],
  };
  const root = rootWith({
    'm5max-snapshot/environment.txt':
      'commit: 505f3948f32dcf39a8498957a61ff3ed6282a8c9\n' +
      'server build: d64fb61ad0aed5bdc21811d9956df5b8b9ebd131 (<checkout>/test/benchmarks/results/e2e/installs/d64fb61ad0/benchmark-server)\n' +
      'load generator build: 505f3948f32dcf39a8498957a61ff3ed6282a8c9\n' +
      'jdk: OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS)\n',
    'm5max-snapshot/summary.json': {
      measurements: { '1-S-mongo/e1-sweep': sweep },
    },
  });
  assert.equal(m5maxSnapshot(root, 'm5max-snapshot')[0].commit, 'd64fb61ad0');
});

test("the recovery report's arms are summarize.py's, each with its own build, machine and JDK", () => {
  const round = (lost, back, first, last) => ({
    round: 1,
    lost,
    back,
    firstBackMs: first,
    lastBackMs: last,
  });
  const root = rootWith({
    'm5max-recovery/summary.json': {
      lostLeases: {
        base: {
          commit: '7f46c8dfb4',
          changed: false,
          jdk: '25.0.5+8',
          rounds: [round(64, 16, 47600, null), round(64, 28, 47200, null)],
        },
        fix: {
          commit: '93f53932fa',
          changed: false,
          jdk: '25.0.5+8',
          rounds: [round(64, 64, 2400, 2400), round(64, 64, 2600, 3500)],
        },
      },
      handover: {
        'mongo-main': {
          commit: 'e3a4e937aa',
          changed: true,
          jdk: '25.0.5+8',
          rounds: [
            { round: 1, sent: 5250, failedWaits: 15, p99Ms: 5636.1 },
            { round: 2, sent: 5250, failedWaits: 2, p99Ms: 2867.2 },
          ],
        },
      },
      rehearsal: {
        'bound-2': {
          run: '44137290807',
          fix: 'f33284fa69',
          commit: '0853cbf27b',
          maxCatchUps: 2,
          jobs: {
            kind: {
              sent: 6000,
              failed: 0,
              p99Ms: 3929,
              maxMs: 4614,
              worstSecondP99Ms: 4614,
              catchUpMs: { 'example-service': 59409 },
              jdk: '25.0.5',
            },
          },
        },
      },
      firstStart: {
        'patch-1.patch': {
          pair: 'patch-1',
          arm: 'patch',
          code: '0249db185b',
          commit: '6781a666aa',
          maxCatchUps: 2,
          dir: '44203434241',
          run: '44203434241',
          attempt: 1,
          jobs: {
            runner: {
              sent: 6000,
              failed: 0,
              p99Ms: 2413,
              worstSecondP99Ms: 3278,
              catchUpMs: { 'example-service': 49524 },
              jdk: '25.0.5',
            },
          },
        },
      },
    },
  });
  const figures = Object.fromEntries(
    recovery(root, 'm5max-recovery').map(f => [f.id, f]),
  );
  assert.deepEqual(Object.keys(figures), [
    'lost-leases.base',
    'lost-leases.fix',
    'handover.mongo.main',
    'rehearsal.bound-2.kind',
    'first-start.patch-1.patch.runner',
  ]);
  // A base whose partitions were not all back by the round's end has no last time: never the last one it saw.
  assert.equal(figures['lost-leases.base'].lastBackSeconds, null);
  assert.deepEqual(figures['lost-leases.base'].firstBackSeconds, [47.2, 47.6]);
  assert.deepEqual(figures['lost-leases.base'].backAtEnd, [16, 28]);
  assert.deepEqual(figures['lost-leases.fix'].lastBackSeconds, [2.4, 3.5]);
  assert.equal(figures['lost-leases.fix'].environment, 'm5max');
  assert.equal(figures['lost-leases.fix'].cpu, M5MAX);
  assert.deepEqual(figures['handover.mongo.main'].failedWaits, [15, 2]);
  assert.deepEqual(figures['handover.mongo.main'].p99Ms, [2867, 5636]);
  assert.equal(figures['handover.mongo.main'].changed, true);
  const kind = figures['rehearsal.bound-2.kind'];
  assert.equal(kind.environment, 'actions');
  assert.equal(kind.cpu, `${REHEARSAL_IMAGE}, CPU model ${NOT_RECORDED}`);
  assert.equal(kind.jdk, '25.0.5');
  assert.equal(kind.catchUpSeconds, 59.4);
  assert.equal(kind.run, '44137290807');
  // A first-start arm names the code it measured, and apart the commit its run built: that code and the rehearsal's
  // instrumentation.
  const patch = figures['first-start.patch-1.patch.runner'];
  assert.equal(patch.commit, '0249db185b');
  assert.equal(patch.built, '6781a666aa');
  assert.equal(patch.catchUpSeconds, 49.5);
  assert.equal(patch.environment, 'actions');
  assert.equal(patch.source, 'm5max-recovery/first-start/44203434241/runner');
});

test('a JDK is the version its run records, never an assumed one', () => {
  assert.equal(jdkOf('Eclipse Adoptium 25.0.5+8-LTS'), '25.0.5+8');
  assert.equal(jdkOf('Eclipse Adoptium 25.0.5.1+2-LTS'), '25.0.5.1+2');
  assert.equal(
    jdkOf(
      'OpenJDK Runtime Environment Temurin-21.0.9+10 (build 21.0.9+10-LTS)',
    ),
    '21.0.9+10',
  );
  assert.equal(jdkOf('openjdk 25'), '25');
  assert.equal(jdkOf(undefined), NOT_RECORDED);
  assert.equal(jdkOf('unknown'), NOT_RECORDED);
});

test("an Axon comparison is Wow's range over Axon's with the A/A spread's verdict, and not comparable when a store was wrong", () => {
  const sweep = (arm, round, throughput) => ({
    name: `${round}-${arm}-e1-sweep`,
    arm,
    label: 'E1',
    status: 'ok',
    peak: { throughput, concurrency: 1024 },
    sustainable: { throughput: throughput / 2, concurrency: 64, p99: 100 },
  });
  const suite = correct => ({
    kind: 'sessions',
    distribution: 'uniform',
    arms: [{ id: 'wow' }, { id: 'axon' }],
    refs: { headSha: 'cc11b16aa893b58f3a450c9ba62eadde16741e45' },
    runner: { cpu: 'unknown' },
    sweeps: [
      sweep('wow', 1, 4000),
      sweep('wow', 2, 4100),
      sweep('axon', 1, 1000),
      sweep('axon', 2, 1010),
    ],
    sessions: [
      {
        name: '1-wow',
        arm: 'wow',
        status: 'ok',
        correctness: { comparable: correct },
        startup: [{ readyMs: 1800, rssKb: 471632 }],
        store: {
          tables: [
            { kind: 'events', totalBytes: 615000 },
            { kind: 'snapshots', totalBytes: 50200 },
          ],
          events: { Deposited: 1000 },
          snapshots: 100,
        },
      },
    ],
  });
  const root = rootWith({
    'm5max-axon/m5max-axon-peak-e1/suite.json': suite(true),
    'm5max-axon/m5max-axon-contention-e1-zipf/suite.json': suite(false),
    'm5max-axon/m5max-axon-peak-e1/1-wow-e1-sweep/install.txt': `server=commit=${'1e79800e1f'.padEnd(40, '0')} dirty=no\nload=commit=${'d'.repeat(40)} dirty=no\n`,
  });
  const figures = axonComparison(root, 'm5max-axon');
  const peak = figures.find(f => f.id === 'axon.m5max-axon-peak-e1.e1.peak');
  assert.equal(peak.lo, 3.96);
  assert.equal(peak.hi, 4.1);
  assert.equal(peak.verdict, 'wow higher');
  assert.equal(peak.comparable, true);
  assert.equal(peak.cpu, M5MAX);
  // The build is the Wow server's stamp, not the suite's head (the harness's checkout); without a stamp, the head.
  assert.equal(peak.commit, '1e79800e1f');
  assert.equal(peak.harness, 'cc11b16aa8');
  const zipf = figures.find(
    f => f.id === 'axon.m5max-axon-contention-e1-zipf.e1.peak',
  );
  assert.equal(zipf.comparable, false);
  assert.equal(zipf.commit, 'cc11b16aa8');
  assert.equal(zipf.harness, undefined);
  const footprint = figures.find(
    f => f.id === 'footprint.m5max-axon-peak-e1.wow',
  );
  assert.deepEqual(footprint.bytesPerEvent, [615, 615]);
  assert.deepEqual(footprint.bytesPerSnapshot, [502, 502]);
  assert.deepEqual(footprint.readyMs, [1800, 1800]);
  assert.deepEqual(footprint.rssMbAtReady, [461, 461]);
});

test('each run a report is said to come from is one its report names', () => {
  const present = reportsIn(ROOT);
  assert.ok(present.length > 0);
  for (const report of present) {
    const { runs = {} } = REPORTS[report];
    const text = readFileSync(join(ROOT, REPORTS_DIR, `${report}.md`), 'utf8');
    for (const run of Object.values(runs)) {
      assert.ok(text.includes(run), `${report}.md names no run ${run}`);
    }
  }
});

test("every headline.json in the tree is what its report's data gives", () => {
  assert.deepEqual(writeHeadlines(ROOT, { check: true }), []);
  const present = reportsIn(ROOT);
  const expected = REPORT_SETS[ACTIVE_ENVIRONMENT];
  assert.ok(present.length > 0);
  for (const report of present) {
    assert.ok(
      expected.includes(report),
      `${report} is not in REPORT_SETS[${ACTIVE_ENVIRONMENT}]`,
    );
  }
  for (const core of [
    'gcp-snapshot',
    'gcp-axon',
    'gcp-capacity',
    'gcp-recovery',
    'gcp-idle',
    'gcp-ha',
  ]) {
    assert.ok(present.includes(core), `missing committed core report ${core}`);
  }
  for (const report of present) {
    const headline = headlineOf(ROOT, report);
    assert.equal(headline.schema, SCHEMA);
    for (const figure of headline.figures) {
      assert.ok(
        figure.commit && figure.cpu && figure.jdk && figure.source,
        `${report}: ${figure.id} lacks its provenance`,
      );
    }
  }
});

test('a headline names its report’s measurement mode, diagnostic for data from before the modes, and refuses a mix by name (#8669)', () => {
  const root = mkdtempSync(join(tmpdir(), 'headline-modes-'));
  const report = join(root, REPORTS_DIR, 'm5max-snapshot');
  mkdirSync(join(report, 'a'), { recursive: true });
  writeFileSync(join(report, 'summary.json'), '{"measurements": {}}');
  assert.deepEqual(reportModes(root, 'm5max-snapshot'), ['diagnostic']);
  assert.equal(headlineOf(root, 'm5max-snapshot').mode, 'diagnostic');
  writeFileSync(
    join(report, 'summary.json'),
    '{"mode": "clean", "measurements": {}}',
  );
  assert.equal(headlineOf(root, 'm5max-snapshot').mode, 'clean');
  // A clean report's labelled diagnostic re-runs, in its top-level diagnostic/, are not its data.
  mkdirSync(join(report, 'diagnostic'), { recursive: true });
  writeFileSync(
    join(report, 'diagnostic', 'summary.json'),
    '{"mode": "diagnostic", "measurements": {}}',
  );
  assert.deepEqual(reportModes(root, 'm5max-snapshot'), ['clean']);
  // A diagnostic/ deeper down is the report's own data.
  mkdirSync(join(report, 'a', 'diagnostic'), { recursive: true });
  writeFileSync(
    join(report, 'a', 'diagnostic', 'summary.json'),
    '{"mode": "diagnostic", "measurements": {}}',
  );
  assert.deepEqual(reportModes(root, 'm5max-snapshot'), [
    'clean',
    'diagnostic',
  ]);
  rmSync(join(report, 'a', 'diagnostic'), { recursive: true });
  writeFileSync(join(report, 'a', 'suite.json'), '{"name": "x"}');
  assert.throws(
    () => headlineOf(root, 'm5max-snapshot'),
    /^Error: m5max-snapshot mixes measurement modes \(clean, diagnostic\): a report's figures are of one mode$/,
  );
});

test("the M5 Max sizing report's figures carry their window's verdict, every cost reading kept, a trial left out", () => {
  const root = mkdtempSync(join(tmpdir(), 'headline-capacity-'));
  const base = join(root, REPORTS_DIR, 'm5max-capacity');
  const item = (name, environment, window) => {
    mkdirSync(join(base, name), { recursive: true });
    writeFileSync(join(base, name, 'environment.txt'), environment);
    writeFileSync(join(base, name, 'window.md'), window);
  };
  const env =
    'commit: 1111111111aaaa\nserver build: 2222222222bbbb (<checkout>/x)\njdk: OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS)\n';
  const suite = (itemName, name, body) => {
    mkdirSync(join(base, itemName, name), { recursive: true });
    writeFileSync(
      join(base, itemName, name, 'suite.json'),
      JSON.stringify({ name, measurement: 'clean', ...body }),
    );
  };
  const metrics = {
    throughput: 1000,
    failed: 0,
    p50: 1.5,
    p99: 4.25,
    serverCores: 0.5,
    containers: { postgres: 25, kafka: 10 },
    cpuMsPerOp: 0.85,
  };
  const pg = [{ backend: 'postgres' }];
  item(
    'cost',
    env,
    '| m5max-capacity-cost-pg/d1-head-e1-1000 | 1 | 2 | 0 | 0 | 0 | none | ok |\n| m5max-capacity-cost-pg/d2-head-e1-3000 | 1 | 2 | 0 | 0 | 0 | 69792 | other JVMs ran (pids 69792) |\n',
  );
  suite('cost', 'm5max-capacity-cost-pg', {
    kind: 'fixed',
    arms: pg,
    runs: [
      {
        name: 'd1-head-e1-1000',
        scenario: 'E1',
        rate: 1000,
        status: 'ok',
        metrics,
      },
      {
        name: 'd2-head-e1-3000',
        scenario: 'E1',
        rate: 3000,
        status: 'ok',
        metrics,
      },
    ],
  });
  mkdirSync(join(base, 'cost', 'm5max-capacity-cost-pg', 'd1-head-e1-1000'));
  writeFileSync(
    join(
      base,
      'cost',
      'm5max-capacity-cost-pg',
      'd1-head-e1-1000',
      'result.json',
    ),
    JSON.stringify({
      results: { ok: 40000 },
      resources: {
        stores: {
          postgres: { delta: { xact_commit: 48000, wal_bytes: 50000000 } },
        },
      },
    }),
  );
  suite('cost', 'm5max-capacity-cost-pg-e2-trial', {
    kind: 'fixed',
    arms: pg,
    runs: [
      {
        name: 'd1-head-e2-500',
        scenario: 'E2',
        rate: 500,
        status: 'ok',
        metrics,
      },
    ],
  });
  item(
    'cost-2',
    env,
    '| m5max-capacity-cost-pg/d1-head-e1-1000 | 1 | 2 | 0 | 0 | 0 | none | ok |\n',
  );
  suite('cost-2', 'm5max-capacity-cost-pg', {
    kind: 'fixed',
    arms: pg,
    runs: [
      {
        name: 'd1-head-e1-1000',
        scenario: 'E1',
        rate: 1000,
        status: 'ok',
        metrics: { ...metrics, failed: 3 },
      },
    ],
  });
  item(
    'sustainable',
    env,
    '| m5max-capacity-sustainable-pg/e4-state-probe4 | 1 | 2 | 0 | 0 | 0 | none | ok |\n',
  );
  suite('sustainable', 'm5max-capacity-sustainable-pg', {
    kind: 'capacity',
    arms: pg,
    capacity: {
      'E4-state': {
        saturation: 50000,
        rate: 35000.4,
        run: 'e4-state-probe4',
        p50: 3,
        p99: 90,
        cpuMsPerOp: 0.2,
        upper: 36000,
      },
    },
  });

  const figures = m5maxCapacity(root, 'm5max-capacity');
  const cost = figures.find(f => f.id === 'cost.postgres.e1.1000');
  assert.equal(cost.commit, '2222222222');
  assert.equal(cost.jdk, '25.0.5+8');
  assert.deepEqual(
    cost.readings.map(r => [r.reading, r.verdict, r.failed]),
    [
      ['cost', 'ok', 0],
      ['cost-2', 'ok', 3],
    ],
  );
  // CPU per command by who used it, and the store's counters per command from the run's own result.json.
  assert.deepEqual(
    [
      cost.readings[0].nodeMs,
      cost.readings[0].storeMs,
      cost.readings[0].kafkaMs,
      cost.readings[0].cpuMsPerOp,
    ],
    [0.5, 0.25, 0.1, 0.85],
  );
  assert.deepEqual(
    [cost.readings[0].commits, cost.readings[0].walBytes],
    [1.2, 1250],
  );
  assert.equal(
    figures.find(f => f.id === 'cost.postgres.e1.3000').readings[0].verdict,
    'other JVMs ran (pids 69792)',
  );
  assert.ok(!figures.some(f => f.scenario === 'E2'), 'a trial is left out');
  const bisection = figures.find(f => f.id === 'bisection.postgres.e4-state');
  assert.deepEqual(
    [bisection.kind, bisection.value, bisection.verdict, bisection.source],
    [
      'bisection',
      35000.4,
      'ok',
      'm5max-capacity/sustainable/m5max-capacity-sustainable-pg/e4-state-probe4',
    ],
  );
  rmSync(root, { recursive: true, force: true });
});

test("a window's verdicts are read by measurement, and the store's counters per command by store", () => {
  const dir = mkdtempSync(join(tmpdir(), 'headline-window-'));
  writeFileSync(
    join(dir, 'window.md'),
    '# x\n\n| Measurement | From | Verdict |\n| --- | ---: | --- |\n| s/r1 | 1 | ok |\n| s/r2 | 2 | disturbed |\n',
  );
  assert.deepEqual(windowVerdicts(join(dir, 'window.md')), {
    's/r1': 'ok',
    's/r2': 'disturbed',
  });
  assert.deepEqual(windowVerdicts(join(dir, 'none.md')), {});
  const mongo = {
    results: { ok: 100 },
    resources: { stores: { mongo: { delta: { transactions_committed: 50 } } } },
  };
  assert.deepEqual(storeCountersPerCommand(mongo, 'mongo'), {
    commits: 0.5,
    walBytes: null,
  });
  // Read from 5 s before its 20 s phase: 125 commands' transactions.
  assert.equal(
    storeCountersPerCommand(
      {
        load: { measureSeconds: 20 },
        results: { ok: 100 },
        resources: {
          stores: {
            mongo: {
              fromSecond: -5,
              toSecond: 20.4,
              delta: { transactions_committed: 50 },
            },
          },
        },
      },
      'mongo',
    ).commits,
    0.4,
  );
  assert.deepEqual(
    storeCountersPerCommand({ results: { ok: 0 } }, 'postgres'),
    {},
  );
  rmSync(dir, { recursive: true, force: true });
});

test('GCP report descriptors and report-set helpers default to gcp while supporting m5max and gcp report sets', () => {
  assert.equal(ACTIVE_ENVIRONMENT, 'gcp');
  assert.deepEqual(reportSet('m5max'), [
    'm5max-snapshot',
    'm5max-axon',
    'm5max-capacity',
    'm5max-recovery',
  ]);
  assert.deepEqual(reportSet('gcp'), [
    'gcp-snapshot',
    'gcp-axon',
    'gcp-capacity',
    'gcp-recovery',
    'gcp-idle',
    'gcp-ha',
  ]);
  assert.throws(() => reportSet('unknown'), /unknown report environment/);
});

test('gcp-snapshot reads multi-VM metadata, sweeps (1-node and 3-node), and 1->2->3-node scaling with mode purity', () => {
  const sweep = (backend, nodes, scenario, peak, sustain) => ({
    kind: 'sweep',
    scenario,
    keys: 'uniform',
    nodes,
    backend,
    pool: backend === 'postgres' ? 10 : undefined,
    peak: { throughput: peak, clients: 2048, lowerBound: false, single: false },
    sustainable: { throughput: sustain, clients: 512, p50Ms: 8.2, p99Ms: 42.5 },
    steps: [
      {
        clients: 512,
        throughput: sustain,
        p50Ms: 8.2,
        p99Ms: 42.5,
        failedShare: 0,
      },
    ],
    disturbed: [],
    void: [],
  });
  const root = rootWith({
    'gcp-snapshot/environment.txt':
      'commit: a1b2c3d4e5000000000000000000000000000000\n' +
      'cpu: Intel(R) Xeon(R) Platinum 8481C\n' +
      'jdk: OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS)\n' +
      'topology: multi-vm\n' +
      'zone: us-central1-c\n' +
      'vpcRttMs: 0.23\n' +
      'storage: Local NVMe SSD (RAID-0, 2x375 GiB)\n' +
      'pool: 10\n',
    'gcp-snapshot/environment.json': {
      machines: {
        load: 'c3-highcpu-22',
        app: 'c3-standard-8',
        store: 'c3-standard-8-lssd',
        bus: 'c3-standard-8-lssd',
      },
      durability: {
        postgres: 'synchronous_commit=on',
        mongo: 'w:majority, j:true',
        kafka: 'acks=all',
      },
      replicaTopology: '1-node store + 1-broker KRaft Kafka',
    },
    'gcp-snapshot/summary.json': {
      mode: 'clean',
      measurements: {
        '1-S-postgres/e1-sweep': sweep('postgres', 1, 'E1', 31200.4, 24800.1),
        '3-N-postgres/e1-sweep': sweep('postgres', 3, 'E1', 54100.8, 45200.3),
        't2-scale-postgres/1-node-e1': {
          kind: 'scaling',
          backend: 'postgres',
          nodes: 1,
          scenario: 'E1',
          keys: 'uniform',
          storeMachine: 'c3-standard-22-lssd',
          pool: 32,
          peak: { throughput: 24000, clients: 1024 },
          sustainable: {
            throughput: 21000,
            clients: 512,
            p50Ms: 9.1,
            p99Ms: 38.4,
          },
          speedup: 1.0,
        },
        't2-scale-postgres/2-node-e1': {
          kind: 'scaling',
          backend: 'postgres',
          nodes: 2,
          scenario: 'E1',
          keys: 'uniform',
          storeMachine: 'c3-standard-22-lssd',
          pool: 32,
          peak: { throughput: 44400, clients: 2048 },
          sustainable: {
            throughput: 39100,
            clients: 1024,
            p50Ms: 11.4,
            p99Ms: 55.2,
          },
          speedup: 1.85,
        },
        't2-scale-postgres/3-node-e1': {
          kind: 'scaling',
          backend: 'postgres',
          nodes: 3,
          scenario: 'E1',
          keys: 'uniform',
          storeMachine: 'c3-standard-22-lssd',
          pool: 32,
          peak: { throughput: 61200, clients: 4096 },
          sustainable: {
            throughput: 53800,
            clients: 2048,
            p50Ms: 14.0,
            p99Ms: 74.1,
          },
          speedup: 2.55,
        },
      },
      scaleOut: {
        metadata: {
          zone: 'us-central1-c (collocated single-zone VPC)',
          machines: {
            load: 'n2-highcpu-64',
            app: '4/6/8×c3-standard-8',
            store: 'c3-standard-44-lssd (44 vCPU, 176 GiB)',
            bus: 'c3-standard-8-lssd',
          },
          vpcRttMs: 0.2,
          storage: 'Local NVMe SSD (RAID-0, 8×375 GiB)',
          pool: 32,
        },
        '8-node-e1-pa': {
          kind: 'scaleout',
          backend: 'postgres',
          nodes: 8,
          scenario: 'E1',
          keys: 'uniform',
          routing: 'partition-aware',
          commit: '826f205a09',
          peak: {
            throughput: 225249.7,
            clients: 8192,
            p50Ms: 35.071,
            p99Ms: 72.703,
          },
          peakLe1Pct: {
            throughput: 225420.1,
            clients: 16384,
            p50Ms: 61.951,
            p99Ms: 294.911,
            failedShare: 0.0052,
          },
          sustainable: {
            throughput: 225249.7,
            clients: 8192,
            p50Ms: 35.071,
            p99Ms: 72.703,
          },
          speedup: 4.48,
        },
        '8-node-e1-open-150k': {
          kind: 'scaleout-open',
          backend: 'postgres',
          nodes: 8,
          scenario: 'E1',
          keys: 'uniform',
          routing: 'partition-aware',
          commit: '826f205a09',
          targetRate: 150000,
          achieved: 147981.2,
          ok: 6659153,
          failed: 90847,
          errorPercent: 1.35,
          p50Ms: 14.719,
          p95Ms: 57.599,
          p99Ms: 184.319,
          medianSecP50Ms: 13.823,
          medianSecP99Ms: 60.927,
          secsLe100Ms: 38,
          totalSecs: 45,
          maxSendLagMs: 101.678,
        },
      },
    },
    // Top-level diagnostic/ re-runs do not contaminate clean mode purity.
    'gcp-snapshot/diagnostic/summary.json': {
      mode: 'diagnostic',
      measurements: {},
    },
  });
  try {
    assert.deepEqual(reportsIn(root, { environment: 'gcp' }), ['gcp-snapshot']);
    const headline = headlineOf(root, 'gcp-snapshot');
    assert.equal(headline.schema, SCHEMA);
    assert.equal(headline.environment, 'gcp');
    assert.equal(headline.mode, 'clean');
    assert.deepEqual(headline.metadata, {
      topology: 'multi-vm',
      zone: 'us-central1-c',
      vpcRttMs: 0.23,
      storage: 'Local NVMe SSD (RAID-0, 2x375 GiB)',
      pool: 10,
      machines: {
        load: 'c3-highcpu-22',
        app: 'c3-standard-8',
        store: 'c3-standard-8-lssd',
        bus: 'c3-standard-8-lssd',
      },
      durability: {
        postgres: 'synchronous_commit=on',
        mongo: 'w:majority, j:true',
        kafka: 'acks=all',
      },
      replicaTopology: '1-node store + 1-broker KRaft Kafka',
    });
    assert.equal(headline.figures.filter(f => f.kind === 'sweep').length, 2);
    assert.equal(headline.figures.filter(f => f.kind === 'scaling').length, 3);
    assert.equal(headline.figures.filter(f => f.kind === 'scaleout').length, 1);
    assert.equal(
      headline.figures.filter(f => f.kind === 'scaleout-open').length,
      1,
    );
    const scale3 = headline.figures.find(
      f => f.id === 'scaling.postgres.3.3-node-e1',
    );
    assert.equal(scale3.cpu, GCP_CPU);
    assert.equal(scale3.speedup, 2.55);
    assert.equal(scale3.storeMachine, 'c3-standard-22-lssd');
    assert.equal(scale3.pool, 32);
    const scaleOut8 = headline.figures.find(
      f => f.id === 'scaleout.postgres.8.8-node-e1-pa',
    );
    assert.equal(scaleOut8.value, 225249.7);
    assert.equal(scaleOut8.peakLe1Pct.value, 225420.1);
    assert.equal(scaleOut8.machines.load, 'n2-highcpu-64');
    assert.equal(scaleOut8.storage, 'Local NVMe SSD (RAID-0, 8×375 GiB)');
    const scaleOutOpen = headline.figures.find(
      f => f.id === 'scaleout.postgres.8.8-node-e1-open-150k',
    );
    assert.equal(scaleOutOpen.targetRate, 150000);
    assert.equal(scaleOutOpen.value, 147981.2);
    assert.equal(scaleOutOpen.maxSendLagMs, 101.7);
    // Mixing clean and diagnostic inside a non-diagnostic directory is refused.
    mkdirSync(join(root, REPORTS_DIR, 'gcp-snapshot', 'mixed'), {
      recursive: true,
    });
    writeFileSync(
      join(root, REPORTS_DIR, 'gcp-snapshot', 'mixed', 'suite.json'),
      JSON.stringify({ measurement: 'diagnostic' }),
    );
    assert.throws(
      () => headlineOf(root, 'gcp-snapshot'),
      /gcp-snapshot mixes measurement modes \(clean, diagnostic\)/,
    );
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('gcp-capacity reads Hyperdisk vs Local NVMe calibration pair and multi-VM metadata', () => {
  const env =
    'commit: b1c2d3e4f5000000000000000000000000000000\n' +
    'cpu: Intel(R) Xeon(R) Platinum 8481C\n' +
    'jdk: OpenJDK Runtime Environment Temurin-25.0.5+8 (build 25.0.5+8-LTS)\n';
  const run = (name, scenario, rate, p50, p99) => ({
    name,
    scenario,
    rate,
    status: 'ok',
    metrics: {
      throughput: rate,
      ok: rate * 60,
      failed: 0,
      p50,
      p99,
      serverCores: 1.2,
      containers: { postgres: 90, kafka: 30 },
      cpuMsPerOp: 0.48,
    },
  });
  const root = rootWith({
    'gcp-capacity/environment.json': {
      topology: 'multi-vm',
      vpcRttMs: 0.23,
      machines: {
        load: 'c3-highcpu-22',
        app: 'c3-standard-8',
        store: 'c3-standard-8-lssd',
      },
    },
    'gcp-capacity/hyperdisk/environment.txt': env,
    'gcp-capacity/hyperdisk/window.md':
      '| hyperdisk-pg-nvme/r1 | 1 | ok |\n| hyperdisk-pg-balanced/r1 | 1 | ok |\n',
    'gcp-capacity/hyperdisk/hyperdisk-pg-nvme/suite.json': {
      kind: 'hyperdisk',
      measurement: 'clean',
      storage: 'local-nvme',
      durability: 'synchronous_commit=on',
      pool: 10,
      arms: [{ backend: 'postgres' }],
      runs: [run('r1', 'E1', 5000, 1.8, 5.2)],
    },
    'gcp-capacity/hyperdisk/hyperdisk-pg-nvme/r1/result.json': {
      results: { ok: 300000 },
      resources: {
        stores: {
          postgres: { delta: { xact_commit: 360000, wal_bytes: 375000000 } },
        },
      },
    },
    'gcp-capacity/hyperdisk/hyperdisk-pg-balanced/suite.json': {
      kind: 'hyperdisk',
      measurement: 'clean',
      storage: 'hyperdisk-balanced',
      durability: 'synchronous_commit=on',
      pool: 10,
      arms: [{ backend: 'postgres' }],
      runs: [run('r1', 'E1', 5000, 3.4, 14.8)],
    },
  });
  try {
    const headline = headlineOf(root, 'gcp-capacity');
    assert.equal(headline.environment, 'gcp');
    assert.equal(headline.mode, 'clean');
    assert.equal(headline.metadata.vpcRttMs, 0.23);
    const nvme = headline.figures.find(
      f => f.id === 'hyperdisk.postgres.local-nvme.e1.5000',
    );
    const hd = headline.figures.find(
      f => f.id === 'hyperdisk.postgres.hyperdisk-balanced.e1.5000',
    );
    assert.ok(nvme && hd);
    assert.equal(nvme.cpu, GCP_CPU);
    assert.equal(nvme.walBytes, 1250);
    assert.equal(nvme.verdict, 'ok');
    assert.equal(hd.p99Ms, 14.8);
    assert.equal(hd.storage, 'hyperdisk-balanced');
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('gcp-ha, gcp-idle, gcp-recovery and gcp-axon produce valid wow-headline/1 figures', () => {
  const root = rootWith({
    'gcp-ha/environment.json': {
      topology: 'multi-vm',
      zone: 'us-central1-{a,b,c}',
      vpcRttMs: { singleZone: 0.23, crossZone: 0.78 },
    },
    'gcp-ha/summary.json': {
      mode: 'clean',
      commit: 'c1d2e3f4a5000000',
      jdk: '25.0.5+8',
      comparisons: {
        'bus/pg-kafka-1': {
          dimension: 'bus',
          backend: 'postgres',
          nodes: 3,
          scenario: 'E1',
          replicaTopology: '1-broker KRaft Kafka (RF=1)',
          durability: 'synchronous_commit=on, acks=all',
          peak: { throughput: 45200, clients: 2048 },
          sustainable: {
            throughput: 38100,
            clients: 1024,
            p50Ms: 12.1,
            p99Ms: 54.3,
          },
        },
        'bus/pg-kafka-3': {
          dimension: 'bus',
          backend: 'postgres',
          nodes: 3,
          scenario: 'E1',
          replicaTopology: '3-broker KRaft Kafka (RF=3, min.ISR=2)',
          durability: 'synchronous_commit=on, acks=all',
          peak: { throughput: 41800, clients: 2048 },
          sustainable: {
            throughput: 35200,
            clients: 1024,
            p50Ms: 14.6,
            p99Ms: 68.9,
          },
        },
        'store/mongo-rs3': {
          dimension: 'store',
          backend: 'mongo',
          nodes: 3,
          scenario: 'E1',
          replicaTopology: '3-member MongoDB RS (w:majority)',
          durability: 'w:majority, j:true',
          peak: { throughput: 29400, clients: 1024 },
          p50Ms: 16.2,
          p99Ms: 82.4,
        },
      },
    },
    'gcp-idle/postgres-1-node/idle.json': {
      schema: 'wow-idle/1',
      mode: 'clean',
      commit: 'c1d2e3f4a5000000',
      backend: 'postgres',
      nodes: 1,
      accounts: 100,
      meta: 'serverJvm=OpenJDK Runtime Environment Temurin-25.0.5+8',
      machine: { chip: GCP_CPU },
      storeCpu: { withNodes: 0.42, withoutNodes: 0.31, added: 0.11 },
      logHeadReadsPerSecond: 0.25,
      logCounterReadsPerSecond: 2.3,
    },
    'gcp-recovery/environment.txt':
      'cpu: Intel(R) Xeon(R) Platinum 8481C\ntopology: multi-vm\n',
    'gcp-recovery/summary.json': {
      mode: 'clean',
      lostLeases: {
        head: {
          commit: 'c1d2e3f4a5',
          changed: false,
          jdk: '25.0.5+8',
          rounds: [
            { lost: 64, back: 64, firstBackMs: 2100, lastBackMs: 2900 },
            { lost: 64, back: 64, firstBackMs: 2200, lastBackMs: 3100 },
          ],
        },
      },
      handover: {
        'postgres-head': {
          commit: 'c1d2e3f4a5',
          changed: false,
          jdk: '25.0.5+8',
          rounds: [{ sent: 4500, failedWaits: 0, p99Ms: 24.5 }],
        },
      },
    },
    'gcp-axon/environment.json': {
      topology: 'T4',
      machines: {
        load: 'c3-highcpu-22',
        app: 'c3-standard-8',
        store: 'c3-standard-8-lssd',
      },
      vpcRttMs: 0.23,
      storage: 'Local NVMe SSD',
    },
    'gcp-axon/gcp-axon-peak-e1/suite.json': {
      kind: 'sessions',
      measurement: 'clean',
      distribution: 'uniform',
      pool: 10,
      arms: [{ id: 'wow' }, { id: 'axon' }],
      refs: { headSha: 'c1d2e3f4a5000000000000000000000000000000' },
      runner: { cpu: GCP_CPU, jdk: 'Eclipse Adoptium 25.0.5+8-LTS' },
      sweeps: [
        {
          arm: 'wow',
          label: 'E1',
          status: 'ok',
          peak: { throughput: 26000 },
          sustainable: { throughput: 18000 },
        },
        {
          arm: 'wow',
          label: 'E1',
          status: 'ok',
          peak: { throughput: 26400 },
          sustainable: { throughput: 18200 },
        },
        {
          arm: 'axon',
          label: 'E1',
          status: 'ok',
          peak: { throughput: 4200 },
          sustainable: { throughput: 3100 },
        },
        {
          arm: 'axon',
          label: 'E1',
          status: 'ok',
          peak: { throughput: 4300 },
          sustainable: { throughput: 3200 },
        },
      ],
      sessions: [],
    },
  });
  try {
    const ha = headlineOf(root, 'gcp-ha');
    assert.equal(ha.mode, 'clean');
    assert.equal(ha.figures.length, 3);
    assert.equal(haReport(root, 'gcp-ha').length, 3);
    assert.equal(ha.figures[0].dimension, 'bus');
    assert.equal(ha.figures[2].dimension, 'store');

    const idle = headlineOf(root, 'gcp-idle');
    assert.equal(idle.mode, 'clean');
    assert.equal(idleReport(root, 'gcp-idle').length, 1);
    assert.equal(idle.figures[0].id, 'idle.postgres.1.postgres-1-node');
    assert.equal(idle.figures[0].jdk, '25.0.5+8');
    assert.equal(idle.figures[0].logCounterReadsPerSecond, 2.3);

    const rec = headlineOf(root, 'gcp-recovery');
    assert.equal(rec.environment, 'gcp');
    assert.equal(rec.mode, 'clean');
    assert.equal(rec.figures[0].cpu, GCP_CPU);
    assert.equal(rec.figures[0].environment, 'gcp');
    assert.equal(rec.figures[1].id, 'handover.postgres.head');

    const axon = headlineOf(root, 'gcp-axon');
    assert.equal(axon.environment, 'gcp');
    assert.equal(axon.mode, 'clean');
    assert.equal(axon.metadata.topology, 'T4');
    assert.equal(axon.figures[0].cpu, GCP_CPU);
    assert.equal(axon.figures[0].pool, 10);
    assert.equal(readEnvironmentMetadata(root, 'gcp-axon').vpcRttMs, 0.23);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('haReport marks a suite run without a window verdict as not recorded (#9981)', () => {
  const root = rootWith({
    'gcp-ha/bus-ha/suite.json': {
      kind: 'ha',
      dimension: 'bus',
      measurement: 'clean',
      arms: [{ id: 'head', backend: 'postgres' }],
      runner: { cpu: GCP_CPU, jdk: '25.0.5+8' },
      refs: { headSha: 'abcdef0123456789' },
      runs: [
        {
          name: 'r1',
          status: 'ok',
          scenario: 'E1',
          metrics: { throughput: 3000, p50: 1.5, p99: 4.2, failed: 0 },
        },
      ],
    },
  });
  try {
    const figures = haReport(root, 'gcp-ha');
    assert.equal(figures.length, 1);
    assert.equal(figures[0].verdict, NOT_RECORDED);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('cpuPerCommand aggregates multi-node store and Kafka containers while keeping single-node keys identical', () => {
  assert.deepEqual(
    cpuPerCommand(
      {
        throughput: 1000,
        serverCores: 0.5,
        containers: { postgres: 25, kafka: 10 },
        cpuMsPerOp: 0.85,
      },
      'postgres',
    ),
    { nodeMs: 0.5, storeMs: 0.25, kafkaMs: 0.1, cpuMsPerOp: 0.85 },
  );
  assert.deepEqual(
    cpuPerCommand(
      {
        throughput: 2000,
        serverCores: 1.5,
        containers: {
          'mongo-1': 80,
          'mongo-2': 60,
          'mongo-3': 60,
          'kafka-1': 30,
          'kafka-2': 20,
          'kafka-3': 10,
          elasticsearch: 99,
        },
        cpuMsPerOp: 2.05,
      },
      'mongo',
    ),
    { nodeMs: 0.75, storeMs: 1.0, kafkaMs: 0.3, cpuMsPerOp: 2.05 },
  );
  assert.deepEqual(
    cpuPerCommand(
      {
        throughput: 1000,
        serverCores: 0.4,
        containers: { 'postgres-1': 45, 'postgres-2': 15, kafka: 20 },
        cpuMsPerOp: 1.2,
      },
      'postgres',
    ),
    { nodeMs: 0.4, storeMs: 0.6, kafkaMs: 0.2, cpuMsPerOp: 1.2 },
  );
});
