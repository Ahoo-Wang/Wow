/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import {
  ADVISORY_JOBS,
  apply,
  details,
  failedJobs,
  findIssue,
  githubClient,
  isAdvisoryOnlyFailure,
  issueTitle,
  JOBS_PER_PAGE,
  LABEL,
  nextPage,
  plan,
  report,
  reportedRuns,
  sweep,
  SWEEP_HOURS,
  WORKFLOWS,
} from './nightly-issues.mjs';
import { NEW_BASELINES_RUN, OWN_INPUTS_RUN } from './ci-run.mjs';

const REPOSITORY = 'Ahoo-Wang/Wow';
const SHA = 'ddb557db7bf0077ca3e5466624eb06909474b7ba';

const run = (overrides = {}) => ({
  id: 40969321145,
  name: 'Soak',
  event: 'workflow_dispatch',
  head_branch: 'main',
  head_sha: SHA,
  status: 'completed',
  conclusion: 'failure',
  run_number: 9,
  run_attempt: 1,
  run_started_at: '2026-10-29T22:54:10Z',
  html_url: 'https://github.com/Ahoo-Wang/Wow/actions/runs/40969321145',
  triggering_actor: { login: 'github-actions[bot]' },
  ...overrides,
});

const JOBS = [
  {
    name: 'eShop Soak',
    conclusion: 'failure',
    html_url:
      'https://github.com/Ahoo-Wang/Wow/actions/runs/40969321145/job/123781778636',
  },
  { name: 'Lint', conclusion: 'success', html_url: 'https://example/lint' },
  { name: 'Shard 2', conclusion: 'timed_out', html_url: 'https://example/2' },
  { name: 'Shard 3', conclusion: 'cancelled', html_url: 'https://example/3' },
  { name: 'Skipped', conclusion: 'skipped', html_url: 'https://example/4' },
];

const issue = (overrides = {}) => ({
  number: 5300,
  title: 'Nightly: Soak failed',
  state: 'open',
  labels: [{ name: LABEL }],
  ...overrides,
});

test('the label and the title are fixed', () => {
  assert.equal(LABEL, 'nightly-failure');
  assert.equal(issueTitle('Soak'), 'Nightly: Soak failed');
  assert.equal(issueTitle('GA end-to-end'), 'Nightly: GA end-to-end failed');
});

test("a workflow's issue is the open one with the label and its title", () => {
  const found = issue();
  assert.equal(findIssue([found], 'Soak'), found);
  assert.equal(
    findIssue([issue({ labels: [LABEL] })], 'Soak').number,
    5300,
    'a label given by name',
  );
  // The oldest when two are open.
  assert.equal(
    findIssue([issue({ number: 5301 }), issue({ number: 5300 })], 'Soak')
      .number,
    5300,
  );
  for (const other of [
    issue({ state: 'closed' }),
    issue({ labels: [] }),
    issue({ labels: [{ name: 'bug' }] }),
    issue({ title: 'Nightly: CI failed' }),
    issue({ title: 'Nightly: Soak failed again' }),
    issue({ pull_request: { url: 'https://example' } }),
  ])
    assert.equal(findIssue([other], 'Soak'), null, JSON.stringify(other));
  assert.equal(findIssue([], 'Soak'), null);
});

test('failure, timed_out and startup_failure are failed jobs; cancelled and skipped are not', () => {
  assert.deepEqual(
    failedJobs([
      ...JOBS,
      { name: 'Setup', conclusion: 'startup_failure', html_url: 'x' },
    ]).map(job => job.name),
    ['eShop Soak', 'Shard 2', 'Setup'],
  );
});

test('a failed run with no open issue opens one with the run, the commit and the failed jobs', () => {
  const step = plan({
    run: run(),
    jobs: JOBS,
    issues: [],
    repository: REPOSITORY,
  });
  assert.equal(step.action, 'open');
  assert.equal(step.title, 'Nightly: Soak failed');
  assert.match(
    step.body,
    /^The nightly run of \*\*Soak\*\* on `main` failed\./,
  );
  assert.ok(
    step.body.includes(
      '- Run: [Soak #9](https://github.com/Ahoo-Wang/Wow/actions/runs/40969321145) ' +
        '(attempt 1, 2026-10-29, dispatched by `github-actions[bot]`): `failure`',
    ),
    step.body,
  );
  assert.ok(
    step.body.includes(
      `- Commit: [\`ddb557db7b\`](https://github.com/Ahoo-Wang/Wow/commit/${SHA})`,
    ),
  );
  assert.ok(
    step.body.includes(
      '- Failed jobs:\n' +
        '  - [eShop Soak](https://github.com/Ahoo-Wang/Wow/actions/runs/40969321145/job/123781778636): `failure`\n' +
        '  - [Shard 2](https://example/2): `timed_out`',
    ),
    step.body,
  );
  assert.doesNotMatch(step.body, /Lint|Shard 3|Skipped/);
  assert.match(step.body, /closes this issue/);
});

