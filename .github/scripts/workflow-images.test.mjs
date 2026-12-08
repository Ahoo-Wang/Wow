/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';
import { canWrite, workflowJobs } from './test-support/workflow-jobs.mjs';

// Every container image a workflow job pulls is named by digest, and Renovate
// keeps each digest current (#8474): the workflows' services and containers,
// the images the actions run (setup-qemu's binfmt, setup-buildx's BuildKit,
// Renovate's own), and the images of the manifests, compose files and scripts
// the workflows apply and run. A tag alone is whatever its owner last pushed.

/** The tracked files that can name an image a workflow pulls. */
const FILES = execFileSync('git', ['ls-files', '.github', 'test', 'deploy'], {
  cwd: ROOT,
  encoding: 'utf8',
})
  .split('\n')
  .filter(file => /\.(ya?ml|sh|env)$/.test(file))
  // Logs and reports a run left, not what a run pulls.
  .filter(file => !file.startsWith('test/benchmarks/results/'))
  .sort();

/**
 * An image reference: an optional registry and path, a name, a tag, and an
 * optional digest (a digest without a tag is caught too). A reference to an
 * image the run builds itself (its tag `local` or `ci`, or a placeholder a
 * script fills) is on no registry.
 */
const REFERENCE =
  /^(?<name>(?:[a-z0-9][a-z0-9.-]*(?::\d+)?\/)?[a-z0-9][a-z0-9._-]*(?:\/[a-z0-9][a-z0-9._-]*)*)(?::(?<tag>[A-Za-z0-9_][A-Za-z0-9_.-]*))?(?<digest>@sha256:[0-9a-f]{64})?$/;

/**
 * A tag that names a version, at least major.minor, with an optional prefix
 * (`qemu-v10.2.3`, `v0.35.1`) and variant (`17.12-alpine`): never `latest`, a
 * major alone (`17-alpine`) or a channel (`buildx-stable-1`), which move.
 */
const VERSION = /^(?:[a-z]+-)?v?\d+\.\d+(?:\.\d+)*(?:-[a-z0-9.]+)?$/;
const BUILT = /^(?:local|ci|baseline|DRILL_[A-Z_]+)$/;

