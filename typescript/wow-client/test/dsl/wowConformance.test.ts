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

import { readdirSync, readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { aggregationRules } from './conformance/aggregationRules';
import { filterRules } from './conformance/filterRules';
import { pagingRules } from './conformance/pagingRules';
import type { ConformanceRule } from './conformance/register';
import { serverRules } from './conformance/serverRules';

/**
 * Wow's own query rules, each mirrored here, satisfied by the shape of the
 * builders, or left to the server: the register is in `conformance/`, by
 * subject, in this order.
 */
const RULES: ConformanceRule[] = [
  ...filterRules,
  ...aggregationRules,
  ...pagingRules,
  ...serverRules,
];

const REPOSITORY = new URL('../../../../', import.meta.url);
const QUERY_API = 'api/query-api/src/main/kotlin/me/ahoo/wow/api/query/';

/**
 * Where Wow states these rules. A file that comes in here goes into
 * `ci-scope.mjs` too, so that a change of it runs this test.
 */
const SOURCES = [
  ...readdirSync(new URL(QUERY_API, REPOSITORY))
    .filter(name => name.endsWith('.kt'))
    .map(name => `${QUERY_API}${name}`),
  'backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/query/MongoMatchCompiler.kt',
  'core/spi/src/main/kotlin/me/ahoo/wow/spi/json/query/FilterExpressionJson.kt',
  'edge/http/src/main/kotlin/me/ahoo/wow/http/query/QueryBodies.kt',
  'query/query/src/main/kotlin/me/ahoo/wow/query/schema/QuerySchemaTypes.kt',
  'query/query/src/main/kotlin/me/ahoo/wow/query/schema/QuerySemanticType.kt',
  'query/query/src/main/kotlin/me/ahoo/wow/query/schema/QueryViolation.kt',
].map(path => ({
  file: path.slice(path.lastIndexOf('/') + 1),
  text: readFileSync(new URL(path, REPOSITORY), 'utf8')
    // A message written over two lines is one.
    .replace(/" \+\s*"/g, ''),
}));

/** The Kotlin file names in `SOURCES` that state `message`. */
function filesStating(message: string): string[] {
  const fixed = message
    .split(/\$\{[^}]*\}|\$\w+/)
    .map(part => part.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));
  const pattern = new RegExp(fixed.join('[^\\n]*?'));
  return SOURCES.filter(source => pattern.test(source.text)).map(
    source => source.file,
  );
}

/** The `.kt` filename cited by a rule's `source` pointer, if any. */
function citedFile(source: string): string | undefined {
  return /\b([A-Za-z0-9_]+\.kt)\b/.exec(source)?.[1];
}

/**
 * Whether Wow states `message` in the Kotlin file cited by `source` (when
 * given), or in any of `SOURCES` when `source` is omitted.
 */
function stated(message: string, source?: string): boolean {
  const files = filesStating(message);
  if (source === undefined) return files.length > 0;
  const cited = citedFile(source);
  return cited !== undefined && files.includes(cited);
}

describe('Wow query conformance', () => {
  const mirrored = RULES.filter(rule => rule.violate);
  const declared = RULES.filter(rule => !rule.violate);

  // A rule is what Wow states *somewhere*: `Query field is invalid` is stated
  // by QueryField, by Sort and by Projection, and the register carries one
  // entry each. Keying on the message alone would fold them into one and lose
  // two of the three without anything noticing.
  const identity = (rule: ConformanceRule) => `${rule.source} :: ${rule.wow}`;

  it('names every rule exactly once', () => {
    const names = RULES.map(identity);
    expect(new Set(names).size).toBe(names.length);
  });

  it('cites a distinct source for rules that share a message', () => {
    const byMessage = new Map<string, string[]>();
    for (const rule of RULES)
      byMessage.set(rule.wow, [
        ...(byMessage.get(rule.wow) ?? []),
        rule.source,
      ]);
    for (const [, sources] of byMessage)
      expect(new Set(sources).size).toBe(sources.length);
  });

  it('quotes every rule as Wow states it today, in the Kotlin file its source names', () => {
    // A rule Wow dropped, reworded, or moved: change its entry, and the
    // builder that mirrors it.
    expect(
      RULES.filter(rule => !stated(rule.wow, rule.source)).map(rule =>
        identity(rule),
      ),
    ).toEqual([]);
    expect(stated('$operator values cannot be blank.')).toBe(false);
    expect(
      stated('AND operands cannot be empty.', 'wow-api WrongFile.kt'),
    ).toBe(false);
  });

  it('gives a reason for every rule it does not exercise', () => {
    expect(
      declared
        .filter(rule => !rule.byConstruction && !rule.serverOnly)
        .map(rule => rule.wow),
    ).toEqual([]);
  });

  it.each(mirrored.map(rule => [rule.wow, rule] as const))(
    'refuses what Wow refuses: %s',
    (_name, rule) => {
      expect(rule.violate).toThrow(rule.throws ?? rule.wow);
    },
  );

  it('covers the rules this package is answerable for', () => {
    // A floor, so deleting a rule from the register is visible in the diff
    // rather than silently reducing what is checked.
    expect(mirrored.length).toBeGreaterThanOrEqual(50);
  });
});
