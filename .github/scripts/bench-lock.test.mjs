/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
// The harness's batch lock (test/benchmarks/harness/lock.sh), its functions sourced alone with stubs of bench.sh's
// log and options, against a lock of its own: no harness command runs, so no store or container is touched.
import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import {
  chmodSync,
  existsSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  readlinkSync,
  symlinkSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { basename, dirname, join } from 'node:path';
import { test } from 'node:test';

const LOCK_SH = join(
  import.meta.dirname,
  '../../test/benchmarks/harness/lock.sh',
);

/**
 * A bash prelude: bench.sh's log and options stubbed, the lock at [lock], lock.sh sourced; under bench.sh's own shell
 * options when [strict], where a failed assignment ends the script.
 */
const prelude = (lock, strict = false) => `${strict ? 'set -euo pipefail' : ''}
log() { echo "$*" >&2; }
OPTIONS=""
parse() { local a; for a in "$@"; do OPTIONS="$OPTIONS\${a#--}
"; done; }
opt() { local line value="$2"; while IFS= read -r line; do [ "\${line%%=*}" = "$1" ] && value=\${line#*=}; done <<EOF
$OPTIONS
EOF
echo "$value"; }
WOW_BENCH_LOCK=${JSON.stringify(lock)}
. ${JSON.stringify(LOCK_SH)}
`;

const bash = (lock, script, env = {}, strict = false) =>
  spawnSync('bash', ['-c', `${prelude(lock, strict)}\n${script}`], {
    encoding: 'utf8',
    env: { ...process.env, ...env },
  });

const fresh = () => join(mkdtempSync(join(tmpdir(), 'bench-lock-')), 'lock');
const holder = lock => readFileSync(join(lock, 'holder'), 'utf8');
/** A pid that is gone: a shell's, once it has exited. */
const gonePid = () =>
  spawnSync('bash', ['-c', 'echo $$'], { encoding: 'utf8' }).stdout.trim();
/** The take-over's mutex links beside [lock], by name. */
const mutexes = lock =>
  readdirSync(dirname(lock)).filter(name =>
    name.startsWith(`${basename(lock)}.takeover.`),
  );

/** Four takers, each with a live pid of its own, racing for [lock]: the winners' names. */
const race = lock => {
  // The four sleeps start first and end only once every taker has finished, so a winner's pid lives until the last
  // taker is done: a taker however late finds a live holder's lock, which it never takes over.
  const result = bash(
    lock,
    `pids=""; for owner in a b c d; do sleep 30 & pids="$pids $!"; done
    takers=""; set -- $pids
    for owner in a b c d; do ( lock_take "$owner" "$1" "" && echo "won $owner" ) & takers="$takers $!"; shift; done
    wait $takers; kill $pids`,
  );
  return {
    winners: result.stdout
      .split('\n')
      .filter(line => line.startsWith('won '))
      .map(line => line.slice(4)),
    output: result.stdout + result.stderr,
  };
};

test('a lock is taken once, holds its owner, pid and start, and refuses another live owner saying who and how to wait', () => {
  const lock = fresh();
  const taken = bash(lock, `lock_take main ${process.pid} ""`);
  assert.equal(taken.status, 0);
  assert.match(
    holder(lock),
    new RegExp(`^owner=main\\npid=${process.pid}\\nsince=\\d+\\n$`),
  );
  assert.equal(
    bash(lock, `lock_take main ${process.pid} ""`).status,
    0,
    'its owner takes it again',
  );
  const refused = bash(lock, `lock_take other ${process.pid} ""`);
  assert.equal(refused.status, 1);
  assert.match(
    refused.stderr,
    new RegExp(
      `held by main \\(pid ${process.pid}, since \\d\\d:\\d\\d:\\d\\d\\); wait for it with --wait`,
    ),
  );
  assert.match(holder(lock), /^owner=main\n/);
});

test('a lock whose pid is gone is taken over; one whose pid lives is not', () => {
  const lock = fresh();
  const gone = spawnSync('bash', ['-c', 'echo $$'], {
    encoding: 'utf8',
  }).stdout.trim();
  assert.equal(bash(lock, `lock_take crashed ${gone} ""`).status, 0);
  const over = bash(lock, `lock_take next ${process.pid} ""`);
  assert.equal(over.status, 0);
  assert.match(
    over.stderr,
    new RegExp(`taking over the lock of crashed \\(pid ${gone}, gone\\)`),
  );
  assert.match(holder(lock), /^owner=next\n/);
  assert.equal(bash(lock, `lock_take third ${process.pid} ""`).status, 1);
});

test("the guard lets the owner's commands and its descendants pass, and refuses everyone else's", () => {
  const lock = fresh();
  // A live holder that is no ancestor of the guarded commands: a process of its own.
  const other = spawn('sleep', ['30']);
  assert.equal(
    bash(lock, 'lock_guard; echo passed').stdout.trim(),
    'passed',
    'no lock: every command passes',
  );
  bash(lock, `lock_take batch ${other.pid} ""`);
  const refused = bash(lock, 'lock_guard; echo passed');
  assert.equal(refused.status, 2);
  assert.equal(refused.stdout, '');
  assert.match(
    refused.stderr,
    /held by batch \(pid \d+, since .*\); this command waits for no one: wait for the batch with bench\.sh lock --wait/,
  );
  assert.equal(
    bash(lock, 'lock_guard; echo passed', {
      WOW_BENCH_OWNER: 'batch',
    }).stdout.trim(),
    'passed',
  );
  // A lock held by this shell's own pid: the guard runs in a process that descends from it.
  const own = bash(
    lock,
    'rm -rf "$LOCK_DIR"; lock_take mine $$ ""; ( lock_guard; echo passed )',
  );
  assert.equal(own.stdout.trim(), 'passed');
  other.kill();
});

test('a waiting taker queues behind the holder, saying who holds it, and takes the lock the moment it is released', async () => {
  const lock = fresh();
  bash(lock, `lock_take first ${process.pid} ""`);
  const waiter = spawn(
    'bash',
    ['-c', `${prelude(lock)}\nlock_take second $$ 20 && echo taken`],
    {
      env: process.env,
    },
  );
  let out = '';
  let err = '';
  waiter.stdout.on('data', chunk => (out += chunk));
  waiter.stderr.on('data', chunk => (err += chunk));
  await new Promise(resolve => setTimeout(resolve, 1500));
  assert.equal(out, '', 'it waits while the holder lives');
  assert.match(err, /waiting for the harness: held by first/);
  assert.equal(bash(lock, 'lock_release first').status, 0);
  const code = await new Promise(resolve => waiter.on('exit', resolve));
  assert.equal(code, 0);
  assert.equal(out.trim(), 'taken');
  assert.match(holder(lock), /^owner=second\n/);
  bash(lock, 'lock_release second');
  assert.equal(existsSync(lock), false);
});

test("a bounded wait gives up after its seconds; unlock leaves another owner's lock alone", () => {
  const lock = fresh();
  bash(lock, `lock_take holder ${process.pid} ""`);
  const timed = bash(lock, `lock_take late ${process.pid} 2`);
  assert.equal(timed.status, 1);
  assert.match(timed.stderr, /held by holder/);
  const other = bash(lock, 'bench_unlock --owner=late');
  assert.equal(other.status, 2);
  assert.match(other.stderr, /held by holder .*, not late: left alone/);
  assert.equal(bash(lock, 'bench_unlock --owner=holder').status, 0);
  assert.equal(existsSync(lock), false);
});

test('takers racing over one dead lock: one wins it, the others lose without removing it', () => {
  for (let round = 0; round < 10; round++) {
    const lock = fresh();
    bash(lock, `lock_take crashed ${gonePid()} ""`);
    // Exactly one winner is certain: the take-over's mutex lets one taker at a time re-read the lock, the first
    // replaces the dead one, and every later taker finds a live holder's lock (race).
    const { winners, output } = race(lock);
    assert.equal(winners.length, 1, `round ${round}: ${output}`);
    assert.match(holder(lock), new RegExp(`^owner=${winners[0]}\n`));
    assert.deepEqual(mutexes(lock), [], 'each taker removed its own mutex');
  }
});

test("a live holder's take-over mutex is never stale, whatever the clock says, and a taker gives up naming it", () => {
  const lock = fresh();
  bash(lock, `lock_take crashed ${gonePid()} ""`);
  // A taker inside the take-over (this test's process, alive) holds the mutex while the wall clock jumps 10 minutes.
  symlinkSync(String(process.pid), `${lock}.takeover.0`);
  const late = bash(
    lock,
    `date() { if [ "$1" = +%s ]; then echo $(( $(command date +%s) + 600 )); else command date "$@"; fi; }
    lock_take late $$ 2`,
  );
  assert.equal(late.status, 1);
  assert.match(
    late.stderr,
    new RegExp(
      `the take-over of crashed \\(pid \\d+, since [^)]*\\) by pid ${process.pid} \\(${lock}\\.takeover\\.0\\); wait for it with --wait`,
    ),
  );
  assert.match(
    holder(lock),
    /^owner=crashed\n/,
    "the dead lock stays for the mutex's holder to replace",
  );
  assert.equal(readlinkSync(`${lock}.takeover.0`), String(process.pid));
});

test("a gone holder's take-over mutex is passed over: one of the racing takers takes the dead lock over", () => {
  for (let round = 0; round < 10; round++) {
    const lock = fresh();
    bash(lock, `lock_take crashed ${gonePid()} ""`);
    // A taker that died inside the take-over left its mutex.
    symlinkSync(gonePid(), `${lock}.takeover.0`);
    const { winners, output } = race(lock);
    assert.equal(winners.length, 1, `round ${round}: ${output}`);
    assert.match(holder(lock), new RegExp(`^owner=${winners[0]}\n`));
    assert.deepEqual(
      mutexes(lock),
      ['lock.takeover.0'],
      "only the gone holder's mutex stays",
    );
  }
});

test('a lock whose holder is not written yet is never taken over', () => {
  const lock = fresh();
  bash(lock, 'mkdir "$LOCK_DIR"');
  const taker = bash(lock, 'lock_take late $$ ""');
  assert.equal(taker.status, 1);
  assert.match(taker.stderr, /held by a lock with no holder written yet/);
  assert.equal(existsSync(join(lock, 'holder')), false);
});

test("under bench.sh's set -euo pipefail, the guard passes with no lock and with a gone holder's, and no helper ends the script", () => {
  const lock = fresh();
  const strict = script => bash(lock, script, {}, true);
  const none = strict('lock_guard; echo passed');
  assert.equal(none.status, 0, none.stderr);
  assert.equal(none.stdout.trim(), 'passed', 'no lock: the guard passes');
  const gone = spawnSync('bash', ['-c', 'echo $$'], {
    encoding: 'utf8',
  }).stdout.trim();
  bash(lock, `lock_take crashed ${gone} ""`);
  const dead = strict('lock_guard; echo passed');
  assert.equal(dead.status, 0, dead.stderr);
  assert.equal(
    dead.stdout.trim(),
    'passed',
    "a gone holder's lock: the guard passes",
  );
  bash(lock, 'rm -rf "$LOCK_DIR"');
  const helpers = strict(
    'f=$(lock_field pid); b=$(lock_blocker); t=$(lock_time ""); lock_descends 1 || true; echo "done [$f]"',
  );
  assert.equal(helpers.status, 0, helpers.stderr);
  assert.equal(helpers.stdout.trim(), 'done []');
});

test("component, and inspect without --reuse, refuse while another batch holds the lock: each takes the holder's stores down (#9872)", () => {
  const lock = fresh();
  const dir = dirname(lock);
  const other = spawn('sleep', ['30']);
  bash(lock, `lock_take batch ${other.pid} ""`);
  // No JDK at JAVA_HOME and no real docker: a command that passed the guard would end before it starts or stops any.
  writeFileSync(join(dir, 'docker'), '#!/usr/bin/env bash\nexit 1\n');
  chmodSync(join(dir, 'docker'), 0o755);
  const bench = (...args) =>
    spawnSync(join(dirname(LOCK_SH), 'bench.sh'), args, {
      encoding: 'utf8',
      env: {
        ...process.env,
        PATH: `${dir}:${process.env.PATH}`,
        JAVA_HOME: dir,
        WOW_BENCH_LOCK: lock,
        WOW_BENCH_OWNER: '',
      },
    });
  for (const command of ['component', 'inspect']) {
    const refused = bench(command, `--out=${join(dir, 'out')}`);
    assert.equal(refused.status, 2);
    assert.match(refused.stderr, /the harness is held by batch/, command);
  }
  const reused = bench('inspect', '--reuse', `--out=${join(dir, 'out')}`);
  assert.doesNotMatch(reused.stderr, /is held by/, 'it reads a session');
  other.kill();
});

test("a lock is its owner's again by its name and its pid: another live batch of the same name is refused, a gone one's is taken over (#9872)", () => {
  const lock = fresh();
  const other = spawn('sleep', ['30']);
  bash(lock, `lock_take nightly ${other.pid} ""`);
  const second = bash(lock, 'lock_take nightly $$ ""');
  assert.equal(second.status, 1);
  assert.match(
    second.stderr,
    new RegExp(`held by nightly \\(pid ${other.pid}, `),
  );
  // A step of the holder's own, under its pid, takes it again.
  const own = bash(
    lock,
    'rm -rf "$LOCK_DIR"; lock_take nightly $$ ""; bash -c "echo \\$\\$; sleep 1" | { read -r pid; lock_take nightly "$pid" ""; } && echo again',
  );
  assert.equal(own.stdout.trim(), 'again', own.stderr);
  const gone = fresh();
  bash(gone, `lock_take nightly ${gonePid()} ""`);
  const over = bash(gone, `lock_take nightly ${other.pid} ""`);
  assert.equal(over.status, 0);
  assert.match(holder(gone), new RegExp(`^owner=nightly\npid=${other.pid}\n`));
  other.kill();
});
