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

import type { ToolJsonObject, ToolJsonValue } from '@ahoo-wang/wow-client/dsl';
import type { FieldDefinition } from '../model/index.js';
import type { FormFieldDescriptor } from './types.js';
import { toToolJson } from './text.js';

const MAX_REDACT_DEPTH = 24;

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

const CONFIDENTIAL_LEVELS = new Set([
  'confidential',
  'secret',
  'restricted',
  'pii',
]);

/** Placeholder returned in place of redacted sensitive cell values. */
export const REDACTED_VALUE = '[REDACTED]';

interface CompiledSensitivePaths {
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

/** Result of recursively redacting a form field value for `form_inspect`. */
export interface RedactFormValueResult {
  readonly value: ToolJsonValue;
  readonly redacted: boolean;
  readonly redactedPaths: readonly string[];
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

function isSensitiveSegmentName(segment: string): boolean {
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

function compilePatterns(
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

function matchesPatternSegments(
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

function isNestedPathDeclaredSensitive(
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

/** Returns `true` when a field name or path matches common secret/credential naming heuristics. */
export function isSensitiveKeyName(name: string): boolean {
  return isSensitiveFieldName(name);
}

/**
 * Returns `true` when a `FieldDefinition` carries confidential sensitivity
 * metadata (`FieldDefinition.sensitivity`) or matches sensitive name heuristics.
 */
export function isSensitiveFieldDefinition(
  field: Pick<FieldDefinition, 'name' | 'sensitivity'> | undefined,
  fallbackName?: string,
): boolean {
  const level = field?.sensitivity?.level?.toLowerCase();
  if (level !== undefined && CONFIDENTIAL_LEVELS.has(level)) return true;
  if (field?.sensitivity?.mask !== undefined && field.sensitivity.mask !== '')
    return true;
  const name = field?.name ?? fallbackName ?? '';
  return name !== '' && isSensitiveKeyName(name);
}

/**
 * Returns `true` when a form field must be redacted during inspection and
 * blocked from prefill/submission. Checks explicit `field.sensitive === true`
 * first, before `type`/`widget` checks and regex field-name heuristics.
 */
export function isSensitiveFormField(
  field: Pick<FormFieldDescriptor, 'path' | 'type' | 'widget' | 'sensitive'>,
): boolean {
  if (field.sensitive === true) return true;
  if (field.type === 'secret' || field.widget === 'password') return true;
  return isSensitiveKeyName(field.path);
}

/**
 * Returns `true` when a top-level form field path matches any declared
 * form-level `sensitivePaths` pattern.
 */
export function isFormPathDeclaredSensitive(
  path: string,
  formSensitivePaths?: readonly string[],
): boolean {
  const patterns = compilePatterns(formSensitivePaths);
  if (patterns.length === 0) return false;
  const segments = splitPathSegments(path);
  return patterns.some(pattern => matchesPatternSegments(segments, pattern));
}

function redactValueTree(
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

/**
 * Recursively converts a form field's raw value into `ToolJsonValue` while
 * redacting any nested value matching declared `sensitivePaths` or well-known
 * sensitive key names to `null`. Guards against circular references, excessive
 * depth, and prototype-pollution keys.
 */
export function redactFormValue(
  field: Pick<FormFieldDescriptor, 'path' | 'sensitivePaths'>,
  value: unknown,
  formSensitivePaths?: readonly string[],
): RedactFormValueResult {
  const baseSegments = splitPathSegments(field.path);
  const compiled: CompiledSensitivePaths = {
    formPatterns: compilePatterns(formSensitivePaths),
    fieldPatterns: compilePatterns(field.sensitivePaths),
  };
  const redactedPaths: string[] = [];
  const redactedValue = redactValueTree(
    value,
    baseSegments,
    compiled,
    null,
    redactedPaths,
  );
  return {
    value: redactedValue,
    redacted: redactedPaths.length > 0,
    redactedPaths,
  };
}

/**
 * Recursively scans a `form_prefill` payload for nested keys or paths matching
 * declared `sensitivePaths` or well-known sensitive key patterns. Fails closed
 * if nesting exceeds the maximum depth.
 */
export function findSensitiveNestedPaths(
  field: Pick<FormFieldDescriptor, 'path' | 'sensitivePaths'>,
  value: unknown,
  formSensitivePaths?: readonly string[],
  initialRelSegments: readonly string[] = [],
): readonly string[] {
  if (value === null || typeof value !== 'object') return [];
  const baseSegments = splitPathSegments(field.path);
  const compiled: CompiledSensitivePaths = {
    formPatterns: compilePatterns(formSensitivePaths),
    fieldPatterns: compilePatterns(field.sensitivePaths),
  };
  const matches: string[] = [];
  const ancestors = new Set<object>();

  const walk = (
    current: unknown,
    relSegments: readonly string[],
    depth: number,
  ): void => {
    if (current === null || typeof current !== 'object') return;
    if (depth > MAX_REDACT_DEPTH) {
      matches.push([...baseSegments, ...relSegments].join('.'));
      return;
    }
    if (ancestors.has(current)) return;

    ancestors.add(current);
    try {
      if (Array.isArray(current)) {
        for (let idx = 0; idx < current.length; idx += 1) {
          const nextRel = [...relSegments, String(idx)];
          const full = [...baseSegments, ...nextRel];
          if (isNestedPathDeclaredSensitive(full, nextRel, compiled)) {
            matches.push(full.join('.'));
            continue;
          }
          walk(current[idx], nextRel, depth + 1);
        }
        return;
      }

      for (const [key, entry] of Object.entries(
        current as Record<string, unknown>,
      )) {
        const nextRel = [...relSegments, key];
        const full = [...baseSegments, ...nextRel];
        if (
          isSensitiveSegmentName(key) ||
          isNestedPathDeclaredSensitive(full, nextRel, compiled)
        ) {
          matches.push(full.join('.'));
          continue;
        }
        walk(entry, nextRel, depth + 1);
      }
    } finally {
      ancestors.delete(current);
    }
  };

  walk(value, initialRelSegments, 0);
  return matches;
}

/**
 * Returns `true` when an undeclared dot/bracket path in a `form_prefill` patch
 * targets a declared `sensitivePaths` entry, a nested sensitive key under an
 * existing form field, or carries a nested sensitive payload under that field.
 */
export function isSensitivePrefillPathTarget(
  path: string,
  fields: readonly Pick<
    FormFieldDescriptor,
    'path' | 'type' | 'widget' | 'sensitive' | 'sensitivePaths'
  >[],
  value: unknown,
  formSensitivePaths?: readonly string[],
): boolean {
  const pathSegments = splitPathSegments(path);
  if (pathSegments.length === 0) return false;
  if (isFormPathDeclaredSensitive(path, formSensitivePaths)) return true;

  for (const field of fields) {
    const fieldSegments = splitPathSegments(field.path);
    if (
      fieldSegments.length === 0 ||
      pathSegments.length <= fieldSegments.length
    ) {
      continue;
    }
    const isDescendant = fieldSegments.every(
      (seg, idx) => pathSegments[idx] === seg,
    );
    if (!isDescendant) continue;
    if (
      isSensitiveFormField(field) ||
      isFormPathDeclaredSensitive(field.path, formSensitivePaths)
    ) {
      return true;
    }
    const relSegments = pathSegments.slice(fieldSegments.length);
    if (relSegments.some(isSensitiveSegmentName)) return true;
    const fieldPatterns = compilePatterns(field.sensitivePaths);
    if (
      fieldPatterns.some(
        pattern =>
          matchesPatternSegments(relSegments, pattern) ||
          matchesPatternSegments(pathSegments, pattern),
      )
    ) {
      return true;
    }
    if (
      findSensitiveNestedPaths(field, value, formSensitivePaths, relSegments)
        .length > 0
    ) {
      return true;
    }
  }
  return false;
}

/** Returns `true` when a raw form value represents a non-empty value (`0` and `false` count as values). */
export function hasFormValue(value: unknown): boolean {
  if (value === undefined || value === null) return false;
  if (typeof value === 'string') return value.trim().length > 0;
  if (Array.isArray(value)) return value.length > 0;
  return true;
}

/** Redacts sensitive cells from a projected row object according to `FieldDefinition.sensitivity` and heuristics. */
export function redactRecordCells(
  cells: Readonly<Record<string, unknown>>,
  fieldsByName: ReadonlyMap<string, FieldDefinition>,
): ToolJsonObject {
  const out: Record<string, ToolJsonValue> = {};
  for (const [name, raw] of Object.entries(cells)) {
    const field = fieldsByName.get(name);
    if (isSensitiveFieldDefinition(field, name)) {
      out[name] =
        raw === undefined || raw === null || raw === '' ? null : REDACTED_VALUE;
    } else {
      out[name] = toToolJson(raw);
    }
  }
  return out;
}

/** Redacts sensitive entries in a nested record or detail object. */
export function redactObjectFields(
  record: Readonly<Record<string, unknown>>,
  fieldsByName: ReadonlyMap<string, FieldDefinition>,
  prefix = '',
): ToolJsonObject {
  const out: Record<string, ToolJsonValue> = {};
  for (const [key, raw] of Object.entries(record)) {
    const fullPath = prefix === '' ? key : `${prefix}.${key}`;
    const field = fieldsByName.get(fullPath) ?? fieldsByName.get(key);
    if (isSensitiveFieldDefinition(field, fullPath)) {
      out[key] =
        raw === undefined || raw === null || raw === '' ? null : REDACTED_VALUE;
      continue;
    }
    if (raw !== null && typeof raw === 'object' && !Array.isArray(raw)) {
      out[key] = redactObjectFields(
        raw as Readonly<Record<string, unknown>>,
        fieldsByName,
        fullPath,
      );
    } else {
      out[key] = toToolJson(raw);
    }
  }
  return out;
}
