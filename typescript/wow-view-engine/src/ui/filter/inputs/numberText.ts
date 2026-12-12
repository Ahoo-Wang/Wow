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

/*
 * How the number boxes read a number's text (#9015): what is typed or
 * pasted in the surface's language, and what a value is shown as.
 */

import { doubleHolds, isExactNumberText } from '../../../model/index.js';
import { isFiniteNumber, type NumberValue } from '../../../filter/index.js';

/** What a number's text is while it is typed: digits, a sign, one point. */
export const TYPING = /^-?\d*(?:\.\d*)?$/;

/** The marks a language groups digits and writes a fraction with. */
export interface Separators {
  group: string;
  decimal: string;
}

/** The surface language's group and decimal marks, as Intl writes a number. */
export function separatorsOf(locale: string | undefined): Separators {
  const parts = new Intl.NumberFormat(locale).formatToParts(12345.6);
  return {
    group: parts.find(part => part.type === 'group')?.value ?? ',',
    decimal: parts.find(part => part.type === 'decimal')?.value ?? '.',
  };
}

/**
 * Typed or pasted text as a number's text, read in the surface's language
 * the way Base UI's number field reads it (`number-field/utils/parse`), so
 * the two boxes take the same text alike:
 * - bidi and other format marks left out (the mark Intl writes before a
 *   negative in Hebrew, Arabic or Persian);
 * - every minus sign and dash a minus, every plus sign a plus, a sign at
 *   either end;
 * - the language's group mark left out — any space where it is a space,
 *   either apostrophe where it is one — and white space with it;
 * - its decimal mark, the full-width point and the Arabic decimal
 *   separator the point; the full-width comma and the Arabic thousands
 *   separator left out;
 * - full-width, Arabic-Indic, Persian, Devanagari, Bengali and Thai digits
 *   and Han numerals as digits;
 * - pasted, only the last point a decimal point; typed, a second one
 *   refused.
 *
 * `1,234.5` in English and `1.234,5` in German are both `1234.5`; `１．５`
 * is `1.5` anywhere. A percent sign, a unit or an exponent is not taken:
 * a filter value is a number. `undefined` for text that cannot become a
 * number. It is only read: the box shows what was typed.
 */
export function readTyped(
  raw: string,
  { group, decimal }: Separators,
  /**
   * Whether only the last of several points is the decimal point, as Base
   * UI reads a pasted text. Typed, a second decimal mark is refused, as
   * the number field refuses it as a key.
   */
  pasted = true,
): string | undefined {
  let negative = false;
  const sign = (_: string, mark: string) => {
    if (mark === '-') negative = true;
    return '';
  };
  const signed = raw
    .replace(/\p{Cf}/gu, '')
    .trim()
    .replace(/[-\u2212\uFF0D\u2012\u2013\u2014\uFE63]/gu, '-')
    .replace(/[+\uFF0B\uFE62]/gu, '+')
    .replace(/([+-])\s*$/, sign)
    .replace(/^\s*([+-])/, sign);
  const groups = /\p{Zs}/u.test(group)
    ? /\p{Zs}/gu
    : group === "'" || group === '\u2019'
      ? /['\u2019]/g
      : new RegExp(group.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), 'g');
  // Typed, a group mark after the decimal mark is no number (`1.234,5` in
  // English), as `Number` and the number field's keys refuse it.
  if (!pasted) {
    const point = signed.search(
      new RegExp(`[${decimal.replace(/[\]\\^-]/g, '\\$&')}\uFF0E\u066B]`),
    );
    groups.lastIndex = 0;
    if (point !== -1 && groups.test(signed.slice(point))) return undefined;
    groups.lastIndex = 0;
  }
  let text = latinDigits(signed)
    .replace(groups, '')
    .replace(/\s/g, '')
    .split(decimal)
    .join('.')
    .replace(/[\uFF0E\u066B]/g, '.')
    .replace(/[\uFF0C\u066C]/g, '');
  const last = text.lastIndexOf('.');
  if (last !== -1 && last !== text.indexOf('.')) {
    if (!pasted) return undefined;
    text = `${text.slice(0, last).replace(/\./g, '')}.${text.slice(last + 1)}`;
  }
  const point = `${negative ? '-' : ''}${text}`;
  return TYPING.test(point) ? point : undefined;
}

/**
 * The first code point of each run of ten decimal digits a surface may
 * type in besides ASCII: full-width (an IME's), Arabic-Indic and its
 * Persian form, Devanagari, Bengali and Thai.
 */
const DIGIT_ZEROS = [0xff10, 0x0660, 0x06f0, 0x0966, 0x09e6, 0x0e50];

/** Han numerals in digit order, both zeros first, as Base UI reads them. */
const HAN_NUMERALS = '零〇一二三四五六七八九';

/** `text` with the digits of `DIGIT_ZEROS` and Han numerals written as ASCII digits. */
export function latinDigits(text: string): string {
  return text
    .replace(/\p{Nd}/gu, digit => {
      const code = digit.codePointAt(0)!;
      const zero = DIGIT_ZEROS.find(
        first => code >= first && code < first + 10,
      );
      return zero === undefined ? digit : String(code - zero);
    })
    .replace(/[零〇一二三四五六七八九]/g, numeral =>
      String(Math.max(HAN_NUMERALS.indexOf(numeral) - 1, 0)),
    );
}

/**
 * Half a number as the number it would be finished as; `undefined` for a
 * sign or a point alone, which is not one yet.
 */
export function finished(read: string): string | undefined {
  if (read === '-' || read === '.' || read === '-.') return undefined;
  return read.replace(/^(-?)\./, '$10.').replace(/\.$/, '');
}

/** A number as the digits box shows it: every digit, the language's decimal mark. */
export function digitsOf(value: unknown, decimal: string): string {
  const text = isExactNumberText(value)
    ? value
    : isFiniteNumber(value)
      ? plainDigits(String(value))
      : '';
  return decimal === '.' ? text : text.replace('.', decimal);
}

/**
 * A number as `String` writes it, without an exponent: `1e+21` is
 * `1000000000000000000000`, `1.5e-7` is `0.00000015`, so the box can edit
 * what it shows.
 */
export function plainDigits(text: string): string {
  const match = /^(-?)(\d+)(?:\.(\d+))?e([+-]\d+)$/.exec(text);
  if (!match) return text;
  const [, sign = '', whole = '', fraction = '', power = '0'] = match;
  const digits = `${whole}${fraction}`;
  const point = whole.length + Number(power);
  if (point <= 0) return `${sign}0.${'0'.repeat(-point)}${digits}`;
  if (point >= digits.length)
    return `${sign}${digits}${'0'.repeat(point - digits.length)}`;
  return `${sign}${digits.slice(0, point)}.${digits.slice(point)}`;
}

/**
 * What a number's text is: `null` for nothing, the `number` a double holds
 * exactly, else the exact text; `undefined` while it is half a number or
 * none at all.
 */
export function numberOfDigits(
  typed: string | undefined,
): NumberValue | null | undefined {
  if (typed === undefined) return undefined;
  if (typed.length === 0) return null;
  // `007` is the number 7: a JSON number has no leading zeros.
  const text = typed.replace(/^(-?)0+(?=\d)/, '$1');
  if (!isExactNumberText(text)) return undefined;
  return doubleHolds(text) ? Number(text) : text;
}
