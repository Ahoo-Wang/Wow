/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  NEW_REPOSITORY,
  outputLines,
  parseArgs,
  pushPlan,
  readTags,
} from './registry-push.mjs';
import {
  CHART_REGISTRIES,
  IMAGE_REGISTRIES,
  checkChart,
  registryReader,
} from './release-published.mjs';

// A version, once pushed, is never replaced by other bytes (#8453): the push
// plan from what each registry already holds.

const D = `sha256:${'d'.repeat(64)}`;
const E = `sha256:${'e'.repeat(64)}`;
const WHAT = 'image wow-ops-server:10.0.0';
const at = (registry, digest) => ({ registry, status: 200, digest });
const absent = registry => ({ registry, status: 404 });

test('a version absent everywhere is built and pushed to every registry', () => {
  assert.deepEqual(
    pushPlan(WHAT, [absent('GHCR'), absent('Docker Hub'), absent('Aliyun')]),
    {
      build: true,
      source: undefined,
      missing: ['GHCR', 'Docker Hub', 'Aliyun'],
    },
  );
});

test("a version on GHCR is not built again; the copies finish with GHCR's digest", () => {
  // A run that pushed GHCR and failed before the copies.
  assert.deepEqual(
    pushPlan(WHAT, [at('GHCR', D), absent('Docker Hub'), absent('Aliyun')]),
    { build: false, source: D, missing: ['Docker Hub', 'Aliyun'] },
  );
  // One copy done.
  assert.deepEqual(
    pushPlan(WHAT, [at('GHCR', D), at('Docker Hub', D), absent('Aliyun')]),
    { build: false, source: D, missing: ['Aliyun'] },
  );
  // Everything there: nothing missing, the tags are pointed at D again.
  assert.deepEqual(
    pushPlan(WHAT, [at('GHCR', D), at('Docker Hub', D), at('Aliyun', D)]),
    { build: false, source: D, missing: [] },
  );
});

test('a registry holding the version at another digest refuses the push', () => {
  assert.throws(
    () =>
      pushPlan(WHAT, [at('GHCR', D), at('Docker Hub', E), absent('Aliyun')]),
    new RegExp(
      `^Error: ${WHAT} is ${D} on GHCR but ${E} on Docker Hub: a version is never replaced`,
    ),
  );
});

test('a version absent on GHCR but present elsewhere refuses the push', () => {
  assert.throws(
    () =>
      pushPlan(WHAT, [absent('GHCR'), absent('Docker Hub'), at('Aliyun', E)]),
    new RegExp(
      `^Error: ${WHAT} is absent on GHCR but present on Aliyun at ${E}: GHCR is the source`,
    ),
  );
});

test('an answer that is neither a digest nor a clean 404 refuses the push', () => {
  for (const read of [
    { registry: 'Docker Hub', status: 401 },
    { registry: 'Docker Hub', status: 403 },
    { registry: 'Docker Hub', status: 500 },
    { registry: 'Docker Hub', status: 200 },
  ])
    assert.throws(
      () => pushPlan(WHAT, [absent('GHCR'), read, absent('Aliyun')]),
      new RegExp(
        `^Error: Docker Hub: ${WHAT} answered ${read.status}.*nothing is pushed`,
      ),
      String(read.status),
    );
});

test('a refused anonymous read says how a new repository is created', () => {
  for (const status of [401, 403])
    assert.throws(
      () =>
        pushPlan(WHAT, [{ registry: 'GHCR', status }, absent('Docker Hub')]),
      error => error.message.endsWith(`. ${NEW_REPOSITORY}`),
    );
  assert.throws(
    () =>
      pushPlan(WHAT, [{ registry: 'GHCR', status: 500 }, absent('Docker Hub')]),
    error => !error.message.includes(NEW_REPOSITORY),
  );
  // The advice creates the repository without a release version: the
  // release builds the version itself, through admission.
  assert.match(NEW_REPOSITORY, /without any release version/);
});

/**
 * A registry as the anonymous reader meets it: the manifest answers 401 with
 * a Bearer challenge, then the token realm answers `token` (a status).
 */
function registry(token) {
  return async url => {
    if (url.startsWith('https://ghcr.io/token'))
      return new Response(token === 200 ? '{"token":"t"}' : 'denied', {
        status: token,
      });
    return new Response(null, {
      status: 401,
      headers: {
        'www-authenticate':
          'Bearer realm="https://ghcr.io/token",service="ghcr.io",scope="repository:ahoo-wang/wow-new:pull"',
      },
    });
  };
}

