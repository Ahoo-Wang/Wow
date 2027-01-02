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
import { test } from 'node:test';
import { codeLineCeilings } from './eslint-max-lines.mjs';

// The job of these tests installs no package, so a stub stands in for ESLint's
// `max-lines`; the lint of each workspace runs the real one.

const FILE = 'eslint-max-lines.mjs';
const LOC = { line: 1, column: 0 };
const COUNTED = { skipBlankLines: true, skipComments: true };

/** A `max-lines` that finds the code lines its source code is said to have. */
const maxLines = {
  create: ({ options: [option], sourceCode, report }) => ({
    'Program:exit'() {
      const { max, ...counted } = option;
      assert.deepEqual(counted, COUNTED);
      if (sourceCode.codeLines > max)
        report({
          loc: LOC,
          messageId: 'exceed',
          data: { max, actual: sourceCode.codeLines },
        });
    },
  }),
};

/** What the ceiling's own rule reports for a file with `codeLines`. */
function reports(ceiling, codeLines) {
  const [{ plugins, rules }] = codeLineCeilings(import.meta.url, maxLines, {
    [FILE]: ceiling,
  });
  const [severity, ...options] = rules['code-lines/tight-ceiling'];
  assert.equal(severity, 'error');
  const reported = [];
  // Frozen, as the context that ESLint hands to a rule is.
  const context = Object.freeze({
    options,
    sourceCode: { codeLines },
    report: descriptor => reported.push(descriptor),
  });
  const visitor = plugins['code-lines'].rules['tight-ceiling'].create(context);
  visitor['Program:exit']();
  return reported;
}

test('a ceiling its file is under is refused, and growth is left to max-lines', () => {
  for (const [codeLines, message] of [
    [0, '0 code lines need no override; delete it'],
    [590, '590 code lines need no override; delete it'],
    [600, '600 code lines need no override; delete it'],
    [601, '601 code lines; lower the ceiling of 624'],
    [610, '610 code lines; lower the ceiling of 624'],
    [624, undefined],
    [700, undefined],
  ])
    assert.deepEqual(
      reports(624, codeLines),
      message ? [{ loc: LOC, message }] : [],
      `${codeLines} code lines`,
    );
});

test('a ceiling that is no integer over the default limit is refused', () => {
  for (const ceiling of [0, 500, 600, 624.5, '624', undefined]) {
    assert.throws(
      () => codeLineCeilings(import.meta.url, maxLines, { [FILE]: ceiling }),
      /must be an integer over 600/,
      `ceiling ${ceiling}`,
    );
  }
});

test('each file has a block of its own, which max-lines holds to its ceiling', () => {
  const blocks = codeLineCeilings(import.meta.url, maxLines, {
    [FILE]: 624,
    'pre-push.sh': 709,
  });
  assert.deepEqual(
    blocks.map(({ files, rules }) => [files, rules['max-lines']]),
    [
      [[FILE], ['error', { max: 624, ...COUNTED }]],
      [['pre-push.sh'], ['error', { max: 709, ...COUNTED }]],
    ],
  );
});

test('a ceiling of a file that is gone is refused', () => {
  assert.throws(
    () => codeLineCeilings(import.meta.url, maxLines, { 'gone.mjs': 624 }),
    /^Error: gone\.mjs: there is no such file/,
  );
});