test('a failed run comments on the open issue instead of opening another', () => {
  const step = plan({
    run: run({ conclusion: 'timed_out', run_attempt: 2 }),
    jobs: JOBS,
    issues: [issue(), issue({ number: 5299, title: 'Nightly: CI failed' })],
    repository: REPOSITORY,
  });
  assert.equal(step.action, 'comment');
  assert.equal(step.number, 5300);
  assert.match(step.body, /^Failed again\./);
  assert.match(step.body, /\(attempt 2, .*\): `timed_out`/);
  assert.match(step.body, /\[eShop Soak\]/);
});

test('a failed run without failed jobs says so', () => {
  const text = details({
    run: run({ conclusion: 'startup_failure' }),
    jobs: [],
    repository: REPOSITORY,
  });
  assert.match(
    text,
    /- Failed jobs: none reported; the run shows why it failed$/,
  );
});

test('a green run comments on the open issue and closes it, and does nothing without one', () => {
  const step = plan({
    run: run({ conclusion: 'success', run_number: 10 }),
    jobs: [],
    issues: [issue()],
    repository: REPOSITORY,
  });
  assert.equal(step.action, 'close');
  assert.equal(step.number, 5300);
  assert.match(step.body, /^Passed again; closing\./);
  assert.match(step.body, /\[Soak #10\]/);
  assert.doesNotMatch(step.body, /Failed jobs/);
  assert.equal(
    plan({
      run: run({ conclusion: 'success' }),
      jobs: [],
      issues: [issue({ title: 'Nightly: CI failed' })],
      repository: REPOSITORY,
    }).action,
    'none',
  );
});

test('a cancelled, skipped or otherwise inconclusive run changes nothing', () => {
  for (const conclusion of [
    'cancelled',
    'skipped',
    'neutral',
    'action_required',
    'stale',
  ]) {
    const step = plan({
      run: run({ conclusion }),
      jobs: JOBS,
      issues: [issue()],
      repository: REPOSITORY,
    });
    assert.equal(step.action, 'none', conclusion);
    assert.match(step.reason, new RegExp(`is ${conclusion}$`));
  }
  assert.equal(
    plan({
      run: run({ status: 'in_progress', conclusion: null }),
      jobs: [],
      issues: [issue()],
      repository: REPOSITORY,
    }).action,
    'none',
  );
});

test('only a dispatch run on main reports: not a push, a pull request or a release tag', () => {
  for (const [event, branch] of [
    ['push', 'main'],
    ['pull_request', 'main'],
    ['schedule', 'main'],
    ['workflow_dispatch', 'v10.0.0-alpha.3'],
    ['workflow_dispatch', 'claude/feature'],
  ]) {
    const step = plan({
      run: run({ event, head_branch: branch }),
      jobs: JOBS,
      issues: [],
      repository: REPOSITORY,
    });
    assert.equal(step.action, 'none', `${event} on ${branch}`);
    assert.match(step.reason, /not a dispatch on main/);
  }
});

/** A client that records its writes. */
function fakeClient({
  theRun = run(),
  jobs = JOBS,
  issues = [],
  comments = {},
  latest = {},
  label = true,
  created,
} = {}) {
  const calls = [];
  return {
    calls,
    run: async (id, attempt) => {
      calls.push(['run', id, attempt]);
      return theRun;
    },
    comments: async number => {
      calls.push(['comments', number]);
      return comments[number] ?? [];
    },
    latestDispatchRun: async (workflow, since) => {
      calls.push(['latest', workflow, since]);
      return latest[workflow] ?? null;
    },
    jobs: async (id, attempt) => {
      calls.push(['jobs', id, attempt]);
      return jobs;
    },
    issues: async () => issues,
    labelExists: async () => label,
    createLabel: async () => calls.push(['createLabel']),
    createIssue: async body => {
      calls.push(['createIssue', body]);
      return created ?? { number: 5301, labels: [{ name: LABEL }] };
    },
    comment: async (number, body) => calls.push(['comment', number, body]),
    close: async number => calls.push(['close', number]),
  };
}

const writes = client =>
  client.calls.filter(
    ([name]) => !['run', 'jobs', 'comments', 'latest'].includes(name),
  );

test('a report opens the issue with the label, creating the label once', async () => {
  const client = fakeClient({ label: false });
  const lines = [];
  const step = await report({
    client,
    repository: REPOSITORY,
    runId: '40969321145',
    attempt: '1',
    log: line => lines.push(line),
  });
  assert.equal(step.action, 'open');
  assert.deepEqual(client.calls[0], ['run', '40969321145', '1']);
  assert.deepEqual(client.calls[1], ['jobs', 40969321145, 1]);
  assert.deepEqual(
    writes(client).map(([name]) => name),
    ['createLabel', 'createIssue'],
  );
  const [, created] = writes(client)[1];
  assert.equal(created.title, 'Nightly: Soak failed');
  assert.deepEqual(created.labels, [LABEL]);
  assert.equal(lines.at(-1), 'https://github.com/Ahoo-Wang/Wow/issues/5301');

  const labelled = fakeClient();
  await report({ client: labelled, repository: REPOSITORY, runId: '1' });
  assert.deepEqual(
    writes(labelled).map(([name]) => name),
    ['createIssue'],
  );
});

test('a report comments on the open issue, and a green one comments and closes it', async () => {
  const failed = fakeClient({ issues: [issue()] });
  await report({ client: failed, repository: REPOSITORY, runId: '1' });
  assert.deepEqual(
    writes(failed).map(([name, number]) => [name, number]),
    [['comment', 5300]],
  );

  const green = fakeClient({
    theRun: run({ conclusion: 'success' }),
    issues: [issue()],
  });
  await report({ client: green, repository: REPOSITORY, runId: '1' });
  assert.deepEqual(
    green.calls.map(([name, number]) => [name, number]),
    [
      ['run', '1'],
      ['comment', 5300],
      ['close', 5300],
    ],
    'reads no jobs for a green run',
  );
});

test('a cancelled run writes nothing', async () => {
  const client = fakeClient({
    theRun: run({ conclusion: 'cancelled' }),
    issues: [issue()],
  });
  const step = await report({ client, repository: REPOSITORY, runId: '1' });
  assert.equal(step.action, 'none');
  assert.deepEqual(writes(client), []);
  assert.ok(!client.calls.some(([name]) => name === 'jobs'));
});

test('a dry run prints the issue it would open and writes nothing', async () => {
  const client = fakeClient({ label: false });
  const lines = [];
  const step = await report({
    client,
    repository: REPOSITORY,
    runId: '40969321145',
    dryRun: true,
    log: line => lines.push(line),
  });
  assert.equal(step.action, 'open');
  assert.deepEqual(writes(client), []);
  assert.deepEqual(lines.slice(0, 3), [
    'Soak run 40969321145 failed; opening an issue',
    'would create the label nightly-failure',
    'title: Nightly: Soak failed',
  ]);
  assert.match(lines[3], /^body:\nThe nightly run of \*\*Soak\*\*/);
});

test('an issue opened without the label fails the report', async () => {
  const step = plan({
    run: run(),
    jobs: JOBS,
    issues: [],
    repository: REPOSITORY,
  });
  await assert.rejects(
    apply(step, fakeClient({ created: { number: 5301, labels: [] } })),
    /#5301 was opened without nightly-failure/,
  );
});

/** A `fetch` that answers from `routes` (`'METHOD path'` → response) and records requests. */
function fakeFetch(routes) {
  const requests = [];
  const request = async (url, init) => {
    requests.push({ url, ...init });
    const key = `${init.method} ${url.replace('https://api.github.com/repos/Ahoo-Wang/Wow', '')}`;
    const { status = 200, body = {}, link } = routes[key] ?? { status: 404 };
    return {
      ok: status >= 200 && status < 300,
      status,
      headers: { get: name => (name === 'link' ? (link ?? null) : null) },
      json: async () => body,
      text: async () => JSON.stringify(body),
    };
  };
  return { request, requests };
}

test('the client follows the pages, authenticates and reads the label', async () => {
  const page2 = `https://api.github.com/repositories/1/actions/runs/7/attempts/2/jobs?per_page=${JOBS_PER_PAGE}&page=2`;
  const { request, requests } = fakeFetch({
    [`GET /actions/runs/7/attempts/2/jobs?per_page=${JOBS_PER_PAGE}`]: {
      body: { jobs: [{ name: 'a' }] },
      link: `<${page2}>; rel="next", <${page2}>; rel="last"`,
    },
    [`GET ${page2}`]: { body: { jobs: [{ name: 'b' }] } },
    'GET /issues?labels=nightly-failure&state=open&per_page=100': {
      body: [issue()],
    },
    'GET /actions/runs/7': { body: run({ id: 7 }) },
    'GET /actions/runs/7/attempts/2': { body: run({ id: 7, run_attempt: 2 }) },
    'POST /labels': { status: 422 },
    'POST /issues/5300/comments': { status: 201, body: { id: 1 } },
    'PATCH /issues/5300': { body: { state: 'closed' } },
  });
  const client = githubClient({ repository: REPOSITORY, token: 't', request });
  assert.deepEqual(
    (await client.jobs(7, 2)).map(job => job.name),
    ['a', 'b'],
  );
  assert.equal(requests[0].headers.authorization, 'Bearer t');
  assert.equal((await client.issues()).length, 1);
  assert.equal((await client.run(7)).run_attempt, 1);
  assert.equal((await client.run(7, 2)).run_attempt, 2);
  assert.equal(await client.labelExists(), false, '404: no label yet');
  await client.createLabel();
  await client.comment(5300, 'Passed again; closing.');
  await client.close(5300);
  const patch = requests.at(-1);
  assert.equal(patch.method, 'PATCH');
  assert.deepEqual(JSON.parse(patch.body), {
    state: 'closed',
    state_reason: 'completed',
  });
  const label = requests.find(
    r => r.method === 'POST' && r.url.endsWith('/labels'),
  );
  assert.equal(JSON.parse(label.body).name, LABEL);
  await assert.rejects(
    client.createIssue({ title: 'x' }),
    /POST \/issues: 404/,
  );
  const anonymous = githubClient({ repository: REPOSITORY, request });
  await anonymous.run(7);
  assert.equal(requests.at(-1).headers.authorization, undefined);
});

test('the client uses a smaller jobs page size and retries transient 5xx on GET only (#8296)', async () => {
  assert.equal(JOBS_PER_PAGE, 30);
  const script = readFileSync(
    new URL('./nightly-issues.mjs', import.meta.url),
    'utf8',
  );
  assert.match(script, /\/jobs\?per_page=\$\{JOBS_PER_PAGE\}/);
  assert.doesNotMatch(script, /\/jobs\?per_page=100/);

  // Recovers after two transient 502s on GET with exponential backoff.
  let getAttempts = 0;
  const delays = [];
  const logs = [];
  const retryingClient = githubClient({
    repository: REPOSITORY,
    token: 't',
    request: async () => {
      getAttempts++;
      if (getAttempts <= 2) {
        return {
          ok: false,
          status: 502,
          headers: { get: () => null },
          json: async () => ({}),
          text: async () => 'Bad Gateway',
        };
      }
      return {
        ok: true,
        status: 200,
        headers: { get: () => null },
        json: async () => ({ jobs: [{ name: 'Check (host)' }] }),
        text: async () => '',
      };
    },
    sleep: async ms => {
      delays.push(ms);
    },
    log: message => logs.push(message),
    maxAttempts: 4,
    baseDelayMs: 500,
  });
  assert.deepEqual(
    (await retryingClient.jobs(7, 1)).map(job => job.name),
    ['Check (host)'],
  );
  assert.equal(getAttempts, 3);
  assert.deepEqual(delays, [500, 1000]);
  assert.equal(logs.length, 2);

  // Exhausting maxAttempts throws the last 5xx error.
  let exhausted = 0;
  const exhaustedDelays = [];
  const failingClient = githubClient({
    repository: REPOSITORY,
    request: async () => {
      exhausted++;
      return {
        ok: false,
        status: 503,
        headers: { get: () => null },
        json: async () => ({}),
        text: async () => 'Service Unavailable',
      };
    },
    sleep: async ms => {
      exhaustedDelays.push(ms);
    },
    log: () => {},
    maxAttempts: 3,
    baseDelayMs: 200,
  });
  await assert.rejects(failingClient.run(7), /GET \/actions\/runs\/7: 503/);
  assert.equal(exhausted, 3);
  assert.deepEqual(exhaustedDelays, [200, 400]);

  // Non-GET writes (POST) are never retried on 5xx to avoid duplicate issues/comments.
  let postAttempts = 0;
  const writeClient = githubClient({
    repository: REPOSITORY,
    request: async () => {
      postAttempts++;
      return {
        ok: false,
        status: 502,
        headers: { get: () => null },
        json: async () => ({}),
        text: async () => 'Bad Gateway',
      };
    },
    sleep: async () => {
      throw new Error('POST must not sleep');
    },
    log: () => {},
  });
  await assert.rejects(
    writeClient.createIssue({ title: 'x' }),
    /POST \/issues: 502/,
  );
  assert.equal(postAttempts, 1);
});

test('the next page comes from the Link header', () => {
  assert.equal(nextPage(null), null);
  assert.equal(nextPage('<https://a?page=5>; rel="last"'), null);
  assert.equal(
    nextPage('<https://a?page=1>; rel="prev", <https://a?page=3>; rel="next"'),
    'https://a?page=3',
  );
});

test('the workflow reports every workflow nightly.yml dispatches, with the write permission on its one job', () => {
  const read = name =>
    readFileSync(new URL(`../workflows/${name}`, import.meta.url), 'utf8');
  const nightly = read('nightly.yml');
  const dispatched = [
    ...nightly.matchAll(/gh workflow run (\S+\.yml) --ref main/g),
  ].map(([, file]) => /^name: (.+)$/m.exec(read(file))[1].trim());
  assert.deepEqual(dispatched, [
    'Soak',
    'MongoDB cluster',
    'GA end-to-end',
    'TypeScript Storybook Browsers',
    'CI',
  ]);
  // A workflow the nightly dispatches runs on no schedule of its own, which
  // the sweep would not see (it reads dispatch runs only).
  for (const [, file] of nightly.matchAll(
    /gh workflow run (\S+\.yml) --ref main/g,
  ))
    assert.ok(
      !/^ {2}schedule:/m.test(read(file)),
      `${file} runs on a schedule of its own`,
    );

  assert.deepEqual(
    [...nightly.matchAll(/gh workflow run (\S+\.yml) --ref main/g)].map(
      ([, file]) => file,
    ),
    WORKFLOWS,
    'the sweep watches the workflows nightly.yml dispatches',
  );

  const workflow = read('nightly-issues.yml');
  const on = /^on:\n {2}workflow_run:\n((?: {4}.+\n)+)/m.exec(workflow)?.[1];
  assert.ok(on, 'triggered by workflow_run first');
  const listed = /workflows: \[(.+)\]/
    .exec(on)[1]
    .split(',')
    .map(name => name.trim());
  assert.deepEqual([...listed].sort(), [...dispatched].sort());
  assert.match(on, /types: \[completed\]/);
  assert.match(on, /branches: \[main\]/);
  // The sweep: on a schedule after the nightly window, and by hand.
  assert.match(
    workflow,
    /^ {2}schedule:\n(?: {4}#.*\n)*(?: {4}- cron: '\d+ \d+ \* \* \*'\n)+/m,
  );
  assert.match(workflow, /^ {2}workflow_dispatch:$/m);
  assert.match(
    workflow,
    /if: github\.repository == 'Ahoo-Wang\/Wow' && \(github\.event_name != 'workflow_run' \|\| github\.event\.workflow_run\.event == 'workflow_dispatch'\)/,
  );
  assert.match(
    workflow,
    /SWEEP: \$\{\{ github\.event_name != 'workflow_run' \}\}/,
  );
  assert.match(workflow, /^permissions:\n {2}contents: read\n\n/m);
  assert.equal(workflow.match(/issues: write/g).length, 1);
  assert.equal(workflow.match(/actions: read/g).length, 1);
  assert.match(workflow, /run: node \.github\/scripts\/nightly-issues\.mjs$/m);
});

test('the runs an issue names come from the run links in its body and comments', () => {
  assert.deepEqual(
    [
      ...reportedRuns([
        '- Run: [Soak #9](https://github.com/Ahoo-Wang/Wow/actions/runs/40969321145) (attempt 1)',
        'Failed again.\n\n- [Shard](https://github.com/Ahoo-Wang/Wow/actions/runs/41/job/5)',
        undefined,
      ]),
    ],
    [40969321145, 41],
  );
});

test('a failed run the open issue already names, in its body or a comment, changes nothing', () => {
  const failed = run();
  const reported = new Set([failed.id]);
  const step = plan({
    run: failed,
    jobs: JOBS,
    issues: [issue()],
    repository: REPOSITORY,
    reported,
  });
  assert.equal(step.action, 'none');
  assert.equal(
    step.reason,
    'Soak run 40969321145 failed; already reported on #5300',
  );
  // A green run still closes the issue that named its failure.
  assert.equal(
    plan({
      run: run({ conclusion: 'success' }),
      jobs: [],
      issues: [issue()],
      repository: REPOSITORY,
      reported,
    }).action,
    'close',
  );
});

const SINCE = '2026-11-01T14:00:00Z';
const GA = run({
  id: 41356177755,
  name: 'GA end-to-end',
  run_number: 56,
  html_url: 'https://github.com/Ahoo-Wang/Wow/actions/runs/41356177755',
});
const green = name => run({ id: 1, name, conclusion: 'success' });
const gaIssue = (overrides = {}) =>
  issue({ title: 'Nightly: GA end-to-end failed', number: 5310, ...overrides });

test('the sweep opens an issue for a new failure and leaves the green workflows alone', async () => {
  const client = fakeClient({
    label: false,
    latest: {
      'soak.yml': green('Soak'),
      'mongo-cluster.yml': green('MongoDB cluster'),
      'ga-e2e.yml': GA,
      'typescript-storybook-browsers.yml': green(
        'TypeScript Storybook Browsers',
      ),
      'ci.yml': green('CI'),
    },
  });
  const lines = [];
  const steps = await sweep({
    client,
    repository: REPOSITORY,
    since: SINCE,
    log: line => lines.push(line),
  });
  assert.deepEqual(
    client.calls.filter(([name]) => name === 'latest'),
    WORKFLOWS.map(workflow => ['latest', workflow, SINCE]),
  );
  assert.equal(steps['ga-e2e.yml'].action, 'open');
  assert.equal(steps['ga-e2e.yml'].title, 'Nightly: GA end-to-end failed');
  assert.deepEqual(
    [
      'soak.yml',
      'mongo-cluster.yml',
      'typescript-storybook-browsers.yml',
      'ci.yml',
    ].map(file => steps[file].action),
    ['none', 'none', 'none', 'none'],
  );
  assert.deepEqual(
    writes(client).map(([name]) => name),
    ['createLabel', 'createIssue'],
  );
  assert.ok(
    lines.includes('GA end-to-end run 41356177755 failed; opening an issue'),
  );
});

test('the sweep opens the Storybook browsers issue for a failed night of it, dispatched by nightly.yml', async () => {
  // Dispatched with the GITHUB_TOKEN, as the nightly's every run is: no
  // workflow_run event, so the sweep is what reports it.
  const browsers = run({
    id: 46174131057,
    name: 'TypeScript Storybook Browsers',
    run_number: 80,
    html_url: 'https://github.com/Ahoo-Wang/Wow/actions/runs/46174131057',
  });
  const client = fakeClient({
    latest: {
      'soak.yml': green('Soak'),
      'mongo-cluster.yml': green('MongoDB cluster'),
      'ga-e2e.yml': green('GA end-to-end'),
      'typescript-storybook-browsers.yml': browsers,
      'ci.yml': green('CI'),
    },
    jobs: [
      {
        name: 'Storybook interactions (firefox, 2/2)',
        conclusion: 'failure',
        html_url:
          'https://github.com/Ahoo-Wang/Wow/actions/runs/46174131057/job/141068884492',
      },
      {
        name: 'Storybook interactions (webkit, 2/4)',
        conclusion: 'success',
        html_url: 'https://example/webkit-2',
      },
    ],
  });
  const lines = [];
  const steps = await sweep({
    client,
    repository: REPOSITORY,
    since: SINCE,
    log: line => lines.push(line),
  });
  const step = steps['typescript-storybook-browsers.yml'];
  assert.equal(step.action, 'open');
  assert.equal(step.title, 'Nightly: TypeScript Storybook Browsers failed');
  const [, created] = writes(client).find(([name]) => name === 'createIssue');
  assert.match(created.body, /Storybook interactions \(firefox, 2\/2\)/);
  assert.doesNotMatch(created.body, /webkit, 2\/4/);
  assert.ok(
    lines.includes(
      'TypeScript Storybook Browsers run 46174131057 failed; opening an issue',
    ),
  );
});

test('the sweep does not report a failure twice: not one it reported, nor one workflow_run reported', async () => {
  // The issue's body names the run: workflow_run (or an earlier sweep) opened it.
  const opened = fakeClient({
    latest: { 'ga-e2e.yml': GA },
    issues: [
      gaIssue({
        body: `The nightly run of **GA end-to-end** on \`main\` failed.\n\n- Run: [GA end-to-end #56](${GA.html_url})`,
      }),
    ],
  });
  const steps = await sweep({
    client: opened,
    repository: REPOSITORY,
    workflows: ['ga-e2e.yml'],
    since: SINCE,
  });
  assert.equal(steps['ga-e2e.yml'].action, 'none');
  assert.deepEqual(writes(opened), []);

  // A comment names it: a later failure the issue already took.
  const commented = fakeClient({
    latest: { 'ga-e2e.yml': GA },
    issues: [
      gaIssue({
        body: 'The nightly run failed.\n\n- Run: [#55](https://github.com/Ahoo-Wang/Wow/actions/runs/41245180813)',
      }),
    ],
    comments: {
      5310: [
        { body: `Failed again.\n\n- Run: [GA end-to-end #56](${GA.html_url})` },
      ],
    },
  });
  await sweep({
    client: commented,
    repository: REPOSITORY,
    workflows: ['ga-e2e.yml'],
    since: SINCE,
  });
  assert.deepEqual(writes(commented), []);
  assert.deepEqual(
    commented.calls.find(([name]) => name === 'comments'),
    ['comments', 5310],
  );

  // A failure the issue does not name yet is commented once.
  const later = fakeClient({
    latest: { 'ga-e2e.yml': GA },
    issues: [
      gaIssue({
        body: '- Run: [#55](https://github.com/Ahoo-Wang/Wow/actions/runs/41245180813)',
      }),
    ],
  });
  await sweep({
    client: later,
    repository: REPOSITORY,
    workflows: ['ga-e2e.yml'],
    since: SINCE,
  });
  assert.deepEqual(
    writes(later).map(([name, number]) => [name, number]),
    [['comment', 5310]],
  );
});

test('a manual dispatch reported by workflow_run and then seen by the sweep stays one report', async () => {
  const issues = [];
  const client = fakeClient({ theRun: GA, latest: { 'ga-e2e.yml': GA } });
  client.createIssue = async body => {
    client.calls.push(['createIssue', body]);
    const opened = {
      number: 5310,
      state: 'open',
      labels: [{ name: LABEL }],
      ...body,
    };
    issues.push(opened);
    return opened;
  };
  client.issues = async () => issues;
  await report({ client, repository: REPOSITORY, runId: String(GA.id) });
  await sweep({
    client,
    repository: REPOSITORY,
    workflows: ['ga-e2e.yml'],
    since: SINCE,
  });
  assert.deepEqual(
    writes(client).map(([name]) => name),
    ['createIssue'],
  );
});

test('the sweep closes the open issue on a pass, and does nothing on a pass without one', async () => {
  const closing = fakeClient({
    latest: {
      'ga-e2e.yml': run({ ...GA, id: 41400000000, conclusion: 'success' }),
    },
    issues: [gaIssue()],
  });
  const steps = await sweep({
    client: closing,
    repository: REPOSITORY,
    workflows: ['ga-e2e.yml'],
    since: SINCE,
  });
  assert.equal(steps['ga-e2e.yml'].action, 'close');
  assert.deepEqual(
    writes(closing).map(([name, number]) => [name, number]),
    [
      ['comment', 5310],
      ['close', 5310],
    ],
  );

  const quiet = fakeClient({ latest: { 'ci.yml': green('CI') } });
  const quietSteps = await sweep({
    client: quiet,
    repository: REPOSITORY,
    workflows: ['ci.yml'],
    since: SINCE,
  });
  assert.equal(quietSteps['ci.yml'].action, 'none');
  assert.deepEqual(writes(quiet), []);
});

test('the sweep logs a workflow without a run in the window and goes on', async () => {
  const client = fakeClient({ latest: { 'ci.yml': green('CI') } });
  const lines = [];
  const steps = await sweep({
    client,
    repository: REPOSITORY,
    workflows: ['soak.yml', 'ci.yml'],
    since: SINCE,
    log: line => lines.push(line),
  });
  assert.equal(steps['soak.yml'], null);
  assert.equal(steps['ci.yml'].action, 'none');
  assert.equal(
    lines[0],
    `soak.yml: no completed dispatch run on main since ${SINCE}`,
  );
  assert.deepEqual(writes(client), []);
  assert.equal(SWEEP_HOURS, 36);
});

test("the client reads an issue's comments and a workflow's latest completed dispatch run on main", async () => {
  const runs = `GET /actions/workflows/ga-e2e.yml/runs?branch=main&event=workflow_dispatch&status=completed&created=${encodeURIComponent(`>=${SINCE}`)}&per_page=30`;
  const { request, requests } = fakeFetch({
    'GET /issues/5310/comments?per_page=100': { body: [{ body: 'a' }] },
    [runs]: { body: { workflow_runs: [GA] } },
    'GET /actions/workflows/soak.yml/runs?branch=main&event=workflow_dispatch&status=completed&created=%3E%3D2026-11-01T14%3A00%3A00Z&per_page=30':
      { body: { workflow_runs: [] } },
  });
  const client = githubClient({ repository: REPOSITORY, token: 't', request });
  assert.deepEqual(
    (await client.comments(5310)).map(comment => comment.body),
    ['a'],
  );
  assert.equal((await client.latestDispatchRun('ga-e2e.yml', SINCE)).id, GA.id);
  assert.equal(await client.latestDispatchRun('soak.yml', SINCE), null);
  assert.equal(requests.length, 3);
});

test('a run that took new screenshot baselines is no nightly: the sweep passes over it, and it closes nothing', async () => {
  const baselines = {
    ...green('CI'),
    id: GA.id + 1,
    display_title: NEW_BASELINES_RUN,
  };
  const { request } = fakeFetch({
    [`GET /actions/workflows/ci.yml/runs?branch=main&event=workflow_dispatch&status=completed&created=${encodeURIComponent(`>=${SINCE}`)}&per_page=30`]:
      { body: { workflow_runs: [baselines, green('CI')] } },
  });
  const client = githubClient({ repository: REPOSITORY, token: 't', request });
  assert.equal(
    (await client.latestDispatchRun('ci.yml', SINCE)).id,
    green('CI').id,
  );
  // Nor is one with inputs of its own, such as a soak of five minutes.
  for (const display_title of [NEW_BASELINES_RUN, OWN_INPUTS_RUN]) {
    const step = plan({
      run: { ...baselines, display_title },
      jobs: [],
      issues: [issue({ number: 9682, title: 'Nightly: CI failed' })],
      repository: REPOSITORY,
    });
    assert.equal(step.action, 'none');
    assert.match(step.reason, /did not test everything/);
  }
});

test('CI runs failing only in advisory Coverage trend with ci-gate passing count as green (#8814)', async () => {
  const ciRun = run({
    id: 50069578621,
    name: 'CI',
    run_number: 200,
    conclusion: 'failure',
    html_url: 'https://github.com/Ahoo-Wang/Wow/actions/runs/50069578621',
  });
  const ciIssue = issue({ number: 9682, title: 'Nightly: CI failed' });
  const advisoryOnlyJobs = [
    {
      name: 'Check (runtime)',
      conclusion: 'success',
      html_url: 'https://example/1',
    },
    {
      name: 'ci-gate',
      conclusion: 'success',
      html_url: 'https://example/gate',
    },
    {
      name: 'Coverage trend',
      conclusion: 'failure',
      html_url: 'https://example/trend',
    },
  ];
  assert.equal(isAdvisoryOnlyFailure(ciRun, advisoryOnlyJobs), true);

  // Without an open issue, advisory-only failure opens nothing.
  const quiet = plan({
    run: ciRun,
    jobs: advisoryOnlyJobs,
    issues: [],
    repository: REPOSITORY,
  });
  assert.equal(quiet.action, 'none');
  assert.match(
    quiet.reason,
    /passed \(Coverage trend advisory only\); no open issue/,
  );

  // With an open issue, advisory-only failure closes it.
  const closing = plan({
    run: ciRun,
    jobs: advisoryOnlyJobs,
    issues: [ciIssue],
    repository: REPOSITORY,
  });
  assert.equal(closing.action, 'close');
  assert.equal(closing.number, 9682);
  assert.match(
    closing.body,
    /^Passed again \(Coverage trend advisory only\); closing\./,
  );

  // End-to-end through sweep(): reads jobs for the failed run and closes the open CI issue.
  const client = fakeClient({
    latest: { 'ci.yml': ciRun },
    jobs: advisoryOnlyJobs,
    issues: [ciIssue],
  });
  const steps = await sweep({
    client,
    repository: REPOSITORY,
    workflows: ['ci.yml'],
    since: SINCE,
  });
  assert.equal(steps['ci.yml'].action, 'close');
  assert.deepEqual(
    writes(client).map(([name, number]) => [name, number]),
    [
      ['comment', 9682],
      ['close', 9682],
    ],
  );

  // Real failures alongside Coverage trend, missing/skipped ci-gate, or empty jobs still fail.
  for (const failingJobs of [
    [
      {
        name: 'Check (runtime) / JDK 21',
        conclusion: 'failure',
        html_url: 'https://example/rt',
      },
      {
        name: 'ci-gate',
        conclusion: 'failure',
        html_url: 'https://example/gate',
      },
      {
        name: 'Coverage trend',
        conclusion: 'failure',
        html_url: 'https://example/trend',
      },
    ],
    [
      {
        name: 'ci-gate',
        conclusion: 'skipped',
        html_url: 'https://example/gate',
      },
      {
        name: 'Coverage trend',
        conclusion: 'failure',
        html_url: 'https://example/trend',
      },
    ],
    [],
  ]) {
    assert.equal(isAdvisoryOnlyFailure(ciRun, failingJobs), false);
    assert.equal(
      plan({
        run: ciRun,
        jobs: failingJobs,
        issues: [],
        repository: REPOSITORY,
      }).action,
      'open',
    );
  }

  // Non-CI workflows have no advisory job exemption.
  assert.equal(
    isAdvisoryOnlyFailure(run({ name: 'Soak' }), advisoryOnlyJobs),
    false,
  );

  // Guardrail: ADVISORY_JOBS.CI names the real gate and advisory job in ci.yml.
  const ciWorkflow = readFileSync(
    new URL('../workflows/ci.yml', import.meta.url),
    'utf8',
  );
  assert.match(
    ciWorkflow,
    new RegExp(`^ {4}name: ${ADVISORY_JOBS.CI.gate}$`, 'm'),
  );
  for (const name of ADVISORY_JOBS.CI.advisory)
    assert.match(ciWorkflow, new RegExp(`^ {4}name: ${name}$`, 'm'));
});
