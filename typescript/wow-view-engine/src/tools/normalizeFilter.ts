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
  DeletionStates,
  FilterOperators,
  type FieldDefinition,
  type FilterGroupOperator,
  type FilterLeaf,
  type FilterNode,
  type FilterOperatorName,
  type FilterTree,
  type FilterValue,
} from '../model/index.js';
import {
  isFilterGroup,
  isFilterLeaf,
  isPresenceOperator,
} from '../filter/index.js';
import {
  CALENDAR_OP_TO_PRESET,
  coerceDateBound,
  coerceDateTimeValue,
  isDateField,
  strictDateBound,
  toReferenceValue,
} from './normalizeDateValue.js';
import { isRecordObject } from './text.js';

const METADATA_OP_TO_KIND: Readonly<Record<string, FieldDefinition['kind']>> = {
  [FilterOperators.ID]: 'documentId',
  [FilterOperators.IDS]: 'documentId',
  [FilterOperators.AGGREGATE_ID]: 'aggregateId',
  [FilterOperators.AGGREGATE_IDS]: 'aggregateId',
  [FilterOperators.TENANT_ID]: 'tenantId',
  [FilterOperators.OWNER_ID]: 'ownerId',
  [FilterOperators.SPACE_ID]: 'spaceId',
};

/**
 * The operator of a filter group given as input, as Wow spells it, in any
 * case: `and` where none is given or the input is a leaf (whose `op` is its
 * comparison), `undefined` for one that is not and, or, nor.
 */
export function groupOperatorOf(
  input: Readonly<Record<string, unknown>>,
): FilterGroupOperator | undefined {
  if (typeof input.field === 'string') return FilterOperators.AND;
  const raw = input.op ?? input.logic;
  if (raw === undefined) return FilterOperators.AND;
  if (typeof raw !== 'string') return undefined;
  const op = raw.toLowerCase();
  return isLogicalOp(op) ? op : undefined;
}

/** Why a filter group's operator is refused. */
export function unknownGroupOp(
  input: Readonly<Record<string, unknown>>,
): string {
  return `Filter group operator "${String(input.op ?? input.logic)}" is not one of and, or, nor.`;
}

function isLogicalOp(op: unknown): op is FilterGroupOperator {
  return (
    op === FilterOperators.AND ||
    op === FilterOperators.OR ||
    op === FilterOperators.NOR
  );
}

function extractRawLeafValue(
  raw: Readonly<Record<string, unknown>>,
  operator: FilterOperatorName,
): unknown {
  if (raw.value !== undefined) return raw.value;
  if (
    (operator === FilterOperators.IN ||
      operator === FilterOperators.NOT_IN ||
      operator === FilterOperators.CONTAINS_ALL) &&
    'values' in raw
  ) {
    return raw.values;
  }
  if (
    operator === FilterOperators.BETWEEN &&
    ('lowerBound' in raw || 'upperBound' in raw)
  ) {
    return [raw.lowerBound, raw.upperBound];
  }
  return null;
}

function normalizeLeaf(
  leaf:
    | FilterLeaf
    | (Readonly<Record<string, unknown>> & {
        readonly field: string;
        readonly operator: FilterOperatorName;
      }),
  fieldsByName: ReadonlyMap<string, FieldDefinition>,
): FilterLeaf | null {
  const cleanLeaf: FilterLeaf = {
    field: leaf.field,
    operator: leaf.operator,
    value: extractRawLeafValue(
      leaf as unknown as Readonly<Record<string, unknown>>,
      leaf.operator,
    ) as FilterValue,
  };
  if (
    cleanLeaf.operator === FilterOperators.DELETION &&
    !fieldsByName.has(cleanLeaf.field)
  ) {
    const deletionField = [...fieldsByName.values()].find(
      f => f.kind === 'deletion',
    );
    if (deletionField) return { ...cleanLeaf, field: deletionField.name };
    return cleanLeaf.value === DeletionStates.ACTIVE ? null : cleanLeaf;
  }
  const field = fieldsByName.get(cleanLeaf.field);
  if (!field) return cleanLeaf;
  if (isDateField(field)) {
    return {
      ...cleanLeaf,
      value: coerceDateTimeValue(
        cleanLeaf.value,
        cleanLeaf.operator,
        field,
      ) as FilterValue,
    };
  }
  if (
    field.kind === 'elementMatch' &&
    cleanLeaf.operator === FilterOperators.ELEMENT_MATCH
  ) {
    return {
      ...cleanLeaf,
      value: normalizeFilterInput(
        cleanLeaf.value,
        field.elements ?? [],
      ) as FilterValue,
    };
  }
  return cleanLeaf;
}

