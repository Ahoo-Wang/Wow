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
  type BoxplotData,
  type DataViewDefinition,
  type MetricCardData,
  type RecordData,
} from '../src/index.js';
import { shapeChart } from '../src/analysis/chart.js';
import {
  measure,
  metricReader,
  UNMEASURED,
} from '../src/analysis/chartRows.js';
import { currenciesAcross } from '../src/analysis/currency.js';
import { serverLineValues, yearAgoAlias } from '../src/analysis/serverLines.js';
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
  '007',
  '+1',
  '.5',
  '1.',
  '1'.repeat(301),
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

/** Exact texts, each with the double it is measured by. */
const TEXTS: readonly (readonly [string, number])[] = [
  [LONG, LONG_DOUBLE],
  [`-${LONG}`, -LONG_DOUBLE],
  [MONEY, 123456789012345680],
  ['0.10', 0.1],
  ['-0', -0],
  ['12', 12],
  ['1'.repeat(300), Number('1'.repeat(300))],
];

describe('measuredNumber', () => {
  it.each(NUMBERS)('measures the number %s as itself, either way', value => {
    expect(Object.is(measuredNumber(value, true), value)).toBe(true);
    expect(Object.is(measuredNumber(value, false), value)).toBe(true);
  });

  it.each(TEXTS)(
    'measures the exact text %s by its double where it is a number',
    (text, expected) => {
      expect(Object.is(measuredNumber(text, true), expected)).toBe(true);
      expect(measuredNumber(text, false)).toBeUndefined();
    },
  );

  it.each(NOT_NUMBERS)('measures nothing in %s', value => {
    expect(measuredNumber(value, true)).toBeUndefined();
    expect(measuredNumber(value, false)).toBeUndefined();
  });
});

/** A string field's value any record holds: a store code, an id. */
const CODE: AnalysisMetric = {
  type: AggregationMetricType.ANY,
  alias: 'code',
  field: 'id',
};

describe('a chart measures a metric by its function (metricReader)', () => {
  const read = metricReader({ metrics: [A, CODE] });

  it('draws a sum sent as its exact text at its double', () => {
    for (const [text, expected] of TEXTS)
      expect(Object.is(read({ a: text }, 'a'), expected)).toBe(true);
  });

  it("draws no ANY sent as digits: a string field's value, as on main", () => {
    expect(read({ code: '12345' }, 'code')).toBe(UNMEASURED);
    expect(read({ code: LONG }, 'code')).toBe(UNMEASURED);
    // An alias that names no metric reads as `measure` does.
    expect(read({ other: '12' }, 'other')).toBe(UNMEASURED);
  });

  it.each(NOT_NUMBERS)('leaves %s unmeasured', value => {
    expect(read({ a: value }, 'a')).toBe(UNMEASURED);
  });

  it.each(NUMBERS)('measures the number %s as main does', value => {
    for (const alias of ['a', 'code', 'other'])
      expect(Object.is(read({ [alias]: value }, alias), value)).toBe(true);
    expect(Object.is(measure({ m: value }, 'm'), value)).toBe(true);
  });

  it('takes no text in `measure`, which knows no metric', () => {
    expect(measure({ m: LONG }, 'm')).toBe(UNMEASURED);
  });

  it.each([
    [
      AggregationMetricType.PERCENTILE,
      {
        type: AggregationMetricType.PERCENTILE,
        expression: { type: 'field', field: 'amount' },
        percentile: 50,
      },
    ],
    [AggregationMetricType.COUNT, { type: AggregationMetricType.COUNT }],
    [
      AggregationMetricType.DISTINCT_COUNT,
      { type: AggregationMetricType.DISTINCT_COUNT, field: 'id' },
    ],
    [
      AggregationMetricType.DERIVED,
      {
        type: AggregationMetricType.DERIVED,
        expression: { type: 'metric-ref', metric: 'a' },
      },
    ],
  ])('measures a %s sent as text', (_type, metric) => {
    const reader = metricReader({
      metrics: [A, { ...metric, alias: 'm' } as AnalysisMetric],
    });
    expect(reader({ m: LONG }, 'm')).toBe(LONG_DOUBLE);
  });

  it.each([AggregationMetricType.FIRST, AggregationMetricType.LAST])(
    'leaves a %s sent as text unmeasured',
    type => {
      const reader = metricReader({
        metrics: [{ type, alias: 'm', field: 'id' } as AnalysisMetric],
      });
      expect(reader({ m: '12345' }, 'm')).toBe(UNMEASURED);
    },
  );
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

  it('adds texts a double holds by their doubles in one currency', () => {
    expect(card([dayRow(D1, '1.5', 'USD'), dayRow(D2, '2', 'USD')]).value).toBe(
      3.5,
    );
    expect(card([dayRow(D1, 1, 'USD'), dayRow(D2, 2, 'USD')]).value).toBe(3);
  });

  it('shows no whole added from a text a double does not hold, as main did', () => {
    // Summed in doubles it would be a rounded figure shown as if exact.
    expect(
      card([dayRow(D1, LONG, 'USD'), dayRow(D2, '2', 'USD')]).value,
    ).toBeNull();
    expect(
      card([dayRow(D1, MONEY, 'USD'), dayRow(D2, 2, 'USD')]).value,
    ).toBeNull();
  });

  it('adds no dollars to yen when the amounts are exact texts', () => {
    expect(
      card([dayRow(D1, '1.5', 'USD'), dayRow(D2, '2', 'JPY')]).value,
    ).toBeNull();
    expect(card([dayRow(D1, 1, 'USD'), dayRow(D2, 2, 'JPY')]).value).toBeNull();
  });
});

