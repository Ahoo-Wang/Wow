/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import {
  chmodSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  readdirSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';
import { workflowJobs } from './test-support/workflow-jobs.mjs';

// Code installed without a lockfile never shares a cache scope, or the run's
// cache token, with a job whose verdict gates a merge (#8470). A job that runs
// such code restores and saves no cache, runs that code only inside
// run-unpinned.sh's container, and runs nothing on the runner after it. The
// container itself is held by run-unpinned.sh's own rows below.

const SCRIPT = join(ROOT, '.github/scripts/run-unpinned.sh');
const WORKFLOWS = readdirSync(join(ROOT, '.github/workflows'))
  .filter(file => /\.ya?ml$/.test(file))
  .sort();

/**
 * What runs code no lockfile pins: an install that is not frozen, an npm
 * install (a consumer project's, with its dependencies' install scripts), the
 * package check's consumer half (everything but `--only static`), and the
 * fetcher floor's check.
 */
const UNPINNED = [
  // pnpm installing or adding, whatever flags come first, unless frozen (`--frozen-lockfile=false` is not).
  /\bpnpm(?:\s+-{1,2}[\w-]+(?:=\S+)?)*\s+(?:i|install|add)\b(?![^\n]*--frozen-lockfile(?!=false))/,
  // npm installing or adding; npm's own CLI from the tarball npm-deploy checked against NPM_INTEGRITY is not:
  // its dependencies are bundled in it.
  /\bnpm(?:\s+-{1,2}[\w-]+(?:=\S+)?)*\s+(?:i|install|add)\b(?!\s+(?:--global|-g)\s+"\$RUNNER_TEMP\/\$tarball"\s*$)/,
  // A package fetched and run by name.
  /\b(?:npx|pnpx)\b/,
  /\bpnpm\s+dlx\b/,
  /\bnpm\s+(?:exec|x)\b/,
  /\byarn\b/,
  /\bcorepack\s+(?:\S+\s+)*\S+@/,
  // The package check's consumer half: everything but `--only static`, which it takes once (checkParts).
  /\bpackage-check\.mjs\b(?![^\n]*--only static)/,
  /\bfetcher-floor-check\.sh\b/,
];

/**
 * Jobs that still run such code on the runner, each with why and where it is
 * tracked: a new one fails the rule.
 */
const KNOWN = {
  'package-deploy.yml:npm-smoke':
    'the published packages from the registry after npm-deploy, on the tag scope (reads git tags)',
};

/** A step's shell text, its continuation lines joined. */
const runText = step => step.replace(/\\\n\s*/g, ' ');

/** The jobs of every workflow that run code no lockfile pins, with their steps. */
function unpinnedJobs() {
  const jobs = [];
  for (const file of WORKFLOWS) {
    for (const [name, job] of Object.entries(workflowJobs(file))) {
      if (job.steps.some(step => UNPINNED.some(re => re.test(runText(step)))))
        jobs.push({ id: `${file}:${name}`, ...job });
    }
  }
  return jobs;
}

test('the scan finds the jobs that run code no lockfile pins', () => {
  const ids = unpinnedJobs().map(({ id }) => id);
  for (const id of [
    'ci.yml:package',
    'ci.yml:fetcher-floor',
    'package-deploy.yml:npm-check',
    ...Object.keys(KNOWN),
  ])
    assert.ok(ids.includes(id), `${id}: the scan no longer finds it`);
});

test('package-deploy.yml npm-check runs consumer checks in run-unpinned.sh with read-only mounts and no runner Node.js (#8532)', () => {
  const job = workflowJobs('package-deploy.yml')['npm-check'];
  assert.ok(job, 'package-deploy.yml has no npm-check job');
  assert.doesNotMatch(job.body, /actions\/setup-node@/);
  assert.match(
    job.body,
    /^ {6}NODE_IMAGE: node:\d+\.\d+\.\d+@sha256:[0-9a-f]{64}$/m,
  );
  const lastStep = runText(job.steps.at(-1) ?? '');
  assert.match(
    lastStep,
    /\.github\/scripts\/run-unpinned\.sh\s+--image "\$NODE_IMAGE"\s+--ro "\$RUNNER_TEMP\/unpinned:\/work"\s+--ro "\$RUNNER_TEMP\/npm-tarballs:\/tarballs"\s+--env NPM_TARBALL_SHA256\s+--\s+node \.github\/scripts\/package-check\.mjs --tarballs \/tarballs --only consumer/,
  );
});

test('a job that runs code no lockfile pins restores and saves no cache, and runs that code only last, in run-unpinned.sh', () => {
  const problems = [];
  for (const { id, body, steps } of unpinnedJobs()) {
    if (id in KNOWN) continue;
    // No cache: setup-node's own (cache:, and the package manager cache its packageManager detection turns on, on
    // each setup-node), and no cache action in any form.
    if (/^\s*cache:/m.test(body))
      problems.push(`${id}: restores a cache (cache:)`);
    for (const step of steps)
      if (
        /uses: actions\/setup-node@/.test(step) &&
        !/^\s*package-manager-cache: false\s*$/m.test(step)
      )
        problems.push(
          `${id}: a setup-node without package-manager-cache: false`,
        );
    if (
      /uses: (?:actions\/cache(?:\/restore|\/save)?|gradle\/actions\/setup-gradle)@/.test(
        body,
      )
    )
      problems.push(`${id}: restores a cache (a cache action)`);
    // The unpinned code only in run-unpinned.sh, after its `--`.
    const unpinned = steps
      .map((step, index) => ({ text: runText(step), index }))
      .filter(({ text }) => UNPINNED.some(re => re.test(text)));
    for (const { text, index } of unpinned) {
      // The wrapper's call is the step's last logical line, and nothing follows it on that line: no second command,
      // no pipe, no background, no command substitution that runs on the runner around it.
      const lines = text.split('\n').filter(line => line.trim());
      const last = lines.at(-1) ?? '';
      const call =
        /^\s*(?:run:\s*)?\.github\/scripts\/run-unpinned\.sh\s.*?\s--\s(.*)$/.exec(
          last,
        );
      const before = lines.slice(0, -1).join('\n');
      if (
        !call ||
        /[;&|`]|\$\(/.test(call[1]) ||
        UNPINNED.some(re => re.test(before)) ||
        UNPINNED.some(re => re.test(last.slice(0, last.indexOf(' -- '))))
      )
        problems.push(
          `${id}: step ${index + 1} runs code no lockfile pins outside run-unpinned.sh, or after its call`,
        );
      // Its mounts are copies strictly under RUNNER_TEMP, never the workspace, never above it.
      for (const [, dir] of last.matchAll(/--r[ow]\s+"?([^":\s]+)/g))
        if (!dir.startsWith('$RUNNER_TEMP/') || dir.includes('..'))
          problems.push(
            `${id}: step ${index + 1} mounts ${dir}, not a copy under $RUNNER_TEMP`,
          );
      // The last step: nothing on the runner runs after it, from what it could write or beside what it left.
      if (index !== steps.length - 1)
        problems.push(`${id}: step ${index + 1} is not the job's last`);
    }
  }
  assert.deepEqual(problems, []);
});

/** run-unpinned.sh with a docker on PATH that records its arguments, in a fake runner's directories. */
function runWrapper(args, env = {}) {
  const directory = mkdtempSync(join(tmpdir(), 'run-unpinned-'));
  try {
    const bin = join(directory, 'bin');
    const log = join(directory, 'docker.log');
    mkdirSync(bin);
    writeFileSync(
      join(bin, 'docker'),
      `#!/usr/bin/env bash\nprintf '%s\\n' "$@" > '${log}'\n`,
    );
    chmodSync(join(bin, 'docker'), 0o755);
    const workspace = join(directory, 'workspace');
    const temp = join(directory, 'temp');
    mkdirSync(join(workspace, '.git'), { recursive: true });
    mkdirSync(join(temp, '_runner_file_commands'), { recursive: true });
    mkdirSync(join(temp, 'unpinned'));
    mkdirSync(join(temp, '_github_workflow'));
    mkdirSync(join(temp, 'with-git', '.git'), { recursive: true });
    execFileSync('ln', ['-s', workspace, join(temp, 'link-to-workspace')]);
    // A directory holding a socket, as a docker socket's would.
    mkdirSync(join(temp, 'sock'));
    execFileSync('python3', [
      '-c',
      `import socket; socket.socket(socket.AF_UNIX).bind(${JSON.stringify(join(temp, 'sock', 'docker.sock'))})`,
    ]);
    const resolve = arg =>
      arg.replaceAll('$WS', workspace).replaceAll('$TEMP', temp);
    const result = spawnSync('bash', [SCRIPT, ...args.map(resolve)], {
      encoding: 'utf8',
      env: {
        ...process.env,
        PATH: `${bin}:${process.env.PATH}`,
        GITHUB_WORKSPACE: workspace,
        RUNNER_TEMP: temp,
        GITHUB_ENV: join(temp, '_runner_file_commands', 'set_env'),
        GITHUB_PATH: join(temp, '_runner_file_commands', 'add_path'),
        GITHUB_OUTPUT: join(temp, '_runner_file_commands', 'set_output'),
        ...env,
      },
    });
    let recorded = null;
    try {
      recorded = readFileSync(log, 'utf8').split('\n').slice(0, -1);
    } catch {
      // docker never ran
    }
    return {
      ...result,
      recorded,
      temp: execFileSync('realpath', [temp], { encoding: 'utf8' }).trim(),
    };
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
}

const IMAGE =
  'node:24.23.0@sha256:9a870218441ce75f25e49dff2ab2a8eefd47004b77da810b4b51986adf4cffcc';

test('run-unpinned.sh runs the container with nothing of the runner but what it names', () => {
  const { status, stderr, recorded, temp } = runWrapper(
    [
      '--image',
      IMAGE,
      '--rw',
      '$TEMP/unpinned:/work',
      '--env',
      'NPM_TARBALL_SHA256',
      '--',
      'node',
      '-v',
    ],
    {
      NPM_TARBALL_SHA256: 'x',
      GITHUB_TOKEN: 'secret',
      ACTIONS_RUNTIME_TOKEN: 'secret',
    },
  );
  assert.equal(status, 0, stderr);
  assert.deepEqual(recorded, [
    'run',
    '--rm',
    '--init',
    '--user',
    `${process.getuid()}:${process.getgid()}`,
    '--cap-drop',
    'ALL',
    '--security-opt',
    'no-new-privileges',
    '--mount',
    'type=tmpfs,destination=/home/unpinned,tmpfs-mode=1777',
    '-e',
    'HOME=/home/unpinned',
    '-e',
    'CI=true',
    '-e',
    'COREPACK_ENABLE_DOWNLOAD_PROMPT=0',
    '-e',
    'NPM_TARBALL_SHA256',
    '--mount',
    `type=bind,source=${temp}/unpinned,destination=/work`,
    '--workdir',
    '/work',
    IMAGE,
    'node',
    '-v',
  ]);
  // No token, socket or runner variable reaches it: docker passes only what -e names.
  assert.ok(
    !recorded.some(arg =>
      /TOKEN|docker\.sock|^GITHUB_|^ACTIONS_|--env-file|--privileged|--pid|--network=host/.test(
        arg,
      ),
    ),
  );
});

test("run-unpinned.sh refuses what a later step could read as code, the runner's own variables and a floating image", () => {
  const cases = [
    // Only a directory strictly under RUNNER_TEMP, none of the runner's own there.
    [['--rw', '$WS:/work'], /not strictly under RUNNER_TEMP/],
    [['--ro', '$WS/.git:/git'], /not strictly under RUNNER_TEMP/],
    [['--rw', '$TEMP:/work'], /not strictly under RUNNER_TEMP/],
    [['--rw', '$TEMP/../workspace:/work'], /not strictly under RUNNER_TEMP/],
    [
      ['--rw', '$TEMP/link-to-workspace:/work'],
      /not strictly under RUNNER_TEMP/,
    ],
    [['--rw', '$TEMP/_runner_file_commands:/work'], /is the runner's own/],
    [['--rw', '$TEMP/_github_workflow:/work'], /is the runner's own/],
    [['--rw', '$TEMP/with-git:/work'], /holds a \.git directory/],
    [['--rw', '$TEMP/sock:/sock'], /holds a socket/],
    // Nothing reaches docker's --mount as another key.
    [
      ['--rw', '$TEMP/unpinned:/work,source=$WS'],
      /without a comma, a quote, = or a newline/,
    ],
    // Only the variables it allows by name.
    [
      ['--env', 'GITHUB_TOKEN'],
      /only NPM_TARBALL_SHA256 reaches the container/,
    ],
    [
      ['--env', 'ACTIONS_RUNTIME_TOKEN'],
      /only NPM_TARBALL_SHA256 reaches the container/,
    ],
    [
      ['--env', 'WOW_GRADLE_CACHE_PASSWORD'],
      /only NPM_TARBALL_SHA256 reaches the container/,
    ],
  ];
  for (const [args, message] of cases) {
    const { status, stderr, recorded } = runWrapper([
      '--image',
      IMAGE,
      ...args,
      '--',
      'true',
    ]);
    assert.equal(status, 2, args.join(' '));
    assert.match(stderr, message, args.join(' '));
    assert.equal(recorded, null, `docker never runs: ${args.join(' ')}`);
  }
  for (const image of [
    'node:24.23.0',
    'node@sha256:9a870218441ce75f25e49dff2ab2a8eefd47004b77da810b4b51986adf4cffcc',
    'node:latest',
    // Read by docker as a flag (-e …), with the next argument as the image.
    '-ex:y@sha256:9a870218441ce75f25e49dff2ab2a8eefd47004b77da810b4b51986adf4cffcc',
  ]) {
    const { status, stderr, recorded } = runWrapper([
      '--image',
      image,
      '--',
      'true',
    ]);
    assert.equal(status, 2, image);
    assert.match(stderr, /by its tag and digest/);
    assert.equal(recorded, null);
  }
});
