/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { execFileSync } from 'node:child_process';
import {
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import {
  FETCHER_VERSION,
  fetcherFloor,
  peerFetchers,
} from './fetcher-floor.mjs';
import { ROOT, readProjectVersion } from './project-version.mjs';
import {
  distLabelImportCollisions,
  formatLabelImportCollisions,
} from './label-import-collisions.mjs';
import {
  moduleFormatProblems,
  singleCopyProbe,
} from './package-module-format.mjs';
import { tarballUrl, waitForRegistry, waitForFiles } from './registry-wait.mjs';
import {
  HELD_BACK,
  PUBLISHED,
  TARBALL_SHA256,
  distTag,
  pack,
  publishPlan,
  tarballName,
  verifyTarballs,
} from './publish-npm.mjs';

// Checks the npm packages as a consumer gets them: the tarballs, not the
// workspace. Run after `pnpm build:typescript`:
//
//   node .github/scripts/package-check.mjs [--tarballs <dir>]
//                                          [--only static|consumer]
//   node .github/scripts/package-check.mjs --registry
//   node .github/scripts/package-check.mjs --fetcher-floor
//   node .github/scripts/package-check.mjs --fetcher <version>
//
// Without --tarballs it packs the PUBLISHED packages itself. With it, the
// tarballs are refused unless each has the SHA-256 that NPM_TARBALL_SHA256
// gives it (publish-npm.mjs --pack printed those lines).
//
// `--only static` runs steps 1 and 2, which install nothing; `--only consumer`
// runs step 3, whose npm install resolves the dependencies from the registry,
// with no lockfile, and runs their install scripts as a user's install does.
// The release workflow runs them apart: static in npm-pack, consumer in
// npm-check, a job with no secret whose copy of the tarballs nothing later
// reads; ci.yml's package job too, its consumer half in run-unpinned.sh's
// container (#8470). Without `--only` both run.
//
// `--registry` is the release workflow's smoke test after npm-deploy. It needs
// no build and no workspace install: it waits, a bounded number of times,
// until npm serves every PUBLISHED package at the project version, checks that
// their dist-tag is that version, and runs step 3 on `<name>@<version>` from
// the registry.
//
// It checks:
//
// 1. The manifests: peer ranges come from the `peers` catalog or the
//    workspace, and `engines.node` matches the workspace root.
// 2. publint (strict) on each tarball.
// 3. A fresh npm project installs the tarballs, or with --registry the
//    published versions (npm adds the peers: the newest fetcher in range, or
//    with --fetcher-floor the floor of the `peers` catalog), then:
//    - ES module import and CommonJS require (through Node's require(esm))
//      of every entry point of every published package, plus a single-copy
//      check in one process confirming require and import share one module
//      instance (including WowViewStore's instanceof WowProblemError and
//      requestIdOf);
//    - each of the view engine's style sheets resolves through its exports to
//      a non-empty file, as a host's `@import` or bundler reaches it;
//    - the `wow-generator` bin prints the version, and
//      `wow-view-engine theme-check --help` prints its usage;
//    - LICENSE and README.md are in every package;
//    - each of TYPESCRIPT_VERSIONS, installed in the project, compiles
//      consumers under node16, nodenext and bundler resolution, without
//      skipLibCheck: an error in fetcher's
//      declarations fails the check as well as one in ours, except the few
//      that ALLOWED_FETCHER_DIAGNOSTICS names. Each consumer
//      holds `@ts-expect-error` misuses, so types that silently degrade to
//      `any` fail the check too.

/**
 * Runtime entry points and a value each must export. Every published package
 * is ESM-only and is checked under both ES module import and CommonJS require
 * (via Node >=22.12.0 require(esm)).
 */
export const ENTRIES = [
  ['@ahoo-wang/wow-client', 'CommandClient'],
  ['@ahoo-wang/wow-client/dsl', 'filter'],
  ['@ahoo-wang/wow-client/errors', 'WowProblemError'],
  ['@ahoo-wang/wow-client/testing', 'developmentCaller'],
  ['@ahoo-wang/wow-client/routes', 'ServiceRoutes'],
  ['@ahoo-wang/wow-client/spi', 'fieldLookupOf'],
  ['@ahoo-wang/wow-react', 'usePagedQuery'],
  ['@ahoo-wang/wow-generator', 'CodeGenerator'],
  ['@ahoo-wang/wow-view-engine', 'ViewEngine'],
  ['@ahoo-wang/wow-view-engine/react', 'browserRuntimeEnvironment'],
  ['@ahoo-wang/wow-view-engine/react/surface-host', 'ViewSurfaceHostContext'],
  ['@ahoo-wang/wow-view-engine/spi', 'describeFilter'],
  ['@ahoo-wang/wow-view-engine/ui', 'AnalysisChart'],
  ['@ahoo-wang/wow-view-engine/ui/embed', 'QuickAnalysis'],
  ['@ahoo-wang/wow-view-engine/ui/workbench', 'createWowViewApp'],
  ['@ahoo-wang/wow-view-engine/ui/dashboard', 'DashboardWorkbench'],
  ['@ahoo-wang/wow-view-engine/testing', 'ActionRefusedError'],
  ['@ahoo-wang/wow-view-engine/react-router', 'useReactRouter'],
  ['@ahoo-wang/wow-view-store', 'WowViewStore'],
  ['@ahoo-wang/wow-view-store', 'datasetCatalogOf'],
  ['@ahoo-wang/wow-ai-tools', 'runWowToolWithApproval'],
  ['@ahoo-wang/wow-ai-tools/client', 'createWowClientTools'],
  ['@ahoo-wang/wow-ai-tools/registry', 'createViewToolRegistry'],
  ['@ahoo-wang/wow-ai-tools/registry', 'ToolRegistryContext'],
  ['@ahoo-wang/wow-ai-tools/registry', 'ToolRegistryProvider'],
  ['@ahoo-wang/wow-ai-tools/registry', 'useToolRegistry'],
  ['@ahoo-wang/wow-ai-tools/view', 'createViewEngineTools'],
  ['@ahoo-wang/wow-ai-tools/view', 'composeWowTools'],
];

/** The view engine's style sheets a host imports (README「Styles」). */
export const STYLESHEETS = [
  '@ahoo-wang/wow-view-engine/styles.css',
  '@ahoo-wang/wow-view-engine/embed.css',
  '@ahoo-wang/wow-view-engine/themes.css',
  '@ahoo-wang/wow-view-engine/themes/contrast.css',
  '@ahoo-wang/wow-view-engine/shadcn-bridge.css',
];

/** Each bin, the arguments it runs with, and what its output must start with. */
export const bins = version => [
  { bin: 'wow-generator', args: ['--version'], output: version, exact: true },
  {
    bin: 'wow-view-engine',
    args: ['theme-check', '--help'],
    output: 'Usage: wow-view-engine theme-check',
    exact: false,
  },
];

/**
 * Peers the consumer installs itself: npm installs a package's required peers
 * but never its optional ones, and the smoke imports the view engine's `/react`
 * and `/ui` (`react-dom`, `@base-ui/react`, `lucide-react`,
 * `react-error-boundary`), `/react-router` (`react-router`) and `/testing`
 * (`mingo`) entries (`react` is already a required peer of `wow-react`).
 */
export const OPTIONAL_PEERS = [
  '@base-ui/react',
  'lucide-react',
  'mingo',
  'react-dom',
  'react-error-boundary',
  'react-router',
];

/**
 * The TypeScript versions every consumer compiles under, installed in the
 * consumer project under an npm alias each: the floor, 6.0, and the latest
 * 7.x, which `^7.0.0` resolves to on every run. TypeScript 6 is the minimum
 * (user decided 2026-09-25, second-round review P1-15); no package declares
 * a `typescript` peer. Raise the floor only in an `x.Y.0` release, together
 * with the compatibility page.
 */
export const TYPESCRIPT_VERSIONS = {
  '6.0': '~6.0.0',
  '7.x': '^7.0.0',
};

/** The alias a TypeScript version is installed under, e.g. `typescript-6.0`. */
const typescriptAlias = label => `typescript-${label}`;

/**
 * The fetcher peers the consumer installs explicitly, from the command line:
 * none without `--fetcher-floor` or `--fetcher <version>` (npm then installs
 * the newest fetcher in range, as the `package` job and the release checks
 * run it), the floor with `--fetcher-floor`, `version` with `--fetcher`.
 */
export function fetcherPeers(args, workspaceYaml) {
  const at = args.indexOf('--fetcher');
  if (at === -1)
    return args.includes('--fetcher-floor') ? floorPeers(workspaceYaml) : [];
  const version = args[at + 1];
  if (version === undefined || !FETCHER_VERSION.test(version))
    throw new Error(
      '--fetcher takes an exact fetcher version: --fetcher 6.1.1',
    );
  if (args.includes('--fetcher-floor'))
    throw new Error(
      '--fetcher and --fetcher-floor each choose the fetcher: pass one',
    );
  return floorPeers(workspaceYaml, version);
}

/**
 * The parts of the check to run: both without `--only`, else the one it names
 * (`static`: the manifests and publint; `consumer`: the fresh npm project).
 * `--registry` checks only the consumer, so it takes no `--only`.
 */
export function checkParts(args) {
  const at = args.indexOf('--only');
  if (at === -1) return { static: true, consumer: true };
  // One --only: a second would read as the static half to whoever reads the line, and run the first (#8470).
  if (args.indexOf('--only', at + 1) !== -1)
    throw new Error('--only is given once: static or consumer');
  const part = args[at + 1];
  if (part !== 'static' && part !== 'consumer')
    throw new Error(
      '--only takes static (the manifests and publint) or consumer (the fresh npm project)',
    );
  if (args.includes('--registry'))
    throw new Error('--registry checks only the consumer: drop --only');
  return { static: part === 'static', consumer: part === 'consumer' };
}

/**
 * The fetcher peers at the floor of their `peers` range, for --fetcher-floor,
 * or at `version`, for --fetcher <version>: npm would otherwise install the
 * newest fetcher the range allows. The `fetcher-floor` job runs the check at
 * the floor, the `package` job without either.
 */
export function floorPeers(
  workspaceYaml,
  version = fetcherFloor(workspaceYaml),
) {
  return Object.keys(peerFetchers(workspaceYaml)).map(
    name => `${name}@${version}`,
  );
}

/** Consumers compiled under each resolution mode. */
const CLIENT_AND_GENERATOR = `import { CommandClient } from '@ahoo-wang/wow-client';
import { filter } from '@ahoo-wang/wow-client/dsl';
import { WowProblemError, isWowProblemError, isCommandRejectedError } from '@ahoo-wang/wow-client/errors';
import { developmentCaller } from '@ahoo-wang/wow-client/testing';
import { ServiceRoutes } from '@ahoo-wang/wow-client/routes';
import { fieldLookupOf } from '@ahoo-wang/wow-client/spi';
import { createWowClientTools } from '@ahoo-wang/wow-ai-tools/client';
import { CodeGenerator } from '@ahoo-wang/wow-generator';

// A condition is not a number.
// @ts-expect-error the client's types must not be any
export const condition: number = filter.eq('status', 'PAID');
// @ts-expect-error the error class takes a Problem, not a number
export const problemError = new WowProblemError(42);
export const errorGuards = [isWowProblemError, isCommandRejectedError];
// @ts-expect-error the generator's constructor takes options
export const generator = new CodeGenerator(42);
// @ts-expect-error the command client takes client options, not a number
export const commands = new CommandClient(42);
// @ts-expect-error a development caller names its user
export const caller = developmentCaller({ tenant: 't' });
// @ts-expect-error the service routes take client options, not a number
export const routes = new ServiceRoutes(42);
// @ts-expect-error a field lookup reads a query model's descriptor, not a number
export const fieldLookup = fieldLookupOf(42);
// @ts-expect-error client tools take options, not a number
export const clientTools = createWowClientTools(42);
`;
const REACT = `import { usePagedQuery } from '@ahoo-wang/wow-react';

// @ts-expect-error the hook takes options, not a number
export const query = () => usePagedQuery(42);
`;
const VIEWS = `import { ViewEngine } from '@ahoo-wang/wow-view-engine';
import { browserRuntimeEnvironment } from '@ahoo-wang/wow-view-engine/react';
import {
  ViewSurfaceHostContext,
  useSurfaceHost,
} from '@ahoo-wang/wow-view-engine/react/surface-host';
import { describeFilter } from '@ahoo-wang/wow-view-engine/spi';
import { createViewEngineTools } from '@ahoo-wang/wow-ai-tools/view';
import { createViewToolRegistry, ToolRegistryContext, ToolRegistryProvider, useToolRegistry } from '@ahoo-wang/wow-ai-tools/registry';
import { AnalysisChart } from '@ahoo-wang/wow-view-engine/ui';
import { ActionRefusedError } from '@ahoo-wang/wow-view-engine/testing';
import { useReactRouter } from '@ahoo-wang/wow-view-engine/react-router';
import { WowViewStore } from '@ahoo-wang/wow-view-store';

// @ts-expect-error the engine takes options, not a number
export const engine = new ViewEngine(42);
// @ts-expect-error the store takes options, not a number
export const store = new WowViewStore(42);
// @ts-expect-error the engine's exports must not be any
export const chart: number = AnalysisChart;
// @ts-expect-error view engine tools take options, not a number
export const viewTools = createViewEngineTools(42);
// @ts-expect-error view tool registry takes options, not a number
export const viewToolRegistry = createViewToolRegistry(42);
// @ts-expect-error tool registry hook takes a registry or null, not a number
export const activeToolRegistry = () => useToolRegistry(42);
// @ts-expect-error surface host hook takes a host or null, not a number
export const activeSurfaceHost = () => useSurfaceHost(42);
export const entries = [browserRuntimeEnvironment, ViewSurfaceHostContext, describeFilter, ActionRefusedError, useReactRouter, ToolRegistryContext, ToolRegistryProvider];
`;
const CONSUMERS = {
  'client.mts': CLIENT_AND_GENERATOR,
  // Every published package is ESM-only: CommonJS reaches them through
  // require(esm), which TypeScript models under nodenext but not node16.
  'client.cts': CLIENT_AND_GENERATOR,
  'react.mts': REACT,
  'react.cts': REACT,
  'views.mts': VIEWS,
  'views.cts': VIEWS,
  'client.ts': CLIENT_AND_GENERATOR,
  'react.ts': REACT,
  'views.ts': VIEWS,
};
const MODES = {
  node16: {
    compilerOptions: { module: 'node16', moduleResolution: 'node16' },
    files: ['client.mts', 'react.mts', 'views.mts'],
  },
  nodenext: {
    compilerOptions: { module: 'nodenext', moduleResolution: 'nodenext' },
    files: [
      'client.mts',
      'client.cts',
      'react.mts',
      'react.cts',
      'views.mts',
      'views.cts',
    ],
  },
  bundler: {
    compilerOptions: { module: 'esnext', moduleResolution: 'bundler' },
    files: ['client.ts', 'react.ts', 'views.ts'],
  },
};

/**
 * The only fetcher diagnostics the check lets through, each by mode, code,
 * file and identifier. Empty: fetcher 5.1.5 (the floor) fixed the last known
 * ones (fetcher-eventstream's `Response` getters reported twice as TS2300 when
 * one program holds an ESM and a CJS consumer). Add an entry only for a known
 * upstream bug, with a link and the version that fixes it; a stale entry
 * fails the check.
 */
export const ALLOWED_FETCHER_DIAGNOSTICS = [];

/** Whether a tsc diagnostic is exactly the one an allowance names. */
function allows({ code, file, identifier }, diagnostic) {
  const match = /^(\S+)\(\d+,\d+\): error (TS\d+): (.*)$/.exec(
    diagnostic.split('\n')[0],
  );
  return (
    match !== null &&
    match[1] === file &&
    match[2] === code &&
    match[3] === `Duplicate identifier '${identifier}'.`
  );
}

/**
 * Splits fetcher's diagnostics of one mode into those the allowance lets
 * through and the rest, and names the allowances that matched nothing: a stale
 * allowance fails the check too, so it is removed once fetcher is fixed.
 */
export function applyAllowance(
  mode,
  upstream,
  allowance = ALLOWED_FETCHER_DIAGNOSTICS,
) {
  const entries = allowance.filter(entry => entry.mode === mode);
  const rest = upstream.filter(
    diagnostic => !entries.some(entry => allows(entry, diagnostic)),
  );
  const stale = entries
    .filter(entry => !upstream.some(diagnostic => allows(entry, diagnostic)))
    .map(
      ({ code, file, identifier }) =>
        `${code} ${identifier} in ${file} no longer appears; remove its allowance`,
    );
  return { allowed: upstream.length - rest.length, rest, stale };
}

/** Problems in the workspace manifests of the public packages. */
export function manifestProblems(manifests, rootEngines) {
  const problems = [];
  for (const [dir, manifest] of Object.entries(manifests)) {
    for (const [name, range] of Object.entries(manifest.peerDependencies ?? {}))
      if (range !== 'catalog:peers' && !range.startsWith('workspace:'))
        problems.push(
          `${dir}: peer ${name} is ${range}; use catalog:peers (or workspace:~)`,
        );
    // A copy of its own answers without the host's interceptors, and so without
    // the caller's identity.
    for (const name of Object.keys({
      ...manifest.dependencies,
      ...manifest.optionalDependencies,
    }))
      if (name.startsWith('@ahoo-wang/fetcher'))
        problems.push(
          `${dir}: ${name} is a dependency; make it a peer (catalog:peers), so that it is the host's own`,
        );
    if (manifest.engines?.node !== rootEngines)
      problems.push(
        `${dir}: engines.node is ${manifest.engines?.node}; the workspace requires ${rootEngines}`,
      );
  }
  return problems;
}

/**
 * Splits tsc output into our diagnostics and fetcher's. The check runs without
 * skipLibCheck, and both kinds fail it: a consumer sees fetcher's errors as
 * much as ours. Errors inside fetcher's declarations, or about importing them,
 * are fixed in fetcher (its packages are peers from npm) and then by raising
 * the floor in the `peers` catalog, so they are labelled apart.
 */
export function typeDiagnostics(output) {
  const diagnostics = [];
  for (const line of output.split('\n'))
    if (/^\S.*\(\d+,\d+\): error TS\d+:/.test(line)) diagnostics.push(line);
    else if (line.trim() && diagnostics.length > 0)
      diagnostics[diagnostics.length - 1] += `\n${line}`;
  const upstream = diagnostics.filter(
    diagnostic =>
      diagnostic.startsWith('node_modules/@ahoo-wang/fetcher') ||
      /["'(]@ahoo-wang\/fetcher[\w-]*["')]/.test(diagnostic),
  );
  return {
    ours: diagnostics.filter(diagnostic => !upstream.includes(diagnostic)),
    upstream,
  };
}

/** Catalog versions the consumer project installs next to the tarballs. */
function catalogVersion(name) {
  const yaml = readFileSync(join(ROOT, 'pnpm-workspace.yaml'), 'utf8');
  const line = new RegExp(
    `^  '?${name.replace(/[/@.]/g, '\\$&')}'?: (.+)$`,
    'm',
  ).exec(yaml.slice(yaml.indexOf('\ncatalog:')));
  if (!line) throw new Error(`${name} is not in the default catalog`);
  return line[1].replace(/^'|'$/g, '');
}

function run(command, args, options = {}) {
  return execFileSync(command, args, {
    encoding: 'utf8',
    stdio: ['ignore', 'pipe', 'pipe'],
    ...options,
  });
}

function fail(problems) {
  if (problems.length === 0) return;
  throw new Error(`package check failed:\n  ${problems.join('\n  ')}`);
}

function checkManifests() {
  const manifest = dir =>
    JSON.parse(readFileSync(join(ROOT, dir, 'package.json'), 'utf8'));
  const manifests = Object.fromEntries(
    [...PUBLISHED, ...HELD_BACK].map(dir => [dir, manifest(dir)]),
  );
  fail([
    ...manifestProblems(manifests, manifest('.').engines.node),
    ...moduleFormatProblems(manifests),
  ]);
  console.log(
    'manifests: ESM-only, peers from catalog:peers, fetcher never a dependency, engines match the root',
  );
}

async function checkPublint(tarballs) {
  // Imported here, not at the top: quality runs the CI script tests, which
  // import this module, before it installs dependencies.
  const { publint } = await import('publint');
  const { formatMessage } = await import('publint/utils');
  const problems = [];
  for (const tarball of tarballs) {
    const { messages, pkg } = await publint({
      // A copy: a small Buffer may be a view into a larger shared pool.
      pack: { tarball: new Uint8Array(readFileSync(tarball)).buffer },
      level: 'suggestion',
      strict: true,
    });
    for (const message of messages)
      problems.push(
        `${pkg.name} (publint ${message.type}): ${formatMessage(message, pkg, { color: false })}`,
      );
  }
  fail(problems);
  console.log('publint: no messages');
}

async function checkTarballLabelCollisions(tarballs) {
  // Imported here, not at the top: quality runs the CI script tests before
  // installing dependencies.
  const { default: ts } = await import('typescript');
  const scratch = mkdtempSync(join(tmpdir(), 'wow-label-check-'));
  const problems = [];
  let totalFiles = 0;
  try {
    for (const [index, tarball] of tarballs.entries()) {
      const unpacked = join(scratch, String(index));
      mkdirSync(unpacked, { recursive: true });
      run('tar', ['-xzf', tarball, '-C', unpacked]);
      const pkgDir = join(unpacked, 'package');
      const pkgName = JSON.parse(
        readFileSync(join(pkgDir, 'package.json'), 'utf8'),
      ).name;
      const distDir = join(pkgDir, 'dist');
      if (!existsSync(distDir)) {
        problems.push(`${pkgName}: dist directory is missing from tarball`);
        continue;
      }
      const { scannedFiles, collisions } = distLabelImportCollisions(
        distDir,
        ts,
      );
      totalFiles += scannedFiles;
      if (scannedFiles === 0) {
        problems.push(`${pkgName}: no JavaScript files found under dist/`);
      }
      problems.push(...formatLabelImportCollisions(collisions, `${pkgName}: `));
    }
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
  fail(problems);
  console.log(
    `label-import collisions: 0 across ${totalFiles} built JS files in ${tarballs.length} tarballs`,
  );
}

/** A GitHub Actions error annotation; its message keeps its line breaks. */
export function annotation(message) {
  return `::error title=package check::${`${message}`
    .replace(/%/g, '%25')
    .replace(/\r/g, '%0D')
    .replace(/\n/g, '%0A')}`;
}

/** Packages whose dist-tag `tag` is not `version`, given each one's dist-tags. */
export function distTagProblems(distTags, tag, version) {
  return Object.entries(distTags)
    .filter(([, tags]) => tags?.[tag] !== version)
    .map(
      ([name, tags]) =>
        `${name}: dist-tag ${tag} is ${tags?.[tag] ?? 'missing'}, not ${version}`,
    );
}

/** The dist-tag publish-npm.mjs gave this release points at it on npm. */
function checkDistTags(plan, version) {
  const tag = distTag(
    version,
    run('git', ['tag', '--list', 'v*'], { cwd: ROOT })
      .split('\n')
      .filter(Boolean),
  );
  fail(
    distTagProblems(
      Object.fromEntries(
        plan.map(({ name }) => [
          name,
          JSON.parse(run('npm', ['view', name, 'dist-tags', '--json'])),
        ]),
      ),
      tag,
      version,
    ),
  );
  console.log(`dist-tags: ${tag} is ${version}`);
}

/**
 * Installs `packages` (tarball paths, or name@version specs) into a fresh npm
 * project, with the `peers` specs where given, and checks it as a consumer,
 * compiling it under each of TYPESCRIPT_VERSIONS.
 */
function checkConsumer(plan, packages, version, peers = []) {
  const project = mkdtempSync(join(tmpdir(), 'wow-package-check-'));
  try {
    writeFileSync(
      join(project, 'package.json'),
      JSON.stringify({ name: 'wow-package-check', private: true }),
    );
    run(
      'npm',
      [
        'install',
        '--no-audit',
        '--no-fund',
        '--loglevel=error',
        // Versions published minutes ago: ask the registry, not a cache.
        '--prefer-online',
        ...packages,
        ...peers,
        `@types/node@${catalogVersion('@types/node')}`,
        `@types/react@${catalogVersion('@types/react')}`,
        ...OPTIONAL_PEERS.map(name => `${name}@${catalogVersion(name)}`),
        ...Object.entries(TYPESCRIPT_VERSIONS).map(
          ([label, range]) =>
            `${typescriptAlias(label)}@npm:typescript@${range}`,
        ),
      ],
      { cwd: project, stdio: ['ignore', 'inherit', 'inherit'] },
    );

    const problems = [];
    for (const { name } of plan) {
      const dir = join(project, 'node_modules', ...name.split('/'));
      for (const file of ['LICENSE', 'README.md'])
        if (!existsSync(join(dir, file)))
          problems.push(`${name}: ${file} is missing`);
      const manifest = readFileSync(join(dir, 'package.json'), 'utf8');
      if (/"(?:catalog|workspace):/.test(manifest))
        problems.push(
          `${name}: package.json keeps a catalog: or workspace: range`,
        );
    }

    for (const [entry, exported] of ENTRIES) {
      const esm = `import * as m from '${entry}'; if (!m.${exported}) throw new Error('no ${exported}');`;
      const cjs = `const m = require('${entry}'); if (!m.${exported}) throw new Error('no ${exported}');`;
      for (const [kind, args] of [
        ['import', ['--input-type=module', '-e', esm]],
        ['require', ['--input-type=commonjs', '-e', cjs]],
      ])
        try {
          run(process.execPath, args, { cwd: project });
        } catch (error) {
          problems.push(
            `${kind} ${entry}: ${error.stderr.trim().split('\n').slice(0, 3).join(' | ')}`,
          );
        }
    }

    // One copy per package when a CommonJS application loads both require()
    // and import(), and the ESM packages that import wow-client share its
    // error classes and requestIdOf WeakMap.
    try {
      run(
        process.execPath,
        ['--input-type=commonjs', '-e', singleCopyProbe(ENTRIES)],
        { cwd: project },
      );
    } catch (error) {
      problems.push(
        `single-copy: ${error.stderr.trim().split('\n').slice(0, 3).join(' | ')}`,
      );
    }

    for (const stylesheet of STYLESHEETS) {
      // What a bundler or a CSS `@import` resolves: the file the exports map
      // names, in the installed package.
      const resolveStylesheet = `import { statSync } from 'node:fs'; import { fileURLToPath } from 'node:url'; if (statSync(fileURLToPath(import.meta.resolve('${stylesheet}'))).size === 0) throw new Error('empty');`;
      try {
        run(
          process.execPath,
          ['--input-type=module', '-e', resolveStylesheet],
          {
            cwd: project,
          },
        );
      } catch (error) {
        problems.push(
          `@import ${stylesheet}: ${error.stderr.trim().split('\n').slice(0, 3).join(' | ')}`,
        );
      }
    }

    for (const { bin, args, output: expected, exact } of bins(version)) {
      let output;
      try {
        output = run(join(project, 'node_modules', '.bin', bin), args, {
          cwd: project,
        }).trim();
      } catch (error) {
        output = error.stderr?.trim();
      }
      if (exact ? output !== expected : !output?.startsWith(expected))
        problems.push(
          `${bin} ${args.join(' ')} printed ${output?.split('\n')[0]}, not ${expected}`,
        );
    }

    for (const [file, source] of Object.entries(CONSUMERS))
      writeFileSync(join(project, file), source);
    for (const label of Object.keys(TYPESCRIPT_VERSIONS)) {
      const typescript = join(project, 'node_modules', typescriptAlias(label));
      const tsc = join(typescript, 'bin', 'tsc');
      const installed = JSON.parse(
        readFileSync(join(typescript, 'package.json'), 'utf8'),
      ).version;
      for (const [mode, { compilerOptions, files }] of Object.entries(MODES)) {
        const config = `tsconfig.${mode}.json`;
        writeFileSync(
          join(project, config),
          JSON.stringify({
            compilerOptions: {
              ...compilerOptions,
              target: 'es2022',
              lib: ['es2022', 'dom', 'dom.iterable'],
              types: [],
              strict: true,
              noEmit: true,
              // Our declarations must hold up to a full check, too.
              skipLibCheck: false,
            },
            files,
          }),
        );
        let output = '';
        let failure;
        try {
          run(process.execPath, [tsc, '-p', config], { cwd: project });
        } catch (error) {
          output = error.stdout ?? '';
          failure = `${error.stderr ?? ''}${output}`.trim() || error.message;
        }
        const where = `${mode}, TypeScript ${installed}`;
        const { ours, upstream } = typeDiagnostics(output);
        // A compiler that fails without a diagnostic (an option it rejects, a
        // crash) must not pass as a clean compile.
        if (failure !== undefined && ours.length + upstream.length === 0)
          problems.push(`types (${where}): tsc failed:\n${failure}`);
        if (ours.length > 0)
          problems.push(`types (${where}):\n${ours.join('\n')}`);
        const { allowed, rest, stale } = applyAllowance(mode, upstream);
        if (rest.length > 0)
          problems.push(
            `types (${where}), in or about fetcher's own declarations (fix them in fetcher, then raise the floor in the peers catalog):\n${rest.join('\n')}`,
          );
        if (stale.length > 0)
          problems.push(
            `types (${where}), stale allowance:\n${stale.join('\n')}`,
          );
        console.log(
          `types (${where}): ${files.join(', ')}` +
            (allowed > 0
              ? `; ${allowed} allowed fetcher diagnostic(s), see ALLOWED_FETCHER_DIAGNOSTICS`
              : ''),
        );
      }
    }
    fail(problems);
    const fetcher = JSON.parse(
      readFileSync(
        join(project, 'node_modules', '@ahoo-wang', 'fetcher', 'package.json'),
        'utf8',
      ),
    ).version;
    console.log(
      `consumer: installed, imported, required and ran the bins of ${version}, on fetcher ${fetcher}`,
    );
  } finally {
    rmSync(project, { recursive: true, force: true });
  }
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const args = process.argv.slice(2);
  const index = args.indexOf('--tarballs');
  const given = index === -1 ? undefined : resolve(args[index + 1]);
  const parts = checkParts(args);
  const version = readProjectVersion();
  const plan = publishPlan(ROOT, version);
  const peers = fetcherPeers(
    args,
    readFileSync(join(ROOT, 'pnpm-workspace.yaml'), 'utf8'),
  );
  if (peers.length > 0) console.log(`peers: ${peers.join(', ')}`);

  try {
    if (args.includes('--registry')) {
      await waitForRegistry(
        plan.map(({ name }) => name),
        version,
      );
      // The tarballs too, before any install: npm can serve a version's metadata before its tarball.
      await waitForFiles(
        plan.map(({ name }) => [name, tarballUrl(name, version)]),
      );
      checkDistTags(plan, version);
      checkConsumer(
        plan,
        plan.map(({ name }) => `${name}@${version}`),
        version,
        peers,
      );
    } else {
      if (parts.static) checkManifests();
      // Before anything reads them: these are the tarballs packed.
      if (given) verifyTarballs(given, plan, process.env[TARBALL_SHA256]);
      const scratch = given
        ? undefined
        : mkdtempSync(join(tmpdir(), 'wow-npm-'));
      try {
        if (scratch) mkdirSync(scratch, { recursive: true });
        const tarballs = plan.map(({ dir, name }) =>
          given
            ? join(given, tarballName(name, version))
            : pack(ROOT, dir, scratch),
        );
        for (const tarball of tarballs)
          if (!existsSync(tarball))
            throw new Error(`${tarball} does not exist`);
        if (parts.static) {
          await checkPublint(tarballs);
          await checkTarballLabelCollisions(tarballs);
        }
        if (parts.consumer) checkConsumer(plan, tarballs, version, peers);
      } finally {
        if (scratch) rmSync(scratch, { recursive: true, force: true });
      }
    }
  } catch (error) {
    // An annotation on the run's summary page, not only a line in the log.
    if (process.env.GITHUB_ACTIONS) console.log(annotation(error.message));
    throw error;
  }
}