function makeLeaf(
  field: string,
  operator: FilterOperatorName,
  value: unknown,
): FilterLeaf {
  return { field, operator, value: value as FilterValue };
}

function convertEqualityExpression(
  op: typeof FilterOperators.EQ | typeof FilterOperators.NE,
  fieldName: string,
  value: unknown,
  field: FieldDefinition | undefined,
): FilterNode[] {
  if (value === null) {
    return [
      makeLeaf(
        fieldName,
        op === FilterOperators.EQ
          ? FilterOperators.IS_NULL
          : FilterOperators.IS_NOT_NULL,
        null,
      ),
    ];
  }
  const listOp =
    op === FilterOperators.EQ ? FilterOperators.IN : FilterOperators.NOT_IN;
  if (field?.kind === 'enum') return [makeLeaf(fieldName, listOp, [value])];
  if (field?.kind === 'reference') {
    const refVal = toReferenceValue(value);
    if (refVal) return [makeLeaf(fieldName, listOp, refVal)];
  }
  if (field && isDateField(field) && op === FilterOperators.EQ) {
    const bound = coerceDateBound(value, field);
    if (bound !== null) {
      return [
        makeLeaf(fieldName, FilterOperators.BETWEEN, {
          type: 'absolute',
          from: bound,
          to: bound,
        }),
      ];
    }
  }
  return [makeLeaf(fieldName, op, value ?? null)];
}

function convertFieldExpression(
  op: string,
  fieldName: string,
  expr: Record<string, unknown>,
  field: FieldDefinition | undefined,
): FilterNode[] | null {
  if (op === FilterOperators.ELEMENT_MATCH) {
    const nested = normalizeFilterInput(expr.predicate, field?.elements ?? []);
    return isFilterGroup(nested)
      ? [makeLeaf(fieldName, FilterOperators.ELEMENT_MATCH, nested)]
      : null;
  }
  if (
    isPresenceOperator(op as FilterOperatorName) ||
    op === FilterOperators.IS_EMPTY ||
    op === FilterOperators.IS_EMPTY_STRING ||
    op === FilterOperators.IS_NOT_EMPTY_STRING ||
    op === FilterOperators.BEFORE_NOW ||
    op === FilterOperators.AFTER_NOW
  ) {
    return [makeLeaf(fieldName, op as FilterOperatorName, null)];
  }
  const calendarPreset = CALENDAR_OP_TO_PRESET[op];
  if (calendarPreset !== undefined) {
    return [
      makeLeaf(fieldName, FilterOperators.BETWEEN, {
        type: 'preset',
        preset: calendarPreset,
      }),
    ];
  }
  if (op === FilterOperators.RECENT_DAYS && typeof expr.days === 'number') {
    return [
      makeLeaf(fieldName, FilterOperators.BETWEEN, {
        type: 'relative',
        amount: expr.days,
        unit: 'day',
        direction: 'past',
      }),
    ];
  }
  if (op === FilterOperators.BETWEEN) {
    const tuple = [expr.lowerBound, expr.upperBound];
    const value = field
      ? coerceDateTimeValue(tuple, FilterOperators.BETWEEN, field)
      : tuple;
    return [makeLeaf(fieldName, FilterOperators.BETWEEN, value)];
  }
  if (
    op === FilterOperators.IN ||
    op === FilterOperators.NOT_IN ||
    op === FilterOperators.CONTAINS_ALL
  ) {
    const rawValues = expr.values;
    const refVal =
      field?.kind === 'reference' ? toReferenceValue(rawValues) : null;
    return [makeLeaf(fieldName, op, refVal ?? rawValues ?? [])];
  }
  if (op === FilterOperators.EQ || op === FilterOperators.NE) {
    return convertEqualityExpression(op, fieldName, expr.value, field);
  }
  if (
    op === FilterOperators.GT ||
    op === FilterOperators.GTE ||
    op === FilterOperators.LT ||
    op === FilterOperators.LTE
  ) {
    if (field && isDateField(field)) {
      const mappedOp =
        op === FilterOperators.GT || op === FilterOperators.GTE
          ? FilterOperators.GTE
          : FilterOperators.LTE;
      // A date field compares by on-or-before and on-or-after only: a
      // strict bound keeps its meaning by the adjacent one (#9913).
      const value = strictDateBound(op, expr.value);
      if (value === undefined) return null;
      return [
        makeLeaf(
          fieldName,
          mappedOp,
          coerceDateTimeValue(value, mappedOp, field),
        ),
      ];
    }
    return [makeLeaf(fieldName, op, expr.value ?? null)];
  }
  if (
    op === FilterOperators.CONTAINS ||
    op === FilterOperators.STARTS_WITH ||
    op === FilterOperators.ENDS_WITH
  ) {
    return [makeLeaf(fieldName, op, expr.value ?? null)];
  }
  return null;
}

