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

/**
 * What a filter the model writes says beyond a view's filter. A Wow
 * expression gives a condition a time zone, an offset from now, a way to
 * compare text or to search; a view's condition is a field, an operator and
 * a value, and the rest is the field's or the viewer's. A member the view
 * would not keep is refused by its name, so no tool runs another question
 * than the one it was given (#10407). One left out is the view's to say.
 */

import type {
  DataViewDefinition,
  FieldDefinition,
  FilterOperatorName,
} from '@ahoo-wang/wow-view-engine';
import {
  analysisScope,
  isPresenceOperator,
} from '@ahoo-wang/wow-view-engine/spi';
import { ownValue } from '../core/ownKeys.js';
import { isZeroDuration } from '../core/zeroDuration.js';
import {
  filterShapeRefusal,
  GROUP_OPS,
  lowerGroupOps,
  NESTS,
} from './filterInputShape.js';
import { CALENDAR_OP_TO_PRESET, isDateField } from './normalizeDateValue.js';
import {
  LIST_VALUE_OPERATORS,
  METADATA_OP_TO_KIND,
  NO_VALUE_OPERATORS,
  ORDER_OPERATORS,
  STRING_OPERATORS,
} from './normalizeFilter.js';
import { isRecordObject } from './text.js';
import { FilterOperators, SearchModes, StringComparisons } from './wire.js';

type Given = Readonly<Record<string, unknown>>;
type Fields = readonly FieldDefinition[];

/** Whether the operator is the whole condition, and no value of it is read. */
function takesNoValue(op: string): boolean {
  return (
    isPresenceOperator(op as FilterOperatorName) ||
    NO_VALUE_OPERATORS.has(op) ||
    ownValue(CALENDAR_OP_TO_PRESET, op) !== undefined
  );
}

/**
 * The members an expression of `op` is read from, beside its field;
 * `undefined` for an operator no condition of a view has.
 */
function operandsOf(op: string): readonly string[] | undefined {
  if (op === FilterOperators.BEFORE_NOW || op === FilterOperators.AFTER_NOW)
    return ['offset'];
  if (takesNoValue(op) || op === FilterOperators.MATCH_ALL) return [];
  if (STRING_OPERATORS.has(op)) return ['value', 'stringComparison'];
  if (LIST_VALUE_OPERATORS.has(op) || ownValue(METADATA_OP_TO_KIND, op))
    return ['value', 'values'];
  if (
    ORDER_OPERATORS.has(op) ||
    op === FilterOperators.EQ ||
    op === FilterOperators.NE
  )
    return ['value'];
  switch (op) {
    case FilterOperators.BETWEEN:
      return ['lowerBound', 'upperBound'];
    case FilterOperators.RECENT_DAYS:
      return ['days'];
    case FilterOperators.ELEMENT_MATCH:
      return ['predicate'];
    case FilterOperators.DELETION:
      return ['state'];
    case FilterOperators.SEARCH:
      return ['query', 'fields', 'mode'];
    default:
      return undefined;
  }
}

/** Operands of an expression that a view's own condition holds as its value. */
const EXPRESSION_ONLY: readonly string[] = ['predicate', 'state', 'query'];

/** The members of each kind of date value (`DateTimeFilterValue`). */
const DATE_VALUE_MEMBERS: Readonly<Record<string, readonly string[]>> = {
  absolute: ['type', 'from', 'to', 'timeZone'],
  relative: ['type', 'amount', 'unit', 'direction'],
  preset: ['type', 'preset'],
};

/** Why a view holds none of these members, and what to write instead. */
const WHY: Readonly<Record<string, string>> = {
  offset:
    'it compares with now itself. Compare with a time instead, by gte or lte and a value',
  timeZone:
    'it reads days in the time zone of the viewer. Leave it out, or give the days as { type: "absolute", from, to, timeZone }',
  op: 'a condition is no group. Put it in one: { op, children: [ ... ] }',
  mode: 'a filter is put in force by "merge" or "replace"',
};

function unheld(member: string, on: string, why: string): string {
  return `The filter gives "${member}" ${on}, which a view cannot hold: ${why}. Nothing was changed.`;
}

/** Whether `value` says nothing: absent, or as an editor leaves it unfilled. */
function isNothing(value: unknown): boolean {
  const held = isRecordObject(value)
    ? (value.children ?? value.items ?? value)
    : value;
  return (
    held === undefined ||
    held === null ||
    held === '' ||
    (Array.isArray(held) && held.length === 0)
  );
}

/** Why `given` says more than `members`, naming the first that does. */
function beyondRefusal(
  given: Given,
  members: readonly string[],
  on: string,
): string | undefined {
  const beyond = Object.keys(given).find(
    key => !members.includes(key) && !isNothing(given[key]),
  );
  if (beyond === undefined) return undefined;
  const why = ownValue(WHY, beyond) ?? `it reads ${members.join(', ')} alone`;
  return unheld(beyond, on, why);
}

