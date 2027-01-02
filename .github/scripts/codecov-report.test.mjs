/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import {
  AFTER_N_BUILDS,
  afterNBuilds,
  codecovClients,
  flagSessions,
  flagsComplete,
  reportState,
  REQUEST_TIMEOUT_MS,
  RETRY_DELAYS_MS,
  retrying,
} from './codecov-report.mjs';
import {
  codecovBuilds,
  workflowCheckShards,
  workflowShards,
} from './integration-shards.mjs';
import { TARGET, THRESHOLD } from './patch-coverage.mjs';

const workflow = readFileSync(
  new URL('../workflows/ci.yml', import.meta.url),
  'utf8',
);
/** A job of ci.yml: from its key to the next job's. */
const job = name => {
  const start = workflow.indexOf(`\n  ${name}:\n`);
  assert.ok(start >= 0, name);
  const end = workflow.slice(start + 1).search(/\n {2}[a-z0-9-]+:\n/);
  return workflow.slice(start, end < 0 ? undefined : start + 1 + end);
};
const needs = name =>
  /\n {4}needs:\s*\[([^\]]*)\]/
    .exec(job(name))[1]
    .split(',')
    .map(need => need.trim())
    .filter(Boolean);

test('each TypeScript package uploads under its own flag alone, which the statuses read by name', () => {
  const codecov = readFileSync(
    new URL('../../codecov.yml', import.meta.url),
    'utf8',
  );
  // A shared flag on every upload would keep Codecov from carrying the other packages forward.
  const uploads = [...workflow.matchAll(/\n\s+flags: (.+)\n/g)].map(
    match => match[1],
  );
  assert.ok(uploads.length > 0);
  for (const flags of uploads) assert.doesNotMatch(flags, /,/, flags);
  // Every package's flag, as its component reads it, is in the patch and project statuses' lists.
  const packages = [...codecov.matchAll(/- "\^(typescript-[\w-]+)\$"/g)].map(
    match => match[1],
  );
  assert.deepEqual(packages.sort(), [
    'typescript-wow-ai-tools',
    'typescript-wow-client',
    'typescript-wow-generator',
    'typescript-wow-react',
    'typescript-wow-view-engine',
    'typescript-wow-view-store',
  ]);
  for (const status of ['patch', 'project']) {
    const block = new RegExp(`\\n {4}${status}:\\n(?: {6,}.*\\n)+`).exec(
      codecov,
    )[0];
    for (const flag of packages)
      assert.match(
        block,
        new RegExp(`- ${flag}\\n`),
        `${status} reads ${flag}`,
      );
    assert.doesNotMatch(
      block,
      /- typescript\n/,
      `${status} reads no shared typescript flag`,
    );
  }
  assert.match(codecov, /- name: typescript\n\s+carryforward: false\n/);
});

test("Codecov notifies once, when ci.yml's coverage job triggers it after every upload, and blocks nothing", () => {
  const codecov = readFileSync(
    new URL('../../codecov.yml', import.meta.url),
    'utf8',
  );
  assert.match(codecov, /\n {2}notify:\n {4}manual_trigger: true\n/);
  // Only the coverage job talks to Codecov; the test jobs keep their reports.
  const uploaders = [
    ...workflow.matchAll(
      /\n {2}([a-z0-9-]+):\n(?:(?!\n {2}[a-z0-9-]+:\n)[\s\S])*?name: coverage-/g,
    ),
  ].map(match => match[1]);
  assert.deepEqual(
    [
      ...workflow.matchAll(
        /\n {2}([a-z0-9-]+):\n(?:(?!\n {2}[a-z0-9-]+:\n)[\s\S])*?uses: codecov\/codecov-action@/g,
      ),
    ].map(match => match[1]),
    ['coverage'],
  );
  assert.deepEqual(needs('coverage').sort(), [...new Set(uploaders)].sort());
  assert.deepEqual(
    needs('patch-coverage').sort(),
    [...new Set(uploaders)].sort(),
  );
  const coverage = job('coverage');
  const patchCoverage = job('patch-coverage');
  for (const uploader of new Set(uploaders)) {
    assert.match(
      coverage,
      new RegExp(`needs\\.${uploader}\\.result != 'skipped'`),
    );
    assert.match(
      patchCoverage,
      new RegExp(`needs\\.${uploader}\\.result != 'skipped'`),
    );
  }
  // patch-coverage runs only on pull requests, holds no OIDC token, and talks to no Codecov endpoint.
  assert.match(patchCoverage, /github\.event_name == 'pull_request'/);
  assert.doesNotMatch(patchCoverage, /id-token/);
  assert.doesNotMatch(patchCoverage, /codecov\/codecov-action@/);
  // One send, after every upload; no Codecov step can fail the job.
  const steps = coverage.split('\n      - ').slice(1);
  const codecovSteps = steps.filter(step =>
    step.includes('uses: codecov/codecov-action@'),
  );
  assert.equal(
    codecovSteps.filter(step => step.includes('send-notifications')).length,
    1,
  );
  assert.ok(codecovSteps.at(-1).includes('send-notifications'));
  for (const step of codecovSteps)
    assert.match(step, /fail_ci_if_error: false/);
  // Every status Codecov posts is informational.
  const statuses = [...codecov.matchAll(/\n( +)(target|type): /g)].length;
  assert.ok(statuses > 0);
  assert.equal(
    [...codecov.matchAll(/\n +informational: true\n/g)].length,
    3,
    'patch, project and the components',
  );
});

