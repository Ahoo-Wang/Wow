/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import {
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join, posix } from 'node:path';
import { test } from 'node:test';
import {
  frozenSampleErrors,
  limitOf,
  LOWERED,
  PATHS,
  review,
  sizeErrors,
} from './pr-rules.mjs';
import { readProjectVersion, ROOT } from './project-version.mjs';
import { trackedFiles } from './repo-hygiene.mjs';
import { permissionsOf, workflowJobs } from './test-support/workflow-jobs.mjs';

const read = file => readFileSync(join(ROOT, file), 'utf8');
const TRACKED = trackedFiles();
const RC = '10.0.0-rc.32';

/** Changed files as GitHub answers them, from `path: changed lines`. */
const filesOf = changes =>
  Object.entries(changes).map(([filename, lines]) => ({
    filename,
    additions: Math.ceil(lines / 2),
    deletions: Math.floor(lines / 2),
  }));
const levelOf = (changes, version = RC) =>
  review({ files: filesOf(changes) }, version).level;

/** A changed file as GitHub answers it, with the lines of its patch. */
const modified = (filename, ...lines) => ({
  filename,
  status: 'modified',
  additions: lines.filter(line => line.startsWith('+')).length,
  deletions: lines.filter(line => line.startsWith('-')).length,
  patch: ['@@ -1,9 +1,9 @@', ...lines].join('\n'),
});

// ---- Which review a change asks for ----

const COMPILER = 'compiler/compiler/src/main/kotlin/me/ahoo/wow/compiler/model';
const DSL = 'test/test-dsl/src/main/kotlin/me/ahoo/wow/test';

test('the changed lines of published main code ask for a level, all together', () => {
  for (const [lines, level] of [
    [100, 'none'],
    [101, 'quick'],
    [300, 'quick'],
    [301, 'deep'],
  ])
    assert.equal(levelOf({ [`${COMPILER}/ModelReport.kt`]: lines }), level);
  assert.equal(
    levelOf({
      [`${COMPILER}/ModelReport.kt`]: 101,
      [`${DSL}/AggregateSpec.kt`]: 100,
      'platform/ops/console/src/pages/TopologyPage.tsx': 100,
    }),
    'deep',
  );
});

test('some paths ask for a level by themselves, and some for none at any size', () => {
  const levels = {
    deep: ['.github/workflows/package-deploy.yml'],
    quick: [
      // What cannot be taken back.
      'api/api/src/main/kotlin/me/ahoo/wow/api/naming/TypeNames.kt',
      'backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/log/MongoLogDocuments.kt',
      'core/spi/src/main/kotlin/me/ahoo/wow/spi/transport/EnvelopeCodec.kt',
      'edge/http/src/main/kotlin/me/ahoo/wow/http/WowRoutes.kt',
      'extensions/models/src/main/kotlin/me/ahoo/wow/models/tree/Leaf.kt',
      'migration/migrate-data/src/main/kotlin/me/ahoo/wow/migrate/MigrationMap.kt',
      'platform/view-store/view-store-domain/src/main/kotlin/me/ahoo/wow/viewstore/domain/ScopedIds.kt',
      `${COMPILER}/route/ServiceRouteResolver.kt`,
      // What goes wrong unseen.
      'api/api/src/main/kotlin/me/ahoo/wow/api/annotation/Access.kt',
      'core/runtime/src/main/kotlin/me/ahoo/wow/runtime/source/TopicSubscriptions.kt',
      'host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/security/IdentityRelaying.kt',
      'platform/ops/ops-server/src/main/kotlin/me/ahoo/wow/ops/server/OpsAuthorizer.kt',
      'typescript/wow-ai-tools/src/core/maskConditions.ts',
      'typescript/wow-ai-tools/src/core/redact.ts',
      'typescript/wow-ai-tools/src/view/withheldToken.ts',
      'typescript/wow-view-engine/src/filter/compile.ts',
      'typescript/wow-view-engine/src/record/compile.ts',
      `${COMPILER}/aggregate/AccessResolver.kt`,
      // CI, build, deployment and rulers.
      'test/architecture/src/signatureTest/resources/archunit_store/stored.rules',
      '.github/scripts/repo-hygiene.test.mjs',
      '.github/workflows/soak.yml',
      'codecov.yml',
      'core/runtime/build.gradle.kts',
      // They hold a version, and more than that.
      'deploy/helm/wow-service/Chart.yaml',
      'gradle.properties',
      'deploy/ops/values.yaml',
      'documentation/designs/exceptions.md',
      'documentation/designs/constitution.md',
      'documentation/designs/principles.md',
      'platform/ops/ops-server/Dockerfile',
      'typescript/wow-client/vitest.config.ts',
    ],
    none: [
      '.github/AGENTS.md',
      '.github/PULL_REQUEST_TEMPLATE',
      'backends/clickhouse/README.md',
      'compiler/gradle-plugin/src/test/kotlin/me/ahoo/wow/gradle/DockerfileFunctionalTest.kt',
      'core/kernel/src/test/kotlin/me/ahoo/wow/kernel/KernelTest.kt',
      'examples/eshop/web/src/pages/ShopPage.tsx',
      'platform/ops/console/src/app/App.test.tsx',
      'test/simulation/src/main/kotlin/me/ahoo/wow/simulation/BlockLog.kt',
      'typescript/wow-view-store/src/generated/index.ts',
      // What it takes in shows in pnpm-lock.yaml.
      'typescript/wow-client/package.json',
    ],
  };
  for (const [level, paths] of Object.entries(levels))
    for (const path of paths) {
      assert.equal(
        levelOf({ [path]: level === 'none' ? 900 : 1 }),
        level,
        path,
      );
      assert.ok(TRACKED.includes(path), `${path} is gone`);
    }
});

test('a file that leaves a listed directory is asked for by its old name', () => {
  const [file] = filesOf({ [`${COMPILER}/MongoLogDocuments.kt`]: 0 });
  const previous_filename =
    'backends/mongo/src/main/kotlin/MongoLogDocuments.kt';
  const files = [{ ...file, previous_filename }];
  assert.equal(review({ files }, RC).level, 'quick');
});

test('what is published and the configuration keys count from 10.0.0 on', () => {
  for (const path of [
    'compiler/gradle-plugin/api/gradle-plugin.api',
    'extensions/cosid/src/main/resources/META-INF/spring-configuration-metadata.json',
    // Markdown, and yet no document.
    'typescript/wow-react/test/api/index.api.md',
  ]) {
    assert.equal(levelOf({ [path]: 1 }), 'none');
    for (const version of ['10.0.0', '10.1.0-alpha.1', '11.0.0-rc.1'])
      assert.equal(levelOf({ [path]: 1 }, version), 'quick', path);
  }
});

// ---- The lines that only move a version, a digest or a commit ----

const PUBLISHES = '.github/workflows/package-deploy.yml';
const CHECKS = '.github/workflows/soak.yml';
const PROPERTIES = 'gradle.properties';
const CHART = 'deploy/helm/wow-service/Chart.yaml';
const [COMMIT, NEXT_COMMIT] = ['a', 'b'].map(digit => digit.repeat(40));
const [HASH, NEXT_HASH] = ['a', 'b'].map(digit => digit.repeat(64));
const [DIGEST, NEXT_DIGEST] = [HASH, NEXT_HASH].map(hash => `@sha256:${hash}`);
const LOCKFILE = 'pnpm-lock.yaml';
const PROVIDERS = '.github/gcp-ci/terraform/.terraform.lock.hcl';

/** The level a dependency bot's branch asks for, and the one anyone else's. */
const botLevel = (...files) => review({ files, bot: true }, RC).level;
const ownLevel = (...files) => review({ files }, RC).level;

const CHECKOUT = `      - uses: actions/checkout@${COMMIT} # v7.0.1`;
const NEXT_CHECKOUT = `      - uses: actions/checkout@${NEXT_COMMIT} # v7.0.2`;
const BUMP = [`-${CHECKOUT}`, `+${NEXT_CHECKOUT}`];

