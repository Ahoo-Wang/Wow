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
 * A filter given where a tool reads none. It is refused by the name it was
 * given under and told where it belongs: passed over, a metric given a
 * `where` counts every record under the name of the number that was asked
 * for (#10524). What else a call gives and no tool reads is #10461.
 */

import type { ToolJsonObject } from '../core/contract.js';
import { GROUP_OPS, NESTS } from './filterInputShape.js';
import { isNothing } from './filterMembers.js';
import { isRecordObject, toolError } from './text.js';
import { AggregationMetricTypes, FilterOperators } from './wire.js';

/** The names a filter is given under: its own, and those of its conditions. */
const FILTER_NAMES: readonly string[] = [
  'filter',
  'filters',
  'where',
  ...NESTS,
];

/** What says no condition alone: a group's operator, or every record. */
const NO_CONDITION: ReadonlySet<string> = new Set([
  ...GROUP_OPS,
  FilterOperators.MATCH_ALL,
]);

/** A part of a call that may hold a filter, and whether its `filter` is read. */
export interface FilterPlace {
  /** As the call spells it: `analysis.metrics[0]`. */
  readonly name: string;
  readonly given: unknown;
  readonly isRead?: boolean;
  /** Where the filter belongs, if it is not the view's. */
  readonly belongs?: string;
}

/** Whether a filter holds no condition, so that nothing of it is lost. */
function holdsNone(filter: unknown): boolean {
  return (
    isNothing(filter) ||
    (isRecordObject(filter) &&
      Object.entries(filter).every(
        ([key, value]) =>
          isNothing(value) ||
          ((key === 'op' || key === 'logic') &&
            NO_CONDITION.has(String(value).toLowerCase())),
      ))
  );
}

/** The parts of a view's configuration, one level down, that may hold a filter. */
function partsOf({ name, given }: FilterPlace): FilterPlace[] {
  if (!isRecordObject(given)) return [];
  return Object.entries(given)
    .filter(
      // A `having` compares metrics, and writes its conditions as operands.
      ([member]) => member !== 'having' && !FILTER_NAMES.includes(member),
    )
    .flatMap(([member, value]) =>
      (Array.isArray(value) ? value : [value]).map(
        (part: unknown, at): FilterPlace => {
          const place = Array.isArray(value) ? `${member}[${at}]` : member;
          const isDerived =
            isRecordObject(part) &&
            part.type === AggregationMetricTypes.DERIVED;
          const isRead =
            member === 'elements' || (member === 'metrics' && !isDerived);
          return {
            name: `${name}.${place}`,
            given: part,
            isRead,
            belongs: isRead
              ? `write it as its "filter", { op, children: [ ... ] }`
              : member === 'metrics'
                ? 'a derived metric is computed from others, so give those the filter'
                : undefined,
          };
        },
      ),
    );
}

/**
 * Why a call gives a filter where none is read: `around` are the parts of the
 * call beside the view's configuration, `configs` the configuration itself,
 * and `belongs` says where the view's filter is read.
 */
export function misplacedFilterRefusal(
  belongs: string,
  around: readonly FilterPlace[],
  configs: readonly FilterPlace[],
): ToolJsonObject | undefined {
  for (const place of [...around, ...configs, ...configs.flatMap(partsOf)]) {
    const { given } = place;
    if (!isRecordObject(given)) continue;
    const name = FILTER_NAMES.find(
      key => !(key === 'filter' && place.isRead) && !holdsNone(given[key]),
    );
    if (name !== undefined)
      return toolError(
        'invalid_arguments',
        `The filter given as "${name}" of ${place.name} is not read there, and would be dropped: ${place.belongs ?? belongs}. Nothing was changed.`,
      );
  }
  return undefined;
}
