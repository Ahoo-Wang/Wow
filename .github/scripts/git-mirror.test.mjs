/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync, spawn, spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import {
  chmodSync,
  existsSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';

// gitee-sync.yml's mirror on the runner's own git and ssh (#8474): the refs
// wearerequired/git-mirror-action carried at 6bbc55f, from one local bare
// repository to another, with no network and no key; and over SSH, the key's
// file and the host keys it is held to.

const SCRIPT = join(ROOT, '.github/scripts/git-mirror.sh');
const KNOWN_HOSTS = join(ROOT, '.github/scripts/git-mirror.known_hosts');

const git = (cwd, ...args) =>
  execFileSync('git', args, {
    cwd,
    encoding: 'utf8',
    env: {
      ...process.env,
      GIT_AUTHOR_NAME: 'mirror',
      GIT_AUTHOR_EMAIL: 'mirror@example.com',
      GIT_COMMITTER_NAME: 'mirror',
      GIT_COMMITTER_EMAIL: 'mirror@example.com',
    },
  });
const refs = repository =>
  git(repository, 'for-each-ref', '--format=%(refname) %(objectname)')
    .split('\n')
    .filter(Boolean)
    .sort();
const mirror = (directory, source, destination, env = {}) =>
  spawnSync('bash', [SCRIPT, source, destination], {
    cwd: directory,
    encoding: 'utf8',
    env: { ...process.env, RUNNER_TEMP: directory, ...env },
  });

/** A source with branches, a tag and refs a mirror leaves behind; a destination holding a branch the source lacks. */
function repositories() {
  const directory = mkdtempSync(join(tmpdir(), 'git-mirror-'));
  const source = join(directory, 'source.git');
  const destination = join(directory, 'destination.git');
  const work = join(directory, 'work');
  git(directory, 'init', '-q', '--bare', source);
  git(directory, 'init', '-q', '--bare', destination);
  git(directory, 'init', '-q', '-b', 'main', work);
  git(work, 'commit', '-q', '--allow-empty', '-m', 'one');
  git(work, 'branch', 'release-10.0');
  git(work, 'branch', 'feature/nested');
  git(work, 'tag', 'v10.0.0');
  git(work, 'tag', '-a', '-m', 'annotated', 'v10.0.1');
  git(work, 'push', '-q', source, '--all');
  git(work, 'push', '-q', source, '--tags');
  // What GitHub advertises beside branches and tags, which a destination may refuse.
  git(work, 'push', '-q', source, 'HEAD:refs/pull/1/head');
  git(work, 'push', '-q', source, 'HEAD:refs/notes/review');
  // A branch and a ref the destination has and the source does not.
  git(work, 'push', '-q', destination, 'HEAD:refs/heads/stale');
  git(work, 'push', '-q', destination, 'HEAD:refs/notes/destination-only');
  return { directory, source, destination, work };
}

test('it carries the branches and tags, drops every other ref, and deletes on the destination what the source lacks', t => {
  const { directory, source, destination, work } = repositories();
  t.after(() => rmSync(directory, { recursive: true, force: true }));
  const result = mirror(directory, source, destination);
  assert.equal(result.status, 0, result.stderr);
  const carried = refs(source).filter(ref =>
    /^refs\/(?:heads|tags)\//.test(ref),
  );
  assert.deepEqual(refs(destination), carried);
  assert.ok(carried.some(ref => ref.startsWith('refs/heads/feature/nested ')));
  assert.ok(carried.some(ref => ref.startsWith('refs/tags/v10.0.1 ')));
  assert.ok(!refs(destination).some(ref => ref.startsWith('refs/notes/')));
  // The next mirror: a branch deleted at the source is deleted on the destination, a rewritten branch and a moved tag
  // replace what the destination holds (a mirror push forces), a new commit is carried.
  git(work, 'push', '-q', source, ':refs/heads/release-10.0');
  git(work, 'commit', '-q', '--allow-empty', '-m', 'two');
  git(work, 'push', '-q', source, 'main');
  git(work, 'checkout', '-q', '-b', 'rewritten', 'main~1');
  git(work, 'commit', '-q', '--allow-empty', '-m', 'rewritten');
  git(work, 'push', '-q', '--force', source, 'HEAD:refs/heads/feature/nested');
  git(work, 'tag', '-f', 'v10.0.0', 'HEAD');
  git(work, 'push', '-q', '--force', source, 'refs/tags/v10.0.0');
  assert.equal(mirror(directory, source, destination).status, 0);
  assert.deepEqual(
    refs(destination),
    refs(source).filter(ref => /^refs\/(?:heads|tags)\//.test(ref)),
  );
  assert.ok(!refs(destination).some(ref => ref.includes('release-10.0')));
  // Nothing of the run is left behind.
  assert.deepEqual(
    execFileSync('ls', [directory], { encoding: 'utf8' })
      .split('\n')
      .filter(Boolean)
      .sort(),
    ['destination.git', 'source.git', 'work'],
  );
});

test('over SSH it holds the key in a 0600 file it removes, and checks the host keys against its known hosts', t => {
  const { directory, destination } = repositories();
  t.after(() => rmSync(directory, { recursive: true, force: true }));
  // An ssh that records what git hands it and the key file's mode, then fails as an unreachable host would.
  const bin = join(directory, 'bin');
  const log = join(directory, 'ssh.log');
  execFileSync('mkdir', [bin]);
  writeFileSync(
    join(bin, 'ssh'),
    `#!/usr/bin/env bash
printf '%s\\n' "$@" > '${log}'
echo "environment-key=\${SSH_PRIVATE_KEY:+present}" >> '${log}'
key=$4
stat -c %a "$key" >> '${log}' 2>/dev/null || stat -f %Lp "$key" >> '${log}'
echo "$key" >> '${log}'
exit 255
`,
  );
  chmodSync(join(bin, 'ssh'), 0o755);
  const result = mirror(
    directory,
    'git@github.com:mirror-test/source.git',
    destination,
    {
      PATH: `${bin}:${process.env.PATH}`,
      SSH_PRIVATE_KEY: 'not a key',
    },
  );
  assert.notEqual(
    result.status,
    0,
    'the mirror fails when the host cannot be reached',
  );
  const recorded = readFileSync(log, 'utf8').split('\n');
  const keyFile = recorded[3];
  // ssh keeps the first value it is given of an option: the script's come first, exactly these, and nothing after
  // them sets a checking option again (git adds only its SendEnv, then the host and its command).
  assert.deepEqual(recorded.slice(0, 12), [
    '-F',
    '/dev/null',
    '-i',
    keyFile,
    '-o',
    'IdentitiesOnly=yes',
    '-o',
    'StrictHostKeyChecking=yes',
    '-o',
    `UserKnownHostsFile=${KNOWN_HOSTS}`,
    '-o',
    'GlobalKnownHostsFile=/dev/null',
  ]);
  const later = recorded.slice(12);
  assert.ok(
    !later.some(
      arg =>
        /^(?:-F|-i|-o)$|StrictHostKeyChecking|KnownHostsFile|IdentitiesOnly|IdentityFile/.test(
          arg,
        ) && arg !== '-o',
    ) &&
      later.filter(arg => arg === '-o').length ===
        later.filter(arg => /^SendEnv=GIT_PROTOCOL$/.test(arg)).length,
    `nothing after the script's options changes the checking: ${later.join(' ')}`,
  );
  assert.ok(
    recorded.includes('environment-key='),
    'ssh inherits no SSH_PRIVATE_KEY from its environment',
  );
  assert.equal(recorded.at(-3), '600', "the key file is the owner's alone");
  assert.equal(recorded.at(-2), keyFile);
  assert.ok(keyFile.startsWith(directory), 'the key file is under RUNNER_TEMP');
  assert.ok(!existsSync(keyFile), 'the key file is removed on exit');
  assert.doesNotMatch(
    result.stderr + result.stdout,
    /not a key/,
    'the key is never printed',
  );
});

test("it refuses a repository over SSH without a key, rather than let ssh fall back to the runner's", t => {
  const { directory, destination } = repositories();
  t.after(() => rmSync(directory, { recursive: true, force: true }));
  for (const key of [undefined, '']) {
    const env = { ...process.env, RUNNER_TEMP: directory };
    delete env.SSH_PRIVATE_KEY;
    if (key !== undefined) env.SSH_PRIVATE_KEY = key;
    const result = spawnSync(
      'bash',
      [SCRIPT, 'git@github.com:mirror-test/source.git', destination],
      { cwd: directory, encoding: 'utf8', env },
    );
    assert.equal(result.status, 1);
    assert.match(
      result.stderr,
      /is reached over SSH, and SSH_PRIVATE_KEY is empty/,
    );
  }
});

test('a cancelled or timed-out step removes the key too: the signal reaches the whole process group', async t => {
  const { directory, destination } = repositories();
  t.after(() => rmSync(directory, { recursive: true, force: true }));
  // An ssh that records the key file's path, then hangs as a slow host would.
  const bin = join(directory, 'bin');
  const log = join(directory, 'ssh.log');
  execFileSync('mkdir', [bin]);
  writeFileSync(
    join(bin, 'ssh'),
    `#!/usr/bin/env bash
echo "$4" > '${log}'
sleep 30
`,
  );
  chmodSync(join(bin, 'ssh'), 0o755);
  for (const signal of ['SIGINT', 'SIGTERM']) {
    rmSync(log, { force: true });
    const child = spawn(
      'bash',
      [SCRIPT, 'git@github.com:mirror-test/source.git', destination],
      {
        cwd: directory,
        detached: true,
        stdio: 'ignore',
        env: {
          ...process.env,
          RUNNER_TEMP: directory,
          PATH: `${bin}:${process.env.PATH}`,
          SSH_PRIVATE_KEY: 'not a key',
        },
      },
    );
    const exited = new Promise(resolve => child.on('exit', resolve));
    // Wait on the event the signal must come after: ssh started, the key written.
    // The shell makes the log before it writes to it: an empty one is not written yet.
    const written = () =>
      existsSync(log) && readFileSync(log, 'utf8').endsWith('\n');
    for (let tries = 0; !written() && tries < 200; tries++) {
      await new Promise(resolve => setTimeout(resolve, 50));
    }
    const keyFile = readFileSync(log, 'utf8').trim();
    assert.ok(
      existsSync(keyFile),
      `the key file exists while ssh runs (${signal})`,
    );
    // The runner signals the step's whole process tree.
    process.kill(-child.pid, signal);
    await exited;
    assert.ok(!existsSync(keyFile), `the key file is removed on ${signal}`);
  }
});

test('its known hosts are the keys whose fingerprints GitHub and Gitee publish, and only those', () => {
  const text = readFileSync(KNOWN_HOSTS, 'utf8');
  const published = [
    ...text.matchAll(/^#\s+(\S+)\s+(ED25519|ECDSA|RSA)\s+SHA256:(\S+)$/gm),
  ].map(([, host, type, fingerprint]) => `${host} ${type} ${fingerprint}`);
  const types = {
    'ssh-ed25519': 'ED25519',
    'ecdsa-sha2-nistp256': 'ECDSA',
    'ssh-rsa': 'RSA',
  };
  const keys = text
    .split('\n')
    .filter(line => line && !line.startsWith('#'))
    .map(line => {
      const [host, type, blob] = line.split(/\s+/);
      const fingerprint = createHash('sha256')
        .update(Buffer.from(blob, 'base64'))
        .digest('base64')
        .replace(/=+$/, '');
      return `${host} ${types[type]} ${fingerprint}`;
    });
  assert.equal(published.length, 6);
  assert.deepEqual(keys.sort(), published.sort());
});

test('gitee-sync.yml serializes mirror runs with concurrency and drops the dead gh-pages push trigger (#8529)', () => {
  const workflow = readFileSync(
    join(ROOT, '.github/workflows/gitee-sync.yml'),
    'utf8',
  );
  assert.match(
    workflow,
    /^concurrency:\n {2}group: gitee-sync\n {2}cancel-in-progress: false$/m,
  );
  assert.match(workflow, /^ {4}branches:\n {6}- main$/m);
  assert.doesNotMatch(workflow, /^ {6}- gh-pages$/m);
});
