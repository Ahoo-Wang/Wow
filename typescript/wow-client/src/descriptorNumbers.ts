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

import type { QueryModelDescriptor } from './dsl/descriptor.js';
import {
  pastDoubles,
  pastSafeIntegers,
  textNumbersMap,
  textNumbersOr,
  type TextNumbers,
} from './exactJson.js';
import {
  COMMIT_NUMBERS,
  eventNumbers,
  SNAPSHOT_NUMBERS,
} from './recordNumbers.js';

/**
 * The marks of a member path, built up path by path: whether its own value
 * is always read as exact text (`exactNumber: true`), or as text only past a
 * safe integer ({@link pastSafeIntegers}) or past a double ({@link pastDoubles}),
 * plus its named members, array items (`'*'`), and dynamic map values (`map`).
 */
interface Node {
  exact: boolean;
  integers: boolean;
  doubles: boolean;
  readonly members: Map<string, Node>;
  map?: Node;
}

const node = (): Node => ({
  exact: false,
  integers: false,
  doubles: false,
  members: new Map(),
});

/**
 * Derives {@link TextNumbers} marks for a query model's rows from its
 * {@link QueryModelDescriptor}:
 *
 * - A field with `exactNumber: true` is marked as exact JSON text (`string`)
 *   for every value regardless of magnitude, providing a stable exact-number
 *   text contract at its logical path and each of its aliases.
 * - A field with `exactNumber: false` is left unmarked (read as plain JSON
 *   `number`).
 * - A field without `exactNumber` falls back to overflow-only fidelity:
 *   integers past ±(2^53 − 1) ({@link pastSafeIntegers}, #8975) and decimals
 *   that a double does not hold exactly ({@link pastDoubles}, #9023), leaving
 *   union fields that may also hold strings unmarked.
 * - Dynamic map patterns (`{key}`) and excluded keys are marked with
 *   {@link textNumbersMap} (#9030, #9162).
 *
 * Returns `undefined` when no field or dynamic pattern needs exact-number
 * handling.
 *
 * @param descriptor - The capability descriptor returned by `GET …/query`
 */
export function textNumbersFromDescriptor(
  descriptor: QueryModelDescriptor,
): TextNumbers | undefined {
  const arrays = new Set<string>(
    (descriptor.elements ?? []).map(element => element.path),
  );
  for (const field of descriptor.fields) {
    if (typeof field.scope === 'string') arrays.add(field.scope);
  }
  const root = node();
  const nodeAt = (path: string): Node => {
    let at = root;
    let prefix = '';
    for (const segment of path.split('.')) {
      at = segment === '{key}' ? mapStep(at) : step(at, segment);
      prefix = prefix === '' ? segment : `${prefix}.${segment}`;
      if (arrays.has(prefix)) at = step(at, '*');
    }
    return at;
  };
  const markOverflow = (path: string, types: readonly string[]) => {
    const at = nodeAt(path);
    at.integers ||= types.includes('integer');
    at.doubles ||= types.includes('decimal');
  };
  const markExact = (path: string) => {
    nodeAt(path).exact = true;
  };
  // A field that may also hold a string is left as JSON reads it: a digit
  // string read from it could be either, and one written to it would change
  // what it is compared with.
  const overflowExact = (types: readonly string[]) =>
    (types.includes('integer') || types.includes('decimal')) &&
    !types.includes('string');
  // A map key a pattern excludes at one `{key}` slot is a field of its own,
  // whose marks are its own: none unless it is declared a number, never the
  // pattern's (#9162).
  for (const entry of descriptor.dynamic ?? []) {
    if (!overflowExact(entry.types) || !entry.excludedKeys?.length) continue;
    const segments = entry.pattern.split('.');
    let slot = 0;
    for (let index = 0; index < segments.length; index++) {
      if (segments[index] !== '{key}') continue;
      const keys = entry.excludedKeys[slot++];
      if (!keys?.length) continue;
      const prefix = segments.slice(0, index);
      for (const key of keys) {
        nodeAt([...prefix, key].join('.'));
      }
    }
  }
  for (const field of descriptor.fields) {
    if (field.exactNumber === true) {
      markExact(field.path);
      for (const alias of field.aliases ?? []) markExact(alias);
      continue;
    }
    if (field.exactNumber === false) continue;
    if (!overflowExact(field.types)) continue;
    markOverflow(field.path, field.types);
    // A query may name the field by an alias, which the server reads as its
    // path: a filter's operand or a group's key on it is exact too.
    for (const alias of field.aliases ?? []) markOverflow(alias, field.types);
  }
  for (const entry of descriptor.dynamic ?? []) {
    if (overflowExact(entry.types)) markOverflow(entry.pattern, entry.types);
  }
  return root.members.size === 0 && root.map === undefined
    ? undefined
    : marks(root);
}

