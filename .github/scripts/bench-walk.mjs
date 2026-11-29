/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { ms, num, withProps } from './bench-common.mjs';

// The access walk suites of the `measure` kind (bench.sh measure --program=walk): their settings, runs and table.
// bench-measure.mjs runs them and re-exports these; it imports this file, never the other way.

// kind `measure`, measure `walk` (bench.sh measure --program=walk, AccessWalkBench): the access walk of the data set's
// accounts of `streams` streams each under `rate` E1 deposits a second, open loop, over `warmUp` and `measure` seconds;
// the shares of the share suites, and the aggregate counts the walk's measured rate extrapolates to.
export const WALK = {
  streams: 10,
  rate: 200,
  warmUp: 10,
  measure: 40,
  shares: [0.05, 0.1, 0.25],
  extrapolate: [100000, 1000000, 10000000],
  // A p99 this much above the highest run with nothing to walk is no harm: the larger of the two.
  noHarmMs: 1,
  noHarmShare: 0.1,
};

/**
 * A run of a walk suite: [arm] (the build and its properties), whether the second node has anything to [walk], the
 * deposits a second, and more of bench.sh's options. The node that seeds the history walks what it seeded at the
 * baseline's pace, or, on the head's build, with the whole share, so that the measured walk starts from it at once.
 */
function walkRun(arm, id, props, walk, more = {}) {
  return {
    arm: withProps(arm, id, props),
    walk,
    rate: WALK.rate,
    ...(arm.install === 'head' ? { seed: { 'wow.access.walk-share': 1 } } : {}),
    ...more,
  };
}

/**
 * The runs that choose the walk's default share: four runs of the baseline's build with nothing to walk among them
 * (main's A/A band), the baseline's walk at its default pace, and the head's walk at each of WALK.shares.
 */
export function walkShareRuns(head, base) {
  const shared = WALK.shares.map(share =>
    walkRun(
      head,
      `share-${Math.round(share * 100)}`,
      { 'wow.access.walk-share': share },
      true,
    ),
  );
  return [
    walkRun(base, 'none-1', {}, false),
    walkRun(base, 'base', {}, true),
    shared[0],
    walkRun(base, 'none-2', {}, false),
    shared[1],
    shared[2],
    walkRun(base, 'none-3', {}, false),
    walkRun(base, 'none-4', {}, false),
  ];
}

/**
 * The runs that judge the head's walk at its defaults, ABBA among four runs of the baseline's build with nothing to
 * walk (main's A/A band), every deposit into an account that keeps its attributes, so the walk is the only stamping:
 * the baseline's walk and the head's, twice each. Then, reported beside the verdict: the head's depositing into the
 * accounts it stamps first (`targets: first`), the same aggregates at once; both builds' depositing into accounts not
 * stamped (`targets: all`), each of which the `wow.access` subscription also stamps at its first deposit, as after a
 * change of the access schema; and the head's walk without deposits.
 */
export function walkRuns(head, base) {
  return [
    walkRun(base, 'none-1', {}, false),
    walkRun(base, 'base-1', {}, true),
    walkRun(head, 'head-1', {}, true),
    walkRun(base, 'none-2', {}, false),
    walkRun(head, 'head-2', {}, true),
    walkRun(base, 'base-2', {}, true),
    walkRun(base, 'none-3', {}, false),
    walkRun(base, 'none-4', {}, false),
    walkRun(head, 'head-same', {}, true, { targets: 'first' }),
    walkRun(head, 'head-follower', {}, true, { targets: 'all' }),
    walkRun(base, 'base-follower', {}, true, { targets: 'all' }),
    walkRun(head, 'head-idle', {}, true, { rate: 0 }),
  ];
}

/** The distinct arms of [runs], by id. */
export const armsOfRuns = runs => [
  ...new Map(runs.map(run => [run.arm.id, run.arm])).values(),
];

/** [seconds] as a duration of seconds, minutes, hours or days. */
const duration = seconds =>
  !Number.isFinite(seconds)
    ? '-'
    : seconds < 120
      ? `${num(seconds, 0)} s`
      : seconds < 7200
        ? `${num(seconds / 60, 0)} min`
        : seconds < 172800
          ? `${num(seconds / 3600, 1)} h`
          : `${num(seconds / 86400, 1)} d`;

/**
 * A walk suite's table: each run's walk (its share, how many it stamped over the measured window and at what rate, and
 * how long that rate takes to stamp each of WALK.extrapolate's counts), the E1 deposits' latencies under it, and what
 * the store's sessions waited on and the pool's peak over the window; then the verdict. Main's A/A band is the p99s of
 * the baseline's runs with nothing to walk; a run does no harm when its p99 is less than WALK.noHarmMs or
 * WALK.noHarmShare above the band's top, whichever is larger. A share suite
 * names the largest share within the band; the other suites judge the head's runs at their defaults.
 */
