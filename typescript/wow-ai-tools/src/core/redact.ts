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

import type { ToolJsonObject, ToolJsonValue } from './contract.js';
import { setOwnKey } from './ownKeys.js';
import {
  credentialPairs,
  holdsCredentialJson,
  holdsNamedCredential,
  isSensitiveKey,
} from './sensitiveKey.js';

export {
  credentialPairs,
  holdsCredentialJson,
  holdsNamedCredential,
  isSensitiveKey,
} from './sensitiveKey.js';

/** Maximum recursion depth permitted during sensitive value redaction. */
export const MAX_REDACT_DEPTH = 24;

const PROTOTYPE_POLLUTION_KEYS = new Set([
  '__proto__',
  'constructor',
  'prototype',
]);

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

/** Compiled wildcard/segment patterns for nested sensitive path matching. */
export interface CompiledSensitivePaths {
  readonly formPatterns: readonly (readonly string[])[];
  readonly fieldPatterns: readonly (readonly string[])[];
}

/** Options for {@link redactSensitiveValues}. */
export interface RedactSensitiveValuesOptions {
  /** Additional dot/bracket/wildcard paths (e.g. `'connection.apiKey'`, `'items.*.secret'`) to redact. */
  readonly sensitivePaths?: readonly string[];
  /** Replacement value written for non-empty redacted entries; defaults to `'[REDACTED]'`. */
  readonly placeholder?: ToolJsonValue;
}

/**
 * Splits a dot/bracket path (e.g. `'items.*.secret'`, `'items[0].apiKey'`,
 * `'headers[*].authorization'`) into normalized non-empty segments.
 */
export function splitPathSegments(path: string): string[] {
  const segments: string[] = [];
  for (const part of path.split('.')) {
    if (part === '') continue;
    const bracketRe = /[^[\]]+|\[([^\]]*)\]/g;
    let match: RegExpExecArray | null;
    while ((match = bracketRe.exec(part)) !== null) {
      const token = (match[1] ?? match[0]).trim();
      if (token !== '') segments.push(token);
    }
  }
  return segments;
}

/**
 * Returns `true` when one normalized path segment names a credential.
 */
export function isSensitiveSegmentName(segment: string): boolean {
  return isSensitiveKey(segment);
}

/** Compiles raw dot/bracket path strings into normalized segment arrays. */
export function compilePatterns(
  paths: readonly string[] | undefined,
): readonly (readonly string[])[] {
  if (!paths || paths.length === 0) return [];
  const compiled: (readonly string[])[] = [];
  for (const raw of paths) {
    const segments = splitPathSegments(raw);
    if (segments.length > 0) compiled.push(segments);
  }
  return compiled;
}

/** Returns `true` when `candidate` segments start with `pattern` (supporting `'*'` wildcards). */
export function matchesPatternSegments(
  candidate: readonly string[],
  pattern: readonly string[],
): boolean {
  if (candidate.length < pattern.length) return false;
  for (let i = 0; i < pattern.length; i += 1) {
    const expected = pattern[i];
    if (expected !== '*' && expected !== candidate[i]) return false;
  }
  return true;
}

/** Returns `true` when a nested path matches any compiled form-level or field-level sensitive pattern. */
export function isNestedPathDeclaredSensitive(
  fullSegments: readonly string[],
  relSegments: readonly string[],
  compiled: CompiledSensitivePaths,
): boolean {
  for (const pattern of compiled.formPatterns) {
    if (matchesPatternSegments(fullSegments, pattern)) return true;
  }
  for (const pattern of compiled.fieldPatterns) {
    if (
      matchesPatternSegments(relSegments, pattern) ||
      matchesPatternSegments(fullSegments, pattern)
    ) {
      return true;
    }
  }
  return false;
}

/** Returns `true` when a field name or path matches sensitive secret or credential naming heuristics. */
export function isSensitiveFieldName(name: string): boolean {
  return splitPathSegments(name).some(isSensitiveSegmentName);
}

/**
 * Internal recursive value-tree redactor shared by {@link redactSensitiveValues}
 * and form/view redaction helpers.
 */
