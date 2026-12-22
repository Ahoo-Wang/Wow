/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import {
  mkdirSync,
  mkdtempSync,
  rmSync,
  symlinkSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import {
  buildFileSizeRatchet,
  catalogEntries,
  codecovComponentProblems,
  concretePath,
  fileSizeRatchetProblems,
  foreignBranches,
  hygieneProblems,
  inconsistentActionPins,
  isRatchetedSource,
  lineCount,
  missingLicenseHeaders,
  RATCHET_FILE,
  retiredExamplePaths,
  staleIgnoreEntries,
  staleLabelerGlobs,
  uncalledScripts,
  unreferencedPublicAssets,
  unusedCatalogEntries,
} from './repo-hygiene.mjs';

const CATALOG = `[versions]
kotlin = "2.4.21" # the compiler
jmh = "1.37"
guava = "33"

[libraries]
guava = { module = "com.google.guava:guava", version.ref = "guava" }
spring-boot-dependencies = { module = "org.springframework.boot:spring-boot-dependencies", version = "4" }
jmh-core = { module = "org.openjdk.jmh:jmh-core", version.ref = "jmh" }
mockk = { module = "io.mockk:mockk", version = "1" }

[bundles]
testing = ["mockk"]

[plugins]
kotlin = { id = "org.jetbrains.kotlin.jvm", version.ref = "kotlin" }
kotlin-spring = { id = "org.jetbrains.kotlin.plugin.spring", version.ref = "kotlin" }
`;

test('the catalog is read by section', () => {
  assert.deepEqual(
    catalogEntries(CATALOG).map(({ section, name }) => `${section}.${name}`),
    [
      'versions.kotlin',
      'versions.jmh',
      'versions.guava',
      'libraries.guava',
      'libraries.spring-boot-dependencies',
      'libraries.jmh-core',
      'libraries.mockk',
      'bundles.testing',
      'plugins.kotlin',
      'plugins.kotlin-spring',
    ],
  );
});

test('catalog entries no build script uses are reported, versions through version.ref', () => {
  const scripts = [
    'plugins { alias(libs.plugins.kotlin) }\n',
    'dependencies { api(platform(libs.spring.boot.dependencies)); implementation(libs.guava.get()) }\n',
    'dependencies { testImplementation(libs.bundles.testing) }\n',
  ];
  assert.deepEqual(unusedCatalogEntries(CATALOG, scripts), [
    'versions.jmh',
    'libraries.jmh-core',
    'plugins.kotlin-spring',
  ]);
});

test('an accessor that only starts with an entry does not use it', () => {
  assert.deepEqual(
    unusedCatalogEntries(
      '[libraries]\nkotlin = { module = "a:b", version = "1" }\n',
      ['libs.kotlin.logging'],
    ),
    ['libraries.kotlin'],
  );
});

test('wildcards and names matched at any depth are not concrete paths', () => {
  assert.equal(concretePath('**/build/'), null);
  assert.equal(concretePath('node_modules/'), null);
  assert.equal(concretePath('*.tsbuildinfo'), null);
  assert.equal(concretePath('/*'), null);
  assert.equal(concretePath('# typescript/x/'), null);
  assert.equal(concretePath('/build/'), 'build');
  assert.equal(concretePath('!/typescript/'), 'typescript');
  assert.equal(concretePath('typescript/*/dist/'), 'typescript/*/dist');
});

const FILES = [
  'typescript/wow-client/src/index.ts',
  'typescript/wow-client/test/api/root.api.md',
  'test/benchmarks/results/reports/e2e.md',
  'api/api/build.gradle.kts',
];

test('a .prettierignore entry must match a tracked file', () => {
  const text = [
    'typescript/wow-client/test/api/',
    'typescript/*/src/',
    'typescript/wow-generator/expected/',
    'typescript/wow-client/test/ap',
    '!/typescript/',
  ].join('\n');
  assert.deepEqual(staleIgnoreEntries(text, FILES, { tracked: true }), [
    'typescript/wow-generator/expected',
    'typescript/wow-client/test/ap',
  ]);
});

test('a .gitignore entry must sit in a directory that holds a tracked file', () => {
  const text = [
    '/build/',
    'test/benchmarks/results/e2e/',
    'typescript/*/dist/',
    'compensation/dashboard/dist/',
  ].join('\n');
  assert.deepEqual(staleIgnoreEntries(text, FILES, { tracked: false }), [
    'compensation/dashboard/dist',
  ]);
});

test('labeler globs must match a tracked file; branch patterns and pure wildcards are skipped', () => {
  const yaml = `dependencies:
  - head-branch:
      - '^renovate/'
'area: api':
  - changed-files:
      - any-glob-to-any-file:
          - 'api/**'
          - 'wow-core/**'
          - '**/*.md'
          - '*.gradle.kts'
          - 'api/ap'
`;
  assert.deepEqual(staleLabelerGlobs(yaml, FILES), ['wow-core/**', 'api/ap']);
});

test('a labeler glob `**/` keeps its segment boundary (#9121)', () => {
  const yaml = `- label:
  - changed-files:
    - any-glob-to-any-file:
      - 'api/**/foo.md'
`;
  assert.deepEqual(staleLabelerGlobs(yaml, ['api/xmyfoo.md']), [
    'api/**/foo.md',
  ]);
  assert.deepEqual(staleLabelerGlobs(yaml, ['api/a/xmyfoo.md']), [
    'api/**/foo.md',
  ]);
  assert.deepEqual(staleLabelerGlobs(yaml, ['api/foo.md']), []);
  assert.deepEqual(staleLabelerGlobs(yaml, ['api/a/b/foo.md']), []);
});

test('a CI script must be named by a workflow, a package.json script or another script', () => {
  const files = [
    '.github/scripts/called.mjs',
    '.github/scripts/called.test.mjs',
    '.github/scripts/imported.mjs',
    '.github/scripts/orphan.mjs',
    '.github/scripts/orphan.test.mjs',
    '.github/workflows/ci.yml',
    'typescript/wow-client/scripts/verify-package.mjs',
  ];
  const texts = {
    '.github/workflows/ci.yml': 'run: node .github/scripts/called.mjs',
    'typescript/wow-client/scripts/verify-package.mjs':
      "import '../../../.github/scripts/imported.mjs'",
    '.github/scripts/called.test.mjs': "import './orphan.mjs'",
    '.github/scripts/orphan.mjs': '// orphan.mjs names itself',
  };
  assert.deepEqual(
    uncalledScripts(files, file => texts[file] ?? ''),
    ['.github/scripts/orphan.mjs'],
  );
});

function repository(files) {
  const root = mkdtempSync(join(tmpdir(), 'repo-hygiene-'));
  for (const [file, text] of Object.entries(files)) {
    mkdirSync(dirname(join(root, file)), { recursive: true });
    writeFileSync(join(root, file), text);
  }
  execFileSync('git', ['init', '-q'], { cwd: root });
  execFileSync('git', ['add', '-A'], { cwd: root });
  return root;
}

test('allowed problems pass, and an allowance that is no longer a problem fails', () => {
  const root = repository({
    'gradle/libs.versions.toml': CATALOG,
    'build.gradle.kts':
      'plugins { alias(libs.plugins.kotlin); alias(libs.plugins.kotlin.spring) }\n' +
      'dependencies { implementation(libs.guava); api(platform(libs.spring.boot.dependencies)); testImplementation(libs.bundles.testing) }\n',
    '.gitignore': '**/build/\n',
  });
  try {
    const allowed = new Map([
      ['gradle/libs.versions.toml: versions.jmh', '#1'],
      ['gradle/libs.versions.toml: libraries.jmh-core', '#1'],
      ['gradle/libs.versions.toml: libraries.guava', '#2'],
    ]);
    assert.deepEqual(hygieneProblems(root, allowed), [
      'gradle/libs.versions.toml: libraries.guava: allowed for #2, but no longer a problem; delete it from ALLOWED',
    ]);
    assert.deepEqual(hygieneProblems(root, new Map()), [
      'gradle/libs.versions.toml: versions.jmh: no build script uses it',
      'gradle/libs.versions.toml: libraries.jmh-core: no build script uses it',
    ]);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('a tracked link to a directory is not read as a file', () => {
  const root = repository({
    '.agents/skills/release/SKILL.md': `see ${'exam' + 'ple/'}README.md\n`,
  });
  try {
    mkdirSync(join(root, '.claude/skills'), { recursive: true });
    symlinkSync(
      '../../.agents/skills/release',
      join(root, '.claude/skills/release'),
    );
    execFileSync('git', ['add', '-A'], { cwd: root });
    const problems = hygieneProblems(root, new Map());
    assert.equal(problems.length, 1);
    assert.match(problems[0], /^\.agents\/skills\/release\/SKILL\.md: line 1/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('a workflow trigger names only main or a pattern', () => {
  assert.deepEqual(
    foreignBranches(`on:
  pull_request:
    branches: [main, v8] # an old line
  push:
    branches:
      - main
      - 'v9'
      - 'bench-run/**'
    branches-ignore:
      - renovate/**
    tags:
      - 'v*'
`),
    ['v8', 'v9'],
  );
  assert.deepEqual(
    foreignBranches('on:\n  push:\n    branches: [ main ]\n'),
    [],
  );
});

test('the repository holds', () => {
  assert.deepEqual(hygieneProblems(), []);
});

test('a path under the retired example directory is reported, packages, routes and the 9.x inputs aside', () => {
  const retired = 'exam' + 'ple/';
  const texts = {
    'README.md': `See [the eShop](${retired}eshop/README.md).\n`,
    'ci.sh': `docker build local|${retired}eshop/basket\n`,
    'link.md': `https://github.com/Ahoo-Wang/Wow/tree/main/${retired}eshop\n`,
    'Kept.kt': `package path me/ahoo/wow/${retired}eshop; GET /${retired}cart; examples/eshop\n`,
    'documentation/designs/00-architecture.md': `${retired}eshop\n`,
    'skills/wow-migrate/evals/h5-inputs/README.md': `${retired}example-api\n`,
    'logo.png': `${retired}x`,
  };
  const found = retiredExamplePaths(Object.keys(texts), file => texts[file]);
  assert.deepEqual(found, [
    { file: 'README.md', line: 1 },
    { file: 'ci.sh', line: 1 },
    { file: 'link.md', line: 1 },
    { file: 'documentation/designs/00-architecture.md', line: 1 },
  ]);
});

test('codecov components must be unique and cover every wow module with src/main (#8356)', () => {
  const codecov = `component_management:
  individual_components:
    - component_id: client
      name: client
      paths:
        - edge/client/src/main/**
    - component_id: client
      name: client
      paths:
        - edge/client/src/main/**
`;
  const settings = `//region wow
include(":client")
project(":client").projectDir = file("edge/client")
include(":cocache")
project(":cocache").projectDir = file("extensions/cocache")
include(":bom")
project(":bom").projectDir = file("bom/bom")
include(":quickstart")
project(":quickstart").projectDir = file("examples/quickstart")
//endregion
`;
  const files = [
    'edge/client/src/main/kotlin/Client.kt',
    'extensions/cocache/src/main/kotlin/Cache.kt',
    'bom/bom/build.gradle.kts',
    'examples/quickstart/src/main/kotlin/App.kt',
  ];
  assert.deepEqual(codecovComponentProblems(codecov, settings, files), [
    { entry: 'component_id:client', why: 'duplicate Codecov component_id' },
    {
      entry: 'component_id:cocache',
      why: 'missing Codecov component for extensions/cocache/src/main/**',
    },
  ]);
});

test('unreferenced files under documentation/docs/public/ are reported, verification and root metadata files aside (#9224)', () => {
  const texts = {
    'documentation/docs/public/favicon.ico': '',
    'documentation/docs/public/manifest.webmanifest':
      '{"src":"images/logo.svg"}',
    'documentation/docs/public/baidu_verify_codeva-ufKazSOGJx.html': '',
    'documentation/docs/public/images/logo.svg': '<svg/>',
    'documentation/docs/public/images/used.webp': '',
    'documentation/docs/public/images/orphan.png': '',
    'documentation/docs/.vitepress/theme/Award.vue':
      '<img :src="withBase(\'/images/used.webp\')" />',
  };
  assert.deepEqual(
    unreferencedPublicAssets(Object.keys(texts), file => texts[file]),
    ['documentation/docs/public/images/orphan.png'],
  );
});

test('Kotlin and Java sources under src/ must open with the Apache 2.0 license header, skills eval fixtures aside (#9232)', () => {
  const header =
    '/*\n * Licensed under the Apache License, Version 2.0 (the "License");\n */\npackage me.ahoo.wow\n';
  const texts = {
    'api/query-api/src/main/kotlin/Ok.kt': header,
    'api/query-api/src/test/kotlin/Missing.kt': 'package me.ahoo.wow\n',
    'compiler/manifest-tools/src/test/java/Missing.java':
      'package me.ahoo.wow;\n',
    'api/query-api/src/main/kotlin/LateHeader.kt':
      'package me.ahoo.wow\n/* Licensed under the Apache License, Version 2.0 */\n',
    'skills/wow-migrate/evals/h5-inputs/src/main/kotlin/Fixture.kt':
      'package me.ahoo.wow\n',
    'api/query-api/build.gradle.kts': 'plugins {}\n',
  };
  assert.deepEqual(
    missingLicenseHeaders(Object.keys(texts), file => texts[file]),
    [
      'api/query-api/src/test/kotlin/Missing.kt',
      'compiler/manifest-tools/src/test/java/Missing.java',
      'api/query-api/src/main/kotlin/LateHeader.kt',
    ],
  );
});

const linesOf = count =>
  count === 0
    ? ''
    : `${Array.from({ length: count }, (_, i) => `l${i + 1}`).join('\n')}\n`;

test('isRatchetedSource selects production Kotlin and TypeScript sources and excludes tests, generated code, stories, examples and skills', () => {
  assert.equal(
    isRatchetedSource('core/kernel/src/main/kotlin/Kernel.kt'),
    true,
  );
  assert.equal(isRatchetedSource('typescript/wow-client/src/http.ts'), true);
  assert.equal(isRatchetedSource('platform/ops/console/src/App.tsx'), true);
  assert.equal(
    isRatchetedSource('core/kernel/src/test/kotlin/KernelTest.kt'),
    false,
  );
  assert.equal(
    isRatchetedSource('backends/mongo/src/integrationTest/kotlin/It.kt'),
    false,
  );
  assert.equal(
    isRatchetedSource('typescript/wow-client/src/http.test.ts'),
    false,
  );
  assert.equal(
    isRatchetedSource('typescript/wow-view-engine/src/ui/Card.stories.tsx'),
    false,
  );
  assert.equal(
    isRatchetedSource('typescript/wow-view-store/src/generated/client.ts'),
    false,
  );
  assert.equal(
    isRatchetedSource('platform/ops/console/src/generated/ops.ts'),
    false,
  );
  assert.equal(
    isRatchetedSource('examples/eshop/order/domain/src/main/kotlin/Order.kt'),
    false,
  );
  assert.equal(isRatchetedSource('test/tck/src/main/kotlin/Tck.kt'), false);
  assert.equal(
    isRatchetedSource('query/query-tck/src/main/kotlin/QueryTck.kt'),
    false,
  );
  assert.equal(
    isRatchetedSource('skills/wow-migrate/evals/src/main/kotlin/Eval.kt'),
    false,
  );
  assert.equal(isRatchetedSource('typescript/storybook/src/main.tsx'), false);
  assert.equal(
    isRatchetedSource('typescript/wow-client/test/http.test.ts'),
    false,
  );
  assert.equal(lineCount(''), 0);
  assert.equal(lineCount('a\nb\n'), 2);
  assert.equal(lineCount('a\r\nb\r\nc'), 3);
});

test('fileSizeRatchetProblems rejects new >600L files, grandfathered growth, stale baselines, unsorted keys, and invalid ceilings', () => {
  const texts = {
    'core/kernel/src/main/kotlin/Clean.kt': linesOf(600),
    'core/kernel/src/main/kotlin/NewBloat.kt': linesOf(601),
    'core/kernel/src/main/kotlin/AtCeiling.kt': linesOf(700),
    'core/kernel/src/main/kotlin/TrimmedSlightly.kt': linesOf(650),
    'core/kernel/src/main/kotlin/GrewPast.kt': linesOf(701),
    'core/kernel/src/main/kotlin/CleanedUp.kt': linesOf(590),
    'typescript/wow-client/src/big.test.ts': linesOf(900),
  };
  const ratchet = JSON.stringify({
    limit: 600,
    baselines: {
      'core/kernel/src/main/kotlin/AtCeiling.kt': 700,
      'core/kernel/src/main/kotlin/CleanedUp.kt': 680,
      'core/kernel/src/main/kotlin/GrewPast.kt': 700,
      'core/kernel/src/main/kotlin/Deleted.kt': 650,
      'core/kernel/src/main/kotlin/TrimmedSlightly.kt': 680,
      'core/kernel/src/main/kotlin/BadCeiling.kt': 600,
    },
  });
  const problems = fileSizeRatchetProblems(
    Object.keys(texts),
    file => texts[file],
    ratchet,
  );
  assert.deepEqual(problems, [
    {
      file: RATCHET_FILE,
      entry: 'core/kernel/src/main/kotlin/Deleted.kt',
      why: 'baselines keys must be sorted lexicographically (run node .github/scripts/repo-hygiene.mjs --tighten-ratchet)',
    },
    {
      file: RATCHET_FILE,
      entry: 'core/kernel/src/main/kotlin/BadCeiling.kt',
      why: 'baselines keys must be sorted lexicographically (run node .github/scripts/repo-hygiene.mjs --tighten-ratchet)',
    },
    {
      file: RATCHET_FILE,
      entry: 'core/kernel/src/main/kotlin/Deleted.kt',
      why: `names no checked production source file; delete it from ${RATCHET_FILE}`,
    },
    {
      file: RATCHET_FILE,
      entry: 'core/kernel/src/main/kotlin/BadCeiling.kt',
      why: 'baseline ceiling must be an integer greater than 600',
    },
    {
      file: 'core/kernel/src/main/kotlin/NewBloat.kt',
      entry: 'file-size-ratchet',
      why: 'exceeds the 600-line limit (601 lines); split the responsibility instead of growing one file',
    },
    {
      file: 'core/kernel/src/main/kotlin/GrewPast.kt',
      entry: 'file-size-ratchet',
      why: 'grew past its file-size ratchet ceiling (701 > 700); extract the added responsibility instead of growing one file',
    },
    {
      file: RATCHET_FILE,
      entry: 'core/kernel/src/main/kotlin/CleanedUp.kt',
      why: `is now 590 lines (<= 600); delete it from ${RATCHET_FILE} to lock in the improvement`,
    },
  ]);

  assert.equal(
    fileSizeRatchetProblems([], () => '', '{not-json')[0].entry,
    'json',
  );
  assert.equal(
    fileSizeRatchetProblems([], () => '', '{"limit":0,"baselines":{}}')[0]
      .entry,
    'schema',
  );
});

test('buildFileSizeRatchet produces a sorted passing ratchet and hygieneProblems enforces it', () => {
  const files = {
    'typescript/wow-client/src/z.ts': linesOf(620),
    'core/kernel/src/main/kotlin/A.kt':
      '/* Licensed under the Apache License, Version 2.0 */\n' + linesOf(610),
    'core/kernel/src/main/kotlin/Small.kt':
      '/* Licensed under the Apache License, Version 2.0 */\n' + linesOf(50),
  };
  const ratchet = buildFileSizeRatchet(Object.keys(files), f => files[f]);
  assert.deepEqual(ratchet, {
    limit: 600,
    baselines: {
      'core/kernel/src/main/kotlin/A.kt': 611,
      'typescript/wow-client/src/z.ts': 620,
    },
  });
  const root = repository({
    ...files,
    [RATCHET_FILE]: `${JSON.stringify(ratchet, null, 2)}\n`,
  });
  try {
    assert.deepEqual(hygieneProblems(root, new Map()), []);
    writeFileSync(join(root, 'typescript/wow-client/src/z.ts'), linesOf(621));
    assert.deepEqual(hygieneProblems(root, new Map()), [
      'typescript/wow-client/src/z.ts: file-size-ratchet: grew past its file-size ratchet ceiling (621 > 620); extract the added responsibility instead of growing one file',
    ]);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('inconsistentActionPins flags actions pinned to multiple SHAs across workflows', () => {
  const shaA = 'a'.repeat(40);
  const shaB = 'b'.repeat(40);
  const workflows = {
    '.github/workflows/a.yml': `steps:\n  - uses: actions/download-artifact@${shaA}\n  - uses: actions/checkout@${shaA}\n`,
    '.github/workflows/b.yml': `steps:\n  - uses: actions/download-artifact@${shaB}\n  - uses: actions/checkout@${shaA}\n`,
  };
  assert.deepEqual(
    inconsistentActionPins(Object.keys(workflows), f => workflows[f]),
    [{ action: 'actions/download-artifact', pins: [shaA, shaB] }],
  );
  assert.deepEqual(
    inconsistentActionPins(['.github/workflows/a.yml'], f => workflows[f]),
    [],
  );
});
