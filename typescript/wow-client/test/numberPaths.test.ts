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
// `'*'` mark is every value of a map as well as every item of an array: the
// parser takes it for any member name an object's own marks do not name
// (`child`). A path names a map's key as a member, and crosses an array's
// items without naming them, so the lookup reads `'*'` both ways where the
// marks do not say which.

const KEY = '9007199254740993';

/** A recursive value: a number read exactly, or an array or a map of such values. */
const VALUE: TextNumbers = textNumbersOr({ '*': () => VALUE });

/** {@link VALUE}, written by hand: its lazy mark builds new marks at each call. */
const FRESH = (): TextNumbers => textNumbersOr({ '*': FRESH });

/** A tree whose `amount` is exact, and whose `children` are a list or a map of trees. */
const TREE: TextNumbers = { amount: true, children: { '*': () => TREE } };

describe('the marks of a path through a map key (#9030)', () => {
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
    ['a map in a map', { a: { '*': { b: { '*': true } } } }, 'a.x.b.y', true],
    ['a map of objects', { m: { '*': { amount: true } } }, 'm.k.amount', true],
    ['a map of arrays of numbers', { m: { '*': { '*': true } } }, 'm.k', true],
    [
      'a map of arrays of objects',
      { m: { '*': { '*': { amount: true } } } },
      'm.k.amount',
      true,
    ],
    [
      'an array of maps',
      { lines: { '*': { attrs: { '*': true } } } },
      'lines.attrs.weight',
      true,
    ],
    [
      'a map of a number or its object',
      { v: textNumbersOr({ '*': true }) },
      'v.k',
      true,
    ],
    [
      'a map in an object a member chooses',
      { e: textNumbersBy('kind', { a: { m: { '*': true } }, b: {} }) },
      'e.m.k',
      true,
    ],
    ['a map of recursive trees', { t: TREE }, 't.children.x.amount', true],
    // Marks keyed by a symbol mark something: no property `{}`.
    [
      'an array’s items beside a member read past 2^53',
      { m: { n: pastSafeIntegers(), '*': { amount: true } } },
      'm.amount',
      true,
    ],
    [
      'a map key of a map of objects that carry a map',
      { m: { '*': { '*': true, sku: {}, product: {} } } },
      'm.k.weight',
      true,
    ],
    // A sealed type's subtypes, one an object, one an array, in one mark:
    // the array's items beside the object's named members.
    [
      'an array’s items beside an object’s members',
      { points: { r: true, '*': { x: true } } },
      'points.x',
      true,
    ],
    [
      'an array of numbers beside an object’s members',
      { values: { a: true, '*': true } },
      'values',
      true,
    ],
    ['a list of recursive trees', { t: TREE }, 't.children.amount', true],
    ['a recursive value', { v: VALUE }, 'v', true],
    ['a recursive value, a key deep', { v: VALUE }, 'v.x.y.z', true],
    ['a lazy mark built anew at each call', { v: FRESH }, 'v.x.y.z', true],
  ] as const)('marks %s', (_, marks, path, expected) => {
    expect(numberMarkAt(marks as TextNumbers, path)).toEqual(expected);
  });

  it.each([
    // An own member is read by its own marks, never the `'*'` beside it:
    // a dataset's key its pattern excludes.
    [
      'a key its object names',
      { attributes: { '*': true, color: {} } },
      'attributes.color',
    ],
    // A path is read segment by segment, as the server reads it: a key
    // holding a dot is no path.
    ['a key holding a dot', { attributes: { '*': true } }, 'attributes.a.b'],
    [
      'an unmarked member of a map’s objects',
      { m: { '*': { amount: true } } },
      'm.k.note',
    ],
    // A map key that names an object is not a number.
    ['a map key naming an object', { m: { '*': { amount: true } } }, 'm.k'],
    ['a tree’s unmarked member', { t: TREE }, 't.children.x.name'],
    // A case is an object's marks: its `'*'` is a map's, whose value under
    // `amount` is an object, not an array whose items hold one.
    [
      'a member of a map’s objects in a case',
      { e: textNumbersBy('kind', { a: { '*': { amount: true } } }) },
      'e.amount',
    ],
    // Marks that declare a property `{}` are an object's: its `'*'` is a
    // map's, whose value under `amount` is an object.
    [
      'a member of a map’s objects beside a declared property',
      { x: { color: {}, '*': { amount: true } } },
      'x.amount',
    ],
    // A list of objects whose items name `product`: the path is each item's
    // `product`, never a key of the list read as a map.
    [
      'a member of a list’s objects that carry a map',
      { lines: { '*': { '*': true, sku: {}, product: {} } } },
      'lines.product.name',
    ],
    // A list of sealed items, one of which names `product`.
    [
      'a member of a list’s sealed items that carry a map',
      {
        lines: {
          '*': textNumbersBy('kind', {
            a: { '*': true, product: {} },
            b: { qty: true },
          }),
        },
      },
      'lines.product.name',
    ],
    // A discriminant is a string wherever a case applies.
    [
      'the discriminant of an object a member chooses',
      { e: textNumbersBy('kind', { a: { '*': true } }) },
      'e.kind',
    ],
  ] as const)('leaves %s unmarked', (_, marks, path) => {
    expect(numberMarkAt(marks as TextNumbers, path)).toBeUndefined();
  });

  it('marks what the parser reads exactly, on every path the rows above name', () => {
    const marks: TextNumbers = {
      attributes: { '*': true, color: {} },
      m: { '*': { amount: true } },
      lines: { '*': { attrs: { '*': true }, amount: true } },
    };
    const row = parseJson(
      `{"attributes":{"weight":${KEY},"color":${KEY},"*":${KEY}},` +
        `"m":{"k":{"amount":${KEY}}},` +
        `"lines":[{"attrs":{"weight":${KEY}},"amount":${KEY}}]}`,
      marks,
    ) as {
      attributes: Record<string, unknown>;
      m: { k: { amount: unknown } };
      lines: [{ attrs: { weight: unknown }; amount: unknown }];
    };
    const read: readonly [string, unknown][] = [
      ['attributes.weight', row.attributes.weight],
      ['attributes.color', row.attributes.color],
      ['attributes.*', row.attributes['*']],
      ['m.k.amount', row.m.k.amount],
      ['lines.attrs.weight', row.lines[0].attrs.weight],
      ['lines.amount', row.lines[0].amount],
    ];
    for (const [path, value] of read)
      expect(numberMarkAt(marks, path) === true, path).toBe(
        typeof value === 'string',
      );
  });

  it('reads a long path through a recursive mark in a bounded number of steps', () => {
    // A map of arrays of itself reaches its own marks by two readings at
    // every key: each is read once, or the readings double at each key.
    const NESTED: TextNumbers = textNumbersOr({ '*': { '*': () => NESTED } });
    expect(numberMarkAt({ v: NESTED }, `v${'.k'.repeat(64)}`)).toBe(true);
  });

  it('keeps an array of objects as it was', () => {
    const marks: TextNumbers = { lines: { '*': { amount: true } } };
    expect(numberMarkAt(marks, 'lines.amount')).toBe(true);
    expect(numberMarkAt(marks, 'lines')).toBeUndefined();
    expect(numberMarkAt(marks, 'lines.sku')).toBeUndefined();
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
 * Whether marks are an object's for certain: a member's value chooses them,
 * or they mark a member `{}`, a property declared beside a map (#9030).
 */
const objects = (members: Members | undefined) =>
  members !== undefined &&
  (keyOf(members, 'wow.textNumbersBy') !== undefined ||
    Object.entries(members).some(
      ([name, member]) =>
        name !== '*' &&
        typeof member === 'object' &&
        Reflect.ownKeys(member).length === 0,
    ));

/** Whether the items of marks (`'*'`), or any case of them, name `name`. */
function itemsName(members: Members | undefined, name: string): boolean {
  const items = own(members, '*') ? compound(members!['*']) : undefined;
  if (items === undefined) return false;
  const by = keyOf(items, 'wow.textNumbersBy');
  return by === undefined
    ? own(items, name)
    : Object.values(
        (items as unknown as Record<symbol, { cases: Members }>)[by]!.cases,
      ).some(each => own(compound(each), name));
}

/**
 * Every JSON document of one value, `N` for its number, that holds a value
 * at `path`, shaped as `marks` allow: an object at each member, the case a
 * discriminant chooses for each case of a `textNumbersBy`, and, where the
 * marks are no object's, an array or an array of arrays of the items before
 * a member the marks do not name (an array's items are never named) and at
 * the end. The marks
 * choose only the shapes: the parser reads them.
 */
function documents(
  marks: TextNumbers | undefined,
  path: readonly string[],
  arrays = 0,
): string[] {
  const members = compound(marks);
  const items = (name?: string): string[] =>
    arrays < 2 &&
    !objects(members) &&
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
    // Where the marks may be an array's and its items name the member, the
    // path names each item's member, never a key of a map (as on `main`).
    if (
      !own(at, name) &&
      !objects(at) &&
      beside === '' &&
      itemsName(at, name)
    ) {
      return [];
    }
    const next = own(at, name)
      ? at![name]
      : own(at, '*')
        ? at!['*']
        : undefined;
    return documents(next, rest).map(
      document => `{${beside}${JSON.stringify(name)}:${document}}`,
    );
  };
  const by = members && keyOf(members, 'wow.textNumbersBy');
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

describe('the lookup and the parser agree (#9030)', () => {
  const shapes: readonly (readonly [string, TextNumbers])[] = [
    ['a map of exact numbers', { attributes: { '*': true } }],
    ['a map of numbers past 2^53', { attributes: { '*': pastSafeIntegers() } }],
    [
      'a key its object names beside the map',
      { attributes: { '*': true, color: {} } },
    ],
    ['a map in a map', { a: { '*': { b: { '*': true } } } }],
    ['a map or array of objects', { m: { '*': { amount: true } } }],
    ['a map or array of maps or arrays', { m: { '*': { '*': true } } }],
    [
      'an array of maps beside a number',
      { lines: { '*': { attrs: { '*': true }, amount: true } } },
    ],
    ['a number or its map', { v: textNumbersOr({ '*': true }) }],
    ['a number or its objects', { v: textNumbersOr({ '*': { a: true } }) }],
    [
      'an object a member chooses',
      { e: textNumbersBy('kind', { a: { m: { '*': true } }, b: { n: true } }) },
    ],
    ['a recursive tree', { t: TREE }],
    ['a recursive value', { v: VALUE }],
    [
      'a property beside a map, as the generator marks it',
      { attributes: { color: {}, count: {}, '*': true } },
    ],
    [
      'a map of objects beside a declared property',
      { x: { color: {}, '*': { amount: true } } },
    ],
    [
      'a list of objects that carry a map beside a nested object',
      { lines: { '*': { '*': true, sku: {}, product: {} } } },
    ],
    [
      'a list and a map of objects with a property beside a map',
      {
        lines: { '*': { color: {}, count: {}, '*': true } },
        groups: { '*': { '*': { color: {}, '*': true } } },
      },
    ],
    [
      'an element array of maps with an excluded key',
      {
        lines: {
          '*': { name: {}, '*': pastSafeIntegers({ '*': pastSafeIntegers() }) },
        },
      },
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
    ['a map in a case', { k: textNumbersBy('d', { x: { '*': true } }) }],
    [
      'a map of objects in a case',
      { k: textNumbersBy('d', { x: { '*': { amount: true } } }) },
    ],
    [
      'a dataset integer and its items',
      { member: pastSafeIntegers({ '*': pastSafeIntegers() }) },
    ],
  ];

  it.each(shapes)(
    'marks a path exactly when the parser reads its number as text: %s',
    (_, marks) => {
      const vocabulary = [...names(marks)];
      // Every path of one to four of the names.
      let paths = vocabulary;
      const all = [...paths];
      for (let length = 2; length <= 4; length++) {
        paths = paths.flatMap(path =>
          vocabulary.map(name => `${path}.${name}`),
        );
        all.push(...paths);
      }
      for (const path of all)
        expect(looked(marks, path), path).toBe(parsed(marks, path));
    },
  );
});
