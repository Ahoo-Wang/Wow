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
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { doubleHolds, plainNumber } from '../src/decimalText.js';

/**
 * A number's text against a double, as a dataset's client reads a decimal
 * (#9023): which texts a double holds — one table with the view engine's
 * own copy, which this package cannot import — and a kept text written in
 * plain digits.
 */

const HELD = (
  JSON.parse(
    readFileSync(
      join(import.meta.dirname, 'fixtures/double-holds.json'),
      'utf8',
    ),
  ) as { rows: [string, boolean][] }
).rows;

describe('doubleHolds', () => {
  it.each(HELD)('%s → %s', (text, held) => {
    expect(doubleHolds(text)).toBe(held);
  });
});

describe('plainNumber', () => {
  it.each([
    ['1E-7', '0.0000001'],
    ['0E-8', '0.00000000'],
    ['1.23456789012345678901E-7', '0.000000123456789012345678901'],
    ['1.2300E-8', '0.000000012300'],
    ['-1.00000000000000000001E+3', '-1000.00000000000000001'],
    ['1.5E+2', '150'],
    ['12345678901234567890E-2', '123456789012345678.90'],
    ['1e2', '100'],
    ['0.5E-3', '0.0005'],
    ['-0.0E0', '-0.0'],
    ['1E-350', `0.${'0'.repeat(349)}1`],
    ['1E-399', `0.${'0'.repeat(398)}1`],
    ['1E+399', `1${'0'.repeat(399)}`],
  ])('writes %s as %s', (text, plain) => {
    expect(plainNumber(text)).toBe(plain);
  });

  it.each(['12345678901234567890.1234', '-9007199254740993', '1.50', '0'])(
    'leaves %s, already plain, as it is',
    text => {
      expect(plainNumber(text)).toBe(text);
    },
  );

  it('keeps an exponent form whose plain digits would run past 400', () => {
    expect(plainNumber('1E-400')).toBe('1E-400');
    expect(plainNumber('1E+400')).toBe('1E+400');
    expect(plainNumber('1.5E+999')).toBe('1.5E+999');
    expect(plainNumber('1.5E-999')).toBe('1.5E-999');
  });
});
