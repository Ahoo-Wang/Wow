/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import {
  appendFileSync,
  cpSync,
  mkdirSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import {
  jvmShards,
  KOTLIN_EXTERNAL_INPUTS,
  KOTLIN_TS_FIXTURES,
  scopes,
  union,
  unitPackages,
} from './ci-scope.mjs';

const script = new URL('./ci-scope.mjs', import.meta.url).pathname;
// The TypeScript scopes; `package` is derived from them, `jvm` gates the JVM jobs, and `architecture`,
// `documentedQueries`, `viewStoreContract`, `opsConsole`, `catalogConsole`, `axonServer`, `migrateDataImage`,
// `imagePlatforms`, `imagePins`, `helm`, `deployKeys` and `skills` are decided apart from the rules; each has its own tests.
const KOTLIN_GATES = new Set([
  'package',
  'jvm',
  'architecture',
  'documentedQueries',
  'viewStoreContract',
  'opsConsole',
  'catalogConsole',
  'insightsConsole',
  'axonServer',
  'migrateDataImage',
  'migrationHostile',
  'imagePlatforms',
  'imagePins',
  'helm',
  'deployKeys',
  'skills',
]);
const gates = paths =>
  Object.entries(scopes(paths)).filter(([key]) => !KOTLIN_GATES.has(key));
const all = paths => gates(paths).every(([, value]) => value);
const none = paths => gates(paths).every(([, value]) => !value);
const on = paths =>
  gates(paths)
    .filter(([, value]) => value)
    .map(([key]) => key);

test('workspace configuration, CI scripts and unknown paths run every gate', () => {
  for (const path of [
    'package.json',
    'pnpm-lock.yaml',
    'pnpm-workspace.yaml',
    'tsconfig.base.json',
    '.github/scripts/ci-scope.mjs',
    'new-directory/index.ts',
  ])
    assert.ok(all([path]), path);
});

// A run with no base (a manual dispatch, the full run release admission
// reads, which is the release's test gate) has the one path `*`: every scope
// is on, the JVM jobs' above all.
test('a run with no base turns every scope on, the JVM jobs included', () => {
  const result = scopes(['*']);
  assert.deepEqual(
    Object.entries(result).filter(([, value]) => value !== true),
    [],
  );
  assert.equal(result.jvm, true);
  const source = readFileSync(script, 'utf8');
  assert.match(source, /: \['\*'\];/);
});

test('a Node script under scripts/ runs the static checks', () => {
  for (const path of [
    'scripts/patch-coverage-local.mjs',
    'scripts/patch-coverage-local.test.mjs',
    'scripts/example.js',
    'scripts/example.cjs',
    'scripts/nested/example.mjs',
  ])
    assert.deepEqual(on([path]), ['typescript'], path);
  assert.ok(none(['scripts/validate_wow_skills.py']));
  assert.equal(scopes(['scripts/validate_wow_skills.py']).skills, true);
});

test('the rule of the max-lines ceilings runs the lint of every workspace that uses it', () => {
  const rule = 'scripts/eslint-max-lines.mjs';
  // wow-generator's lint, and the eShop web app's, which sdk starts.
  assert.deepEqual(on([rule]), ['typescript', 'sdk']);
  assert.equal(scopes([rule]).opsConsole, true);
  // Its test runs with the CI scripts' on every pull request.
  const own = 'scripts/eslint-max-lines.test.mjs';
  assert.deepEqual(on([own]), ['typescript']);
  assert.equal(scopes([own]).opsConsole, false);
});

test('lint and format rules run only the static checks and the site build', () => {
  for (const path of ['eslint.config.js', '.prettierrc', '.prettierignore'])
    assert.deepEqual(on([path]), ['typescript', 'docs'], path);
});

test('ci.yml runs every job it defines, and the static checks', () => {
  assert.deepEqual(on(['.github/workflows/ci.yml']), [
    'typescript',
    'sdk',
    'docs',
    'viewEngine',
    'packageDocs',
    'viewEngineDocs',
    'storybook',
    'workflows',
  ]);
  const ci = scopes(['.github/workflows/ci.yml']);
  assert.ok(
    ci.jvm &&
      ci.viewStoreContract &&
      ci.opsConsole &&
      ci.catalogConsole &&
      ci.axonServer &&
      ci.migrateDataImage &&
      ci.migrationHostile &&
      ci.imagePlatforms &&
      ci.imagePins &&
      ci.skills &&
      ci.package,
  );
  // Scheduled and dispatched only: nothing it defines runs on a pull request.
  assert.deepEqual(
    on(['.github/workflows/typescript-storybook-browsers.yml']),
    ['typescript', 'workflows'],
  );
});

test('any other workflow, the release workflow included, runs only the workflow lint', () => {
  for (const path of [
    '.github/workflows/package-deploy.yml',
    '.github/workflows/image-deploy.yml',
    '.github/workflows/nightly.yml',
    '.github/workflows/gitee-sync.yml',
  ])
    assert.deepEqual(on([path]), ['workflows'], path);
  assert.deepEqual(on(['.github/workflows/documentation-deploy.yml']), [
    'docs',
    'workflows',
  ]);
});

test('the Gradle build, the dependency versions and the examples skip the TypeScript workflow jobs', () => {
  for (const path of [
    'build.gradle.kts',
    'settings.gradle.kts',
    'gradle/libs.versions.toml',
    'gradlew',
    'bom/dependencies/build.gradle.kts',
    'test/benchmarks/README.md',
    'test/benchmarks/results/reports/v10-actions-l3-l4-rc.md',
    'examples/README.md',
  ])
    assert.ok(none([path]), path);
});

test('the view store client runs its unit tests, the site and the stories', () => {
  for (const path of [
    'typescript/wow-view-store/src/wowViewStore.ts',
    'typescript/wow-view-store/src/wowViewStore.ts',
    'typescript/wow-view-store/package.json',
  ])
    assert.deepEqual(
      on([path]),
      ['typescript', 'sdk', 'docs', 'storybook'],
      path,
    );
  assert.deepEqual(on(['typescript/wow-view-store/test/errors.test.ts']), [
    'typescript',
    'sdk',
  ]);
  assert.deepEqual(on(['typescript/wow-view-store/README.md']), [
    'docs',
    'packageDocs',
  ]);
  assert.deepEqual(
    on(['typescript/wow-view-engine/test/conformance/viewStoreConformance.ts']),
    ['typescript', 'viewEngine'],
  );
});

test('the version source runs the static checks', () => {
  assert.deepEqual(on(['gradle.properties']), ['typescript']);
});

test('the client, the generator and the generated clients the site compiles against', () => {
  assert.deepEqual(on(['typescript/wow-client/src/index.ts']), [
    'typescript',
    'sdk',
    'docs',
    'viewEngine',
    'storybook',
  ]);
  assert.deepEqual(on(['typescript/wow-generator/src/cli.ts']), [
    'typescript',
    'sdk',
    'docs',
  ]);
  assert.deepEqual(on(['examples/eshop/web/src/generated/basket/index.ts']), [
    'docs',
  ]);
  assert.deepEqual(on(['typescript/integration-test/test/a.test.ts']), [
    'typescript',
  ]);
});

test('view-engine and what it builds on run its suite, the stories and the site', () => {
  // view-engine doesn't depend on wow-react, so a wow-react change skips its suite.
  assert.deepEqual(on(['typescript/wow-react/src/index.ts']), [
    'typescript',
    'sdk',
    'docs',
    'storybook',
  ]);
  for (const path of [
    'typescript/wow-view-engine/src/index.ts',
    'typescript/wow-view-engine/docs/design/ui/layout.svg',
    'typescript/wow-view-engine/package.json',
  ])
    assert.deepEqual(
      on([path]),
      ['typescript', 'sdk', 'docs', 'viewEngine', 'storybook'],
      path,
    );
});

test('the other packages unit-test only when a package or view-engine source changes', () => {
  for (const path of [
    'typescript/wow-client/src/index.ts',
    'typescript/wow-react/src/index.ts',
    'typescript/wow-generator/src/cli.ts',
    'typescript/wow-ai-tools/src/index.ts',
    'typescript/wow-view-engine/src/index.ts',
    'typescript/new-package/src/index.ts',
  ])
    assert.ok(scopes([path]).sdk, path);
  for (const path of [
    'typescript/wow-view-engine/test/setup.ts',
    'typescript/storybook/stories/view-engine/Home.stories.tsx',
    'examples/eshop/web/src/generated/basket/index.ts',
    'gradle.properties',
    'eslint.config.js',
    '.github/workflows/typescript-storybook-browsers.yml',
  ]) {
    assert.ok(!scopes([path]).sdk, path);
  }
  for (const path of [
    'typescript/wow-view-engine/src/index.ts',
    'eslint.config.js',
  ])
    assert.ok(scopes([path]).typescript, path);
});

test('the stories run Storybook, the static checks and the site', () => {
  for (const path of [
    'typescript/storybook/stories/view-engine/Home.stories.tsx',
    'typescript/storybook/.storybook/main.ts',
    'typescript/storybook/package.json',
  ])
    assert.deepEqual(on([path]), ['typescript', 'docs', 'storybook'], path);
});

test("view-engine's Markdown alone runs only its format check and the tests that read it", () => {
  for (const path of [
    'typescript/wow-view-engine/docs/design/progress.md',
    'typescript/wow-view-engine/docs/design/ui/layout.md',
    'typescript/wow-view-engine/AGENTS.md',
  ])
    assert.deepEqual(on([path]), ['packageDocs', 'viewEngineDocs'], path);
});

test('package READMEs also run the site, which compiles their samples', () => {
  for (const path of [
    'typescript/wow-view-engine/README.md',
    'typescript/wow-view-engine/README.zh-CN.md',
  ])
    assert.deepEqual(
      on([path]),
      ['docs', 'packageDocs', 'viewEngineDocs'],
      path,
    );
  for (const path of [
    'typescript/wow-client/README.md',
    'typescript/wow-client/README.zh-CN.md',
    'typescript/wow-react/README.md',
    'typescript/wow-react/README.zh-CN.md',
    'typescript/wow-generator/README.md',
    'typescript/wow-generator/README.zh-CN.md',
    'typescript/wow-ai-tools/README.md',
    'typescript/wow-ai-tools/README.zh-CN.md',
  ])
    assert.deepEqual(on([path]), ['docs', 'packageDocs'], path);
});

test('the TypeScript Skills run the site, which checks their samples', () => {
  for (const path of [
    'skills/wow-view-definition/SKILL.md',
    'skills/wow-view-definition/references/choices.md',
    'skills/wow-view-host/references/actions.md',
    'skills/wow-client/SKILL.md',
    'skills/wow-client/references/generator.md',
  ])
    assert.deepEqual(on([path]), ['docs'], path);
  for (const path of [
    'skills/wow-view-host/evals/b74-view-host-run-early/prompt.md',
    'skills/wow-client/evals/a86-client-command/graders/skill-fired.md',
    'skills/wow-view-definition/agents/openai.yaml',
    'skills/wow-data-query/SKILL.md',
  ])
    assert.ok(none([path]), path);
});

test("the site's view-engine pages also run the tests that read them", () => {
  for (const path of [
    'documentation/docs/en/reference/typescript/wow-view-engine/store.md',
    'documentation/docs/zh/reference/typescript/wow-view-engine/issues.md',
    'documentation/docs/en/reference/typescript/wow-view-engine/symbols-ui.md',
    'documentation/docs/en/typescript/view-engine/theming.md',
    'documentation/docs/zh/typescript/view-engine/index.md',
  ])
    assert.deepEqual(on([path]), ['docs', 'viewEngineDocs'], path);
  for (const path of [
    'documentation/docs/en/reference/typescript/wow-view-store/index.md',
    'documentation/docs/en/typescript/generate.md',
  ])
    assert.deepEqual(on([path]), ['docs'], path);
});

test('documentation pages pinned by package unit tests select only their reading package (#7614)', () => {
  for (const path of [
    'documentation/docs/en/reference/json-values.md',
    'documentation/docs/zh/reference/json-values.md',
  ]) {
    assert.deepEqual(on([path]), ['sdk', 'docs'], path);
    assert.deepEqual(unitPackages([path]), ['wow-client'], path);
  }
  for (const path of [
    'documentation/docs/en/reference/typescript/wow-generator/programmatic-api.md',
    'documentation/docs/zh/reference/typescript/wow-generator/programmatic-api.md',
  ]) {
    assert.deepEqual(on([path]), ['sdk', 'docs'], path);
    assert.deepEqual(unitPackages([path]), ['wow-generator'], path);
  }
  for (const path of [
    'documentation/docs/en/reference/typescript/wow-view-store/index.md',
    'documentation/docs/en/guide/aggregates.md',
  ]) {
    assert.deepEqual(unitPackages([path]), [], path);
  }
});

test("every view-engine test that reads the site's pages is in test:docs", () => {
  // A site page alone runs only test:docs of the view engine's suite
  // (viewEngineDocs, above), so a test reading one outside it would not run
  // when that page changes — as the theming guide's token tables once were.
  const root = new URL('../../typescript/wow-view-engine/', import.meta.url);
  const testDocs = JSON.parse(
    readFileSync(new URL('package.json', root)),
  ).scripts['test:docs'].split(/\s+/);
  const readers = readdirSync(new URL('test/', root))
    .filter(name => name.endsWith('.test.ts'))
    .filter(name =>
      /documentation\/|fixtures\/themeDocs/.test(
        readFileSync(new URL(`test/${name}`, root), 'utf8'),
      ),
    );
  assert.ok(readers.includes('themeFiles.test.ts'), readers.join(', '));
  for (const name of readers)
    assert.ok(testDocs.includes(`test/${name}`), `test:docs misses ${name}`);
});

test('other Markdown under typescript/ alone runs only its format check', () => {
  for (const path of [
    'typescript/TODO.md',
    'typescript/AGENTS.md',
    'typescript/wow-client/docs/superpowers/plans/a.md',
    'typescript/wow-react/AGENTS.md',
    'typescript/integration-test/README.md',
    'typescript/storybook/README.md',
  ])
    assert.deepEqual(on([path]), ['packageDocs'], path);
});

test('Markdown next to code keeps everything the code runs', () => {
  const docs = 'typescript/wow-view-engine/docs/design/decisions.md';
  // The code's own scopes run the Markdown's checks: quality formats every
  // changed file and the view-engine suite includes test:docs.
  assert.deepEqual(on([docs, 'typescript/wow-view-engine/src/index.ts']), [
    'typescript',
    'sdk',
    'docs',
    'viewEngine',
    'storybook',
  ]);
  assert.deepEqual(on([docs, 'typescript/wow-client/src/index.ts']), [
    'typescript',
    'sdk',
    'docs',
    'viewEngine',
    'storybook',
  ]);
  // Code that leaves the view-engine suite off keeps the light docs tests.
  assert.deepEqual(on([docs, 'typescript/wow-generator/src/cli.ts']), [
    'typescript',
    'sdk',
    'docs',
    'viewEngineDocs',
  ]);
  assert.deepEqual(on([docs, 'documentation/docs/index.md']), [
    'docs',
    'packageDocs',
    'viewEngineDocs',
  ]);
  assert.deepEqual(on(['typescript/TODO.md', 'gradle.properties']), [
    'typescript',
  ]);
  // The order of paths does not matter.
  assert.deepEqual(
    on(['typescript/wow-view-engine/src/index.ts', docs]),
    on([docs, 'typescript/wow-view-engine/src/index.ts']),
  );
  assert.ok(all([docs, 'pnpm-lock.yaml']));
});

test('Storybook and the packages the site renders or compiles samples against build the site', () => {
  for (const path of [
    'typescript/storybook/stories/react/WowQueryHooks.stories.tsx',
    'typescript/wow-view-engine/src/index.ts',
    'typescript/wow-react/src/index.ts',
    'typescript/wow-client/src/index.ts',
    'typescript/wow-generator/src/cli.ts',
    'examples/eshop/web/src/generated/basket/index.ts',
  ])
    assert.ok(scopes([path]).docs, path);
  for (const path of [
    'typescript/integration-test/test/view-store/service.test.ts',
  ])
    assert.ok(!scopes([path]).docs, path);
});

test('Kotlin, Gradle, console and prose changes skip the TypeScript workflow jobs', () => {
  for (const path of [
    'test/tck/src/main/kotlin/Spec.kt',
    'deploy/ops/values.yaml',
    'platform/ops/console/src/main.tsx',
    'platform/ops/console/package.json',
    'config/detekt/detekt.yml',
    'gradlew.bat',
    'docs/superpowers/specs/a.md',
    'skills/wow-develop/SKILL.md',
    '.agents/skills/shadcn/SKILL.md',
    '.claude/skills/shadcn',
    'README.md',
    'AGENTS.md',
  ])
    assert.ok(none([path]), path);
});

test('frozen backend and protocol samples run the documentation build', () => {
  for (const path of [
    'backends/postgres/src/test/resources/frozen/postgres-ddl.sql',
    'backends/postgres/src/test/resources/frozen/postgres-rows.json',
    'backends/mongo/src/test/resources/frozen/mongo-documents.json',
    'backends/mongo/src/test/resources/frozen/mongo-indexes.json',
    'core/runtime/src/test/resources/protocols/state-event.json',
    'core/spi/src/test/resources/protocols/partitioner-golden.json',
  ]) {
    assert.deepEqual(on([path]), ['docs'], path);
    assert.ok(scopes([path]).jvm, path);
  }
});

test('Wow modules skip the TypeScript workflow jobs', () => {
  for (const path of [
    'api/api/src/main/kotlin/me/ahoo/wow/api/decide/Command.kt',
    'api/manifest/build.gradle.kts',
    'compiler/compiler/src/main/kotlin/me/ahoo/wow/compiler/model/ModelSource.kt',
    'compiler/gradle-plugin/src/functionalTest/kotlin/A.kt',
    'test/tck/src/main/kotlin/A.kt',
    'core/kernel/src/main/kotlin/A.kt',
    'backends/mongo/src/integrationTest/kotlin/A.kt',
    'backends/postgres/build.gradle.kts',
    'edge/http/src/main/kotlin/A.kt',
    'host/spring-boot/src/main/kotlin/A.kt',
    'migration/migrate-data/src/main/kotlin/A.kt',
    'test/architecture/src/test/kotlin/A.kt',
    'test/lease-spike/src/integrationTest/kotlin/A.kt',
    'edge/cosec/build.gradle.kts',
    'extensions/cosid/build.gradle.kts',
    'query/query/src/main/kotlin/A.kt',
    'backends/kafka/build.gradle.kts',
    'backends/clickhouse/src/main/kotlin/A.kt',
    'examples/eshop/catalog/catalog-domain/src/main/kotlin/A.kt',
    'examples/eshop/e2e/src/integrationTest/kotlin/A.kt',
    'examples/eshop/README.md',
    'examples/quickstart/src/main/kotlin/A.kt',
    'build-logic/wow-gradle-plugin/build.gradle.kts',
    'test/publication-consumer/catalog-api/build.gradle.kts',
  ])
    assert.ok(none([path]), path);
});

test('the modules, their tests, the platform and the root build run the JVM jobs', () => {
  for (const path of [
    'api/api/src/main/kotlin/me/ahoo/wow/api/decide/Command.kt',
    'compiler/gradle-plugin/src/functionalTest/kotlin/A.kt',
    'core/kernel/src/main/kotlin/A.kt',
    'backends/mongo/src/integrationTest/kotlin/A.kt',
    'edge/http/src/main/kotlin/A.kt',
    'host/spring-boot/src/main/kotlin/A.kt',
    'migration/migrate-data/build.gradle.kts',
    'platform/ops/ops-domain/src/main/kotlin/A.kt',
    'platform/view-store/view-store-server/manifest/baseline.json',
    'test/architecture/src/test/kotlin/A.kt',
    'test/routing-spike/src/integrationTest/kotlin/A.kt',
    'test/lease-spike/src/integrationTest/kotlin/A.kt',
    'test/test-dsl/src/main/kotlin/A.kt',
    'test/test-query/src/main/kotlin/A.kt',
    'test/test-spring-boot/src/main/kotlin/A.kt',
    'test/tck/src/main/kotlin/A.kt',
    'test/tck-containers/build.gradle.kts',
    'test/matrix/src/main/kotlin/A.kt',
    'test/simulation/src/main/kotlin/A.kt',
    // The coverage reports ci.yml uploads (coverageReport).
    'test/code-coverage-report/build.gradle.kts',
    'edge/cosec/src/main/kotlin/A.kt',
    'extensions/cosid/src/main/kotlin/A.kt',
    'query/query/src/main/kotlin/A.kt',
    'backends/kafka/src/main/kotlin/A.kt',
    'backends/clickhouse/build.gradle.kts',
    'examples/eshop/payment/payment-server/build.gradle.kts',
    'examples/eshop/e2e/build.gradle.kts',
    'examples/eshop/DX-GAPS.md',
    'examples/quickstart/build.gradle.kts',
    // The end-to-end benchmark against 9.x (D224): its 10.x side is in :check.
    'test/benchmarks/server/build.gradle.kts',
    'test/benchmarks/load/src/main/kotlin/A.kt',
    'test/benchmarks/harness/bench.sh',
    // The migration rehearsal's host is in :check too.
    'test/migration-rehearsal/build.gradle.kts',
    'test/spi-consumer/build.gradle.kts',
    'test/migration-rehearsal/rehearsal/rehearse.sh',
    'bom/bom/build.gradle.kts',
    'bom/dependencies/build.gradle.kts',
    'gradle/libs.versions.toml',
    'config/detekt/detekt.yml',
    'build.gradle.kts',
    'settings.gradle.kts',
    'gradle.properties',
    'gradlew',
    '.github/workflows/ci.yml',
    // An unknown path or a CI script runs everything.
    '.github/scripts/ci-scope.mjs',
    'new-directory/index.ts',
  ])
    assert.ok(scopes([path]).jvm, path);
  for (const path of [
    'typescript/wow-client/src/index.ts',
    'documentation/designs/00-architecture.md',
    'documentation/docs/en/guide/aggregates.md',
    'README.md',
    'codecov.yml',
    '.github/workflows/nightly.yml',
    // Platform frontend consoles and console-kit are not Gradle projects; their
    // own console jobs test them without triggering JVM shards.
    'platform/ops/console/src/main.tsx',
    'platform/analytics/catalog/console/src/main.tsx',
    'platform/analytics/insights/console/src/main.tsx',
    'platform/console-kit/src/index.ts',
  ])
    assert.ok(!scopes([path]).jvm, path);
  // A path keeps the scopes its rule gives it.
  assert.deepEqual(on(['gradle.properties']), ['typescript']);
  assert.ok(scopes(['.github/workflows/ci.yml']).workflows);
});

test('the view store client, what its suites import, the service and its modules run the contract', () => {
  for (const path of [
    'typescript/wow-view-store/src/wowViewStore.ts',
    'typescript/wow-view-store/package.json',
    'typescript/wow-client/src/index.ts',
    'typescript/wow-view-engine/src/index.ts',
    'typescript/wow-view-engine/test/conformance/viewStoreConformance.ts',
    'typescript/integration-test/test/view-store/engine.test.ts',
    'typescript/integration-test/vitest.config.ts',
    'typescript/integration-test/package.json',
    'platform/view-store/view-store-server/src/main/kotlin/A.kt',
    'platform/view-store/view-store-domain/build.gradle.kts',
    'api/api/src/main/kotlin/A.kt',
    'compiler/compiler/src/main/kotlin/A.kt',
    'core/kernel/src/main/kotlin/A.kt',
    'query/query-tck/src/main/kotlin/A.kt',
    'backends/postgres/src/main/kotlin/A.kt',
    'edge/http/src/main/kotlin/A.kt',
    'host/spring-boot/src/main/kotlin/A.kt',
    'test/tck/src/main/kotlin/A.kt',
    'test/test-dsl/src/main/kotlin/A.kt',
    'bom/dependencies/build.gradle.kts',
    'gradle/libs.versions.toml',
    'build.gradle.kts',
    'settings.gradle.kts',
    'gradle.properties',
    'gradlew',
    '.github/workflows/ci.yml',
    // An unknown path or a CI script runs everything.
    '.github/scripts/ci-scope.mjs',
    'new-directory/index.ts',
  ])
    assert.ok(scopes([path]).viewStoreContract, path);
  for (const path of [
    'typescript/wow-view-store/README.md',
    'typescript/wow-view-store/test/wowViewStore.test.ts',
    'typescript/wow-client/test/index.test.ts',
    'typescript/wow-view-engine/test/setup.ts',
    'typescript/wow-view-engine/README.md',
    'typescript/wow-react/src/index.ts',
    'typescript/wow-generator/src/cli.ts',
    'typescript/storybook/stories/view-engine/WowViewStore.test.stories.tsx',
    'typescript/integration-test/README.md',
    'platform/ops/ops-domain/src/main/kotlin/A.kt',
    'platform/view-store/README.md',
    'migration/migrate-data/build.gradle.kts',
    'extensions/cosid/src/main/kotlin/A.kt',
    'test/architecture/src/test/kotlin/A.kt',
    'examples/eshop/e2e/build.gradle.kts',
    'documentation/designs/00-architecture.md',
    '.github/workflows/package-deploy.yml',
  ])
    assert.ok(!scopes([path]).viewStoreContract, path);
  // A contract path keeps the scopes its rule gives it.
  assert.deepEqual(
    on(['platform/view-store/view-store-server/build.gradle.kts']),
    [],
  );
  assert.ok(
    scopes(['platform/view-store/view-store-server/build.gradle.kts']).jvm,
  );
});

test('the ops console, the ops service and what the console builds with run the ops-console jobs', () => {
  for (const path of [
    'platform/console-kit/src/index.ts',
    'platform/ops/console/src/main.tsx',
    'platform/ops/console/package.json',
    'platform/ops/ops-server/src/main/resources/application.yaml',
    'platform/ops/ops-server/manifest/baseline.json',
    'platform/ops/ops-domain/src/main/kotlin/A.kt',
    'typescript/wow-client/src/index.ts',
    'typescript/wow-generator/src/cli.ts',
    'typescript/wow-view-engine/src/index.ts',
    'typescript/wow-view-store/src/source.ts',
    'package.json',
    'pnpm-lock.yaml',
    'pnpm-workspace.yaml',
    'tsconfig.base.json',
    '.github/workflows/ci.yml',
    // An unknown path or a CI script runs everything.
    '.github/scripts/ci-scope.mjs',
    'new-directory/index.ts',
  ])
    assert.ok(scopes([path]).opsConsole, path);
  for (const path of [
    'platform/view-store/view-store-server/manifest/baseline.json',
    'typescript/wow-react/src/index.ts',
    'core/kernel/src/main/kotlin/A.kt',
    'README.md',
    '.github/workflows/package-deploy.yml',
  ])
    assert.ok(!scopes([path]).opsConsole, path);
  // The console's own path turns on no TypeScript scope and no JVM shards.
  assert.deepEqual(on(['platform/ops/console/src/main.tsx']), []);
  assert.ok(!scopes(['platform/ops/console/src/main.tsx']).jvm);
  assert.deepEqual(jvmShards(['platform/ops/console/src/main.tsx']), {
    checkShards: [],
    integrationShards: [],
  });
});

test('the catalog console, the catalog service and what the console builds with run the catalog-console jobs', () => {
  for (const path of [
    'platform/console-kit/src/index.ts',
    'platform/analytics/catalog/console/src/main.tsx',
    'platform/analytics/catalog/console/package.json',
    'platform/analytics/catalog/server/src/main/resources/application.yaml',
    'platform/analytics/catalog/server/manifest/baseline.json',
    'platform/analytics/catalog/domain/src/main/kotlin/A.kt',
    'typescript/wow-client/src/index.ts',
    'typescript/wow-view-engine/src/index.ts',
    'pnpm-lock.yaml',
    '.github/workflows/ci.yml',
    'new-directory/index.ts',
  ])
    assert.ok(scopes([path]).catalogConsole, path);
  for (const path of [
    'platform/ops/console/src/main.tsx',
    'core/kernel/src/main/kotlin/A.kt',
    'README.md',
    '.github/workflows/package-deploy.yml',
  ])
    assert.ok(!scopes([path]).catalogConsole, path);
  // The console's own path turns on no TypeScript scope and no JVM shards.
  assert.deepEqual(on(['platform/analytics/catalog/console/src/main.tsx']), []);
  assert.ok(!scopes(['platform/analytics/catalog/console/src/main.tsx']).jvm);
  assert.ok(
    !scopes(['platform/analytics/catalog/console/src/main.tsx']).opsConsole,
  );
});

test('the insights console, the insights server and what the console builds with run the insights-console job', () => {
  for (const path of [
    'platform/console-kit/src/index.ts',
    'platform/analytics/insights/console/src/main.tsx',
    'platform/analytics/insights/console/package.json',
    'platform/analytics/insights/server/src/main/resources/application.yaml',
    'typescript/wow-client/src/index.ts',
    'typescript/wow-view-engine/src/index.ts',
    'pnpm-lock.yaml',
    '.github/workflows/ci.yml',
    'new-directory/index.ts',
  ])
    assert.ok(scopes([path]).insightsConsole, path);
  for (const path of [
    'platform/ops/console/src/main.tsx',
    'platform/analytics/catalog/console/src/main.tsx',
    'core/kernel/src/main/kotlin/A.kt',
    'README.md',
    '.github/workflows/package-deploy.yml',
  ])
    assert.ok(!scopes([path]).insightsConsole, path);
  assert.deepEqual(
    on(['platform/analytics/insights/console/src/main.tsx']),
    [],
  );
  assert.ok(!scopes(['platform/analytics/insights/console/src/main.tsx']).jvm);
  assert.ok(
    !scopes(['platform/analytics/insights/console/src/main.tsx']).opsConsole,
  );
});

test("the Axon server's own paths and the catalog alone run its job, and nothing else", () => {
  for (const path of [
    'test/benchmarks/axon-server/build.gradle.kts',
    'test/benchmarks/axon-server/src/main/kotlin/me/ahoo/wow/benchmark/axon/BoundedCache.kt',
    'test/benchmarks/axon-server/src/test/kotlin/me/ahoo/wow/benchmark/axon/BoundedCacheTest.kt',
    'test/benchmarks/axon-server/inspect.sql',
    // Its JUnit BOM comes from the repository's catalog: a version bump there alone runs its job.
    'gradle/libs.versions.toml',
    // The workflow runs every job it defines.
    '.github/workflows/ci.yml',
    'new-directory/index.ts',
  ])
    assert.ok(scopes([path]).axonServer, path);
  for (const path of [
    'test/benchmarks/server/build.gradle.kts',
    'test/benchmarks/harness/bench.sh',
    'test/benchmarks/README.md',
    'core/kernel/src/main/kotlin/A.kt',
    'README.md',
    '.github/workflows/bench.yml',
  ])
    assert.ok(!scopes([path]).axonServer, path);
  // Outside the repository's Gradle build: no TypeScript scope, and not the JVM jobs.
  const server = scopes(['test/benchmarks/axon-server/src/main/kotlin/A.kt']);
  assert.deepEqual(
    on(['test/benchmarks/axon-server/src/main/kotlin/A.kt']),
    [],
  );
  assert.ok(!server.jvm && !server.architecture);
});

test('the migrate-data tool, its Kubernetes recipe and the workflow run the image job', () => {
  for (const path of [
    'migration/migrate-data/Dockerfile',
    'migration/migrate-data/build.gradle.kts',
    'migration/migrate-data/src/main/kotlin/me/ahoo/wow/migrate/MigrateData.kt',
    'migration/migrate-data/src/test/resources/image-smoke/migrate-data.json',
    'deploy/migrate-data/job/job.yaml',
    '.github/workflows/ci.yml',
    // An unknown path or a CI script runs everything.
    '.github/scripts/ci-scope.mjs',
    'new-directory/index.ts',
  ])
    assert.ok(scopes([path]).migrateDataImage, path);
  for (const path of [
    'core/kernel/src/main/kotlin/A.kt',
    'deploy/ops/values.yaml',
    'documentation/docs/en/migrate/data.md',
    '.github/workflows/image-deploy.yml',
    'test/migration-rehearsal/rehearsal/rehearse.sh',
  ])
    assert.ok(!scopes([path]).migrateDataImage, path);
  // The tool keeps the JVM jobs, and its recipe turns on no TypeScript scope.
  assert.ok(scopes(['migration/migrate-data/Dockerfile']).jvm);
  assert.deepEqual(on(['deploy/migrate-data/job/job.yaml']), []);
});

test('import, storage, rehearsal and view-store changes run the migration-hostile gate', () => {
  for (const path of [
    'migration/migrate-data/src/main/kotlin/me/ahoo/wow/migrate/MigrateData.kt',
    'migration/migrate-data/build.gradle.kts',
    'backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/log/MongoEventLog.kt',
    'backends/mongo/build.gradle.kts',
    'backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/snapshot/PostgresSnapshotStore.kt',
    'backends/postgres/build.gradle.kts',
    'test/migration-rehearsal/rehearsal/hostile.sh',
    'test/migration-rehearsal/rehearsal/rehearse.sh',
    'test/migration-rehearsal/rehearsal/seed-hostile.js',
    'test/migration-rehearsal/src/main/kotlin/A.kt',
    'platform/view-store/view-store-domain/src/main/kotlin/A.kt',
    'platform/view-store/view-store-server/manifest/baseline.json',
    'platform/view-store/view-store-server/build.gradle.kts',
    'core/kernel/src/main/kotlin/me/ahoo/wow/kernel/EventCodec.kt',
    'core/kernel/src/main/kotlin/me/ahoo/wow/kernel/StateSourcing.kt',
    'core/kernel/build.gradle.kts',
    'core/spi/src/main/kotlin/me/ahoo/wow/spi/Ddl.kt',
    'core/spi/src/main/kotlin/me/ahoo/wow/spi/StorageRefusedException.kt',
    'core/spi/src/main/kotlin/me/ahoo/wow/spi/access/Access.kt',
    'core/spi/src/main/kotlin/me/ahoo/wow/spi/json/WholeDecimals.kt',
    'core/spi/src/main/kotlin/me/ahoo/wow/spi/ledger/Ledger.kt',
    'core/spi/src/main/kotlin/me/ahoo/wow/spi/log/EventLog.kt',
    'core/spi/src/main/kotlin/me/ahoo/wow/spi/reservation/Reservation.kt',
    'core/spi/src/main/kotlin/me/ahoo/wow/spi/snapshot/SnapshotStore.kt',
    'core/spi/src/main/kotlin/me/ahoo/wow/spi/state/State.kt',
    'core/spi/src/main/kotlin/me/ahoo/wow/spi/store/Store.kt',
    'core/spi/build.gradle.kts',
    'core/runtime/src/main/kotlin/me/ahoo/wow/runtime/access/AccessSchema.kt',
    'core/runtime/src/main/kotlin/me/ahoo/wow/runtime/log/LogReader.kt',
    'core/runtime/src/main/kotlin/me/ahoo/wow/runtime/snapshot/SnapshotWriter.kt',
    'core/runtime/src/main/kotlin/me/ahoo/wow/runtime/store/StoreLayout.kt',
    'core/runtime/build.gradle.kts',
    'gradle/libs.versions.toml',
    'bom/dependencies/build.gradle.kts',
    'build.gradle.kts',
    'settings.gradle.kts',
    'gradle.properties',
    'gradlew',
    '.github/workflows/ci.yml',
    // An unknown path, a CI script, or dispatch (*) runs everything.
    '.github/scripts/ci-scope.mjs',
    'new-directory/index.ts',
    '*',
  ])
    assert.ok(scopes([path]).migrationHostile, path);
  for (const path of [
    'backends/clickhouse/src/main/kotlin/A.kt',
    'backends/elasticsearch/src/main/kotlin/A.kt',
    'backends/kafka/src/main/kotlin/A.kt',
    'backends/mongo/src/test/kotlin/A.kt',
    'backends/mongo/src/integrationTest/kotlin/A.kt',
    'backends/postgres/src/test/kotlin/A.kt',
    'migration/migrate-data/src/test/kotlin/A.kt',
    'migration/migrate-data/src/integrationTest/kotlin/A.kt',
    'platform/view-store/view-store-server/src/test/kotlin/A.kt',
    'platform/view-store/view-store-server/src/integrationTest/kotlin/A.kt',
    'core/kernel/src/test/kotlin/A.kt',
    'core/spi/src/main/kotlin/me/ahoo/wow/spi/auth/Auth.kt',
    'core/spi/src/test/kotlin/me/ahoo/wow/spi/log/EventLogTest.kt',
    'core/runtime/src/main/kotlin/me/ahoo/wow/runtime/command/CommandBus.kt',
    'core/runtime/src/test/kotlin/me/ahoo/wow/runtime/log/LogReaderTest.kt',
    'migration/migrate-data/README.md',
    'backends/postgres/README.md',
    'platform/view-store/README.md',
    'test/migration-rehearsal/README.md',
    'platform/ops/ops-domain/src/main/kotlin/A.kt',
    'edge/http/src/main/kotlin/A.kt',
    'documentation/docs/en/migrate/data.md',
    '.github/workflows/migration-rehearsal.yml',
  ])
    assert.ok(!scopes([path]).migrationHostile, path);

  const ci = readFileSync(
    new URL('../workflows/ci.yml', import.meta.url),
    'utf8',
  );
  assert.match(
    ci,
    /^ {6}migration-hostile: \$\{\{ steps\.scope\.outputs\.migrationHostile \}\}$/m,
  );
  assert.match(
    ci,
    /^ {2}migration-hostile:\n[\s\S]*?^ {4}if: needs\.scope\.outputs\.migration-hostile == 'true'$/m,
  );
  assert.match(
    ci,
    /^ {2}migration-hostile:\n[\s\S]*?V10_JAVA_HOME: \$\{\{ env\.JAVA_HOME_25_X64 \}\}\n +run: test\/migration-rehearsal\/rehearsal\/hostile\.sh$/m,
  );
  const gate = ci.split(/^ {2}ci-gate:$/m)[1] ?? '';
  assert.match(gate, /\bmigration-hostile,/);
});

test('the image platforms proof runs for what can change the images it proves', () => {
  for (const path of [
    '.github/workflows/image-deploy.yml',
    '.github/image-platforms/Dockerfile',
    '.github/workflows/ci.yml',
    // A Dockerfile the release pushes, a bump of its base image included (#9988).
    'migration/migrate-data/Dockerfile',
    'platform/ops/ops-server/Dockerfile',
    'platform/view-store/view-store-server/Dockerfile',
    'platform/analytics/catalog/server/Dockerfile',
    'platform/analytics/insights/server/Dockerfile',
    // An unknown path or a CI script runs everything.
    '.github/scripts/ci-scope.mjs',
    'new-directory/index.ts',
  ])
    assert.ok(scopes([path]).imagePlatforms, path);
  for (const path of [
    'deploy/eshop-basket/Dockerfile',
    'platform/ops/ops-server/src/main/kotlin/me/ahoo/wow/ops/server/OpsAuthorizer.kt',
    '.github/workflows/chart-deploy.yml',
    '.github/workflows/package-deploy.yml',
    'renovate.json',
    'deploy/ops/values.yaml',
  ])
    assert.ok(!scopes([path]).imagePlatforms, path);
  // Its Dockerfile turns on no TypeScript scope.
  assert.deepEqual(on(['.github/image-platforms/Dockerfile']), []);
});

test('the image pins are held on every pull request that can unpin an image', () => {
  for (const path of [
    'renovate.json',
    '.github/workflows/gitee-sync.yml',
    '.github/workflows/image-deploy.yml',
    '.github/workflows/bench.yml',
    '.github/ga-e2e/backends/postgres.yaml',
    '.github/ga-e2e/backends/mongodb/kustomization.yaml',
    '.github/ga-e2e/cluster.sh',
    '.github/image-platforms/Dockerfile',
    '.github/helm/umbrella/values.yaml',
    'deploy/mongodb/statefulset.yaml',
    'deploy/eshop-catalog/Dockerfile',
    'platform/ops/ops-server/Dockerfile',
    'migration/migrate-data/Dockerfile',
    'test/benchmarks/harness/compose.yml',
    'test/benchmarks/harness/bench.sh',
    'test/migration-rehearsal/rehearsal/kind/stores.yaml',
    'test/mongo-cluster/cluster.sh',
    'test/rc-drill/versions.env',
    // A CI script, the test among them, runs everything.
    '.github/scripts/workflow-images.test.mjs',
  ])
    assert.ok(scopes([path]).imagePins, path);
  for (const path of [
    'core/kernel/src/main/kotlin/A.kt',
    'typescript/wow-client/src/index.ts',
    'documentation/docs/en/operate/kubernetes.md',
    'test/benchmarks/load/src/main/kotlin/A.kt',
    'gradle/libs.versions.toml',
  ])
    assert.ok(!scopes([path]).imagePins, path);
});

test('isolated changes retain their relevant validation', () => {
  assert.deepEqual(on(['documentation/docs/index.md']), ['docs']);
  assert.deepEqual(
    on(['core/kernel/src/main/kotlin/A.kt', 'documentation/package.json']),
    ['docs'],
  );
  assert.deepEqual(
    on(['typescript/wow-react/src/index.ts', 'examples/README.md']),
    ['typescript', 'sdk', 'docs', 'storybook'],
  );
  assert.deepEqual(
    on(['typescript/wow-generator/src/cli.ts', 'typescript/storybook/a.ts']),
    ['typescript', 'sdk', 'docs', 'storybook'],
  );
  assert.ok(all(['README.md', 'pnpm-lock.yaml']));
  assert.ok(
    all(['core/kernel/src/main/kotlin/A.kt', 'new-directory/index.ts']),
  );
});

test('the command reads the diff and runs everything without a base', () => {
  const directory = mkdtempSync(join(tmpdir(), 'ci-scope-'));
  const git = (...args) =>
    execFileSync('git', args, { cwd: directory, encoding: 'utf8' }).trim();
  const run = env => {
    const output = join(directory, `output-${Math.random()}`);
    execFileSync(process.execPath, [script], {
      cwd: directory,
      env: { ...process.env, ...env, GITHUB_OUTPUT: output },
      stdio: 'pipe',
    });
    return readFileSync(output, 'utf8');
  };
  try {
    git('init', '-q');
    git('config', 'user.email', 'test@example.invalid');
    git('config', 'user.name', 'test');
    writeFileSync(join(directory, 'README.md'), 'base\n');
    git('add', '.');
    git('commit', '-qm', 'base');
    const base = git('rev-parse', 'HEAD');
    writeFileSync(join(directory, 'README.md'), 'changed\n');
    git('commit', '-qam', 'prose');
    const head = git('rev-parse', 'HEAD');

    const output = value =>
      [
        'typescript',
        'sdk',
        'docs',
        'viewEngine',
        'packageDocs',
        'viewEngineDocs',
        'storybook',
        'workflows',
      ]
        .map(key => `${key}=${value}\n`)
        .join('') +
      `package=${value}\n` +
      `jvm=${value}\n` +
      // The base case changes a README, which the design-ID rule reads.
      `architecture=true\n` +
      // The root README is not one the documented query examples' test reads.
      `documentedQueries=${value}\n` +
      `viewStoreContract=${value}\n` +
      `opsConsole=${value}\n` +
      `catalogConsole=${value}\n` +
      `insightsConsole=${value}\n` +
      `axonServer=${value}\n` +
      `migrateDataImage=${value}\n` +
      `migrationHostile=${value}\n` +
      `imagePlatforms=${value}\n` +
      `imagePins=${value}\n` +
      `helm=${value}\n` +
      `deployKeys=${value}\n` +
      `skills=${value}\n` +
      `unitPackages=${value ? '["wow-client","wow-react","wow-generator","wow-view-store","wow-ai-tools"]' : '[]'}\n` +
      `checkShards=${value ? '["host","apps","runtime","gradle-plugin","compiler","manifest-tools","rest"]' : '[]'}\n` +
      `integrationShards=${value ? '["eshop","host","platform","kafka-elasticsearch-clickhouse","mongo-postgres"]' : '[]'}\n`;
    assert.equal(run({ BASE_SHA: base, HEAD_SHA: head }), output(false));
    assert.equal(
      run({ BASE_SHA: '0'.repeat(40), HEAD_SHA: head }),
      output(true),
    );
    assert.equal(run({}), output(true));
    assert.throws(() => run({ BASE_SHA: 'missing-revision', HEAD_SHA: head }));
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
});

test('the tests of the CI scripts run on every pull request, whatever its scope', () => {
  const ci = readFileSync(
    new URL('../workflows/ci.yml', import.meta.url),
    'utf8',
  );
  const job = /^ {2}ci-scripts:\n((?: {4}.*\n|\n)+)/m.exec(ci)[1];
  assert.match(job, /run: npm run --silent test:ci-scripts$/m);
  assert.doesNotMatch(job, /^ +(?:if|needs|ref|continue-on-error):/m);
  assert.equal(
    JSON.parse(
      readFileSync(new URL('../../package.json', import.meta.url), 'utf8'),
    ).scripts['test:ci-scripts'],
    'node --test .github/scripts/*.test.mjs scripts/*.test.mjs',
  );
  // Nor do the triggers leave a change out.
  assert.doesNotMatch(
    /^on:\n((?: .*\n)+)/m.exec(ci)[1],
    /^ +(?:paths|paths-ignore|types):/m,
  );
  assert.match(
    /^ {2}ci-gate:\n[\s\S]*?needs:\s*\[([^\]]+)\]/m.exec(ci)[1],
    /\bci-scripts,/,
  );
  // Only there: no other job runs the whole suite a second time.
  assert.equal(ci.match(/test:ci-scripts/g).length, 1);
});

test('a pull request is scoped by the rules of its base commit, its own only adding to them', () => {
  const ci = readFileSync(
    new URL('../workflows/ci.yml', import.meta.url),
    'utf8',
  );
  const scope = /^ {2}scope:\n((?: {4}.*\n|\n)+)/m.exec(ci)[1];
  assert.doesNotMatch(scope, /continue-on-error/);
  assert.match(
    scope,
    /if: github\.event_name == 'pull_request'\n +env:\n +BASE_SHA: \$\{\{ github\.event\.pull_request\.base\.sha \}\}\n +run: git worktree add/,
  );
  assert.match(
    scope,
    /HEAD_ROOT: \$\{\{ github\.event_name == 'pull_request' && github\.workspace \|\| '' \}\}\n/,
  );
  assert.match(
    ci,
    /run: git worktree add --quiet --detach "\$RUNNER_TEMP\/base" "\$BASE_SHA"\n/,
  );
  assert.match(
    ci,
    /node "\$RULES\/\.github\/scripts\/ci-scope\.mjs"\n +grep -q '\^jvm=' "\$GITHUB_OUTPUT"\n/,
  );
  assert.match(
    ci,
    /RULES: \$\{\{ github\.event_name == 'pull_request' && format\('\{0\}\/base', runner\.temp\) \|\| github\.workspace \}\}/,
  );

  assert.deepEqual(
    union(
      { docs: true, sdk: false, jvm: false, checkShards: ['host', 'rest'] },
      { docs: false, sdk: true, jvm: false, checkShards: ['rest', 'new'] },
    ),
    { docs: true, sdk: true, jvm: false, checkShards: ['host', 'rest', 'new'] },
  );

  const directory = mkdtempSync(join(tmpdir(), 'ci-scope-base-'));
  const root = fileURLToPath(new URL('../../', import.meta.url));
  const base = join(directory, 'base');
  const head = join(directory, 'head');
  const scriptOf = tree => join(tree, '.github/scripts/ci-scope.mjs');
  const git = (...args) =>
    execFileSync('git', args, { cwd: head, encoding: 'utf8' }).trim();
  try {
    for (const tree of [base, head]) {
      mkdirSync(join(tree, '.github/workflows'), { recursive: true });
      cpSync(join(root, '.github/scripts'), join(tree, '.github/scripts'), {
        recursive: true,
      });
      for (const file of [
        '.github/workflows/ci.yml',
        'settings.gradle.kts',
        'build.gradle.kts',
      ])
        cpSync(join(root, file), join(tree, file));
    }
    // The pull request's rules: nothing for a change to the scripts or the
    // site, and the stories for one to the licence.
    const rules = readFileSync(scriptOf(head), 'utf8');
    writeFileSync(
      scriptOf(head),
      rules.replace(
        'const RULES = [\n',
        'const RULES = [\n  [/^(?:\\.github\\/scripts|documentation)\\//, []],\n  [/^LICENSE$/, [STORYBOOK]],\n',
      ),
    );
    assert.notEqual(readFileSync(scriptOf(head), 'utf8'), rules);
    // And a module of its own, which the base's tree does not have.
    appendFileSync(
      join(head, 'settings.gradle.kts'),
      '\ninclude(":brand-new")\nproject(":brand-new").projectDir = file("core/brand-new")\n',
    );
    git('init', '-q');
    git('config', 'user.email', 'test@example.invalid');
    git('config', 'user.name', 'test');
    git('add', '.');
    git('commit', '-qm', 'base');
    const before = git('rev-parse', 'HEAD');
    const scoped = path => {
      git('checkout', '-q', '--detach', before);
      mkdirSync(join(head, path, '..'), { recursive: true });
      appendFileSync(join(head, path), '\n// Changed.\n');
      git('add', path);
      git('commit', '-qm', path);
      const output = join(directory, 'output');
      rmSync(output, { force: true });
      execFileSync(process.execPath, [scriptOf(base)], {
        cwd: head,
        env: {
          ...process.env,
          BASE_SHA: before,
          HEAD_SHA: git('rev-parse', 'HEAD'),
          EVENT_NAME: 'pull_request',
          HEAD_ROOT: head,
          GITHUB_OUTPUT: output,
        },
      });
      return Object.fromEntries(
        readFileSync(output, 'utf8')
          .trimEnd()
          .split('\n')
          .map(line => line.split('=')),
      );
    };
    // What its own rules turn off stays on.
    const script = scoped('.github/scripts/ci-scope.mjs');
    assert.ok(
      ['typescript', 'docs', 'jvm', 'workflows'].every(
        key => script[key] === 'true',
      ),
      JSON.stringify(script),
    );
    assert.equal(scoped('documentation/docs/en/index.md').docs, 'true');
    // The shards are those of the pull request's modules, by the base's rules.
    assert.deepEqual(
      JSON.parse(
        scoped('core/brand-new/src/test/kotlin/NewTest.kt').checkShards,
      ),
      ['rest'],
    );
    assert.ok(JSON.parse(script.checkShards).includes('host'));
    // What they turn on is on, and nothing else.
    const licence = scoped('LICENSE');
    assert.deepEqual(
      Object.keys(licence).filter(key => licence[key] === 'true'),
      ['storybook'],
    );
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
});

test("a library's own tests, goldens and scripts rerun only that package", () => {
  for (const path of [
    'typescript/wow-client/test/dsl/filter.test.ts',
    'typescript/wow-client/test/golden/dsl-wire.json',
    'typescript/wow-client/scripts/api-report.mjs',
    'typescript/wow-react/test/requestStateTable.test.tsx',
    'typescript/wow-generator/test/openaiGolden.test.ts',
    'typescript/wow-generator/expected/demo-spec/types.ts',
  ])
    assert.deepEqual(on([path]), ['typescript', 'sdk'], path);
  assert.deepEqual(on(['typescript/wow-view-engine/test/setup.ts']), [
    'typescript',
    'viewEngine',
  ]);
  // The table both packages' doubleHolds answer reruns both (#9023).
  assert.deepEqual(
    on(['typescript/wow-client/test/fixtures/double-holds.json']),
    ['typescript', 'sdk', 'viewEngine'],
  );
  // Source still reaches everything built on it.
  assert.ok(scopes(['typescript/wow-client/src/index.ts']).viewEngine);
  assert.ok(scopes(['typescript/wow-generator/src/cli.ts']).docs);
});

test('the unit matrix reruns a package and the packages built on it', () => {
  const every = [
    'wow-client',
    'wow-react',
    'wow-generator',
    'wow-view-store',
    'wow-ai-tools',
  ];
  // The client's sources reach the hooks, the generator, the view store and
  // ai-tools, which import its dist; the generator's reach the view store too,
  // whose generated client is held to what it writes; view-engine sources reach
  // ai-tools; the others' reach only themselves.
  assert.deepEqual(unitPackages(['typescript/wow-client/src/index.ts']), every);
  assert.deepEqual(unitPackages(['typescript/wow-client/package.json']), every);
  assert.deepEqual(unitPackages(['typescript/wow-react/src/index.ts']), [
    'wow-react',
  ]);
  assert.deepEqual(unitPackages(['typescript/wow-generator/src/cli.ts']), [
    'wow-generator',
    'wow-view-store',
  ]);
  assert.deepEqual(
    unitPackages(['typescript/wow-view-store/src/wowViewStore.ts']),
    ['wow-view-store'],
  );
  assert.deepEqual(unitPackages(['typescript/wow-ai-tools/src/index.ts']), [
    'wow-ai-tools',
  ]);
  assert.deepEqual(unitPackages(['typescript/wow-view-engine/src/index.ts']), [
    'wow-ai-tools',
  ]);
  // A library's own tests, goldens and scripts rerun only that library.
  assert.deepEqual(
    unitPackages(['typescript/wow-client/test/dsl/filter.test.ts']),
    ['wow-client'],
  );
  assert.deepEqual(
    unitPackages([
      'typescript/wow-generator/expected/demo-spec/types.ts',
      'typescript/wow-react/test/requestStateTable.test.tsx',
    ]),
    ['wow-react', 'wow-generator'],
  );
  // The framework error table's snapshot (review R2.5-4), which
  // wow-client's tests read, reruns wow-client and runs the JVM jobs.
  const errorTable = 'api/manifest/src/test/resources/framework-errors.json';
  assert.deepEqual(unitPackages([errorTable]), ['wow-client']);
  assert.deepEqual(on([errorTable]), ['sdk']);
  assert.ok(scopes([errorTable]).jvm);
  // So do the shared client parity tables both clients hold.
  for (const shared of [
    'edge/client/src/test/resources/settled-commands.json',
    'edge/client/src/test/resources/command-answers.json',
    'edge/client/src/test/resources/retry-backoff.json',
    'edge/client/src/test/resources/path-segments.json',
    'edge/client/src/test/resources/same-origin-paths.json',
  ]) {
    assert.deepEqual(unitPackages([shared]), ['wow-client']);
    assert.deepEqual(on([shared]), ['sdk']);
    assert.ok(scopes([shared]).jvm);
  }
  // The same-origin paths table is also read by the console config tests and,
  // beside :client that owns it, by the platform JVM modules (:console-relay
  // and :analytics-insights-server).
  {
    const sameOrigin = 'edge/client/src/test/resources/same-origin-paths.json';
    assert.equal(scopes([sameOrigin]).opsConsole, true);
    assert.equal(scopes([sameOrigin]).catalogConsole, true);
    const expectedShards = new Set([
      ...jvmShards(['edge/client/src/test/resources/check.txt']).checkShards,
      ...jvmShards(['platform/console-relay/src/test/resources/check.txt'])
        .checkShards,
      ...jvmShards([
        'platform/analytics/insights/server/src/test/resources/check.txt',
      ]).checkShards,
    ]);
    const actualShards = new Set(jvmShards([sameOrigin]).checkShards);
    for (const shard of expectedShards) {
      assert.ok(
        actualShards.has(shard),
        `${sameOrigin} must select check shard ${shard}`,
      );
    }
  }
  // The sources of :query-api, a directory wow-client's wowConformance.test.ts
  // reads whole, rerun wow-client and run the JVM jobs.
  const queryRule =
    'api/query-api/src/main/kotlin/me/ahoo/wow/api/query/AggregationQuery.kt';
  assert.deepEqual(unitPackages([queryRule]), ['wow-client']);
  assert.deepEqual(on([queryRule]), ['sdk']);
  assert.ok(scopes([queryRule]).jvm);
  // The view store service's Manifest baseline, which wow-view-store's
  // generated clients are held to, reruns wow-view-store and the JVM jobs.
  const viewStoreBaseline =
    'platform/view-store/view-store-server/manifest/baseline.json';
  assert.deepEqual(unitPackages([viewStoreBaseline]), ['wow-view-store']);
  assert.ok(scopes([viewStoreBaseline]).sdk);
  assert.ok(scopes([viewStoreBaseline]).jvm);
  // So does the service's ViewStoreContext.kt, whose reserved ids
  // wow-view-store's are held to (test/paths.test.ts).
  const viewStoreContext =
    'platform/view-store/view-store-api/src/main/kotlin/me/ahoo/wow/viewstore/api/ViewStoreContext.kt';
  assert.deepEqual(unitPackages([viewStoreContext]), ['wow-view-store']);
  assert.ok(scopes([viewStoreContext]).sdk);
  assert.ok(scopes([viewStoreContext]).jvm);
  // The Manifest of computed inputs, which edge/openapi's InputComponentsTest
  // and wow-generator's test/probes/inputParity.test.ts both read, reruns
  // wow-generator and the JVM jobs.
  const computedInputs =
    'edge/openapi/src/test/resources/computed-inputs/manifest.json';
  assert.deepEqual(unitPackages([computedInputs]), ['wow-generator']);
  assert.ok(scopes([computedInputs]).sdk);
  assert.ok(scopes([computedInputs]).jvm);
  // An eShop service's Manifest baseline, of which wow-generator's
  // test/manifests/eshop-*.json are copies held to it, reruns wow-generator
  // and the JVM jobs.
  const eshopBaseline =
    'examples/eshop/inventory/inventory-server/manifest/baseline.json';
  assert.deepEqual(unitPackages([eshopBaseline]), ['wow-generator']);
  assert.ok(scopes([eshopBaseline]).sdk);
  assert.ok(scopes([eshopBaseline]).jvm);
  // What manifest-tools' schema writer wrote, whose shapes and keywords
  // wow-generator's tests read, reruns wow-generator and the JVM jobs.
  for (const writer of [
    'compiler/manifest-tools/src/test/resources/writer-shapes/keywords.json',
    'compiler/manifest-tools/src/test/resources/query-keywords/sealed-state.defs.json',
    'compiler/manifest-tools/src/test/resources/dialect/golden/CsBean.json',
  ]) {
    assert.deepEqual(unitPackages([writer]), ['wow-generator'], writer);
    assert.ok(scopes([writer]).sdk, writer);
    assert.ok(scopes([writer]).jvm, writer);
  }
  assert.deepEqual(
    jvmShards([
      'compiler/manifest-tools/src/test/resources/dialect/golden/CsBean.json',
    ]).checkShards,
    ['apps', 'manifest-tools', 'rest'],
  );
  // Whatever else turns the sdk scope on reruns them all.
  for (const path of [
    '.github/workflows/ci.yml',
    'pnpm-lock.yaml',
    'typescript/new-package/src/index.ts',
    'new-directory/index.ts',
  ])
    assert.deepEqual(unitPackages([path]), every, path);
  // No package without the sdk scope, and a package whenever it is on: the
  // matrix is never empty for a job that runs.
  for (const path of [
    'typescript/wow-view-engine/test/setup.ts',
    'typescript/wow-react/README.md',
    'typescript/storybook/stories/view-engine/Home.stories.tsx',
    'core/kernel/src/main/kotlin/A.kt',
  ])
    assert.deepEqual(unitPackages([path]), [], path);
  for (const paths of [
    ['typescript/wow-react/README.md', 'typescript/wow-react/src/index.ts'],
    ['typescript/wow-view-engine/src/index.ts', 'eslint.config.js'],
  ])
    assert.equal(unitPackages(paths).length > 0, scopes(paths).sdk, paths);
});

test('a path inside a published package runs the Package job without the unit matrix', () => {
  for (const path of [
    'typescript/wow-view-engine/README.md',
    'typescript/wow-view-engine/test/setup.ts',
    'typescript/wow-react/README.md',
    'typescript/wow-ai-tools/README.md',
  ]) {
    assert.ok(scopes([path]).package, path);
    assert.ok(!scopes([path]).sdk, path);
    assert.deepEqual(unitPackages([path]), [], path);
  }
  // Whatever turns sdk on runs it too; a package nobody publishes does not.
  for (const path of [
    'typescript/wow-client/src/index.ts',
    'pnpm-lock.yaml',
    'new-directory/index.ts',
  ])
    assert.ok(scopes([path]).package, path);
  for (const path of [
    'typescript/storybook/stories/view-engine/Home.stories.tsx',
    'typescript/integration-test/test/view-store/wowViewStore.test.ts',
    'typescript/AGENTS.md',
    'core/kernel/src/main/kotlin/A.kt',
    'documentation/docs/en/index.md',
  ])
    assert.ok(!scopes([path]).package, path);
});

// A test that reads a file outside its package (a service's Manifest baseline,
// a Kotlin source it is held to, another package's build) must run when that
// file changes: #4715 changed the view store's baseline, and wow-view-store's
// generated-client test, which the change never ran, broke on v10. Each
// consumer's test files are scanned for the repository paths they name.
test('a change the design-ID rule reads runs the architecture rules, unless the JVM jobs do', () => {
  // What DesignIdRule.designIdScope reads that no JVM path covers: the user
  // documentation, the reference pages a TypeScript change regenerates from
  // its TSDoc, and every README outside test/ and a package's docs/design.
  for (const path of [
    'documentation/docs/en/reference/typescript/wow-view-engine/symbols-react.md',
    'documentation/docs/zh/guide/aggregates.md',
    'typescript/wow-view-engine/README.md',
    'typescript/wow-client/README.md',
    'README.md',
    'deploy/eshop/README.md',
  ]) {
    assert.ok(scopes([path]).architecture, path);
    assert.ok(!scopes([path]).jvm, path);
  }
  // A TypeScript source the rule doesn't read: its TSDoc reaches the rule
  // through the reference pages it regenerates, which the change carries.
  for (const path of [
    'typescript/wow-view-engine/src/runtime/referenceLabels.ts',
    'typescript/wow-view-engine/README.zh-CN.md',
    'documentation/designs/00-architecture.md',
    'documentation/designs/README.md',
    'documentation/docs/public/logo.svg',
    'typescript/wow-view-engine/docs/design/README.md',
    'test/benchmarks/README.md',
    'skills/wow-migrate/evals/README.md',
  ])
    assert.ok(!scopes([path]).architecture, path);
  // `:check` runs it with the JVM jobs, so the light job stays off.
  const both = scopes(['core/runtime/src/main/kotlin/A.kt', 'README.md']);
  assert.ok(both.jvm && !both.architecture);
  // The workflow defines the job, so a change to it runs everything.
  assert.ok(scopes(['.github/workflows/ci.yml']).jvm);
});

test('a query example DocumentedQueriesTest reads runs it, unless the JVM jobs do', () => {
  // What the test reads that no JVM path covers: the user documentation, the
  // skills (their evals too), the platform console READMEs, and the READMEs
  // under typescript/ and examples/.
  for (const path of [
    'documentation/docs/en/guide/query.md',
    'documentation/docs/zh/reference/typescript/wow-client/index.md',
    'skills/wow-data-query/SKILL.md',
    'skills/wow-client/evals/a104-view-definition-vs-client/prompt.md',
    'skills/README.md',
    'typescript/wow-client/README.md',
    'typescript/README.md',
    'examples/README.md',
    'platform/ops/console/README.md',
    'platform/analytics/catalog/console/README.md',
    'platform/analytics/insights/console/README.md',
    'platform/console-kit/README.md',
  ]) {
    assert.ok(scopes([path]).documentedQueries, path);
    assert.ok(!scopes([path]).jvm, path);
  }
  // The migration pages (9.x queries on purpose), the READMEs it leaves out,
  // and what is not a page.
  for (const path of [
    'documentation/docs/en/migrate/http-and-clients.md',
    'documentation/docs/zh/migrate/data.md',
    'skills/wow-migrate/SKILL.md',
    'typescript/wow-client/README.zh-CN.md',
    'README.md',
    'deploy/eshop/README.md',
    'test/benchmarks/README.md',
    'documentation/designs/00-architecture.md',
    'documentation/docs/public/logo.svg',
    'skills/plugins.json',
  ])
    assert.ok(!scopes([path]).documentedQueries, path);
  // A skill is no page the design-ID rule reads: the job runs for the query
  // examples alone.
  const skill = scopes(['skills/wow-data-query/SKILL.md']);
  assert.ok(skill.documentedQueries && !skill.architecture);
  // `:check` runs it with the JVM jobs (a README under a JVM platform service
  // or the eShop is a JVM path), so the light job stays off.
  for (const paths of [
    ['core/runtime/src/main/kotlin/A.kt', 'skills/wow-client/SKILL.md'],
    ['platform/ops/README.md'],
    ['examples/eshop/README.md'],
  ]) {
    const both = scopes(paths);
    assert.ok(both.jvm && !both.documentedQueries, paths.join(', '));
  }
});

// The pages the test reads, from its own source: a directory it adds, or a
// page it stops leaving out, must keep a docs-only change running it.
test('every page DocumentedQueriesTest reads runs it or the JVM jobs', () => {
  const root = new URL('../../', import.meta.url).pathname;
  const source = readFileSync(
    join(
      root,
      'edge/http/src/test/kotlin/me/ahoo/wow/http/query/DocumentedQueriesTest.kt',
    ),
    'utf8',
  );
  const list = pattern => {
    const match = source.match(pattern);
    assert.ok(match, `${pattern} no longer matches the test's source`);
    return [...match[1].matchAll(/"([^"]+)"/g)].map(([, value]) => value);
  };
  const markdown = list(
    /listOf\(([^)]*)\)\.flatMap \{ dir -> File\(root, dir\)\.walk\(\)\.filter \{ it\.extension == "md" \}/,
  );
  const readmes = list(
    /listOf\(([^)]*)\)\.flatMap \{ dir ->\s*File\(root, dir\)\.walk\(\)\.onEnter/,
  );
  const migration = list(/val MIGRATION = listOf\(([^)]*)\)/);
  assert.deepEqual(markdown, ['documentation/docs', 'skills']);
  assert.deepEqual(readmes, ['examples', 'platform', 'typescript']);
  const read = execFileSync('git', ['ls-files'], {
    cwd: root,
    encoding: 'utf8',
  })
    .split('\n')
    .filter(
      path =>
        (markdown.some(dir => path.startsWith(`${dir}/`)) &&
          path.endsWith('.md')) ||
        (readmes.some(dir => path.startsWith(`${dir}/`)) &&
          /(?:^|\/)README\.md$/.test(path)),
    )
    .filter(path => !migration.some(part => `/${path}`.includes(part)));
  assert.ok(
    read.length >= 50,
    `only ${read.length} pages found; the scan broke`,
  );
  const missed = read.filter(path => {
    const scope = scopes([path]);
    return !scope.documentedQueries && !scope.jvm;
  });
  assert.deepEqual(missed, []);
});

test('every source a TypeScript test reads selects its job', () => {
  const root = new URL('../../', import.meta.url).pathname;
  const tracked = new Set(
    execFileSync('git', ['ls-files'], { cwd: root, encoding: 'utf8' })
      .split('\n')
      .filter(Boolean),
  );
  const unit = name => path => unitPackages([path]).includes(name);
  const consumers = [
    ['typescript/wow-client', unit('wow-client')],
    ['typescript/wow-react', unit('wow-react')],
    ['typescript/wow-generator', unit('wow-generator')],
    ['typescript/wow-view-store', unit('wow-view-store')],
    ['typescript/wow-ai-tools', unit('wow-ai-tools')],
    [
      'typescript/wow-view-engine',
      path =>
        scopes([path]).viewEngine ||
        (path.startsWith('documentation/') && scopes([path]).viewEngineDocs),
    ],
    ['typescript/storybook', path => scopes([path]).storybook],
    ['documentation/test', path => scopes([path]).docs],
    ['platform/ops/console', path => scopes([path]).opsConsole],
    [
      'platform/analytics/catalog/console',
      path => scopes([path]).catalogConsole,
    ],
    [
      'platform/analytics/insights/console',
      path => scopes([path]).insightsConsole,
    ],
    ['examples/eshop/web', path => scopes([path]).jvm || scopes([path]).sdk],
  ];
  const TOP =
    /^(?:api|compiler|core|query|backends|edge|host|extensions|migration|platform|examples?|typescript|test|documentation|skills|deploy)\//;
  const LITERAL = /['"`]([^'"`\n$]+\.[a-z]{2,5})['"`]/g;
  const TEMPLATE = /`([^`\n]*\$\{[^`\n]*\.[a-z]{2,5})`/g;
  const DIR_TEMPLATE = /`([^`\n]*\/)\$\{[^}]+\}`/g;
  const TEST = /(?:^|\/)(?:test|e2e)\/|\.test\.[cm]?[jt]sx?$/;
  const problems = [];
  let reads = 0;
  let templateReads = 0;
  const escapeRegex = text => text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const expandTemplate = (file, dir, raw) => {
    const placeholder = raw.replace(/\$\{[^}]+\}/g, '__SEG__');
    const candidates = placeholder.startsWith('.')
      ? [...new Set([join(file, '..', placeholder), join(dir, placeholder)])]
      : TOP.test(placeholder)
        ? [placeholder]
        : [];
    const matched = new Set();
    for (const candidate of candidates) {
      if (candidate.startsWith(`${dir}/`) || candidate.startsWith('..'))
        continue;
      const pattern = new RegExp(
        `^${escapeRegex(candidate).replace(/__SEG__/g, '[^/]+')}$`,
      );
      for (const path of tracked) {
        if (!path.startsWith(`${dir}/`) && pattern.test(path))
          matched.add(path);
      }
    }
    return [...matched];
  };
  for (const [dir, runs] of consumers) {
    const files = [...tracked].filter(
      file =>
        file.startsWith(`${dir}/`) &&
        TEST.test(file) &&
        /\.[cm]?[jt]sx?$/.test(file) &&
        !file.includes('/src/generated/'),
    );
    for (const file of files) {
      // Code only: a comment naming a path reads nothing.
      const source = readFileSync(join(root, file), 'utf8')
        .replace(/\/\*[\s\S]*?\*\//g, '')
        .replace(/(^|[^:])\/\/.*$/gm, '$1');
      const literals = [...source.matchAll(LITERAL)].map(([, lit]) => lit);
      for (const literal of literals) {
        const candidates = literal.startsWith('.')
          ? [...new Set([join(file, '..', literal), join(dir, literal)])]
          : TOP.test(literal)
            ? [literal]
            : [];
        for (const rawPath of candidates) {
          // Another package's build: its sources.
          const path = rawPath.replace(
            /^(typescript\/[^/]+)\/dist\/.*/,
            '$1/src/index.ts',
          );
          if (path.startsWith(`${dir}/`) || !tracked.has(path)) continue;
          reads++;
          if (!runs(path)) problems.push(`${file} reads ${path}`);
        }
      }
      for (const [, template] of source.matchAll(TEMPLATE)) {
        for (const path of expandTemplate(file, dir, template)) {
          templateReads++;
          if (!runs(path)) problems.push(`${file} reads ${path}`);
        }
      }
      for (const [, prefix] of source.matchAll(DIR_TEMPLATE)) {
        const baseCandidates = prefix.startsWith('.')
          ? [...new Set([join(file, '..', prefix), join(dir, prefix)])]
          : TOP.test(prefix)
            ? [prefix]
            : [];
        for (const base of baseCandidates) {
          if (base.startsWith(`${dir}/`) || base.startsWith('..')) continue;
          for (const literal of literals) {
            if (literal.startsWith('.') || literal.startsWith('/')) continue;
            const path = join(base, literal);
            if (path.startsWith(`${dir}/`) || !tracked.has(path)) continue;
            templateReads++;
            if (!runs(path)) problems.push(`${file} reads ${path}`);
          }
        }
      }
    }
  }
  assert.ok(reads >= 5, `only ${reads} reads found; the scan broke`);
  assert.ok(
    templateReads >= 5,
    `only ${templateReads} template-literal reads found; the scan broke`,
  );
  assert.deepEqual(problems, []);
});

test('every TypeScript JSON fixture read by Kotlin tests or Gradle builds runs JVM checks', () => {
  const root = new URL('../../', import.meta.url).pathname;
  const tracked = new Set(
    execFileSync('git', ['ls-files'], { cwd: root, encoding: 'utf8' })
      .split('\n')
      .filter(Boolean),
  );
  const settings = readFileSync(join(root, 'settings.gradle.kts'), 'utf8');
  const dirs = new Map();
  for (const m of settings.matchAll(/include\("(:[^"]+)"\)/g)) {
    dirs.set(m[1], m[1].slice(1));
  }
  for (const m of settings.matchAll(
    /project\("(:[^"]+)"\)\.projectDir\s*=\s*file\("([^"]+)"\)/g,
  )) {
    dirs.set(m[1], m[2]);
  }
  const dirEntries = [...dirs.entries()].sort(
    (a, b) => b[1].length - a[1].length,
  );

  const kotlinAndGradle = [...tracked].filter(
    file =>
      (/\/src\/(?:test|integrationTest|functionalTest)\/.*\.kt$/.test(file) ||
        /(?:^|\/)build\.gradle\.kts$/.test(file)) &&
      !file.startsWith('test/benchmarks/axon-server/'),
  );

  const SLASH_PATH = /"(typescript\/[^"\n]+\.json)"/g;
  const SEGMENT_CALL =
    /(?:Path\.of|resolve|File)\s*\(([^)]*"typescript"[^)]*\.json"[^)]*)\)/g;
  const STRING_LIT = /"([^"\n]+)"/g;

  const found = new Map();
  const addRef = (fixture, reader) => {
    if (!tracked.has(fixture)) return;
    if (!found.has(fixture)) found.set(fixture, new Set());
    found.get(fixture).add(reader);
  };

  for (const file of kotlinAndGradle) {
    const source = readFileSync(join(root, file), 'utf8')
      .replace(/\/\*[\s\S]*?\*\//g, '')
      .replace(/(^|[^:])\/\/.*$/gm, '$1');
    for (const [, path] of source.matchAll(SLASH_PATH)) {
      addRef(path, file);
    }
    for (const [, args] of source.matchAll(SEGMENT_CALL)) {
      const parts = [...args.matchAll(STRING_LIT)].map(([, lit]) => lit);
      const start = parts.indexOf('typescript');
      if (start !== -1) {
        const path = parts.slice(start).join('/');
        if (path.endsWith('.json')) addRef(path, file);
      }
    }
  }

  assert.deepEqual(
    [...KOTLIN_TS_FIXTURES.keys()].sort(),
    [...found.keys()].sort(),
    'KOTLIN_TS_FIXTURES must match the exact set of Kotlin-read TypeScript JSON fixtures',
  );
  const problems = [];
  for (const [fixture, readers] of found) {
    if (!scopes([fixture]).jvm) {
      problems.push(
        `${fixture} (read by ${[...readers].join(', ')}) has jvm=false`,
      );
      continue;
    }
    const shards = new Set(jvmShards([fixture]).checkShards);
    for (const reader of readers) {
      const entry = dirEntries.find(([, dir]) => reader.startsWith(`${dir}/`));
      if (!entry) continue;
      const [proj, dir] = entry;
      // The reader's own shard: a Kotlin source would select :architecture's too.
      const expected = jvmShards([
        `${dir}/src/test/resources/check.txt`,
      ]).checkShards;
      for (const shard of expected) {
        if (!shards.has(shard)) {
          problems.push(
            `${fixture} misses check shard '${shard}' for ${reader} (${proj})`,
          );
        }
      }
    }
  }
  assert.deepEqual(problems, []);
});

test('every external fixture read by Kotlin tests is declared as a portable Gradle test input', () => {
  const root = new URL('../../', import.meta.url).pathname;
  const settings = readFileSync(join(root, 'settings.gradle.kts'), 'utf8');
  const dirs = new Map();
  for (const m of settings.matchAll(/include\("(:[^"]+)"\)/g)) {
    dirs.set(m[1], m[1].slice(1));
  }
  for (const m of settings.matchAll(
    /project\("(:[^"]+)"\)\.projectDir\s*=\s*file\("([^"]+)"\)/g,
  )) {
    dirs.set(m[1], m[2]);
  }

  const stripComments = source =>
    source.replace(/"(?:\\.|[^"\\])*"|\/\*[\s\S]*?\*\/|\/\/.*$/gm, match =>
      match.startsWith('"') ? match : '',
    );

  const advanceBalanced = (text, startIndex, openCh, closeCh) => {
    let i = startIndex;
    let depth = 1;
    let inString = false;
    while (i < text.length && depth > 0) {
      const ch = text[i++];
      if (inString) {
        if (ch === '\\') i++;
        else if (ch === '"') inString = false;
        continue;
      }
      if (ch === '"') inString = true;
      else if (ch === openCh) depth++;
      else if (ch === closeCh) depth--;
    }
    return i;
  };

  const extractTaskBodies = (clean, taskName) => {
    const escaped = taskName.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const header = new RegExp(
      `\\btasks\\.(?:named(?:<[^>]+>)?\\(\\s*"${escaped}"\\s*\\)|${escaped}\\b|withType<Test>\\(\\)\\.configureEach)\\s*\\{`,
      'g',
    );
    const bodies = [];
    for (const match of clean.matchAll(header)) {
      const bodyStart = match.index + match[0].length;
      const bodyEnd = advanceBalanced(clean, bodyStart, '{', '}');
      bodies.push(clean.slice(bodyStart, bodyEnd - 1));
    }
    return bodies;
  };

  const extractInputBlocks = (source, taskName) => {
    const clean = stripComments(source);
    const blocks = [];
    const startPattern = /\binputs\.(?:files?|dir)\s*\(/g;
    for (const body of extractTaskBodies(clean, taskName)) {
      for (const match of body.matchAll(startPattern)) {
        let i = advanceBalanced(body, match.index + match[0].length, '(', ')');
        while (i < body.length) {
          const rest = body.slice(i);
          const chain = rest.match(/^\s*\.\w+\s*\(/);
          if (!chain) break;
          i = advanceBalanced(body, i + chain[0].length, '(', ')');
        }
        blocks.push(body.slice(match.index, i));
      }
    }
    return blocks;
  };

  const extractExcludeLiterals = block => {
    const excludes = [];
    for (const match of block.matchAll(/\bexclude\s*\(/g)) {
      const end = advanceBalanced(
        block,
        match.index + match[0].length,
        '(',
        ')',
      );
      const args = block.slice(match.index + match[0].length, end - 1);
      for (const lit of args.matchAll(/"([^"\n]+)"/g)) {
        excludes.push(lit[1]);
      }
    }
    return excludes;
  };

  const readInputBlocks = (proj, taskName = 'test') => {
    const dir = dirs.get(proj);
    assert.ok(dir, `unknown Gradle project ${proj} in settings.gradle.kts`);
    const buildFile = join(root, dir, 'build.gradle.kts');
    return {
      buildPath: `${dir}/build.gradle.kts`,
      blocks: extractInputBlocks(readFileSync(buildFile, 'utf8'), taskName),
    };
  };

  const problems = [];

  for (const [fixture, projects] of KOTLIN_TS_FIXTURES) {
    for (const proj of projects) {
      const { buildPath, blocks } = readInputBlocks(proj, 'test');
      const declared = blocks.some(
        block =>
          block.includes(`"${fixture}"`) &&
          block.includes('PathSensitivity.RELATIVE'),
      );
      if (!declared) {
        problems.push(
          `${buildPath} (${proj}:test) must declare ${fixture} as a RELATIVE Gradle test input`,
        );
      }
    }
  }

  // Extra cross-module external test inputs outside KOTLIN_TS_FIXTURES:
  // 1. :migrate-data DocumentationSamplesTest reads deploy/migrate-data/{migrate-data.json,migration-map.json,job/job.yaml}
  {
    const { buildPath, blocks } = readInputBlocks(':migrate-data', 'test');
    for (const file of [
      'migrate-data.json',
      'migration-map.json',
      'job/job.yaml',
    ]) {
      const declared = blocks.some(
        block =>
          block.includes('PathSensitivity.RELATIVE') &&
          ((block.includes('"deploy/migrate-data"') &&
            block.includes(`"${file}"`)) ||
            block.includes(`"deploy/migrate-data/${file}"`)),
      );
      if (!declared) {
        problems.push(
          `${buildPath} (:migrate-data:test) must declare deploy/migrate-data/${file} as a RELATIVE Gradle test input`,
        );
      }
    }
  }

  // 2. :quickstart ServiceNameTest reads documentation/docs/{en,zh}/start/quickstart.md
  {
    const { buildPath, blocks } = readInputBlocks(':quickstart', 'test');
    for (const locale of ['en', 'zh']) {
      const rel = `${locale}/start/quickstart.md`;
      const declared = blocks.some(
        block =>
          block.includes('PathSensitivity.RELATIVE') &&
          ((block.includes('"documentation/docs"') &&
            (block.includes(`"${rel}"`) ||
              block.includes('"*/start/quickstart.md"'))) ||
            block.includes(`"documentation/docs/${rel}"`)),
      );
      if (!declared) {
        problems.push(
          `${buildPath} (:quickstart:test) must declare documentation/docs/${rel} as a RELATIVE Gradle test input`,
        );
      }
    }
  }

  // 3. :ops-server TopologyContextsTest walks **/manifest/baseline.json across the repository
  {
    const { buildPath, blocks } = readInputBlocks(':ops-server', 'test');
    const block = blocks.find(
      candidate =>
        candidate.includes('PathSensitivity.RELATIVE') &&
        candidate.includes('"**/manifest/baseline.json"'),
    );
    const excludes = block ? extractExcludeLiterals(block) : [];
    const expectedExcludes = new Set([
      '**/build/**',
      '**/node_modules/**',
      '.claude/**',
      '.git/**',
      '**/.gradle/**',
      '**/.kotlin/**',
    ]);
    const valid =
      block != null &&
      ['**/build/**', '**/node_modules/**', '.git/**'].every(p =>
        excludes.includes(p),
      ) &&
      excludes.every(p => expectedExcludes.has(p));
    if (!valid) {
      problems.push(
        `${buildPath} (:ops-server:test) must declare **/manifest/baseline.json (excluding only build/vcs/tool dirs) as a RELATIVE Gradle test input`,
      );
    }
  }

  // 4. :spring-boot KeyLevelTest walks all examples/ and platform/ configs (including non-subproject e2e configs and .tpl)
  {
    const { buildPath, blocks } = readInputBlocks(':spring-boot', 'auditTest');
    const shippedBlock = blocks.find(block =>
      block.includes('"shippedConfigs"'),
    );
    const excludes = shippedBlock ? extractExcludeLiterals(shippedBlock) : [];
    const allowedShippedExcludes = new Set([
      '**/build/**',
      '**/node_modules/**',
      '**/test/**',
      '**/tests/**',
      '**/integrationTest/**',
      '**/clusterTest/**',
      '**/.*/**',
    ]);
    const valid =
      shippedBlock != null &&
      shippedBlock.includes('PathSensitivity.RELATIVE') &&
      shippedBlock.includes('"examples"') &&
      shippedBlock.includes('"platform"') &&
      !shippedBlock.includes('src/main/resources') &&
      ['**/*.yaml', '**/*.yml', '**/*.properties', '**/*.tpl'].every(glob =>
        shippedBlock.includes(`"${glob}"`),
      ) &&
      excludes.length > 0 &&
      excludes.every(p => allowedShippedExcludes.has(p));
    if (!valid) {
      problems.push(
        `${buildPath} (:spring-boot:auditTest) shippedConfigs must cover all examples/ and platform/ yaml/yml/properties/tpl files with PathSensitivity.RELATIVE`,
      );
    }
  }

  // 5. ReferenceRoundingTable reads documentation/docs/{en,zh}/reference/query-language.md
  //    from QueryBackendSpec / DatasetQueryBackendSpec across unit and integration test tasks.
  for (const [proj, taskName] of [
    [':query', 'test'],
    [':query-tck', 'test'],
    [':spi-consumer', 'test'],
    [':postgres', 'integrationTest'],
    [':mongo', 'integrationTest'],
    [':elasticsearch', 'integrationTest'],
    [':clickhouse', 'integrationTest'],
  ]) {
    const { buildPath, blocks } = readInputBlocks(proj, taskName);
    const declared = blocks.some(
      block =>
        block.includes('PathSensitivity.RELATIVE') &&
        ((block.includes('"documentation/docs"') &&
          (block.includes('"*/reference/query-language.md"') ||
            (block.includes('"en/reference/query-language.md"') &&
              block.includes('"zh/reference/query-language.md"')))) ||
          (block.includes(
            '"documentation/docs/en/reference/query-language.md"',
          ) &&
            block.includes(
              '"documentation/docs/zh/reference/query-language.md"',
            ))),
    );
    if (!declared) {
      problems.push(
        `${buildPath} (${proj}:${taskName}) must declare documentation/docs/{en,zh}/reference/query-language.md as a RELATIVE Gradle test input`,
      );
    }
  }

  // 6. Cross-language same-origin paths table read by :client, :console-relay
  //    and :analytics-insights-server tests
  {
    const fixture = 'edge/client/src/test/resources/same-origin-paths.json';
    const projects = KOTLIN_EXTERNAL_INPUTS.get(fixture);
    assert.ok(
      projects && projects.length > 0,
      `KOTLIN_EXTERNAL_INPUTS must list readers of ${fixture}`,
    );
    for (const proj of projects) {
      // The owning module reads it from its test classpath, which Gradle
      // tracks as an input already (processTestResources).
      if (fixture.startsWith(`${dirs.get(proj)}/src/test/resources/`)) continue;
      const { buildPath, blocks } = readInputBlocks(proj, 'test');
      const declared = blocks.some(
        block =>
          block.includes(`"${fixture}"`) &&
          block.includes('PathSensitivity.RELATIVE'),
      );
      if (!declared) {
        problems.push(
          `${buildPath} (${proj}:test) must declare ${fixture} as a RELATIVE Gradle test input`,
        );
      }
    }
  }

  assert.deepEqual(problems, []);
});

test('non-TypeScript external files read by Kotlin unit tests run their owning JVM check shards', () => {
  for (const [path, expectedCheckShards] of [
    ['deploy/migrate-data/migrate-data.json', ['apps']],
    ['deploy/migrate-data/migration-map.json', ['apps']],
    ['deploy/migrate-data/job/job.yaml', ['host', 'apps']],
    ['documentation/docs/en/start/quickstart.md', ['host', 'apps', 'rest']],
    ['documentation/docs/zh/start/quickstart.md', ['host', 'apps', 'rest']],
  ]) {
    assert.equal(scopes([path]).jvm, true, path);
    assert.deepEqual(
      jvmShards([path]),
      { checkShards: expectedCheckShards, integrationShards: [] },
      path,
    );
  }
  const web = 'examples/eshop/web/src/App.tsx';
  for (const locale of ['en', 'zh']) {
    const page = `documentation/docs/${locale}/reference/query-language.md`;
    const alone = scopes([page]);
    assert.equal(alone.jvm, true, page);
    // `:check` runs both there, so the standalone job stays off.
    assert.equal(alone.documentedQueries, false, page);
    assert.equal(alone.architecture, false, page);
    assert.equal(alone.docs, true, page);
    for (const paths of [[page], [web, page]])
      assert.deepEqual(
        jvmShards(paths),
        { checkShards: ['host', 'apps', 'rest'], integrationShards: [] },
        paths.join(' + '),
      );
    // The HTTP reference is read by audits alone: the standalone job runs them,
    // and with the JVM jobs on, their shards do.
    const http = `documentation/docs/${locale}/reference/http.md`;
    const light = scopes([http]);
    assert.equal(light.documentedQueries, true, http);
    assert.equal(light.architecture, true, http);
    assert.equal(light.jvm, false, http);
    assert.deepEqual(
      jvmShards([web, http]),
      { checkShards: ['host', 'rest'], integrationShards: [] },
      http,
    );
  }
});

test('the architecture job runs each scope it stands in for, in one Gradle run', () => {
  const text = readFileSync(
    new URL('../workflows/ci.yml', import.meta.url),
    'utf8',
  );
  const job = text.slice(
    text.indexOf('\n  architecture:\n'),
    text.indexOf('\n  integration:\n'),
  );
  assert.equal(job.match(/\.\/gradlew /g).length, 1);
  for (const [variable, output, tasks] of [
    ['ARCHITECTURE', 'architecture', ':architecture:test'],
    [
      'DOCUMENTED_QUERIES',
      'documented-queries',
      ':http:auditTest :query-tck:auditTest',
    ],
    ['DEPLOY_KEYS', 'deploy-keys', ':spring-boot:auditTest'],
  ]) {
    assert.ok(
      job.includes(`${variable}: \${{ needs.scope.outputs.${output} }}`),
      variable,
    );
    assert.ok(
      job.includes(`if [ "$${variable}" = true ]; then tasks+=(${tasks}); fi`),
      variable,
    );
  }
});

test('the chart, its CI fixtures and ci.yml run the chart jobs', () => {
  for (const path of [
    'deploy/helm/wow-service/templates/deployment.yaml',
    'deploy/helm/wow-service/values.schema.json',
    'deploy/helm/wow-service/README.md',
    '.github/helm/chart.sh',
    '.github/helm/umbrella/values.yaml',
    '.github/workflows/ci.yml',
    'new-directory/index.ts',
    // The deploy values the chart's checks render.
    'deploy/eshop-ordering/values.yaml',
    'deploy/view-store/values-kafka.yaml',
  ])
    assert.ok(scopes([path]).helm, path);
  for (const path of [
    'deploy/mongodb/README.md',
    'deploy/eshop-basket/prod/kustomization.yaml',
    '.github/ga-e2e/cluster.sh',
    '.github/workflows/package-deploy.yml',
    'host/spring-boot/src/main/kotlin/A.kt',
  ])
    assert.ok(!scopes([path]).helm, path);
  // The chart alone turns on no TypeScript scope; its packaged files run the JVM checks too (#8444).
  assert.deepEqual(
    on(['deploy/helm/wow-service/templates/deployment.yaml']),
    [],
  );
  assert.ok(scopes(['deploy/helm/wow-service/templates/deployment.yaml']).jvm);
  assert.ok(scopes(['deploy/helm/wow-service/values.schema.json']).jvm);
});

test("the chart's packaged files and grace-period test run the JVM checks including gradle-plugin (#8444)", () => {
  // Packaged into wow-service.zip by compiler/gradle-plugin/wow-service-chart.gradle.kts
  // (checked by KubernetesChartTest / KubernetesManifestsFunctionalTest), plus tests/deployment_test.yaml
  // (read by core/runtime's ChartGracePeriodTest).
  for (const path of [
    'deploy/helm/wow-service/Chart.yaml',
    'deploy/helm/wow-service/values.yaml',
    'deploy/helm/wow-service/values.schema.json',
    'deploy/helm/wow-service/.helmignore',
    'deploy/helm/wow-service/README.md',
    'deploy/helm/wow-service/templates/deployment.yaml',
    'deploy/helm/wow-service/templates/_helpers.tpl',
    'deploy/helm/wow-service/tests/deployment_test.yaml',
  ]) {
    const scope = scopes([path]);
    assert.ok(scope.jvm && scope.helm, path);
    assert.ok(
      jvmShards([path]).checkShards.includes('gradle-plugin'),
      `gradle-plugin shard for ${path}`,
    );
  }
  // Chart test/CI files excluded by .helmignore (other than tests/deployment_test.yaml) stay chart-only.
  for (const path of [
    'deploy/helm/wow-service/tests/services_test.yaml',
    'deploy/helm/wow-service/ci/minimal-values.yaml',
    'deploy/eshop-basket/values.yaml',
  ])
    assert.ok(!scopes([path]).jvm, path);
});

test('the YAML, templates and properties of deploy/ check their keys, unless the JVM jobs run', () => {
  for (const path of [
    'deploy/helm/wow-service/ci/minimal-values.yaml',
    'deploy/eshop-ordering/values.yaml',
    'deploy/custom/helpers.tpl',
    'deploy/custom/application.yml',
    'deploy/custom/application.properties',
  ])
    assert.ok(scopes([path]).deployKeys, path);
  for (const path of [
    'deploy/helm/wow-service/templates/configmap.yaml',
    'deploy/helm/wow-service/README.md',
    'deploy/helm/wow-service/values.schema.json',
    '.github/ga-e2e/services/ops/config.yaml',
  ])
    assert.ok(!scopes([path]).deployKeys, path);
  assert.ok(
    !scopes([
      'deploy/eshop-ordering/values.yaml',
      'host/spring-boot/src/main/kotlin/A.kt',
    ]).deployKeys,
  );
  // A deploy/ file paired with a non-host JVM change still runs the host shard.
  assert.ok(
    jvmShards([
      'deploy/eshop-ordering/values.yaml',
      'platform/analytics/catalog/server/src/main/kotlin/Foo.kt',
    ]).checkShards.includes('host'),
  );
});

test('jvmShards narrows check and integration shards by the Gradle module dependency graph', () => {
  const allCheck = [
    'host',
    'apps',
    'runtime',
    'gradle-plugin',
    'compiler',
    'manifest-tools',
    'rest',
  ];
  const allInteg = [
    'eshop',
    'host',
    'platform',
    'kafka-elasticsearch-clickhouse',
    'mongo-postgres',
  ];

  // Non-JVM paths select no JVM shards.
  assert.deepEqual(jvmShards(['README.md']), {
    checkShards: [],
    integrationShards: [],
  });

  // Module configuration metadata and shipped configs under examples/ and platform/ also run the host shard for KeyLevelTest.
  for (const [path, ownShard] of [
    [
      'extensions/cocache/src/main/resources/META-INF/spring-configuration-metadata.json',
      'rest',
    ],
    [
      'platform/analytics/catalog/server/src/main/resources/application.yaml',
      'apps',
    ],
    [
      'examples/eshop/ordering/ordering-server/src/main/resources/application.yaml',
      'apps',
    ],
  ]) {
    const shards = jvmShards([path]).checkShards;
    assert.ok(shards.includes('host'), `host shard for ${path}`);
    assert.ok(shards.includes(ownShard), `${ownShard} shard for ${path}`);
  }

  // Leaf service main change runs only its own check & integration shards, and `rest` for :architecture.
  assert.deepEqual(
    jvmShards(['platform/analytics/catalog/server/src/main/kotlin/Foo.kt']),
    {
      checkShards: ['apps', 'rest'],
      integrationShards: ['platform'],
    },
  );

  // Test-only integrationTest change in a backend runs only that backend's check & integration shard.
  assert.deepEqual(
    jvmShards([
      'backends/clickhouse/src/integrationTest/kotlin/me/ahoo/wow/clickhouse/SinkTest.kt',
    ]),
    {
      checkShards: ['rest'],
      integrationShards: ['kafka-elasticsearch-clickhouse'],
    },
  );

  // Test-only gradle-plugin change runs only the gradle-plugin shard, and `rest` for :architecture, which reads its
  // Kotlin but not its resources.
  for (const [path, checkShards] of [
    [
      'compiler/gradle-plugin/src/test/kotlin/me/ahoo/wow/gradle/PluginTest.kt',
      ['gradle-plugin', 'rest'],
    ],
    [
      'compiler/gradle-plugin/src/test/resources/fixture.json',
      ['gradle-plugin'],
    ],
  ])
    assert.deepEqual(
      jvmShards([path]),
      { checkShards, integrationShards: [] },
      path,
    );

  // Backend main change skips unrelated heavy shards (gradle-plugin, compiler, manifest-tools, other store).
  const mongoMain = jvmShards([
    'backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/MongoStore.kt',
  ]);
  assert.ok(mongoMain.checkShards.includes('rest'));
  assert.ok(mongoMain.integrationShards.includes('mongo-postgres'));
  assert.ok(!mongoMain.checkShards.includes('gradle-plugin'));
  assert.ok(!mongoMain.checkShards.includes('compiler'));
  assert.ok(
    !mongoMain.integrationShards.includes('kafka-elasticsearch-clickhouse'),
  );

  // Root build, core API, KSP compiler, gradle-plugin main, BOM, or fullShards=true fail safe to all shards.
  for (const path of [
    'build.gradle.kts',
    'api/api/src/main/kotlin/me/ahoo/wow/api/Wow.kt',
    'compiler/compiler/src/main/kotlin/me/ahoo/wow/compiler/Processor.kt',
    'compiler/gradle-plugin/src/main/kotlin/me/ahoo/wow/gradle/WowPlugin.kt',
    'bom/bom/build.gradle.kts',
    '*',
  ]) {
    assert.deepEqual(
      jvmShards([path]),
      { checkShards: allCheck, integrationShards: allInteg },
      path,
    );
  }
  assert.deepEqual(
    jvmShards(['platform/analytics/catalog/server/src/main/kotlin/Foo.kt'], {
      fullShards: true,
    }),
    { checkShards: allCheck, integrationShards: allInteg },
  );
});

test("a module's sources also run the shard of the architecture rules that read them", () => {
  // Every module the graph does not lead to `rest`, which has :architecture:
  // the rules scan each one's src/main, and the Kotlin and Java of its tests,
  // so a change there ran none of them.
  for (const [dir, checkShards] of [
    [
      'compiler/manifest-tools',
      ['host', 'runtime', 'gradle-plugin', 'manifest-tools', 'rest'],
    ],
    ['extensions/gateway-affinity', ['runtime', 'rest']],
    ['extensions/models', ['compiler', 'rest']],
    ['extensions/spring-cloud', ['runtime', 'rest']],
    ['migration/migrate-data', ['apps', 'rest']],
    ['platform/analytics/catalog/client', ['apps', 'rest']],
    ['platform/analytics/catalog/server', ['apps', 'rest']],
    ['platform/analytics/insights/server', ['apps', 'rest']],
    ['platform/view-store/view-store-server', ['apps', 'rest']],
  ]) {
    for (const file of ['kotlin/A.kt', 'resources/a.json']) {
      const path = `${dir}/src/main/${file}`;
      assert.deepEqual(jvmShards([path]).checkShards, checkShards, path);
    }
    // No rule reads the module's test resources: they stay on its own shard.
    const fixture = `${dir}/src/test/resources/fixture.json`;
    const own = jvmShards([fixture]).checkShards;
    assert.equal(own.length, 1, fixture);
    assert.ok(!own.includes('rest'), fixture);
    for (const file of [
      'test/kotlin/A.kt',
      'test/java/A.java',
      'integrationTest/kotlin/A.kt',
    ]) {
      const path = `${dir}/src/${file}`;
      assert.deepEqual(jvmShards([path]).checkShards, [...own, 'rest'], path);
    }
  }
});

test('a README inside a Gradle module also runs the shards of the tests that read it', () => {
  // `rest` has :architecture, whose design-ID rule reads every README; `host`
  // has :http, whose DocumentedQueriesTest reads those under examples/. The
  // module graph leads from none of these modules to both.
  for (const [path, checkShards] of [
    ['extensions/models/README.md', ['compiler', 'rest']],
    ['extensions/spring-cloud/README.md', ['runtime', 'rest']],
    ['migration/migrate-data/README.md', ['apps', 'rest']],
    ['examples/quickstart/README.md', ['host', 'apps', 'rest']],
    ['examples/eshop/e2e/README.md', ['host', 'rest']],
  ]) {
    assert.equal(scopes([path]).jvm, true, path);
    assert.deepEqual(jvmShards([path]).checkShards, checkShards, path);
  }
});

test('skills and validator changes turn on the skills scope, gated by ci-gate (#8444)', () => {
  for (const path of [
    'skills/plugins.json',
    'skills/wow-develop/SKILL.md',
    'skills/wow-operate/evals/a01-operate/prompt.md',
    'scripts/validate_wow_skills.py',
    'scripts/test_validate_wow_skills.py',
    '.github/workflows/ci.yml',
  ]) {
    assert.equal(scopes([path]).skills, true, path);
  }
  for (const path of [
    'README.md',
    'scripts/eval-skills.mjs',
    '.agents/skills/shadcn/SKILL.md',
    '.claude/skills/shadcn',
    'documentation/docs/en/guide/query.md',
    'core/kernel/src/main/kotlin/me/ahoo/wow/kernel/Kernel.kt',
  ]) {
    assert.equal(scopes([path]).skills, false, path);
  }
  const ci = readFileSync(
    new URL('../workflows/ci.yml', import.meta.url),
    'utf8',
  );
  assert.match(ci, /^ {6}skills: \$\{\{ steps\.scope\.outputs\.skills \}\}$/m);
  assert.match(
    ci,
    /^ {2}skills:\n[\s\S]*?^ {4}if: needs\.scope\.outputs\.skills == 'true'$/m,
  );
  assert.match(ci, /python3 -S scripts\/validate_wow_skills\.py/);
  assert.match(ci, /python3 -S -m unittest scripts\.test_validate_wow_skills/);
  const gate = ci.split(/^ {2}ci-gate:$/m)[1] ?? '';
  assert.match(gate, /\bskills,/);
});

test('shared console-relay changes run JVM apps/platform shards and both console E2E suites (#9102)', () => {
  const main =
    'platform/console-relay/src/main/kotlin/me/ahoo/wow/platform/console/ConsoleViewStoreRoutes.kt';
  const result = scopes([main]);
  assert.equal(result.jvm, true);
  assert.equal(result.opsConsole, true);
  assert.equal(result.catalogConsole, true);
  assert.equal(result.typescript, false);
  // `:eshop-e2e` (in check shard `rest` and integration shard `eshop`) depends on `:ops-server`, which depends on `:console-relay`.
  assert.deepEqual(jvmShards([main]), {
    checkShards: ['apps', 'rest'],
    integrationShards: ['eshop', 'platform'],
  });
});

test('frontend console and eShop web directories never fall back to all 12 JVM shards', () => {
  // Platform frontend consoles and console-kit run their own console jobs and
  // select no JVM shards.
  for (const [path, expectedScopes] of [
    ['platform/ops/console/src/main.tsx', ['opsConsole']],
    ['platform/analytics/catalog/console/src/main.tsx', ['catalogConsole']],
    ['platform/analytics/insights/console/src/main.tsx', ['insightsConsole']],
    [
      'platform/console-kit/src/index.ts',
      ['opsConsole', 'catalogConsole', 'insightsConsole'],
    ],
  ]) {
    const result = scopes([path]);
    assert.equal(result.jvm, false, path);
    for (const key of expectedScopes) assert.equal(result[key], true, path);
    assert.deepEqual(
      jvmShards([path]),
      { checkShards: [], integrationShards: [] },
      path,
    );
  }

  // Console READMEs trigger the lightweight architecture/documentedQueries job
  // when edited alone, and add the owning check shards when paired with a JVM edit.
  for (const path of [
    'platform/ops/console/README.md',
    'platform/analytics/catalog/console/README.md',
    'platform/analytics/insights/console/README.md',
    'platform/console-kit/README.md',
  ]) {
    const solo = scopes([path]);
    assert.equal(solo.jvm, false, path);
    assert.equal(solo.architecture, true, path);
    assert.equal(solo.documentedQueries, true, path);
    assert.deepEqual(
      jvmShards([path]),
      { checkShards: [], integrationShards: [] },
      path,
    );
    const mixed = jvmShards([
      path,
      'platform/analytics/catalog/server/src/main/kotlin/Foo.kt',
    ]);
    assert.deepEqual(
      mixed,
      {
        checkShards: ['host', 'apps', 'rest'],
        integrationShards: ['platform'],
      },
      path,
    );
  }

  // examples/eshop/web/ keeps jvm=true so ci.yml's `web` output runs eshop-web
  // and eshop-web-e2e, but selects zero JVM check/integration shards.
  for (const path of [
    'examples/eshop/web/src/App.tsx',
    'examples/eshop/web/src/generated/basket/index.ts',
  ]) {
    assert.equal(scopes([path]).jvm, true, path);
    assert.deepEqual(
      jvmShards([path]),
      { checkShards: [], integrationShards: [] },
      path,
    );
  }
  assert.equal(
    scopes(['examples/eshop/web/src/generated/basket/index.ts']).docs,
    true,
  );
  // A README under examples/eshop/web/ (or root README paired with it) runs
  // only the owning check shards (`host` for DocumentedQueriesTest, `rest` for :architecture).
  assert.deepEqual(jvmShards(['examples/eshop/web/README.md']), {
    checkShards: ['host', 'rest'],
    integrationShards: [],
  });
  assert.deepEqual(jvmShards(['examples/eshop/web/src/App.tsx', 'README.md']), {
    checkShards: ['rest'],
    integrationShards: [],
  });

  // A YAML/properties/tpl config file under a console or eShop web directory is
  // audited by KeyLevelTest (`host` shard when JVM runs, or `deployKeys` alone).
  assert.equal(
    scopes(['platform/ops/console/e2e/ops-server.yaml']).deployKeys,
    true,
  );
  assert.equal(scopes(['platform/ops/console/e2e/ops-server.yaml']).jvm, false);
  assert.deepEqual(
    jvmShards([
      'platform/ops/console/e2e/ops-server.yaml',
      'platform/analytics/catalog/server/src/main/kotlin/Foo.kt',
    ]),
    {
      checkShards: ['host', 'apps', 'rest'],
      integrationShards: ['platform'],
    },
  );
  assert.deepEqual(jvmShards(['examples/eshop/web/e2e/eshop.yaml']), {
    checkShards: ['host'],
    integrationShards: [],
  });

  // If a Gradle module is ever placed under examples/eshop/web/, module lookup
  // must take precedence over the frontend shortcut so its check shards still run.
  const probeRoot = mkdtempSync(join(tmpdir(), 'ci-scope-eshop-web-mod-'));
  try {
    const repoRoot = fileURLToPath(new URL('../../', import.meta.url));
    mkdirSync(join(probeRoot, '.github/workflows'), { recursive: true });
    writeFileSync(
      join(probeRoot, 'settings.gradle.kts'),
      `${readFileSync(join(repoRoot, 'settings.gradle.kts'), 'utf8')}\ninclude(":probe-bff")\nproject(":probe-bff").projectDir = file("examples/eshop/web/bff")\n`,
    );
    writeFileSync(
      join(probeRoot, 'build.gradle.kts'),
      readFileSync(join(repoRoot, 'build.gradle.kts'), 'utf8'),
    );
    writeFileSync(
      join(probeRoot, '.github/workflows/ci.yml'),
      readFileSync(join(repoRoot, '.github/workflows/ci.yml'), 'utf8'),
    );
    const out = execFileSync(
      process.execPath,
      [
        '--input-type=module',
        '-e',
        `import { jvmShards } from ${JSON.stringify(new URL('./ci-scope.mjs', import.meta.url).href)};
         console.log(JSON.stringify({
           mod: jvmShards(['examples/eshop/web/bff/src/main/kotlin/A.kt']),
           web: jvmShards(['examples/eshop/web/src/App.tsx']),
         }));`,
      ],
      { env: { ...process.env, HEAD_ROOT: probeRoot }, encoding: 'utf8' },
    );
    const parsed = JSON.parse(out);
    assert.ok(
      parsed.mod.checkShards.includes('rest'),
      `expected Gradle module under examples/eshop/web/ to select check shards, got ${JSON.stringify(parsed.mod)}`,
    );
    assert.deepEqual(parsed.web, { checkShards: [], integrationShards: [] });
  } finally {
    rmSync(probeRoot, { recursive: true, force: true });
  }
});

test('exempt non-JVM .github/scripts files skip JVM shards while critical scripts fail safe', () => {
  for (const path of [
    '.github/scripts/ci-scope.test.mjs',
    '.github/scripts/bench-calibration.test.mjs',
    '.github/scripts/pr-rules.test.mjs',
    '.github/scripts/bench.mjs',
    '.github/scripts/bench-compare.mjs',
    '.github/scripts/docs-reference.mjs',
    '.github/scripts/docs-consistency.mjs',
    '.github/scripts/repo-hygiene.mjs',
    '.github/scripts/pr-rules.mjs',
    '.github/scripts/nightly-issues.mjs',
    '.github/scripts/patrol.mjs',
  ]) {
    const result = scopes([path]);
    assert.equal(result.typescript, true, path);
    assert.equal(result.jvm, false, path);
    assert.equal(result.sdk, false, path);
    assert.equal(result.docs, true, path);
    assert.equal(result.workflows, false, path);
    assert.equal(result.imagePins, false, path);
    assert.deepEqual(
      jvmShards([path]),
      { checkShards: [], integrationShards: [] },
      path,
    );
  }
  const fixture = scopes(['.github/scripts/fixtures/l3-equal-rounds.json']);
  assert.equal(fixture.jvm, false);
  assert.equal(fixture.typescript, false);
  assert.equal(fixture.docs, true);
  assert.deepEqual(
    jvmShards(['.github/scripts/fixtures/l3-equal-rounds.json']),
    {
      checkShards: [],
      integrationShards: [],
    },
  );

  // Workflow, scoping, JVM, coverage, package, VitePress/TS-imported, shell,
  // image-pins, release, and unknown scripts under .github/scripts/ fail safe.
  for (const path of [
    '.github/scripts/ci-scope.mjs',
    '.github/scripts/integration-shards.mjs',
    '.github/scripts/workflow-images.test.mjs',
    '.github/scripts/test-support/workflow-jobs.mjs',
    '.github/scripts/jacoco-braces.mjs',
    '.github/scripts/patch-coverage.mjs',
    '.github/scripts/gradle-forget-missing.sh',
    '.github/scripts/pr-safety.sh',
    '.github/scripts/run-unpinned.sh',
    '.github/scripts/docs-samples.mjs',
    '.github/scripts/docs-layout.mjs',
    '.github/scripts/docs-frozen-samples.mjs',
    '.github/scripts/size-budget.mjs',
    '.github/scripts/symbol-index.mjs',
    '.github/scripts/publish-npm.mjs',
    '.github/scripts/release-admission.mjs',
    '.github/scripts/tools/unknown.mjs',
    '.github/scripts/tools/new.test.mjs',
    '.github/scripts/tools/workflow-images.test.mjs',
  ]) {
    assert.ok(all([path]), path);
    assert.equal(scopes([path]).jvm, true, path);
    assert.equal(scopes([path]).imagePins, true, path);
    assert.ok(jvmShards([path]).checkShards.length === 7, path);
    assert.ok(jvmShards([path]).integrationShards.length === 5, path);
  }
});

test('narrowly scoped package-check.mjs runs quality, docs, package and fetcher-floor without JVM, helm or image-platforms', () => {
  const path = '.github/scripts/package-check.mjs';
  const result = scopes([path]);
  assert.deepEqual(
    Object.entries(result)
      .filter(([, value]) => value)
      .map(([key]) => key),
    ['typescript', 'docs', 'package'],
  );
  assert.equal(result.jvm, false);
  assert.equal(result.helm, false);
  assert.equal(result.imagePlatforms, false);
  assert.equal(result.sdk, false);
  assert.equal(result.workflows, false);
  assert.equal(result.imagePins, false);
  assert.deepEqual(unitPackages([path]), []);
  assert.deepEqual(jvmShards([path]), {
    checkShards: [],
    integrationShards: [],
  });
  // Pairing with a light-scope Markdown file keeps `package` and lets
  // `typescript` (`quality`) replace `packageDocs` as usual.
  const paired = scopes([path, 'typescript/wow-view-engine/README.md']);
  assert.equal(paired.typescript, true);
  assert.equal(paired.docs, true);
  assert.equal(paired.package, true);
  assert.equal(paired.packageDocs, false);
  assert.equal(paired.viewEngineDocs, true);
  assert.equal(paired.jvm, false);
});

test('deploy/helm/wow-service safety invariant: triggers all actual reader shards', () => {
  // Readers: :gradle-plugin (gradle-plugin), :runtime (runtime), :spring-boot (host),
  // :eshop-basket-server (apps), and publicationCheck (rest).
  const expectedReaderShards = [
    'host',
    'apps',
    'runtime',
    'gradle-plugin',
    'rest',
  ];
  for (const path of [
    'deploy/helm/wow-service/templates/deployment.yaml',
    'deploy/helm/wow-service/values.yaml',
    'deploy/helm/wow-service/values.schema.json',
    'deploy/helm/wow-service/tests/deployment_test.yaml',
  ]) {
    assert.equal(scopes([path]).jvm, true, path);
    const { checkShards } = jvmShards([path]);
    for (const shard of expectedReaderShards) {
      assert.ok(
        checkShards.includes(shard),
        `${path} must trigger reader shard '${shard}'`,
      );
    }
  }
});

test('src/test safety invariant: all 8 sourceSets.test-coupled modules still run their integrationTest shard', () => {
  // Each of these 8 modules adds sourceSets.test output to integrationTestImplementation.
  for (const [path, checkShard, integrationShard] of [
    [
      'backends/clickhouse/src/test/kotlin/me/ahoo/wow/clickhouse/Fixture.kt',
      'rest',
      'kafka-elasticsearch-clickhouse',
    ],
    [
      'host/spring-boot/src/test/kotlin/me/ahoo/wow/spring/boot/Fixture.kt',
      'host',
      'host',
    ],
    [
      'migration/migrate-data/src/test/kotlin/me/ahoo/wow/migrate/Fixture.kt',
      'apps',
      'mongo-postgres',
    ],
    [
      'platform/analytics/catalog/client/src/test/kotlin/me/ahoo/wow/analytics/catalog/client/Fixture.kt',
      'apps',
      'platform',
    ],
    [
      'platform/analytics/catalog/server/src/test/kotlin/me/ahoo/wow/analytics/catalog/server/Fixture.kt',
      'apps',
      'platform',
    ],
    [
      'platform/console-relay/src/test/kotlin/me/ahoo/wow/platform/console/Fixture.kt',
      'apps',
      'platform',
    ],
    [
      'platform/ops/ops-server/src/test/kotlin/me/ahoo/wow/ops/server/Fixture.kt',
      'apps',
      'platform',
    ],
    [
      'platform/view-store/view-store-server/src/test/kotlin/me/ahoo/wow/viewstore/server/Fixture.kt',
      'apps',
      'platform',
    ],
  ]) {
    // `rest` has :architecture, which reads every Kotlin test source.
    const checkShards = [...new Set([checkShard, 'rest'])];
    assert.deepEqual(
      jvmShards([path]),
      { checkShards, integrationShards: [integrationShard] },
      path,
    );
  }
});
