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

import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  distLabelImportCollisions,
  formatLabelImportCollisions,
  labelImportCollisions,
} from '../scripts/label-import-collisions.mjs';

describe('labelImportCollisions', () => {
  it('flags the #9475 React Compiler label mangled onto an aliased named import', () => {
    const code = [
      'import { c as e } from "react/compiler-runtime";',
      'export function Chart(props) {',
      '  const $ = e(2);',
      '  let out;',
      '  e: {',
      '    if (!props.ok) {',
      '      out = void 0;',
      '      break e;',
      '    }',
      '    out = props.value;',
      '  }',
      '  return out;',
      '}',
    ].join('\n');

    expect(labelImportCollisions(code, 'ui.js')).toEqual([
      {
        file: 'ui.js',
        line: 5,
        column: 3,
        kind: 'LabeledStatement',
        label: 'e',
      },
      {
        file: 'ui.js',
        line: 8,
        column: 13,
        kind: 'BreakStatement',
        label: 'e',
      },
    ]);
  });

  it('flags ContinueStatement, default imports, namespace imports, and non-aliased named imports', () => {
    const code = [
      'import d from "./default.js";',
      'import * as ns from "./ns.js";',
      'import { c } from "react/compiler-runtime";',
      'export function run(items) {',
      '  d: for (const item of items) {',
      '    if (item < 0) continue d;',
      '    ns: {',
      '      if (item === 0) break ns;',
      '      const inner = () => {',
      '        c: { break c; }',
      '      };',
      '      inner();',
      '    }',
      '  }',
      '}',
    ].join('\n');

    expect(labelImportCollisions(code, 'react.js')).toEqual([
      {
        file: 'react.js',
        line: 5,
        column: 3,
        kind: 'LabeledStatement',
        label: 'd',
      },
      {
        file: 'react.js',
        line: 6,
        column: 28,
        kind: 'ContinueStatement',
        label: 'd',
      },
      {
        file: 'react.js',
        line: 7,
        column: 5,
        kind: 'LabeledStatement',
        label: 'ns',
      },
      {
        file: 'react.js',
        line: 8,
        column: 29,
        kind: 'BreakStatement',
        label: 'ns',
      },
      {
        file: 'react.js',
        line: 10,
        column: 9,
        kind: 'LabeledStatement',
        label: 'c',
      },
      {
        file: 'react.js',
        line: 10,
        column: 20,
        kind: 'BreakStatement',
        label: 'c',
      },
    ]);
  });

  it('passes unmangled React Compiler bb0 labels and does not confuse exported alias names', () => {
    const code = [
      'import { c as _c } from "react/compiler-runtime";',
      'export function Chart(props) {',
      '  const $ = _c(2);',
      '  let out;',
      '  bb0: {',
      '    if (!props.ok) {',
      '      out = void 0;',
      '      break bb0;',
      '    }',
      '    out = props.value;',
      '  }',
      '  // `c` is the imported property name, not the local binding `_c`.',
      '  c: { break c; }',
      '  return out;',
      '}',
    ].join('\n');

    expect(labelImportCollisions(code, 'ui.js')).toEqual([]);
  });

  it('ignores object properties, ternaries, switch cases, strings, comments, and unlabeled break/continue', () => {
    const code = [
      'import { c as e } from "react/compiler-runtime";',
      'export function safe(flag, value) {',
      '  // e: { break e; }',
      '  const text = "e: { break e; }";',
      '  const obj = { e: flag ? e : 0 };',
      '  for (let i = 0; i < 2; i++) {',
      '    if (i === 0) continue;',
      '    switch (value) {',
      '      case e:',
      '        break;',
      '    }',
      '  }',
      '  return { text, obj };',
      '}',
    ].join('\n');

    expect(labelImportCollisions(code, 'safe.js')).toEqual([]);
  });

  it('scans a dist directory recursively and ignores non-JS files', () => {
    const dir = mkdtempSync(join(tmpdir(), 'fve-label-collisions-'));
    try {
      mkdirSync(join(dir, 'chunks'), { recursive: true });
      writeFileSync(
        join(dir, 'index.js'),
        'import { c as _c } from "react/compiler-runtime";\nexport function f() { bb0: { break bb0; } return _c(1); }\n',
      );
      writeFileSync(
        join(dir, 'chunks', 'bad.mjs'),
        'import { A as e } from "./shared.js";\nexport function g() { e: { break e; } return e; }\n',
      );
      writeFileSync(
        join(dir, 'ignored.d.ts'),
        'import { c as e } from "react/compiler-runtime";\n',
      );
      writeFileSync(join(dir, 'styles.css'), '.fve-root { color: red; }\n');

      const result = distLabelImportCollisions(dir);
      expect(result.scannedFiles).toBe(2);
      expect(result.collisions).toEqual([
        {
          file: 'chunks/bad.mjs',
          line: 2,
          column: 23,
          kind: 'LabeledStatement',
          label: 'e',
        },
        {
          file: 'chunks/bad.mjs',
          line: 2,
          column: 34,
          kind: 'BreakStatement',
          label: 'e',
        },
      ]);
      expect(formatLabelImportCollisions(result.collisions)).toEqual([
        'chunks/bad.mjs:2:23: LabeledStatement label "e" collides with top-level import binding "e"',
        'chunks/bad.mjs:2:34: BreakStatement label "e" collides with top-level import binding "e"',
      ]);
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
});
