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

import {
  DeletionState,
  type FilterExpression,
  FilterOperator,
  QueryFieldRoles,
  type QueryModelDescriptor,
  QuerySemanticTypes,
  StringComparison,
  TimeUnit,
} from '@ahoo-wang/wow-client/dsl';
import type { ModelField } from '@ahoo-wang/wow-client/spi';
import { ownValue } from '../core/ownKeys.js';
import { isZeroDuration } from '../core/zeroDuration.js';
import type { FieldLookup } from './descriptorValidation.js';
import { resolveScopedField } from './fieldLookup.js';

const CALENDAR_OP_TO_PRESET: Readonly<Record<string, string>> = {
  [FilterOperator.TODAY]: 'today',
  [FilterOperator.YESTERDAY]: 'yesterday',
  [FilterOperator.TOMORROW]: 'tomorrow',
  [FilterOperator.THIS_WEEK]: 'thisWeek',
  [FilterOperator.LAST_WEEK]: 'lastWeek',
  [FilterOperator.NEXT_WEEK]: 'nextWeek',
  [FilterOperator.THIS_MONTH]: 'thisMonth',
  [FilterOperator.LAST_MONTH]: 'lastMonth',
  [FilterOperator.NEXT_MONTH]: 'nextMonth',
  [FilterOperator.THIS_YEAR]: 'thisYear',
  [FilterOperator.LAST_YEAR]: 'lastYear',
  [FilterOperator.NEXT_YEAR]: 'nextYear',
};

const PRESENCE_FILTER_OPS: ReadonlySet<string> = new Set([
  FilterOperator.IS_NULL,
  FilterOperator.IS_NOT_NULL,
  FilterOperator.EXISTS,
  FilterOperator.NOT_EXISTS,
  FilterOperator.IS_EMPTY,
  FilterOperator.IS_EMPTY_STRING,
  FilterOperator.IS_NOT_EMPTY_STRING,
  FilterOperator.BEFORE_NOW,
  FilterOperator.AFTER_NOW,
]);

function temporalInfoOf(fieldDesc: ModelField | undefined): {
  readonly temporal: boolean;
  readonly isSeconds: boolean;
  /** Whether the field holds instants (an epoch, an event time). */
  readonly instant: boolean;
  /** Whether the field holds days (the store's date type). */
  readonly days: boolean;
} {
  const none = { temporal: false, isSeconds: false, instant: false };
  if (!fieldDesc) return { ...none, days: false };
  const semType = fieldDesc.semantic?.type;
  if (
    semType === QuerySemanticTypes.TEMPORAL_DATE ||
    semType === QuerySemanticTypes.TEMPORAL_FORMATTED
  ) {
    return {
      ...none,
      temporal: true,
      days: semType === QuerySemanticTypes.TEMPORAL_DATE,
    };
  }
  if (semType === QuerySemanticTypes.TEMPORAL_EPOCH) {
    return {
      temporal: true,
      isSeconds: fieldDesc.semantic?.timeUnit === TimeUnit.SECONDS,
      instant: true,
      days: false,
    };
  }
  if (
    fieldDesc.role === QueryFieldRoles.EVENT_TIME ||
    fieldDesc.role === QueryFieldRoles.FIRST_EVENT_TIME
  ) {
    return { temporal: true, isSeconds: false, instant: true, days: false };
  }
  return { ...none, days: false };
}

/** A day written alone, `yyyy-MM-dd`. */
const DAY_ONLY = /^\d{4}-\d{2}-\d{2}$/;

/** An instant written with its offset, which every reader reads alike. */
const EXACT_INSTANT = /T.*(?:Z|[+-]\d{2}:?\d{2})$/i;

/**
 * Whether a view reads `bound` on a field as the service read it: on a
 * field of instants only an instant with its offset is (a day or a wall
 * time is read in the viewer's zone, the service's may differ).
 */
function sameBound(bound: string, instant: boolean): boolean {
  return !instant || EXACT_INSTANT.test(bound);
}

function toIsoDateBound(raw: unknown, isSeconds: boolean): string | null {
  const scale = isSeconds ? 1000 : 1;
  if (typeof raw === 'number' && Number.isFinite(raw)) {
    const date = new Date(raw * scale);
    return Number.isNaN(date.getTime()) ? null : date.toISOString();
  }
  if (typeof raw === 'string') {
    const trimmed = raw.trim();
    if (trimmed === '') return null;
    if (/^-?\d+$/.test(trimmed)) {
      const date = new Date(Number(trimmed) * scale);
      return Number.isNaN(date.getTime()) ? null : date.toISOString();
    }
    if (!Number.isNaN(Date.parse(trimmed))) {
      return trimmed;
    }
  }
  return null;
}

/** Qualifies an element-relative field path under `scope`. */
export function qualifyField(field: string, scope?: string): string {
  return scope ? `${scope}.${field}` : field;
}

