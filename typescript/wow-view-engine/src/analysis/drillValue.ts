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
  FilterOperators,
  type FieldDefinition,
  type FilterLeaf,
} from '../model/index.js';
import {
  isBlankFilter,
  isBlankLeafValue,
  validateFilter,
  type FieldKindRegistry,
} from '../filter/index.js';
import type { DrillContext, DrilledGroup } from './drill.js';

/*
 * One group of a `TERMS` dimension as the one condition that selects it, in
 * the operators its field's kind understands (`drill.ts` has the other
 * dimensions, and what is asked of them together), and a group's condition
 * as the field it is asked of takes it.
 */

/**
 * "This field has no value": `IS_NULL`, or `IS_EMPTY` for a kind of lists,
 * which offers that alone and asks it of an empty list and of none — both are
 * in the group.
 */
export function noValue(
  name: string,
  field: FieldDefinition,
  kinds: FieldKindRegistry,
): FilterLeaf {
  const offered = kinds.get(field.kind)?.operators ?? [];
  const lists =
    offered.includes(FilterOperators.IS_EMPTY) &&
    !offered.includes(FilterOperators.IS_NULL);
  return {
    field: name,
    operator: lists ? FilterOperators.IS_EMPTY : FilterOperators.IS_NULL,
    value: null,
  };
}

/**
 * "This field is this value", in the operator the field's kind understands:
 * `EQ` where the kind has it, otherwise the kind's one-of-these — an enum
 * only knows `IN`, a reference carries its label beside the id. The empty
 * string has an operator of its own: under `EQ` it reads as a condition not
 * filled in yet, which is dropped, and every record is answered (#10406).
 * Whether this field takes it is not asked here (`asTaken`).
 */
export function equal(
  name: string,
  value: unknown,
  field: FieldDefinition,
  kinds: FieldKindRegistry,
  context: DrillContext,
): FilterLeaf {
  const kind = kinds.get(field.kind);
  const scalar = value as string | number | boolean;
  if (kind?.operators.includes(FilterOperators.EQ))
    return scalar === '' &&
      isBlankLeafValue(scalar, FilterOperators.EQ, field, kind, kinds)
      ? { field: name, operator: FilterOperators.IS_EMPTY_STRING, value: '' }
      : { field: name, operator: FilterOperators.EQ, value: scalar };
  if (field.kind === 'reference')
    return {
      field: name,
      operator: FilterOperators.IN,
      value: {
        items: [{ id: scalar, label: labelOf(field, scalar, context) }],
      },
    };
  return { field: name, operator: FilterOperators.IN, value: [scalar] };
}

/** A reference id's label as `context` reads it now, else the id. */
function labelOf(
  field: FieldDefinition,
  id: string | number | boolean,
  context: DrillContext,
): string {
  return field.remote && typeof id !== 'boolean' && context.labelOf
    ? context.labelOf(field.remote, id)
    : String(id);
}

/**
 * Each of a group's conditions as the field it names among `fields` takes
 * it, or `null` where one is not taken: a group is asked for whole or not at
 * all. The one rule for a follow-up's own view, another view and another
 * dataset (#10512).
 */
export function allTaken(
  conditions: readonly FilterLeaf[],
  fields: readonly FieldDefinition[],
  kinds: FieldKindRegistry,
): FilterLeaf[] | null {
  const taken: FilterLeaf[] = [];
  for (const condition of conditions) {
    const as = asTaken(condition, fields, kinds);
    if (!as) return null;
    taken.push(as);
  }
  return taken;
}

/**
 * A condition as its field takes it: as written, else an `EQ` as the `IN` of
 * its one value, for a field whose definition offers that instead; `null`
 * where it takes neither. Judged as a view admits it (`validateFilter`), so
 * an option the field does not list counts as much as an operator it leaves
 * out. One the field would read as not filled in yet is not taken
 * either: it would be dropped, and every record answered.
 */
export function asTaken(
  condition: FilterLeaf,
  fields: readonly FieldDefinition[],
  kinds: FieldKindRegistry,
): FilterLeaf | null {
  const ways = [condition];
  if (condition.operator === FilterOperators.EQ)
    ways.push({
      ...condition,
      operator: FilterOperators.IN,
      value: [condition.value] as FilterLeaf['value'],
    });
  return (
    ways.find(leaf => {
      const tree = { op: FilterOperators.AND, children: [leaf] };
      return (
        !isBlankFilter(fields, tree, kinds) &&
        !validateFilter(fields, tree, kinds).some(
          found => found.severity === 'error',
        )
      );
    }) ?? null
  );
}

/**
 * The conditions of the groups pressed for another view, on the fields it
 * has too (`carries`), each as its field there takes it. One it takes in no
 * way goes along as it is, and the view opened says what it refuses: left
 * out, that view would show more than was pressed.
 */
export function groupsOnto(
  groups: readonly DrilledGroup[],
  carries: (field: string) => boolean,
  target: readonly FieldDefinition[],
  kinds: FieldKindRegistry,
): FilterLeaf[] {
  return groups.flatMap(({ group, conditions }) =>
    group.field !== undefined && carries(group.field)
      ? conditions.map(leaf => asTaken(leaf, target, kinds) ?? leaf)
      : [],
  );
}