test("codecov.yml's patch target and threshold stay aligned with patch-coverage.mjs (80% floor)", () => {
  const codecov = readFileSync(
    new URL('../../codecov.yml', import.meta.url),
    'utf8',
  );
  const patchBlock = /\n {4}patch:\n(?: {6,}.*\n)+/.exec(codecov)?.[0];
  assert.ok(patchBlock, 'patch status block in codecov.yml');
  const target = Number(/\n {8}target:\s*(\d+)%/.exec(patchBlock)?.[1]);
  const threshold = Number(/\n {8}threshold:\s*(\d+)%/.exec(patchBlock)?.[1]);
  assert.equal(target, TARGET);
  assert.equal(threshold, THRESHOLD);
  assert.equal(target - threshold, 80);
});

test('the coverage job uploads each check shard, integration shard and package as a session of its own', () => {
  const coverage = job('coverage');
  const sessions = [
    ...coverage.matchAll(
      /if: hashFiles\('coverage\/coverage-([\w-]+)\/[\w.-]+'\) != ''\n[\s\S]*?flags: ([\w-]+)\n\s+name: ([\w-]+)\n[\s\S]*?files: \.\/coverage\/coverage-([\w-]+)\//g,
    ),
  ].map(([, artifact, flag, name, file]) => {
    assert.equal(artifact, name);
    assert.equal(file, name);
    return { flag, name };
  });
  const expected = [
    ...workflowCheckShards(workflow).map(shard => ({
      flag: 'jvm-unit',
      name: `jvm-unit-${shard}`,
    })),
    ...workflowShards(workflow).map(({ shard }) => ({
      flag: 'integration',
      name: `integration-${shard}`,
    })),
    ...[
      'wow-client',
      'wow-react',
      'wow-generator',
      'wow-view-store',
      'wow-view-engine',
      'wow-ai-tools',
    ].map(name => ({ flag: `typescript-${name}`, name: `typescript-${name}` })),
  ];
  assert.deepEqual(sessions, expected);
  // Each test job keeps its report under the name the coverage job reads.
  for (const artifact of [
    'coverage-jvm-unit-${{ matrix.shard }}',
    'coverage-integration-${{ matrix.shard }}',
    'coverage-typescript-${{ matrix.package }}',
    'coverage-typescript-wow-view-engine',
  ])
    assert.ok(workflow.includes(`name: ${artifact}\n`), artifact);
});

// #5093's head, 2026-10-28: its main commit (96dadfe) was pushed while
// 715127c's integration shards were still uploading, so it carried forward 2
// of the 4; the head's own commits carried those 2 forward twice over.
const carried = (flag, name, times = 1, state = 'complete') =>
  Array.from({ length: times }, (_, i) => ({
    flags: [flag],
    upload_type: 'carriedforward',
    state,
    name: `CF[${i + 1}] - ${name}`,
  }));