/**
 * The marks a descriptor's take the place of, by identity: those
 * {@link marksWith} took from an earlier one, and those of a type that has
 * none, the framework's own, which {@link recordOf} keeps.
 */
const REPLACED = new WeakSet<object>([SNAPSHOT_NUMBERS, COMMIT_NUMBERS]);

/**
 * The marks a client that reads by `held` reads by once it is handed
 * `descriptor` (internal, #10453): `held` where the client was given them, as
 * a generated one is, whose types rest on them; else the descriptor's, in
 * place of none or of those an earlier descriptor gave.
 */
export function marksWith(
  held: TextNumbers | undefined,
  descriptor: QueryModelDescriptor,
): TextNumbers | undefined {
  const replaced = typeof held === 'object' && REPLACED.has(held);
  if (held !== undefined && !replaced) return held;
  const marks = recordOf(descriptor);
  if (typeof marks === 'object') REPLACED.add(marks);
  return marks;
}

/**
 * The marks `descriptor` gives a record, and the framework's own of a
 * schedule where it gives none there: it lists what a query may name, so
 * Elasticsearch's leaves out what a rule of `schedules` holds, and none says
 * what a `ScheduleSet` does ({@link eventNumbers}).
 */
function recordOf(descriptor: QueryModelDescriptor): TextNumbers | undefined {
  const described = textNumbersFromDescriptor(descriptor);
  const record = described as Record<string, TextNumbers> | undefined;
  if (descriptor.model === 'snapshot') {
    return { ...SNAPSHOT_NUMBERS, ...record };
  }
  if (descriptor.model !== 'events') return described;
  const events = record?.events as Record<string, TextNumbers> | undefined;
  const event = events?.['*'];
  return {
    ...record,
    events: eventNumbers(event === undefined ? {} : { '*': event }),
  };
}

function step(at: Node, name: string): Node {
  let next = at.members.get(name);
  if (next === undefined) {
    next = node();
    at.members.set(name, next);
  }
  return next;
}

function mapStep(at: Node): Node {
  if (at.map === undefined) at.map = node();
  return at.map;
}

/**
 * A node's marks: its members' and dynamic map values', and a number of its
 * own read as exact text (`exact`) or past a double (`integers` / `doubles`).
 * A leaf's marks cover both a scalar and an array of scalars (`'*'`).
 */
function marks(at: Node): TextNumbers {
  if (at.members.size === 0 && at.map === undefined) {
    if (at.exact) return textNumbersOr({ '*': true });
    return at.integers || at.doubles ? own(at, { '*': own(at, {}) }) : {};
  }
  const named = members(at);
  const compound =
    at.map === undefined ? named : textNumbersMap(marks(at.map), named);
  return own(at, compound as Record<string, TextNumbers>);
}

/** `members`, with the kinds of number `at` reads as its text. */
function own(at: Node, members: Record<string, TextNumbers>): TextNumbers {
  if (at.exact) return textNumbersOr(members);
  const doubles = at.doubles ? pastDoubles(members) : members;
  return at.integers
    ? pastSafeIntegers(doubles as Record<string, TextNumbers>)
    : doubles;
}

function members(at: Node): Record<string, TextNumbers> {
  return Object.fromEntries(
    [...at.members].map(([name, child]) => [name, marks(child)]),
  );
}
