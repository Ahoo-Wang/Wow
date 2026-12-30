/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { execFileSync } from 'node:child_process';
import { pathToFileURL } from 'node:url';
import { testedInFull } from './ci-run.mjs';
import {
  fetchJson,
  fetchPages,
  JOBS_PER_PAGE,
  NIGHTLY_ACTOR,
  nightlyRuns,
} from './release-admission.mjs';

// What failed though no change explains it opens an issue by itself
// (.github/RULES.md). Each failure has one owner:
//
// - `Failing test: <name>`, labelled `failing-test`, for a test that ci.yml's
//   log names: it was red on main, or passed in a pull request only on a re-run
//   of the same commit. A job that hung, or that names more than MANY tests,
//   has one as `the job <job>`. A person who meets it first files it under that
//   title (CONTRIBUTING.md), or links the failed job in the issue they have.
// - `Nightly: <workflow> failed`, labelled `nightly-failure`, for a workflow
//   that nightly.yml dispatches: a night of it was red, or left no finished run
//   though main had moved. Of ci.yml it takes only what names no test: a
//   compiler, a lost runner. A dispatch by hand counts only when it is green.
//   nightly.yml has one of its own, `Nightly: Nightly failed`, for its dispatches
//   and the databases it tests itself. A green run of it that left these out,
//   since main had not moved or it was the weekly one, says nothing of them.
//
// A test whose job main has passed since it failed opens none, and the log says
// so; one that was red at night, or that main passed between two failures, does.
// A later failure comments on the issue, or opens it again. Green closes it only
// when a comment of someone who may write here names the cause, and nothing has
// failed after that comment; for a test, green is a later run on main in which
// the jobs that failed passed, or a WINDOW without a failure. Only what the bot
// or such a person wrote counts as a report.
//
//   [GH_REPO=<owner/repo>] node .github/scripts/nightly-issues.mjs [--dry-run]
//
// nightly-issues.yml sweeps on a schedule, because GitHub sends no event for a
// run that a workflow dispatched. Each sweep reads the last WINDOW anew and
// leaves out the failures that the issue links, so that one that fails loses
// nothing. `--dry-run` prints what it would write.

/** On the issues of the workflows, and on those of the tests from before TEST_LABEL, which a sweep relabels. */
export const LABEL = 'nightly-failure';
/** On the issues of the tests. */
export const TEST_LABEL = 'failing-test';

/** The workflows nightly.yml dispatches, in its order, with their names: each night, and the last one on Saturdays. */
export const WORKFLOW_NAMES = {
  'soak.yml': 'Soak',
  'mongo-cluster.yml': 'MongoDB cluster',
  'ga-e2e.yml': 'GA end-to-end',
  'typescript-storybook-browsers.yml': 'TypeScript Storybook Browsers',
  'ci.yml': 'CI',
  'migration-rehearsal.yml': 'Migration rehearsal',
};
export const WORKFLOWS = Object.keys(WORKFLOW_NAMES);
const WEEKLY = WORKFLOWS.at(-1);
const CI = 'ci.yml';
/** The workflow that dispatches them, and its name: its own jobs may fail as well. */
export const NIGHTLY_WORKFLOW = 'nightly.yml';
export const NIGHTLY_WORKFLOW_NAME = 'Nightly';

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
/** How many runs on main are read, at most, to see whether the jobs that failed have passed. */
const TRIES = 10;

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

/** Maximum log line length parsed for test names, bounding regex work on hostile output. */
const MAX_LOG_LINE = 2000;
const GRADLE_PARAMS =
  /(?<=\S)\((?:(?=[A-Z]|(?:boolean|byte|char|double|float|int|long|short)\b)[\w$.,<>?[\] ]*)?\)(?: > .+)?$/;
const PLAYWRIGHT_TEST = /^\d+\) (?:\[[^\]\n]+\] › )?(\S+?):\d+:\d+ › (.+)$/;
const NODE_AT = /^test at (\S+?):\d+:\d+$/;
const NODE_FAIL = /^✖ (.+?)(?: \([\d.]+ms\))?$/;
const VITEST_FILE = /^\S+\.(?:test|spec)\.\S+$/;

