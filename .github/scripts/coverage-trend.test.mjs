/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath, pathToFileURL } from 'node:url';
import {
  AFTER_N_BUILDS,
  afterNBuilds,
  reportComplete,
  reportState,
} from './codecov-report.mjs';
import {
  compareTotals,
  FLAG_DROP,
  annotations,
  hasCompleteReport,
  OVERALL_DROP,
  buildsOf,
  findBase,
  readRuns,
  readTotals,
  table,
  trend,
  waitForReport,
  WEEK_MS,
  weekOld,
} from './coverage-trend.mjs';

const THEN = {
  overall: 90,
  flags: {
    'jvm-unit': 86.47,
    integration: 82.37,
    'typescript-wow-client': 99.64,
  },
};

test('a week within the limits passes', () => {
  const result = compareTotals({
    now: {
      overall: 89.6,
      flags: {
        'jvm-unit': 85.5,
        integration: 83,
        'typescript-wow-client': 98.7,
      },
    },
    then: THEN,
  });
  assert.equal(result.state, 'passed');
  assert.equal(result.rows.length, 4);
  assert.equal(result.rows[0].change.toFixed(2), '-0.40');
});

test('a drop of exactly the limit passes even when float subtraction drifts (#9981)', () => {
  // 82.34 - 82.84 === -0.5000000000000071 and 82.34 - 83.34 === -1.0000000000000142 in IEEE-754.
  const exact = compareTotals({
    now: {
      overall: 82.34,
      flags: { 'jvm-unit': 82.34 },
    },
    then: {
      overall: 82.84,
      flags: { 'jvm-unit': 83.34 },
    },
  });
  assert.equal(exact.state, 'passed', exact.message);
  assert.equal(exact.rows[0].change, -0.5);
  assert.equal(exact.rows[1].change, -1);

  const over = compareTotals({
    now: { overall: 82.33, flags: { 'jvm-unit': 82.33 } },
    then: { overall: 82.84, flags: { 'jvm-unit': 83.34 } },
  });
  assert.equal(over.state, 'failed');
});

test('more than half a point overall, or a point on a flag, fails and names it', () => {
  assert.equal(OVERALL_DROP, 0.5);
  assert.equal(FLAG_DROP, 1);
  const overall = compareTotals({
    now: { ...THEN, overall: 89.4 },
    then: THEN,
  });
  assert.equal(overall.state, 'failed');
  assert.match(
    overall.message,
    /overall 90\.00% → 89\.40% \(-0\.60 points, more than 0\.5\)/,
  );
  const flag = compareTotals({
    now: { overall: 90, flags: { ...THEN.flags, integration: 81.2 } },
    then: THEN,
  });
  assert.equal(flag.state, 'failed');
  assert.match(flag.message, /integration 82\.37% → 81\.20%/);
  assert.doesNotMatch(flag.message, /jvm-unit/);
});

test('a total either side lacks is shown and not compared', () => {
  const result = compareTotals({
    now: { overall: 90, flags: { ...THEN.flags, 'typescript-wow-react': 99 } },
    then: THEN,
  });
  assert.equal(result.state, 'passed');
  assert.deepEqual(result.rows.at(-1), {
    name: 'typescript-wow-react',
    current: 99,
    previous: null,
    change: null,
  });
  assert.match(
    table(result, 'b'.repeat(40), 'a'.repeat(40)),
    /\| typescript-wow-react \| – \| 99\.00% \| – \|/,
  );
});

test('the week-old nightly is the newest one at least seven days older whose Codecov report is complete (#9096)', async () => {
  const at = Date.parse('2026-11-06T19:00:00Z');
  const run = (day, conclusion = 'success', head_sha = day) => ({
    created_at: `2026-10-${day}T18:31:00Z`,
    conclusion,
    head_sha,
  });
  // A failed nightly (e.g. ongoing coverage drop or unrelated flaky job) with
  // a complete Codecov report is chosen over an older green nightly.
  const checked = [];
  const picked = await weekOld(
    [
      run('31', 'success'), // newer than a week: must not be checked
      run('30', 'failure'), // 7 days old, failed coverage-trend, complete report
      run('29', 'success'),
      run('25'),
    ],
    at,
    async sha => {
      checked.push(sha);
      return sha === '30' || sha === '29' || sha === '25';
    },
  );
  assert.equal(picked.head_sha, '30');
  assert.deepEqual(checked, ['30']);

  // A newer failed/cancelled nightly without a complete Codecov report is
  // skipped, falling back to the next older complete nightly, checking each
  // commit SHA at most once.
  const skippedChecked = [];
  const fallback = await weekOld(
    [
      run('30', 'cancelled', 'sha-incomplete'),
      run('29', 'failure', 'sha-incomplete'), // duplicate SHA: checked once
      run('28', 'failure', 'sha-complete'),
      run('25', 'success', 'sha-older'),
    ],
    at,
    async sha => {
      skippedChecked.push(sha);
      return sha === 'sha-complete' || sha === 'sha-older';
    },
  );
  assert.equal(fallback.head_sha, 'sha-complete');
  assert.deepEqual(skippedChecked, ['sha-incomplete', 'sha-complete']);

  // Returns null when no run is old enough or none has a complete report.
  assert.equal(await weekOld([run('31')], at, async () => true), null);
  assert.equal(
    await weekOld([run('29'), run('25')], at, async () => false),
    null,
  );
  assert.equal(WEEK_MS, 604_800_000);
});

