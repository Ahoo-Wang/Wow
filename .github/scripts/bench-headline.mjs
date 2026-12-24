/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { existsSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { aaSpread, peakRatio } from './bench.mjs';
import { operationsOver } from './bench-common.mjs';
import { ratioVerdict } from './bench-curves.mjs';

// The figures the documentation quotes (docs-performance.mjs), read from the reports' own data so that no figure
// reaches a page by hand: each report's `headline.json` beside its `.md`, written here from the raw results the
// report keeps (D391), with the build, the runner's CPU model and the file each figure comes from.
//
//   node .github/scripts/bench-headline.mjs           (writes every report's headline.json)
//   node .github/scripts/bench-headline.mjs --check   (fails when one is not what its report's data gives)
//
// docs-reference.mjs writes and checks them with the performance pages (`pnpm docs:reference`), on every pull
// request (ci.yml's documentation layout job), so a report's data and its headline never part.
//
// The Actions reports' views are bench.mjs's (`suite.json`: a capacity suite's `capacity`, a sessions suite's
// sweeps through peakRatio and aaSpread). The M5 Max snapshot's are its summarize.py's (`summary.json`, written with
// `--json` from the same values as its SUMMARY.md), and the recovery report's its own summarize.py's. A figure is never computed across two reports, so never across
// two builds.

export const SCHEMA = 'wow-headline/1';
export const REPORTS_DIR = 'test/benchmarks/results/reports';

/**
 * The active benchmark report environment quoted by the documentation (`m5max` or `gcp`).
 * Flipping this single constant switches `docs-performance.mjs`, `docs-capacity.mjs` and
 * `docs-recovery.mjs` together once GCP reports are committed.
 */
export const ACTIVE_ENVIRONMENT = 'gcp';

/** The report names belonging to each benchmark environment, in the documentation's order. */
export const REPORT_SETS = {
  m5max: ['m5max-snapshot', 'm5max-axon', 'm5max-capacity', 'm5max-recovery'],
  gcp: [
    'gcp-snapshot',
    'gcp-axon',
    'gcp-capacity',
    'gcp-recovery',
    'gcp-idle',
    'gcp-ha',
  ],
};

/** The report names belonging to `environment` (defaults to ACTIVE_ENVIRONMENT). */
export function reportSet(environment = ACTIVE_ENVIRONMENT) {
  const reports = REPORT_SETS[environment];
  if (!reports) {
    throw new Error(
      `unknown report environment ${environment} (${Object.keys(REPORT_SETS).join(', ')})`,
    );
  }
  return reports;
}

/** Multi-VM environment metadata fields carried on `wow-headline/1` when a report records them. */
export const ENVIRONMENT_METADATA_KEYS = [
  'topology',
  'zone',
  'machines',
  'vpcRttMs',
  'storage',
  'durability',
  'pool',
  'replicaTopology',
];

/**
 * The reports the documentation quotes, each with its environment and the runs its directories hold. A run id is the
 * report's own (its Setup or Data section names it); headline.test.mjs checks that the report still says it.
 */
export const REPORTS = {
  'm5max-snapshot': {
    environment: 'm5max',
    read: m5maxSnapshot,
  },
  'm5max-axon': {
    environment: 'm5max',
    read: axonComparison,
  },
  'm5max-capacity': {
    environment: 'm5max',
    read: m5maxCapacity,
  },
  'm5max-recovery': {
    environment: 'm5max',
    runs: {
      'bound-2': '44137290807',
      'bound-0': '44137289607',
      '6412-parent': '44194947161',
      6412: '44194947617',
      'patch-1-parent': '44203434208',
      'patch-1': '44203434241',
      'patch-2-parent': '44203470768',
      'patch-2': '44203470883',
    },
    read: recovery,
  },
  'gcp-snapshot': {
    environment: 'gcp',
    read: m5maxSnapshot,
  },
  'gcp-axon': {
    environment: 'gcp',
    read: axonComparison,
  },
  'gcp-capacity': {
    environment: 'gcp',
    read: m5maxCapacity,
  },
  'gcp-recovery': {
    environment: 'gcp',
    read: recovery,
  },
  'gcp-idle': {
    environment: 'gcp',
    read: idleReport,
  },
  'gcp-ha': {
    environment: 'gcp',
    read: haReport,
  },
};

/** The M5 Max's CPU, which its runs do not record (`runner.cpu` is `unknown` there): the reports' Setup tables say it. */
export const M5MAX = 'Apple M5 Max, 18 cores, 64 GB';

/** Default CPU model for GCP C3 (Sapphire Rapids) VMs when a suite does not record one. */
export const GCP_CPU = 'Intel(R) Xeon(R) Platinum 8481C';

const defaultCpuFor = report =>
  REPORTS[report]?.environment === 'gcp' ? GCP_CPU : M5MAX;

const STORES = { postgres: 'postgres', mongo: 'mongo' };

const readJson = path => JSON.parse(readFileSync(path, 'utf8'));

/** The suite directories under `dir`, each with its suite.json, by name. */
function suitesIn(dir) {
  if (!existsSync(dir)) return [];
  return readdirSync(dir, { withFileTypes: true })
    .filter(
      entry =>
        entry.isDirectory() && existsSync(join(dir, entry.name, 'suite.json')),
    )
    .map(entry => entry.name)
    .sort();
}

/**
 * Where a figure comes from: the build, the CPU model, the CPUs the harness pinned each process to when it did (the
 * suite's `cpus`, taskset lists: `server` the node and every store or bus without CPUs of its own, `load` the load
 * generator), the run when there is one, and the file in the repository.
 */
function provenance(suite, source, run, report) {
  return {
    commit: suite.refs?.headSha?.slice(0, 10),
    cpu:
      suite.runner?.cpu && suite.runner.cpu !== 'unknown'
        ? suite.runner.cpu
        : defaultCpuFor(report),
    ...(suite.cpus ? { cpus: suite.cpus } : {}),
    jdk: jdkOf(suite.runner?.jdk),
    ...(run ? { run } : {}),
    source,
  };
}

/** What a page says of a figure whose run did not record its JDK: never an assumed one. */
export const NOT_RECORDED = 'not recorded';

/**
 * A JDK's version as a run records it (`Eclipse Adoptium 25.0.5+8-LTS`, `OpenJDK Runtime Environment
 * Temurin-25.0.5+8 (build 25.0.5+8-LTS)`): `25.0.5+8`, or its major version alone; NOT_RECORDED without one.
 */
export function jdkOf(text) {
  const version =
    /\b(\d+(?:\.\d+){1,3}\+\d+)/.exec(text ?? '')?.[1] ??
    /\b(\d{2})\b/.exec(text ?? '')?.[1];
  return version ?? NOT_RECORDED;
}

const round = (value, digits = 1) =>
  Number.isFinite(value) ? Number(value.toFixed(digits)) : undefined;

/** Optional multi-VM environment metadata carried on a figure when present. */
function optionalFigureMeta(source) {
  const fields = [
    'pool',
    'storage',
    'durability',
    'topology',
    'zone',
    'replicaTopology',
    'machines',
    'vpcRttMs',
    'storeMachine',
    'heap',
    'transport',
  ];
  const out = {};
  for (const key of fields) {
    if (source?.[key] !== undefined) out[key] = source[key];
  }
  return out;
}

/** Parses a `k=v, k2=v2` or JSON value from an environment.txt line. */
function parseStructuredValue(raw) {
  if (raw === undefined) return undefined;
  const trimmed = raw.trim();
  if (!trimmed) return undefined;
  if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
    try {
      return JSON.parse(trimmed);
    } catch {
      return trimmed;
    }
  }
  if (/^-?\d+(?:\.\d+)?$/.test(trimmed)) return Number(trimmed);
  if (trimmed.includes('=')) {
    const entries = trimmed
      .split(/[,;]+/)
      .map(part => part.trim())
      .filter(Boolean);
    if (entries.every(part => /^[^=\s]+=/.test(part))) {
      return Object.fromEntries(
        entries.map(part => {
          const at = part.indexOf('=');
          const value = part.slice(at + 1).trim();
          return [
            part.slice(0, at).trim(),
            /^-?\d+(?:\.\d+)?$/.test(value) ? Number(value) : value,
          ];
        }),
      );
    }
  }
  return trimmed;
}

