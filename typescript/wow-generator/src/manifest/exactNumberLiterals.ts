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

import { exactNumberSource } from '../naming/numberSources';
import type { JsonSchema } from './document';
import { join, literal } from './typeText';

const MAX_PLAIN_DIGITS = 400;
const EXPONENT = /^(-?)(\d+)(?:\.(\d+))?[eE]([+-]?\d+)$/;

/**
 * Renders a JSON number's raw text in plain digits, matching `wow-client`'s
 * `plainNumber`: scale is preserved, exponents are expanded up to 400 digits,
 * and no IEEE-754 double is involved.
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

function exactNumberText(
  rawSource: string | undefined,
  value: number,
  format: string,
): string | undefined {
  // ManifestJson / ManifestLoader parse JSON floats as IEEE-754 double, so
  // decimal enum/const tokens cannot preserve BigDecimal scale or precision
  // end-to-end; widen decimal enums/consts to string while keeping exact
  // integer literals for int64/bigint.
  if (format === 'decimal') return undefined;
  if (rawSource !== undefined) return plainNumber(rawSource);
  return Number.isSafeInteger(value) ? String(value) : undefined;
}

/**
 * Emits a TypeScript literal type for a schema `const`, rendering exact-number
 * values (`int64`, `bigint`, `decimal`) from their captured JSON source text
 * via {@link plainNumber}, or falling back to `string` when exact text is
 * unavailable (YAML or lossy doubles).
 */
export function schemaConstType(
  schema: JsonSchema,
  exactFormat: string | undefined,
): string {
  const value = schema.const;
  if (exactFormat === undefined || typeof value !== 'number') {
    return literal(value);
  }
  const text = exactNumberText(
    exactNumberSource(schema, 'const'),
    value,
    exactFormat,
  );
  return text === undefined ? 'string' : literal(text);
}

/**
 * Emits a TypeScript union type for a schema `enum`, rendering exact-number
 * values from their captured JSON source text via {@link plainNumber}, or
 * falling back to `string` (preserving non-numeric members such as `null`)
 * when exact text is unavailable.
 */
export function schemaEnumType(
  values: readonly unknown[],
  exactFormat: string | undefined,
): string {
  if (values.length === 0) return 'never';
  if (exactFormat === undefined) {
    return join(values.map(literal), ' | ');
  }
  let widenedToString = false;
  const members: string[] = [];
  for (let index = 0; index < values.length; index++) {
    const value = values[index];
    if (typeof value !== 'number') {
      members.push(literal(value));
      continue;
    }
    const text = exactNumberText(
      exactNumberSource(values, index),
      value,
      exactFormat,
    );
    if (text === undefined) {
      widenedToString = true;
    } else {
      members.push(literal(text));
    }
  }
  if (widenedToString) {
    const nonNumeric = values
      .filter(value => typeof value !== 'number')
      .map(literal);
    return join(['string', ...nonNumeric], ' | ');
  }
  return join(members, ' | ');
}
