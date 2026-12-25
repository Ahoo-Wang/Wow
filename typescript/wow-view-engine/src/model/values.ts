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
 * Whether a list holds a value read from outside — a stored config, a
 * fetched schema, a descriptor — and, when it does, that value as one of
 * the list's own. `Array.prototype.includes` asks for a value of the list's
 * type before it has been checked to be one.
 */
export function includesValue<T>(
  list: readonly T[],
  value: unknown,
): value is T {
  return (list as readonly unknown[]).includes(value);
}

/**
 * Plain decimal text with at most 308 integer digits (guaranteed finite under
 * `Number(text)` in IEEE-754 double) and at most 400 fractional digits,
 * aligned with `MAX_PLAIN_DIGITS` (400) in `@ahoo-wang/wow-client`'s
 * `decimalText.ts` so every expanded small decimal (such as `1E-350`) is
 * recognized without allowing 309+ digit integers to overflow to `Infinity`.
 */
const EXACT_NUMBER = /^-?(?:0|[1-9]\d{0,307})(?:\.\d{1,400})?$/;

/**
 * Whether a value is a number a source sent as its exact text, to keep its
 * digits: `@ahoo-wang/wow-client` reads an `int64`, a `bigint` or a
 * `decimal` field so, a Kotlin `Long` or `BigDecimal` arriving in plain
 * decimal spelling such as `'9007199254740993'`, `'1234567.50'`, or expanded
 * small decimals like `'0.0000001'`. It accepts digits with an optional
 * fraction up to 308 integer digits (finite in IEEE-754 double) and 400
 * fractional digits (matching `wow-client`'s `MAX_PLAIN_DIGITS`), no exponent
 * and no grouping. Every reader that prints or adds numbers takes it for the
 * number it is: a cell, its text and its file, a page's summary.
 */
export function isExactNumberText(value: unknown): value is `${number}` {
  return typeof value === 'string' && EXACT_NUMBER.test(value);
}

/**
 * The number a reader measures a value by (#9149): a `number` as it is; a
 * number's exact text (`isExactNumberText`) by its double where `text`
 * says the value is a number (every non-value metric, and a value metric
 * whose field has `kind === 'number'`, #9152); anything else nothing. A
 * point drawn from `'9007199254740993'` is drawn at `9007199254740992`, and
 * its tooltip, reading table, data label and gauge value say that number,
 * so a mark and its words agree; a table cell, a card's headline and an
 * export keep the text. Where `text` is false, a digit string is no number:
 * it may be a string field's value, an id or a code.
 */
export function measuredNumber(
  value: unknown,
  text: boolean,
): number | undefined {
  if (typeof value === 'number') return value;
  return text && isExactNumberText(value) ? Number(value) : undefined;
}

/**
 * A decimal as a sign, its significant digits and the power of ten they
 * are multiplied by: `-12.50` is `-`, `'125'`, `-1`. Zero has no digits and
 * no sign, so `0`, `-0` and `0.00` are one value.
 */
interface DecimalParts {
  negative: boolean;
  digits: string;
  exponent: number;
}

const DECIMAL = /^(-)?(\d+)(?:\.(\d+))?(?:e([+-]?\d+))?$/i;

