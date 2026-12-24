/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import {
  DOKKA_ARTIFACT_NAME,
  DOKKA_WORKFLOW_PATH,
  MIN_ARTIFACT_REMAINING_MS,
  findReusableDokkaArtifact,
  formatGithubOutputs,
  isDokkaInput,
  needsDokkaRebuild,
  planDokka,
} from './dokka-reuse.mjs';
import { ROOT } from './project-version.mjs';
import { permissionsOf, workflowJobs } from './test-support/workflow-jobs.mjs';

const SHA_OLD = '1111111111111111111111111111111111111111';
const SHA_NEW = '2222222222222222222222222222222222222222';
const NOW = Date.parse('2026-12-17T06:00:00Z');
const FRESH_EXPIRES = new Date(
  NOW + MIN_ARTIFACT_REMAINING_MS + 3_600_000,
).toISOString();

function artifactOf({
  id = 9001,
  name = DOKKA_ARTIFACT_NAME,
  expired = false,
  expiresAt = FRESH_EXPIRES,
  size = 62_000_000,
  runId = 50001,
  headBranch = 'main',
  headSha = SHA_OLD,
  repositoryId = 628167080,
  headRepositoryId = 628167080,
} = {}) {
  return {
    id,
    name,
    expired,
    expires_at: expiresAt,
    size_in_bytes: size,
    workflow_run: {
      id: runId,
      head_branch: headBranch,
      head_sha: headSha,
      repository_id: repositoryId,
      head_repository_id: headRepositoryId,
    },
  };
}

function runOf({
  id = 50001,
  path = DOKKA_WORKFLOW_PATH,
  status = 'completed',
  conclusion = 'success',
  headBranch = 'main',
  headSha = SHA_OLD,
  event = 'schedule',
} = {}) {
  return {
    id,
    path,
    status,
    conclusion,
    head_branch: headBranch,
    head_sha: headSha,
    event,
  };
}

test('isDokkaInput classifies Kotlin, Java, Gradle, Dokka assets, and workflow changes accurately', () => {
  const triggering = [
    'api/api/src/main/kotlin/me/ahoo/wow/api/Ids.kt',
    'api/api/src/main/java/me/ahoo/wow/api/Demo.java',
    'test/test-dsl/src/main/kotlin/me/ahoo/wow/test/AggregateSpec.kt',
    'test/test-spring-boot/src/main/kotlin/me/ahoo/wow/test/server/WowServer.kt',
    'build.gradle.kts',
    'settings.gradle.kts',
    'core/kernel/build.gradle.kts',
    'build-logic/wow-gradle-plugin/src/main/kotlin/Plugin.kt',
    'gradle/libs.versions.toml',
    'gradle.properties',
    'gradlew',
    'documentation/docs/public/images/logo.svg',
    '.github/workflows/documentation-deploy.yml',
    '.github/gradle/ci-mirror.init.gradle.kts',
  ];
  for (const path of triggering) {
    assert.equal(isDokkaInput(path), true, `expected ${path} to trigger Dokka`);
  }

  const nonTriggering = [
    '',
    'core/spi/src/test/kotlin/me/ahoo/wow/spi/log/PartitionerTest.kt',
    'core/spi/src/test/java/me/ahoo/wow/spi/DemoTest.java',
    'backends/postgres/src/integrationTest/kotlin/me/ahoo/wow/postgres/PostgresTest.kt',
    'host/spring-boot/src/testFixtures/kotlin/me/ahoo/wow/spring/boot/HostFixtures.kt',
    'src/test/kotlin/TopLevelTest.kt',
    'documentation/docs/en/guide/sagas.md',
    'documentation/docs/.vitepress/config.mts',
    'typescript/wow-view-engine/src/ui/charts/Cartesian.tsx',
    'typescript/storybook/stories/Chart.stories.tsx',
    'typescript/wow-view-engine/package.json',
    'package.json',
    'pnpm-lock.yaml',
    'pnpm-workspace.yaml',
    'AGENTS.md',
    'skills/wow-migrate/SKILL.md',
  ];
  for (const path of nonTriggering) {
    assert.equal(
      isDokkaInput(path),
      false,
      `expected ${path} not to trigger Dokka`,
    );
  }
  assert.equal(needsDokkaRebuild(nonTriggering), false);
  assert.equal(needsDokkaRebuild([...nonTriggering, triggering[0]]), true);
});

