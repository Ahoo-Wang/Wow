/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { CHART, IMAGES } from './release-published.mjs';
import {
  HEADING,
  ISSUER,
  identity,
  parseArgs,
  readDigests,
  signatureNotes,
  signatureTag,
} from './release-signatures.mjs';

const VERSION = '10.0.0-rc.6';
const digestOf = name =>
  `sha256:${Buffer.from(name).toString('hex').padEnd(64, '0').slice(0, 64)}`;
const DIGESTS = new Map([...IMAGES, CHART].map(name => [name, digestOf(name)]));

test("a release's signatures are named by the workflow that signed, at the tag, and GitHub's issuer", () => {
  assert.equal(
    identity('image-deploy.yml', VERSION),
    'https://github.com/Ahoo-Wang/Wow/.github/workflows/image-deploy.yml@refs/tags/v10.0.0-rc.6',
  );
  assert.equal(ISSUER, 'https://token.actions.githubusercontent.com');
});

test('the section gives every digest and a cosign verify line for an image and for the chart', () => {
  const notes = signatureNotes(VERSION, DIGESTS);
  assert.equal(notes.split('\n')[0], HEADING);
  for (const image of IMAGES)
    assert.ok(
      notes.includes(`| \`${image}\` | \`${DIGESTS.get(image)}\` |`),
      image,
    );
  assert.ok(
    notes.includes(`| \`${CHART}\` (Helm chart) | \`${DIGESTS.get(CHART)}\` |`),
  );
  const commands = [...notes.matchAll(/```bash\n([\s\S]*?)\n```/g)].map(
    ([, command]) => command,
  );
  assert.deepEqual(commands, [
    [
      'cosign verify \\',
      `  --certificate-identity https://github.com/Ahoo-Wang/Wow/.github/workflows/image-deploy.yml@refs/tags/v${VERSION} \\`,
      `  --certificate-oidc-issuer ${ISSUER} \\`,
      `  ghcr.io/ahoo-wang/${IMAGES[0]}@${DIGESTS.get(IMAGES[0])}`,
    ].join('\n'),
    [
      'cosign verify \\',
      `  --certificate-identity https://github.com/Ahoo-Wang/Wow/.github/workflows/chart-deploy.yml@refs/tags/v${VERSION} \\`,
      `  --certificate-oidc-issuer ${ISSUER} \\`,
      `  ghcr.io/ahoo-wang/${CHART}@${DIGESTS.get(CHART)}`,
    ].join('\n'),
  ]);
  assert.match(notes, /Aliyun's copies are not signed/);
  assert.match(
    notes,
    /signature is of its index, the digest a tag resolves to/,
  );
});

/** A reader holding every version on GHCR and the signature tags `signed` admits. */
function readerOf(signed = () => true, reads = []) {
  return {
    async manifest(host, repository, reference, options) {
      reads.push([host, repository, reference, options]);
      const name = repository.split('/')[1];
      if (reference === VERSION)
        return { status: 200, digest: DIGESTS.get(name) };
      return { status: signed(host, name, reference) ? 200 : 404 };
    },
  };
}

test("the signature tag is cosign's legacy one", () => {
  assert.equal(
    signatureTag(`sha256:${'ab'.repeat(32)}`),
    `sha256-${'ab'.repeat(32)}.sig`,
  );
});

test('the digests are read from GHCR at the version, and each signature tag on GHCR and Docker Hub, by HEAD', async () => {
  const reads = [];
  assert.deepEqual(
    await readDigests(VERSION, readerOf(undefined, reads)),
    DIGESTS,
  );
  assert.deepEqual(
    reads,
    [...IMAGES, CHART].flatMap(name => {
      const sig = signatureTag(DIGESTS.get(name));
      return [
        ['ghcr.io', `ahoo-wang/${name}`, VERSION, { head: true }],
        ['ghcr.io', `ahoo-wang/${name}`, sig, { head: true }],
        ['registry-1.docker.io', `ahoowang/${name}`, sig, { head: true }],
      ];
    }),
  );
});

test('a digest not signed on GHCR or on Docker Hub gives no section', async () => {
  for (const [host, repository] of [
    ['ghcr.io', `ahoo-wang/${IMAGES[2]}`],
    ['registry-1.docker.io', `ahoowang/${CHART}`],
  ]) {
    const name = repository.split('/')[1];
    await assert.rejects(
      readDigests(
        VERSION,
        readerOf((at, signed) => !(at === host && signed === name)),
      ),
      {
        message: `${host}/${repository}@${DIGESTS.get(name)} is not signed: its ${signatureTag(DIGESTS.get(name))} is 404`,
      },
    );
  }
});

test('a missing version or digest gives no section', async () => {
  for (const answer of [
    { status: 404 },
    { status: 200 },
    { status: 200, digest: 'sha256:short' },
  ])
    await assert.rejects(
      readDigests(VERSION, { manifest: async () => answer }),
      /ghcr\.io\/ahoo-wang\/wow-ops-server:10\.0\.0-rc\.6 gave no digest/,
    );
});

test('the arguments are --version and a release version alone', () => {
  assert.deepEqual(parseArgs(['--version', VERSION]), { version: VERSION });
  assert.deepEqual(parseArgs(['--version', '10.0.0']), { version: '10.0.0' });
  for (const args of [
    [],
    ['--version'],
    ['--version', 'v10.0.0'],
    ['--version', '10.0.0', '--only', 'images'],
  ])
    assert.throws(() => parseArgs(args), /release-signatures\.mjs --version/);
});
