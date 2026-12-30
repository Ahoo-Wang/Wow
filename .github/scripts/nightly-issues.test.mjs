/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { NEW_BASELINES_RUN, OWN_INPUTS_RUN } from './ci-run.mjs';
import {
  ADVISORY,
  failedTests,
  FIRST_NIGHT,
  GATE,
  LABEL,
  lastNight,
  LATEST_START,
  NIGHTLY_WORKFLOW,
  NIGHTLY_WORKFLOW_NAME,
  sweep,
  TEST_LABEL,
  WORKFLOW_NAMES,
  WORKFLOWS,
} from './nightly-issues.mjs';
import { NIGHTLY_ACTOR } from './release-admission.mjs';

/** The sweep of a Tuesday morning; the night before it began at NIGHT, and a job of it failed at FAILED_AT. */
const NOW = Date.parse('2026-12-29T06:30:00Z');
const NIGHT = '2026-12-28T18:34:00Z';
const FAILED_AT = '2026-12-28T19:00:00Z';
const SHA = 'ddb557db7bf0077ca3e5466624eb06909474b7ba';
const PERSON = { login: 'someone' };
const BOT = { login: NIGHTLY_ACTOR };

const url = id => `https://github.com/o/r/actions/runs/${id}`;
const jobId = (run, attempt = 1, index = 0) => run * 100 + attempt * 10 + index;
const jobUrl = (run, ...at) => `${url(run)}/job/${jobId(run, ...at)}`;
const NAMES = { ...WORKFLOW_NAMES, [NIGHTLY_WORKFLOW]: NIGHTLY_WORKFLOW_NAME };
const run = (overrides = {}) => {
  const it = {
    id: 1,
    workflow: 'soak.yml',
    event: 'workflow_dispatch',
    actor: BOT,
    head_branch: 'main',
    head_sha: SHA,
    status: 'completed',
    conclusion: 'failure',
    run_number: 9,
    run_attempt: 1,
    created_at: NIGHT,
    updated_at: '2026-12-28T19:40:00Z',
    ...overrides,
  };
  return { name: NAMES[it.workflow], html_url: url(it.id), ...it };
};
/** A run of nightly.yml itself. GitHub names who last changed the schedule as its actor. */
const nightlyRun = (overrides = {}) =>
  run({
    workflow: NIGHTLY_WORKFLOW,
    event: 'schedule',
    actor: PERSON,
    ...overrides,
  });
/** A job; `world` gives it the id and the address that its run, attempt and place make. */
const job = (name, conclusion, overrides = {}) => ({
  name,
  conclusion,
  completed_at: FAILED_AT,
  ...overrides,
});
const issue = (overrides = {}) => {
  const title = overrides.title ?? 'Nightly: Soak failed';
  return {
    number: 5,
    title,
    state: 'open',
    body: 'It failed.',
    comments: 1,
    labels: [{ name: title.startsWith('Failing test') ? TEST_LABEL : LABEL }],
    author_association: 'NONE',
    user: BOT,
    created_at: '2026-12-29T01:30:00Z',
    updated_at: '2026-12-29T01:30:00Z',
    ...overrides,
  };
};
const closed = (closed_at, overrides = {}) =>
  issue({ state: 'closed', closed_at, ...overrides });
const comment = (body, overrides = {}) => ({
  body,
  author_association: 'OWNER',
  user: PERSON,
  html_url: 'https://comment',
  created_at: '2026-12-29T02:00:00Z',
  ...overrides,
});
const stranger = (body, overrides = {}) =>
  comment(body, { author_association: 'NONE', ...overrides });
const report = (body, overrides = {}) =>
  stranger(body, {
    user: BOT,
    created_at: '2026-12-29T01:30:00Z',
    ...overrides,
  });
/** A comment of the bot that lists a failure of `run`, at `at`. */
const reported = (run, at = FAILED_AT, overrides = {}) =>
  report(
    `Failed again.\n\n- [x](${jobUrl(run)}), attempt 1 of [CI #9](${url(run)}), ${at}, ${SHA}\n\nWhat failed once`,
    overrides,
  );
const CAUSE = comment('Cause: the pool closed first.');
/** The same, but named before the job failed. */
const OLD_CAUSE = { ...CAUSE, created_at: '2026-12-28T18:50:00Z' };
/** The run of nightly.yml itself that was green last night, unless a world has another. */
const OWN_NIGHT = 89;

/**
 * GitHub as far as a sweep asks it. Each workflow that `runs` leaves out was
 * green last night, but for those of `never`, which have no run at all. `jobs`
 * holds a run's attempts, by its id, `logs` those of the jobs whose runner was
 * not lost, by their name or id, and `comments` those of every issue, or of
 * each by its number.
 */
function world({
  runs = [],
  never = [],
  jobs = {},
  logs = {},
  hung = [],
  issues = [],
  comments = [],
  events = [],
  tip = SHA,
}) {
  const given = new Set([
    ...never,
    ...runs
      .filter(
        ({ event, workflow }) =>
          event === 'workflow_dispatch' || workflow === NIGHTLY_WORKFLOW,
      )
      .map(({ workflow }) => workflow),
  ]);
  const every = [
    ...runs,
    ...WORKFLOWS.filter(workflow => !given.has(workflow)).map((workflow, at) =>
      run({ id: 90 + at, workflow, conclusion: 'success' }),
    ),
    ...(given.has(NIGHTLY_WORKFLOW)
      ? []
      : [nightlyRun({ id: OWN_NIGHT, conclusion: 'success' })]),
  ];
  const jobsOf = (id, attempt) =>
    (jobs[id]?.[attempt - 1] ?? []).map((it, index) => ({
      id: jobId(id, attempt, index),
      html_url: jobUrl(id, attempt, index),
      ...it,
    }));
  const jobOf = asked => {
    for (const [id, attempts] of Object.entries(jobs))
      for (const at of attempts.keys()) {
        const found = jobsOf(id, at + 1).find(it => String(it.id) === asked);
        if (found) return { ...found, attempt: at + 1 };
      }
    return undefined;
  };
  const answer = path => {
    const { pathname, searchParams: query } = new URL(path, 'https://api/');
    const [, second, id, , attempt] = pathname.split('/').slice(4);
    if (pathname.endsWith('/comments'))
      return Array.isArray(comments) ? comments : (comments[second] ?? []);
    if (pathname.endsWith('/events'))
      return Array.isArray(events) ? events : (events[second] ?? []);
    if (pathname.endsWith('/issues'))
      return issues.filter(
        ({ labels }) =>
          query.get('state') === 'all' &&
          labels.some(({ name }) => name === query.get('labels')),
      );
    if (pathname.endsWith('/annotations'))
      return hung.includes(jobOf(second).name)
        ? [{ message: 'The job has exceeded the maximum execution time of 1m' }]
        : [{ message: 'The operation was canceled.' }];
    if (pathname.endsWith('/commits'))
      return Date.parse(query.get('until')) <= NOW ? [{ sha: tip }] : [];
    if (pathname.endsWith('/jobs')) return { jobs: jobsOf(id, attempt) };
    const from = Date.parse(query.get('created')?.replace('>=', '') ?? 0);
    return {
      workflow_runs: every.filter(
        it =>
          it.workflow === id &&
          it.event === (query.get('event') ?? it.event) &&
          it.head_branch === (query.get('branch') ?? it.head_branch) &&
          it.status === (query.get('status') ?? it.status) &&
          Date.parse(it.created_at) >= from,
      ),
    };
  };
  // What it was told to write: all of it, and the issues alone.
  const calls = [];
  const writes = [];
  const asked = [];
  const gh = (...args) => {
    if (args[0] === 'run') {
      const [attempt, id] = ['--attempt', '--job'].map(
        name => args[args.indexOf(name) + 1],
      );
      asked.push(`log ${id}`);
      const it = jobOf(id);
      if (String(it?.attempt) !== attempt) return 'the log of another attempt';
      const log = logs[id] ?? logs[it.name];
      if (log === undefined)
        throw new Error(`Command failed: gh\nlog not found: ${id}`);
      return log;
    }
    if (args[0] === 'issue' || args[0] === 'label') {
      calls.push(args);
      if (args[0] === 'issue') writes.push(args.slice(1));
      return '';
    }
    asked.push(args.at(-1));
    const found = answer(args.at(-1));
    return JSON.stringify(args.includes('--slurp') ? [found] : found);
  };
  return { gh, calls, writes, asked };
}

/** What a sweep of that world wrote, was asked and logged. */
async function swept(about, options = {}) {
  const github = world(about);
  const lines = [];
  const log = line => lines.push(line);
  await sweep({ ...github, now: NOW, log, ...options });
  return { ...github, lines };
}
/** What it writes to the issues. */
const written = async (about, now = NOW) =>
  (await swept(about, { now })).writes;
/** The same in short: what it does to which issue. */
const done = async (about, now) =>
  (await written(about, now)).map(([verb, ...rest]) =>
    verb === 'create' ? `create ${rest[3]}` : `${verb} ${rest[0]}`,
  );
/** Sweeps the world of each row, over `base`, and compares what it does. */
async function table(base, rows) {
  for (const [what, about, expected, now] of rows)
    assert.deepEqual(await done({ ...base, ...about }, now), expected, what);
}
/** The runs that a report links, each once. */
const runsIn = text => [...new Set(text.match(/runs\/\d+/g))];

const SOAK = { runs: [run()], jobs: { 1: [[job('eShop Soak', 'failure')]] } };

test('a failed nightly opens an issue that names the run and the jobs that failed', async () => {
  const [[verb, ...args], ...others] = await written({
    runs: [run()],
    jobs: {
      1: [
        [
          job('eShop Soak', 'failure'),
          job('@me](x) Shard', 'timed_out', {
            completed_at: '2026-12-28T19:10:05Z',
          }),
          job('Lint', 'success'),
          job('Skipped', 'skipped'),
        ],
      ],
    },
  });
  assert.equal(verb, 'create');
  assert.deepEqual(others, []);
  assert.deepEqual(args.slice(0, 5), [
    ...['--label', 'nightly-failure'],
    ...['--title', 'Nightly: Soak failed', '--body'],
  ]);
  const of = `attempt 1 of [Soak #9](${url(1)})`;
  assert.deepEqual(args[5].split('\n').slice(0, 3), [
    `- [eShop Soak](${jobUrl(1)}), ${of}, 2026-12-28T19:00:00Z, ${SHA}`,
    `- [me(x) Shard](${jobUrl(1, 1, 1)}), ${of}, stopped at its time limit, 2026-12-28T19:10:05Z, ${SHA}`,
    '',
  ]);
  assert.match(args[5], /in a comment that starts with `Cause:`/);
});