test('a dependency bot is exempt for each kind of pin it moves', () => {
  const platform = (hash, scheme = 'h1') =>
    `    "${scheme}:${scheme === 'h1' ? `${hash.slice(0, 43)}=` : hash}",`;
  for (const [what, file] of [
    ['an action by commit', modified(PUBLISHES, ...BUMP)],
    [
      'an action by tag',
      modified(
        PUBLISHES,
        '-        uses: renovatebot/github-action@v46.3.14',
        '+        uses: renovatebot/github-action@v46.3.15',
      ),
    ],
    [
      'Node',
      modified(
        PUBLISHES,
        '-          node-version: 24.23.0',
        '+          node-version: 24.24.0',
      ),
    ],
    [
      'Python, in quotes',
      modified(
        CHECKS,
        "-          python-version: '3.15.2'",
        "+          python-version: '3.15.3'",
      ),
    ],
    [
      'a tool of an action',
      modified(
        CHECKS,
        '-          version: v4.3.2',
        '+          version: v4.3.3',
      ),
    ],
    [
      'the npm CLI',
      modified(
        PUBLISHES,
        '-      NPM_VERSION: 11.21.2',
        '+      NPM_VERSION: 11.21.3',
      ),
    ],
    [
      'an image of a job',
      modified(
        PUBLISHES,
        `-      NODE_IMAGE: node:24.23.0${DIGEST}`,
        `+      NODE_IMAGE: node:24.24.0${NEXT_DIGEST}`,
      ),
    ],
    [
      'BuildKit',
      modified(
        PUBLISHES,
        `-          driver-opts: image=moby/buildkit:v0.35.1${DIGEST}`,
        `+          driver-opts: image=moby/buildkit:v0.35.2${NEXT_DIGEST}`,
      ),
    ],
    [
      'binfmt',
      modified(
        PUBLISHES,
        `-          image: docker.io/tonistiigi/binfmt:qemu-v10.2.1${DIGEST}`,
        `+          image: docker.io/tonistiigi/binfmt:qemu-v10.2.3${NEXT_DIGEST}`,
      ),
    ],
    [
      'an image of a manifest',
      modified(
        'deploy/mongodb/statefulset.yaml',
        `-          image: mongo:8.0.37${DIGEST}`,
        `+          image: mongo:8.0.38${NEXT_DIGEST}`,
      ),
    ],
    [
      'an image by its digest alone',
      modified(
        '.github/ga-e2e/backends/postgres.yaml',
        `-          image: postgres:17.12-alpine${DIGEST}`,
        `+          image: postgres:17.12-alpine${NEXT_DIGEST}`,
      ),
    ],
    [
      'a tag of a kustomization',
      modified(
        '.github/ga-e2e/backends/mongodb/kustomization.yaml',
        `-    newTag: 8.0.37${DIGEST}`,
        `+    newTag: 8.0.38${NEXT_DIGEST}`,
      ),
    ],
    [
      'a base image',
      modified(
        'platform/ops/ops-server/Dockerfile',
        `-FROM registry.example.com/dragonwell/dragonwell:25-ubuntu${DIGEST} AS base`,
        `+FROM registry.example.com/dragonwell/dragonwell:25-ubuntu${NEXT_DIGEST} AS base`,
      ),
    ],
    [
      'the default of a base image',
      modified(
        'deploy/eshop-basket/Dockerfile',
        `-ARG BASE_IMAGE=registry.example.com/dragonwell/dragonwell:25-ubuntu${DIGEST}`,
        `+ARG BASE_IMAGE=registry.example.com/dragonwell/dragonwell:25-ubuntu${NEXT_DIGEST}`,
      ),
    ],
    [
      'a download and its hash',
      modified(
        '.github/gcp-ci/golden-image/build-image.sh',
        '-RUNNER_VERSION="v2.339.0"',
        `-RUNNER_SHA256="${HASH}"`,
        '+RUNNER_VERSION="v2.339.1"',
        `+RUNNER_SHA256="${NEXT_HASH}"`,
      ),
    ],
    [
      'an image of a script',
      modified(
        '.github/gcp-ci/golden-image/build-image.sh',
        `-POSTGRES_IMAGE=postgres:17.11-alpine${DIGEST}`,
        `+POSTGRES_IMAGE=postgres:17.12-alpine${NEXT_DIGEST}`,
      ),
    ],
    [
      'Terraform and a provider',
      modified(
        '.github/gcp-ci/terraform/versions.tf',
        '-  required_version = ">= 1.17.2"',
        '+  required_version = ">= 1.17.3"',
        '   required_providers {',
        '-      version = "~> 6.49"',
        '+      version = "~> 6.50"',
      ),
    ],
    [
      'a JDK of the machines',
      modified(
        '.github/gcp-ci/bench-cluster/main.tf',
        '-  temurin25_version = "jdk-25.0.4+9"',
        `-  temurin25_sha256  = "${HASH}"`,
        '+  temurin25_version = "jdk-25.0.5.1+2"',
        `+  temurin25_sha256  = "${NEXT_HASH}"`,
      ),
    ],
    [
      'an image of the machines',
      modified(
        '.github/gcp-ci/terraform/cache-node.tf',
        `-  caddy_image             = "caddy:2.9.0-alpine${DIGEST}"`,
        `+  caddy_image             = "caddy:2.9.1-alpine${NEXT_DIGEST}"`,
      ),
    ],
    [
      // As many hashes as the provider has platforms, before and after.
      "a provider's lock",
      modified(
        PROVIDERS,
        '-  version     = "6.49.0"',
        '-  constraints = "~> 6.49"',
        '+  version     = "6.50.0"',
        '+  constraints = "~> 6.50"',
        '   hashes = [',
        `-${platform(HASH)}`,
        `+${platform(NEXT_HASH)}`,
        `+${platform(NEXT_HASH, 'zh')}`,
        '   ]',
      ),
    ],
    [
      'a version of the catalog of Gradle',
      modified(
        'gradle/libs.versions.toml',
        '-guava = "33.7.1-jre"',
        '-snappy-java = "1.1.10.12"',
        '+guava = "33.7.2-jre"',
        '+snappy-java = "1.1.10.13"',
      ),
    ],
    [
      "Gradle's wrapper",
      modified(
        'gradle/wrapper/gradle-wrapper.properties',
        `-distributionSha256Sum=${HASH}`,
        '-distributionUrl=https\\://services.gradle.org/distributions/gradle-9.9.3-bin.zip',
        `+distributionSha256Sum=${NEXT_HASH}`,
        '+distributionUrl=https\\://services.gradle.org/distributions/gradle-9.9.4-bin.zip',
      ),
    ],
    [
      'the catalog and an override of pnpm',
      modified(
        'pnpm-workspace.yaml',
        "-  '@ahoo-wang/fetcher': '^8.0.0'",
        "+  '@ahoo-wang/fetcher': '^8.0.1'",
        '   axe-core: ^4.14.1',
        '-  prettier: 3.10.1',
        '+  prettier: 3.10.2',
        '@@ -160,3 +160,3 @@ overrides:',
        "-  'undici@>=7.0.0 <7.30.1': ^7.30.4",
        "+  'undici@>=7.0.0 <7.30.1': ^7.30.5",
      ),
    ],
    [
      'pnpm',
      modified(
        'package.json',
        '-  "packageManager": "pnpm@10.34.9",',
        '+  "packageManager": "pnpm@10.34.10",',
      ),
    ],
  ]) {
    assert.equal(botLevel(file), 'none', what);
    assert.notEqual(ownLevel(file), 'none', `${what}, by hand`);
  }
});

test("whatever else a dependency bot's branch changes is read as anyone's", () => {
  const SETUP = `      - uses: actions/setup-node@${COMMIT} # v6.5.0`;
  const lines = {
    'a command': [
      '-        run: npm publish --provenance',
      '+        run: npm publish',
    ],
    'a condition': [
      "-    if: github.ref == 'refs/heads/main'",
      '+    if: always()',
    ],
    'a permission': ['-      contents: read', '+      contents: write'],
    'another action at the same commit': [
      `-${CHECKOUT}`,
      `+${CHECKOUT.replace('actions/', 'action/')}`,
    ],
    'a commit that becomes a tag': [
      `-${CHECKOUT}`,
      '+      - uses: actions/checkout@v7.0.2',
    ],
    'a tag that becomes a floating one': [
      '-        uses: renovatebot/github-action@v46.3.15',
      '+        uses: renovatebot/github-action@v46',
    ],
    'a tag that becomes one of two parts': [
      '-        uses: renovatebot/github-action@v46.3.15',
      '+        uses: renovatebot/github-action@v46.4',
    ],
    'a commit without its version': [
      `-${CHECKOUT}`,
      `+${NEXT_CHECKOUT.replace(/ #.*/, '')}`,
    ],
    'a new step, itself pinned': [`+${SETUP}`],
    'a step that goes': [`-${SETUP}`],
    'two steps that change places': [
      `-${CHECKOUT}`,
      `-${SETUP}`,
      `+${SETUP}`,
      `+${CHECKOUT}`,
    ],
    'a step that moves down': [`-${CHECKOUT}`, '     x', `+${NEXT_CHECKOUT}`],
    'another indent': [`-${CHECKOUT}`, `+  ${NEXT_CHECKOUT}`],
    'a line beside a pin': [...BUMP, '+        continue-on-error: true'],
    'a line away from a pin': [
      ...BUMP,
      '@@ -40,3 +40,4 @@ jobs:',
      '+        continue-on-error: true',
    ],
    'a command in place of a version': [
      '-      NPM_VERSION: 11.21.2',
      '+      NPM_VERSION: 11.21.3 && npm run x',
    ],
    'a version that the run computes': [
      '-      NPM_VERSION: 11.21.2',
      '+      NPM_VERSION: ${{ github.head_ref }}',
    ],
    'the JDK': [
      "-          java-version: '21'",
      "+          java-version: '25'",
    ],
    'another image': [
      `-          driver-opts: image=moby/buildkit:v0.35.1${DIGEST}`,
      `+          driver-opts: image=mobi/buildkit:v0.35.2${NEXT_DIGEST}`,
    ],
  };
  for (const [what, patch] of Object.entries(lines)) {
    assert.equal(botLevel(modified(PUBLISHES, ...patch)), 'deep', what);
    assert.equal(botLevel(modified(CHECKS, ...patch)), 'quick', what);
  }

  const files = {
    'a script that computes a version': modified(
      '.github/gcp-ci/golden-image/build-image.sh',
      '-RUNNER_VERSION="v2.339.0"',
      '+RUNNER_VERSION="v2$(id)"',
    ),
    'an image of another name': modified(
      'deploy/mongodb/statefulset.yaml',
      `-          image: mongo:8.0.37${DIGEST}`,
      `+          image: mango:8.0.38${NEXT_DIGEST}`,
    ),
    'an image without its digest': modified(
      'deploy/mongodb/statefulset.yaml',
      `-          image: mongo:8.0.37${DIGEST}`,
      '+          image: mongo:8.0.38',
    ),
    'another variant of an image': modified(
      '.github/ga-e2e/backends/postgres.yaml',
      `-          image: postgres:17.11-alpine${DIGEST}`,
      `+          image: postgres:17.12-slim${NEXT_DIGEST}`,
    ),
    'another stage': modified(
      'platform/ops/ops-server/Dockerfile',
      `-FROM busybox:1.38.0${DIGEST} AS base`,
      `+FROM busybox:1.38.1${NEXT_DIGEST} AS final`,
    ),
    'a wider range of Terraform': modified(
      '.github/gcp-ci/terraform/versions.tf',
      '-      version = "~> 6.49"',
      '+      version = ">= 6.50"',
    ),
    "a wider range in a provider's lock": modified(
      PROVIDERS,
      '-  constraints = "~> 6.49"',
      '+  constraints = ">= 6.50"',
    ),
    "a range without an end in a provider's lock": modified(
      PROVIDERS,
      '-  constraints = ">= 6.49"',
      '+  constraints = ">= 6.50"',
    ),
    "a second range in a provider's lock": modified(
      PROVIDERS,
      '-  constraints = "~> 6.49"',
      '+  constraints = ">= 6.0.0, ~> 6.50"',
    ),
    'an image of the lockfile': modified(
      LOCKFILE,
      `-  image: foo:1.0${DIGEST}`,
      `+  image: foo:1.1${NEXT_DIGEST}`,
    ),
    'hashes of a provider that go alone': modified(
      PROVIDERS,
      `-    "h1:${HASH.slice(0, 43)}=",`,
      `-    "zh:${HASH}",`,
    ),
    'hashes of a provider that come alone': modified(
      PROVIDERS,
      `+    "h1:${HASH.slice(0, 43)}=",`,
      `+    "zh:${HASH}",`,
    ),
    ...Object.fromEntries(
      Object.entries({
        'in another hunk': [
          '@@ -34,16 +34,14 @@ provider "registry.terraform.io/hashicorp/google-beta" {',
        ],
        // Two providers stand so close that one hunk may hold both.
        'in the same hunk': [
          '   ]',
          ' }',
          ' ',
          ' provider "registry.terraform.io/hashicorp/google-beta" {',
        ],
      }).map(([where, between]) => [
        `hashes of a provider that go while another one moves, ${where}`,
        modified(
          PROVIDERS,
          '-  version     = "6.49.0"',
          '+  version     = "6.50.0"',
          '   hashes = [',
          `-    "zh:${HASH}",`,
          `+    "zh:${NEXT_HASH}",`,
          ...between,
          '   version     = "6.50.0"',
          '   hashes = [',
          `-    "h1:${HASH.slice(0, 43)}=",`,
          `-    "zh:${HASH}",`,
          '   ]',
        ),
      ]),
    ),
    'hashes of a provider that only go as it moves': modified(
      PROVIDERS,
      '-  version     = "6.49.0"',
      '+  version     = "6.50.0"',
      '   hashes = [',
      `-    "zh:${HASH}",`,
      '   ]',
    ),
    'another hash of the same provider': modified(
      PROVIDERS,
      `-    "zh:${HASH}",`,
      `+    "zh:${NEXT_HASH}",`,
    ),
    'a new provider': modified(
      PROVIDERS,
      '+provider "registry.terraform.io/example/x" {',
      '+  version     = "1.0.0"',
      '+  hashes = [',
      `+    "zh:${HASH}",`,
      '+  ]',
      '+}',
    ),
    'another host of the wrapper': modified(
      'gradle/wrapper/gradle-wrapper.properties',
      '-distributionUrl=https\\://services.gradle.org/distributions/gradle-9.9.3-bin.zip',
      '+distributionUrl=https\\://example.com/distributions/gradle-9.9.4-bin.zip',
    ),
    'another module': modified(
      'gradle/libs.versions.toml',
      '-guava = { module = "com.google.guava:guava", version.ref = "guava" }',
      '+guava = { module = "com.example:guava", version.ref = "guava" }',
    ),
    'a plugin of the build': modified(
      'settings.gradle.kts',
      '-    id("org.gradle.toolchains.foojay-resolver-convention") version "0.9.0"',
      '+    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"',
    ),
    'a new override': modified(
      'pnpm-workspace.yaml',
      "+  'undici@<7.30.1': ^7.30.5",
    ),
    'an override of other versions': modified(
      'pnpm-workspace.yaml',
      "-  'undici@<7.30.1': ^7.30.4",
      "+  'undici@<7.30.5': ^7.30.5",
    ),
    'another package under a name': modified(
      'pnpm-workspace.yaml',
      '-  prettier: 3.10.1',
      '+  prettier: npm:prettier-x@3.10.2',
    ),
    'a range of the peers': modified(
      'pnpm-workspace.yaml',
      '-    react: ^19.0.0',
      '+    react: ^19.3.0',
    ),
    'a script of the workspace': modified(
      'package.json',
      '-    "test": "pnpm -r test",',
      '+    "test": "true",',
    ),
    // Code and limits.
    'main code': modified('core/spi/src/main/A.kt', '-val a = 1', '+val a = 2'),
    'a check script': modified('.github/scripts/ci-scope.mjs', '+x'),
    'an exception list': modified(
      'test/architecture/src/signatureTest/resources/archunit_store/stored.rules',
      '+1',
    ),
    'the limits of coverage': modified('codecov.yml', '+x'),
    // Nothing tells what these change, or it is no change of a line.
    ...Object.fromEntries(
      ['added', 'removed', 'renamed', 'copied', undefined].map(status => [
        `a pin of a file that is ${status}`,
        { ...modified(CHECKS, ...BUMP), status },
      ]),
    ),
    'a file without a patch': {
      ...modified(CHECKS, ...BUMP),
      patch: undefined,
    },
    'a patch without an added line': {
      ...modified(CHECKS, ...BUMP),
      additions: 2,
    },
    'a patch without a removed line': {
      ...modified(CHECKS, ...BUMP),
      deletions: 2,
    },
    'a file that only becomes executable': {
      filename: '.github/scripts/run-unpinned.sh',
      status: 'modified',
      additions: 0,
      deletions: 0,
    },
    'a lockfile that only becomes executable': {
      filename: LOCKFILE,
      status: 'modified',
      additions: 0,
      deletions: 0,
    },
    'a new lockfile': {
      filename: LOCKFILE,
      status: 'added',
      additions: 9,
      deletions: 0,
    },
  };
  for (const [what, file] of Object.entries(files)) {
    assert.equal(botLevel(file), 'quick', what);
    // A pin beside it covers nothing but itself.
    assert.equal(
      botLevel(modified(PUBLISHES, ...BUMP), file),
      'quick',
      `${what}, beside a pin`,
    );
  }
});

