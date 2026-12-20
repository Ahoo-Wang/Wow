/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import {
  CHARTS,
  chartVersions,
  compareVersions,
  parseVersion,
  readProjectVersion,
  setProjectVersion,
  versionMismatches,
  versionedPackageFiles,
} from './project-version.mjs';

function workspace(version = '9.1.5', overrides = {}) {
  const root = mkdtempSync(join(tmpdir(), 'project-version-'));
  writeFileSync(
    join(root, 'gradle.properties'),
    `group=me.ahoo.wow\nversion=${version}\ndescription=x\n`,
  );
  const packages = {
    'typescript/wow-client': { name: '@ahoo-wang/wow-client', version },
    'typescript/integration-test': {
      name: 'wow-integration-test',
      version,
      private: true,
    },
    'platform/console-kit': {
      name: '@ahoo-wang/wow-console-kit',
      private: true,
      version,
    },
    'platform/ops/console': { name: 'wow-ops-console', private: true, version },
    'platform/analytics/catalog/console': {
      name: 'wow-analytics-catalog-console',
      private: true,
      version,
    },
    'platform/analytics/insights/console': {
      name: 'wow-analytics-insights-console',
      private: true,
      version,
    },
    documentation: { name: 'documentation', version, private: true },
    ...overrides,
  };
  for (const [dir, manifest] of Object.entries(packages)) {
    mkdirSync(join(root, dir), { recursive: true });
    writeFileSync(
      join(root, dir, 'package.json'),
      `${JSON.stringify(manifest, null, 2)}\n`,
    );
  }
  // A directory without package.json (like a stray folder) is ignored.
  mkdirSync(join(root, 'typescript', 'notes'));
  for (const chart of CHARTS) {
    mkdirSync(join(root, chart, '..'), { recursive: true });
    writeFileSync(
      join(root, chart),
      `apiVersion: v2\nname: wow-service\n# The Wow version.\nversion: ${version}\nappVersion: ${version}\nkubeVersion: ">=1.27.0-0"\n`,
    );
  }
  return root;
}

test('the repository itself keeps every package on the gradle version', () => {
  assert.deepEqual(versionMismatches(), []);
  assert.ok(
    versionedPackageFiles().includes('typescript/wow-client/package.json'),
  );
});

test('versioned files are the typescript packages, the two consoles and documentation', () => {
  assert.deepEqual(versionedPackageFiles(workspace()), [
    'typescript/integration-test/package.json',
    'typescript/wow-client/package.json',
    'platform/console-kit/package.json',
    'platform/ops/console/package.json',
    'platform/analytics/catalog/console/package.json',
    'platform/analytics/insights/console/package.json',
    'documentation/package.json',
  ]);
});

test('a drifted package or a wrong release tag is a mismatch', () => {
  const root = workspace('9.1.5', {
    'typescript/wow-react': { name: '@ahoo-wang/wow-react', version: '9.1.4' },
  });
  assert.deepEqual(versionMismatches(root), [
    'typescript/wow-react/package.json: 9.1.4 != 9.1.5 (gradle.properties)',
  ]);
  assert.equal(versionMismatches(root, 'v9.1.4').length, 2);
  assert.deepEqual(versionMismatches(workspace(), 'v9.1.5'), []);
});

test('set writes gradle.properties and every package.json, keeping layout', () => {
  const root = workspace();
  const before = readFileSync(join(root, 'documentation/package.json'), 'utf8');
  const chart = readFileSync(join(root, CHARTS[0]), 'utf8');
  const changed = setProjectVersion('9.2.0', root);
  assert.equal(changed.length, 9);
  assert.ok(changed.includes(CHARTS[0]));
  assert.equal(
    readFileSync(join(root, CHARTS[0]), 'utf8'),
    chart.replaceAll('9.1.5', '9.2.0'),
  );
  assert.equal(readProjectVersion(root), '9.2.0');
  assert.match(
    readFileSync(join(root, 'gradle.properties'), 'utf8'),
    /^group=me\.ahoo\.wow\nversion=9\.2\.0\ndescription=x\n$/,
  );
  assert.equal(
    readFileSync(join(root, 'documentation/package.json'), 'utf8'),
    before.replace('"9.1.5"', '"9.2.0"'),
  );
  assert.deepEqual(versionMismatches(root), []);
  assert.deepEqual(setProjectVersion('9.2.0', root), ['gradle.properties']);
});

