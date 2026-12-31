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
import { scopes } from './ci-scope.mjs';
import { canWrite, workflowJobs } from './test-support/workflow-jobs.mjs';

// Every container image a workflow job pulls is named by digest, and Renovate
// keeps each digest current (#8474): the workflows' services and containers,
// the images the actions run (setup-qemu's binfmt, setup-buildx's BuildKit,
// Renovate's own), and the images of the manifests, compose files and scripts
// the workflows apply and run. A tag alone is whatever its owner last pushed.

/** The tracked files that can name an image a workflow pulls: its manifests, compose files, scripts and Dockerfiles. */
const TRACKED = execFileSync('git', ['ls-files'], {
  cwd: ROOT,
  encoding: 'utf8',
})
  .split('\n')
  // Logs and reports a run left, not what a run pulls.
  .filter(file => file && !file.startsWith('test/benchmarks/results/'));
const DOCKERFILE = /(^|\/)(?:[Dd]ocker|[Cc]ontainer)file[^/]*$/;
const FILES = TRACKED.filter(
  file =>
    DOCKERFILE.test(file) ||
    /^\.github\/gcp-ci\/.*\.tf$/.test(file) ||
    // GitHub's own configuration at .github/'s top and its issue templates name no image a workflow pulls.
    (/^(?:\.github\/(?!ISSUE_TEMPLATE\/)[^/]+\/|test\/|deploy\/)/.test(file) &&
      /\.(ya?ml|sh|env)$/.test(file)),
).sort();

/**
 * An image reference: an optional registry and path, a name, a tag, and an
 * optional digest (a digest without a tag, and a name with neither, are
 * caught too). An expression, read as `{{}}`, may make a part of the tag. A
 * reference to an image the run builds itself (its tag `local` or `ci`, or a
 * placeholder a script fills) or to an example registry is on no registry a run
 * reaches.
 */
const REFERENCE =
  /^(?<name>(?:[a-z0-9][a-z0-9.-]*(?::\d+)?\/)?[a-z0-9][a-z0-9._-]*(?:\/[a-z0-9][a-z0-9._-]*)*)(?::(?<tag>(?:[A-Za-z0-9_]|\{\{\}\})(?:[A-Za-z0-9_.-]|\{\{\}\})*))?(?<digest>@sha256:[0-9a-f]{64})?$/;

/**
 * A tag that names a version, at least major.minor, with an optional prefix
 * (`qemu-v10.2.3`, `v0.35.1`) and variant (`17.12-alpine`): never `latest`, a
 * major alone (`17-alpine`) or a channel (`buildx-stable-1`), which move.
 */
const VERSION = /^(?:[a-z]+-)?v?\d+\.\d+(?:\.\d+)*(?:-[a-z0-9.]+)?$/;
const BUILT = /^(?:local|ci|baseline|DRILL_[A-Z_]+)$/;
const EXAMPLE = /(?:^|\.)example\.com\//;

/** Where a line names an image, each as often as the line does. In a command, what ends a word of the shell ends it. */
const IMAGE_SITES = [
  // A manifest's or compose file's `image:`, a workflow's `container:` in its string form, an action's `renovate-image:`.
  /^\s*-?\s*(?:image|container|renovate-image):\s*["']?(?<ref>[^\s"'#]+)/g,
  // An `image=` option (setup-buildx's driver-opts), `--image=` (kubectl run) or a property (`-Dwow-test.mongo.image=`).
  /(?:^|[\s.-])(?:driver-opts:\s*)?image=["']?(?<ref>[^\s"',;&|)]+)/g,
  // A Docker action by image.
  /^\s*-?\s*uses:\s*["']?docker:\/\/(?<ref>[^\s"'#]+)/g,
  // A variable or a workflow's env key naming an image, in a script, a workflow or a Dockerfile's ARG.
  /^\s*(?:export\s+|local\s+|ARG\s+)?[A-Za-z0-9_]*IMAGE[A-Za-z0-9_]*[=:]\s*["']?(?<ref>[^\s"'$;&|)]+)/g,
  // Any variable whose value has a registry path and a tag.
  /^\s*(?:export\s+|local\s+)?[A-Za-z_][A-Za-z0-9_]*=["']?(?<ref>[a-z0-9][a-z0-9.-]*\/[^\s"'$;&|)]*:[^\s"'$;&|)]+)/g,
  // A Terraform local or variable naming a container image (`*_image = "<ref>"`).
  /^\s*[A-Za-z0-9_]+_image\s*=\s*"(?<ref>[^\s"$]+)"/g,
];

