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
 * A metric a source sent as its exact text, in every family (#9149): a sum
 * is a number by its function, so every family draws `'3'` where it draws
 * `3`; an `ANY` is a field's own value, which may be a string field's
 * digits, so its text is drawn nowhere, as a null is not.
 */

import { AggregationMetricType } from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import type { AnalysisMetric, RecordData } from '../src/index.js';
import type { ChartFamily } from '../src/model/chart.js';
import { shapeChart } from '../src/analysis/chart.js';
import { FAMILY_RULES } from '../src/analysis/familyRules.js';
import { analysisConfig } from './fixtures.js';
import { CASES, sum, type Case } from './fixtures/chartFamilyCases.js';

/** The value of `field` any record holds, under `alias`. */
const any = (alias: string): AnalysisMetric => ({
  type: AggregationMetricType.ANY,
  alias,
  field: 'amount',
});

const shape = (
  entry: Case,
  rows: RecordData[],
  metric: (alias: string) => AnalysisMetric,
) =>
  shapeChart(
    analysisConfig({
      groups: entry.groups,
      metrics: entry.metrics.map(metric) as [
        AnalysisMetric,
        ...AnalysisMetric[],
      ],
      sort: [],
      chart: entry.chart,
    }),
    rows,
    undefined,
    { timeZone: 'UTC' },
  );

/** `rows` with the first row's `alias` written as `value`. */
const withFirst = (rows: RecordData[], alias: string, value: unknown) =>
  rows.map((row, at) => (at === 0 ? { ...row, [alias]: value } : row));

const rowsOfTheTable = (Object.keys(FAMILY_RULES) as ChartFamily[]).flatMap(
  family =>
    CASES[family].flatMap(entry =>
      entry.metrics.map(alias => ({ family, entry, alias })),
    ),
);

describe('a metric sent as its exact text, in every family', () => {
  it.each(
    rowsOfTheTable.map(row => [row.family, row.entry.name, row.alias, row]),
  )(
    '%s, %s: a sum %s sent as text is drawn as its number',
    (_family, _name, alias, { entry }) => {
      const drawn = shape(entry, entry.rows, sum);
      const number = entry.numbers(drawn!, alias);
      expect(number.length).toBeGreaterThan(0);
      const written = String(entry.rows[0]![alias]);
      const text = shape(entry, withFirst(entry.rows, alias, written), sum)!;
      // A card's headline is shown as the row holds it, and measured, compared
      // and aimed at by its double.
      if (text.type === 'metric' && text.value === written)
        expect(
          entry.numbers({ ...text, value: Number(written) }, alias),
        ).toEqual(number);
      else expect(entry.numbers(text, alias)).toEqual(number);
    },
  );

  it.each(
    rowsOfTheTable.map(row => [row.family, row.entry.name, row.alias, row]),
  )(
    '%s, %s: an ANY %s sent as text is drawn as nothing, as a null',
    (_family, _name, alias, { entry }) => {
      const asNull = shape(entry, withFirst(entry.rows, alias, null), any);
      const asText = shape(
        entry,
        withFirst(entry.rows, alias, String(entry.rows[0]![alias])),
        any,
      );
      expect(asText === undefined).toBe(asNull === undefined);
      if (asText === undefined || asNull === undefined) return;
      expect(entry.numbers(asText, alias)).toEqual(
        entry.numbers(asNull, alias),
      );
      // Its number is drawn, so the text's absence is the text's.
      const asNumber = shape(entry, entry.rows, any);
      expect(entry.numbers(asNumber!, alias)).not.toEqual(
        entry.numbers(asText, alias),
      );
    },
  );
});