test("a dependency bot's lockfile is read, whatever the manifests beside it move", () => {
  const MANIFEST = 'package.json';
  const WORKSPACE = 'pnpm-workspace.yaml';
  const DAYJS = '    "dayjs": "^1.11.22",';
  const NEXT_DAYJS = '    "dayjs": "^1.11.23",';
  const manifest = modified(MANIFEST, `-${DAYJS}`, `+${NEXT_DAYJS}`);
  const catalog = modified(
    WORKSPACE,
    '-  dayjs: ^1.11.22',
    '+  dayjs: ^1.11.23',
  );
  const moves = {
    'a version at the root': [manifest],
    'a version of a scoped package, the last of its list': [
      modified(
        MANIFEST,
        '-    "@types/node": "26.6.12"',
        '+    "@types/node": "26.6.13"',
      ),
    ],
    'a version of the catalog': [catalog],
    'versions of both manifests': [manifest, catalog],
  };
  const others = {
    'a new dependency': [modified(MANIFEST, `+${NEXT_DAYJS}`)],
    'a new dependency from the catalog': [
      modified(MANIFEST, '+    "dayjs": "catalog:",'),
    ],
    'a new dependency beside a version that moves': [
      modified(
        MANIFEST,
        `-${DAYJS}`,
        `+${NEXT_DAYJS}`,
        '+    "dequal": "^2.0.3",',
      ),
    ],
    'a dependency that goes': [modified(MANIFEST, `-${DAYJS}`)],
    'a dependency of another name': [
      modified(
        MANIFEST,
        `-${DAYJS}`,
        `+${NEXT_DAYJS.replace('dayjs', 'day-js')}`,
      ),
    ],
    'a dependency from the catalog, of another name': [
      modified(
        MANIFEST,
        '-    "dayjs": "catalog:",',
        '+    "day-js": "catalog:",',
      ),
    ],
    'another package under a name': [
      modified(MANIFEST, `-${DAYJS}`, '+    "dayjs": "npm:day-js@1.11.23",'),
    ],
    'a script': [
      modified(MANIFEST, '-    "test": "vitest",', '+    "test": "true",'),
    ],
    'a new package of the catalog': [modified(WORKSPACE, '+  dayjs: ^1.11.23')],
    'a package of the catalog that goes': [
      modified(WORKSPACE, '-  dayjs: ^1.11.22'),
    ],
    'a package of the catalog, of another name': [
      modified(WORKSPACE, '-  dayjs: ^1.11.22', '+  day-js: ^1.11.23'),
    ],
    'a manifest without a patch': [{ ...manifest, patch: undefined }],
    'a new manifest': [{ ...manifest, status: 'added' }],
    'a manifest that goes': [{ ...manifest, status: 'removed' }],
    'a manifest under another name': [
      {
        ...manifest,
        filename: `${MANIFEST}.txt`,
        previous_filename: MANIFEST,
        status: 'renamed',
      },
    ],
    'one manifest of two': [catalog, modified(MANIFEST, `+${NEXT_DAYJS}`)],
  };
  for (const [level, cases] of [
    ['none', moves],
    ['quick', others],
  ])
    for (const [what, manifests] of Object.entries(cases)) {
      assert.equal(botLevel(...manifests), level, what);
      assert.equal(ownLevel(...manifests), 'quick', `${what}, by hand`);
    }

  const lockfile = modified(
    LOCKFILE,
    '-      dayjs: 1.11.22',
    '+      dayjs: 1.11.23',
  );
  const nested = {
    ...manifest,
    filename: 'typescript/wow-generator/package.json',
  };
  for (const [what, manifests] of Object.entries({
    'the lockfile alone': [],
    // No list has this manifest, so the lockfile alone asks for a reader.
    'a version of a nested package': [nested],
    ...moves,
    ...others,
  }))
    // GitHub gives no patch of a large lockfile.
    for (const patch of [lockfile.patch, undefined]) {
      const files = [...manifests, { ...lockfile, patch }];
      const { level, message } = review({ files, bot: true }, RC);
      const why = `${what}, ${patch ? 'with' : 'without'} a patch`;
      assert.equal(level, 'quick', why);
      assert.ok(message.includes(LOCKFILE), why);
      assert.equal(ownLevel(...files), 'quick', `${why}, by hand`);
    }
});