/**
 * The view filter nodes `expr` means, or `null` where any part of it has no
 * view filter of the same meaning (match-none, search, an id or tenant
 * filter, a case-insensitive equality, a strict bound on a day): a chart
 * of a broader filter would show other numbers than the aggregate (#9878).
 */
function convertFilterNode(
  expr: FilterExpression,
  lookup: FieldLookup,
  descriptor: QueryModelDescriptor,
  scope?: string,
): Record<string, unknown>[] | null {
  if (expr.op === FilterOperator.MATCH_ALL) {
    return [];
  }
  if (
    expr.op === FilterOperator.AND ||
    expr.op === FilterOperator.OR ||
    expr.op === FilterOperator.NOR
  ) {
    const children: Record<string, unknown>[] = [];
    for (const operand of expr.operands) {
      const converted = convertFilterNode(operand, lookup, descriptor, scope);
      if (converted === null) return null;
      // No condition (match-all, the active deletion default) is a
      // condition under or and nor: everything, or nothing.
      if (converted.length === 0 && expr.op !== FilterOperator.AND) return null;
      for (const node of converted) {
        if (
          expr.op === FilterOperator.AND &&
          node.op === FilterOperator.AND &&
          Array.isArray(node.children)
        ) {
          children.push(...(node.children as Record<string, unknown>[]));
        } else {
          children.push(node);
        }
      }
    }
    if (expr.op === FilterOperator.OR) {
      const merged: Record<string, unknown>[] = [];
      const inByField = new Map<string, Record<string, unknown>>();
      for (const child of children) {
        if (
          typeof child.field === 'string' &&
          child.operator === FilterOperator.IN &&
          Array.isArray(child.value)
        ) {
          const existing = inByField.get(child.field);
          if (existing) {
            const values = existing.value as unknown[];
            for (const v of child.value) {
              if (!values.includes(v)) values.push(v);
            }
            continue;
          }
          const copy = { ...child, value: [...child.value] };
          inByField.set(child.field, copy);
          merged.push(copy);
        } else {
          merged.push(child);
        }
      }
      if (merged.length === 1) return merged;
      return [{ op: expr.op, children: merged }];
    }
    if (expr.op === FilterOperator.AND && children.length === 0) {
      return [];
    }
    return [{ op: expr.op, children }];
  }
  if (expr.op === FilterOperator.DELETION) {
    if (expr.state === DeletionState.ACTIVE) {
      return [];
    }
    const deletedField = descriptor.fields.find(
      f => f.role === QueryFieldRoles.DELETED,
    );
    return [
      {
        field: deletedField?.path ?? 'deleted',
        operator: FilterOperator.DELETION,
        value: expr.state,
      },
    ];
  }
  if (expr.op === FilterOperator.ELEMENT_MATCH) {
    const qualified = qualifyField(expr.field, scope);
    const predicate = toFilterTree(
      expr.predicate,
      lookup,
      descriptor,
      qualified,
    );
    if (predicate === null) return null;
    return [
      {
        field: qualified,
        operator: FilterOperator.ELEMENT_MATCH,
        value: predicate,
      },
    ];
  }
  if (!('field' in expr) || typeof expr.field !== 'string') {
    return null;
  }
  const rawField = expr.field;
  const field = qualifyField(rawField, scope);
  if (
    expr.op === FilterOperator.CONTAINS ||
    expr.op === FilterOperator.STARTS_WITH ||
    expr.op === FilterOperator.ENDS_WITH
  ) {
    // How a view compares text is its field's to say, which only the view
    // tools can read: said here, they refuse the filter where it is another.
    return [
      {
        field,
        operator: expr.op,
        value: expr.value,
        stringComparison:
          expr.stringComparison ?? StringComparison.CASE_SENSITIVE,
      },
    ];
  }
  if (
    'stringComparison' in expr &&
    expr.stringComparison === StringComparison.CASE_INSENSITIVE
  ) {
    return null;
  }
  const fieldDesc = resolveScopedField(lookup, rawField, scope);
  const { temporal, isSeconds, instant, days } = temporalInfoOf(fieldDesc);
  const isEnum = Array.isArray(fieldDesc?.enum) && fieldDesc.enum.length > 0;

  if (
    (expr.op === FilterOperator.BEFORE_NOW ||
      expr.op === FilterOperator.AFTER_NOW) &&
    (!isZeroDuration(expr.offset) ||
      ('timeZone' in expr && expr.timeZone !== undefined))
  ) {
    // The view's before-now and after-now are at now itself.
    return null;
  }
  if (PRESENCE_FILTER_OPS.has(expr.op)) {
    return [{ field, operator: expr.op, value: null }];
  }
  // A calendar window or recent days is read in the query's zone, or UTC,
  // and a view's window in the viewer's: no view value holds the zone.
  if (
    ownValue(CALENDAR_OP_TO_PRESET, expr.op) !== undefined ||
    expr.op === FilterOperator.RECENT_DAYS
  ) {
    return null;
  }
  if (expr.op === FilterOperator.BETWEEN) {
    if (temporal) {
      const from = toIsoDateBound(expr.lowerBound, isSeconds);
      const to = toIsoDateBound(expr.upperBound, isSeconds);
      if (
        (from !== null && !sameBound(from, instant)) ||
        (to !== null && !sameBound(to, instant))
      ) {
        return null;
      }
      if (from !== null && to !== null) {
        return [
          {
            field,
            operator: FilterOperator.BETWEEN,
            value: { type: 'absolute', from, to },
          },
        ];
      }
    }
    return [
      {
        field,
        operator: FilterOperator.BETWEEN,
        value: [expr.lowerBound, expr.upperBound],
      },
    ];
  }
  if (
    expr.op === FilterOperator.IN ||
    expr.op === FilterOperator.NOT_IN ||
    expr.op === FilterOperator.CONTAINS_ALL
  ) {
    return [{ field, operator: expr.op, value: expr.values }];
  }
  if (expr.op === FilterOperator.EQ || expr.op === FilterOperator.NE) {
    if (expr.value === null) {
      return [
        {
          field,
          operator:
            expr.op === FilterOperator.EQ
              ? FilterOperator.IS_NULL
              : FilterOperator.IS_NOT_NULL,
          value: null,
        },
      ];
    }
    if (isEnum) {
      return [
        {
          field,
          operator:
            expr.op === FilterOperator.EQ
              ? FilterOperator.IN
              : FilterOperator.NOT_IN,
          value: [expr.value],
        },
      ];
    }
    if (temporal && expr.op === FilterOperator.EQ) {
      const bound = toIsoDateBound(expr.value, isSeconds);
      if (bound !== null && !sameBound(bound, instant)) return null;
      if (bound !== null) {
        return [
          {
            field,
            operator: FilterOperator.BETWEEN,
            value: { type: 'absolute', from: bound, to: bound },
          },
        ];
      }
    }
    return [{ field, operator: expr.op, value: expr.value }];
  }
  if (
    expr.op === FilterOperator.GT ||
    expr.op === FilterOperator.GTE ||
    expr.op === FilterOperator.LT ||
    expr.op === FilterOperator.LTE
  ) {
    if (temporal) {
      const inclusive = toIsoDateBound(expr.value, isSeconds);
      if (inclusive !== null && !sameBound(inclusive, instant)) return null;
      // A view compares a date by on-or-after and on-or-before only: a
      // strict bound is the next value the field can hold, or none.
      const bound =
        inclusive === null ||
        expr.op === FilterOperator.GTE ||
        expr.op === FilterOperator.LTE
          ? inclusive
          : nextBound(inclusive, expr.op === FilterOperator.GT, {
              isSeconds,
              instant,
              days,
            });
      if (inclusive !== null && bound === null) return null;
      if (bound !== null) {
        const mappedOp =
          expr.op === FilterOperator.GT || expr.op === FilterOperator.GTE
            ? FilterOperator.GTE
            : FilterOperator.LTE;
        return [
          {
            field,
            operator: mappedOp,
            value: { type: 'absolute', from: bound },
          },
        ];
      }
    }
    return [{ field, operator: expr.op, value: expr.value }];
  }
  return null;
}

