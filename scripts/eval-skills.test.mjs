/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

// The tests of scripts/eval-skills.mjs: `node --test scripts/eval-skills.test.mjs`.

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
import { fileURLToPath } from 'node:url';
import {
  createOutDir,
  exitCode,
  passFailure,
  remainingBudgetAfterPass,
  runSkill,
} from './eval-skills.mjs';

test('remainingBudgetAfterPass stops later passes when a pass writes no result or hits the cost ceiling (#9984)', () => {
  assert.equal(
    remainingBudgetAfterPass(2, { result: { costUsd: 0.75 }, code: 0 }),
    1.25,
  );
  assert.equal(
    remainingBudgetAfterPass(2, { result: undefined, code: 1 }),
    0,
  );
  assert.equal(
    remainingBudgetAfterPass(2, { result: undefined, code: 0 }),
    0,
  );
  assert.equal(
    remainingBudgetAfterPass(2, { result: { costUsd: 1.9 }, code: 2 }),
    0,
  );
  assert.equal(
    remainingBudgetAfterPass(1, { result: { costUsd: 1.5 }, code: 0 }),
    0,
  );
});

/** Creates a fake `claude` script that logs each invocation and obeys per-pass instructions. */
function makeFakeClaude(t, scriptBody) {
  const dir = mkdtempSync(join(tmpdir(), 'eval-skills-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const bin = join(dir, 'fake-claude');
  const log = join(dir, 'invocations.jsonl');
  const outDir = join(dir, 'out');
  mkdirSync(outDir, { recursive: true });
  writeFileSync(
    bin,
    `#!${process.execPath}\n` +
      `import { appendFileSync, writeFileSync } from 'node:fs';\n` +
      `const args = process.argv.slice(2);\n` +
      `const tag = args[args.indexOf('--tag') + 1];\n` +
      `const json = args[args.indexOf('--json') + 1];\n` +
      `const maxCost = args[args.indexOf('--max-cost-usd') + 1];\n` +
      `appendFileSync(${JSON.stringify(log)}, JSON.stringify({ tag, maxCost }) + '\\n');\n` +
      `${scriptBody}\n`,
  );
  chmodSync(bin, 0o755);
  return {
    dir,
    bin,
    log,
    outDir,
    invocations: () =>
      readFileSync(log, 'utf8')
        .trim()
        .split('\n')
        .filter(Boolean)
        .map(line => JSON.parse(line)),
  };
}

test('runSkill skips later passes when an earlier pass writes no result file (#9984)', t => {
  const fake = makeFakeClaude(
    t,
    `if (tag === 'activation') process.exit(1);
     writeFileSync(json, JSON.stringify({ costUsd: 0.5, cases: [] }));`,
  );
  const entry = runSkill({
    skill: 'demo',
    cwd: fake.dir,
    outDir: fake.outDir,
    claude: fake.bin,
    passes: ['activation', 'behavior'],
    passArgs: {
      activation: ['--tag', 'activation', '--ablation', 'none'],
      behavior: ['--tag', 'behavior', '--ablation', 'with-without'],
    },
    maxCost: 2,
    runs: 1,
    concurrency: 1,
  });

  assert.deepEqual(fake.invocations(), [{ tag: 'activation', maxCost: '2' }]);
  assert.equal(entry.passes.activation.code, 1);
  assert.equal(entry.passes.activation.costUnknown, true);
  assert.equal(entry.passes.behavior.skipped, true);
  assert.equal(entry.passes.behavior.code, 2);
});

test('runSkill shares the remaining per-skill budget across passes when results are written (#9984)', t => {
  const fake = makeFakeClaude(
    t,
    `const cost = tag === 'activation' ? 0.75 : 0.5;
     writeFileSync(json, JSON.stringify({ costUsd: cost, cases: [] }));`,
  );
  const entry = runSkill({
    skill: 'demo',
    cwd: fake.dir,
    outDir: fake.outDir,
    claude: fake.bin,
    passes: ['activation', 'behavior'],
    passArgs: {
      activation: ['--tag', 'activation', '--ablation', 'none'],
      behavior: ['--tag', 'behavior', '--ablation', 'with-without'],
    },
    maxCost: 2,
    runs: 1,
    concurrency: 1,
  });

  assert.deepEqual(fake.invocations(), [
    { tag: 'activation', maxCost: '2' },
    { tag: 'behavior', maxCost: '1.25' },
  ]);
  assert.equal(entry.cost, 1.25);
  assert.equal(entry.passes.activation.code, 0);
  assert.equal(entry.passes.behavior.code, 0);
});

test('passFailure says why a pass measured less than it was to, and nothing of a whole one', () => {
  for (const [pass, reason] of [
    [{ code: 0, partial: false, metrics: { errors: 0 } }, undefined],
    [{ code: 0 }, undefined],
    [{ code: 1, partial: false }, 'exit 1 (error)'],
    [{ code: 2, skipped: true }, 'exit 2 (cost ceiling hit)'],
    [{ code: 3 }, 'exit 3 (error)'],
    [{ code: 0, costUnknown: true }, 'exit 0 (no result written)'],
    [{ code: 0, partial: true }, 'exit 0 (partial)'],
    [{ code: 2, partial: 'max cost' }, 'exit 2 (stopped: max cost)'],
    [{ code: 0, metrics: { errors: 2 } }, 'exit 0 (2 run errors)'],
    [
      { code: 1, costUnknown: true, metrics: { errors: 1 } },
      'exit 1 (error, no result written, 1 run errors)',
    ],
  ])
    assert.equal(passFailure(pass), reason, JSON.stringify(pass));
});

test('the script exits 0 only when every run of every pass was measured', t => {
  /** What the script exits with when `claude` exits 0 and writes `result`. */
  const exitOf = result => {
    const fake = makeFakeClaude(
      t,
      result === undefined
        ? ''
        : `writeFileSync(json, ${JSON.stringify(JSON.stringify(result))});`,
    );
    const entry = runSkill({
      skill: 'demo',
      cwd: fake.dir,
      outDir: fake.outDir,
      claude: fake.bin,
      passes: ['behavior'],
      passArgs: { behavior: ['--tag', 'behavior'] },
      maxCost: 2,
      runs: 1,
      concurrency: 1,
    });
    assert.equal(entry.passes.behavior.code, 0);
    return exitCode([entry]);
  };
  const run = { passed: true, score: 1 };
  const errored = { error: 'API error: 529' };
  const stopped = { ...run, error: 'Reached maximum number of turns (2)' };
  const arms = (withSkill, without) => ({
    cases: [{ arms: { with: [withSkill], without: [without] } }],
  });

  assert.equal(exitOf(arms(run, run)), 0);
  // A run that stops at its turn limit is graded, in either arm.
  assert.equal(exitOf(arms(stopped, stopped)), 0);
  // SKILLS_EVAL_CASE may leave a pass without a case.
  assert.equal(exitOf({ cases: [] }), 0);
  assert.equal(exitOf(arms(errored, run)), 1);
  assert.equal(exitOf(arms(run, errored)), 1);
  assert.equal(exitOf({ ...arms(run, run), partial: true }), 1);
  // An empty reason does not make a pass that stopped part-way a whole one.
  assert.equal(exitOf({ cases: [], partial: true, partialReason: '' }), 1);
  assert.equal(exitOf(undefined), 1);
});

test('a pass that left out a run of a case it was to measure fails the script', t => {
  const run = { passed: true, score: 1 };
  const errored = { error: 'API error: 529' };
  const stopped = { ...run, error: 'Reached maximum number of turns (2)' };
  /** The behavior pass and the script's exit code when `claude` exits 0 and writes `result`. */
  const measured = (result, { ablation, runs }) => {
    const fake = makeFakeClaude(
      t,
      `writeFileSync(json, ${JSON.stringify(JSON.stringify(result))});`,
    );
    const entry = runSkill({
      skill: 'demo',
      cwd: fake.dir,
      outDir: fake.outDir,
      claude: fake.bin,
      passes: ['behavior'],
      passArgs: { behavior: ['--tag', 'behavior', '--ablation', ablation] },
      maxCost: 2,
      runs,
      concurrency: 1,
    });
    assert.equal(entry.passes.behavior.code, 0);
    return { pass: entry.passes.behavior, exit: exitCode([entry]) };
  };
  const both = { ablation: 'with-without', runs: 2 };
  const alone = { ablation: 'none', runs: 1 };
  const whole = { arms: { with: [run, run], without: [run, run] } };

  for (const [cases, options] of [
    [[{ arms: { with: [run], without: [run, run] } }], both],
    [[{ arms: { with: [run, run], without: [run] } }], both],
    [[{ arms: { with: [run, run] } }], both],
    [[{ arms: { with: [run, run], without: null } }], both],
    // One case among others that are whole.
    [[whole, { arms: { with: [run], without: [run, run] } }, whole], both],
    [[{ arms: { with: [] } }], alone],
    [[{ arms: { without: [run] } }], alone],
    [[{}], alone],
  ]) {
    const label = JSON.stringify({ cases, options });
    const { pass, exit } = measured({ cases }, options);
    assert.equal(exit, 1, label);
    assert.equal(
      passFailure(pass),
      'exit 0 (stopped: missing expected runs)',
      label,
    );
  }
  for (const [cases, options] of [
    [[whole, whole], both],
    // A run that stops at its turn limit is graded.
    [[{ arms: { with: [stopped, run], without: [run, stopped] } }], both],
    [[{ arms: { with: [run] } }], alone],
    // SKILLS_EVAL_CASE may leave a pass without a case, whatever its runs.
    [[], both],
    [[], alone],
  ]) {
    const { pass, exit } = measured({ cases }, options);
    assert.equal(exit, 0, JSON.stringify({ cases, options }));
    assert.equal(pass.partial, false);
  }

  // The CLI's own reason comes first; without one, the runs left out are it.
  const cases = [{ arms: { with: [run] } }];
  for (const [partialReason, partial] of [
    ['max cost', 'max cost'],
    ['', 'missing expected runs'],
  ]) {
    const { pass } = measured({ cases, partial: true, partialReason }, both);
    assert.equal(pass.partial, partial);
  }
  // A run that ended in an error is not left out: it counts as an error alone.
  const { pass } = measured({ cases: [{ arms: { with: [errored] } }] }, alone);
  assert.equal(passFailure(pass), 'exit 0 (1 run errors)');
});

test('a pass that writes no result is not read as what an earlier run left', t => {
  const fake = makeFakeClaude(t, '');
  const stale = join(fake.outDir, 'activation.json');
  writeFileSync(stale, JSON.stringify({ costUsd: 0.1, cases: [] }));
  const entry = runSkill({
    skill: 'demo',
    cwd: fake.dir,
    outDir: fake.outDir,
    claude: fake.bin,
    passes: ['activation'],
    passArgs: { activation: ['--tag', 'activation'] },
    maxCost: 2,
    runs: 1,
    concurrency: 1,
  });
  assert.equal(entry.passes.activation.code, 0);
  assert.equal(entry.passes.activation.costUnknown, true);
  assert.equal(exitCode([entry]), 1);
  assert.equal(existsSync(stale), false);
});

test('a result file that lists no cases counts as no result', t => {
  /** The skill's outcome when its first of two passes exits 0 and writes `result`. */
  const entryOf = result => {
    const fake = makeFakeClaude(
      t,
      `writeFileSync(json, ${JSON.stringify(JSON.stringify(result))});`,
    );
    const entry = runSkill({
      skill: 'demo',
      cwd: fake.dir,
      outDir: fake.outDir,
      claude: fake.bin,
      passes: ['activation', 'behavior'],
      passArgs: {
        activation: ['--tag', 'activation'],
        behavior: ['--tag', 'behavior'],
      },
      maxCost: 2,
      runs: 1,
      concurrency: 1,
    });
    return { entry, ran: fake.invocations().length };
  };
  for (const result of [null, {}, [], 'done', { cases: {} }]) {
    const label = JSON.stringify(result);
    const { entry, ran } = entryOf(result);
    assert.equal(entry.costUnknown, true, label);
    assert.equal(entry.passes.activation.code, 0, label);
    assert.equal(entry.passes.activation.costUnknown, true, label);
    // No budget is left of an unknown cost, so the second pass never starts.
    assert.equal(entry.passes.behavior.skipped, true, label);
    assert.equal(ran, 1, label);
    assert.equal(exitCode([entry]), 1, label);
  }
  const { entry, ran } = entryOf({ cases: [] });
  assert.equal(entry.costUnknown, undefined);
  assert.equal(ran, 2);
  assert.equal(exitCode([entry]), 0);
});

test('runs that start in the same millisecond share no result directory', t => {
  const fake = makeFakeClaude(
    t,
    `writeFileSync(json, JSON.stringify({ costUsd: 0.25, cases: [] }));`,
  );
  const stamp = '2026-12-31T00-00-00-000Z';
  const outDirs = Array.from({ length: 3 }, () =>
    createOutDir(fake.dir, stamp),
  );
  assert.equal(new Set(outDirs).size, 3);
  for (const outDir of outDirs)
    assert.ok(
      outDir.startsWith(
        join(fake.dir, 'evals', 'results', `summary-${stamp}-`),
      ),
      outDir,
    );
  // A run that writes nothing neither reads nor deletes the other's result.
  const [written, silent] = outDirs;
  const run = (outDir, claude) =>
    runSkill({
      skill: 'demo',
      cwd: fake.dir,
      outDir,
      claude,
      passes: ['activation'],
      passArgs: { activation: ['--tag', 'activation'] },
      maxCost: 2,
      runs: 1,
      concurrency: 1,
    });
  assert.equal(run(written, fake.bin).cost, 0.25);
  const quiet = run(silent, makeFakeClaude(t, '').bin);
  assert.equal(quiet.costUnknown, true);
  assert.equal(existsSync(join(written, 'activation.json')), true);
});

test('a pass or a skill named twice is refused before anything runs', t => {
  const fake = makeFakeClaude(t, '');
  assert.throws(
    () =>
      runSkill({
        skill: 'demo',
        cwd: fake.dir,
        outDir: fake.outDir,
        claude: fake.bin,
        passes: ['behavior', 'behavior'],
        passArgs: { behavior: ['--tag', 'behavior'] },
        maxCost: 2,
        runs: 1,
        concurrency: 1,
      }),
    { name: 'RangeError', message: /more than once: behavior/ },
  );

  /** Runs the script as a person does, over the fake `claude`. */
  const cli = (args, env) =>
    spawnSync(
      process.execPath,
      [fileURLToPath(new URL('eval-skills.mjs', import.meta.url)), ...args],
      {
        env: { ...process.env, CLAUDE_BIN: fake.bin, ...env },
        encoding: 'utf8',
      },
    );
  const passes = cli(['wow-develop'], {
    SKILLS_EVAL_PASSES: 'behavior, behavior',
  });
  assert.equal(passes.status, 2, passes.stderr);
  assert.match(passes.stderr, /a pass more than once: behavior/);
  const skills = cli(['wow-develop', 'wow-develop'], {});
  assert.equal(skills.status, 2, skills.stderr);
  assert.match(skills.stderr, /Skills named more than once: wow-develop/);
  assert.equal(existsSync(fake.log), false, 'claude was started');
});

test('one failed pass of one skill fails the script', () => {
  const whole = { passes: { activation: { code: 0 }, behavior: { code: 0 } } };
  const failed = { passes: { activation: { code: 0 }, behavior: { code: 1 } } };
  assert.equal(exitCode([]), 0);
  assert.equal(exitCode([whole, whole]), 0);
  assert.equal(exitCode([whole, failed]), 1);
});
