/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join, posix } from 'node:path';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';
import { trackedFiles } from './repo-hygiene.mjs';

const read = file => readFileSync(join(ROOT, file), 'utf8');
const TRACKED = trackedFiles();
const LOCKFILE = 'pnpm-lock.yaml';
const COMMIT = 'a'.repeat(40);
const HASH = 'a'.repeat(64);
// ---- What the whole lockfile of pnpm may take in ----

// Whoever reviews a lockfile easily misses one line of thousands, and GitHub
// gives no patch of a large one. So the whole file is held here: each of its
// lines is one of these, and any other is a problem.

const NAME = String.raw`(?:@[\w.-]+/)?[\w.-]+`;
/** One version of the registry, with the peers it runs with, and a range. */
const ONE = String.raw`\d+\.\d+\.\d+(?:[-+][\w.+-]+)?`;
const RESOLVED = String.raw`${ONE}(?:\([\w@/.+()-]+\))?`;
const RANGE = String.raw`[~^<>=]*${ONE}(?: (?:\|\| )?[~^<>=]*${ONE})*`;

/** The pattern of a line: its indent, its key, and its value if it has one. */
const entry = (indent, key, value) => {
  const quotable = words => `(?:${words}|'(?:${words})')`;
  const after = value === undefined ? '' : ` ${quotable(value)}`;
  return new RegExp(`^ {${indent}}${quotable(key)}:${after}$`);
};

const LOCK_HEAD = [
  "lockfileVersion: '9.0'",
  'settings:',
  '  autoInstallPeers: true',
  '  excludeLinksFromLockfile: false',
];
const RESOLUTION = /^ {4}resolution: \{integrity: sha512-[\w+/]{86}==\}$/;
/** What may stand below each of the other keys at the top, in their order. */
const LOCKED = new Map([
  [
    'catalogs:',
    [
      entry(2, String.raw`[\w-]+`),
      entry(4, NAME),
      entry(6, 'specifier', RANGE),
      entry(6, 'version', ONE),
    ],
  ],
  [
    'overrides:',
    [
      entry(
        2,
        String.raw`[\w@/.<>=^~| -]+`,
        String.raw`[~^]?${ONE}(?: \|\| [~^]?${ONE})*`,
      ),
    ],
  ],
  [
    'importers:',
    [
      entry(2, String.raw`[\w./-]+`),
      entry(4, 'dependencies|devDependencies|optionalDependencies'),
      entry(6, NAME),
      entry(8, 'specifier', `catalog:(?:peers)?|workspace:[*~^]|${RANGE}`),
      // A link leads to the workspace's package of that name: see below.
      entry(8, 'version', String.raw`${RESOLVED}|link:\.\.(?:/[\w.-]+)+`),
    ],
  ],
  [
    'packages:',
    [
      entry(2, `${NAME}@${ONE}`),
      RESOLUTION,
      /^ {4}(?:bundledDependencies|cpu|deprecated|engines|hasBin|libc|os|peerDependencies|peerDependenciesMeta):/,
      /^ {6}/,
    ],
  ],
  [
    'snapshots:',
    [
      entry(2, `${NAME}@${RESOLVED}`),
      entry(2, `${NAME}@${RESOLVED}`, String.raw`\{\}`),
      entry(4, 'dependencies|optionalDependencies|transitivePeerDependencies'),
      entry(4, 'optional', 'true'),
      entry(6, NAME, RESOLVED),
      new RegExp(`^ {6}- (?:${NAME}|'${NAME}')$`),
    ],
  ],
]);

/**
 * The directories that a pnpm-workspace.yaml names, up to its next key at the
 * top. An exclusion, or any other form this does not know, throws, rather than
 * let a link through.
 */
