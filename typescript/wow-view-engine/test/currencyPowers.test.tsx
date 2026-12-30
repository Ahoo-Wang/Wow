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
 * Numbers that are in a currency other than once (`CurrencyPower`): euros
 * times euros, a count per euro, a variance of euros. None is an amount of
 * euros, so no table, chart, tooltip or card writes one as such; each is
 * still in euros alone, and adds and compares with no such number of dollars.
 */
import {
  AggregationDateUnit,
  AggregationExpressionOperator as Op,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
} from '@ahoo-wang/wow-client/dsl';
import { cleanup, render, renderHook, screen } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  projectAnalysis,
  validateAnalysis,
  type AnalysisDerivedExpression,
  type AnalysisExpression,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CartesianData,
  type ChartSpec,
  type DataViewDefinition,
  type RecordData,
} from '../src/index.js';
import { hasMixedChartCurrencies } from '../src/analysis/chartCurrencies.js';
import {
  amountCurrency,
  currenciesAcross,
  currencyIssues,
  heldCurrency,
} from '../src/analysis/currency.js';
import { rowMoneyOf } from '../src/analysis/formulaMoney.js';
import { shareRefusals } from '../src/analysis/shareCurrency.js';
import { AnalysisChart } from '../src/ui/analysis/AnalysisChart.js';
import { cartesianOption } from '../src/ui/charts/cartesianOption.js';
import { useValueLabel } from '../src/ui/charts/family.js';
import { readChart } from '../src/ui/charts/reading.js';
import { ViewSurface } from '../src/ui/index.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';
import {
  EN_NOTE,
  THEME,
  columnFor,
  en,
  tooltipFormatter,
} from './fixtures/chartMixedCurrency.js';

afterEach(cleanup);

const DAY: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'day',
  unit: AggregationDateUnit.DAY,
};
const SHOP: AnalysisGroup = {
  type: AggregationGroupType.TERMS,
  field: 'shop',
  alias: 'shop',
};

function definition(): DataViewDefinition {
  const money = (name: string, of: object) => ({
    name,
    label: name,
    kind: 'number' as const,
    numeric: { type: 'money' as const, scale: 2, ...of },
  });
  const numbers = [
    money('price', { currencyField: 'currency' }),
    money('fee', { currencyField: 'currency' }),
    money('usd', { currency: 'USD' }),
    { name: 'qty', label: 'qty', kind: 'number' as const },
  ] as DataViewDefinition['fields'];
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
      { name: 'shop', label: 'Shop', kind: 'string' },
      { name: 'currency', label: 'Currency', kind: 'string' },
      ...numbers,
    ],
    analysis: {
      count: true,
      expressions: true,
      fields: [
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          functions: [],
          dateUnits: [AggregationDateUnit.DAY],
        },
        { field: 'shop', groups: [AggregationGroupType.TERMS], functions: [] },
        ...numbers.map(({ name }) => ({
          field: name,
          groups: [],
          functions: [AggregationFunction.SUM, AggregationFunction.VARIANCE],
        })),
        {
          field: 'currency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
      ],
    },
  });
}

const formula = (
  left: string,
  operator: Op,
  right: string,
): AnalysisExpression => ({
  type: AggregationExpressionType.BINARY,
  operator,
  left: { type: AggregationExpressionType.FIELD, field: left },
  right: { type: AggregationExpressionType.FIELD, field: right },
});
const numeric = (
  alias: string,
  expression: AnalysisExpression | string,
  fn: AggregationFunction = AggregationFunction.SUM,
): AnalysisMetric => ({
  type: AggregationMetricType.NUMERIC,
  alias,
  function: fn,
  expression:
    typeof expression === 'string'
      ? { type: AggregationExpressionType.FIELD, field: expression }
      : expression,
});
const operand = (of: string | number): AnalysisDerivedExpression =>
  typeof of === 'number'
    ? { type: DerivedExpressionType.CONSTANT, value: of }
    : { type: DerivedExpressionType.METRIC_REF, metric: of };
