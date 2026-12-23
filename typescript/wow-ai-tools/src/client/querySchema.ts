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

import type { StateReadOptions } from '@ahoo-wang/wow-client';
import type { TotalMode } from '@ahoo-wang/wow-client/dsl';
import type { ToolJsonObject, ToolSchemaObject } from '../core/contract.js';
import { isPlainObject } from './descriptorValidation.js';
import { readOptions } from './readOptions.js';
import type { WowQueryMode } from './types.js';

export const DEFAULT_PAGE_SIZE = 20;
export const DEFAULT_MAX_PAGE_SIZE = 100;
export const DEFAULT_MAX_TRACE_COMMITS = 50;

export const VALID_MODES: ReadonlySet<string> = new Set<WowQueryMode>([
  'single',
  'list',
  'paged',
  'count',
  'cursor',
  'state',
  'own_state',
  'trace',
  'events',
]);

export const VALID_TOTAL_MODES: ReadonlySet<string> = new Set<TotalMode>([
  'exact',
  'bounded',
  'none',
]);

export const WOW_QUERY_PARAMETERS: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['target', 'mode'],
  properties: {
    service: {
      type: 'string',
      description: 'Optional logical service name in a multi-service setup.',
    },
    target: {
      type: 'object',
      additionalProperties: false,
      required: ['kind', 'context', 'name'],
      properties: {
        kind: { type: 'string', enum: ['snapshot', 'events', 'dataset'] },
        context: { type: 'string' },
        name: { type: 'string' },
      },
      description: 'Target snapshot, event stream, or dataset model.',
    },
    mode: {
      type: 'string',
      enum: [
        'single',
        'list',
        'paged',
        'count',
        'cursor',
        'state',
        'own_state',
        'trace',
        'events',
      ],
      description:
        'Query operation: single/list/paged/count/cursor/events run model queries; state/own_state/trace read aggregate state and commit history.',
    },
    aggregateId: {
      type: 'string',
      description:
        'Target aggregate ID required for mode="state" or mode="trace".',
    },
    includeState: {
      type: 'boolean',
      description:
        'For mode="trace": whether to embed each commit\'s full state snapshot (defaults to false for concise commit timelines; set true when per-commit state snapshots are needed).',
    },
    stateOptions: {
      type: 'object',
      additionalProperties: false,
      properties: {
        version: { type: 'integer', minimum: 1 },
        at: { type: 'string' },
        minVersion: { type: 'integer', minimum: 1 },
        fromVersion: { type: 'integer', minimum: 1 },
        toVersion: { type: 'integer', minimum: 1 },
        limit: { type: 'integer', minimum: 1, maximum: 100 },
        includeState: {
          type: 'boolean',
          description:
            'Alias of top-level includeState for mode="trace" (defaults to false).',
        },
      },
      description: 'Optional state read or trace bounds.',
    },
    filter: {
      type: 'object',
      description:
        'Optional Wow V10 FilterExpression with lowercase kebab-case "op", e.g. { "op": "and", "operands": [{ "op": "eq", "field": "state.status", "value": "PAID" }, { "op": "in", "field": "state.region", "values": ["CN", "US"] }, { "op": "between", "field": "state.amount", "lowerBound": 100, "upperBound": 500 }] } (uses "operands", not "children"; "in"/"not-in" use "values" array; "between" uses "lowerBound" and "upperBound", not "value"; "before-today" requires "time": "00:00", or use "before-now").',
    },
    sort: {
      type: 'array',
      maxItems: 8,
      items: {
        type: 'object',
        additionalProperties: false,
        required: ['field', 'direction'],
        properties: {
          field: { type: 'string' },
          direction: { type: 'string', enum: ['asc', 'desc'] },
        },
      },
    },
    projection: {
      type: 'object',
      additionalProperties: false,
      properties: {
        include: { type: 'array', maxItems: 50, items: { type: 'string' } },
        exclude: { type: 'array', maxItems: 50, items: { type: 'string' } },
      },
    },
    pagination: {
      type: 'object',
      additionalProperties: false,
      properties: {
        index: { type: 'integer', minimum: 1 },
        size: { type: 'integer', minimum: 1, maximum: 100 },
        cursor: { type: ['string', 'null'] },
        totalMode: { type: 'string', enum: ['exact', 'bounded', 'none'] },
      },
    },
    deletion: {
      type: 'string',
      enum: ['active', 'deleted', 'all'],
      description:
        'Optional V10 lowercase DeletionState automatically folded into filter.deletion(...).',
    },
  },
};

const VALID_STATE_OPTION_KEYS: ReadonlySet<string> = new Set([
  'version',
  'at',
  'minVersion',
  'fromVersion',
  'toVersion',
  'limit',
  'includeState',
]);

const VALID_PAGINATION_KEYS: ReadonlySet<string> = new Set([
  'index',
  'size',
  'cursor',
  'totalMode',
]);

const STATE_OPTIONS_HINT =
  'stateOptions keys: version, at, minVersion, fromVersion, toVersion, limit (integers >= 1), includeState (boolean).';
const PAGINATION_HINT =
  'pagination keys: index (1-based >= 1), size (>= 1), cursor (string|null), totalMode ("exact"|"bounded"|"none").';

function isPositiveInt(value: unknown): value is number {
  return typeof value === 'number' && Number.isInteger(value) && value >= 1;
}