export function redactValueTree(
  value: unknown,
  baseSegments: readonly string[],
  compiled: CompiledSensitivePaths,
  placeholder: ToolJsonValue,
  redactedPaths: string[],
): ToolJsonValue {
  const ancestors = new Set<object>();

  const redactEntry = (entry: unknown): ToolJsonValue =>
    entry === null || entry === '' ? null : placeholder;

  const walk = (
    current: unknown,
    relSegments: readonly string[],
    depth: number,
  ): ToolJsonValue => {
    if (depth > MAX_REDACT_DEPTH) return '[depth_limit]';
    if (current === null || current === undefined) return null;
    if (typeof current === 'boolean') return current;
    if (typeof current === 'string') {
      if (!holdsCredentialJson(current)) return current;
      redactedPaths.push([...baseSegments, ...relSegments].join('.'));
      return placeholder;
    }
    if (typeof current === 'number') {
      return Number.isFinite(current) ? current : null;
    }
    if (typeof current === 'bigint') return current.toString();
    if (current instanceof Date) {
      return Number.isNaN(current.getTime()) ? null : current.toISOString();
    }
    if (typeof current !== 'object') {
      return typeof current === 'symbol' ? current.toString() : null;
    }
    if (ancestors.has(current)) return '[circular]';

    ancestors.add(current);
    try {
      if (Array.isArray(current)) {
        const pairs = credentialPairs(current);
        return current.map((item: unknown, idx) => {
          const nextRel = [...relSegments, String(idx)];
          const full = [...baseSegments, ...nextRel];
          if (pairs.has(idx)) {
            redactedPaths.push(full.join('.'));
            const [key, entry] = item as readonly [string, unknown];
            return [key, redactEntry(entry)];
          }
          if (isNestedPathDeclaredSensitive(full, nextRel, compiled)) {
            redactedPaths.push(full.join('.'));
            return redactEntry(item);
          }
          return walk(item, nextRel, depth + 1);
        });
      }

      const out: Record<string, ToolJsonValue> = {};
      for (const [key, entry] of Object.entries(
        current as Record<string, unknown>,
      )) {
        if (PROTOTYPE_POLLUTION_KEYS.has(key)) continue;
        if (entry === undefined) continue;
        const nextRel = [...relSegments, key];
        const full = [...baseSegments, ...nextRel];
        if (
          isSensitiveSegmentName(key) ||
          holdsNamedCredential(current as Record<string, unknown>, key) ||
          isNestedPathDeclaredSensitive(full, nextRel, compiled)
        ) {
          redactedPaths.push(full.join('.'));
          out[key] = redactEntry(entry);
          continue;
        }
        out[key] = walk(entry, nextRel, depth + 1);
      }
      return out;
    } finally {
      ancestors.delete(current);
    }
  };

  return walk(value, [], 0);
}

/**
 * Recursively converts a value into `ToolJsonValue` while redacting keys
 * matching sensitive naming heuristics or optional `sensitivePaths`. Guards
 * against circular references, excessive depth, and prototype-pollution keys.
 */
export function redactSensitiveValues(
  value: unknown,
  options?: RedactSensitiveValuesOptions,
): ToolJsonValue {
  const compiled: CompiledSensitivePaths = {
    formPatterns: compilePatterns(options?.sensitivePaths),
    fieldPatterns: [],
  };
  const placeholder =
    options?.placeholder !== undefined ? options.placeholder : REDACTED_VALUE;
  return redactValueTree(value, [], compiled, placeholder, []);
}

/**
 * Recursively redacts sensitive keys and explicitly confidential dotted paths
 * from a JSON tool value (object members, named-credential entries, list pairs,
 * and JSON-in-string credentials). Guards against circular references and
 * excessive nesting depth (`MAX_REDACT_DEPTH`).
 */
export function redactToolValue(
  value: ToolJsonValue,
  confidentialPaths?: ReadonlySet<string>,
  currentPath = '',
): ToolJsonValue {
  const ancestors = new Set<object>();

  const walk = (
    current: ToolJsonValue,
    path: string,
    depth: number,
  ): ToolJsonValue => {
    if (depth > MAX_REDACT_DEPTH) return '[depth_limit]';
    if (typeof current === 'string') {
      return holdsCredentialJson(current) ? REDACTED_VALUE : current;
    }
    if (current === null || typeof current !== 'object') {
      return current;
    }
    if (ancestors.has(current)) return '[circular]';

    ancestors.add(current);
    try {
      if (Array.isArray(current)) {
        const withheld = credentialPairs(current);
        return current.map((item: ToolJsonValue, at: number) =>
          withheld.has(at)
            ? [(item as readonly ToolJsonValue[])[0], REDACTED_VALUE]
            : walk(item, path, depth + 1),
        );
      }
      const obj = current as ToolJsonObject;
      const result: Record<string, ToolJsonValue> = {};
      for (const [key, entry] of Object.entries(obj)) {
        const childPath = path === '' ? key : `${path}.${key}`;
        if (
          entry !== null &&
          (isSensitiveKey(key) ||
            holdsNamedCredential(obj, key) ||
            confidentialPaths?.has(childPath) === true)
        ) {
          setOwnKey(result, key, REDACTED_VALUE);
        } else {
          setOwnKey(result, key, walk(entry, childPath, depth + 1));
        }
      }
      return result;
    } finally {
      ancestors.delete(current);
    }
  };

  return walk(value, currentPath, 0);
}