/** `text` (a number's exact text, or a `number` as `String` writes it) as its parts. */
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
 * Whether a double holds a number's exact text: `Number(text)` writes back
 * as the same decimal value, so sending the `number` sends the text's
 * value. `'42'`, `'12.50'` and `'0.1'` are held; `'9007199254740993'` and a
 * decimal of more digits than a double keeps are not (#9015).
 */
export function doubleHolds(text: `${number}`): boolean {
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

/**
 * The order of two numbers, each a finite `number` or a number's exact
 * text, compared as the decimals they are rather than through a double:
 * negative when `a` is less, positive when it is greater, `0` when equal.
 * `'9007199254740993'` is greater than `9007199254740992`, which a double
 * reads as equal (#9015).
 */
export function compareNumbers(
  a: number | `${number}`,
  b: number | `${number}`,
): number {
  const left = decimalParts(String(a));
  const right = decimalParts(String(b));
  if (left === null || right === null) return Number(a) - Number(b);
  const sign = (parts: DecimalParts) =>
    parts.digits === '' ? 0 : parts.negative ? -1 : 1;
  if (sign(left) !== sign(right)) return sign(left) - sign(right);
  if (sign(left) === 0) return 0;
  return sign(left) * compareMagnitudes(left, right);
}

/** The order of two non-zero decimals' absolute values. */
function compareMagnitudes(a: DecimalParts, b: DecimalParts): number {
  // The power of ten of the first digit decides first; equal, the digits.
  const order = (parts: DecimalParts) => parts.digits.length + parts.exponent;
  if (order(a) !== order(b)) return order(a) - order(b);
  const width = Math.max(a.digits.length, b.digits.length);
  const left = a.digits.padEnd(width, '0');
  const right = b.digits.padEnd(width, '0');
  return left < right ? -1 : left > right ? 1 : 0;
}

/**
 * Exact decimal sum of finite numbers and exact number texts, as a canonical
 * decimal text (`'0'`, `'-12.5'`, `'9007199254740995'`), or `null` when any
 * entry is not finite. Uses `BigInt` on scaled significands so sums past
 * `2^53` or 15–17 decimal digits never round (#9149).
 */
export function exactDecimalSum(
  values: readonly (number | `${number}`)[],
): `${number}` | null {
  const parsed: DecimalParts[] = [];
  for (const value of values) {
    const parts = decimalParts(String(value));
    if (parts === null) return null;
    if (parts.digits !== '') parsed.push(parts);
  }
  if (parsed.length === 0) return '0';
  let minExponent = parsed[0].exponent;
  for (let index = 1; index < parsed.length; index += 1) {
    if (parsed[index].exponent < minExponent)
      minExponent = parsed[index].exponent;
  }
  let scaled = 0n;
  for (const part of parsed) {
    const magnitude =
      BigInt(part.digits) * 10n ** BigInt(part.exponent - minExponent);
    scaled += part.negative ? -magnitude : magnitude;
  }
  return formatScaledDecimal(scaled, minExponent);
}

/**
 * Exact decimal difference `a - b` of finite numbers or exact number texts,
 * as a canonical decimal text, or `null` when either entry is not finite.
 */
export function exactDecimalDiff(
  a: number | `${number}`,
  b: number | `${number}`,
): `${number}` | null {
  const negated: number | `${number}` =
    typeof b === 'number'
      ? -b
      : ((b.startsWith('-') ? b.slice(1) : `-${b}`) as `${number}`);
  return exactDecimalSum([a, negated]);
}

/**
 * Settles a canonical decimal text from exact arithmetic (`exactDecimalSum`,
 * `exactDecimalDiff`) to a `number` when a double holds it without losing
 * digits (`doubleHolds`), else its exact text where `isExactNumberText`
 * admits it, or `null`.
 */
export function settleExact(
  text: `${number}` | null,
): number | `${number}` | null {
  if (text === null) return null;
  if (doubleHolds(text)) return Number(text);
  return isExactNumberText(text) ? text : null;
}

function formatScaledDecimal(scaled: bigint, exponent: number): `${number}` {
  if (scaled === 0n) return '0';
  const sign = scaled < 0n ? '-' : '';
  let digits = (scaled < 0n ? -scaled : scaled).toString();
  let exp = exponent;
  while (exp < 0 && digits.endsWith('0')) {
    digits = digits.slice(0, -1);
    exp += 1;
  }
  if (exp >= 0) return `${sign}${digits}${'0'.repeat(exp)}` as `${number}`;
  const split = digits.length + exp;
  if (split > 0)
    return `${sign}${digits.slice(0, split)}.${digits.slice(split)}` as `${number}`;
  return `${sign}0.${'0'.repeat(-split)}${digits}` as `${number}`;
}
