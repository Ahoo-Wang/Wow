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
  sweep,
  WORKFLOWS,
} from './nightly-issues.mjs';

/** The sweep of a Tuesday morning. */
const NOW = Date.parse('2026-12-29T06:30:00Z');
const NIGHT = '2026-12-28T18:34:00Z';
const SHA = 'ddb557db7bf0077ca3e5466624eb06909474b7ba';
const NAMES = {
  'soak.yml': 'Soak',
  'ci.yml': 'CI',
  'migration-rehearsal.yml': 'Migration rehearsal',
};

const url = id => `https://github.com/o/r/actions/runs/${id}`;
const run = (overrides = {}) => {
  const it = {
    id: 1,
    workflow: 'soak.yml',
    event: 'workflow_dispatch',
    head_branch: 'main',
    head_sha: SHA,
    status: 'completed',
    conclusion: 'failure',
    run_number: 9,
    run_attempt: 1,
    created_at: NIGHT,
    ...overrides,
  };
  return {
    name: NAMES[it.workflow] ?? it.workflow,
    html_url: url(it.id),
    ...it,
  };
};
const job = (name, conclusion, overrides = {}) => ({
  id: name,
  name,
  conclusion,
  html_url: `https://job/${name}`,
  ...overrides,
});
const issue = (overrides = {}) => ({
  number: 5,
  title: 'Nightly: Soak failed',
  state: 'open',
  body: 'It failed.',
  comments: 1,
  ...overrides,
});
const comment = (body, overrides = {}) => ({
  body,
  author_association: 'OWNER',
  user: { login: 'someone' },
  html_url: 'https://comment',
  ...overrides,
});
const report = body =>
  comment(body, {
    author_association: 'NONE',
    user: { login: 'github-actions[bot]' },
  });
const CAUSE = comment('Cause: the pool closed first.');

/**
 * GitHub as far as a sweep asks it. Each workflow that `runs` leaves out was
 * green last night. `jobs` holds a run's attempts, by its id, and `logs` those
 * of the jobs whose runner was not lost.
 */
function world({
  runs = [],
  jobs = {},
  logs = {},
  hung = [],
  issues = [],
  comments = [],
  tip = SHA,
}) {
  const given = new Set(
    runs
      .filter(({ event }) => event === 'workflow_dispatch')
      .map(({ workflow }) => workflow),
  );
  const every = [
    ...runs,
    ...WORKFLOWS.filter(workflow => !given.has(workflow)).map(workflow =>
      run({ workflow, conclusion: 'success' }),
    ),
  ];
  const answer = path => {
    const { pathname, searchParams: query } = new URL(path, 'https://api/');
    const [, second, id, , attempt] = pathname.split('/').slice(4);
    if (pathname.endsWith('/comments')) return comments;
    if (pathname.endsWith('/issues'))
      return query.get('labels') === LABEL && query.get('state') === 'all'
        ? issues
        : [];
    if (pathname.endsWith('/annotations'))
      return hung.includes(decodeURIComponent(second))
        ? [{ message: 'The job has exceeded the maximum execution time of 1m' }]
        : [{ message: 'The operation was canceled.' }];
    if (pathname.endsWith('/commits'))
      return Date.parse(query.get('until')) <= NOW ? [{ sha: tip }] : [];
    if (pathname.endsWith('/jobs')) return { jobs: jobs[id][attempt - 1] };
    const from = Date.parse(query.get('created')?.replace('>=', '') ?? 0);
    return {
      workflow_runs: every.filter(
        it =>
          it.workflow === id &&
          it.event === query.get('event') &&
          it.head_branch === (query.get('branch') ?? it.head_branch) &&
          it.status === (query.get('status') ?? it.status) &&
          Date.parse(it.created_at) >= from,
      ),
    };
  };
  const writes = [];
  const asked = [];
  const gh = (...args) => {
    if (args[0] === 'run') {
      const [attempt, id] = ['--attempt', '--job'].map(
        name => args[args.indexOf(name) + 1],
      );
      const failed = Object.values(jobs).map(attempts => attempts[attempt - 1]);
      if (
        !failed.flat().some(it => it?.id === id && it.conclusion === 'failure')
      )
        return 'the log of another attempt';
      if (logs[id] === undefined)
        throw new Error(`Command failed: gh\nlog not found: ${id}`);
      return logs[id];
    }
    if (args[0] === 'issue') {
      writes.push(args.slice(1));
      return '';
    }
    asked.push(args.at(-1));
    const found = answer(args.at(-1));
    return JSON.stringify(args.includes('--slurp') ? [found] : found);
  };
  return { gh, writes, asked };
}

