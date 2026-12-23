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
 * for (#10524). What else a part of a view's configuration holds is the
 * engine's to judge.
 */

import type { AnalysisMetric } from '@ahoo-wang/wow-view-engine';
import type { ToolJsonObject } from '../core/contract.js';
import { stableFingerprint } from '../core/snapshots.js';
import { type CallPart, unreadRefusal } from '../core/unreadArguments.js';
import { GROUP_OPS, NESTS } from './filterInputShape.js';
import { isNothing } from './filterMembers.js';
import { isRecordObject, toolError } from './text.js';
import { AggregationMetricTypes, FilterOperators } from './wire.js';
import { entriesOf } from './withheldConditions.js';

/** The names a filter is given under: its own, and those of its conditions. */
export const FILTER_NAMES: readonly string[] = [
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

const OWN_FILTER = 'write it as its "filter", { op, children: [ ... ] }';

/** A part of a call that may hold a filter, and whether its `filter` is read. */
export interface FilterPlace {
  /** As the call spells it: `analysis.metrics[0]`. */
  readonly name: string;
  readonly given: unknown;
  readonly isRead?: boolean;
  /** Where the filter belongs, if it is not the view's. */
  readonly belongs?: string;
  /** The metrics the view holds already, where the tool has them at hand. */
  readonly held?: readonly AnalysisMetric[];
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

/** An expression of a metric and those it is made of, none of which reads a filter. */
function expressionsOf(name: string, given: unknown): FilterPlace[] {
  if (!isRecordObject(given)) return [];
  return [
    {
      name,
      given,
      belongs:
        'an expression has none, so write it as the "filter" of a metric, and compute from that metric',
    },
    ...['left', 'right'].flatMap(side =>
      expressionsOf(`${name}.${side}`, given[side]),
    ),
  ];
}

/**
 * A metric, and its expression. A derived metric reads no filter, but a view
 * may hold one from before the metric was derived, and shows it: sent back
 * as it is held, it says nothing new.
 */
function metricPlaces(
  name: string,
  given: unknown,
  held: readonly AnalysisMetric[] | undefined,
): FilterPlace[] {
  if (!isRecordObject(given)) return [];
  // A stored view may hold anything where its metrics stand.
  const own = entriesOf(held).find(metric => metric.alias === given.alias);
  const isRead =
    given.type !== AggregationMetricTypes.DERIVED ||
    (own !== undefined &&
      'filter' in own &&
      stableFingerprint(own.filter) === stableFingerprint(given.filter));
  return [
    {
      name,
      given,
      isRead,
      belongs: isRead
        ? OWN_FILTER
        : 'leave it out, since a derived metric reads none and it changes nothing; or, if it was meant, give it to the metrics this one is computed from',
    },
    ...expressionsOf(`${name}.expression`, given.expression),
  ];
}

/** The parts of a view's configuration that may hold a filter. */
function partsOf({ name, given, held }: FilterPlace): FilterPlace[] {
  if (!isRecordObject(given)) return [];
  return Object.entries(given)
    .filter(
      // A `having` compares metrics, and writes its conditions as operands.
      ([member]) => member !== 'having' && !FILTER_NAMES.includes(member),
    )
    .flatMap(([member, value]) =>
      (Array.isArray(value) ? value : [value]).flatMap((part: unknown, at) => {
        const place = `${name}.${member}${Array.isArray(value) ? `[${at}]` : ''}`;
        if (member === 'metrics') return metricPlaces(place, part, held);
        return member === 'elements'
          ? [{ name: place, given: part, isRead: true, belongs: OWN_FILTER }]
          : [{ name: place, given: part }];
      }),
    );
}

/** What is read of `place`: whatever it holds but a filter that no tool reads there. */
function partOf(place: FilterPlace, belongs: string): CallPart {
  return {
    name: place.name,
    given: place.given,
    reads: (member, value) =>
      !FILTER_NAMES.includes(member) ||
      (member === 'filter' && place.isRead === true) ||
      holdsNone(value),
    instead: () => place.belongs ?? belongs,
  };
}

/** The parts of a view's configuration below `config`, as far as a filter goes. */
export function filterPartsIn(
  config: FilterPlace,
  belongs: string,
): CallPart[] {
  return partsOf(config).map(place => partOf(place, belongs));
}

/**
 * Why `asked` gives a filter where none is read: `around` are the parts of the
 * call beside the view's configuration, `config` the configuration itself,
 * and `belongs` says where the view's filter is read.
 */
export function misplacedFilterRefusal(
  asked: string,
  belongs: string,
  around: readonly FilterPlace[],
  config: FilterPlace,
): ToolJsonObject | undefined {
  const refused = unreadRefusal(asked, [
    ...[...around, config].map(place => partOf(place, belongs)),
    ...filterPartsIn(config, belongs),
  ]);
  return refused === undefined
    ? undefined
    : toolError('invalid_arguments', refused);
}
