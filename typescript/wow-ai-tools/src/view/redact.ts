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

import type { ToolJsonObject, ToolJsonValue } from '../core/contract.js';
import { isWithheldField } from '@ahoo-wang/wow-view-engine/spi';
import type { FieldDefinition } from '@ahoo-wang/wow-view-engine';
import {
  MAX_REDACT_DEPTH,
  REDACTED_VALUE,
  compilePatterns,
  isNestedPathDeclaredSensitive,
  isSensitiveFieldName,
  credentialPairs,
  holdsCredentialJson,
  holdsNamedCredential,
  isSensitiveSegmentName,
  matchesPatternSegments,
  redactValueTree,
  splitPathSegments,
  type CompiledSensitivePaths,
} from '../core/redact.js';
import { setOwnKey } from '../core/ownKeys.js';
import type { FormFieldDescriptor } from './types.js';
import { toToolJson } from './text.js';

export {
  REDACTED_VALUE,
  isSensitiveFieldName,
  redactSensitiveValues,
  splitPathSegments,
  type RedactSensitiveValuesOptions,
} from '../core/redact.js';

/** Result of recursively redacting a form field value for `form_inspect`. */
export interface RedactFormValueResult {
  readonly value: ToolJsonValue;
  readonly redacted: boolean;
  readonly redactedPaths: readonly string[];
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
  if (isWithheldField(field)) return true;
  const name = field?.name ?? fallbackName ?? '';
  return name !== '' && isSensitiveKeyName(name);
}

/**
 * Returns `true` when a form field must be redacted during inspection and
 * blocked from prefill/submission. Checks explicit `field.sensitive === true`
 * first, before `type`/`widget` checks and the field-name heuristics. A
 * yes-or-no is no secret whatever it is called (`isConfidential`).
 */
