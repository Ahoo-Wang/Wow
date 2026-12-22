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

// The tests of scripts/pre-push.sh: `node --test scripts/pre-push.test.mjs`.

import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { cpSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('..', import.meta.url));
// A documentation check that fails while a file `gone` is there, and a Prettier that dislikes files called `ugly`.
const CHECK = "if (require('fs').existsSync('gone')) { console.error('a link leads nowhere'); process.exit(1); }";
const PRETTIER = "if (process.argv.some(path => /ugly/.test(path))) { console.error('ugly'); process.exit(1); }";

/** A clone with the hook installed by the command at the head of the script, on a branch. */
function clone(t) {
  const work = mkdtempSync(join(tmpdir(), 'pre-push-'));
  t.after(() => rmSync(work, { recursive: true, force: true }));
  const env = { ...process.env, HOME: work, GIT_CONFIG_NOSYSTEM: '1' };
  for (const who of ['AUTHOR', 'COMMITTER'])
    Object.assign(env, { [`GIT_${who}_NAME`]: 'a', [`GIT_${who}_EMAIL`]: 'a' });
  const git = (...args) => execFileSync('git', args, { cwd: work, env, encoding: 'utf8', stdio: 'pipe' });
  const write = (path, text = '') => {
    mkdirSync(dirname(join(work, path)), { recursive: true });
    writeFileSync(join(work, path), text);
  };
  const commit = () => {
    git('add', '-A');
    git('commit', '-qm', 'change');
  };
  /** Pushes, HEAD if nothing else is said: whether git took it, and what was printed. */
  const push = (args = ['HEAD:refs/heads/fix'], PATH = env.PATH) => {
    const { status, stderr } = spawnSync('git', ['push', 'origin', ...args], {
      cwd: work,
      env: { ...env, PATH },
      encoding: 'utf8',
    });
    return { taken: status === 0, said: stderr };
  };
  git('init', '-q', '-b', 'main');
  git('init', '-q', '--bare', 'origin.git');
  git('remote', 'add', 'origin', join(work, 'origin.git'));
  write('.gitignore', '/origin.git/\n/node_modules/\n');
  write(
    '.github/scripts/docs-layout.mjs',
    `import { createRequire } from 'node:module';\nconst require = createRequire(import.meta.url);\n${CHECK}`,
  );
  write('pnpm-workspace.yaml', 'catalog:\n  prettier: 3.10.2\n');
  write('package.json', '{}');
  write('node_modules/prettier/package.json', '{ "version": "3.10.2" }');
  write('node_modules/prettier/bin/prettier.cjs', PRETTIER);
  for (const path of ['scripts/pre-push.sh', '.github/scripts/format-changed.mjs'])
    cpSync(join(root, path), join(work, path));
  commit();
  git('push', '-q', 'origin', 'main');
  execFileSync('sh', ['-c', 'cp scripts/pre-push.sh "$(git rev-parse --git-path hooks)/pre-push"'], { cwd: work, env });
  git('switch', '-qc', 'fix');
  write('README.md');
  commit();
  return { git, write, commit, push };
}

test('a push with something CI would refuse is stopped, and says what', t => {
  const { git, write, commit, push } = clone(t);
  assert.deepEqual(push().taken, true);

  write('gone');
  commit();
  const refused = push();
  assert.ok(!refused.taken);
  assert.match(
    refused.said,
    /a link leads nowhere\npre-push: correct the above, or skip this with git push --no-verify/,
  );
  assert.ok(push(['--no-verify', 'HEAD:refs/heads/fix']).taken);

  git('rm', '-q', 'gone');
  write('ugly.ts');
  commit();
  assert.match(push().said, /^ugly\n[^]*pre-push: correct the above/);
});

test('the hook stops nobody for what the push does not hold, or for want of a program', t => {
  const { git, write, commit, push } = clone(t);
  // Not added: CI would not see it.
  write('gone');
  const untracked = push();
  assert.ok(untracked.taken, untracked.said);
  assert.match(untracked.said, /a link leads nowhere\npre-push: not stopped, since uncommitted files may be the cause/);
  commit();
  assert.ok(!push().taken);
  assert.ok(push(['HEAD~1:refs/heads/other']).taken, 'not the commit checked out');
  assert.ok(push(['--delete', 'other']).taken, 'a deletion');

  git('reset', '-q', '--hard', 'HEAD~1');
  write('ugly.ts');
  write('pnpm-workspace.yaml', 'catalog:\n  prettier: 4.0.0\n');
  commit();
  const other = push();
  assert.ok(other.taken, other.said);
  assert.match(other.said, /no Prettier 4\.0\.0 \(pnpm install\) or no origin\/main here/);
  const without = push(['HEAD:refs/heads/third'], '/usr/bin:/bin');
  assert.ok(without.taken, without.said);
});