/** What a sweep of that world writes. */
async function written(about, now = NOW) {
  const github = world(about);
  await sweep({ ...github, now, log: () => {} });
  return github.writes;
}
/** The same in short: what it does to which issue. */
const done = async (about, now) =>
  (await written(about, now)).map(([verb, ...rest]) =>
    verb === 'create' ? `create ${rest[3]}` : `${verb} ${rest[0]}`,
  );

const SOAK = { runs: [run()], jobs: { 1: [[job('eShop Soak', 'failure')]] } };

test('a failed nightly opens an issue that names the run and the jobs that failed', async () => {
  const [[verb, ...args], ...others] = await written({
    runs: [run()],
    jobs: {
      1: [
        [
          job('eShop Soak', 'failure'),
          job('@me](x) Shard', 'timed_out', { html_url: 'https://job/2' }),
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
  assert.deepEqual(args[5].split('\n').slice(0, 3), [
    `- [eShop Soak](https://job/eShop Soak), attempt 1 of [Soak #9](${url(1)}), 2026-12-28, ${SHA}`,
    `- [me(x) Shard](https://job/2), attempt 1 of [Soak #9](${url(1)}), 2026-12-28, ${SHA}`,
    '',
  ]);
  assert.match(args[5], /in a comment that starts with `Cause:`/);
});

test('a failure comments on the issue, or opens it again, and is reported once', async () => {
  const named = `Failed again.\n\n- [x](y) of [Soak #9](${url(1)}), and so on`;
  const closed = closed_at => issue({ state: 'closed', closed_at });
  for (const [what, about, expected] of [
    ['new to the open issue', { issues: [issue()] }, ['comment 5']],
    ['named in its body', { issues: [issue({ body: named })] }, []],
    [
      'named in a report',
      { issues: [issue()], comments: [report(named), CAUSE] },
      [],
    ],
    [
      'named by someone else',
      { issues: [issue()], comments: [comment(named)] },
      ['comment 5'],
    ],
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
    [
      'another workflow has an issue',
      { issues: [issue({ title: 'Nightly: CI failed' })] },
      ['create Nightly: Soak failed'],
    ],
  ])
    assert.deepEqual(await done({ ...SOAK, ...about }), expected, what);
});

test('green closes an issue only when someone who may write named the cause after the last failure', async () => {
  const again = report('Failed again.');
  for (const [comments, closes] of [
    [[CAUSE], true],
    [[again, comment('Looked at it.\n\n**Root cause:** #8793')], true],
    [[comment('Cause: a 429', { author_association: 'COLLABORATOR' })], true],
    [[comment('Cause：连接池先关了')], true],
    [[comment('Failed again on my machine.\nCause: the clock')], true],
    // Not a report: anyone could keep the issue open that way.
    [[CAUSE, comment('Failed again', { author_association: 'NONE' })], true],
    [[CAUSE, again], false],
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
      comments.at(-1).body,
    );
  const [close] = await written({ issues: [issue()], comments: [CAUSE] });
  assert.match(
    close[3],
    /^Passed again, and https:\/\/comment names the cause/,
  );
  // An issue without a comment names none, and is not read.
  const quiet = world({ issues: [issue({ comments: 0 })] });
  await sweep({ ...quiet, now: NOW, log: () => {} });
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
  assert.deepEqual(await done(about), ['create Nightly: Soak failed']);
  const named = issue({ body: `[Soak #9](${url(1)})` });
  assert.deepEqual(
    await done({ ...about, issues: [named], comments: [CAUSE] }),
    [],
  );
});

test('a failure that a green run followed before the sweep is reported', async () => {
  const about = {
    ...SOAK,
    runs: [run({ id: 2, conclusion: 'success', run_number: 10 }), run()],
  };
  assert.deepEqual(await done(about), ['create Nightly: Soak failed']);
  const named = issue({ body: `[Soak #9](${url(1)})` });
  assert.deepEqual(
    await done({ ...about, issues: [named], comments: [CAUSE] }),
    ['close 5'],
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
      /^- \[eShop Soak\].*, stopped at its time limit, 2026-12-28, \w+\n\n/,
    );
  }
  const named = issue({ body: `[Soak #9](${url(1)})` });
  assert.deepEqual(
    await done({ ...about, issues: [named], comments: [CAUSE] }),
    [],
    'the green run before it closes nothing',
  );
  assert.deepEqual(await done({ ...about, hung: [] }), [], 'stopped by hand');
});

test('a full run of CI is green without its advisory job, and red without a job to blame (#8814)', async () => {
  for (const [jobs, red] of [
    [[job(ADVISORY, 'failure'), job(GATE, 'success')], false],
    [
      [
        job(ADVISORY, 'failure'),
        job('Check (host)', 'failure'),
        job(GATE, 'failure'),
      ],
      true,
    ],
    [[job(GATE, 'failure')], true],
    [[], true],
  ]) {
    const [first] = await written({
      runs: [run({ workflow: 'ci.yml' })],
      jobs: { 1: [jobs] },
    });
    assert.equal(first?.[4], red ? 'Nightly: CI failed' : undefined);
    if (red) assert.doesNotMatch(first[6], /ci-gate|Coverage/);
  }
  const ci = workflowFile('ci.yml');
  for (const name of [ADVISORY, GATE])
    assert.match(ci, new RegExp(`^ {4}name: ${name}$`, 'm'));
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
    /^- No run finished in the night of 2026-12-28, .*`gh workflow run soak\.yml --ref main`$/m,
  );
  const body = 'No run finished in the night of 2026-12-28';
  const opened = ['create Nightly: Soak failed'];
  for (const [what, about, expected, now] of [
    [
      'cancelled',
      {
        runs: [run({ conclusion: 'cancelled' }), before],
        jobs: { 1: [[job('eShop Soak', 'cancelled')]] },
        tip: 'newer',
      },
      opened,
    ],
    [
      'still under way',
      { runs: [run({ status: 'in_progress' }), before], tip: 'newer' },
      opened,
    ],
    ...[NEW_BASELINES_RUN, OWN_INPUTS_RUN].map(display_title => [
      `only a "${display_title}"`,
      {
        runs: [run({ conclusion: 'success', display_title }), before],
        tip: 'newer',
      },
      opened,
    ]),
    ['main did not move', { runs: [before] }, []],
    ['at 01:30 it may still come', missed, [], NOW - 5 * 3_600_000],
    ['reported', { ...missed, issues: [issue({ body })] }, []],
    [
      'the issue was closed that morning',
      {
        ...missed,
        issues: [issue({ state: 'closed', closed_at: '2026-12-29T01:31:00Z' })],
      },
      ['reopen 5', 'comment 5'],
    ],
    [
      'the green run before it closes nothing',
      { ...missed, issues: [issue({ body })], comments: [CAUSE] },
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
        tip: 'newer',
      },
      ['create Nightly: Migration rehearsal failed'],
    ],
    [
      'no night is judged before the first one',
      {
        runs: [
          run({ conclusion: 'success', created_at: '2026-12-20T18:34:00Z' }),
        ],
        tip: 'newer',
      },
      [],
      Date.parse('2026-12-26T06:30:00Z'),
    ],
  ])
    assert.deepEqual(await done(about, now), expected, what);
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
      ),
    ),
    ['.github/scripts/repo-hygiene.test.mjs > the repository holds'],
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

test('a test opens an issue when it was red on main, or passed only on a re-run', async () => {
  const opened = ['create Failing test: ATest > a'];
  for (const [what, runs, jobs, expected] of [
    ['a push to main', [ci()], [[HOST]], opened],
    [
      'one that was stopped by hand',
      [ci({ conclusion: 'cancelled' })],
      [[HOST, job('Lint', 'cancelled')]],
      opened,
    ],
    [
      'the nightly',
      [ci({ event: 'workflow_dispatch' })],
      [[HOST]],
      ['create Nightly: CI failed', ...opened],
    ],
    ['another branch', [ci({ head_branch: 'release-10.0' })], [[HOST]], []],
    ['a pull request, re-run', [pull()], [[HOST], [PASSED]], opened],
    [
      'one that never passed',
      [pull({ conclusion: 'failure' })],
      [[HOST], [HOST]],
      [],
    ],
    [
      'one where only another job passed later',
      [pull()],
      [[HOST], [job('Lint', 'success')]],
      [],
    ],
    ['one still under way', [pull({ status: 'in_progress' })], [[HOST]], []],
    [
      'one 35 hours ago',
      [pull({ created_at: '2026-12-27T19:31:00Z' })],
      [[HOST], [PASSED]],
      opened,
    ],
    [
      'one a day and a half ago',
      [pull({ created_at: '2026-12-27T18:00:00Z' })],
      [[HOST], [PASSED]],
      [],
    ],
  ])
    assert.deepEqual(
      await done({ runs, jobs: { 1: jobs }, logs: { [HOST.id]: A } }),
      expected,
      what,
    );
});

test('a test has one issue, however many runs it failed in', async () => {
  const about = {
    runs: [ci(), pull({ id: 2, run_number: 10 })],
    jobs: { 1: [[HOST]], 2: [[HOST], [PASSED]] },
    logs: { [HOST.id]: A },
  };
  const [create, ...others] = await written(about);
  assert.deepEqual(others, []);
  assert.deepEqual(create[6].match(/runs\/\d+/g), ['runs/1', 'runs/2']);
  assert.match(create[6], /\[CI #10\].*, passed on a re-run, 2026-12-28/);
  const known = issue({
    title: 'Failing test: ATest > a',
    body: `[CI #9](${url(1)})`,
  });
  const [added] = await written({
    ...about,
    issues: [known],
    comments: [CAUSE],
  });
  assert.deepEqual(added.slice(0, 2), ['comment', '5']);
  assert.deepEqual(added[3].match(/runs\/\d+/g), ['runs/2']);
  // A failure of yesterday's is no green, reported or not.
  const both = { ...known, body: `${known.body} [CI #10](${url(2)})` };
  assert.deepEqual(
    await done({ ...about, issues: [both], comments: [CAUSE] }),
    [],
  );
  // Not met again, it closes once the cause is named.
  assert.deepEqual(await done({ issues: [known], comments: [CAUSE] }), [
    'close 5',
  ]);
});

test('the sweep finds the issue that CONTRIBUTING.md has a person file', async () => {
  const [, title, label] =
    /as `([^`]+)`, in the log's words and labelled `([^`]+)`/.exec(
      readFileSync(new URL('../../CONTRIBUTING.md', import.meta.url), 'utf8'),
    );
  assert.equal(label, LABEL);
  const filed = issue({
    title: title.replace('<class or file>', 'ATest').replace('<test>', 'a'),
    state: 'closed',
    closed_at: '2026-12-28T20:00:00Z',
  });
  const about = {
    runs: [pull()],
    jobs: { 1: [[HOST], [PASSED]] },
    logs: { [HOST.id]: A },
    issues: [filed],
  };
  assert.deepEqual(await done(about), []);
  about.runs = [pull({ created_at: '2026-12-28T21:00:00Z' })];
  assert.deepEqual(await done(about), ['reopen 5', 'comment 5']);
});

test('a push to main reports each job that hung, before or after the next push, but none stopped by hand', async () => {
  const at = time => ({ completed_at: `2026-12-28T${time}Z` });
  const github = world({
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
  await sweep({ ...github, now: NOW, log: () => {} });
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
  for (const [what, about, expected] of [
    [
      'stopped at its time limit',
      { jobs: { 1: [[stopped], [PASSED]] }, hung: ['Check (host)'] },
      ['create Failing test: the job Check (host)'],
    ],
    ['stopped by hand', { jobs: { 1: [[stopped], [PASSED]] } }, []],
    [
      'a store that did not start',
      { logs: { [HOST.id]: many(400) } },
      ['create Failing test: the job Check (host)'],
    ],
    ['a lost runner', {}, []],
    ['a compiler', { logs: { [HOST.id]: logged('BUILD FAILED') } }, []],
  ])
    assert.deepEqual(
      await done({ runs: [pull()], jobs: { 1: [[HOST], [PASSED]] }, ...about }),
      expected,
      what,
    );
  const [hung] = await written({
    runs: [pull()],
    jobs: { 1: [[stopped], [PASSED]] },
    hung: ['Check (host)'],
  });
  assert.match(hung[6], /, stopped at its time limit, passed on a re-run, /);
});

test('a title fits GitHub, and nothing a pull request names is a command to the runner', async () => {
  const github = world({
    runs: [pull({ name: 'CI](https://x) @me [##[error]' })],
    jobs: { 1: [[HOST], [PASSED]] },
    logs: {
      [HOST.id]: logged(
        '1) ::warning::x.ts:1:1 › foo',
        'ATest > a ###[error]b() FAILED',
        `Ts > ${'very '.repeat(80)}() FAILED`,
      ),
    },
  });
  const lines = [];
  await sweep({ ...github, now: NOW, log: line => lines.push(line) });
  assert.equal(github.writes.length, 3);
  // GitHub would trim the space at its end, and the next sweep not find it.
  assert.deepEqual(
    github.writes.map(([, , , , title]) => title.length),
    [
      'Failing test: ATest > a ### [error]b'.length,
      253,
      'Failing test: ::warning::x.ts > foo'.length,
    ],
  );
  // The older form of a command counts wherever it stands in a line.
  assert.ok(lines.every(line => !/^\s*::|##\[/m.test(line)));
  assert.match(github.writes[0][6], / of \[CI\(https\/\/x\) me error #9\]\(/);
});

test('a dry run says what it would write, and writes nothing', async () => {
  const github = world(SOAK);
  const lines = [];
  await sweep({
    ...github,
    now: NOW,
    dryRun: true,
    log: line => lines.push(line),
  });
  assert.deepEqual(github.writes, []);
  assert.match(lines.join('\n'), /^\["issue","create",.*Nightly: Soak failed/m);
});

test('the script sweeps all of it, and writes', () => {
  const bin = mkdtempSync(join(tmpdir(), 'nightly-'));
  const asked = join(bin, 'asked');
  writeFileSync(
    join(bin, 'gh'),
    `#!/bin/sh
echo "$*" >> '${asked}'
case "$*" in
  *soak.yml*) echo '${JSON.stringify({ workflow_runs: [run()] })}' ;;
  *attempts*) echo '${JSON.stringify([{ jobs: SOAK.jobs[1][0] }])}' ;;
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
      ...WORKFLOWS.map(workflow => `${workflow}/runs?branch=main`),
      'ci.yml/runs?event=pull_request',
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
  // A workflow with a schedule of its own would run where no sweep looks.
  for (const file of WORKFLOWS)
    assert.doesNotMatch(workflowFile(file), /^ {2}schedule:/m, file);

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
