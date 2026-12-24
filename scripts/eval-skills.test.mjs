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
import {
  chmodSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { remainingBudgetAfterPass, runSkill } from './eval-skills.mjs';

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
