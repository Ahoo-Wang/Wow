/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { scopes } from './ci-scope.mjs';

const ROOT = fileURLToPath(new URL('../../', import.meta.url));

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

test('every path under .github/scripts/ turns every scope on, including fixtures, nested scripts and .sh scripts (#8214)', () => {
  for (const path of [
    '.github/scripts/fixtures/l3-equal-rounds.json',
    '.github/scripts/tools/x.mjs',
    '.github/scripts/gradle-forget-missing.sh',
    '.github/scripts/pr-safety.sh',
    '.github/scripts/bench-calibration.test.mjs',
  ])
    assert.ok(everyScopeOn(path), path);
  for (const path of [
    '.github/ISSUE_TEMPLATE/bug_report.md',
    '.github/CODEOWNERS',
    '.github/release.yml',
  ])
    assert.ok(everyScopeOff(path), path);
});

test('every tracked file under .github/scripts/ turns every scope on (#8214)', () => {
  const files = execFileSync('git', ['ls-files', '.github/scripts'], {
    cwd: ROOT,
    encoding: 'utf8',
  })
    .split('\n')
    .filter(Boolean);
  assert.ok(
    files.length >= 30,
    `only ${files.length} tracked files under .github/scripts; git ls-files scan broke`,
  );
  const missed = files.filter(file => !everyScopeOn(file));
  assert.deepEqual(missed, []);
});
