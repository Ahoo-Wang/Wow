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

import { describe, expect, it } from 'vitest';
import {
  textNumbersBy,
  textNumbersOr,
  type TextNumbers,
} from '../src/index.js';
import { parseJson, pastSafeIntegers } from '../src/exactJson.js';
import { numberMarkAt } from '../src/numberPaths.js';

// The marks of a dotted path, as the parser reads a value there (#9030). A
// `'*'` mark is every item of an array and every value of a map: the parser
// takes it for any member name an object's own marks do not name (`child`).
// A path crosses an array's items without naming them, and names a map's
// key. Marks of `'*'` alone over a number are a map of numbers (a generated
// `Record<string, int64>`, a dataset's `{key}` pattern declared an integer)
// or an array of numbers, and a path naming a key reads it as one of its
// values. Marks of `'*'` over anything else are written alike for an array
// and a map, and are read through the items only, as on `main`.

const KEY = '9007199254740993';

/** A dataset's integer: a number read past 2^53, or an array of them. */
const INTEGER = pastSafeIntegers({ '*': pastSafeIntegers() });

/** A recursive value: a number read exactly, or an array or a map of such values. */
const VALUE: TextNumbers = textNumbersOr({ '*': () => VALUE });

/** {@link VALUE}, written by hand: its lazy mark builds new marks at each call. */
const FRESH = (): TextNumbers => textNumbersOr({ '*': FRESH });

/** A tree whose `amount` is exact, and whose `children` are a list or a map of trees. */
const TREE: TextNumbers = { amount: true, children: { '*': () => TREE } };

describe('the marks of a path through a key of a map of numbers (#9030)', () => {
  it.each([
    [
      'a map of exact numbers',
      { attributes: { '*': true } },
      'attributes.weight',
      true,
    ],
    [
      'a map of numbers read past 2^53',
      { attributes: { '*': pastSafeIntegers() } },
      'attributes.weight',
      pastSafeIntegers(),
    ],
    [
      "a dataset's integer pattern",
      { attributes: { '*': INTEGER } },
      'attributes.weight',
      pastSafeIntegers(),
    ],
    [
      'a map of numbers that may be objects',
      { v: { '*': textNumbersOr({ amount: true }) } },
      'v.k',
      true,
    ],
    [
      'a map of numbers in each item of an array',
      { lines: { '*': { attrs: { '*': true } } } },
      'lines.attrs.weight',
      true,
    ],
    [
      'a map of numbers in an object a member chooses',
      { e: textNumbersBy('kind', { a: { m: { '*': true } }, b: {} }) },
      'e.m.k',
      true,
    ],
    ['a recursive value', { v: VALUE }, 'v', true],
    ['a recursive value, a key deep', { v: VALUE }, 'v.x.y.z', true],
    ['a lazy mark built anew at each call', { v: FRESH }, 'v.x.y.z', true],
    // As on `main`.
    [
      'a list of objects',
      { lines: { '*': { amount: true } } },
      'lines.amount',
      true,
    ],
    ['a list of recursive trees', { t: TREE }, 't.children.amount', true],
    ['an array of numbers', { tags: { '*': true } }, 'tags', true],
    [
      'a key of each item’s map of numbers',
      { m: { '*': { '*': true } } },
      'm.k',
      true,
    ],
  ] as const)('marks %s', (_, marks, path, expected) => {
    expect(numberMarkAt(marks as TextNumbers, path)).toEqual(expected);
  });

  it.each([
    // Marks of `'*'` over anything but a number are read through the items
    // only, as on `main`: a list of maps and a map of maps, a list of a class
    // that holds a map and a map of it, are written alike.
    ['a key of a map of maps', { a: { '*': { b: { '*': true } } } }, 'a.x.b.y'],
    [
      'a key of a map of objects',
      { m: { '*': { amount: true } } },
      'm.k.amount',
    ],
    [
      'a member of a list’s objects that hold a map',
      { lines: { '*': { '*': true } } },
      'lines.product.name',
    ],
    [
      'a member of a list of lists of objects that hold a map',
      { ll: { '*': { '*': { '*': true } } } },
      'll.product.name',
    ],
    // An own member beside `'*'` makes the marks no map of numbers: a
    // dataset's key its pattern excludes, and the keys beside it, as on `main`.
    [
      'a key its object names',
      { attributes: { '*': true, color: {} } },
      'attributes.color',
    ],
    [
      'a key beside a key its object names',
      { attributes: { '*': true, color: {} } },
      'attributes.weight',
    ],
    // A path is read segment by segment, as the server reads it.
    ['a key holding a dot', { attributes: { '*': true } }, 'attributes.a.b'],
    ['a tree’s key', { t: TREE }, 't.children.x.amount'],
  ] as const)('leaves %s unmarked, as on main', (_, marks, path) => {
    expect(numberMarkAt(marks as TextNumbers, path)).toBeUndefined();
  });

  it('reads a long path through a recursive mark', () => {
    const NESTED: TextNumbers = textNumbersOr({ '*': { '*': () => NESTED } });
    expect(numberMarkAt({ v: NESTED }, `v${'.k'.repeat(64)}`)).toBe(true);
  });
});

