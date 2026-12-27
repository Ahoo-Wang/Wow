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

import { VIEW_CONFIG_FEATURES, type Issue } from '../model/index.js';
import { issue } from './fieldKind.js';
import { isNonBlankString, isPlainObject } from './values.js';

/** Written out whole, so that a search for a code finds where it is raised. */
const CODES = {
  config: {
    invalid: 'config.requires.invalid',
    unsupported: 'config.requires.unsupported',
  },
  definition: {
    invalid: 'definition.requires.invalid',
    unsupported: 'definition.requires.unsupported',
  },
} as const;

/**
 * Judges a `requires` list: what a config or a definition says its reader has
 * to understand. `[]` when this release understands all of it.
 *
 * A newer release may give a stored member a meaning this one does not know.
 * Read by the old meaning, such a view would show wrong numbers without a
 * word, so whatever is not understood is an error, and a list that cannot be
 * read is one too: nobody can say what it asked for. Every caller asks this
 * before it looks at anything else and stops when it finds something, because
 * the rest may have any shape.
 */
export function validateRequires(
  requires: unknown,
  prefix: keyof typeof CODES,
  supported: ReadonlySet<string>,
): Issue[] {
  if (requires === undefined) return [];
  const codes = CODES[prefix];
  if (!Array.isArray(requires)) return [issue(codes.invalid, ['requires'])];

  const issues: Issue[] = [];
  const unknown = new Set<string>();
  for (const [index, token] of requires.entries() as Iterable<
    [number, unknown]
  >) {
    if (!isNonBlankString(token))
      issues.push(issue(codes.invalid, ['requires', index]));
    else if (!supported.has(token)) unknown.add(token);
  }
  if (unknown.size > 0)
    issues.push(
      issue(codes.unsupported, ['requires'], {
        features: [...unknown]
          .sort((a, b) => (a < b ? -1 : a > b ? 1 : 0))
          .join(', '),
      }),
    );
  return issues;
}

/**
 * What a view config requires that this release does not understand
 * (`validateRequires`). Something that is no config at all requires nothing:
 * its own rules say what is wrong with it.
 */
export function configRequiresIssues(config: unknown): Issue[] {
  return isPlainObject(config)
    ? validateRequires(config.requires, 'config', VIEW_CONFIG_FEATURES)
    : [];
}
