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

// The `max-lines` ceilings over 600 code lines, for the eslint.config.js of a
// workspace: each only shrinks. ESLint is not imported here but handed in: a
// job that installs one workspace alone links none at the root.

import { existsSync } from 'node:fs';

/** The code lines every main source may have, and needs no override for. */
const LIMIT = 600;
const CODE_LINES = { skipBlankLines: true, skipComments: true };

/**
 * The rule that refuses a ceiling its file is under. ESLint's own `max-lines`
 * counts: asked for at most 0 lines, it reports how many there are.
 */
const tightCeiling = maxLines => ({
  meta: { type: 'suggestion', schema: [{ type: 'integer' }] },
  create(context) {
    const [ceiling] = context.options;
    let reported = false;
    const report = ({ loc, data: { actual } }) => {
      reported = true;
      // A file over its ceiling is for the plain `max-lines` to refuse.
      if (actual >= ceiling) return;
      context.report({
        loc,
        message:
          actual <= LIMIT
            ? `${actual} code lines need no override; delete it`
            : `${actual} code lines; lower the ceiling of ${ceiling}`,
      });
    };
    const visitor = maxLines.create(
      Object.create(context, {
        options: { value: [{ max: 0, ...CODE_LINES }] },
        report: { value: report },
      }),
    );
    return {
      ...visitor,
      'Program:exit'(node) {
        visitor['Program:exit']?.(node);
        // A file without a code line is not over 0, so `max-lines` is silent.
        if (!reported)
          context.report({
            loc: { line: 1, column: 0 },
            message: '0 code lines need no override; delete it',
          });
      },
    };
  },
});

/**
 * The configuration blocks that hold each file of `ceilings`, `{ file: max }`,
 * to exactly the code lines it has. The files are relative to `configUrl`, the
 * `import.meta.url` of the configuration, and `maxLines` is the `max-lines` of
 * the ESLint that reads it. Throws for a file that is not there, and for a
 * ceiling that is no integer over 600.
 */
export function codeLineCeilings(configUrl, maxLines, ceilings) {
  const plugins = {
    'code-lines': { rules: { 'tight-ceiling': tightCeiling(maxLines) } },
  };
  return Object.entries(ceilings).map(([file, max]) => {
    if (!existsSync(new URL(file, configUrl)))
      throw new Error(
        `${file}: there is no such file; delete its max-lines ceiling`,
      );
    if (!(Number.isInteger(max) && max > LIMIT))
      throw new Error(
        `${file}: max-lines ceiling ${max} must be an integer over ${LIMIT}; delete it`,
      );
    return {
      files: [file],
      plugins,
      rules: {
        'max-lines': ['error', { max, ...CODE_LINES }],
        'code-lines/tight-ceiling': ['error', max],
      },
    };
  });
}