const derived = (
  left: string | number,
  operator: Op,
  right: string | number,
  format?: { style: 'currency' },
): AnalysisMetric => ({
  type: AggregationMetricType.DERIVED,
  alias: 'm',
  expression: {
    type: DerivedExpressionType.BINARY,
    operator,
    left: operand(left),
    right: operand(right),
  },
  ...(format ? { format } : {}),
});

const PRICES = numeric('prices', 'price');
const SQUARE = formula('price', Op.MULTIPLY, 'fee');
const REVENUE = formula('price', Op.MULTIPLY, 'qty');

/** What a metric is, the metrics it is computed from, and itself. */
type Case = [string, AnalysisMetric[]];
const NO_AMOUNT: Case[] = [
  ['SUM(price * fee)', [numeric('m', SQUARE)]],
  ['SUM(qty / price)', [numeric('m', formula('qty', Op.DIVIDE, 'price'))]],
  ['VARIANCE(price)', [numeric('m', 'price', AggregationFunction.VARIANCE)]],
  [
    'VARIANCE(price * qty)',
    [numeric('m', REVENUE, AggregationFunction.VARIANCE)],
  ],
  ['m1 * m1', [PRICES, derived('prices', Op.MULTIPLY, 'prices')]],
  ['100 / m1', [PRICES, derived(100, Op.DIVIDE, 'prices')]],
];
const AMOUNTS: Case[] = [
  ['SUM(price)', [numeric('m', 'price')]],
  ['SUM(price * qty)', [numeric('m', REVENUE)]],
  [
    'SUM(price * fee) / SUM(price)',
    [
      numeric('squares', SQUARE),
      PRICES,
      derived('squares', Op.DIVIDE, 'prices', { style: 'currency' }),
    ],
  ],
];

const row = (day: number, shop: string, currency: string, m: number) => {
  const told: RecordData = {
    day: Date.UTC(2026, 0, day),
    shop,
    m,
    prices: 7,
    squares: 49,
  };
  for (const alias of ['m', 'prices', 'squares']) {
    told[`${alias}__currencies`] = 1;
    told[`${alias}__currency`] = currency;
    told[`${alias}__currencyMissing`] = 0;
  }
  return told;
};
/** Rows as the source answers them: nothing is told beside a derived metric. */
const rowsOf = (metrics: AnalysisMetric[], ...rows: RecordData[]) => {
  const beside = metrics
    .filter(({ type }) => type === AggregationMetricType.DERIVED)
    .map(({ alias }) => `${alias}__`);
  return rows.map(one =>
    Object.fromEntries(
      Object.entries(one).filter(
        ([key]) => !beside.some(prefix => key.startsWith(prefix)),
      ),
    ),
  );
};

const configOf = (
  metrics: AnalysisMetric[],
  chart: ChartSpec,
  groups: AnalysisGroup[] = [SHOP],
): AnalysisViewConfig =>
  analysisConfig({
    groups,
    metrics: metrics as [AnalysisMetric, ...AnalysisMetric[]],
    sort: [],
    layout: 'chart',
    chart,
  });
const project = (config: AnalysisViewConfig, ...rows: RecordData[]) =>
  projectAnalysis(definition(), config, rowsOf(config.metrics, ...rows), {
    context: { now: new Date('2026-02-01T00:00:00Z'), timeZone: 'UTC' },
  });
const BARS: ChartSpec = {
  type: 'bar',
  labels: true,
  cartesian: { x: 'shop', series: [{ metric: 'm' }] },
};
const MONEY = /[€$]|EUR|USD/;