test('findReusableDokkaArtifact picks the newest valid documentation-deploy.yml run on main', async () => {
  const older = artifactOf({ id: 9010, runId: 50001, headSha: SHA_OLD });
  const newer = artifactOf({ id: 9005, runId: 50002, headSha: SHA_NEW });
  const runs = new Map([
    ['50001', runOf({ id: 50001, headSha: SHA_OLD })],
    ['50002', runOf({ id: 50002, headSha: SHA_NEW, event: 'push' })],
  ]);

  // Even if GitHub returns the older run's artifact first, higher runId wins.
  const picked = await findReusableDokkaArtifact({
    artifacts: [older, newer],
    getRun: async id => runs.get(id),
    now: NOW,
  });
  assert.deepEqual(picked, {
    runId: '50002',
    artifactId: '9005',
    sourceSha: SHA_NEW,
    expiresAt: FRESH_EXPIRES,
  });
});

test('findReusableDokkaArtifact rejects expired, nearly-expired, fork, non-main, failed, or foreign-workflow artifacts', async () => {
  const nearlyExpired = new Date(
    NOW + MIN_ARTIFACT_REMAINING_MS - 1_000,
  ).toISOString();
  const artifacts = [
    artifactOf({ id: 1, runId: 50010, expired: true }),
    artifactOf({ id: 2, runId: 50009, expiresAt: nearlyExpired }),
    artifactOf({ id: 3, runId: 50008, size: 0 }),
    artifactOf({ id: 4, runId: 50007, headBranch: 'v9' }),
    artifactOf({ id: 5, runId: 50006, headRepositoryId: 999999 }),
    artifactOf({ id: 6, runId: 50005 }), // wrong workflow path
    artifactOf({ id: 7, runId: 50004 }), // failed run
    artifactOf({ id: 8, runId: 50003 }), // pull_request event
    artifactOf({ id: 9, runId: 50002 }), // head_sha mismatch
    artifactOf({ id: 10, runId: 50001, headSha: SHA_OLD }), // valid fallback
  ];
  const runs = new Map([
    ['50005', runOf({ id: 50005, path: '.github/workflows/ci.yml' })],
    ['50004', runOf({ id: 50004, conclusion: 'failure' })],
    ['50003', runOf({ id: 50003, event: 'pull_request' })],
    ['50002', runOf({ id: 50002, headSha: SHA_NEW })],
    ['50001', runOf({ id: 50001, headSha: SHA_OLD })],
  ]);

  const picked = await findReusableDokkaArtifact({
    artifacts,
    getRun: async id => runs.get(id),
    now: NOW,
  });
  assert.equal(picked?.runId, '50001');
  assert.equal(picked?.artifactId, '10');
});

test('planDokka rebuilds on schedule and workflow_dispatch without querying artifacts', async () => {
  let called = false;
  for (const eventName of ['schedule', 'workflow_dispatch']) {
    const plan = await planDokka({
      eventName,
      headSha: SHA_NEW,
      listArtifacts: async () => {
        called = true;
        return [];
      },
      getRun: async () => null,
      isAncestor: () => true,
      diffFiles: () => [],
      now: NOW,
    });
    assert.equal(plan.rebuild, true);
    assert.equal(plan.runId, '');
    assert.match(plan.reason, new RegExp(eventName));
  }
  assert.equal(called, false);
});

