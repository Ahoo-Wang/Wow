/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import {
  chmodSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import {
  devFetchers,
  fetcherFloor,
  floorCommand,
  lockedFetchers,
  peerFetchers,
  unpinned,
  withFloorOverrides,
} from './fetcher-floor.mjs';
import { floorPeers } from './package-check.mjs';
import { ROOT } from './project-version.mjs';
import { publishedNames } from './publish-npm.mjs';

const workspace = readFileSync(join(ROOT, 'pnpm-workspace.yaml'), 'utf8');

const YAML = `packages:
  - typescript/*

catalogs:
  peers:
    # a comment
    '@ahoo-wang/fetcher': '^5.1.5 || ^6.0.0'
    '@ahoo-wang/fetcher-decorator': '^5.1.5 || ^6.0.0'
    react: ^19.0.0

catalog:
  '@ahoo-wang/fetcher': '^6.0.0'
  '@ahoo-wang/fetcher-openapi': '^6.0.0'
  antd: ^6.6.5
`;

test('the floor is the lower bound of the peers catalog, the same for every fetcher peer', () => {
  assert.deepEqual(peerFetchers(YAML), {
    '@ahoo-wang/fetcher': '^5.1.5 || ^6.0.0',
    '@ahoo-wang/fetcher-decorator': '^5.1.5 || ^6.0.0',
  });
  assert.equal(fetcherFloor(YAML), '5.1.5');
  assert.throws(
    () =>
      fetcherFloor(
        YAML.replace(
          "'@ahoo-wang/fetcher-decorator': '^5.1.5",
          "'@ahoo-wang/fetcher-decorator': '^5.1.4",
        ),
      ),
    /disagree on the floor: 5\.1\.5, 5\.1\.4/,
  );
  assert.throws(
    () => fetcherFloor(YAML.replaceAll("'^5.1.5 || ^6.0.0'", "'*'")),
    /no lower bound in \*/,
  );
});

test('pinning overrides every development fetcher to the floor', () => {
  assert.deepEqual(Object.keys(devFetchers(YAML)), [
    '@ahoo-wang/fetcher',
    '@ahoo-wang/fetcher-openapi',
  ]);
  assert.equal(
    withFloorOverrides(YAML),
    `${YAML}\noverrides:\n  '@ahoo-wang/fetcher': '5.1.5'\n  '@ahoo-wang/fetcher-openapi': '5.1.5'\n`,
  );
  const lockfile = `packages:

  '@ahoo-wang/fetcher-storage@6.0.0':
    resolution: {}

  '@ahoo-wang/fetcher@6.0.0':
    resolution: {}

  antd@6.6.5:
    resolution: {}

snapshots:

  '@ahoo-wang/fetcher-decorator@6.0.0(@ahoo-wang/fetcher@6.0.0)':
    dependencies: {}

  '@ahoo-wang/cosec-fetcher@8.0.0-beta.8(@ahoo-wang/fetcher-storage@6.0.0)':
    dependencies: {}
`;
  // CoSec's client is versioned with CoSec, not with fetcher: not pinned.
  assert.deepEqual(lockedFetchers(lockfile), [
    '@ahoo-wang/fetcher-storage',
    '@ahoo-wang/fetcher',
    '@ahoo-wang/fetcher-decorator',
  ]);
  assert.equal(
    withFloorOverrides(YAML, lockfile),
    `${YAML}\noverrides:\n  '@ahoo-wang/fetcher': '5.1.5'\n  '@ahoo-wang/fetcher-decorator': '5.1.5'\n  '@ahoo-wang/fetcher-openapi': '5.1.5'\n  '@ahoo-wang/fetcher-storage': '5.1.5'\n`,
  );
  // The workspace's own overrides are kept and the floor merged into them.
  assert.equal(
    withFloorOverrides(`${YAML}\noverrides:\n  # pin\n  'a>vite': ^6.4.4\n`),
    `${YAML}\noverrides:\n  '@ahoo-wang/fetcher': '5.1.5'\n  '@ahoo-wang/fetcher-openapi': '5.1.5'\n  # pin\n  'a>vite': ^6.4.4\n`,
  );
  assert.throws(
    () =>
      withFloorOverrides(
        `${YAML}\noverrides:\n  '@ahoo-wang/fetcher': 6.0.0\n`,
      ),
    /the floor job owns those/,
  );
});

test("the workspace's lockfile pins fetcher's packages, and not CoSec's client", () => {
  const lockfile = readFileSync(join(ROOT, 'pnpm-lock.yaml'), 'utf8');
  assert.ok(lockfile.includes("\n  '@ahoo-wang/cosec-fetcher@"));
  const pinned = withFloorOverrides(workspace, lockfile);
  const block = pinned.split(/^overrides:$/m)[1];
  assert.doesNotMatch(block, /cosec-fetcher/);
  for (const name of [
    '@ahoo-wang/fetcher',
    '@ahoo-wang/fetcher-storage',
    '@ahoo-wang/fetcher-eventbus',
  ])
    assert.ok(block.includes(`'${name}': '${fetcherFloor(workspace)}'`), name);
});

test('pinning to a given fetcher, a release candidate the range admits, overrides every fetcher to it', () => {
  assert.equal(
    withFloorOverrides(YAML, '', '8.0.0-rc.1'),
    `${YAML}\noverrides:\n  '@ahoo-wang/fetcher': '8.0.0-rc.1'\n  '@ahoo-wang/fetcher-openapi': '8.0.0-rc.1'\n`,
  );
  assert.deepEqual(floorPeers(YAML, '8.0.0-rc.1'), [
    '@ahoo-wang/fetcher@8.0.0-rc.1',
    '@ahoo-wang/fetcher-decorator@8.0.0-rc.1',
  ]);
  assert.deepEqual(floorPeers(YAML), [
    '@ahoo-wang/fetcher@5.1.5',
    '@ahoo-wang/fetcher-decorator@5.1.5',
  ]);
});

test('the floor merges into the workspace overrides', () => {
  const pinned = withFloorOverrides(workspace);
  assert.equal(pinned.match(/^overrides:$/gm).length, 1);
  const block = pinned.split(/^overrides:$/m)[1];
  for (const name of Object.keys(devFetchers(workspace)))
    assert.ok(block.includes(`'${name}': '${fetcherFloor(workspace)}'`), name);
});

test('the workspace develops above the floor and the consumer check can pin it', () => {
  const floor = fetcherFloor(workspace);
  assert.match(floor, /^\d+\.\d+\.\d+$/);
  // The dev catalog names every fetcher peer, so pinning reaches each.
  for (const name of Object.keys(peerFetchers(workspace)))
    assert.ok(name in devFetchers(workspace), name);
  assert.deepEqual(
    floorPeers(workspace),
    Object.keys(peerFetchers(workspace)).map(name => `${name}@${floor}`),
  );
});

test('verify names every workspace fetcher not on the floor', () => {
  const root = mkdtempSync(join(tmpdir(), 'fetcher-floor-'));
  try {
    const pkg = (name, manifest, installed) => {
      const dir = join(root, 'typescript', name);
      mkdirSync(dir, { recursive: true });
      writeFileSync(join(dir, 'package.json'), JSON.stringify(manifest));
      for (const [dependency, version] of Object.entries(installed)) {
        const target = join(dir, 'node_modules', ...dependency.split('/'));
        mkdirSync(target, { recursive: true });
        writeFileSync(
          join(target, 'package.json'),
          JSON.stringify({ name: dependency, version }),
        );
      }
    };
    pkg(
      'client',
      {
        peerDependencies: { '@ahoo-wang/fetcher': 'catalog:peers' },
        devDependencies: {
          '@ahoo-wang/fetcher': 'catalog:',
          '@ahoo-wang/fetcher-openapi': 'catalog:',
          vitest: 'catalog:',
        },
      },
      { '@ahoo-wang/fetcher': '5.1.5', '@ahoo-wang/fetcher-openapi': '6.0.0' },
    );
    pkg(
      'react',
      { devDependencies: { '@ahoo-wang/fetcher-decorator': 'catalog:' } },
      {},
    );
    mkdirSync(join(root, 'typescript', 'not-a-package'));
    assert.deepEqual(unpinned(root, '5.1.5'), [
      'typescript/client: @ahoo-wang/fetcher-openapi is 6.0.0',
      'typescript/react: @ahoo-wang/fetcher-decorator is not installed',
    ]);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('the fetcher-floor job pins, verifies, tests and smoke-tests the floor, and the gate needs it', () => {
  const workflow = readFileSync(join(ROOT, '.github/workflows/ci.yml'), 'utf8');
  // The job, and the script it runs in run-unpinned.sh's container (#8470).
  const script = readFileSync(
    join(ROOT, '.github/scripts/fetcher-floor-check.sh'),
    'utf8',
  );
  const workflowJob = workflow.slice(
    workflow.indexOf('\n  fetcher-floor:'),
    workflow.indexOf('\n  view-engine-shard:'),
  );
  assert.match(
    workflowJob,
    /^ {4}name: Fetcher floor \(\$\{\{ matrix\.suite \}\}\)$/m,
  );
  assert.match(
    workflowJob,
    /^ {4}strategy:\n {6}fail-fast: false\n {6}matrix:\n {8}suite: \[generator, others\]$/m,
  );
  const job = workflowJob + script;
  assert.match(
    job,
    /^ {10}\.github\/scripts\/run-unpinned\.sh [^\n]*\\\n {12}-- bash \.github\/scripts\/fetcher-floor-check\.sh "\$\{\{ matrix\.suite \}\}"$/m,
  );
  const steps = [
    'node .github/scripts/fetcher-floor.mjs pin',
    'pnpm install --no-frozen-lockfile',
    'node .github/scripts/fetcher-floor.mjs verify',
    'test',
    'node .github/scripts/package-check.mjs --fetcher-floor',
  ];
  let at = 0;
  for (const step of steps) {
    const found = job.indexOf(step, at);
    assert.ok(found > at, `fetcher-floor runs ${step} in order`);
    at = found;
  }
  for (const pkg of [
    'wow-client',
    'wow-react',
    'wow-generator',
    'wow-view-store',
    'wow-ai-tools',
  ])
    assert.match(job, new RegExp(pkg), pkg);
  const gate = workflow.slice(workflow.indexOf('\n  ci-gate:'));
  assert.match(gate, /^\s+fetcher-floor,$/m);
});

const FLOOR_SCRIPT = join(ROOT, '.github/scripts/fetcher-floor-check.sh');

/** Runs fetcher-floor-check.sh with stub corepack/node/pnpm binaries that record every invocation. */
function runFloorScript(args = []) {
  const dir = mkdtempSync(join(tmpdir(), 'fetcher-floor-check-'));
  try {
    const bin = join(dir, 'bin');
    const home = join(dir, 'home');
    const log = join(dir, 'commands.log');
    const publishedFile = join(dir, 'published.txt');
    mkdirSync(bin);
    mkdirSync(home);
    writeFileSync(publishedFile, `${publishedNames().join('\n')}\n`);
    const recorder = name => `#!/usr/bin/env bash
printf '%s' ${JSON.stringify(name)} >> ${JSON.stringify(log)}
for arg in "$@"; do
  printf '\\t%s' "$arg" >> ${JSON.stringify(log)}
done
printf '\\n' >> ${JSON.stringify(log)}
`;
    writeFileSync(join(bin, 'corepack'), recorder('corepack'));
    writeFileSync(join(bin, 'pnpm'), recorder('pnpm'));
    writeFileSync(
      join(bin, 'node'),
      `${recorder('node')}if [ "\${1:-}" = ".github/scripts/publish-npm.mjs" ] && [ "\${2:-}" = "--list" ]; then
  cat ${JSON.stringify(publishedFile)}
fi
`,
    );
    for (const tool of ['corepack', 'pnpm', 'node'])
      chmodSync(join(bin, tool), 0o755);
    const result = spawnSync('bash', [FLOOR_SCRIPT, ...args], {
      encoding: 'utf8',
      env: {
        PATH: `${bin}:/usr/bin:/bin`,
        HOME: home,
      },
    });
    const commands = existsSync(log)
      ? readFileSync(log, 'utf8')
          .trimEnd()
          .split('\n')
          .filter(Boolean)
          .map(line =>
            line.split('\t').map(arg => arg.replaceAll(home, '$HOME')),
          )
      : [];
    return { ...result, commands };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

/** Extracts every `--filter <pkg>` value from a recorded `pnpm` invocation. */
function pnpmFilters(command) {
  const filters = [];
  for (let i = 0; i < command.length; i++)
    if (command[i] === '--filter') filters.push(command[i + 1]);
  return filters;
}

test('fetcher-floor-check.sh partitions tests across generator and others with exact parity to all', () => {
  const expectedPublished = publishedNames();
  const generator = runFloorScript(['generator']);
  const others = runFloorScript(['others']);
  const all = runFloorScript(['all']);
  const defaulted = runFloorScript();

  for (const [label, run] of [
    ['generator', generator],
    ['others', others],
    ['all', all],
    ['default', defaulted],
  ])
    assert.equal(run.status, 0, `${label}: ${run.stderr}`);

  assert.deepEqual(defaulted.commands, all.commands);

  const testCommand = commands =>
    commands.find(cmd => cmd[0] === 'pnpm' && cmd.at(-1) === 'test');
  const buildCommand = commands =>
    commands.find(cmd => cmd[0] === 'pnpm' && cmd.at(-1) === 'build');
  const packageCheckIndex = commands =>
    commands.findIndex(
      cmd =>
        cmd[0] === 'node' &&
        cmd[1] === '.github/scripts/package-check.mjs' &&
        cmd[2] === '--fetcher-floor',
    );

  // Every leg pins, installs, verifies, builds, and runs tests serially (#10203).
  for (const [label, run] of [
    ['generator', generator],
    ['others', others],
    ['all', all],
  ]) {
    const pinIdx = run.commands.findIndex(
      cmd =>
        cmd[0] === 'node' &&
        cmd[1] === '.github/scripts/fetcher-floor.mjs' &&
        cmd[2] === 'pin',
    );
    const installIdx = run.commands.findIndex(
      cmd =>
        cmd[0] === 'pnpm' &&
        cmd[1] === 'install' &&
        cmd[2] === '--no-frozen-lockfile',
    );
    const verifyIdx = run.commands.findIndex(
      cmd =>
        cmd[0] === 'node' &&
        cmd[1] === '.github/scripts/fetcher-floor.mjs' &&
        cmd[2] === 'verify',
    );
    const buildIdx = run.commands.indexOf(buildCommand(run.commands));
    const testIdx = run.commands.indexOf(testCommand(run.commands));
    assert.ok(pinIdx >= 0, `${label}: runs pin`);
    assert.ok(installIdx > pinIdx, `${label}: runs install after pin`);
    assert.ok(verifyIdx > installIdx, `${label}: runs verify after install`);
    assert.ok(buildIdx > verifyIdx, `${label}: runs build after verify`);
    assert.ok(testIdx > buildIdx, `${label}: runs test after build`);
    assert.ok(
      testCommand(run.commands).includes('--workspace-concurrency=1'),
      `${label}: keeps --workspace-concurrency=1`,
    );
  }

  // generator builds only wow-generator and its deps, and skips package-check.
  assert.deepEqual(pnpmFilters(buildCommand(generator.commands)), [
    '@ahoo-wang/wow-generator...',
  ]);
  assert.equal(packageCheckIndex(generator.commands), -1);

  // others and all build every published package and run package-check after tests.
  for (const [label, run] of [
    ['others', others],
    ['all', all],
  ]) {
    assert.deepEqual(
      pnpmFilters(buildCommand(run.commands)),
      expectedPublished.map(name => `${name}...`),
      `${label}: builds every published package`,
    );
    const testIdx = run.commands.indexOf(testCommand(run.commands));
    const checkIdx = packageCheckIndex(run.commands);
    assert.ok(checkIdx > testIdx, `${label}: runs package-check after test`);
  }

  const generatorPkgs = pnpmFilters(testCommand(generator.commands));
  const othersPkgs = pnpmFilters(testCommand(others.commands));
  const allPkgs = pnpmFilters(testCommand(all.commands));

  assert.deepEqual(generatorPkgs, ['@ahoo-wang/wow-generator']);
  assert.deepEqual(
    generatorPkgs.filter(pkg => othersPkgs.includes(pkg)),
    [],
    'generator and others suites must be disjoint',
  );
  assert.deepEqual(
    [...generatorPkgs, ...othersPkgs].sort(),
    [...allPkgs].sort(),
    'generator U others must match all with zero packages dropped',
  );
  assert.deepEqual([...allPkgs].sort(), [
    '@ahoo-wang/wow-ai-tools',
    '@ahoo-wang/wow-client',
    '@ahoo-wang/wow-generator',
    '@ahoo-wang/wow-react',
    '@ahoo-wang/wow-view-store',
  ]);
});

test('fetcher-floor-check.sh refuses an unknown suite or extra arguments before touching the workspace', () => {
  for (const args of [['unknown'], [''], ['generator', 'others'], ['--all']]) {
    const { status, stderr, commands } = runFloorScript(args);
    assert.equal(status, 2, `args=${JSON.stringify(args)}`);
    assert.match(
      stderr,
      /Usage: fetcher-floor-check\.sh \[all\|generator\|others\]/,
      `args=${JSON.stringify(args)}`,
    );
    assert.deepEqual(
      commands,
      [],
      `must not run any command for args=${JSON.stringify(args)}`,
    );
  }
});

test("the fetcher-floor job's pin and verify, given no version, act on the floor as before", () => {
  const ci =
    readFileSync(join(ROOT, '.github/workflows/ci.yml'), 'utf8') +
    readFileSync(join(ROOT, '.github/scripts/fetcher-floor-check.sh'), 'utf8');
  const runs = [
    ...ci.matchAll(/node \.github\/scripts\/fetcher-floor\.mjs([^\n]*)/g),
  ].map(([, rest]) => rest.trim().split(/\s+/));
  assert.deepEqual(runs, [['pin'], ['verify']]);
  for (const args of runs)
    assert.deepEqual(floorCommand(args, workspace), {
      command: args[0],
      version: fetcherFloor(workspace),
    });
  assert.equal(
    withFloorOverrides(YAML, '', floorCommand(['pin'], YAML).version),
    withFloorOverrides(YAML),
  );
});

test('pin and verify take an exact fetcher version', () => {
  assert.deepEqual(floorCommand(['pin', '6.1.1'], YAML), {
    command: 'pin',
    version: '6.1.1',
  });
  assert.deepEqual(floorCommand(['verify', '8.0.0-rc.1'], YAML), {
    command: 'verify',
    version: '8.0.0-rc.1',
  });
});

test('another command, a version that is a range or a tag, or a third argument is refused with the usage', () => {
  for (const args of [
    [],
    ['pinn'],
    ['pin', 'latest-6'],
    ['pin', '^6.1.1'],
    ['verify', '6.1'],
    ['pin', '6.1.1', '8.0.0'],
  ])
    assert.throws(
      () => floorCommand(args, YAML),
      /Usage: fetcher-floor\.mjs pin\|verify \[version\]/,
      args.join(' '),
    );
});