/**
 * Multi-VM environment metadata for a report, merged from `environment.txt`, `summary.json.metadata`, and
 * `environment.json` (in increasing priority). Returns undefined when a report records none (e.g. `m5max-*`).
 */
export function readEnvironmentMetadata(root, report) {
  const dir = join(root, REPORTS_DIR, report);
  const meta = {};
  const txtPath = join(dir, 'environment.txt');
  if (existsSync(txtPath)) {
    const keyMap = {
      topology: ['topology'],
      zone: ['zone', 'zones'],
      machines: ['machines'],
      vpcRttMs: ['vpcRttMs', 'vpc rtt ms', 'vpc-rtt-ms'],
      storage: ['storage'],
      durability: ['durability'],
      pool: ['pool'],
      replicaTopology: ['replicaTopology', 'replica topology'],
    };
    for (const [target, aliases] of Object.entries(keyMap)) {
      for (const alias of aliases) {
        const value = environmentLine(txtPath, alias);
        if (value !== undefined) {
          meta[target] = parseStructuredValue(value);
          break;
        }
      }
    }
    const machineRoles = {};
    for (const role of ['load', 'app', 'store', 'bus', 'aux']) {
      const value = environmentLine(txtPath, `machine.${role}`);
      if (value !== undefined) machineRoles[role] = value;
    }
    if (
      Object.keys(machineRoles).length > 0 &&
      typeof meta.machines !== 'object'
    ) {
      meta.machines = machineRoles;
    }
  }
  const summaryPath = join(dir, 'summary.json');
  if (existsSync(summaryPath)) {
    const summaryMeta = readJson(summaryPath).metadata;
    if (summaryMeta && typeof summaryMeta === 'object') {
      for (const key of ENVIRONMENT_METADATA_KEYS) {
        if (summaryMeta[key] !== undefined) meta[key] = summaryMeta[key];
      }
    }
  }
  const jsonPath = join(dir, 'environment.json');
  if (existsSync(jsonPath)) {
    const envJson = readJson(jsonPath);
    for (const key of ENVIRONMENT_METADATA_KEYS) {
      if (envJson[key] !== undefined) meta[key] = envJson[key];
    }
  }
  return Object.keys(meta).length > 0 ? meta : undefined;
}

/** Resolves the CPU model recorded for a report directory (M5MAX for `m5max`, recorded or GCP_CPU for `gcp`). */
function environmentCpu(envPath, report, reportDir) {
  if (REPORTS[report]?.environment === 'm5max') return M5MAX;
  const jsonPath = reportDir ? join(reportDir, 'environment.json') : undefined;
  if (jsonPath && existsSync(jsonPath)) {
    const cpu = readJson(jsonPath).cpu;
    if (cpu && cpu !== 'unknown') return cpu;
  }
  const recorded = environmentLine(envPath, 'cpu');
  if (recorded && recorded !== 'unknown') return recorded;
  return defaultCpuFor(report);
}

/**
 * A snapshot report (`m5max-snapshot` or `gcp-snapshot`): each sweep and scaling entry of its sessions
 * (`summary.json`, summarize.py's), with every step for the curve. A measurement summarize.py set aside
 * (a void attempt) is not quoted.
 */