test('a dependency bot moves a pin to one fixed version, never to a range', () => {
  const catalog = version =>
    modified('gradle/libs.versions.toml', '-x = "1.0.0"', `+x = "${version}"`);
  const workspace = version =>
    modified('pnpm-workspace.yaml', '-  x: 1.0.0', `+  x: ${version}`);
  const jdk = version =>
    modified(
      '.github/gcp-ci/bench-cluster/main.tf',
      '-  temurin25_version = "jdk-25.0.0+36"',
      `+  temurin25_version = "${version}"`,
    );
  for (const version of [
    '2',
    '1.0.1',
    '33.7.2-jre',
    '10.0.0-rc.37',
    '17.12-alpine',
    '1.0.1-rc.1+build.5',
  ]) {
    assert.equal(botLevel(catalog(version)), 'none', version);
    // Gradle takes `2` as it stands. To npm it is a range.
    assert.equal(
      botLevel(workspace(version)),
      /^\d+\.\d+\.\d/.test(version) ? 'none' : 'quick',
      version,
    );
  }
  for (const version of ['jdk-25.0.1+8', 'jdk-25.0.5.1+2'])
    assert.equal(botLevel(jdk(version)), 'none', version);

  // Where npm or an action reads it, one with a part left out is a range too.
  const change = (file, line, was, now) =>
    modified(file, `-${line(was)}`, `+${line(now)}`);
  for (const [file, line, was, nexts, level] of [
    [
      PUBLISHES,
      version => `          node-version: ${version}`,
      '24.24.0',
      ['24', '24.24', 'v24.24.1', "'24'"],
      'deep',
    ],
    [
      PUBLISHES,
      version => `      NPM_VERSION: ${version}`,
      '11.21.2',
      ['11', '11.21', 'v11.21.3'],
      'deep',
    ],
    [
      CHECKS,
      version => `          python-version: '${version}'`,
      '3.15.2',
      ['3', '3.15'],
      'quick',
    ],
    [
      CHECKS,
      version => `          version: ${version}`,
      'v4.3.2',
      ['v4', 'v4.3', '4.3.3'],
      'quick',
    ],
    [
      'pnpm-workspace.yaml',
      version => `  prettier: ${version}`,
      '3.10.2',
      ['3', '3.10', 'v3.10', 'v3.10.3', '^3.10.3'],
      'quick',
    ],
    [
      'package.json',
      version => `  "packageManager": "pnpm@${version}",`,
      '10.34.9',
      ['10', '10.34'],
      'quick',
    ],
    [
      'package.json',
      version => `    "@types/node": "${version}",`,
      '^26.6.12',
      ['^26', '^26.6', '26.6.13', '~26.6.13', '>=26.6.13', '*', 'latest'],
      'quick',
    ],
  ])
    for (const version of nexts)
      assert.equal(
        botLevel(change(file, line, was, version)),
        level,
        line(version),
      );

  for (const version of [
    '+',
    '1+',
    '1.+',
    '1.0+',
    '1.0.+',
    '1.0-+',
    '1.0-rc+',
    '1.x',
    '1.X',
    '1.*',
    '1.0.x',
    '1.0.X',
    '1.0.*',
    'latest.release',
    '[1.0,2.0)',
  ]) {
    assert.equal(botLevel(catalog(version)), 'quick', version);
    assert.equal(botLevel(workspace(version)), 'quick', version);
    assert.equal(botLevel(workspace(`'^${version}'`)), 'quick', version);
  }
  assert.equal(botLevel(jdk('jdk-25.0.1+')), 'quick');
});

test('a dependency bot moves a `~>` of Terraform, never how far it reaches', () => {
  for (const [file, line] of [
    [
      '.github/gcp-ci/terraform/versions.tf',
      range => `      version = "${range}"`,
    ],
    [PROVIDERS, range => `  constraints = "${range}"`],
  ])
    for (const [was, now, level] of [
      ['~> 6.49', '~> 6.50', 'none'],
      ['~> 6.49.0', '~> 6.50.0', 'none'],
      ['~> 6.50.0', '~> 6.50', 'quick'],
      ['~> 6.50', '~> 6.50.0', 'quick'],
    ])
      assert.equal(
        botLevel(modified(file, `-${line(was)}`, `+${line(now)}`)),
        level,
        `${file}: ${was} to ${now}`,
      );
});

test('a release is exempt for the version it writes, and for nothing beside it', () => {
  /** The lines of a tracked file that a pattern finds, with another version. */
  const release = (file, pattern) => {
    const lines = read(file).match(pattern);
    const next = lines.map(line =>
      line.replace(readProjectVersion(), '10.98.0-rc.7'),
    );
    assert.notDeepEqual(next, lines, `${file} does not hold the version`);
    return [...lines.map(line => `-${line}`), ...next.map(line => `+${line}`)];
  };
  const version = release(PROPERTIES, /^version=.*$/gm);
  const chart = release(CHART, /^(version|appVersion):.*$/gm);
  assert.equal(version.length, 2);
  assert.equal(chart.length, 4);
  const [from, to] = version;
  assert.equal(
    ownLevel(modified(PROPERTIES, ...version), modified(CHART, ...chart)),
    'none',
  );

  for (const [what, file] of Object.entries({
    'the memory of the build': modified(
      PROPERTIES,
      '-org.gradle.jvmargs=-Xmx2g -Dfile.encoding=UTF-8',
      '+org.gradle.jvmargs=-Xmx4g -Dfile.encoding=UTF-8',
    ),
    'a number that is no version of ours': modified(
      PROPERTIES,
      '-systemProp.org.gradle.internal.network.retry.max.attempts=6',
      '+systemProp.org.gradle.internal.network.retry.max.attempts=1',
    ),
    'a flag beside the version': modified(
      PROPERTIES,
      ...version,
      '+org.gradle.caching=false',
    ),
    'a version that is none': modified(PROPERTIES, from, '+version=latest'),
    'a chart it depends on': modified(
      CHART,
      '-    version: 1.0.0',
      '+    version: 1.0.1',
    ),
    'the Kubernetes it runs on': modified(
      CHART,
      '-kubeVersion: ">=1.27.0-0"',
      '+kubeVersion: ">=1.20.0-0"',
    ),
    'an annotation': modified(CHART, ...chart, '+annotations:', '+  a: 1.0.0'),
    'one version that becomes the other': modified(
      CHART,
      '-version: 10.0.0',
      '+appVersion: 10.0.1',
    ),
    'a version without a patch': {
      ...modified(PROPERTIES, from, to),
      patch: undefined,
    },
    'a chart without a patch': {
      ...modified(CHART, ...chart),
      patch: undefined,
    },
    'a chart from elsewhere': {
      ...modified(CHART, ...chart),
      status: 'renamed',
      previous_filename: 'x/Chart.yaml',
    },
    'a chart that no release writes': modified(
      '.github/helm/umbrella/Chart.yaml',
      '-version: 0.0.0',
      '+version: 0.0.1',
    ),
    // The pins a dependency bot moves are read when anyone else moves them.
    'a dependency': modified(
      'gradle/libs.versions.toml',
      '-guava = "33.7.1-jre"',
      '+guava = "33.7.2-jre"',
    ),
  }))
    assert.equal(ownLevel(file), 'quick', what);
});

// ---- What the whole lockfile of pnpm may take in ----

// Whoever reviews a lockfile easily misses one line of thousands, and GitHub
// gives no patch of a large one. So the whole file is held here: each of its
// lines is one of these, and any other is a problem.

const NAME = String.raw`(?:@[\w.-]+/)?[\w.-]+`;
/** One version of the registry, with the peers it runs with, and a range. */
const ONE = String.raw`\d+\.\d+\.\d+(?:[-+][\w.+-]+)?`;
const RESOLVED = String.raw`${ONE}(?:\([\w@/.+()-]+\))?`;
const RANGE = String.raw`[~^<>=]*${ONE}(?: (?:\|\| )?[~^<>=]*${ONE})*`;

/** The pattern of a line: its indent, its key, and its value if it has one. */
const entry = (indent, key, value) => {
  const quotable = words => `(?:${words}|'(?:${words})')`;
  const after = value === undefined ? '' : ` ${quotable(value)}`;
  return new RegExp(`^ {${indent}}${quotable(key)}:${after}$`);
};

const LOCK_HEAD = [
  "lockfileVersion: '9.0'",
  'settings:',
  '  autoInstallPeers: true',
  '  excludeLinksFromLockfile: false',
];
const RESOLUTION = /^ {4}resolution: \{integrity: sha512-[\w+/]{86}==\}$/;
/** What may stand below each of the other keys at the top, in their order. */
const LOCKED = new Map([
  [
    'catalogs:',
    [
      entry(2, String.raw`[\w-]+`),
      entry(4, NAME),
      entry(6, 'specifier', RANGE),
      entry(6, 'version', ONE),
    ],
  ],
  [
    'overrides:',
    [
      entry(
        2,
        String.raw`[\w@/.<>=^~| -]+`,
        String.raw`[~^]?${ONE}(?: \|\| [~^]?${ONE})*`,
      ),
    ],
  ],
  [
    'importers:',
    [
      entry(2, String.raw`[\w./-]+`),
      entry(4, 'dependencies|devDependencies|optionalDependencies'),
      entry(6, NAME),
      entry(8, 'specifier', `catalog:(?:peers)?|workspace:[*~^]|${RANGE}`),
      // A link leads to the workspace's package of that name: see below.
      entry(8, 'version', String.raw`${RESOLVED}|link:\.\.(?:/[\w.-]+)+`),
    ],
  ],
  [
    'packages:',
    [
      entry(2, `${NAME}@${ONE}`),
      RESOLUTION,
      /^ {4}(?:bundledDependencies|cpu|deprecated|engines|hasBin|libc|os|peerDependencies|peerDependenciesMeta):/,
      /^ {6}/,
    ],
  ],
  [
    'snapshots:',
    [
      entry(2, `${NAME}@${RESOLVED}`),
      entry(2, `${NAME}@${RESOLVED}`, String.raw`\{\}`),
      entry(4, 'dependencies|optionalDependencies|transitivePeerDependencies'),
      entry(4, 'optional', 'true'),
      entry(6, NAME, RESOLVED),
      new RegExp(`^ {6}- (?:${NAME}|'${NAME}')$`),
    ],
  ],
]);

/**
 * The directories that a pnpm-workspace.yaml names, up to its next key at the
 * top. An exclusion, or any other form this does not know, throws, rather than
 * let a link through.
 */