const uploaded = (flag, name, state = 'merged') => ({
  flags: [flag],
  upload_type: 'uploaded',
  state,
  name,
});
const JVM_UNIT = [
  'jvm-unit-host',
  'jvm-unit-apps',
  'jvm-unit-runtime',
  'jvm-unit-gradle-plugin',
  'jvm-unit-compiler',
  'jvm-unit-manifest-tools',
  'jvm-unit-rest',
];
const INTEGRATION = [
  'integration-mongo-postgres',
  'integration-kafka-elasticsearch-clickhouse',
  'integration-eshop',
  'integration-host',
  'integration-platform',
];
const PACKAGES = [
  'wow-ai-tools',
  'wow-client',
  'wow-generator',
  'wow-react',
  'wow-view-engine',
  'wow-view-store',
];
const TYPESCRIPT = uploaded(
  'typescript-wow-view-engine',
  'typescript-wow-view-engine',
);
// The other packages, carried forward beside the one this commit tested.
const CARRIED_PACKAGES = PACKAGES.filter(
  name => name !== 'wow-view-engine',
).flatMap(name => carried(`typescript-${name}`, `typescript-${name}`));
const GAP_HEAD = [
  ...JVM_UNIT.flatMap(name => carried('jvm-unit', name, 2)),
  ...INTEGRATION.slice(0, 2).flatMap(name => carried('integration', name, 2)),
  ...CARRIED_PACKAGES,
  TYPESCRIPT,
];
const COMPLETE_MAIN = [
  ...JVM_UNIT.map(name => uploaded('jvm-unit', name)),
  ...INTEGRATION.map(name => uploaded('integration', name)),
  ...PACKAGES.map(name => uploaded(`typescript-${name}`, `typescript-${name}`)),
];
test("the trend counts the flags codecov.yml's after_n_builds counts", () => {
  const codecov = readFileSync(
    new URL('../../codecov.yml', import.meta.url),
    'utf8',
  );
  for (const [flag, builds] of Object.entries(AFTER_N_BUILDS))
    assert.equal(codecovBuilds(codecov, flag), builds, flag);
  assert.deepEqual(afterNBuilds(codecov), AFTER_N_BUILDS);
});

test('a report is complete once each flag has its after_n_builds distinct sessions', () => {
  // The same two sessions carried forward twice are two sessions, not four.
  const gap = GAP_HEAD;
  assert.equal(flagSessions(gap).integration.carried.size, 2);
  assert.equal(flagsComplete(gap), false);
  assert.equal(flagsComplete(COMPLETE_MAIN), true);
  // A flag this commit uploads itself counts beside what it carried forward.
  assert.equal(
    flagsComplete([
      ...gap,
      ...INTEGRATION.slice(2).map(name => uploaded('integration', name)),
    ]),
    true,
  );
  // A TypeScript package no session carries is missing (ebbde37, 2026-10-29).
  assert.equal(
    flagsComplete(
      COMPLETE_MAIN.filter(
        u => !u.flags.includes('typescript-wow-view-engine'),
      ),
    ),
    false,
  );
});

test('uploads not yet merged into Codecov totals do not count toward completion', () => {
  // #8261: an uploaded shard still in pending, processing, complete, or error is not merged yet.
  for (const state of [
    'pending',
    'processing',
    'complete',
    'error',
    undefined,
  ]) {
    const withUnmerged = COMPLETE_MAIN.map(u =>
      u.name === 'integration-eshop' ? { ...u, state } : u,
    );
    assert.equal(
      flagSessions(withUnmerged).integration.uploaded.size,
      4,
      `uploaded state=${state}`,
    );
    assert.equal(flagsComplete(withUnmerged), false, `uploaded state=${state}`);
  }
  // A carriedforward upload is ready in either complete or merged, not pending/processing/error.
  for (const state of ['complete', 'merged']) {
    const withCarried = COMPLETE_MAIN.map(u =>
      u.name === 'integration-eshop'
        ? carried('integration', 'integration-eshop', 1, state)[0]
        : u,
    );
    assert.equal(
      flagsComplete(withCarried),
      true,
      `carriedforward state=${state}`,
    );
  }
  for (const state of ['pending', 'processing', 'error', undefined]) {
    const withUnreadyCarried = COMPLETE_MAIN.map(u =>
      u.name === 'integration-eshop'
        ? { ...carried('integration', 'integration-eshop')[0], state }
        : u,
    );
    assert.equal(
      flagsComplete(withUnreadyCarried),
      false,
      `carriedforward state=${state}`,
    );
  }
});

