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

import { DeletionStates, FilterOperators } from './wire.js';
import type {
  FieldDefinition,
  FilterGroupOperator,
  FilterLeaf,
  FilterNode,
  FilterOperatorName,
  FilterTree,
  FilterValue,
} from '@ahoo-wang/wow-view-engine';
import {
  epochUnitOf,
  isFilterGroup,
  isFilterLeaf,
  isPresenceOperator,
  temporalOf,
} from '@ahoo-wang/wow-view-engine/spi';
import {
  coerceDateBound,
  coerceDateTimeValue,
  isDateField,
  periodToPreset,
  toReferenceValue,
} from './normalizeDateValue.js';
import { nullCondition } from './nullCondition.js';
import { strictDateBound } from './strictDateBound.js';
import { GROUP_OPS, lowerGroupOps } from './filterInputShape.js';
import { isRecordObject } from './text.js';

export const METADATA_OP_TO_KIND: Readonly<
  Record<string, FieldDefinition['kind']>
> = {
  [FilterOperators.ID]: 'documentId',
  [FilterOperators.IDS]: 'documentId',
  [FilterOperators.AGGREGATE_ID]: 'aggregateId',
  [FilterOperators.AGGREGATE_IDS]: 'aggregateId',
  [FilterOperators.TENANT_ID]: 'tenantId',
  [FilterOperators.OWNER_ID]: 'ownerId',
  [FilterOperators.SPACE_ID]: 'spaceId',
};

export const NO_VALUE_OPERATORS: ReadonlySet<string> = new Set([
  FilterOperators.IS_EMPTY,
  FilterOperators.IS_EMPTY_STRING,
  FilterOperators.IS_NOT_EMPTY_STRING,
  FilterOperators.BEFORE_NOW,
  FilterOperators.AFTER_NOW,
]);

export const LIST_VALUE_OPERATORS: ReadonlySet<string> = new Set([
  FilterOperators.IN,
  FilterOperators.NOT_IN,
  FilterOperators.CONTAINS_ALL,
]);

export const ORDER_OPERATORS: ReadonlySet<string> = new Set([
  FilterOperators.GT,
  FilterOperators.GTE,
  FilterOperators.LT,
  FilterOperators.LTE,
]);

export const STRING_OPERATORS: ReadonlySet<string> = new Set([
  FilterOperators.CONTAINS,
  FilterOperators.STARTS_WITH,
  FilterOperators.ENDS_WITH,
]);

function isLogicalOp(op: unknown): op is FilterGroupOperator {
  return typeof op === 'string' && GROUP_OPS.has(op);
}

function makeLeaf(
  field: string,
  operator: FilterOperatorName,
  value: unknown,
): FilterLeaf {
  return { field, operator, value: value as FilterValue };
}