test('a failure comments on the issue, or opens it again', async () => {
  await table(SOAK, [
    ['the open issue', { issues: [issue()] }, ['comment 5']],
    [
      'after it was closed',
      { issues: [closed('2026-12-28T18:00:00Z')] },
      ['reopen 5', 'comment 5'],
    ],
    [
      'begun before it was closed',
      { issues: [closed('2026-12-28T19:00:00Z')] },
      [],
    ],
    [
      'the open issue before a closed one',
      { issues: [closed('2026-12-01T00:00:00Z'), issue({ number: 6 })] },
      ['comment 6'],
    ],
    ...['2026-12-01T00:00:00Z', '2026-12-02T00:00:00Z'].map((at, _, times) => [
      'of two closed ones the one that was closed last',
      {
        issues: [
          closed(at),
          closed(
            times.find(it => it !== at),
            { number: 6 },
          ),
        ],
      },
      at === times[1] ? ['reopen 5', 'comment 5'] : ['reopen 6', 'comment 6'],
    ]),
    [
      'another workflow has an issue',
      { issues: [issue({ title: 'Nightly: CI failed' })] },
      ['create Nightly: Soak failed'],
    ],
    [
      'a pull request of that title is no issue',
      { issues: [issue({ pull_request: { url: 'https://pull' } })] },
      ['create Nightly: Soak failed'],
    ],
  ]);
});

test('a failure is reported once, by its job, and only the bot and who may write can say it was', async () => {
  const again = {
    runs: [run({ run_attempt: 2 })],
    jobs: {
      1: [[job('eShop Soak', 'failure')], [job('eShop Soak', 'failure')]],
    },
  };
  const two = {
    jobs: { 1: [[job('eShop Soak', 'failure'), job('Replay', 'failure')]] },
  };
  const named = `[eShop Soak](${jobUrl(1)})`;
  const [link, ofRun] = [`See ${jobUrl(1)}.`, `See ${url(1)}.`];
  const early = { created_at: '2026-12-28T18:55:00Z' };
  const open = (about, ...comments) => ({ issues: [issue(about)], comments });
  await table(SOAK, [
    ['in the body', open({ body: named }), []],
    ['in the body, the run', open({ body: `[Soak #9](${url(1)})` }), []],
    ['by the bot', open({}, reported(1)), []],
    ['by the bot, with a cause', open({}, reported(1), CAUSE), []],
    ['by a writer', open({}, comment(link)), []],
    ['by a writer, the run', open({}, comment(ofRun)), []],
    [
      'by a writer, the run before the job failed',
      open({}, comment(ofRun, early)),
      ['comment 5'],
    ],
    ['by a stranger', open({}, stranger(link)), ['comment 5']],
    [
      'by a stranger who writes like the bot',
      open({}, { ...reported(1), user: PERSON }),
      ['comment 5'],
    ],
    [
      "in a stranger's issue",
      open({ body: named, user: PERSON }),
      ['comment 5'],
    ],
    [
      "in a writer's issue",
      open({ body: named, user: PERSON, author_association: 'MEMBER' }),
      [],
    ],
    ['an issue without a body', open({ body: null }), ['comment 5']],
    [
      'by a writer after a cause that is older than the failure',
      open({}, OLD_CAUSE, comment(link)),
      ['comment 5'],
    ],
    [
      'by a writer with the cause',
      open({}, comment(`Cause: the clock.\n\n${link}`)),
      [],
    ],
    [
      'the run whose number begins like this one',
      open({}, reported(12), comment(`${url(12)} ${jobUrl(1)}0`)),
      ['comment 5'],
    ],
    [
      'another job of the run',
      { ...two, ...open({}, reported(1)) },
      ['comment 5'],
    ],
    [
      'another attempt of the run',
      { ...again, ...open({}, reported(1)) },
      ['comment 5'],
    ],
  ]);
  for (const [about, url_] of [
    [two, jobUrl(1, 1, 1)],
    [again, jobUrl(1, 2)],
  ]) {
    const [[, , , body]] = await written({
      ...SOAK,
      ...about,
      ...open({}, reported(1)),
    });
    assert.deepEqual(body.match(/https:\S+\/job\/\d+/g), [url_]);
  }
});

test('green closes an issue only when someone who may write named the cause after the last failure', async () => {
  const at = time => ({ created_at: `2026-12-${time}:00Z` });
  const cause = comment('Cause: a 429', at('28T20:00'));
  const again = report('Failed again.', at('29T01:30'));
  const passed = 'Passed again, and https://comment names the cause.';
  const missed = report(
    'Failed again.\n\n- No run finished in the night of 2026-12-27, though',
    at('29T01:30'),
  );
  const dated = report(
    `Failed again.\n\n- [x](y) of [Soak #9](${url(1)}), 2026-12-28, ${SHA}`,
    at('29T01:30'),
  );
  for (const [comments, closes] of [
    [[CAUSE], true],
    [[again, comment('Looked at it.\n\n**Root cause:** #8793')], true],
    [[comment('Cause: a 429', { author_association: 'COLLABORATOR' })], true],
    [[comment('Cause：连接池先关了')], true],
    [[comment('Failed again on my machine.\nCause: the clock')], true],
    // Not a report: anyone could keep the issue open that way.
    [[CAUSE, stranger('Failed again', at('29T03:00'))], true],
    [[CAUSE, report('Failed again.', at('29T03:00'))], false],
    // What counts is when it failed, not when the sweep came to report it.
    [[cause, reported(1, '2026-12-28T19:59:00Z')], true],
    [[cause, reported(1, '2026-12-28T20:01:00Z')], false],
    [[OLD_CAUSE, reported(1), CAUSE], true],
    // A line that does not say when counts from its comment.
    [[cause, dated], false],
    [[dated, CAUSE], true],
    [[cause, missed], false],
    [[missed, CAUSE], true],
    // A person opened it again: the cause was not the whole of it.
    [[cause, report(passed)], false],
    [[cause, report(passed), CAUSE], true],
    [
      [
        cause,
        report(`${passed}\n\n${reported(1).body.replace('Failed again.', '')}`),
      ],
      false,
    ],
    [[comment('Cause: x', { author_association: 'NONE' })], false],
    [[comment('Cause: x', { author_association: 'CONTRIBUTOR' })], false],
    ...[
      'Cause: unknown',
      '**Cause:** not sure',
      'Cause: n/a',
      'cause: flaky test',
      'Cause: ?',
      'Cause: <what>',
      'Cause:',
      'I will look for the cause: tomorrow.',
    ].map(body => [[comment(body)], false]),
  ])
    assert.deepEqual(
      await done({ issues: [issue({ comments: 9 })], comments }),
      closes ? ['close 5'] : [],
      comments.map(({ body }) => body).join('\n---\n'),
    );
  const [close] = await written({ issues: [issue()], comments: [CAUSE] });
  assert.equal(close[3], passed);
  // An issue without a comment names none, and is not read.
  const quiet = await swept({ issues: [issue({ comments: 0 })] });
  assert.ok(!quiet.asked.some(path => path.includes('/comments')));
});

test('a nightly that passed only on a re-run was red', async () => {
  const about = {
    // GitHub's list keeps the time of the first attempt.
    runs: [run({ conclusion: 'success', run_attempt: 2 })],
    jobs: {
      1: [[job('eShop Soak', 'failure')], [job('eShop Soak', 'success')]],
    },
  };
  const named = issue({ body: `[Soak #9](${url(1)})` });
  await table(about, [
    ['no issue', {}, ['create Nightly: Soak failed']],
    ['reported and explained', { issues: [named], comments: [CAUSE] }, []],
  ]);
});

test('a failure that a green run followed before the sweep is reported', async () => {
  const about = {
    ...SOAK,
    runs: [run({ id: 2, conclusion: 'success', run_number: 10 }), run()],
  };
  const named = issue({ body: `[Soak #9](${url(1)})` });
  await table(about, [
    ['no issue', {}, ['create Nightly: Soak failed']],
    ['explained', { issues: [named], comments: [CAUSE] }, ['close 5']],
    [
      'explained before it failed',
      { issues: [issue()], comments: [OLD_CAUSE] },
      ['comment 5'],
    ],
  ]);
  // The cause was named before a sweep had come to report the failure.
  const [close, ...others] = await written({
    ...about,
    issues: [issue()],
    comments: [CAUSE],
  });
  assert.deepEqual(others, []);
  assert.deepEqual(close.slice(0, 3), ['close', '5', '--comment']);
  assert.equal(
    close[3],
    'Passed again, and https://comment names the cause.\n\nThese came before it:\n\n' +
      `- [eShop Soak](${jobUrl(1)}), attempt 1 of [Soak #9](${url(1)}), ${FAILED_AT}, ${SHA}`,
  );
});

test('a nightly that was stopped at its time limit was red, whether or not main had moved', async () => {
  const stopped = [job('Lint', 'success'), job('eShop Soak', 'cancelled')];
  const about = {
    runs: [
      run({ conclusion: 'cancelled' }),
      run({ id: 7, conclusion: 'success', created_at: '2026-12-27T18:34:00Z' }),
    ],
    jobs: { 1: [stopped] },
    hung: ['eShop Soak'],
  };
  for (const tip of [SHA, 'newer']) {
    const [[, ...create], ...others] = await written({ ...about, tip });
    assert.deepEqual(others, []);
    assert.equal(create[3], 'Nightly: Soak failed');
    assert.match(
      create[5],
      /^- \[eShop Soak\].*, stopped at its time limit, 2026-12-28T19:00:00Z, \w+\n\n/,
    );
  }
  const named = issue({ body: `[Soak #9](${url(1)})` });
  await table(about, [
    [
      'the green run before it closes nothing',
      { issues: [named], comments: [CAUSE] },
      [],
    ],
    ['stopped by hand', { hung: [] }, []],
  ]);
});

test('a full run of CI is green without its advisory job, and red without a job to blame (#8814)', async () => {
  const hung = job('Check (host)', 'cancelled');
  for (const [jobs, titles] of [
    [[job(ADVISORY, 'failure'), job(GATE, 'success')], []],
    [
      [
        job(ADVISORY, 'failure'),
        job('Check (host)', 'failure'),
        job(GATE, 'failure'),
      ],
      ['Nightly: CI failed'],
    ],
    [[job(GATE, 'failure')], ['Nightly: CI failed']],
    [[], ['Nightly: CI failed']],
    // The gate is red because of the job that hung.
    [[hung, job(GATE, 'failure')], ['Failing test: the job Check (host)']],
  ]) {
    const writes = await written({
      runs: [run({ workflow: 'ci.yml' })],
      jobs: { 1: [jobs] },
      hung: ['Check (host)'],
    });
    assert.deepEqual(
      writes.map(([, , , , title]) => title),
      titles,
    );
    for (const [, , , , , , body] of writes) {
      assert.doesNotMatch(body, /ci-gate|Coverage/);
      const nobody = jobs.every(({ name }) => name === GATE);
      assert.equal(body.includes('without a job that failed'), nobody);
      // When a run failed without a job, only the run says.
      if (nobody) assert.match(body, /, 2026-12-28T19:40:00Z, /);
    }
  }
  const ci = workflowFile('ci.yml');
  for (const name of [ADVISORY, GATE])
    assert.match(ci, new RegExp(`^ {4}name: ${name}$`, 'm'));
});