export function m5maxSnapshot(root, report) {
  const reportDir = join(root, REPORTS_DIR, report);
  const path = join(reportDir, 'summary.json');
  if (!existsSync(path)) return [];
  const summary = readJson(path);
  const environment = join(reportDir, 'environment.txt');
  // The build measured is the server's: another commit's (arm-install.sh) when the harness ran on a newer checkout.
  const commit =
    environmentLine(environment, 'server build')?.slice(0, 10) ??
    environmentCommit(environment) ??
    summary.commit?.slice(0, 10);
  const jdk = jdkOf(environmentLine(environment, 'jdk') ?? summary.jdk);
  const cpu = environmentCpu(environment, report, reportDir);
  const figures = [];
  const toScalingFigure = (label, m) => {
    const store = STORES[m.backend ?? m.store] ?? m.backend ?? m.store;
    const nodes = Number(m.nodes) || 1;
    const from = {
      commit: m.commit?.slice(0, 10) ?? commit,
      cpu: m.cpu ?? cpu,
      jdk: m.jdk ? jdkOf(m.jdk) : jdk,
      source: m.source ?? `${report}/${label}`,
    };
    return {
      id: `scaling.${store}.${nodes}.${label.split('/').pop()}`,
      kind: 'scaling',
      store,
      nodes,
      scenario: m.scenario,
      keys: m.keys ?? 'uniform',
      ...(m.routing ? { routing: m.routing } : {}),
      value: round(m.peak?.throughput ?? m.throughput ?? m.value),
      clients: m.peak?.clients ?? m.clients,
      lowerBound: Boolean(m.peak?.lowerBound ?? m.lowerBound),
      sustainable: m.sustainable
        ? {
            value: round(m.sustainable.throughput ?? m.sustainable.value),
            clients: m.sustainable.clients,
            p50Ms: round(m.sustainable.p50Ms, 2),
            p99Ms: round(m.sustainable.p99Ms),
          }
        : null,
      ...(m.speedup !== undefined ? { speedup: round(m.speedup, 2) } : {}),
      ...optionalFigureMeta(m),
      ...from,
    };
  };
  const toScaleOutFigure = (label, m, defaultMeta = {}) => {
    const store = STORES[m.backend ?? m.store] ?? m.backend ?? m.store;
    const nodes = Number(m.nodes) || 1;
    const from = {
      commit: m.commit?.slice(0, 10) ?? commit,
      cpu: m.cpu ?? cpu,
      jdk: m.jdk ? jdkOf(m.jdk) : jdk,
      source: m.source ?? `${report}/${label}`,
    };
    const meta = optionalFigureMeta({ ...defaultMeta, ...m });
    if (m.kind === 'scaleout-open') {
      return {
        id: `scaleout.${store}.${nodes}.${label.split('/').pop()}`,
        kind: 'scaleout-open',
        store,
        nodes,
        scenario: m.scenario,
        keys: m.keys ?? 'uniform',
        ...(m.routing ? { routing: m.routing } : {}),
        targetRate: round(m.targetRate),
        value: round(m.achieved ?? m.throughput ?? m.value),
        ok: m.ok,
        failed: m.failed ?? 0,
        errorPercent: round(m.errorPercent, 2),
        p50Ms: round(m.p50Ms, 2),
        p95Ms: round(m.p95Ms, 2),
        p99Ms: round(m.p99Ms, 2),
        ...(m.p999Ms !== undefined ? { p999Ms: round(m.p999Ms, 2) } : {}),
        ...(m.medianSecP50Ms !== undefined
          ? { medianSecP50Ms: round(m.medianSecP50Ms, 2) }
          : {}),
        ...(m.medianSecP99Ms !== undefined
          ? { medianSecP99Ms: round(m.medianSecP99Ms, 2) }
          : {}),
        ...(m.secsLe100Ms !== undefined ? { secsLe100Ms: m.secsLe100Ms } : {}),
        ...(m.totalSecs !== undefined ? { totalSecs: m.totalSecs } : {}),
        ...(m.maxSendLagMs !== undefined
          ? { maxSendLagMs: round(m.maxSendLagMs) }
          : {}),
        ...meta,
        ...from,
      };
    }
    return {
      id: `scaleout.${store}.${nodes}.${label.split('/').pop()}`,
      kind: 'scaleout',
      store,
      nodes,
      scenario: m.scenario,
      keys: m.keys ?? 'uniform',
      ...(m.routing ? { routing: m.routing } : {}),
      value: round(m.peak?.throughput ?? m.throughput ?? m.value),
      clients: m.peak?.clients ?? m.clients,
      ...(m.peak?.p50Ms !== undefined || m.p50Ms !== undefined
        ? { p50Ms: round(m.peak?.p50Ms ?? m.p50Ms, 2) }
        : {}),
      ...(m.peak?.p99Ms !== undefined || m.p99Ms !== undefined
        ? { p99Ms: round(m.peak?.p99Ms ?? m.p99Ms) }
        : {}),
      lowerBound: Boolean(m.peak?.lowerBound ?? m.lowerBound),
      ...(m.peakLe1Pct
        ? {
            peakLe1Pct: {
              value: round(m.peakLe1Pct.throughput ?? m.peakLe1Pct.value),
              clients: m.peakLe1Pct.clients,
              p50Ms: round(m.peakLe1Pct.p50Ms, 2),
              p99Ms: round(m.peakLe1Pct.p99Ms),
              failedShare: round(m.peakLe1Pct.failedShare, 4),
            },
          }
        : {}),
      sustainable: m.sustainable
        ? {
            value: round(m.sustainable.throughput ?? m.sustainable.value),
            clients: m.sustainable.clients,
            p50Ms: round(m.sustainable.p50Ms, 2),
            p99Ms: round(m.sustainable.p99Ms),
          }
        : null,
      ...(m.speedup !== undefined ? { speedup: round(m.speedup, 2) } : {}),
      ...meta,
      ...from,
    };
  };
  for (const [label, m] of Object.entries(summary.measurements ?? {})) {
    if (m.setAside) continue;
    const from = {
      commit: m.commit?.slice(0, 10) ?? commit,
      cpu: m.cpu ?? cpu,
      jdk: m.jdk ? jdkOf(m.jdk) : jdk,
      source: `${report}/${label}`,
    };
    const store = STORES[m.backend] ?? m.backend;
    const nodes = Number(m.nodes) || 1;
    if (m.kind === 'sweep') {
      figures.push({
        id: `sweep.${store}.${nodes}.${label.split('/').pop()}`,
        kind: 'sweep',
        store,
        nodes,
        scenario: m.scenario,
        keys: m.keys,
        value: round(m.peak?.throughput),
        clients: m.peak?.clients,
        lowerBound: Boolean(m.peak?.lowerBound),
        single: Boolean(m.peak?.single),
        sustainable: m.sustainable
          ? {
              value: round(m.sustainable.throughput),
              clients: m.sustainable.clients,
              p50Ms: round(m.sustainable.p50Ms),
              p99Ms: round(m.sustainable.p99Ms),
            }
          : null,
        steps: m.steps.map(step => ({
          clients: step.clients,
          value: round(step.throughput),
          p50Ms: round(step.p50Ms, 2),
          p99Ms: round(step.p99Ms),
          failedShare: round(step.failedShare, 4),
          refused: step.errors?.['http-429-wow.command.busy'] ?? 0,
        })),
        disturbed: m.disturbed,
        void: m.void,
        ...optionalFigureMeta(m),
        ...from,
      });
    } else if (m.kind === 'scaling') {
      figures.push(toScalingFigure(label, m));
    }
  }
  if (summary.scaling && typeof summary.scaling === 'object') {
    const entries = Array.isArray(summary.scaling)
      ? summary.scaling.map((m, i) => [
          m.label ?? `${(m.scenario ?? 'run').toLowerCase()}-${i + 1}`,
          m,
        ])
      : Object.entries(summary.scaling);
    for (const [label, m] of entries) {
      if (m.setAside) continue;
      figures.push(toScalingFigure(label, m));
    }
  }
  if (summary.scaleOut && typeof summary.scaleOut === 'object') {
    const defaultMeta =
      !Array.isArray(summary.scaleOut) &&
      summary.scaleOut.metadata &&
      typeof summary.scaleOut.metadata === 'object'
        ? summary.scaleOut.metadata
        : {};
    const entries = Array.isArray(summary.scaleOut)
      ? summary.scaleOut.map((m, i) => [
          m.label ?? `${(m.scenario ?? 'run').toLowerCase()}-${i + 1}`,
          m,
        ])
      : Object.entries(summary.scaleOut).filter(([k]) => k !== 'metadata');
    for (const [label, m] of entries) {
      if (!m || typeof m !== 'object' || m.setAside) continue;
      figures.push(toScaleOutFigure(label, m, defaultMeta));
    }
  }
  return figures;
}

export const snapshotReport = m5maxSnapshot;

/** The runner image of the migration rehearsal's jobs, whose CPU model the runs do not record. */
export const REHEARSAL_IMAGE = 'GitHub Actions ubuntu-26.04';

