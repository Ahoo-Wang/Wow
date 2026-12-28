/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { dirname, join, posix } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import {
  EXEMPT_CI_SCRIPTS,
  isExemptCiScript,
  jvmShards,
  scopes,
  unitPackages,
} from './ci-scope.mjs';
import { workflowJobs } from './test-support/workflow-jobs.mjs';

const ROOT = fileURLToPath(new URL('../../', import.meta.url));

const tracked = (...patterns) =>
  execFileSync('git', ['ls-files', ...patterns], {
    cwd: ROOT,
    encoding: 'utf8',
  })
    .split('\n')
    .filter(Boolean);

const everyScopeOn = path =>
  Object.values(scopes([path])).every(value => value === true);

const everyScopeOff = path =>
  Object.values(scopes([path])).every(value => value === false);

test('benchmark JVM modules and applied build-stamp script run the JVM jobs (#7892)', () => {
  for (const path of [
    'test/benchmarks/search-server/build.gradle.kts',
    'test/benchmarks/search-server/src/main/kotlin/me/ahoo/wow/benchmark/search/SearchServer.kt',
    'test/benchmarks/subscriptions-server/build.gradle.kts',
    'test/benchmarks/subscriptions-server/src/main/kotlin/me/ahoo/wow/benchmark/subscriptions/SubscriptionsServer.kt',
    'test/benchmarks/build-stamp.gradle.kts',
  ]) {
    const result = scopes([path]);
    assert.equal(result.jvm, true, path);
    assert.equal(result.typescript, false, path);
    assert.equal(result.axonServer, false, path);
  }
  for (const path of [
    'test/benchmarks/README.md',
    'test/benchmarks/results/reports/v10-actions-l3-l4-rc.md',
  ])
    assert.ok(everyScopeOff(path), path);
  const axon = scopes(['test/benchmarks/axon-server/build.gradle.kts']);
  assert.equal(axon.axonServer, true);
  assert.equal(axon.jvm, false);
});

