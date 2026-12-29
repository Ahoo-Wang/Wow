/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';
import {
  permissionsOf,
  triggersOf,
  workflowJobs,
} from './test-support/workflow-jobs.mjs';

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
/** A job's steps by name, in order: `[name, text]`. */
const namedSteps = steps =>
  steps.map(step => [/^(?:- )?name: (.*)$/m.exec(step)?.[1], step]);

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
  // `chart` and `images` grant `id-token: write` to the workflows they call for
  // keyless signing, and run no step of their own here.
  assert.deepEqual(holders.sort(), [
    'central-deploy',
    'chart',
    'github-deploy',
    'images',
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

  // Console UIs are built strictly after the npm tarballs are packed, uploaded,
  // checked and dry-run verified, in one single pnpm invocation (reusing the
  // already-built TypeScript packages), and uploaded with default retention
  // (no retention-days: 1 that would expire before a 30-day re-run).
  const packNamed = namedSteps(pack.steps);
  const packNames = packNamed.map(([name]) => name);
  const uploadNpm = packNames.indexOf('Upload npm packages');
  const verifyNpm = packNames.indexOf('Verify npm publish');
  const buildConsolesAt = packNames.indexOf('Build consoles');
  const packConsolesAt = packNames.indexOf('Pack console UIs');
  assert.ok(uploadNpm > packing, 'npm-pack uploads tarballs after packing');
  assert.ok(verifyNpm > uploadNpm, 'npm-pack verifies dry-run after upload');
  assert.ok(
    buildConsolesAt > verifyNpm,
    'consoles must build strictly after npm tarballs are packed, uploaded and checked',
  );
  assert.equal(
    packConsolesAt,
    buildConsolesAt + 1,
    'console UIs are packed immediately after building',
  );
  const consoleBuildSteps = pack.steps
    .slice(packing + 1)
    .filter(step => /\bpnpm\b[^\n]*\bbuild\b/.test(step));
  assert.equal(
    consoleBuildSteps.length,
    1,
    'consoles must build in a single pnpm invocation',
  );
  assert.match(
    packNamed[buildConsolesAt][1],
    /^ {8}run: pnpm -r --filter "@ahoo-wang\/wow-console-kit" --filter "wow-ops-console" --filter "wow-analytics-catalog-console" --filter "wow-analytics-insights-console" build$/m,
  );
  assert.match(packNamed[packConsolesAt][1], /^ {8}id: pack-consoles$/m);
  for (const project of [
    'ops-server',
    'analytics-catalog-server',
    'analytics-insights-server',
  ]) {
    const uploadAt = packNames.indexOf(`Upload ${project} console UI`);
    assert.ok(
      uploadAt > packConsolesAt,
      `npm-pack uploads ${project} console UI after packing`,
    );
    const uploadStep = packNamed[uploadAt][1];
    assert.doesNotMatch(
      uploadStep,
      /retention-days:/,
      `${project} console UI upload must keep default retention (no retention-days: 1)`,
    );
    assert.match(
      pack.body,
      new RegExp(
        `^ {6}${project}-ui-artifact-id: \\$\\{\\{ steps\\.upload-${project}-ui\\.outputs\\.artifact-id \\}\\}$`,
        'm',
      ),
    );
    assert.match(
      pack.body,
      new RegExp(
        `^ {6}${project}-ui-sha256: \\$\\{\\{ steps\\.pack-consoles\\.outputs\\.${project}-ui-sha256 \\}\\}$`,
        'm',
      ),
    );
  }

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
  assert.equal(permissionsOf(check.body, 4)?.trim(), 'contents: read');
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
      /(?:run:|--) node \.github\/scripts\/package-check\.mjs --tarballs|run: (?:node \.github\/scripts\/release-admission\.mjs|\.\/gradlew [^\n]*publicationCheck)/.test(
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
  // Maven Central gates npm (GitHub Packages runs in parallel and gates
  // release-notes directly), and every read-back gates the release page.
  assert.ok(
    upstream('npm-deploy').has('central-deploy'),
    'npm-deploy must wait for central-deploy',
  );
  assert.ok(
    !upstream('npm-deploy').has('github-deploy'),
    'npm-deploy must not wait for github-deploy',
  );
  assert.ok(
    jobs['release-notes'].needs.includes('github-deploy'),
    'release-notes must depend directly on github-deploy',
  );
  for (const gate of [
    ...checks,
    'github-deploy',
    'central-deploy',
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
  // The Maven deploy jobs upload preflight's files by ID, and preflight +
  // deploy jobs run Gradle with --no-build-cache (#8444). central-deploy uses
  // --max-workers=12 after -Pwow.publication.prebuilt=true; github-deploy does
  // not raise workers (GitHub Packages 409 partial-upload risk).
  for (const publish of ['github-deploy', 'central-deploy']) {
    assert.match(
      jobs[publish].body,
      /artifact-ids: \$\{\{ needs\.preflight\.outputs\.artifact-id \}\}/,
    );
    assert.match(
      jobs[publish].body,
      /\.\/gradlew --no-build-cache -Pwow\.publication\.prebuilt=true/,
      `${publish} must disable the Gradle build cache`,
    );
  }
  assert.match(
    jobs['central-deploy'].body,
    /\.\/gradlew --no-build-cache -Pwow\.publication\.prebuilt=true --max-workers=12\b/,
    'central-deploy must pass --max-workers=12 after -Pwow.publication.prebuilt=true',
  );
  assert.doesNotMatch(
    jobs['github-deploy'].body,
    /--max-workers/,
    'github-deploy must not raise --max-workers',
  );
  const preflight = jobs['preflight'];
  assert.match(
    preflight.body,
    /^ {6}GRADLE_OPTS: -Dorg\.gradle\.jvmargs="-Xmx5g -Dfile\.encoding=UTF-8"$/m,
    'preflight must set the 5g Gradle heap matching ci.yml',
  );
  assert.match(
    preflight.body,
    /\.\/gradlew --no-build-cache [^\n]*publicationCheck [^\n]*:ops-server:installDist [^\n]*:view-store-server:installDist [^\n]*:analytics-catalog-server:installDist [^\n]*:analytics-insights-server:installDist [^\n]*:migrate-data:installDist/,
    'preflight must build publicationCheck and all five server distributions in one --no-build-cache Gradle invocation (#8444)',
  );
  for (const field of [
    'version',
    'major',
    'line',
    'line-tag',
    'prerelease',
    'latest',
  ]) {
    assert.match(
      jobs['admission'].body,
      new RegExp(
        `^ {6}${field}: \\$\\{\\{ steps\\.plan\\.outputs\\.${field} \\}\\}$`,
        'm',
      ),
      `admission output ${field}`,
    );
    assert.match(
      jobs['images'].body,
      new RegExp(
        `^ {6}${field}: \\$\\{\\{ needs\\.admission\\.outputs\\.${field} \\}\\}$`,
        'm',
      ),
      `images passes ${field} from admission`,
    );
  }
  for (const project of [
    'ops-server',
    'view-store-server',
    'analytics-catalog-server',
    'analytics-insights-server',
    'migrate-data',
  ]) {
    assert.match(
      preflight.body,
      new RegExp(
        `^ {6}${project}-artifact-id: \\$\\{\\{ steps\\.upload-${project}\\.outputs\\.artifact-id \\}\\}$`,
        'm',
      ),
    );
    assert.match(
      preflight.body,
      new RegExp(
        `^ {6}${project}-sha256: \\$\\{\\{ steps\\.pack-dists\\.outputs\\.${project}-sha256 \\}\\}$`,
        'm',
      ),
    );
    assert.match(
      jobs['images'].body,
      new RegExp(
        `^ {6}${project}-artifact-id: \\$\\{\\{ needs\\.preflight\\.outputs\\.${project}-artifact-id \\}\\}$`,
        'm',
      ),
    );
    assert.match(
      jobs['images'].body,
      new RegExp(
        `^ {6}${project}-sha256: \\$\\{\\{ needs\\.preflight\\.outputs\\.${project}-sha256 \\}\\}$`,
        'm',
      ),
    );
  }
  for (const project of [
    'ops-server',
    'analytics-catalog-server',
    'analytics-insights-server',
  ]) {
    assert.match(
      jobs['images'].body,
      new RegExp(
        `^ {6}${project}-ui-artifact-id: \\$\\{\\{ needs\\.npm-pack\\.outputs\\.${project}-ui-artifact-id \\}\\}$`,
        'm',
      ),
    );
    assert.match(
      jobs['images'].body,
      new RegExp(
        `^ {6}${project}-ui-sha256: \\$\\{\\{ needs\\.npm-pack\\.outputs\\.${project}-ui-sha256 \\}\\}$`,
        'm',
      ),
    );
  }
  assert.deepEqual(
    jobs['images'].needs,
    ['admission', 'preflight', 'npm-pack', 'npm-deploy'],
    'images must wait for admission, preflight, npm-pack and npm-deploy',
  );
});

test('the image push reads the registries first, reuses preflight distributions and npm-pack console UIs, and runs no pnpm or duplicate plan', () => {
  const imageText = readFileSync(
    join(ROOT, '.github/workflows/image-deploy.yml'),
    'utf8',
  );
  // image-deploy.yml runs no JDK, Gradle or pnpm anywhere: JVM distributions
  // come from preflight (#8444), console UIs from npm-pack, and the plan from
  // admission.
  assert.doesNotMatch(
    imageText.replace(/^ *#.*\n/gm, ''),
    /actions\/setup-java|gradle\/actions\/setup-gradle|\.\/gradlew|pnpm\/action-setup|\bpnpm\b/,
    'image-deploy.yml must not run Gradle or pnpm',
  );
  for (const field of [
    'version',
    'major',
    'line',
    'line-tag',
    'prerelease',
    'latest',
  ]) {
    assert.match(
      imageText,
      new RegExp(
        `^ {6}${field}:\\n {8}type: string\\n {8}required: true$`,
        'm',
      ),
      `image-deploy.yml input ${field}`,
    );
  }
  for (const project of [
    'ops-server',
    'view-store-server',
    'analytics-catalog-server',
    'analytics-insights-server',
    'migrate-data',
  ]) {
    for (const suffix of ['artifact-id', 'sha256']) {
      assert.match(
        imageText,
        new RegExp(
          `^ {6}${project}-${suffix}:\\n {8}type: string\\n {8}required: true$`,
          'm',
        ),
        `image-deploy.yml input ${project}-${suffix}`,
      );
    }
  }
  for (const project of [
    'ops-server',
    'analytics-catalog-server',
    'analytics-insights-server',
  ]) {
    for (const suffix of ['ui-artifact-id', 'ui-sha256']) {
      assert.match(
        imageText,
        new RegExp(
          `^ {6}${project}-${suffix}:\\n {8}type: string\\n {8}required: true$`,
          'm',
        ),
        `image-deploy.yml input ${project}-${suffix}`,
      );
    }
  }

  const imageWorkflow = workflowJobs('image-deploy.yml');
  assert.deepEqual(
    Object.keys(imageWorkflow),
    ['image-deploy', 'image-check'],
    'image-deploy.yml must not keep duplicate plan, console-registries, or build-consoles jobs',
  );

  const image = imageWorkflow['image-deploy'];
  assert.deepEqual(image.needs, []);
  for (const project of [
    'ops-server',
    'analytics-catalog-server',
    'analytics-insights-server',
  ]) {
    assert.match(
      image.body,
      new RegExp(
        `^ {12}ui-artifact-id: \\$\\{\\{ inputs\\.${project}-ui-artifact-id \\}\\}$`,
        'm',
      ),
      `${project} matrix ui-artifact-id bound to inputs`,
    );
    assert.match(
      image.body,
      new RegExp(
        `^ {12}ui-sha256: \\$\\{\\{ inputs\\.${project}-ui-sha256 \\}\\}$`,
        'm',
      ),
      `${project} matrix ui-sha256 bound to inputs`,
    );
  }
  const steps = namedSteps(image.steps);
  const names = steps.map(([name]) => name);
  const requireTag = names.indexOf('Require a release tag');
  assert.ok(requireTag >= 0, 'image-deploy must guard release tag');
  assert.match(steps[requireTag][1], /refs\/tags\/v\*/);
  assert.match(steps[requireTag][1], /VERSION: \$\{\{ inputs\.version \}\}/);
  const checkout = names.indexOf('Checkout');
  assert.ok(checkout > requireTag, 'image-deploy checks out after tag guard');
  assert.match(
    steps[checkout][1],
    /^ {10}fetch-depth: 0$/m,
    'image-deploy must fetch all v* tags for fresh floating-tag planning',
  );
  const refreshPlan = names.indexOf('Refresh release plan');
  assert.ok(
    refreshPlan > checkout,
    'image-deploy must refresh release plan after checkout',
  );
  assert.match(steps[refreshPlan][1], /^ {8}id: plan$/m);
  assert.match(
    steps[refreshPlan][1],
    /node \.github\/scripts\/release-plan\.mjs/,
  );
  const read = names.indexOf('Read what the registries hold');
  assert.ok(
    read > refreshPlan,
    'image-deploy reads registries after refreshing release plan',
  );
  const [, readStep] = steps[read];
  assert.match(readStep, /^ {8}id: registries$/m);
  assert.match(readStep, /VERSION: \$\{\{ inputs\.version \}\}/);
  assert.match(
    readStep,
    /DOCKERHUB_USERNAME: \$\{\{ secrets\.DOCKERHUB_USERNAME \}\}/,
  );
  assert.match(
    readStep,
    /DOCKERHUB_TOKEN: \$\{\{ secrets\.DOCKERHUB_TOKEN \}\}/,
  );
  assert.match(
    readStep,
    /node \.github\/scripts\/registry-push\.mjs image "\$IMAGE" --version "\$VERSION"/,
  );
  // Everything that unpacks or builds runs after the read, and only on its `build`.
  for (const name of [
    'Download dist',
    'Verify and unpack dist',
    'Set up QEMU',
    'Build and push to GHCR',
  ]) {
    const at = names.indexOf(name);
    assert.ok(at > read, `${name} runs before the read`);
    assert.match(
      steps[at][1],
      /^ {8}if: steps\.registries\.outputs\.build == 'true'$/m,
      name,
    );
  }
  for (const name of ['Download console UI', 'Verify and unpack console UI']) {
    const at = names.indexOf(name);
    assert.ok(at > read, `${name} runs before the read`);
    assert.match(
      steps[at][1],
      /^ {8}if: steps\.registries\.outputs\.build == 'true' && matrix\.has-console$/m,
      name,
    );
  }
  const downloadStep =
    steps.find(([name]) => name === 'Download dist')?.[1] ?? '';
  assert.doesNotMatch(downloadStep, /^ {10}(?:name|pattern):/m);
  assert.match(
    downloadStep,
    /^ {10}artifact-ids: \$\{\{ matrix\.dist-artifact-id \}\}$/m,
  );
  const unpackStep =
    steps.find(([name]) => name === 'Verify and unpack dist')?.[1] ?? '';
  assert.match(unpackStep, /EXPECTED_SHA256: \$\{\{ matrix\.dist-sha256 \}\}/);
  assert.match(unpackStep, /sha256sum -c -/);
  const downloadUiStep =
    steps.find(([name]) => name === 'Download console UI')?.[1] ?? '';
  assert.doesNotMatch(downloadUiStep, /^ {10}(?:name|pattern):/m);
  assert.match(
    downloadUiStep,
    /^ {10}artifact-ids: \$\{\{ matrix\.ui-artifact-id \}\}$/m,
  );
  const unpackUiStep =
    steps.find(([name]) => name === 'Verify and unpack console UI')?.[1] ?? '';
  assert.match(unpackUiStep, /EXPECTED_SHA256: \$\{\{ matrix\.ui-sha256 \}\}/);
  assert.match(unpackUiStep, /sha256sum -c -/);
  // A run that built nothing points GHCR's floating tags at the digest there.
  const tag = steps.find(([name]) => name === 'Tag on GHCR')?.[1] ?? '';
  assert.match(tag, /^ {8}if: steps\.registries\.outputs\.build == 'false'$/m);
  assert.match(tag, /@\$\{\{ steps\.registries\.outputs\.source \}\}$/m);
  assert.match(tag, /^ {8}timeout-minutes: 10$/m);
  assert.match(
    tag,
    /timeout --kill-after=5s 3m docker buildx imagetools create/,
  );
  // The copies are of the digest built, or of the one GHCR already holds,
  // and run on every run: they finish what a failed one left.
  // Aliyun gets a wider per-attempt and step budget than Docker Hub (#9476),
  // and the job timeout leaves room for build + both registry copies.
  const copyBudgets = [
    ['Copy to Docker Hub', 10, '3m'],
    ['Copy to Aliyun', 25, '8m'],
  ];
  for (const [name, stepMinutes, attemptTimeout] of copyBudgets) {
    const copyStep = steps.find(([step]) => step === name)?.[1] ?? '';
    assert.doesNotMatch(copyStep, /^ {8}if:/m, name);
    assert.match(
      copyStep,
      /SOURCE: ghcr\.io\/ahoo-wang\/\$\{\{ matrix\.image \}\}@\$\{\{ steps\.build\.outputs\.digest \|\| steps\.registries\.outputs\.source \}\}$/m,
      name,
    );
    assert.match(
      copyStep,
      new RegExp(`^ {8}timeout-minutes: ${stepMinutes}$`, 'm'),
      name,
    );
    assert.match(
      copyStep,
      new RegExp(
        `timeout --kill-after=5s ${attemptTimeout} docker buildx imagetools create`,
      ),
      name,
    );
  }
  const jobTimeout = Number(
    /^ {4}timeout-minutes: (\d+)$/m.exec(image.body)?.[1],
  );
  const buildTimeout = Number(
    /^ {8}timeout-minutes: (\d+)$/m.exec(
      steps.find(([step]) => step === 'Build and push to GHCR')?.[1] ?? '',
    )?.[1],
  );
  const signTimeout = Number(
    /^ {8}timeout-minutes: (\d+)$/m.exec(
      steps.find(([step]) => step === 'Sign on GHCR and Docker Hub')?.[1] ?? '',
    )?.[1],
  );
  assert.ok(
    jobTimeout > buildTimeout + 10 + 25 + signTimeout,
    `image-deploy timeout-minutes (${jobTimeout}) must exceed build (${buildTimeout}) + Docker Hub (10) + Aliyun (25) + signing (${signTimeout})`,
  );
  assert.deepEqual(imageWorkflow['image-check'].needs, ['image-deploy']);
  assert.match(
    imageWorkflow['image-check'].body,
    /VERSION: \$\{\{ inputs\.version \}\}/,
  );
  assert.doesNotMatch(imageWorkflow['image-check'].body, /secrets\./);
});

test("the chart push reads the registries first, and copies GHCR's manifest where it is missing", () => {
  const chartWorkflow = workflowJobs('chart-deploy.yml');
  const chart = chartWorkflow['chart-deploy'];
  const steps = namedSteps(chart.steps);
  const names = steps.map(([name]) => name);
  const step = name => steps.find(([named]) => named === name)?.[1] ?? '';
  const read = names.indexOf('Read what the registries hold');
  assert.ok(read >= 0, 'chart-deploy does not read the registries');
  const readStep = step('Read what the registries hold');
  assert.match(
    readStep,
    /DOCKERHUB_USERNAME: \$\{\{ secrets\.DOCKERHUB_USERNAME \}\}/,
  );
  assert.match(
    readStep,
    /DOCKERHUB_TOKEN: \$\{\{ secrets\.DOCKERHUB_TOKEN \}\}/,
  );
  assert.match(
    readStep,
    /node \.github\/scripts\/registry-push\.mjs chart --version "\$\{TAG#v\}"/,
  );
  assert.ok(names.indexOf('Package the chart') > read);
  assert.match(
    step('Package the chart'),
    /^ {8}if: steps\.registries\.outputs\.build == 'true'$/m,
  );
  // Each registry is written only when it lacks the version.
  assert.match(
    step('Push to GHCR'),
    /^ {8}if: steps\.registries\.outputs\.ghcr == 'true'$/m,
  );
  const dockerHub = step('Copy to DockerHub');
  assert.match(
    dockerHub,
    /^ {8}if: steps\.registries\.outputs\.dockerhub == 'true'$/m,
  );
  // Docker Hub gets a carbon copy of GHCR's manifest, never a second helm
  // push: helm dates a manifest by its file's mtime, so a file pulled back
  // from GHCR would push another digest.
  assert.match(
    dockerHub,
    /SOURCE: ghcr\.io\/ahoo-wang\/wow-service@\$\{\{ steps\.ghcr\.outputs\.digest \|\| steps\.registries\.outputs\.source \}\}$/m,
  );
  assert.match(
    dockerHub,
    /docker buildx imagetools create --prefer-index=false --tag "\$target" "\$SOURCE"/,
  );
  assert.equal(
    (chart.body.match(/helm push /g) ?? []).length,
    1,
    'helm pushes to GHCR alone',
  );
  assert.doesNotMatch(chart.body, /helm pull /);
  assert.doesNotMatch(chartWorkflow['chart-check'].body, /secrets\./);
  const minutes = body =>
    Number(/^ {8}timeout-minutes: (\d+)$/m.exec(body)?.[1]);
  const jobTimeout = Number(
    /^ {4}timeout-minutes: (\d+)$/m.exec(chart.body)?.[1],
  );
  const parts = [
    'Push to GHCR',
    'Copy to DockerHub',
    'Sign on GHCR and Docker Hub',
  ].map(name => minutes(step(name)));
  assert.ok(
    jobTimeout > parts.reduce((sum, part) => sum + part, 0),
    `chart-deploy timeout-minutes (${jobTimeout}) must exceed its steps' (${parts.join(' + ')})`,
  );
});

/** The steps of a called workflow's push job that sign, in order. */
const SIGNERS = [
  ['image-deploy.yml', 'image-deploy', '${IMAGE}', 'Copy to Aliyun'],
  ['chart-deploy.yml', 'chart-deploy', 'wow-service', 'Copy to DockerHub'],
];

test('the images and the chart are signed keyless on GHCR and Docker Hub, in the legacy .sig form, after every copy', () => {
  for (const [file, job, name, lastCopy] of SIGNERS) {
    const workflow = workflowJobs(file);
    const steps = namedSteps(workflow[job].steps);
    const names = steps.map(([step]) => step);
    const install = names.indexOf('Install cosign');
    const sign = names.indexOf('Sign on GHCR and Docker Hub');
    // Signed once the version is on every registry it goes to: a failed copy
    // is finished by a re-run, which then signs.
    assert.ok(
      install > names.indexOf(lastCopy),
      `${file}: cosign before ${lastCopy}`,
    );
    assert.equal(
      sign,
      install + 1,
      `${file}: the signing step follows the install`,
    );
    assert.equal(
      sign,
      names.length - 1,
      `${file}: the signing step is the job's last`,
    );
    const [, installStep] = steps[install];
    // The installer checks cosign 3.1.5 against the SHA-256 the action holds;
    // a Renovate bump of the action that moves its default does not move the
    // flags below without this row.
    assert.match(
      installStep,
      /^ {8}uses: sigstore\/cosign-installer@881c63bd87e38389154debd8331404ce7ca8a3ab # v4\.1\.4$/m,
      file,
    );
    assert.match(installStep, /^ {10}cosign-release: v3\.1\.5$/m, file);
    const [, signStep] = steps[sign];
    assert.doesNotMatch(signStep, /^ {8}if:/m, `${file}: every run signs`);
    // cosign 3 writes a Sigstore bundle as an OCI 1.1 referrer unless both
    // flags are off (a signing config requires the bundle); the legacy
    // `sha256-<digest>.sig` tag is what cosign 2 and 3 verify alike.
    const signs = [...signStep.matchAll(/cosign sign (.*?) "\$ref"/g)].map(
      ([, flags]) => flags,
    );
    assert.deepEqual(
      signs,
      ['--yes --new-bundle-format=false --use-signing-config=false'],
      file,
    );
    // Keyless: no key, and the identity is this workflow at the tag.
    assert.doesNotMatch(
      signStep,
      /--key\b|COSIGN_PRIVATE_KEY|COSIGN_PASSWORD/,
      file,
    );
    assert.match(
      signStep,
      new RegExp(
        `^ {10}IDENTITY: https://github\\.com/\\$\\{\\{ github\\.repository \\}\\}/\\.github/workflows/${file.replace('.', '\\.')}@\\$\\{\\{ github\\.ref \\}\\}$`,
        'm',
      ),
      file,
    );
    assert.match(
      signStep,
      /^ {10}ISSUER: https:\/\/token\.actions\.githubusercontent\.com$/m,
      file,
    );
    // GHCR and Docker Hub, by digest, never Aliyun.
    assert.match(
      signStep,
      /^ {10}for repository in ghcr\.io\/ahoo-wang docker\.io\/ahoowang; do$/m,
      file,
    );
    assert.ok(
      signStep.includes(`ref="\${repository}/${name}@\${DIGEST}"`),
      `${file}: signs ${name} by digest`,
    );
    assert.doesNotMatch(signStep, /aliyuncs/, file);
    // What verifies already is not signed again; what is signed is verified.
    assert.match(signStep, /if verify "\$ref" 2> \/dev\/null; then/, file);
    assert.match(signStep, /^ {12}verify "\$ref"$/m, file);
    // verify decides whether a registry is signed at all: it checks this
    // workflow's exact identity and issuer, on the reference given, and its
    // failure is never swallowed.
    assert.match(
      signStep,
      /^ {10}verify\(\) \{\n {12}cosign verify --certificate-identity "\$IDENTITY" --certificate-oidc-issuer "\$ISSUER" "\$1" > \/dev\/null\n {10}\}$/m,
      file,
    );
    assert.equal((signStep.match(/cosign verify /g) ?? []).length, 1, file);
    assert.doesNotMatch(
      signStep,
      /-regexp|insecure|--ignore-|\|\|\s*(?:true|:)/,
      file,
    );
    // Each registry's worst case, a verify, three attempts of 2 minutes with
    // two sleeps and a last verify, fits the step for both registries.
    assert.match(signStep, /timeout --kill-after=5s 2m cosign sign /, file);
    assert.ok(
      Number(/^ {8}timeout-minutes: (\d+)$/m.exec(signStep)?.[1]) >= 2 * 6.5,
      `${file}: the signing step's timeout`,
    );
  }
  // The digest signed is the one built or pushed, else the one GHCR holds.
  const image = namedSteps(
    workflowJobs('image-deploy.yml')['image-deploy'].steps,
  );
  assert.match(
    image.find(([step]) => step === 'Sign on GHCR and Docker Hub')[1],
    /^ {10}DIGEST: \$\{\{ steps\.build\.outputs\.digest \|\| steps\.registries\.outputs\.source \}\}$/m,
  );
  const chart = namedSteps(
    workflowJobs('chart-deploy.yml')['chart-deploy'].steps,
  );
  assert.match(
    chart.find(([step]) => step === 'Sign on GHCR and Docker Hub')[1],
    /^ {10}DIGEST: \$\{\{ steps\.ghcr\.outputs\.digest \|\| steps\.registries\.outputs\.source \}\}$/m,
  );
});

test("the release notes end with the signatures' section, read from GHCR by a job that holds no secret", () => {
  const notes = jobs['release-notes'];
  const steps = namedSteps(notes.steps);
  const names = steps.map(([step]) => step);
  const section = names.indexOf("The signatures' section");
  const create = names.indexOf('Create or mark the GitHub release');
  assert.ok(
    section >= 0 && section < create,
    'the section is read before the release is made',
  );
  assert.match(
    steps[section][1],
    /node \.github\/scripts\/release-signatures\.mjs --version "\$\{TAG#v\}" > "\$RUNNER_TEMP\/signatures\.md"/,
  );
  const [, createStep] = steps[create];
  // A new release gets it after the template; a release made by hand gets it
  // once, when its notes do not hold the section's heading yet.
  assert.match(
    createStep,
    /\{ echo; cat "\$signatures"; \} >> "\$RUNNER_TEMP\/notes\.md"/,
  );
  // The heading is the section's own first line, and a body saved in the
  // web editor (CR LF) is compared without its CRs, outside a pipe that
  // pipefail could fail.
  assert.match(createStep, /^ {10}heading=\$\(head -n 1 "\$signatures"\)$/m);
  assert.match(
    createStep,
    /gh release view "\$TAG" --json body --jq \.body \| tr -d '\\r' > "\$RUNNER_TEMP\/body\.md"\n {12}if grep -qxF "\$heading" "\$RUNNER_TEMP\/body\.md"; then/,
  );
  assert.match(createStep, /--notes-file "\$RUNNER_TEMP\/notes\.md"\n {12}fi/);
  assert.doesNotMatch(notes.body, /secrets\.|id-token/);
  assert.equal(permissionsOf(notes.body, 4)?.trim(), 'contents: write');
});

test("one push of a tag's images, and of its chart, at a time, each in a group of its own", () => {
  // github.workflow is the caller's in a called workflow, so a group named
  // after it would put the images and the chart in one group.
  for (const [file, group] of [
    ['image-deploy.yml', 'image-deploy'],
    ['chart-deploy.yml', 'chart-deploy'],
  ]) {
    const text = readFileSync(join(ROOT, '.github/workflows', file), 'utf8');
    assert.match(
      text,
      new RegExp(
        `^concurrency:\\n {2}group: ${group}-\\$\\{\\{ github\\.ref \\}\\}\\n {2}cancel-in-progress: false$`,
        'm',
      ),
      file,
    );
  }
});

/** Every workflow of the repository. */
const WORKFLOWS = readdirSync(join(ROOT, '.github/workflows'))
  .filter(file => /\.ya?ml$/.test(file))
  .sort();

/** A job given every secret of the repository: `secrets: inherit`, quoted or not. */
const INHERIT =
  /^[ \t]*secrets:[ \t]*(?:(?:#.*)?\n[ \t]*)*(['"]?)inherit\1[ \t]*(?:#.*)?$/m;

/**
 * Whether a job of `text`'s workflow holds what a release publishes with: a
 * deploy secret (`secrets.X` or `secrets['X']`), the inherited secrets, npm's
 * environment (as a name or a block), or a token that can write packages
 * (its own permissions, else the workflow's; `write-all` included).
 */
function publishes(text, body) {
  if (
    /secrets(?:\.|\[\s*['"])(?:DOCKERHUB_|ALIYUN_CR_|SIGNING_|SONATYPE_)/.test(
      body,
    ) ||
    INHERIT.test(body)
  )
    return true;
  if (
    /^ {4}environment:\s*(?:['"]?(?:npm-publish|release)|\n {6}name:\s*['"]?(?:npm-publish|release))/m.test(
      body,
    )
  )
    return true;
  const permissions = permissionsOf(body, 4) ?? permissionsOf(text, 0) ?? '';
  return /packages:\s*write|write-all/.test(permissions);
}

test('what a release publishes is admitted once: only package-deploy.yml starts it, after admission', () => {
  const text = file =>
    readFileSync(join(ROOT, '.github/workflows', file), 'utf8');
  const publishing = WORKFLOWS.filter(file =>
    Object.values(workflowJobs(file)).some(({ body }) =>
      publishes(text(file), body),
    ),
  );
  assert.deepEqual(publishing, [
    'chart-deploy.yml',
    'image-deploy.yml',
    'package-deploy.yml',
  ]);
  const called = publishing.filter(file => file !== 'package-deploy.yml');
  for (const file of called) {
    // No trigger of its own: no dispatch, no tag, no schedule.
    assert.deepEqual(triggersOf(file), ['workflow_call'], file);
    // package-deploy.yml calls it, and no other workflow does.
    // Any `uses:` that names it: local, quoted, `owner/repo/…@ref`, or with
    // a comment.
    for (const caller of WORKFLOWS)
      assert.equal(
        new RegExp(
          `^[ \\t-]*uses:[^\\n]*\\.github/workflows/${file.replace('.', '\\.')}\\b`,
          'm',
        ).test(text(caller)),
        caller === 'package-deploy.yml',
        `${caller} calls ${file}`,
      );
  }
  // In package-deploy.yml, every job that publishes, or calls a workflow
  // that does, waits for admission.
  for (const [name, { body }] of Object.entries(jobs))
    if (publishes(deploy, body) || /^ {4}uses:/m.test(body))
      assert.ok(
        upstream(name).has('admission'),
        `${name} does not wait for admission`,
      );
});

test('every secret a job reads is named and pinned per job, and a release publishing secret is read in the release environment', () => {
  const text = file =>
    readFileSync(join(ROOT, '.github/workflows', file), 'utf8');
  const RELEASE_SECRET = /^(?:DOCKERHUB_|ALIYUN_CR_|SIGNING_|SONATYPE_)/;
  const RELEASE_ENV =
    /^ {4}environment:\s*(?:['"]?release['"]?(?:\s*#.*)?|\n {6}name:\s*['"]?release['"]?(?:\s*#.*)?)$/m;
  // What may follow `secrets` to read one secret by its name: the only forms
  // readSecrets reads, so WHOLE_SECRETS refuses every other one.
  const NAME = String.raw`(?:\.([A-Za-z_]\w*)|\[\s*'([A-Za-z_]\w*)'\s*\]|\[\s*"([A-Za-z_]\w*)"\s*\])`;
  const NAMED_SECRET = new RegExp(`secrets${NAME}`, 'i');
  // Any other use of the word but the key `secrets:`: the whole context
  // (`toJSON(secrets)`, `secrets.*`), a computed name, or a spelling
  // readSecrets would miss (`secrets .X`). Prose counts too (a step's name, an
  // echo), since a text search cannot tell it from an expression: reword it.
  const WHOLE_SECRETS = new RegExp(
    String.raw`\bsecrets\b(?!${NAME}|:(?:\s|$))`,
    'i',
  );
  /** The secrets `body` reads by name, but the GITHUB_TOKEN every job has. */
  const readSecrets = body =>
    [
      ...new Set(
        [...body.matchAll(new RegExp(NAMED_SECRET, 'gi'))].map(
          ([, dotted, single, double]) =>
            (dotted ?? single ?? double).toUpperCase(),
        ),
      ),
    ]
      .filter(name => name !== 'GITHUB_TOKEN')
      .sort();
  for (const form of [
    '${{ secrets }}',
    '${{ toJSON(secrets) }}',
    '${{ toJSON( SECRETS ) }}',
    '${{ toJSON(secrets.*) }}',
    "${{ join(secrets.*, ',') }}",
    '${{ secrets[inputs.x] }}',
    "${{ secrets[format('{0}', inputs.x)] }}",
    "${{ secrets['SIGNING_KEYID' || inputs.x] }}",
    "${{ secrets[''] }}",
    '${{ secrets .SIGNING_KEYID }}',
    '${{ secrets. SIGNING_KEYID }}',
    "${{ secrets ['SIGNING_KEYID'] }}",
    '${{ secrets ["SIGNING_KEYID"] }}',
    // Keys INHERIT does not read.
    '    secrets : inherit',
    '    "secrets": inherit',
  ])
    assert.match(form, WHOLE_SECRETS, form);
  for (const form of [
    '${{ secrets.SIGNING_KEYID }}',
    '${{ SECRETS.signing_keyid }}',
    "${{ secrets['SIGNING_KEYID'] }}",
    "${{ secrets[ 'SIGNING_KEYID' ] }}",
    '${{ secrets["SIGNING_KEYID"] }}',
  ]) {
    assert.doesNotMatch(form, WHOLE_SECRETS, form);
    assert.deepEqual(readSecrets(form), ['SIGNING_KEYID'], form);
  }
  for (const form of ['    secrets: inherit', '    secrets:\n      inherit'])
    assert.doesNotMatch(form, WHOLE_SECRETS, form);

  // Only package-deploy.yml's two v*-tag release callers may use `secrets: inherit`,
  // because GitHub Actions requires it for called workflow jobs to resolve `environment: release`
  // secrets (#8453). Every other workflow and job forbids `secrets: inherit`.
  const INHERIT_ALLOWED = new Set([
    'package-deploy.yml:images',
    'package-deploy.yml:chart',
  ]);
  for (const form of [
    'secrets: inherit',
    "secrets: 'inherit'",
    'secrets: "inherit"',
    '    secrets: inherit # all of them',
    '    secrets:\n      inherit',
    '    secrets:\n\n      inherit',
    '    secrets: # all\n      # of them\n      inherit',
  ])
    assert.match(form, INHERIT, form);
  for (const form of [
    '    secrets: # not inherit\n      A: ${{ secrets.A }}',
    '    secrets:\n      inherit: ${{ secrets.A }}',
    '    secrets: \'inherit"',
  ])
    assert.doesNotMatch(form, INHERIT, form);

  /** Drops only comment lines that contain no GitHub expression (`${{`). */
  const stripPlainComments = source =>
    source.replace(/^[ \t]*#(?!.*\$\{\{).*\n?/gm, '');
  const countNamedSecrets = source =>
    [...source.matchAll(new RegExp(NAMED_SECRET, 'gi'))].length;
  /** YAML alias on `env:` or `secrets:` could smuggle secrets without naming `secrets`. */
  const SECRET_ALIAS = /\b(?:env|secrets)[ \t]*:[ \t]*\*/i;
  /** Any job-level `secrets:` mapping key (including block scalars like `secrets: >-`). */
  const JOB_SECRETS_KEY = /^ {4}secrets:/m;

  /** Checks how one job reads secrets, and returns the names it reads. */
  const checkedReads = (id, body) => {
    const cleanBody = stripPlainComments(body);
    assert.doesNotMatch(
      cleanBody,
      WHOLE_SECRETS,
      `${id} must read each secret by its name`,
    );
    assert.doesNotMatch(
      cleanBody,
      SECRET_ALIAS,
      `${id} must not use a YAML alias for env: or secrets:`,
    );
    if (JOB_SECRETS_KEY.test(cleanBody) || INHERIT.test(body))
      assert.ok(
        INHERIT_ALLOWED.has(id),
        `${id} declares job-level secrets: outside the allowlist`,
      );
    const names = readSecrets(cleanBody);
    if (names.some(name => RELEASE_SECRET.test(name)))
      assert.match(
        body,
        RELEASE_ENV,
        `${id} reads a release secret outside environment: release`,
      );
    return names;
  };
  /** Checks one workflow file fail-closed against its parsed jobs, and returns its job reads. */
  const checkWorkflowSecrets = (file, raw, parsedJobs) => {
    const cleanRaw = stripPlainComments(raw);
    assert.doesNotMatch(
      cleanRaw,
      WHOLE_SECRETS,
      `${file} must read each secret by its name`,
    );
    assert.doesNotMatch(
      cleanRaw,
      SECRET_ALIAS,
      `${file} must not use a YAML alias for env: or secrets:`,
    );
    const jobsIndex = raw.indexOf('\njobs:\n');
    const header = jobsIndex >= 0 ? raw.slice(0, jobsIndex) : raw;
    const cleanHeader = stripPlainComments(header);
    for (const read of [WHOLE_SECRETS, NAMED_SECRET])
      assert.doesNotMatch(
        cleanHeader,
        read,
        `${file} must not reference secrets before jobs:`,
      );
    let parsedCount = 0;
    const reads = {};
    for (const [name, { body }] of Object.entries(parsedJobs)) {
      const id = `${file}:${name}`;
      parsedCount += countNamedSecrets(stripPlainComments(body));
      const names = checkedReads(id, body);
      if (names.length > 0) reads[id] = names;
    }
    assert.equal(
      parsedCount,
      countNamedSecrets(cleanRaw),
      `${file} contains a secret read outside its parsed job bodies`,
    );
    const allowedSecretKeys = Object.keys(parsedJobs).filter(name =>
      INHERIT_ALLOWED.has(`${file}:${name}`),
    ).length;
    assert.equal(
      [...cleanRaw.matchAll(/^[ \t]*secrets:/gm)].length,
      allowedSecretKeys,
      `${file} contains an unexpected secrets: mapping key`,
    );
    return reads;
  };

  const secretReadsByJob = {};
  const parsedByFile = {};
  for (const file of WORKFLOWS) {
    parsedByFile[file] = workflowJobs(file);
    Object.assign(
      secretReadsByJob,
      checkWorkflowSecrets(file, text(file), parsedByFile[file]),
    );
  }
  // Every job of the repository that reads a secret, a release's or not:
  // `secrets: inherit` offers all of them to every job of image-deploy.yml and
  // chart-deploy.yml, the anonymous read-backs included.
  const SECRET_READS = {
    'chart-deploy.yml:chart-deploy': ['DOCKERHUB_TOKEN', 'DOCKERHUB_USERNAME'],
    'gitee-sync.yml:build': ['SSH_PRIVATE_KEY'],
    'image-deploy.yml:image-deploy': [
      'ALIYUN_CR_TOKEN',
      'ALIYUN_CR_USERNAME',
      'DOCKERHUB_TOKEN',
      'DOCKERHUB_USERNAME',
    ],
    'package-deploy.yml:central-deploy': [
      'SONATYPE_PASSWORD',
      'SONATYPE_USERNAME',
    ],
    'package-deploy.yml:preflight': [
      'SIGNING_KEYID',
      'SIGNING_PASSWORD',
      'SIGNING_SECRETKEY',
    ],
    'renovate.yml:renovate': ['RENOVATE_TOKEN'],
  };
  assert.deepEqual(secretReadsByJob, SECRET_READS);

  // Planted-bypass proofs: each form must either fail checkWorkflowSecrets or
  // diverge from SECRET_READS instead of passing silently.
  const imageRaw = text('image-deploy.yml');
  const imageJobs = parsedByFile['image-deploy.yml'];
  assert.ok(imageJobs['image-check'], 'no job image-deploy.yml:image-check');
  const extraJobRead = checkedReads(
    'image-deploy.yml:image-check',
    `${imageJobs['image-check'].body}    env:\n      TOKEN: \${{ secrets.RENOVATE_TOKEN }}\n`,
  );
  assert.deepEqual(extraJobRead, ['RENOVATE_TOKEN']);
  for (const [label, mutatedRaw] of [
    [
      'expression on a # line inside run: |',
      `${imageRaw}          # \${{ secrets.RENOVATE_TOKEN }}\n`,
    ],
    [
      'top-level env: placed after jobs:',
      `${imageRaw}\nenv:\n  TOKEN: \${{ secrets.RENOVATE_TOKEN }}\n`,
    ],
    [
      'quoted job id outside workflowJobs()',
      `${imageRaw}\n  "image-audit":\n    runs-on: ubuntu-latest\n    env:\n      TOKEN: \${{ secrets.RENOVATE_TOKEN }}\n`,
    ],
    [
      'secret on final line with no trailing newline',
      `${imageRaw.trimEnd()}\n      TOKEN: \${{ secrets.RENOVATE_TOKEN }}`,
    ],
    [
      'YAML alias on env:',
      `${imageRaw}\n  image-check-alias:\n    env: *creds\n`,
    ],
  ])
    assert.throws(
      () => checkWorkflowSecrets('image-deploy.yml', mutatedRaw, imageJobs),
      assert.AssertionError,
      `planted bypass must fail: ${label}`,
    );
  for (const [label, mutatedBody] of [
    [
      'folded block-scalar secrets: inherit',
      '    uses: org/repo/.github/workflows/x.yml@main\n    secrets: >-\n      inherit\n',
    ],
    [
      'anchored secrets: &all inherit',
      '    uses: org/repo/.github/workflows/x.yml@main\n    secrets: &all inherit\n',
    ],
    [
      'aliased secrets: *all',
      '    uses: org/repo/.github/workflows/x.yml@main\n    secrets: *all\n',
    ],
  ])
    assert.throws(
      () => checkedReads('other.yml:caller', mutatedBody),
      assert.AssertionError,
      `planted job-level secrets: must fail: ${label}`,
    );

  // Called release workflows take no workflow_call.secrets declarations: their push jobs
  // read their pinned credentials directly from `environment: release` via `secrets: inherit`.
  const called = WORKFLOWS.filter(file =>
    triggersOf(file).includes('workflow_call'),
  );
  assert.deepEqual(called, ['chart-deploy.yml', 'image-deploy.yml']);
  for (const file of called) {
    const on = /^on:\n((?:(?: .*)?\n)+)/m.exec(text(file))?.[1] ?? '';
    assert.doesNotMatch(
      on,
      /^ {4}secrets:/m,
      `${file} must not declare workflow_call.secrets`,
    );
    const callers = Object.entries(jobs).filter(([, job]) =>
      new RegExp(
        `^ {4}uses: \\./\\.github/workflows/${file.replace('.', '\\.')}$`,
        'm',
      ).test(job.body),
    );
    assert.ok(callers.length > 0, `package-deploy.yml calls ${file}`);
    for (const [caller, { body }] of callers) {
      assert.match(
        body,
        INHERIT,
        `${caller} must pass secrets: inherit so ${file} resolves environment: release`,
      );
    }
  }
});

test('every Helm a workflow installs is checked against its published SHA-256, and none is installed without one', () => {
  let steps = 0;
  for (const file of WORKFLOWS) {
    const lines = readFileSync(
      join(ROOT, '.github/workflows', file),
      'utf8',
    ).split('\n');
    lines.forEach((line, index) => {
      if (!/setup-helm/i.test(line.replace(/#.*/, ''))) return;
      // One spelling is read; any other use of the action fails here instead of passing unread.
      const key = line.search(
        /(?<=^ *(?:- )?)uses: azure\/setup-helm@[0-9a-f]{40}(?: #.*)?$/,
      );
      assert.ok(
        key >= 0,
        `${file}:${index + 1}: an azure/setup-helm step this row cannot read`,
      );
      steps += 1;
      // The step's other keys: the lines after it indented at least as far; its inputs: those under its `with:`.
      const step = [];
      for (const next of lines.slice(index + 1)) {
        if (next.trim() && next.search(/\S/) < key) break;
        step.push(next);
      }
      const at = step.findIndex(next => next === `${' '.repeat(key)}with:`);
      const inputs = [];
      for (const next of at < 0 ? [] : step.slice(at + 1)) {
        if (next.trim() && next.search(/\S/) <= key) break;
        inputs.push(next);
      }
      assert.ok(
        inputs.includes(`${' '.repeat(key + 2)}checksum-policy: required`),
        `${file}:${index + 1}: azure/setup-helm without checksum-policy: required`,
      );
    });
  }
  assert.ok(steps >= 4, `${steps} Helm installs found`);
});
