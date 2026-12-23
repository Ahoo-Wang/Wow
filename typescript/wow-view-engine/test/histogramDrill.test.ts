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

import { describe, expect, it } from 'vitest';
import {
  AggregationDateUnit,
  AggregationGroupType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { drillConditions } from '../src/analysis/index.js';
import {
  crossDatasetDrillConditions,
  drillSpan,
} from '../src/analysis/drill.js';
import {
  builtinFieldKindRegistry,
  compileFilter,
} from '../src/filter/index.js';
import type { FieldDefinition } from '../src/model/index.js';
import { memorySource } from '../src/testing/index.js';
import { analysisConfig } from './fixtures.js';

const SHANGHAI = 'Asia/Shanghai';
const context = { timeZone: SHANGHAI };

const FIELDS: FieldDefinition[] = [
  { name: 'amount', label: 'Amount', kind: 'number' },
  { name: 'createdAt', label: 'Created', kind: 'dateTime' },
];

const bandConfig = (interval: number) =>
  analysisConfig({
    groups: [
      {
        alias: 'band',
        field: 'amount',
        type: AggregationGroupType.HISTOGRAM,
        interval,
      },
    ],
  });

describe('HISTOGRAM drill decimal upper bounds (#10772)', () => {
  it('adds decimal intervals without binary drift across bands, signs, and entry points', () => {
    const conditions = drillConditions(
      bandConfig(0.1),
      FIELDS,
      builtinFieldKindRegistry,
      { band: 0.2, orders: 1 },
      context,
    );
    expect(conditions).toEqual([
      { field: 'amount', operator: FilterOperator.GTE, value: 0.2 },
      { field: 'amount', operator: FilterOperator.LT, value: 0.3 },
    ]);

    // Every one of the first 100 bands across decimal intervals ends at the exact next edge.
    for (const interval of [0.1, 0.2, 0.05, 0.01, 0.25, 0.5]) {
      const config = bandConfig(interval);
      for (let i = 0; i < 100; i += 1) {
        const key = Number((i * interval).toFixed(6));
        const expectedUpper = Number(((i + 1) * interval).toFixed(6));
        const drilled = drillConditions(
          config,
          FIELDS,
          builtinFieldKindRegistry,
          { band: key },
          context,
        );
        expect(drilled).toEqual([
          { field: 'amount', operator: FilterOperator.GTE, value: key },
          {
            field: 'amount',
            operator: FilterOperator.LT,
            value: expectedUpper,
          },
        ]);
      }
    }

    // Negative bands and small scientific-notation bands stay exact too.
    expect(
      drillConditions(
        bandConfig(0.1),
        FIELDS,
        builtinFieldKindRegistry,
        { band: -0.3 },
        context,
      ),
    ).toEqual([
      { field: 'amount', operator: FilterOperator.GTE, value: -0.3 },
      { field: 'amount', operator: FilterOperator.LT, value: -0.2 },
    ]);
    expect(
      drillConditions(
        bandConfig(2e-7),
        FIELDS,
        builtinFieldKindRegistry,
        { band: 1e-7 },
        context,
      ),
    ).toEqual([
      { field: 'amount', operator: FilterOperator.GTE, value: 1e-7 },
      { field: 'amount', operator: FilterOperator.LT, value: 3e-7 },
    ]);

    // An exact-number field keeps the upper bound's exact digits when key + interval crosses 2^53.
    const exactFields: FieldDefinition[] = [
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        exactNumbers: 'integer',
      },
    ];
    expect(
      drillConditions(
        bandConfig(3),
        exactFields,
        builtinFieldKindRegistry,
        { band: 9007199254740990 },
        context,
      ),
    ).toEqual([
      {
        field: 'amount',
        operator: FilterOperator.GTE,
        value: 9007199254740990,
      },
      {
        field: 'amount',
        operator: FilterOperator.LT,
        value: '9007199254740993',
      },
    ]);

    // Sibling entry points (`drillSpan`, `crossDatasetDrillConditions`) share the exact upper bound.
    const dayStart = Date.parse('2026-08-31T16:00:00.000Z');
    const dayNext = Date.parse('2026-09-01T16:00:00.000Z');
    const spanned = drillSpan(
      analysisConfig({
        groups: [
          {
            alias: 'day',
            field: 'createdAt',
            type: AggregationGroupType.DATE_HISTOGRAM,
            unit: AggregationDateUnit.DAY,
            timeZone: SHANGHAI,
          },
          {
            alias: 'band',
            field: 'amount',
            type: AggregationGroupType.HISTOGRAM,
            interval: 0.1,
          },
        ],
      }),
      FIELDS,
      builtinFieldKindRegistry,
      { day: dayStart, band: 0.2 },
      { day: dayNext, band: 0.2 },
      context,
    );
    expect(spanned?.[1]?.conditions).toEqual([
      { field: 'amount', operator: FilterOperator.GTE, value: 0.2 },
      { field: 'amount', operator: FilterOperator.LT, value: 0.3 },
    ]);

    const crossed = crossDatasetDrillConditions(
      bandConfig(0.1),
      FIELDS,
      FIELDS,
      builtinFieldKindRegistry,
      { band: 0.2 },
      context,
    );
    expect(crossed?.conditions).toEqual([
      { field: 'amount', operator: FilterOperator.GTE, value: 0.2 },
      { field: 'amount', operator: FilterOperator.LT, value: 0.3 },
    ]);

    // Invalid intervals or overflowing upper bounds yield null instead of NaN / Infinity.
    for (const badInterval of [0, -0.1, Number.NaN, Number.POSITIVE_INFINITY])
      expect(
        drillConditions(
          bandConfig(badInterval),
          FIELDS,
          builtinFieldKindRegistry,
          { band: 0.2 },
          context,
        ),
      ).toBeNull();
    expect(
      drillConditions(
        bandConfig(1e308),
        FIELDS,
        builtinFieldKindRegistry,
        { band: 1e308 },
        context,
      ),
    ).toBeNull();
  });

  it('lists only records inside the drilled 0.1 band when compiled and run over both band edges', async () => {
    const conditions = drillConditions(
      bandConfig(0.1),
      FIELDS,
      builtinFieldKindRegistry,
      { band: 0.2, orders: 1 },
      context,
    )!;
    const compiled = compileFilter(
      FIELDS,
      { op: 'and', children: conditions },
      builtinFieldKindRegistry,
      { now: new Date(0), timeZone: SHANGHAI },
    );
    const source = memorySource([
      { id: 'at-0.2', amount: 0.2 },
      { id: 'at-0.3', amount: 0.3 },
    ]);
    const page = await source.paged({ filter: compiled });
    expect(page.list.map(row => (row as { id: string }).id)).toEqual([
      'at-0.2',
    ]);
  });
});
