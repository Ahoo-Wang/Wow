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
 * Every reader that measures an analysis row's metric takes a number the
 * source sent as its exact text (`'9007199254740993'`, a decimal of more
 * digits than a double keeps) by its double, as it takes a `number`
 * (#9149): a chart draws it, a currency is read off its row, a card adds
 * it. A text that is no number is still not measured, and every `number`
 * is measured as before.
 */

import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  projectAnalysis,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type MetricCardData,
  type RecordData,
} from '../src/index.js';
import { shapeChart } from '../src/analysis/chart.js';
import { measure, UNMEASURED } from '../src/analysis/chartRows.js';
import { currenciesAcross } from '../src/analysis/currency.js';
import { serverLineValues } from '../src/analysis/serverLines.js';
import { shareRefusals } from '../src/analysis/shareCurrency.js';
import { measuredNumber } from '../src/model/values.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';

/** An integer past 2^53, and the double it reads as. */
const LONG = '9007199254740993';
const LONG_DOUBLE = 9007199254740992;
/** A sum of money of more digits than a double keeps. */
const MONEY = '123456789012345678.91';

/** Texts no reader takes for a number. */
const NOT_NUMBERS: readonly unknown[] = [
  'abc',
  '1e5',
  '',
  ' 1',
  '0x10',
  '1,000',
  null,
  undefined,
  true,
  {},
  [],
  10n,
];

/** `number` inputs, each measured as itself. */
const NUMBERS: readonly number[] = [
  0,
  -0,
  42,
  -1.5,
  0.1,
  LONG_DOUBLE,
  Number.MAX_VALUE,
  Number.MIN_VALUE,
  Number.NaN,
  Number.POSITIVE_INFINITY,
  Number.NEGATIVE_INFINITY,
];

const D1 = '2026-09-01T00:00:00.000Z';
const D2 = '2026-09-02T00:00:00.000Z';
const CONTEXT = { timeZone: 'UTC', now: new Date('2026-09-25T00:00:00Z') };

const DAY: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'day',
  unit: AggregationDateUnit.DAY,
  timeZone: 'UTC',
};

const A: AnalysisMetric = {
  type: AggregationMetricType.NUMERIC,
  alias: 'a',
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
};

function definition(): DataViewDefinition {
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'currency', label: 'Currency', kind: 'string' },
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        summary: [AggregationFunction.SUM],
        numeric: { type: 'money', scale: 2, currencyField: 'currency' },
      },
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
    analysis: {
      count: true,
      fields: [
        {
          field: 'currency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
        { field: 'amount', groups: [], functions: [AggregationFunction.SUM] },
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          functions: [],
          dateUnits: [AggregationDateUnit.DAY],
        },
      ],
    },
  });
}

/** A day's row of `a` in one currency, as the source answers it. */
const dayRow = (
  at: string,
  a: unknown,
  currency: string | null,
  currencies = currency === null ? 0 : 1,
): RecordData => ({
  day: Date.parse(at),
  a,
  a__currencies: currencies,
  a__currency: currency,
});

describe('measuredNumber', () => {
  it.each(NUMBERS)('measures the number %s as itself', value => {
    expect(Object.is(measuredNumber(value), value)).toBe(true);
  });

  it.each([
    [LONG, LONG_DOUBLE],
    [`-${LONG}`, -LONG_DOUBLE],
    [MONEY, 123456789012345680],
    ['0.10', 0.1],
    ['-0', -0],
    ['12', 12],
  ])('measures the exact text %s by its double', (text, expected) => {
    expect(Object.is(measuredNumber(text), expected)).toBe(true);
  });

  it.each(NOT_NUMBERS)('measures nothing in %s', value => {
    expect(measuredNumber(value)).toBeUndefined();
  });
});

describe('a chart measures a metric sent as its exact text (chartRows.measure)', () => {
  it('draws an integer past 2^53 and a decimal at their doubles', () => {
    expect(measure({ m: LONG }, 'm')).toBe(LONG_DOUBLE);
    expect(measure({ m: MONEY }, 'm')).toBe(Number(MONEY));
  });

  it.each(NOT_NUMBERS)('leaves %s unmeasured', value => {
    expect(measure({ m: value }, 'm')).toBe(UNMEASURED);
  });

  it.each(NUMBERS)('measures the number %s as before', value => {
    expect(Object.is(measure({ m: value }, 'm'), value)).toBe(true);
  });
});

