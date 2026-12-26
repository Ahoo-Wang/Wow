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
  chosenBy,
  kind,
  mapValuesOf,
  pastDouble,
  pastDoubles,
  pastSafe,
  pastSafeIntegers,
  textNumbersBy,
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
    if (field.kind === 'array') arrays.add(field.path);
  }
  for (const entry of descriptor.dynamic ?? []) {
    if (entry.kind === 'array') arrays.add(entry.pattern);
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

/** Whether `marks` is an explicit empty `{}`: reads every number as JSON does. */
function isEmptyMarks(marks: TextNumbers): boolean {
  return (
    typeof marks === 'object' &&
    Object.keys(marks).length === 0 &&
    Object.getOwnPropertySymbols(marks).length === 0
  );
}

/** Whether `marks` can serve as a `WeakMap` key (object or lazy function). */
function isWeakKey(
  marks: TextNumbers | undefined,
): marks is Exclude<TextNumbers, true> {
  return (
    (typeof marks === 'object' && marks !== null) || typeof marks === 'function'
  );
}

/** Attaches outer overflow scalar marks (`pastDoubles`, `pastSafeIntegers`) from either side. */
function withOverflow(
  marks: TextNumbers,
  given: TextNumbers,
  described: TextNumbers,
): TextNumbers {
  let result = marks;
  if (pastDouble(given) || pastDouble(described)) {
    result = pastDoubles(result as Record<string, TextNumbers>);
  }
  if (pastSafe(given) || pastSafe(described)) {
    result = pastSafeIntegers(result as Record<string, TextNumbers>);
  }
  return result;
}

/**
 * The original given marks behind marks produced by {@link marksWith}, and
 * framework-only defaults ({@link SNAPSHOT_NUMBERS}, {@link COMMIT_NUMBERS})
 * whose given marks are `undefined`. Remembering the original given marks
 * lets a later descriptor replace an earlier one while keeping what the
 * client was given.
 */
const GIVEN = new WeakMap<object, TextNumbers | undefined>([
  [SNAPSHOT_NUMBERS, undefined],
  [COMMIT_NUMBERS, undefined],
]);

/**
 * The marks a client that reads by `held` reads by once it is handed
 * `descriptor` (internal, #10453, #10722): the marks the client was given
 * decide for the fields they name, while `descriptor`'s marks decide for the
 * rest, replacing any earlier descriptor's. An explicit `{}` keeps reading
 * every number as JSON does.
 */
export function marksWith(
  held: TextNumbers | undefined,
  descriptor: QueryModelDescriptor,
): TextNumbers | undefined {
  const base = isWeakKey(held) && GIVEN.has(held) ? GIVEN.get(held) : held;
  const result = mergeMarks(base, recordOf(descriptor));
  if (isWeakKey(result) && result !== base) GIVEN.set(result, base);
  return result;
}

/**
 * Merges `given` marks with `described` marks: `given` decides for every path
 * it names (and an explicit `{}` opts out of descriptor marks at that node),
 * while `described` fills in the rest.
 */
function mergeMarks(
  given: TextNumbers | undefined,
  described: TextNumbers | undefined,
): TextNumbers | undefined {
  if (given === described || described === undefined) return given;
  if (given === undefined) return described;
  if (given === true || isEmptyMarks(given)) return given;
  if (typeof given === 'function') {
    let resolved: TextNumbers | undefined;
    return () => (resolved ??= mergeMarks(given(), described)!);
  }
  if (typeof described === 'function') described = described();

  // `TextNumbersOr`: scalar numbers are always exact (`true`); merge the
  // compound side when the other side has one.
  if (kind(given, false) === true) {
    const descCompound = kind(described, true);
    if (descCompound === undefined || descCompound === true) return given;
    const merged = mergeMarks(kind(given, true), descCompound);
    return merged === undefined ? true : textNumbersOr(merged);
  }
  if (described === true) return textNumbersOr(given);
  if (kind(described, false) === true) {
    const descCompound = kind(described, true);
    return textNumbersOr(
      mergeMarks(given, descCompound === true ? undefined : descCompound)!,
    );
  }

  // `TextNumbersByName`: merge matching discriminants case-by-case, or apply
  // the other side to every case and to the default `'*'` case.
  const givenBy = chosenBy(given);
  const descBy = chosenBy(described);
  if (givenBy !== undefined) {
    const cases: Record<string, TextNumbers> = {};
    if (descBy !== undefined && givenBy.discriminant === descBy.discriminant) {
      const givenDefault = givenBy.cases['*'];
      const fallbackDefault = descBy.cases['*'];
      for (const [name, caseMarks] of Object.entries(givenBy.cases)) {
        const fallback = Object.prototype.hasOwnProperty.call(
          descBy.cases,
          name,
        )
          ? descBy.cases[name]
          : fallbackDefault;
        cases[name] = mergeMarks(caseMarks, fallback)!;
      }
      for (const [name, caseMarks] of Object.entries(descBy.cases)) {
        if (!Object.prototype.hasOwnProperty.call(cases, name)) {
          cases[name] = mergeMarks(givenDefault, caseMarks)!;
        }
      }
    } else {
      for (const [name, caseMarks] of Object.entries(givenBy.cases)) {
        cases[name] = mergeMarks(caseMarks, described)!;
      }
      if (!Object.prototype.hasOwnProperty.call(cases, '*')) {
        cases['*'] = described;
      }
    }
    return withOverflow(
      textNumbersBy(givenBy.discriminant, cases),
      given,
      described,
    );
  }
  if (descBy !== undefined) {
    const cases: Record<string, TextNumbers> = {};
    for (const [name, caseMarks] of Object.entries(descBy.cases)) {
      cases[name] = mergeMarks(given, caseMarks)!;
    }
    if (!Object.prototype.hasOwnProperty.call(cases, '*')) {
      cases['*'] = given;
    }
    return withOverflow(
      textNumbersBy(descBy.discriminant, cases),
      given,
      described,
    );
  }

  // Record / map / overflow-scalar marks.
  const givenRecord = given as Readonly<Record<string, TextNumbers>>;
  const descRecord = described as Readonly<Record<string, TextNumbers>>;
  const givenMap = mapValuesOf(given);
  const descMap = mapValuesOf(described);
  const givenFallback =
    givenMap ??
    (Object.prototype.hasOwnProperty.call(givenRecord, '*')
      ? givenRecord['*']
      : undefined);
  const descFallback =
    descMap ??
    (Object.prototype.hasOwnProperty.call(descRecord, '*')
      ? descRecord['*']
      : undefined);
  const mergedMap =
    givenMap !== undefined || descMap !== undefined
      ? mergeMarks(givenFallback, descFallback)
      : undefined;
  const keys = new Set([
    ...Object.keys(givenRecord),
    ...Object.keys(descRecord),
  ]);
  const mergedMembers = Object.fromEntries(
    [...keys].map(name => {
      const inGiven = Object.prototype.hasOwnProperty.call(givenRecord, name);
      const inDesc = Object.prototype.hasOwnProperty.call(descRecord, name);
      const left = inGiven
        ? givenRecord[name]
        : name === '*'
          ? undefined
          : givenFallback;
      const right = inDesc
        ? descRecord[name]
        : name === '*'
          ? undefined
          : descFallback;
      return [name, mergeMarks(left, right)!] as const;
    }),
  );
  const merged: TextNumbers =
    mergedMap === undefined
      ? mergedMembers
      : textNumbersMap(mergedMap, mergedMembers);
  return withOverflow(merged, given, described);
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
    return mergeMarks(SNAPSHOT_NUMBERS, described);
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