/**
 * The recovery report (`summary.json`, its summarize.py's). Each figure is one arm, with its own build, machine and
 * JDK: a node losing all its leases at once and a planned hand-over ran on the M5 Max; the migration rehearsal's live
 * orders ran on Actions runners, one figure per job.
 */
export function recovery(root, report) {
  const reportDir = join(root, REPORTS_DIR, report);
  const path = join(reportDir, 'summary.json');
  if (!existsSync(path)) return [];
  const summary = readJson(path);
  const reportEnv = REPORTS[report]?.environment ?? 'm5max';
  const reportCpu = environmentCpu(
    join(reportDir, 'environment.txt'),
    report,
    reportDir,
  );
  const figures = [];
  for (const [arm, a] of Object.entries(summary.lostLeases ?? {})) {
    const all = a.rounds.every(r => r.back === r.lost);
    const commandRecoveryMs = range(a.rounds.map(r => r.commandRecoveryMs));
    figures.push({
      id: `lost-leases.${arm}`,
      kind: 'lost-leases',
      store: a.store ?? 'mongo',
      nodes: a.nodes ?? 1,
      lost: a.rounds[0]?.lost,
      firstBackSeconds: secondsRange(a.rounds.map(r => r.firstBackMs)),
      lastBackSeconds: all
        ? secondsRange(a.rounds.map(r => r.lastBackMs))
        : null,
      ...(commandRecoveryMs ? { commandRecoveryMs } : {}),
      backAtEnd: a.rounds.map(r => r.back),
      rounds: a.rounds.length,
      commit: a.commit,
      changed: a.changed,
      environment: a.environment ?? reportEnv,
      cpu: a.cpu ?? reportCpu,
      jdk: a.jdk,
      ...optionalFigureMeta(a),
      source: `${report}/lost-leases`,
    });
  }
  for (const [arm, a] of Object.entries(summary.handover ?? {})) {
    const [store, ...rest] = arm.split('-');
    const build = rest.join('-');
    figures.push({
      id: `handover.${store}.${build}`,
      kind: 'handover',
      store,
      nodes: a.nodes ?? 3,
      failedWaits: a.rounds.map(r => r.failedWaits),
      sent: a.rounds.map(r => r.sent),
      p99Ms: range(a.rounds.map(r => r.p99Ms)),
      rounds: a.rounds.length,
      commit: a.commit,
      changed: a.changed,
      environment: a.environment ?? reportEnv,
      cpu: a.cpu ?? reportCpu,
      jdk: a.jdk,
      ...optionalFigureMeta(a),
      source: `${report}/handover`,
    });
  }
  for (const [arm, a] of Object.entries(summary.rehearsal ?? {})) {
    for (const [job, j] of Object.entries(a.jobs)) {
      figures.push({
        id: `rehearsal.${arm}.${job}`,
        kind: 'rehearsal',
        job,
        maxCatchUps: a.maxCatchUps,
        sent: j.sent,
        failed: j.failed,
        p99Ms: j.p99Ms,
        maxMs: j.maxMs,
        worstSecondP99Ms: j.worstSecondP99Ms,
        catchUpSeconds: round(j.catchUpMs['example-service'] / 1000),
        commit: a.commit,
        fix: a.fix,
        environment: 'actions',
        cpu: `${REHEARSAL_IMAGE}, CPU model ${NOT_RECORDED}`,
        jdk: /^\d+(\.\d+)+$/.test(j.jdk ?? '') ? j.jdk : jdkOf(j.jdk),
        run: a.run,
        source: `${report}/rehearsal/${a.run}/${job}`,
      });
    }
  }
  for (const a of Object.values(summary.firstStart ?? {})) {
    for (const [job, j] of Object.entries(a.jobs)) {
      figures.push({
        id: `first-start.${a.pair}.${a.arm}.${job}`,
        kind: 'first-start',
        pair: a.pair,
        arm: a.arm,
        job,
        maxCatchUps: a.maxCatchUps,
        sent: j.sent,
        failed: j.failed,
        p99Ms: j.p99Ms,
        worstSecondP99Ms: j.worstSecondP99Ms,
        catchUpSeconds: round(j.catchUpMs['example-service'] / 1000),
        commit: a.code,
        built: a.commit,
        environment: 'actions',
        cpu: `${REHEARSAL_IMAGE}, CPU model ${NOT_RECORDED}`,
        jdk: /^\d+(\.\d+)+$/.test(j.jdk ?? '') ? j.jdk : jdkOf(j.jdk),
        run: a.run,
        attempt: a.attempt,
        source: `${report}/first-start/${a.dir}/${job}`,
      });
    }
  }
  return figures;
}

/** Milliseconds as the smallest and the largest in seconds, to a tenth: a duration a page prints as `2.4 s`. */
const secondsRange = values => {
  const ms = range(values);
  return ms && ms.map(value => round(value / 1000));
};

/** The commit `environment.txt` records (`commit=<sha>`), cut to ten characters. */
function environmentCommit(path) {
  return environmentLine(path, 'commit')?.slice(0, 10);
}

/** The value of `environment.txt`'s first line `<key>: <value>` (or `=`), the run's own record; undefined without one. */
function environmentLine(path, key) {
  if (!existsSync(path)) return undefined;
  const line = readFileSync(path, 'utf8')
    .split('\n')
    .find(text => new RegExp(`^${key}[=:]`).test(text.trim()));
  return line
    ?.trim()
    .slice(key.length + 1)
    .trim();
}

/**
 * The build of Wow's server in a sessions suite: the server stamp a Wow run's `install.txt` records
 * (`server=commit=<sha> …`), cut to ten characters; undefined without one. The suite's own head is the checkout's
 * (the harness's), which can be a newer commit than the servers measured.
 */
function serverBuild(dir, arm) {
  const runs = readdirSync(dir, { withFileTypes: true })
    .filter(
      entry =>
        entry.isDirectory() && new RegExp(`^\\d+-${arm}-`).test(entry.name),
    )
    .map(entry => join(dir, entry.name, 'install.txt'))
    .filter(existsSync)
    .sort();
  const line = runs.length
    ? /^server=commit=([0-9a-f]{40})/m.exec(readFileSync(runs[0], 'utf8'))
    : null;
  return line?.[1].slice(0, 10);
}

/** The items of the M5 Max sizing report (#8744), each a directory of suites with its own window.md. */
export const CAPACITY_ITEMS = [
  'light',
  'cold',
  'sustainable',
  'cost',
  'cost-2',
  'e5',
  'e5-2',
];

/** The readings of the cost runs, in their order: the first batch's, then the second's. */
export const COST_READINGS = ['cost', 'cost-2'];

/** The readings of the three-node runs, steady and with a node stopped, in their order. */
export const CLUSTER_READINGS = ['e5', 'e5-2'];

/**
 * The window's verdict of each measurement of an item (its window.md: `| <suite>/<run> | … | <verdict> |`), by
 * measurement: `ok`, or why the measurement is void or disturbed.
 */
