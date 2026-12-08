/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import {
  mkdtempSync,
  readFileSync,
  readdirSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import {
  ALLOWED_FETCHER_DIAGNOSTICS,
  ENTRIES,
  STYLESHEETS,
  TYPESCRIPT_VERSIONS,
  annotation,
  bins,
  applyAllowance,
  checkParts,
  distTagProblems,
  fetcherPeers,
  floorPeers,
  manifestProblems,
  typeDiagnostics,
} from './package-check.mjs';
import { ROOT } from './project-version.mjs';
import {
  HELD_BACK,
  PUBLISHED,
  publishPlan,
  tarballDigests,
  tarballName,
} from './publish-npm.mjs';
import { waitForRegistry } from './registry-wait.mjs';

const manifest = dir =>
  JSON.parse(readFileSync(join(ROOT, dir, 'package.json'), 'utf8'));

test('the public packages take peers from catalog:peers and the root engines', () => {
  assert.deepEqual(
    manifestProblems(
      Object.fromEntries(
        [...PUBLISHED, ...HELD_BACK].map(dir => [dir, manifest(dir)]),
      ),
      manifest('.').engines.node,
    ),
    [],
  );
  assert.equal(manifest('.').engines.node, '>=22.12.0');
});

test('the consumer smoke reaches every entry, style sheet and bin of every published package', () => {
  const entries = ENTRIES.map(([entry]) => entry);
  for (const dir of PUBLISHED) {
    const { name, exports, bin } = manifest(dir);
    for (const [subpath, target] of Object.entries(exports)) {
      if (subpath === './package.json') continue;
      const specifier = subpath === '.' ? name : `${name}${subpath.slice(1)}`;
      if (typeof target === 'string' && target.endsWith('.css')) {
        // A pattern (`./themes/*.css`) is checked through one of its files.
        const covered = subpath.includes('*')
          ? STYLESHEETS.some(sheet =>
              sheet.startsWith(specifier.slice(0, specifier.indexOf('*'))),
            )
          : STYLESHEETS.includes(specifier);
        assert.ok(covered, `${specifier}: no style sheet check`);
      } else assert.ok(entries.includes(specifier), `${specifier}: no import`);
    }
    for (const command of Object.keys(bin ?? {}))
      assert.ok(
        bins('9.2.0').some(({ bin: checked }) => checked === command),
        `${name}: bin ${command} is never run`,
      );
  }
  for (const entry of entries)
    assert.ok(
      PUBLISHED.some(dir => entry.startsWith(manifest(dir).name)),
      `${entry}: not a published package`,
    );
});

test('consumers compile on the TypeScript floor and the latest 7.x, as the docs say', () => {
  assert.deepEqual(TYPESCRIPT_VERSIONS, { '6.0': '~6.0.0', '7.x': '^7.0.0' });
  // The support range is stated, not declared: no package has a typescript peer.
  for (const dir of [...PUBLISHED, ...HELD_BACK])
    assert.equal(manifest(dir).peerDependencies?.typescript, undefined, dir);
  const compatibility = locale =>
    readFileSync(
      join(ROOT, `documentation/docs/${locale}/typescript/compatibility.md`),
      'utf8',
    );
  assert.match(
    compatibility('en'),
    /\| TypeScript \| `>=6\.0` \| .*6\.0 and the latest 7\.x/,
  );
  assert.match(
    compatibility('zh'),
    /\| TypeScript \| `>=6\.0` \| .*6\.0 和最新的 7\.x/,
  );
});

test('a dev catalog peer or a stray engines range is a problem', () => {
  assert.deepEqual(
    manifestProblems(
      {
        'typescript/wow-react': {
          engines: { node: '>=18.20.8' },
          peerDependencies: {
            react: 'catalog:',
            '@ahoo-wang/wow-client': 'workspace:~',
            '@ahoo-wang/fetcher': 'catalog:peers',
          },
        },
      },
      '>=22.12.0',
    ),
    [
      'typescript/wow-react: peer react is catalog:; use catalog:peers (or workspace:~)',
      'typescript/wow-react: engines.node is >=18.20.8; the workspace requires >=22.12.0',
    ],
  );
});

test("fetcher's declaration errors are labelled apart from ours", () => {
  const output = [
    "node_modules/@ahoo-wang/fetcher-openapi/dist/index.d.ts(4,15): error TS2834: Relative import paths need explicit file extensions in ECMAScript imports when '--moduleResolution' is 'node16' or 'nodenext'.",
    "node_modules/@ahoo-wang/wow-client/dist/command/types.d.cts(2,49): error TS1479: The current file is a CommonJS module whose imports will produce 'require' calls; however, the referenced file is an ECMAScript module and cannot be imported with 'require'. Consider writing a dynamic 'import(\"@ahoo-wang/fetcher\")' call instead.",
    "node_modules/@ahoo-wang/wow-generator/dist/utils/parsers.d.ts(1,10): error TS2305: Module '\"@ahoo-wang/fetcher-openapi\"' has no exported member 'OpenAPI'.",
    "node_modules/@ahoo-wang/wow-generator/dist/index.d.ts(2,34): error TS2834: Relative import paths need explicit file extensions in ECMAScript imports when '--moduleResolution' is 'node16' or 'nodenext'.",
    "client.cts(5,1): error TS2578: Unused '@ts-expect-error' directive.",
    '  a continuation line',
    '',
  ].join('\n');
  const { ours, upstream } = typeDiagnostics(output);
  assert.equal(upstream.length, 3);
  assert.deepEqual(ours, [
    "node_modules/@ahoo-wang/wow-generator/dist/index.d.ts(2,34): error TS2834: Relative import paths need explicit file extensions in ECMAScript imports when '--moduleResolution' is 'node16' or 'nodenext'.",
    "client.cts(5,1): error TS2578: Unused '@ts-expect-error' directive.\n  a continuation line",
  ]);
  assert.deepEqual(typeDiagnostics(''), { ours: [], upstream: [] });
});

test('the smoke test waits for the registry, then stops', async () => {
  const served = { '@ahoo-wang/wow-client': 1, '@ahoo-wang/wow-react': 3 };
  const asked = {};
  const slept = [];
  const logs = [];
  await waitForRegistry(Object.keys(served), '9.2.0', {
    attempts: 5,
    delayMs: 10,
    published: name => (asked[name] = (asked[name] ?? 0) + 1) >= served[name],
    sleep: async ms => slept.push(ms),
    log: line => logs.push(line),
  });
  // A package already served is not asked again.
  assert.deepEqual(asked, {
    '@ahoo-wang/wow-client': 1,
    '@ahoo-wang/wow-react': 3,
  });
  assert.deepEqual(slept, [10, 10]);
  assert.equal(
    logs.at(-1),
    'registry: serves @ahoo-wang/wow-client@9.2.0, @ahoo-wang/wow-react@9.2.0',
  );
});

test('the smoke test gives up after a bounded wait and names what is missing', async () => {
  let sleeps = 0;
  await assert.rejects(
    waitForRegistry(
      ['@ahoo-wang/wow-client', '@ahoo-wang/wow-generator'],
      '9.2.0',
      {
        attempts: 3,
        delayMs: 15_000,
        published: name => {
          if (name === '@ahoo-wang/wow-generator')
            throw Object.assign(new Error('npm view failed'), {
              stderr: 'npm error code E503\nnpm error Service Unavailable',
            });
          return false;
        },
        sleep: async () => sleeps++,
        log: () => {},
      },
    ),
    {
      message:
        'the registry does not serve @ahoo-wang/wow-client@9.2.0, @ahoo-wang/wow-generator@9.2.0 after 3 attempts 15s apart\n  @ahoo-wang/wow-generator: npm error code E503',
    },
  );
  assert.equal(sleeps, 2);
});

test('a dist-tag that is missing or points elsewhere is a problem', () => {
  assert.deepEqual(
    distTagProblems(
      {
        '@ahoo-wang/wow-client': { latest: '9.2.0', next: '9.2.0-rc.0' },
        '@ahoo-wang/wow-react': { latest: '9.1.5' },
        '@ahoo-wang/wow-generator': { next: '9.2.0-rc.0' },
      },
      'latest',
      '9.2.0',
    ),
    [
      '@ahoo-wang/wow-react: dist-tag latest is 9.1.5, not 9.2.0',
      '@ahoo-wang/wow-generator: dist-tag latest is missing, not 9.2.0',
    ],
  );
});

test('the package job builds every published package before checking them', () => {
  const workflow = readFileSync(join(ROOT, '.github/workflows/ci.yml'), 'utf8');
  const job = /^ {2}package:\n(?:(?: {4}.*)?\n)+/m.exec(workflow)?.[0];
  assert.ok(job, 'ci.yml has no package job');
  // The build takes its packages from PUBLISHED, the list the check reads,
  // so a package added there cannot reach the check unbuilt.
  const build = job.indexOf('node .github/scripts/publish-npm.mjs --list');
  const check = job.indexOf('node .github/scripts/package-check.mjs');
  assert.ok(build >= 0, 'the build does not read publish-npm.mjs --list');
  assert.ok(check > build, 'the check runs before the build');
  assert.match(job, /--filter "\$pkg\.\.\."/);
  assert.doesNotMatch(job, /--filter @ahoo-wang\//);
});

test('a failure becomes one GitHub annotation that keeps its lines', () => {
  assert.equal(
    annotation('package check failed:\n  100% broken\r'),
    '::error title=package check::package check failed:%0A  100%25 broken%0D',
  );
});

test('the release workflow smoke-tests npm after npm-deploy, with pinned actions', () => {
  const workflow = readFileSync(
    join(ROOT, '.github/workflows/package-deploy.yml'),
    'utf8',
  );
  const job = /^ {2}npm-smoke:\n(?:(?: {4}.*)?\n)+/m.exec(workflow)?.[0];
  assert.ok(job, 'package-deploy.yml has no npm-smoke job');
  assert.match(job, /^ {4}needs: npm-deploy$/m);
  assert.match(job, /node \.github\/scripts\/package-check\.mjs --registry/);
  assert.doesNotMatch(job, /id-token|secrets\./);
  // A local reusable workflow (`./.github/workflows/…`) runs from the
  // release commit itself; its own actions are pinned in turn.
  for (const [, action] of workflow.matchAll(/uses: (\S+)/g)) {
    if (action.startsWith('./.github/workflows/')) {
      const called = readFileSync(join(ROOT, action), 'utf8');
      for (const [, inner] of called.matchAll(/uses: (\S+)/g))
        assert.match(
          inner,
          /@[0-9a-f]{40}$/,
          `${inner} is not pinned to a SHA`,
        );
      continue;
    }
    assert.match(action, /@[0-9a-f]{40}$/, `${action} is not pinned to a SHA`);
  }
});

test('npm-deploy publishes only after both Maven publications succeed', () => {
  const workflow = readFileSync(
    join(ROOT, '.github/workflows/package-deploy.yml'),
    'utf8',
  );
  const job = /^ {2}npm-deploy:\n(?:(?: {4}.*)?\n)+/m.exec(workflow)?.[0];
  assert.ok(job, 'package-deploy.yml has no npm-deploy job');
  // No reviewer gates the npm-publish environment: this ordering is what
  // keeps a release from reaching npm without its JVM artifacts.
  assert.match(
    job,
    /^ {4}needs: \[npm-pack, npm-check, preflight, github-deploy, central-deploy\]$/m,
  );
  // npm's trusted publisher is bound to this environment.
  assert.match(job, /^ {4}environment: npm-publish$/m);
});

const responses = 'node_modules/@ahoo-wang/fetcher-eventstream/dist/responses';
const duplicate = (extension, identifier) =>
  `${responses}${extension}(13,13): error TS2300: Duplicate identifier '${identifier}'.`;
const known = ['.d.ts', '.d.cts'].flatMap(extension =>
  ['contentType', 'isEventStream'].map(identifier =>
    duplicate(extension, identifier),
  ),
);

// The shape of an allowance, as 5.1.4 needed before the floor moved to 5.1.5.
const sample = ['node16', 'nodenext'].flatMap(mode =>
  ['.d.ts', '.d.cts'].flatMap(extension =>
    ['contentType', 'isEventStream'].map(identifier => ({
      mode,
      code: 'TS2300',
      file: `${responses}${extension}`,
      identifier,
    })),
  ),
);

test('no fetcher diagnostic is allowed at the current floor', () => {
  assert.deepEqual(ALLOWED_FETCHER_DIAGNOSTICS, []);
  assert.deepEqual(applyAllowance('node16', known).rest, known);
});

test('an allowance lets through exactly the diagnostics it names', () => {
  assert.deepEqual(applyAllowance('node16', known, sample), {
    allowed: 4,
    rest: [],
    stale: [],
  });
  const other = [
    // Another identifier, another code, another file: none is allowed.
    duplicate('.d.ts', 'eventStream'),
    `${responses}.d.ts(13,13): error TS2717: Duplicate identifier 'contentType'.`,
    "node_modules/@ahoo-wang/fetcher/dist/index.d.cts(1,1): error TS2300: Duplicate identifier 'contentType'.",
  ];
  assert.deepEqual(
    applyAllowance('nodenext', [...known, ...other], sample).rest,
    other,
  );
});

test('an allowance that matches nothing is stale', () => {
  const { allowed, rest, stale } = applyAllowance(
    'node16',
    known.slice(1),
    sample,
  );
  assert.equal(allowed, 3);
  assert.deepEqual(rest, []);
  assert.deepEqual(stale, [
    `TS2300 contentType in ${responses}.d.ts no longer appears; remove its allowance`,
  ]);
  // bundler compiles ESM only and has no allowance.
  assert.deepEqual(applyAllowance('bundler', []), {
    allowed: 0,
    rest: [],
    stale: [],
  });
  assert.deepEqual(applyAllowance('bundler', known).rest, known);
});

const workspaceYaml = readFileSync(join(ROOT, 'pnpm-workspace.yaml'), 'utf8');

/** Every `node .github/scripts/<script>` invocation of a workflow, as its arguments. */
function invocations(workflow, script) {
  const text = readFileSync(join(ROOT, '.github/workflows', workflow), 'utf8');
  return [
    ...text.matchAll(
      new RegExp(
        `node \\.github/scripts/${script.replace('.', '\\.')}([^\\n]*)`,
        'g',
      ),
    ),
  ].map(([, rest]) =>
    rest
      .trim()
      .split(/\s+/)
      .filter(Boolean)
      .map(arg => arg.replace(/^"|"$/g, '')),
  );
}

test("CI's and the release's package checks install the fetcher peers they did before --fetcher", () => {
  const runs = [
    ...invocations('ci.yml', 'package-check.mjs'),
    ...invocations('package-deploy.yml', 'package-check.mjs'),
  ];
  // The package job, the floor job, the release's tarball and registry checks.
  assert.deepEqual(runs, [
    [],
    ['--fetcher-floor'],
    ['--tarballs', '$RUNNER_TEMP/npm-tarballs', '--only', 'static'],
    ['--tarballs', '$RUNNER_TEMP/npm-tarballs', '--only', 'consumer'],
    ['--registry'],
  ]);
  for (const args of runs)
    assert.deepEqual(
      fetcherPeers(args, workspaceYaml),
      args.includes('--fetcher-floor') ? floorPeers(workspaceYaml) : [],
      args.join(' '),
    );
  assert.deepEqual(floorPeers(workspaceYaml), [
    '@ahoo-wang/fetcher@5.1.5',
    '@ahoo-wang/fetcher-decorator@5.1.5',
    '@ahoo-wang/fetcher-eventstream@5.1.5',
  ]);
});

test('--fetcher <version> installs every fetcher peer at that version', () => {
  assert.deepEqual(fetcherPeers(['--fetcher', '6.1.1'], workspaceYaml), [
    '@ahoo-wang/fetcher@6.1.1',
    '@ahoo-wang/fetcher-decorator@6.1.1',
    '@ahoo-wang/fetcher-eventstream@6.1.1',
  ]);
  assert.deepEqual(
    fetcherPeers(
      ['--tarballs', 'dir', '--fetcher', '8.0.0-rc.1'],
      workspaceYaml,
    ),
    [
      '@ahoo-wang/fetcher@8.0.0-rc.1',
      '@ahoo-wang/fetcher-decorator@8.0.0-rc.1',
      '@ahoo-wang/fetcher-eventstream@8.0.0-rc.1',
    ],
  );
});

test('--fetcher without an exact version, or beside --fetcher-floor, is refused', () => {
  for (const args of [
    ['--fetcher'],
    ['--fetcher', '--registry'],
    ['--fetcher', 'latest-6'],
    ['--fetcher', '^6.1.1'],
  ])
    assert.throws(
      () => fetcherPeers(args, workspaceYaml),
      /--fetcher takes an exact fetcher version/,
      args.join(' '),
    );
  assert.throws(
    () =>
      fetcherPeers(['--fetcher', '6.1.1', '--fetcher-floor'], workspaceYaml),
    /pass one/,
  );
});

test('--only runs the static checks or the consumer, never both apart from no --only', () => {
  assert.deepEqual(checkParts([]), { static: true, consumer: true });
  assert.deepEqual(checkParts(['--tarballs', 'dir', '--only', 'static']), {
    static: true,
    consumer: false,
  });
  assert.deepEqual(checkParts(['--only', 'consumer', '--tarballs', 'dir']), {
    static: false,
    consumer: true,
  });
  for (const args of [
    ['--only'],
    ['--only', 'publint'],
    ['--only', '--registry'],
  ])
    assert.throws(
      () => checkParts(args),
      /--only takes static/,
      args.join(' '),
    );
  assert.throws(
    () => checkParts(['--registry', '--only', 'consumer']),
    /--registry checks only the consumer/,
  );
});

/**
 * A workflow's jobs, read from its text: each job's lines (comments left out),
 * its direct needs and its steps.
 */
function workflowJobs(file) {
  const text = readFileSync(join(ROOT, '.github/workflows', file), 'utf8');
  return Object.fromEntries(
    [
      ...text
        .slice(text.indexOf('\njobs:\n'))
        // A job's name may carry a comment; its lines are indented by four or
        // more, and a comment line inside it may be indented by anything.
        .matchAll(/^ {2}([\w-]+):[ \t]*(?:#.*)?\n((?:(?: {4}.*| *#.*)?\n)+)/gm),
    ].map(([, name, lines]) => {
      // Comments are not what a job does.
      const body = lines.replace(/^ *#.*\n/gm, '');
      // `needs: x`, `needs: [a, b]` (on one line or over several), or a block
      // list (`- a`).
      const needs =
        /^ {4}needs:(?:\s*\[([^\]]*)\]|[ \t]*([\w-]+)[ \t]*$|[ \t]*\n((?: {6}- .*\n)+))/m.exec(
          body,
        );
      return [
        name,
        {
          body,
          needs: needs
            ? (needs[1] ?? needs[2] ?? needs[3].replace(/^ {6}- /gm, ','))
                .split(/[,\n]/)
                .map(need => need.trim())
                .filter(Boolean)
            : [],
          steps: body.split(/^ {6}- /m).slice(1),
        },
      ];
    }),
  );
}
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
/**
 * A `permissions:` key's value at `indent` (a job's: 4; the workflow's: 0),
 * on its line and the lines below it, without trailing comments; undefined
 * when the key is absent.
 */
function permissionsOf(text, indent) {
  const block = new RegExp(
    `^ {${indent}}permissions:(.*(?:\\n {${indent + 2},}\\S.*)*)`,
    'm',
  ).exec(text);
  return block?.[1].replace(/[ \t]+#.*$/gm, '');
}
/**
 * Whether a job's token can change something: it holds a secret or the
 * inherited secrets, or is granted a write in any form (`contents: write`,
 * `id-token: write`, `write-all`, a flow mapping).
 */
const canWrite = body =>
  /secrets[.:]/.test(body) || /write/.test(permissionsOf(body, 4) ?? '');
/**
 * The writers of a workflow's jobs (in the release workflow: the holders,
 * admission, release-notes, and the callers of image-deploy.yml and
 * chart-deploy.yml).
 */
const writersOf = workflow =>
  Object.keys(workflow).filter(name => canWrite(workflow[name].body));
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

/** Every workflow of the repository. */
const WORKFLOWS = readdirSync(join(ROOT, '.github/workflows'))
  .filter(file => /\.ya?ml$/.test(file))
  .sort();

/**
 * The jobs the no-cache rule leaves out, each with why. A job is named here,
 * never left out of the rule silently.
 */
const CACHE_EXCEPTIONS = Object.fromEntries(
  ['check', 'integration', 'unit', 'view-engine', 'view-engine-shard'].map(
    name => [
      `ci.yml:${name}`,
      "builds the coverage reports ci.yml's coverage job uploads to Codecov, with an id-token that reaches Codecov alone: coverage data an informational Codecov shows, not a package, an image or a page, while a cold build here would slow every pull request (see #8470 for these jobs' own verdict)",
    ],
  ),
);

/**
 * The actions a job under the no-cache rule may use, by name and never by
 * pinned SHA (Renovate bumps the SHAs every week and its pull requests merge
 * untouched), each with the inputs that govern its caching: the value an
 * input must have, or `null` for one it must not set. An action not listed
 * fails the row, so a new one is read before it is used; a listed one's
 * inputs are read again at its next major bump (Renovate's majors wait for
 * approval).
 */
const CACHE_INPUTS = {
  'actions/checkout': {},
  'actions/configure-pages': {},
  'actions/deploy-pages': {},
  'actions/download-artifact': {},
  'actions/labeler': {},
  'actions/setup-java': { cache: null },
  // Caches by itself for an npm `packageManager` unless this is false.
  'actions/setup-node': { cache: null, 'package-manager-cache': 'false' },
  'actions/upload-artifact': {},
  'actions/upload-pages-artifact': {},
  // The runner's local tool cache only.
  'azure/setup-helm': {},
  'codecov/codecov-action': {},
  'docker/build-push-action': { 'cache-from': null, 'cache-to': null },
  'docker/login-action': {},
  'docker/metadata-action': {},
  // Both cache in the Actions cache by default.
  'docker/setup-buildx-action': { 'cache-binary': 'false' },
  'docker/setup-qemu-action': { 'cache-image': 'false' },
  'gradle/actions/dependency-submission': { 'cache-disabled': 'true' },
  'gradle/actions/setup-gradle': { 'cache-disabled': 'true' },
  'pnpm/action-setup': { cache: null },
  'renovatebot/github-action': {},
  'wearerequired/git-mirror-action': {},
};

/** A step's action (name without `@ref`) and its `with:` inputs. */
function stepAction(step) {
  const uses = /^(?: {8})?uses:\s*([^@\s]+)@/m.exec(step);
  if (!uses) return undefined;
  const flow = /^ {8}with:[ \t]*(\S.*)$/m.exec(step);
  const block = /^ {8}with:[ \t]*\n((?: {10,}.*\n?)+)/m.exec(step);
  return {
    action: uses[1],
    flow: flow && !flow[1].startsWith('#') ? flow[1] : undefined,
    inputs: Object.fromEntries(
      [
        ...(block?.[1] ?? '').matchAll(
          /^ {10}([\w-]+):[ \t]*(.*?)[ \t]*(?:#.*)?$/gm,
        ),
      ].map(([, key, value]) => [key, value.replace(/^(['"])(.*)\1$/, '$2')]),
    ),
  };
}

/**
 * The jobs that must restore no cache: every job of every workflow that
 * holds a secret or can write, and every job whose artifact such a job
 * downloads, followed back through the jobs that feed it.
 */
function noCacheJobs() {
  const names = new Set();
  const downloads = step => /actions\/download-artifact@/.test(step);
  const uploads = step => /actions\/upload-artifact@/.test(step);
  for (const file of WORKFLOWS) {
    const workflow = workflowJobs(file);
    const feeders = name => {
      if (!workflow[name].steps.some(downloads)) return;
      for (const need of workflow[name].needs)
        if (
          workflow[need]?.steps.some(uploads) &&
          !names.has(`${file}:${need}`)
        ) {
          names.add(`${file}:${need}`);
          feeders(need);
        }
    };
    for (const name of writersOf(workflow)) {
      names.add(`${file}:${name}`);
      feeders(name);
    }
  }
  return [...names].sort();
}

test('every workflow is read whole: each job, its needs and its permissions', () => {
  for (const file of WORKFLOWS) {
    const text = readFileSync(join(ROOT, '.github/workflows', file), 'utf8');
    const block = text.slice(text.indexOf('\njobs:\n') + '\njobs:\n'.length);
    // The jobs sit two spaces in, and every one of them is parsed.
    const first = /^( *)[\w-]+:/m.exec(block);
    assert.equal(first?.[1], '  ', `${file}: jobs are not two spaces in`);
    const workflow = workflowJobs(file);
    assert.deepEqual(
      Object.keys(workflow),
      [...block.matchAll(/^ {2}([\w-]+):/gm)].map(([, name]) => name),
      file,
    );
    for (const [name, { body, needs }] of Object.entries(workflow)) {
      // Every need names a job of the workflow.
      for (const need of needs)
        assert.ok(need in workflow, `${file}: ${name} needs ${need}`);
      // A job with no permissions of its own takes the workflow's, or with
      // none there the repository's default token, which may write: so it
      // sits in a workflow whose permissions grant no write.
      if (permissionsOf(body, 4) === undefined) {
        const top = permissionsOf(text, 0);
        assert.ok(
          top !== undefined,
          `${file}: ${name} takes the default token`,
        );
        assert.doesNotMatch(top, /write/, `${file}: ${name}`);
      }
    }
  }
});

test('a job that holds a secret or can write, or builds what one publishes, restores no cache', () => {
  // A job that runs unpinned code (npm-check in a release; the package and
  // fetcher-floor jobs of ci.yml, on main and on the tag admission
  // dispatches) can save a cache entry in its ref's scope with the run's own
  // token. A restore on a tag falls back to the default branch's scope, and
  // on main reads main's: read-only only stops a job saving, never restoring.
  // A restored Gradle home, build cache, pnpm store or docker image would
  // then run beside a credential, or reach what is published or deployed.
  const held = noCacheJobs();
  assert.deepEqual(held, [
    'chart-deploy.yml:chart-deploy',
    'ci.yml:check',
    'ci.yml:coverage',
    'ci.yml:integration',
    'ci.yml:unit',
    'ci.yml:view-engine',
    'ci.yml:view-engine-shard',
    'dependency-submission.yml:submit',
    'documentation-deploy.yml:assemble-and-deploy',
    'documentation-deploy.yml:dokka',
    'documentation-deploy.yml:site',
    'documentation-deploy.yml:site-9x',
    'gitee-sync.yml:build',
    'image-deploy.yml:image-deploy',
    'nightly-issues.yml:report',
    'nightly.yml:dispatch',
    'package-deploy.yml:admission',
    'package-deploy.yml:central-deploy',
    'package-deploy.yml:chart',
    'package-deploy.yml:github-deploy',
    'package-deploy.yml:images',
    'package-deploy.yml:npm-deploy',
    'package-deploy.yml:npm-pack',
    'package-deploy.yml:preflight',
    'package-deploy.yml:release-notes',
    'pr-labeler.yml:breaking',
    'pr-labeler.yml:label',
    'renovate.yml:renovate',
  ]);
  // An exception names a job the rule covers.
  for (const name of Object.keys(CACHE_EXCEPTIONS))
    assert.ok(held.includes(name), `${name}: a stale exception`);
  for (const where of held.filter(name => !(name in CACHE_EXCEPTIONS))) {
    const [file, name] = where.split(':');
    const { body, steps } = workflowJobs(file)[name];
    // The docker layer cache is the same cache service.
    assert.doesNotMatch(body, /type=gha/, where);
    for (const step of steps) {
      const used = stepAction(step);
      if (!used) continue;
      const { action, flow, inputs } = used;
      assert.ok(
        action in CACHE_INPUTS,
        `${where}: ${action} is not in CACHE_INPUTS; read its cache inputs at the pinned SHA and add it`,
      );
      assert.equal(
        flow,
        undefined,
        `${where}: ${action}'s with: in flow style`,
      );
      for (const [input, value] of Object.entries(CACHE_INPUTS[action]))
        assert.equal(
          inputs[input],
          value ?? undefined,
          `${where}: ${action} ${input}`,
        );
    }
  }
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

test('package-check.mjs --tarballs refuses, before its install, a tarball that is not the one packed', () => {
  // Stand-in tarballs for the repository's plan: the refusal comes before
  // publint and before npm install, so nothing reaches a registry.
  const plan = publishPlan();
  const dir = mkdtempSync(join(tmpdir(), 'package-check-cli-'));
  try {
    for (const { name, version } of plan)
      writeFileSync(join(dir, tarballName(name, version)), name);
    const recorded = tarballDigests(dir, plan);
    const { name, version } = plan[0];
    writeFileSync(join(dir, tarballName(name, version)), `${name}, rewritten`);
    const script = fileURLToPath(
      new URL('./package-check.mjs', import.meta.url),
    );
    for (const [part, env, refusal] of [
      ['consumer', recorded, /which are not the ones packed/],
      ['static', recorded, /which are not the ones packed/],
      ['consumer', '', /NPM_TARBALL_SHA256 is not set/],
    ]) {
      const { status, stdout, stderr } = spawnSync(
        process.execPath,
        [script, '--tarballs', dir, '--only', part],
        {
          encoding: 'utf8',
          env: { ...process.env, GITHUB_ACTIONS: '', NPM_TARBALL_SHA256: env },
        },
      );
      assert.notEqual(status, 0, part);
      assert.match(stderr, refusal, part);
      assert.doesNotMatch(stdout, /publint|consumer:/, part);
    }
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
