/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { appendFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';
import {
  AFTER_N_BUILDS,
  afterNBuilds,
  codecovClients,
  reportState,
  retryable,
  retrying,
} from './codecov-report.mjs';

// Coverage must not drift down over time: the nightly's full ci.yml run on
// main (nightly.yml dispatches it, and a dispatch runs every scope) compares
// its commit's coverage, overall and per flag, with the nightly of a week
// earlier, and fails on a drop of more than half a point overall or one point
// on any flag (ci.yml's coverage-trend job):
//
//   HEAD_SHA=<sha> GITHUB_REPOSITORY=<owner/repo> GITHUB_TOKEN=<token> \
//     node .github/scripts/coverage-trend.mjs
//
// Pull requests judge only their changed lines (patch-coverage.mjs), so a
// slow loss across many of them shows here. Both totals come from Codecov,
// which holds every nightly's report; the week-old one is the newest dispatch
// of ci.yml on main at least seven days older whose Codecov report is complete
// (so an ongoing drop or an unrelated failed job does not age the base). The
// nightly's own report is read once Codecov holds every flag's sessions
// (codecov-report.mjs), at most 20 minutes after its uploads. The older
// report is complete by the codecov.yml of its own commit, which asked for as
// many sessions as that run had shards; the base is never the head itself, and
// a commit with no codecov.yml, or one whose counts do not parse, is passed
// over with a warning (any other failure to read it fails). With no week-old nightly the job
// fails: a gate that cannot find its input does not pass on it. A flag the
// older report lacks is shown and not compared.
//
// Each total is read up to three times while Codecov answers a 5xx or 429 or
// does not answer (codecov-report.mjs's `retrying`). A total still unanswered,
// or a flag of the nightly's own report whose totals Codecov did not answer
// until the wait's end (its uploads all in; the night's overall, which holds
// its sessions, is then left out too), is left out like a total the report
// lacks, and named in the summary and a warning; the flags that were
// read are judged as ever. When no total could be compared and one went
// unanswered, nothing was judged, so the job fails, as it does when Codecov
// does not hold the report in time.

export const OVERALL_DROP = 0.5;
export const FLAG_DROP = 1;
export const WEEK_MS = 7 * 24 * 60 * 60_000;

// Round percentage subtraction so IEEE-754 noise (e.g. 82.34 - 82.84 = -0.5000000000000071)
// never fails a drop of exactly the limit.
const roundedDelta = (current, previous) =>
  Number((current - previous).toFixed(6));

/**
 * Whether an `integration` flag dip reflects denominator dilution rather than
 * lost integration coverage: `overall` and `jvm-unit` both stayed within their
 * limits, and `integration` instrumented lines grew while covered hits did not
 * drop (e.g. a week of unit-tested additions in non-container modules).
 */
function isIntegrationDilution({ now, then, overallDrop, flagDrop }) {
  if (now.overall == null || then.overall == null) return false;
  if (-roundedDelta(now.overall, then.overall) > overallDrop) return false;
  const unitNow = now.flags?.['jvm-unit'];
  const unitThen = then.flags?.['jvm-unit'];
  if (unitNow == null || unitThen == null) return false;
  if (-roundedDelta(unitNow, unitThen) > flagDrop) return false;
  const nowCounts = now.counts?.integration;
  const thenCounts = then.counts?.integration;
  if (
    typeof nowCounts?.lines !== 'number' ||
    typeof thenCounts?.lines !== 'number' ||
    typeof nowCounts?.hits !== 'number' ||
    typeof thenCounts?.hits !== 'number'
  )
    return false;
  return (
    nowCounts.lines > thenCounts.lines && nowCounts.hits >= thenCounts.hits
  );
}

/**
 * The comparison of `now` with `then` (each `{ overall, flags: { flag: % },
 * counts?: { flag: { lines, hits } } }`, a missing total null, and
 * `unavailable`: the names of the totals Codecov did not answer for).
 */
export function compareTotals({
  now,
  then,
  overallDrop = OVERALL_DROP,
  flagDrop = FLAG_DROP,
}) {
  const rows = [];
  const drops = [];
  const warnings = [];
  const row = (name, current = null, previous = null, limit) => {
    if (current == null || previous == null) {
      rows.push({ name, current, previous, change: null });
      return;
    }
    const change = roundedDelta(current, previous);
    rows.push({ name, current, previous, change });
    if (-change > limit) {
      if (
        name === 'integration' &&
        isIntegrationDilution({ now, then, overallDrop, flagDrop })
      ) {
        const lineDelta =
          now.counts.integration.lines - then.counts.integration.lines;
        const hitDelta =
          now.counts.integration.hits - then.counts.integration.hits;
        warnings.push(
          `${name} ${previous.toFixed(2)}% → ${current.toFixed(2)}% (${change.toFixed(2)} points, denominator dilution: lines +${lineDelta}, hits +${hitDelta})`,
        );
      } else {
        drops.push(
          `${name} ${previous.toFixed(2)}% → ${current.toFixed(2)}% (${change.toFixed(2)} points, more than ${limit})`,
        );
      }
    }
  };
  row('overall', now.overall, then.overall, overallDrop);
  for (const flag of Object.keys(now.flags))
    row(flag, now.flags[flag], then.flags[flag], flagDrop);
  const unavailable = [
    ...(now.unavailable ?? []).map(name => `${name} (now)`),
    ...(then.unavailable ?? []).map(name => `${name} (a week ago)`),
  ];
  const nothingCompared =
    unavailable.length > 0 && rows.every(({ change }) => change == null);
  const verdict = drops.length
    ? `coverage dropped over the week: ${drops.join('; ')}`
    : nothingCompared
      ? 'nothing was compared over the week'
      : 'no drop over the week beyond the limits';
  const parts = [verdict];
  if (warnings.length) parts.push(`advisory: ${warnings.join('; ')}`);
  if (unavailable.length)
    parts.push(`Codecov did not answer for: ${unavailable.join(', ')}`);
  return {
    state: drops.length || nothingCompared ? 'failed' : 'passed',
    rows,
    warnings,
    unavailable,
    message: parts.join('; '),
  };
}

/**
 * A commit's totals, overall and per flag, read together: a total `totalsOf`
 * fails retryably for is null and named in `unavailable`; any other failure is
 * thrown. `totalsOf` may return a percentage number, null, or an object
 * `{ coverage, lines, hits }` (from `totalsWithSessionsOf`). The `unanswered`
 * flags (those the wait could not check) are not read: null and named.
 */
export async function readTotals({
  sha,
  totalsOf,
  flags = Object.keys(AFTER_N_BUILDS),
  unanswered = [],
}) {
  const names = ['overall', ...flags];
  const failed = new Set(unanswered);
  const counts = {};
  const values = await Promise.all(
    names.map(async (name, index) => {
      if (failed.has(name)) return null;
      try {
        const answer = await totalsOf(sha, index === 0 ? undefined : name);
        if (answer != null && typeof answer === 'object') {
          if (
            typeof answer.lines === 'number' &&
            typeof answer.hits === 'number'
          )
            counts[name] = { lines: answer.lines, hits: answer.hits };
          return answer.coverage ?? null;
        }
        return answer;
      } catch (error) {
        if (!retryable(error)) throw error;
        failed.add(name);
        return null;
      }
    }),
  );
  return {
    overall: values[0],
    flags: Object.fromEntries(flags.map((flag, i) => [flag, values[i + 1]])),
    ...(Object.keys(counts).length ? { counts } : {}),
    unavailable: names.filter(name => failed.has(name)),
  };
}

/** The runs of a page, and the most pages GitHub answers of one query (1,000 runs). */
const RUNS_PER_PAGE = 100;
const RUN_PAGES = 10;

/**
 * The completed `workflow_dispatch` runs of `ci.yml` on `main` created by
 * `before` (a time in ms), newest first, read a page at a time as they are
 * asked for, through `retrying` so a transient GitHub 5xx, 429 or timeout does
 * not fail the job.
 */
export async function* readRuns({
  repository,
  before,
  api,
  sleep,
  log = () => {},
}) {
  const read = retrying(api, { sleep, log });
  const created = encodeURIComponent(
    `<=${new Date(before).toISOString().replace(/\.\d+Z$/, 'Z')}`,
  );
  for (let page = 1; page <= RUN_PAGES; page++) {
    const { workflow_runs: runs } = await read(
      `https://api.github.com/repos/${repository}/actions/workflows/ci.yml/runs?branch=main&event=workflow_dispatch&status=completed&created=${created}&per_page=${RUNS_PER_PAGE}&page=${page}`,
    );
    yield* runs;
    if (runs.length < RUNS_PER_PAGE) return;
  }
}

/** A codecov.yml that does not name its flags' counts in a way they can be read. */
export class CountsUnreadable extends Error {}

/**
 * The sessions per flag the codecov.yml of commit `sha` asks for: what a
 * complete report of that commit holds, whatever today's shards are.
 */
export async function buildsOf({ repository, sha, api, sleep, log }) {
  const { content } = await retrying(api, { sleep, log })(
    `https://api.github.com/repos/${repository}/contents/codecov.yml?ref=${sha}`,
  );
  let builds;
  try {
    builds = afterNBuilds(Buffer.from(content, 'base64').toString('utf8'));
  } catch (error) {
    throw new CountsUnreadable(`codecov.yml of ${sha}: ${error.message}`);
  }
  if (Object.keys(builds).length === 0)
    throw new CountsUnreadable(
      `codecov.yml of ${sha} names no flag's after_n_builds`,
    );
  return builds;
}

/**
 * Whether Codecov holds a commit's complete report: delegates to `reportState`,
 * treating a 404 (a commit Codecov never received an upload for) as incomplete
 * and rethrowing any other error.
 */
export async function hasCompleteReport({
  sha,
  uploadsOf,
  totalsWithSessionsOf,
  builds = AFTER_N_BUILDS,
}) {
  try {
    return (await reportState({ sha, uploadsOf, totalsWithSessionsOf, builds }))
      .complete;
  } catch (error) {
    if (error?.status === 404) return false;
    throw error;
  }
}

/**
 * The newest completed run of `runs` (newest first, an iterable or an async
 * one) at least a week before `at` whose Codecov report is complete
 * (`hasReport(sha)`), or null. Each commit is tried at most once: a nightly
 * whose conclusion is not `success` (for instance because `coverage-trend`
 * failed on an ongoing drop, or an unrelated job failed) still qualifies once
 * Codecov holds its full report.
 */
export async function weekOld(runs, at, hasReport) {
  const seen = new Set();
  for await (const run of runs) {
    if (run.status && run.status !== 'completed') continue;
    if (!(Date.parse(run.created_at) <= at - WEEK_MS)) continue;
    if (!run.head_sha || seen.has(run.head_sha)) continue;
    seen.add(run.head_sha);
    if (await hasReport(run.head_sha)) return run;
  }
  return null;
}

/**
 * The base of the week's comparison (`weekOld`): the newest nightly of `runs`
 * a week before `at`, never `head` itself, whose Codecov report is complete by
 * the sessions its own commit's codecov.yml asks for (`buildsOf`). A commit
 * that has no codecov.yml (404), or one whose counts do not parse, is passed
 * over with a warning; any other failure to read it (an outage past the
 * retries, a refused token) fails the search, as a Codecov failure does: a
 * base moved a week back would compare the wrong week.
 */
export async function findBase({
  runs,
  at,
  head,
  repository,
  api,
  uploadsOf,
  totalsWithSessionsOf,
  sleep,
  log = () => {},
}) {
  return weekOld(runs, at, async sha => {
    if (sha === head) return false;
    let builds;
    try {
      builds = await buildsOf({ repository, sha, api, sleep, log });
    } catch (error) {
      if (error?.status !== 404 && !(error instanceof CountsUnreadable))
        throw error;
      log(`::warning::${sha} is passed over as a base: ${error.message}`);
      return false;
    }
    return hasCompleteReport({ sha, uploadsOf, totalsWithSessionsOf, builds });
  });
}

/**
 * The week's comparison of `head` with `base`, each total read through
 * `retrying` (`sleep` waits between the tries). The `unanswered` flags of the
 * head (the wait could not check them) are not read, nor is the head's
 * overall total, which holds their sessions unchecked: each is named.
 */
export async function trend({
  head,
  base,
  totalsOf,
  flags,
  unanswered = [],
  sleep,
  log = () => {},
}) {
  const read = retrying(totalsOf, { sleep, log });
  return compareTotals({
    now: await readTotals({
      sha: head,
      totalsOf: read,
      flags,
      unanswered: unanswered.length ? ['overall', ...unanswered] : [],
    }),
    then: await readTotals({ sha: base, totalsOf: read, flags }),
  });
}

/** The job's annotations of a comparison: warnings, then an error. */
export function annotations(result) {
  return [
    ...(result.warnings ?? []).map(warning => `::warning::${warning}`),
    ...(result.unavailable?.length
      ? [
          `::warning::Codecov did not answer for: ${result.unavailable.join(', ')}`,
        ]
      : []),
    ...(result.state === 'passed' ? [] : [`::error::${result.message}`]),
  ];
}

/**
 * Polls `complete()` (a boolean, or `reportState`'s `{ complete, unanswered }`)
 * until the report is complete with every flag answered, or the deadline. At
 * the deadline, a report complete but for `unanswered` flags is returned as
 * it is; `error` is the last poll's failure, if it failed.
 */
export async function waitForReport({
  complete,
  sleep,
  now = () => Date.now(),
  intervalMs = 30_000,
  timeoutMs = 20 * 60_000,
  log = () => {},
}) {
  const deadline = now() + timeoutMs;
  for (;;) {
    let state;
    try {
      const answer = await complete();
      state =
        typeof answer === 'object' && answer !== null
          ? {
              complete: answer.complete,
              unanswered: answer.unanswered ?? [],
              error: null,
            }
          : { complete: answer === true, unanswered: [], error: null };
    } catch (error) {
      state = { complete: false, unanswered: [], error };
    }
    if (state.complete && state.unanswered.length === 0) return state;
    if (now() + intervalMs > deadline) return state;
    log(
      state.complete
        ? `Codecov did not answer for: ${state.unanswered.join(', ')}; waiting`
        : "Codecov does not hold every flag's sessions yet; waiting",
    );
    await sleep(intervalMs);
  }
}

/** The comparison as a Markdown table, for the job summary. */
export function table(result, head, base) {
  const format = value => (value == null ? '–' : `${value.toFixed(2)}%`);
  return `${[
    `### Coverage over the week: ${result.state}`,
    '',
    `${base.slice(0, 10)} (a week ago) → ${head.slice(0, 10)}`,
    '',
    '| | a week ago | now | change |',
    '|---|---|---|---|',
    ...result.rows.map(
      ({ name, current, previous, change }) =>
        `| ${name} | ${format(previous)} | ${format(current)} | ${change == null ? '–' : change.toFixed(2)} |`,
    ),
    '',
    result.message,
  ].join('\n')}\n`;
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const { HEAD_SHA, GITHUB_REPOSITORY, GITHUB_TOKEN, GITHUB_STEP_SUMMARY } =
    process.env;
  if (!/^[0-9a-f]{40}$/.test(HEAD_SHA ?? '') || !GITHUB_REPOSITORY)
    throw new Error('HEAD_SHA and GITHUB_REPOSITORY are required');
  const { api, uploadsOf, totalsWithSessionsOf } = codecovClients({
    repository: GITHUB_REPOSITORY,
    token: GITHUB_TOKEN,
  });
  const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
  const log = message => console.log(message);
  const at = Date.now();
  const runs = readRuns({
    repository: GITHUB_REPOSITORY,
    before: at - WEEK_MS,
    api,
    sleep,
    log,
  });
  const base = await findBase({
    runs,
    at,
    head: HEAD_SHA,
    repository: GITHUB_REPOSITORY,
    api,
    uploadsOf: retrying(uploadsOf, { sleep, log }),
    totalsWithSessionsOf,
    sleep,
    log,
  });
  if (!base) {
    console.error(
      '::error::no nightly of a week ago has a complete Codecov report, so nothing can be compared: see the nightlies passed over above, and why the uploads of the others are missing',
    );
    process.exit(1);
  }
  const waited = await waitForReport({
    complete: () =>
      reportState({
        sha: HEAD_SHA,
        uploadsOf,
        totalsWithSessionsOf,
      }),
    sleep,
    log,
  });
  if (!waited.complete) {
    const last = waited.error
      ? ` (its last answer: ${waited.error.message})`
      : '';
    console.error(
      `::error::Codecov does not hold every flag's sessions of ${HEAD_SHA} 20 minutes after the uploads${last}; rerun the coverage-trend job once it does`,
    );
    process.exit(1);
  }
  const result = await trend({
    head: HEAD_SHA,
    base: base.head_sha,
    totalsOf: totalsWithSessionsOf,
    unanswered: waited.unanswered,
    sleep,
    log,
  });
  const text = table(result, HEAD_SHA, base.head_sha);
  console.log(text);
  if (GITHUB_STEP_SUMMARY) appendFileSync(GITHUB_STEP_SUMMARY, text);
  for (const line of annotations(result))
    (line.startsWith('::error::') ? console.error : console.log)(line);
  if (result.state !== 'passed') process.exit(1);
}
