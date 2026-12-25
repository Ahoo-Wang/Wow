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

import { doubleHolds, plainNumber } from './decimalText.js';
import { isJsonNumber } from './jsonNumber.js';
import { WowRequestError } from './requestError.js';
import {
  chosenBy,
  kind,
  mapValuesOf,
  marksNothing,
  pastDouble,
  pastSafe,
  type TextNumbers,
} from './textNumbers.js';

export {
  chosenBy,
  kind,
  mapValuesOf,
  marksNothing,
  pastDouble,
  pastDoubles,
  pastNumbers,
  pastSafe,
  pastSafeIntegers,
  textNumbersBy,
  textNumbersMap,
  textNumbersOr,
  undeclaredNumbers,
  type TextNumbers,
  type TextNumbersByName,
  type TextNumbersMap,
  type TextNumbersOr,
} from './textNumbers.js';

/** An integer token a double would not hold exactly. */
function unsafeInteger(text: string): boolean {
  return /^-?\d+$/.test(text) && !Number.isSafeInteger(Number(text));
}

/**
 * A number token's value under `marks`: its text in plain digits where they
 * mark it; its text in plain digits where they mark it {@link pastSafeIntegers}
 * and it is an integer `Number.isSafeInteger` refuses, or {@link pastDoubles}
 * and a double does not hold it, or either whatever they mark, where `wide` is
 * asked for; else the `number` `JSON.parse` reads.
 */
function numberValue(
  marks: TextNumbers | undefined,
  text: string,
  wide: boolean,
): unknown {
  const mine = kind(marks, false);
  if (mine === true) return plainNumber(text);
  return ((wide || pastSafe(mine)) && unsafeInteger(text)) ||
    ((wide || pastDouble(mine)) && !doubleHolds(text))
    ? plainNumber(text)
    : Number(text);
}

/** A number of a captured object, kept as its text until its marks are known. */
class Captured {
  constructor(readonly text: string) {}
}

/** The marks of `value` itself: of its kind, and of its case where a member chooses it. */
function own(
  marks: TextNumbers | undefined,
  value: unknown,
): TextNumbers | undefined {
  const object = typeof value === 'object' && value !== null;
  const mine = kind(marks, object);
  if (mine === undefined || mine === true) return mine;
  const by = chosenBy(mine);
  if (by === undefined) return mine;
  const { discriminant, cases } = by;
  const name = object
    ? (value as Record<string, unknown>)[discriminant]
    : undefined;
  return own(
    typeof name === 'string' &&
      Object.prototype.hasOwnProperty.call(cases, name)
      ? cases[name]
      : cases['*'],
    value,
  );
}

/**
 * The marks of a member or item, by name, of a value whose own marks are
 * `marks`. An object reads an own member, else a {@link textNumbersMap}'s
 * values, else a legacy `'*'`; an array reads an own index, else `'*'`,
 * never a map's values.
 */
function child(
  marks: TextNumbers | undefined,
  name: string,
  array: boolean,
): TextNumbers | undefined {
  if (marks === undefined || marks === true || typeof marks === 'function') {
    return undefined;
  }
  const members = marks as Readonly<Record<string, TextNumbers>>;
  if (Object.prototype.hasOwnProperty.call(members, name)) {
    return members[name];
  }
  if (!array) {
    const map = mapValuesOf(marks);
    if (map !== undefined) return map;
  }
  return Object.prototype.hasOwnProperty.call(members, '*')
    ? members['*']
    : undefined;
}

/** Sets a member as `JSON.parse` does: an own data property, `__proto__` too. */
function define(target: Record<string, unknown>, key: string, value: unknown) {
  if (key === '__proto__') {
    Object.defineProperty(target, key, {
      value,
      writable: true,
      enumerable: true,
      configurable: true,
    });
  } else {
    target[key] = value;
  }
}

/** Resolves the numbers of a captured value against its now known marks. */
function resolve(
  value: unknown,
  marks: TextNumbers | undefined,
  wide: boolean,
): unknown {
  if (value instanceof Captured) return numberValue(marks, value.text, wide);
  const mine = own(marks, value);
  if (Array.isArray(value)) {
    for (let index = 0; index < value.length; index++) {
      value[index] = resolve(
        value[index],
        child(mine, String(index), true),
        wide,
      );
    }
  } else if (value !== null && typeof value === 'object') {
    const object = value as Record<string, unknown>;
    for (const key of Object.keys(object)) {
      define(object, key, resolve(object[key], child(mine, key, false), wide));
    }
  }
  return value;
}