test('hasCompleteReport treats 404 and incomplete uploads as false, complete reports as true, and rethrows outages (#9096)', async () => {
  const builds = { integration: 1 };
  const merged = [
    {
      flags: ['integration'],
      upload_type: 'uploaded',
      state: 'merged',
      name: 'integration',
    },
  ];
  assert.equal(
    await hasCompleteReport({
      sha: 'a'.repeat(40),
      builds,
      uploadsOf: async () => merged,
      totalsWithSessionsOf: async () => ({ coverage: 85, sessions: 1 }),
    }),
    true,
  );
  // A retryable 503 on a flag's totals still counts as complete (unanswered flag).
  assert.equal(
    await hasCompleteReport({
      sha: 'a'.repeat(40),
      builds,
      uploadsOf: async () => merged,
      totalsWithSessionsOf: async () => {
        throw status(503);
      },
    }),
    true,
  );
  // Missing upload on Codecov (404) or incomplete uploads returns false.
  assert.equal(
    await hasCompleteReport({
      sha: 'a'.repeat(40),
      builds,
      uploadsOf: async () => {
        throw status(404);
      },
      totalsWithSessionsOf: async () => ({ coverage: 85, sessions: 1 }),
    }),
    false,
  );
  assert.equal(
    await hasCompleteReport({
      sha: 'a'.repeat(40),
      builds,
      uploadsOf: async () => [],
      totalsWithSessionsOf: async () => ({ coverage: 85, sessions: 1 }),
    }),
    false,
  );
  // Outages (503 on uploads) and auth errors (401) propagate instead of skipping.
  for (const code of [503, 401]) {
    await assert.rejects(
      hasCompleteReport({
        sha: 'a'.repeat(40),
        builds,
        uploadsOf: async () => {
          throw status(code);
        },
        totalsWithSessionsOf: async () => ({ coverage: 85, sessions: 1 }),
      }),
      { status: code },
    );
  }
});

/** What `readRuns` gives, all of it. */
const runsOf = async options => {
  const runs = [];
  for await (const run of readRuns({ repository: 'Ahoo-Wang/Wow', ...options }))
    runs.push(run);
  return runs;
};

test('readRuns retries transient GitHub API errors and fails fast on 4xx (#9100)', async () => {
  const slept = [];
  let attempts = 0;
  const runs = await runsOf({
    before: Date.parse('2026-12-13T09:30:00.123Z'),
    api: async url => {
      assert.match(
        url,
        /\/repos\/Ahoo-Wang\/Wow\/actions\/workflows\/ci\.yml\/runs\?branch=main&event=workflow_dispatch&status=completed&created=%3C%3D2026-12-13T09%3A30%3A00Z&per_page=100&page=1$/,
      );
      attempts++;
      if (attempts === 1) throw status(502);
      if (attempts === 2)
        throw Object.assign(new Error('timed out'), { unanswered: true });
      return { workflow_runs: [{ head_sha: 'a'.repeat(40) }] };
    },
    sleep: async ms => slept.push(ms),
  });
  assert.deepEqual(runs, [{ head_sha: 'a'.repeat(40) }]);
  assert.deepEqual(slept, [2_000, 4_000]);

  const refusedSlept = [];
  await assert.rejects(
    runsOf({
      before: 0,
      api: async () => {
        throw status(401);
      },
      sleep: async ms => refusedSlept.push(ms),
    }),
    { status: 401 },
  );
  assert.deepEqual(refusedSlept, []);
});

