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
 * A number's text on a field the source reads exactly (#9015): what the
 * digits box of an integer or a decimal field takes, and what a list or a
 * board option takes. Neither reads a language's number: the box takes an
 * integer's digits, or a decimal's with the language's decimal mark
 * (#9959), and nothing else, a list one grammar, a JSON number's.
 */

import { doubleHolds, isExactNumberText } from '../../../model/index.js';
import {
  isFiniteNumber,
  readNumber,
  type NumberValue,
} from '../../../filter/index.js';

const DIGIT = /^\p{Nd}$/u;

/**
 * `text` with every decimal digit of any script written as its ASCII digit,
 * by its Unicode digit value. Unicode keeps each script's digits in a run
 * of ten from its zero, and runs that touch are whole runs, so a digit's
 * value is how far it stands from the first of the digits before it,
 * modulo ten: no table of scripts.
 */
export function asciiDigits(text: string): string {
  return text.replace(/\p{Nd}/gu, digit => {
    const code = digit.codePointAt(0)!;
    let first = code;
    while (DIGIT.test(String.fromCodePoint(first - 1))) first -= 1;
    return String((code - first) % 10);
  });
}

/** The surface language's group mark, as Intl writes a number; `''` if none. */
export function groupMarkOf(locale: string | undefined): string {
  return (
    new Intl.NumberFormat(locale)
      .formatToParts(1234567)
      .find(part => part.type === 'group')?.value ?? ''
  );
}

/** The surface language's decimal mark, as Intl writes a number. */
export function decimalMarkOf(locale: string | undefined): string {
  return (
    new Intl.NumberFormat(locale)
      .formatToParts(1.5)
      .find(part => part.type === 'decimal')?.value ?? '.'
  );
}

/** `mark` as a regular expression matches it, character for character. */
function literal(mark: string): string {
  return mark.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

/**
 * Pasted text as the digits box keeps it: white space left out, and the
 * surface language's group mark too where it groups — one to three digits,
 * then groups of two or three, the last of three (`1,234,567`,
 * `12,34,567`), before the fraction where the box takes a `decimal` mark.
 * A mark that groups nothing (`1,5`, `12.50`) stays, so the paste is
 * refused rather than read as another number.
 */
export function withoutGrouping(
  text: string,
  group: string,
  decimal = '',
): string {
  const spaced = text.replace(/\s/gu, '');
  if (group === '') return spaced;
  const mark = literal(group);
  const fraction = decimal === '' ? '' : `(?:${literal(decimal)}\\p{Nd}*)?`;
  const grouped = new RegExp(
    `^[-\\u2212\\uFF0D]?\\p{Nd}{1,3}(?:${mark}\\p{Nd}{2,3})*${mark}\\p{Nd}{3}${fraction}$`,
    'u',
  );
  return grouped.test(spaced) ? spaced.split(group).join('') : spaced;
}

/**
 * A number field's text read in the surface language (#9960), as a JSON
 * number's text, or `undefined` when it is not one written as that
 * language writes numbers: an optional leading sign — a plus, which the
 * number field has always taken, or a minus as `integerDigits` takes it —
 * digits of any script, the language's `group` mark only where
 * it groups (as `withoutGrouping` says; any white space standing for a
 * group mark that is one), and at most one `decimal` mark of the language,
 * which may still wait for its digits. `1,5`, `1.2.3` and `12%` in `en`,
 * `1.5` in `de`, are no number of theirs rather than another number.
 */
export function localeNumberText(
  text: string,
  group: string,
  decimal: string,
): string | undefined {
  let read = asciiDigits(
    text
      .trim()
      .replace(/^[+＋](?![-−－])/, '')
      .replace(/^[−－]/, '-'),
  );
  if (/^\s$/u.test(group)) read = read.replace(/\s/gu, group);
  const mark = literal(group);
  const grouped =
    group === '' ? '' : `|\\d{1,3}(?:${mark}\\d{2,3})*${mark}\\d{3}`;
  const written = new RegExp(
    `^(-?)(\\d+${grouped})?(?:${literal(decimal)}(\\d*))?$`,
  ).exec(read);
  if (!written) return undefined;
  const [, sign = '', whole = '', fraction = ''] = written;
  const digits = group === '' ? whole : whole.split(group).join('');
  if (digits === '' && fraction === '') return undefined;
  const integer = digits.replace(/^0+(?=\d)/, '') || '0';
  return `${sign}${integer}${fraction === '' ? '' : `.${fraction}`}`;
}

/**
 * What an integer field's digits box holds, read: an optional leading
 * minus (the hyphen-minus, the minus sign or its full-width form) and
 * decimal digits of any script, as ASCII; `undefined` for anything else —
 * a decimal mark, an exponent, a plus sign, a second minus, a space.
 */
export function integerDigits(text: string): string | undefined {
  const read = asciiDigits(text.replace(/^[−－]/, '-'));
  return /^-?\d*$/.test(read) ? read : undefined;
}

/**
 * What a decimal field's digits box holds, read (#9959): an optional
 * leading minus, as `integerDigits` takes it, decimal digits of any script
 * and at most one decimal mark, the surface language's (`decimal`), as
 * ASCII with the mark written `.`; `undefined` for anything else — another
 * language's mark, a group mark, an exponent, a plus sign, a space.
 */
export function decimalDigits(
  text: string,
  decimal: string,
): string | undefined {
  const signed = text.replace(/^[−－]/, '-');
  if (decimal !== '.' && signed.includes('.')) return undefined;
  const read = asciiDigits(signed.split(decimal).join('.'));
  return /^-?\d*(?:\.\d*)?$/.test(read) ? read : undefined;
}

/**
 * Digits the box holds as the value they are: `null` for none, the
 * `number` a double holds, else the exact text; `undefined` for no number
 * yet — a minus alone, a decimal mark with no digit after it — or past the
 * digits a number's text may have (`isExactNumberText`).
 */
export function exactValueOf(digits: string): NumberValue | null | undefined {
  if (digits.length === 0) return null;
  // `007` is 7 and `.5` is 0.5: a JSON number has one digit before its
  // point, and no leading zeros.
  const text = digits.replace(/^(-?)\./, '$10.').replace(/^(-?)0+(?=\d)/, '$1');
  if (!isExactNumberText(text)) return undefined;
  return doubleHolds(text) ? Number(text) : text;
}

/** A number as the digits box shows it: every digit, no exponent. */
export function digitsOf(value: unknown): string {
  if (isExactNumberText(value)) return value;
  return isFiniteNumber(value) ? plainDigits(String(value)) : '';
}

/**
 * A number as `String` writes it, without an exponent: `1e+21` is
 * `1000000000000000000000`, `1.5e-7` is `0.00000015`, so the box shows
 * every digit. `String` writes an exponent only from 10^21 up and below
 * 10^-6, so the point falls past the digits or before them.
 */
export function plainDigits(text: string): string {
  const match = /^(-?)(\d+)(?:\.(\d+))?e([+-]\d+)$/.exec(text);
  if (!match) return text;
  const [, sign = '', whole = '', fraction = '', power = '0'] = match;
  const digits = `${whole}${fraction}`;
  const point = whole.length + Number(power);
  if (point <= 0) return `${sign}0.${'0'.repeat(-point)}${digits}`;
  return `${sign}${digits}${'0'.repeat(point - digits.length)}`;
}

/** A field read exactly, as `readNumber` takes it. */
const EXACT = { exactNumbers: 'decimal' } as const;

/**
 * A value typed into a list of numbers, or `null` while it is empty or no
 * number. On a field the source reads exactly — and a board's option, which
 * reaches such fields — it is a JSON number's text (`isExactNumberText`),
 * read by `readNumber`: the `number` a double holds, else its digits. On
 * any other field it is what `Number` reads, as it always was.
 */
export function parseNumber(text: string, exact = false): NumberValue | null {
  const trimmed = text.trim();
  if (trimmed.length === 0) return null;
  if (exact) return readNumber(trimmed, EXACT) ?? null;
  const parsed = Number(trimmed);
  return Number.isFinite(parsed) ? parsed : null;
}
