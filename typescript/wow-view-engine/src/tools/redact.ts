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

const SENSITIVE_NAME_PATTERN =
  /(?:^|[._-])(password|passwd|pwd|secret|secretvalue|apikey|api_key|accesssecret|access_secret|privatekey|private_key|clientsecret|client_secret|token|accesstoken|refreshtoken|credential)(?:$|[._-])/i;

const CONFIDENTIAL_LEVELS = new Set([
  'confidential',
  'secret',
  'restricted',
  'pii',
]);

/** Placeholder returned in place of redacted sensitive cell values. */
export const REDACTED_VALUE = '[REDACTED]';

/** Returns `true` when a field name or path matches common secret/credential naming heuristics. */
export function isSensitiveKeyName(name: string): boolean {
  if (SENSITIVE_NAME_PATTERN.test(name)) return true;
  const segments = name.split('.');
  return segments.some(segment =>
    /^(?:.*(?:password|secret|apikey|token|privatekey).*)$/i.test(segment),
  );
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