export function walkTables(suite) {
  const ok = suite.runs.filter(run => run.status === 'ok');
  const band = ok
    .filter(run => run.measure.walks === false)
    .map(run => run.measure.e1?.latencyMs?.p99)
    .filter(Number.isFinite);
  const top = band.length > 1 ? Math.max(...band) : undefined;
  // What is no harm: at most the larger of WALK.noHarmMs and WALK.noHarmShare above the band's top.
  const allowed =
    top === undefined
      ? undefined
      : top + Math.max(WALK.noHarmMs, top * WALK.noHarmShare);
  const p99Of = run => run.measure.e1?.latencyMs?.p99;
  const within = run =>
    allowed !== undefined &&
    Number.isFinite(p99Of(run)) &&
    p99Of(run) <= allowed;
  const rateOf = walk =>
    walk?.windowPerSecond > 0
      ? walk.windowPerSecond
      : walk?.aggregatesPerSecond;
  const counts = WALK.extrapolate.map(count =>
    count >= 1000000 ? `${count / 1000000}M` : `${count / 1000}k`,
  );
  const lines = [
    `| Run | Build | Share | Walked in the window | Aggregates/s | ${counts.join(' | ')} | E1/s | p50 | p99 | p99.9 | Failed | Within main's A/A band | Waits (samples) | Pool peak | CPU (JVM, store cores) |`,
    `| --- | --- | --- | --- | --- | ${counts.map(() => '---').join(' | ')} | --- | --- | --- | --- | --- | --- | --- | --- | --- |`,
  ];
  const arms = new Map(suite.arms.map(arm => [arm.id, arm]));
  for (const run of suite.runs) {
    const install = arms.get(run.arm)?.install ?? '';
    if (run.status !== 'ok') {
      lines.push(
        `| ${run.name} | ${install} | **${run.status}** |${' |'.repeat(counts.length + 13)}`,
      );
      continue;
    }
    const m = run.measure;
    const walk = m.walks ? m.walk : undefined;
    const latency = m.e1?.latencyMs ?? {};
    const failed = Object.values(m.e1?.failed ?? {}).reduce(
      (sum, n) => sum + n,
      0,
    );
    const rate = rateOf(walk);
    const share = !m.walks
      ? 'nothing to walk'
      : m.walkShare
        ? `${num(Number(m.walkShare) * 100, 0)}%`
        : install === 'base'
          ? 'none (walk-rate)'
          : 'default';
    const shareText = `${share}${{ first: ', same aggregates', all: ', deposits follow unstamped' }[m.targets] ?? ''}${m.rate === 0 ? ', no deposits' : ''}`;
    const walked = !walk
      ? ''
      : walk.completed
        ? `completed: ${num(walk.walked ?? 0, 0)} in ${num(walk.seconds, 1)} s`
        : `${num(walk.windowWalked ?? 0, 0)} in ${num(walk.windowSeconds, 1)} s`;
    const verdict =
      !m.e1 || !m.walks
        ? ''
        : top === undefined
          ? 'no band'
          : within(run)
            ? 'yes'
            : `**no** (${ms(p99Of(run))} > ${ms(allowed)}, ×${num(p99Of(run) / top, 1)})`;
    const waits = Object.entries(m.waits?.events ?? {})
      .slice(0, 3)
      .map(([wait, count]) => `${wait} ${count}`)
      .join(' · ');
    const pool = m.waits?.poolMax
      ? `${m.waits.poolMax.active ?? '-'} in use, ${m.waits.poolMax.pending ?? '-'} waiting of ${m.waits.poolMax.total ?? '-'}`
      : '';
    const gc = Number.isFinite(m.cpu?.gcMillis)
      ? ` (GC ${num(m.cpu.gcMillis, 0)} ms)`
      : '';
    const cpu = Number.isFinite(m.cpu?.jvmCores)
      ? `${num(m.cpu.jvmCores, 2)}, ${num(m.cpu.storeCores, 2)}${gc}`
      : '';
    const times = WALK.extrapolate.map(count =>
      walk && rate > 0 ? duration(count / rate) : '',
    );
    lines.push(
      `| ${run.name} | ${install} | ${shareText} | ${walked} | ${walk ? num(rate, 0) : ''} | ${times.join(' | ')} | ${m.rate || ''} | ${m.e1 ? ms(latency.p50) : ''} | ${m.e1 ? ms(p99Of(run)) : ''} | ${m.e1 ? ms(latency.p999) : ''} | ${m.e1 ? failed : ''} | ${verdict} | ${waits ? `${waits} (${m.waits.samples})` : ''} | ${pool} | ${cpu} |`,
    );
  }
  lines.push('');
  if (top === undefined) {
    lines.push('No verdict: the runs with nothing to walk did not both pass.');
    return lines;
  }
  lines.push(
    `Main's A/A band: E1 p99 ${band.map(ms).join(', ')} with nothing to walk. A p99 less than ${WALK.noHarmMs} ms or ${num(WALK.noHarmShare * 100, 0)}% above its top, whichever is larger, is no harm: at most ${ms(allowed)}.`,
  );
  const live = ok.filter(
    run =>
      run.measure.walks &&
      run.measure.e1 &&
      arms.get(run.arm)?.install === 'head',
  );
  if (suite.name.startsWith('access-walk-share')) {
    const passing = live
      .filter(run => run.measure.targets === 'stamped' && within(run))
      .map(run => Number(run.measure.walkShare))
      .filter(Number.isFinite);
    lines.push(
      passing.length > 0
        ? `Default share: ${num(Math.max(...passing) * 100, 0)}%, the largest within the band.`
        : '**No share is within the band.**',
    );
  } else {
    const judged = live.filter(
      run => run.measure.targets === 'stamped' && run.measure.rate > 0,
    );
    const worst = Math.max(...judged.map(p99Of).filter(Number.isFinite));
    lines.push(
      judged.length > 0 && judged.every(within)
        ? `Verdict: the head's walk keeps E1 p99 within main's A/A band (${judged.map(run => ms(p99Of(run))).join(', ')}).`
        : judged.length > 0
          ? `Verdict: **outside** main's A/A band, by ${ms(worst - allowed)} at worst (${judged.map(run => ms(p99Of(run))).join(', ')} against at most ${ms(allowed)}).`
          : 'No verdict: no run of the head walked under deposits.',
    );
  }
  return lines;
}