/**
 * Why a date value cannot be held as written: a window from now or of the
 * calendar is read in the viewer's zone, and only an absolute one names its
 * own.
 */
export function dateValueRefusal(
  value: unknown,
  where: string,
): string | undefined {
  if (!isRecordObject(value)) return undefined;
  // A value with no type is read as an absolute one, by its `from`.
  const type = value.type ?? ('from' in value ? 'absolute' : undefined);
  const members = ownValue(DATE_VALUE_MEMBERS, String(type));
  return members && beyondRefusal(value, members, where);
}

/**
 * How `field` compares text or searches, by the expression's names. The
 * defaults are the engine's, which none of its entries exports; what the
 * source is asked in `test/view/filterMembersHeldOrRefused.test.ts` holds
 * them to it. Of a kind a host adds nothing is known.
 */
function ownMembersOf(field: FieldDefinition): Given {
  if (field.kind === 'string')
    return {
      stringComparison:
        field.stringComparison ?? StringComparisons.CASE_INSENSITIVE,
    };
  if (field.kind === 'search')
    return {
      fields: field.searchFields ?? [],
      mode: field.searchMode ?? SearchModes.TERMS,
    };
  return {};
}

function isSame(given: unknown, own: unknown): boolean {
  return Array.isArray(given) && Array.isArray(own)
    ? given.every(item => own.includes(item)) &&
        own.every(item => given.includes(item))
    : given === own;
}

/** Why a member the view holds at the field's own value alone is given another. */
function ownMemberRefusal(
  given: Given,
  field: FieldDefinition,
  on: string,
): string | undefined {
  const own = ownMembersOf(field);
  const other = ['stringComparison', 'fields', 'mode'].find(
    key =>
      given[key] !== undefined &&
      given[key] !== null &&
      !isSame(given[key], own[key]),
  );
  return other === undefined
    ? undefined
    : unheld(
        other,
        on,
        `it is the field's own to say${isNothing(own[other]) ? '' : `, ${String(own[other])}`}. Leave it out`,
      );
}

/**
 * Why a condition cannot be held as written: a member beyond `members`, one
 * value given twice, or a member the view holds at one value alone.
 */
function conditionRefusal(
  given: Given,
  op: string,
  field: FieldDefinition | undefined,
  members: readonly string[],
  on: string,
): string | undefined {
  const beyond = beyondRefusal(given, members, on);
  if (beyond) return beyond;
  if (!isNothing(given.offset) && !isZeroDuration(given.offset))
    return unheld('offset', on, WHY.offset);
  const again = ['values', 'lowerBound', 'upperBound', 'days'].find(
    key => !isNothing(given[key]),
  );
  if (!isNothing(given.value) && again !== undefined)
    return unheld('value', on, `"${again}" gives it too. Give one of them`);
  if (!field) return undefined;
  const own = ownMemberRefusal(given, field, on);
  if (own) return own;
  if (op === FilterOperators.ELEMENT_MATCH)
    return nodeRefusal(
      given.predicate ?? given.value,
      // An element's field is named from inside the array, or from outside.
      (field.elements ?? []).flatMap(element => [
        element,
        { ...element, name: `${field.name}.${element.name}` },
      ]),
    );
  return isDateField(field) && op !== FilterOperators.EXPRESSION
    ? dateValueRefusal(given.value, `in the value ${on}`)
    : undefined;
}

/** A condition as a view writes it, `{ field, operator, value }`. */
function leafRefusal(
  leaf: Given & { readonly field: string; readonly operator: string },
  fields: Fields,
): string | undefined {
  const { op, logic, ...given } = leaf;
  const { field: name, operator } = leaf;
  const on = `on "${name}" (${operator})`;
  // "All of" and "any of" one condition is that condition; "none of" is not.
  const said: readonly unknown[] = [
    FilterOperators.AND,
    FilterOperators.OR,
    operator,
  ];
  if (
    [op, logic].some(
      group =>
        !isNothing(group) &&
        !said.includes(typeof group === 'string' ? group.toLowerCase() : group),
    )
  )
    return unheld('op', on, WHY.op);
  const operands = (operandsOf(operator) ?? []).filter(
    member => !EXPRESSION_ONLY.includes(member),
  );
  return conditionRefusal(
    given,
    operator,
    fields.find(field => field.name === name),
    [
      'field',
      'operator',
      ...operands,
      ...(takesNoValue(operator) && given.value !== true ? [] : ['value']),
    ],
    on,
  );
}

