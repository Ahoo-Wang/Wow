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
import { compareNumbers, doubleHolds } from '../src/model/values.js';
import { readNumber } from '../src/filter/values.js';
import { parseNumber } from '../src/ui/filter/inputs/number.js';

/**
 * A number's exact text against a double (#9015): which texts a double
 * holds, and the order of two numbers compared as the decimals they are.
 */

describe('doubleHolds', () => {
  it.each([
    ['42', true],
    ['-42', true],
    ['12.50', true],
    ['0.1', true],
    ['0', true],
    ['-0', true],
    ['0.000', true],
    ['9007199254740992', true],
    ['9007199254740993', false],
    ['12345678901234567.125', false],
    ['0.10000000000000000001', false],
    // A double holds this one as a power of ten, written with an exponent.
    ['100000000000000000000000', true],
    [`1${'0'.repeat(299)}1`, false],
    // Past a double's range altogether.
    ['9'.repeat(310), false],
  ] as const)('%s → %s', (text, held) => {
    expect(doubleHolds(text as `${number}`)).toBe(held);
  });
});

describe('compareNumbers', () => {
  const sign = (a: number | `${number}`, b: number | `${number}`) =>
    Math.sign(compareNumbers(a, b));

  it('tells apart two numbers a double reads as one', () => {
    expect(sign('9007199254740993', 9007199254740992)).toBe(1);
    expect(sign(9007199254740992, '9007199254740993')).toBe(-1);
    expect(sign('0.10000000000000000001', '0.1')).toBe(1);
  });

  it('orders by sign first, zero between', () => {
    expect(sign(-1, '2')).toBe(-1);
    expect(sign('3', -4)).toBe(1);
    expect(sign('0.00', -0)).toBe(0);
    expect(sign(0, '-5')).toBe(1);
    expect(sign('-5', '-3')).toBe(-1);
    expect(sign('-3', '-5')).toBe(1);
  });

  it('orders by magnitude, then by digits, whatever the writing', () => {
    expect(sign('1.50', 1.5)).toBe(0);
    expect(sign('12', '11.999')).toBe(1);
    expect(sign('0.5', '0.05')).toBe(1);
    expect(sign(1e21, '999999999999999999999')).toBe(1);
    expect(sign(1.5e-7, '0.00000015')).toBe(0);
  });

  it('falls back to doubles for a number no decimal writes', () => {
    expect(sign(Infinity, 1)).toBe(1);
    expect(sign(1, -Infinity)).toBe(1);
  });
});

describe('readNumber', () => {
  const exact = { exactNumbers: 'integer' as const };
  it('keeps a text a double cannot hold only on a field read exactly', () => {
    expect(readNumber('9007199254740993', exact)).toBe('9007199254740993');
    expect(readNumber('9007199254740993', {})).toBe(9007199254740992);
    expect(readNumber('42', exact)).toBe(42);
    expect(readNumber(7, exact)).toBe(7);
    expect(readNumber('x', exact)).toBeUndefined();
    expect(readNumber(Number.NaN, exact)).toBeUndefined();
  });
});

describe('parseNumber, the list chips and board options', () => {
  it('reads what Number reads as the number it reads, in every language', () => {
    for (const locale of ['en', 'de-DE', 'tr', 'pt-BR']) {
      expect(parseNumber('12.345678901234567', true, locale)).toBe(
        12.345678901234567,
      );
      expect(parseNumber('0.5', true, locale)).toBe(0.5);
      expect(parseNumber('-3', true, locale)).toBe(-3);
    }
  });

  it('keeps the digits of a number written as JSON writes it past a double, before Number rounds it', () => {
    expect(parseNumber('0.1000000000000000001', true, 'de-DE')).toBe(
      '0.1000000000000000001',
    );
    expect(parseNumber('09007199254740993', true)).toBe('9007199254740993');
    expect(parseNumber('+9007199254740993.', true)).toBe('9007199254740993');
    expect(parseNumber('9007199254740993', false)).toBe(9007199254740992);
  });

  it('reads what Number refuses as the boxes read it, on a field read exactly', () => {
    expect(parseNumber('9.007.199.254.740.993', true, 'de-DE')).toBe(
      '9007199254740993',
    );
    expect(parseNumber('12,5', true, 'de-DE')).toBe(12.5);
    expect(parseNumber('1,234', true, 'en')).toBe(1234);
    expect(parseNumber('1,234', false, 'en')).toBeNull();
    expect(parseNumber('abc', true, 'en')).toBeNull();
    // Typed into a list, a second decimal mark is no number, as on main.
    expect(parseNumber('1.2.5', true, 'en')).toBeNull();
    expect(parseNumber('1,2,5', true, 'de-DE')).toBeNull();
    expect(parseNumber('1.234,5', true, 'en')).toBeNull();
  });
});
