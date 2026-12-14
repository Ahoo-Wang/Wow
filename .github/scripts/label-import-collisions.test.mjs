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

import assert from 'node:assert/strict';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, relative } from 'node:path';
import { test } from 'node:test';
import {
  formatLabelImportCollisions,
  listJsFiles,
} from './label-import-collisions.mjs';

test('listJsFiles recursively lists only .js and .mjs files in sorted order', () => {
  const dir = mkdtempSync(join(tmpdir(), 'label-collisions-files-'));
  try {
    mkdirSync(join(dir, 'nested'), { recursive: true });
    writeFileSync(join(dir, 'ui.js'), '');
    writeFileSync(join(dir, 'theme-check.mjs'), '');
    writeFileSync(join(dir, 'nested', 'chunk.js'), '');
    writeFileSync(join(dir, 'ui.d.ts'), '');
    writeFileSync(join(dir, 'ui.js.map'), '');
    writeFileSync(join(dir, 'styles.css'), '');

    const listed = listJsFiles(dir).map(file =>
      relative(dir, file).replaceAll('\\', '/'),
    );
    assert.deepEqual(listed, ['nested/chunk.js', 'theme-check.mjs', 'ui.js']);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('formatLabelImportCollisions formats file, position, node kind and label', () => {
  const formatted = formatLabelImportCollisions(
    [
      {
        file: 'ui.js',
        line: 42,
        column: 3,
        kind: 'LabeledStatement',
        label: 'e',
      },
      {
        file: 'react-abc.js',
        line: 10,
        column: 7,
        kind: 'BreakStatement',
        label: 'e',
      },
    ],
    '@ahoo-wang/wow-view-engine: ',
  );
  assert.deepEqual(formatted, [
    '@ahoo-wang/wow-view-engine: ui.js:42:3: LabeledStatement label "e" collides with top-level import binding "e"',
    '@ahoo-wang/wow-view-engine: react-abc.js:10:7: BreakStatement label "e" collides with top-level import binding "e"',
  ]);
});