/**
 * Where a Dockerfile names an image: its base (its own stages, and `${ARG}`, aside: the ARG's default is read), an
 * `ARG …IMAGE=` default, a `COPY --from=` or `RUN --mount=…,from=` of an image, and the frontend a `# syntax=`
 * directive pulls. Each is pulled by the build, image-deploy.yml's beside the registries' credentials.
 */
const DOCKERFILE_SITES = [
  /^\s*FROM\s+(?:--platform=\S+\s+)?(?<ref>[^\s$]+)/gi,
  /^\s*ARG\s+[A-Za-z0-9_]*IMAGE[A-Za-z0-9_]*=["']?(?<ref>[^\s"'$]+)/gi,
  /^\s*(?:COPY|ADD)\s.*--from=(?<ref>[^\s$]+)/gi,
  // One RUN may mount several.
  /(?<=^\s*RUN\s.*)--mount=\S*\bfrom=(?<ref>[^\s,$]+)/gi,
  /^\s*#\s*syntax\s*=\s*(?<ref>\S+)/gi,
];

/** The image a `docker run`, `docker pull` or `docker create` names inline, its continuation lines joined. */
const DOCKER_COMMAND = /\bdocker\s+(?:run|pull|create)\b/;
const INLINE_REFERENCE =
  /(?:^|\s)(?<ref>(?:[a-z0-9][a-z0-9.-]*\/)*[a-z][a-z0-9._-]*:(?:[A-Za-z0-9_]|\{\{\}\})(?:[A-Za-z0-9_.-]|\{\{\}\})*(?:@sha256:[0-9a-f]{64})?)(?=\s|$|')/g;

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

/** A kustomization's `images:` overrides, each as the reference the overlay runs: [{ref, line}]. */
function kustomizeImages(raw) {
  const images = [];
  let inImages = false;
  let entry = null;
  const flush = () => {
    if (!entry) return;
    const name = entry.newName ?? entry.name;
    const ref = entry.newTag
      ? `${name}:${entry.newTag}`
      : entry.digest
        ? `${name}@${entry.digest}`
        : null;
    if (ref && (entry.newTag || entry.digest))
      images.push({ ref, line: entry.line });
    entry = null;
  };
  raw.forEach((line, index) => {
    if (/^images:\s*$/.test(line)) {
      inImages = true;
      return;
    }
    if (inImages && /^\S/.test(line)) {
      flush();
      inImages = false;
    }
    if (!inImages) return;
    const field =
      /^\s*(-\s+)?(name|newName|newTag|digest):\s*["']?([^\s"'#]+)/.exec(line);
    if (!field) return;
    if (field[1]) flush();
    entry ??= { line: index + 1 };
    entry[field[2]] = field[3];
    if (field[2] !== 'name') entry.line = index + 1;
  });
  flush();
  return images;
}

/** Every image reference of a file a registry holds: [{ref, name, tag, digest, line, marked}]. */
function referencesOf(file, content = readFileSync(`${ROOT}/${file}`, 'utf8')) {
  const raw = content.split('\n');
  const found = [];
  const dockerfile = DOCKERFILE.test(file);
  // A Dockerfile's own stages are not images.
  const stages = new Set(
    raw.flatMap(line => /^\s*FROM\s.*\sAS\s+(\S+)/i.exec(line)?.[1] ?? []),
  );
  for (const { text: line, number } of logicalLines(raw.join('\n'))) {
    const directive = dockerfile && /^\s*#\s*syntax\s*=/i.test(line);
    if (/^\s*#/.test(line) && !directive) continue;
    const text = line
      // What an expression of GitHub, of Helm or of a `--format` gives is not known here: a whole reference is held
      // where its value stands. A name that stands here, before it or beside it on the line, is known.
      .replace(/\$?\{\{.*?\}\}/g, '{{}}')
      // A default of a shell or compose variable, `${VAR:-<image>}`, is what runs when nothing sets it.
      .replace(/\$\{[A-Za-z_][A-Za-z0-9_]*:-([^}]+)\}/g, '$1');
    const refs = new Set();
    for (const site of dockerfile ? DOCKERFILE_SITES : IMAGE_SITES) {
      for (const match of text.matchAll(site))
        if (!stages.has(match.groups.ref)) refs.add(match.groups.ref);
    }
    if (!dockerfile && DOCKER_COMMAND.test(text)) {
      for (const match of text.matchAll(INLINE_REFERENCE))
        refs.add(match.groups.ref);
    }
    // Where the line can only name an image (an `image:`, a `container:`, an `image=`), a bare word is one.
    const bare = /^\s*-?\s*(?:image|container):|(?:^|[\s.-])image=/.test(text);
    for (const ref of refs) found.push({ ref, line: number, bare });
  }
  if (/(^|\/)kustomization\.ya?ml$/.test(file)) {
    found.push(
      ...kustomizeImages(raw).map(image => ({ ...image, kustomize: true })),
    );
  }
  const references = [];
  for (const { ref, line, bare, kustomize } of found) {
    const parts = ref.match(REFERENCE)?.groups;
    // The repository's own images (wow-*, on no registry until a release pushes them) are built, not pulled.
    if (
      !parts ||
      EXAMPLE.test(ref) ||
      BUILT.test(parts.tag ?? '') ||
      /^wow-[a-z0-9-]+$/.test(parts.name)
    ) {
      continue;
    }
    // A bare word with neither tag nor digest is an image only there, and in a Dockerfile, its stages aside.
    if (
      !parts.tag &&
      !parts.digest &&
      !parts.name.includes('/') &&
      !dockerfile &&
      !bare
    ) {
      continue;
    }
    references.push({
      ref,
      ...parts,
      line,
      dockerfile,
      kustomize: Boolean(kustomize),
      marker: /^\s*# renovate: datasource=docker\s*$/.test(raw[line - 2] ?? '')
        ? `${raw[line - 2]}\n${raw[line - 1]}`
        : null,
    });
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
const KUSTOMIZATION = /(^|\/)kustomization\.ya?ml$/;
const KUBERNETES = (RENOVATE.kubernetes?.managerFilePatterns ?? []).map(
  patternOf,
);
/** The custom managers that read a marked image: their file patterns and their own regex, as Renovate runs it. */
const MARKED = RENOVATE.customManagers
  .filter(manager =>
    manager.matchStrings.some(s =>
      s.startsWith('# renovate: datasource=docker'),
    ),
  )
  .map(manager => ({
    files: manager.managerFilePatterns.map(patternOf),
    regexes: manager.matchStrings.map(s => new RegExp(s)),
  }));

/**
 * The Dockerfiles Renovate leaves alone, as it did before #8474: under `test/`, which config:recommended ignored and
 * the `test/**` rules keep off for the dockerfile manager. Each names its base by digest all the same.
 */
const UNMANAGED_DOCKERFILES = new Set([
  'test/migration-rehearsal/rehearsal/kind/Dockerfile',
]);

/**
 * The images Renovate is told to leave, each with why: anything else a packageRule turns off fails the rule, since a
 * pin nothing moves goes stale.
 */
const LEFT_ON_PURPOSE = {
  'kindest/node':
    'moves with kind (test/rc-drill/versions.env): a digest kind pushed for a newer release would not fit kind v0.33.0',
};

/** A packageRules glob or `/regex/` name matcher. */
function nameMatches(patterns, name) {
  return patterns.some(pattern =>
    pattern.startsWith('/') ? patternOf(pattern).test(name) : pattern === name,
  );
}

/** A packageRules `matchFileNames` glob, in the forms renovate.json uses (`**\/dir/**`, `dir/**`, a path). */
function fileMatches(globs, file) {
  return globs.some(glob => {
    const inner = /^\*\*\/(.+)\/\*\*$/.exec(glob)?.[1];
    if (inner) return `/${file}`.includes(`/${inner}/`);
    const prefix = /^(.+)\/\*\*$/.exec(glob)?.[1];
    if (prefix) return file.startsWith(`${prefix}/`);
    return glob === file;
  });
}

/**
 * Whether renovate.json leaves the digest update of a reference on: its packageRules in order, the last that matches
 * and says `enabled` deciding. A rule that names update types without `digest` does not bear on it.
 */
function digestUpdatesOn(file, reference, manager) {
  let enabled = true;
  for (const rule of RENOVATE.packageRules) {
    if (!('enabled' in rule)) continue;
    if (rule.matchDatasources && !rule.matchDatasources.includes('docker'))
      continue;
    if (rule.matchManagers && !rule.matchManagers.includes(manager)) continue;
    if (rule.matchFileNames && !fileMatches(rule.matchFileNames, file))
      continue;
    if (
      rule.matchPackageNames &&
      !nameMatches(rule.matchPackageNames, reference.name)
    )
      continue;
    if (rule.matchUpdateTypes && !rule.matchUpdateTypes.includes('digest'))
      continue;
    if (rule.matchDepTypes) continue;
    enabled = rule.enabled;
  }
  return enabled;
}

/** The Renovate manager that keeps a reference's digest current, or null. */
function managerOf(file, reference) {
  if (!notIgnored(file)) return null;
  if (reference.marker) {
    // Credited only where Renovate's own regex reads the very reference: a quoted value, an `export`, a list item
    // would be read wrong or not at all.
    const read = MARKED.some(
      ({ files, regexes }) =>
        files.some(pattern => pattern.test(file)) &&
        regexes.some(regex => {
          const groups = regex.exec(reference.marker)?.groups;
          return (
            groups?.depName === reference.name &&
            groups.currentValue === reference.tag &&
            `@${groups.currentDigest}` === reference.digest
          );
        }),
    );
    return read ? 'custom.regex' : null;
  }
  if (reference.dockerfile) {
    return UNMANAGED_DOCKERFILES.has(file) ? 'none, as before' : 'dockerfile';
  }
  if (file.startsWith('.github/workflows/')) {
    // github-actions reads jobs' services and containers, and renovatebot/github-action's renovate-image; nothing else.
    return githubActionsReads(file, reference.line) ? 'github-actions' : null;
  }
  if (reference.kustomize) return KUSTOMIZATION.test(file) ? 'kustomize' : null;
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
    '.github/workflows/nightly.yml',
    '.github/workflows/renovate.yml',
    '.github/ga-e2e/backends/postgres.yaml',
    'deploy/mongodb/statefulset.yaml',
    'test/benchmarks/harness/compose.yml',
    'test/benchmarks/harness/lease-storm/lease-storm.sh',
    'test/mongo-cluster/cluster.sh',
    '.github/ga-e2e/backends/mongodb/kustomization.yaml',
    '.github/gcp-ci/terraform/cache-node.tf',
    'platform/ops/ops-server/Dockerfile',
  ]) {
    assert.ok(
      where.has(file),
      `${file}: no image reference found; the scan no longer reads it`,
    );
  }
});

test('an image that a -D property names is held to the rule', () => {
  const found = line =>
    referencesOf('.github/workflows/probe.yml', line).map(({ ref, digest }) => [
      ref,
      digest,
    ]);
  for (const [line, ref] of [
    [
      '  override: -Dwow-test.postgres.image=postgres:15-alpine',
      'postgres:15-alpine',
    ],
    [
      '  run: ./gradlew "-Dwow-test.mongo.image=mongo:7.0" --stacktrace',
      'mongo:7.0',
    ],
    // Behind one that is held, on the same line or on the one it goes on with.
    [
      '  run: ./gradlew "-Dwow-test.$MODULE.image=${IMAGE%%:*}@${IMAGE##*@}" "-Dwow-test.kafka.image=confluentinc/cp-kafka:7.4.0"',
      'confluentinc/cp-kafka:7.4.0',
    ],
    [
      '  ./gradlew "-Dwow-test.$MODULE.image=${IMAGE%%:*}@${IMAGE##*@}" \\\n    -Dwow-test.kafka.image=confluentinc/cp-kafka:7.4.0',
      'confluentinc/cp-kafka:7.4.0',
    ],
    // Beside an expression.
    [
      '  run: ./gradlew ":${{ matrix.module }}:integrationTest" -Dwow-test.postgres.image=postgres:15-alpine',
      'postgres:15-alpine',
    ],
    [
      "  run: docker run ${{ format('{0}', matrix.flags) }} postgres:15-alpine",
      'postgres:15-alpine',
    ],
    [
      '  run: docker run --format "{{.Names}}" postgres:15-alpine',
      'postgres:15-alpine',
    ],
    // With neither tag nor digest, also on the line that a command goes on with.
    ['  run: ./gradlew -Dwow-test.mongo.image=mongo', 'mongo'],
    ['  ./gradlew --stacktrace \\\n    -Dwow-test.mongo.image=mongo', 'mongo'],
    // Up to where the shell ends the word.
    ...['; echo done', '&& echo done', '|cat', ')'].map(end => [
      `  run: ./gradlew -Dwow-test.mongo.image=mongo:7.0${end}`,
      'mongo:7.0',
    ]),
    ['  MONGO_IMAGE=mongo:7.0; echo done', 'mongo:7.0'],
    ['  NODE_24_IMAGE: node:24.23.0', 'node:24.23.0'],
    // An expression that makes the tag, or a part of it, brings no digest.
    ['  image: postgres:${{ matrix.version }}-alpine', 'postgres:{{}}-alpine'],
    ['  image: "postgres:{{ .Values.tag }}"', 'postgres:{{}}'],
    ['  MONGO_IMAGE: mongo:${{ matrix.version }}', 'mongo:{{}}'],
    [
      '  run: ./gradlew -Dwow-test.mongo.image=mongo:7.${{ matrix.minor }}',
      'mongo:7.{{}}',
    ],
    ['  run: docker run postgres:15.${{ matrix.patch }}', 'postgres:15.{{}}'],
  ])
    assert.deepEqual(found(line), [[ref, undefined]], line);
  // What an expression names as a whole is held where its value stands.
  for (const line of [
    '  image: ${{ matrix.image }}',
    '  image: "{{ .Values.image }}:{{ .Values.tag }}"',
    '  run: ./gradlew -Dwow-test.mongo.image=${{ matrix.image }}',
  ])
    assert.deepEqual(found(line), [], line);
  // Each of two, not the first alone.
  assert.deepEqual(
    found(
      '  run: ./gradlew -Dwow-test.mongo.image=mongo:7.0 -Dwow-test.postgres.image=postgres:15-alpine',
    ),
    [
      ['mongo:7.0', undefined],
      ['postgres:15-alpine', undefined],
    ],
  );
  // Held where the matrix names it.
  assert.deepEqual(
    found(
      '  run: ./gradlew "-Dwow-test.$MODULE.image=${IMAGE%%:*}@${IMAGE##*@}"',
    ),
    [],
  );
});

test('each image that one RUN of a Dockerfile mounts is held to the rule', () => {
  const dockerfile = [
    `FROM busybox:1.38.0@sha256:${'a'.repeat(64)} AS build`,
    'RUN --mount=type=bind,from=alpine:3.22,target=/a \\',
    '  --mount=type=bind,from=build,target=/b \\',
    '  --mount=type=bind,from=debian:13.1,target=/c true',
  ].join('\n');
  assert.deepEqual(
    referencesOf('Dockerfile', dockerfile)
      .filter(({ digest }) => !digest)
      .map(({ ref }) => ref),
    ['alpine:3.22', 'debian:13.1'],
  );
});

test('an indented instruction of a Dockerfile is held to the rule', () => {
  const dockerfile = [
    '  # syntax=docker/dockerfile:1.7',
    '  ARG JDK_25_IMAGE=dragonwell:25-ubuntu',
    '  FROM alpine:3.22 AS build',
    '  FROM build',
    '  COPY --from=busybox:1.38.0 /a /b',
    '  COPY --from=build /a /b',
    '  RUN --mount=type=bind,from=debian:13.1,target=/c true',
  ].join('\n');
  assert.deepEqual(
    referencesOf('Dockerfile', dockerfile).map(({ ref, digest }) => [
      ref,
      digest,
    ]),
    [
      ['docker/dockerfile:1.7', undefined],
      ['dragonwell:25-ubuntu', undefined],
      ['alpine:3.22', undefined],
      ['busybox:1.38.0', undefined],
      ['debian:13.1', undefined],
    ],
  );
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
  // The Dockerfiles keep their tags as they were (the platform's JDK line, `25-ubuntu`), their digest moved by the
  // dockerfile manager as before.
  const misnamed = REFERENCES.filter(
    ({ tag, dockerfile }) => !dockerfile && !VERSION.test(tag ?? ''),
  ).map(({ file, line, ref }) => `${file}:${line}: ${ref}`);
  assert.deepEqual(
    misnamed,
    [],
    'name the version the digest is of, <name>:<version>@sha256:<digest>: a bare digest says nothing a reader or Renovate can follow, and a moving tag (latest, a major alone, a channel) says nothing about the bytes',
  );
});

test('every pinned image has a Renovate manager that keeps its digest current', () => {
  const unmanaged = REFERENCES.filter(reference => {
    const manager = managerOf(reference.file, reference);
    if (!manager) return true;
    if (manager === 'none, as before') return false;
    if (reference.name in LEFT_ON_PURPOSE) return false;
    return !digestUpdatesOn(reference.file, reference, manager);
  }).map(({ file, line, ref }) => `${file}:${line}: ${ref}`);
  assert.deepEqual(
    unmanaged,
    [],
    "put `# renovate: datasource=docker` on the line before it (a workflow's action input or a script's variable), or add its manifest's path to renovate.json's kubernetes.managerFilePatterns, outside its ignorePaths",
  );
});

test("the actions that run an image name it: setup-qemu's binfmt, setup-buildx's BuildKit and Renovate's", () => {
  // Each names it literally, by tag and digest: an expression is whatever its source says on the day.
  const steps = {
    'docker/setup-qemu-action': /^\s*image:\s*\S+:\S+@sha256:[0-9a-f]{64}\s*$/,
    'docker/setup-buildx-action':
      /^\s*driver-opts:\s*image=\S+:\S+@sha256:[0-9a-f]{64}\s*$/,
    'renovatebot/github-action':
      /^\s*renovate-image:\s*\S+:\S+@sha256:[0-9a-f]{64}\s*$/,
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
          `${file}:${index + 1}: ${action} names no image by tag and digest, so it runs its default, floating one`,
        );
      }
    });
  }
  assert.deepEqual(missing, []);
});