export function isSensitiveFormField(
  field: Pick<FormFieldDescriptor, 'path' | 'type' | 'widget' | 'sensitive'>,
): boolean {
  if (field.sensitive === true) return true;
  if (field.type === 'secret' || field.widget === 'password') return true;
  return field.type !== 'boolean' && isSensitiveKeyName(field.path);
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
 * declared `sensitivePaths` or well-known sensitive key patterns, and for a
 * credential named beside its value, in a pair or in JSON text: whatever
 * `redactFormValue` hides from the user who approves the form is written by no
 * tool. Fails closed if nesting exceeds the maximum depth.
 */
export function findSensitiveNestedPaths(
  field: Pick<FormFieldDescriptor, 'path' | 'sensitivePaths'>,
  value: unknown,
  formSensitivePaths?: readonly string[],
  initialRelSegments: readonly string[] = [],
): readonly string[] {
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
    if (typeof current === 'string' && holdsCredentialJson(current))
      matches.push([...baseSegments, ...relSegments].join('.'));
    if (current === null || typeof current !== 'object') return;
    if (depth > MAX_REDACT_DEPTH) {
      matches.push([...baseSegments, ...relSegments].join('.'));
      return;
    }
    if (ancestors.has(current)) return;

    ancestors.add(current);
    try {
      if (Array.isArray(current)) {
        const pairs = credentialPairs(current);
        for (let idx = 0; idx < current.length; idx += 1) {
          const nextRel = [...relSegments, String(idx)];
          const full = [...baseSegments, ...nextRel];
          if (
            pairs.has(idx) ||
            isNestedPathDeclaredSensitive(full, nextRel, compiled)
          ) {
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
          holdsNamedCredential(current as Record<string, unknown>, key) ||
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

/**
 * Every field of a definition by its qualified path, element fields too
 * (`items.cost` under `items`), as the record redactor reads them.
 */
export function qualifiedFields(
  fields: readonly FieldDefinition[],
  prefix = '',
  out: Map<string, FieldDefinition> = new Map(),
): Map<string, FieldDefinition> {
  for (const field of fields) {
    const path = prefix === '' ? field.name : `${prefix}.${field.name}`;
    if (!out.has(path)) out.set(path, field);
    if (field.elements) qualifiedFields(field.elements, path, out);
  }
  return out;
}

/** A sensitive value as shown: masked, or `null` where there is none. */
export function maskedOrNull(raw: unknown): ToolJsonValue {
  return raw === undefined || raw === null || raw === ''
    ? null
    : REDACTED_VALUE;
}

/** Either a field-definition lookup map or a canonical withholding predicate. */
export type RedactMatcher =
  ReadonlyMap<string, FieldDefinition> | ((path: string) => boolean);

function matchesWithheld(
  path: string,
  key: string,
  matcher: RedactMatcher,
): boolean {
  if (typeof matcher === 'function') return matcher(path);
  const field = matcher.get(path) ?? matcher.get(key);
  return isSensitiveFieldDefinition(field, path);
}

/**
 * `raw` at `path` as a tool may show it: a value at a withheld field (by
 * `FieldDefinition.sensitivity`, access `maskedColumns`/`joinMasks`, path, or
 * a secret-like name) masked; an object walked key by key and an array element
 * by element, an element read at its array's path; an own `__proto__` key kept
 * as an ordinary key.
 */
function redactAt(
  raw: unknown,
  path: string,
  key: string,
  matcher: RedactMatcher,
  depth: number,
): ToolJsonValue {
  if (matchesWithheld(path, key, matcher)) return maskedOrNull(raw);
  if (Array.isArray(raw)) {
    return redactList(raw, path, matcher, depth);
  }
  return redactInside(raw, path, matcher, depth + 1);
}

/** A list's items, each at the list's path; a map's pairs by their own key. */
function redactList(
  list: readonly unknown[],
  path: string,
  matcher: RedactMatcher,
  depth: number,
): ToolJsonValue {
  const pairs = credentialPairs(list);
  return list.map((item, at) =>
    pairs.has(at)
      ? [(item as readonly [string, unknown])[0], REDACTED_VALUE]
      : redactInside(item, path, matcher, depth + 1),
  );
}

function redactInside(
  raw: unknown,
  path: string,
  matcher: RedactMatcher,
  depth: number,
): ToolJsonValue {
  const nested =
    Array.isArray(raw) ||
    (raw !== null && typeof raw === 'object' && !(raw instanceof Date));
  // The bound is on going deeper: a leaf at it keeps its value.
  if (nested && depth > MAX_REDACT_DEPTH) return '[depth_limit]';
  if (Array.isArray(raw)) {
    return redactList(raw, path, matcher, depth);
  }
  if (typeof raw === 'string' && holdsCredentialJson(raw))
    return REDACTED_VALUE;
  if (raw !== null && typeof raw === 'object' && !(raw instanceof Date)) {
    const out: Record<string, ToolJsonValue> = {};
    for (const [key, entry] of Object.entries(raw)) {
      const full = path === '' ? key : `${path}.${key}`;
      setOwnKey(
        out,
        key,
        holdsNamedCredential(raw as Record<string, unknown>, key)
          ? maskedOrNull(entry)
          : redactAt(entry, full, key, matcher, depth),
      );
    }
    return out;
  }
  return toToolJson(raw);
}

/** Redacts withheld cells from a projected row object according to a canonical withholding predicate or field map, inside nested values and arrays too. */
export function redactRecordCells(
  cells: Readonly<Record<string, unknown>>,
  matcher: RedactMatcher,
): ToolJsonObject {
  return redactObjectFields(cells, matcher);
}

/** Redacts withheld entries in a nested record or detail object, inside arrays too. */
export function redactObjectFields(
  record: Readonly<Record<string, unknown>>,
  matcher: RedactMatcher,
  prefix = '',
): ToolJsonObject {
  return redactInside(record, prefix, matcher, 0) as ToolJsonObject;
}