/** Everything a bar chart of `m` says of `rows`, by the labels on screen. */
function drawn(metrics: AnalysisMetric[], ...rows: RecordData[]) {
  const config = configOf(metrics, BARS);
  const view = project(config, ...rows);
  const { result } = renderHook(() => useValueLabel(view.columns));
  const column = columnFor(view.columns);
  const label = result.current;
  const chart = view.chart as CartesianData;
  const option = cartesianOption(
    chart,
    {
      spec: config.chart,
      label,
      column,
      animate: false,
      pickable: false,
      locale: 'en-US',
    },
    THEME,
  );
  const reading = readChart(chart, config.chart, {
    messages: en,
    label,
    column,
    locale: 'en-US',
  });
  return {
    view,
    chart,
    written: view.columns.find(one => one.alias === 'm')!,
    labelled: label('m', 5, undefined, 'EUR'),
    ticked: label('m', 5, 'tick', 'EUR'),
    tooltips: rows
      .map((_, dataIndex) => tooltipFormatter(option)([{ dataIndex }]))
      .join(' '),
    read: [reading.sentence, ...reading.rows.flat()].join(' '),
  };
}

describe('the power a function leaves a formula at', () => {
  const { STDDEV, VARIANCE } = AggregationFunction;
  const moneyOf = (of: AnalysisExpression | string, fn: AggregationFunction) =>
    rowMoneyOf(
      numeric('m', of, fn),
      new Map(definition().fields.map(field => [field.name, field])),
    );

  it('is squared by a variance, and by no other', () => {
    const perPrice = formula('qty', Op.DIVIDE, 'price');
    expect(moneyOf(REVENUE, VARIANCE)).toMatchObject({ low: 2, high: 2 });
    expect(moneyOf(perPrice, VARIANCE)).toMatchObject({ low: -2, high: -2 });
    expect(moneyOf('price', STDDEV)).toMatchObject({ low: 1, high: 1 });
  });

  it('is none for a variance of pure numbers, or of two currencies', () => {
    const rate = formula('price', Op.DIVIDE, 'fee');
    const spread = formula('price', Op.SUBTRACT, 'usd');
    expect(moneyOf(rate, VARIANCE)).toBeNull();
    expect(moneyOf(spread, VARIANCE)).toMatchObject({
      crossed: true,
      low: 0,
      high: 0,
    });
  });
});

