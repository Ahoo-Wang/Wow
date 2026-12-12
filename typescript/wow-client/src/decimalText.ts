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
 * A JSON number's text against a double (internal, #9023): whether a double
 * holds it, and a text kept in plain digits. The view engine has its own
 * `doubleHolds`, which this package cannot import; both answer one table of
 * rows (`test/fixtures/double-holds.json`).
 */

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
 * Whether a double holds a JSON number's text: `Number(text)` writes back as
 * the same decimal value, whatever the spelling (`1E-7`, `1e-7`, `0.0000001`;
 * `1.50` and `1.5`). A float a source wrote as its shortest text always is.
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

/** The most digits a kept text is written out to; past them it keeps its exponent. */
const MAX_PLAIN_DIGITS = 400;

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