test('every Gradle module and included build in settings.gradle.kts turns on jvm (#7892)', () => {
  const settings = readFileSync(join(ROOT, 'settings.gradle.kts'), 'utf8');
  const dirs = [
    ...[...settings.matchAll(/includeBuild\("([^"]+)"\)/g)].map(
      ([, dir]) => dir,
    ),
    ...[
      ...settings.matchAll(
        /project\("[^"]+"\)\.projectDir\s*=\s*file\("([^"]+)"\)/g,
      ),
    ].map(([, dir]) => dir),
  ];
  assert.ok(
    dirs.length >= 60,
    `only ${dirs.length} Gradle module directories found; settings.gradle.kts scan broke`,
  );
  const missed = dirs.filter(dir => !scopes([`${dir}/build.gradle.kts`]).jvm);
  assert.deepEqual(missed, []);
});

/**
 * The jobs of ci.yml that a change of `path` starts on a pull request and whose
 * commands say one of `names`: a directory, a package or a Gradle task.
 */
function jobsNaming(path, names) {
  const { scope, ...jobs } = workflowJobs('ci.yml');
  const on = scopes([path]);
  const outputs = new Map(
    [...scope.body.matchAll(/^ {6}([\w-]+): \$\{\{(.*)\}\}/gm)].map(
      ([, output, from]) => [
        output,
        [...from.matchAll(/steps\.scope\.outputs\.(\w+)/g)].some(
          ([, key]) => on[key] === true,
        ),
      ],
    ),
  );
  const said = new RegExp(`(?<![\\w/-])(?:${names.join('|')})(?![\\w/-])`);
  return Object.entries(jobs)
    .filter(([name, { body }]) => {
      const when = /^ {4}if: (.*)$/m.exec(body)?.[1] ?? '';
      const starts =
        !when.includes("github.event_name == 'workflow_dispatch'") &&
        [...when.matchAll(/needs\.scope\.outputs\.([\w-]+) == 'true'/g)].some(
          ([, output]) => outputs.get(output),
        );
      // The unit matrix is the packages the scope gives it.
      const bodies =
        name === 'unit'
          ? unitPackages([path]).map(unit => body.replaceAll('$PACKAGE', unit))
          : [body];
      return starts && bodies.some(text => said.test(text));
    })
    .map(([name]) => name);
}

test('every member of the pnpm workspace starts a job of ci.yml that names it', () => {
  const [, list] = /^packages:\n((?: {2}- .*\n)+)/.exec(
    readFileSync(join(ROOT, 'pnpm-workspace.yaml'), 'utf8'),
  );
  const members = tracked(
    ...[...list.matchAll(/- (.*)/g)].map(
      ([, dir]) => `:(glob)${dir}/package.json`,
    ),
  ).map(dirname);
  assert.ok(members.length >= 14, `only ${members.length} members found`);
  const jobsOf = (dir, name) => jobsNaming(`${dir}/src/index.ts`, [dir, name]);
  assert.deepEqual(
    members.filter(dir => {
      const { name } = JSON.parse(
        readFileSync(join(ROOT, dir, 'package.json'), 'utf8'),
      );
      return jobsOf(dir, name).length === 0;
    }),
    [],
  );
  // One that comes in under a directory the rules know starts none by itself.
  for (const [dir, name] of [
    ['examples/other/web', 'wow-other-web'],
    ['platform/newthing/console', 'wow-newthing-console'],
    ['typescript/wow-new', '@ahoo-wang/wow-new'],
  ])
    assert.deepEqual(jobsOf(dir, name), [], dir);
});

test('every Gradle build of its own starts a job of ci.yml that names it', () => {
  // A task that builds it, by the directory; the root build has it.
  const TASKS = { 'test/publication-consumer': 'publicationConsumerCheck' };
  const root = readFileSync(join(ROOT, 'build.gradle.kts'), 'utf8');
  const settings = readFileSync(join(ROOT, 'settings.gradle.kts'), 'utf8');
  const builds = tracked('*/settings.gradle.kts').map(dirname);
  const own = builds.filter(
    dir =>
      // An included build is one of the modules above, and one inside another is built with it.
      !settings.includes(`includeBuild("${dir}")`) &&
      !builds.some(outer => dir.startsWith(`${outer}/`)),
  );
  assert.ok(own.length >= 2, `only ${own.length} builds found`);
  for (const [dir, task] of Object.entries(TASKS))
    assert.ok(own.includes(dir) && root.includes(`"${task}"`), dir);
  const jobsOf = dir =>
    jobsNaming(`${dir}/build.gradle.kts`, [dir, TASKS[dir] ?? dir]);
  assert.deepEqual(
    own.filter(dir => jobsOf(dir).length === 0),
    [],
  );
  assert.deepEqual(jobsOf('test/newthing'), []);
});

test('non-exempt paths under .github/scripts/ turn every scope on, including nested scripts and .sh scripts (#8214)', () => {
  for (const path of [
    '.github/scripts/tools/x.mjs',
    '.github/scripts/gradle-forget-missing.sh',
    '.github/scripts/pr-safety.sh',
    '.github/scripts/workflow-images.test.mjs',
    '.github/scripts/test-support/workflow-jobs.mjs',
    '.github/scripts/docs-samples.mjs',
    '.github/scripts/docs-layout.mjs',
    '.github/scripts/size-budget.mjs',
    '.github/scripts/symbol-index.mjs',
  ])
    assert.ok(everyScopeOn(path), path);
  for (const path of [
    '.github/ISSUE_TEMPLATE/bug_report.md',
    '.github/CODEOWNERS',
    '.github/release.yml',
  ])
    assert.ok(everyScopeOff(path), path);
});

test('every tracked file under .github/scripts/ either fails safe to every scope or is an exempt non-JVM script (#8214)', () => {
  const files = tracked('.github/scripts');
  assert.ok(
    files.length >= 30,
    `only ${files.length} tracked files under .github/scripts; git ls-files scan broke`,
  );
  const fileSet = new Set(files);
  const missingExempt = [...EXEMPT_CI_SCRIPTS].filter(f => !fileSet.has(f));
  assert.deepEqual(
    missingExempt,
    [],
    'EXEMPT_CI_SCRIPTS names nonexistent tracked files',
  );

  for (const file of files) {
    if (isExemptCiScript(file)) {
      const result = scopes([file]);
      assert.equal(result.jvm, false, `exempt script ${file} turned on jvm`);
      assert.equal(
        result.typescript,
        file.endsWith('.mjs'),
        `exempt script ${file} typescript scope mismatch`,
      );
      assert.deepEqual(
        jvmShards([file]),
        { checkShards: [], integrationShards: [] },
        `exempt script ${file} selected JVM shards`,
      );
      assert.ok(
        !file.endsWith('.sh'),
        `shell script ${file} must not be exempt`,
      );
    } else {
      assert.ok(
        everyScopeOn(file),
        `non-exempt script ${file} must turn every scope on`,
      );
    }
  }
});

test('no exempt .github/scripts file is reachable from a gated ci.yml job, scope, or repo code', () => {
  const files = tracked('.github/scripts');
  const fileSet = new Set(files);
  const stripComments = text =>
    text.replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:])\/\/.*$/gm, '$1');

  const deps = new Map();
  for (const file of files) {
    const source = stripComments(readFileSync(join(ROOT, file), 'utf8'));
    const next = new Set();
    for (const [, rel] of source.matchAll(
      /(?:from|import)\s+['"](\.[^'"]+)['"]/g,
    )) {
      const target = posix.normalize(posix.join(posix.dirname(file), rel));
      if (fileSet.has(target)) next.add(target);
    }
    for (const [, rel] of source.matchAll(
      /new URL\(['"](\.[^'"]+)['"],\s*import\.meta\.url\)/g,
    )) {
      const target = posix.normalize(posix.join(posix.dirname(file), rel));
      if (fileSet.has(target)) next.add(target);
    }
    for (const [, name] of source.matchAll(/\.github\/scripts\/([\w./-]+)/g)) {
      const target = `.github/scripts/${name}`;
      if (target !== file && fileSet.has(target)) next.add(target);
    }
    deps.set(file, [...next]);
  }

  // Seeds: every conditional ci.yml job (anything with an `if:`), plus `scope`.
  // Always-on jobs (`ci-scripts`, `docs-layout`) run on every PR regardless of scope.
  const jobs = workflowJobs('ci.yml');
  const seeds = new Set();
  for (const [name, { body }] of Object.entries(jobs)) {
    const hasIf = /^ {4}if:/m.test(body);
    if (!hasIf && name !== 'scope') continue;
    const uncommented = body.replace(/#.*$/gm, '');
    for (const [, scriptName] of uncommented.matchAll(
      /\.github\/scripts\/([\w./-]+)/g,
    )) {
      const target = `.github/scripts/${scriptName}`;
      if (fileSet.has(target)) seeds.add(target);
    }
  }
  // Seeds from non-.github/scripts code (TypeScript packages, VitePress docs, examples, platform, Gradle).
  const codeFiles = tracked(
    'typescript',
    'documentation',
    'examples',
    'platform',
    '*.gradle.kts',
  ).filter(file => /\.(?:[cm]?[jt]sx?|gradle\.kts)$/.test(file));
  for (const file of codeFiles) {
    const source = stripComments(readFileSync(join(ROOT, file), 'utf8'));
    for (const [, scriptName] of source.matchAll(
      /\.github\/scripts\/([\w./-]+)/g,
    )) {
      const target = `.github/scripts/${scriptName}`;
      if (fileSet.has(target)) seeds.add(target);
    }
  }

  const reachable = new Set();
  const queue = [...seeds];
  while (queue.length > 0) {
    const cur = queue.shift();
    if (reachable.has(cur)) continue;
    reachable.add(cur);
    for (const dep of deps.get(cur) ?? []) {
      if (!reachable.has(dep)) queue.push(dep);
    }
  }

  // Controls: confirm the reachability scan catches real gated dependencies.
  for (const control of [
    '.github/scripts/ci-scope.mjs',
    '.github/scripts/workflow-images.test.mjs',
    '.github/scripts/test-support/workflow-jobs.mjs',
    '.github/scripts/docs-samples.mjs',
    '.github/scripts/docs-layout.mjs',
    '.github/scripts/size-budget.mjs',
    '.github/scripts/symbol-index.mjs',
  ]) {
    assert.ok(
      reachable.has(control),
      `reachability scan control missed ${control}`,
    );
  }

  const violations = files.filter(
    file => isExemptCiScript(file) && reachable.has(file),
  );
  assert.deepEqual(
    violations,
    [],
    'exempt .github/scripts files must never be reachable from gated ci.yml jobs or repo code',
  );
});