describe('a number that is in a currency other than once', () => {
  const EUR = row(1, 'A', 'EUR', 5);
  const USD = row(2, 'B', 'USD', 6);

  it.each(NO_AMOUNT)('%s is written as no amount of it', (_, metrics) => {
    const said = drawn(metrics, EUR);
    expect(said.written.currency?.writes).toBe(false);
    expect(said.written.numberFormat?.currency).toBeUndefined();
    expect(said.labelled).not.toMatch(MONEY);
    expect(said.ticked).not.toMatch(MONEY);
    expect(said.tooltips).toContain('5');
    expect(said.tooltips).not.toMatch(MONEY);
    expect(said.read).toContain('5');
    expect(said.read).not.toMatch(MONEY);
  });

  it.each(AMOUNTS)('%s is written as one', (_, metrics) => {
    const said = drawn(metrics, EUR);
    expect(said.written.currency?.writes).toBe(true);
    expect(said.labelled).toBe('€5.00');
    expect(said.ticked).toContain('€');
    expect(said.tooltips).toContain('€5.00');
    expect(said.read).toContain('€5.00');
  });

  it.each([...NO_AMOUNT, ...AMOUNTS])(
    '%s in euros is unlike one in dollars',
    (_, metrics) => {
      const { view, chart } = drawn(metrics, EUR, USD);
      const config = configOf(metrics, BARS);
      const [one, other] = view.rows;
      expect(currenciesAcross('m', config, view.rows)).toBe(true);
      expect(heldCurrency('m', config, one)).toBe('EUR');
      expect(heldCurrency('m', config, other)).toBe('USD');
      expect(hasMixedChartCurrencies(chart)).toBe(true);
    },
  );

  it.each(NO_AMOUNT.slice(0, 4))(
    'a row of %s in both currencies has no number, and says so',
    (_, metrics) => {
      const both = { ...EUR, m__currencies: 2 };
      const config = configOf(metrics, BARS);
      const view = project(config, both);
      expect(view.rows[0].m).toBeNull();
      expect(
        currencyIssues(definition(), config, [both]).map(one => one.code),
      ).toEqual(['analysis.result.mixed-currency']);
    },
  );

  /** Everything a metric card of `m` says, over `days` or over no dimension. */
  function card(metrics: AnalysisMetric[], days: RecordData[]): string {
    const trend = days.length > 1 ? { trend: { x: 'day' } } : {};
    const config = configOf(
      metrics,
      { type: 'metric', metric: { metric: 'm', target: 500, ...trend } },
      days.length > 1 ? [DAY] : [],
    );
    const { chart, columns } = project(config, ...days);
    render(
      <ViewSurface locale="en-US">
        <AnalysisChart data={chart!} spec={config.chart} columns={columns} />
      </ViewSurface>,
    );
    return document.body.textContent ?? '';
  }

  it.each([...NO_AMOUNT, ...AMOUNTS])(
    'a card of %s writes the euros of an amount alone',
    (name, metrics) => {
      const said = card(metrics, [EUR]);
      expect(said).toContain('5');
      expect(MONEY.test(said)).toBe(AMOUNTS.some(([one]) => one === name));
    },
  );

  // A variance is read off no sums, so no card draws it over days.
  it.each([
    ['SUM(price * fee)', NO_AMOUNT[0][1], false],
    ['SUM(qty / price)', NO_AMOUNT[1][1], false],
    ['m1 * m1', NO_AMOUNT[4][1], false],
    ['SUM(price * qty)', AMOUNTS[1][1], true],
  ] as const)(
    'a card of %s over days in two currencies says that they are',
    (_, metrics, euros) => {
      const last = { ...USD, day: Date.UTC(2026, 0, 3), m: 8 };
      const said = card([...metrics], [EUR, row(2, 'A', 'EUR', 6), last]);
      expect(said).toContain('8');
      expect(MONEY.test(said)).toBe(euros);
      expect(screen.getByText(EN_NOTE)).toBeTruthy();
    },
  );
});

describe('a square of an amount per amount', () => {
  const DAYS = [row(1, 'A', 'EUR', 5), row(2, 'A', 'USD', 6)];
  const RATIO = AMOUNTS[2][1];
  /** A share: each currency cancels, all of it. */
  const SHARE = [
    numeric('squares', REVENUE),
    PRICES,
    derived('squares', Op.DIVIDE, 'prices'),
  ];
  const LINE: ChartSpec = {
    type: 'line',
    cartesian: {
      x: 'day',
      series: [{ metric: 'm' }],
      derived: [{ kind: 'moving-average', metric: 'm', window: 2 }],
      referenceLines: [{ axis: 'left', statistic: 'average', metric: 'm' }],
    },
  };
  const STACK: ChartSpec = {
    type: 'bar',
    cartesian: {
      x: 'day',
      splitBy: 'shop',
      series: [{ metric: 'm', stack: 'all' }],
    },
  };

  it.each([
    ['is an amount still, and averages across no currencies', RATIO, true],
    ['of one currency is no amount, and averages across', SHARE, false],
  ])('%s', (_, metrics, apart) => {
    const config = configOf(metrics, LINE, [DAY]);
    const view = project(config, ...DAYS);
    expect(currenciesAcross('m', config, view.rows)).toBe(apart);
    expect(amountCurrency('m', config, view.rows[0])).toBe(
      apart ? 'EUR' : undefined,
    );
    const { derived: lines, references, gaps } = view.chart as CartesianData;
    expect(lines ?? []).toHaveLength(apart ? 0 : 1);
    expect(references ?? []).toHaveLength(apart ? 0 : 1);
    expect((gaps ?? []).some(one => one.gap === 'not-additive')).toBe(apart);
  });

  it.each([
    ['refused', RATIO, ['chart.cartesian.percent-not-additive']],
    ['drawn', SHARE, []],
  ])('is %s where it stacks currencies', (_, metrics, codes) => {
    const config = configOf(metrics, STACK, [DAY, SHOP]);
    const { rows } = project(
      config,
      row(1, 'A', 'EUR', 5),
      row(1, 'B', 'USD', 6),
    );
    expect(shareRefusals(config, rows).map(one => one.code)).toEqual(codes);
  });

  it('is not taken for a share on rows no projection read the fields of', () => {
    const config = configOf(RATIO, LINE, [DAY]);
    const rows = rowsOf(RATIO, ...DAYS);
    expect(currenciesAcross('m', config, rows)).toBe(true);
    // Whether `fee` is money too is nowhere on them: written as nothing.
    expect(amountCurrency('squares', config, rows[0])).toBeUndefined();
    expect(heldCurrency('squares', config, rows[0])).toBe('EUR');
  });
});