test('set refuses anything that is not a version', () => {
  const root = workspace();
  for (const bad of ['v9.2.0', '9.2', 'next', ''])
    assert.throws(() => setProjectVersion(bad, root));
  assert.equal(readProjectVersion(root), '9.1.5');
});

test('versions parse strictly and order with prereleases first', () => {
  assert.deepEqual(parseVersion('v9.1.5'), {
    major: 9,
    minor: 1,
    patch: 5,
    prerelease: undefined,
  });
  for (const bad of ['vv5.22.3', '9.1', '9.1.5.1', 'latest', undefined])
    assert.equal(parseVersion(bad), undefined);
  const sorted = ['9.10.0', '9.2.0', '9.2.0-beta.1', '10.0.0', '9.1.5']
    .map(parseVersion)
    .sort(compareVersions)
    .map(
      ({ major, minor, patch, prerelease }) =>
        [major, minor, patch].join('.') + (prerelease ? `-${prerelease}` : ''),
    );
  assert.deepEqual(sorted, [
    '9.1.5',
    '9.2.0-beta.1',
    '9.2.0',
    '9.10.0',
    '10.0.0',
  ]);
});

test('prerelease identifiers follow SemVer 2.0.0 precedence', () => {
  const ordered = [
    '10.0.0-1',
    '10.0.0-2',
    '10.0.0-10',
    '10.0.0-1a',
    '10.0.0-alpha',
    '10.0.0-alpha.1',
    '10.0.0-alpha.2',
    '10.0.0-alpha.10',
    '10.0.0-alpha.beta',
    '10.0.0-beta',
    '10.0.0-beta.2',
    '10.0.0-beta.10',
    '10.0.0-beta.11',
    '10.0.0-beta.11.1',
    '10.0.0-rc.1',
    '10.0.0',
  ];
  const shuffled = [...ordered].reverse();
  const sorted = shuffled
    .map(parseVersion)
    .sort(compareVersions)
    .map(
      ({ major, minor, patch, prerelease }) =>
        [major, minor, patch].join('.') + (prerelease ? `-${prerelease}` : ''),
    );
  assert.deepEqual(sorted, ordered);
  assert.ok(
    compareVersions(
      parseVersion('10.0.0-beta.10'),
      parseVersion('10.0.0-beta.2'),
    ) > 0,
  );
  assert.ok(
    compareVersions(
      parseVersion('10.0.0-alpha.10'),
      parseVersion('10.0.0-alpha.2'),
    ) > 0,
  );
  assert.equal(
    compareVersions(
      parseVersion('10.0.0-beta.10'),
      parseVersion('10.0.0-beta.10'),
    ),
    0,
  );
});

test("a chart's version and appVersion follow the project's", () => {
  assert.deepEqual(
    chartVersions('name: x\nversion: 1.0.0\nappVersion: 1.0.0-beta.1\n'),
    { version: '1.0.0', appVersion: '1.0.0-beta.1' },
  );
  // Only top-level fields: a dependency's version is not the chart's.
  assert.deepEqual(
    chartVersions('dependencies:\n  - name: y\n    version: 2.0.0\n'),
    {},
  );
  const root = workspace();
  writeFileSync(
    join(root, CHARTS[0]),
    'apiVersion: v2\nversion: 9.1.5\nappVersion: 9.1.4\n',
  );
  assert.deepEqual(versionMismatches(root), [
    `${CHARTS[0]} appVersion: 9.1.4 != 9.1.5 (gradle.properties)`,
  ]);
  writeFileSync(join(root, CHARTS[0]), 'apiVersion: v2\nversion: 9.1.5\n');
  assert.throws(() => setProjectVersion('9.2.0', root), /appVersion/);
});
