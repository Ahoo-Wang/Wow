/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import {
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  readdirSync,
  rmSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import {
  ROOT,
  compareVersions,
  parseVersion,
  readProjectVersion,
} from './project-version.mjs';

// Publishes the npm packages of a release. Run from the release commit after
// `pnpm build:typescript`:
//
//   node .github/scripts/publish-npm.mjs [--dry-run] [--no-provenance]
//                                        [--pack <dir> | --tarballs <dir>]
//   node .github/scripts/publish-npm.mjs --list
//
// - `--list` prints the name of every PUBLISHED package, one per line, and
//   stops: the rollback in typescript/RELEASING.md and fetcher-floor-check.sh
//   read it, so they always cover what a release publishes.
// - A real publish refuses a dirty working tree and a HEAD that is not the
//   commit of `v<version>`: what goes out is exactly the tagged commit.
// - `--pack <dir>` packs the packages, prints the SHA-256 of each tarball
//   (`sha256sum` lines) and stops; `--tarballs <dir>` publishes tarballs
//   packed earlier, so the release workflow packs, checks and publishes the
//   same files. It refuses them unless each has the SHA-256 that
//   NPM_TARBALL_SHA256 (the lines `--pack` printed) gives it: npm-deploy
//   publishes byte for byte what npm-pack packed.
// - Only PUBLISHED packages go out; private packages never do.
// - A package whose version is already on npm is skipped, so a failed run can
//   be re-run after Maven succeeded.
// - The latest release line gets the `latest` dist-tag; the highest stable
//   patch of an older minor line gets `release-<major>.<minor>` so it does not
//   move `latest`; an older patch superseded by a higher stable patch on its
//   own line gets `release-<major>.<minor>.<patch>` so it moves neither
//   `latest` nor `release-<major>.<minor>`. A pre-release never gets `latest`:
//   `x.y.z-alpha.n` goes out under `alpha`, `-beta.n` under `beta`, anything
//   else (`-rc.n`) under `next` (D217), and publishArgs refuses `latest` for a
//   version with a pre-release suffix.
// - In CI, npm authenticates through OIDC trusted publishing and attaches
//   provenance; no token is involved.

/**
 * Published to npm, in dependency order: every other package peers on
 * wow-client, and wow-view-store and wow-ai-tools also peer on
 * wow-view-engine. Every list of "the published packages" is this one. A
 * package added here must exist at npm and trust this repository before the
 * next release: admission refuses one npm does not know yet, and a missing
 * trust stops npm-deploy (typescript/RELEASING.md, "The first version of a new
 * package").
 */
export const PUBLISHED = [
  'typescript/wow-client',
  'typescript/wow-react',
  'typescript/wow-generator',
  'typescript/wow-view-engine',
  'typescript/wow-view-store',
  'typescript/wow-ai-tools',
];
/**
 * Public packages kept off npm for now. Empty since 9.2.0, which ships the
 * view engine and the view store with the other three.
 */
export const HELD_BACK = [];
/** The npm names of the PUBLISHED packages, in publish order. */
export function publishedNames(root = ROOT, published = PUBLISHED) {
  return published.map(
    dir =>
      JSON.parse(readFileSync(join(root, dir, 'package.json'), 'utf8')).name,
  );
}

/** npm CLI version that supports OIDC trusted publishing. */
export const MIN_NPM = '11.5.1';

/**
 * The packages to publish, checked against the workspace: each is public and
 * on the project version, and no other public package exists unannounced.
 */
export function publishPlan(
  root = ROOT,
  version = readProjectVersion(root),
  { published = PUBLISHED, heldBack = HELD_BACK } = {},
) {
  const manifest = dir =>
    JSON.parse(readFileSync(join(root, dir, 'package.json'), 'utf8'));
  const problems = [];
  const plan = published.map(dir => {
    const { name, version: packageVersion, private: isPrivate } = manifest(dir);
    if (isPrivate)
      problems.push(`${dir}: private packages are never published`);
    if (packageVersion !== version)
      problems.push(`${dir}: version ${packageVersion} != ${version}`);
    return { dir, name, version };
  });
  for (const entry of readdirSync(join(root, 'typescript'), {
    withFileTypes: true,
  })) {
    const dir = `typescript/${entry.name}`;
    if (
      !entry.isDirectory() ||
      published.includes(dir) ||
      heldBack.includes(dir)
    )
      continue;
    let isPrivate;
    try {
      isPrivate = manifest(dir).private;
    } catch {
      continue;
    }
    if (!isPrivate)
      problems.push(
        `${dir}: public but neither PUBLISHED nor HELD_BACK in publish-npm.mjs`,
      );
  }
  if (problems.length > 0) throw new Error(problems.join('\n'));
  return plan;
}

/** The dist-tag of a pre-release, by its first identifier; the rest get `next`. */
export const PRERELEASE_TAGS = { alpha: 'alpha', beta: 'beta' };

/**
 * Refuses a dist-tag that would point users at the wrong version: `latest`
 * for a pre-release (`10.0.0-alpha.1`), or no tag at all.
 */
export function requireDistTag(version, tag) {
  const release = parseVersion(version);
  if (!release) throw new Error(`not a version: ${version}`);
  if (!tag) throw new Error(`${version}: no dist-tag`);
  if (release.prerelease !== undefined && tag === 'latest')
    throw new Error(
      `${version} is a pre-release: refusing the latest dist-tag (alpha, beta or next)`,
    );
  return tag;
}

/** Whether no stable v* tag of `release`'s minor line is higher than it. */
export function newestOfLine(release, tags) {
  return tags
    .filter(tag => tag.startsWith('v'))
    .map(parseVersion)
    .filter(
      other =>
        other &&
        other.prerelease === undefined &&
        other.major === release.major &&
        other.minor === release.minor,
    )
    .every(other => compareVersions(release, other) >= 0);
}

/**
 * The dist-tag for a version, given the repository's tags. A floating dist-tag
 * (`latest`, `release-X.Y`) only ever moves to the highest stable version of
 * its line among all `v*` tags: the highest stable `v*` tag overall gets
 * `latest`, the highest stable tag of an older minor line gets
 * `release-<major>.<minor>`, and an older patch superseded by a higher stable
 * tag of its own line gets `release-<major>.<minor>.<patch>` so publishing it
 * late moves neither `latest` nor `release-<major>.<minor>`. npm refuses
 * dist-tags that parse as semver ranges (`v9.0` or `9.0.1` do), hence the
 * `release-` prefix.
 */
export function distTag(version, tags) {
  const release = parseVersion(version);
  if (!release) throw new Error(`not a version: ${version}`);
  if (release.prerelease !== undefined)
    return PRERELEASE_TAGS[release.prerelease.split('.')[0]] ?? 'next';
  const highest = tags
    .filter(tag => tag.startsWith('v'))
    .map(parseVersion)
    .filter(parsed => parsed && parsed.prerelease === undefined)
    .sort(compareVersions)
    .at(-1);
  if (!highest || compareVersions(release, highest) >= 0) return 'latest';
  return newestOfLine(release, tags)
    ? `release-${release.major}.${release.minor}`
    : `release-${release.major}.${release.minor}.${release.patch}`;
}

/** Runs npm and returns stdout; a failure carries npm's stderr. */
function npm(args, options = {}) {
  return execFileSync('npm', args, {
    encoding: 'utf8',
    stdio: ['ignore', 'pipe', 'pipe'],
    ...options,
  });
}

/** Whether name@version is already on the registry. */
export function isPublished(name, version, run = npm) {
  try {
    return run(['view', `${name}@${version}`, 'version']).trim() !== '';
  } catch (error) {
    // A package that was never published answers 404; anything else is real.
    if (/\bE404\b/.test(`${error.stderr ?? ''}${error.message ?? ''}`))
      return false;
    throw error;
  }
}

export function publishArgs(tarball, tag, { version, dryRun, provenance }) {
  requireDistTag(version, tag);
  return [
    'publish',
    tarball,
    '--access',
    'public',
    '--tag',
    tag,
    ...(provenance && !dryRun ? ['--provenance'] : []),
    ...(dryRun ? ['--dry-run'] : []),
  ];
}

/** The file name `pnpm pack` gives a package: `@scope/name` → `scope-name-<version>.tgz`. */
export function tarballName(name, version) {
  return `${name.replace(/^@/, '').replace('/', '-')}-${version}.tgz`;
}

/** The environment variable that carries the SHA-256 lines `--pack` printed. */
export const TARBALL_SHA256 = 'NPM_TARBALL_SHA256';

/** The SHA-256 of a file, in hex. */
export function sha256(file) {
  return createHash('sha256').update(readFileSync(file)).digest('hex');
}

/**
 * The SHA-256 of each of the plan's tarballs in `dir`, one `sha256sum` line
 * (`<hex>  <file>`) each, in publish order.
 */
export function tarballDigests(dir, plan) {
  return plan
    .map(({ name, version }) => {
      const file = tarballName(name, version);
      return `${sha256(join(dir, file))}  ${file}`;
    })
    .join('\n');
}

/**
 * Why the plan's tarballs in `dir` are not the ones packed: a line of
 * `recorded` that is not a digest, a tarball with no recorded SHA-256, a
 * missing tarball, one whose SHA-256 differs, or a recorded tarball the plan
 * does not publish. Empty when every tarball is byte for byte what was packed.
 */
export function digestProblems(dir, plan, recorded) {
  const problems = [];
  const expected = new Map();
  for (const line of recorded.split('\n').map(line => line.trim())) {
    if (line === '') continue;
    const match = /^([0-9a-f]{64}) {2}(\S+)$/.exec(line);
    if (!match) problems.push(`not a sha256sum line: ${line}`);
    else if (expected.has(match[2]))
      problems.push(`${match[2]}: recorded twice`);
    else expected.set(match[2], match[1]);
  }
  const files = plan.map(({ name, version }) => tarballName(name, version));
  for (const file of files) {
    const packed = expected.get(file);
    const tarball = join(dir, file);
    if (packed === undefined) {
      problems.push(`${file}: no recorded SHA-256`);
      continue;
    }
    if (!existsSync(tarball)) {
      problems.push(`${file} does not exist`);
      continue;
    }
    const actual = sha256(tarball);
    if (actual !== packed)
      problems.push(
        `${file}: SHA-256 ${actual}, but it was packed as ${packed}`,
      );
  }
  for (const file of expected.keys())
    if (!files.includes(file))
      problems.push(`${file}: recorded, but the plan does not publish it`);
  return problems;
}

/**
 * Refuses the tarballs in `dir` unless each is byte for byte what was packed,
 * by the SHA-256 lines `--pack` printed (`recorded`); no lines is a refusal too.
 */
export function verifyTarballs(dir, plan, recorded) {
  if (!recorded?.trim())
    throw new Error(
      `refusing the tarballs in ${dir}: ${TARBALL_SHA256} is not set (the SHA-256 lines publish-npm.mjs --pack printed)`,
    );
  const problems = digestProblems(dir, plan, recorded);
  if (problems.length > 0)
    throw new Error(
      `refusing the tarballs in ${dir}, which are not the ones packed:\n  ${problems.join('\n  ')}`,
    );
  console.log(`tarballs: each has the SHA-256 it was packed with`);
}

/**
 * Packs a package with pnpm, which rewrites `workspace:` and `catalog:` ranges,
 * into `destination` and returns the tarball's path.
 */
export function pack(root, dir, destination) {
  execFileSync('pnpm', ['pack', '--pack-destination', destination], {
    cwd: join(root, dir),
    stdio: ['ignore', 'ignore', 'inherit'],
  });
  const { name, version } = JSON.parse(
    readFileSync(join(root, dir, 'package.json'), 'utf8'),
  );
  const tarball = join(destination, tarballName(name, version));
  if (!existsSync(tarball))
    throw new Error(
      `${dir}: pnpm pack produced no ${tarballName(name, version)}`,
    );
  return tarball;
}

/**
 * Why a real publish must not run from this checkout, or undefined. A publish
 * cannot be taken back, so it ships exactly the tagged commit: the working
 * tree is clean and HEAD is the commit of `v<version>`.
 */
export function publishRefusal({ status, head, tagCommit, version }) {
  if (status.trim() !== '')
    return `the working tree is not clean; publish from a fresh clone of v${version}:\n${status.trimEnd()}`;
  if (!tagCommit) return `tag v${version} does not exist in this clone`;
  if (head !== tagCommit)
    return `HEAD ${head.slice(0, 9)} is not the commit of v${version} (${tagCommit.slice(0, 9)}); run: git checkout --detach v${version}`;
  return undefined;
}

function git(args) {
  return execFileSync('git', args, {
    cwd: ROOT,
    encoding: 'utf8',
    stdio: ['ignore', 'pipe', 'pipe'],
  });
}

function tagCommit(version) {
  try {
    return git([
      'rev-parse',
      '--verify',
      '--quiet',
      `v${version}^{commit}`,
    ]).trim();
  } catch {
    return undefined;
  }
}

function option(args, name) {
  const index = args.indexOf(name);
  if (index === -1) return undefined;
  const value = args[index + 1];
  if (!value || value.startsWith('--'))
    throw new Error(`${name} needs a directory`);
  return resolve(value);
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const args = process.argv.slice(2);
  if (args.includes('--list')) {
    console.log(publishedNames().join('\n'));
    process.exit(0);
  }
  const dryRun = args.includes('--dry-run');
  const provenance = !args.includes('--no-provenance');
  // --pack <dir>: only pack the packages into <dir> and print their SHA-256,
  // for the package check and the publish job. --tarballs <dir>: publish those
  // tarballs, not fresh packs, once each has its recorded SHA-256.
  const packInto = option(args, '--pack');
  const tarballs = option(args, '--tarballs');
  const version = readProjectVersion();
  const plan = publishPlan(ROOT, version);

  if (packInto) {
    mkdirSync(packInto, { recursive: true });
    for (const { dir } of plan) pack(ROOT, dir, packInto);
    // The record npm-deploy checks the tarballs against, taken the moment
    // they exist.
    console.log(tarballDigests(packInto, plan));
    process.exit(0);
  }
  // Before anything else reads them: these are the tarballs packed.
  if (tarballs) verifyTarballs(tarballs, plan, process.env[TARBALL_SHA256]);

  const tags = git(['tag', '--list', 'v*']).split('\n').filter(Boolean);
  const tag = distTag(version, tags);
  if (!dryRun) {
    const refusal = publishRefusal({
      status: git(['status', '--porcelain']),
      head: git(['rev-parse', 'HEAD']).trim(),
      tagCommit: tagCommit(version),
      version,
    });
    if (refusal) throw new Error(`refusing to publish: ${refusal}`);
    const current = npm(['--version']).trim();
    if (compareVersions(parseVersion(current), parseVersion(MIN_NPM)) < 0)
      throw new Error(
        `npm ${current} < ${MIN_NPM}: no OIDC trusted publishing`,
      );
  }
  console.log(
    `${dryRun ? 'Dry run: ' : ''}publishing ${version} with dist-tag ${tag}`,
  );
  const scratch = tarballs
    ? undefined
    : mkdtempSync(join(tmpdir(), 'wow-npm-'));
  try {
    for (const { dir, name } of plan) {
      if (isPublished(name, version)) {
        console.log(`${name}@${version} is already on npm; skipped`);
        continue;
      }
      const tarball = tarballs
        ? join(tarballs, tarballName(name, version))
        : pack(ROOT, dir, scratch);
      if (!existsSync(tarball)) throw new Error(`${tarball} does not exist`);
      const publish = publishArgs(tarball, tag, {
        version,
        dryRun,
        provenance,
      });
      console.log(`npm ${publish.join(' ')}`);
      execFileSync('npm', publish, { stdio: 'inherit' });
    }
  } finally {
    if (scratch) rmSync(scratch, { recursive: true, force: true });
  }
}
