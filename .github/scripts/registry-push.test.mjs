/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  outputLines,
  parseArgs,
  pushPlan,
  readTags,
} from './registry-push.mjs';
import {
  CHART_REGISTRIES,
  IMAGE_REGISTRIES,
  checkChart,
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

test('a refused anonymous read says how a new repository is first pushed', () => {
  for (const status of [401, 403])
    assert.throws(
      () =>
        pushPlan(WHAT, [{ registry: 'GHCR', status }, absent('Docker Hub')]),
      /pushed once by hand and made public first/,
    );
  assert.throws(
    () =>
      pushPlan(WHAT, [{ registry: 'GHCR', status: 500 }, absent('Docker Hub')]),
    error => !/made public/.test(error.message),
  );
});

test('a read that throws refuses the push, a refused token with the same advice', async () => {
  const reader = message => ({
    async manifest() {
      throw new Error(message);
    },
  });
  await assert.rejects(
    readTags(
      IMAGE_REGISTRIES,
      'wow-new',
      '10.0.0',
      reader(
        'https://ghcr.io refused an anonymous token for repository:ahoo-wang/wow-new:pull: 403',
      ),
    ),
    /^Error: GHCR: wow-new:10\.0\.0 could not be read \(.*403\), so nothing is pushed\. An anonymous read cannot tell/,
  );
  await assert.rejects(
    readTags(
      IMAGE_REGISTRIES,
      'wow-ops-server',
      '10.0.0',
      reader('https://ghcr.io/v2/… answered 503 (3 attempts)'),
    ),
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