export function windowVerdicts(path) {
  if (!existsSync(path)) return {};
  return Object.fromEntries(
    readFileSync(path, 'utf8')
      .split('\n')
      .filter(line => /^\| [^ ]+\/[^ ]+ \|/.test(line))
      .map(line => {
        const cells = line.split('|').map(cell => cell.trim());
        return [cells[1], cells.at(-2)];
      }),
  );
}

/**
 * The store's counters per command of a run, from its result.json (`resources.stores.<store>.delta` over the commands
 * answered in the seconds it was read over, operationsOver): PostgreSQL's commits (`xact_commit`) and WAL bytes (`wal_bytes`), MongoDB's committed
 * transactions (`transactions_committed`; MongoDB counts no journal bytes).
 */
export function storeCountersPerCommand(result, store) {
  const ok = result?.results?.ok;
  const read = result?.resources?.stores?.[store];
  const delta = read?.delta;
  if (!(ok > 0) || !delta) return {};
  const commands = operationsOver(result, read, ok);
  const per = key =>
    Number.isFinite(delta[key]) ? round(delta[key] / commands, 2) : null;
  return store === 'postgres'
    ? { commits: per('xact_commit'), walBytes: per('wal_bytes') }
    : { commits: per('transactions_committed'), walBytes: null };
}

/**
 * A run's CPU per command in milliseconds, by who used it: the node, the store's container(s), Kafka's, and all three.
 * Multi-node container keys (`mongo-1..3`, `postgres-1..2`, `kafka-1..3`) are summed beside single-node keys.
 */
export function cpuPerCommand(metrics, store) {
  const per = cores =>
    metrics.throughput > 0
      ? round((cores * 1000) / metrics.throughput, 3)
      : null;
  const container = prefix => {
    let pct = 0;
    for (const [name, value] of Object.entries(metrics.containers ?? {})) {
      if (
        (name === prefix || name.startsWith(`${prefix}-`)) &&
        Number.isFinite(value)
      ) {
        pct += value;
      }
    }
    return pct / 100;
  };
  return {
    nodeMs: per(metrics.serverCores ?? 0),
    storeMs: per(container(store)),
    kafkaMs: per(container('kafka')),
    cpuMsPerOp: round(metrics.cpuMsPerOp, 3),
  };
}

/** Additional capacity items present on GCP reports (Hyperdisk vs Local NVMe calibration, horizontal scaling). */
export const GCP_CAPACITY_ITEMS = ['hyperdisk', 'scaling'];

/**
 * A sizing report (`m5max-capacity` or `gcp-capacity`): E3 at light fixed rates (`light`), a million accounts with
 * nothing cached (`cold`), the sustainable rates found by bisection (`sustainable`), each scenario's CPU per command
 * and store counters at stated rates (`cost`, `cost-2`), 3-node steady & handover (`e5`, `e5-2`), and (when present)
 * Hyperdisk vs Local NVMe calibration (`hyperdisk`) and 1→2→3-node horizontal scaling (`scaling`). Each figure carries
 * its window's verdict, so a page quotes only the measurements the window judged ok. A suite whose name marks it a
 * trial is left out.
 */