test('planDokka reuses previous Dokka artifact on docs-only push and rebuilds on Kotlin change or error', async () => {
  const baseDeps = {
    eventName: 'push',
    headSha: SHA_NEW,
    listArtifacts: async () => [artifactOf({ runId: 50001, headSha: SHA_OLD })],
    getRun: async () => runOf({ id: 50001, headSha: SHA_OLD }),
    isAncestor: () => true,
    now: NOW,
  };

  // Docs and TypeScript only -> reuse.
  const reused = await planDokka({
    ...baseDeps,
    diffFiles: () => [
      'documentation/docs/en/start/quickstart.md',
      'typescript/wow-view-engine/src/index.ts',
    ],
  });
  assert.equal(reused.rebuild, false);
  assert.equal(reused.runId, '50001');
  assert.equal(reused.sourceSha, SHA_OLD);

  // Kotlin file changed since last Dokka build -> rebuild.
  const rebuilt = await planDokka({
    ...baseDeps,
    diffFiles: () => [
      'documentation/docs/en/start/quickstart.md',
      'core/kernel/src/main/kotlin/me/ahoo/wow/kernel/Kernel.kt',
    ],
  });
  assert.equal(rebuilt.rebuild, true);
  assert.equal(rebuilt.runId, '');
  assert.match(rebuilt.reason, /Kernel\.kt/);

  // Non-ancestor source commit -> fail closed to rebuild.
  const nonAncestor = await planDokka({
    ...baseDeps,
    isAncestor: () => false,
    diffFiles: () => [],
  });
  assert.equal(nonAncestor.rebuild, true);

  // GitHub API error -> fail closed to rebuild.
  const apiError = await planDokka({
    ...baseDeps,
    listArtifacts: async () => {
      throw new Error('503 Service Unavailable');
    },
    diffFiles: () => [],
  });
  assert.equal(apiError.rebuild, true);
  assert.match(apiError.reason, /503/);

  // Failing git diff -> fail closed to rebuild instead of crashing (#9984).
  const diffError = await planDokka({
    ...baseDeps,
    diffFiles: () => {
      throw new Error('fatal: bad object');
    },
  });
  assert.equal(diffError.rebuild, true);
  assert.equal(diffError.runId, '');
  assert.match(diffError.reason, /bad object/);

  // Failing ancestry check -> fail closed to rebuild (#9984).
  const ancestorError = await planDokka({
    ...baseDeps,
    isAncestor: () => {
      throw new Error('fatal: not a git repository');
    },
    diffFiles: () => [],
  });
  assert.equal(ancestorError.rebuild, true);
  assert.equal(ancestorError.runId, '');
  assert.match(ancestorError.reason, /not a git repository/);
});

test('formatGithubOutputs strips newlines and emits all four outputs', () => {
  const output = formatGithubOutputs({
    rebuild: false,
    runId: '50001',
    sourceSha: SHA_OLD,
    reason: 'line1\nline2',
  });
  assert.equal(
    output,
    `rebuild=false\nrun-id=50001\nsource-sha=${SHA_OLD}\nreason=line1 line2`,
  );
});

test('documentation-deploy.yml wires dokka-plan, conditional cold dokka, reuse verification, and zero caches (#8469)', () => {
  const jobs = workflowJobs('documentation-deploy.yml');
  assert.ok(jobs['dokka-plan'], 'missing dokka-plan job');
  assert.ok(jobs.dokka, 'missing dokka job');
  assert.ok(jobs['assemble-and-deploy'], 'missing assemble-and-deploy job');

  // dokka-plan has read-only permissions and restores no cache.
  const planPerms = permissionsOf(jobs['dokka-plan'].body, 4) ?? '';
  assert.doesNotMatch(planPerms, /write/);
  assert.match(planPerms, /actions:\s*read/);
  assert.match(planPerms, /contents:\s*read/);
  assert.match(jobs['dokka-plan'].body, /package-manager-cache:\s*false/);
  assert.match(
    jobs['dokka-plan'].body,
    /node \.github\/scripts\/dokka-reuse\.mjs/,
  );

  // dokka depends on dokka-plan, skips when reuse applies, and keeps retention >= 7d.
  assert.deepEqual(jobs.dokka.needs, ['dokka-plan']);
  assert.match(
    jobs.dokka.body,
    /if:\s*\$\{\{\s*needs\.dokka-plan\.outputs\.rebuild == 'true'\s*\}\}/,
  );
  assert.match(jobs.dokka.body, /cache-disabled:\s*true/);
  assert.match(jobs.dokka.body, /retention-days:\s*7/);

  // assemble-and-deploy downloads either fresh or previous Dokka and verifies index.html.
  assert.deepEqual(jobs['assemble-and-deploy'].needs, [
    'dokka-plan',
    'dokka',
    'site',
    'site-9x',
  ]);
  const deployText = jobs['assemble-and-deploy'].body;
  assert.match(
    deployText,
    /run-id:\s*\$\{\{\s*needs\.dokka-plan\.outputs\.run-id\s*\}\}/,
  );
  assert.match(deployText, /test -s site\/dokka\/index\.html/);

  // Entire workflow remains free of actions/cache.
  const raw = readFileSync(join(ROOT, DOKKA_WORKFLOW_PATH), 'utf8');
  assert.doesNotMatch(raw, /actions\/cache/);
});