function gradleFailed(line) {
  if (!line.endsWith(' FAILED') || !/^\w/.test(line)) return undefined;
  const body = line.slice(0, -' FAILED'.length);
  const split = body.indexOf(' > ');
  if (split < 0) return undefined;
  // A trailing `()` marks a zero-arg method (including under a nested class
  // whose display name ends in `(Type)`), unless the last segment is an indexed
  // parameterised row (`[1] ...`). Custom unindexed row names ending in `()`
  // remain ambiguous with nested classes.
  const last = body.slice(body.lastIndexOf(' > ') + 3);
  if (body.endsWith('()') && !/^\[\d+\]/.test(last)) return body.slice(0, -2);
  const rest = body.slice(split + 3).replace(GRADLE_PARAMS, '');
  return `${body.slice(0, split)} > ${rest}`;
}

function vitestFailed(line) {
  let at = -1;
  for (
    let i = line.indexOf('FAIL  ');
    i >= 0;
    i = line.indexOf('FAIL  ', i + 1)
  ) {
    if (i === 0 || !/\w/.test(line[i - 1])) {
      at = i + 'FAIL  '.length;
      break;
    }
  }
  if (at < 0) return undefined;
  const rest = line
    .slice(at)
    .trimStart()
    .replace(/ \[ [^[\]\n]+ \]$/, '');
  const [head, ...tail] = rest.split(' > ');
  const file = head.trimEnd().split(/ +/).at(-1);
  if (!file || !VITEST_FILE.test(file)) return undefined;
  return [file, ...tail].join(' > ');
}

function playwrightFailed(line) {
  const trimmed = line.trimStart();
  if (!/^\d+\) /.test(trimmed)) return undefined;
  let end = trimmed.length;
  while (end > 0 && (trimmed[end - 1] === ' ' || trimmed[end - 1] === '─'))
    end--;
  const match = PLAYWRIGHT_TEST.exec(trimmed.slice(0, end));
  return match
    ? `${match[1]} > ${match[2].replaceAll(' › ', ' > ')}`
    : undefined;
}