describe('a derived metric that asks for the currency it is in', () => {
  const CURRENCY = { style: 'currency' } as const;
  const DOLLARS = numeric('dollars', 'usd');
  const refused = (...metrics: AnalysisMetric[]) =>
    validateAnalysis(
      definition(),
      configOf(metrics, BARS),
      builtinFieldKindRegistry,
    ).map(one => one.code);

  it.each<[string, AnalysisMetric[]]>([
    [
      'an amount squared',
      [PRICES, derived('prices', Op.MULTIPLY, 'prices', CURRENCY)],
    ],
    [
      'a hundred per amount',
      [PRICES, derived(100, Op.DIVIDE, 'prices', CURRENCY)],
    ],
    [
      'a square, scaled',
      [
        numeric('squares', SQUARE),
        derived('squares', Op.MULTIPLY, 2, CURRENCY),
      ],
    ],
    [
      'a variance per amount squared',
      [
        numeric('spread', 'price', AggregationFunction.VARIANCE),
        numeric('squares', SQUARE),
        derived('spread', Op.DIVIDE, 'squares', CURRENCY),
      ],
    ],
    [
      'a fixed amount squared',
      [DOLLARS, derived('dollars', Op.MULTIPLY, 'dollars', CURRENCY)],
    ],
    [
      'a hundred per fixed amount',
      [DOLLARS, derived(100, Op.DIVIDE, 'dollars', CURRENCY)],
    ],
    [
      'a variance of a fixed amount, scaled',
      [
        numeric('spread', 'usd', AggregationFunction.VARIANCE),
        derived('spread', Op.MULTIPLY, 2, CURRENCY),
      ],
    ],
  ])('is refused as %s, and written in none if stored', (_, metrics) => {
    expect(refused(...metrics)).toEqual(['analysis.derived.currency-unknown']);
    const { written, labelled, tooltips } = drawn(
      metrics,
      row(1, 'A', 'EUR', 5),
    );
    expect(written.currency?.writes ?? false).toBe(false);
    expect(written.numberFormat?.currency).toBeUndefined();
    expect(labelled).not.toMatch(MONEY);
    expect(tooltips).not.toMatch(MONEY);
  });

  it.each<[string, AnalysisMetric[]]>([
    ['an amount, scaled', [PRICES, derived('prices', Op.DIVIDE, 2, CURRENCY)]],
    ['a square per amount', AMOUNTS[2][1]],
    [
      'a variance per amount',
      [
        numeric('spread', 'price', AggregationFunction.VARIANCE),
        PRICES,
        derived('spread', Op.DIVIDE, 'prices', CURRENCY),
      ],
    ],
    [
      'a fixed amount, scaled',
      [DOLLARS, derived('dollars', Op.MULTIPLY, 2, CURRENCY)],
    ],
  ])('is taken as %s', (_, metrics) => {
    expect(refused(...metrics)).toEqual([]);
  });
});
