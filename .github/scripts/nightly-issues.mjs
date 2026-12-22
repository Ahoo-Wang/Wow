/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { execFileSync } from 'node:child_process';
import { pathToFileURL } from 'node:url';
import { testedInFull } from './ci-run.mjs';
import { fetchJson, fetchPages, JOBS_PER_PAGE } from './release-admission.mjs';

// What failed though no change explains it opens an issue by itself
// (CONTRIBUTING.md, "How the rules correct themselves"), labelled
// `nightly-failure`:
//
// - `Nightly: <workflow> failed`, for a workflow that nightly.yml dispatches:
//   it went red on main, or left no finished run though main had moved. A
//   dispatch by hand counts as well.
// - `Failing test: <name>`, for a test that ci.yml's log names: it was red on
//   main, or passed in a pull request only on a re-run of the same commit. A
//   person who meets it first files it under that title (CONTRIBUTING.md).
//
// A later failure comments on the issue, or opens it again. Green closes it
// only once someone who may write here has named the cause after the last
// failure; for a test, green is a sweep that did not meet it.
//
//   [GH_REPO=<owner/repo>] node .github/scripts/nightly-issues.mjs [--dry-run]
//
// nightly-issues.yml sweeps on a schedule, because GitHub sends no event for a
// run that a workflow dispatched. Each sweep reads the last WINDOW anew and
// leaves out the runs that the issue names, so that one that fails loses
// nothing. `--dry-run` prints what it would write.

export const LABEL = 'nightly-failure';

/** The workflows nightly.yml dispatches, in its order: each night, and the last one on Saturdays. */
export const WORKFLOWS = [
  'soak.yml',
  'mongo-cluster.yml',
  'ga-e2e.yml',
  'typescript-storybook-browsers.yml',
  'ci.yml',
  'migration-rehearsal.yml',
];
const WEEKLY = WORKFLOWS.at(-1);

const HOUR = 3_600_000;
/** The first night that is judged, a Saturday's, at the time nightly.yml has. */
export const FIRST_NIGHT = Date.parse('2026-12-26T18:30:00Z');
/** How late GitHub has started a night (2026-11-24). */
export const LATEST_START = 9.5 * HOUR;
/** The longest run takes an hour: the sweep of 06:30 is the first that judges a night. */
const FINISHED_AFTER = LATEST_START + 1.5 * HOUR;
/** Sweeps are at most 19 hours apart, and a job is re-run within a few. */
const WINDOW = 36 * HOUR;
/** A job that names more tests than this has one cause, a store that did not start, and gets one issue. */
const MANY = 10;

const FAILED = new Set(['failure', 'timed_out', 'startup_failure']);
/** The jobs of ci.yml that are no failure of their own: one sums the others up, and one only informs (#8814). */
export const GATE = 'ci-gate';
export const ADVISORY = 'Coverage trend';

/** When the last night began that `workflow` has had the time to finish in. */
export function lastNight(now, workflow) {
  const every = (workflow === WEEKLY ? 7 * 24 : 24) * HOUR;
  const since = now - FINISHED_AFTER - FIRST_NIGHT;
  return FIRST_NIGHT + Math.floor(since / every) * every;
}

/** How each runner prints a test that failed, without what differs from run to run: parameters, rows, lines, browsers. */
const FAILED_TESTS = [
  // Gradle: Class > method(Parameters) > row FAILED
  /^(\w[^>\n]* > .+?)(?:\([\w$.,<>?[\] ]*\)(?: > .+)?)? FAILED$/gm,
  // Vitest, under pnpm or not: FAIL project (browser) file > describe > test
  /^.*\bFAIL {2,}(?:.* )??(\S+\.(?:test|spec)\.\S+(?: > .+)?)(?: \[.*\])?$/gm,
  // Playwright: 1) [project] › file:line:column › describe › test ─────
  /^ *\d+\) (?:\[[^\]]+\] › )?(\S+?):\d+:\d+ › (.+?)[ ─]*$/gm,
  // Node, in its summary: the file, then the test
  /^test at (\S+?):\d+:\d+\n✖ (.+?)(?: \([\d.]+ms\))?$/gm,
];