test('a run that a person dispatched counts only when it is green', async () => {
  const later = { actor: PERSON, created_at: '2026-12-28T22:00:00Z' };
  const red = run({ id: 2, ...later });
  const green = run({ id: 2, conclusion: 'success', ...later });
  const flaky = run({ id: 2, conclusion: 'success', run_attempt: 2, ...later });
  const jobs = {
    ...SOAK.jobs,
    2: [[job('eShop Soak', 'failure')], [job('eShop Soak', 'success')]],
  };
  const night = run({ id: 7, conclusion: 'success' });
  const before = { ...night, created_at: '2026-12-27T18:34:00Z' };
  const explained = {
    issues: [issue({ body: `[Soak #9](${url(1)})` })],
    comments: [CAUSE],
  };
  const opened = ['create Nightly: Soak failed'];
  await table({ jobs }, [
    ['red', { runs: [red, night] }, []],
    ['passed only on a re-run', { runs: [flaky, night] }, []],
    ['red keeps none open', { runs: [red, night], ...explained }, ['close 5']],
    ['red closes none', { runs: [red, run()], ...explained }, []],
    ['green closes it', { runs: [green, run()], ...explained }, ['close 5']],
    ['red, in a night missed', { runs: [red, before], tip: 'newer' }, opened],
    [
      'passed only on a re-run, in a night missed',
      { runs: [flaky, before], tip: 'newer' },
      opened,
    ],
    ['green, in a night missed', { runs: [green, before], tip: 'newer' }, []],
    [
      'red in a named test, in a night of CI missed',
      {
        runs: [red, before].map(it => ({
          ...it,
          name: 'CI',
          workflow: 'ci.yml',
        })),
        logs: { 'eShop Soak': logged('ATest > a() FAILED') },
        tip: 'newer',
      },
      ['create Nightly: CI failed', 'create Failing test: ATest > a'],
    ],
    // As GitHub answers for an account that is gone.
    ['by nobody known', { runs: [{ ...red, actor: null }, night] }, []],
  ]);
});

test('a night is judged eleven hours after it began, a weekly one from Saturday to Saturday', () => {
  for (const [now, workflow, night] of [
    ['2026-12-29T01:30:00Z', 'soak.yml', '2026-12-27T18:30:00Z'],
    ['2026-12-29T06:30:00Z', 'soak.yml', '2026-12-28T18:30:00Z'],
    ['2026-12-29T06:30:00Z', 'migration-rehearsal.yml', '2026-12-26T18:30:00Z'],
    ['2027-01-03T05:29:00Z', 'migration-rehearsal.yml', '2026-12-26T18:30:00Z'],
    ['2027-01-03T06:30:00Z', 'migration-rehearsal.yml', '2027-01-02T18:30:00Z'],
  ])
    assert.equal(
      new Date(lastNight(Date.parse(now), workflow)).toISOString(),
      night.replace('Z', '.000Z'),
      `${workflow} at ${now}`,
    );
});

test('a night that left no finished run though main had moved was red', async () => {
  const before = run({
    id: 7,
    conclusion: 'success',
    created_at: '2026-12-27T18:34:00Z',
  });
  const missed = { runs: [before], tip: 'newer' };
  const [create] = await written(missed);
  assert.equal(create[4], 'Nightly: Soak failed');
  assert.match(
    create[6],
    /^- No run finished in the night of 2026-12-28, .*, which counts once it passes: `gh workflow run soak\.yml --ref main`$/m,
  );
  const body = 'No run finished in the night of 2026-12-28';
  const opened = ['create Nightly: Soak failed'];
  await table(missed, [
    [
      'cancelled',
      {
        runs: [run({ conclusion: 'cancelled' }), before],
        jobs: { 1: [[job('eShop Soak', 'cancelled')]] },
      },
      opened,
    ],
    [
      'still under way',
      { runs: [run({ status: 'in_progress' }), before] },
      opened,
    ],
    ...[NEW_BASELINES_RUN, OWN_INPUTS_RUN].map(display_title => [
      `only a "${display_title}"`,
      { runs: [run({ conclusion: 'success', display_title }), before] },
      opened,
    ]),
    ['no run at all', { runs: [], never: ['soak.yml'] }, opened],
    ['main did not move', { tip: SHA }, []],
    ['at 01:30 it may still come', {}, [], NOW - 5 * 3_600_000],
    ['reported in the body', { issues: [issue({ body })] }, []],
    [
      'reported in a comment',
      { issues: [issue()], comments: [report(`Failed again.\n\n- ${body},`)] },
      [],
    ],
    [
      'told by a writer',
      { issues: [issue()], comments: [comment(`${body}.`)] },
      [],
    ],
    [
      'told by a stranger',
      { issues: [issue()], comments: [stranger(body)] },
      ['comment 5'],
    ],
    [
      'another night reported',
      { issues: [issue({ body: body.replace('28', '27') })] },
      ['comment 5'],
    ],
    [
      'the issue was closed that morning',
      { issues: [closed('2026-12-29T01:31:00Z')] },
      ['reopen 5', 'comment 5'],
    ],
    [
      'the green run before it closes nothing',
      { issues: [issue({ body })], comments: [CAUSE] },
      [],
    ],
    [
      'the weekly one',
      {
        runs: [
          run({
            workflow: 'migration-rehearsal.yml',
            conclusion: 'success',
            created_at: '2026-12-22T09:00:00Z',
          }),
        ],
      },
      ['create Nightly: Migration rehearsal failed'],
    ],
    [
      'no night is judged before the first one',
      {
        runs: [
          run({ conclusion: 'success', created_at: '2026-12-20T18:34:00Z' }),
        ],
      },
      [],
      Date.parse('2026-12-26T06:30:00Z'),
    ],
  ]);
});

const DISPATCH = 'Dispatch the nightly workflows on main';
const POSTGRES = 'Minimum databases (PostgreSQL 15)';
const MONGO = 'Minimum databases (MongoDB 7.0)';
/** The jobs of a night of nightly.yml: what came of each. */
const ownJobs = (postgres, mongo = 'success', dispatch = 'success') => [
  job(DISPATCH, dispatch),
  job(POSTGRES, postgres),
  job(MONGO, mongo),
];
/** Those of a night that main had not moved in, of the weekly run, or of one whose dispatch failed. */
const DISPATCH_ONLY = [
  job(DISPATCH, 'success'),
  job('Minimum databases', 'skipped'),
];

test('a job of nightly.yml itself that failed opens an issue of its own', async () => {
  const [[verb, ...args], ...others] = await written({
    runs: [nightlyRun()],
    jobs: { 1: [ownJobs('failure')] },
  });
  assert.equal(verb, 'create');
  assert.deepEqual(others, []);
  assert.deepEqual(args.slice(0, 5), [
    ...['--label', 'nightly-failure'],
    ...['--title', 'Nightly: Nightly failed', '--body'],
  ]);
  assert.equal(
    args[5].split('\n\n')[0],
    `- [${POSTGRES}](${jobUrl(1, 1, 1)}), attempt 1 of [Nightly #9](${url(1)}), ${FAILED_AT}, ${SHA}`,
  );

  const opened = ['create Nightly: Nightly failed'];
  await table({ runs: [nightlyRun()] }, [
    [
      'the other database',
      { jobs: { 1: [ownJobs('success', 'failure')] } },
      opened,
    ],
    [
      'the dispatch',
      { jobs: { 1: [[job(DISPATCH, 'failure'), DISPATCH_ONLY[1]]] } },
      opened,
    ],
    [
      'stopped at its time limit',
      {
        runs: [nightlyRun({ conclusion: 'cancelled' })],
        jobs: { 1: [ownJobs('cancelled')] },
        hung: [POSTGRES],
      },
      opened,
    ],
    [
      'passed only on a re-run',
      {
        runs: [nightlyRun({ conclusion: 'success', run_attempt: 2 })],
        jobs: { 1: [ownJobs('failure'), ownJobs('success')] },
      },
      opened,
    ],
    [
      'when the bot dispatched it',
      {
        runs: [nightlyRun({ event: 'workflow_dispatch', actor: BOT })],
        jobs: { 1: [ownJobs('failure')] },
      },
      opened,
    ],
    [
      'an event that is no night',
      {
        runs: [
          nightlyRun({ id: 2, event: 'push' }),
          nightlyRun({ conclusion: 'success' }),
        ],
        jobs: { 2: [ownJobs('failure')] },
      },
      [],
    ],
    [
      'beside another workflow',
      {
        runs: [nightlyRun(), run({ id: 2 })],
        jobs: { 1: [ownJobs('failure')], 2: SOAK.jobs[1] },
      },
      ['create Nightly: Soak failed', ...opened],
    ],
    ['green', { runs: [], jobs: { [OWN_NIGHT]: [ownJobs('success')] } }, []],
  ]);
});

test('the issue of nightly.yml closes on a green run that tested the databases, and on no other', async () => {
  const red = nightlyRun({ created_at: '2026-12-27T18:34:00Z' });
  const failedThen = { completed_at: '2026-12-27T19:00:00Z' };
  const jobs = {
    1: [[job(DISPATCH, 'success'), job(POSTGRES, 'failure', failedThen)]],
    2: [ownJobs('success')],
    3: [DISPATCH_ONLY],
    4: [ownJobs('failure')],
  };
  const byHand = { event: 'workflow_dispatch' };
  const green = nightlyRun({ id: 2, conclusion: 'success' });
  const light = nightlyRun({ id: 3, conclusion: 'success' });
  const explained = {
    jobs,
    issues: [
      issue({ title: 'Nightly: Nightly failed', body: jobUrl(1, 1, 1) }),
    ],
    comments: [CAUSE],
  };
  await table(explained, [
    ['a scheduled one', { runs: [green, red] }, ['close 5']],
    [
      'one that a person dispatched',
      { runs: [{ ...green, ...byHand }, red] },
      ['close 5'],
    ],
    ['without a cause', { runs: [green, red], comments: [] }, []],
    // Neither the weekly run nor a night without a new commit tested them.
    ['one that skipped them', { runs: [light, red] }, []],
    [
      'one that skipped them after one that did not',
      { runs: [light, green, red] },
      ['close 5'],
    ],
    [
      'a red one that a person dispatched',
      { runs: [nightlyRun({ id: 4, ...byHand }), red] },
      [],
    ],
  ]);
  await table({ jobs }, [
    [
      'a red one that a person dispatched opens none',
      { runs: [nightlyRun({ id: 4, ...byHand }), green] },
      [],
    ],
    [
      'one that skipped them hides no failure',
      { runs: [light, red] },
      ['create Nightly: Nightly failed'],
    ],
  ]);
});

