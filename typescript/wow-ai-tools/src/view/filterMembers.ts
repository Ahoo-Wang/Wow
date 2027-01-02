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
  FieldKindRegistry,
} from '@ahoo-wang/wow-view-engine';
import { analysisScope } from '@ahoo-wang/wow-view-engine/spi';
import { ownValue } from '../core/ownKeys.js';
import { isZeroDuration } from '../core/zeroDuration.js';
import { elementFieldsOf } from './definitionFields.js';
import {
  filterShapeRefusal,
  GROUP_OPS,
  lowerGroupOps,
  NESTS,
} from './filterInputShape.js';
import { blankConditionRefusal } from './filterShape.js';
import {
  isDateField,
  isPeriodUnit,
  periodToPreset,
} from './normalizeDateValue.js';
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

function each(
  ops: Iterable<string>,
  ...members: readonly string[]
): Record<string, readonly string[]> {
  return Object.fromEntries([...ops].map(op => [op, members]));
}

/**
 * What an expression of each operator is read from, beside its field. An
 * operator that is not here makes no condition of a view.
 */
const OPERANDS: Readonly<Record<string, readonly string[]>> = {
  ...each([
    FilterOperators.MATCH_ALL,
    FilterOperators.IS_NULL,
    FilterOperators.IS_NOT_NULL,
    FilterOperators.EXISTS,
    FilterOperators.NOT_EXISTS,
    ...NO_VALUE_OPERATORS,
  ]),
  [FilterOperators.PERIOD]: ['unit', 'offset'],
  ...each([FilterOperators.BEFORE_NOW, FilterOperators.AFTER_NOW], 'offset'),
  ...each(
    [FilterOperators.EQ, FilterOperators.NE, ...ORDER_OPERATORS],
    'value',
  ),
  ...each(STRING_OPERATORS, 'value', 'stringComparison'),
  ...each(
    [...LIST_VALUE_OPERATORS, ...Object.keys(METADATA_OP_TO_KIND)],
    'value',
    'values',
  ),
  [FilterOperators.BETWEEN]: ['lowerBound', 'upperBound'],
  [FilterOperators.RECENT_DAYS]: ['days'],
  [FilterOperators.ELEMENT_MATCH]: ['predicate'],
  [FilterOperators.DELETION]: ['state'],
  [FilterOperators.SEARCH]: ['query', 'fields', 'mode'],
};

/** Operands that a view's own condition, `{ field, operator, value }`, has not. */
const EXPRESSION_ONLY: readonly string[] = ['predicate', 'state', 'query'];

/** Operands that are the condition's value by another name. */
const VALUE_NAMES: readonly string[] = [
  'values',
  'lowerBound',
  'upperBound',
  'days',
  'unit',
  'offset',
];

/** The kind of the view's field that an operator naming none is read on. */
const KIND_OF: Readonly<Record<string, FieldDefinition['kind']>> = {
  ...METADATA_OP_TO_KIND,
  [FilterOperators.DELETION]: 'deletion',
  [FilterOperators.SEARCH]: 'search',
};

/** The members of each kind of date value (`DateTimeFilterValue`). */
const DATE_VALUE_MEMBERS: Readonly<Record<string, readonly string[]>> = {
  absolute: ['type', 'from', 'to', 'timeZone'],
  relative: ['type', 'amount', 'unit', 'direction'],
  preset: ['type', 'preset'],
};

/** The members of the time between two fields (`DurationFilterValue`). */
const DURATION_MEMBERS: readonly string[] = [
  'from',
  'comparison',
  'value',
  'unit',
];

const NO_GROUP =
  'a condition is no group. Put it in one: { op, children: [ ... ] }';

/** Why a view holds none of these members, and what to write instead. */
const WHY: Readonly<Record<string, string>> = {
  offset:
    'it compares with now itself. Compare with a time instead, by gte or lte and a value',
  timeZone:
    'it reads days in the time zone of the viewer. Leave it out, or name the day by gte or lte, or by gt or lt in an expression ({ op, field, value }), with { type: "absolute", from, timeZone }, or the days by between with a "to" as well',
  op: NO_GROUP,
  logic: NO_GROUP,
  mode: 'the whole filter alone says how it is put in force, by "merge" or "replace"',
};

function unheld(member: string, on: string, why: string): string {
  return `The filter gives "${member}" ${on}, which a view cannot hold: ${why}. Nothing was changed.`;
}