const Code = {
  TAB: 0x09,
  LF: 0x0a,
  CR: 0x0d,
  SPACE: 0x20,
  QUOTE: 0x22,
  PLUS: 0x2b,
  COMMA: 0x2c,
  MINUS: 0x2d,
  DOT: 0x2e,
  ZERO: 0x30,
  NINE: 0x39,
  COLON: 0x3a,
  UPPER_E: 0x45,
  OPEN_BRACKET: 0x5b,
  BACKSLASH: 0x5c,
  CLOSE_BRACKET: 0x5d,
  LOWER_E: 0x65,
  OPEN_BRACE: 0x7b,
  CLOSE_BRACE: 0x7d,
} as const;

const ESCAPES: Readonly<Record<string, string>> = {
  '"': '"',
  '\\': '\\',
  '/': '/',
  b: '\b',
  f: '\f',
  n: '\n',
  r: '\r',
  t: '\t',
};

/** A JSON text read as `JSON.parse` reads it, but for the numbers `marks` marks. */
class Parser {
  private at = 0;

  constructor(
    private readonly text: string,
    private readonly wide: boolean,
  ) {}

  parse(marks: TextNumbers | undefined): unknown {
    this.skipSpaces();
    const value = this.value(marks, false);
    this.skipSpaces();
    if (this.at < this.text.length) this.fail();
    return value;
  }

  /** A value; `capture` keeps its numbers as {@link Captured} text. */
  private value(marks: TextNumbers | undefined, capture: boolean): unknown {
    const code = this.text.charCodeAt(this.at);
    switch (code) {
      case Code.OPEN_BRACE:
      case Code.OPEN_BRACKET: {
        if (capture) return this.compound(code, undefined, true);
        const mine = kind(marks, true);
        // An object marked by a member's value is read whole, then marked.
        return mine !== undefined &&
          mine !== true &&
          chosenBy(mine) !== undefined
          ? resolve(this.compound(code, undefined, true), mine, this.wide)
          : this.compound(code, mine, false);
      }
      case Code.QUOTE:
        return this.string();
      case 0x74: // t
        return this.literal('true', true);
      case 0x66: // f
        return this.literal('false', false);
      case 0x6e: // n
        return this.literal('null', null);
      default: {
        const text = this.number();
        if (capture) return new Captured(text);
        return numberValue(marks, text, this.wide);
      }
    }
  }

  /** An object or an array whose own marks are `marks`. */
  private compound(
    open: number,
    marks: TextNumbers | undefined,
    capture: boolean,
  ): unknown {
    const array = open === Code.OPEN_BRACKET;
    const close = array ? Code.CLOSE_BRACKET : Code.CLOSE_BRACE;
    const items: unknown[] = [];
    const object: Record<string, unknown> = {};
    this.at++;
    this.skipSpaces();
    if (this.text.charCodeAt(this.at) === close) {
      this.at++;
      return array ? items : object;
    }
    for (;;) {
      if (array) {
        items.push(
          this.value(child(marks, String(items.length), true), capture),
        );
      } else {
        if (this.text.charCodeAt(this.at) !== Code.QUOTE) this.fail();
        const key = this.string();
        this.skipSpaces();
        this.expect(Code.COLON);
        this.skipSpaces();
        define(object, key, this.value(child(marks, key, false), capture));
      }
      this.skipSpaces();
      const next = this.text.charCodeAt(this.at++);
      if (next === close) return array ? items : object;
      if (next !== Code.COMMA) this.fail(this.at - 1);
      this.skipSpaces();
    }
  }

  private string(): string {
    const text = this.text;
    let start = ++this.at;
    let value = '';
    for (;;) {
      const code = text.charCodeAt(this.at);
      if (code === Code.QUOTE) {
        value += text.slice(start, this.at++);
        return value;
      }
      if (code === Code.BACKSLASH) {
        value += text.slice(start, this.at);
        const escape = text[this.at + 1];
        if (escape === 'u') {
          const hex = text.slice(this.at + 2, this.at + 6);
          if (!/^[0-9a-fA-F]{4}$/.test(hex)) this.fail(this.at);
          value += String.fromCharCode(Number.parseInt(hex, 16));
          this.at += 6;
        } else {
          const unescaped = escape === undefined ? undefined : ESCAPES[escape];
          if (unescaped === undefined) this.fail(this.at);
          value += unescaped;
          this.at += 2;
        }
        start = this.at;
      } else if (code < Code.SPACE || Number.isNaN(code)) {
        this.fail();
      } else {
        this.at++;
      }
    }
  }

