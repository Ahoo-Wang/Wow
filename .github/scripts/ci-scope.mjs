/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { execFileSync } from 'node:child_process';
import {
  appendFileSync,
  existsSync,
  mkdtempSync,
  readFileSync,
  realpathSync,
  rmSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import {
  gradleCheckShards,
  workflowCheckShards,
  workflowShards,
} from './integration-shards.mjs';

import { PUBLISHED } from './publish-npm.mjs';

// The tree whose modules, shards and packages a change is in: this file's own,
// or, when the base commit's copy of it scopes a pull request, the pull
// request's (HEAD_ROOT, below).
const REPO_ROOT =
  process.env.HEAD_ROOT || fileURLToPath(new URL('../../', import.meta.url));

// ci.yml: the static checks (format, lint, types, versions).
const TYPESCRIPT = 'typescript';
// ci.yml: unit tests of every package but view-engine, whose suite
// runs sharded on its own.
const SDK = 'sdk';
// ci.yml: the VitePress documentation site.
const DOCS = 'docs';
// ci.yml: the view-engine suite, sharded apart from the other packages.
const VIEW_ENGINE = 'viewEngine';
// ci.yml: Markdown inside typescript/ alone, formatting only.
const PACKAGE_DOCS = 'packageDocs';
// ci.yml: view-engine's Markdown alone, and the tests that read it
// (`test:docs`) instead of its whole suite.
const VIEW_ENGINE_DOCS = 'viewEngineDocs';
// ci.yml: the stories, their static build and interactions.
const STORYBOOK = 'storybook';
// ci.yml: actionlint over every workflow, the release workflow included.
const WORKFLOWS = 'workflows';
// ci.yml: the Package job, which packs the PUBLISHED npm packages and
// checks them as a consumer gets them. On with sdk, and for any path inside a
// PUBLISHED package, view-engine's included, without rerunning the unit
// matrix: a change to what a tarball holds is checked before the release's
// npm-pack and npm-check find it.
const PACKAGE = 'package';
// ci.yml's JVM jobs: `:check` and the integration
// tests. Not a TypeScript scope. Decided apart from RULES, by JVM_PATH: the
// Wow modules, their tests and spikes, the examples (the eShop and
// the quickstart), the end-to-end benchmark (test/benchmarks, D224; not its README or
// reports), the migration rehearsal's host and scripts (test/migration-rehearsal), the platform
// JVM modules they import (excluding the frontend consoles and console-kit, which are not
// Gradle projects and have their own console jobs; their READMEs run the lightweight
// `architecture` job instead), the coverage reports ci.yml uploads (test/code-coverage-report:
// coverageReport), and the root build and Gradle configuration every module
// reads. `examples/eshop/web/` stays in JVM_PATH only so ci.yml's `web` output
// (`jvm || sdk`) runs eshop-web and eshop-web-e2e without changing ci.yml;
// `jvmShards()` skips JVM shards for it (except READMEs). Also every packaged file of the
// wow-service chart (Chart.yaml, values.yaml, values.schema.json, .helmignore, README.md,
// templates/** — zipped into the Gradle plugin by compiler/gradle-plugin/wow-service-chart.gradle.kts
// and checked by KubernetesChartTest and KubernetesManifestsFunctionalTest),
// plus tests/deployment_test.yaml (read by core/runtime's ChartGracePeriodTest),
// so a change to any of them runs the JVM checks before merge, not in the nightly.
const JVM = 'jvm';
const JVM_PATH =
  /^(?:deploy\/helm\/wow-service\/(?:(?!(?:tests|ci)\/).+|tests\/deployment_test\.yaml)$|platform\/(?!(?:ops\/console|analytics\/(?:catalog|insights)\/console|console-kit)\/)|(?:api|bom|build-logic|compiler|core|query|backends|edge|host|extensions|migration|test\/(?:architecture|code-coverage-report|routing-spike|lease-spike|test-dsl|test-query|test-spring-boot|tck|tck-containers|matrix|simulation|benchmarks\/(?:server|search-server|subscriptions-server|load|harness)|migration-rehearsal|spi-consumer|publication-consumer)|examples\/(?:eshop|quickstart)|gradle|config|\.github\/gradle)\/|(?:build\.gradle\.kts|settings\.gradle\.kts|gradle\.properties|gradlew|test\/benchmarks\/build-stamp\.gradle\.kts)$|\.github\/workflows\/ci\.yml$)/;
// Non-test `.github/scripts/*.mjs` files that no conditional `ci.yml` job
// (other than `quality` and `docs`, which their rules keep on), `scope` job,
// TypeScript package, or VitePress docs build reaches: they are covered by
// always-on `ci-scripts` (unit tests), always-on `docs-layout` (docs/hygiene
// checks), `quality` (ESLint + Prettier via TYPESCRIPT), and `docs`
// (`documentation/test/source-links.test.mjs` scans every tracked file for
// `main` links). Any script not listed here or in `SCOPED_CI_SCRIPTS` (and
// every `.sh` or new script) fails safe to every scope.
export const EXEMPT_CI_SCRIPTS = new Set([
  // Benchmark analysis/orchestration scripts (manual bench.yml, local pnpm
  // bench:*, or always-on docs-layout via docs-performance.mjs).
  '.github/scripts/bench.mjs',
  '.github/scripts/bench-abba.mjs',
  '.github/scripts/bench-calibration.mjs',
  '.github/scripts/bench-common.mjs',
  '.github/scripts/bench-compare.mjs',
  '.github/scripts/bench-curves.mjs',
  '.github/scripts/bench-headline.mjs',
  '.github/scripts/bench-idle.mjs',
  '.github/scripts/bench-idle-suites.mjs',
  '.github/scripts/bench-measure.mjs',
  '.github/scripts/bench-measure-suites.mjs',
  '.github/scripts/bench-noise.mjs',
  '.github/scripts/bench-raw.mjs',
  '.github/scripts/bench-sink.mjs',
  '.github/scripts/bench-walk.mjs',
  // Docs/hygiene scripts run only by always-on docs-layout (not imported by
  // documentation/docs/.vitepress/) or documentation-deploy.yml.
  '.github/scripts/docs-capacity.mjs',
  '.github/scripts/docs-consistency.mjs',
  '.github/scripts/docs-hand-writes.mjs',
  '.github/scripts/docs-performance.mjs',
  '.github/scripts/docs-recovery.mjs',
  '.github/scripts/docs-reference.mjs',
  '.github/scripts/docs-reference-kotlin.mjs',
  '.github/scripts/docs-reference-typescript.mjs',
  '.github/scripts/dokka-reuse.mjs',
  '.github/scripts/repo-hygiene.mjs',
  // PR-labeler, PR-safety, and nightly-triage scripts (not run by ci.yml).
  '.github/scripts/breaking-label.mjs',
  '.github/scripts/nightly-issues.mjs',
  '.github/scripts/patrol.mjs',
  '.github/scripts/pr-guards.mjs',
  '.github/scripts/pr-rules.mjs',
  '.github/scripts/title-label.mjs',
]);
// Top-level `.github/scripts/*.test.mjs` files (except workflow-images.test.mjs,
// which workflow-lint runs directly) and test fixtures: covered by always-on
// `ci-scripts` (`node --test .github/scripts/*.test.mjs scripts/*.test.mjs`,
// plus `quality` for `.mjs` linting/formatting). Nested `*.test.mjs` files are
// not run by `test:ci-scripts` and fall back to every scope.
const EXEMPT_CI_SCRIPT_TEST_PATH =
  /^\.github\/scripts\/(?!workflow-images\.test\.mjs$)[^/]+\.test\.mjs$/;
const EXEMPT_CI_SCRIPT_FIXTURE_PATH = /^\.github\/scripts\/fixtures\//;
const EXEMPT_CI_SCRIPT_PATH = new RegExp(
  `^(?:${[...EXEMPT_CI_SCRIPTS]
    .map(file => file.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'))
    .join('|')})$`,
);

export function isExemptCiScript(path) {
  return (
    EXEMPT_CI_SCRIPTS.has(path) ||
    EXEMPT_CI_SCRIPT_TEST_PATH.test(path) ||
    EXEMPT_CI_SCRIPT_FIXTURE_PATH.test(path)
  );
}

// Non-test `.github/scripts/*.mjs` files invoked only by specific conditional
// `ci.yml` jobs (never by JVM, Helm, image, console, or `scope` jobs): changing
// one turns on `typescript` (`quality`), `docs` (`source-links.test.mjs`), and
// the exact scopes whose `ci.yml` jobs invoke it (cross-checked against
// `ci.yml` by `ci-scope-invariants.test.mjs`). Any other `.github/scripts/`
// file fails safe to every scope.
export const SCOPED_CI_SCRIPTS = new Map([
  // Invoked by `package` and `fetcher-floor` (via `fetcher-floor-check.sh`),
  // both gated by `needs.scope.outputs.package == 'true'`, plus always-on
  // `ci-scripts` and release-time `package-deploy.yml` (`package` stands in
  // for it on PRs).
  ['.github/scripts/package-check.mjs', [TYPESCRIPT, DOCS, PACKAGE]],
]);
// TypeScript fixtures read directly by Kotlin unit tests and Gradle test inputs:
// a change to any of them must run the JVM check shard(s) of every reading module.
export const KOTLIN_TS_FIXTURES = new Map([
  ['typescript/wow-client/test/fixtures/wire-names.json', [':api']],
  ['typescript/wow-client/test/fixtures/scope-spellings.json', [':api']],
  [
    'typescript/wow-client/fixtures/manifest-requires-cases.json',
    [':manifest'],
  ],
  ['typescript/wow-client/test/fixtures/problem-members.json', [':http']],
  ['typescript/wow-client/test/fixtures/dataset-descriptor.json', [':query']],
  [
    'typescript/wow-view-engine/test/fixtures/memory-source-cases.json',
    [':query'],
  ],
  [
    'typescript/wow-generator/test/fixtures/name-rules.json',
    [':api', ':manifest', ':manifest-tools'],
  ],
  [
    'typescript/wow-generator/test/fixtures/wait-hops.json',
    [':manifest-tools'],
  ],
  ['typescript/wow-generator/test/fixtures/shape-matrix.json', [':http']],
  [
    'typescript/wow-ai-tools/test/fixtures/manifest-definitions.json',
    [':manifest-tools'],
  ],
  [
    'typescript/storybook/stories/view-engine/integration/ordersDescriptor.json',
    [':http'],
  ],
]);
// Non-TypeScript external files read directly by Kotlin unit tests: a change to
// any of them must run the JVM check shard of every reading module.
export const KOTLIN_EXTERNAL_INPUTS = new Map([
  ['deploy/migrate-data/migrate-data.json', [':migrate-data']],
  ['deploy/migrate-data/migration-map.json', [':migrate-data']],
  ['deploy/migrate-data/job/job.yaml', [':migrate-data']],
  ['documentation/docs/en/start/quickstart.md', [':quickstart']],
  ['documentation/docs/zh/start/quickstart.md', [':quickstart']],
  // Their rounding table is held to the code (ReferenceRoundingTable) by
  // `:query-tck:auditTest` and by the contract specs that `:query`,
  // `:query-tck` and `:spi-consumer` run in `test`.
  [
    'documentation/docs/en/reference/query-language.md',
    [':query', ':query-tck', ':spi-consumer'],
  ],
  [
    'documentation/docs/zh/reference/query-language.md',
    [':query', ':query-tck', ':spi-consumer'],
  ],
  // The same-origin path table lies beside the client parity tables, but other
  // modules' tests read it too. An entry here stands in for the module that
  // owns the path, so `:client`, whose own tests read it, is listed as well.
  [
    'edge/client/src/test/resources/same-origin-paths.json',
    [':client', ':console-relay', ':analytics-insights-server'],
  ],
]);
// Cross-module JVM test resource directories whose consumers do not depend on
// the owning module in Gradle's project graph: changing any file under a prefix
// must run every reading module's JVM check shard.
export const CROSS_MODULE_TEST_INPUT_PREFIXES = [
  [
    'compiler/manifest-tools/src/test/resources/dialect/golden/',
    [':manifest-tools', ':query', ':openapi', ':mongo'],
  ],
];
// ci.yml's architecture job: `:architecture:test`, for a change no JVM
// job runs but the design-ID rule reads (DesignIdRule.designIdScope in
// test/architecture): every page of the user documentation and every README
// outside test/ and a package's docs/design. Their text can cite a design ID
// the rule refuses, and a TypeScript-only change carries the generated
// reference pages its TSDoc writes. Decided apart from RULES, by
// readsDesignIds; off when the JVM jobs run, since `:check` runs it there.
const ARCHITECTURE = 'architecture';
export const readsDesignIds = path =>
  !/^(?:documentation\/designs|skills\/wow-migrate\/evals)\//.test(path) &&
  (/^documentation\/docs\/.+\.md$/.test(path) ||
    (/(?:^|\/)README\.md$/.test(path) &&
      !path.startsWith('test/') &&
      !path.includes('/docs/design/')));
// The same job's `:http:auditTest` and `:query-tck:auditTest`, for a change no
// JVM job runs but `:http:auditTest` reads: the query examples of the user
// documentation, the skills and the READMEs under examples/, platform/ and
// typescript/ (DocumentedQueriesTest), a migration page left out (it shows 9.x
// queries on purpose), and among those pages the HTTP API reference
// (HttpReferenceTest). An upper-case `op`, `direction` or `kind` on a docs-only
// change would otherwise wait for the next JVM change. The page
// `:query-tck:auditTest` reads, the query language reference, runs the JVM jobs
// itself (KOTLIN_EXTERNAL_INPUTS). Decided apart from RULES, by
// readsQueryExamples; off when the JVM jobs run, since `:check` runs both there.
const DOCUMENTED_QUERIES = 'documentedQueries';
export const readsQueryExamples = path =>
  !/(?:^|\/)(?:wow-)?migrate\//.test(path) &&
  (/^(?:documentation\/docs|skills)\/.+\.md$/.test(path) ||
    /^(?:examples|platform|typescript)\/(?:.+\/)?README\.md$/.test(path));
// ci.yml's view-store-contract job: `test` of integration-test, the
// view store client (`@ahoo-wang/wow-view-store`) and the view engine on it
// against the view store service (platform/view-store) built from this
// commit. Decided apart from RULES, by VIEW_STORE_CONTRACT_PATH: the packages the
// suites import (the libraries' own tests and the engine's apart from its
// port conformance suite left out), integration-test, the service, the Wow
// modules on its runtime and test classpath, the root build and the workflow.
// Markdown is left out: nothing the suites run reads it.
const VIEW_STORE_CONTRACT = 'viewStoreContract';
const VIEW_STORE_CONTRACT_PATH =
  /^(?:typescript\/(?:wow-(?:client|view-store)\/(?!(?:test|expected|scripts)\/)|wow-view-engine\/(?!test\/(?!conformance\/))|integration-test\/)|(?:api|compiler|core|query|backends|edge|host|platform\/view-store|test\/(?:tck|test-dsl)|bom\/dependencies|gradle)\/|(?:build\.gradle\.kts|settings\.gradle\.kts|gradle\.properties|gradlew)$|\.github\/workflows\/ci\.yml$)/;
// ci.yml's ops-console jobs: the ops console's lint, types, tests and
// build, and its end-to-end suite against the ops server it is served by. Not a
// TypeScript scope. Decided apart from RULES, by
// The wow-service Helm chart: its lint, unit tests, schema checks and an
// install on kind. The chart, its CI fixtures, the workflow of the jobs, and
// the services' deploy values, which its checks render (the gateway-only
// statement, the platform's members).
const HELM = 'helm';
const HELM_PATH =
  /^(?:deploy\/helm\/|\.github\/helm\/|\.github\/workflows\/ci\.yml$|deploy\/[^/]+\/values[^/]*\.yaml$)/;
// The WOW_ variables and configuration keys of deploy/ (the chart's templates,
// the services' values, helper templates, properties) and shipped application
// configs under examples/ and platform/ are checked by `:spring-boot:auditTest`
// (ConfigurationKeysTest and KeyLevelTest), which the JVM jobs run, and the
// architecture job runs on their behalf otherwise.
const DEPLOY_KEYS = 'deployKeys';
const DEPLOY_KEYS_PATH = /^deploy\/.+\.(?:ya?ml|tpl|properties)$/;
const APP_CONFIG_KEYS_PATH =
  /^(?:examples|platform)\/.+\.(?:ya?ml|properties|tpl)$/;
// OPS_CONSOLE_PATH: the console, the ops service (its Manifest the console's
// client is generated from, its routes the suite runs against), the workspace
// packages and files the console builds with, the same-origin path table its
// tests read, the rule its lint holds its `max-lines` ceilings with, and the
// workflow itself.
const OPS_CONSOLE = 'opsConsole';
const OPS_CONSOLE_PATH =
  /^(?:platform\/(?:ops|console-kit|console-relay)\/|edge\/client\/src\/test\/resources\/same-origin-paths\.json$|typescript\/wow-(?:client|generator|view-engine|view-store)\/|scripts\/eslint-max-lines\.mjs$|(?:package\.json|pnpm-lock\.yaml|pnpm-workspace\.yaml|tsconfig\.base\.json)$|\.github\/workflows\/ci\.yml$)/;
// ci.yml's catalog-console jobs: the analytics catalog console's lint, types,
// tests and build, and its end-to-end suite against the catalog server it is
// served by, as the ops-console jobs do the ops console's. Decided
// apart from RULES, by CATALOG_CONSOLE_PATH: the console, the catalog service,
// the shared console kit and relay, the workspace packages and files the console builds with, the same-origin path
// table its tests read, and the workflow.
const CATALOG_CONSOLE = 'catalogConsole';
const CATALOG_CONSOLE_PATH =
  /^(?:platform\/(?:analytics\/catalog|console-kit|console-relay)\/|edge\/client\/src\/test\/resources\/same-origin-paths\.json$|typescript\/wow-(?:client|generator|view-engine|view-store)\/|(?:package\.json|pnpm-lock\.yaml|pnpm-workspace\.yaml|tsconfig\.base\.json)$|\.github\/workflows\/ci\.yml$)/;
const INSIGHTS_CONSOLE = 'insightsConsole';
const INSIGHTS_CONSOLE_PATH =
  /^(?:platform\/(?:analytics\/insights|console-kit|console-relay)\/|typescript\/wow-(?:client|view-engine|view-store)\/|(?:package\.json|pnpm-lock\.yaml|pnpm-workspace\.yaml|tsconfig\.base\.json)$|\.github\/workflows\/ci\.yml$)/;
// ci.yml's axon-server job: the unit tests and the distribution of the
// industry comparison's Axon Framework server (test/benchmarks/axon-server, a
// Gradle build of its own, outside the repository's and so outside JVM_PATH).
// Decided apart from RULES, by AXON_SERVER_PATH: its own paths, the repository's
// version catalog (its JUnit BOM comes from it) and the workflow.
const AXON_SERVER = 'axonServer';
const AXON_SERVER_PATH =
  /^(?:test\/benchmarks\/axon-server\/|gradle\/libs\.versions\.toml$|\.github\/workflows\/ci\.yml$)/;
// ci.yml's migrate-data-image job: the wow-migrate-data image built from the
// commit's distribution, never pushed, then run as a user runs it (its usage,
// and check over a 9.x store of one stream). Decided apart from RULES, by
// MIGRATE_DATA_IMAGE_PATH: the tool (its Dockerfile, its sources and the
// image's fixture), its Kubernetes recipe, and the workflow itself.
const MIGRATE_DATA_IMAGE = 'migrateDataImage';
const MIGRATE_DATA_IMAGE_PATH =
  /^(?:migration\/migrate-data\/|deploy\/migrate-data\/|\.github\/workflows\/ci\.yml$)/;
// ci.yml's migration-hostile job: runs test/migration-rehearsal/rehearsal/hostile.sh
// (the rehearsal's hostile rows without 9.x: check, import, compare, snapshot and
// V10 view-store reads on both MongoDB and PostgreSQL) whenever a pull request
// touches import or MongoDB/PostgreSQL storage code, the rehearsal itself, the
// view-store service it runs against, the kernel/SPI/runtime codec and storage
// layers, the version catalog/BOM/root build, or the workflow (principles.md,
// article 10, complete migration). Markdown and unit/integration test sources
// outside the rehearsal are left out: nothing hostile.sh runs reads them.
const MIGRATION_HOSTILE = 'migrationHostile';
const MIGRATION_HOSTILE_PATH =
  /^(?:(?:migration|backends\/(?:mongo|postgres)|platform\/view-store)\/(?!.*\/src\/(?:test|integrationTest)\/)(?!src\/(?:test|integrationTest)\/)|test\/migration-rehearsal\/|core\/kernel\/(?:src\/main\/|build\.gradle\.kts$)|core\/spi\/(?:src\/main\/.+\/(?:(?:Ddl|Storage\w+Exception)\.kt$|(?:access|json|ledger|log|reservation|snapshot|state|store)\/)|build\.gradle\.kts$)|core\/runtime\/(?:src\/main\/.+\/(?:access|log|snapshot|store)\/|build\.gradle\.kts$)|(?:bom\/dependencies|gradle)\/|(?:build\.gradle\.kts|settings\.gradle\.kts|gradle\.properties|gradlew)$|\.github\/workflows\/ci\.yml$)/;
// ci.yml's skills job: validates the repository-owned Wow Skills under
// skills/ (structure, plugin manifest, eval suites) and runs the validator's
// regression tests, gated by ci-gate (#8444).
const SKILLS = 'skills';
const SKILLS_PATH =
  /^(?:skills\/|scripts\/(?:test_)?validate_wow_skills\.py$|\.github\/workflows\/ci\.yml$)/;
// ci.yml's image-platforms job: the proof that the binfmt and BuildKit images
// image-deploy.yml's push job names build linux/amd64 and linux/arm64, with no
// push (#8474), and the five Dockerfiles image-deploy.yml releases built the
// same way (#9988). Decided apart from RULES, by IMAGE_PLATFORMS_PATH: what it
// proves can change only with image-deploy.yml (a Renovate bump of either
// reference included), its own Dockerfile, one of the five (a base-image bump
// included) or a .dockerignore beside one, or the workflow that defines it
// (workflow-images.test.mjs holds the five to the release's matrix).
const IMAGE_PLATFORMS = 'imagePlatforms';
// ci.yml's workflow-lint job also holds every image a workflow job pulls to
// its pin (workflow-images.test.mjs, #8474). Decided apart from RULES, by
// IMAGE_PINS_PATH: every file that test reads (any YAML, shell or .env file
// under test/, deploy/ or a directory of .github/ but its issue templates,
// any Dockerfile) and Renovate's
// configuration, so the guard runs on the pull request that could break it,
// a new directory included. workflow-images.test.mjs holds the two equal.
const IMAGE_PINS = 'imagePins';
const IMAGE_PINS_PATH =
  /^(?:renovate\.json$|(?:\.github\/(?!ISSUE_TEMPLATE\/)[^/]+|test|deploy)\/.*\.(?:ya?ml|sh|env)$|\.github\/gcp-ci\/.*\.tf$|(?:.*\/)?(?:[Dd]ocker|[Cc]ontainer)file[^/]*$)/;
const IMAGE_PLATFORMS_PATH =
  /^(?:\.github\/image-platforms\/|\.github\/workflows\/(?:ci|image-deploy)\.yml$|(?:platform\/ops\/ops-server|platform\/view-store\/view-store-server|platform\/analytics\/(?:catalog|insights)\/server|migration\/migrate-data)\/(?:Dockerfile|Dockerfile\.dockerignore|\.dockerignore)$)/;

// A light scope stands in for a full one when only Markdown changed, so it
// turns off again once any path turns the full scope on.
const FULL = { [PACKAGE_DOCS]: TYPESCRIPT, [VIEW_ENGINE_DOCS]: VIEW_ENGINE };

// The first rule that matches a path decides which scopes it turns on; an
// empty list means no TypeScript workflow needs it. Unknown paths turn on
// every scope, so only known paths narrow a run.
const RULES = [
  // Package READMEs whose code samples the site's tests compile
  // (documentation/test/typescript-samples.mjs).
  [
    /^typescript\/wow-view-engine\/README(?:\.zh-CN)?\.md$/,
    [PACKAGE_DOCS, VIEW_ENGINE_DOCS, DOCS],
  ],
  [
    /^typescript\/wow-(?:client|react|generator|view-store|ai-tools)\/README(?:\.zh-CN)?\.md$/,
    [PACKAGE_DOCS, DOCS],
  ],
  // Prose inside a package. No build, story or site reads it; view-engine
  // tests its own (docs references, the quickstart).
  [/^typescript\/wow-view-engine\/.+\.md$/, [PACKAGE_DOCS, VIEW_ENGINE_DOCS]],
  // The migration plan, AGENTS.md and the other packages' READMEs and plans.
  [/^typescript\/.+\.md$/, [PACKAGE_DOCS]],
  // The table of which number texts a double holds: wow-client's doubleHolds
  // and view-engine's answer it alike (exactNumberValues.test.ts reads it).
  [
    /^typescript\/wow-client\/test\/fixtures\/double-holds\.json$/,
    [TYPESCRIPT, SDK, VIEW_ENGINE],
  ],
  // A library's own tests, goldens and build scripts can't change what another
  // package sees: they rerun that package, not everything built on it.
  [
    /^typescript\/wow-(?:client|react|generator|view-store|ai-tools)\/(?:test|expected|scripts)\//,
    [TYPESCRIPT, SDK],
  ],
  [/^typescript\/wow-view-engine\/test\//, [TYPESCRIPT, VIEW_ENGINE]],
  // View-engine and the stories build on the client and the React hooks; the
  // site compiles its samples against the client and the generator.
  [
    /^typescript\/wow-client\//,
    [TYPESCRIPT, SDK, DOCS, VIEW_ENGINE, STORYBOOK],
  ],
  [/^typescript\/wow-generator\//, [TYPESCRIPT, SDK, DOCS]],
  // The contract runs the integration tests (VIEW_STORE_CONTRACT_PATH); the unit job
  // leaves them out.
  [/^typescript\/integration-test\//, [TYPESCRIPT]],
  // The documentation site embeds the Storybook these render.
  [
    // view-engine doesn't depend on wow-react; the stories and the site do.
    /^typescript\/wow-react\//,
    [TYPESCRIPT, SDK, STORYBOOK, DOCS],
  ],
  [
    /^typescript\/wow-view-engine\//,
    [TYPESCRIPT, SDK, VIEW_ENGINE, STORYBOOK, DOCS],
  ],
  // The site lists the package, and the stories render it.
  [/^typescript\/wow-view-store\//, [TYPESCRIPT, SDK, DOCS, STORYBOOK]],
  [/^typescript\/wow-ai-tools\//, [TYPESCRIPT, SDK, DOCS]],
  // The example host themes: view-engine's own tests measure them beside
  // the built-in presets (`test/fixtures/themeTokens.ts`).
  [
    /^typescript\/storybook\/stories\/view-engine\/host-theme\//,
    [TYPESCRIPT, VIEW_ENGINE, STORYBOOK, DOCS],
  ],
  // The static checks lint the stories and check their formatting.
  [/^typescript\/storybook\//, [TYPESCRIPT, STORYBOOK, DOCS]],
  [/^typescript\//, [TYPESCRIPT, SDK]],
  // The site's view-engine pages that view-engine's own tests read
  // (test:docs): the guides the theme and quickstart tests hold (the theming
  // guide's generated token tables too), and the API reference, whose symbol
  // index and issue-code tables are generated.
  [
    /^documentation\/docs\/(?:en|zh)\/(?:typescript\/view-engine\/[\w-]+\.md$|reference\/typescript\/wow-view-engine\/)/,
    [DOCS, VIEW_ENGINE_DOCS],
  ],
  // Reference pages that a package's own unit tests pin (#7614):
  // - wow-client's exactNumbers.test.ts and aggregationNumbers.test.ts read
  //   json-values.md, and metricNumbers.test.ts reads typescript/queries.md;
  // - wow-generator's documentedCli.test.ts reads programmatic-api.md.
  [/^documentation\/docs\/(?:en|zh)\/reference\/json-values\.md$/, [DOCS, SDK]],
  [/^documentation\/docs\/(?:en|zh)\/typescript\/queries\.md$/, [DOCS, SDK]],
  [
    /^documentation\/docs\/(?:en|zh)\/reference\/typescript\/wow-generator\/programmatic-api\.md$/,
    [DOCS, SDK],
  ],
  [/^documentation\//, [DOCS]],
  // The framework error table's snapshot (api/manifest, review R2.5-4):
  // wow-client's tests check FrameworkErrorCodes against it
  // (test/frameworkErrors.test.ts), so a change to the table reruns them.
  [/^api\/manifest\/src\/test\/resources\/framework-errors\.json$/, [SDK]],
  // The shared client parity tables under edge/client/src/test/resources/:
  // :client tests and wow-client tests both read them, so a change reruns both.
  // Tests of other JVM modules read same-origin-paths.json as well
  // (KOTLIN_EXTERNAL_INPUTS), and so do the consoles' tests
  // (OPS_CONSOLE_PATH, CATALOG_CONSOLE_PATH).
  [
    /^edge\/client\/src\/test\/resources\/(?:settled-commands|command-answers|retry-backoff|path-segments|same-origin-paths)\.json$/,
    [SDK],
  ],
  // The Manifest's own JSON Schema (ManifestSchema of :manifest): wow-client's
  // Manifest types are generated from it (test/manifestTypes.test.ts), and
  // wow-generator reads those types, so a change to it reruns both.
  [
    /^api\/manifest\/src\/main\/resources\/META-INF\/wow\/manifest\.schema\.json$/,
    [SDK],
  ],
  // The view store service's Manifest baseline: wow-view-store's
  // src/generated/ is wow-generator's output for it, byte for byte
  // (test/generated.test.ts), so a change to it reruns wow-view-store.
  [
    /^platform\/view-store\/view-store-server\/manifest\/baseline\.json$/,
    [SDK],
  ],
  // Other sources a package's tests read outside typescript/ (the CI script
  // test "every source a TypeScript test reads selects its job" finds them):
  // wow-client's query error codes and its register of query rules are held to
  // :query-api's sources and to the few beside them that state one, view-engine's
  // in-memory answers to the query TCK's FilterSemantics.kt and
  // SnapshotAggregationCases.kt, the store limits of view-engine and of
  // wow-view-store's fake service to the view store service's ViewConfigs.kt
  // and ViewPreferences.kt, and
  // wow-view-store's reserved ids to its ViewStoreContext.kt and to :api's
  // Caller.kt, whose platform tenant ViewStoreContext.kt names.
  [
    /^api\/query-api\/src\/main\/kotlin\/me\/ahoo\/wow\/api\/query\/\w+\.kt$/,
    [SDK],
  ],
  [
    /^(?:backends\/mongo|core\/spi|edge\/http)\/src\/main\/kotlin\/me\/ahoo\/wow\/(?:mongo\/query\/MongoMatchCompiler|spi\/json\/query\/FilterExpressionJson|http\/query\/QueryBodies)\.kt$/,
    [SDK],
  ],
  [
    /^query\/query-tck\/src\/main\/kotlin\/me\/ahoo\/wow\/query\/tck\/(?:FilterSemantics|SnapshotAggregationCases)\.kt$/,
    [VIEW_ENGINE],
  ],
  [
    /^platform\/view-store\/view-store-domain\/src\/main\/kotlin\/me\/ahoo\/wow\/viewstore\/domain\/(?:view\/ViewConfigs|preferences\/ViewPreferences)\.kt$/,
    [VIEW_ENGINE, SDK],
  ],
  [
    /^platform\/view-store\/view-store-api\/src\/main\/kotlin\/me\/ahoo\/wow\/viewstore\/api\/ViewStoreContext\.kt$/,
    [SDK],
  ],
  [
    /^api\/api\/src\/main\/kotlin\/me\/ahoo\/wow\/api\/caller\/Caller\.kt$/,
    [SDK],
  ],
  // The Manifest of computed inputs: edge/openapi's InputComponentsTest and
  // wow-generator's test/probes/inputParity.test.ts both read it, so that the
  // two projections name the same types as inputs; a change reruns both.
  [
    /^edge\/openapi\/src\/test\/resources\/computed-inputs\/manifest\.json$/,
    [SDK],
  ],
  // The eShop services' Manifest baselines: wow-generator's
  // test/manifests/eshop-*.json are copies of them, held to them by
  // test/goldens/manifestDocuments.test.ts, so a change reruns wow-generator.
  [/^examples\/eshop\/[a-z]+\/[a-z]+-server\/manifest\/baseline\.json$/, [SDK]],
  // What manifest-tools' schema writer wrote: wow-generator types its shapes
  // (test/probes/writerShapes.test.ts) and holds itself to the keywords it
  // can write (test/manifest/writerKeywords.test.ts), so a change reruns it.
  [
    /^compiler\/manifest-tools\/src\/test\/resources\/(?:writer-shapes|query-keywords|dialect)\//,
    [SDK],
  ],
  // Kotlin sources read directly by TypeScript contract tests:
  // - wow-generator's manifestNameRules.test.ts reads ContractSources.kt;
  // - wow-client's descriptor.test.ts reads QueryModelDescriptor.kt, UnpinnedEvents.kt, and FilterOperatorSpec.kt,
  //   its wowConformance.test.ts those of schema/ that state a rule.
  [
    /^compiler\/manifest-tools\/src\/main\/kotlin\/me\/ahoo\/wow\/manifest\/tools\/codegen\/ContractSources\.kt$/,
    [SDK],
  ],
  [
    /^query\/query\/src\/main\/kotlin\/me\/ahoo\/wow\/query\/(?:descriptor\/QueryModelDescriptor|events\/UnpinnedEvents|schema\/Query(?:SchemaTypes|SemanticType|Violation)|spec\/FilterOperatorSpec)\.kt$/,
    [SDK],
  ],
  // Metrics snapshot and catalog server config read by documentation/test/observability-names.test.mjs.
  [
    /^(?:edge\/observability\/src\/test\/resources\/metrics\.json|platform\/analytics\/catalog\/server\/src\/main\/kotlin\/me\/ahoo\/wow\/analytics\/catalog\/server\/AnalyticsCatalogConfiguration\.kt)$/,
    [DOCS],
  ],
  // The single version source: quality checks every package.json against it.
  [/^gradle\.properties$/, [TYPESCRIPT]],
  // The Gradle build: the JVM jobs (JVM_PATH).
  [/^(?:build\.gradle\.kts|settings\.gradle\.kts|gradlew)$/, []],
  // The Gradle plugin the build includes (build-logic/wow-gradle-plugin): the JVM jobs (JVM_PATH).
  [/^build-logic\//, []],
  // Lint and format rules only the static checks read.
  [
    /^(?:eslint\.config\.js|\.prettierrc|\.prettierignore)$/,
    [TYPESCRIPT, DOCS],
  ],
  // The workflow runs every job it defines, the light ones included (the JVM,
  // contract and console jobs through their own paths above).
  [
    /^\.github\/workflows\/ci\.yml$/,
    [
      TYPESCRIPT,
      SDK,
      DOCS,
      VIEW_ENGINE,
      PACKAGE_DOCS,
      VIEW_ENGINE_DOCS,
      STORYBOOK,
      WORKFLOWS,
    ],
  ],
  // documentation/test/last-updated.test.mjs reads documentation-deploy.yml.
  [/^\.github\/workflows\/documentation-deploy\.yml$/, [DOCS, WORKFLOWS]],
  // The nightly Firefox and WebKit run never runs on a pull request; Prettier
  // still checks the file.
  [
    /^\.github\/workflows\/typescript-storybook-browsers\.yml$/,
    [TYPESCRIPT, WORKFLOWS],
  ],
  // Every other workflow, the release and deploy workflows included: lint it.
  [/^\.github\/workflows\/[^/]+\.ya?ml$/, [WORKFLOWS]],
  // The TypeScript Skills: the site's tests compile the view engine Skills'
  // samples and check the imports of wow-client's
  // (documentation/test/typescript-samples.mjs). Their eval cases are not read.
  [
    /^skills\/wow-(?:view-definition|view-host|client)\/(?!evals\/).+\.md$/,
    [DOCS],
  ],
  // The ops console, a pnpm workspace member under the platform: no package,
  // story, site or Gradle module builds on it; the ops-console jobs check it
  // (OPS_CONSOLE_PATH), and its README runs `architecture` / `documentedQueries`.
  [/^platform\/ops\/console\//, []],
  // The analytics catalog console, the same way: the
  // catalog-console jobs check it (CATALOG_CONSOLE_PATH).
  [/^platform\/analytics\/catalog\/console\//, []],
  // The analytics insights console, the same way: the
  // insights-console job checks it (INSIGHTS_CONSOLE_PATH).
  [/^platform\/analytics\/insights\/console\//, []],
  // The site's samples compile against the eShop's committed generated
  // clients (documentation/test/typescript-samples.mjs); the eshop-web jobs
  // checks the eShop web app itself.
  [/^examples\/eshop\/web\/src\/generated\//, [DOCS]],
  // Frozen backend and protocol samples expanded live by the documentation site.
  [
    /^(?:backends\/(?:postgres|mongo)\/src\/test\/resources\/frozen|core\/(?:runtime|spi)\/src\/test\/resources\/protocols)\//,
    [DOCS],
  ],
  // The modules (documentation/designs/06-modules.md §4; their tests
  // live under test/, below), the BOM, the dependency versions, the examples
  // and the end-to-end benchmark: the JVM jobs (JVM_PATH); no client or site builds
  // on them yet.
  [
    /^(?:api|bom|compiler|core|query|backends|edge|host|extensions|migration|platform|examples|gradle)\//,
    [],
  ],
  // The rule the eslint.config.js of a workspace holds its `max-lines` ceilings
  // with: wow-generator's lint is a static check, the eShop web app's runs with
  // sdk, and the ops console's through OPS_CONSOLE_PATH.
  [/^scripts\/eslint-max-lines\.mjs$/, [TYPESCRIPT, SDK]],
  // The repository's own Node scripts: the static checks. Their tests run with
  // the CI scripts' on every pull request, whatever its scope (ci-scripts).
  [/^scripts\/.+\.(?:js|mjs|cjs)$/, [TYPESCRIPT]],
  // Other Gradle modules and prose.
  [
    /^(?:test|config|deploy|docs|skills|scripts|\.(?:agents|claude)\/skills)\//,
    [],
  ],
  // CI script tests (other than workflow-images.test.mjs, run by workflow-lint),
  // test fixtures, allowlisted non-JVM CI scripts, and explicitly scoped CI
  // scripts: covered by always-on `ci-scripts` / `docs-layout`, `quality`
  // (ESLint + Prettier over `.github/scripts/**/*.mjs`), `docs`
  // (`source-links.test.mjs` greps all tracked files for `main` links), and
  // for `SCOPED_CI_SCRIPTS` the exact conditional `ci.yml` jobs that invoke them.
  [EXEMPT_CI_SCRIPT_TEST_PATH, [TYPESCRIPT, DOCS]],
  [EXEMPT_CI_SCRIPT_FIXTURE_PATH, [DOCS]],
  [EXEMPT_CI_SCRIPT_PATH, [TYPESCRIPT, DOCS]],
  ...[...SCOPED_CI_SCRIPTS].map(([file, scriptScopes]) => [
    new RegExp(`^${file.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}$`),
    scriptScopes,
  ]),
  [/^\.github\/(?!scripts\/|workflows\/(?:ci|typescript[^/]*)\.yml$)/, []],
  [/^[^/]+\.(?:kts|md|properties)$/, []],
  [
    /^(?:gradlew\.bat|LICENSE|codecov\.yml|renovate\.json|\.editorconfig|\.gitattributes|\.gitignore)$/,
    [],
  ],
];

// ci.yml's unit matrix, which the sdk scope turns on: the packages a
// path reruns. A library's own tests, goldens and build scripts rerun that
// library; the client's sources rerun it and the packages built on it;
// react's, the generator's and the view store's rerun themselves. Any other
// path that turns sdk on (the workflow, the workspace, an unknown path)
// reruns them all.
const UNIT_PACKAGES = [
  'wow-client',
  'wow-react',
  'wow-generator',
  'wow-view-store',
  'wow-ai-tools',
];
const UNIT_RULES = [
  [
    /^typescript\/(wow-(?:client|react|generator|view-store|ai-tools))\/(?:test|expected|scripts)\//,
    match => [match[1]],
  ],
  [/^typescript\/wow-client\//, () => UNIT_PACKAGES],
  // wow-ai-tools/view peers on wow-view-engine, so non-test changes rerun wow-ai-tools.
  [/^typescript\/wow-view-engine\/(?!test\/)/, () => ['wow-ai-tools']],
  // wow-view-store's generated client is held to what the generator writes.
  [
    /^typescript\/wow-generator\/(?!test\/|expected\/|scripts\/)/,
    () => ['wow-generator', 'wow-view-store'],
  ],
  [
    /^typescript\/(wow-(?:react|generator|view-store|ai-tools))\//,
    match => [match[1]],
  ],
  [
    /^(?:api\/manifest\/src\/test\/resources\/framework-errors\.json|edge\/client\/src\/test\/resources\/(?:settled-commands|command-answers|retry-backoff|path-segments|same-origin-paths)\.json|api\/query-api\/src\/main\/kotlin\/me\/ahoo\/wow\/api\/query\/\w+\.kt)$/,
    () => ['wow-client'],
  ],
  [
    /^(?:backends\/mongo|core\/spi|edge\/http)\/src\/main\/kotlin\/me\/ahoo\/wow\/(?:mongo\/query\/MongoMatchCompiler|spi\/json\/query\/FilterExpressionJson|http\/query\/QueryBodies)\.kt$/,
    () => ['wow-client'],
  ],
  [
    /^platform\/view-store\/view-store-(?:server\/manifest\/baseline\.json|api\/src\/main\/kotlin\/me\/ahoo\/wow\/viewstore\/api\/ViewStoreContext\.kt|domain\/src\/main\/kotlin\/me\/ahoo\/wow\/viewstore\/domain\/(?:view\/ViewConfigs|preferences\/ViewPreferences)\.kt)$/,
    () => ['wow-view-store'],
  ],
  [
    /^api\/api\/src\/main\/kotlin\/me\/ahoo\/wow\/api\/caller\/Caller\.kt$/,
    () => ['wow-view-store'],
  ],
  [
    /^api\/manifest\/src\/main\/resources\/META-INF\/wow\/manifest\.schema\.json$/,
    () => ['wow-client', 'wow-generator'],
  ],
  [
    /^edge\/openapi\/src\/test\/resources\/computed-inputs\/manifest\.json$/,
    () => ['wow-generator'],
  ],
  [
    /^examples\/eshop\/[a-z]+\/[a-z]+-server\/manifest\/baseline\.json$/,
    () => ['wow-generator'],
  ],
  [
    /^compiler\/manifest-tools\/src\/test\/resources\/(?:writer-shapes|query-keywords|dialect)\//,
    () => ['wow-generator'],
  ],
  [
    /^compiler\/manifest-tools\/src\/main\/kotlin\/me\/ahoo\/wow\/manifest\/tools\/codegen\/ContractSources\.kt$/,
    () => ['wow-generator'],
  ],
  [
    /^query\/query\/src\/main\/kotlin\/me\/ahoo\/wow\/query\/(?:descriptor\/QueryModelDescriptor|events\/UnpinnedEvents|schema\/Query(?:SchemaTypes|SemanticType|Violation)|spec\/FilterOperatorSpec)\.kt$/,
    () => ['wow-client'],
  ],
  [
    /^documentation\/docs\/(?:en|zh)\/(?:reference\/json-values|typescript\/queries)\.md$/,
    () => ['wow-client'],
  ],
  [
    /^documentation\/docs\/(?:en|zh)\/reference\/typescript\/wow-generator\/programmatic-api\.md$/,
    () => ['wow-generator'],
  ],
];

export function unitPackages(paths) {
  const packages = new Set();
  for (const path of paths) {
    if (!scopes([path])[SDK]) continue;
    const rule = UNIT_RULES.find(([pattern]) => pattern.test(path));
    for (const name of rule ? rule[1](path.match(rule[0])) : UNIT_PACKAGES)
      packages.add(name);
  }
  return UNIT_PACKAGES.filter(name => packages.has(name));
}

export function scopes(paths) {
  const keys = [
    TYPESCRIPT,
    SDK,
    DOCS,
    VIEW_ENGINE,
    PACKAGE_DOCS,
    VIEW_ENGINE_DOCS,
    STORYBOOK,
    WORKFLOWS,
    PACKAGE,
    JVM,
    ARCHITECTURE,
    DOCUMENTED_QUERIES,
    VIEW_STORE_CONTRACT,
    OPS_CONSOLE,
    CATALOG_CONSOLE,
    INSIGHTS_CONSOLE,
    AXON_SERVER,
    MIGRATE_DATA_IMAGE,
    MIGRATION_HOSTILE,
    IMAGE_PLATFORMS,
    IMAGE_PINS,
    HELM,
    DEPLOY_KEYS,
    SKILLS,
  ];
  const result = Object.fromEntries(keys.map(key => [key, false]));
  // Light scopes a path asks for alongside their full scope (the workflow
  // that defines them), which the full scope must not turn off.
  const kept = new Set();
  for (const path of paths) {
    const rule = RULES.find(([pattern]) => pattern.test(path));
    if (!rule) return Object.fromEntries(keys.map(key => [key, true]));
    for (const key of rule[1]) {
      result[key] = true;
      if (key in FULL && rule[1].includes(FULL[key])) kept.add(key);
    }
  }
  for (const [light, full] of Object.entries(FULL))
    if (result[full] && !kept.has(light)) result[light] = false;
  // Decided apart from RULES, whose first match wins: a published package's
  // path keeps its scopes, and an explicitly scoped CI script can request
  // PACKAGE directly without running the unit matrix.
  result[PACKAGE] =
    result[PACKAGE] ||
    result[SDK] ||
    paths.some(path => PUBLISHED.some(dir => path.startsWith(`${dir}/`)));
  // Also apart from RULES: a JVM path keeps its scopes, and an unknown path
  // has already returned every scope above.
  result[JVM] = paths.some(
    path =>
      JVM_PATH.test(path) ||
      KOTLIN_TS_FIXTURES.has(path) ||
      KOTLIN_EXTERNAL_INPUTS.has(path),
  );
  // And the design-ID rule's, unless the JVM jobs already run it.
  result[ARCHITECTURE] = !result[JVM] && paths.some(readsDesignIds);
  // And the documented query examples', the same way.
  result[DOCUMENTED_QUERIES] = !result[JVM] && paths.some(readsQueryExamples);
  // Also apart from RULES, the same way.
  result[VIEW_STORE_CONTRACT] = paths.some(
    path => VIEW_STORE_CONTRACT_PATH.test(path) && !path.endsWith('.md'),
  );
  // And the ops console's, the same way.
  result[OPS_CONSOLE] = paths.some(path => OPS_CONSOLE_PATH.test(path));
  // And the analytics catalog console's.
  result[CATALOG_CONSOLE] = paths.some(path => CATALOG_CONSOLE_PATH.test(path));
  // And the analytics insights console's.
  result[INSIGHTS_CONSOLE] = paths.some(path =>
    INSIGHTS_CONSOLE_PATH.test(path),
  );
  // And the Axon server's.
  result[AXON_SERVER] = paths.some(path => AXON_SERVER_PATH.test(path));
  // And the migrate-data image's.
  result[MIGRATE_DATA_IMAGE] = paths.some(path =>
    MIGRATE_DATA_IMAGE_PATH.test(path),
  );
  // And the hostile migration check's.
  result[MIGRATION_HOSTILE] = paths.some(
    path => MIGRATION_HOSTILE_PATH.test(path) && !path.endsWith('.md'),
  );
  // And the image platforms' proof.
  result[IMAGE_PLATFORMS] = paths.some(path => IMAGE_PLATFORMS_PATH.test(path));
  // And the image pins'.
  result[IMAGE_PINS] = paths.some(path => IMAGE_PINS_PATH.test(path));
  // And the chart's.
  result[HELM] = paths.some(path => HELM_PATH.test(path));
  // And the deployment/config keys', unless the JVM jobs already run them.
  result[DEPLOY_KEYS] =
    !result[JVM] &&
    paths.some(
      path => DEPLOY_KEYS_PATH.test(path) || APP_CONFIG_KEYS_PATH.test(path),
    );
  // And the skills validator's, gated by ci-gate (#8444).
  result[SKILLS] = paths.some(path => SKILLS_PATH.test(path));
  return result;
}

// Modules whose main/plugin outputs are consumed implicitly via KSP or included build-logic
// by every downstream domain/service module; changes to their main sources run all JVM shards.
const IMPLICIT_BUILD_MODULES = new Set([':compiler', ':gradle-plugin']);

// Shared test-support modules whose sources (even under src/test/) other modules depend on.
const SHARED_TEST_MODULES = new Set([
  ':test-dsl',
  ':test-query',
  ':test-spring-boot',
  ':tck',
  ':tck-containers',
  ':test-matrix',
]);

let cachedJvmGraph = null;

/**
 * Build the Gradle module reverse-dependency and shard map directly from
 * `settings.gradle.kts`, `build.gradle.kts`, each module's `build.gradle.kts`,
 * and `.github/workflows/ci.yml` so shard scoping never drifts from the build.
 */
function loadJvmGraph() {
  if (cachedJvmGraph) return cachedJvmGraph;
  const settings = readFileSync(join(REPO_ROOT, 'settings.gradle.kts'), 'utf8');
  const rootBuild = readFileSync(join(REPO_ROOT, 'build.gradle.kts'), 'utf8');
  const ciWorkflow = readFileSync(
    join(REPO_ROOT, '.github/workflows/ci.yml'),
    'utf8',
  );

  const dirs = new Map();
  for (const m of settings.matchAll(/include\("(:[^"]+)"\)/g)) {
    dirs.set(m[1], m[1].slice(1));
  }
  for (const m of settings.matchAll(
    /project\("(:[^"]+)"\)\.projectDir\s*=\s*file\("([^"]+)"\)/g,
  )) {
    dirs.set(m[1], m[2]);
  }
  // Sort longest directory prefix first so nested modules match before parents.
  const dirEntries = [...dirs.entries()].sort(
    (a, b) => b[1].length - a[1].length,
  );

  const mainRev = new Map();
  const testRev = new Map();
  const integRev = new Map();
  for (const p of dirs.keys()) {
    mainRev.set(p, new Set());
    testRev.set(p, new Set());
    integRev.set(p, new Set());
  }

  for (const [proj, dir] of dirs) {
    const buildFile = join(REPO_ROOT, dir, 'build.gradle.kts');
    if (!existsSync(buildFile)) continue;
    for (const line of readFileSync(buildFile, 'utf8').split('\n')) {
      if (/^\s*\/\//.test(line)) continue;
      const targets = [];
      for (const m of line.matchAll(/project\("(:[^"]+)"\)/g)) {
        if (dirs.has(m[1]) && m[1] !== proj) targets.push(m[1]);
      }
      for (const m of line.matchAll(/"me\.ahoo\.wow:wow-([a-z0-9-]+)"/g)) {
        const target = `:${m[1]}`;
        if (dirs.has(target) && target !== proj) targets.push(target);
      }
      if (targets.length === 0) continue;
      const isInteg = /\bintegrationTest[A-Z]/.test(line);
      const isTest = !isInteg && /\btest[A-Z]/.test(line);
      for (const target of targets) {
        if (isInteg) integRev.get(target).add(proj);
        else if (isTest) testRev.get(target).add(proj);
        else mainRev.get(target).add(proj);
      }
    }
  }

  const allCheckShards = workflowCheckShards(ciWorkflow);
  const integrationDefs = workflowShards(ciWorkflow);
  const allIntegrationShards = integrationDefs.map(s => s.shard);

  const checkProjectsByShard = new Map(allCheckShards.map(s => [s, new Set()]));
  const checkBlock = /val checkShards = mapOf\(([\s\S]*?)\n\)/.exec(
    rootBuild,
  )?.[1];
  const explicitlyAssigned = new Set();
  if (checkBlock) {
    for (const m of checkBlock.matchAll(
      /"([\w-]+)" to includedProjects\(([^)]+)\)/g,
    )) {
      const shard = m[1];
      if (!checkProjectsByShard.has(shard)) continue;
      for (const pm of m[2].matchAll(/"(:[^"]+)"/g)) {
        checkProjectsByShard.get(shard).add(pm[1]);
        explicitlyAssigned.add(pm[1]);
      }
    }
  }
  const restSet = checkProjectsByShard.get('rest') ?? new Set();
  const nonModuleProjects = new Set([
    ':bom',
    ':wow-dependencies',
    ':code-coverage-report',
  ]);
  for (const proj of dirs.keys()) {
    if (!explicitlyAssigned.has(proj) && !nonModuleProjects.has(proj)) {
      restSet.add(proj);
    }
  }

  const checkShardOf = new Map();
  for (const [shard, set] of checkProjectsByShard) {
    for (const proj of set) checkShardOf.set(proj, shard);
  }
  const integShardOf = new Map();
  for (const { shard, projects } of integrationDefs) {
    for (const proj of projects) integShardOf.set(proj, shard);
  }

  // Sanity-check against build.gradle.kts so shard lists stay aligned.
  const declaredCheck = gradleCheckShards(rootBuild);
  cachedJvmGraph = {
    dirEntries,
    mainRev,
    testRev,
    integRev,
    allCheckShards: allCheckShards.length ? allCheckShards : declaredCheck,
    allIntegrationShards,
    checkShardOf,
    integShardOf,
    nonModuleProjects,
  };
  return cachedJvmGraph;
}

/**
 * Compute the affected `check` and `integration` shards for a list of changed paths.
 * Fails safe to all shards on `fullShards`, root build/workflow/dependency changes,
 * BOM changes, implicit build-plugin/KSP main changes, or unknown paths.
 */
export function jvmShards(paths, { fullShards = false } = {}) {
  const graph = loadJvmGraph();
  if (!scopes(paths)[JVM]) {
    return { checkShards: [], integrationShards: [] };
  }
  const all = () => ({
    checkShards: [...graph.allCheckShards],
    integrationShards: [...graph.allIntegrationShards],
  });
  if (fullShards || paths.includes('*')) return all();

  const selectedCheck = new Set();
  const selectedInteg = new Set();
  const addCheckShard = proj => {
    const shard = graph.checkShardOf.get(proj);
    if (shard) selectedCheck.add(shard);
  };

  const addMainImpact = startProj => {
    const mainAffected = new Set([startProj]);
    const queue = [startProj];
    while (queue.length > 0) {
      const cur = queue.shift();
      for (const next of graph.mainRev.get(cur) || []) {
        if (!mainAffected.has(next)) {
          mainAffected.add(next);
          queue.push(next);
        }
      }
    }
    const checkAffected = new Set(mainAffected);
    for (const mod of mainAffected) {
      for (const t of graph.testRev.get(mod) || []) checkAffected.add(t);
    }
    const integAffected = new Set(checkAffected);
    for (const mod of mainAffected) {
      for (const i of graph.integRev.get(mod) || []) integAffected.add(i);
    }
    for (const mod of checkAffected) addCheckShard(mod);
    for (const mod of integAffected) {
      const shard = graph.integShardOf.get(mod);
      if (shard) selectedInteg.add(shard);
    }
  };

  for (const path of paths) {
    // The standalone `architecture` job is off while `jvm` is true, so the
    // check shards of the tasks it stands in for (`:architecture:test`,
    // `:http:auditTest`, `:spring-boot:auditTest`; `:query-tck:auditTest`'s
    // comes from KOTLIN_EXTERNAL_INPUTS) run instead. Added before every
    // branch below: the Gradle module graph a README's own path is looked up
    // in does not know which test reads the page.
    if (readsDesignIds(path)) addCheckShard(':architecture');
    if (readsQueryExamples(path)) addCheckShard(':http');
    if (DEPLOY_KEYS_PATH.test(path) || APP_CONFIG_KEYS_PATH.test(path))
      addCheckShard(':spring-boot');
    // `:architecture:test` also reads these test inputs of other modules
    // (`configurationMaps` and `spiConsumerTests` in its build script).
    if (
      path === 'host/spring-boot/src/test/resources/configuration-maps.json' ||
      path.startsWith('test/spi-consumer/src/test/')
    )
      addCheckShard(':architecture');
    if (!scopes([path])[JVM]) continue;
    const tsFixtureProjects = KOTLIN_TS_FIXTURES.get(path);
    if (tsFixtureProjects) {
      for (const proj of tsFixtureProjects) addCheckShard(proj);
      continue;
    }
    const externalInputProjects = KOTLIN_EXTERNAL_INPUTS.get(path);
    if (externalInputProjects) {
      for (const proj of externalInputProjects) addCheckShard(proj);
      continue;
    }
    const crossModuleProjects = CROSS_MODULE_TEST_INPUT_PREFIXES.find(
      ([prefix]) => path.startsWith(prefix),
    )?.[1];
    if (crossModuleProjects) {
      for (const proj of crossModuleProjects) addCheckShard(proj);
      continue;
    }
    const matched = graph.dirEntries.find(
      ([, dir]) => path === dir || path.startsWith(`${dir}/`),
    );
    if (!matched) {
      // examples/eshop/web/ stays in JVM_PATH only so ci.yml's `web` output
      // (`jvm || sdk`) runs eshop-web and eshop-web-e2e without changing ci.yml.
      // It is not a Gradle module, so avoid falling back to all 12 JVM shards
      // when no Gradle module matches; a README there got its shards above.
      if (path.startsWith('examples/eshop/web/')) continue;
      // Root build files, gradle/, build-logic/, config/, .github/, deploy/, etc.
      return all();
    }
    const [proj, dir] = matched;
    if (graph.nonModuleProjects.has(proj)) {
      // BOM, wow-dependencies, or coverage report changes affect the whole build.
      return all();
    }
    const rel = path.slice(dir.length + 1);
    const isTestOnly =
      rel.startsWith('src/test/') || rel.startsWith('src/integrationTest/');
    if (IMPLICIT_BUILD_MODULES.has(proj) && !isTestOnly) {
      return all();
    }
    // `:architecture:test` (its `switchSources` input) reads every Kotlin and Java source, the tests' included.
    if (/\.(?:kt|java)$/.test(rel)) addCheckShard(':architecture');
    if (isTestOnly && !SHARED_TEST_MODULES.has(proj)) {
      addCheckShard(proj);
      const integShard = graph.integShardOf.get(proj);
      if (integShard) selectedInteg.add(integShard);
      continue;
    }
    addMainImpact(proj);
    // `:spring-boot:auditTest` (KeyLevelTest and KeyNamingTest) reads every
    // module's configuration metadata (shipped YAML/properties/tpl files under
    // examples/ and platform/ already added `:spring-boot` via
    // APP_CONFIG_KEYS_PATH above).
    if (
      rel === 'src/main/resources/META-INF/spring-configuration-metadata.json'
    ) {
      addCheckShard(':spring-boot');
    }
    // Module build script or ABI dump changes must always run `:architecture:test` and `publicationCheck` (in `rest`).
    if (rel === 'build.gradle.kts' || rel.startsWith('api/')) {
      selectedCheck.add('rest');
    }
    // `:architecture:test` reads every module's main sources (the `moduleSources` input in its build script), and no
    // edge of the module graph says so.
    if (rel.startsWith('src/main/')) addCheckShard(':architecture');
  }

  return {
    checkShards: graph.allCheckShards.filter(s => selectedCheck.has(s)),
    integrationShards: graph.allIntegrationShards.filter(s =>
      selectedInteg.has(s),
    ),
  };
}

/**
 * Every output of the scope step for `paths`: the scopes, each `true` or
 * `false`, then the packages and shards that narrow the matrices.
 */
export function outputs(paths, { fullShards = false } = {}) {
  return {
    ...scopes(paths),
    unitPackages: unitPackages(paths),
    ...jvmShards(paths, { fullShards }),
  };
}

/**
 * What either of two sets of outputs turns on: a scope one of them has on, and
 * the packages and shards of both, in the order of `own`.
 */
export function union(own, other) {
  const result = { ...own };
  for (const [key, value] of Object.entries(other))
    result[key] = Array.isArray(value)
      ? [...new Set([...(own[key] ?? []), ...value])]
      : own[key] === true || value === true;
  return result;
}

/**
 * The outputs of the copy of this script under `root`, the pull request's own.
 * It runs as a process of its own, whose outputs go to a file of its own.
 */
function outputsOf(root) {
  const directory = mkdtempSync(join(tmpdir(), 'ci-scope-head-'));
  try {
    const file = join(directory, 'outputs');
    const env = { ...process.env, GITHUB_OUTPUT: file };
    delete env.HEAD_ROOT;
    execFileSync(
      process.execPath,
      [join(root, '.github/scripts/ci-scope.mjs')],
      { env, stdio: 'inherit' },
    );
    return Object.fromEntries(
      readFileSync(file, 'utf8')
        .split('\n')
        .filter(Boolean)
        .map(line => {
          const at = line.indexOf('=');
          return [line.slice(0, at), JSON.parse(line.slice(at + 1))];
        }),
    );
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(realpathSync(process.argv[1])).href
) {
  const {
    BASE_SHA,
    HEAD_SHA,
    GITHUB_OUTPUT,
    EVENT_NAME,
    FORCE_FULL_SHARDS,
    HEAD_ROOT,
  } = process.env;
  // No base (manual dispatch, a new branch's first push) runs everything.
  const paths =
    BASE_SHA && HEAD_SHA && !/^0+$/.test(BASE_SHA)
      ? execFileSync(
          'git',
          // Three dots: this branch's own changes, not main's since it branched.
          [
            'diff',
            '--no-renames',
            '--name-only',
            '-z',
            `${BASE_SHA}...${HEAD_SHA}`,
          ],
          { encoding: 'utf8' },
        )
          .split('\0')
          .filter(Boolean)
      : ['*'];
  const fullShards =
    FORCE_FULL_SHARDS === 'true' ||
    Boolean(EVENT_NAME && EVENT_NAME !== 'pull_request');
  const own = outputs(paths, { fullShards });
  // With HEAD_ROOT this is the base commit's copy, scoping a pull request: what
  // the pull request's own rules turn on is added, and nothing they turn off is.
  const result = HEAD_ROOT ? union(own, outputsOf(HEAD_ROOT)) : own;
  for (const [key, value] of Object.entries(result))
    appendFileSync(
      GITHUB_OUTPUT,
      `${key}=${Array.isArray(value) ? JSON.stringify(value) : value}\n`,
    );
}