test('a base is looked for past the first page of runs, no further than it is found (#9980)', async () => {
  const at = Date.parse('2026-12-20T00:00:00Z');
  const pages = [];
  const search = complete =>
    weekOld(
      readRuns({
        repository: 'Ahoo-Wang/Wow',
        before: at - WEEK_MS,
        api: async url => {
          const page = Number(new URL(url).searchParams.get('page'));
          pages.push(page);
          return {
            workflow_runs: Array.from(
              { length: page === 3 ? 40 : 100 },
              (_, i) => ({
                head_sha: `${page}-${i}`,
                created_at: '2026-12-01T00:00:00Z',
              }),
            ),
          };
        },
        sleep: async () => {},
      }),
      at,
      async sha => sha === complete,
    );
  assert.equal((await search('2-7')).head_sha, '2-7');
  assert.deepEqual(pages.splice(0), [1, 2]);
  assert.equal(await search('none'), null);
  assert.deepEqual(pages, [1, 2, 3]);
});

test("an older report is complete by its own commit's codecov.yml, whatever today asks for (#9980)", async () => {
  const codecov = readFileSync(
    new URL('../../codecov.yml', import.meta.url),
    'utf8',
  );
  const older = codecov.replace(
    /(- name: integration\n\s+after_n_builds: )\d+/,
    '$14',
  );
  assert.notEqual(older, codecov);
  const asked = [];
  const builds = await buildsOf({
    repository: 'Ahoo-Wang/Wow',
    sha: 'before',
    api: async url => {
      asked.push(url);
      return { content: Buffer.from(older).toString('base64') };
    },
    sleep: async () => {},
  });
  assert.deepEqual(asked, [
    'https://api.github.com/repos/Ahoo-Wang/Wow/contents/codecov.yml?ref=before',
  ]);
  assert.deepEqual(builds, { ...AFTER_N_BUILDS, integration: 4 });
  // Four integration shards then, five now.
  const report = options =>
    hasCompleteReport({
      sha: 'before',
      uploadsOf: async () =>
        Object.entries(builds).flatMap(([flag, sessions]) =>
          Array.from({ length: sessions }, (_, i) => ({
            flags: [flag],
            upload_type: 'uploaded',
            state: 'merged',
            name: `${flag}-${i}`,
          })),
        ),
      totalsWithSessionsOf: async (_, flag) => ({
        coverage: 85,
        sessions: builds[flag],
      }),
      ...options,
    });
  assert.equal(await report({ builds }), true);
  assert.equal(await report({}), false);
  await assert.rejects(
    buildsOf({
      repository: 'Ahoo-Wang/Wow',
      sha: 'before',
      api: async () => ({ content: '' }),
      sleep: async () => {},
    }),
    /names no flag's after_n_builds/,
  );
});

test('the base is judged by its own codecov.yml, is never the head, and a commit whose counts cannot be read is passed over (#9980)', async () => {
  const codecov = readFileSync(
    new URL('../../codecov.yml', import.meta.url),
    'utf8',
  );
  // Four integration shards then, five now: complete only by its own codecov.yml.
  const older = codecov.replace(
    /(- name: integration\n\s+after_n_builds: )\d+/,
    '$14',
  );
  const quoted = codecov.replace(
    '- name: integration',
    "- name: 'integration'",
  );
  // The head's report is complete too: only its being the head keeps it out.
  const files = { head: older, quoted, older };
  const builds = { ...AFTER_N_BUILDS, integration: 4 };
  const at = Date.parse('2026-12-20T00:00:00Z');
  const run = head_sha => ({ head_sha, created_at: '2026-12-01T00:00:00Z' });
  const logged = [];
  const base = await findBase({
    runs: ['head', 'missing', 'quoted', 'older'].map(run),
    at,
    head: 'head',
    repository: 'Ahoo-Wang/Wow',
    api: async url => {
      const sha = new URL(url).searchParams.get('ref');
      if (!files[sha])
        throw Object.assign(new Error('HTTP 404'), { status: 404 });
      return { content: Buffer.from(files[sha]).toString('base64') };
    },
    // Every commit holds the sessions of four integration shards.
    uploadsOf: async () =>
      Object.entries(builds).flatMap(([flag, sessions]) =>
        Array.from({ length: sessions }, (_, i) => ({
          flags: [flag],
          upload_type: 'uploaded',
          state: 'merged',
          name: `${flag}-${i}`,
        })),
      ),
    totalsWithSessionsOf: async (_, flag) => ({
      coverage: 85,
      sessions: builds[flag],
    }),
    sleep: async () => {},
    log: line => logged.push(line),
  });
  assert.equal(base?.head_sha, 'older');
  assert.equal(logged.length, 2, logged.join('\n'));
  assert.match(logged[0], /^::warning::missing is passed over/);
  assert.match(
    logged[1],
    /^::warning::quoted is passed over as a base: codecov.yml of quoted: codecov.yml names \d+ after_n_builds/,
  );
});