export function validateStateOptionsInput(
  raw: unknown,
):
  | { readonly ok: true; readonly options: ToolJsonObject | undefined }
  | { readonly ok: false; readonly message: string; readonly hint: string } {
  if (raw === undefined) return { ok: true, options: undefined };
  if (!isPlainObject(raw)) {
    return {
      ok: false,
      message: '"stateOptions" must be a JSON object.',
      hint: STATE_OPTIONS_HINT,
    };
  }
  const unknown = Object.keys(raw).filter(k => !VALID_STATE_OPTION_KEYS.has(k));
  if (unknown.length > 0) {
    return {
      ok: false,
      message: `Unsupported stateOptions property "${unknown.join('", "')}".`,
      hint: STATE_OPTIONS_HINT,
    };
  }
  for (const key of [
    'version',
    'minVersion',
    'fromVersion',
    'toVersion',
    'limit',
  ] as const) {
    if (raw[key] !== undefined && !isPositiveInt(raw[key])) {
      return {
        ok: false,
        message: `stateOptions.${key} must be an integer >= 1.`,
        hint: STATE_OPTIONS_HINT,
      };
    }
  }
  if (
    raw.at !== undefined &&
    (typeof raw.at !== 'string' || raw.at.trim() === '')
  ) {
    return {
      ok: false,
      message: 'stateOptions.at must be a non-empty ISO-8601 instant string.',
      hint: STATE_OPTIONS_HINT,
    };
  }
  if (raw.includeState !== undefined && typeof raw.includeState !== 'boolean') {
    return {
      ok: false,
      message: 'stateOptions.includeState must be a boolean.',
      hint: STATE_OPTIONS_HINT,
    };
  }
  if (
    typeof raw.fromVersion === 'number' &&
    typeof raw.toVersion === 'number' &&
    raw.fromVersion > raw.toVersion
  ) {
    return {
      ok: false,
      message: `stateOptions.fromVersion (${raw.fromVersion}) must not exceed toVersion (${raw.toVersion}).`,
      hint: STATE_OPTIONS_HINT,
    };
  }
  return { ok: true, options: raw };
}

export function validatePaginationInput(
  raw: unknown,
):
  | { readonly ok: true; readonly pagination: ToolJsonObject | undefined }
  | { readonly ok: false; readonly message: string; readonly hint: string } {
  if (raw === undefined) return { ok: true, pagination: undefined };
  if (!isPlainObject(raw)) {
    return {
      ok: false,
      message: '"pagination" must be a JSON object.',
      hint: PAGINATION_HINT,
    };
  }
  const unknown = Object.keys(raw).filter(k => !VALID_PAGINATION_KEYS.has(k));
  if (unknown.length > 0) {
    return {
      ok: false,
      message: `Unsupported pagination property "${unknown.join('", "')}".`,
      hint: PAGINATION_HINT,
    };
  }
  if (raw.index !== undefined && !isPositiveInt(raw.index)) {
    return {
      ok: false,
      message: `Invalid pagination.index "${String(raw.index)}". Page index is 1-based and must be an integer >= 1.`,
      hint: PAGINATION_HINT,
    };
  }
  if (raw.size !== undefined && !isPositiveInt(raw.size)) {
    return {
      ok: false,
      message: `Invalid pagination.size "${String(raw.size)}". Expected a positive integer >= 1.`,
      hint: PAGINATION_HINT,
    };
  }
  if (
    raw.totalMode !== undefined &&
    (typeof raw.totalMode !== 'string' || !VALID_TOTAL_MODES.has(raw.totalMode))
  ) {
    return {
      ok: false,
      message: `Invalid pagination.totalMode "${String(raw.totalMode)}". Expected "exact", "bounded", or "none".`,
      hint: PAGINATION_HINT,
    };
  }
  if (
    raw.cursor !== undefined &&
    raw.cursor !== null &&
    typeof raw.cursor !== 'string'
  ) {
    return {
      ok: false,
      message: '"pagination.cursor" must be a string or null.',
      hint: PAGINATION_HINT,
    };
  }
  return { ok: true, pagination: raw };
}

export function clampSize(
  requested: unknown,
  defaultSize: number,
  maxSize: number,
  descriptorCap: number | null,
): number {
  const effectiveMax =
    descriptorCap === null ? maxSize : Math.min(maxSize, descriptorCap);
  const raw =
    typeof requested === 'number' && Number.isFinite(requested)
      ? Math.trunc(requested)
      : defaultSize;
  return Math.max(1, Math.min(effectiveMax, raw));
}

export function buildStateReadOptions(
  raw: ToolJsonObject | undefined,
  signal: AbortSignal,
):
  | {
      readonly ok: true;
      readonly options: StateReadOptions & { readonly ifNoneMatch?: undefined };
    }
  | { readonly ok: false; readonly message: string } {
  const read = readOptions(signal);
  if (raw === undefined) return { ok: true, options: read };
  const hasVersion = typeof raw.version === 'number';
  const hasAt = typeof raw.at === 'string';
  const hasMinVersion = typeof raw.minVersion === 'number';
  const selectors = Number(hasVersion) + Number(hasAt) + Number(hasMinVersion);
  if (selectors > 1) {
    return {
      ok: false,
      message:
        'stateOptions accepts at most one of "version", "at", or "minVersion".',
    };
  }
  if (hasVersion) {
    return { ok: true, options: { ...read, version: raw.version as number } };
  }
  if (hasAt) {
    return { ok: true, options: { ...read, at: raw.at as string } };
  }
  if (hasMinVersion) {
    return {
      ok: true,
      options: { ...read, minVersion: raw.minVersion as number },
    };
  }
  return { ok: true, options: read };
}