export function m5maxCapacity(root, report) {
  const base = join(root, REPORTS_DIR, report);
  const figures = [];
  const costs = new Map();
  for (const item of [...CAPACITY_ITEMS, ...GCP_CAPACITY_ITEMS]) {
    const dir = join(base, item);
    if (!existsSync(dir)) continue;
    const environment = join(dir, 'environment.txt');
    const commit =
      environmentLine(environment, 'server build')?.slice(0, 10) ??
      environmentCommit(environment);
    const jdk = jdkOf(environmentLine(environment, 'jdk'));
    const cpu = environmentCpu(environment, report, base);
    const verdicts = windowVerdicts(join(dir, 'window.md'));
    for (const name of suitesIn(dir).filter(suite => !/-trial$/.test(suite))) {
      const suite = readJson(join(dir, name, 'suite.json'));
      const store =
        STORES[suite.arms?.[0]?.backend] ?? suite.arms?.[0]?.backend;
      const from = run => ({
        commit,
        cpu,
        jdk,
        source: `${report}/${item}/${name}${run ? `/${run}` : ''}`,
      });
      const verdict = run => verdicts[`${name}/${run}`] ?? NOT_RECORDED;
      const ok = (suite.runs ?? []).filter(run => run.status === 'ok');
      const suiteMeta = optionalFigureMeta(suite);
      if (item === 'hyperdisk' || suite.kind === 'hyperdisk') {
        for (const run of ok) {
          const storage = run.storage ?? suite.storage ?? name;
          const storageSlug = String(storage)
            .toLowerCase()
            .replace(/[^a-z0-9]+/g, '-')
            .replace(/^-|-$/g, '');
          const result = join(dir, name, run.dir ?? run.name, 'result.json');
          figures.push({
            id: `hyperdisk.${store}.${storageSlug}.${run.scenario.toLowerCase()}.${run.rate ?? run.clients ?? 'run'}`,
            kind: 'hyperdisk',
            store,
            storage,
            scenario: run.scenario,
            ...(run.rate !== undefined ? { rate: run.rate } : {}),
            ...(run.clients !== undefined ? { clients: run.clients } : {}),
            value: round(run.metrics.throughput),
            ok: run.metrics.ok,
            failed: run.metrics.failed ?? 0,
            lost: run.metrics.errors?.['generator-overload'] ?? 0,
            p50Ms: round(run.metrics.p50, 2),
            p99Ms: round(run.metrics.p99, 2),
            ...cpuPerCommand(run.metrics, store),
            ...storeCountersPerCommand(
              existsSync(result) ? readJson(result) : undefined,
              store,
            ),
            ...suiteMeta,
            ...optionalFigureMeta(run),
            verdict: verdict(run.dir ?? run.name),
            ...from(run.dir ?? run.name),
          });
        }
      } else if (item === 'scaling' || suite.kind === 'scaling') {
        for (const run of ok) {
          const nodes = Number(run.nodes ?? suite.nodes) || 1;
          figures.push({
            id: `scaling.${store}.${nodes}.${run.scenario.toLowerCase()}`,
            kind: 'scaling',
            store,
            nodes,
            scenario: run.scenario,
            keys: run.keys ?? suite.distribution ?? 'uniform',
            value: round(run.metrics.throughput),
            ...(run.clients !== undefined ? { clients: run.clients } : {}),
            lowerBound: Boolean(run.lowerBound),
            p50Ms: round(run.metrics.p50, 2),
            p99Ms: round(run.metrics.p99, 2),
            ...(run.speedup !== undefined
              ? { speedup: round(run.speedup, 2) }
              : {}),
            ...suiteMeta,
            ...optionalFigureMeta(run),
            verdict: verdict(run.dir ?? run.name),
            ...from(run.dir ?? run.name),
          });
        }
      } else if (suite.kind === 'steps') {
        for (const run of ok)
          figures.push({
            id: `light.${store}.${run.rate}`,
            kind: 'light',
            store,
            scenario: suite.scenario,
            rate: run.rate,
            value: round(run.metrics.throughput),
            p50Ms: round(run.metrics.p50, 2),
            p99Ms: round(run.metrics.p99, 2),
            ...suiteMeta,
            verdict: verdict(run.dir ?? run.name),
            ...from(run.dir ?? run.name),
          });
      } else if (suite.kind === 'capacity') {
        for (const [scenario, found] of Object.entries(suite.capacity ?? {}))
          figures.push({
            // Not `sustainable`: the snapshot table reads that kind as its closed-loop rows.
            id: `bisection.${store}.${scenario.toLowerCase()}`,
            kind: 'bisection',
            store,
            scenario,
            value: round(found.rate),
            upper: round(found.upper),
            saturation: round(found.saturation),
            p50Ms: round(found.p50, 2),
            p99Ms: round(found.p99, 2),
            cpuMsPerOp: round(found.cpuMsPerOp, 3),
            ...suiteMeta,
            verdict: verdict(found.run),
            ...from(found.run),
          });
      } else if (suite.cold) {
        for (const run of ok)
          figures.push({
            id: `cold.${store}.${run.scenario.toLowerCase()}`,
            kind: 'cold',
            store,
            scenario: run.scenario,
            rate: run.rate,
            accounts: suite.accounts,
            value: round(run.metrics.throughput),
            failed: run.metrics.failed,
            p50Ms: round(run.metrics.p50, 2),
            p99Ms: round(run.metrics.p99, 2),
            ...cpuPerCommand(run.metrics, store),
            ...suiteMeta,
            verdict: verdict(run.dir ?? run.name),
            ...from(run.dir ?? run.name),
          });
      } else if (suite.kind === 'cluster' && CLUSTER_READINGS.includes(item)) {
        for (const run of ok) {
          const mode = run.handover ? 'handover' : 'steady';
          const id = `cluster.${store}.${run.scenario.toLowerCase()}.${run.rate}.${mode}`;
          if (!costs.has(id))
            costs.set(id, {
              id,
              kind: 'cluster',
              store,
              scenario: run.scenario,
              rate: run.rate,
              handover: run.handover === true,
              readings: [],
              ...suiteMeta,
              commit,
              cpu,
              jdk,
              source: `${report}/${item}/${name}`,
            });
          costs.get(id).readings.push({
            reading: item,
            verdict: verdict(run.dir ?? run.name),
            value: round(run.metrics.throughput),
            ok: run.metrics.ok,
            failed: run.metrics.failed,
            p50Ms: round(run.metrics.p50, 2),
            p99Ms: round(run.metrics.p99, 2),
            worstSecondP99Ms: round(run.metrics.worstSecondP99, 2),
            weakSeconds: run.metrics.weakSeconds,
            // The partitions whose tail reads the nodes started in the measured phase: the stopped node's taken over,
            // and taken back by the node once restarted.
            tailReadStarts: run.signals?.tailRead?.start ?? 0,
            source: from(run.dir ?? run.name).source,
          });
        }
      } else if (COST_READINGS.includes(item)) {
        for (const run of ok) {
          const id = `cost.${store}.${run.scenario.toLowerCase()}.${run.rate}`;
          const result = join(dir, name, run.dir ?? run.name, 'result.json');
          if (!costs.has(id))
            costs.set(id, {
              id,
              kind: 'cost',
              store,
              scenario: run.scenario,
              rate: run.rate,
              readings: [],
              ...suiteMeta,
              commit,
              cpu,
              jdk,
              source: `${report}/${item}/${name}`,
            });
          costs.get(id).readings.push({
            reading: item,
            verdict: verdict(run.dir ?? run.name),
            value: round(run.metrics.throughput),
            ok: run.metrics.ok,
            failed: run.metrics.failed,
            // Commands the load generator did not send, its in-flight cap full: not the node's errors.
            lost: run.metrics.errors?.['generator-overload'] ?? 0,
            p50Ms: round(run.metrics.p50, 2),
            p99Ms: round(run.metrics.p99, 2),
            ...cpuPerCommand(run.metrics, store),
            ...storeCountersPerCommand(
              existsSync(result) ? readJson(result) : undefined,
              store,
            ),
            source: from(run.dir ?? run.name).source,
          });
        }
      }
    }
  }
  return [...figures, ...costs.values()];
}

export const capacityReport = m5maxCapacity;

/**
 * An idle store cost report (`gcp-idle`): each `<session>/idle.json` produced by `bench-idle.mjs`.
 */
export function idleReport(root, report) {
  const reportDir = join(root, REPORTS_DIR, report);
  if (!existsSync(reportDir)) return [];
  const envPath = join(reportDir, 'environment.txt');
  const fallbackCommit =
    environmentLine(envPath, 'server build')?.slice(0, 10) ??
    environmentCommit(envPath);
  const fallbackJdk = jdkOf(environmentLine(envPath, 'jdk'));
  const fallbackCpu = environmentCpu(envPath, report, reportDir);
  const figures = [];
  const entries = readdirSync(reportDir, { withFileTypes: true })
    .filter(
      entry =>
        entry.isDirectory() &&
        existsSync(join(reportDir, entry.name, 'idle.json')),
    )
    .map(entry => entry.name)
    .sort();
  for (const session of entries) {
    const idle = readJson(join(reportDir, session, 'idle.json'));
    const store = STORES[idle.backend] ?? idle.backend;
    const nodes = Number(idle.nodes) || 1;
    const parsedJdk = jdkOf(idle.jdk ?? idle.meta);
    figures.push({
      id: `idle.${store}.${nodes}.${session}`,
      kind: 'idle',
      session,
      store,
      nodes,
      accounts: idle.accounts,
      logHeadReadsPerSecond: round(idle.logHeadReadsPerSecond, 2),
      logCounterReadsPerSecond: round(idle.logCounterReadsPerSecond, 2),
      storeCpuWithNodes: round(idle.storeCpu?.withNodes, 2),
      storeCpuWithoutNodes: round(idle.storeCpu?.withoutNodes, 2),
      storeCpuAdded: round(idle.storeCpu?.added, 2),
      commit: idle.commit?.slice(0, 10) ?? fallbackCommit,
      cpu: idle.machine?.chip ?? fallbackCpu,
      jdk: parsedJdk !== NOT_RECORDED ? parsedJdk : fallbackJdk,
      source: `${report}/${session}/idle.json`,
    });
  }
  return figures;
}

/**
 * A distributed HA & multi-AZ report (`gcp-ha`): decoupled Kafka RF=3 bus replication (`dimension: 'bus'`),
 * Store HA (`dimension: 'store'`), and cross-zone multi-AZ (`dimension: 'zone'`) comparisons from `summary.json`
 * and/or `suite.json` directories.
 */
