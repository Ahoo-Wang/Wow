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

import type { ToolSchemaObject } from '../core/contract.js';
import { EXACT_OPERANDS } from './operandNumbers.js';

export const DEFAULT_AGGREGATE_LIMIT = 50;
export const HARD_AGGREGATE_LIMIT = 500;

export const WOW_AGGREGATE_PARAMETERS: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['target', 'metrics'],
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
    filter: {
      type: 'object',
      description:
        'Optional Wow V10 FilterExpression with lowercase kebab-case "op", e.g. { "op": "and", "operands": [{ "op": "eq", "field": "state.status", "value": "PAID" }, { "op": "in", "field": "state.region", "values": ["CN", "US"] }, { "op": "between", "field": "state.amount", "lowerBound": 100, "upperBound": 500 }] } (uses "operands", not "children"; "in"/"not-in" use "values" array; "between" uses "lowerBound" and "upperBound", not "value"; "before-today" requires "time": "00:00", or use "before-now"). ' +
        EXACT_OPERANDS,
    },
    deletion: {
      type: 'string',
      enum: ['active', 'deleted', 'all'],
      description:
        'Optional V10 lowercase DeletionState folded into filter.deletion(...).',
    },
    elements: {
      type: 'array',
      maxItems: 5,
      items: {
        type: 'object',
        additionalProperties: false,
        required: ['path'],
        properties: {
          path: {
            type: 'string',
            description: 'Array field path to expand (e.g. "state.items").',
          },
          filter: {
            type: 'object',
            description: `Optional element-scoped FilterExpression. ${EXACT_OPERANDS}`,
          },
        },
      },
      description:
        'Optional array element expansion chain: [{ path, filter? }]. Element fields in groupBy/metrics are relative to path (do not repeat path prefix); root fields in groupBy require scope: "root".',
    },
    groupBy: {
      type: 'array',
      maxItems: 8,
      items: {
        type: 'object',
        additionalProperties: false,
        required: ['type', 'alias'],
        properties: {
          type: {
            type: 'string',
            enum: ['terms', 'histogram', 'date-histogram', 'date-part'],
          },
          alias: { type: 'string' },
          field: { type: 'string' },
          expression: { type: 'object' },
          scope: { type: 'string', enum: ['element', 'root'] },
          missingKey: { type: 'string' },
          interval: { type: 'number' },
          unit: {
            type: 'string',
            enum: [
              'year',
              'quarter',
              'month',
              'week',
              'day',
              'hour',
              'minute',
              'second',
            ],
          },
          part: {
            type: 'string',
            enum: [
              'day-of-week',
              'day-of-month',
              'hour-of-day',
              'month-of-year',
            ],
          },
          timeZone: { type: 'string' },
          dense: { type: 'boolean' },
        },
      },
      description:
        'Grouping definitions: terms ({ type, alias, field|expression, missingKey?, scope? }), histogram ({ type, alias, field|expression, interval, scope? }), date-histogram ({ type, alias, field, unit, timeZone?, dense?, scope? }), date-part ({ type, alias, field, part, timeZone?, dense?, scope? }).',
    },
    metrics: {
      type: 'array',
      minItems: 1,
      maxItems: 16,
      items: {
        type: 'object',
        additionalProperties: false,
        required: ['type', 'alias'],
        properties: {
          type: {
            type: 'string',
            enum: [
              'count',
              'numeric',
              'distinct-count',
              'percentile',
              'any',
              'first',
              'last',
              'derived',
            ],
          },
          alias: { type: 'string' },
          filter: {
            type: 'object',
            description: `Optional FilterExpression of the rows the metric counts. ${EXACT_OPERANDS}`,
          },
          function: {
            type: 'string',
            enum: ['sum', 'avg', 'min', 'max', 'stddev', 'variance'],
          },
          expression: { type: 'object' },
          percentile: { type: 'number' },
          field: {
            type: 'string',
            description:
              'Field path for "any", "first", and "last" metrics only (do NOT use on "numeric"; use expression: { type: "field", field }).',
          },
          orderBy: { type: 'string' },
        },
      },
      description:
        'Numeric metric example: { "type": "numeric", "function": "sum", "expression": { "type": "field", "field": "state.amount" }, "alias": "total" }. IMPORTANT: "numeric" metrics require expression: { "type": "field", "field": "<path>" } (do NOT pass a top-level "field" property). Metric definitions: count ({ type, alias, filter? }), numeric ({ type, function, expression, alias, filter? }), distinct-count ({ type, expression, alias, filter? }), percentile ({ type, expression, percentile, alias, filter? }), any ({ type, field, alias, filter? }), first|last ({ type, field, alias, orderBy?, filter? }), derived ({ type: "derived", alias, expression: { type: "binary", operator: "divide", left: { type: "metric-ref", metric }, right: { type: "metric-ref", metric } } }).',
    },
    having: {
      type: 'object',
      description: `Optional post-aggregation HavingExpression. ${EXACT_OPERANDS}`,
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
    limit: {
      type: 'integer',
      minimum: 1,
      maximum: 500,
      description: 'Maximum grouped rows to return (defaults to 50).',
    },
    suggestChart: {
      type: 'boolean',
      description:
        'When true (default), includes a visualSuggestion with suggestedAnalysisConfig for interactive chart rendering.',
    },
  },
};