function convertExpressionNodes(
  expr: Record<string, unknown>,
  fieldsByName: ReadonlyMap<string, FieldDefinition>,
): FilterNode[] | null {
  const op = expr.op;
  if (typeof op !== 'string') return null;
  if (op === FilterOperators.MATCH_ALL) return [];

  if (isLogicalOp(op)) {
    if (!Array.isArray(expr.operands)) return null;
    const children: FilterNode[] = [];
    for (const operand of expr.operands) {
      if (!isRecordObject(operand)) return null;
      const converted = convertExpressionNodes(operand, fieldsByName);
      if (converted === null) return null;
      for (const node of converted) {
        if (
          op === FilterOperators.AND &&
          isFilterGroup(node) &&
          node.op === FilterOperators.AND
        ) {
          children.push(...node.children);
        } else {
          children.push(node);
        }
      }
    }
    return op === FilterOperators.AND && children.length === 0
      ? []
      : [{ op, children }];
  }

  if (op === FilterOperators.DELETION && typeof expr.state === 'string') {
    const deletionField = [...fieldsByName.values()].find(
      f => f.kind === 'deletion',
    );
    if (deletionField) {
      return [
        {
          field: deletionField.name,
          operator: FilterOperators.DELETION,
          value: expr.state as FilterValue,
        },
      ];
    }
    return expr.state === DeletionStates.ACTIVE
      ? []
      : [
          {
            field: 'deleted',
            operator: FilterOperators.DELETION,
            value: expr.state as FilterValue,
          },
        ];
  }

  if (op === FilterOperators.SEARCH && typeof expr.query === 'string') {
    const searchField = [...fieldsByName.values()].find(
      f => f.kind === 'search',
    );
    return searchField
      ? [
          {
            field: searchField.name,
            operator: FilterOperators.SEARCH,
            value: expr.query,
          },
        ]
      : null;
  }

  const metaKind = METADATA_OP_TO_KIND[op];
  if (metaKind) {
    const metaField = [...fieldsByName.values()].find(f => f.kind === metaKind);
    if (!metaField) return null;
    const val = 'values' in expr ? expr.values : expr.value;
    return [
      {
        field: metaField.name,
        operator: op as FilterOperatorName,
        value: (val ?? null) as FilterValue,
      },
    ];
  }

  if (typeof expr.field !== 'string') return null;
  return convertFieldExpression(
    op,
    expr.field,
    expr,
    fieldsByName.get(expr.field),
  );
}

function isLogicalGroupLike(raw: unknown): raw is Record<string, unknown> & {
  readonly logic: FilterGroupOperator;
  readonly children: unknown[];
} {
  return (
    isRecordObject(raw) && isLogicalOp(raw.logic) && Array.isArray(raw.children)
  );
}

function isLooseFilterLeaf(raw: unknown): raw is Record<string, unknown> & {
  readonly field: string;
  readonly operator: FilterOperatorName;
} {
  return (
    isRecordObject(raw) &&
    typeof raw.field === 'string' &&
    typeof raw.operator === 'string'
  );
}