describe('a currency is read off a row whose amount is its exact text', () => {
  it('names the column format by the currency of an exact-text amount (project withCurrency)', () => {
    for (const a of [MONEY, 100]) {
      const projection = projectAnalysis(
        definition(),
        analysisConfig({ groups: [DAY], metrics: [A] }),
        [dayRow(D1, a, 'USD')],
        { context: CONTEXT },
      );
      const column = projection.columns.find(one => one.alias === 'a')!;
      expect(column.numberFormat?.currency).toBe('USD');
    }
  });

  it('withholds an exact-text amount whose records mix currencies, as a number (project settleRow)', () => {
    for (const a of [MONEY, LONG, 100]) {
      const projection = projectAnalysis(
        definition(),
        analysisConfig({ groups: [DAY], metrics: [A] }),
        [dayRow(D1, a, 'USD', 2)],
        { context: CONTEXT },
      );
      expect(projection.rows[0]!.a).toBeNull();
    }
    // A text that is no number is no amount to withhold: kept as it came.
    const projection = projectAnalysis(
      definition(),
      analysisConfig({ groups: [DAY], metrics: [A] }),
      [dayRow(D1, 'abc', 'USD', 2)],
      { context: CONTEXT },
    );
    expect(projection.rows[0]!.a).toBe('abc');
  });

  it('finds a yen day beside a dollar day among exact-text amounts (currenciesAcross)', () => {
    const config: Pick<AnalysisViewConfig, 'metrics'> = { metrics: [A] };
    expect(
      currenciesAcross('a', config, [
        dayRow(D1, MONEY, 'USD'),
        dayRow(D2, LONG, 'JPY'),
      ]),
    ).toBe(true);
    expect(
      currenciesAcross('a', config, [
        dayRow(D1, 100, 'USD'),
        dayRow(D2, 200, 'JPY'),
      ]),
    ).toBe(true);
    // A row with no amount says nothing.
    expect(
      currenciesAcross('a', config, [
        dayRow(D1, MONEY, 'USD'),
        dayRow(D2, 'abc', 'JPY'),
      ]),
    ).toBe(false);
  });

  it('refuses a theme river stacking an exact-text dollar beside a yen at one point (shareRefusals)', () => {
    const river = (rows: RecordData[]) =>
      shareRefusals(
        {
          metrics: [A],
          layout: 'chart',
          chart: {
            type: 'themeRiver',
            themeRiver: { x: 'day', value: 'a', splitBy: 'shop' },
          },
        } as unknown as Pick<
          AnalysisViewConfig,
          'metrics' | 'chart' | 'layout'
        >,
        rows,
      ).map(issue => issue.code);
    const at = (a: unknown, currency: string, shop: string) => ({
      ...dayRow(D1, a, currency),
      shop,
    });
    expect(river([at(MONEY, 'USD', 'x'), at(LONG, 'JPY', 'y')])).toEqual([
      'chart.themeRiver.not-additive',
    ]);
    expect(river([at(100, 'USD', 'x'), at(200, 'JPY', 'y')])).toEqual([
      'chart.themeRiver.not-additive',
    ]);
    expect(river([at(MONEY, 'USD', 'x'), at('abc', 'JPY', 'y')])).toEqual([]);
  });
});

describe('a metric card adds exact-text buckets (metricCard summed)', () => {
  const card = (rows: RecordData[]) => {
    const config = analysisConfig({
      groups: [DAY],
      metrics: [A],
      layout: 'chart',
      chart: {
        type: 'metric',
        metric: { metric: 'a', trend: { x: 'day', headline: 'whole' } },
      },
    });
    return shapeChart(config, rows, undefined, {
      timeZone: 'UTC',
    }) as MetricCardData;
  };

  it('adds them by their doubles in one currency', () => {
    expect(card([dayRow(D1, LONG, 'USD'), dayRow(D2, '2', 'USD')]).value).toBe(
      LONG_DOUBLE + 2,
    );
    expect(card([dayRow(D1, 1, 'USD'), dayRow(D2, 2, 'USD')]).value).toBe(3);
  });

  it('adds no dollars to yen when the amounts are exact texts', () => {
    expect(
      card([dayRow(D1, MONEY, 'USD'), dayRow(D2, LONG, 'JPY')]).value,
    ).toBeNull();
    expect(card([dayRow(D1, 1, 'USD'), dayRow(D2, 2, 'JPY')]).value).toBeNull();
  });
});

describe('a source-computed line reads an exact-text value (serverLineValues)', () => {
  it('takes it by its double, and nothing else that is no number', () => {
    const values = serverLineValues(
      [
        { x: 1, line: LONG },
        { x: 2, line: 'abc' },
        { x: 3, line: 7 },
        { x: 4, line: Number.NaN },
      ],
      'x',
      'line',
    );
    expect([...values!]).toEqual([
      [1, LONG_DOUBLE],
      [2, null],
      [3, 7],
      [4, null],
    ]);
  });
});
