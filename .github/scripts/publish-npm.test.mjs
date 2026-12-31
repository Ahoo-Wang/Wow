/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import {
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { after, test } from 'node:test';
import {
  digestProblems,
  distTag,
  HELD_BACK,
  isPublished,
  PUBLISHED,
  publishArgs,
  requireDistTag,
  publishedNames,
  publishPlan,
  publishRefusal,
  tarballDigests,
  tarballName,
  verifyTarballs,
} from './publish-npm.mjs';

const roots = [];
after(() => {
  for (const root of roots) rmSync(root, { recursive: true, force: true });
});

function workspace(packages) {
  const root = mkdtempSync(join(tmpdir(), 'publish-npm-'));
  roots.push(root);
  writeFileSync(join(root, 'gradle.properties'), 'version=9.1.6\n');
  for (const [dir, manifest] of Object.entries(packages)) {
    mkdirSync(join(root, dir), { recursive: true });
    writeFileSync(join(root, dir, 'package.json'), JSON.stringify(manifest));
  }
  return root;
}

const published = Object.fromEntries(
  PUBLISHED.map(dir => [
    dir,
    { name: `@ahoo-wang/${dir.split('/')[1]}`, version: '9.1.6' },
  ]),
);

test('the repository publishes its six public packages, dependencies first', () => {
  assert.deepEqual(
    publishPlan().map(({ name }) => name),
    [
      '@ahoo-wang/wow-client',
      '@ahoo-wang/wow-react',
      '@ahoo-wang/wow-generator',
      '@ahoo-wang/wow-view-engine',
      '@ahoo-wang/wow-view-store',
      '@ahoo-wang/wow-ai-tools',
    ],
  );
  assert.deepEqual(HELD_BACK, []);
  assert.deepEqual(
    publishedNames(),
    publishPlan().map(({ name }) => name),
  );
});

test('private packages stay out; an unlisted public package is refused', () => {
  const root = workspace({
    ...published,
    'typescript/integration-test': {
      name: 'wow-integration-test',
      version: '9.1.6',
      private: true,
    },
  });
  assert.deepEqual(
    publishPlan(root),
    PUBLISHED.map(dir => ({
      dir,
      name: `@ahoo-wang/${dir.split('/')[1]}`,
      version: '9.1.6',
    })),
  );
  assert.throws(
    () =>
      publishPlan(
        workspace({
          ...published,
          'typescript/wow-unannounced': {
            name: '@ahoo-wang/wow-unannounced',
            version: '9.1.6',
          },
        }),
      ),
    /typescript\/wow-unannounced: public but neither PUBLISHED nor HELD_BACK/,
  );
});

test('a held-back public package is not published', () => {
  const plan = publishPlan(
    workspace({
      ...published,
      'typescript/wow-incubating': {
        name: '@ahoo-wang/wow-incubating',
        version: '9.1.6',
      },
    }),
    '9.1.6',
    { heldBack: ['typescript/wow-incubating'] },
  );
  assert.deepEqual(
    plan.map(({ dir }) => dir),
    PUBLISHED,
  );
});

test('a published package must be public and on the project version', () => {
  assert.throws(
    () =>
      publishPlan(
        workspace({
          ...published,
          'typescript/wow-react': {
            name: '@ahoo-wang/wow-react',
            version: '9.1.5',
            private: true,
          },
        }),
      ),
    /wow-react: private packages are never published\n.*wow-react: version 9\.1\.5 != 9\.1\.6/,
  );
});

test('only the latest line gets the latest dist-tag, and a superseded patch moves no line tag', () => {
  const tags = ['v9.0.18', 'v9.1.5', 'v9.1.6', 'vv5.22.3', 'v9.2.0-rc.1'];
  // The release tag itself exists on a release event.
  assert.equal(distTag('9.1.6', tags), 'latest');
  // A manual dispatch before tagging.
  assert.equal(distTag('9.1.7', tags), 'latest');
  assert.equal(distTag('9.2.0', tags), 'latest');
  assert.equal(distTag('9.0.19', tags), 'release-9.0');
  assert.equal(distTag('9.0.18', tags), 'release-9.0');
  assert.equal(distTag('8.11.6', tags), 'release-8.11');
  assert.equal(distTag('9.1.6', []), 'latest');
  // Publishing an older patch late after a newer stable patch of its own line
  // moves neither `latest` nor `release-X.Y`.
  assert.equal(distTag('9.1.5', tags), 'release-9.1.5');
  assert.equal(distTag('9.0.17', tags), 'release-9.0.17');
  // A pre-release of a newer patch on the same line does not supersede the
  // highest stable patch of that line.
  assert.equal(distTag('9.0.18', [...tags, 'v9.0.19-rc.1']), 'release-9.0');
  assert.throws(() => distTag('latest', tags));
});

test('a pre-release never gets the latest dist-tag', () => {
  const tags = ['v9.9.0', 'v10.0.0-alpha.1'];
  assert.equal(distTag('10.0.0-alpha.1', tags), 'alpha');
  assert.equal(distTag('10.0.0-alpha.2', []), 'alpha');
  assert.equal(distTag('9.3.0-beta.1', tags), 'beta');
  assert.equal(distTag('10.0.0-rc.0', tags), 'next');
  assert.equal(distTag('10.0.0-preview', tags), 'next');
  // Even above every stable tag, and with no tags at all.
  for (const version of ['10.0.0-alpha.1', '10.0.0-rc.0', '99.0.0-x'])
    assert.notEqual(distTag(version, []), 'latest');
  assert.throws(
    () =>
      publishArgs('/t/a.tgz', 'latest', {
        version: '10.0.0-alpha.1',
        dryRun: true,
        provenance: true,
      }),
    /pre-release: refusing the latest dist-tag/,
  );
  assert.throws(
    () => requireDistTag('10.0.0-beta.1', 'latest'),
    /refusing the latest dist-tag/,
  );
  assert.throws(() => requireDistTag('10.0.0-alpha.1', ''), /no dist-tag/);
  assert.throws(
    () => requireDistTag('not-a-version', 'alpha'),
    /not a version/,
  );
  assert.equal(requireDistTag('10.0.0-alpha.1', 'alpha'), 'alpha');
  assert.equal(requireDistTag('9.9.0', 'latest'), 'latest');
  assert.deepEqual(
    publishArgs('/t/a.tgz', 'alpha', {
      version: '10.0.0-alpha.1',
      dryRun: false,
      provenance: true,
    }),
    [
      'publish',
      '/t/a.tgz',
      '--access',
      'public',
      '--tag',
      'alpha',
      '--provenance',
    ],
  );
});

test('an existing version is skipped; a missing version or package is published', () => {
  const answers = {
    '@ahoo-wang/wow-client@9.1.5': () => '9.1.5\n',
    '@ahoo-wang/wow-client@9.1.6': () => '',
    '@ahoo-wang/wow-new@9.1.6': () => {
      throw Object.assign(new Error('Command failed'), {
        stderr: 'npm error code E404\nnpm error 404 Not Found',
      });
    },
    '@ahoo-wang/wow-down@9.1.6': () => {
      throw Object.assign(new Error('Command failed'), {
        stderr: 'npm error code ETIMEDOUT',
      });
    },
  };
  const run = ([command, spec, field]) => {
    assert.equal(command, 'view');
    assert.equal(field, 'version');
    return answers[spec]();
  };
  assert.equal(isPublished('@ahoo-wang/wow-client', '9.1.5', run), true);
  assert.equal(isPublished('@ahoo-wang/wow-client', '9.1.6', run), false);
  assert.equal(isPublished('@ahoo-wang/wow-new', '9.1.6', run), false);
  assert.throws(
    () => isPublished('@ahoo-wang/wow-down', '9.1.6', run),
    /Command failed/,
  );
});

test('CI publishes with provenance; a dry run neither signs nor uploads', () => {
  assert.deepEqual(
    publishArgs('/t/a.tgz', 'latest', {
      version: '9.9.0',
      dryRun: false,
      provenance: true,
    }),
    [
      'publish',
      '/t/a.tgz',
      '--access',
      'public',
      '--tag',
      'latest',
      '--provenance',
    ],
  );
  assert.deepEqual(
    publishArgs('/t/a.tgz', 'release-9.0', {
      version: '9.0.19',
      dryRun: true,
      provenance: true,
    }),
    [
      'publish',
      '/t/a.tgz',
      '--access',
      'public',
      '--tag',
      'release-9.0',
      '--dry-run',
    ],
  );
  assert.deepEqual(
    publishArgs('/t/a.tgz', 'latest', {
      version: '9.9.0',
      dryRun: false,
      provenance: false,
    }),
    ['publish', '/t/a.tgz', '--access', 'public', '--tag', 'latest'],
  );
});

test('tarballs are found by the name pnpm pack gives them', () => {
  assert.equal(
    tarballName('@ahoo-wang/wow-client', '9.2.0-rc.0'),
    'ahoo-wang-wow-client-9.2.0-rc.0.tgz',
  );
  assert.equal(tarballName('plain', '1.0.0'), 'plain-1.0.0.tgz');
});

test('a real publish ships only a clean checkout of the release tag', () => {
  const clean = {
    status: '',
    head: 'a'.repeat(40),
    tagCommit: 'a'.repeat(40),
    version: '9.2.0',
  };
  assert.equal(publishRefusal(clean), undefined);
  assert.match(
    publishRefusal({ ...clean, status: ' M typescript/wow-client/src/a.ts\n' }),
    /not clean.*\n M typescript\/wow-client\/src\/a\.ts$/s,
  );
  assert.match(
    publishRefusal({ ...clean, status: '?? stray.txt\n' }),
    /not clean/,
  );
  assert.match(
    publishRefusal({ ...clean, tagCommit: undefined }),
    /tag v9\.2\.0 does not exist/,
  );
  assert.match(
    publishRefusal({ ...clean, head: 'b'.repeat(40) }),
    /HEAD bbbbbbbbb is not the commit of v9\.2\.0 \(aaaaaaaaa\)/,
  );
});

/** Two tarballs as `--pack` leaves them, and the lines it printed for them. */
function packed() {
  const dir = mkdtempSync(join(tmpdir(), 'publish-npm-tarballs-'));
  roots.push(dir);
  const plan = [
    { name: '@ahoo-wang/wow-client', version: '9.1.6' },
    { name: '@ahoo-wang/wow-react', version: '9.1.6' },
  ];
  for (const { name, version } of plan)
    writeFileSync(join(dir, tarballName(name, version)), `${name} tarball`);
  return { dir, plan, recorded: tarballDigests(dir, plan) };
}

test('--pack records one sha256sum line per tarball, in publish order', () => {
  const { dir, plan, recorded } = packed();
  assert.equal(
    recorded,
    [
      `${createHash('sha256').update('@ahoo-wang/wow-client tarball').digest('hex')}  ahoo-wang-wow-client-9.1.6.tgz`,
      `${createHash('sha256').update('@ahoo-wang/wow-react tarball').digest('hex')}  ahoo-wang-wow-react-9.1.6.tgz`,
    ].join('\n'),
  );
  assert.deepEqual(digestProblems(dir, plan, recorded), []);
  // The step output ends in a newline; sha256sum lines read either way.
  assert.deepEqual(digestProblems(dir, plan, `${recorded}\n`), []);
  verifyTarballs(dir, plan, recorded);
});

test('a tarball whose SHA-256 differs from the one packed is refused', () => {
  const { dir, plan, recorded } = packed();
  const react = join(dir, 'ahoo-wang-wow-react-9.1.6.tgz');
  writeFileSync(react, '@ahoo-wang/wow-react tarball, rewritten');
  const actual = createHash('sha256')
    .update('@ahoo-wang/wow-react tarball, rewritten')
    .digest('hex');
  const packedAs = recorded.split('\n')[1].split(' ')[0];
  assert.deepEqual(digestProblems(dir, plan, recorded), [
    `ahoo-wang-wow-react-9.1.6.tgz: SHA-256 ${actual}, but it was packed as ${packedAs}`,
  ]);
  assert.throws(
    () => verifyTarballs(dir, plan, recorded),
    new RegExp(
      `^Error: refusing the tarballs in .*, which are not the ones packed:\\n  ahoo-wang-wow-react-9\\.1\\.6\\.tgz: SHA-256 ${actual}`,
    ),
  );
});

test('tarballs with no recorded SHA-256 are refused', () => {
  const { dir, plan, recorded } = packed();
  for (const missing of [undefined, '', '\n'])
    assert.throws(
      () => verifyTarballs(dir, plan, missing),
      /NPM_TARBALL_SHA256 is not set/,
    );
  const [client, react] = recorded.split('\n');
  assert.deepEqual(digestProblems(dir, plan, client), [
    'ahoo-wang-wow-react-9.1.6.tgz: no recorded SHA-256',
  ]);
  assert.deepEqual(
    digestProblems(
      dir,
      plan,
      [
        client,
        react,
        react,
        `${'0'.repeat(64)}  ahoo-wang-wow-generator-9.1.6.tgz`,
        'deadbeef  ahoo-wang-wow-client-9.1.6.tgz',
      ].join('\n'),
    ),
    [
      'ahoo-wang-wow-react-9.1.6.tgz: recorded twice',
      'not a sha256sum line: deadbeef  ahoo-wang-wow-client-9.1.6.tgz',
      'ahoo-wang-wow-generator-9.1.6.tgz: recorded, but the plan does not publish it',
    ],
  );
  rmSync(join(dir, 'ahoo-wang-wow-client-9.1.6.tgz'));
  assert.deepEqual(digestProblems(dir, plan, recorded), [
    'ahoo-wang-wow-client-9.1.6.tgz does not exist',
  ]);
});

test('publish-npm.mjs --tarballs refuses, before npm runs, a tarball that is not the one packed', () => {
  // The repository's own plan, with stand-in tarballs: the refusal comes
  // before any npm or git command, so nothing reaches a registry.
  const plan = publishPlan();
  const dir = mkdtempSync(join(tmpdir(), 'publish-npm-cli-'));
  roots.push(dir);
  for (const { name, version } of plan)
    writeFileSync(join(dir, tarballName(name, version)), name);
  const recorded = tarballDigests(dir, plan);
  const { name, version } = plan.at(-1);
  writeFileSync(join(dir, tarballName(name, version)), `${name}, rewritten`);
  const script = fileURLToPath(new URL('./publish-npm.mjs', import.meta.url));
  const rewritten = tarballName(name, version).replace(/\./g, '\\.');
  for (const [env, refusal] of [
    [
      { NPM_TARBALL_SHA256: recorded },
      new RegExp(`which are not the ones packed:\\n  ${rewritten}: SHA-256`),
    ],
    [{}, /NPM_TARBALL_SHA256 is not set/],
  ]) {
    const { status, stdout, stderr } = spawnSync(
      process.execPath,
      [script, '--dry-run', '--tarballs', dir],
      {
        encoding: 'utf8',
        env: { ...process.env, NPM_TARBALL_SHA256: '', ...env },
      },
    );
    assert.notEqual(status, 0);
    assert.match(stderr, refusal);
    assert.doesNotMatch(stdout, /publishing|npm publish/);
  }
});

test('rc-drill artifacts checks each release tag PUBLISHED packages from real publish-npm.mjs', () => {
  const repo = mkdtempSync(join(tmpdir(), 'rc-drill-npm-packages-'));
  roots.push(repo);
  const git = (...args) =>
    spawnSync('git', args, { cwd: repo, encoding: 'utf8' });
  assert.equal(git('init', '-q').status, 0);
  assert.equal(git('config', 'user.email', 'test@example.com').status, 0);
  assert.equal(git('config', 'user.name', 'Test').status, 0);
  assert.equal(git('config', 'commit.gpgsign', 'false').status, 0);
  assert.equal(git('config', 'tag.gpgsign', 'false').status, 0);

  const realPublishNpm = readFileSync(
    fileURLToPath(new URL('./publish-npm.mjs', import.meta.url)),
    'utf8',
  );
  const olderPublishNpm = realPublishNpm.replace(
    /^ *'typescript\/wow-ai-tools',\n/m,
    '',
  );
  assert.notEqual(
    olderPublishNpm,
    realPublishNpm,
    'expected typescript/wow-ai-tools entry in publish-npm.mjs',
  );

  const writeRelease = (publishNpmSource, manifests, tag) => {
    mkdirSync(join(repo, '.github', 'scripts'), { recursive: true });
    writeFileSync(
      join(repo, '.github', 'scripts', 'publish-npm.mjs'),
      publishNpmSource,
    );
    for (const [dir, name] of Object.entries(manifests)) {
      mkdirSync(join(repo, dir), { recursive: true });
      writeFileSync(join(repo, dir, 'package.json'), JSON.stringify({ name }));
    }
    assert.equal(git('add', '.').status, 0);
    assert.equal(git('commit', '-q', '-m', tag).status, 0);
    assert.equal(git('tag', tag).status, 0);
  };

  const older = PUBLISHED.filter(dir => dir !== 'typescript/wow-ai-tools');
  const olderManifests = Object.fromEntries(
    older.map(dir => [dir, `@ahoo-wang/${dir.split('/')[1]}`]),
  );
  // Prove npm_packages reads package.json's name rather than deriving it from the directory name.
  const newerManifests = {
    ...olderManifests,
    'typescript/wow-ai-tools': '@ahoo-wang/wow-ai-tools-custom',
  };
  writeRelease(olderPublishNpm, olderManifests, 'v10.0.0-rc.32');
  writeRelease(realPublishNpm, newerManifests, 'v10.0.0-rc.33');
  writeRelease('export const PUBLISHED = [];\n', {}, 'v10.0.0-empty');

  const releaseSh = fileURLToPath(
    new URL('../../test/rc-drill/lib/release.sh', import.meta.url),
  );
  const runArtifacts = (version, missingUrl = '') => {
    const evidence = mkdtempSync(join(tmpdir(), 'rc-drill-evidence-'));
    roots.push(evidence);
    const urlsLog = join(evidence, 'curl-urls.txt');
    const script = `
      root=$1
      version=$2
      release_sh=$3
      evidence=$4
      urls_log=$5
      missing_url=$6
      PLATFORM_IMAGES=(wow-ops-server)
      REGISTRIES=("ghcr.io/ahoo-wang|")
      is_local() { return 1; }
      ref() { echo "v$1"; }
      log() { echo "$*" >&2; }
      fail() { log "FAILED: $*"; return 1; }
      source "$release_sh"
      manifest() {
        printf 'docker-content-digest: sha256:0000000000000000000000000000000000000000000000000000000000000000\\r\\n' > "$evidence/artifacts/headers.tmp"
        printf '{"mediaType":"application/vnd.oci.image.index.v1+json","manifests":[{"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"sha256:0000000000000000000000000000000000000000000000000000000000000001","platform":{"os":"linux","architecture":"amd64"}},{"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"sha256:0000000000000000000000000000000000000000000000000000000000000002","platform":{"os":"linux","architecture":"arm64"}}]}'
      }
      curl() {
        local url="" arg
        for arg in "$@"; do url=$arg; done
        printf '%s\\n' "$url" >> "$urls_log"
        [ "$url" != "$missing_url" ]
      }
      artifacts "$version"
    `;
    const result = spawnSync(
      '/bin/bash',
      [
        '-euo',
        'pipefail',
        '-c',
        script,
        '--',
        repo,
        version,
        releaseSh,
        evidence,
        urlsLog,
        missingUrl,
      ],
      { encoding: 'utf8' },
    );
    const npmUrls = readFileSync(urlsLog, 'utf8')
      .trim()
      .split('\n')
      .filter(line => line.startsWith('https://registry.npmjs.org/'));
    return { result, npmUrls };
  };

  const rc32 = runArtifacts('10.0.0-rc.32');
  assert.equal(rc32.result.status, 0, rc32.result.stderr);
  assert.deepEqual(
    rc32.npmUrls,
    Object.values(olderManifests).map(
      name =>
        `https://registry.npmjs.org/${name.replace('/', '%2f')}/10.0.0-rc.32`,
    ),
  );

  const rc33 = runArtifacts('10.0.0-rc.33');
  assert.equal(rc33.result.status, 0, rc33.result.stderr);
  assert.deepEqual(
    rc33.npmUrls,
    PUBLISHED.map(
      dir =>
        `https://registry.npmjs.org/${newerManifests[dir].replace('/', '%2f')}/10.0.0-rc.33`,
    ),
  );

  // Also confirm a release whose manifests match the workspace checks every publishedNames() entry.
  writeRelease(
    realPublishNpm,
    Object.fromEntries(
      PUBLISHED.map((dir, index) => [dir, publishedNames()[index]]),
    ),
    'v10.0.0-rc.34',
  );
  const rc34 = runArtifacts('10.0.0-rc.34');
  assert.equal(rc34.result.status, 0, rc34.result.stderr);
  assert.deepEqual(
    rc34.npmUrls,
    publishedNames().map(
      name =>
        `https://registry.npmjs.org/${name.replace('/', '%2f')}/10.0.0-rc.34`,
    ),
  );

  // Missing npm package makes artifacts() return non-zero.
  const missingUrl =
    'https://registry.npmjs.org/@ahoo-wang%2fwow-ai-tools-custom/10.0.0-rc.33';
  const missing = runArtifacts('10.0.0-rc.33', missingUrl);
  assert.notEqual(missing.result.status, 0);
  assert.match(
    missing.result.stderr,
    /missing: @ahoo-wang\/wow-ai-tools-custom@10\.0\.0-rc\.33 on npm/,
  );

  // Empty PUBLISHED list aborts artifacts() through lines + npm_packages with a clear diagnostic.
  const empty = runArtifacts('10.0.0-empty');
  assert.notEqual(empty.result.status, 0);
  assert.deepEqual(empty.npmUrls, []);
  assert.match(
    empty.result.stderr,
    /no PUBLISHED npm packages in v10\.0\.0-empty/,
  );
});
