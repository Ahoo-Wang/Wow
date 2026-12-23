/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

// What `cluster-bench.sh up` leaves behind (#9984). The script runs in a copy of the few files it reads, and what
// would build, or reach Google Cloud, is a stand-in, so nothing is created.

import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import {
  chmodSync,
  copyFileSync,
  mkdirSync,
  mkdtempSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';

const SCRIPT = '.github/gcp-ci/bench-cluster/cluster-bench.sh';
const COMPOSE = 'test/benchmarks/harness/compose.yml';

const OUTPUT = JSON.stringify(
  Object.fromEntries(
    Object.entries({
      project_id: 'p',
      zone: 'z',
      load_name: 'load',
      load_ip: '10.0.0.1',
      aux_name: '',
      aux_ip: '',
      app_names: ['app-1'],
      app_ips: ['10.0.0.2'],
      store_names: ['store-1'],
      store_ips: ['10.0.0.3'],
      bus_names: [],
      bus_ips: [],
    }).map(([name, value]) => [name, { value }]),
  ),
);

const STATE = [
  'data.google_compute_subnetwork.ci',
  'google_compute_disk.store_data[0]',
  'google_compute_firewall.bench_internal',
  'google_compute_instance.app[0]',
  'google_compute_instance.load',
].join('\n');

/** Runs `up` with a `terraform` whose subcommands do what `terraform` says, and the shell's status and words. */
function up(t, terraform) {
  const root = mkdtempSync(join(tmpdir(), 'cluster-bench-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const write = (file, text, mode = 0o755) => {
    mkdirSync(dirname(join(root, file)), { recursive: true });
    writeFileSync(join(root, file), text);
    chmodSync(join(root, file), mode);
  };
  for (const file of [SCRIPT, COMPOSE]) {
    mkdirSync(dirname(join(root, file)), { recursive: true });
    copyFileSync(join(ROOT, file), join(root, file));
  }
  write(join(dirname(SCRIPT), 'terraform.tfvars'), '');
  write('test/benchmarks/load/build/install/benchmark-load/bin/load', '');
  write('dist/bin/server', '');
  write('gradlew', '#!/bin/sh\nexit 0\n');
  write('bin/gcloud', '#!/bin/sh\nexit 0\n');
  write(
    'bin/terraform',
    `#!/bin/sh\ncase "$1" in\ninit) ;;\n${Object.entries({
      apply: 'exit 0',
      output: `echo '${OUTPUT}'`,
      state: `echo '${STATE}'`,
      ...terraform,
    })
      .map(([command, does]) => `${command}) ${does} ;;`)
      .join('\n')}\n*) exit 9 ;;\nesac\n`,
  );
  const run = spawnSync(
    'bash',
    [
      join(root, SCRIPT),
      'up',
      '--nodes=1',
      '--no-bus',
      `--server-dist=${join(root, 'dist')}`,
    ],
    {
      encoding: 'utf8',
      env: { ...process.env, PATH: `${join(root, 'bin')}:${process.env.PATH}` },
    },
  );
  return { status: run.status, said: run.stderr };
}

test('an up that fails once terraform applies names each machine and disk that is still billed, and how to remove it', t => {
  for (const [step, terraform] of [
    ['the apply itself, halfway', { apply: 'exit 3' }],
    ['a later step', { output: 'exit 3' }],
  ]) {
    const { status, said } = up(t, terraform);
    assert.notEqual(status, 0, step);
    assert.match(said, /up did not finish/, step);
    assert.deepEqual(
      said.match(/^ {2}(?:data\.)?google_\S+$/gm),
      [
        '  google_compute_disk.store_data[0]',
        '  google_compute_instance.app[0]',
        '  google_compute_instance.load',
      ],
      step,
    );
    assert.match(said, /cluster-bench\.sh down$/m, step);
  }
});

test('an up that cannot list what it left says so, and one that left nothing does not', t => {
  const unlisted = up(t, { apply: 'exit 3', state: 'exit 1' });
  assert.notEqual(unlisted.status, 0);
  assert.match(unlisted.said, /could not list its state/);
  assert.match(unlisted.said, /cluster-bench\.sh down$/m);

  const nothing = up(t, { apply: 'exit 3', state: 'exit 0' });
  assert.notEqual(nothing.status, 0);
  assert.doesNotMatch(nothing.said, /up did not finish/);
});

test('an up that finishes says only that the cluster is up', t => {
  const { status, said } = up(t, {});
  assert.equal(status, 0, said);
  assert.match(said, /Cluster UP!/);
  assert.doesNotMatch(said, /up did not finish/);
});