/** The names of the tests that failed, from a job's log: job, step and time before each line, a colour as it is or as `^[[31m`. */
export function failedTests(log) {
  const raw = log
    // eslint-disable-next-line no-control-regex
    .replace(/(?:\u001b|\^\[)\[[\d;?]*[A-Za-z]|\r/g, '')
    .split('\n');
  const lines = raw.map(line => {
    const first = line.indexOf('\t');
    const second = first >= 0 ? line.indexOf('\t', first + 1) : -1;
    let text = line;
    if (second >= 0) {
      const after = line.slice(second + 1);
      const stamp = /^\uFEFF?\S+Z /.exec(after);
      if (stamp) text = after.slice(stamp[0].length);
    }
    if (text.length > MAX_LOG_LINE) {
      const half = MAX_LOG_LINE / 2;
      return `${text.slice(0, half)} ${text.slice(-half)}`;
    }
    return text;
  });
  const byRunner = [[], [], [], []];
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (!line) continue;
    const g = gradleFailed(line);
    if (g) {
      byRunner[0].push(g);
      continue;
    }
    const v = vitestFailed(line);
    if (v) {
      byRunner[1].push(v);
      continue;
    }
    const p = playwrightFailed(line);
    if (p) {
      byRunner[2].push(p);
      continue;
    }
    const at = NODE_AT.exec(line);
    const fail = at && NODE_FAIL.exec((lines[i + 1] ?? '').trimStart());
    if (fail) byRunner[3].push(`${at[1]} > ${fail[1]}`);
  }
  return [...new Set(byRunner.flat())];
}

const NIGHTLY = 'Nightly: ';
const TEST = 'Failing test: ';
/**
 * GitHub takes a title of 256 characters, and trims it. The runner takes a
 * `##[` anywhere in a printed line for a command.
 */
const titleOf = name =>
  `${TEST}${name.replace(/\s+/g, ' ').replaceAll('##[', '## [').slice(0, 240)}`.trim();

/** A pull request may name its workflow and its jobs as it likes. */
const plain = name => name.replace(/[^\w ().,/-]/g, '');

/** Whose word counts: on a public repository anyone may comment, and write what looks like a report. */
const WRITERS = new Set(['OWNER', 'MEMBER', 'COLLABORATOR']);
const isWriter = ({ author_association }) => WRITERS.has(author_association);
const isReport = ({ user }) => user?.login === NIGHTLY_ACTOR;
/** A line `Cause: <what>`, but not one that says there is none yet. */
const CAUSE =
  /^[\s>*_#-]*(?:root )?cause[*_ ]*[:：][\s*_]*(?!un(?:known|clear)|not\b|none\b|n\/a|tb[ad]\b|flak)[^\s*_?<.…]/im;
const NEXT =
  'What failed once without a known cause fails again. Find it (CONTRIBUTING.md, "When CI fails") and name it here, in a comment that starts with `Cause:`; ' +
  'the pull request that mends it will do. Green closes this only then, and red opens it again. `Fixes #…` in that pull request closes it at once.';

const list = failures => failures.map(({ line }) => line).join('\n');

/** Whether `text` holds `words`, and not as a part of longer ones: run 1 is not run 12. */
const holds = (text, words) =>
  text
    .split(words)
    .some(
      (before, at, all) =>
        at < all.length - 1 && !/\w$/.test(before) && !/^\w/.test(all[at + 1]),
    );

/**
 * How an issue or a comment names a failure: by its `'job'`; or by the `'run'`
 * alone, which says nothing of what failed there after it was written. A line
 * that links a job is about that job, and no other of its run.
 */
function linkIn({ body, created_at }, { job, failed, url }) {
  const text = body ?? '';
  if (job && holds(text, job.html_url)) return 'job';
  const named = text
    .split('\n')
    .some(line => holds(line, url) && !line.includes(`${url}/job/`));
  return named && !(failed > Date.parse(created_at)) ? 'run' : undefined;
}

/**
 * Until when a comment of the bot speaks: the last failure it lists. A line
 * without the time (a missed night, or one written when lines had only the
 * day) counts from when the comment was written. So does the comment that
 * closed an issue: one that a person opens again needs a new cause.
 */
function reportedUntil({ body, created_at }) {
  const text = body ?? '';
  const lines = text.startsWith('Failed again.')
    ? text.split('\n').filter(line => line.startsWith('- '))
    : [];
  const times = lines.map(
    line => /, ([\d-]+T[\d:]+Z), [0-9a-f]+\r?$/.exec(line)?.[1] ?? created_at,
  );
  return Math.max(
    ...(times.length ? times : [created_at]).map(time => Date.parse(time)),
  );
}

const isOpen = ({ state }) => state === 'open';
/** The issues, the open ones first, then from the one that was closed last. */
const openFirst = issues =>
  issues.toSorted(
    (a, b) =>
      isOpen(b) - isOpen(a) ||
      Date.parse(b.closed_at) - Date.parse(a.closed_at),
  );

/**
 * Whether a job was stopped at its time limit. GitHub mostly calls that
 * cancelled, as it does what a person or a pull request's newer push stopped.
 */
const hung = async ({ id, conclusion }, { first }) =>
  conclusion === 'timed_out' ||
  (conclusion === 'cancelled' &&
    (await first(`check-runs/${id}/annotations`)).some(({ message }) =>
      message.includes('exceeded the maximum execution time'),
    ));

/**
 * What speaks against a run: each job that failed, in any attempt, or the run
 * itself when it failed without one. `began` is when the run was made, `failed`
 * when the job ended, and `nightly` whether nightly.yml started it; `in` tells
 * how a text names the failure, and `line` is what a report says of it.
 */
async function failuresOf(run, github) {
  const pull = run.event === 'pull_request';
  if (run.run_attempt === 1 && (pull || run.conclusion === 'success'))
    return [];
  const name = `[${plain(run.name)} #${run.run_number}](${run.html_url})`;
  const failure = (what, job, attempt, stopped = false, passedAttempt = 0) => {
    const failed = Date.parse(
      job?.completed_at ?? run.updated_at ?? run.created_at,
    );
    const at = new Date(failed).toISOString().replace(/\.\d{3}Z$/, 'Z');
    const it = {
      job,
      attempt,
      stopped,
      passedAttempt,
      url: run.html_url,
      sha: run.head_sha,
      began: Date.parse(run.created_at),
      failed,
      nightly:
        run.event === 'workflow_dispatch' && nightlyRuns([run]).length > 0,
      line: `- ${what}, ${at}, ${run.head_sha}`,
    };
    return { ...it, in: said => linkIn(said, it) };
  };
  const attempts = await github.jobsOf(run);
  const failures = [];
  for (const [at, jobs] of attempts.entries())
    for (const job of jobs) {
      if (job.name === GATE || job.name === ADVISORY) continue;
      const passedIndex = attempts
        .slice(at + 1)
        .findIndex(next =>
          next.some(
            ({ name, conclusion }) =>
              name === job.name && conclusion === 'success',
          ),
        );
      const passedAttempt = passedIndex >= 0 ? at + 2 + passedIndex : 0;
      const passed = passedAttempt > 0;
      // What a pull request breaks and mends itself is its own business.
      if (pull && !passed) continue;
      const stopped = await hung(job, github);
      if (!FAILED.has(job.conclusion) && !stopped) continue;
      const how = `${stopped ? ', stopped at its time limit' : ''}${passed ? ', passed on a re-run' : ''}`;
      const what = `[${plain(job.name)}](${job.html_url}), attempt ${at + 1} of ${name}${how}`;
      failures.push(failure(what, job, at + 1, stopped, passedAttempt));
    }
  // A job that hung turns the gate red as well, though GitHub calls it cancelled.
  const blamed =
    failures.length > 0 ||
    attempts
      .flat()
      .some(({ name, conclusion }) => name !== GATE && FAILED.has(conclusion));
  if (FAILED.has(run.conclusion) && !blamed)
    failures.push(failure(`${name}, without a job that failed`));
  return failures;
}

/** The titles of the issues that own a failure of ci.yml as a test's; none when it names no test. */
function titlesOf(failure, { log, logOf }) {
  const { job, stopped } = failure;
  if (!job) return [];
  const whole = [titleOf(`the job ${job.name}`)];
  if (stopped) return whole;
  const names = failedTests(logOf(failure));
  // A runner that was lost, a compiler or a download that failed is no test's.
  if (names.length === 0) log(`no test is named in ${job.html_url}`);
  return names.length > MANY ? whole : [...new Set(names.map(titleOf))];
}

/** Gives the issue of a test the label of its own, when it still has the other. */
function relabel({ number, title, labels }, { ensureTestLabel, write }) {
  if (!title.startsWith(TEST) || !labels?.some(({ name }) => name === LABEL))
    return;
  ensureTestLabel();
  const change = ['--add-label', TEST_LABEL, '--remove-label', LABEL];
  write('issue', 'edit', String(number), ...change);
}

/**
 * Brings `issue`, or a new one of `title`, up to date with `failures`.
 * `passed` answers whether what it is about is green now, and `repaired`
 * whether what has no issue yet needs none any more.
 */
async function settle(
  { title, label, issue, failures, passed, repaired = () => false },
  github,
) {
  const { commentsOf, ensureTestLabel, eventsOf, log, write } = github;
  const report = found => `${list(found)}\n\n${NEXT}`;
  if (!issue) {
    if (failures.length === 0) return;
    if (await repaired()) {
      const what = `${JSON.stringify(title)}\n${list(failures)}`;
      log(`main has passed it since: ${what}`);
      return;
    }
    if (label === TEST_LABEL) ensureTestLabel();
    const about = ['--title', title, '--body', report(failures)];
    write('issue', 'create', '--label', label, ...about);
    return;
  }
  const open = isOpen(issue);
  if (open) relabel(issue, github);
  // A run that began before the issue was closed lacks what closed it.
  const later = failures.filter(
    ({ began }) => open || began > Date.parse(issue.closed_at),
  );
  if (later.length === 0 && !(open && issue.comments > 0)) return;
  const comments = await commentsOf(issue);
  const cause = comments.findLast(
    comment => isWriter(comment) && CAUSE.test(comment.body),
  );
  // Never true without a cause, which has no date.
  const explains = failed => Date.parse(cause?.created_at) >= failed;
  // A failure after the cause was named, or on a closed issue without a cause
  // explaining it, is still reported: a writer linking it must not leave it closed.
  const known = (said, { failed }) =>
    isReport(said) || (isWriter(said) && (cause ? explains(failed) : open));
  const fresh = later.filter(
    failure =>
      ![issue, ...comments].some(
        said => failure.in(said) && known(said, failure),
      ),
  );
  // An issue closed by `Fixes #` and reopened by a person has no closing comment
  // from the bot, so its reopen event marks when a new cause became necessary.
  const reopened =
    open && cause && issue.state_reason === 'reopened'
      ? (await eventsOf(issue))
          .filter(
            ({ event, actor }) =>
              event === 'reopened' && actor?.login !== NIGHTLY_ACTOR,
          )
          .map(({ created_at }) => Date.parse(created_at))
      : [];
  const last = Math.max(
    ...later.map(({ failed }) => failed),
    ...comments.filter(isReport).map(reportedUntil),
    ...reopened,
  );
  const number = String(issue.number);
  if (open && explains(last) && (await passed())) {
    const before = fresh.length
      ? `\n\nThese came before it:\n\n${list(fresh)}`
      : '';
    const body = `Passed again, and ${cause.html_url} names the cause.${before}`;
    write('issue', 'close', number, '--comment', body);
  } else if (fresh.length > 0) {
    // Opened first: a failure that a comment names is not reported again.
    if (!open) {
      write('issue', 'reopen', number);
      relabel(issue, github);
    }
    const body = `Failed again.\n\n${report(fresh)}`;
    write('issue', 'comment', number, '--body', body);
  }
}

/**
 * Whether `text` contains every segment of `parts` in order on a single line,
 * each bounded by non-word characters.
 */
function namesInOrder(text, parts) {
  return text.split('\n').some(line => {
    let from = 0;
    for (const part of parts) {
      let at = line.indexOf(part, from);
      while (at >= 0) {
        const before = at === 0 || !/\w/.test(line[at - 1]);
        const after =
          at + part.length === line.length ||
          !/\w/.test(line[at + part.length]);
        if (before && after) break;
        at = line.indexOf(part, at + 1);
      }
      if (at < 0) return false;
      from = at + part.length;
    }
    return true;
  });
}

/**
 * Reports the last nights of a workflow on main, and one that has no run: of one
 * that nightly.yml dispatches, or of nightly.yml itself, which has a schedule.
 */
async function sweepWorkflow(workflow, github) {
  const { first, issues, now } = github;
  const scheduled = workflow === NIGHTLY_WORKFLOW;
  const { workflow_runs: runs } = await first(
    `actions/workflows/${workflow}/runs?branch=main${scheduled ? '' : '&event=workflow_dispatch'}&status=completed&per_page=30`,
  );
  const failures = [];
  let latest;
  let passed = false;
  for (const run of runs) {
    const old = latest && Date.parse(run.created_at) <= now - WINDOW;
    if (old || !testedInFull(run)) continue;
    const dispatched = run.event === 'workflow_dispatch';
    if (!dispatched && !(scheduled && run.event === 'schedule')) continue;
    const all = await github.failuresOf(run);
    const finished = run.conclusion === 'success' || FAILED.has(run.conclusion);
    // One that was stopped by hand says nothing, and leaves its night unfinished.
    if (!finished && all.length === 0) continue;
    // Whoever started a run sees it fail; it makes up for a night only when green.
    // GitHub names a person as the actor of a schedule too, who does not see it.
    if (dispatched && nightlyRuns([run]).length === 0 && all.length > 0)
      continue;
    // Green without the jobs it skipped: neither a pass of these nor a night.
    if (scheduled && all.length === 0) {
      const jobs = (await github.jobsOf(run)).at(-1) ?? [];
      if (jobs.some(({ conclusion }) => conclusion === 'skipped')) continue;
    }
    // What names a test is the business of that test's issue; hand older ci.yml
    // nights on to sweepTests too so one owner decides whether it is already filed.
    if (
      workflow === CI &&
      all.length > 0 &&
      Date.parse(run.created_at) < now - WINDOW
    )
      github.extraCiRuns.push(run);
    const found = all.filter(
      failure => workflow !== CI || github.titlesOf(failure).length === 0,
    );
    // A ci.yml run stopped by hand after a named test failed did not finish its
    // other jobs, so it leaves the night unfinished (unless a job hung at its
    // time limit and no other non-advisory job was cancelled by hand).
    if (workflow === CI && !finished && found.length === 0) {
      const latestJobs = (await github.jobsOf(run)).at(-1) ?? [];
      const stoppedIds = new Set(
        all.filter(f => f.stopped && f.job).map(f => f.job.id),
      );
      const stoppedByHand =
        stoppedIds.size === 0 ||
        latestJobs.some(
          j =>
            j.name !== GATE &&
            j.name !== ADVISORY &&
            j.conclusion === 'cancelled' &&
            !stoppedIds.has(j.id),
        );
      if (stoppedByHand) continue;
    }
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
        `then start one, which counts once it passes: \`gh workflow run ${workflow} --ref main\``;
      failures.push({
        line,
        // Whoever closed the issue or named a cause since then had not heard of it.
        began: Infinity,
        failed: Infinity,
        in: ({ body }) => (holds(body ?? '', key) ? 'run' : undefined),
      });
      passed = false;
    }
  }
  const name = scheduled ? NIGHTLY_WORKFLOW_NAME : WORKFLOW_NAMES[workflow];
  const title = `${NIGHTLY}${name} failed`;
  const [issue] = openFirst(issues.filter(it => it.title === title));
  // If ci.yml had test-owned failures on the latest night, do not close an open
  // `Nightly: CI failed` issue when a job named in its reports was skipped or
  // cancelled behind those failures instead of passing.
  if (
    workflow === CI &&
    latest &&
    passed &&
    issue &&
    isOpen(issue) &&
    (await github.failuresOf(latest)).length > 0
  ) {
    const trusted = [issue, ...(await github.commentsOf(issue))].filter(
      said => isReport(said) || isWriter(said),
    );
    const reportedJobs = new Set(
      trusted.flatMap(({ body }) =>
        [...(body ?? '').matchAll(/^- \[([^\]]+)\]\(https?:\/\//gm)].map(
          ([, name]) => name,
        ),
      ),
    );
    if (reportedJobs.size > 0) {
      const latestJobs = (await github.jobsOf(latest)).at(-1) ?? [];
      if (
        latestJobs.some(
          j => reportedJobs.has(plain(j.name)) && j.conclusion !== 'success',
        )
      )
        passed = false;
    }
  }
  await settle(
    { title, label: LABEL, issue, failures, passed: () => passed },
    github,
  );
}

/**
 * Whether the jobs of `failures` have passed in runs on main that were made
 * between `from` and `to`: `all` of them, or `some`. A run of a commit that a
 * job failed on proves nothing for that job, nor does one that needed a re-run.
 */
async function passedIn(failures, from, to, { jobsOf, mains }) {
  if (failures.length === 0) return { all: true, some: false };
  const needed = new Map();
  for (const { job, sha } of failures)
    needed.set(job.name, (needed.get(job.name) ?? new Set()).add(sha));
  const passed = new Set();
  const between = mains.filter(({ created_at }) => {
    const began = Date.parse(created_at);
    return began > from && began < to;
  });
  for (const run of between.slice(0, TRIES)) {
    if (passed.size === needed.size) break;
    const jobs = (await jobsOf(run)).flat();
    for (const [name, red] of needed) {
      const same = jobs.filter(job => job.name === name);
      const green =
        same.length > 0 &&
        same.every(({ conclusion }) => conclusion === 'success');
      if (green && !red.has(run.head_sha)) passed.add(name);
    }
  }
  return { all: passed.size === needed.size, some: passed.size > 0 };
}

/**
 * Whether any job in `failures` also passed between the first and last failure
 * (on any commit or attempt, including a re-run of an earlier failing run):
 * red, green and red again proves a flake. Fails closed when more than TRIES
 * runs sit in between so the cap never hides a flake.
 */
async function flakedBetween(failures, { jobsOf, mains }) {
  if (failures.length < 2) return false;
  // Red, green and red again across attempts of one run proves a flake too.
  for (const earlier of failures) {
    if (!earlier.passedAttempt) continue;
    if (
      failures.some(
        later =>
          later.url === earlier.url &&
          later.job.name === earlier.job.name &&
          later.attempt > earlier.passedAttempt,
      )
    )
      return true;
  }
  const began = failures.map(it => it.began);
  const [first, last] = [Math.min(...began), Math.max(...began)];
  if (first === last) return false;
  if (failures.some(it => it.began < last && it.passedAttempt > 0)) return true;
  const names = new Set(failures.map(({ job }) => job.name));
  const between = mains.filter(({ created_at }) => {
    const at = Date.parse(created_at);
    return at > first && at < last;
  });
  for (const run of between.slice(0, TRIES)) {
    const jobs = (await jobsOf(run)).flat();
    if (
      jobs.some(
        ({ name, conclusion }) => names.has(name) && conclusion === 'success',
      )
    )
      return true;
  }
  return between.length > TRIES;
}

/**
 * The issue that `title` goes on with: the open one of that title; else one
 * that links a failure of `found` and is about this test, since nothing else
 * failed there or since the person who filed it names the test; else the one of
 * that title that was closed last.
 */
async function issueOf(title, found, { commentsOf, issues }) {
  const [named] = openFirst(issues.filter(it => it.title === title));
  if (named && isOpen(named)) return named;
  const since = Math.min(...found.map(({ began }) => began));
  const others = issues.filter(
    it =>
      it.title !== title &&
      !it.title.startsWith(NIGHTLY) &&
      Date.parse(it.updated_at) >= since,
  );
  const fullName = title.slice(TEST.length);
  const parts = fullName.split(' > ');
  for (const other of openFirst(others)) {
    const otherTest = other.title.startsWith(TEST);
    const trustedIssue = isWriter(other) || isReport(other);
    const baseText = otherTest
      ? (other.body ?? '').replaceAll(other.title.slice(TEST.length), '')
      : `${other.title}\n${other.body ?? ''}`;
    const trusted = [other, ...(await commentsOf(other))].filter(
      said => isReport(said) || isWriter(said),
    );
    const linked = trusted.some(said =>
      found.some(failure => {
        const kind = failure.in(said);
        if (!kind) return false;
        if (trustedIssue) {
          let scrubbed = baseText;
          const longer = (failure.siblings ?? [])
            .filter(s => s !== fullName && s.includes(fullName))
            .sort((a, b) => b.length - a.length);
          for (const sibling of longer)
            scrubbed = scrubbed.replaceAll(sibling, '');
          if (namesInOrder(scrubbed, parts)) return true;
        }
        return kind === 'job'
          ? failure.alone.job
          : !otherTest && failure.alone.run;
      }),
    );
    if (linked) return other;
  }
  return named;
}

/** Reports the tests that failed in ci.yml, on main or until a re-run. */
async function sweepTests(github) {
  const { all, issues, now } = github;
  const since = new Date(now - WINDOW).toISOString();
  const failures = new Map();
  const finished = new Map();
  const inProgress = new Set();
  const seenRuns = new Set();
  const batches = [];
  for (const event of [
    'push&branch=main',
    'workflow_dispatch&branch=main',
    'pull_request',
  ]) {
    batches.push(
      await all(
        `actions/workflows/${CI}/runs?event=${event}&created=${encodeURIComponent(`>=${since}`)}&per_page=100`,
        'workflow_runs',
      ),
    );
  }
  batches.push(github.extraCiRuns);
  for (const runs of batches) {
    for (const run of runs) {
      if (seenRuns.has(run.id)) continue;
      seenRuns.add(run.id);
      if (run.status !== 'completed') {
        if (run.html_url) inProgress.add(run.html_url);
        continue;
      }
      // Only a dispatch has the names it asks for: others are called what their author likes.
      if (run.event === 'workflow_dispatch' && !testedInFull(run)) continue;
      if (run.event !== 'pull_request' && run.conclusion !== 'cancelled')
        finished.set(run.id, run);
      const owned = (await github.failuresOf(run)).map(failure => [
        failure,
        github.titlesOf(failure),
      ]);
      const inRun = new Set(owned.flatMap(([, titles]) => titles)).size;
      const allNamed = owned.every(([, titles]) => titles.length > 0);
      for (const [failure, titles] of owned) {
        const alone = {
          job: titles.length === 1,
          run: inRun === 1 && allNamed,
        };
        const siblings = titles.map(t => t.slice(TEST.length));
        const found = { ...failure, alone, siblings };
        for (const title of titles)
          failures.set(title, [...(failures.get(title) ?? []), found]);
      }
    }
  }

  // A dispatch first: it runs every job, a push only those its paths need.
  const full = ({ event }) => event === 'workflow_dispatch';
  const mains = [...finished.values()].sort(
    (a, b) =>
      full(b) - full(a) || Date.parse(b.created_at) - Date.parse(a.created_at),
  );
  const green = (found, from, to) =>
    passedIn(found, from, to, { jobsOf: github.jobsOf, mains });
  const passed = async (found, issue) => {
    if (found.length === 0) {
      // Do not close as "not met again" while a run the issue links is still running.
      if (issue && inProgress.size > 0) {
        const trusted = [issue, ...(await github.commentsOf(issue))].filter(
          said => isReport(said) || isWriter(said),
        );
        if (
          trusted.some(({ body }) =>
            [...inProgress].some(url => holds(body ?? '', url)),
          )
        )
          return false;
      }
      return true;
    }
    const latest = Math.max(...found.map(({ began }) => began));
    return (await green(found, latest, Infinity)).all;
  };
  const repaired = async found => {
    if (found.some(({ nightly }) => nightly) || !(await passed(found)))
      return false;
    // Green between two failures: it comes and goes, and green proves nothing.
    return !(await flakedBetween(found, { jobsOf: github.jobsOf, mains }));
  };

  // One issue may be about two tests, and is settled once.
  const targets = new Map();
  for (const [title, found] of failures) {
    const issue = await issueOf(title, found, github);
    const key = issue?.number ?? title;
    if (!targets.has(key)) targets.set(key, { title, issue, met: new Set() });
    for (const failure of found) targets.get(key).met.add(failure);
  }
  // One that was not met again may be closed.
  for (const issue of issues) {
    const { number, title } = issue;
    if (!isOpen(issue) || !title.startsWith(TEST)) continue;
    if (!failures.has(title) && !targets.has(number))
      targets.set(number, { title, issue, met: new Set() });
  }
  for (const { title, issue, met } of targets.values()) {
    const found = [...met];
    const about = { title, label: TEST_LABEL, issue, failures: found };
    await settle(
      {
        ...about,
        passed: () => passed(found, issue),
        repaired: () => repaired(found),
      },
      github,
    );
  }
}

/** Runs `gh`; what it answers. */
export const cli = (...args) =>
  execFileSync('gh', args, {
    encoding: 'utf8',
    maxBuffer: 1 << 28,
    stdio: ['ignore', 'pipe', 'pipe'],
  });

/** `ask`, which is asked but once for each `keyOf` what it is given. */
function once(ask, keyOf = it => it) {
  const answers = new Map();
  return it => {
    const key = keyOf(it);
    if (!answers.has(key)) answers.set(key, ask(it));
    return answers.get(key);
  };
}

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
  const jobsOf = once(
    async ({ id, run_attempt: last }) => {
      const attempts = [];
      for (let attempt = 1; attempt <= last; attempt++)
        attempts.push(
          await all(
            `actions/runs/${id}/attempts/${attempt}/jobs?per_page=${JOBS_PER_PAGE}`,
            'jobs',
          ),
        );
      return attempts;
    },
    ({ id }) => id,
  );
  // GitHub lists pull requests as issues too, and an issue may have both labels.
  const issues = new Map();
  for (const label of [LABEL, TEST_LABEL])
    for (const issue of await all(
      `issues?labels=${label}&state=all&per_page=100`,
    ))
      if (!issue.pull_request) issues.set(issue.number, issue);
  const github = {
    first,
    all,
    write,
    log,
    now,
    issues: [...issues.values()],
    extraCiRuns: [],
    jobsOf,
    failuresOf: once(
      run => failuresOf(run, { first, jobsOf }),
      ({ id }) => id,
    ),
    titlesOf: once(failure => titlesOf(failure, { log, logOf })),
    commentsOf: once(
      async ({ number, comments }) =>
        comments === 0
          ? []
          : await all(`issues/${number}/comments?per_page=100`),
      ({ number }) => number,
    ),
    eventsOf: once(
      async ({ number }) => await all(`issues/${number}/events?per_page=100`),
      ({ number }) => number,
    ),
    // GitHub refuses an issue with a label that the repository does not have.
    ensureTestLabel: once(() => {
      const about =
        'A test that was red on main, or passed only on a re-run of the same commit';
      const looks = ['--color', 'd93f0b', '--description', about];
      write('label', 'create', TEST_LABEL, '--force', ...looks);
    }),
  };
  for (const workflow of [...WORKFLOWS, NIGHTLY_WORKFLOW])
    await sweepWorkflow(workflow, github);
  await sweepTests(github);
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  await sweep({ dryRun: process.argv.includes('--dry-run') });
}
