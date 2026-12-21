/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { ROOT } from './project-version.mjs';
import { workflowJobs } from './test-support/workflow-jobs.mjs';
import {
  fetchBreakingPullRequests,
  fetchJson,
  fetchPages,
  fetchReleaseNotes,
  isBreaking,
  isBreakingCommit,
  isTransientServerError,
  JOBS_PER_PAGE,
  jvmTestJobs,
  TEST_JDKS,
  missingFromNotes,
  pullRequestOf,
  REQUIRED,
  latestRun,
  previousReleaseTag,
  requireAdmittedRun,
  requireBreakingChangesInMinor,
  requireBreakingChangesInNotes,
  requireCompletedRun,
  requireReleaseBranch,
  requireStableReleaseNotes,
  requireSuccessfulJob,
} from './release-admission.mjs';
import { NEW_BASELINES_RUN } from './ci-run.mjs';

const run = {
  id: 1,
  head_sha: 'target',
  event: 'workflow_dispatch',
  status: 'completed',
  conclusion: 'success',
};

test('the release commit needs a completed full (dispatch) run whose gate and required jobs pass, even if an advisory job fails (#8814)', () => {
  const gate = {
    id: 1,
    name: 'ci-gate',
    status: 'completed',
    conclusion: 'success',
  };
  const checkJob = {
    id: 2,
    name: 'Check (host)',
    status: 'completed',
    conclusion: 'success',
  };
  assert.doesNotThrow(() =>
    requireCompletedRun(latestRun([run], 'target'), 'target'),
  );
  // A completed dispatch run whose overall conclusion is failure because of an
  // advisory job outside ci-gate (such as Coverage trend) is still admitted
  // when ci-gate and all required jobs pass.
  const failedRun = {
    ...run,
    conclusion: 'failure',
    html_url: 'https://x/runs/1',
  };
  assert.doesNotThrow(() =>
    requireAdmittedRun(
      failedRun,
      [
        gate,
        checkJob,
        {
          id: 3,
          name: 'Coverage trend',
          status: 'completed',
          conclusion: 'failure',
        },
      ],
      {
        sha: 'target',
        workflow: 'ci.yml',
        gate: 'ci-gate',
        requiredJobs: ['Check (host)'],
      },
    ),
  );
  for (const runs of [
    [],
    [{ ...run, head_sha: 'old' }],
    // Push runs test only what the push changed; pull request runs are not
    // the release commit.
    [{ ...run, event: 'push' }],
    [{ ...run, event: 'pull_request' }],
    [run, { ...run, id: 2, status: 'in_progress', conclusion: null }],
    // One that took new screenshot baselines compared no picture.
    [{ ...run, display_title: NEW_BASELINES_RUN }],
  ])
    assert.throws(() =>
      requireCompletedRun(latestRun(runs, 'target'), 'target'),
    );
  // Newer push, pull request or new-baselines runs for the same commit do not shadow it.
  assert.equal(
    latestRun(
      [
        run,
        { ...run, id: 2, event: 'pull_request', conclusion: 'failure' },
        { ...run, id: 3, event: 'push', conclusion: 'failure' },
        { ...run, id: 4, display_title: NEW_BASELINES_RUN },
      ],
      'target',
    ),
    run,
  );
  // ci.yml names that run so, and no other.
  const ci = readFileSync(
    new URL('../workflows/ci.yml', import.meta.url),
    'utf8',
  );
  assert.ok(
    ci.includes(
      `\nrun-name: \${{ github.event_name == 'workflow_dispatch' && inputs.update-screenshots && '${NEW_BASELINES_RUN}' || '' }}\n`,
    ),
  );
  // Its other inputs, were there any, would need a name too.
  assert.deepEqual(
    [
      .../\n {2}workflow_dispatch:\n {4}inputs:\n((?: {6}.*\n)+)/
        .exec(ci)[1]
        .matchAll(/^ {6}([\w-]+):$/gm),
    ].map(([, name]) => name),
    ['update-screenshots'],
  );
  // A failed gate or failed required job still rejects the run and names it.
  assert.throws(
    () =>
      requireAdmittedRun(
        failedRun,
        [{ ...gate, conclusion: 'failure' }, checkJob],
        {
          sha: 'target',
          workflow: 'ci.yml',
          gate: 'ci-gate',
          requiredJobs: ['Check (host)'],
        },
      ),
    /ci-gate: must pass in that run \(run https:\/\/x\/runs\/1; re-run its failed jobs/,
  );
  assert.throws(
    () =>
      requireAdmittedRun(
        { ...run, conclusion: 'cancelled', html_url: 'https://x/runs/2' },
        [gate, { ...checkJob, conclusion: 'cancelled' }],
        {
          sha: 'target',
          workflow: 'ci.yml',
          gate: 'ci-gate',
          requiredJobs: ['Check (host)'],
        },
      ),
    /Check \(host\): must pass in that run \(run https:\/\/x\/runs\/2; re-run its failed jobs/,
  );
  // In ci.yml, coverage-trend is the only job outside ci-gate.needs.
  const ciJobs = workflowJobs('ci.yml');
  const gateNeeds = new Set(ciJobs['ci-gate'].needs);
  assert.deepEqual(
    Object.keys(ciJobs).filter(
      name => name !== 'ci-gate' && !gateNeeds.has(name),
    ),
    ['coverage-trend'],
  );
});

test("ci.yml's gate is required", () => {
  assert.deepEqual(REQUIRED, [{ workflow: 'ci.yml', gate: 'ci-gate' }]);
});

test('each gate must have passed in its run', () => {
  const gate = {
    id: 1,
    name: 'ci-gate',
    status: 'completed',
    conclusion: 'success',
  };
  assert.doesNotThrow(() =>
    requireSuccessfulJob([{ ...gate, id: 0, name: 'Quality' }, gate]),
  );
  assert.doesNotThrow(() =>
    requireSuccessfulJob([{ ...gate, name: 'Check' }], 'Check'),
  );
  for (const jobs of [
    [],
    [{ ...gate, name: 'Quality' }],
    [{ ...gate, conclusion: 'failure' }],
    [{ ...gate, conclusion: 'skipped' }],
    [gate, { ...gate, id: 2, status: 'in_progress' }],
  ])
    assert.throws(() => requireSuccessfulJob(jobs));
  assert.throws(() => requireSuccessfulJob([gate], 'Check'));
});

test("the release's tests are ci.yml's JVM jobs: every check and integration shard on JDK 25 and 21", () => {
  const workflow = readFileSync(join(ROOT, '.github/workflows/ci.yml'), 'utf8');
  const names = jvmTestJobs(workflow);
  assert.deepEqual(TEST_JDKS, ['25', '21']);
  for (const name of [
    'Check (host)',
    'Check (rest) / JDK 21',
    'Integration Test (eshop)',
    'Integration Test (mongo-postgres) / JDK 21',
  ])
    assert.ok(names.includes(name), `${name} is not required`);
  // Every shard of each matrix, on each JDK, once.
  assert.equal(new Set(names).size, names.length);
  assert.equal(
    names.filter(name => name.startsWith('Check (')).length % TEST_JDKS.length,
    0,
  );
  // The names admission derives are the ones ci.yml gives its jobs, and a
  // full (workflow_dispatch) run runs both JDKs.
  for (const job of ['Check', 'Integration Test'])
    assert.ok(
      workflow.includes(
        `    name: ${job} (\${{ matrix.shard }})\${{ matrix.java != '25' && format(' / JDK {0}', matrix.java) || '' }}`,
      ),
      `ci.yml's ${job} job is not named as jvmTestJobs expects`,
    );
  assert.equal(
    workflow.split(
      `java: \${{ fromJSON(github.event_name == 'workflow_dispatch' && '["25", "21"]' || '["25"]') }}`,
    ).length - 1,
    2,
  );
});

test('a JVM test job a run skipped, or failed, fails admission whatever ci-gate says', () => {
  const workflow = readFileSync(join(ROOT, '.github/workflows/ci.yml'), 'utf8');
  const passed = jvmTestJobs(workflow).map((name, id) => ({
    id,
    name,
    status: 'completed',
    conclusion: 'success',
  }));
  for (const job of passed)
    assert.doesNotThrow(() => requireSuccessfulJob(passed, job.name));
  for (const conclusion of ['skipped', 'failure', 'cancelled']) {
    const jobs = passed.map(job =>
      job.name === 'Integration Test (eshop) / JDK 21'
        ? { ...job, conclusion }
        : job,
    );
    assert.throws(
      () =>
        jvmTestJobs(workflow).forEach(name => requireSuccessfulJob(jobs, name)),
      /Integration Test \(eshop\) \/ JDK 21: must pass in that run/,
    );
  }
  assert.throws(
    () =>
      jvmTestJobs(workflow).forEach(name =>
        requireSuccessfulJob(
          passed.filter(job => job.name !== 'Check (apps)'),
          name,
        ),
      ),
    /Check \(apps\): must pass/,
  );
  // The script requires them of ci.yml's run, read from the release commit.
  const script = readFileSync(
    join(ROOT, '.github/scripts/release-admission.mjs'),
    'utf8',
  );
  assert.match(
    script,
    /jvmTestJobs\(\s*readFileSync\('\.github\/workflows\/ci\.yml'/,
  );
});

test('a release commit comes from main or a release-x.y branch', () => {
  for (const branches of [
    ['origin/main'],
    ['origin/feature', 'origin/release-9.1'],
    ['  origin/main'],
  ])
    assert.doesNotThrow(() => requireReleaseBranch(branches, 'target'));
  for (const branches of [
    [],
    ['origin/feature'],
    ['origin/main-copy'],
    ['origin/release-9'],
    ['fork/main'],
  ])
    assert.throws(
      () => requireReleaseBranch(branches, 'target'),
      /target is on neither main nor a release-x.y branch/,
    );
});

test('a development line other than main is no release branch', () => {
  // The 10.x pre-releases came from v10 until it became main; 9.x releases
  // from v9, with its own copy of this script.
  for (const branches of [['origin/v10'], ['origin/v9'], ['origin/v11']])
    assert.throws(
      () => requireReleaseBranch(branches, 'target'),
      /target is on neither main nor a release-x.y branch/,
    );
});

test('breaking commits are marked with ! or a BREAKING CHANGE footer', () => {
  for (const message of [
    'refactor!: unify storage batching and harden shutdown (#3248)',
    'feat(query)!: drop RAW',
    'fix: x\n\nBREAKING CHANGE: the default limit is 0',
    'fix: x\n\nBREAKING-CHANGE: renamed',
  ])
    assert.ok(isBreaking(message), message);
  for (const message of [
    'feat(query): add filters',
    'fix(deps) Update typescript-eslint to ^8.70.1 (#3279)',
    'Merge fetcher history of the Wow TypeScript packages',
    'docs: explain feat!: in prose',
    'feat: x\n\n* refactor!: a squashed sub-commit',
    'feat: x\n\nMentions BREAKING CHANGE: mid-line',
    'BREAKING CHANGE: in the subject only',
  ])
    assert.ok(!isBreaking(message), message);
});

test('the previous release is the highest x.y.z tag below the version', () => {
  const tags = [
    'v9.1.3',
    'v9.1.5',
    'vv5.22.3',
    'v9.2.0',
    'v9.1.6-rc.1',
    'v8.11.5',
    '9.1.4',
  ];
  assert.equal(previousReleaseTag(tags, '9.1.6'), 'v9.1.5');
  assert.equal(previousReleaseTag(tags, '9.2.0'), 'v9.1.5');
  assert.equal(previousReleaseTag(tags, '9.1.5'), 'v9.1.3');
  assert.equal(previousReleaseTag(tags, '9.2.1'), 'v9.2.0');
  assert.equal(previousReleaseTag(['vv5.22.3'], '9.1.6'), undefined);
});

test('a breaking commit forces an x.Y.0 release', () => {
  const plain = { sha: 'a'.repeat(40), message: 'fix(query): x' };
  const breaking = { sha: 'b'.repeat(40), message: 'refactor!: y (#3248)' };
  assert.deepEqual(requireBreakingChangesInMinor('9.1.6', [plain]), []);
  assert.deepEqual(requireBreakingChangesInMinor('9.2.0', [plain, breaking]), [
    breaking,
  ]);
  assert.doesNotThrow(() =>
    requireBreakingChangesInMinor('10.0.0', [breaking]),
  );
  assert.throws(
    () => requireBreakingChangesInMinor('9.1.6', [plain, breaking]),
    /ship only in x\.Y\.0; bump to 9\.2\.0:\n {2}bbbbbbbbb refactor!: y \(#3248\)/,
  );
});

test('a pull request labelled breaking-change is breaking whatever its title says', () => {
  const unmarked = {
    sha: 'c'.repeat(40),
    message: 'fix(webflux): take the space only for a spaced aggregate (#3791)',
  };
  const other = { sha: 'd'.repeat(40), message: 'docs: x (#3792)' };
  const labelled = new Set([3791]);
  assert.equal(pullRequestOf(unmarked.message), 3791);
  assert.equal(pullRequestOf('fix: no pull request'), undefined);
  assert.equal(pullRequestOf('fix: (#1) in the middle (#2)\n\nbody (#3)'), 2);
  assert.equal(isBreakingCommit(unmarked), false);
  assert.equal(isBreakingCommit(unmarked, labelled), true);
  assert.equal(isBreakingCommit(other, labelled), false);
  assert.deepEqual(
    requireBreakingChangesInMinor('9.2.0', [unmarked, other], labelled),
    [unmarked],
  );
  assert.throws(
    () => requireBreakingChangesInMinor('9.2.1', [unmarked, other], labelled),
    /bump to 9\.3\.0:\n {2}ccccccccc fix\(webflux\)/,
  );
});

test('an x.Y.0 release names every breaking pull request in its notes', () => {
  const marked = {
    sha: 'a'.repeat(40),
    message: 'refactor(query)!: x (#3502)',
  };
  const labelled = { sha: 'b'.repeat(40), message: 'fix(webflux): y (#3791)' };
  const direct = { sha: 'c'.repeat(40), message: 'fix!: pushed directly' };
  const notes = `## Breaking\n\n- cursor tokens (#3502)\n\n### Server behaviour\n\n- spaced (#3791, #35020)\n`;
  assert.deepEqual(missingFromNotes([marked, labelled], notes), []);
  // #3502 must not be found inside #35020, nor a PR inside a longer number.
  assert.deepEqual(missingFromNotes([marked], 'only #35020'), [marked]);
  assert.deepEqual(missingFromNotes([direct], notes), [direct]);
  assert.deepEqual(missingFromNotes([direct], 'ccccccccc fixed'), []);
  // The release page does not show an HTML comment, so it names nothing.
  assert.deepEqual(
    missingFromNotes([marked], '<!-- from #3502 -->\n## Breaking\n'),
    [marked],
  );
  assert.deepEqual(missingFromNotes([marked], '<!-- open #3502'), [marked]);
  assert.deepEqual(
    missingFromNotes([marked], '<!-- x -->\n- tokens (#3502)'),
    [],
  );
  assert.doesNotThrow(() =>
    requireBreakingChangesInNotes('9.2.0', [marked, labelled], notes),
  );
  assert.doesNotThrow(() =>
    requireBreakingChangesInNotes('9.2.0', [], undefined),
  );
  assert.throws(
    () => requireBreakingChangesInNotes('9.2.0', [marked], undefined),
    /no GitHub release with notes/,
  );
  assert.throws(
    () =>
      requireBreakingChangesInNotes(
        '9.2.0',
        [marked, labelled],
        '## Breaking\n#3502',
      ),
    /do not name these breaking changes[\s\S]*bbbbbbbbb fix\(webflux\): y \(#3791\)/,
  );
});

test('admission reads the breaking-change label via the uncapped REST issues endpoint and admits GA notes from published or draft releases (#8814)', () => {
  const script = readFileSync(
    join(ROOT, '.github/scripts/release-admission.mjs'),
    'utf8',
  );
  assert.match(script, /labels=breaking-change/);
  assert.doesNotMatch(script, /search\/issues/);
  assert.match(script, /fetchReleaseNotes\(/);
  assert.match(script, /firstParent: true/);
  // package-deploy.yml grants admission contents: write so it can read draft
  // releases, and release-notes publishes the draft (--draft=false) after all
  // checks pass.
  const deployJobs = workflowJobs('package-deploy.yml');
  assert.match(deployJobs.admission.body, /^ {6}contents: write$/m);
  assert.match(
    deployJobs['release-notes'].body,
    /gh release edit "\$TAG" --draft=false "\$\{flags\[@\]\}"/,
  );
});

test('fetchReleaseNotes reads a published release directly, falls back to a draft release on 404, and rethrows other errors (#8814)', async () => {
  // Fast path: published release exists at /releases/tags/<tag>.
  let listed = false;
  assert.equal(
    await fetchReleaseNotes('Ahoo-Wang/Wow', 'v10.0.0', {
      json: async path => {
        assert.equal(path, 'repos/Ahoo-Wang/Wow/releases/tags/v10.0.0');
        return { body: '## Breaking\n- #102' };
      },
      pages: async () => {
        listed = true;
        return [];
      },
    }),
    '## Breaking\n- #102',
  );
  assert.equal(listed, false);

  // Draft release path: /releases/tags/<tag> returns 404; list endpoint finds
  // the matching draft by tag_name.
  const notFound = () => {
    const error = new Error('Command failed');
    error.stderr = 'gh: Not Found (HTTP 404)';
    throw error;
  };
  const seenPages = [];
  assert.equal(
    await fetchReleaseNotes('Ahoo-Wang/Wow', 'v10.0.0', {
      json: async () => notFound(),
      pages: async path => {
        seenPages.push(path);
        return [
          [
            { id: 10, tag_name: 'v10.0.0-rc.2', draft: false, body: 'rc' },
            { id: 11, tag_name: 'v10.0.0', draft: true, body: 'older draft' },
          ],
          [
            {
              id: 12,
              tag_name: 'v10.0.0',
              draft: true,
              body: '## Breaking\n- #102',
            },
          ],
        ];
      },
    }),
    '## Breaking\n- #102',
  );
  assert.deepEqual(seenPages, ['repos/Ahoo-Wang/Wow/releases?per_page=100']);

  // Neither published nor draft release exists for the tag -> undefined.
  assert.equal(
    await fetchReleaseNotes('Ahoo-Wang/Wow', 'v10.0.0', {
      json: async () => notFound(),
      pages: async () => [[{ id: 10, tag_name: 'v10.0.0-rc.2', draft: false }]],
    }),
    undefined,
  );

  // Non-404 error (e.g. 403/500) is not swallowed as missing.
  await assert.rejects(
    () =>
      fetchReleaseNotes('Ahoo-Wang/Wow', 'v10.0.0', {
        json: async () => {
          const error = new Error('Command failed');
          error.stderr = 'gh: Forbidden (HTTP 403)';
          throw error;
        },
        pages: async () => {
          throw new Error('must not list on 403');
        },
      }),
    /Command failed/,
  );
});

test('fetchBreakingPullRequests paginates the uncapped REST issues endpoint and keeps only merged PRs', async () => {
  const seen = [];
  const breaking = await fetchBreakingPullRequests(
    'Ahoo-Wang/Wow',
    '2026-03-14',
    {
      pages: async path => {
        seen.push(path);
        return [
          [
            // Regular issue with breaking-change label: ignored.
            { number: 100 },
            // Closed but unmerged PR: ignored.
            { number: 101, pull_request: { merged_at: null } },
            // Merged PR: included.
            {
              number: 102,
              pull_request: { merged_at: '2026-03-15T10:00:00Z' },
            },
          ],
          [
            {
              number: 103,
              pull_request: { merged_at: '2026-03-16T12:00:00Z' },
            },
          ],
        ];
      },
    },
  );
  assert.deepEqual(seen, [
    'repos/Ahoo-Wang/Wow/issues?state=closed&labels=breaking-change&since=2026-03-14T00%3A00%3A00Z&per_page=100',
  ]);
  assert.deepEqual(
    [...breaking].sort((a, b) => a - b),
    [102, 103],
  );

  // Preserves an explicit ISO-8601 timestamp without appending a second T00:00:00Z.
  const isoSeen = [];
  await fetchBreakingPullRequests('Ahoo-Wang/Wow', '2026-03-14T08:00:00Z', {
    pages: async path => {
      isoSeen.push(path);
      return [[]];
    },
  });
  assert.deepEqual(isoSeen, [
    'repos/Ahoo-Wang/Wow/issues?state=closed&labels=breaking-change&since=2026-03-14T08%3A00%3A00Z&per_page=100',
  ]);
});

test('fetchJson retries transient HTTP 5xx and stops immediately on HTTP 404', async () => {
  let attempts = 0;
  const delays = [];
  const payload = await fetchJson('repos/o/r/releases/tags/v10.0.0', {
    exec: () => {
      attempts++;
      if (attempts === 1) {
        const error = new Error('Command failed');
        error.stderr = 'gh: Bad Gateway (HTTP 502)';
        throw error;
      }
      return JSON.stringify({ body: '## Breaking\n- #102' });
    },
    sleep: async ms => {
      delays.push(ms);
    },
    log: () => {},
    baseDelayMs: 250,
  });
  assert.deepEqual(payload, { body: '## Breaking\n- #102' });
  assert.equal(attempts, 2);
  assert.deepEqual(delays, [250]);

  let notFoundAttempts = 0;
  await assert.rejects(
    () =>
      fetchJson('repos/o/r/releases/tags/v10.0.0', {
        exec: () => {
          notFoundAttempts++;
          const error = new Error('Command failed');
          error.stderr = 'gh: Not Found (HTTP 404)';
          throw error;
        },
        sleep: async () => {
          throw new Error('404 must not sleep');
        },
        log: () => {},
      }),
    /Command failed/,
  );
  assert.equal(notFoundAttempts, 1);
});

test('actions/runs/<id>/jobs uses a smaller page size to avoid GitHub 502 gateway timeouts (#8296)', () => {
  assert.equal(JOBS_PER_PAGE, 30);
  const script = readFileSync(
    join(ROOT, '.github/scripts/release-admission.mjs'),
    'utf8',
  );
  assert.match(script, /\/jobs\?per_page=\$\{JOBS_PER_PAGE\}/);
  assert.doesNotMatch(script, /\/jobs\?per_page=100/);
});

test('fetchPages retries transient HTTP 5xx with exponential backoff and stops on non-5xx or exhaustion (#8296)', async () => {
  assert.equal(
    isTransientServerError({ stderr: 'gh: Server Error (HTTP 502)' }),
    true,
  );
  assert.equal(
    isTransientServerError({
      stderr: Buffer.from('gh: Service Unavailable (HTTP 503)'),
    }),
    true,
  );
  assert.equal(
    isTransientServerError(new Error('Command failed: HTTP 504')),
    true,
  );
  assert.equal(
    isTransientServerError({ stderr: 'gh: Not Found (HTTP 404)' }),
    false,
  );
  assert.equal(
    isTransientServerError(new Error('SyntaxError: unexpected token')),
    false,
  );

  // Recovers after two transient 502s with exponential backoff.
  let attempts = 0;
  const delays = [];
  const logs = [];
  const result = await fetchPages('repos/o/r/actions/runs/1/jobs?per_page=30', {
    exec: () => {
      attempts++;
      if (attempts <= 2) {
        const error = new Error('Command failed');
        error.stderr = 'gh: Server Error (HTTP 502)';
        throw error;
      }
      return JSON.stringify([{ jobs: [{ id: 1 }] }]);
    },
    sleep: async ms => {
      delays.push(ms);
    },
    log: msg => logs.push(msg),
    maxAttempts: 4,
    baseDelayMs: 1000,
  });
  assert.deepEqual(result, [{ jobs: [{ id: 1 }] }]);
  assert.equal(attempts, 3);
  assert.deepEqual(delays, [1000, 2000]);
  assert.equal(logs.length, 2);

  // Non-5xx errors are not retried.
  let non5xxAttempts = 0;
  const non5xxDelays = [];
  await assert.rejects(
    () =>
      fetchPages('repos/o/r/actions/runs/1/jobs?per_page=30', {
        exec: () => {
          non5xxAttempts++;
          const error = new Error('Command failed');
          error.stderr = 'gh: Not Found (HTTP 404)';
          throw error;
        },
        sleep: async ms => {
          non5xxDelays.push(ms);
        },
        log: () => {},
      }),
    /Command failed/,
  );
  assert.equal(non5xxAttempts, 1);
  assert.deepEqual(non5xxDelays, []);

  // Exhausting maxAttempts rethrows the last transient 5xx error.
  let exhaustedAttempts = 0;
  const exhaustedDelays = [];
  await assert.rejects(
    () =>
      fetchPages('repos/o/r/actions/runs/1/jobs?per_page=30', {
        exec: () => {
          exhaustedAttempts++;
          const error = new Error(`attempt ${exhaustedAttempts}`);
          error.stderr = 'gh: Server Error (HTTP 502)';
          throw error;
        },
        sleep: async ms => {
          exhaustedDelays.push(ms);
        },
        log: () => {},
        maxAttempts: 4,
        baseDelayMs: 500,
      }),
    /attempt 4/,
  );
  assert.equal(exhaustedAttempts, 4);
  assert.deepEqual(exhaustedDelays, [500, 1000, 2000]);
});

test('ci.yml gates a pull request into, and a push to, every branch a release is tagged from (#9987)', () => {
  const workflow = readFileSync(join(ROOT, '.github/workflows/ci.yml'), 'utf8');
  const on = /^on:\n([\s\S]*?)^\S/m.exec(workflow)[1];
  for (const event of ['pull_request', 'push']) {
    const branches = new RegExp(`^  ${event}:\\n    branches: \\[(.*)\\]$`, 'm')
      .exec(on)?.[1]
      .split(/,\s*/)
      .map(branch => branch.replace(/^'|'$/g, ''));
    // GitHub's filter as a regular expression: `[0-9]+` as it is, `.` a dot, the whole name.
    const filters = branches.map(
      branch => new RegExp(`^${branch.replaceAll('.', '\\.')}$`),
    );
    // Admission tags main and release-x.y lines: a pull request into either is tested before its merge, and no other
    // branch runs CI on its account.
    for (const name of [
      'main',
      'release-10.0',
      'release-9.2',
      'release-notes',
      'release-10.x',
      'release-10.0.1',
      'feature/release-10.0',
    ]) {
      let admitted = true;
      try {
        requireReleaseBranch([`origin/${name}`], 'sha');
      } catch {
        admitted = false;
      }
      assert.equal(
        filters.some(filter => filter.test(name)),
        admitted,
        `${event} ${name}`,
      );
    }
  }
});

test('stable releases require non-empty, non-placeholder GitHub release notes even without a previous stable tag', () => {
  assert.throws(
    () => requireStableReleaseNotes('10.0.0', undefined),
    /stable releases require a GitHub release/,
  );
  assert.throws(
    () => requireStableReleaseNotes('10.0.0', '   \n<!-- draft -->\n'),
    /release notes are empty/,
  );
  const template = readFileSync(
    join(ROOT, '.github/release-notes/stable.md'),
    'utf8',
  );
  assert.throws(
    () => requireStableReleaseNotes('10.0.0', template),
    /placeholder section "## What is in it"/,
  );
  assert.doesNotThrow(() =>
    requireStableReleaseNotes(
      '10.0.0',
      '## Highlights\n\n- Wow 10.0.0 general availability.\n',
    ),
  );
  // Also accept when "## What is in it" has been filled in with real content.
  assert.doesNotThrow(() =>
    requireStableReleaseNotes(
      '10.0.0',
      '## Where it is\n\n...\n\n## What is in it\n\n- Event sourcing kernel\n',
    ),
  );
});