test('a night in which nightly.yml tested nothing though main had moved was red', async () => {
  const before = nightlyRun({
    id: 7,
    conclusion: 'success',
    created_at: '2026-12-27T18:34:00Z',
  });
  const light = nightlyRun({ id: 3, conclusion: 'success' });
  const jobs = { 3: [DISPATCH_ONLY], 7: [ownJobs('success')] };
  const opened = ['create Nightly: Nightly failed'];
  const [create] = await written({ runs: [before], jobs, tip: 'newer' });
  assert.match(
    create[6],
    /^- No run finished in the night of 2026-12-28, .*: `gh workflow run nightly\.yml --ref main`$/m,
  );
  await table({ jobs, tip: 'newer' }, [
    ['no run', { runs: [before] }, opened],
    ['no run at all', { never: [NIGHTLY_WORKFLOW] }, opened],
    ['one that skipped the databases', { runs: [light, before] }, opened],
    [
      'stopped by hand',
      {
        runs: [nightlyRun({ conclusion: 'cancelled' }), before],
        jobs: { ...jobs, 1: [ownJobs('cancelled', 'cancelled')] },
      },
      opened,
    ],
    ['main had not moved', { runs: [light, before], tip: SHA }, []],
    ['at 01:30 it may still come', { runs: [before] }, [], NOW - 5 * 3_600_000],
  ]);
});

/** A log as gh hands it out: before each line the job, the step and the time. */
const logged = (...lines) =>
  lines
    .map(line => `Check (host)\tTest\t2026-12-21T10:04:45.1234567Z ${line}\r\n`)
    .join('');

test('a failed test has the name that stays the same from run to run', () => {
  // The lines are those of ci.yml's jobs, from 2026-12-12 to 2026-12-22.
  for (const [line, name] of [
    [
      'ManualRunDueSlotTickTest > a due-slot manual run ticks cleanly (#9026)() FAILED',
      'ManualRunDueSlotTickTest > a due-slot manual run ticks cleanly (#9026)',
    ],
    [
      'DnsLookupFailureTest > a lookup that fails should keep the targets(Row) > a failure without a message is named by its type FAILED',
      'DnsLookupFailureTest > a lookup that fails should keep the targets',
    ],
    [
      'OrderTest > when paid > ships it() FAILED',
      'OrderTest > when paid > ships it',
    ],
    [
      'EshopOrderFlowTest > initializationError FAILED',
      'EshopOrderFlowTest > initializationError',
    ],
    // Brackets of the name's own are no parameters.
    [
      'MyTest > foo (bar) > baz(String) > [1] x FAILED',
      'MyTest > foo (bar) > baz',
    ],
    [
      'MyTest > uses the mode (default) FAILED',
      'MyTest > uses the mode (default)',
    ],
    ['MyTest > adds(int, String) > 1, a FAILED', 'MyTest > adds'],
    ['MyTest > adds(internal) FAILED', 'MyTest > adds(internal)'],
    [
      ' \u001b[31mFAIL\u001b[39m  src/pages/ShopPage.test.tsx > the shop (#9107) > offers the add',
      'src/pages/ShopPage.test.tsx > the shop (#9107) > offers the add',
    ],
    [
      ' ^[[31mFAIL^[[39m  src/a.test.ts > as newer versions of gh print a colour',
      'src/a.test.ts > as newer versions of gh print a colour',
    ],
    [
      ' FAIL   storybook (chromium)  stories/view-engine/RecordWorkbenchTable.test.stories.tsx > Cell Family',
      'stories/view-engine/RecordWorkbenchTable.test.stories.tsx > Cell Family',
    ],
    [
      'typescript/wow-generator test:  FAIL  test/probes/manifestTypes.test.ts > Manifest clients > types every kind of schema',
      'test/probes/manifestTypes.test.ts > Manifest clients > types every kind of schema',
    ],
    [
      ' FAIL  test/dsl/descriptor.test.ts [ test/dsl/descriptor.test.ts ]',
      'test/dsl/descriptor.test.ts',
    ],
    [
      ' FAIL  src/a.test.ts > the suite [ src/a.test.ts ]',
      'src/a.test.ts > the suite',
    ],
    [
      ' FAIL  src/a.test.ts > keeps [1, 2] and [3]',
      'src/a.test.ts > keeps [1, 2] and [3]',
    ],
    [
      '  1) e2e/shop.spec.ts:67:1 › the shop end to end › a declined payment ends the chain ─────────',
      'e2e/shop.spec.ts > the shop end to end > a declined payment ends the chain',
    ],
    [
      '  2) [chromium] › e2e/ops.spec.ts:9:3 › parks',
      'e2e/ops.spec.ts > parks',
    ],
  ])
    // Gradle runs a failed test again and prints it each time.
    assert.deepEqual(failedTests(logged(line, '', line)), [name]);
  assert.deepEqual(
    failedTests(
      logged(
        '✖ the repository holds (512.233414ms)',
        '✖ failing tests:',
        '',
        'test at .github/scripts/repo-hygiene.test.mjs:251:1',
        '✖ the repository holds (512.233414ms)',
        '',
        // A test within a test.
        'test at a.test.mjs:1:1',
        '  ✖ inner (x) (0.5ms)',
      ),
    ),
    [
      '.github/scripts/repo-hygiene.test.mjs > the repository holds',
      'a.test.mjs > inner (x)',
    ],
  );
  assert.deepEqual(
    failedTests(
      logged(
        '> Task :runtime:test FAILED',
        "Execution failed for task ':runtime:test'.",
        'BUILD FAILED in 6m 20s',
        '3466 tests completed, 1 failed, 1 skipped',
        'OrderTest > ships it() SKIPPED',
        ' ❯ src/pages/ShopPage.test.tsx (18 tests | 1 failed) 2248ms',
        ' Test Files  1 failed | 14 passed (15)',
        '     × offers the add once the stock is read 1045ms',
        '    Error: expect(locator).toBeVisible() failed',
        'ERR_PNPM_RECURSIVE_RUN_FIRST_FAIL  @ahoo-wang/wow-client@10.0.0 test: `vitest run`',
        'src/a.ts(113,5): error TS2345: Argument of type',
      ),
    ),
    [],
  );
});

const ci = overrides =>
  run({ workflow: 'ci.yml', event: 'push', ...overrides });
const pull = overrides =>
  ci({
    event: 'pull_request',
    head_branch: 'fix/x',
    conclusion: 'success',
    run_attempt: 2,
    ...overrides,
  });
const HOST = job('Check (host)', 'failure');
const PASSED = job('Check (host)', 'success');
const A = logged('ATest > a() FAILED');
const TITLE = 'Failing test: ATest > a';
const OPENED = [`create ${TITLE}`];
/** ATest failed in a push to main. */
const RED = {
  runs: [ci()],
  jobs: { 1: [[HOST]], 2: [[PASSED]] },
  logs: { [HOST.name]: A },
};
/** The push after it, in which it passed. */
const NEXT = ci({
  id: 2,
  conclusion: 'success',
  run_number: 10,
  head_sha: '0ffb7185d2e54c0ba04b6d9a4bd3b1a6d1c5f0ee',
  created_at: '2026-12-28T21:00:00Z',
});
const GREEN = { ...RED, runs: [NEXT, ci()] };
/** The green night of ci.yml, for a world whose other dispatches do not make one. */
const CI_NIGHT = ci({
  id: 7,
  event: 'workflow_dispatch',
  conclusion: 'success',
});

test('a test opens an issue when it was red on main, or passed only on a re-run', async () => {
  const flaky = { 1: [[HOST], [PASSED]] };
  await table(RED, [
    ['a push to main', {}, OPENED],
    [
      'one that was stopped by hand',
      {
        runs: [ci({ conclusion: 'cancelled' })],
        jobs: { 1: [[HOST, job('Lint', 'cancelled')]] },
      },
      OPENED,
    ],
    ['another branch', { runs: [ci({ head_branch: 'release-10.0' })] }, []],
    ['a pull request, re-run', { runs: [pull()], jobs: flaky }, OPENED],
    [
      'one that never passed',
      {
        runs: [pull({ conclusion: 'failure' })],
        jobs: { 1: [[HOST], [HOST]] },
      },
      [],
    ],
    [
      'one where only another job passed later',
      { runs: [pull()], jobs: { 1: [[HOST], [job('Lint', 'success')]] } },
      [],
    ],
    ['one still under way', { runs: [pull({ status: 'in_progress' })] }, []],
    [
      'one 35 hours ago',
      { runs: [pull({ created_at: '2026-12-27T19:31:00Z' })], jobs: flaky },
      OPENED,
    ],
    [
      'one a day and a half ago',
      { runs: [pull({ created_at: '2026-12-27T18:00:00Z' })], jobs: flaky },
      [],
    ],
    // A dispatch says by its name that it left something out. A pull request
    // and a push have the name that their author gave them.
    [
      'a dispatch that compared no pictures',
      {
        runs: [
          ci({ event: 'workflow_dispatch', display_title: NEW_BASELINES_RUN }),
          CI_NIGHT,
        ],
      },
      [],
    ],
    [
      'a pull request of that name',
      { runs: [pull({ display_title: NEW_BASELINES_RUN })], jobs: flaky },
      OPENED,
    ],
    [
      'a push of that name',
      { runs: [ci({ display_title: OWN_INPUTS_RUN })] },
      OPENED,
    ],
  ]);
});

test('a job of ci.yml that failed has one owner', async () => {
  const nightly = event => ({ runs: [ci({ event })] });
  const [night, push] = ['workflow_dispatch', 'push'].map(nightly);
  const byHand = {
    runs: [ci({ event: 'workflow_dispatch', actor: PERSON }), CI_NIGHT],
  };
  const broken = { logs: { [HOST.name]: logged('BUILD FAILED') } };
  const whole = ['create Failing test: the job Check (host)'];
  const store = logged(
    ...Array.from({ length: 11 }, (_, n) => `T > t${n}() FAILED`),
  );
  const stopped = { jobs: { 1: [[job('Check (host)', 'timed_out')]] } };
  const ofNight = ['create Nightly: CI failed'];
  await table(RED, [
    ['a test, at night', night, OPENED],
    ['a test, in a dispatch by hand', byHand, OPENED],
    ['a store, at night', { ...night, logs: { [HOST.name]: store } }, whole],
    ['stopped at its limit, at night', { ...night, ...stopped }, whole],
    ['stopped at its limit, in a push', { ...push, ...stopped }, whole],
    ['a compiler, at night', { ...night, ...broken }, ofNight],
    ['a compiler, in a push', { ...push, ...broken }, []],
    ['a compiler, in a dispatch by hand', { ...byHand, ...broken }, []],
    ['a lost runner, at night', { ...night, logs: {} }, ofNight],
  ]);

  const both = await written({
    ...RED,
    ...night,
    jobs: { 1: [[HOST, job('Lint', 'failure')]] },
  });
  assert.deepEqual(
    both.map(([, , , , title, , body]) => [title, body.match(/^- \[[^\]]+/gm)]),
    [
      ['Nightly: CI failed', ['- [Lint']],
      [TITLE, ['- [Check (host)']],
    ],
  );

  const open = { issues: [issue({ title: 'Nightly: CI failed' })] };
  await table({ ...RED, ...night, ...open, comments: [CAUSE] }, [
    [
      'a night in which only a test failed closes the issue of CI',
      {},
      ['close 5', ...OPENED],
    ],
  ]);
});