describe("a metric card shows the row's exact text and measures its double", () => {
  const B: AnalysisMetric = { ...A, alias: 'b' };
  const card = (
    metric: NonNullable<AnalysisViewConfig['chart']['metric']>,
    rows: RecordData[],
    options: { groups?: AnalysisGroup[]; totals?: RecordData } = {},
  ) =>
    shapeChart(
      analysisConfig({
        groups: options.groups ?? [],
        metrics: [A, B, CODE],
        layout: 'chart',
        chart: { type: 'metric', metric },
      }),
      rows,
      options.totals,
      { timeZone: 'UTC', now: CONTEXT.now },
    ) as MetricCardData;

  it('shows the headline of a card with no trend as its text, measured by its double', () => {
    expect(card({ metric: 'a' }, [{ a: MONEY }])).toMatchObject({
      value: MONEY,
      measured: Number(MONEY),
    });
    const number = card({ metric: 'a' }, [{ a: 12.5 }]);
    expect(number.value).toBe(12.5);
    expect('measured' in number).toBe(false);
    // An ANY's digits are no number: nothing measures them.
    expect('measured' in card({ metric: 'code' }, [{ code: '12345' }])).toBe(
      false,
    );
  });

  it('compares the text by its double, the delta too', () => {
    const shown = card(
      { metric: 'a', compare: { metric: 'b', mode: 'delta' } },
      [{ a: LONG, b: '2' }],
    );
    expect(shown.value).toBe(LONG);
    expect(shown.compare).toMatchObject({
      value: 2,
      delta: LONG_DOUBLE - 2,
    });
  });

  it('shows the totals row of a whole as its text', () => {
    const shown = card(
      { metric: 'a', trend: { x: 'day', headline: 'whole' } },
      [{ day: Date.parse(D1), a: '1' }],
      { groups: [DAY], totals: { a: MONEY } },
    );
    expect(shown.value).toBe(MONEY);
  });

  it("shows a trend card's last period as its text, its change by the doubles", () => {
    const shown = card(
      { metric: 'a', trend: { x: 'day' } },
      [
        { day: Date.parse(D1), a: '2' },
        { day: Date.parse(D2), a: LONG },
      ],
      { groups: [DAY] },
    );
    expect(shown.value).toBe(LONG);
    expect(shown.trend?.map(point => point.value)).toEqual([2, LONG_DOUBLE]);
    expect(shown.period?.previous).toMatchObject({ value: 2 });
    expect(shown.period?.change).toMatchObject({ delta: LONG_DOUBLE - 2 });
  });

  it("compares a trend card's last period with another sum sent as text", () => {
    const shown = card(
      {
        metric: 'a',
        trend: { x: 'day' },
        compare: { metric: 'b', mode: 'delta' },
      },
      [
        { day: Date.parse(D1), a: '1', b: '1' },
        { day: Date.parse(D2), a: LONG, b: '2' },
      ],
      { groups: [DAY] },
    );
    expect(shown.value).toBe(LONG);
    expect(shown.compare).toMatchObject({ value: 2, delta: LONG_DOUBLE - 2 });
  });

  it('measures the year-ago value of a sum sent as text', () => {
    const shown = card(
      { metric: 'a', trend: { x: 'day', against: 'previous-year' } },
      [{ day: Date.parse(D2), a: LONG, [yearAgoAlias('a')]: '2' }],
      { groups: [DAY] },
    );
    expect(shown.value).toBe(LONG);
    expect(shown.period?.change).toMatchObject({ delta: LONG_DOUBLE - 2 });
  });

  it("shows an ANY's digits as they came and measures nothing of them, as main does", () => {
    const shown = card(
      { metric: 'code', compare: { metric: 'a', mode: 'delta' } },
      [{ code: '12345', a: 1 }],
    );
    expect(shown.value).toBe('12345');
    expect(shown.compare?.delta).toBeNull();
  });
});

