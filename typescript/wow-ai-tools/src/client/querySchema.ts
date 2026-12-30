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
import type { ToolJsonObject, ToolSchemaObject } from '../core/contract.js';
import { EXACT_OPERANDS } from './operandNumbers.js';
import { readOptions } from './readOptions.js';

export const DEFAULT_PAGE_SIZE = 20;
export const DEFAULT_MAX_PAGE_SIZE = 100;
export const DEFAULT_MAX_TRACE_COMMITS = 50;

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
      },
      description:
        'Optional state read or trace bounds: version, at or minVersion for mode="state" and "own_state"; fromVersion, toVersion and limit for mode="trace". An argument the mode does not read is refused.',
    },
    filter: {
      type: 'object',
      description:
        'Optional Wow V10 FilterExpression with lowercase kebab-case "op", e.g. { "op": "and", "operands": [{ "op": "eq", "field": "state.status", "value": "PAID" }, { "op": "in", "field": "state.region", "values": ["CN", "US"] }, { "op": "between", "field": "state.amount", "lowerBound": 100, "upperBound": 500 }] } (uses "operands", not "children"; "in"/"not-in" use "values" array; "between" uses "lowerBound" and "upperBound", not "value"; "before-today" requires "time": "00:00", or use "before-now"). ' +
        EXACT_OPERANDS,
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
      description:
        'Pages of a model query: size for mode="list", "events", "paged" and "cursor", and as the limit of a "count"; index and totalMode for mode="paged"; cursor for mode="cursor".',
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

export function wowQueryParameters(
  maxSize: number = DEFAULT_MAX_PAGE_SIZE,
  maxTraceCommits: number = DEFAULT_MAX_TRACE_COMMITS,
): ToolSchemaObject {
  const props = WOW_QUERY_PARAMETERS.properties as Record<
    string,
    ToolSchemaObject
  >;
  const withLimit = (
    section: ToolSchemaObject,
    key: string,
    maximum: number,
  ): ToolSchemaObject => ({
    ...section,
    properties: {
      ...(section.properties as Record<string, ToolSchemaObject>),
      [key]: { type: 'integer', minimum: 1, maximum },
    },
  });
  return {
    ...WOW_QUERY_PARAMETERS,
    properties: {
      ...props,
      stateOptions: withLimit(props.stateOptions, 'limit', maxTraceCommits),
      pagination: withLimit(props.pagination, 'size', maxSize),
    },
  };
}

export const STATE_OPTIONS_HINT =
  'stateOptions keys: version, at, minVersion, fromVersion, toVersion, limit (integers >= 1).';
export const PAGINATION_HINT =
  'pagination keys: index (1-based >= 1), size (>= 1), cursor (string|null), totalMode ("exact"|"bounded"|"none").';

export function checkStateOptionsBounds(
  raw: ToolJsonObject | undefined,
): string | undefined {
  if (raw === undefined) return undefined;
  if (typeof raw.at === 'string' && raw.at.trim() === '') {
    return 'stateOptions.at must be a non-empty ISO-8601 instant string.';
  }
  if (
    typeof raw.fromVersion === 'number' &&
    typeof raw.toVersion === 'number' &&
    raw.fromVersion > raw.toVersion
  ) {
    return `stateOptions.fromVersion (${raw.fromVersion}) must not exceed toVersion (${raw.toVersion}).`;
  }
  return undefined;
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
