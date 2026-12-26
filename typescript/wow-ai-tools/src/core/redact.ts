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

import type { ToolJsonValue } from './contract.js';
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

/**
 * Replacement marker written in place of redacted sensitive values.
 * @experimental
 */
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

/**
 * Options for {@link redactSensitiveValues}.
 * @experimental
 */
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

/**
 * Returns `true` when a field name or path matches sensitive secret or credential naming heuristics.
 * @experimental
 */
export function isSensitiveFieldName(name: string): boolean {
  return splitPathSegments(name).some(isSensitiveSegmentName);
}

/** Policy controlling how {@link walkRedacted} normalizes and masks one value tree. */
export interface RedactWalkOptions {
  readonly keepLeafAtDepthLimit?: boolean;
  readonly trackCycles?: boolean;
  readonly stripPrototypeKeys?: boolean;
  readonly omitUndefinedKeys?: boolean;
  readonly indexArrayPaths?: boolean;
  readonly placeholder: ToolJsonValue;
  readonly maskValue: (entry: unknown) => ToolJsonValue;
  readonly maskPairValue?: (entry: unknown) => ToolJsonValue;
  readonly onRedactPath?: (segments: readonly string[]) => void;
  readonly isKeySensitive: (
    obj: Readonly<Record<string, unknown>>,
    key: string,
    entry: unknown,
    fullSegments: readonly string[],
    relSegments: readonly string[],
  ) => boolean;
  readonly isItemSensitive?: (
    fullSegments: readonly string[],
    relSegments: readonly string[],
  ) => boolean;
}

function coerceLeaf(value: unknown): ToolJsonValue {
  if (value === null || value === undefined) return null;
  if (typeof value === 'boolean' || typeof value === 'string') return value;
  if (typeof value === 'number') return Number.isFinite(value) ? value : null;
  if (typeof value === 'bigint') return value.toString();
  if (value instanceof Date)
    return Number.isNaN(value.getTime()) ? null : value.toISOString();
  return typeof value === 'symbol' ? value.toString() : null;
}

/** Single recursive masking walk under `redactValueTree`, `redactToolValue`, and `redactObjectFields`. */
export function walkRedacted(
  value: unknown,
  baseSegments: readonly string[],
  options: RedactWalkOptions,
): ToolJsonValue {
  const ancestors = options.trackCycles ? new Set<object>() : undefined;
  const maskPair = options.maskPairValue ?? (() => REDACTED_VALUE);

  const walk = (
    current: unknown,
    rel: readonly string[],
    depth: number,
  ): ToolJsonValue => {
    const container =
      Array.isArray(current) ||
      (current !== null &&
        typeof current === 'object' &&
        !(current instanceof Date));
    if (
      depth > MAX_REDACT_DEPTH &&
      (!options.keepLeafAtDepthLimit || container)
    )
      return '[depth_limit]';
    if (typeof current === 'string') {
      if (!holdsCredentialJson(current)) return current;
      options.onRedactPath?.([...baseSegments, ...rel]);
      return options.placeholder;
    }
    if (!container) return coerceLeaf(current);
    if (ancestors?.has(current as object)) return '[circular]';
    ancestors?.add(current as object);
    try {
      if (Array.isArray(current)) {
        const pairs = credentialPairs(current);
        return current.map((item: unknown, idx: number) => {
          const nextRel = options.indexArrayPaths ? [...rel, String(idx)] : rel;
          const full = baseSegments.length
            ? [...baseSegments, ...nextRel]
            : nextRel;
          if (pairs.has(idx)) {
            options.onRedactPath?.(full);
            const [key, entry] = item as readonly [string, unknown];
            return [key, maskPair(entry)];
          }
          if (options.isItemSensitive?.(full, nextRel)) {
            options.onRedactPath?.(full);
            return options.maskValue(item);
          }
          return walk(item, nextRel, depth + 1);
        });
      }
      const obj = current as Record<string, unknown>;
      const out: Record<string, ToolJsonValue> = {};
      for (const [key, entry] of Object.entries(obj)) {
        if (options.stripPrototypeKeys && PROTOTYPE_POLLUTION_KEYS.has(key))
          continue;
        if (options.omitUndefinedKeys && entry === undefined) continue;
        const nextRel = [...rel, key];
        const full = baseSegments.length
          ? [...baseSegments, ...nextRel]
          : nextRel;
        if (options.isKeySensitive(obj, key, entry, full, nextRel)) {
          options.onRedactPath?.(full);
          setOwnKey(out, key, options.maskValue(entry));
        } else {
          setOwnKey(out, key, walk(entry, nextRel, depth + 1));
        }
      }
      return out;
    } finally {
      ancestors?.delete(current as object);
    }
  };

  return walk(value, [], 0);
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
  const redactEntry = (entry: unknown): ToolJsonValue =>
    entry === null || entry === '' ? null : placeholder;
  return walkRedacted(value, baseSegments, {
    trackCycles: true,
    stripPrototypeKeys: true,
    omitUndefinedKeys: true,
    indexArrayPaths: true,
    placeholder,
    maskValue: redactEntry,
    maskPairValue: redactEntry,
    onRedactPath: segments => redactedPaths.push(segments.join('.')),
    isKeySensitive: (obj, key, _entry, full, rel) =>
      isSensitiveSegmentName(key) ||
      holdsNamedCredential(obj, key) ||
      isNestedPathDeclaredSensitive(full, rel, compiled),
    isItemSensitive: (full, rel) =>
      isNestedPathDeclaredSensitive(full, rel, compiled),
  });
}

/**
 * Recursively converts a value into `ToolJsonValue` while redacting keys
 * matching sensitive naming heuristics or optional `sensitivePaths`. Guards
 * against circular references, excessive depth, and prototype-pollution keys.
 * @experimental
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

/** Matcher identifying confidential dotted paths during {@link redactToolValue}. */
export type ConfidentialPathMatcher =
  ReadonlySet<string> | ((path: string) => boolean);

/**
 * Recursively redacts sensitive keys and explicitly confidential dotted paths
 * from a JSON tool value (object members, named-credential entries, list pairs,
 * and JSON-in-string credentials). Guards against circular references and
 * excessive nesting depth (`MAX_REDACT_DEPTH`).
 */
export function redactToolValue(
  value: ToolJsonValue,
  confidentialPaths?: ConfidentialPathMatcher,
  currentPath = '',
): ToolJsonValue {
  const isConfidential =
    typeof confidentialPaths === 'function'
      ? confidentialPaths
      : confidentialPaths
        ? (path: string) => confidentialPaths.has(path)
        : undefined;
  return walkRedacted(value, currentPath === '' ? [] : [currentPath], {
    trackCycles: true,
    placeholder: REDACTED_VALUE,
    maskValue: () => REDACTED_VALUE,
    isKeySensitive: (obj, key, entry, full) =>
      entry !== null &&
      (isSensitiveKey(key) ||
        holdsNamedCredential(obj, key) ||
        isConfidential?.(full.join('.')) === true),
  });
}
