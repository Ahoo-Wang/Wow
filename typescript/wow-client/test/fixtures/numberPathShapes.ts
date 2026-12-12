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

import type { TextNumbers } from '../../src/exactJson.js';

/**
 * The mark forms a shape is built of. Passed in, so the same shapes are
 * built with this package's forms and with those of an earlier version,
 * whose symbols are its own: `test/golden/number-paths-main.json` holds what `main`'s
 * lookup (befab7a34a) answered for them.
 */
export interface MarkForms {
  readonly textNumbersOr: (marks: TextNumbers) => TextNumbers;
  readonly textNumbersBy: (
    discriminant: string,
    cases: Readonly<Record<string, TextNumbers>>,
  ) => TextNumbers;
  readonly pastSafeIntegers: (
    members?: Readonly<Record<string, TextNumbers>>,
  ) => TextNumbers;
}

/**
 * Marks of every form, as a generated client and a dataset write them and as
 * a caller may: maps, lists and both nested, objects beside `'*'`, a key its
 * object names, a number or an object, the cases a member chooses, numbers
 * past 2^53, a recursive tree. None refers to itself through `'*'` alone,
 * which `main` could not read.
 */
export function numberPathShapes({
  textNumbersOr,
  textNumbersBy,
  pastSafeIntegers,
}: MarkForms): Record<string, TextNumbers> {
  const integer = pastSafeIntegers({ '*': pastSafeIntegers() });
  const tree: TextNumbers = { amount: true, children: { '*': () => tree } };
  return {
    'a map or array of numbers': { attributes: { '*': true } },
    'a map or array of numbers past 2^53': {
      attributes: { '*': pastSafeIntegers() },
    },
    'a dataset integer and its pattern': {
      member: integer,
      attributes: { '*': integer },
    },
    'a key its object names beside the map': {
      attributes: { '*': true, color: {} },
    },
    'a map in a map': { a: { '*': { b: { '*': true } } } },
    'a map or array of objects': { m: { '*': { amount: true } } },
    'a map or array of maps or arrays': { m: { '*': { '*': true } } },
    'a list of lists of objects that hold a map': {
      ll: { '*': { '*': { '*': true } } },
    },
    'an object beside an array’s items': {
      m: { id: true, '*': { amount: true } },
    },
    'a sealed type whose subtypes hold an object and an array': {
      shape: {
        points: { r: true, '*': { x: true } },
        values: { a: true, '*': true },
      },
    },
    'a number or its objects': { v: textNumbersOr({ '*': { a: true } }) },
    'a number or its map': { v: textNumbersOr({ '*': true }) },
    'an object a member chooses': {
      e: textNumbersBy('kind', { a: { m: { '*': true } }, b: { n: true } }),
    },
    'a list of objects a member chooses': {
      lines: {
        '*': textNumbersBy('kind', { a: { qty: true }, b: { '*': true } }),
      },
    },
    'a recursive tree': { t: tree },
    'a state with lines and an id': {
      state: {
        id: true,
        lines: { '*': { sku: true, parts: { '*': { serial: true } } } },
      },
    },
  };
}

/** The symbol a `textNumbersOr` or `textNumbersBy` keys its marks by, of any version. */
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

/** The member names of `marks`, a few levels down, and `k`, a key they name nowhere. */
function names(marks: TextNumbers | undefined, depth = 7): Set<string> {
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
export function numberPaths(marks: TextNumbers): string[] {
  const vocabulary = [...names(marks)].sort();
  let paths = vocabulary;
  const all = [...paths];
  for (let length = 2; length <= 4; length++) {
    paths = paths.flatMap(path => vocabulary.map(name => `${path}.${name}`));
    all.push(...paths);
  }
  return all;
}

/**
 * The paths of `marks` a lookup marks, by how: `text` where it reads a
 * number as its text, `past-safe` where only past 2^53.
 */
export function markedPaths(
  marks: TextNumbers,
  lookup: (marks: TextNumbers, path: string) => TextNumbers | undefined,
): Record<string, string> {
  const marked: Record<string, string> = {};
  for (const path of numberPaths(marks)) {
    const mark = lookup(marks, path);
    if (mark !== undefined) marked[path] = mark === true ? 'text' : 'past-safe';
  }
  return marked;
}