// A fake fetch answering each request with the next of `answers`: a status
// (with Codecov's totals body when 200) or an Error it throws, as fetch does
// for a network failure or its timeout.
function fakeFetch(answers) {
  const urls = [];
  const fetch = async url => {
    urls.push(url);
    const answer = answers.shift();
    if (answer instanceof Error) throw answer;
    const garbled = answer === 'garbled';
    const status = garbled ? 200 : answer;
    return {
      ok: status >= 200 && status < 300,
      status,
      json: async () => {
        if (garbled) throw new SyntaxError('Unexpected token < in JSON');
        return { totals: { coverage: 81.65, sessions: 10 } };
      },
      text: async () => '',
    };
  };
  return { fetch, urls };
}

function retryingTotals(answers) {
  const { fetch, urls } = fakeFetch(answers);
  const slept = [];
  const { totalsOf } = codecovClients({ repository: 'Ahoo-Wang/Wow', fetch });
  const read = retrying(totalsOf, {
    sleep: async ms => {
      slept.push(ms);
    },
  });
  return { read, urls, slept };
}

test('a Codecov read that answers 5xx or 429 is tried again, at most three times, 2 s then 4 s apart', async () => {
  assert.deepEqual(RETRY_DELAYS_MS, [2_000, 4_000]);
  const once = retryingTotals([503, 200]);
  assert.equal(await once.read('a'.repeat(40), 'integration'), 81.65);
  assert.deepEqual(once.slept, [2_000]);
  assert.equal(once.urls.length, 2);
  assert.match(once.urls[0], /\/totals\/\?sha=a{40}&flag=integration$/);

  const busy = retryingTotals([429, new TypeError('fetch failed'), 200]);
  assert.equal(await busy.read('a'.repeat(40), 'integration'), 81.65);
  assert.deepEqual(busy.slept, [2_000, 4_000]);
});

test('a Codecov read still failing after the third try throws its last error, with its status', async () => {
  const down = retryingTotals([503, 502, 503]);
  await assert.rejects(down.read('a'.repeat(40), 'integration'), error => {
    assert.equal(error.status, 503);
    assert.match(error.message, /flag=integration: 503$/);
    return true;
  });
  assert.deepEqual(down.slept, [2_000, 4_000]);
  assert.equal(down.urls.length, 3);

  const timeout = Object.assign(new Error('timed out'), {
    name: 'TimeoutError',
  });
  const unreachable = retryingTotals([timeout, timeout, timeout]);
  await assert.rejects(unreachable.read('a'.repeat(40)), error => {
    assert.equal(error.unanswered, true);
    assert.equal(error.cause.name, 'TimeoutError');
    return true;
  });
  assert.equal(unreachable.urls.length, 3);
});

test('a Codecov read answered with another 4xx fails at once', async () => {
  for (const status of [400, 401, 403, 404]) {
    const refused = retryingTotals([status, 200]);
    await assert.rejects(refused.read('a'.repeat(40), 'integration'), {
      status,
    });
    assert.deepEqual(refused.slept, []);
    assert.equal(refused.urls.length, 1);
  }
});

test('every 5xx is tried again; a 408, like any other 4xx but 429, is not', async () => {
  for (const status of [500, 501, 599]) {
    const flaky = retryingTotals([status, 200]);
    assert.equal(await flaky.read('a'.repeat(40), 'integration'), 81.65);
    assert.deepEqual(flaky.slept, [2_000], String(status));
  }
  const timedOut = retryingTotals([408, 200]);
  await assert.rejects(timedOut.read('a'.repeat(40), 'integration'), {
    status: 408,
  });
  assert.equal(timedOut.urls.length, 1);
});

test('a 2xx whose body is not JSON is tried again; an error of our own reading is not', async () => {
  const garbled = retryingTotals(['garbled', 200]);
  assert.equal(await garbled.read('a'.repeat(40), 'integration'), 81.65);
  assert.deepEqual(garbled.slept, [2_000]);

  const slept = [];
  let calls = 0;
  const ours = retrying(
    async () => {
      calls++;
      throw new TypeError("Cannot read properties of null (reading 'totals')");
    },
    { sleep: async ms => slept.push(ms) },
  );
  await assert.rejects(ours(), TypeError);
  assert.equal(calls, 1);
  assert.deepEqual(slept, []);
});