  /** The text of a number, checked against JSON's grammar. */
  private number(): string {
    const text = this.text;
    const start = this.at;
    if (text.charCodeAt(this.at) === Code.MINUS) this.at++;
    const first = text.charCodeAt(this.at);
    if (first === Code.ZERO) {
      this.at++;
    } else if (first > Code.ZERO && first <= Code.NINE) {
      this.digits();
    } else {
      this.fail();
    }
    if (text.charCodeAt(this.at) === Code.DOT) {
      this.at++;
      if (!this.digits()) this.fail();
    }
    const exponent = text.charCodeAt(this.at);
    if (exponent === Code.LOWER_E || exponent === Code.UPPER_E) {
      this.at++;
      const sign = text.charCodeAt(this.at);
      if (sign === Code.PLUS || sign === Code.MINUS) this.at++;
      if (!this.digits()) this.fail();
    }
    return text.slice(start, this.at);
  }

  /** Skips digits; whether there was one. */
  private digits(): boolean {
    const start = this.at;
    let code = this.text.charCodeAt(this.at);
    while (code >= Code.ZERO && code <= Code.NINE) {
      code = this.text.charCodeAt(++this.at);
    }
    return this.at > start;
  }

  private literal<T>(word: string, value: T): T {
    if (!this.text.startsWith(word, this.at)) this.fail();
    this.at += word.length;
    return value;
  }

  private skipSpaces(): void {
    let code = this.text.charCodeAt(this.at);
    while (
      code === Code.SPACE ||
      code === Code.LF ||
      code === Code.CR ||
      code === Code.TAB
    ) {
      code = this.text.charCodeAt(++this.at);
    }
  }

  private expect(code: number): void {
    if (this.text.charCodeAt(this.at) !== code) this.fail();
    this.at++;
  }

  private fail(at: number = this.at): never {
    throw new SyntaxError(
      at >= this.text.length
        ? 'Unexpected end of JSON input'
        : `Unexpected token in JSON at position ${at}`,
    );
  }
}

/**
 * `text` read as `JSON.parse` reads it, but each number `marks` marks comes
 * back as its exact text, a string. Marked numbers written in scientific
 * notation are expanded into plain decimal digits with their scale kept (up
 * to 400 digits; wider exponents stay as written). Without marks it is
 * `JSON.parse` itself. Malformed text throws a `SyntaxError`.
 */
export function parseJson(text: string, marks?: TextNumbers): unknown {
  return marksNothing(marks) ? JSON.parse(text) : readJson(text, marks, false);
}

/**
 * {@link parseJson}, and with `wide` each number that a `number` does not
 * hold comes back as its digits whatever the marks say of it (internal):
 * {@link RequestOptions.wideNumbersAsText}.
 */
export function readJson(
  text: string,
  marks: TextNumbers | undefined,
  wide: boolean,
): unknown {
  return new Parser(text, wide).parse(marks);
}

/**
 * `value` written as `JSON.stringify` writes it, but each string `marks`
 * marks goes on the wire as the JSON number it spells, unquoted: `{"price":
 * "19.99"}` marked `{price: true}` is `{"price":19.99}`.
 * A marked string that is not a JSON number is a `TypeError`.
 */
export function stringifyJson(value: unknown, marks?: TextNumbers): string {
  if (marksNothing(marks)) return JSON.stringify(value);
  const numbers: string[] = [];
  // A NUL and a fresh nonce: no string of the value is the placeholder.
  const prefix = `\u0000wow-number-${Math.random().toString(36).slice(2)}:`;
  const replaced = replace(value, marks, numbers, prefix);
  const text = JSON.stringify(replaced);
  if (numbers.length === 0) return text;
  const placeholder = new RegExp(
    `"${JSON.stringify(prefix).slice(1, -1).replace(/\\/g, '\\\\')}(\\d+)"`,
    'g',
  );
  return text.replace(
    placeholder,
    (_, index: string) => numbers[Number(index)]!,
  );
}

/**
 * A copy of `value` along the marked paths, each marked string replaced by a
 * placeholder of its number; everything else shared.
 */
function replace(
  value: unknown,
  marks: TextNumbers | undefined,
  numbers: string[],
  prefix: string,
): unknown {
  const mine = own(marks, value);
  if (mine === undefined || value === null || value === undefined) {
    return value;
  }
  if (mine === true) {
    if (typeof value !== 'string') return value;
    if (!isJsonNumber(value)) {
      throw new WowRequestError(`Not a JSON number: [${value}].`);
    }
    numbers.push(value);
    return `${prefix}${numbers.length - 1}`;
  }
  if (Array.isArray(value)) {
    return value.map((item, index) =>
      replace(item, child(mine, String(index), true), numbers, prefix),
    );
  }
  if (typeof value !== 'object') return value;
  const object = value as Record<string, unknown>;
  // `JSON.stringify` writes what `toJSON` returns (a `Date`, say): not a path.
  if (typeof object.toJSON === 'function') return value;
  const copy: Record<string, unknown> = {};
  for (const key of Object.keys(object)) {
    define(
      copy,
      key,
      replace(object[key], child(mine, key, false), numbers, prefix),
    );
  }
  return copy;
}
