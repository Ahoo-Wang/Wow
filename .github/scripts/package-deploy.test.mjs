/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';
import { workflowJobs } from './test-support/workflow-jobs.mjs';

// package-deploy.yml's wiring (#8452): the signing job runs no npm tooling,
// the tarballs keep the SHA-256 they were packed with, every artifact is
// downloaded by ID, and every check gates every publish.

// The release workflow's text and jobs.
const deploy = readFileSync(
  join(ROOT, '.github/workflows/package-deploy.yml'),
  'utf8',
);
const jobs = workflowJobs('package-deploy.yml');
/** Every job `name` waits for, directly or through another. */
function upstream(name, seen = new Set()) {
  for (const need of jobs[name].needs)
    if (!seen.has(need)) {
      seen.add(need);
      upstream(need, seen);
    }
  return seen;
}
/** A step that installs from the npm registry or runs Node.js tooling that may. */
const NPM =
  /pnpm\/action-setup|actions\/setup-node|\b(?:npm|pnpm|npx|yarn|corepack)\b|package-check\.mjs|(?:^|\s)node\s/m;
/** The jobs that hold a publishing secret or npm's OIDC identity. */
const holders = Object.keys(jobs).filter(name =>
  /secrets\.|id-token: write/.test(jobs[name].body),
);
/** The commands of a job's `run:` steps, one per line. */
function commands(body) {
  return [
    ...body.matchAll(/^ {8}run: (?:\|\n((?: {10}.*\n|\n)+)|(.*)\n)/gm),
  ].flatMap(([, block, line]) =>
    (block ?? line)
      .split('\n')
      .map(command => command.trim())
      .filter(Boolean),
  );
}

