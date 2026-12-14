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

import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import {
  textNumbersBy,
  textNumbersOr,
  type TextNumbers,
} from '../src/index.js';
import { pastSafeIntegers } from '../src/exactJson.js';
import { numberMarkAt } from '../src/numberPaths.js';
import { markedPaths, numberPathShapes } from './fixtures/numberPathShapes.js';

// A number mark that refers to itself through `'*'`, the marks of a value
// that is a number or an array or a map of such values, made the path
// lookup recurse without end (see #9030): `numberMarkAt` threw a
// `RangeError` on the value itself, and never returned on a key of it,
// holding the thread while a query's body was built. Each mark is now read
// once; every other path reads as it did.

/**
 * `marks`, each read of a member counted: past `limit` in all, a read
 * throws, so a lookup that reads them without end fails here instead of
 * holding the test's thread.
 */
function counted<T extends object>(marks: T, limit = 10_000): T {
  let reads = 0;
  const read = () => {
    if (++reads > limit) throw new Error(`read ${limit} times: no end`);
  };
  return new Proxy(marks, {
    get(target, key, receiver) {
      read();
      return Reflect.get(target, key, receiver);
    },
    has(target, key) {
      read();
      return Reflect.has(target, key);
    },
    getOwnPropertyDescriptor(target, key) {
      read();
      return Reflect.getOwnPropertyDescriptor(target, key);
    },
    ownKeys(target) {
      read();
      return Reflect.ownKeys(target);
    },
  });
}

describe('a number mark that refers to itself (see #9030)', () => {
  /** A number, or an array or a map of such values. */
  function value(): TextNumbers {
    const marks: TextNumbers = textNumbersOr(counted({ '*': () => marks }));
    return marks;
  }

  it('reads the value itself as a number, where it threw a RangeError', () => {
    expect(numberMarkAt({ v: value() }, 'v')).toBe(true);
    expect(numberMarkAt({ v: value() }, 'v.*')).toBe(true);
  });

  it('ends on a member of it, where it never returned', () => {
    // Through an array's items, as every path is read: no item names `x`.
    expect(numberMarkAt({ v: value() }, 'v.x')).toBeUndefined();
    expect(numberMarkAt({ v: value() }, 'v.x.y.z')).toBeUndefined();
  });

  it('ends on marks a lazy mark builds anew at each call', () => {
    const counter = counted({});
    const fresh = (): TextNumbers => {
      void Reflect.ownKeys(counter);
      return textNumbersOr({ '*': fresh });
    };
    expect(numberMarkAt({ v: fresh }, 'v')).toBe(true);
    expect(numberMarkAt({ v: fresh }, 'v.x')).toBeUndefined();
  });

  it('reads one that refers to itself through an object as before', () => {
    const tree: TextNumbers = counted<Record<string, TextNumbers>>({
      amount: true,
      children: { '*': () => tree },
    });
    expect(numberMarkAt({ t: tree }, 't.children.children.amount')).toBe(true);
    expect(numberMarkAt({ t: tree }, 't.children.name')).toBeUndefined();
  });
});

describe('legacy "*" marks without textNumbersMap (see #9030)', () => {
  it('keeps main’s reading on every legacy shape (fixing the own-number side of textNumbersOr)', () => {
    const golden = JSON.parse(
      readFileSync(
        new URL('./golden/number-paths-main.json', import.meta.url),
        'utf8',
      ),
    ) as Record<string, Record<string, string>>;
    const shapes = numberPathShapes({
      textNumbersOr,
      textNumbersBy,
      pastSafeIntegers,
    });
    expect(Object.keys(shapes)).toEqual(Object.keys(golden));
    for (const [name, marks] of Object.entries(shapes))
      expect(markedPaths(marks, numberMarkAt), name).toEqual(golden[name]);
  });
});
