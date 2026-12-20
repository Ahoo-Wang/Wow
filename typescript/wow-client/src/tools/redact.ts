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

import type { ToolJsonObject, ToolJsonValue } from '../dsl/toolContract.js';
import type { QueryModelDescriptor } from '../dsl/descriptor.js';
import { SensitivityLevel } from '../dsl/fieldDescriptor.js';
import { setOwnKey } from './ownKeys.js';

/** Replacement marker written in place of redacted sensitive values. */
export const REDACTED_VALUE = '[REDACTED]';

/**
 * Keys that LLM tool arguments must never supply because they would override
 * caller authentication, tenant, scope, or space routing boundaries.
 */
export const FORBIDDEN_OVERRIDE_KEYS: ReadonlySet<string> = new Set([
  'headers',
  'targetTenant',
  'targetScope',
  'space',
]);

/** What a credential's key holds somewhere, in any case. */
const CREDENTIAL_TEXT =
  /confidential|password|passwd|passphrase|passcode|pwd|secret|token|credential|authorization/;

/** A credential named by two words, joined or run together in any way. */
const CREDENTIAL_PAIR = /(?:api|private)[-_. ]?key/i;

/** English words that hold one of those and name no credential. */
const ORDINARY_WORDS =
  /secretar(?:y|ies|ial)|confidentialit(?:y|ies)|tokeni[sz](?:e|ed|er|ers|ation)/g;

/** Words after `token` that make a key a count of tokens, not one. */
const COUNTING_AFTER: ReadonlySet<string> = new Set([
  'budget',
  'count',
  'counts',
  'limit',
  'limits',
  'remaining',
  'size',
  'total',
  'usage',
  'used',
]);

/** Words before `tokens` that make a key a count of tokens, not a list. */
const COUNTING_BEFORE: ReadonlySet<string> = new Set([
  'cached',
  'completion',
  'input',
  'max',
  'min',
  'output',
  'prompt',
  'reasoning',
  'remaining',
  'total',
  'used',
]);

/** A key's words: split on camel case, digits, `_`, `-`, `.` and spaces. */
function wordsOf(key: string): string[] {
  return key
    .replace(/([a-z\d])([A-Z])/g, '$1 $2')
    .replace(/([A-Z]+)([A-Z][a-z])/g, '$1 $2')
    .split(/[^A-Za-z]+/)
    .filter(word => word !== '')
    .map(word => word.toLowerCase());
}

/**
 * Whether a property name names a credential. A key holding confidential,
 * password, passwd, passphrase, passcode, pwd, secret, token, credential,
 * authorization, api key or private key anywhere does (`accesstoken`,
 * `clientSecrets`, `dbpassword`, `apiKeys`), save where that text is only
 * part of an ordinary word (`secretary`, `confidentiality`, `tokenizer`) or
 * a count of tokens: `token` before a counting word (`tokenCount`), or
 * `tokens` after or before one (`inputTokens`, `max_tokens`). A credential
 * is never returned by its name being taken for an ordinary word (#9879).
 */
export function isSensitiveKey(key: string): boolean {
  if (CREDENTIAL_PAIR.test(key)) return true;
  const words = wordsOf(key);
  return words.some((word, at) => {
    const rest = word.replace(ORDINARY_WORDS, ' ');
    if (!CREDENTIAL_TEXT.test(rest)) return false;
    const before = words[at - 1] ?? '';
    const after = words[at + 1] ?? '';
    if (rest === 'token' && COUNTING_AFTER.has(after)) return false;
    return !(
      rest === 'tokens' &&
      (COUNTING_BEFORE.has(before) || COUNTING_AFTER.has(after))
    );
  });
}

/**
 * Scans `args` for forbidden LLM override keys (`headers`, `targetTenant`,
 * `targetScope`, `space`) at the top level and returns the offending keys.
 */
export function findForbiddenOverrideKeys(
  args: Record<string, unknown>,
): string[] {
  const found: string[] = [];
  for (const key of Object.keys(args)) {
    if (FORBIDDEN_OVERRIDE_KEYS.has(key)) {
      found.push(key);
    }
  }
  return found.sort();
}

/**
 * Collects all logical field paths (and their aliases) marked confidential or
 * masked by `descriptor`.
 */
export function confidentialPathsOf(
  descriptor: QueryModelDescriptor,
): ReadonlySet<string> {
  const paths = new Set<string>();
  for (const field of descriptor.fields) {
    if (field.sensitivity?.level === SensitivityLevel.CONFIDENTIAL) {
      paths.add(field.path);
      for (const alias of field.aliases) {
        paths.add(alias);
      }
    }
  }
  for (const masked of descriptor.access?.maskedColumns ?? []) {
    paths.add(masked);
  }
  return paths;
}

/**
 * Recursively redacts sensitive keys and descriptor-declared confidential field
 * paths from `value`.
 */
export function redactToolValue(
  value: ToolJsonValue,
  confidentialPaths?: ReadonlySet<string>,
  currentPath = '',
): ToolJsonValue {
  if (value === null || typeof value !== 'object') {
    return value;
  }
  if (Array.isArray(value)) {
    return value.map(item =>
      redactToolValue(item, confidentialPaths, currentPath),
    );
  }
  const obj = value as ToolJsonObject;
  const result: Record<string, ToolJsonValue> = {};
  for (const [key, entry] of Object.entries(obj)) {
    const childPath = currentPath === '' ? key : `${currentPath}.${key}`;
    if (
      entry !== null &&
      (isSensitiveKey(key) || confidentialPaths?.has(childPath) === true)
    ) {
      setOwnKey(result, key, REDACTED_VALUE);
    } else {
      setOwnKey(
        result,
        key,
        redactToolValue(entry, confidentialPaths, childPath),
      );
    }
  }
  return result;
}
