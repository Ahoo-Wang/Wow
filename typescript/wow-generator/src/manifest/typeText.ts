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
 * The text of composed types: unions, intersections and literals, grouped as
 * TypeScript's precedence reads them.
 */

import { quoteStringLiteral } from '../naming/naming';

/**
 * Advances past a block comment or quoted string literal starting at `index`;
 * returns `-1` when `type[index]` begins neither. An unclosed comment or
 * literal runs to `type.length`.
 */
function skipCommentOrLiteral(type: string, index: number): number {
  const char = type[index];
  if (char === '/' && type[index + 1] === '*') {
    const end = type.indexOf('*/', index + 2);
    return end < 0 ? type.length : end + 1;
  }
  if (char === "'" || char === '"') {
    for (index++; index < type.length && type[index] !== char; index++) {
      if (type[index] === '\\') index++;
    }
    return index;
  }
  return -1;
}

/**
 * Strips parentheses that enclose the whole type text (`(A | B)` → `A | B`),
 * skipping block comments and string literals so a `)` inside one does not
 * close the opening `(`. `(A) | (B)` is not enclosed and stays as written.
 */
export function unwrapParentheses(type: string): string {
  let text = type.trim();
  while (text.startsWith('(') && text.endsWith(')')) {
    let depth = 0;
    let enclosed = true;
    for (let index = 0; index < text.length; index++) {
      const skipped = skipCommentOrLiteral(text, index);
      if (skipped >= 0) {
        index = skipped;
        continue;
      }
      const char = text[index];
      if (char === '(') {
        depth++;
      } else if (char === ')') {
        depth--;
        if (depth === 0 && index < text.length - 1) {
          enclosed = false;
          break;
        }
      }
    }
    if (!enclosed || depth !== 0) break;
    text = text.slice(1, -1).trim();
  }
  return text;
}

/**
 * Whether a type's text is a union or an intersection at its top level, so
 * it needs parentheses to be one member of another: a `|` or `&` inside an
 * object type, a type argument, a string literal or a block comment does not
 * count, nor the `>` of an arrow (`=>`) as a closing bracket. A literal or
 * comment left open runs to the end of the text, so nothing after it counts.
 */
export function compound(type: string): boolean {
  let depth = 0;
  for (let index = 0; index < type.length; index++) {
    const skipped = skipCommentOrLiteral(type, index);
    if (skipped >= 0) {
      index = skipped;
      continue;
    }
    const char = type[index];
    if ('({[<'.includes(char)) {
      depth++;
    } else if (
      ')}]'.includes(char) ||
      (char === '>' && type[index - 1] !== '=')
    ) {
      depth--;
    } else if (
      depth === 0 &&
      (char === '|' || char === '&') &&
      type[index - 1] === ' ' &&
      type[index + 1] === ' '
    ) {
      return true;
    }
  }
  return false;
}

/** A doc comment of the lines given, those without text left out. */
export function doc(
  lines: readonly (string | undefined)[],
  indent = '',
): string {
  const text = lines
    .filter((line): line is string => typeof line === 'string' && line !== '')
    .flatMap(line => line.replace(/\*\//g, '*\\/').split('\n'));
  if (text.length === 0) return '';
  if (text.length === 1) return `${indent}/** ${text[0]} */\n`;
  return `${indent}/**\n${text.map(line => `${indent} * ${line}`.trimEnd()).join('\n')}\n${indent} */\n`;
}

/** A union or an intersection, its members set apart when they are compound. */
export function join(members: string[], separator: ' | ' | ' & '): string {
  const unique = [...new Set(members)];
  if (unique.length === 1) return unique[0];
  return unique
    .map(member => (compound(member) ? `(${member})` : member))
    .join(separator);
}

export function literal(value: unknown): string {
  return typeof value === 'string'
    ? quoteStringLiteral(value)
    : JSON.stringify(value);
}