test('the job that signs installs nothing from npm, before or while it signs', () => {
  const signing = Object.entries(jobs).filter(([, { body }]) =>
    /\bSIGNING_\w+: \$\{\{ secrets\./.test(body),
  );
  assert.deepEqual(
    signing.map(([name]) => name),
    ['preflight'],
  );
  const [[, { steps }]] = signing;
  const sign = steps.findIndex(step => /SIGNING_SECRETKEY/.test(step));
  assert.ok(sign >= 0, 'no step signs');
  for (const step of steps.slice(0, sign + 1))
    assert.doesNotMatch(
      step,
      NPM,
      `the signing job runs npm tooling at or before the signing step:\n${step}`,
    );
  // Nor afterwards: the job's artifacts are uploaded after the signing step.
  for (const step of steps.slice(sign + 1)) assert.doesNotMatch(step, NPM);
});

test("a job that holds a secret or an OIDC identity runs no npm tooling but npm-deploy's pinned npm", () => {
  assert.deepEqual(holders.sort(), [
    'central-deploy',
    'github-deploy',
    'npm-deploy',
    'preflight',
  ]);
  for (const name of holders) {
    const { body } = jobs[name];
    assert.deepEqual(
      commands(body).filter(command =>
        /(?:^|[\s;&|(])(?:npm|npx|pnpm|yarn|corepack)(?=\s|$)|package-check\.mjs/.test(
          command,
        ),
      ),
      name === 'npm-deploy' ? ['npm install --global "npm@$NPM_VERSION"'] : [],
      name,
    );
    assert.doesNotMatch(body, /pnpm\/action-setup/, name);
    if (name !== 'npm-deploy')
      assert.doesNotMatch(body, /actions\/setup-node/, name);
  }
  assert.match(jobs['npm-deploy'].body, /^ {6}NPM_VERSION: \d+\.\d+\.\d+$/m);
});

test('every artifact is downloaded by the ID its upload gave, from a job it needs', () => {
  const downloads = Object.entries(jobs).flatMap(([name, { steps, needs }]) =>
    steps
      .filter(step => /actions\/download-artifact@/.test(step))
      .map(step => ({ name, needs, step })),
  );
  assert.deepEqual(
    downloads.map(({ name }) => name),
    ['npm-check', 'github-deploy', 'central-deploy', 'npm-deploy'],
  );
  for (const { name, needs, step } of downloads) {
    // A name or a pattern finds whatever a later upload put there.
    assert.doesNotMatch(step, /^ {10}(?:name|pattern):/m, name);
    const by =
      /^ {10}artifact-ids: \$\{\{ needs\.([\w-]+)\.outputs\.artifact-id \}\}$/m.exec(
        step,
      );
    assert.ok(by, `${name} does not download by artifact ID`);
    const [, from] = by;
    assert.ok(needs.includes(from), `${name} does not need ${from}`);
    // The ID is the output of the step in that job that uploaded it.
    const output =
      /^ {6}artifact-id: \$\{\{ steps\.([\w-]+)\.outputs\.artifact-id \}\}$/m.exec(
        jobs[from].body,
      );
    assert.ok(output, `${from} has no artifact-id output`);
    assert.ok(
      jobs[from].steps.some(
        upload =>
          new RegExp(`^ {8}id: ${output[1]}$`, 'm').test(upload) &&
          /actions\/upload-artifact@/.test(upload),
      ),
      `${from}: step ${output[1]} does not upload`,
    );
  }
});

test('the tarballs get their SHA-256 as they are packed, before any registry install, and npm-deploy checks it', () => {
  const pack = jobs['npm-pack'];
  assert.ok(pack, 'package-deploy.yml has no npm-pack job');
  // The digests are a job output: no later job can change them, as one
  // could re-upload an artifact.
  assert.match(
    pack.body,
    /^ {6}sha256: \$\{\{ steps\.pack\.outputs\.sha256 \}\}$/m,
  );
  assert.match(
    pack.body,
    /^ {6}artifact-id: \$\{\{ steps\.upload\.outputs\.artifact-id \}\}$/m,
  );
  const packing = pack.steps.findIndex(step =>
    /publish-npm\.mjs --pack/.test(step),
  );
  assert.ok(packing >= 0, 'npm-pack does not pack');
  // The step that packs is the step that records, into GITHUB_OUTPUT.
  assert.match(pack.steps[packing], /^ {8}id: pack$/m);
  assert.match(
    pack.steps[packing],
    /digests=\$\(node \.github\/scripts\/publish-npm\.mjs --pack /,
  );
  assert.match(
    pack.steps[packing],
    /echo 'sha256<<EOF'[\s\S]*>> "\$GITHUB_OUTPUT"/,
  );
  // Before it, the only install is the lockfile's.
  for (const step of pack.steps.slice(0, packing))
    for (const [command] of step.matchAll(/\b(?:npm|pnpm|npx|yarn) [^\n]*/g))
      assert.match(
        command,
        /^pnpm (?:install --frozen-lockfile|build:typescript)$/,
      );
  // No registry install in the job that packs: its package check is static.
  for (const args of pack.body.matchAll(
    /run: node \.github\/scripts\/package-check\.mjs([^\n]*)/g,
  ))
    assert.match(args[1], /--only static$/);
  assert.doesNotMatch(pack.body, /\bnpm (?:install|i|ci)\b/);

  // The consumer install runs in a job of its own, on a copy fetched by ID,
  // holding no secret and uploading nothing.
  const consumers = Object.entries(jobs).filter(([, { body }]) =>
    /package-check\.mjs --tarballs [^\n]*--only consumer/.test(body),
  );
  assert.deepEqual(
    consumers.map(([name]) => name),
    ['npm-check'],
  );
  const [[, check]] = consumers;
  assert.deepEqual(check.needs, ['npm-pack']);
  assert.match(
    check.body,
    /^ {4}permissions:\n {6}contents: read\n {4}steps:/m,
  );
  assert.doesNotMatch(check.body, /secrets\.|upload-artifact|^ {10}cache:/m);
  assert.match(
    check.body,
    /artifact-ids: \$\{\{ needs\.npm-pack\.outputs\.artifact-id \}\}/,
  );

  // Every step that reads the tarballs checks them against npm-pack's
  // SHA-256 (publish-npm.mjs and package-check.mjs refuse --tarballs without).
  for (const [name, { steps }] of Object.entries(jobs))
    for (const step of steps.filter(step => /--tarballs/.test(step)))
      assert.match(
        step,
        name === 'npm-pack'
          ? /NPM_TARBALL_SHA256: \$\{\{ steps\.pack\.outputs\.sha256 \}\}/
          : /NPM_TARBALL_SHA256: \$\{\{ needs\.npm-pack\.outputs\.sha256 \}\}/,
        `${name}: ${step.split('\n')[0]}`,
      );
  const publish = jobs['npm-deploy'];
  assert.match(
    publish.body,
    /artifact-ids: \$\{\{ needs\.npm-pack\.outputs\.artifact-id \}\}/,
  );
  assert.match(
    publish.steps.find(step => /publish-npm\.mjs --tarballs/.test(step)) ?? '',
    /NPM_TARBALL_SHA256: \$\{\{ needs\.npm-pack\.outputs\.sha256 \}\}/,
  );
  // Nothing downloads an artifact by name, which a later upload could replace.
  assert.doesNotMatch(
    deploy,
    /download-artifact@\S+[^\n]*\n {8}with:\n {10}name:/,
  );
});

test('every check of the release gates every publish', () => {
  // The jobs that check what is published: npm-pack (manifests, publint,
  // dry run), npm-check (the consumer) and preflight (publicationCheck),
  // after admission.
  const checks = Object.entries(jobs)
    .filter(([, { body }]) =>
      /run: (?:node \.github\/scripts\/(?:package-check\.mjs --tarballs|release-admission\.mjs)|\.\/gradlew [^\n]*publicationCheck)/.test(
        body,
      ),
    )
    .map(([name]) => name);
  assert.deepEqual(checks.sort(), [
    'admission',
    'npm-check',
    'npm-pack',
    'preflight',
  ]);
  for (const publish of ['github-deploy', 'central-deploy', 'npm-deploy'])
    for (const gate of checks)
      assert.ok(
        upstream(publish).has(gate),
        `${publish} does not wait for ${gate}`,
      );
  // The Maven publications gate npm, and every read-back gates the release page.
  for (const gate of ['github-deploy', 'central-deploy'])
    assert.ok(upstream('npm-deploy').has(gate));
  for (const gate of [
    ...checks,
    'npm-deploy',
    'npm-smoke',
    'maven-check',
    'images',
    'chart',
  ])
    assert.ok(
      upstream('release-notes').has(gate),
      `release-notes does not wait for ${gate}`,
    );
  // The Maven deploy jobs upload preflight's files by ID.
  for (const publish of ['github-deploy', 'central-deploy'])
    assert.match(
      jobs[publish].body,
      /artifact-ids: \$\{\{ needs\.preflight\.outputs\.artifact-id \}\}/,
    );
});
