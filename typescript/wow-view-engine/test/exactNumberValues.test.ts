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
import {
  asciiDigits,
  groupMarkOf,
  integerDigits,
  integerOf,
  parseNumber,
  withoutGrouping,
} from '../src/ui/filter/inputs/numberText.js';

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
  it("reads a JSON number's text on a field read exactly, its digits past a double", () => {
    expect(parseNumber(' 42 ', true)).toBe(42);
    expect(parseNumber('-0.5', true)).toBe(-0.5);
    expect(parseNumber('9007199254740993', true)).toBe('9007199254740993');
    expect(parseNumber('0.1000000000000000001', true)).toBe(
      '0.1000000000000000001',
    );
    expect(parseNumber('', true)).toBeNull();
  });

  it("refuses on a field read exactly what is no JSON number's text, in any language", () => {
    for (const text of [
      '09007199254740993',
      '+5',
      '.5',
      '5.',
      '1e3',
      '1,234',
      '12,5',
      '1.2.5',
      '١٢',
      'abc',
    ])
      expect(parseNumber(text, true)).toBeNull();
  });

  it('reads what Number reads on any other field, as on main', () => {
    expect(parseNumber('9007199254740993')).toBe(9007199254740992);
    expect(parseNumber('+5')).toBe(5);
    expect(parseNumber('1e3')).toBe(1000);
    expect(parseNumber('1,234')).toBeNull();
    expect(parseNumber(' ')).toBeNull();
  });
});

describe('the digits box of an integer field', () => {
  it('reads the digits of every script by their Unicode value, with no table of scripts', () => {
    expect(asciiDigits('0٣۷९৫๙０𝟗𝟡')).toBe('037959099');
    expect(asciiDigits('a1.')).toBe('a1.');
  });

  it('takes a leading minus and digits, and nothing else', () => {
    expect(integerDigits('-١٢')).toBe('-12');
    expect(integerDigits('\u221212')).toBe('-12');
    expect(integerDigits('\uFF0D１２')).toBe('-12');
    expect(integerDigits('')).toBe('');
    expect(integerDigits('-')).toBe('-');
    for (const text of [
      '1.5',
      '1,5',
      '1٫5',
      '１．５',
      '1e3',
      '+5',
      '--5',
      '5-',
      '1 000',
      '\u200F-5',
      '十二',
    ])
      expect(integerDigits(text)).toBeUndefined();
  });

  it('leaves out white space and the language group mark of a paste where it groups, and nothing else', () => {
    expect(groupMarkOf('en')).toBe(',');
    expect(groupMarkOf('de-DE')).toBe('.');
    expect(withoutGrouping(' 9 007\u202F199 254 ', ',')).toBe('9007199254');
    expect(withoutGrouping('9.007.199', '.')).toBe('9007199');
    expect(withoutGrouping('-1,234,567', ',')).toBe('-1234567');
    expect(withoutGrouping('12,34,567', ',')).toBe('1234567');
    expect(withoutGrouping('١٬٢٣٤', '٬')).toBe('١٢٣٤');
    expect(withoutGrouping('1.5', ',')).toBe('1.5');
    expect(withoutGrouping('1.5', '')).toBe('1.5');
    // A mark that groups nothing stays, and the paste is refused.
    for (const text of ['1,5', '1,23', ',5', '5,', '1234,567', '1,2345'])
      expect(withoutGrouping(text, ',')).toBe(text);
    expect(withoutGrouping('12.50', '.')).toBe('12.50');
  });

  it('reads the digits as the number a double holds, else their text', () => {
    expect(integerOf('')).toBeNull();
    expect(integerOf('-')).toBeUndefined();
    expect(integerOf('007')).toBe(7);
    expect(integerOf('-0042')).toBe(-42);
    expect(integerOf('9007199254740993')).toBe('9007199254740993');
    expect(integerOf('9'.repeat(300))).toBe('9'.repeat(300));
    expect(integerOf('9'.repeat(301))).toBeUndefined();
  });
});