test('Renovate moves the service images by digest only, the tooling images by version, in one weekly group', () => {
  const rules = RENOVATE.packageRules;
  const MANAGERS = [
    'github-actions',
    'docker-compose',
    'kubernetes',
    'kustomize',
    'custom.regex',
  ];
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
  const testOff = rules.findIndex(
    rule =>
      rule.enabled === false &&
      rule.matchFileNames?.includes('**/test/**') &&
      !rule.matchDatasources,
  );
  const testOn = rules.findIndex(
    rule =>
      rule.enabled === true &&
      rule.matchFileNames?.includes('**/test/**') &&
      rule.matchDatasources?.includes('docker'),
  );
  const npmGroup = rules.find(rule => rule.groupName === 'npm non-major');
  assert.ok(pin >= 0, 'a packageRule pins the digests of the docker images');
  // One pull request a week for every image the rule covers, on the npm group's day; the Dockerfiles keep their own
  // weekly group with timestamp-optional so non-Docker Hub bases (Aliyun's Dragonwell) do not stay pending forever (#8528).
  assert.equal(rules[pin].groupName, 'container images');
  assert.deepEqual(rules[pin].schedule, npmGroup.schedule);
  assert.deepEqual(rules[pin].matchManagers, MANAGERS);
  // Docker Hub alone gives a release time: without this, minimumReleaseAge holds every other registry's update.
  assert.equal(rules[pin].minimumReleaseAgeBehaviour, 'timestamp-optional');
  const dockerfileRule = rules.findIndex(
    rule =>
      rule.matchDatasources?.includes('docker') &&
      rule.matchManagers?.includes('dockerfile'),
  );
  assert.ok(
    dockerfileRule >= 0,
    'a packageRule covers dockerfile base images with timestamp-optional (#8528)',
  );
  assert.deepEqual(rules[dockerfileRule].matchManagers, ['dockerfile']);
  assert.equal(rules[dockerfileRule].pinDigests, true);
  assert.equal(rules[dockerfileRule].groupName, 'dockerfile base images');
  assert.deepEqual(rules[dockerfileRule].schedule, npmGroup.schedule);
  assert.equal(
    rules[dockerfileRule].minimumReleaseAgeBehaviour,
    'timestamp-optional',
  );
  assert.ok(
    digestOnly >= 0,
    "a packageRule keeps the service images' tags, moving their digest only",
  );
  assert.deepEqual(rules[digestOnly].matchManagers, MANAGERS);
  assert.deepEqual(
    rules[testOn]?.matchManagers,
    MANAGERS.filter(manager => manager !== 'github-actions'),
  );
  assert.deepEqual(rules[tooling]?.matchPackageNames, [
    'docker.io/tonistiigi/binfmt',
    'moby/buildkit',
    'renovate/renovate',
  ]);
  assert.equal(
    rules[tooling].groupName,
    undefined,
    'the tooling images stay in the one group',
  );
  assert.ok(
    rules.some(
      rule =>
        rule.enabled === false &&
        rule.matchPackageNames?.includes('kindest/node'),
    ),
    'the kind node moves with kind, by hand',
  );
  // A later rule wins: test/ off, then its images on, then the digest-only rule, then the tooling images' versions.
  assert.ok(
    pin < testOff &&
      testOff < testOn &&
      testOn < digestOnly &&
      digestOnly < tooling,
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
  // Every Dockerfile the release pushes is built here too, before any registry is published to (#9988), and a
  // change to one, its base image's bump included, turns the proof on.
  // Each context with the project the release unpacks there, the name its Dockerfile copies.
  const contexts = [
    ...push.body.matchAll(/^\s+project: ([\w-]+)\n\s+context: ([\w./-]+)$/gm),
  ].map(([, project, context]) => ({ project, context }));
  assert.equal(contexts.length, 5, 'the release pushes five images');
  for (const { project, context } of contexts) {
    assert.ok(
      proof.body.includes(`            ${context}:${project}`),
      `the proof does not build ${context} as ${project}`,
    );
    assert.match(
      readFileSync(`${ROOT}/${context}/Dockerfile`, 'utf8'),
      new RegExp(`^ARG APP_NAME=${project}$`, 'm'),
      `${context}/Dockerfile copies another project than the release unpacks`,
    );
    for (const file of ['Dockerfile', '.dockerignore'])
      assert.ok(
        scopes([`${context}/${file}`]).imagePlatforms,
        `${context}/${file}`,
      );
  }
});

test('renovatebot/github-action runs the very Renovate image renovate.yml names', () => {
  // At ebcbb513 (v46.3.15), src/docker.ts takes a `renovate-image` that contains ':' as the whole reference and
  // appends `renovate-version` (default '44') only to one that does not. A new version of the action may compose it
  // otherwise: read its src/docker.ts again, then move the SHA here.
  const text = readFileSync(`${ROOT}/.github/workflows/renovate.yml`, 'utf8');
  const action = /uses:\s*renovatebot\/github-action@([0-9a-f]{40})/.exec(
    text,
  )?.[1];
  assert.equal(
    action,
    'ebcbb513d07ead4d9c0c2139064301db05e84a3e',
    'renovatebot/github-action moved: check how its src/docker.ts composes the image from renovate-image and renovate-version',
  );
  const image = /^\s*renovate-image:\s*(\S+)\s*$/m.exec(text)?.[1];
  const version = /^\s*renovate-version:\s*(\S+)\s*$/m.exec(text)?.[1];
  // What the action runs: the image whole when it names a tag, else image:version.
  const composed = image?.includes(':') ? image : `${image}:${version ?? '44'}`;
  assert.match(
    composed,
    /^renovate\/renovate:\d+\.\d+\.\d+@sha256:[0-9a-f]{64}$/,
  );
  assert.equal(
    version,
    undefined,
    'renovate-version would be ignored beside a renovate-image that names its tag',
  );
});

test('every *_VERSION / *_SHA256 release pin under .github/ has a Renovate manager tracking version and digest (#9445)', () => {
  const releaseManagers = (RENOVATE.customManagers ?? [])
    .filter(
      manager =>
        manager.customType === 'regex' &&
        manager.datasourceTemplate === 'github-release-attachments',
    )
    .map(manager => ({
      files: (manager.managerFilePatterns ?? []).map(patternOf),
      regexes: (manager.matchStrings ?? []).map(s => new RegExp(s, 'g')),
    }));
  assert.ok(
    releaseManagers.length > 0,
    'renovate.json has no github-release-attachments custom manager',
  );

  const pins = [];
  const unmanaged = [];
  for (const file of FILES.filter(
    f => f.startsWith('.github/') && f.endsWith('.sh'),
  )) {
    const text = readFileSync(`${ROOT}/${file}`, 'utf8');
    const lines = text.split('\n');
    for (let i = 0; i < lines.length; i++) {
      const vMatch = /^([A-Z0-9_]+)_VERSION="([^"]+)"\s*$/.exec(lines[i]);
      if (!vMatch) continue;
      const prefix = vMatch[1];
      const shaLine = lines[i + 1] ?? '';
      const sMatch = new RegExp(`^${prefix}_SHA256="([a-f0-9]{64})"\\s*$`).exec(
        shaLine,
      );
      if (!sMatch) continue;
      pins.push(`${file}:${i + 1}: ${prefix}_VERSION=${vMatch[2]}`);
      const block = `${lines[i - 1] ?? ''}\n${lines[i]}\n${shaLine}`;
      const matched =
        notIgnored(file) &&
        releaseManagers.some(
          manager =>
            manager.files.some(pattern => pattern.test(file)) &&
            manager.regexes.some(regex => {
              regex.lastIndex = 0;
              const match = regex.exec(block);
              return (
                Boolean(match?.groups?.depName) &&
                match?.groups?.currentValue === vMatch[2] &&
                match?.groups?.currentDigest === sMatch[1]
              );
            }),
        );
      if (!matched) {
        unmanaged.push(`${file}:${i + 1}: ${prefix}_VERSION=${vMatch[2]}`);
      }
    }
  }
  assert.ok(
    pins.some(pin =>
      pin.startsWith('.github/gcp-ci/golden-image/build-image.sh:'),
    ),
    'expected actions/runner pin in .github/gcp-ci/golden-image/build-image.sh',
  );
  assert.deepEqual(
    unmanaged,
    [],
    'annotate every *_VERSION / *_SHA256 release pin under .github/ with `# renovate: datasource=github-release-attachments depName=<owner/repo>` matched by renovate.json',
  );
});

