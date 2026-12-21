/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import {
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';
import { check, readPins, registryIntegrity, REGISTRY } from './tool-pins.mjs';
import { workflowJobs } from './test-support/workflow-jobs.mjs';

const NPM = 'sha512-' + Buffer.alloc(64, 1).toString('base64');
const PNPM_HEX = Buffer.alloc(64, 2).toString('hex');
const PNPM = 'sha512-' + Buffer.alloc(64, 2).toString('base64');

/** A checkout holding the two files the pins are read from. */
function checkout({
  npmIntegrity = NPM,
  packageManager = `pnpm@10.34.10+sha512.${PNPM_HEX}`,
} = {}) {
  const root = mkdtempSync(join(tmpdir(), 'tool-pins-'));
  mkdirSync(join(root, '.github/workflows'), { recursive: true });
  writeFileSync(
    join(root, '.github/workflows/package-deploy.yml'),
    `jobs:\n  npm-deploy:\n    env:\n      NPM_VERSION: 11.21.3\n${npmIntegrity ? `      NPM_INTEGRITY: ${npmIntegrity}\n` : ''}`,
  );
  writeFileSync(join(root, 'package.json'), JSON.stringify({ packageManager }));
  return root;
}

/** A registry that gives `integrities[name@version]`, recording each read. */
function registry(integrities, reads = []) {
  return async url => {
    reads.push(String(url));
    const key = String(url).slice(`${REGISTRY}/`.length).replace('/', '@');
    return key in integrities
      ? new Response(JSON.stringify({ dist: { integrity: integrities[key] } }))
      : new Response('{}', { status: 404 });
  };
}

test('the pins are read from npm-deploy and from packageManager, the pnpm hash as an SRI integrity', () => {
  const root = checkout();
  try {
    assert.deepEqual(readPins(root), [
      { name: 'npm', version: '11.21.3', integrity: NPM },
      { name: 'pnpm', version: '10.34.10', integrity: PNPM },
    ]);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
  for (const [files, message] of [
    [{ npmIntegrity: '' }, /names no NPM_VERSION and NPM_INTEGRITY/],
    [
      { packageManager: 'pnpm@10.34.10' },
      /is not pnpm@<version>\+sha512\.<hex>/,
    ],
    [
      { packageManager: 'pnpm@10.34.10+sha256.ab' },
      /is not pnpm@<version>\+sha512\.<hex>/,
    ],
  ]) {
    const bad = checkout(files);
    try {
      assert.throws(() => readPins(bad), message);
    } finally {
      rmSync(bad, { recursive: true, force: true });
    }
  }
});

test("a pin that is not the registry's SHA-512 of that version is a problem", async () => {
  const pins = [
    { name: 'npm', version: '11.21.3', integrity: NPM },
    { name: 'pnpm', version: '10.34.10', integrity: PNPM },
  ];
  const reads = [];
  assert.deepEqual(
    await check(pins, {
      fetch: registry({ 'npm@11.21.3': NPM, 'pnpm@10.34.10': PNPM }, reads),
    }),
    [],
  );
  assert.deepEqual(reads, [
    `${REGISTRY}/npm/11.21.3`,
    `${REGISTRY}/pnpm/10.34.10`,
  ]);
  // A bump that moved the version and kept the old hash.
  assert.deepEqual(
    await check(pins, {
      fetch: registry({ 'npm@11.21.3': PNPM, 'pnpm@10.34.10': PNPM }),
    }),
    [`npm@11.21.3 is pinned at ${NPM}, but its tarball is ${PNPM}`],
  );
  // A version the registry does not have.
  await assert.rejects(
    check(pins, { fetch: registry({}) }),
    /npm@11\.21\.3: the registry answered 404/,
  );
});

test('a registry that fails on the way is read again, and one that keeps failing fails the check', async () => {
  let calls = 0;
  const flaky = async () =>
    ++calls < 3
      ? new Response('', { status: 503 })
      : new Response(JSON.stringify({ dist: { integrity: NPM } }));
  assert.equal(
    await registryIntegrity('npm', '11.21.3', { fetch: flaky, delayMs: 0 }),
    NPM,
  );
  assert.equal(calls, 3);
  const down = async () => new Response('', { status: 503 });
  await assert.rejects(
    registryIntegrity('npm', '11.21.3', { fetch: down, delayMs: 0 }),
    /answered 503/,
  );
  const sha1Only = async () =>
    new Response(JSON.stringify({ dist: { integrity: 'sha1-abc' } }));
  await assert.rejects(
    registryIntegrity('npm', '11.21.3', { fetch: sha1Only, delayMs: 0 }),
    /gives no SHA-512/,
  );
});

test('this checkout pins both, and CI checks the pair where each can change', () => {
  const pins = readPins(ROOT);
  assert.deepEqual(
    pins.map(({ name }) => name),
    ['npm', 'pnpm'],
  );
  // package-deploy.yml changes run workflow-lint; package.json changes run quality.
  const ci = workflowJobs('ci.yml');
  for (const job of ['workflow-lint', 'quality'])
    assert.match(
      ci[job].body,
      /^ {8}run: node \.github\/scripts\/tool-pins\.mjs$/m,
      job,
    );
  // Renovate moves NPM_VERSION by its annotation; the integrity beside it is this check's.
  const deploy = readFileSync(
    join(ROOT, '.github/workflows/package-deploy.yml'),
    'utf8',
  );
  assert.match(
    deploy,
    /# renovate: datasource=npm depName=npm\n {6}NPM_VERSION: \S+\n(?: {6}#.*\n)+ {6}NPM_INTEGRITY: sha512-/,
  );
});
