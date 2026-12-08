/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import {
  moduleFormatProblems,
  singleCopyProbe,
} from './package-module-format.mjs';
import { ENTRIES } from './package-check.mjs';
import { ROOT } from './project-version.mjs';
import { HELD_BACK, PUBLISHED } from './publish-npm.mjs';

const manifest = dir =>
  JSON.parse(readFileSync(join(ROOT, dir, 'package.json'), 'utf8'));

test('the public packages agree on ESM-only module format', () => {
  assert.deepEqual(
    moduleFormatProblems(
      Object.fromEntries(
        [...PUBLISHED, ...HELD_BACK].map(dir => [dir, manifest(dir)]),
      ),
    ),
    [],
  );
});

test('moduleFormatProblems refuses CommonJS builds, require conditions, main entries and mismatched targets', () => {
  const cases = [
    [
      'missing type: module',
      {
        'typescript/pkg': {
          exports: {
            '.': {
              types: './dist/index.d.ts',
              import: './dist/index.es.js',
              default: './dist/index.es.js',
            },
          },
        },
      },
      [
        'typescript/pkg: type is undefined; published packages are ESM-only ("type": "module")',
      ],
    ],
    [
      'legacy main field',
      {
        'typescript/pkg': {
          type: 'module',
          main: './dist/index.cjs',
          exports: {
            '.': {
              types: './dist/index.d.ts',
              import: './dist/index.es.js',
              default: './dist/index.es.js',
            },
          },
        },
      },
      [
        'typescript/pkg: main is ./dist/index.cjs; ESM-only packages export through "exports" without "main"',
      ],
    ],
    [
      'require condition on export',
      {
        'typescript/pkg': {
          type: 'module',
          exports: {
            '.': {
              import: {
                types: './dist/index.d.ts',
                default: './dist/index.es.js',
              },
              require: {
                types: './dist/index.d.cts',
                default: './dist/index.cjs',
              },
            },
          },
        },
      },
      [
        'typescript/pkg: export . declares a require condition; published packages are ESM-only',
        'typescript/pkg: export . must declare string types, import and default targets',
      ],
    ],
    [
      'mismatched import and default',
      {
        'typescript/pkg': {
          type: 'module',
          exports: {
            '.': {
              types: './dist/index.d.ts',
              import: './dist/index.es.js',
              default: './dist/other.es.js',
            },
          },
        },
      },
      [
        'typescript/pkg: export . has import ./dist/index.es.js != default ./dist/other.es.js; import and require(esm) must load one module',
      ],
    ],
    [
      'cjs target file',
      {
        'typescript/pkg': {
          type: 'module',
          exports: {
            '.': {
              types: './dist/index.d.cts',
              import: './dist/index.cjs',
              default: './dist/index.cjs',
            },
          },
        },
      },
      [
        'typescript/pkg: export . points at a CommonJS file; published packages are ESM-only',
      ],
    ],
    [
      'non-object export target',
      {
        'typescript/pkg': {
          type: 'module',
          exports: {
            '.': './dist/index.js',
          },
        },
      },
      ['typescript/pkg: export . must declare types, import and default'],
    ],
    [
      'CSS and package.json exports are allowed as strings',
      {
        'typescript/pkg': {
          type: 'module',
          exports: {
            '.': {
              types: './dist/index.d.ts',
              import: './dist/index.js',
              default: './dist/index.js',
            },
            './styles.css': './dist/styles.css',
            './package.json': './package.json',
          },
        },
      },
      [],
    ],
  ];
  for (const [label, input, expected] of cases)
    assert.deepEqual(moduleFormatProblems(input), expected, label);
});

test('singleCopyProbe covers every published entry and the wow-client dual-copy hazards', () => {
  const script = singleCopyProbe(ENTRIES);
  for (const [specifier] of ENTRIES) assert.ok(script.includes(specifier));
  assert.match(script, /WowViewStore/);
  assert.match(script, /requestIdOf/);
});