test('the scan runs on every pull request that touches a file it reads, in workflow-lint', () => {
  // Every file the scan reads turns the imagePins scope on, and so does Renovate's configuration.
  const missed = [...FILES, 'renovate.json'].filter(
    file => !scopes([file]).imagePins,
  );
  assert.deepEqual(missed, [], 'ci-scope.mjs IMAGE_PINS_PATH');
  // ci.yml runs the scan in workflow-lint when the scope is on, and the proof job when its own is.
  const ci = readFileSync(`${ROOT}/.github/workflows/ci.yml`, 'utf8');
  assert.match(
    ci,
    /^ {6}image-pins: \$\{\{ steps\.scope\.outputs\.imagePins \}\}$/m,
  );
  assert.match(
    ci,
    /^ {6}image-platforms: \$\{\{ steps\.scope\.outputs\.imagePlatforms \}\}$/m,
  );
  const jobs = workflowJobs('ci.yml');
  assert.match(
    jobs['workflow-lint'].body,
    /^ {4}if: .*needs\.scope\.outputs\.image-pins == 'true'/m,
  );
  assert.match(
    jobs['workflow-lint'].body,
    /^ {8}run: node --test \.github\/scripts\/workflow-images\.test\.mjs$/m,
  );
  assert.match(
    jobs['image-platforms'].body,
    /^ {4}if: needs\.scope\.outputs\.image-platforms == 'true'$/m,
  );
  // ci-gate waits for both, so neither can fail and merge.
  for (const job of ['workflow-lint', 'image-platforms']) {
    assert.ok(jobs['ci-gate'].needs.includes(job), `ci-gate needs ${job}`);
  }
});

test("gitee-sync.yml mirrors through git-mirror.sh, on the runner's git and ssh, with no container action", () => {
  const job = workflowJobs('gitee-sync.yml').build;
  const uses = [...job.body.matchAll(/^\s*-?\s*uses:\s*(\S+)/gm)].map(
    ([, action]) => action.replace(/@.*/, ''),
  );
  // A Docker container action builds or pulls its image beside the key; only checkout, which is JavaScript, runs here.
  assert.deepEqual(uses, ['actions/checkout']);
  assert.match(
    job.body,
    /^ {8}run: \.github\/scripts\/git-mirror\.sh git@github\.com:Ahoo-Wang\/Wow\.git git@gitee\.com:AhooWang\/Wow\.git$/m,
  );
  assert.match(
    job.body,
    /SSH_PRIVATE_KEY: \$\{\{ secrets\.SSH_PRIVATE_KEY \}\}/,
  );
});