test('a codecov.yml that cannot be read for an outage ends the search: no older week is compared instead (#9980)', async () => {
  // An outage past the retries, or a refused token: neither says the commit has no counts.
  for (const status of [503, 403]) {
    const searched = [];
    await assert.rejects(
      findBase({
        runs: [
          { head_sha: 'new', created_at: '2026-12-01T00:00:00Z' },
          { head_sha: 'old', created_at: '2026-11-30T00:00:00Z' },
        ],
        at: Date.parse('2026-12-20T00:00:00Z'),
        head: 'head',
        repository: 'Ahoo-Wang/Wow',
        api: async url => {
          searched.push(new URL(url).searchParams.get('ref'));
          throw Object.assign(new Error(`HTTP ${status}`), { status });
        },
        uploadsOf: async () => [],
        totalsWithSessionsOf: async () => ({}),
        sleep: async () => {},
      }),
      new RegExp(`HTTP ${status}`),
    );
    assert.ok(!searched.includes('old'), searched.join());
  }
});

test('a count of codecov.yml not written right after its flag throws (#9980)', () => {
  const codecov = readFileSync(
    new URL('../../codecov.yml', import.meta.url),
    'utf8',
  );
  assert.deepEqual(afterNBuilds(codecov), AFTER_N_BUILDS);
  for (const changed of [
    codecov.replace('- name: integration', "- name: 'integration'"),
    codecov.replace(
      '- name: integration\n',
      '- name: integration\n        # shards\n',
    ),
  ]) {
    assert.notEqual(changed, codecov);
    assert.throws(() => afterNBuilds(changed), /names \d+ after_n_builds/);
  }
});

test('the runs are read to the last page GitHub answers, ten (#9980)', async () => {
  const pages = [];
  let runs = 0;
  for await (const run of readRuns({
    repository: 'Ahoo-Wang/Wow',
    before: Date.parse('2026-12-13T00:00:00Z'),
    api: async url => {
      pages.push(Number(new URL(url).searchParams.get('page')));
      return { workflow_runs: Array.from({ length: 100 }, () => ({})) };
    },
    sleep: async () => {},
  })) {
    assert.ok(run);
    runs += 1;
  }
  assert.deepEqual(pages, [1, 2, 3, 4, 5, 6, 7, 8, 9, 10]);
  assert.equal(runs, 1000);
});