export function haReport(root, report) {
  const reportDir = join(root, REPORTS_DIR, report);
  if (!existsSync(reportDir)) return [];
  const envPath = join(reportDir, 'environment.txt');
  const defaultCommit =
    environmentLine(envPath, 'server build')?.slice(0, 10) ??
    environmentCommit(envPath);
  const defaultJdk = jdkOf(environmentLine(envPath, 'jdk'));
  const defaultCpu = environmentCpu(envPath, report, reportDir);
  const figures = [];
  const summaryPath = join(reportDir, 'summary.json');
  if (existsSync(summaryPath)) {
    const summary = readJson(summaryPath);
    const entries = Object.entries(
      summary.comparisons ?? summary.measurements ?? {},
    );
    for (const [label, m] of entries) {
      if (m.setAside) continue;
      if (m.kind && m.kind !== 'ha') continue;
      const store = STORES[m.backend ?? m.store] ?? m.backend ?? m.store;
      const dimension = m.dimension ?? 'store';
      const slug = label.split('/').pop();
      figures.push({
        id: `ha.${dimension}.${store}.${slug}`,
        kind: 'ha',
        dimension,
        label: m.label ?? slug,
        store,
        nodes: Number(m.nodes) || 3,
        scenario: m.scenario,
        keys: m.keys ?? 'uniform',
        ...(m.storeTopology ? { storeTopology: m.storeTopology } : {}),
        ...(m.busTopology ? { busTopology: m.busTopology } : {}),
        ...(m.zoneTopology ? { zoneTopology: m.zoneTopology } : {}),
        ...(m.rate !== undefined ? { rate: m.rate } : {}),
        value: round(m.peak?.throughput ?? m.throughput ?? m.value),
        ...(m.peak?.clients !== undefined || m.clients !== undefined
          ? { clients: m.peak?.clients ?? m.clients }
          : {}),
        ...(m.peak?.lowerBound !== undefined || m.lowerBound !== undefined
          ? { lowerBound: Boolean(m.peak?.lowerBound ?? m.lowerBound) }
          : {}),
        ...(m.sustainable
          ? {
              sustainable: {
                value: round(m.sustainable.throughput ?? m.sustainable.value),
                ...(m.sustainable.clients !== undefined
                  ? { clients: m.sustainable.clients }
                  : {}),
                ...(m.sustainable.p50Ms !== undefined
                  ? { p50Ms: round(m.sustainable.p50Ms, 2) }
                  : {}),
                ...(m.sustainable.p99Ms !== undefined
                  ? { p99Ms: round(m.sustainable.p99Ms, 2) }
                  : {}),
              },
            }
          : {}),
        ...(m.p50Ms !== undefined ? { p50Ms: round(m.p50Ms, 2) } : {}),
        ...(m.p99Ms !== undefined ? { p99Ms: round(m.p99Ms, 2) } : {}),
        ...(m.failed !== undefined ? { failed: m.failed } : {}),
        ...(m.verdict !== undefined ? { verdict: m.verdict } : {}),
        ...optionalFigureMeta(m),
        commit:
          m.commit?.slice(0, 10) ??
          defaultCommit ??
          summary.commit?.slice(0, 10),
        cpu: m.cpu ?? defaultCpu,
        jdk: m.jdk
          ? jdkOf(m.jdk)
          : defaultJdk !== NOT_RECORDED
            ? defaultJdk
            : jdkOf(summary.jdk),
        source: m.source ?? `${report}/${label}`,
      });
    }
  }
  const verdicts = windowVerdicts(join(reportDir, 'window.md'));
  for (const name of suitesIn(reportDir)) {
    const suite = readJson(join(reportDir, name, 'suite.json'));
    if (suite.kind !== 'ha') continue;
    const store = STORES[suite.arms?.[0]?.backend] ?? suite.arms?.[0]?.backend;
    const dimension = suite.dimension ?? 'store';
    const from = provenance(
      suite,
      `${report}/${name}/suite.json`,
      undefined,
      report,
    );
    for (const run of (suite.runs ?? []).filter(r => r.status === 'ok')) {
      const slug = run.dir ?? run.name;
      figures.push({
        id: `ha.${dimension}.${store}.${name}.${slug}`,
        kind: 'ha',
        dimension,
        label: run.label ?? suite.label ?? name,
        store,
        nodes: Number(run.nodes ?? suite.nodes) || 3,
        scenario: run.scenario ?? suite.scenario,
        keys: run.keys ?? suite.distribution ?? 'uniform',
        ...(suite.storeTopology ? { storeTopology: suite.storeTopology } : {}),
        ...(suite.busTopology ? { busTopology: suite.busTopology } : {}),
        ...(suite.zoneTopology ? { zoneTopology: suite.zoneTopology } : {}),
        ...(run.rate !== undefined ? { rate: run.rate } : {}),
        value: round(run.metrics?.throughput),
        p50Ms: round(run.metrics?.p50, 2),
        p99Ms: round(run.metrics?.p99, 2),
        failed: run.metrics?.failed ?? 0,
        verdict: verdicts[`${name}/${slug}`] ?? NOT_RECORDED,
        ...optionalFigureMeta(suite),
        ...optionalFigureMeta(run),
        ...from,
        commit: defaultCommit ?? from.commit,
        source: `${report}/${name}/${slug}`,
      });
    }
  }
  return figures;
}

/**
 * An Axon comparison: per suite and sweep, Wow's peak and sustainable rate over Axon's, as the range bench.mjs gives
 * (peakRatio) with the larger arm's A/A spread (aaSpread) and the verdict a range within it is (level); and each
 * session's storage per event and per snapshot, its readiness and its RSS (bench.mjs's storageTable, startupTable).
 */