/** The symbol a {@link textNumbersOr} or {@link textNumbersBy} keys its marks by. */
function keyOf(marks: object, description: string): symbol | undefined {
  return Object.getOwnPropertySymbols(marks).find(
    each => each.description === description,
  );
}

type Members = Readonly<Record<string, TextNumbers>>;

/** The marks of an object or array: a lazy mark followed, the object side of a `textNumbersOr`. */
function compound(marks: TextNumbers | undefined): Members | undefined {
  while (typeof marks === 'function') marks = marks();
  if (marks === undefined || marks === true) return undefined;
  const or = keyOf(marks, 'wow.textNumbersOr');
  return or === undefined
    ? (marks as Members)
    : compound((marks as unknown as Record<symbol, TextNumbers>)[or]);
}

const own = (members: Members | undefined, name: string) =>
  members !== undefined && Object.prototype.hasOwnProperty.call(members, name);

/**
 * Every JSON document of one value, `N` for its number, that holds a value
 * at `path`, shaped as `marks` allow: an object at each member, the case a
 * discriminant chooses for each case of a `textNumbersBy`, and arrays, up
 * to three deep, of the items before a member the marks do not name (an
 * array's items are never named) and at the end. The marks choose only the
 * shapes: the parser reads them.
 */
function documents(
  marks: TextNumbers | undefined,
  path: readonly string[],
  arrays = 0,
): string[] {
  const members = compound(marks);
  const by = members && keyOf(members, 'wow.textNumbersBy');
  const items = (name?: string): string[] =>
    arrays < 3 &&
    by === undefined &&
    (name === undefined || !own(members, name))
      ? documents(
          own(members, '*') ? members!['*'] : undefined,
          path,
          arrays + 1,
        ).map(each => `[${each}]`)
      : [];
  if (path.length === 0) return ['N', ...items()];
  const [name, ...rest] = path as [string, ...string[]];
  const object = (each: TextNumbers | undefined, beside: string) => {
    const at = compound(each);
    const next = own(at, name)
      ? at![name]
      : own(at, '*')
        ? at!['*']
        : undefined;
    return documents(next, rest).map(
      document => `{${beside}${JSON.stringify(name)}:${document}}`,
    );
  };
  if (by !== undefined) {
    const { discriminant, cases } = (
      members as unknown as Record<
        symbol,
        { discriminant: string; cases: Members }
      >
    )[by]!;
    return Object.entries(cases).flatMap(([name, each]) =>
      object(each, `${JSON.stringify(discriminant)}:${JSON.stringify(name)},`),
    );
  }
  return [...object(members, ''), ...items(name)];
}

/** The values a document holds at `path`: an array's items crossed, at its end too. */
function valuesAt(value: unknown, path: readonly string[]): unknown[] {
  if (Array.isArray(value)) return value.flatMap(each => valuesAt(each, path));
  if (path.length === 0) return [value];
  if (typeof value !== 'object' || value === null) return [];
  const [name, ...rest] = path as [string, ...string[]];
  return Object.prototype.hasOwnProperty.call(value, name)
    ? valuesAt((value as Record<string, unknown>)[name], rest)
    : [];
}

/** How `marks` read a number at `path`, by the lookup. */
function looked(marks: TextNumbers, path: string): string {
  const mark = numberMarkAt(marks, path);
  return mark === undefined ? 'number' : mark === true ? 'text' : 'past-safe';
}

