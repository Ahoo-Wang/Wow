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
import { isSensitiveKey } from './sensitiveKey.js';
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

/** The members an entry says its name under, beside its `value`. */
const NAME_MEMBERS = ['name', 'key', 'field'] as const;

/** Whether `name` is a name, not prose, and names a credential. */
function namesCredential(name: ToolJsonValue | undefined): boolean {
  return typeof name === 'string' && !/\s/.test(name) && isSensitiveKey(name);
}

/** Whether `value` is a map written as a list of `[key, value]`. */
function isEntryList(value: readonly ToolJsonValue[]): boolean {
  return (
    value.length > 0 &&
    value.every(
      item =>
        Array.isArray(item) && item.length === 2 && typeof item[0] === 'string',
    )
  );
}

/**
 * Whether `text` is JSON that holds something to redact. Such a string is
 * withheld whole: written back, its numbers could read other than they did.
 */
function holdsWithheldJson(
  text: string,
  confidentialPaths: ReadonlySet<string> | undefined,
  currentPath: string,
): boolean {
  if (!/^\s*[[{]/.test(text)) return false;
  try {
    const parsed = JSON.parse(text) as ToolJsonValue;
    const redacted = redactToolValue(parsed, confidentialPaths, currentPath);
    return JSON.stringify(redacted) !== JSON.stringify(parsed);
  } catch {
    // Not JSON: text, shown as it is.
    return false;
  }
}

/**
 * Recursively redacts sensitive keys and descriptor-declared confidential field
 * paths from `value`: an object's members, the `value` of an entry whose
 * `name`, `key` or `field` is sensitive, the pairs of a map written as a list,
 * and a string holding JSON with any of them.
 */
export function redactToolValue(
  value: ToolJsonValue,
  confidentialPaths?: ReadonlySet<string>,
  currentPath = '',
): ToolJsonValue {
  if (typeof value === 'string')
    return holdsWithheldJson(value, confidentialPaths, currentPath)
      ? REDACTED_VALUE
      : value;
  if (value === null || typeof value !== 'object') {
    return value;
  }
  if (Array.isArray(value)) {
    const entries = isEntryList(value);
    return value.map((item: ToolJsonValue) =>
      entries &&
      Array.isArray(item) &&
      item[1] !== null &&
      namesCredential(item[0])
        ? [item[0], REDACTED_VALUE]
        : redactToolValue(item, confidentialPaths, currentPath),
    );
  }
  const obj = value as ToolJsonObject;
  const namesOne = NAME_MEMBERS.some(member => namesCredential(obj[member]));
  const result: Record<string, ToolJsonValue> = {};
  for (const [key, entry] of Object.entries(obj)) {
    const childPath = currentPath === '' ? key : `${currentPath}.${key}`;
    if (
      entry !== null &&
      (isSensitiveKey(key) ||
        (namesOne && key === 'value') ||
        confidentialPaths?.has(childPath) === true)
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