/** Where a line names an image: a key `image:`, an `image=` option, or a variable `…IMAGE=`. */
const IMAGE_SITES = [
  /^\s*-?\s*image:\s*["']?(?<ref>[^\s"'#]+)/,
  /(?:^|\s)(?:driver-opts:\s*)?image=(?<ref>[^\s"',]+)/,
  /^\s*(?:export\s+)?[A-Z_]*IMAGE=["']?(?<ref>[^\s"'$]+)/,
  /^\s*renovate-image:\s*["']?(?<ref>[^\s"'#]+)/,
];

/** The image a `docker run`, `docker pull` or `docker create` names inline, its continuation lines joined. */
const DOCKER_COMMAND = /\bdocker\s+(?:run|pull|create)\b/;
const INLINE_REFERENCE =
  /(?:^|\s)(?<ref>(?:[a-z0-9][a-z0-9.-]*\/)*[a-z][a-z0-9._-]*:[A-Za-z0-9_][A-Za-z0-9_.-]*(?:@sha256:[0-9a-f]{64})?)(?=\s|$|')/g;

/** Each logical line of a file (shell continuation lines joined), with its first line's number. */
function logicalLines(text) {
  const lines = [];
  let pending = null;
  text.split('\n').forEach((line, index) => {
    const joined = pending ? `${pending.text} ${line.trim()}` : line;
    const start = pending ? pending.start : index + 1;
    if (/\\\s*$/.test(line)) {
      pending = { text: joined.replace(/\\\s*$/, ''), start };
    } else {
      pending = null;
      lines.push({ text: joined, number: start });
    }
  });
  return lines;
}

/** Every image reference of a file a registry holds: [{ref, name, tag, digest, line, marked}]. */
function referencesOf(file) {
  const raw = readFileSync(`${ROOT}/${file}`, 'utf8').split('\n');
  const references = [];
  for (const { text, number } of logicalLines(raw.join('\n'))) {
    if (/^\s*#/.test(text) || text.includes('{{') || text.includes('${{')) {
      continue;
    }
    const found = new Set();
    for (const site of IMAGE_SITES) {
      const ref = text.match(site)?.groups.ref;
      if (ref) found.add(ref);
    }
    if (file.endsWith('.sh') && DOCKER_COMMAND.test(text)) {
      for (const match of text.matchAll(INLINE_REFERENCE)) {
        found.add(match.groups.ref);
      }
    }
    for (const ref of found) {
      const parts = ref.match(REFERENCE)?.groups;
      if (
        !parts ||
        (!parts.tag && !parts.digest) ||
        BUILT.test(parts.tag ?? '')
      ) {
        continue;
      }
      references.push({
        ref,
        ...parts,
        line: number,
        marked: /^\s*# renovate: datasource=docker\s*$/.test(
          raw[number - 2] ?? '',
        ),
      });
    }
  }
  return references;
}

const RENOVATE = JSON.parse(readFileSync(`${ROOT}/renovate.json`, 'utf8'));

/** A Renovate `managerFilePatterns` entry (`/regex/`) as a RegExp. */
function patternOf(entry) {
  const match = /^\/(.*)\/([a-z]*)$/.exec(entry);
  assert.ok(match, `renovate.json: ${entry} is not a /regex/ file pattern`);
  return new RegExp(match[1], match[2]);
}

/** Whether renovate.json's ignorePaths leave the file to Renovate (each a `**\/<dir>/**` glob). */
function notIgnored(file) {
  return (RENOVATE.ignorePaths ?? []).every(glob => {
    const dir = /^\*\*\/(.+)\/\*\*$/.exec(glob)?.[1];
    assert.ok(
      dir,
      `renovate.json: ignorePaths entry ${glob} is not of the form **/<dir>/**`,
    );
    return !`/${file}`.includes(`/${dir}/`);
  });
}

const DOCKER_COMPOSE = /(^|\/)(?:docker-)?compose[^/]*\.ya?ml$/;
const KUBERNETES = (RENOVATE.kubernetes?.managerFilePatterns ?? []).map(
  patternOf,
);
const MARKED = RENOVATE.customManagers
  .filter(manager =>
    manager.matchStrings.some(s =>
      s.startsWith('# renovate: datasource=docker'),
    ),
  )
  .flatMap(manager => manager.managerFilePatterns.map(patternOf));

/** The Renovate manager that keeps a reference's digest current, or why none does. */
function managerOf(file, reference) {
  if (!notIgnored(file)) return null;
  const workflow = file.startsWith('.github/workflows/');
  if (reference.marked) {
    return MARKED.some(pattern => pattern.test(file)) ? 'custom.regex' : null;
  }
  if (workflow) {
    // github-actions reads jobs' services and containers, and renovatebot/github-action's renovate-image; nothing else.
    return githubActionsReads(file, reference.line) ? 'github-actions' : null;
  }
  if (DOCKER_COMPOSE.test(file)) return 'docker-compose';
  const text = readFileSync(`${ROOT}/${file}`, 'utf8');
  if (
    /^apiVersion:/m.test(text) &&
    /^kind:/m.test(text) &&
    KUBERNETES.some(pattern => pattern.test(file))
  ) {
    return 'kubernetes';
  }
  return null;
}

/** Whether a workflow's line is in a job's `services:` or `container:`, or is renovatebot/github-action's `renovate-image:`. */
function githubActionsReads(file, number) {
  const lines = readFileSync(`${ROOT}/${file}`, 'utf8').split('\n');
  const line = lines[number - 1];
  if (/^\s*(?:renovate-image|container):/.test(line)) return true;
  let indent = line.search(/\S/);
  for (let index = number - 2; index >= 0 && indent > 0; index--) {
    const text = lines[index];
    if (!text.trim() || /^\s*#/.test(text) || text.search(/\S/) >= indent)
      continue;
    indent = text.search(/\S/);
    if (/^\s*(?:services|container):\s*$/.test(text)) return true;
  }
  return false;
}

const REFERENCES = FILES.flatMap(file =>
  referencesOf(file).map(reference => ({ file, ...reference })),
);

test('the scan finds the images it holds to the rule', () => {
  const where = new Set(REFERENCES.map(({ file }) => file));
  for (const file of [
    '.github/workflows/ci.yml',
    '.github/workflows/image-deploy.yml',
    '.github/workflows/renovate.yml',
    '.github/ga-e2e/backends/postgres.yaml',
    'deploy/mongodb/statefulset.yaml',
    'test/benchmarks/harness/compose.yml',
    'test/benchmarks/harness/lease-storm/lease-storm.sh',
    'test/mongo-cluster/cluster.sh',
  ]) {
    assert.ok(
      where.has(file),
      `${file}: no image reference found; the scan no longer reads it`,
    );
  }
});

test('every image a workflow job pulls is named by digest', () => {
  const tagOnly = REFERENCES.filter(({ digest }) => !digest).map(
    ({ file, line, ref }) => `${file}:${line}: ${ref}`,
  );
  assert.deepEqual(
    tagOnly,
    [],
    'name each image by its digest too, <name>:<tag>@sha256:<digest> (the index digest `docker buildx imagetools inspect <name>:<tag>` prints)',
  );
});

test('every image keeps its tag, a version, beside its digest', () => {
  const misnamed = REFERENCES.filter(({ tag }) => !VERSION.test(tag ?? '')).map(
    ({ file, line, ref }) => `${file}:${line}: ${ref}`,
  );
  assert.deepEqual(
    misnamed,
    [],
    'name the version the digest is of, <name>:<version>@sha256:<digest>: a bare digest says nothing a reader or Renovate can follow, and a moving tag (latest, a major alone, a channel) says nothing about the bytes',
  );
});

test('every pinned image has a Renovate manager that keeps its digest current', () => {
  const unmanaged = REFERENCES.filter(
    reference => !managerOf(reference.file, reference),
  ).map(({ file, line, ref }) => `${file}:${line}: ${ref}`);
  assert.deepEqual(
    unmanaged,
    [],
    "put `# renovate: datasource=docker` on the line before it (a workflow's action input or a script's variable), or add its manifest's path to renovate.json's kubernetes.managerFilePatterns, outside its ignorePaths",
  );
});

test("the actions that run an image name it: setup-qemu's binfmt, setup-buildx's BuildKit and Renovate's", () => {
  const steps = {
    'docker/setup-qemu-action': /^\s*image:/,
    'docker/setup-buildx-action': /^\s*driver-opts:\s*image=/,
    'renovatebot/github-action': /^\s*renovate-image:/,
  };
  const missing = [];
  for (const file of FILES.filter(file =>
    file.startsWith('.github/workflows/'),
  )) {
    const lines = readFileSync(`${ROOT}/${file}`, 'utf8').split('\n');
    lines.forEach((line, index) => {
      const action = /^\s*(?:-\s+)?uses:\s*([^@\s]+)@/.exec(line)?.[1];
      if (!steps[action]) return;
      // The step: from its `- ` (this line, or the nearest one above it less indented) to the next line as little indented.
      let start = index;
      while (start > 0 && !/^\s*-\s/.test(lines[start])) start--;
      const dash = lines[start].search(/\S/);
      const step = [];
      for (let next = start + 1; next < lines.length; next++) {
        const text = lines[next];
        if (text.trim() && text.search(/\S/) <= dash && !/^\s*#/.test(text))
          break;
        step.push(text);
      }
      if (!step.some(text => steps[action].test(text))) {
        missing.push(
          `${file}:${index + 1}: ${action} runs its default, floating image`,
        );
      }
    });
  }
  assert.deepEqual(missing, []);
});

test('Renovate moves the service images by digest only, the tooling images by version, in one weekly group', () => {
  const rules = RENOVATE.packageRules;
  const pin = rules.findIndex(rule => rule.pinDigests === true);
  const digestOnly = rules.findIndex(
    rule =>
      rule.enabled === false &&
      rule.matchDatasources?.includes('docker') &&
      ['major', 'minor', 'patch'].every(type =>
        rule.matchUpdateTypes?.includes(type),
      ) &&
      !rule.matchPackageNames,
  );
  const tooling = rules.findIndex(
    rule =>
      rule.enabled === true &&
      rule.matchPackageNames?.includes('docker.io/tonistiigi/binfmt'),
  );
  const testOnly = rules.findIndex(
    rule =>
      rule.enabled === true &&
      rule.matchFileNames?.includes('test/**') &&
      rule.matchDatasources?.includes('docker'),
  );
  const npmGroup = rules.find(rule => rule.groupName === 'npm non-major');
  assert.ok(pin >= 0, 'a packageRule pins the digests of the docker images');
  // One pull request a week for every image the rule covers, on the npm group's day; the Dockerfiles stay with the
  // dockerfile manager as before.
  assert.equal(rules[pin].groupName, 'container images');
  assert.deepEqual(rules[pin].schedule, npmGroup.schedule);
  assert.ok(!rules[pin].matchManagers.includes('dockerfile'));
  assert.ok(!rules[testOnly]?.matchManagers?.includes('dockerfile'));
  assert.ok(
    digestOnly >= 0,
    "a packageRule keeps the service images' tags, moving their digest only",
  );
  assert.deepEqual(rules[tooling]?.matchPackageNames, [
    'docker.io/tonistiigi/binfmt',
    'moby/buildkit',
    'ghcr.io/renovatebot/renovate',
  ]);
  assert.equal(
    rules[tooling].groupName,
    undefined,
    'the tooling images stay in the one group',
  );
  // A later rule wins: test/'s re-enabling comes before the digest-only rule, which comes before the tooling one.
  assert.ok(
    pin < testOnly && testOnly < digestOnly && digestOnly < tooling,
    'the rules are in the order that makes each hold',
  );
});

/** The binfmt and BuildKit references a job's steps name (comment lines left out, as workflowJobs reads a job). */
function platformImages(body) {
  return {
    binfmt: /^\s*image:\s*(\S+)$/m.exec(
      body.split(/uses: docker\/setup-qemu-action@/)[1] ?? '',
    )?.[1],
    buildkit: /^\s*driver-opts:\s*image=(\S+)$/m.exec(
      body.split(/uses: docker\/setup-buildx-action@/)[1] ?? '',
    )?.[1],
  };
}

test("ci.yml's image-platforms job proves the images image-deploy.yml's push job runs, with no secret and no write", () => {
  const proof = workflowJobs('ci.yml')['image-platforms'];
  const push = workflowJobs('image-deploy.yml')['image-deploy'];
  assert.ok(proof, 'ci.yml has no image-platforms job');
  const proved = platformImages(proof.body);
  assert.ok(proved.binfmt && proved.buildkit, 'the proof sets up both images');
  assert.deepEqual(
    proved,
    platformImages(push.body),
    'the proof builds with the very references the push job names: move them together',
  );
  assert.ok(!canWrite(proof.body), 'the proof holds no secret and no write');
  assert.match(proof.body, /--platform linux\/amd64,linux\/arm64/);
  assert.doesNotMatch(proof.body, /--push|type=registry|docker\/login-action/);
});