describe('a boxplot of a minimum, percentiles and a maximum sent as their exact text', () => {
  const quantile = (alias: string, percentile: number): AnalysisMetric => ({
    type: AggregationMetricType.PERCENTILE,
    alias,
    expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
    percentile,
  });
  const MIN: AnalysisMetric = {
    ...A,
    alias: 'low',
    function: AggregationFunction.MIN,
  } as AnalysisMetric;
  const MAX: AnalysisMetric = {
    ...A,
    alias: 'high',
    function: AggregationFunction.MAX,
  } as AnalysisMetric;
  const box = (row: RecordData) =>
    shapeChart(
      analysisConfig({
        groups: [
          { type: AggregationGroupType.TERMS, field: 'wh', alias: 'wh' },
        ],
        metrics: [
          MIN,
          quantile('q1', 25),
          quantile('q2', 50),
          quantile('q3', 75),
          MAX,
        ],
        layout: 'chart',
        chart: {
          type: 'boxplot',
          boxplot: {
            category: 'wh',
            low: 'low',
            q1: 'q1',
            median: 'q2',
            q3: 'q3',
            high: 'high',
          },
        },
      }),
      [row],
      undefined,
      { timeZone: 'UTC' },
    ) as BoxplotData;

  it('is drawn at their doubles', () => {
    const drawn = box({
      wh: 'n',
      low: '1',
      q1: '2.5',
      q2: '3',
      q3: '4.5',
      high: LONG,
    });
    expect(drawn.boxes).toEqual([
      expect.objectContaining({
        low: 1,
        q1: 2.5,
        median: 3,
        q3: 4.5,
        high: LONG_DOUBLE,
      }),
    ]);
    expect(drawn.omitted).toBe(0);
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
      true,
    );
    expect([...values!]).toEqual([
      [1, LONG_DOUBLE],
      [2, null],
      [3, 7],
      [4, null],
    ]);
  });

  it("takes no text of a line whose metric's value may be a string field's", () => {
    const values = serverLineValues(
      [
        { x: 1, line: LONG },
        { x: 3, line: 7 },
      ],
      'x',
      'line',
      false,
    );
    expect([...values!]).toEqual([
      [1, null],
      [3, 7],
    ]);
  });
});
