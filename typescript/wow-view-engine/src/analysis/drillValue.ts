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
import { isBlankLeafValue, type FieldKindRegistry } from '../filter/index.js';
import type { DrillContext } from './drill.js';

/*
 * One group of a `TERMS` dimension as the one condition that selects it, in
 * the operators its field's kind understands (`drill.ts` has the other
 * dimensions, and what is asked of them together).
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
 * filled in yet, which is dropped, and every record is answered (#10406). A
 * field that does not offer it refuses the view, in sight.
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
      ? { field: name, operator: FilterOperators.IS_EMPTY_STRING, value: null }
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