/** A condition as Wow's expression writes it, `{ op, field, ...operands }`. */
function expressionRefusal(
  given: Given,
  op: string,
  fields: Fields,
): string | undefined {
  const operands = operandsOf(op);
  if (!operands)
    return unheld(op, 'as an operator', 'none of its conditions has it');
  // An operator that names no field is read as the view's field of its kind.
  const kind =
    ownValue(METADATA_OP_TO_KIND, op) ??
    (op === FilterOperators.DELETION || op === FilterOperators.SEARCH
      ? op
      : undefined);
  const field = fields.find(entry =>
    kind ? entry.kind === kind : entry.name === given.field,
  );
  const named =
    op !== FilterOperators.MATCH_ALL &&
    (!kind || !field || field.name === given.field);
  return conditionRefusal(
    given,
    op,
    field,
    [
      'op',
      ...(named ? ['field'] : []),
      ...operands,
      ...(takesNoValue(op) && given.value === true ? ['value'] : []),
    ],
    typeof given.field === 'string'
      ? `on "${given.field}" (${op})`
      : `on "${op}"`,
  );
}

/** Whether a node says no condition: match-all, or all of nothing else. */
function isMatchAll(node: unknown): boolean {
  if (!isRecordObject(node)) return false;
  if (node.op === FilterOperators.MATCH_ALL) return true;
  const nested = conditionsOf(node);
  return (
    nested.length > 0 &&
    (node.op ?? node.logic ?? FilterOperators.AND) === FilterOperators.AND &&
    nested.every(isMatchAll)
  );
}

function conditionsOf(group: Given): readonly unknown[] {
  return NESTS.flatMap(key => {
    const nested = group[key];
    return Array.isArray(nested) ? (nested as unknown[]) : [];
  });
}

/** Why a node, or one below it, cannot be held as written. */
function nodeRefusal(node: unknown, fields: Fields): string | undefined {
  if (!isRecordObject(node)) return undefined;
  if (typeof node.field === 'string') {
    if (typeof node.operator === 'string')
      return leafRefusal(node as Parameters<typeof leafRefusal>[0], fields);
    // Neither form: its reader says that it cannot be read.
    if (typeof node.op !== 'string') return undefined;
  }
  if (
    typeof node.op === 'string' &&
    !GROUP_OPS.has(node.op.toLowerCase()) &&
    !NESTS.some(key => node[key] !== undefined)
  )
    return expressionRefusal(node, node.op, fields);
  const beyond = beyondRefusal(node, ['op', 'logic', ...NESTS], 'on a group');
  if (beyond) return beyond;
  const op = node.op ?? node.logic ?? FilterOperators.AND;
  for (const child of conditionsOf(node)) {
    if (op !== FilterOperators.AND && isMatchAll(child))
      return unheld(
        FilterOperators.MATCH_ALL,
        `under "${String(op)}"`,
        'it has no condition that every record meets, and would drop this one',
      );
    const refused = nodeRefusal(child, fields);
    if (refused) return refused;
  }
  return undefined;
}

/**
 * Why a filter input cannot be put in force as written: it cannot be read as
 * one meaning (`filterShapeRefusal`), or it says, at any depth, what a view's
 * filter over `fields` does not hold. `undefined` where neither is found.
 */
export function filterInputRefusal(
  input: unknown,
  fields: Fields,
): string | undefined {
  const shape = filterShapeRefusal(input);
  if (shape) return shape;
  const read = lowerGroupOps(input);
  if (!isRecordObject(read)) return undefined;
  // How a filter is put in force stands beside it, and is no part of it.
  const { mode, ...filter } = read;
  return nodeRefusal(
    mode === 'merge' || mode === 'replace' ? filter : read,
    fields,
  );
}

/** The fields an analysis's filters are read on, its elements being `elements`. */
export function entryFilterFields(
  definition: DataViewDefinition,
  elements: unknown,
): {
  readonly metrics: Fields;
  readonly element: (at: number) => Fields;
} {
  const scope =
    definition.analysis &&
    analysisScope(definition, definition.analysis, {
      elements: (Array.isArray(elements) ? elements : []).filter(
        (entry: unknown): entry is { path: string } =>
          isRecordObject(entry) && typeof entry.path === 'string',
      ),
    });
  return {
    metrics: scope ? [...scope.fields.values()] : definition.fields,
    element: at => [...(scope?.elements[at]?.fields.values() ?? [])],
  };
}

/** Why a filter of analysis elements or metrics cannot be put in force, if so. */
export function entryFiltersRefusal(
  elements: unknown,
  metrics: unknown,
  fields: ReturnType<typeof entryFilterFields>,
): string | undefined {
  const refusals = (list: unknown, on: (at: number) => Fields) =>
    (Array.isArray(list) ? list : []).map((entry: unknown, at) =>
      isRecordObject(entry)
        ? filterInputRefusal(entry.filter, on(at))
        : undefined,
    );
  return [
    ...refusals(elements, fields.element),
    ...refusals(metrics, () => fields.metrics),
  ].find(found => found !== undefined);
}