/** The names of the tests that failed, from a job's log: job, step and time before each line, a colour as it is or as `^[[31m`. */
export function failedTests(log) {
  const text = log
    // eslint-disable-next-line no-control-regex
    .replace(/(?:\u001b|\^\[)\[[\d;?]*[A-Za-z]|\r/g, '')
    .replace(/^[^\t\n]*\t[^\t\n]*\t\uFEFF?\S+Z /gm, '');
  const names = FAILED_TESTS.flatMap(pattern =>
    [...text.matchAll(pattern)].map(([, ...parts]) =>
      parts.filter(Boolean).join(' > ').replaceAll(' › ', ' > '),
    ),
  );
  return [...new Set(names)];
}

const TEST = 'Failing test: ';
/**
 * GitHub takes a title of 256 characters, and trims it. The runner takes a
 * `##[` anywhere in a printed line for a command.
 */
const titleOf = name =>
  `${TEST}${name.replace(/\s+/g, ' ').replaceAll('##[', '## [').slice(0, 240)}`.trim();

/** A pull request may name its workflow and its jobs as it likes. */
const plain = name => name.replace(/[^\w ().,/-]/g, '');

/** Whose word closes an issue: anyone may comment on a public one. */
const WRITERS = new Set(['OWNER', 'MEMBER', 'COLLABORATOR']);
/** A line `Cause: <what>`, but not one that says there is none yet. */
const CAUSE =
  /^[\s>*_#-]*(?:root )?cause[*_ ]*[:：][\s*_]*(?!un(?:known|clear)|not\b|none\b|n\/a|tb[ad]\b|flak)[^\s*_?<.…]/im;
const NEXT =
  'What failed once without a known cause fails again. Find it (CONTRIBUTING.md, "When CI fails") and name it here, in a comment that starts with `Cause:`; ' +
  'the pull request that mends it will do. Green closes this only then, and red opens it again. `Fixes #…` in that pull request closes it at once.';

/** Whether a job was stopped at its time limit. GitHub calls that cancelled, as it does what a newer push stopped. */
const hung = async ({ id, conclusion }, { first }) =>
  conclusion === 'cancelled' &&
  (await first(`check-runs/${id}/annotations`)).some(({ message }) =>
    message.includes('exceeded the maximum execution time'),
  );

/**
 * What speaks against a run: each job that failed, in any attempt, as
 * `{ job, attempt, key, began, line }`. `key` is how a report names the run,
 * `line` what it says. `next` is when a newer run began that cancelled this one.
 */
async function failuresOf(run, github, next) {
  const pull = run.event === 'pull_request';
  if (run.run_attempt === 1 && (pull || run.conclusion === 'success'))
    return [];
  const key = `[${plain(run.name)} #${run.run_number}](${run.html_url})`;
  const failure = (line, job, attempt) => ({
    job,
    attempt,
    key,
    began: Date.parse(run.created_at),
    line: `- ${line}, ${run.created_at.slice(0, 10)}, ${run.head_sha}`,
  });
  const attempts = [];
  for (let attempt = 1; attempt <= run.run_attempt; attempt++)
    attempts.push(
      await github.all(
        `actions/runs/${run.id}/attempts/${attempt}/jobs?per_page=${JOBS_PER_PAGE}`,
        'jobs',
      ),
    );
  const failures = [];
  for (const [at, jobs] of attempts.entries())
    for (const job of jobs) {
      if (job.name === GATE || job.name === ADVISORY) continue;
      const passed = attempts
        .slice(at + 1)
        .flat()
        .some(
          ({ name, conclusion }) =>
            name === job.name && conclusion === 'success',
        );
      // What a pull request breaks and mends itself is its own business.
      if (pull && !passed) continue;
      const stopped = !(job.completed_at >= next) && (await hung(job, github));
      if (!FAILED.has(job.conclusion) && !stopped) continue;
      const what = `${stopped ? ', stopped at its time limit' : ''}${passed ? ', passed on a re-run' : ''}`;
      const line = `[${plain(job.name)}](${job.html_url}), attempt ${at + 1} of ${key}${what}`;
      failures.push(failure(line, job, at + 1));
    }
  const blamed = attempts
    .flat()
    .some(({ name, conclusion }) => name !== GATE && FAILED.has(conclusion));
  if (FAILED.has(run.conclusion) && !blamed)
    failures.push(failure(`${key}, without a job that failed`));
  return failures;
}

/** Brings the issue of `title` up to date with `failures`; `passed` says that what it is about is green now. */
async function settle(title, failures, passed, { issues, all, write }) {
  const named = issues.filter(issue => issue.title === title);
  const issue = named.find(({ state }) => state === 'open') ?? named[0];
  const said = found =>
    `${found.map(({ line }) => line).join('\n')}\n\n${NEXT}`;
  if (!issue) {
    if (failures.length === 0) return;
    const about = ['--title', title, '--body', said(failures)];
    write('issue', 'create', '--label', LABEL, ...about);
    return;
  }
  const open = issue.state === 'open';
  // A run that began before the issue was closed lacks what closed it.
  const later = failures.filter(
    ({ began }) => open || began > Date.parse(issue.closed_at),
  );
  const closable = open && passed && issue.comments > 0;
  if (later.length === 0 && !closable) return;
  const comments = await all(`issues/${issue.number}/comments?per_page=100`);
  // Anyone may write what looks like a report.
  const isReport = ({ user }) => user?.login === 'github-actions[bot]';
  const reports = [issue, ...comments.filter(isReport)]
    .map(({ body }) => body)
    .join('\n');
  const fresh = later.filter(({ key }) => !reports.includes(key));
  const number = String(issue.number);
  if (fresh.length > 0) {
    // Opened first: a run that a comment names is not reported again.
    if (!open) write('issue', 'reopen', number);
    const body = `Failed again.\n\n${said(fresh)}`;
    write('issue', 'comment', number, '--body', body);
    return;
  }
  const cause = comments
    .slice(comments.findLastIndex(isReport) + 1)
    .find(
      ({ author_association, body }) =>
        WRITERS.has(author_association) && CAUSE.test(body),
    );
  if (closable && cause) {
    const body = `Passed again, and ${cause.html_url} names the cause.`;
    write('issue', 'close', number, '--comment', body);
  }
}

/** Reports the last runs of a workflow on main, and a night that has none. */
async function sweepWorkflow(workflow, github) {
  const { first, now } = github;
  const { workflow_runs: runs } = await first(
    `actions/workflows/${workflow}/runs?branch=main&event=workflow_dispatch&status=completed&per_page=30`,
  );
  const failures = [];
  let latest;
  let passed = false;
  for (const run of runs) {
    const old = latest && Date.parse(run.created_at) <= now - WINDOW;
    if (old || !testedInFull(run)) continue;
    const found = await failuresOf(run, github);
    const finished = run.conclusion === 'success' || FAILED.has(run.conclusion);
    // One that was stopped by hand says nothing, and leaves its night unfinished.
    if (!finished && found.length === 0) continue;
    if (!latest) [latest, passed] = [run, found.length === 0];
    failures.push(...found);
  }

  const night = lastNight(now, workflow);
  if (night >= FIRST_NIGHT && !(Date.parse(latest?.created_at) >= night)) {
    const at = new Date(night).toISOString();
    const [tip] = await first(`commits?sha=main&until=${at}&per_page=1`);
    if (tip.sha !== latest?.head_sha) {
      const key = `the night of ${at.slice(0, 10)}`;
      const line =
        `- No run finished in ${key}, though \`main\` had moved. See what nightly.yml did, ` +
        `then start one: \`gh workflow run ${workflow} --ref main\``;
      // Whoever closed the issue since then had not heard of it.
      failures.push({ key, line, began: Infinity });
      passed = false;
    }
  }
  const title = `Nightly: ${latest?.name ?? workflow} failed`;
  await settle(title, failures, passed, github);
}

/** Reports the tests that failed in ci.yml, on main or until a re-run. */
async function sweepTests(github) {
  const { all, issues, log, logOf, now } = github;
  const failures = new Map();
  for (const { state, title } of issues)
    if (state === 'open' && title.startsWith(TEST)) failures.set(title, []);
  const since = new Date(now - WINDOW).toISOString();
  for (const event of [
    'push&branch=main',
    'workflow_dispatch&branch=main',
    'pull_request',
  ]) {
    const runs = await all(
      `actions/workflows/ci.yml/runs?event=${event}&created=${encodeURIComponent(`>=${since}`)}&per_page=100`,
      'workflow_runs',
    );
    for (const [at, run] of runs.entries()) {
      if (run.status !== 'completed') continue;
      // The newest comes first, and a push to main cancels the one before it.
      const next = run.event === 'push' ? runs[at - 1]?.created_at : undefined;
      for (const failure of await failuresOf(run, github, next)) {
        const { job } = failure;
        if (!job) continue;
        const stopped = job.conclusion === 'cancelled';
        const names = stopped ? [] : failedTests(logOf(failure));
        // A runner that was lost or a download that failed is no test's.
        if (!stopped && names.length === 0)
          log(`no test is named in ${job.html_url}`);
        const whole = stopped || names.length > MANY;
        for (const name of whole ? [`the job ${job.name}`] : names) {
          const title = titleOf(name);
          failures.set(title, [...(failures.get(title) ?? []), failure]);
        }
      }
    }
  }
  for (const [title, found] of failures)
    await settle(title, found, found.length === 0, github);
}

/** Runs `gh`; what it answers. */
export const cli = (...args) =>
  execFileSync('gh', args, {
    encoding: 'utf8',
    maxBuffer: 1 << 28,
    stdio: ['ignore', 'pipe', 'pipe'],
  });

/** Reports what failed, and closes what is green again and explained. */
export async function sweep({
  gh = cli,
  now = Date.now(),
  dryRun = false,
  log = console.log,
} = {}) {
  const first = path =>
    fetchJson(`repos/{owner}/{repo}/${path}`, {
      exec: asked => gh('api', asked),
      log,
    });
  const all = async (path, key) =>
    (
      await fetchPages(`repos/{owner}/{repo}/${path}`, {
        exec: asked => gh('api', '--paginate', '--slurp', asked),
        log,
      })
    ).flatMap(page => (key ? page[key] : page));
  const write = (...args) => {
    // As JSON: a line that began with a test's name could be a command to the
    // runner, and a pull request names its tests.
    log(JSON.stringify(args));
    if (!dryRun) gh(...args);
  };
  // Without the attempt, gh reads the log of the last one.
  const logOf = ({ job, attempt }) => {
    const which = ['--attempt', String(attempt), '--job', String(job.id)];
    try {
      return gh('run', 'view', '--log', ...which);
    } catch (error) {
      // Its runner was lost.
      if (!/log not found/.test(error.message)) throw error;
      return '';
    }
  };
  const issues = await all(`issues?labels=${LABEL}&state=all&per_page=100`);
  const github = { first, all, write, logOf, issues, log, now };
  for (const workflow of WORKFLOWS) await sweepWorkflow(workflow, github);
  await sweepTests(github);
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  await sweep({ dryRun: process.argv.includes('--dry-run') });
}