test('GitHub api() carries a timeout signal, retries 5xx/429/timeout/garbled JSON, and fails fast on 4xx (#9100)', async () => {
  assert.equal(REQUEST_TIMEOUT_MS, 20_000);
  const retryingApi = answers => {
    const calls = [];
    const slept = [];
    const fetch = async (url, init) => {
      calls.push({ url, init });
      const answer = answers.shift();
      if (answer instanceof Error) throw answer;
      const garbled = answer === 'garbled';
      const status = garbled ? 200 : answer;
      return {
        ok: status >= 200 && status < 300,
        status,
        json: async () => {
          if (garbled) throw new SyntaxError('Unexpected token < in JSON');
          return { workflow_runs: [{ head_sha: 'a'.repeat(40) }] };
        },
        text: async () => `body-${status}`,
      };
    };
    const { api } = codecovClients({
      repository: 'Ahoo-Wang/Wow',
      token: 'ghs_test',
      fetch,
    });
    const read = retrying(api, { sleep: async ms => slept.push(ms) });
    return { read, calls, slept };
  };

  const url = 'https://api.github.com/repos/Ahoo-Wang/Wow/actions/runs';
  const recovered = retryingApi([502, 429, 200]);
  assert.deepEqual(await recovered.read(url), {
    workflow_runs: [{ head_sha: 'a'.repeat(40) }],
  });
  assert.deepEqual(recovered.slept, [2_000, 4_000]);
  assert.equal(recovered.calls.length, 3);
  for (const call of recovered.calls) {
    assert.ok(call.init.signal instanceof AbortSignal);
    assert.equal(call.init.headers.authorization, 'Bearer ghs_test');
  }

  const timeout = Object.assign(new Error('timed out'), {
    name: 'TimeoutError',
  });
  const hung = retryingApi([timeout, 'garbled', 200]);
  assert.deepEqual(await hung.read(url), {
    workflow_runs: [{ head_sha: 'a'.repeat(40) }],
  });
  assert.deepEqual(hung.slept, [2_000, 4_000]);

  const down = retryingApi([503, 503, 503]);
  await assert.rejects(down.read(url), error => {
    assert.equal(error.status, 503);
    assert.match(error.message, /: 503 body-503$/);
    return true;
  });
  assert.equal(down.calls.length, 3);

  for (const status of [400, 401, 403, 404]) {
    const refused = retryingApi([status, 200]);
    await assert.rejects(refused.read(url), { status });
    assert.equal(refused.calls.length, 1);
    assert.deepEqual(refused.slept, []);
  }
});

const answeredStatus = code =>
  Object.assign(new Error(`totals: ${code}`), { status: code });

test('a flag whose totals Codecov does not answer is left unanswered, not incomplete, once its uploads are in', async () => {
  const builds = { integration: 1, 'typescript-wow-view-store': 1 };
  const uploadsOf = async () => [
    uploaded('integration', 'integration'),
    uploaded('typescript-wow-view-store', 'typescript-wow-view-store'),
  ];
  const totals = failing => async (sha, flag) => {
    if (flag === 'typescript-wow-view-store' && failing) throw failing;
    return { coverage: 90, sessions: 1 };
  };
  assert.deepEqual(
    await reportState({
      sha: 'a'.repeat(40),
      uploadsOf,
      totalsWithSessionsOf: totals(answeredStatus(503)),
      builds,
    }),
    { complete: true, unanswered: ['typescript-wow-view-store'] },
  );
  assert.deepEqual(
    await reportState({
      sha: 'a'.repeat(40),
      uploadsOf,
      totalsWithSessionsOf: totals(null),
      builds,
    }),
    { complete: true, unanswered: [] },
  );
  await assert.rejects(
    reportState({
      sha: 'a'.repeat(40),
      uploadsOf,
      totalsWithSessionsOf: totals(answeredStatus(404)),
      builds,
    }),
    { status: 404 },
  );
  // A flag still short of its sessions keeps the report incomplete, whatever
  // another flag's totals answer.
  assert.deepEqual(
    await reportState({
      sha: 'a'.repeat(40),
      uploadsOf: async () => [uploaded('integration', 'integration')],
      totalsWithSessionsOf: totals(answeredStatus(503)),
      builds,
    }),
    { complete: false, unanswered: [] },
  );
});
