/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import {
  cpSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  realpathSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { after, test } from 'node:test';
import { patrol } from './patrol.mjs';
import { ROOT } from './project-version.mjs';
import { PUBLISHED } from './publish-npm.mjs';
import { workflowJobs } from './test-support/workflow-jobs.mjs';
import {
  admit,
  checksWanted,
  fetchBreakingPullRequests,
  fetchJson,
  fetchOpenSecurityAdvisories,
  fetchPages,
  fetchReleaseNotes,
  fetchSecurityAdvisoriesForState,
  isAnswered,
  isBreaking,
  isBreakingCommit,
  isTransientServerError,
  JOBS_PER_PAGE,
  jvmTestJobs,
  LONG_RUNS,
  longRunsFor,
  NIGHTLY_ACTOR,
  nightlyRuns,
  PATROL,
  readExceptions,
  releaseKind,
  SECURITY_ADVISORY_STATES,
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
  requireNightly,
  requireNoOpenSecurityAdvisories,
  requirePatrol,
  requirePrivateAdvisoryAccess,
  requirePublishedPackages,
  requireReleaseBranch,
  requireStableReleaseNotes,
  requireSuccessfulJob,
  WAIT_MINUTES,
} from './release-admission.mjs';
import { NEW_BASELINES_RUN, OWN_INPUTS_RUN } from './ci-run.mjs';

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
    // One that took new screenshot baselines compared no picture, and one with
    // inputs of its own may have left a case out.
    [{ ...run, display_title: NEW_BASELINES_RUN }],
    [{ ...run, display_title: OWN_INPUTS_RUN }],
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
  // In ci.yml, only the informational Codecov jobs (`coverage`, `coverage-trend`) sit outside ci-gate.needs;
  // `patch-coverage` and `check-runtime-springdoc` gate merges inside `ci-gate.needs`.
  const ciJobs = workflowJobs('ci.yml');
  const gateNeeds = new Set(ciJobs['ci-gate'].needs);
  assert.ok(gateNeeds.has('patch-coverage'));
  assert.ok(gateNeeds.has('check-runtime-springdoc'));
  assert.deepEqual(
    Object.keys(ciJobs).filter(
      name => name !== 'ci-gate' && !gateNeeds.has(name),
    ),
    ['coverage', 'coverage-trend'],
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

test("the release's tests are ci.yml's JVM jobs: every check and integration shard on JDK 25 and 21 plus Check (runtime-springdoc)", () => {
  const workflow = readFileSync(join(ROOT, '.github/workflows/ci.yml'), 'utf8');
  const names = jvmTestJobs(workflow);
  assert.deepEqual(TEST_JDKS, ['25', '21']);
  for (const name of [
    'Check (host)',
    'Check (rest) / JDK 21',
    'Check (runtime-springdoc)',
    'Integration Test (eshop)',
    'Integration Test (mongo-postgres) / JDK 21',
  ])
    assert.ok(names.includes(name), `${name} is not required`);
  // Every shard of each matrix, on each JDK, once, plus the JDK 25 parallel runtime springdoc job.
  assert.equal(new Set(names).size, names.length);
  assert.equal(
    names.filter(
      name =>
        name.startsWith('Check (') && name !== 'Check (runtime-springdoc)',
    ).length % TEST_JDKS.length,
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
  assert.ok(
    workflow.includes('    name: Check (runtime-springdoc)\n'),
    "ci.yml's check-runtime-springdoc job is not named as jvmTestJobs expects",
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
  for (const target of [
    'Integration Test (eshop) / JDK 21',
    'Check (runtime-springdoc)',
  ]) {
    const escaped = target.replace(/[()/]/g, '\\$&');
    for (const conclusion of ['skipped', 'failure', 'cancelled']) {
      const jobs = passed.map(job =>
        job.name === target ? { ...job, conclusion } : job,
      );
      assert.throws(
        () =>
          jvmTestJobs(workflow).forEach(name =>
            requireSuccessfulJob(jobs, name),
          ),
        new RegExp(`${escaped}: must pass in that run`),
      );
    }
    assert.throws(
      () =>
        jvmTestJobs(workflow).forEach(name =>
          requireSuccessfulJob(
            passed.filter(job => job.name !== target),
            name,
          ),
        ),
      new RegExp(`${escaped}: must pass`),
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
    // 9.x releases from v9, with its own copy of this script.
    ['origin/v9'],
  ])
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
    /do not name these breaking changes[\s\S]*aaaaaaaaa refactor/,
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

test('admission may read a draft release, and release-notes publishes it once all checks pass (#8814)', () => {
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

test('stable releases require non-empty, non-placeholder GitHub release notes', () => {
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

const repositoryFile = path => readFileSync(join(ROOT, path), 'utf8');

test('stable release notes hold nothing their template leaves to be filled in', () => {
  const template = repositoryFile('typescript/RELEASE_NOTES_TEMPLATE.md');
  assert.throws(
    () => requireStableReleaseNotes('10.0.0', template),
    /still contain \d+ placeholder\(s\) of typescript\/RELEASE_NOTES_TEMPLATE\.md: <what a user can do now, in one sentence>, <page>, /,
  );

  // Each placeholder of the template, and the template with all of them filled
  // in: the innermost first, since one may hold another.
  const placeholders = new Set();
  let filled = template.replace(/<!--[\s\S]*?-->/g, '');
  while (/<[^<>]+>/.test(filled))
    filled = filled.replace(/<[^<>]+>/g, placeholder => {
      placeholders.add(placeholder);
      return 'a real text';
    });
  for (const known of ['<version>', '<package>', '<PR>', '<#PR, #PR, …>'])
    assert.ok(placeholders.has(known), known);
  assert.doesNotThrow(() => requireStableReleaseNotes('10.0.0', filled));
  for (const placeholder of placeholders)
    assert.throws(
      () => requireStableReleaseNotes('10.0.0', `${filled}\n- ${placeholder}`),
      error => error.message.includes(`: ${placeholder}; fill in or delete`),
      placeholder,
    );

  // One whose hint was edited, and one inside a link, are left over as well.
  for (const [left, named] of [
    ['**Migrate:** <step, or a script>.', '<step, or a script>'],
    [
      'https://github.com/Ahoo-Wang/Wow/compare/v<previous>...v10.0.0',
      '<previous>',
    ],
    ['Install a `~<major>.<minor>` range', '<major>, <minor>'],
    // One that names a type, or holds another placeholder, is left over whole.
    [
      '**Affects:** <who: users of List<String>>.',
      '<who: users of List<String>>',
    ],
    [
      '**Affects:** <who: users of Map<String, List<PR>> before <version>>.',
      '<who: users of Map<String, List<PR>> before <version>>',
    ],
    // One whose types nest deeper than that, or that does not end, by its beginning.
    ['**Affects:** <who: users of List<List<List<String>>>>.', '<who'],
    ['**Affects:** <who: users of X', '<who'],
    ['1. <step', '<step'],
    // No type's parameter: nothing it could be of stands right before it.
    ['- A fix (#<PR>)', '<PR>'],
    ['- A fix (<PR>), List <PR>', '<PR>'],
  ])
    assert.throws(
      () => requireStableReleaseNotes('10.0.0', `## Highlights\n\n${left}\n`),
      error => error.message.includes(`: ${named}; fill in or delete`),
      left,
    );

  // What a page shows in angle brackets otherwise is the notes' own.
  for (const own of [
    '`List<String>`, `Map<K, V>`, `Page<Step>` and `Optional<Change>` (#123)',
    '`List<PR>`, `Page2<PR>`, `Of_<PR>` and `Map<String, List<PR>>`',
    '`List<List<List<String>>>`, `Set<whatever>` and `Map<steps, whoever>`',
    '`Promise<void>` and `Record<string, unknown>`',
    '<https://wow.ahoo.me/typescript/compatibility#version-ranges>',
    '<details><summary>Steps</summary><a href="https://wow.ahoo.me">docs</a><br></details>',
    '`helm install <release> oci://ghcr.io/ahoo-wang/wow-service`',
    'a < b, c > d, `x -> y`',
    '<!-- v<previous>...v<version> -->',
  ])
    assert.doesNotThrow(
      () => requireStableReleaseNotes('10.0.0', `${filled}\n- ${own}\n`),
      own,
    );
});

const DAY = 24 * 3_600_000;
const NOW = Date.parse('2027-03-01T12:00:00Z');
const daysAgo = days => new Date(NOW - days * DAY).toISOString();
const FOUR = Object.keys(LONG_RUNS);

test('what a version is decides which rules bind it', () => {
  for (const [version, kind] of [
    ['10.0.0', 'x.Y.0'],
    ['10.1.0', 'x.Y.0'],
    ['10.12.30', 'patch'],
    ['10.1.0-alpha.1', 'pre-release'],
    ['10.1.0-beta.2', 'pre-release'],
    ['10.1.0-rc.32', 'candidate'],
    // npm's `next` takes these as it takes an -rc.n.
    ['10.1.0-rc1', 'candidate'],
    ['10.1.0-RC.1', 'candidate'],
    ['10.1.0-beta', 'candidate'],
  ])
    assert.equal(releaseKind(version), kind, version);
  assert.throws(() => releaseKind('10.1'), /not a version: 10\.1/);
});

test('an exception holds until the version it ends with, and excuses the issues its heading names', () => {
  for (const [heading, version, ended, issues = []] of [
    ['## 1. x #12（到 10.1.0）', '10.0.0', false, [12]],
    ['## 1. x (#12)（到 10.1.0）', '10.0.0', false, [12]],
    ['## 1. x #12 #13（到 10.1.0）', '10.1.0', true, [12, 13]],
    ['## 1. x（到 10.1.0）', '10.2.0', true],
    ['## 1. x（到 10.10.0）', '10.2.0', false],
    // One that ends with an event is for a reader.
    ['## 1. x（到它转为正式能力为止）', '10.2.0', false],
    ['## 3. x (#12)（到它转为正式能力为止）', '10.2.0', false, [12]],
    // What does not say when it ends has ended.
    ['## 1. x', '10.0.0', true],
    ['## 1. x（到 10.1）', '10.0.0', true],
  ])
    assert.deepEqual(
      readExceptions(`# E\n\n${heading}\n\nsee #99\n`, version),
      [{ number: /^\d+/.exec(heading.slice(3))[0], issues, ended }],
      `${heading} ${version}`,
    );
  // The file as it is can be read at 10.0.0 and every exception names a tracking issue in its heading.
  const exceptionsText = repositoryFile('documentation/designs/exceptions.md');
  const real = readExceptions(exceptionsText, '10.0.0');
  const headingCount = (exceptionsText.match(/^## /gm) ?? []).length;
  assert.equal(real.length, headingCount);
  // A resolved exception is deleted, and the others keep the numbers by which the principles name them.
  const numbers = real.map(({ number }) => Number(number));
  for (const [at, number] of numbers.entries())
    assert.ok(
      Number.isInteger(number) && number > (numbers[at - 1] ?? 0),
      `exception ${real[at].number} is not a number above the one before it`,
    );
  for (const { number, issues, ended } of real) {
    assert.ok(
      issues.length > 0,
      `exception ${number} names no issue in its heading`,
    );
    assert.ok(!ended, `exception ${number} has ended by 10.0.0`);
  }
});

test('the checks marked ▲ are wanted by 10.0.0, the others by 10.1.0', () => {
  const text = '- **缺**：待建。标 ▲ 的先补。\n- a。缺▲ b。\n- c。缺 d。\n';
  assert.equal(checksWanted(text, '10.0.0'), 1);
  assert.equal(checksWanted(text, '10.1.0'), 2);
  assert.equal(checksWanted('- **缺**：待建。', '10.1.0'), 0);
});

test('the principles name a test for every article of the constitution', () => {
  const articles = [
    ...repositoryFile('documentation/designs/constitution.md').matchAll(
      /^\*\*(第.+?条\u3000)/gm,
    ),
  ].map(([, article]) => article);
  assert.ok(articles.length >= 10);
  const sections = repositoryFile('documentation/designs/principles.md').split(
    /^## /m,
  );
  for (const article of articles)
    assert.match(
      sections.find(section => section.startsWith(article)) ?? '',
      /守 `[^`\n]+`/,
      `name a test (守) in principles.md for ${article}`,
    );
});

/** An issue closed as completed. */
const record = (days, extra) => ({
  title: 'x',
  state_reason: 'completed',
  closed_at: daysAgo(days),
  ...extra,
});

const ANSWERED = PATROL.questions.map(q => `## ${q}\n\nYes.\n`).join('\n');
const patrolled = (days, extra) =>
  record(days, {
    title: 'Patrol since x',
    body: ANSWERED,
    created_at: daysAgo(days),
    ...extra,
  });

test('the patrol refuses a week after 7 days and 100 merged fixes, whichever came last, or after 28 days', () => {
  const merged = (count, days, subject = 'fix(runtime): x (#1)') =>
    Array.from({ length: count }, () => ({ date: daysAgo(days), subject }));
  for (const [name, patrols, commits, overdue] of [
    ['closed 13 days ago', [patrolled(13)], merged(500, 12), false],
    ['closed 14 days ago', [patrolled(14)], merged(500, 13), true],
    [
      'the newest counts',
      [patrolled(3), patrolled(40)],
      merged(500, 39),
      false,
    ],
    ['99 fixes', [patrolled(34)], merged(99, 33), false],
    ['no fix at all, for 35 days', [patrolled(35)], [], true],
    [
      'the 100th merged 6 days ago',
      [patrolled(34)],
      [...merged(1, 6), ...merged(99, 33)],
      false,
    ],
    [
      'one that left a question open is no patrol',
      [
        patrolled(2, { body: `${ANSWERED}\n${PATROL.unanswered}` }),
        patrolled(20),
      ],
      merged(500, 19),
      true,
    ],
    [
      'nor is one whose marks were only taken out',
      [
        patrolled(2, {
          body: openedPatrol().replaceAll(PATROL.unanswered, ''),
        }),
        patrolled(20),
      ],
      merged(500, 19),
      true,
    ],
    [
      'nor when what stands under each question was wrapped besides',
      [
        patrolled(2, {
          body: openedPatrol()
            .replaceAll(PATROL.unanswered, '')
            .replace(/^(?!## ).+$/gm, line => line.replaceAll(' ', '\n')),
        }),
        patrolled(20),
      ],
      merged(500, 19),
      true,
    ],
    [
      'nor when each line of it was quoted, wrapped or with its marks',
      [
        patrolled(2, {
          body: openedPatrol()
            .replaceAll(PATROL.unanswered, '')
            .replace(/^(?!## ).+$/gm, line => line.replaceAll(' ', '\n'))
            .replace(/^(?!## )(?=.)/gm, '> '),
        }),
        patrolled(2, {
          body: openedPatrol().replace(/^(?!## )(?=.)/gm, '> '),
        }),
        patrolled(20),
      ],
      merged(500, 19),
      true,
    ],
    [
      'only fixes count, and no update of a dependency',
      [patrolled(34)],
      [
        ...merged(300, 31, 'refactor(fix): x'),
        ...merged(300, 32, 'fix(deps): update spring'),
        ...merged(99, 33, 'fix(runtime)!: x'),
      ],
      false,
    ],
    [
      'nor is an empty one, or another issue with its label',
      [
        patrolled(2, { body: null }),
        patrolled(2, { title: 'Rule: x' }),
        patrolled(20),
      ],
      merged(500, 19),
      true,
    ],
    ['fixes before it do not count', [patrolled(30)], merged(500, 31), false],
    [
      'one given up is no patrol',
      [patrolled(2, { state_reason: 'not_planned' }), patrolled(20)],
      merged(500, 19),
      true,
    ],
    ['none yet: counted from the rule', [], merged(500, 60), true],
    [
      'what merged while the last one was done counts',
      [patrolled(14, { created_at: daysAgo(20) })],
      merged(100, 18),
      true,
    ],
    [
      'an answer may name the mark',
      [
        patrolled(3, {
          body: `${ANSWERED}\nNone was left \`${PATROL.unanswered}\`.`,
        }),
      ],
      merged(500, 19),
      false,
    ],
  ]) {
    const asked = () => requirePatrol(patrols, commits, NOW);
    if (overdue)
      assert.throws(asked, /the patrol is overdue by 7 days: .* Do it/, name);
    else assert.doesNotThrow(asked, name);
  }
  const start = Date.parse(PATROL.since);
  const fixes = Array(100).fill({
    date: new Date(start + 1000).toISOString(),
    subject: 'fix: x',
  });
  assert.doesNotThrow(() => requirePatrol([], fixes, start + 13.9 * DAY));
  assert.throws(() => requirePatrol([], fixes, start + 14 * DAY));
});

/** The body patrol.mjs writes for the patrol after `before`, the ones already done. */
function openedPatrol(before = []) {
  const printed = [];
  patrol({
    gh: (...args) => {
      const question = args.join(' ');
      if (question.startsWith('issue list --label'))
        return JSON.stringify(before);
      return question.includes('/runs?') ? '' : '[]';
    },
    now: NOW,
    version: '10.0.0',
    dryRun: true,
    log: line => printed.push(line),
  });
  const [title, body] = printed.at(-1).split(/\n\n(.*)/s);
  assert.ok(title.startsWith(PATROL.title), title);
  return body;
}

test('a patrol answers each question in its own words, not by taking the marks out', () => {
  const first = openedPatrol();
  const later = openedPatrol(
    [8, 9].map(number => ({
      number,
      title: 'Patrol since x',
      state: 'CLOSED',
      stateReason: 'COMPLETED',
      createdAt: daysAgo(60 - number),
      closedAt: daysAgo(59 - number),
      body: ANSWERED,
    })),
  );
  assert.match(first, /before this one \(there is none yet\): /);
  assert.match(later, /before this one #8 #9: /);

  const counts = body => isAnswered({ title: 'Patrol since x', body });
  const marks = new RegExp(`^${PATROL.unanswered}$`, 'gm');
  const { questions } = PATROL;
  const each = under =>
    questions.map((q, n) => `## ${q}\n\n${under(n)}\n`).join('\n');
  for (const opened of [first, later]) {
    const guidance = questions.map(
      question =>
        opened
          .split(`## ${question}\n\n`)[1]
          .split(`\n\n${PATROL.unanswered}`)[0],
    );
    // Broken into lines short enough for each to be broken, and into a word a line.
    const wrapped = guidance.map(text =>
      text.replace(/(.{1,30})(?: |$)/g, '$1\n').trimEnd(),
    );
    const apart = guidance.map(text => text.replaceAll(' ', '\r\n  '));
    const quoted = wrapped.map(text => text.replace(/^/gm, '> '));
    assert.ok(wrapped.every(text => text.includes('\n')));
    let mark = 0;
    for (const [what, body, answered] of [
      ['its guidance alone, wrapped', each(n => wrapped[n]), false],
      ['its guidance alone, a word a line', each(n => apart[n]), false],
      ['its guidance alone, quoted', each(n => `> ${guidance[n]}`), false],
      [
        'its guidance alone, wrapped and each line quoted',
        each(n => quoted[n]),
        false,
      ],
      [
        'as it was opened, each line but the headings quoted',
        opened.replace(/^(?!## )(?=.)/gm, '> '),
        false,
      ],
      ['its marks alone, quoted', each(() => `> ${PATROL.unanswered}`), false],
      [
        'every answer under its guidance, wrapped and each line quoted',
        each(n => `${quoted[n]}\n\nYes.`),
        true,
      ],
      ['every answer an emoji', each(n => `${quoted[n]}\n\n👍`), true],
      [
        'its guidance in two paragraphs',
        each(n => guidance[n].replace(' ', '\n\n')),
        false,
      ],
      [
        'its guidance wrapped as it was opened, every mark taken out',
        guidance
          .reduce(
            (text, line, n) => text.replace(line, () => wrapped[n]),
            opened,
          )
          .replace(marks, ''),
        false,
      ],
      [
        'every answer under its guidance, wrapped',
        each(n => `${wrapped[n]}\n\nYes.`),
        true,
      ],
      [
        'every answer in the last line of its guidance, wrapped',
        each(n => `${wrapped[n]} Yes.`),
        true,
      ],
      ['as it was opened', opened, false],
      ['every mark taken out', opened.replace(marks, ''), false],
      ['its guidance alone', each(n => guidance[n]), false],
      ['every answer under its guidance', opened.replace(marks, 'Yes.'), true],
      ['every answer alone', each(() => 'Yes.'), true],
      [
        'with the line ends of the web editor',
        opened.replace(marks, 'Yes.').replaceAll('\n', '\r\n'),
        true,
      ],
      [
        'one mark left',
        opened.replace(marks, m => (mark++ ? 'Yes.' : m)),
        false,
      ],
      [
        'an answer that names the mark',
        each(() => `None was \`${PATROL.unanswered}\`.`),
        true,
      ],
      ...questions.flatMap((question, blank) => {
        const but = other => each(n => (n === blank ? other : 'Yes.'));
        return [
          [`nothing under "${question}"`, but(''), false],
          [`a comment under "${question}"`, but('<!-- Yes. -->'), false],
          [`an empty list under "${question}"`, but('- \n\n---'), false],
          [`the guidance under "${question}"`, but(guidance[blank]), false],
          [
            `the guidance wrapped under "${question}"`,
            but(wrapped[blank]),
            false,
          ],
          [
            `an answer after the guidance of "${question}"`,
            but(`${guidance[blank]}\n\nNo.`),
            true,
          ],
          [`a list under "${question}"`, but('### Found\n\n- #12'), true],
          [
            `no heading "${question}"`,
            but('Yes.').replace(`## ${question}`, question),
            false,
          ],
          [
            `more in the heading "${question}"`,
            but('Yes.').replace(`## ${question}`, `## ${question} (later)`),
            false,
          ],
        ];
      }),
    ])
      assert.equal(counts(body), answered, what);
  }
});

test('the nightly refuses when a commit of main has waited two days for one to finish', () => {
  const commits = [1.5, 3, 9].map(days => ({
    sha: `${days}`,
    date: daysAgo(days),
  }));
  const ran = (days, conclusion = 'failure') => ({
    head_sha: `${days}`,
    conclusion,
    created_at: daysAgo(days),
  });
  for (const [name, runs, stale] of [
    ['on the head', [ran(1.5)], false],
    ['one commit of 1.5 days waits', [ran(3)], false],
    ['one of 3 days waits', [ran(9)], true],
    ['a cancelled one has not finished', [ran(3, 'cancelled'), ran(9)], true],
    ['on no commit of main', [ran(5)], true],
    ['none', [], true],
  ]) {
    const asked = () => requireNightly(runs, commits, NOW);
    if (stale) assert.throws(asked, /no nightly run .* nightly\.yml/, name);
    else assert.doesNotThrow(asked, name);
  }
  // main stood still: the run of nine days ago is on its head.
  requireNightly([ran(9)], commits.slice(2), NOW);
});

test('nightlyRuns filters completed workflow_dispatch runs client-side to github-actions[bot]', () => {
  const botRun = {
    head_sha: 'a',
    conclusion: 'success',
    actor: { login: NIGHTLY_ACTOR },
  };
  const humanRun = {
    head_sha: 'b',
    conclusion: 'success',
    actor: { login: 'Ahoo-Wang' },
  };
  const spoofRun = {
    head_sha: 'c',
    conclusion: 'success',
    actor: { login: `${NIGHTLY_ACTOR}-extra` },
  };
  const missingActor = { head_sha: 'd', conclusion: 'success' };
  const nullActor = { head_sha: 'e', conclusion: 'success', actor: null };
  assert.deepEqual(
    nightlyRuns([humanRun, botRun, spoofRun, missingActor, nullActor, null]),
    [botRun],
  );
});

test('a long run is one with the default inputs: any other says so in its name, and no job of it is skipped', () => {
  for (const workflow of FOUR) {
    const text = repositoryFile(`.github/workflows/${workflow}`);
    for (const { body } of Object.values(workflowJobs(workflow)))
      assert.deepEqual(
        (body.match(/^ {4}(?:if|continue-on-error): .*$/gm) ?? []).filter(
          line => line !== "    if: github.repository == 'Ahoo-Wang/Wow'",
        ),
        [],
        `${workflow}: a run that skips a job, or lets it fail, ends green`,
      );
    const declared = /\n {4}inputs:\n((?: {6}.*\n)+)/.exec(text)?.[1] ?? '';
    const names = declared.match(/^ {6}[\w-]+(?=:$)/gm) ?? [];
    const defaults = Object.fromEntries(
      [
        ...declared.matchAll(
          /^ {6}([\w-]+):\n(?: {8}(?!default:).*\n)* {8}default: '?([^'\n]*)'?$/gm,
        ),
      ].map(([, name, value]) => [name, value]),
    );
    assert.equal(Object.keys(defaults).length, names.length, workflow);
    // GitHub's `||`, `&&` and `!=` answer for texts as JavaScript's do.
    const runName = /^run-name: \$\{\{ (.*) \}\}$/m.exec(text)?.[1] ?? "''";
    const nameOf = new Function(
      'inputs',
      `return ${runName.replace(/inputs\.([\w-]+)/g, "inputs['$1']")}`,
    );
    assert.equal(nameOf(defaults), '', `${workflow}: the defaults`);
    for (const name of Object.keys(defaults))
      assert.equal(
        nameOf({ ...defaults, [name]: 'other' }),
        OWN_INPUTS_RUN,
        `${workflow}: ${name}`,
      );
  }
});

test('a patch needs the long runs that run what it changed', () => {
  const [soak, mongo, ga, migration] = FOUR;
  for (const [path, runs] of [
    ['core/kernel/src/main/kotlin/X.kt', FOUR],
    ['gradle/libs.versions.toml', FOUR],
    ['build.gradle.kts', FOUR],
    ['examples/eshop/ordering/src/main/kotlin/X.kt', [soak, ga]],
    ['test/mongo-cluster/cluster.sh', [mongo]],
    ['deploy/helm/wow-service/templates/deployment.yaml', [ga]],
    ['.github/ga-e2e/gateway/gateway.yaml', [ga]],
    ['platform/view-store/view-store-domain/src/main/X.kt', [ga, migration]],
    ['migration/migrate-data/src/main/kotlin/X.kt', [migration]],
    ['core/kernel/src/test/kotlin/XTest.kt', []],
    ['backends/mongo/src/integrationTest/kotlin/XTest.kt', []],
    ['deploy/helm/wow-service/README.md', []],
    ['typescript/wow-client/src/index.ts', []],
    ['.github/workflows/ci.yml', []],
  ])
    assert.deepEqual(longRunsFor(['documentation/x.md', path]), runs, path);
  // A module that comes in is not forgotten here.
  const modules = [
    ...repositoryFile('settings.gradle.kts').matchAll(/ = file\("([^"]+)"\)/g),
  ].map(([, directory]) => directory);
  assert.ok(modules.length > 50);
  for (const directory of modules)
    if (!/^(?:examples|test)\//.test(directory))
      assert.notDeepEqual(
        longRunsFor([`${directory}/src/main/kotlin/X.kt`]),
        [],
        directory,
      );
});

// The script starts only under its real path.
const TEMP = realpathSync(mkdtempSync(join(tmpdir(), 'admission-')));
after(() => rmSync(TEMP, { recursive: true, force: true }));

/**
 * A repository whose main holds `commits`, the oldest first: `subject`, how
 * many `days` ago, `files` (null deletes one), and the `tag` it has.
 */
function repository(commits) {
  const dir = mkdtempSync(join(TEMP, 'repository-'));
  const git = (...args) =>
    execFileSync('git', args, { cwd: dir, encoding: 'utf8', stdio: 'pipe' });
  const data = text => `data ${Buffer.byteLength(text)}\n${text}\n`;
  git('init', '--quiet', '--initial-branch=main');
  execFileSync('git', ['fast-import', '--quiet'], {
    cwd: dir,
    input: commits
      .flatMap(({ subject, days, files = {}, tag }) => [
        'commit refs/heads/main\n',
        `committer T <t@t> ${(NOW - days * DAY) / 1000} +0000\n${data(subject)}`,
        ...Object.entries(files).map(([path, text]) =>
          text === null
            ? `D ${JSON.stringify(path)}\n`
            : `M 100644 inline ${JSON.stringify(path)}\n${data(text)}`,
        ),
        tag ? `reset refs/tags/${tag}\nfrom refs/heads/main\n` : '',
      ])
      .join(''),
  });
  git('update-ref', 'refs/remotes/origin/main', 'main');
  return { dir, git, sha: git('rev-parse', 'main').trim() };
}

const repositories = {};
const VERSION_FILES = {
  'gradle.properties': 'version=10.0.0\ngroup=me.ahoo.wow\n',
  'deploy/helm/wow-service/Chart.yaml':
    'name: wow\nversion: 10.0.0\nappVersion: 10.0.0\n',
};
const EXCEPTIONS = 'documentation/designs/exceptions.md';
const PRINCIPLES = 'documentation/designs/principles.md';
const VIOLATIONS = 'issues?state=all&labels=violates-principles&per_page=100';
const PATROLS = 'issues?state=closed&labels=patrol&per_page=100';
const READ_THROUGHS = 'issues?state=closed&labels=read-through&per_page=100';
const MILESTONES = 'milestones?state=all&per_page=100';
const IN_MILESTONE = 'issues?state=open&milestone=4&per_page=100';
const BREAKING =
  'issues?state=closed&labels=breaking-change&since=2027-01-01T00%3A00%3A00Z&per_page=100';
const NIGHTLY =
  'actions/runs?branch=main&event=workflow_dispatch&status=completed&per_page=100';
const JOBS = `actions/runs/100/jobs?per_page=${JOBS_PER_PAGE}`;
const DRAFT_ADVISORIES = 'security-advisories?state=draft&per_page=100';
const TRIAGE_ADVISORIES = 'security-advisories?state=triage&per_page=100';
const CLOSED_ADVISORY_CONTROL = 'security-advisories?state=closed&per_page=1';
const ciJobs = (red, conclusion = 'failure') => ({
  jobs: [
    'ci-gate',
    ...jvmTestJobs(repositoryFile('.github/workflows/ci.yml')),
  ].map((name, id) => ({
    id,
    name,
    status: 'completed',
    conclusion: name === red ? conclusion : 'success',
  })),
});

/**
 * A release of `version` that nothing refuses, on a real repository and a
 * GitHub that answers from a table, each entry of which a test may replace, by
 * an Error too. A run ends `ends` minutes after the start, at once by default.
 */
function release(
  version,
  { commits = [], answers = {}, files = {}, ends = {}, ...options } = {},
) {
  const before = Object.assign({}, ...commits.map(commit => commit.files));
  const history = [
    {
      subject: 'feat: ten (#1)',
      days: 59,
      tag: 'v10.0.0',
      files: { ...VERSION_FILES, 'core/X.kt': 'x\n' },
    },
    ...commits,
    // The last commit of a release moves its version and nothing else.
    {
      subject: 'chore: prepare',
      days: 1,
      files: Object.fromEntries(
        Object.entries(VERSION_FILES).map(([path, text]) => [
          path,
          (before[path] ?? text).replaceAll('10.0.0', version),
        ]),
      ),
    },
  ];
  // Building one takes a tenth of a second: the same history, one repository.
  const { dir, git, sha } = (repositories[JSON.stringify(history)] ??=
    repository(history));
  let now = NOW;
  const asked = [];
  const started = [];
  const logged = [];
  const runs = [];
  const add = (workflow, extra) =>
    runs.push({
      id: workflow === 'ci.yml' ? 100 : 101 + runs.length,
      workflow,
      path: `.github/workflows/${workflow}@refs/tags/x`,
      head_sha: sha,
      event: 'workflow_dispatch',
      status: 'completed',
      conclusion: 'success',
      ...extra,
    });
  const github = {
    [`releases/tags/v${version}`]: { body: '## Breaking\n\nNone.' },
    [BREAKING]: [],
    [PATROLS]: [patrolled(3)],
    [NIGHTLY]: {
      workflow_runs: [
        {
          head_sha: sha,
          conclusion: 'failure',
          actor: { login: NIGHTLY_ACTOR },
        },
      ],
    },
    [READ_THROUGHS]: [record(3, { title: `Read-through: ${version}` })],
    [VIOLATIONS]: [{ number: 3, state: 'closed' }],
    'issues/9899': { number: 9899, state: 'closed' },
    [DRAFT_ADVISORIES]: [],
    [TRIAGE_ADVISORIES]: [],
    [CLOSED_ADVISORY_CONTROL]: [{ state: 'closed' }],
    [MILESTONES]: [{ number: 4, title: version }],
    [IN_MILESTONE]: [],
    [`actions/runs?head_sha=${sha}&event=workflow_dispatch&per_page=100`]:
      () => ({ workflow_runs: runs }),
    [JOBS]: ciJobs(),
    ...answers,
  };
  const answer = path => {
    const value = github[path];
    if (typeof value === 'function') return value();
    if (value === undefined) throw new Error(`asked an unexpected ${path}`);
    if (value instanceof Error) throw value;
    return value;
  };
  return {
    dir,
    git,
    sha,
    github,
    asked,
    started,
    logged,
    add,
    admit: () =>
      admit({
        version,
        sha,
        ref: `refs/tags/v${version}`,
        repo: 'o/r',
        git,
        gh: (...args) => {
          const path = args.find(arg => arg.startsWith('repos/')).slice(10);
          const workflow = /([\w-]+\.yml)\/dispatches$/.exec(path)?.[1];
          if (workflow) {
            assert.deepEqual(args.slice(-2), [
              '-f',
              `ref=refs/tags/v${version}`,
            ]);
            if (github[path]) answer(path);
            started.push(workflow);
            add(workflow, { status: 'in_progress', conclusion: null });
            return '';
          }
          asked.push(path);
          const value = answer(path);
          return JSON.stringify(args.includes('--slurp') ? [value] : value);
        },
        npm: (command, name, field) => {
          assert.equal(command, 'view');
          assert.equal(field, 'name');
          return `${name}\n`;
        },
        read: path =>
          files[path] ?? (path.endsWith('.md') ? '' : repositoryFile(path)),
        now: () => now,
        sleep: async ms => {
          now += ms;
          for (const run of runs)
            if (now - NOW >= (ends[run.workflow] ?? 0) * 60_000)
              Object.assign(run, {
                status: 'completed',
                conclusion: 'success',
              });
        },
        log: message => logged.push(message),
        ...options,
      }),
  };
}

/** The refusal of a release that is to be refused. */
const refusalOf = async of => {
  const { message } = await of.admit().then(
    () => assert.fail('admitted'),
    error => error,
  );
  assert.match(message, / is not admitted at [a-f0-9]{40}:\n- /);
  return message;
};

test('each kind of version needs its own runs on the commit, started on the tag when it has none', async () => {
  const all = ['ci.yml', ...FOUR];
  const patch = files => [{ subject: 'fix: x (#7)', days: 2, files }];
  const properties = 'version=10.0.0\ngroup=other\n';
  for (const [version, commits, needed] of [
    ['10.1.0-beta.1', [], ['ci.yml']],
    ['10.1.0-rc.1', [], ['ci.yml']],
    ['10.1.0', [], all],
    // Every release moves the version, which changes nothing that runs.
    ['10.0.1', [], ['ci.yml']],
    ['10.0.1', patch({ 'gradle.properties': properties }), all],
    ['10.0.1', patch({ 'core/"新".kt': 'x\n' }), all],
    ['10.0.1', patch({ 'core/X.kt': null, 'documentation/X.kt': 'x\n' }), all],
    ['10.0.1', patch({ 'deploy/x.yaml': 'x\n' }), ['ci.yml', 'ga-e2e.yml']],
  ]) {
    const missing = release(version, { commits });
    await missing.admit();
    assert.deepEqual(missing.started, needed, version);
    assert.equal(missing.logged.at(-1), `Release admitted for ${missing.sha}`);
  }
});

test('each rule refuses the versions it binds and no other, before any run is started', async () => {
  const MINOR = '10.1.0';
  const others = ['10.1.0-beta.1', '10.1.0-rc.1', '10.0.1'];
  const fixes = Array(100).fill({ subject: 'fix: x', days: 29 });
  const labelled = {
    commits: [{ subject: 'fix: x (#7)', days: 2 }],
    answers: {
      [BREAKING]: [{ number: 7, pull_request: { merged_at: daysAgo(2) } }],
    },
  };
  const exception = text => ({ [EXCEPTIONS]: `# E\n\n## 1. x ${text}\n` });
  const violation = { [VIOLATIONS]: [{ number: 12, state: 'open' }] };
  for (const [name, world, refused, admitted, reason] of [
    [
      'an overdue patrol',
      { commits: fixes, answers: { [PATROLS]: [patrolled(30)] } },
      [MINOR, '10.1.0-rc.2'],
      ['10.1.0-beta.1', '10.0.1'],
      /the patrol is overdue/,
    ],
    ['a break', labelled, ['10.0.1'], [], /ship only in x\.Y\.0/],
    [
      'a break the notes do not name',
      labelled,
      [MINOR],
      ['10.1.0-rc.1'],
      /do not name these breaking changes[^]*RELEASE_NOTES_TEMPLATE\.md[^]*fix: x \(#7\)/,
    ],
    [
      'a break, and no release yet whose notes could name it',
      {
        ...labelled,
        answers: {
          ...labelled.answers,
          [`releases/tags/v${MINOR}`]: new Error('HTTP 404'),
          'releases?per_page=100': [],
        },
      },
      [MINOR],
      ['10.1.0-rc.1'],
      /require a GitHub release[^]*do not name these breaking changes[^]*fix: x \(#7\)/,
    ],
    [
      'empty notes',
      {
        answers: {
          [`releases/tags/v${MINOR}`]: { body: ' ' },
          'releases/tags/v10.0.1': { body: ' ' },
        },
      },
      [MINOR, '10.0.1'],
      ['10.1.0-beta.1', '10.1.0-rc.1'],
      /release notes are empty/,
    ],
    [
      'no nightly',
      { answers: { [NIGHTLY]: { workflow_runs: [] } } },
      [MINOR],
      others,
      /no nightly run has finished/,
    ],
    [
      'the read-through of another version, and one given up',
      {
        answers: {
          [READ_THROUGHS]: [
            record(1, { title: 'Read-through: 10.0.0' }),
            { title: 'Read-through: 10.1.0', state_reason: 'not_planned' },
          ],
        },
      },
      [MINOR],
      others,
      /titled "Read-through: 10\.1\.0" with the label/,
    ],
    [
      'an exception that has ended, whose issue counts again',
      { answers: violation, files: exception('#12（到 10.1.0）') },
      [MINOR],
      others,
      /exception 1 of .* ended by 10\.1\.0[^]*are open: #12\. Fix each/,
    ],
    [
      'an exception that has not',
      { answers: violation, files: exception('#12（到 10.2.0）') },
      [],
      [MINOR],
    ],
    [
      'an exception for another violation',
      { answers: violation, files: exception('#1（到 10.2.0）') },
      [MINOR],
      [],
      /are open: #12\. Fix each/,
    ],
    [
      'the private violations',
      { answers: { 'issues/9899': { number: 9899, state: 'open' } } },
      [MINOR],
      others,
      /are open: #9899\./,
    ],
    [
      'the label of the violations gone',
      { answers: { [VIOLATIONS]: [] } },
      [MINOR],
      others,
      /no issue carries the label/,
    ],
    [
      'an open issue in its milestone',
      { answers: { [IN_MILESTONE]: [{ number: 12 }, { number: 13 }] } },
      [MINOR, '10.0.1'],
      ['10.1.0-beta.1', '10.1.0-rc.1'],
      /the milestone 10\.[01]\.[01] has 2 open issue\(s\): #12, #13\. Close each/,
    ],
    [
      // As the milestone of 10.1.0 is called.
      'one in the milestone of the minor',
      {
        answers: {
          [MILESTONES]: [{ number: 4, title: '10.1' }],
          [IN_MILESTONE]: [{ number: 12 }],
        },
      },
      [MINOR],
      ['10.0.1'],
      /the milestone 10\.1 has 1 open issue/,
    ],
    [
      'no milestone of its name',
      {
        answers: { [MILESTONES]: [{ number: 4, title: 'v10.1.0' }] },
      },
      [MINOR],
      others,
      /no milestone is titled 10\.1\.0 or 10\.1, so nothing says/,
    ],
    [
      'an open pull request in its milestone, and an issue in that of another version',
      {
        answers: {
          [MILESTONES]: [
            { number: 4, title: MINOR },
            { number: 5, title: '10.2.0' },
          ],
          [IN_MILESTONE]: [{ number: 12, pull_request: {} }],
        },
      },
      [],
      [MINOR, '10.0.1'],
    ],
    [
      'a check that is wanted',
      { files: { [PRINCIPLES]: '- a。缺 b。' } },
      [MINOR],
      others,
      /wants 1 check\(s\) by 10\.1\.0/,
    ],
    [
      'a package npm does not know yet',
      {
        npm: (command, name, field) => {
          assert.equal(command, 'view');
          assert.equal(field, 'name');
          if (name === '@ahoo-wang/wow-ai-tools')
            throw Object.assign(new Error('Command failed'), {
              stderr: 'npm error code E404\nnpm error 404 Not Found',
            });
          return `${name}\n`;
        },
      },
      [MINOR, ...others],
      [],
      /@ahoo-wang\/wow-ai-tools[^]*The first version of a new package/,
    ],
    [
      'npm gives no answer',
      {
        npm: () => {
          throw Object.assign(new Error('Command failed'), {
            stderr: 'npm error code E503\nnpm error 503 Service Unavailable',
          });
        },
      },
      [MINOR, ...others],
      [],
      /no answer about the npm packages \(npm error code E503\); re-run this job/,
    ],
  ]) {
    for (const version of refused) {
      const of = release(version, world);
      assert.match(await refusalOf(of), reason, `${name}: ${version}`);
      assert.deepEqual(of.started, [], name);
    }
    for (const version of admitted) await release(version, world).admit();
  }
  // A commit that is only on a branch of its own.
  const stray = release('10.0.1', { commits: [{ subject: 'x', days: 2 }] });
  stray.git('update-ref', 'refs/remotes/origin/main', 'v10.0.0');
  stray.git('update-ref', 'refs/remotes/origin/topic', 'main');
  assert.match(
    await refusalOf(stray),
    /on neither main nor .* origin\/topic\)/,
  );
  // A patch without a milestone is told so.
  const patch = release('10.0.1', { answers: { [MILESTONES]: [] } });
  await patch.admit();
  assert.match(patch.logged.join('\n'), /^no milestone is titled 10\.0\.1: /m);
  // One refusal names every reason.
  const all = release(MINOR, {
    answers: {
      [READ_THROUGHS]: [],
      [VIOLATIONS]: [],
      [NIGHTLY]: { workflow_runs: [] },
    },
  });
  assert.equal((await refusalOf(all)).match(/^- /gm).length, 3);
});

test('whatever GitHub does not answer refuses the release', async () => {
  const passing = release('10.1.0');
  await passing.admit();
  const questions = new Set(passing.asked);
  assert.equal(questions.size, 11);
  for (const question of questions) {
    const silent = release('10.1.0', {
      answers: {
        [question]: Object.assign(new Error('Command failed'), {
          stderr: 'gh: Bad Gateway (HTTP 502)',
        }),
      },
    });
    const refusal = await refusalOf(silent);
    // The runs are asked for again and again until the time is up.
    assert.match(
      refusal,
      question.startsWith('actions/runs?head_sha')
        ? /ci\.yml: .* must complete \(none is known\)/
        : /no answer about .* \(gh: Bad Gateway \(HTTP 502\)\); re-run this job/,
      question,
    );
  }
});

test('a run counts when it is whole and green: one that is not whole is no run, a red one refuses at once', async () => {
  const short = release('10.1.0');
  short.add('soak.yml', { display_title: OWN_INPUTS_RUN });
  await short.admit();
  assert.ok(short.started.includes('soak.yml'));
  // Nothing is started beside a red one.
  const long = release('10.1.0');
  long.add('soak.yml', { conclusion: 'failure' });
  assert.match(await refusalOf(long), /^- soak\.yml: every job must pass/m);
  assert.deepEqual(long.started, []);
  // ci-gate passes a job that was skipped; admission does not.
  const skipped = 'Integration Test (eshop) / JDK 21';
  const ci = release('10.1.0', {
    answers: { [JOBS]: ciJobs(skipped, 'skipped') },
  });
  ci.add('ci.yml');
  assert.ok((await refusalOf(ci)).includes(`\n- ${skipped}: must pass`));
  assert.deepEqual(ci.started, []);
});

test('the runs are waited for side by side, as long as the job has time', async () => {
  const waits = release('10.1.0', {
    ends: { 'ci.yml': 25, 'soak.yml': 65, 'migration-rehearsal.yml': 155 },
  });
  await waits.admit();
  assert.equal(waits.started.length, 5);

  // At the limit a run that is not done refuses, and says how to go on.
  const late = await refusalOf(
    release('10.1.0', { ends: { 'soak.yml': WAIT_MINUTES + 1 } }),
  );
  assert.match(
    late,
    /:\n- soak\.yml: .* \(run \d+ is in_progress\); once it has, re-run this job, which takes that run$/,
  );
});

test('the admission wait outlasts every workflow it waits for, and docs stay in sync', () => {
  assert.equal(WAIT_MINUTES, 180);
  const deploy = repositoryFile('.github/workflows/package-deploy.yml');
  const { body: admissionBody } = workflowJobs('package-deploy.yml').admission;
  const admissionTimeout = Number(
    /^ {4}timeout-minutes: (\d+)$/m.exec(admissionBody)?.[1],
  );
  // Ten minutes for the steps before the wait, and the questions after it.
  assert.ok(
    admissionTimeout >= WAIT_MINUTES + 10,
    `admission timeout-minutes (${admissionTimeout}) must exceed wait (${WAIT_MINUTES}) by ten`,
  );

  for (const workflow of [
    ...REQUIRED.map(({ workflow: file }) => file),
    ...Object.keys(LONG_RUNS),
  ]) {
    const jobs = workflowJobs(workflow);
    const timeoutOf = name => {
      const m =
        /^ {4}timeout-minutes: (?:(\d+)|\$\{\{ .* \|\| (\d+) \}\})$/m.exec(
          jobs[name].body,
        );
      assert.ok(m, `${workflow}:${name} has no readable timeout-minutes`);
      return Number(m[1] ?? m[2]);
    };
    const memo = new Map();
    const chainOf = name => {
      if (memo.has(name)) return memo.get(name);
      const upstream = jobs[name].needs.map(chainOf);
      const total =
        timeoutOf(name) + (upstream.length ? Math.max(...upstream) : 0);
      memo.set(name, total);
      return total;
    };
    const longestChain = Math.max(...Object.keys(jobs).map(chainOf));
    assert.ok(
      longestChain <= WAIT_MINUTES,
      `${workflow} longest job chain (${longestChain}m) exceeds admission wait (${WAIT_MINUTES}m)`,
    );
  }

  const said = new RegExp(`waits up to ${WAIT_MINUTES} minutes`);
  assert.match(deploy, said);
  assert.match(repositoryFile('RELEASING.md'), said);
});

test('a question or a start that fails once does not end the wait', async () => {
  let polls = 0;
  const lost = release('10.1.0', { ends: { 'soak.yml': 65 } });
  const [runs] = Object.keys(lost.github).filter(path => /head_sha/.test(path));
  const answer = lost.github[runs];
  lost.github[runs] = () => {
    if (++polls === 100) throw new Error('read ECONNRESET');
    // GitHub lists a run some time after its start.
    return polls < 5 ? { workflow_runs: [] } : answer();
  };
  // Nor does it always list the newest at once.
  const nightly = lost.github[NIGHTLY];
  lost.github[NIGHTLY] = () => {
    lost.github[NIGHTLY] = nightly;
    return { workflow_runs: [] };
  };
  await lost.admit();
  assert.ok(polls > 100);
  assert.equal(lost.started.length, 5);

  let starts = 0;
  const start = (error, times) => () => {
    if (++starts <= times) throw new Error(error);
  };
  const dispatches = 'actions/workflows/soak.yml/dispatches';
  await release('10.1.0', {
    answers: { [dispatches]: start('HTTP 500', 1) },
  }).admit();
  // One that does not start at all is the only reason given.
  const never = release('10.1.0', {
    answers: { [dispatches]: start('HTTP 403', Infinity) },
  });
  assert.match(
    await refusalOf(never),
    /:\n- no answer about the start of soak\.yml \(HTTP 403\); re-run this job.*$/,
  );
  assert.equal(never.started.length, 4);
});

test('admit filters main workflow_dispatch runs by github-actions[bot] client-side', async () => {
  const humanOnly = release('10.1.0');
  humanOnly.github[NIGHTLY] = {
    workflow_runs: [
      {
        head_sha: humanOnly.sha,
        conclusion: 'success',
        actor: { login: 'Ahoo-Wang' },
      },
    ],
  };
  assert.match(await refusalOf(humanOnly), /no nightly run has finished/);

  const botBehindHuman = release('10.1.0');
  botBehindHuman.github[NIGHTLY] = {
    workflow_runs: [
      {
        head_sha: botBehindHuman.sha,
        conclusion: 'success',
        actor: { login: 'Ahoo-Wang' },
      },
      {
        head_sha: botBehindHuman.sha,
        conclusion: 'success',
        actor: { login: NIGHTLY_ACTOR },
      },
    ],
  };
  await botBehindHuman.admit();
});

test('a dry run says what the release would lack, and starts and waits for nothing', async () => {
  const dry = answers =>
    release('10.1.0', {
      answers,
      dryRun: true,
      sleep: () => assert.fail('waited'),
    });
  const of = dry({ [READ_THROUGHS]: [] });
  of.add('ci.yml');
  const refusal = await refusalOf(of);
  assert.match(refusal, /no read-through/);
  for (const workflow of FOUR)
    assert.ok(refusal.includes(`gh workflow run ${workflow} --ref`), workflow);
  assert.doesNotMatch(refusal, /ci\.yml/);
  const ready = dry({});
  ['ci.yml', ...FOUR].forEach(workflow => ready.add(workflow));
  await ready.admit();
  assert.match(ready.logged.at(-1), /^Nothing refuses 10\.1\.0/);
  assert.match(
    ready.logged.join('\n'),
    /^Left to you: .* lost the label `violates-principles` or was closed as not planned/m,
  );
  assert.ok(
    ready.logged.includes('10.1.0: 0 breaking commit(s) since v10.0.0'),
  );
  assert.deepEqual([...of.started, ...ready.started], []);
});

test('pre-tag x.Y.0 dry-run checks paginated draft and triage security advisories without leaking identifiers', async () => {
  // Queried triage -> draft so promotion between requests cannot slip past both.
  assert.deepEqual(SECURITY_ADVISORY_STATES, ['triage', 'draft']);

  // Positive control: paginated triage + draft advisories are detected, deduplicated,
  // stripped of private details, and known resolved/other-open states are ignored.
  const seenPaths = [];
  const fetched = await fetchOpenSecurityAdvisories('Ahoo-Wang/Wow', {
    pages: async path => {
      seenPaths.push(path);
      if (path.includes('state=draft')) {
        return [
          [
            {
              ghsa_id: 'GHSA-1111-2222-3333',
              html_url: 'https://example.test/advisories/GHSA-1111-2222-3333',
              severity: 'high',
              state: 'draft',
              summary: 'private draft exploit detail',
            },
            {
              ghsa_id: 'GHSA-closed-0000-0000',
              severity: 'critical',
              state: 'closed',
            },
            {
              ghsa_id: 'GHSA-pub-0000-0000',
              severity: 'high',
              state: 'published',
            },
            {
              ghsa_id: 'GHSA-wd-0000-0000',
              severity: 'low',
              state: 'withdrawn',
            },
          ],
          [
            {
              ghsa_id: 'GHSA-1111-2222-3333',
              severity: 'high',
              state: 'draft',
            },
            {
              ghsa_id: 'GHSA-4444-5555-6666',
              severity: 'LOW',
              state: 'draft',
              summary: 'second page draft summary',
            },
          ],
        ];
      }
      return [
        [
          {
            ghsa_id: 'GHSA-7777-8888-9999',
            html_url: 'https://example.test/advisories/GHSA-7777-8888-9999',
            severity: null,
            state: 'triage',
            summary: 'incoming private vulnerability report',
          },
          {
            ghsa_id: 'GHSA-aaaa-bbbb-cccc',
            severity: 'GHSA-injected-severity',
            state: 'triage',
          },
        ],
      ];
    },
  });
  assert.deepEqual(seenPaths, [
    'repos/Ahoo-Wang/Wow/security-advisories?state=triage&per_page=100',
    'repos/Ahoo-Wang/Wow/security-advisories?state=draft&per_page=100',
  ]);
  assert.deepEqual(fetched, {
    draft: [
      { state: 'draft', severity: 'high' },
      { state: 'draft', severity: 'low' },
    ],
    triage: [
      { state: 'triage', severity: 'unknown' },
      { state: 'triage', severity: 'unknown' },
    ],
  });
  assert.doesNotMatch(
    JSON.stringify(fetched),
    /GHSA-|exploit detail|second page|incoming|injected|https:/,
  );

  // Clean pass when both draft and triage are empty.
  assert.doesNotThrow(() =>
    requireNoOpenSecurityAdvisories({ draft: [], triage: [] }),
  );

  // Refusal prints ONLY aggregate counts and severities (principles.md, "发布"):
  // zero GHSA IDs, URLs, titles, or summaries, and explicit safe-closure guidance.
  assert.throws(
    () => requireNoOpenSecurityAdvisories(fetched),
    error => {
      assert.match(
        error.message,
        /^4 open private security advisory\(ies\) remain \(draft: 1 high, 1 low; triage: 2 unknown\)\. Never publish an advisory early/,
      );
      assert.doesNotMatch(
        error.message,
        /GHSA-|https:\/\/|exploit detail|second page|incoming|injected/,
      );
      return true;
    },
  );

  // Malformed response shapes, empty page lists (`[]`), and null/non-string/unknown states fail closed.
  for (const [label, payload, expected] of [
    ['zero pages []', [], /^draft: unexpected response shape$/],
    [
      'object instead of pages',
      [{ message: 'Must have admin rights' }],
      /^draft: unexpected response shape$/,
    ],
    [
      'primitive entry',
      [['not-an-object']],
      /^draft: unexpected advisory entry$/,
    ],
    [
      'null state',
      [[{ ghsa_id: 'GHSA-null', state: null, severity: 'critical' }]],
      /^draft: unexpected advisory state$/,
    ],
    [
      'missing state',
      [[{ ghsa_id: 'GHSA-missing', severity: 'high' }]],
      /^draft: unexpected advisory state$/,
    ],
    [
      'numeric state',
      [[{ ghsa_id: 'GHSA-num', state: 7, severity: 'high' }]],
      /^draft: unexpected advisory state$/,
    ],
    [
      'empty string state',
      [[{ ghsa_id: 'GHSA-empty', state: '', severity: 'high' }]],
      /^draft: unexpected advisory state$/,
    ],
    [
      'unknown state',
      [[{ ghsa_id: 'GHSA-unk', state: 'in_review', severity: 'high' }]],
      /^draft: unexpected advisory state$/,
    ],
  ]) {
    await assert.rejects(
      () =>
        fetchSecurityAdvisoriesForState('Ahoo-Wang/Wow', 'draft', {
          pages: async () => payload,
        }),
      error => {
        assert.match(error.message, expected, label);
        assert.equal(error.cause, undefined, label);
        assert.doesNotMatch(error.message, /GHSA-|in_review|admin/, label);
        return true;
      },
      label,
    );
  }

  // Positive control for private advisory visibility (`state=closed&per_page=1`).
  await requirePrivateAdvisoryAccess('Ahoo-Wang/Wow', {
    json: async path => {
      assert.equal(
        path,
        'repos/Ahoo-Wang/Wow/security-advisories?state=closed&per_page=1',
      );
      return [{ state: 'closed' }];
    },
  });
  await assert.rejects(
    () =>
      requirePrivateAdvisoryAccess('Ahoo-Wang/Wow', {
        json: async () => [],
      }),
    /this gh login cannot be shown to read private security advisories/,
  );

  // End-to-end admit() integration:
  // (a) dryRun=true on x.Y.0 refuses open advisories, HTTP 403, missing visibility control,
  //     mixed failure + open state (neither masked), and exceptions on #9899 do not waive it.
  for (const [label, world, expected] of [
    [
      'draft and triage open',
      {
        answers: {
          [DRAFT_ADVISORIES]: [
            {
              ghsa_id: 'GHSA-1111-2222-3333',
              severity: 'high',
              state: 'draft',
              summary: 'secret draft summary',
            },
            {
              ghsa_id: 'GHSA-2222-3333-4444',
              severity: 'medium',
              state: 'draft',
            },
          ],
          [TRIAGE_ADVISORIES]: [
            {
              ghsa_id: 'GHSA-5555-6666-7777',
              severity: 'critical',
              state: 'triage',
              summary: 'secret triage summary',
            },
          ],
        },
      },
      /3 open private security advisory\(ies\) remain \(draft: 1 high, 1 medium; triage: 1 critical\)\./,
    ],
    [
      'triage-only open',
      {
        answers: {
          [DRAFT_ADVISORIES]: [],
          [TRIAGE_ADVISORIES]: [
            {
              ghsa_id: 'GHSA-8888-9999-0000',
              severity: null,
              state: 'triage',
            },
          ],
        },
      },
      /1 open private security advisory\(ies\) remain \(triage: 1 unknown\)\./,
    ],
    [
      'HTTP 403 on draft + open triage reports BOTH without masking',
      {
        answers: {
          [DRAFT_ADVISORIES]: Object.assign(new Error('Command failed'), {
            stderr: 'gh: Resource not accessible by integration (HTTP 403)',
          }),
          [TRIAGE_ADVISORIES]: [
            {
              ghsa_id: 'GHSA-triage-only-1111',
              severity: 'high',
              state: 'triage',
            },
          ],
        },
      },
      /no answer about the private security advisories in draft \(draft: HTTP 403\)[^]*1 open private security advisory\(ies\) remain \(triage: 1 high\)\./,
    ],
    [
      'open draft + HTTP 403 on triage reports BOTH without masking',
      {
        answers: {
          [DRAFT_ADVISORIES]: [
            {
              ghsa_id: 'GHSA-draft-only-2222',
              severity: 'medium',
              state: 'draft',
            },
          ],
          [TRIAGE_ADVISORIES]: Object.assign(new Error('Command failed'), {
            stderr: 'gh: Must have admin rights to Repository. (HTTP 403)',
          }),
        },
      },
      /no answer about the private security advisories in triage \(triage: HTTP 403\)[^]*1 open private security advisory\(ies\) remain \(draft: 1 medium\)\./,
    ],
    [
      'non-admin login returning HTTP 200 [] for all states fails closed on closed control',
      {
        answers: {
          [DRAFT_ADVISORIES]: [],
          [TRIAGE_ADVISORIES]: [],
          [CLOSED_ADVISORY_CONTROL]: [],
        },
      },
      /this gh login cannot be shown to read private security advisories \(state=closed returned none\)/,
    ],
    [
      'unexpired exception for #9899 does not waive dry-run private advisory gate',
      {
        files: {
          [EXCEPTIONS]: '# E\n\n## 1. x #9899（到 10.2.0）\n',
        },
        answers: {
          'issues/9899': { number: 9899, state: 'open' },
          [DRAFT_ADVISORIES]: [
            {
              ghsa_id: 'GHSA-excused-9899',
              severity: 'high',
              state: 'draft',
            },
          ],
        },
      },
      /1 open private security advisory\(ies\) remain \(draft: 1 high\)\./,
    ],
  ]) {
    const dry = release('10.1.0', {
      dryRun: true,
      ...world,
      sleep: () => assert.fail('waited'),
    });
    ['ci.yml', ...FOUR].forEach(workflow => dry.add(workflow));
    const refusal = await refusalOf(dry);
    assert.match(refusal, expected, label);
    assert.doesNotMatch(
      `${refusal}\n${dry.logged.join('\n')}`,
      /GHSA-|secret draft|secret triage/,
      label,
    );
    assert.deepEqual(dry.started, [], label);
  }

  // (b) Confidentiality on error paths: malformed JSON containing GHSA ID / summary
  //     and gh stderr containing GHSA ID are sanitized and never leak through admit().
  for (const [label, rawOverride, expected] of [
    [
      'non-JSON body with GHSA ID',
      'GHSA-abcd-1234-wxyz',
      /no answer about the private security advisories in draft \(draft: invalid JSON response\)/,
    ],
    [
      'corrupt JSON with unquoted summary',
      '[[{"state":"draft","summary":RCE in tenant filter}]]',
      /no answer about the private security advisories in draft \(draft: invalid JSON response\)/,
    ],
    [
      'gh stderr echoing GHSA ID with HTTP 422',
      Object.assign(new Error('Command failed'), {
        stderr: 'gh: could not read GHSA-abcd-1234-wxyz (HTTP 422)',
      }),
      /no answer about the private security advisories in draft \(draft: HTTP 422\)/,
    ],
  ]) {
    const base = release('10.1.0', {
      dryRun: true,
      sleep: () => assert.fail('waited'),
    });
    ['ci.yml', ...FOUR].forEach(workflow => base.add(workflow));
    const refusal = await admit({
      version: '10.1.0',
      sha: base.sha,
      ref: 'refs/tags/v10.1.0',
      repo: 'o/r',
      dryRun: true,
      git: base.git,
      gh: (...args) => {
        const path = args.find(arg => arg.startsWith('repos/')).slice(10);
        if (path === DRAFT_ADVISORIES) {
          if (rawOverride instanceof Error) throw rawOverride;
          return rawOverride;
        }
        const value = base.github[path];
        const resolved = typeof value === 'function' ? value() : value;
        return JSON.stringify(args.includes('--slurp') ? [resolved] : resolved);
      },
      npm: (_command, name) => `${name}\n`,
      read: path => (path.endsWith('.md') ? '' : repositoryFile(path)),
      now: () => NOW,
      sleep: () => assert.fail('waited'),
      log: message => base.logged.push(message),
    }).then(
      () => assert.fail('admitted'),
      error => error.message,
    );
    assert.match(refusal, expected, label);
    assert.doesNotMatch(
      `${refusal}\n${base.logged.join('\n')}`,
      /GHSA-|RCE in tenant filter/,
      label,
    );
  }

  // (c) dryRun=true on x.Y.0 with 0 draft + 0 triage + closed control hit passes cleanly.
  const cleanDry = release('10.1.0', {
    dryRun: true,
    answers: {
      [DRAFT_ADVISORIES]: [],
      [TRIAGE_ADVISORIES]: [],
      [CLOSED_ADVISORY_CONTROL]: [{ state: 'closed' }],
    },
    sleep: () => assert.fail('waited'),
  });
  ['ci.yml', ...FOUR].forEach(workflow => cleanDry.add(workflow));
  await cleanDry.admit();
  assert.ok(cleanDry.asked.includes(TRIAGE_ADVISORIES));
  assert.ok(cleanDry.asked.includes(DRAFT_ADVISORIES));
  assert.ok(cleanDry.asked.includes(CLOSED_ADVISORY_CONTROL));

  // (d) Tag/CI run (dryRun=false) NEVER queries security-advisories (no extra token scope or tag burn),
  //     and non-x.Y.0 dry runs do not query security-advisories either.
  for (const [version, dryRun] of [
    ['10.1.0', false],
    ['10.0.1', true],
    ['10.1.0-rc.1', true],
    ['10.1.0-beta.1', true],
  ]) {
    const other = release(version, {
      dryRun,
      answers: {
        [DRAFT_ADVISORIES]: new Error('HTTP 403 must not be called'),
        [TRIAGE_ADVISORIES]: new Error('HTTP 403 must not be called'),
        [CLOSED_ADVISORY_CONTROL]: new Error('HTTP 403 must not be called'),
      },
    });
    ['ci.yml', ...FOUR].forEach(workflow => other.add(workflow));
    await other.admit();
    assert.ok(
      !other.asked.includes(DRAFT_ADVISORIES),
      `${version} dry=${dryRun}`,
    );
    assert.ok(
      !other.asked.includes(TRIAGE_ADVISORIES),
      `${version} dry=${dryRun}`,
    );
    assert.ok(
      !other.asked.includes(CLOSED_ADVISORY_CONTROL),
      `${version} dry=${dryRun}`,
    );
  }
});

test('a clone that lacks the history since the previous release gets no answer', async () => {
  const { dir } = release('10.1.0');
  const shallow = join(dir, 'shallow');
  execFileSync(
    'git',
    ['clone', '--quiet', '--depth=1', `file://${dir}`, shallow],
    { stdio: 'pipe' },
  );
  const of = release('10.1.0', {
    dryRun: true,
    git: (...args) =>
      execFileSync('git', args, { cwd: shallow, encoding: 'utf8' }),
  });
  ['ci.yml', ...FOUR].forEach(workflow => of.add(workflow));
  await assert.rejects(
    of.admit(),
    /no v\* tag below 10\.1\.0 .* whole history/,
  );
});

test('requirePublishedPackages refuses E404 and empty responses and rethrows other npm errors', () => {
  const packages = ['@ahoo-wang/wow-client', '@ahoo-wang/wow-ai-tools'];
  requirePublishedPackages(packages, (command, name, field) => {
    assert.equal(command, 'view');
    assert.equal(field, 'name');
    return `${name}\n`;
  });
  assert.throws(
    () =>
      requirePublishedPackages(packages, (_command, name) => {
        if (name === '@ahoo-wang/wow-client') return '';
        throw Object.assign(new Error('Command failed'), {
          stderr: 'npm error code E404\nnpm error 404 Not Found',
        });
      }),
    /@ahoo-wang\/wow-client, @ahoo-wang\/wow-ai-tools[^]*The first version of a new package/,
  );
  assert.throws(
    () =>
      requirePublishedPackages(packages, () => {
        throw Object.assign(new Error('Command failed'), {
          stderr: 'npm error code ETIMEDOUT',
        });
      }),
    error => !(error instanceof assert.AssertionError),
  );
});

test('the release workflow stops at a refusal, and goes on without one', () => {
  const { body } = workflowJobs('package-deploy.yml').admission;
  // No step of the job is left out, and none may fail.
  assert.doesNotMatch(body, /^[ -]+(?:if|continue-on-error):/m);
  const [, command] =
    /^ {8}run: (.*release-admission\.mjs.*)$/m.exec(body) ?? [];
  for (const [red, code, said] of [
    [undefined, 0, /^Release admitted for [a-f0-9]{40}$/m],
    ['ci-gate', 1, /^- ci-gate: must pass in that run/m],
  ]) {
    const { dir, github, add } = release('10.0.1', {
      answers: { [JOBS]: ciJobs(red) },
    });
    add('ci.yml');
    cpSync(join(ROOT, '.github'), join(dir, '.github'), { recursive: true });
    for (const pkg of PUBLISHED) {
      mkdirSync(join(dir, pkg), { recursive: true });
      cpSync(join(ROOT, pkg, 'package.json'), join(dir, pkg, 'package.json'));
    }
    writeFileSync(join(dir, 'gradle.properties'), 'version=10.0.1\n');
    // A gh that answers from the same table.
    const table = Object.entries(github).map(([path, value]) => [
      `repos/o/r/${path}`,
      typeof value === 'function' ? value() : value,
    ]);
    writeFileSync(
      join(dir, 'gh'),
      `#!/usr/bin/env node
const value = ${JSON.stringify(Object.fromEntries(table))}[process.argv.at(-1)];
console.log(JSON.stringify(process.argv.includes('--slurp') ? [value] : value));
`,
      { mode: 0o755 },
    );
    writeFileSync(
      join(dir, 'npm'),
      `#!/usr/bin/env node
const [command, name, field] = process.argv.slice(2);
if (command !== 'view' || field !== 'name') process.exit(2);
console.log(name);
`,
      { mode: 0o755 },
    );
    const { status, stdout, stderr } = spawnSync(
      'bash',
      ['-e', '-c', command],
      {
        cwd: dir,
        encoding: 'utf8',
        env: {
          PATH: `${dir}:${process.env.PATH}`,
          GITHUB_REPOSITORY: 'o/r',
          ADMISSION_REF: 'refs/tags/v10.0.1',
        },
      },
    );
    assert.equal(status, code, stdout + stderr);
    assert.match(stdout + stderr, said);
  }
});