test('a test has one issue, however many runs it failed in', async () => {
  const about = {
    runs: [ci(), pull({ id: 2, run_number: 10 })],
    jobs: { 1: [[HOST]], 2: [[HOST], [PASSED]] },
    logs: { [HOST.name]: A },
  };
  const [create, ...others] = await written(about);
  assert.deepEqual(others, []);
  assert.deepEqual(runsIn(create[6]), ['runs/1', 'runs/2']);
  assert.match(
    create[6],
    /\[CI #10\].*, passed on a re-run, 2026-12-28T19:00:00Z/,
  );
  const known = issue({ title: TITLE, body: `[CI #9](${url(1)})` });
  const [added] = await written({
    ...about,
    issues: [known],
    comments: [CAUSE],
  });
  assert.deepEqual(added.slice(0, 2), ['comment', '5']);
  assert.deepEqual(runsIn(added[3]), ['runs/2']);
  // A failure of yesterday's is no green, reported or not.
  const both = { ...known, body: `${known.body}\n[CI #10](${url(2)})` };
  await table({ comments: [CAUSE] }, [
    ['met', { ...about, issues: [both] }, []],
    ['not met again', { issues: [known] }, ['close 5']],
  ]);
});

test('a test that main has passed since it failed opens no issue, unless it comes and goes', async () => {
  const lint = job('Lint', 'success');
  const next = overrides => ({ runs: [{ ...NEXT, ...overrides }, ci()] });
  const passed = (...attempts) => ({ jobs: { 1: [[HOST]], 2: attempts } });
  const third = overrides =>
    ci({
      id: 3,
      head_sha: 'a5e1',
      created_at: '2026-12-28T22:00:00Z',
      ...overrides,
    });
  const fourth = { ...NEXT, id: 4, created_at: '2026-12-28T23:00:00Z' };
  const seq = { 1: [[HOST]], 2: [[PASSED]], 3: [[HOST]], 4: [[PASSED]] };
  const floor = job('Check (host, JDK 21)', 'failure');
  const twoJobs = second => ({
    jobs: { 1: [[HOST, floor]], 2: [second] },
    logs: { [HOST.name]: A, [floor.name]: A },
  });
  const night = overrides => ci({ event: 'workflow_dispatch', ...overrides });
  await table(GREEN, [
    ['the next push passed it', {}, []],
    ['a dispatch passed it', next({ event: 'workflow_dispatch' }), []],
    [
      'a dispatch by hand passed it',
      next({ event: 'workflow_dispatch', actor: PERSON }),
      [],
    ],
    [
      'the push failed in another job',
      {
        ...next({ conclusion: 'failure' }),
        ...passed([PASSED, job('Lint', 'failure')]),
      },
      [],
    ],
    [
      'a pull request passed it on a re-run, and then a push',
      {
        runs: [NEXT, pull({ id: 3 })],
        jobs: { 2: [[PASSED]], 3: [[HOST], [PASSED]] },
      },
      [],
    ],
    ['twice red, then green', { runs: [fourth, third(), ci()], jobs: seq }, []],

    ['the push did not run it', passed([lint]), OPENED],
    [
      'the push left it out',
      passed([job('Check (host)', 'skipped'), lint]),
      OPENED,
    ],
    ['on the same commit', next({ head_sha: SHA }), OPENED],
    ['before it failed', next({ created_at: '2026-12-28T17:00:00Z' }), OPENED],
    ['in the same minute', next({ created_at: NIGHT }), OPENED],
    [
      'only in a second attempt',
      {
        ...next({ run_attempt: 2 }),
        ...passed([job('Check (host)', 'cancelled')], [PASSED]),
      },
      OPENED,
    ],
    ['in a run that was stopped', next({ conclusion: 'cancelled' }), OPENED],
    ['in a run still under way', next({ status: 'in_progress' }), OPENED],
    [
      'in a pull request',
      next({ event: 'pull_request', head_branch: 'fix/x' }),
      OPENED,
    ],
    [
      'in a dispatch that compared no pictures',
      {
        runs: [
          {
            ...NEXT,
            event: 'workflow_dispatch',
            display_title: NEW_BASELINES_RUN,
          },
          CI_NIGHT,
          ci(),
        ],
      },
      OPENED,
    ],
    ['it was red at night', { runs: [NEXT, night()] }, OPENED],
    [
      'it was red in a dispatch by hand',
      { runs: [NEXT, night({ actor: PERSON }), CI_NIGHT] },
      [],
    ],
    [
      'red, green, red, green',
      { runs: [fourth, third(), NEXT, ci()], jobs: seq },
      OPENED,
    ],
    [
      'two jobs, both passed',
      twoJobs([PASSED, { ...floor, conclusion: 'success' }]),
      [],
    ],
    ['two jobs, one passed', twoJobs([PASSED, lint]), OPENED],
    [
      'one that hung',
      { jobs: { 1: [[job('Check (host)', 'timed_out')]], 2: [[PASSED]] } },
      [],
    ],
  ]);

  const { lines } = await swept(GREEN);
  assert.deepEqual(
    lines.filter(line => line.startsWith('main has passed')),
    [
      `main has passed it since: "${TITLE}"\n` +
        `- [Check (host)](${jobUrl(1)}), attempt 1 of [CI #9](${url(1)}), ${FAILED_AT}, ${SHA}`,
    ],
  );
});

test('the issue of a test closes once main has passed it after the cause was named', async () => {
  const body = reported(1).body;
  const issues = [issue({ title: TITLE, body })];
  const about = { ...GREEN, issues, comments: [CAUSE] };
  await table(about, [
    ['explained and green', {}, ['close 5']],
    ['not green yet', { runs: [ci()] }, []],
    ['no cause', { comments: [comment('Looking.')] }, []],
    ['the cause of a stranger', { comments: [stranger(CAUSE.body)] }, []],
    ['the cause is older than the failure', { comments: [OLD_CAUSE] }, []],
    [
      'the failure came after the cause, and is new',
      { issues: [issue({ title: TITLE })], comments: [OLD_CAUSE] },
      ['comment 5'],
    ],
    [
      'it was red at night, and green since',
      { runs: [NEXT, ci({ event: 'workflow_dispatch' })] },
      ['close 5'],
    ],
    [
      'it comes and goes, and is green at last',
      {
        runs: [
          { ...NEXT, id: 4, created_at: '2026-12-28T23:00:00Z' },
          { ...ci({ id: 3 }), created_at: '2026-12-28T22:00:00Z' },
          ...GREEN.runs,
        ],
        jobs: { ...RED.jobs, 3: [[HOST]], 4: [[PASSED]] },
      },
      ['close 5'],
    ],
    [
      'closed already',
      { issues: [closed('2026-12-29T03:00:00Z', { title: TITLE, body })] },
      [],
    ],
  ]);
  const [[, , , text], ...others] = await written({
    ...about,
    issues: [issue({ title: TITLE })],
  });
  assert.deepEqual(others, []);
  assert.match(text, /^Passed again, .*\n\nThese came before it:\n\n- \[Check/);
  assert.deepEqual(runsIn(text), ['runs/1']);
});

test('a failure that an issue of another title links is not filed again', async () => {
  const filed = (body, overrides) =>
    issue({
      number: 8,
      title: 'It hangs now and then',
      body,
      labels: [{ name: TEST_LABEL }],
      user: PERSON,
      author_association: 'OWNER',
      ...overrides,
    });
  const [ofJob, ofRun] = [`See ${jobUrl(1)}`, `See ${url(1)}`];
  const both = { logs: { [HOST.name]: `${A}${logged('BTest > b() FAILED')}` } };
  const other = {
    jobs: { 1: [[HOST, job('Check (kernel)', 'failure')]] },
    logs: { [HOST.name]: A, 'Check (kernel)': logged('BTest > b() FAILED') },
  };
  const B = 'create Failing test: BTest > b';
  const unread = { user: PERSON, author_association: 'NONE' };
  await table(RED, [
    ['its job', { issues: [filed(ofJob)] }, []],
    ['its run', { issues: [filed(ofRun)] }, []],
    ['a stranger', { issues: [filed(ofJob, unread)] }, OPENED],
    [
      'a writer, on the issue of a stranger',
      { issues: [filed('It hangs', unread)], comments: [comment(ofJob)] },
      [],
    ],
    [
      'a stranger, on it',
      {
        issues: [filed('It hangs')],
        comments: [stranger(ofJob)],
      },
      OPENED,
    ],
    [
      'the job failed in two tests',
      { ...both, issues: [filed(ofJob)] },
      [...OPENED, B],
    ],
    [
      'and it names one',
      { ...both, issues: [filed(`\`ATest\`: a(), ${ofJob}`)] },
      [B],
    ],
    [
      'and it names words that hold it',
      { ...both, issues: [filed(`MegATest: bar, ${ofJob}`)] },
      [...OPENED, B],
    ],
    [
      'and a stranger names one',
      {
        ...both,
        issues: [filed('ATest > a', unread)],
        comments: [comment(ofJob)],
      },
      [...OPENED, B],
    ],
    [
      'the run failed in two jobs',
      { ...other, issues: [filed(ofRun)] },
      [...OPENED, B],
    ],
    ['and it links the job of one', { ...other, issues: [filed(ofJob)] }, [B]],
    [
      'the issue of a workflow is about more than a test',
      { issues: [filed(ofJob, { title: 'Nightly: CI failed, twice' })] },
      OPENED,
    ],
    [
      'one that nobody touched since cannot know',
      { issues: [filed(ofJob, { updated_at: '2026-12-28T18:00:00Z' })] },
      OPENED,
    ],
    [
      'the open issue of that title comes first',
      { issues: [filed(ofJob), issue({ title: TITLE })] },
      // Its own comments link nothing yet.
      ['comment 5'],
    ],
    [
      'it comes before the closed one of that title',
      {
        issues: [
          closed('2026-12-20T00:00:00Z', { title: TITLE }),
          filed(ofJob),
        ],
      },
      [],
    ],
    [
      'an open one before a closed one',
      {
        runs: [ci(), { ...ci({ id: 3 }), created_at: '2026-12-28T22:00:00Z' }],
        jobs: { 1: [[HOST]], 3: [[HOST]] },
        issues: [
          filed(ofJob, {
            number: 7,
            state: 'closed',
            closed_at: '2026-12-28T21:00:00Z',
          }),
          filed(ofJob),
        ],
      },
      ['comment 8'],
    ],
    [
      'closed since',
      {
        issues: [
          filed(ofJob, { state: 'closed', closed_at: '2026-12-29T02:00:00Z' }),
        ],
      },
      [],
    ],
  ]);

  // One issue about two tests hears of the job that failed in both once.
  const writes = await written({
    ...both,
    runs: [ci(), ci({ id: 3 })],
    jobs: { 1: [[HOST]], 3: [[HOST]] },
    issues: [filed(`ATest > a and BTest > b: ${ofJob}`)],
  });
  assert.deepEqual(
    writes.map(([verb, number]) => [verb, number]),
    [['comment', '8']],
  );
  assert.equal(writes[0][3].match(/^- /gm).length, 1);
  assert.deepEqual(runsIn(writes[0][3]), ['runs/3']);
});

test('the issues of the tests have a label of their own, which the sweep makes and gives', async () => {
  const verbs = ({ calls }) =>
    calls.map(([what, verb, name]) => `${what} ${verb} ${name}`);
  const edit = [
    ...['issue', 'edit', '5', '--add-label', TEST_LABEL],
    ...['--remove-label', LABEL],
  ];
  const two = { logs: { [HOST.name]: `${A}${logged('BTest > b() FAILED')}` } };
  const opened = await swept({ ...RED, ...two });
  assert.deepEqual(verbs(opened), [
    'label create failing-test',
    'issue create --label',
    'issue create --label',
  ]);
  assert.deepEqual(opened.calls[0], [
    ...['label', 'create', 'failing-test', '--force', '--color', 'd93f0b'],
    '--description',
    'A test that was red on main, or passed only on a re-run of the same commit',
  ]);
  assert.equal(opened.calls[1][3], TEST_LABEL);

  const old = { title: TITLE, labels: [{ name: LABEL }] };
  const quiet = await swept({ issues: [issue({ ...old, comments: 0 })] });
  assert.deepEqual(verbs(quiet), ['label create failing-test', 'issue edit 5']);
  assert.deepEqual(quiet.calls[1], edit);
  const reopened = await swept({
    ...RED,
    issues: [closed('2026-12-20T00:00:00Z', old)],
  });
  assert.deepEqual(verbs(reopened), [
    'issue reopen 5',
    'label create failing-test',
    'issue edit 5',
    'issue comment 5',
  ]);

  await table({}, [
    ['a closed one stays', { issues: [closed(NIGHT, old)] }, []],
    ['one that has it', { issues: [issue({ title: TITLE })] }, []],
    [
      "a person's under a title of its own",
      { issues: [issue({ ...old, title: 'It hangs now and then' })] },
      [],
    ],
    ['one of a workflow', { issues: [issue()] }, []],
    [
      'one that has both is one issue',
      {
        issues: [
          issue({ ...old, labels: [{ name: LABEL }, { name: TEST_LABEL }] }),
        ],
        comments: [CAUSE],
      },
      ['edit 5', 'close 5'],
    ],
  ]);
  const nightly = await swept(SOAK);
  assert.deepEqual(verbs(nightly), ['issue create --label']);
});

test('a sweep asks GitHub each thing once, and no more than ten runs whether a job passed', async () => {
  const busy = await swept({
    ...RED,
    runs: [NEXT, ci({ event: 'workflow_dispatch' }), ci({ id: 3 })],
    jobs: { ...RED.jobs, 3: [[HOST]] },
    logs: { [HOST.name]: `${A}${logged('BTest > b() FAILED')}` },
    issues: [
      issue({ title: TITLE }),
      issue({ number: 6, title: 'Failing test: BTest > b' }),
      issue({ number: 7, title: 'It hangs', labels: [{ name: TEST_LABEL }] }),
    ],
    comments: [CAUSE],
  });
  assert.deepEqual(
    busy.asked.filter((path, at, all) => all.indexOf(path) !== at),
    [],
  );
  for (const some of [/^log /, /\/jobs/, /\/comments/])
    assert.ok(
      busy.asked.some(path => some.test(path)),
      String(some),
    );

  // Pushes that did not need the job, and before them one that passed it.
  const lint = [[job('Lint', 'success')]];
  const pushes = Array.from({ length: 12 }, (_, at) => ({
    ...NEXT,
    id: 20 + at,
    created_at: `2026-12-28T22:${10 + at}:00Z`,
  }));
  const jobs = {
    ...RED.jobs,
    ...Object.fromEntries(pushes.map(({ id }) => [id, lint])),
  };
  const jobsAsked = ({ asked }) =>
    asked
      .filter(path => path.includes('/jobs'))
      .map(path => Number(/runs\/(\d+)/.exec(path)[1]));
  const about = { ...RED, jobs, runs: [ci(), NEXT, ...pushes] };
  const given = await swept(about);
  // Of nightly.yml's own green run it asks whether it skipped a job.
  assert.deepEqual(jobsAsked(given), [
    OWN_NIGHT,
    ...[1, 31, 30, 29, 28, 27, 26, 25, 24, 23, 22],
  ]);
  assert.equal(given.writes.length, 1);
  // A dispatch runs every job, so it is asked first, and here it is enough.
  const full = { ...NEXT, event: 'workflow_dispatch' };
  const enough = await swept({ ...about, runs: [ci(), full, ...pushes] });
  assert.deepEqual(jobsAsked(enough), [OWN_NIGHT, 1, 2]);
  assert.deepEqual(enough.writes, []);
});

test('the sweep finds the issue that CONTRIBUTING.md has a person file', async () => {
  const [, title, label] =
    /as `([^`]+)`, in the log's words and labelled `([^`]+)`/.exec(
      readFileSync(new URL('../../CONTRIBUTING.md', import.meta.url), 'utf8'),
    );
  assert.equal(label, TEST_LABEL);
  const filed = closed('2026-12-28T20:00:00Z', {
    title: title.replace('<class or file>', 'ATest').replace('<test>', 'a'),
    labels: [{ name: label }],
  });
  const about = { ...RED, jobs: { 1: [[HOST], [PASSED]] }, issues: [filed] };
  await table(about, [
    ['before it was closed', { runs: [pull()] }, []],
    [
      'after it was closed',
      { runs: [pull({ created_at: '2026-12-28T21:00:00Z' })] },
      ['reopen 5', 'comment 5'],
    ],
  ]);
});

test('a push to main reports each job that hung, before or after the next push, but none stopped by hand', async () => {
  const at = time => ({ completed_at: `2026-12-28T${time}Z` });
  const github = await swept({
    runs: [
      // It waits for the run before it, and cancels none of its jobs.
      ci({ id: 2, status: 'queued', created_at: '2026-12-28T18:55:01Z' }),
      ci({ conclusion: 'cancelled' }),
    ],
    jobs: {
      1: [
        [
          job('Check (host)', 'cancelled', at('18:55:00')),
          job('Check (runtime)', 'cancelled', at('19:14:00')),
          job('Lint', 'cancelled', at('19:14:01')),
          job(GATE, 'failure'),
        ],
      ],
    },
    hung: ['Check (host)', 'Check (runtime)'],
  });
  assert.deepEqual(
    github.writes.map(([verb, , , , title]) => [verb, title]),
    [
      ['create', 'Failing test: the job Check (host)'],
      ['create', 'Failing test: the job Check (runtime)'],
    ],
  );
  // Each of the three is asked for: only the annotation tells which hung.
  assert.equal(
    github.asked.filter(path => path.endsWith('/annotations')).length,
    3,
  );
});

test('a job that hung, or that names many tests, has one issue, and one that names none has none', async () => {
  const stopped = job('Check (host)', 'cancelled');
  const many = count =>
    logged(...Array.from({ length: count }, (_, n) => `T > t${n}() FAILED`));
  const whole = ['create Failing test: the job Check (host)'];
  const flaky = { runs: [pull()], jobs: { 1: [[HOST], [PASSED]] } };
  await table(flaky, [
    [
      'stopped at its time limit',
      { jobs: { 1: [[stopped], [PASSED]] }, hung: ['Check (host)'] },
      whole,
    ],
    [
      'stopped at its time limit, in the other word for it',
      { jobs: { 1: [[job('Check (host)', 'timed_out')], [PASSED]] } },
      whole,
    ],
    ['stopped by hand', { jobs: { 1: [[stopped], [PASSED]] } }, []],
    ['a store that did not start', { logs: { [HOST.name]: many(400) } }, whole],
    ['a lost runner', {}, []],
    ['a compiler', { logs: { [HOST.name]: logged('BUILD FAILED') } }, []],
  ]);
  const ten = await written({ ...flaky, logs: { [HOST.name]: many(10) } });
  assert.equal(ten.length, 10);
  const [hung] = await written({
    runs: [pull()],
    jobs: { 1: [[stopped], [PASSED]] },
    hung: ['Check (host)'],
  });
  assert.match(hung[6], /, stopped at its time limit, passed on a re-run, /);
});

test('a title fits GitHub, and nothing a pull request names is a command to the runner', async () => {
  const about = {
    runs: [pull({ name: 'CI](https://x) @me [##[error]' })],
    jobs: { 1: [[HOST], [PASSED]], 2: [[PASSED]] },
    logs: {
      [HOST.name]: logged(
        '1) ::warning::x.ts:1:1 › foo',
        'ATest > a ###[error]b() FAILED',
        `Ts > ${'very '.repeat(80)}() FAILED`,
      ),
    },
  };
  const { lines, writes } = await swept(about);
  assert.equal(writes.length, 3);
  // GitHub would trim the space at its end, and the next sweep not find it.
  assert.deepEqual(
    writes.map(([, , , , title]) => title.length),
    [
      'Failing test: ATest > a ### [error]b'.length,
      253,
      'Failing test: ::warning::x.ts > foo'.length,
    ],
  );
  assert.match(writes[0][6], / of \[CI\(https\/\/x\) me error #9\]\(/);
  const passed = await swept({ ...about, runs: [NEXT, ...about.runs] });
  assert.deepEqual(passed.writes, []);
  assert.equal(passed.lines.length, 3);
  // The older form of a command counts wherever it stands in a line.
  for (const line of [...lines, ...passed.lines])
    assert.doesNotMatch(line, /^\s*::|##\[/m);
});

test('a dry run says what it would write, and writes nothing', async () => {
  const { calls, lines } = await swept(
    {
      runs: [run(), ci({ id: 2 })],
      jobs: { ...SOAK.jobs, 2: [[HOST]] },
      logs: { [HOST.name]: A },
      issues: [
        issue({ title: 'Failing test: BTest > b', labels: [{ name: LABEL }] }),
      ],
    },
    { dryRun: true },
  );
  assert.deepEqual(calls, []);
  assert.deepEqual(
    lines.map(line => JSON.parse(line).slice(0, 2).join(' ')),
    ['issue create', 'label create', 'issue create', 'issue edit'],
  );
  assert.match(lines[0], /^\["issue","create",.*Nightly: Soak failed/);
});

test('the script sweeps all of it, and writes', () => {
  const bin = mkdtempSync(join(tmpdir(), 'nightly-'));
  const asked = join(bin, 'asked');
  const jobs = [{ ...SOAK.jobs[1][0][0], id: jobId(1), html_url: jobUrl(1) }];
  writeFileSync(
    join(bin, 'gh'),
    `#!/bin/sh
echo "$*" >> '${asked}'
case "$*" in
  *soak.yml*) echo '${JSON.stringify({ workflow_runs: [run()] })}' ;;
  *attempts*) echo '${JSON.stringify([{ jobs }])}' ;;
  *--slurp*) echo '[]' ;;
  *commits*) echo '[{ "sha": "x" }]' ;;
  *) echo '{ "workflow_runs": [] }' ;;
esac
`,
    { mode: 0o755 },
  );
  try {
    execFileSync(
      process.execPath,
      [fileURLToPath(new URL('./nightly-issues.mjs', import.meta.url))],
      { env: { ...process.env, PATH: `${bin}:${process.env.PATH}` } },
    );
    const questions = readFileSync(asked, 'utf8');
    for (const path of [
      ...[...WORKFLOWS, NIGHTLY_WORKFLOW].map(
        workflow => `${workflow}/runs?branch=main`,
      ),
      'ci.yml/runs?event=pull_request',
      'issues?labels=nightly-failure&state=all',
      'issues?labels=failing-test&state=all',
      'issue create --label nightly-failure --title Nightly: Soak failed',
    ])
      assert.ok(questions.includes(path), path);
  } finally {
    rmSync(bin, { recursive: true, force: true });
  }
});

const workflowFile = name =>
  readFileSync(new URL(`../workflows/${name}`, import.meta.url), 'utf8');

test('nightly.yml dispatches the workflows the sweep watches, at the time it knows', () => {
  const nightly = workflowFile('nightly.yml');
  const dispatched = text =>
    [...text.matchAll(/gh workflow run (\S+\.yml) --ref main/g)].map(
      ([, file]) => file,
    );
  assert.deepEqual(dispatched(nightly), WORKFLOWS);
  for (const [file, name] of Object.entries(WORKFLOW_NAMES)) {
    const workflow = workflowFile(file);
    // The title of an issue has it, also when the workflow has no run.
    assert.equal(/^name: (.+)$/m.exec(workflow)[1], name, file);
    // A workflow with a schedule of its own would run where no sweep looks.
    assert.doesNotMatch(workflow, /^ {2}schedule:/m, file);
  }
  // Its own runs are swept as well, under its name.
  assert.equal(/^name: (.+)$/m.exec(nightly)[1], NIGHTLY_WORKFLOW_NAME);

  const night = new Date(FIRST_NIGHT);
  const crons = [...nightly.matchAll(/- cron: '(\d+) (\d+) \* \* (\S)'/g)];
  assert.deepEqual(
    crons.map(([, minute, hour, day]) => [Number(hour), minute >= 30, day]),
    [
      [night.getUTCHours(), true, '*'],
      [night.getUTCHours(), true, String(night.getUTCDay())],
    ],
  );
  assert.equal(night.getUTCMinutes(), 30);
  const [, , weekly] = nightly.split(/^ {6}- name: /m);
  assert.deepEqual(dispatched(weekly), [WORKFLOWS.at(-1)]);
  const [, minute, hour, day] = crons[1];
  assert.equal(
    nightly.split(`'${minute} ${hour} * * ${day}'`).length,
    4,
    'the weekly schedule, and the condition of each step',
  );
  const [, hours] = /date -d '(\d+) hours ago'/.exec(nightly);
  assert.ok(
    hours * 3_600_000 >= 24 * 3_600_000 + LATEST_START,
    'a night that began late still sees what merged after the one before',
  );
});

test('nightly-issues.yml runs both scripts, with what each may read and write', () => {
  const workflow = workflowFile('nightly-issues.yml');
  assert.match(workflow, /^ {4}- cron: '30 6 \* \* \*'$/m);
  assert.deepEqual(
    [...workflow.matchAll(/^ {8}run: (.+)$/gm)].map(([, command]) => command),
    [
      'node .github/scripts/nightly-issues.mjs',
      'node .github/scripts/patrol.mjs',
    ],
  );
  assert.deepEqual(
    [...workflow.matchAll(/^ {6}([\w-]+: (?:read|write))$/gm)].map(
      ([, permission]) => permission,
    ),
    [
      'actions: read',
      'checks: read',
      'contents: read',
      'issues: write',
      'pull-requests: read',
    ],
  );
});

test('closed writer link reopens, human reopen needs new cause, flake checks, pagination dedup, ReDoS, cross-issue run link, old nightly ci.yml, nested Gradle', async () => {
  // A writer's link on a closed issue without a Cause explaining it must reopen and comment
  for (const [what, about] of [
    [
      'closed test issue',
      {
        runs: [ci()],
        jobs: { 1: [[HOST]] },
        logs: { [HOST.name]: A },
        issues: [
          closed('2026-12-25T00:00:00Z', {
            title: 'Failing test: ATest > a',
            updated_at: '2026-12-29T00:00:00Z',
          }),
        ],
        comments: [
          comment(`Failed again: ${jobUrl(1)}`, {
            created_at: '2026-12-29T00:00:00Z',
          }),
        ],
      },
    ],
    [
      'closed nightly issue',
      {
        ...SOAK,
        issues: [
          closed('2026-12-25T00:00:00Z', {
            updated_at: '2026-12-29T00:00:00Z',
          }),
        ],
        comments: [
          comment(`Failed again: ${jobUrl(1)}`, {
            created_at: '2026-12-29T00:00:00Z',
          }),
        ],
      },
    ],
    [
      'closed issue of another title linked by writer',
      {
        runs: [ci()],
        jobs: { 1: [[HOST]] },
        logs: { [HOST.name]: A },
        issues: [
          closed('2026-12-25T00:00:00Z', {
            title: 'Flaky ATest',
            body: 'Old report.',
            updated_at: '2026-12-29T00:00:00Z',
          }),
        ],
        comments: [
          comment(`Seen in ${jobUrl(1)}`, {
            created_at: '2026-12-29T00:00:00Z',
          }),
        ],
      },
    ],
  ])
    assert.deepEqual(await done(about), ['reopen 5', 'comment 5'], what);

  // Issue closed by `Fixes #` (no bot closing comment) and reopened by a person stays open until a newer Cause
  const humanReopened = issue({
    state_reason: 'reopened',
    comments: 2,
    body: 'Opened earlier.',
  });
  const reopenEvents = [
    {
      event: 'reopened',
      actor: PERSON,
      created_at: '2026-12-29T03:00:00Z',
    },
  ];
  assert.deepEqual(
    await done({
      issues: [humanReopened],
      comments: [
        comment('Cause: fixed by #100.', {
          created_at: '2026-12-21T00:00:00Z',
        }),
        comment('Still happens.', { created_at: '2026-12-29T03:01:00Z' }),
      ],
      events: reopenEvents,
    }),
    [],
    'old Cause must not close a human-reopened issue',
  );
  assert.deepEqual(
    await done({
      issues: [humanReopened],
      comments: [
        comment('Cause: fixed by #100.', {
          created_at: '2026-12-21T00:00:00Z',
        }),
        comment('Cause: second fix in #200.', {
          created_at: '2026-12-29T04:00:00Z',
        }),
      ],
      events: reopenEvents,
    }),
    ['close 5'],
    'Cause newer than human reopen closes the issue',
  );
  // Bot-authored reopen event must not override a Cause newer than the failure timestamp
  assert.deepEqual(
    await done({
      issues: [humanReopened],
      comments: [
        comment('Cause: fixed by #100.', {
          created_at: '2026-12-28T20:00:00Z',
        }),
        reported(1, FAILED_AT, { created_at: '2026-12-29T01:30:00Z' }),
      ],
      events: [
        {
          event: 'reopened',
          actor: BOT,
          created_at: '2026-12-29T01:29:59Z',
        },
      ],
    }),
    ['close 5'],
    'bot reopen event does not invalidate a Cause newer than the failure',
  );

  // reportedUntil handles null body safely
  assert.deepEqual(
    await done({
      issues: [issue()],
      comments: [report(null, { created_at: '2026-12-28T19:30:00Z' }), CAUSE],
    }),
    ['close 5'],
    'null bot comment body does not throw in reportedUntil',
  );

  // More than 10 job-less pushes between green run and second failure must not hide red-green-red-green flake
  const filler = Array.from({ length: 12 }, (_, i) =>
    ci({
      id: 20 + i,
      head_sha: `fill-${i}`,
      conclusion: 'success',
      created_at: `2026-12-28T${String(20 + Math.floor(i / 4)).padStart(2, '0')}:${String((i % 4) * 10 + 1).padStart(2, '0')}:00Z`,
    }),
  );
  assert.deepEqual(
    await done({
      runs: [
        ci({
          id: 1,
          head_sha: 's1',
          created_at: '2026-12-28T18:00:00Z',
        }),
        ci({
          id: 2,
          head_sha: 's2',
          conclusion: 'success',
          created_at: '2026-12-28T19:00:00Z',
        }),
        ...filler,
        ci({
          id: 3,
          head_sha: 's3',
          created_at: '2026-12-29T01:00:00Z',
        }),
        ci({
          id: 4,
          head_sha: 's4',
          conclusion: 'success',
          created_at: '2026-12-29T02:00:00Z',
        }),
      ],
      jobs: {
        1: [[HOST]],
        2: [[PASSED]],
        ...Object.fromEntries(
          filler.map(({ id }) => [id, [[job('Lint', 'success')]]]),
        ),
        3: [[HOST]],
        4: [[PASSED]],
      },
      logs: { [HOST.name]: A },
    }),
    ['create Failing test: ATest > a'],
    'cap in between-failures check fails closed so flake is reported',
  );

  // Same-commit rerun pass or same-commit green main run proves a flake
  for (const [what, runs, jobs] of [
    [
      'push A fails att 1 & passes att 2, push C fails, push D passes',
      [
        ci({
          id: 1,
          head_sha: 's1',
          conclusion: 'success',
          run_attempt: 2,
          created_at: '2026-12-28T18:00:00Z',
        }),
        ci({ id: 2, head_sha: 's2', created_at: '2026-12-28T20:00:00Z' }),
        ci({
          id: 3,
          head_sha: 's3',
          conclusion: 'success',
          created_at: '2026-12-28T21:00:00Z',
        }),
      ],
      { 1: [[HOST], [PASSED]], 2: [[HOST]], 3: [[PASSED]] },
    ],
    [
      'push A fails, manual dispatch A passes, push C fails, push D passes',
      [
        ci({ id: 1, head_sha: 's1', created_at: '2026-12-28T18:00:00Z' }),
        ci({
          id: 2,
          event: 'workflow_dispatch',
          actor: PERSON,
          head_sha: 's1',
          conclusion: 'success',
          created_at: '2026-12-28T19:00:00Z',
        }),
        ci({ id: 3, head_sha: 's2', created_at: '2026-12-28T20:00:00Z' }),
        ci({
          id: 4,
          head_sha: 's3',
          conclusion: 'success',
          created_at: '2026-12-28T21:00:00Z',
        }),
      ],
      { 1: [[HOST]], 2: [[PASSED]], 3: [[HOST]], 4: [[PASSED]] },
    ],
    [
      'push sha1 fails, push sha2 passes, manual dispatch sha2 fails, push sha3 passes',
      [
        ci({
          id: 99,
          event: 'workflow_dispatch',
          head_sha: SHA,
          conclusion: 'success',
          created_at: NIGHT,
        }),
        ci({ id: 1, head_sha: 's1', created_at: '2026-12-28T18:00:00Z' }),
        ci({
          id: 2,
          head_sha: 's2',
          conclusion: 'success',
          created_at: '2026-12-28T19:00:00Z',
        }),
        ci({
          id: 3,
          event: 'workflow_dispatch',
          actor: PERSON,
          head_sha: 's2',
          created_at: '2026-12-28T20:00:00Z',
        }),
        ci({
          id: 4,
          head_sha: 's3',
          conclusion: 'success',
          created_at: '2026-12-28T21:00:00Z',
        }),
      ],
      {
        99: [[job('Lint', 'success')]],
        1: [[HOST]],
        2: [[PASSED]],
        3: [[HOST]],
        4: [[PASSED]],
      },
    ],
    [
      'push fails att 1, passes att 2, fails att 3 on re-run all, then newer push passes',
      [
        ci({
          id: 1,
          head_sha: 's1',
          conclusion: 'failure',
          run_attempt: 3,
          created_at: '2026-12-28T18:00:00Z',
        }),
        ci({
          id: 2,
          head_sha: 's2',
          conclusion: 'success',
          created_at: '2026-12-28T20:00:00Z',
        }),
      ],
      { 1: [[HOST], [PASSED], [HOST]], 2: [[PASSED]] },
    ],
  ])
    assert.deepEqual(
      await done({ runs, jobs, logs: { [HOST.name]: A } }),
      ['create Failing test: ATest > a'],
      what,
    );

  // Paginated ci.yml run repeated across page boundaries is reported once
  const dupWorld = world({
    runs: [ci()],
    jobs: { 1: [[HOST]] },
    logs: { [HOST.name]: A },
  });
  const dupWrites = [];
  await sweep({
    gh: (...args) => {
      if (args[0] === 'issue') {
        dupWrites.push(args.slice(1));
        return '';
      }
      if (args[0] === 'label') return '';
      if (args.includes('--slurp') && args.at(-1).includes('event=push')) {
        const page = JSON.parse(dupWorld.gh(...args))[0];
        return JSON.stringify([page, page]);
      }
      return dupWorld.gh(...args);
    },
    now: NOW,
    log: () => {},
  });
  assert.equal(dupWrites.length, 1);
  assert.equal(
    dupWrites[0][6].match(/^- \[Check \(host\)\]/gm)?.length,
    1,
    'duplicate run across pages must emit only one failure line',
  );

  // Bare run link on another Failing test issue must not hijack an unrelated test failure
  assert.deepEqual(
    await done({
      runs: [ci()],
      jobs: { 1: [[HOST]] },
      logs: { [HOST.name]: A },
      issues: [
        issue({
          number: 7,
          title: 'Failing test: BTest > b',
          body: 'BTest failed earlier.',
        }),
      ],
      comments: {
        7: [
          comment(`Green for BTest in ${url(1)}`, {
            created_at: '2026-12-29T00:00:00Z',
          }),
        ],
      },
    }),
    ['create Failing test: ATest > a'],
    'bare run link on another test issue must not swallow ATest',
  );

  // Red nightly ci.yml older than WINDOW naming a test stays solely on the test track (zero gap and zero double triage)
  const oldNight = {
    runs: [
      ci({
        event: 'workflow_dispatch',
        created_at: '2026-12-27T18:00:00Z',
        updated_at: '2026-12-27T18:40:00Z',
      }),
    ],
    jobs: { 1: [[HOST]] },
    logs: { [HOST.name]: A },
    tip: SHA,
  };
  assert.deepEqual(
    await done(oldNight),
    ['create Failing test: ATest > a'],
    'nightly ci.yml outside 36h window without an issue creates Failing test, never Nightly: CI failed',
  );
  assert.deepEqual(
    await done({
      ...oldNight,
      issues: [
        issue({
          title: 'Failing test: ATest > a',
          body: `- [Check (host)](${jobUrl(1)}), attempt 1 of [CI #9](${url(1)}), 2026-12-27T18:35:00Z, ${SHA}`,
        }),
      ],
    }),
    [],
    'nightly ci.yml outside 36h window with open test issue does not open Nightly: CI failed',
  );
  assert.deepEqual(
    await done({
      ...oldNight,
      issues: [
        closed('2026-12-28T06:00:00Z', {
          title: 'Failing test: ATest > a',
          body: `- [Check (host)](${jobUrl(1)}), attempt 1 of [CI #9](${url(1)}), 2026-12-27T18:35:00Z, ${SHA}`,
        }),
      ],
    }),
    [],
    'nightly ci.yml outside 36h window with closed test issue does not open Nightly: CI failed',
  );

  // ReDoS resistance, Playwright newline guard, long parameterized row truncation, nested Gradle vs indexed row ending in ()
  const start = performance.now();
  const hostile = [
    `${'FAIL  '.repeat(2000)}${'x.test.'.repeat(2000)} y`,
    `${' '.repeat(32000)}1) a.spec.ts:1:1 › foo`,
    `  1) [unclosed\nstill] › e2e/shop.spec.ts:12:3 › suite › test`,
    'OrderTest > ship(Order) > rejects() FAILED',
    `LongRowTest > parses(String) > [1] ${'x'.repeat(2500)} FAILED`,
    'RowParenTest > parses(String) > [1] foo() FAILED',
    'RowParenTest > parses(String) > [2] bar FAILED',
    ' FAIL  src/a.test.ts > prints FAIL  in output [ src/a.test.ts ]',
  ].join('\n');
  const parsed = failedTests(hostile);
  assert.ok(
    performance.now() - start < 200,
    'hostile log lines must parse in linear time (<200ms)',
  );
  assert.deepEqual(parsed, [
    'OrderTest > ship(Order) > rejects',
    'LongRowTest > parses',
    'RowParenTest > parses',
    'src/a.test.ts > prints FAIL  in output',
    'a.spec.ts > foo',
  ]);

  // Sibling tests sharing first & last segments or a word-prefix are not swallowed by a linked issue
  assert.deepEqual(
    await done({
      runs: [ci()],
      jobs: { 1: [[HOST]] },
      logs: {
        [HOST.name]: logged(
          'OrderTest > when paid > ships it() FAILED',
          'OrderTest > when cancelled > ships it() FAILED',
        ),
      },
      issues: [
        issue({
          number: 8,
          title: 'Failing test: OrderTest > when paid > ships it',
          body: `Red in ${jobUrl(1)}`,
          user: PERSON,
          author_association: 'OWNER',
        }),
      ],
    }),
    ['create Failing test: OrderTest > when cancelled > ships it'],
    'sibling nested test with same first and last segment must still get its own issue',
  );
  assert.deepEqual(
    await done({
      runs: [ci()],
      jobs: { 1: [[HOST]] },
      logs: {
        [HOST.name]: logged(
          'OrderTest > ships() FAILED',
          'OrderTest > ships twice() FAILED',
        ),
      },
      issues: [
        issue({
          number: 8,
          title: 'Failing test: OrderTest > ships twice',
          body: `OrderTest > ships twice failed in ${jobUrl(1)}`,
          user: PERSON,
          author_association: 'OWNER',
        }),
      ],
    }),
    ['create Failing test: OrderTest > ships'],
    'word-prefix sibling test must not be swallowed by longer-named issue',
  );

  // Bot-opened issue renamed by a writer still matches when its job failed two tests
  assert.deepEqual(
    await done({
      runs: [ci()],
      jobs: { 1: [[HOST]] },
      logs: { [HOST.name]: `${A}${logged('BTest > b() FAILED')}` },
      issues: [
        issue({
          number: 8,
          title: 'ATest > a: the pool closes first',
          body: `See ${jobUrl(1)}`,
        }),
      ],
    }),
    ['create Failing test: BTest > b'],
    'renamed bot issue naming ATest > a is not duplicated',
  );

  // Bare run link in an issue about a non-test failure must not swallow a test failure in the same run
  assert.deepEqual(
    await done({
      runs: [ci()],
      jobs: { 1: [[job('Quality', 'failure'), HOST]] },
      logs: { Quality: logged('error TS2345'), [HOST.name]: A },
      issues: [
        issue({
          number: 8,
          title: 'The type check of main is red',
          body: `See ${url(1)}`,
          user: PERSON,
          author_association: 'OWNER',
        }),
      ],
    }),
    ['create Failing test: ATest > a'],
    'run with a non-test failure is not alone.run for a bare run link',
  );

  // Nightly ci.yml cancelled by hand after a named test failed leaves the night unfinished
  const cancelledAfterTest = {
    runs: [
      ci({
        id: 2,
        event: 'workflow_dispatch',
        conclusion: 'cancelled',
        created_at: NIGHT,
      }),
    ],
    jobs: { 2: [[HOST, job('Quality', 'cancelled')]] },
    logs: { [HOST.name]: A },
  };
  assert.deepEqual(
    await done({
      ...cancelledAfterTest,
      issues: [
        issue({
          title: 'Nightly: CI failed',
          body: `- [Quality](${jobUrl(1)}), attempt 1 of [CI #8](${url(1)}), 2026-12-27T19:00:00Z, prev`,
        }),
      ],
      comments: [CAUSE],
      tip: 'newer',
    }),
    ['comment 5', 'create Failing test: ATest > a'],
    'cancelled ci.yml night must not close Nightly: CI failed as passed',
  );
  assert.deepEqual(
    await done({ ...cancelledAfterTest, tip: 'newer' }),
    ['create Nightly: CI failed', 'create Failing test: ATest > a'],
    'cancelled ci.yml night still reports unfinished night when main moved',
  );

  // Nightly: CI failed must not close when the job it tracks was skipped behind a test failure
  assert.deepEqual(
    await done({
      runs: [ci({ id: 2, event: 'workflow_dispatch', created_at: NIGHT })],
      jobs: {
        2: [[HOST, job('View engine', 'skipped'), job(GATE, 'failure')]],
      },
      logs: { [HOST.name]: A },
      issues: [
        issue({
          title: 'Nightly: CI failed',
          body: `- [View engine](${jobUrl(1)}), attempt 1 of [CI #8](${url(1)}), 2026-12-27T19:00:00Z, prev`,
        }),
      ],
      comments: [CAUSE],
    }),
    ['create Failing test: ATest > a'],
    'skipped dependent job must not close Nightly: CI failed',
  );

  // Open test issue must not auto-close while its linked run is currently re-running (in_progress)
  assert.deepEqual(
    await done({
      runs: [ci({ id: 1, status: 'in_progress', conclusion: null })],
      issues: [
        issue({
          title: 'Failing test: ATest > a',
          body: reported(1).body,
        }),
      ],
      comments: [CAUSE],
    }),
    [],
    'in-progress rerun of linked run blocks not-met-again auto-close',
  );
});