test('the job fails when no nightly can be compared with (#9980)', async () => {
  const directory = mkdtempSync(join(tmpdir(), 'coverage-trend-'));
  try {
    const stub = join(directory, 'stub.mjs');
    writeFileSync(
      stub,
      'globalThis.fetch = async () => new Response(JSON.stringify({ workflow_runs: [] }), { status: 200 });\n',
    );
    const run = spawnSync(
      process.execPath,
      [
        '--import',
        pathToFileURL(stub).href,
        fileURLToPath(new URL('./coverage-trend.mjs', import.meta.url)),
      ],
      {
        env: {
          ...process.env,
          HEAD_SHA: 'a'.repeat(40),
          GITHUB_REPOSITORY: 'Ahoo-Wang/Wow',
          GITHUB_TOKEN: 't',
          GITHUB_STEP_SUMMARY: '',
        },
        encoding: 'utf8',
      },
    );
    assert.equal(run.status, 1, run.stdout);
    assert.match(run.stderr, /::error::no nightly of a week ago/);
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
});

test('the report is waited for, at most 20 minutes', async () => {
  let at = 0;
  const clock = {
    now: () => at,
    sleep: async ms => {
      at += ms;
    },
  };
  const answers = [false, false, true];
  assert.deepEqual(
    await waitForReport({ complete: async () => answers.shift(), ...clock }),
    { complete: true, unanswered: [], error: null },
  );
  assert.equal(at, 60_000);
  at = 0;
  const waited = await waitForReport({
    complete: async () => {
      throw new Error('uploads: 502');
    },
    ...clock,
  });
  assert.equal(waited.complete, false);
  assert.equal(waited.error.message, 'uploads: 502');
  assert.ok(at <= 20 * 60_000);
});

test('waitForReport waits until every flag has merged uploads and /totals/ sessions catch up', async () => {
  const builds = { 'jvm-unit': 2, integration: 2 };
  const mergedUploads = [
    {
      flags: ['jvm-unit'],
      upload_type: 'uploaded',
      state: 'merged',
      name: 'jvm-unit-host',
    },
    {
      flags: ['jvm-unit'],
      upload_type: 'uploaded',
      state: 'merged',
      name: 'jvm-unit-rest',
    },
    {
      flags: ['integration'],
      upload_type: 'uploaded',
      state: 'merged',
      name: 'integration-a',
    },
    {
      flags: ['integration'],
      upload_type: 'uploaded',
      state: 'merged',
      name: 'integration-b',
    },
  ];
  // Poll 1: one upload is still processing (totals must not even be queried).
  // Poll 2: all uploads merged, but /totals/ for integration still lags at 1 session (#8261).
  // Poll 3: /totals/ for integration catches up to 2 sessions.
  const uploadPolls = [
    mergedUploads.map(u =>
      u.name === 'integration-b' ? { ...u, state: 'processing' } : u,
    ),
    mergedUploads,
    mergedUploads,
  ];
  const integrationTotals = [
    { coverage: 79.9, sessions: 1 },
    { coverage: 83.11, sessions: 2 },
  ];
  let totalsCalls = 0;
  let at = 0;
  const done = await waitForReport({
    complete: () =>
      reportComplete({
        sha: 'a'.repeat(40),
        builds,
        uploadsOf: async () => uploadPolls.shift(),
        totalsWithSessionsOf: async (_sha, flag) => {
          totalsCalls++;
          if (flag === 'integration') return integrationTotals.shift();
          return { coverage: 86.5, sessions: 2 };
        },
      }),
    now: () => at,
    sleep: async ms => {
      at += ms;
    },
  });
  assert.equal(done.complete, true);
  assert.equal(at, 60_000);
  // Poll 1 short-circuited on uploads; Polls 2 and 3 queried 2 flags each.
  assert.equal(totalsCalls, 4);

  // Graceful fallback when a mock supplies only numeric totalsOf.
  assert.equal(
    await reportComplete({
      sha: 'a'.repeat(40),
      builds,
      uploadsOf: async () => mergedUploads,
      totalsOf: async () => 85.0,
    }),
    true,
  );
  assert.equal(
    await reportComplete({
      sha: 'a'.repeat(40),
      builds,
      uploadsOf: async () => mergedUploads,
      totalsOf: async () => null,
    }),
    false,
  );
});

const status = code =>
  Object.assign(new Error(`totals: ${code}`), { status: code });

test('a total Codecov does not answer is left out and named; the others are read', async () => {
  const asked = [];
  const totals = await readTotals({
    sha: 'b'.repeat(40),
    flags: ['integration', 'typescript-wow-view-store'],
    totalsOf: async (sha, flag) => {
      asked.push(flag ?? 'overall');
      if (flag === 'typescript-wow-view-store') throw status(503);
      if (flag === 'integration')
        throw Object.assign(new Error('fetch failed'), { unanswered: true });
      return 90;
    },
  });
  assert.deepEqual(asked.sort(), [
    'integration',
    'overall',
    'typescript-wow-view-store',
  ]);
  assert.deepEqual(totals, {
    overall: 90,
    flags: { integration: null, 'typescript-wow-view-store': null },
    unavailable: ['integration', 'typescript-wow-view-store'],
  });
});

test('a total refused with another 4xx fails the read', async () => {
  await assert.rejects(
    readTotals({
      sha: 'b'.repeat(40),
      flags: ['integration'],
      totalsOf: async (sha, flag) => {
        if (flag) throw status(404);
        return 90;
      },
    }),
    { status: 404 },
  );
});

test('an unanswered total is named, and a drop on a flag that was read still fails', () => {
  const result = compareTotals({
    now: {
      overall: 90,
      flags: { ...THEN.flags, integration: 81, 'typescript-wow-client': null },
      unavailable: ['typescript-wow-client'],
    },
    then: { ...THEN, unavailable: [] },
  });
  assert.equal(result.state, 'failed');
  assert.deepEqual(result.unavailable, ['typescript-wow-client (now)']);
  assert.match(result.message, /integration 82\.37% → 81\.00%/);
  assert.match(
    result.message,
    /Codecov did not answer for: typescript-wow-client \(now\)$/,
  );
  assert.match(
    table(result, 'b'.repeat(40), 'a'.repeat(40)),
    /\| typescript-wow-client \| 99\.64% \| – \| – \|/,
  );
});

test('an unanswered total beside flags within the limits passes, named', () => {
  const result = compareTotals({
    now: { ...THEN, unavailable: [] },
    then: {
      ...THEN,
      flags: { ...THEN.flags, integration: null },
      unavailable: ['integration'],
    },
  });
  assert.equal(result.state, 'passed');
  assert.equal(
    result.message,
    'no drop over the week beyond the limits; Codecov did not answer for: integration (a week ago)',
  );
});

test('when Codecov answered no total either side could be compared with, nothing passes', () => {
  const none = { overall: null, flags: { integration: null } };
  const result = compareTotals({
    now: { overall: 90, flags: { integration: 82 }, unavailable: [] },
    then: { ...none, unavailable: ['overall', 'integration'] },
  });
  assert.equal(result.state, 'failed');
  assert.equal(
    result.message,
    'nothing was compared over the week; Codecov did not answer for: overall (a week ago), integration (a week ago)',
  );
  // Totals the older report lacks, with every read answered, compare nothing
  // and pass as before: there is nothing to compare, not a failed read.
  assert.equal(
    compareTotals({
      now: { overall: 90, flags: { integration: 82 } },
      then: none,
    }).state,
    'passed',
  );
});

test('a flag whose totals Codecov does not answer is waited for to the deadline, then left out of the comparison', async () => {
  let at = 0;
  const clock = {
    now: () => at,
    sleep: async ms => {
      at += ms;
    },
  };
  const unanswered = {
    complete: true,
    unanswered: ['typescript-wow-view-store'],
  };
  assert.deepEqual(
    await waitForReport({ complete: async () => unanswered, ...clock }),
    { complete: true, unanswered: ['typescript-wow-view-store'], error: null },
  );
  assert.ok(at > 19 * 60_000 && at <= 20 * 60_000);

  at = 0;
  const polls = [unanswered, { complete: true, unanswered: [] }];
  assert.deepEqual(
    await waitForReport({ complete: async () => polls.shift(), ...clock }),
    { complete: true, unanswered: [], error: null },
  );
  assert.equal(at, 30_000);

  // An incomplete report at the deadline fails as before, even after a poll
  // that found only unanswered totals.
  at = 0;
  let poll = 0;
  const waited = await waitForReport({
    complete: async () => (poll++ ? false : unanswered),
    ...clock,
  });
  assert.equal(waited.complete, false);
});

test('a flag the wait could not confirm is not read again and is named unavailable now', async () => {
  const asked = [];
  const totals = await readTotals({
    sha: 'b'.repeat(40),
    flags: ['integration', 'typescript-wow-view-store'],
    unanswered: ['typescript-wow-view-store'],
    totalsOf: async (sha, flag) => {
      asked.push(flag ?? 'overall');
      return 90;
    },
  });
  assert.deepEqual(asked.sort(), ['integration', 'overall']);
  assert.deepEqual(totals, {
    overall: 90,
    flags: { integration: 90, 'typescript-wow-view-store': null },
    unavailable: ['typescript-wow-view-store'],
  });
});

test('a 200 that holds no total is a total the report lacks, not an unanswered one', async () => {
  const totals = await readTotals({
    sha: 'b'.repeat(40),
    flags: ['integration'],
    totalsOf: async () => null,
  });
  assert.deepEqual(totals.unavailable, []);
});

test('the trend reads each total again on a 5xx before naming it, and annotates what it found', async () => {
  const slept = [];
  const failures = {
    [`${'b'.repeat(40)}:integration`]: 1,
    [`${'a'.repeat(40)}:overall`]: 3,
  };
  const result = await trend({
    head: 'b'.repeat(40),
    base: 'a'.repeat(40),
    flags: ['integration'],
    totalsOf: async (sha, flag) => {
      const key = `${sha}:${flag ?? 'overall'}`;
      if (failures[key]) {
        failures[key]--;
        throw status(503);
      }
      return flag ? 82 : 90;
    },
    sleep: async ms => slept.push(ms),
  });
  assert.deepEqual(slept.sort(), [2_000, 2_000, 4_000]);
  assert.equal(result.state, 'passed');
  assert.deepEqual(result.unavailable, ['overall (a week ago)']);
  assert.deepEqual(annotations(result), [
    '::warning::Codecov did not answer for: overall (a week ago)',
  ]);
  assert.deepEqual(
    annotations(
      compareTotals({
        now: { overall: 90, flags: { integration: 82 }, unavailable: [] },
        then: {
          overall: null,
          flags: { integration: null },
          unavailable: ['overall', 'integration'],
        },
      }),
    ),
    [
      '::warning::Codecov did not answer for: overall (a week ago), integration (a week ago)',
      '::error::nothing was compared over the week; Codecov did not answer for: overall (a week ago), integration (a week ago)',
    ],
  );
  assert.deepEqual(annotations(compareTotals({ now: THEN, then: THEN })), []);
});

test("a flag the wait left unanswered is not read for the night, nor is the night's overall, which holds it", async () => {
  // Poll 1: the view-store flag's /totals/ lags its uploads; from poll 2 on it
  // answers 503 until the deadline.
  const builds = { integration: 1, 'typescript-wow-view-store': 1 };
  const head = 'b'.repeat(40);
  const uploads = [
    {
      flags: ['integration'],
      upload_type: 'uploaded',
      state: 'merged',
      name: 'integration',
    },
    {
      flags: ['typescript-wow-view-store'],
      upload_type: 'uploaded',
      state: 'merged',
      name: 'typescript-wow-view-store',
    },
  ];
  let poll = 0;
  let at = 0;
  const waited = await waitForReport({
    complete: () => {
      poll++;
      return reportState({
        sha: head,
        builds,
        uploadsOf: async () => uploads,
        totalsWithSessionsOf: async (_sha, flag) => {
          if (flag !== 'typescript-wow-view-store')
            return { coverage: 82, sessions: 1 };
          if (poll === 1) return { coverage: 70, sessions: 0 };
          throw status(503);
        },
      });
    },
    now: () => at,
    sleep: async ms => {
      at += ms;
    },
  });
  assert.deepEqual(waited, {
    complete: true,
    unanswered: ['typescript-wow-view-store'],
    error: null,
  });

  const asked = [];
  const result = await trend({
    head,
    base: 'a'.repeat(40),
    flags: Object.keys(builds),
    unanswered: waited.unanswered,
    totalsOf: async (sha, flag) => {
      asked.push(`${sha.slice(0, 1)}:${flag ?? 'overall'}`);
      return flag === 'integration' ? 82 : 90;
    },
    sleep: async () => {},
  });
  assert.deepEqual(asked.sort(), [
    'a:integration',
    'a:overall',
    'a:typescript-wow-view-store',
    'b:integration',
  ]);
  assert.deepEqual(result.unavailable, [
    'overall (now)',
    'typescript-wow-view-store (now)',
  ]);
  assert.equal(result.state, 'passed');
});

test("ci.yml runs the trend on the nightly's full run on main only", () => {
  const workflow = readFileSync(
    new URL('../workflows/ci.yml', import.meta.url),
    'utf8',
  );
  const start = workflow.indexOf('\n  coverage-trend:\n');
  const job = workflow.slice(start, workflow.indexOf('\n  # ', start + 1));
  assert.match(job, /needs: coverage\n/);
  assert.match(
    job,
    /if: github\.event_name == 'workflow_dispatch' && github\.ref == 'refs\/heads\/main' && needs\.coverage\.result == 'success'/,
  );
  assert.match(job, /run: node \.github\/scripts\/coverage-trend\.mjs/);
  const nightly = readFileSync(
    new URL('../workflows/nightly.yml', import.meta.url),
    'utf8',
  );
  assert.match(nightly, /gh workflow run ci\.yml --ref main/);
});

test('integration flag dip from pure denominator dilution passes with an advisory warning', async () => {
  // Real 50113045895 shape: overall -0.03, jvm-unit +2.12, integration -1.14
  // while integration instrumented lines grew by +9,000 and covered hits grew by +6,942.
  const base = {
    overall: 96.65,
    flags: {
      'jvm-unit': 89.58,
      integration: 82.78,
      'typescript-wow-client': 99.64,
    },
    counts: {
      integration: { lines: 35_656, hits: 29_516 },
    },
  };
  const head = {
    overall: 96.62,
    flags: {
      'jvm-unit': 91.7,
      integration: 81.64,
      'typescript-wow-client': 99.64,
    },
    counts: {
      integration: { lines: 44_656, hits: 36_458 },
    },
  };
  const result = compareTotals({ now: head, then: base });
  assert.equal(result.state, 'passed');
  assert.equal(result.warnings.length, 1);
  assert.match(
    result.warnings[0],
    /integration 82\.78% → 81\.64% \(-1\.14 points, denominator dilution: lines \+9000, hits \+6942\)/,
  );
  assert.match(
    result.message,
    /no drop over the week beyond the limits; advisory:/,
  );
  assert.deepEqual(annotations(result), [`::warning::${result.warnings[0]}`]);

  // End-to-end through trend() with object totals (totalsWithSessionsOf shape).
  const headSha = 'b'.repeat(40);
  const baseSha = 'a'.repeat(40);
  const viaTrend = await trend({
    head: headSha,
    base: baseSha,
    flags: ['jvm-unit', 'integration'],
    totalsOf: async (sha, flag) => {
      if (sha === baseSha) {
        if (!flag)
          return { coverage: 96.65, sessions: 12, lines: 80_000, hits: 77_320 };
        if (flag === 'jvm-unit')
          return { coverage: 89.58, sessions: 7, lines: 50_000, hits: 44_790 };
        return { coverage: 82.78, sessions: 5, lines: 35_656, hits: 29_516 };
      }
      if (!flag)
        return { coverage: 96.62, sessions: 12, lines: 92_000, hits: 88_890 };
      if (flag === 'jvm-unit')
        return { coverage: 91.7, sessions: 7, lines: 60_000, hits: 55_020 };
      return { coverage: 81.64, sessions: 5, lines: 44_656, hits: 36_458 };
    },
    sleep: async () => {},
  });
  assert.equal(viaTrend.state, 'passed');
  assert.equal(viaTrend.warnings.length, 1);
  assert.match(
    annotations(viaTrend)[0],
    /^::warning::integration 82\.78% → 81\.64%/,
  );
});

test('real integration regressions and non-integration flag drops still fail', () => {
  const base = {
    overall: 96.65,
    flags: {
      'jvm-unit': 89.58,
      integration: 82.78,
      'typescript-wow-client': 99.64,
    },
    counts: {
      integration: { lines: 35_656, hits: 29_516 },
      'typescript-wow-client': { lines: 2_000, hits: 1_993 },
    },
  };

  // Covered hits dropped even though lines grew: real regression -> fails.
  const lostHits = compareTotals({
    now: {
      ...base,
      flags: { ...base.flags, integration: 81.2 },
      counts: {
        ...base.counts,
        integration: { lines: 36_300, hits: 29_475 },
      },
    },
    then: base,
  });
  assert.equal(lostHits.state, 'failed');
  assert.deepEqual(lostHits.warnings, []);
  assert.match(lostHits.message, /integration 82\.78% → 81\.20%/);

  // Denominator did not grow -> fails.
  const flatLines = compareTotals({
    now: {
      ...base,
      flags: { ...base.flags, integration: 81.2 },
      counts: {
        ...base.counts,
        integration: { lines: 35_656, hits: 29_516 },
      },
    },
    then: base,
  });
  assert.equal(flatLines.state, 'failed');

  // Overall dropped beyond its 0.5 limit -> fails.
  const overallDropped = compareTotals({
    now: {
      overall: 96.0,
      flags: { ...base.flags, integration: 81.64 },
      counts: {
        ...base.counts,
        integration: { lines: 44_656, hits: 36_458 },
      },
    },
    then: base,
  });
  assert.equal(overallDropped.state, 'failed');
  assert.match(overallDropped.message, /overall 96\.65% → 96\.00%/);
  assert.match(overallDropped.message, /integration 82\.78% → 81\.64%/);

  // jvm-unit dropped beyond its 1.0 limit -> fails.
  const unitDropped = compareTotals({
    now: {
      overall: 96.6,
      flags: { ...base.flags, 'jvm-unit': 88.4, integration: 81.64 },
      counts: {
        ...base.counts,
        integration: { lines: 44_656, hits: 36_458 },
      },
    },
    then: base,
  });
  assert.equal(unitDropped.state, 'failed');
  assert.match(unitDropped.message, /jvm-unit 89\.58% → 88\.40%/);
  assert.match(unitDropped.message, /integration 82\.78% → 81\.64%/);

  // Non-integration flag (TypeScript package) dropping >1.0 still fails even if lines & hits grew.
  const tsDropped = compareTotals({
    now: {
      overall: 96.65,
      flags: { ...base.flags, 'typescript-wow-client': 98.5 },
      counts: {
        ...base.counts,
        'typescript-wow-client': { lines: 2_500, hits: 2_463 },
      },
    },
    then: base,
  });
  assert.equal(tsDropped.state, 'failed');
  assert.match(tsDropped.message, /typescript-wow-client 99\.64% → 98\.50%/);
});
