/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { existsSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import {
  anomalyTable,
  bench,
  labelOf,
  ms,
  num,
  propsText,
  quantile,
  readJson,
  readJsonIfThere,
  roundOrder,
  spread,
} from './bench-common.mjs';
import {
  renderSink,
  runSink,
  sinkAnomalies,
  SINK_PROGRAMS,
} from './bench-sink.mjs';
import {
  IDLE_PROGRAMS,
  idleAnomalies,
  renderIdle,
  runIdle,
} from './bench-idle-suites.mjs';
import { RAW_PROGRAMS, rawAnomalies, renderRaw, runRaw } from './bench-raw.mjs';
import { WALK, walkTables } from './bench-walk.mjs';

export {
  WALK,
  armsOfRuns,
  walkRuns,
  walkShareRuns,
  walkTables,
} from './bench-walk.mjs';

// The `measure` kind of bench.mjs's suites, run through bench.sh's `measure` command: its programs' settings, runs,
// results, tables and anomalies. It imports bench-common.mjs, bench-sink.mjs, bench-raw.mjs and bench-walk.mjs (the
// walk suites' settings, runs and table, which it re-exports), never bench.mjs, which imports it.

// kind `measure`: rounds of one run of each arm, ABBA, through bench.sh's `measure` command, each sending every query
// `warmUpRuns` times untimed, then `runs` times timed; a difference within the A/A band (the spread of an arm's two
// runs) is no result (D392 ③).
export const MEASURE = { runs: 200, warmUpRuns: 20, rounds: 2 };

/**
 * A `measure` run's results from bench.sh's --out [dir] (measure.json and the files it names): per query, each timed
 * answer's milliseconds and HTTP status (`statuses`: how many were answered with each status other than 200), the
 * answer's size (rows, the count, groups), and ClickHouse's query log of the timed queries; undefined when
 * measure.json is missing. The percentiles are of the 200s alone: [failedQueries] says whether they hold.
 */
export function readMeasure(dir) {
  const manifest = readJsonIfThere(join(dir, 'measure.json'));
  if (!manifest) return undefined;
  const shapes = {};
  for (const shape of manifest.shapes) {
    const lines = existsSync(join(dir, `${shape}.times`))
      ? readFileSync(join(dir, `${shape}.times`), 'utf8')
          .split('\n')
          .filter(Boolean)
      : [];
    const timed = lines.map(line => {
      const [code, seconds] = line.trim().split(/\s+/);
      return { code: Number(code), ms: Number(seconds) * 1000 };
    });
    const ok = timed.filter(it => it.code === 200).map(it => it.ms);
    const statuses = {};
    for (const it of timed)
      if (it.code !== 200) statuses[it.code] = (statuses[it.code] ?? 0) + 1;
    const answer = readJsonIfThere(join(dir, `${shape}.json`));
    const log = existsSync(join(dir, `${shape}.log.jsonl`))
      ? readFileSync(join(dir, `${shape}.log.jsonl`), 'utf8')
          .split('\n')
          .filter(Boolean)
          .map(line => JSON.parse(line))
      : [];
    const median = values => quantile(values, 0.5);
    shapes[shape] = {
      timed: timed.length,
      failed: timed.length - ok.length,
      statuses,
      p50: quantile(ok, 0.5),
      p95: quantile(ok, 0.95),
      p99: quantile(ok, 0.99),
      answer: Array.isArray(answer)
        ? answer.length
        : (answer?.count ?? answer?.list?.length ?? null),
      clickhouse: {
        queries: log.length,
        durationMs: median(log.map(it => Number(it.query_duration_ms))),
        readRows: median(log.map(it => Number(it.read_rows))),
        readBytes: median(log.map(it => Number(it.read_bytes))),
        memory: median(log.map(it => Number(it.memory_usage))),
      },
    };
  }
  return { runs: manifest.runs, warmUpRuns: manifest.warmUpRuns, shapes };
}

/**
 * Why the timed queries of a `measure` run's results ([measured], as [readMeasure] reads them) do not hold, one entry a
 * query: how many of its timed queries were answered other than 200, by status, or that none was timed; empty when
 * every timed query was answered 200. A run with any is a failed run, never one whose figures are of the answers that
 * happened to succeed: a dataset its node refused (409) answered every query so, measured nothing, and passed (#7424).
 */
export function failedQueries(measured) {
  return Object.entries(measured.shapes).flatMap(([name, shape]) => {
    if (shape.timed === 0) return [`${name}: no timed query`];
    if (shape.failed === 0) return [];
    const statuses = Object.entries(shape.statuses ?? {})
      .map(([code, count]) => `${code} (${count})`)
      .join(', ');
    return [
      `${name}: ${shape.failed} of ${shape.timed} timed queries answered ${statuses}`,
    ];
  });
}

/**
 * A `measure` suite's tables: per query, each arm's p50, p95 and p99 (the median of its runs'), its A/A band (the
 * spread of its runs' p50s), the second arm's p50 against the first's, and ClickHouse's work for one query. The ratio
 * is judged by the larger arm's band, and only when each arm has two good runs: with fewer nothing measured the noise.
 */
export function measureTables(suite) {
  const [a, b] = suite.arms.map(arm => arm.id);
  const ok = suite.runs.filter(run => run.status === 'ok');
  const shapes = [
    ...new Set(ok.flatMap(run => Object.keys(run.measure.shapes))),
  ];
  const of = (arm, shape, key) =>
    ok
      .filter(run => run.arm === arm)
      .map(run => run.measure.shapes[shape]?.[key])
      .filter(Number.isFinite);
  const med = values => quantile(values, 0.5);
  const lines = [
    `Each query sent ${suite.warmUpRuns ?? '?'} times untimed, then ${suite.measureRuns ?? '?'} times timed (curl's total time), a run of each arm a round, ABBA.`,
    '',
    `| Query | Arm | p50 | p95 | p99 | A/A band | Failed | Answer |`,
    '| --- | --- | --- | --- | --- | --- | --- | --- |',
  ];
  for (const shape of shapes) {
    for (const arm of [a, b]) {
      const p50s = of(arm, shape, 'p50');
      const answer = ok.find(run => run.arm === arm)?.measure.shapes[shape]
        ?.answer;
      lines.push(
        `| ${shape} | ${arm} | ${ms(med(p50s))} | ${ms(med(of(arm, shape, 'p95')))} | ${ms(med(of(arm, shape, 'p99')))} | ${p50s.length > 1 ? `${num(spread(p50s) * 100)}%` : '-'} | ${of(arm, shape, 'failed').reduce((x, y) => x + y, 0)} | ${answer ?? '-'} |`,
      );
    }
  }
  lines.push(
    '',
    `| Query | ${b} p50 / ${a} p50 | Within the A/A band | ClickHouse ${a}: ms, rows, bytes, memory | ClickHouse ${b}: ms, rows, bytes, memory |`,
    '| --- | --- | --- | --- | --- |',
  );
  for (const shape of shapes) {
    const first = of(a, shape, 'p50');
    const second = of(b, shape, 'p50');
    const ratio = med(second) / med(first);
    const band =
      first.length >= 2 && second.length >= 2
        ? Math.max(spread(first), spread(second))
        : undefined;
    const within =
      band === undefined
        ? 'undetermined (fewer than two good runs an arm)'
        : Math.abs(ratio - 1) <= band
          ? 'yes: no conclusion'
          : 'no';
    const clickhouse = arm => {
      const work = ok
        .filter(run => run.arm === arm)
        .map(run => run.measure.shapes[shape]?.clickhouse)
        .filter(Boolean);
      const m = key => med(work.map(it => it[key]).filter(Number.isFinite));
      return `${num(m('durationMs'), 0)} ms, ${num(m('readRows'), 0)}, ${num(m('readBytes'), 0)}, ${num(m('memory'), 0)}`;
    };
    lines.push(
      `| ${shape} | ${Number.isFinite(ratio) ? `×${num(ratio, 2)}` : '-'} | ${Number.isFinite(ratio) ? within : '-'} | ${clickhouse(a)} | ${clickhouse(b)} |`,
    );
  }
  return lines;
}

/** The `program` of a `measure` suite run through bench.sh's --program: its `measure` but `dataset-access`, the default. */
export const programOf = definition =>
  definition.measure && definition.measure !== 'dataset-access'
    ? { program: definition.measure }
    : {};

/** The anomalies of a `measure` suite, as [anomalies] lists them. */
export function measureAnomalies(suite) {
  if (SINK_PROGRAMS.includes(suite.program)) return sinkAnomalies(suite);
  if (RAW_PROGRAMS.includes(suite.program)) return rawAnomalies(suite);
  if (IDLE_PROGRAMS.includes(suite.program)) return idleAnomalies(suite);
  const rows = [];
  if (suite.kind === 'measure' && suite.program === 'walk') {
    // A run that failed, and deposits that failed: that run's numbers do not hold.
    for (const run of suite.runs) {
      const row = (kind, detail) =>
        rows.push({
          suite: labelOf(suite),
          run: run.name,
          context: 'walk',
          kind,
          detail,
        });
      if (run.status === 'failed')
        row('run failed', 'bench.sh failed; see the job log');
      if (run.status !== 'ok') continue;
      const failed = Object.entries(run.measure.e1?.failed ?? {});
      if (failed.length > 0)
        row(
          'deposits failed',
          failed.map(([kind, count]) => `${kind} ${count}`).join(', '),
        );
      const walk = run.measure.walks ? run.measure.walk : undefined;
      if (walk && !walk.completed && !(walk.windowWalked > 0))
        row('walk stalled', 'the walk stamped none over the measured window');
    }
    return rows;
  }
  if (suite.kind === 'measure') {
    // A run that failed: bench.sh, or its timed queries (any answered other than 200, or none timed), which fail the
    // run ([failedQueries]); the tables are of the runs that held.
    for (const run of suite.runs.filter(it => it.status === 'failed')) {
      const row = (context, kind, detail) =>
        rows.push({
          suite: labelOf(suite),
          run: run.name,
          context,
          kind,
          detail,
        });
      if (!run.measure) {
        row('measure', 'run failed', 'bench.sh failed; see the job log');
        continue;
      }
      for (const failure of failedQueries(run.measure)) {
        const [shape, detail] = failure.split(/: (.*)/s);
        row(shape, 'failed queries', detail);
      }
    }
    return rows;
  }
}

/** The Markdown summary of a `measure` suite, [definition] its SUITES entry, as [renderSuite] writes it. */
export function renderMeasure(suite, definition) {
  if (SINK_PROGRAMS.includes(suite.program))
    return renderSink(suite, definition);
  if (RAW_PROGRAMS.includes(suite.program)) return renderRaw(suite, definition);
  if (IDLE_PROGRAMS.includes(suite.program))
    return renderIdle(suite, definition);
  if (suite.kind === 'measure' && suite.program === 'walk') {
    const lines = [
      `## ${labelOf(suite)}`,
      '',
      definition?.answers ?? '',
      '',
      `Runner: ${suite.runner?.cpu ?? '?'}, ${suite.runner?.cores ?? '?'} cores. ${num(suite.accounts ?? 0, 0)} accounts of ${WALK.streams} streams; E1 at ${WALK.rate}/s, open loop, warm-up ${WALK.warmUp} s, measured ${WALK.measure} s; the runs in this order, on one runner.`,
      '',
      ...walkTables(suite),
      '',
    ];
    const found = anomalyTable(measureAnomalies(suite));
    if (found.length > 0) lines.push('Anomalies:', '', ...found, '');
    if (suite.failures > 0)
      lines.push(`**${suite.failures} run(s) failed**; see the job log.`, '');
    return `${lines.join('\n')}\n`;
  }
  if (suite.kind === 'measure') {
    const lines = [
      `## ${labelOf(suite)}`,
      '',
      definition?.answers ?? '',
      '',
      `Runner: ${suite.runner?.cpu ?? '?'}, ${suite.runner?.cores ?? '?'} cores.`,
      '',
      ...suite.arms.map(
        arm =>
          `- \`${arm.id}\`: ${arm.props ? propsText(arm.props) : 'as built'}`,
      ),
      '',
      ...measureTables(suite),
      '',
    ];
    const found = anomalyTable(measureAnomalies(suite));
    if (found.length > 0) lines.push('Anomalies:', '', ...found, '');
    if (suite.failures > 0)
      lines.push(`**${suite.failures} run(s) failed**; see the job log.`, '');
    return `${lines.join('\n')}\n`;
  }
}

/** Runs a `measure` suite into [suite], as [runSuite] runs it: [context] holds the run's settings and its save. */
export function runMeasure(
  definition,
  suite,
  { benchPath, installs, out, data, cpuset, rounds, arms, save },
) {
  if (RAW_PROGRAMS.includes(definition.measure)) {
    runRaw(definition, suite, { benchPath, out, cpuset, arms, installs, save });
  } else if (IDLE_PROGRAMS.includes(definition.measure)) {
    runIdle(definition, suite, {
      benchPath,
      out,
      cpuset,
      arms,
      installs,
      save,
    });
  } else if (SINK_PROGRAMS.includes(definition.measure)) {
    runSink(definition, suite, {
      benchPath,
      out,
      cpuset,
      arms,
      installs,
      save,
    });
  } else if (definition.measure === 'walk') {
    for (const spec of definition.runs) {
      const runName = spec.arm.id;
      const run = { name: runName, arm: spec.arm.id, status: 'failed' };
      if (spec.arm.install === 'base' && !installs.base) {
        // No baseline given: the head's runs alone.
        run.status = 'unavailable';
        suite.runs.push(run);
        save();
        continue;
      }
      const dir = join(out, runName);
      const status = bench(
        benchPath,
        [
          'measure',
          '--program=walk',
          `--backend=${spec.arm.backend}`,
          ...(installs[spec.arm.install]
            ? [`--install=${installs[spec.arm.install]}`]
            : []),
          `--aggregates=${data.accounts}`,
          `--streams=${WALK.streams}`,
          `--walk=${spec.walk ? 'yes' : 'none'}`,
          ...(spec.targets ? [`--targets=${spec.targets}`] : []),
          `--rate=${spec.rate}`,
          `--warm-up=${WALK.warmUp}`,
          `--measure=${WALK.measure}`,
          ...Object.entries(spec.seed ?? {}).map(
            ([key, value]) => `--seed.${key}=${value}`,
          ),
          ...(cpuset.server ? [`--server-cpus=${cpuset.server}`] : []),
          `--out=${dir}`,
        ],
        spec.arm.props,
      );
      const file = join(dir, 'measure.json');
      if (status === 0 && existsSync(file)) {
        run.status = 'ok';
        run.measure = readJson(file);
      } else if (status === 3) {
        // A build older than AccessWalkBench: nothing to compare, not a failure.
        run.status = 'unavailable';
      } else {
        suite.failures++;
      }
      suite.runs.push(run);
      save();
    }
  } else {
    suite.measureRuns = MEASURE.runs;
    suite.warmUpRuns = MEASURE.warmUpRuns;
    for (let round = 0; round < Math.max(rounds, MEASURE.rounds); round++) {
      for (const arm of roundOrder(arms, round)) {
        const runName = `${round + 1}-${arm.id}`;
        const dir = join(out, runName);
        const status = bench(
          benchPath,
          [
            'measure',
            `--backend=${arm.backend}`,
            `--runs=${MEASURE.runs}`,
            `--warm-up-runs=${MEASURE.warmUpRuns}`,
            ...(arm.args ?? []),
            ...(cpuset.server ? [`--server-cpus=${cpuset.server}`] : []),
            `--out=${dir}`,
          ],
          arm.props,
        );
        const run = { name: runName, arm: arm.id, round, status: 'failed' };
        const measured = status === 0 ? readMeasure(dir) : undefined;
        const failed = measured ? failedQueries(measured) : [];
        if (measured) run.measure = measured;
        if (measured && failed.length === 0) {
          run.status = 'ok';
        } else {
          if (failed.length > 0) run.failure = failed.join('; ');
          suite.failures++;
        }
        suite.runs.push(run);
        save();
      }
    }
  }
}
