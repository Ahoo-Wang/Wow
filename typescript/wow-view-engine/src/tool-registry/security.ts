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

import type { ToolJsonValue } from '@ahoo-wang/wow-client/dsl';

/** Maximum recursion depth permitted during sensitive value redaction. */
export const MAX_REDACT_DEPTH = 24;

const PROTOTYPE_POLLUTION_KEYS = new Set([
  '__proto__',
  'constructor',
  'prototype',
]);

const SENSITIVE_WORDS = new Set([
  'password',
  'passwords',
  'passwd',
  'pwd',
  'passphrase',
  'passcode',
  'secret',
  'secrets',
  'secretvalue',
  'accesssecret',
  'clientsecret',
  'apikey',
  'privatekey',
  'token',
  'tokens',
  'accesstoken',
  'refreshtoken',
  'credential',
  'credentials',
  'authorization',
]);

const SENSITIVE_WORD_PAIRS = new Set(['api:key', 'private:key']);

/** Placeholder returned in place of redacted sensitive cell values. */
export const REDACTED_VALUE = '[REDACTED]';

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

function splitIdentifierWords(segment: string): string[] {
  return segment
    .replace(/([a-z])([A-Z0-9])/g, '$1 $2')
    .replace(/([0-9])([a-zA-Z])/g, '$1 $2')
    .replace(/([A-Z]+)([A-Z][a-z])/g, '$1 $2')
    .toLowerCase()
    .split(/[^a-z0-9]+/)
    .filter(Boolean);
}

/** Returns `true` when one normalized path segment matches secret/credential naming heuristics. */
export function isSensitiveSegmentName(segment: string): boolean {
  const words = splitIdentifierWords(segment);
  for (let i = 0; i < words.length; i += 1) {
    const word = words[i];
    if (SENSITIVE_WORDS.has(word)) return true;
    if (
      i + 1 < words.length &&
      SENSITIVE_WORD_PAIRS.has(`${word}:${words[i + 1]}`)
    ) {
      return true;
    }
  }
  return false;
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
 * Internal recursive value tree redactor shared by `redactSensitiveValues` and `redactFormValue`.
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
    if (typeof current === 'boolean' || typeof current === 'string') {
      return current;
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
        return current.map((item, idx) => {
          const nextRel = [...relSegments, String(idx)];
          const full = [...baseSegments, ...nextRel];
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

const FNV1A_OFFSET_BASIS = 0x811c9dc5;
const FNV1A_PRIME = 0x01000193;

/**
 * Sets `key` on `target` as an ordinary own property, `__proto__` too: an
 * assignment would set the object's prototype instead and drop the entry.
 */
export function setOwnKey(
  target: Record<string, unknown>,
  key: string,
  value: unknown,
): void {
  Object.defineProperty(target, key, {
    value,
    enumerable: true,
    writable: true,
    configurable: true,
  });
}

function canonicalize(value: unknown, ancestors: Set<object>): unknown {
  if (typeof value === 'bigint') return value.toString();
  if (value === null || typeof value !== 'object') return value;
  if (value instanceof Date) {
    return Number.isNaN(value.getTime()) ? null : value.toISOString();
  }
  if (ancestors.has(value)) return '[circular]';
  ancestors.add(value);
  try {
    if (Array.isArray(value)) {
      return value.map(item => canonicalize(item, ancestors));
    }
    const record = value as Record<string, unknown>;
    const out: Record<string, unknown> = {};
    for (const key of Object.keys(record).sort()) {
      const entry = record[key];
      if (entry !== undefined)
        setOwnKey(out, key, canonicalize(entry, ancestors));
    }
    return out;
  } finally {
    ancestors.delete(value);
  }
}

/** Produces a deterministic key-order-independent JSON fingerprint string. */
export function stableFingerprint(value: unknown): string {
  return JSON.stringify(canonicalize(value, new Set()));
}

/**
 * Computes a compact, deterministic FNV-1a fingerprint from the canonical
 * key-order-independent JSON representation of `value`.
 */
export function computeStableFingerprint(value: unknown): string {
  const canonical = stableFingerprint(value) ?? '';
  let hash = FNV1A_OFFSET_BASIS;
  for (let i = 0; i < canonical.length; i += 1) {
    hash ^= canonical.charCodeAt(i);
    hash = Math.imul(hash, FNV1A_PRIME);
  }
  return (hash >>> 0).toString(16).padStart(8, '0');
}