function extractRawLeafValue(
  raw: Readonly<Record<string, unknown>>,
  operator: FilterOperatorName,
): unknown {
  if (raw.value !== undefined) return raw.value;
  if (LIST_VALUE_OPERATORS.has(operator) && 'values' in raw) {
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

/** Converts `period` or `recent-days` into a `between` leaf, or `null`. */
function convertTemporalPreset(
  fieldName: string,
  op: string,
  raw: Readonly<Record<string, unknown>>,
): FilterLeaf | null {
  if (op === FilterOperators.PERIOD) {
    const preset = periodToPreset(raw.unit, raw.offset);
    if (preset !== undefined) {
      return makeLeaf(fieldName, FilterOperators.BETWEEN, {
        type: 'preset',
        preset,
      });
    }
    return null;
  }
  const days = raw.days ?? raw.value;
  if (op === FilterOperators.RECENT_DAYS && typeof days === 'number') {
    return makeLeaf(fieldName, FilterOperators.BETWEEN, {
      type: 'relative',
      amount: days,
      unit: 'day',
      direction: 'past',
    });
  }
  return null;
}

/**
 * @param atRootAnd - Whether the leaf stands at the root or down its AND
 * chain, where Wow reads a deletion condition: one there that asks for what
 * is not deleted says what Wow answers anyway. A copy of the rule that
 * `@ahoo-wang/wow-view-engine` keeps in `model/deletionScope.ts` and exports
 * from no entry; `test/view/deletionDefault.test.ts` holds it to the engine.
 */
function normalizeLeaf(
  leaf:
    | FilterLeaf
    | (Readonly<Record<string, unknown>> & {
        readonly field: string;
        readonly operator: FilterOperatorName;
      }),
  fieldsByName: ReadonlyMap<string, FieldDefinition>,
  atRootAnd = true,
): FilterLeaf | null {
  const raw = leaf as unknown as Readonly<Record<string, unknown>>;
  const blank = nullCondition(leaf.field, leaf.operator, raw);
  if (blank) return blank;
  const cleanLeaf = makeLeaf(
    leaf.field,
    leaf.operator,
    extractRawLeafValue(raw, leaf.operator),
  );
  if (
    cleanLeaf.operator === FilterOperators.DELETION &&
    !fieldsByName.has(cleanLeaf.field)
  ) {
    const deletionField = [...fieldsByName.values()].find(
      f => f.kind === 'deletion',
    );
    if (deletionField) return { ...cleanLeaf, field: deletionField.name };
    return atRootAnd && cleanLeaf.value === DeletionStates.ACTIVE
      ? null
      : cleanLeaf;
  }
  const field = fieldsByName.get(cleanLeaf.field);
  if (!field) return cleanLeaf;
  if (isDateField(field)) {
    return makeLeaf(
      cleanLeaf.field,
      cleanLeaf.operator,
      coerceDateTimeValue(cleanLeaf.value, cleanLeaf.operator, field),
    );
  }
  if (
    field.kind === 'elementMatch' &&
    cleanLeaf.operator === FilterOperators.ELEMENT_MATCH
  ) {
    return makeLeaf(
      cleanLeaf.field,
      cleanLeaf.operator,
      normalizeTree(
        lowerGroupOps(cleanLeaf.value),
        field.elements ?? [],
        false,
      ),
    );
  }
  return cleanLeaf;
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

function convertOrderExpression(
  op:
    | typeof FilterOperators.GT
    | typeof FilterOperators.GTE
    | typeof FilterOperators.LT
    | typeof FilterOperators.LTE,
  fieldName: string,
  rawValue: unknown,
  field: FieldDefinition | undefined,
): FilterNode[] | null {
  if (field && isDateField(field)) {
    const mappedOp =
      op === FilterOperators.GT || op === FilterOperators.GTE
        ? FilterOperators.GTE
        : FilterOperators.LTE;
    // A date field compares by on-or-before and on-or-after only: a
    // strict bound keeps its meaning by the adjacent one (#9913).
    const value = strictDateBound(
      op,
      rawValue,
      field.kind === 'date' && temporalOf(field).type === 'date',
      epochUnitOf(field),
    );
    if (value === undefined) return null;
    return [
      makeLeaf(
        fieldName,
        mappedOp,
        coerceDateTimeValue(value, mappedOp, field),
      ),
    ];
  }
  return [makeLeaf(fieldName, op, rawValue ?? null)];
}

function convertFieldExpression(
  op: string,
  fieldName: string,
  expr: Record<string, unknown>,
  field: FieldDefinition | undefined,
): FilterNode[] | null {
  if (op === FilterOperators.ELEMENT_MATCH) {
    const nested = normalizeTree(
      lowerGroupOps(expr.predicate),
      field?.elements ?? [],
      false,
    );
    return isFilterGroup(nested)
      ? [makeLeaf(fieldName, FilterOperators.ELEMENT_MATCH, nested)]
      : null;
  }
  if (
    isPresenceOperator(op as FilterOperatorName) ||
    NO_VALUE_OPERATORS.has(op)
  ) {
    return [makeLeaf(fieldName, op as FilterOperatorName, null)];
  }
  const presetLeaf = convertTemporalPreset(fieldName, op, expr);
  if (presetLeaf) return [presetLeaf];
  if (op === FilterOperators.BETWEEN) {
    const tuple = [expr.lowerBound, expr.upperBound];
    const value = field
      ? coerceDateTimeValue(tuple, FilterOperators.BETWEEN, field)
      : tuple;
    return [makeLeaf(fieldName, FilterOperators.BETWEEN, value)];
  }
  if (LIST_VALUE_OPERATORS.has(op)) {
    const rawValues = expr.values ?? expr.value;
    const refVal =
      field?.kind === 'reference' ? toReferenceValue(rawValues) : null;
    return [
      makeLeaf(fieldName, op as FilterOperatorName, refVal ?? rawValues ?? []),
    ];
  }
  if (op === FilterOperators.EQ || op === FilterOperators.NE) {
    return convertEqualityExpression(op, fieldName, expr.value, field);
  }
  if (ORDER_OPERATORS.has(op)) {
    return convertOrderExpression(
      op as
        | typeof FilterOperators.GT
        | typeof FilterOperators.GTE
        | typeof FilterOperators.LT
        | typeof FilterOperators.LTE,
      fieldName,
      expr.value,
      field,
    );
  }
  if (STRING_OPERATORS.has(op)) {
    return [makeLeaf(fieldName, op as FilterOperatorName, expr.value ?? null)];
  }
  return null;
}

function convertExpressionNodes(
  expr: Record<string, unknown>,
  fieldsByName: ReadonlyMap<string, FieldDefinition>,
  atRootAnd = true,
): FilterNode[] | null {
  const op = expr.op;
  if (typeof op !== 'string') return null;
  if (op === FilterOperators.MATCH_ALL) return [];

  if (isLogicalOp(op)) {
    if (!Array.isArray(expr.operands)) return null;
    const childAtRootAnd = atRootAnd && op === FilterOperators.AND;
    const children: FilterNode[] = [];
    for (const operand of expr.operands) {
      if (!isRecordObject(operand)) return null;
      const converted = convertExpressionNodes(
        operand,
        fieldsByName,
        childAtRootAnd,
      );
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
        makeLeaf(deletionField.name, FilterOperators.DELETION, expr.state),
      ];
    }
    return atRootAnd && expr.state === DeletionStates.ACTIVE
      ? []
      : [makeLeaf('deleted', FilterOperators.DELETION, expr.state)];
  }

  if (op === FilterOperators.SEARCH && typeof expr.query === 'string') {
    const searchField = [...fieldsByName.values()].find(
      f => f.kind === 'search',
    );
    return searchField
      ? [makeLeaf(searchField.name, FilterOperators.SEARCH, expr.query)]
      : null;
  }

  const metaKind = METADATA_OP_TO_KIND[op];
  if (metaKind) {
    const metaField = [...fieldsByName.values()].find(f => f.kind === metaKind);
    if (!metaField) return null;
    const val = 'values' in expr ? expr.values : expr.value;
    return [makeLeaf(metaField.name, op as FilterOperatorName, val ?? null)];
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
 * or a Wow DSL `FilterExpression` into a `FilterTree`, its group operators
 * read in any case.
 */
export function normalizeFilterInput(
  raw: unknown,
  fields: readonly FieldDefinition[],
): unknown {
  return normalizeTree(lowerGroupOps(raw), fields);
}

function normalizeTree(
  raw: unknown,
  fields: readonly FieldDefinition[],
  atRootAnd = true,
): unknown {
  const fieldsByName = new Map(fields.map(field => [field.name, field]));
  if (isLogicalGroupLike(raw)) {
    return normalizeTree(
      { op: raw.logic, children: raw.children },
      fields,
      atRootAnd,
    );
  }
  if (isFilterGroup(raw)) {
    const childAtRootAnd = atRootAnd && raw.op === FilterOperators.AND;
    const children: FilterNode[] = [];
    for (const child of raw.children) {
      if (isFilterGroup(child) || isLogicalGroupLike(child)) {
        children.push(
          normalizeTree(child, fields, childAtRootAnd) as FilterNode,
        );
      } else if (isFilterLeaf(child) || isLooseFilterLeaf(child)) {
        const normalized = normalizeLeaf(child, fieldsByName, childAtRootAnd);
        if (normalized !== null) children.push(normalized);
      } else {
        const childObj: unknown = child;
        if (isRecordObject(childObj) && typeof childObj.op === 'string') {
          const converted = convertExpressionNodes(
            childObj,
            fieldsByName,
            childAtRootAnd,
          );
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
    const converted = convertExpressionNodes(raw, fieldsByName, atRootAnd);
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
 *
 * @param atRootAnd - As `normalizeLeaf` takes it: whether the entry's group is
 * an AND.
 */
export function normalizeQueryCondition(
  item: Record<string, unknown>,
  fields: readonly FieldDefinition[],
  atRootAnd = true,
): FilterNode[] | null {
  const fieldsByName = new Map(fields.map(field => [field.name, field]));
  if (typeof item.field === 'string' && typeof item.operator === 'string') {
    const fieldName = item.field;
    const operator = item.operator as FilterOperatorName;
    const presetLeaf = convertTemporalPreset(fieldName, operator, item);
    if (presetLeaf) return [presetLeaf];
    const rawValue = extractRawLeafValue(item, operator);
    const blank = nullCondition(fieldName, operator, item);
    if (blank) return [blank];
    const fieldDef = fieldsByName.get(fieldName);
    if (
      fieldDef?.kind === 'elementMatch' &&
      operator === FilterOperators.ELEMENT_MATCH
    ) {
      return [
        makeLeaf(
          fieldName,
          operator,
          normalizeTree(
            lowerGroupOps(rawValue),
            fieldDef.elements ?? [],
            false,
          ),
        ),
      ];
    }
    const value = fieldDef
      ? coerceDateTimeValue(rawValue, operator, fieldDef)
      : rawValue;
    return [makeLeaf(fieldName, operator, value)];
  }
  if (isFilterGroup(item) || isLogicalGroupLike(item)) {
    const normalized = normalizeTree(lowerGroupOps(item), fields, atRootAnd);
    return isFilterGroup(normalized) ? [normalized] : null;
  }
  if (typeof item.op === 'string') {
    return convertExpressionNodes(item, fieldsByName, atRootAnd);
  }
  return null;
}