function workspaceDirectories(manifest) {
  const lines = manifest.split('\n');
  const start = lines.indexOf('packages:') + 1;
  assert.ok(start > 0, 'pnpm-workspace.yaml: no line is `packages:`');
  const end = lines.findIndex((line, n) => n >= start && /^[^\s#-]/.test(line));
  return lines
    .slice(start, end < 0 ? undefined : end)
    .filter(line => !/^\s*(?:#|$)/.test(line))
    .map(line => {
      const [, directory] = /^ {2}- ([\w./*-]+)$/.exec(line) ?? [];
      assert.ok(directory, `pnpm-workspace.yaml: not a directory: ${line}`);
      return directory;
    });
}
const MEMBERS = workspaceDirectories(read('pnpm-workspace.yaml'));
const MANIFESTS = MEMBERS.map(directory => {
  const path = directory.replaceAll('.', '\\.').replaceAll('*', '[^/]+');
  return new RegExp(`^${path}/package\\.json$`);
});
/** The name of each package of the workspace, by its directory. */
const WORKSPACE_PACKAGES = new Map();
for (const file of TRACKED)
  if (MANIFESTS.some(pattern => pattern.test(file)))
    WORKSPACE_PACKAGES.set(posix.dirname(file), JSON.parse(read(file)).name);

/**
 * The lines of a lockfile that take something from elsewhere than the registry,
 * by its hash, or this workspace, by its name, and those that change how pnpm
 * reads it.
 */
function lockfileProblems(text) {
  const lines = text.split('\n').filter(line => line !== '');
  const rest = lines.splice(LOCK_HEAD.length);
  const problems = lines.filter((line, n) => line !== LOCK_HEAD[n]);
  const keys = [];
  let importer = '';
  let dep = '';
  for (const [n, line] of rest.entries()) {
    if (/^\S/.test(line)) {
      keys.push(line);
      importer = dep = '';
      continue;
    }
    const key = keys.at(-1);
    if (key === 'importers:') {
      const [, indent, name] = /^( {2,6})'?([^\s':]+)'?:$/.exec(line) ?? [];
      if (indent?.length === 2) importer = name;
      if (indent) dep = indent.length === 6 ? name : '';
    }
    const [, link] = /: '?link:([^']+)/.exec(line) ?? [];
    if (
      !LOCKED.get(key)?.some(pattern => pattern.test(line)) ||
      (link && WORKSPACE_PACKAGES.get(posix.join(importer, link)) !== dep) ||
      // Each package has its hash, right below its name.
      (key === 'packages:' &&
        /^ {2}\S/.test(line) &&
        !RESOLUTION.test(rest[n + 1]))
    )
      problems.push(line);
  }
  if (keys.join() !== [...LOCKED.keys()].join()) problems.push(keys.join());
  return problems;
}

test('the lockfile takes every package from the registry, by its hash, or from the workspace', () => {
  const lockfile = read(LOCKFILE);
  assert.ok(lockfile.match(/^ {4}resolution: /gm).length > 1000);
  assert.deepEqual(lockfileProblems(lockfile), []);
});

const DISPATCHER = '.github/gcp-ci/dispatcher';

test('the packages a lockfile may link to are those of the workspace', () => {
  assert.ok(WORKSPACE_PACKAGES.size > 0);
  assert.equal(
    WORKSPACE_PACKAGES.get('typescript/wow-client'),
    '@ahoo-wang/wow-client',
  );
  assert.ok(TRACKED.includes(`${DISPATCHER}/package.json`));
  assert.ok(!WORKSPACE_PACKAGES.has(DISPATCHER));
});

test('a workspace that names its packages in a form not known here is refused', () => {
  const directories = (...lines) =>
    workspaceDirectories(['packages:', ...lines].join('\n'));
  assert.deepEqual(
    directories(
      '  - typescript/*',
      '',
      '  # The site.',
      '# And its pages.',
      '  - documentation',
      '',
      'allowBuilds:',
      '  esbuild: true',
    ),
    ['typescript/*', 'documentation'],
  );
  // Without a key after it, too.
  assert.deepEqual(directories('  - a', '', '  - b'), ['a', 'b']);
  for (const entry of [
    "  - '!typescript/wow-view-store'",
    '  - "!typescript/wow-view-store"',
    "  - 'documentation'",
    '  - documentation # the site',
    '    - documentation',
    '- documentation',
  ])
    for (const between of [[], [''], ['', '# The site.']])
      assert.throws(
        () => directories('  - typescript/*', ...between, entry, 'catalog:'),
        /not a directory: /,
        [...between, entry].join('\n'),
      );
  assert.throws(() => workspaceDirectories("packages: ['a']"), /no line is/);
});

test('a lockfile that takes a package from elsewhere is told', () => {
  const SOUND = `${LOCK_HEAD.join('\n')}

catalogs:
  default:
    react:
      specifier: ^19.3.0
      version: 19.3.1

overrides:
  undici@>=7.0.0 <7.30.1: ^7.30.5

importers:

  typescript/wow-react:
    dependencies:
      '@ahoo-wang/wow-client':
        specifier: workspace:~
        version: link:../wow-client
      react:
        specifier: 'catalog:'
        version: 19.3.1(scheduler@0.28.0)

packages:

  react@19.3.1:
    resolution: {integrity: sha512-${'a'.repeat(86)}==}
    engines: {node: '>=0.10.0'}

snapshots:

  react@19.3.1(scheduler@0.28.0):
    dependencies:
      scheduler: 0.28.0
    optionalDependencies:
      fsevents: 2.3.3
`;
  assert.deepEqual(lockfileProblems(SOUND), []);
  /** What is told once a line of it has become another. */
  const told = (line, ...others) => {
    assert.equal(SOUND.split(`\n${line}\n`).length, 2, line);
    return lockfileProblems(
      SOUND.replace(`\n${line}\n`, () => `\n${others.join('\n')}\n`),
    );
  };

  const WORKSPACE = 'link:../wow-client';
  const LINKED = `        version: ${WORKSPACE}`;
  for (const line of [
    '      specifier: ^19.3.0',
    '      version: 19.3.1',
    '  undici@>=7.0.0 <7.30.1: ^7.30.5',
    "        specifier: 'catalog:'",
    '        version: 19.3.1(scheduler@0.28.0)',
    LINKED,
    '      scheduler: 0.28.0',
    '      fsevents: 2.3.3',
  ])
    for (const address of [
      // Only what a package of the workspace resolves to is a link.
      ...(line.startsWith('        version:') ? [] : [WORKSPACE]),
      'link:../evil',
      'link:../../../wow-client',
      'link:/evil',
      'link:.',
      'file:../evil.tgz',
      'http://evil.example/evil.tgz',
      'https://evil.example/evil.tgz',
      'git://evil.example/evil.git',
      'git+https://evil.example/evil.git',
      'git+ssh://git@evil.example/evil.git',
      'github:evil/evil',
      'https://codeload.github.com/evil/evil/tar.gz/1.0.0',
      'npm:evil@1.0.0',
      'evil@1.0.0',
      'latest',
      '1.0',
    ])
      for (const value of [address, `'${address}'`]) {
        const changed = line.replace(/: .*$/, () => `: ${value}`);
        assert.deepEqual(told(line, changed), [changed]);
      }

  /** What is told of a dependency of typescript/wow-react that is a link. */
  const linked = (name, link) =>
    told(
      `      '@ahoo-wang/wow-client':\n        specifier: workspace:~\n${LINKED}`,
      `      '${name}':`,
      '        specifier: workspace:~',
      `        version: link:${link}`,
    );
  const { name: dispatcher } = JSON.parse(read(`${DISPATCHER}/package.json`));
  assert.deepEqual(
    linked('@ahoo-wang/wow-view-store', '../wow-view-store'),
    [],
  );
  for (const [name, link] of [
    // In the repository, and yet no package of the workspace.
    ['@ahoo-wang/wow-client', `../../${DISPATCHER}`],
    [dispatcher, `../../${DISPATCHER}`],
    // A package of the workspace, and yet another one.
    ['@ahoo-wang/wow-client', '../wow-react'],
    ['@ahoo-wang/wow-client', '../wow-view-store'],
    ['@ahoo-wang/wow-view-store', '../wow-client'],
  ])
    assert.deepEqual(
      linked(name, link),
      [`        version: link:${link}`],
      `${name} at ${link}`,
    );

  const HASHED = `    resolution: {integrity: sha512-${'a'.repeat(86)}==}`;
  for (const [what, line, ...others] of [
    ['a setting', LOCK_HEAD[2], '  autoInstallPeers: false'],
    ['a setting that goes', LOCK_HEAD[3]],
    ['a new setting', LOCK_HEAD[3], LOCK_HEAD[3], '  dedupePeers: true'],
    [
      'patches of packages',
      'overrides:',
      'patchedDependencies:',
      `  react@19.3.1: ${HASH}`,
      'overrides:',
    ],
    ['a hook', 'overrides:', 'pnpmfileChecksum: a', 'overrides:'],
    ['a key in quotes', 'packages:', "'packages':"],
    ['a key twice', 'packages:', 'packages:', 'packages:'],
    ['a key that goes', 'overrides:'],
    ['a tarball', HASHED, '    resolution: {tarball: https://evil.example/x}'],
    [
      'a tarball beside a hash',
      HASHED,
      HASHED.replace('}', ', tarball: https://evil.example/x}'),
    ],
    [
      'a tarball below its key',
      HASHED,
      '    resolution:',
      '      tarball: https://evil.example/x',
    ],
    [
      'a repository',
      HASHED,
      `    resolution: {commit: ${COMMIT}, repo: https://evil.example/x, type: git}`,
    ],
    [
      'a directory',
      HASHED,
      '    resolution: {directory: ../x, type: directory}',
    ],
    ['a weaker hash', HASHED, '    resolution: {integrity: sha1-aaaa}'],
    ['no hash', HASHED],
    [
      'a package by its address',
      '  react@19.3.1:',
      '  react@https://evil.example/x:',
    ],
    ['a package of another name', HASHED, HASHED, '    name: evil'],
    [
      'a range without a version',
      '      specifier: ^19.3.0',
      "      specifier: '*'",
    ],
    [
      'a dependency in braces',
      '      scheduler: 0.28.0',
      '      scheduler: {version: 0.28.0}',
    ],
  ])
    assert.notDeepEqual(told(line, ...others), [], what);
});

// ---- The lists ----

/** The patterns one with `(a|b)` stands for, each without a choice in it. */
function choices(pattern) {
  const group = /\((?!\?)([^()]*)\)/.exec(pattern);
  return group === null
    ? pattern.split('|')
    : group[1]
        .split('|')
        .flatMap(choice => choices(pattern.replace(group[0], () => choice)));
}

test('each path of a list, and each choice in it, still names a file', () => {
  // A directory that moves would otherwise leave its list without a word.
  const patterns = Object.values(PATHS).flat();
  const all = patterns.flatMap(({ source, flags }) =>
    choices(source).map(choice => new RegExp(choice, flags)),
  );
  assert.ok(all.length > patterns.length);
  for (const choice of all)
    assert.ok(
      TRACKED.some(file => choice.test(file)),
      `${choice}`,
    );
});

test('published main code is what AGENTS.md calls so', () => {
  const [, row] = /^\| Published main code: ([^;]+);/m.exec(read('AGENTS.md'));
  const named = [...row.matchAll(/`([^`]+)`/g)].map(
    ([, name]) => new RegExp(`^${name.replace('*', '[^/]*')}/`),
  );
  const sources = TRACKED.filter(
    file =>
      /\/src\/main\/kotlin\/|^typescript\/[^/]+\/src\//.test(file) &&
      !file.includes('/generated/'),
  );
  assert.ok(sources.length > 1000);
  for (const file of sources)
    assert.equal(
      review({ files: filesOf({ [file]: 1 }) }, RC).lines > 0,
      named.some(name => name.test(file)),
      file,
    );
});

test('the workflows that publish or hold a secret are the listed ones', () => {
  const publishes = ([name, { body }]) =>
    /secrets(?:\.(?!GITHUB_TOKEN\b)|:)/.test(body) ||
    // The coverage job's id-token reaches Codecov alone.
    (name !== 'coverage' &&
      /(packages|pages|id-token): *write|write-all/.test(
        permissionsOf(body, 4) ?? '',
      ));
  for (const file of readdirSync(join(ROOT, '.github/workflows')))
    assert.equal(
      levelOf({ [`.github/workflows/${file}`]: 1 }) === 'deep',
      Object.entries(workflowJobs(file)).some(publishes),
      file,
    );
});

// ---- The review line ----

const SPI = { 'core/spi/src/main/kotlin/A.kt': 20 };
const RELEASE = { '.github/workflows/package-deploy.yml': 2 };
const judge = (changes, body) => review({ files: filesOf(changes), body }, RC);
const REPORT = 'https://github.com/Ahoo-Wang/Wow/pull/1#issuecomment-2';

test('what a body says of its review, against what the change asks for', () => {
  const template = read('.github/PULL_REQUEST_TEMPLATE');
  const filled = template.replace(/^Review:$/m, 'Review: quick eccdb011dc 0');
  for (const [changes, body, verdict] of [
    [SPI, 'Review: quick eccdb011dc 0', 'pass'],
    // A deep one says where its report is, at 0 findings too; a quick one need not.
    [SPI, 'Review: deep eccdb011dc 0', 'refused'],
    [SPI, `Review: deep eccdb011dc 0 ${REPORT}`, 'pass'],
    [RELEASE, 'Review: deep eccdb011dc 0', 'refused'],
    [RELEASE, 'Review: deep eccdb011dc 0, report below', 'pass'],
    [SPI, `Review: deep eccdb011dc 2 ${REPORT}`, 'pass'],
    [RELEASE, `Review: deep eccdb011dc 2, all fixed: ${REPORT}`, 'pass'],
    // What was found is kept, whatever the change asked for.
    [SPI, 'Review: deep eccdb011dc 2', 'refused'],
    [{ 'README.md': 9 }, 'Review: deep eccdb011dc 2, all fixed', 'refused'],
    [{ 'README.md': 9 }, null, 'pass'],
    // As people and tools write it.
    [SPI, filled, 'pass'],
    [SPI, 'x\r\n\r\n- **Review:** `Quick` `eccdb011dc` 0\r\n', 'pass'],
    [SPI, '## Review: quick eccdb011dc 0', 'pass'],
    [SPI, '1. Review: quick eccdb011dc 0', 'pass'],
    [SPI, 'about `<!--`\nReview: quick eccdb011dc 0', 'pass'],
    // Nothing is said, or not enough.
    [SPI, null, 'refused'],
    [SPI, template, 'refused'],
    [SPI, '<!--\nReview: quick eccdb011dc 0\n-->', 'refused'],
    [SPI, 'The Review: quick eccdb011dc 0', 'refused'],
    [SPI, 'Review: quick eccdb011dc', 'refused'],
    [SPI, 'Review: quick main 0', 'refused'],
    [SPI, 'Review: none a small fix', 'refused'],
    [RELEASE, 'Review: quick eccdb011dc 0', 'refused'],
    // A finding makes the quick review a deep one.
    [SPI, 'Review: quick eccdb011dc 5', 'refused'],
    [SPI, 'Review: quick eccdb011dc 5\nReview: quick a0920c5140 0', 'refused'],
    [
      SPI,
      `Review: quick eccdb011dc 5 ${REPORT}\nReview: deep a0920c5140 0 below`,
      'pass',
    ],
    [
      SPI,
      'Review: quick eccdb011dc 5\nReview: deep a0920c5140 0 below',
      'refused',
    ],
    [SPI, 'Review: deep eccdb011dc 5 below\n\n1. x', 'pass'],
    // Whoever read a small change found something: it is no small one.
    [{ 'README.md': 9 }, `Review: quick eccdb011dc 5 ${REPORT}`, 'refused'],
    [
      SPI,
      `Review: quick eccdb011dc 5 ${REPORT}\nReview: none only a move`,
      'refused',
    ],
    // An example is no word of its own.
    [
      SPI,
      'Review: quick eccdb011dc 0\n```\nReview: quick eccdb011dc 5\n```',
      'pass',
    ],
    [SPI, '~~~text\r\nReview: quick eccdb011dc 0\r\n~~~', 'refused'],
    // One wording lowers a level.
    [RELEASE, 'Review: none only a move: ManifestTree in two', 'lowered'],
    [SPI, 'Review: none only comments.', 'lowered'],
    [SPI, 'Review: none only a move and a fix of the lease', 'refused'],
    [SPI, 'Review: none move the check, just 5 lines', 'refused'],
    [SPI, 'Review: none renames the stored field, only in JSON', 'refused'],
    [SPI, 'Review: none comment and code, only small', 'refused'],
  ]) {
    const { verdict: found, message } = judge(changes, body);
    assert.equal(found, verdict, `${body}`);
    assert.equal(message === '', verdict === 'pass');
  }
});

test('a refusal names the files and the lines to write, as the template and CONTRIBUTING.md do', () => {
  const files = Array.from({ length: 7 }, (_, i) => `${COMPILER}/F${i}.kt`);
  const large = Object.fromEntries(files.map(file => [file, 50]));
  assert.match(judge(large, '').message, /350 changed .*F4\.kt, and 2 more\n/);
  assert.match(
    judge(large, '').message,
    /\nReview: deep <commit> <findings of medium or above> <link to the report, or "below">\n/,
  );

  // Copied as they stand, they work.
  for (const findings of [0, 2])
    assert.match(
      judge(SPI, `Review: deep eccdb011dc ${findings}`).message,
      /\nReview: deep <commit> <findings of medium or above> <link>$/,
    );
  assert.equal(judge(SPI, `Review: deep eccdb011dc 2 ${REPORT}`).findings, 2);
  assert.equal(judge(SPI, 'Review: none only a move').findings, undefined);
  // A later line does not take back what an earlier one found.
  assert.equal(
    judge(SPI, 'Review: quick eccdb011dc 5\nReview: deep a0920c5140 0')
      .findings,
    5,
  );
  assert.match(
    judge(SPI, `Review: quick eccdb011dc 2 ${REPORT}`).message,
    /so a deep one follows/,
  );
  const { message } = judge(SPI, 'Review: quick eccdb011dc');
  assert.match(message, /Its body says "Review: quick eccdb011dc"\.\n/);
  const [quick, ...lowered] = message.match(/^Review: .*$/gm);
  const read_ = quick.replace(/<commit> <.*>$/, 'eccdb011dc 0');
  assert.equal(judge(SPI, read_).verdict, 'pass');
  assert.equal(lowered.length, 3);
  for (const line of lowered)
    assert.equal(judge(SPI, line).verdict, 'lowered', line);

  for (const page of ['CONTRIBUTING.md', '.github/PULL_REQUEST_TEMPLATE'])
    for (const words of [
      'deep <commit> <findings of medium or above>',
      ...LOWERED,
    ])
      assert.ok(read(page).includes(words), `${page}: ${words}`);
});

// ---- The size of a rule file ----

test('every rule file and design page has its limit', () => {
  assert.deepEqual(
    TRACKED.filter(file => /(^|\/)AGENTS\.md$/.test(file) && !limitOf(file)),
    [],
  );
  assert.equal(limitOf('CONTRIBUTING.md'), 16384);
  assert.equal(limitOf('.github/RULES.md'), 8192);
  const designs = 'documentation/designs';
  const rows = read(`${designs}/README.md`).matchAll(
    /^\| (\[.*?) \|.*\| .*?(\d+) KB/gm,
  );
  const pages = [...rows].flatMap(([, links, limit]) =>
    [...links.matchAll(/\((.*?)\)/g)].map(([, page]) => [page, Number(limit)]),
  );
  assert.ok(pages.length > 10);
  // A page the table does not name is one nobody is sent to.
  assert.deepEqual(
    pages.map(([page]) => `${designs}/${page}`).sort(),
    TRACKED.filter(
      file => file.startsWith(`${designs}/`) && !file.endsWith('/README.md'),
    ).sort(),
  );
  for (const [page, limit] of pages)
    assert.equal(limitOf(`${designs}/${page}`), limit * 1024, page);
  assert.equal(limitOf(`${designs}/README.md`), undefined);
});

test('no file grows over its limit, and one that is over it may stay or shrink', () => {
  const errors = (was, now, previous_filename) =>
    sizeErrors(
      [{ filename: 'AGENTS.md', previous_filename }],
      { [previous_filename ?? 'AGENTS.md']: was },
      { 'AGENTS.md': now },
    );
  assert.deepEqual(errors(100, 16384), []);
  assert.match(
    errors(16300, 16385)[0],
    /^AGENTS\.md may have 16384 .* 16300 to 16385\./,
  );
  assert.equal(errors(undefined, 16385).length, 1);
  assert.deepEqual(errors(20000, 20000), []);
  assert.deepEqual(errors(20000, 19000), []);
  assert.equal(errors(20000, 20001).length, 1);
  assert.deepEqual(errors(20000, 19000, 'OLD.md'), []);
  assert.deepEqual(errors(20000, undefined), []);
});

// ---- The whole check, with a `gh` that answers from files ----

const FAKE_GH = `#!/usr/bin/env bash
answer="$ANSWERS/\${*//\\//_}"
[[ $* != *...bad0bad* ]] || { echo "HTTP 404: gh $*" >&2; exit 1; }
[[ -e $answer ]] || { echo "HTTP 502: gh $*" >&2; exit 1; }
cat "$answer"
`;

/**
 * Runs pr-safety.sh as the workflow does; `pages` are GitHub's lists of files, `reads` those of the
 * pull request at an earlier commit, and `tracked` the sizes of the base's files.
 */
function prSafety({
  pages,
  body,
  ref = 'fix/x',
  sha = 'eccdb011dc',
  fork = false,
  sizes = {},
  reads = {},
  tracked = { a: 1 },
  baseVersion,
}) {
  const dir = mkdtempSync(join(tmpdir(), 'pr-safety-'));
  const pull = 'api repos/o/r/pulls/7';
  const tree = bytes => ({
    truncated: false,
    tree: Object.entries(bytes).map(([path, size]) => ({
      path,
      size,
      type: 'blob',
    })),
  });
  const answers = {
    [pull]: {
      changed_files: pages.flat().length,
      labels: [],
      body,
      base: { ref: 'release/10.x', sha: 'base', repo: { full_name: 'o/r' } },
      head: { ref, sha, repo: { full_name: fork ? 'x/r' : 'o/r' } },
    },
    [`api --paginate --slurp ${pull.slice(4)}/files?per_page=100`]: pages,
    'api repos/o/r/git/trees/base?recursive=1': tree(tracked),
    ...Object.fromEntries(
      Object.entries(reads).map(([commit, files]) => [
        `api repos/o/r/compare/release%2F10.x...${commit}?per_page=1`,
        { files },
      ]),
    ),
    ...(baseVersion && {
      'api repos/o/r/contents/gradle.properties?ref=release%2F10.x': {
        content: Buffer.from(`version=${baseVersion}\n`).toString('base64'),
      },
    }),
    ...(sizes.fork && {
      [`api repos/o/r/compare/release%2F10.x...${sha}?per_page=1`]: {
        merge_base_commit: { sha: 'fork' },
      },
      'api repos/o/r/git/trees/fork?recursive=1': tree(sizes.fork),
      [`api repos/o/r/git/trees/${sha}?recursive=1`]: tree(sizes.head),
    }),
  };
  try {
    writeFileSync(join(dir, 'gh'), FAKE_GH, { mode: 0o755 });
    for (const [call, answer] of Object.entries(answers))
      writeFileSync(
        join(dir, call.replaceAll('/', '_')),
        JSON.stringify(answer),
      );
    const before = readdirSync(dir).length;
    const run = spawnSync(
      'bash',
      [join(ROOT, '.github/scripts/pr-safety.sh')],
      {
        cwd: dir,
        encoding: 'utf8',
        env: {
          ...process.env,
          PATH: `${dir}:${process.env.PATH}`,
          ANSWERS: dir,
          GH_REPO: 'o/r',
          PR_NUMBER: '7',
        },
      },
    );
    assert.equal(readdirSync(dir).length, before, 'it wrote a file');
    return { ...run, commands: run.stdout.match(/^\s*::.*$/gm) ?? [] };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

test('PR Safety reads every page of files, and runs nothing a path or a body says', () => {
  const evil =
    '$(touch owned)`touch owned`";touch owned;\'\n::add-mask::a\r::error::%0A::b';
  const pages = [
    filesOf({ 'README.md': 1 }),
    filesOf({ [`core/spi/src/main/${evil}`]: 1, 'typescript/AGENTS.md': 1 }),
  ];
  const sizes = {
    fork: { 'typescript/AGENTS.md': 9000 },
    head: { 'typescript/AGENTS.md': 9001 },
  };
  const refused = prSafety({ pages, sizes, body: `Review: none ${evil}` });
  assert.equal(refused.status, 1);
  assert.equal(refused.commands.length, 2, refused.stdout);
  assert.match(
    refused.commands[0],
    /^::error title=PR Safety::This change asks for a quick/,
  );
  assert.match(
    refused.commands[1],
    /^::error title=PR Safety::typescript\/AGENTS\.md may have 8192/,
  );
  assert.match(refused.commands[0], /::error::%250A::b/);

  // An answer that does not come lets nothing pass.
  const body = 'Review: quick eccdb011dc 0';
  const failed = prSafety({ pages, body });
  assert.equal(failed.status, 1);
  assert.match(failed.commands.join(), /^::error .*Re-run this check/);

  sizes.head['typescript/AGENTS.md'] = 9000;
  const lowered = { pages, sizes, body: 'Review: none only a move' };
  const passed = prSafety(lowered);
  assert.equal(passed.status, 0, passed.stderr);
  assert.equal(passed.commands.length, 1);
  assert.match(passed.commands[0], /^::warning title=PR Safety::/);
});

test("PR Safety knows a bot's branch, not a fork's of that name, and the version it is on", () => {
  const update = modified(
    '.github/workflows/renovate.yml',
    `-        uses: renovatebot/github-action@${COMMIT} # v46.3.14`,
    `+        uses: renovatebot/github-action@${NEXT_COMMIT} # v46.3.15`,
  );
  const pages = [[update]];
  assert.equal(prSafety({ pages, ref: 'renovate/x' }).status, 0);
  assert.equal(prSafety({ pages, ref: 'renovate/x', fork: true }).status, 1);
  assert.equal(prSafety({ pages, ref: 'fix/renovate/x' }).status, 1);
  const command = modified(update.filename, '-      run: a', '+      run: b');
  assert.equal(
    prSafety({ pages: [[update], [command]], ref: 'renovate/x' }).status,
    1,
  );

  const api = [filesOf({ 'core/spi/api/spi.api': 1 })];
  const { status, stdout } = prSafety({
    pages: api,
    body: 'Review: none only a move',
  });
  const later = !readProjectVersion().startsWith('10.0.0-');
  assert.equal(status, 0);
  assert.equal(/^::warning title=PR Safety::/m.test(stdout), later);
});

test('PR Safety refuses what the body does not say of a limit, a break and what nobody read', () => {
  const change = (filename, ...patch) => ({
    ...filesOf({ [filename]: 2 })[0],
    patch: ['@@ -1 +1 @@', ...patch].join('\n'),
  });
  const sink = 'backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/Sink.kt';
  const limit = change(
    sink,
    '-val RECHECK = 15.minutes',
    '+val RECHECK = 1.hours',
  );
  const says = 'Limit: RECHECK 15 min -> 1 h; guards against x; Owner: #1';
  const review_ = 'Review: quick eccdb011dc 0';
  const run = (files, body, more) =>
    prSafety({ pages: [files], body, ...more });

  const silent = run([limit], review_);
  assert.equal(silent.status, 1);
  assert.match(
    silent.commands.join(),
    /^::error .*%0ALimit: RECHECK 15\.minutes -> <now>; guards <against what>; Owner: </,
  );
  assert.equal(run([limit], `${says}\n${review_}`).status, 0);
  assert.match(silent.commands.join(), /The durations stand in Sink\.kt\.$/);
  // Written by hand on a bot's branch, it is nobody's update.
  assert.equal(run([limit], '', { ref: 'renovate/x' }).status, 1);

  const dump = change('core/spi/api/spi.api', '-\tpublic fun gone ()V');
  assert.match(
    run([dump], '## Breaking\n\nNone.\n').commands.join(),
    /^::error .*- core\/spi\/api\/spi\.api: public fun gone \(\)V$/,
  );

  // What a test loses is told, and stops nobody.
  const spec = 'core/spi/src/test/kotlin/A.kt';
  const told = run([change(spec, '-  a.assert().isTrue()')], '');
  assert.equal(told.status, 0);
  assert.match(
    told.commands.join(),
    /^::notice .*- A\.kt: a\.assert\(\)\.isTrue\(\)$/,
  );

  // Pushed again after the review.
  const sha = '4da60260d9e68f5f7893a62d6fd71113c22c4519';
  const now = change(sink, '-a', '+c');
  const later = (then, body = review_, commit = 'eccdb011dc') =>
    run([now], body, { sha, reads: { [commit]: then } });
  assert.equal(later([now]).status, 0);
  const unread = later([change(sink, '-a', '+b')]);
  assert.equal(unread.status, 1);
  assert.match(
    unread.commands.join(),
    /^::error title=PR Safety::2 changed lines .* at eccdb011dc, .*%0ASince: 4da60260d9 </,
  );
  assert.equal(
    later([change(sink, '-a', '+b')], `${review_}\nSince: 4da60260d9 repairs 1`)
      .status,
    0,
  );
  // The base merged in after those words changes nothing they were said of.
  const says_ = `${review_}\nSince: bb61cef281 repairs 1`;
  const then = (at, body = says_) =>
    run([now], body, {
      sha,
      reads: { eccdb011dc: [change(sink, '-a', '+b')], bb61cef281: at },
    }).status;
  assert.equal(then([now]), 0);
  assert.equal(then([change(sink, '-a', '+d')]), 1);
  // Wherever the line of this head stands; and one that names no commit helps nobody.
  const here = `Since: ${sha.slice(0, 10)} repairs 2`;
  assert.equal(
    then(
      [change(sink, '-a', '+d')],
      `${review_}\n${here}\nSince: bb61cef281 repairs 1`,
    ),
    0,
  );
  assert.match(
    run([now], `${review_}\nSince: bad0bad repairs`, {
      sha,
      reads: { eccdb011dc: [change(sink, '-a', '+b')] },
    }).commands.join(),
    /^::error title=PR Safety::2 changed lines/,
  );
  // Only what somebody has to read is asked for, and all of it is.
  const page = change('documentation/docs/en/a.md', '+x');
  const flow = change('.github/workflows/soak.yml', '+x');
  const version = modified(PROPERTIES, '-version=10.0.0', '+version=10.0.1');
  const caching = modified(
    PROPERTIES,
    '-org.gradle.caching=true',
    '+org.gradle.caching=false',
  );
  for (const [file, status] of [
    [page, 0],
    [flow, 1],
    [version, 0],
    [caching, 1],
  ])
    assert.equal(
      run([now, file], review_, { sha, reads: { eccdb011dc: [now] } }).status,
      status,
      file.patch,
    );
  // A file that leaves a guarded directory is read by its old name.
  const gone = {
    filename: 'examples/eshop/Codec.kt',
    previous_filename: 'backends/mongo/src/main/kotlin/Codec.kt',
    status: 'renamed',
    sha: 'f'.repeat(40),
    additions: 0,
    deletions: 0,
  };
  const moving = (body, at, file = gone) =>
    run([now, file], body, {
      sha,
      reads: { eccdb011dc: at },
      // Enough files that one renamed is no large removal.
      tracked: Object.fromEntries(TRACKED.map(path => [path, 1])),
    });
  const left = moving(review_, [now]);
  assert.equal(left.status, 1);
  assert.match(
    left.commands.join(),
    /^::error title=PR Safety::1 changed lines .* at eccdb011dc, /,
  );
  assert.equal(moving(`${review_}\n${here}`, [now]).status, 0);
  assert.equal(moving(review_, [now, gone]).status, 0);
  // Another file in its place is not the one that was read, however alike.
  // Its changed lines count once, whether or not they are other ones as well.
  const edited = line => ({ ...gone, ...change(gone.filename, '-a', line) });
  for (const [was, is, lines] of [
    [gone, gone, 1],
    [edited('+b'), edited('+b'), 2],
    [edited('+b'), edited('+c'), 2],
  ]) {
    const swapped = moving(review_, [now, was], {
      ...is,
      previous_filename: 'backends/postgres/src/main/kotlin/Codec.kt',
    });
    assert.equal(swapped.status, 1);
    assert.match(
      swapped.commands.join(),
      new RegExp(
        `^::error title=PR Safety::${lines} changed lines .* at eccdb011dc, `,
      ),
    );
  }
  assert.match(
    run([now], 'Review: quick bad0bad 0', { sha }).commands.join(),
    /names bad0bad, a commit GitHub does not know/,
  );
  // No answer lets nothing pass.
  assert.match(
    run([now], review_, { sha }).commands.join(),
    /^::error .*Re-run this check/,
  );
});

test('frozen/** samples (both frozen/<x.Y.0>/ and flat frozen/) cannot be changed, renamed or removed once locked', () => {
  const sample =
    'core/runtime/src/test/resources/frozen/10.0.0/runtime-wire.json';
  const renamedInside =
    'core/runtime/src/test/resources/frozen/10.0.0/other.json';
  const renamedOut = 'core/runtime/src/test/resources/other.json';
  const flatGolden = 'core/runtime/src/test/resources/frozen/runtime-wire.json';
  const flatOther = 'core/runtime/src/test/resources/frozen/other.json';
  const flatSub = 'core/runtime/src/test/resources/frozen/sub/shape.json';
  const flatPatchDir =
    'core/runtime/src/test/resources/frozen/10.0.1/shape.json';
  const nextSample =
    'core/runtime/src/test/resources/frozen/10.1.0/runtime-wire.json';
  const nextNested =
    'core/runtime/src/test/resources/frozen/10.1.0/sub/runtime-wire.json';
  const tsGolden =
    'typescript/wow-view-engine/test/fixtures/frozen/10.0.0/record-view.json';

  assert.ok(
    TRACKED.includes(tsGolden),
    `${tsGolden} is tracked under frozen/10.0.0/`,
  );

  const rows = [
    // Changed, renamed, removed under frozen/10.0.0/: allowed on 10.0.0-rc.32, refused on 10.0.0 & 10.1.0-alpha.1.
    [{ filename: sample, status: 'modified' }, '10.0.0-rc.32', 0],
    [{ filename: sample, status: 'modified' }, '10.0.0', 1],
    [{ filename: sample, status: 'modified' }, '10.0.1', 1],
    [{ filename: sample, status: 'modified' }, '10.1.0-alpha.1', 1],
    [{ filename: tsGolden, status: 'modified' }, '10.0.0-rc.32', 0],
    [{ filename: tsGolden, status: 'modified' }, '10.0.0', 1],
    [{ filename: tsGolden, status: 'removed' }, '10.1.0-alpha.1', 1],
    [
      { filename: renamedInside, previous_filename: sample, status: 'renamed' },
      '10.0.0-rc.32',
      0,
    ],
    [
      { filename: renamedInside, previous_filename: sample, status: 'renamed' },
      '10.0.0',
      1,
    ],
    [
      { filename: renamedOut, previous_filename: sample, status: 'renamed' },
      '10.1.0-alpha.1',
      1,
    ],
    [
      { filename: sample, previous_filename: renamedOut, status: 'renamed' },
      '10.0.0',
      0,
    ],
    [{ filename: sample, status: 'removed' }, '10.0.0-rc.32', 0],
    [{ filename: sample, status: 'removed' }, '10.0.0', 1],
    [{ filename: sample, status: 'removed' }, '10.1.0-alpha.1', 1],
    // A new file is always allowed, at any base version.
    [{ filename: sample, status: 'added' }, '10.0.0-rc.32', 0],
    [{ filename: sample, status: 'added' }, '10.0.0', 0],
    [{ filename: sample, status: 'added' }, '10.1.0-alpha.1', 0],
    [{ filename: flatGolden, status: 'added' }, '10.0.0', 0],
    [{ filename: flatGolden, status: 'copied' }, '10.0.0', 0],
    // Next minor's directory stays mutable during its pre-release, then locks at 10.1.0.
    [{ filename: nextSample, status: 'modified' }, '10.1.0-alpha.1', 0],
    [{ filename: nextSample, status: 'modified' }, '10.1.0', 1],
    [{ filename: nextNested, status: 'modified' }, '10.1.0-alpha.1', 0],
    [{ filename: nextNested, status: 'modified' }, '10.1.0', 1],
    // Flat golden files directly under frozen/ belong to the initial 10.0.0 freeze.
    [{ filename: flatGolden, status: 'modified' }, '10.0.0-rc.32', 0],
    [{ filename: flatGolden, status: 'modified' }, '10.0.0', 1],
    [{ filename: flatGolden, status: 'modified' }, '10.0.1', 1],
    [{ filename: flatGolden, status: 'modified' }, '10.1.0-alpha.1', 1],
    [{ filename: flatGolden, status: 'removed' }, '10.0.0-rc.32', 0],
    [{ filename: flatGolden, status: 'removed' }, '10.0.0', 1],
    [
      {
        filename: renamedOut,
        previous_filename: flatGolden,
        status: 'renamed',
      },
      '10.0.0',
      1,
    ],
    [
      { filename: flatOther, previous_filename: flatGolden, status: 'renamed' },
      '10.0.0',
      1,
    ],
    [
      { filename: sample, previous_filename: flatGolden, status: 'renamed' },
      '10.0.0',
      1,
    ],
    [
      {
        filename: nextSample,
        previous_filename: flatGolden,
        status: 'renamed',
      },
      '10.0.0',
      1,
    ],
    [
      {
        filename: flatGolden,
        previous_filename: renamedOut,
        status: 'renamed',
      },
      '10.0.0',
      0,
    ],
    // Non-minor subdirectories under frozen/ fail closed at 10.0.0.
    [{ filename: flatSub, status: 'modified' }, '10.0.0-rc.32', 0],
    [{ filename: flatSub, status: 'modified' }, '10.0.0', 1],
    [{ filename: flatPatchDir, status: 'modified' }, '10.0.0', 1],
    // Non-frozen lookalike paths are false-alarm controls and must never match.
    [{ filename: 'x/unfrozen/a.json', status: 'modified' }, '10.0.0', 0],
    [{ filename: 'x/frozen.json', status: 'modified' }, '10.0.0', 0],
    [
      {
        filename: '.github/scripts/docs-frozen-samples.mjs',
        status: 'modified',
      },
      '10.0.0',
      0,
    ],
  ];
  for (const [file, version, expected] of rows) {
    const errors = frozenSampleErrors([file], version);
    assert.equal(
      errors.length,
      expected,
      `${file.status} ${file.filename} @ ${version}: ${errors}`,
    );
  }

  // Every tracked file under any frozen/ directory is covered and is a test resource (false-alarm control).
  const allFrozen = TRACKED.filter(path => /(?:^|\/)frozen\//.test(path));
  const flatFrozen = allFrozen.filter(
    path => !/(?:^|\/)frozen\/\d+\.\d+\.0\//.test(path),
  );
  assert.ok(
    flatFrozen.length >= 13,
    `expected at least 13 flat frozen files, found ${flatFrozen.length}`,
  );
  assert.ok(
    flatFrozen.includes('edge/http/src/test/resources/frozen/http-routes.json'),
    'http-routes.json must be in the flat frozen inventory',
  );
  for (const path of allFrozen) {
    assert.match(
      path,
      /\/(?:src\/(?:test|\w+Test)\/resources|test\/fixtures)\/(?:.+\/)?frozen\//,
      `${path}: unexpected non-test path under frozen/`,
    );
    for (const file of [
      { filename: path, status: 'modified' },
      { filename: path, status: 'removed' },
      { filename: renamedOut, previous_filename: path, status: 'renamed' },
    ]) {
      assert.equal(
        frozenSampleErrors([file], '10.0.0-rc.32').length,
        0,
        `${file.status} ${path} @ 10.0.0-rc.32`,
      );
      assert.equal(
        frozenSampleErrors([file], '99.0.0').length,
        1,
        `${file.status} ${path} @ 99.0.0`,
      );
    }
  }

  // Wired into pr-safety.sh -> pr-rules.mjs main(), reading live base.ref gradle.properties and failing closed.
  for (const [target, expectedPattern] of [
    [
      sample,
      /^::error title=PR Safety::core\/runtime\/src\/test\/resources\/frozen\/10\.0\.0\/runtime-wire\.json: frozen sample under frozen\/10\.0\.0\//,
    ],
    [
      flatGolden,
      /^::error title=PR Safety::core\/runtime\/src\/test\/resources\/frozen\/runtime-wire\.json: frozen sample under frozen\//,
    ],
  ]) {
    const touched = {
      ...filesOf({ [target]: 2 })[0],
      status: 'modified',
    };
    assert.equal(
      prSafety({ pages: [[touched]], body: '', baseVersion: '10.0.0-rc.32' })
        .status,
      0,
      target,
    );
    const refused = prSafety({
      pages: [[touched]],
      body: '',
      baseVersion: '10.0.0',
    });
    assert.equal(refused.status, 1, target);
    assert.match(refused.commands.join(), expectedPattern, target);
    const missing = prSafety({ pages: [[touched]], body: '' });
    assert.equal(missing.status, 1, target);
    assert.match(missing.commands.join(), /^::error .*Re-run this check/);
  }
});