function workspaceDirectories(manifest) {
  const lines = manifest.split('\n');
  const start = lines.indexOf('packages:') + 1;
  assert.ok(start > 0, 'pnpm-workspace.yaml: no line is `packages:`');
  const end = lines.findIndex((line, n) => n >= start && /^[^\s#-]/.test(line));
  return lines
    .slice(start, end < 0 ? undefined : end)
    .filter(line => !/^\s*(?:#|$)/.test(line))
    .map(line => {
      const [, directory] = /^ {2}- ([\w./*-]+)$/.exec(line) ?? [];
      assert.ok(directory, `pnpm-workspace.yaml: not a directory: ${line}`);
      return directory;
    });
}
const MEMBERS = workspaceDirectories(read('pnpm-workspace.yaml'));
const MANIFESTS = MEMBERS.map(directory => {
  const path = directory.replaceAll('.', '\\.').replaceAll('*', '[^/]+');
  return new RegExp(`^${path}/package\\.json$`);
});
/** The name of each package of the workspace, by its directory. */
const WORKSPACE_PACKAGES = new Map();
for (const file of TRACKED)
  if (MANIFESTS.some(pattern => pattern.test(file)))
    WORKSPACE_PACKAGES.set(posix.dirname(file), JSON.parse(read(file)).name);

/**
 * The lines of a lockfile that take something from elsewhere than the registry,
 * by its hash, or this workspace, by its name, and those that change how pnpm
 * reads it.
 */
function lockfileProblems(text) {
  const lines = text.split('\n').filter(line => line !== '');
  const rest = lines.splice(LOCK_HEAD.length);
  const problems = lines.filter((line, n) => line !== LOCK_HEAD[n]);
  const keys = [];
  let importer = '';
  let dep = '';
  for (const [n, line] of rest.entries()) {
    if (/^\S/.test(line)) {
      keys.push(line);
      importer = dep = '';
      continue;
    }
    const key = keys.at(-1);
    if (key === 'importers:') {
      const [, indent, name] = /^( {2,6})'?([^\s':]+)'?:$/.exec(line) ?? [];
      if (indent?.length === 2) importer = name;
      if (indent) dep = indent.length === 6 ? name : '';
    }
    const [, link] = /: '?link:([^']+)/.exec(line) ?? [];
    if (
      !LOCKED.get(key)?.some(pattern => pattern.test(line)) ||
      (link && WORKSPACE_PACKAGES.get(posix.join(importer, link)) !== dep) ||
      // Each package has its hash, right below its name.
      (key === 'packages:' &&
        /^ {2}\S/.test(line) &&
        !RESOLUTION.test(rest[n + 1]))
    )
      problems.push(line);
  }
  if (keys.join() !== [...LOCKED.keys()].join()) problems.push(keys.join());
  return problems;
}

test('the lockfile takes every package from the registry, by its hash, or from the workspace', () => {
  const lockfile = read(LOCKFILE);
  assert.ok(lockfile.match(/^ {4}resolution: /gm).length > 1000);
  assert.deepEqual(lockfileProblems(lockfile), []);
});

const DISPATCHER = '.github/gcp-ci/dispatcher';

test('the packages a lockfile may link to are those of the workspace', () => {
  assert.ok(WORKSPACE_PACKAGES.size > 0);
  assert.equal(
    WORKSPACE_PACKAGES.get('typescript/wow-client'),
    '@ahoo-wang/wow-client',
  );
  assert.ok(TRACKED.includes(`${DISPATCHER}/package.json`));
  assert.ok(!WORKSPACE_PACKAGES.has(DISPATCHER));
});

test('a workspace that names its packages in a form not known here is refused', () => {
  const directories = (...lines) =>
    workspaceDirectories(['packages:', ...lines].join('\n'));
  assert.deepEqual(
    directories(
      '  - typescript/*',
      '',
      '  # The site.',
      '# And its pages.',
      '  - documentation',
      '',
      'allowBuilds:',
      '  esbuild: true',
    ),
    ['typescript/*', 'documentation'],
  );
  // Without a key after it, too.
  assert.deepEqual(directories('  - a', '', '  - b'), ['a', 'b']);
  for (const entry of [
    "  - '!typescript/wow-view-store'",
    '  - "!typescript/wow-view-store"',
    "  - 'documentation'",
    '  - documentation # the site',
    '    - documentation',
    '- documentation',
  ])
    for (const between of [[], [''], ['', '# The site.']])
      assert.throws(
        () => directories('  - typescript/*', ...between, entry, 'catalog:'),
        /not a directory: /,
        [...between, entry].join('\n'),
      );
  assert.throws(() => workspaceDirectories("packages: ['a']"), /no line is/);
});

test('a lockfile that takes a package from elsewhere is told', () => {
  const SOUND = `${LOCK_HEAD.join('\n')}

catalogs:
  default:
    react:
      specifier: ^19.3.0
      version: 19.3.1

overrides:
  undici@>=7.0.0 <7.30.1: ^7.30.5

importers:

  typescript/wow-react:
    dependencies:
      '@ahoo-wang/wow-client':
        specifier: workspace:~
        version: link:../wow-client
      react:
        specifier: 'catalog:'
        version: 19.3.1(scheduler@0.28.0)

packages:

  react@19.3.1:
    resolution: {integrity: sha512-${'a'.repeat(86)}==}
    engines: {node: '>=0.10.0'}

snapshots:

  react@19.3.1(scheduler@0.28.0):
    dependencies:
      scheduler: 0.28.0
    optionalDependencies:
      fsevents: 2.3.3
`;
  assert.deepEqual(lockfileProblems(SOUND), []);
  /** What is told once a line of it has become another. */
  const told = (line, ...others) => {
    assert.equal(SOUND.split(`\n${line}\n`).length, 2, line);
    return lockfileProblems(
      SOUND.replace(`\n${line}\n`, () => `\n${others.join('\n')}\n`),
    );
  };

  const WORKSPACE = 'link:../wow-client';
  const LINKED = `        version: ${WORKSPACE}`;
  for (const line of [
    '      specifier: ^19.3.0',
    '      version: 19.3.1',
    '  undici@>=7.0.0 <7.30.1: ^7.30.5',
    "        specifier: 'catalog:'",
    '        version: 19.3.1(scheduler@0.28.0)',
    LINKED,
    '      scheduler: 0.28.0',
    '      fsevents: 2.3.3',
  ])
    for (const address of [
      // Only what a package of the workspace resolves to is a link.
      ...(line.startsWith('        version:') ? [] : [WORKSPACE]),
      'link:../evil',
      'link:../../../wow-client',
      'link:/evil',
      'link:.',
      'file:../evil.tgz',
      'http://evil.example/evil.tgz',
      'https://evil.example/evil.tgz',
      'git://evil.example/evil.git',
      'git+https://evil.example/evil.git',
      'git+ssh://git@evil.example/evil.git',
      'github:evil/evil',
      'https://codeload.github.com/evil/evil/tar.gz/1.0.0',
      'npm:evil@1.0.0',
      'evil@1.0.0',
      'latest',
      '1.0',
    ])
      for (const value of [address, `'${address}'`]) {
        const changed = line.replace(/: .*$/, () => `: ${value}`);
        assert.deepEqual(told(line, changed), [changed]);
      }

  /** What is told of a dependency of typescript/wow-react that is a link. */
  const linked = (name, link) =>
    told(
      `      '@ahoo-wang/wow-client':\n        specifier: workspace:~\n${LINKED}`,
      `      '${name}':`,
      '        specifier: workspace:~',
      `        version: link:${link}`,
    );
  const { name: dispatcher } = JSON.parse(read(`${DISPATCHER}/package.json`));
  assert.deepEqual(
    linked('@ahoo-wang/wow-view-store', '../wow-view-store'),
    [],
  );
  for (const [name, link] of [
    // In the repository, and yet no package of the workspace.
    ['@ahoo-wang/wow-client', `../../${DISPATCHER}`],
    [dispatcher, `../../${DISPATCHER}`],
    // A package of the workspace, and yet another one.
    ['@ahoo-wang/wow-client', '../wow-react'],
    ['@ahoo-wang/wow-client', '../wow-view-store'],
    ['@ahoo-wang/wow-view-store', '../wow-client'],
  ])
    assert.deepEqual(
      linked(name, link),
      [`        version: link:${link}`],
      `${name} at ${link}`,
    );

  const HASHED = `    resolution: {integrity: sha512-${'a'.repeat(86)}==}`;
  for (const [what, line, ...others] of [
    ['a setting', LOCK_HEAD[2], '  autoInstallPeers: false'],
    ['a setting that goes', LOCK_HEAD[3]],
    ['a new setting', LOCK_HEAD[3], LOCK_HEAD[3], '  dedupePeers: true'],
    [
      'patches of packages',
      'overrides:',
      'patchedDependencies:',
      `  react@19.3.1: ${HASH}`,
      'overrides:',
    ],
    ['a hook', 'overrides:', 'pnpmfileChecksum: a', 'overrides:'],
    ['a key in quotes', 'packages:', "'packages':"],
    ['a key twice', 'packages:', 'packages:', 'packages:'],
    ['a key that goes', 'overrides:'],
    ['a tarball', HASHED, '    resolution: {tarball: https://evil.example/x}'],
    [
      'a tarball beside a hash',
      HASHED,
      HASHED.replace('}', ', tarball: https://evil.example/x}'),
    ],
    [
      'a tarball below its key',
      HASHED,
      '    resolution:',
      '      tarball: https://evil.example/x',
    ],
    [
      'a repository',
      HASHED,
      `    resolution: {commit: ${COMMIT}, repo: https://evil.example/x, type: git}`,
    ],
    [
      'a directory',
      HASHED,
      '    resolution: {directory: ../x, type: directory}',
    ],
    ['a weaker hash', HASHED, '    resolution: {integrity: sha1-aaaa}'],
    ['no hash', HASHED],
    [
      'a package by its address',
      '  react@19.3.1:',
      '  react@https://evil.example/x:',
    ],
    ['a package of another name', HASHED, HASHED, '    name: evil'],
    [
      'a range without a version',
      '      specifier: ^19.3.0',
      "      specifier: '*'",
    ],
    [
      'a dependency in braces',
      '      scheduler: 0.28.0',
      '      scheduler: {version: 0.28.0}',
    ],
  ])
    assert.notDeepEqual(told(line, ...others), [], what);
});