export function axonComparison(root, report) {
  const dir = join(root, REPORTS_DIR, report);
  const run = REPORTS[report]?.runs?.[''];
  const figures = [];
  for (const name of suitesIn(dir)) {
    const suite = readJson(join(dir, name, 'suite.json'));
    if (suite.kind !== 'sessions') continue;
    const [wow, axon] = suite.arms.map(arm => arm.id);
    if (!/wow/.test(wow) || !/axon/.test(axon)) continue;
    const from = provenance(suite, `${report}/${name}/suite.json`, run, report);
    const suiteMeta = optionalFigureMeta(suite);
    const built = serverBuild(join(dir, name), wow);
    // The servers' build names the figure; the checkout that ran them, when another commit, is its harness.
    if (built && built !== from.commit)
      Object.assign(from, { commit: built, harness: from.commit });
    // An arm with a session whose store does not hold what its runs asked of it does not compare (D392 ④).
    const comparable = !(suite.sessions ?? []).some(
      session => session.correctness?.comparable === false,
    );
    const labels = [
      ...new Set(
        (suite.sweeps ?? []).map(sweep => sweep.label ?? sweep.scenario),
      ),
    ];
    for (const label of labels) {
      for (const key of ['peak', 'sustainable']) {
        const ratio = peakRatio(suite, label, key);
        if (!ratio) continue;
        const band = aaSpread(suite, label, key);
        const arms = Object.fromEntries(
          [wow, axon].map(id => [
            id,
            (suite.sweeps ?? [])
              .filter(
                sweep =>
                  sweep.arm === id &&
                  (sweep.label ?? sweep.scenario) === label &&
                  sweep.status === 'ok',
              )
              .map(sweep => round(sweep[key]?.throughput))
              .filter(Number.isFinite),
          ]),
        );
        figures.push({
          id: `axon.${name}.${label.replace(/\s+/g, '-').toLowerCase()}.${key}`,
          kind: 'ratio',
          measure: key,
          suite: name,
          store: 'postgres',
          nodes: 1,
          scenario: label.split(' ')[0],
          keys: label.split(' ')[1] ?? suite.distribution,
          lo: round(ratio.lo, 2),
          hi: round(ratio.hi, 2),
          bound: ratio.bound,
          band: round(band, 3),
          verdict: ratioVerdict(ratio, band, ['wow', 'axon']),
          comparable,
          wow: arms[wow],
          axon: arms[axon],
          ...suiteMeta,
          ...from,
        });
      }
    }
    for (const arm of [wow, axon]) {
      const sessions = (suite.sessions ?? []).filter(
        session => session.arm === arm && session.status === 'ok',
      );
      const stored = sessions.map(storageOf).filter(Boolean);
      const started = sessions
        .map(session => session.startup?.[0])
        .filter(Boolean);
      if (stored.length === 0 && started.length === 0) continue;
      figures.push({
        id: `footprint.${name}.${arm}`,
        kind: 'footprint',
        suite: name,
        arm: /axon/.test(arm) ? 'axon' : 'wow',
        store: 'postgres',
        bytesPerEvent: range(stored.map(s => s.bytesPerEvent)),
        bytesPerSnapshot: range(stored.map(s => s.bytesPerSnapshot)),
        readyMs: range(started.map(node => node.readyMs)),
        rssMbAtReady: range(started.map(node => node.rssKb / 1024)),
        ...suiteMeta,
        ...from,
      });
    }
  }
  return figures;
}

/** A session's event and snapshot tables per event and per snapshot, as bench.mjs's storageTable divides them. */
function storageOf(session) {
  const store = session.store;
  if (!store?.tables) return undefined;
  const bytes = kind =>
    store.tables
      .filter(table => table.kind === kind)
      .reduce((total, table) => total + table.totalBytes, 0);
  const events = Object.values(store.events ?? {}).reduce((a, b) => a + b, 0);
  return {
    bytesPerEvent: events > 0 ? bytes('events') / events : undefined,
    bytesPerSnapshot:
      store.snapshots > 0 ? bytes('snapshots') / store.snapshots : undefined,
  };
}

/** The least and the most of `values`, rounded; undefined when none is a number. */
function range(values) {
  const numbers = values.filter(Number.isFinite);
  if (numbers.length === 0) return undefined;
  return [round(Math.min(...numbers), 0), round(Math.max(...numbers), 0)];
}

/**
 * The measurement modes of a report's raw data (#8669): each suite's (`suite.json`'s `measurement`) and each
 * summary's (`summary.json`'s `mode`); data from before the modes is diagnostic. A report's top-level `diagnostic/`
 * directory is left out: it keeps labelled diagnostic re-runs of a clean report's sweeps beside it, never quoted.
 */
/** A report's directory of labelled diagnostic re-runs, beside its own data and never quoted. */
export const DIAGNOSTIC_RERUNS = 'diagnostic';

export function reportModes(root, report) {
  const modes = new Set();
  const walk = (dir, depth) => {
    if (depth > 4 || !existsSync(dir)) return;
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
      const path = join(dir, entry.name);
      if (entry.isDirectory()) {
        if (!(depth === 0 && entry.name === DIAGNOSTIC_RERUNS))
          walk(path, depth + 1);
      } else if (entry.name === 'suite.json')
        modes.add(readJson(path).measurement ?? 'diagnostic');
      else if (entry.name === 'summary.json' || entry.name === 'idle.json')
        modes.add(readJson(path).mode ?? 'diagnostic');
    }
  };
  walk(join(root, REPORTS_DIR, report), 0);
  return modes.size > 0 ? [...modes].sort() : ['diagnostic'];
}

/**
 * A report's headline: its name, its environment, its measurement mode, optional multi-VM environment metadata,
 * and its figures, each with its build, CPU model and source. A report whose data mixes modes is refused by name:
 * its figures would compare two (#8669).
 */
export function headlineOf(root, report) {
  const { environment, read } = REPORTS[report];
  const modes = reportModes(root, report);
  if (modes.length > 1) {
    throw new Error(
      `${report} mixes measurement modes (${modes.join(', ')}): a report's figures are of one mode`,
    );
  }
  const metadata = readEnvironmentMetadata(root, report);
  return {
    schema: SCHEMA,
    report,
    environment,
    ...(metadata ? { metadata } : {}),
    mode: modes[0],
    figures: read(root, report),
  };
}

/** Where a report's headline is, under the repository's root. */
export const headlinePath = report => `${REPORTS_DIR}/${report}/headline.json`;

/** A headline as its file holds it. */
export const headlineText = headline =>
  `${JSON.stringify(headline, null, 2)}\n`;

/**
 * The reports present in `root`: those registered in REPORTS (or a specific environment set via `{ environment }`)
 * whose directory the tree has.
 */
export const reportsIn = (root, { environment } = {}) => {
  const candidates = environment
    ? reportSet(environment)
    : Object.keys(REPORTS);
  return candidates.filter(report =>
    existsSync(join(root, REPORTS_DIR, report)),
  );
};

/**
 * Each report's headline.json as its data gives it, by path. docs-reference.mjs writes them with the pages
 * (`pnpm docs:reference`) and fails when one is not what its data gives.
 */
export function headlineFiles(root, options) {
  return Object.fromEntries(
    reportsIn(root, options).map(report => [
      headlinePath(report),
      headlineText(headlineOf(root, report)),
    ]),
  );
}

/** Writes each report's headline.json; with `check`, writes nothing and returns the reports whose file differs. */
export function writeHeadlines(root, { check = false } = {}) {
  const stale = [];
  for (const [path, expected] of Object.entries(headlineFiles(root))) {
    const actual = existsSync(join(root, path))
      ? readFileSync(join(root, path), 'utf8')
      : undefined;
    if (actual === expected) continue;
    stale.push(path.split('/').at(-2));
    if (!check) writeFileSync(join(root, path), expected);
  }
  return stale;
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const check = process.argv.includes('--check');
  const stale = writeHeadlines(process.cwd(), { check });
  if (check && stale.length > 0) {
    console.error(
      `headline.json is not what the report's data gives: ${stale.join(', ')}. Run node .github/scripts/bench-headline.mjs.`,
    );
    process.exitCode = 1;
  }
}