/** Whether `value` says nothing: absent, or as an editor leaves it unfilled. */
function isNothing(value: unknown): boolean {
  const held = isRecordObject(value)
    ? (value.children ?? value.items ?? value)
    : (value ?? '');
  return held === '' || (Array.isArray(held) && held.length === 0);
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
  return beyond === undefined
    ? undefined
    : unheld(
        beyond,
        on,
        ownValue(WHY, beyond) ?? `it reads ${members.join(', ')} alone`,
      );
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
 * Why a date value cannot be compared by `op`: it gives a second end, which
 * a bound does not read. The same end given twice is that one.
 */
function secondEndRefusal(
  op: string,
  value: unknown,
  on: string,
): string | undefined {
  if (!ORDER_OPERATORS.has(op)) return undefined;
  const [from, to] = Array.isArray(value)
    ? (value as readonly unknown[])
    : isRecordObject(value)
      ? [value.from, value.to]
      : [];
  return isNothing(from) || isNothing(to) || from === to
    ? undefined
    : `The value ${on} gives two ends, and ${op} compares with one alone: give both to the operator "between", or leave one out. Nothing was changed.`;
}

/**
 * Why the time between two fields cannot be held as written. A value that
 * compares nothing is no such time, and validation's to refuse.
 */
function durationRefusal(value: unknown, where: string): string | undefined {
  if (!isRecordObject(value) || value.comparison === undefined)
    return undefined;
  // Elapsed time has no zone, so what `WHY` says of one does not hold here.
  const beyond = Object.keys(value).find(
    key => !DURATION_MEMBERS.includes(key) && !isNothing(value[key]),
  );
  return beyond === undefined
    ? undefined
    : unheld(
        beyond,
        where,
        'the time between two fields reads from, comparison, value and unit alone, a day being 24 hours. For a second bound give a second condition',
      );
}

/**
 * How `field` compares text and searches, by the members of an expression
 * that say it: the view holds them at these values alone. The defaults are
 * the engine's, which none of its entries exports; what the source is asked
 * in `test/view/filterMembersHeldOrRefused.test.ts` holds them to it. Of a
 * kind a host adds nothing is known.
 */
const OWN: Readonly<
  Record<string, (field: FieldDefinition) => string | readonly string[]>
> = {
  stringComparison: field =>
    field.kind === 'string'
      ? (field.stringComparison ?? StringComparisons.CASE_INSENSITIVE)
      : '',
  fields: field => field.searchFields ?? [],
  mode: field =>
    field.kind === 'search' ? (field.searchMode ?? SearchModes.TERMS) : '',
};

/** A name, or a list of names in any order, as one text. */
function named(value: unknown): string {
  return Array.isArray(value) ? [...value].sort().join(', ') : String(value);
}

/** Why a member the view holds at one value alone is given another. */
function otherRefusal(
  op: string,
  given: Given,
  field: FieldDefinition | undefined,
  on: string,
): string | undefined {
  if (op === FilterOperators.PERIOD) {
    if (periodToPreset(given.unit, given.offset) === undefined) {
      const badMember = isPeriodUnit(given.unit) ? 'offset' : 'unit';
      return unheld(
        badMember,
        on,
        'a view calendar preset supports day, week, month or year with offset -1, 0 or 1 (and -2 for day)',
      );
    }
  } else if (!isNothing(given.offset) && !isZeroDuration(given.offset)) {
    return unheld('offset', on, WHY.offset);
  }
  if (!field) return undefined;
  for (const [member, ownOf] of Object.entries(OWN)) {
    const value = given[member] ?? undefined;
    const own = named(ownOf(field));
    if (value !== undefined && named(value) !== own)
      return unheld(
        member,
        on,
        `it is the field's own to say${own && `, ${own}`}. Leave it out`,
      );
  }
  return undefined;
}

/**
 * Why a condition cannot be held as written, `inTree` as a view writes it
 * (`{ field, operator, value }`), else as Wow's expression does
 * (`{ op, field, ...operands }`): a member that is not read, a value given
 * twice, or a member the view holds at another value.
 */
function conditionRefusal(
  given: Given,
  inTree: boolean,
  fields: Fields,
): string | undefined {
  const op = String(inTree ? given.operator : given.op);
  const operands = ownValue(OPERANDS, op) ?? (inTree ? ['value'] : undefined);
  if (!operands)
    return unheld(
      op,
      'as an operator',
      op === FilterOperators.EXPRESSION
        ? 'it compares the time between two fields alone. Write { field, operator: "expression", value: { from, comparison, value, unit } }'
        : 'none of its conditions has it. Use one of the operators view_inspect(include: ["schema"]) lists for the field',
    );
  const kind = inTree ? undefined : ownValue(KIND_OF, op);
  const field = fields.find(entry =>
    kind ? entry.kind === kind : entry.name === given.field,
  );
  const on =
    typeof given.field === 'string'
      ? `on "${given.field}" (${op})`
      : `on "${op}"`;
  const readsField = kind
    ? !field || field.name === given.field
    : inTree || op !== FilterOperators.MATCH_ALL;
  // Presence, a calendar window or now is the whole condition.
  const isWhole = operands.every(member => member === 'offset');
  const readsValue = isWhole
    ? given.value === true
    : (inTree || operands.includes('value')) &&
      !operands.some(
        member => VALUE_NAMES.includes(member) && !isNothing(given[member]),
      );
  // "All of" and "any of" one condition is that condition; "none of" is not.
  const saysOne = (key: string) =>
    [FilterOperators.AND, FilterOperators.OR, op].includes(
      String(given[key]).toLowerCase(),
    );
  const members = [
    ...(readsField ? ['field'] : []),
    ...(inTree ? ['operator', ...['op', 'logic'].filter(saysOne)] : ['op']),
    ...(readsValue ? ['value'] : []),
    ...operands.filter(
      member =>
        member !== 'value' && !(inTree && EXPRESSION_ONLY.includes(member)),
    ),
  ];
  const refused =
    beyondRefusal(given, members, on) ?? otherRefusal(op, given, field, on);
  // A field the view has not is validation's to refuse.
  if (refused || !field) return refused;
  if (op === FilterOperators.ELEMENT_MATCH)
    return nodeRefusal(given.predicate ?? given.value, elementFieldsOf(field));
  if (!isDateField(field)) return undefined;
  const where = `in the value ${on}`;
  return op === FilterOperators.EXPRESSION
    ? durationRefusal(given.value, where)
    : (dateValueRefusal(given.value, where) ??
        secondEndRefusal(op, given.value, on));
}

function conditionsOf(group: Given): readonly unknown[] {
  return NESTS.map(key => group[key]).find(Array.isArray) ?? [];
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

/** Why a node, or one below it, cannot be held as written. */
function nodeRefusal(node: unknown, fields: Fields): string | undefined {
  if (!isRecordObject(node)) return undefined;
  const { op } = node;
  const namesField = typeof node.field === 'string';
  const inTree = namesField && typeof node.operator === 'string';
  // Neither form of a condition: its reader says that it cannot be read.
  if (namesField && !inTree && typeof op !== 'string') return undefined;
  if (
    inTree ||
    (typeof op === 'string' &&
      !GROUP_OPS.has(op.toLowerCase()) &&
      !NESTS.some(key => node[key] !== undefined))
  )
    return conditionRefusal(node, inTree, fields);
  const beyond = beyondRefusal(node, ['op', 'logic', ...NESTS], 'on a group');
  if (beyond) return beyond;
  const group = op ?? node.logic ?? FilterOperators.AND;
  for (const child of conditionsOf(node)) {
    const refused =
      group !== FilterOperators.AND && isMatchAll(child)
        ? unheld(
            FilterOperators.MATCH_ALL,
            `under "${String(group)}"`,
            'it has no condition that every record meets, and would drop this one. With it an "or" matches every record and a "nor" none: take the group out, or this out of it',
          )
        : nodeRefusal(child, fields);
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

type EntryFields = ReturnType<typeof entryFilterFields>;

/**
 * What `judge` first refuses of the filters a view's configuration holds:
 * the view's own, its elements' and its metrics'.
 */
function filtersRefusal(
  definition: DataViewDefinition,
  config: Given,
  entryFields: EntryFields,
  judge: (filter: unknown, fields: Fields) => string | undefined,
): string | undefined {
  const entries = (list: unknown, on: (at: number) => Fields) =>
    (Array.isArray(list) ? list : []).map((entry: unknown, at) =>
      isRecordObject(entry) ? judge(entry.filter, on(at)) : undefined,
    );
  return [
    judge(config.filter, definition.fields),
    ...entries(config.elements, entryFields.element),
    ...entries(config.metrics, () => entryFields.metrics),
  ].find(refused => refused !== undefined);
}

/** Why a filter of a view's configuration cannot be put in force as written. */
export function configFiltersRefusal(
  definition: DataViewDefinition,
  config: Given,
  entryFields = entryFilterFields(definition, config.elements),
): string | undefined {
  return filtersRefusal(definition, config, entryFields, filterInputRefusal);
}

/** Why a filter of a view's configuration, as normalized, holds a blank condition. */
export function configBlankRefusal(
  definition: DataViewDefinition,
  config: Given,
  kinds: FieldKindRegistry,
  entryFields = entryFilterFields(definition, config.elements),
): string | undefined {
  return filtersRefusal(definition, config, entryFields, (filter, fields) =>
    blankConditionRefusal(filter, fields, kinds),
  );
}
