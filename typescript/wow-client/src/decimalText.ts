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

/**
 * A JSON number's text against a double: plain exact-number recognition,
 * lossless double check, safe finite conversion, and plain-digit expansion.
 */

/** The most digits a kept text is written out to; past them it keeps its exponent. */
const MAX_PLAIN_DIGITS = 400;

/**
 * Plain decimal text with up to 400 integer digits and up to 400 fractional
 * digits (matching `MAX_PLAIN_DIGITS`), optional leading `-`, no exponent,
 * no leading zeros, and no grouping.
 */
const EXACT_NUMBER = /^-?(?:0|[1-9]\d{0,399})(?:\.\d{1,400})?$/;

/**
 * Whether `value` is a plain exact number text: optional leading `-`, up to
 * 400 integer digits and up to 400 fractional digits (matching
 * `MAX_PLAIN_DIGITS`), with no exponent, no leading zeros, and no grouping.
 *
 * Accepts exact integers past IEEE-754 double range (such as 309-digit
 * numbers); use {@link finiteNumberOf} when a finite `number` is needed.
 *
 * @param value - Value to inspect
 */
export function isExactNumberText(value: unknown): value is `${number}` {
  return typeof value === 'string' && EXACT_NUMBER.test(value);
}

/**
 * Converts a plain exact number text to a finite IEEE-754 `number`, or
 * `undefined` when `text` is not an exact number text or overflows `number`
 * to `±Infinity`.
 *
 * @param text - Plain exact number text to convert
 */
export function finiteNumberOf(text: string): number | undefined {
  if (!isExactNumberText(text)) return undefined;
  const value = Number(text);
  return Number.isFinite(value) ? value : undefined;
}

/** A decimal as a sign, its significant digits and the power of ten they are multiplied by. */
interface DecimalParts {
  negative: boolean;
  digits: string;
  exponent: number;
}

const DECIMAL = /^(-)?(\d+)(?:\.(\d+))?(?:e([+-]?\d+))?$/i;

/** `text` as its parts; zero has no digits and no sign, so `-0` and `0.00` are one value. */
function decimalParts(text: string): DecimalParts | null {
  const match = DECIMAL.exec(text);
  if (!match) return null;
  const [, sign, whole = '', fraction = '', power = '0'] = match;
  const all = `${whole}${fraction}`;
  const leading = all.length - all.replace(/^0+/, '').length;
  const significant = all.slice(leading).replace(/0+$/, '');
  if (significant.length === 0)
    return { negative: false, digits: '', exponent: 0 };
  const trailing = all.length - leading - significant.length;
  return {
    negative: sign === '-',
    digits: significant,
    exponent: Number(power) - fraction.length + trailing,
  };
}

/**
 * Whether an IEEE-754 double holds a JSON number's text without loss:
 * `Number(text)` is finite and writes back as the same decimal value, whatever
 * the spelling (`1E-7`, `1e-7`, `0.0000001`; `1.50` and `1.5`).
 *
 * @param text - JSON number text to check
 */
export function doubleHolds(text: string): boolean {
  const number = Number(text);
  if (!Number.isFinite(number)) return false;
  const typed = decimalParts(text);
  const held = decimalParts(String(number));
  return (
    typed !== null &&
    held !== null &&
    typed.negative === held.negative &&
    typed.digits === held.digits &&
    typed.exponent === held.exponent
  );
}

const EXPONENT = /^(-?)(\d+)(?:\.(\d+))?[eE]([+-]?\d+)$/;

/**
 * A JSON number's text in plain digits, its scale kept: `1.230E-8` is
 * `0.00000001230`, `-1.5E+2` is `-150`. A text with no exponent is returned
 * as it is; one whose plain digits would run past 400 keeps its exponent.
 * An exact step from text to text: no double is involved.
 */
export function plainNumber(text: string): string {
  const match = EXPONENT.exec(text);
  if (!match) return text;
  const [, sign = '', whole = '', fraction = '', power = '0'] = match;
  const digits = `${whole}${fraction}`;
  const scale = fraction.length - Number(power);
  if (Math.abs(scale) + digits.length > MAX_PLAIN_DIGITS) return text;
  if (scale <= 0) {
    const integer = `${digits}${'0'.repeat(-scale)}`.replace(/^0+(?=\d)/, '');
    return `${sign}${integer}`;
  }
  const padded = digits.padStart(scale + 1, '0');
  const integer = padded.slice(0, -scale).replace(/^0+(?=\d)/, '');
  return `${sign}${integer}.${padded.slice(-scale)}`;
}