test('a read that throws refuses the push, a refused token with the advice', async () => {
  // GHCR refuses the anonymous token for a repository it does not know.
  await assert.rejects(
    readTags(
      IMAGE_REGISTRIES.slice(0, 1),
      'wow-new',
      '10.0.0',
      registryReader({ fetch: registry(403), sleep: async () => {} }),
    ),
    error =>
      /^GHCR: wow-new:10\.0\.0 could not be read \(.*refused an anonymous token.*403\), so nothing is pushed\. /.test(
        error.message,
      ) && error.message.endsWith(NEW_REPOSITORY),
  );
  // Any other failure to read is no answer either, without the advice.
  const failing = {
    async manifest() {
      throw new Error('https://ghcr.io/v2/… answered 503 (3 attempts)');
    },
  };
  await assert.rejects(
    readTags(IMAGE_REGISTRIES, 'wow-ops-server', '10.0.0', failing),
    error => /could not be read .*503.*nothing is pushed$/.test(error.message),
  );
});

test('the chart takes the same plan over GHCR and Docker Hub', () => {
  const what = 'chart wow-service:10.0.0';
  assert.deepEqual(pushPlan(what, [at('GHCR', D), absent('Docker Hub')]), {
    build: false,
    source: D,
    missing: ['Docker Hub'],
  });
  assert.throws(
    () => pushPlan(what, [absent('GHCR'), at('Docker Hub', E)]),
    /absent on GHCR but present on Docker Hub/,
  );
});

test('the plan reads each registry anonymously by HEAD, in order, GHCR first', async () => {
  const asked = [];
  const reader = {
    async manifest(host, repository, reference, options) {
      asked.push([host, repository, reference, options]);
      return host === 'ghcr.io' ? { status: 200, digest: D } : { status: 404 };
    },
  };
  assert.deepEqual(
    await readTags(IMAGE_REGISTRIES, 'wow-ops-server', '10.0.0', reader),
    [at('GHCR', D), absent('Docker Hub'), absent('Aliyun')],
  );
  assert.deepEqual(asked, [
    ['ghcr.io', 'ahoo-wang/wow-ops-server', '10.0.0', { head: true }],
    [
      'registry-1.docker.io',
      'ahoowang/wow-ops-server',
      '10.0.0',
      { head: true },
    ],
    [
      'registry.cn-shanghai.aliyuncs.com',
      'ahoo/wow-ops-server',
      '10.0.0',
      { head: true },
    ],
  ]);
});

test('the plan reaches the workflow as GITHUB_OUTPUT lines', () => {
  assert.deepEqual(
    outputLines(
      { build: false, source: D, missing: ['Aliyun'] },
      IMAGE_REGISTRIES,
    ),
    [
      'build=false',
      `source=${D}`,
      'ghcr=false',
      'dockerhub=false',
      'aliyun=true',
    ],
  );
  assert.deepEqual(
    outputLines(
      { build: true, source: undefined, missing: ['GHCR', 'Docker Hub'] },
      CHART_REGISTRIES,
    ),
    ['build=true', 'source=', 'ghcr=true', 'dockerhub=true'],
  );
});

test('the arguments name an image and a version, or the chart and a version', () => {
  assert.deepEqual(
    parseArgs(['image', 'wow-ops-server', '--version', '10.0.0']),
    {
      kind: 'image',
      name: 'wow-ops-server',
      version: '10.0.0',
      registries: IMAGE_REGISTRIES,
    },
  );
  assert.deepEqual(parseArgs(['chart', '--version', '10.0.0']), {
    kind: 'chart',
    name: 'wow-service',
    version: '10.0.0',
    registries: CHART_REGISTRIES,
  });
  for (const args of [
    [],
    ['image', '--version', '10.0.0'],
    ['image', 'wow-ops-server'],
    ['helm', '--version', '10.0.0'],
  ])
    assert.throws(() => parseArgs(args), /registry-push\.mjs image/);
});

test('chart-check refuses a chart whose manifest differs between the registries', async () => {
  const version = '10.0.0';
  const reader = {
    async manifest(host) {
      return {
        status: 200,
        digest: host === 'ghcr.io' ? D : E,
        body: {
          config: {
            mediaType: 'application/vnd.cncf.helm.config.v1+json',
            digest: 'sha256:c',
          },
        },
      };
    },
    async blob() {
      return {
        status: 200,
        body: { name: 'wow-service', version, appVersion: version },
      };
    },
  };
  assert.deepEqual((await checkChart(version, reader)).problems, [
    `wow-service:${version} differs between the registries: GHCR ${D}, Docker Hub ${E}`,
  ]);
});