/**
 * How the parser reads a number at `path` in some document `marks` allow:
 * as text where a safe one is, as text past 2^53 where only such a one is.
 */
function parsed(marks: TextNumbers, path: string): string {
  const read = (number: string) =>
    documents(marks, path.split('.')).some(document =>
      valuesAt(
        parseJson(document.replace(/N/g, number), marks),
        path.split('.'),
      ).some(value => typeof value === 'string'),
    );
  return read('42') ? 'text' : read(KEY) ? 'past-safe' : 'number';
}

/** The member names of `marks`, a few levels down, and `k`, a key they name nowhere. */
function names(marks: TextNumbers | undefined, depth = 3): Set<string> {
  const found = new Set(['k']);
  const members = compound(marks);
  if (members === undefined || depth === 0) return found;
  const by = keyOf(members, 'wow.textNumbersBy');
  const each = by
    ? Object.values(
        (members as unknown as Record<symbol, { cases: Members }>)[by]!.cases,
      )
    : [members];
  for (const object of each)
    for (const [name, child] of Object.entries(compound(object) ?? {})) {
      found.add(name);
      for (const deeper of names(child, depth - 1)) found.add(deeper);
    }
  return found;
}

/** Every path of one to four of the names of `marks`. */
function paths(marks: TextNumbers): string[] {
  const vocabulary = [...names(marks)];
  let paths = vocabulary;
  const all = [...paths];
  for (let length = 2; length <= 4; length++) {
    paths = paths.flatMap(path => vocabulary.map(name => `${path}.${name}`));
    all.push(...paths);
  }
  return all;
}

describe('the lookup and the parser agree (#9030)', () => {
  it.each([
    ['a map of exact numbers', { attributes: { '*': true } }],
    ['a map of numbers past 2^53', { attributes: { '*': pastSafeIntegers() } }],
    ["a dataset's integer pattern", { attributes: { '*': INTEGER } }],
    [
      'a map of numbers that may be objects',
      { v: { '*': textNumbersOr({ amount: true }) } },
    ],
    [
      'a map of numbers in a case',
      { e: textNumbersBy('kind', { a: { m: { '*': true } }, b: {} }) },
    ],
    ['a number or its map', { v: textNumbersOr({ '*': true }) }],
    ['a recursive value', { v: VALUE }],
    ['a dataset integer and its items', { member: INTEGER }],
  ] as const)(
    'marks a path exactly when the parser reads its number as text, through a map of numbers: %s',
    (_, marks) => {
      for (const path of paths(marks))
        expect(looked(marks, path), path).toBe(parsed(marks, path));
    },
  );

  it.each([
    [
      'a key its object names beside the map',
      { attributes: { '*': true, color: {} } },
    ],
    ['a map in a map', { a: { '*': { b: { '*': true } } } }],
    [
      'a list or a map of objects that hold a map of numbers',
      { lines: { '*': { attrs: { '*': true } } } },
    ],
    ['a map or array of objects', { m: { '*': { amount: true } } }],
    ['a map or array of maps or arrays', { m: { '*': { '*': true } } }],
    [
      'a list of lists of objects that hold a map',
      { ll: { '*': { '*': { '*': true } } } },
    ],
    [
      'an object beside an array’s items',
      { m: { id: true, '*': { amount: true } } },
    ],
    [
      'a sealed type whose subtypes hold an object and an array',
      {
        shape: {
          points: { r: true, '*': { x: true } },
          values: { a: true, '*': true },
        },
      },
    ],
    [
      'an object a member chooses',
      { e: textNumbersBy('kind', { a: { m: { '*': true } }, b: { n: true } }) },
    ],
    ['a recursive tree', { t: TREE }],
    [
      'an element array of maps with an excluded key',
      { lines: { '*': { name: {}, '*': INTEGER } } },
    ],
  ] as const)(
    'marks a path only as the parser reads its number, never where it reads none: %s',
    (_, marks) => {
      for (const path of paths(marks)) {
        const lookup = looked(marks, path);
        if (lookup !== 'number') expect(lookup, path).toBe(parsed(marks, path));
      }
    },
  );
});