/**
 * The value next after (`later`) or before a bound, one step of the field
 * away: the adjacent day on a field of days, the adjacent millisecond or
 * second on a field of instants; `null` where no step is the same on every
 * reader (a day on a field of instants, any bound on another field).
 */
function nextBound(
  bound: string,
  later: boolean,
  field: {
    readonly isSeconds: boolean;
    readonly instant: boolean;
    readonly days: boolean;
  },
): string | null {
  if (field.days && DAY_ONLY.test(bound)) {
    const day = new Date(`${bound}T00:00:00Z`);
    day.setUTCDate(day.getUTCDate() + (later ? 1 : -1));
    return day.toISOString().slice(0, 10);
  }
  if (!field.instant || !EXACT_INSTANT.test(bound)) return null;
  const step = field.isSeconds ? 1000 : 1;
  return new Date(Date.parse(bound) + (later ? step : -step)).toISOString();
}

export function toFilterTree(
  expr: FilterExpression | undefined,
  lookup: FieldLookup,
  descriptor: QueryModelDescriptor,
  scope?: string,
): Record<string, unknown> | null {
  if (!expr) return { op: FilterOperator.AND, children: [] };
  const nodes = convertFilterNode(expr, lookup, descriptor, scope);
  if (nodes === null) return null;
  if (nodes.length === 1 && Array.isArray(nodes[0].children)) {
    return nodes[0];
  }
  return { op: FilterOperator.AND, children: nodes };
}

export function isSimpleFilterTree(tree: Record<string, unknown>): boolean {
  if (tree.op !== FilterOperator.AND || !Array.isArray(tree.children)) {
    return false;
  }
  return tree.children.every(child => {
    const node = child as Record<string, unknown>;
    if (!Array.isArray(node.children)) return true;
    return (
      node.op === FilterOperator.NOR &&
      node.children.length === 1 &&
      !Array.isArray((node.children[0] as Record<string, unknown>).children)
    );
  });
}
