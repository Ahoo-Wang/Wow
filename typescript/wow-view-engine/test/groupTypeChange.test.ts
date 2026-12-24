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
 * A dimension changed to another type leaves nothing behind that only its old
 * type reads: a fill, a unit, a band or a sentinel nobody sees any more was
 * saved with the view, and read by whatever asked for the member alone
 * (#10469). Its name, its label and what this version does not know stay.
 */

import {
  AggregationDatePart,
  AggregationDateUnit,
  AggregationGroupType,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import type { AnalysisGroup } from '../src/index.js';
import { questionEditing } from '../src/react/analysisEditing.js';
import { analysisConfig } from './fixtures.js';

const KEPT = { field: 'createdAt', alias: 'a', label: 'Mine', later: { x: 1 } };
/** Each type with every setting it has, as a definition written by hand may offer them all on one field. */
const SETTINGS = {
  [AggregationGroupType.TERMS]: { missingKey: '(none)' },
  [AggregationGroupType.HISTOGRAM]: { interval: 5 },
  [AggregationGroupType.DATE_HISTOGRAM]: {
    unit: AggregationDateUnit.MONTH,
    dense: true,
    timeZone: 'Asia/Kathmandu',
  },
  [AggregationGroupType.DATE_PART]: {
    part: AggregationDatePart.DAY_OF_WEEK,
    dense: true,
    timeZone: 'Asia/Kathmandu',
  },
} as const;
type Type = keyof typeof SETTINGS;
const TYPES = Object.keys(SETTINGS) as Type[];
const DATED: readonly Type[] = [
  AggregationGroupType.DATE_HISTOGRAM,
  AggregationGroupType.DATE_PART,
];

/** The first group of a question after `patch`. */
function changed(group: object, patch: object): unknown {
  let groups: unknown[] = [];
  questionEditing({
    reshape: update => {
      groups = update(
        analysisConfig({ groups: [group as AnalysisGroup] }),
      )!.groups;
    },
    edit: () => {},
    scope: null,
  }).updateGroup(0, patch);
  return groups[0];
}

describe('a dimension changed', () => {
  it.each(
    TYPES.flatMap(from =>
      TYPES.filter(to => to !== from).map((to): [Type, Type] => [from, to]),
    ),
  )('from %s to %s keeps nothing of the old type', (from, to) => {
    // As the tray builds the new one (`groupOfType`): no zone, no fill.
    const { type, ...asked } = {
      type: to,
      field: 'createdAt',
      alias: 'a',
      ...(to === AggregationGroupType.TERMS
        ? SETTINGS[AggregationGroupType.TERMS]
        : to === AggregationGroupType.HISTOGRAM
          ? SETTINGS[AggregationGroupType.HISTOGRAM]
          : to === AggregationGroupType.DATE_HISTOGRAM
            ? { unit: AggregationDateUnit.DAY }
            : { part: AggregationDatePart.HOUR_OF_DAY }),
    };
    expect(
      changed({ ...KEPT, type: from, ...SETTINGS[from] }, { type, ...asked }),
    ).toEqual({
      ...KEPT,
      type,
      ...asked,
      // Both read it, and a day is cut in the same zone as before.
      ...(DATED.includes(from) && DATED.includes(to)
        ? { timeZone: 'Asia/Kathmandu' }
        : {}),
    });
  });

  it('in one setting of its type keeps every other', () => {
    const group = {
      ...KEPT,
      type: AggregationGroupType.DATE_HISTOGRAM,
      ...SETTINGS[AggregationGroupType.DATE_HISTOGRAM],
    };
    expect(changed(group, { unit: AggregationDateUnit.YEAR })).toEqual({
      ...group,
      unit: AggregationDateUnit.YEAR,
    });
  });
});