/**
 * Normalizes either a `FilterTree` (coercing date/datetime leaf values,
 * `values`/`lowerBound`/`upperBound` aliases, and fieldless deletion leaves)
 * or a Wow DSL `FilterExpression` into a `FilterTree`.
 */
export function normalizeFilterInput(
  raw: unknown,
  fields: readonly FieldDefinition[],
): unknown {
  const fieldsByName = new Map(fields.map(field => [field.name, field]));
  if (isLogicalGroupLike(raw)) {
    return normalizeFilterInput(
      { op: raw.logic, children: raw.children },
      fields,
    );
  }
  if (isFilterGroup(raw)) {
    const children: FilterNode[] = [];
    for (const child of raw.children) {
      if (isFilterGroup(child) || isLogicalGroupLike(child)) {
        children.push(normalizeFilterInput(child, fields) as FilterNode);
      } else if (isFilterLeaf(child) || isLooseFilterLeaf(child)) {
        const normalized = normalizeLeaf(child, fieldsByName);
        if (normalized !== null) children.push(normalized);
      } else {
        const childObj: unknown = child;
        if (isRecordObject(childObj) && typeof childObj.op === 'string') {
          const converted = convertExpressionNodes(childObj, fieldsByName);
          if (converted !== null) children.push(...converted);
          else children.push(child);
        } else {
          children.push(child);
        }
      }
    }
    return { op: raw.op, children };
  }
  if (isRecordObject(raw) && typeof raw.op === 'string') {
    const converted = convertExpressionNodes(raw, fieldsByName);
    if (converted === null) return raw;
    if (converted.length === 1 && isFilterGroup(converted[0]))
      return converted[0];
    return {
      op: FilterOperators.AND,
      children: converted,
    } satisfies FilterTree;
  }
  return raw;
}

/**
 * Normalizes a single `view_query` filter condition entry into `FilterNode[]`.
 */
export function normalizeQueryCondition(
  item: Record<string, unknown>,
  fields: readonly FieldDefinition[],
): FilterNode[] {
  const fieldsByName = new Map(fields.map(field => [field.name, field]));
  if (typeof item.field === 'string' && typeof item.operator === 'string') {
    const fieldName = item.field;
    const operator = item.operator as FilterOperatorName;
    if (operator === FilterOperators.RECENT_DAYS) {
      const days =
        typeof item.days === 'number'
          ? item.days
          : typeof item.value === 'number'
            ? item.value
            : null;
      if (days !== null) {
        return [
          {
            field: fieldName,
            operator: FilterOperators.BETWEEN,
            value: {
              type: 'relative',
              amount: days,
              unit: 'day',
              direction: 'past',
            },
          },
        ];
      }
    }
    const calendarPreset = CALENDAR_OP_TO_PRESET[operator];
    if (calendarPreset !== undefined) {
      return [
        {
          field: fieldName,
          operator: FilterOperators.BETWEEN,
          value: { type: 'preset', preset: calendarPreset },
        },
      ];
    }
    const rawValue = extractRawLeafValue(item, operator);
    const fieldDef = fieldsByName.get(fieldName);
    if (
      fieldDef?.kind === 'elementMatch' &&
      operator === FilterOperators.ELEMENT_MATCH
    ) {
      return [
        {
          field: fieldName,
          operator,
          value: normalizeFilterInput(
            rawValue,
            fieldDef.elements ?? [],
          ) as FilterValue,
        },
      ];
    }
    const value = fieldDef
      ? coerceDateTimeValue(rawValue, operator, fieldDef)
      : rawValue;
    return [{ field: fieldName, operator, value: value as FilterValue }];
  }
  if (isFilterGroup(item) || isLogicalGroupLike(item)) {
    const normalized = normalizeFilterInput(item, fields);
    return isFilterGroup(normalized) ? [normalized] : [];
  }
  if (typeof item.op === 'string') {
    const converted = convertExpressionNodes(item, fieldsByName);
    if (converted !== null) return converted;
  }
  return [];
}
