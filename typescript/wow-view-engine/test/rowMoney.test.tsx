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
 * Formulas over money whose currency each record holds (BI-02): which
 * currencies a formula's number is in (`rowMoneyOf`), what the query asks
 * beside it, how its column is written, and what a reader is told.
 */
import {
  AggregationExpressionOperator as Op,
  AggregationExpressionType as Expr,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DateDiffUnit,
  DerivedExpressionType,
  FilterOperator,
  filter,
} from '@ahoo-wang/wow-client/dsl';
import { render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import {
  builtinFieldKindRegistry,
  compileAnalysis,
  projectAnalysis,
  validateAnalysis,
  type AnalysisExpression,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type FieldDefinition,
  type RecordData,
} from '../src/index.js';
import type { AnalysisEditorController } from '../src/react/index.js';
import {
  currencyCompanions,
  currencyIssues,
} from '../src/analysis/currency.js';
import { rowMoneyOf, type RowMoney } from '../src/analysis/formulaMoney.js';
import { missingCurrencyFilter } from '../src/filter/index.js';
import { CurrencyStrip } from '../src/ui/analysis/CurrencyStrip.js';
import { analysisIssueNamer } from '../src/ui/analysis/issueNames.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import { zhCN } from '../src/ui/index.js';
import {
  analysisContext,
  analysisDefinition,
  analysisKernelConfig,
  errorCodes,
} from './fixtures/analysis.js';
import { formattersFor } from './fixtures/columns.js';

const money = (name: string, currencyField: string): FieldDefinition => ({
  name,
  label: name.toUpperCase(),
  kind: 'number',
  numeric: { type: 'money', scale: 2, currencyField },
});

const FIELDS: FieldDefinition[] = [
  { name: 'warehouse', label: 'Warehouse', kind: 'string' },
  { name: 'currency', label: 'Currency', kind: 'string' },
  { name: 'costCurrency', label: 'Cost currency', kind: 'string' },
  money('price', 'currency'),
  money('fee', 'currency'),
  money('cost', 'costCurrency'),
  {
    name: 'yuan',
    label: 'Yuan',
    kind: 'number',
    numeric: { type: 'money', scale: 2, currency: 'cny' },
  },
  {
    name: 'dollars',
    label: 'Dollars',
    kind: 'number',
    numberFormat: { style: 'currency', currency: 'USD' },
  },
  { ...money('written', 'currency'), numberFormat: { style: 'decimal' } },
  { name: 'qty', label: 'Quantity', kind: 'number' },
  { name: 'paidAt', label: 'Paid', kind: 'datetime' },
  { name: 'sentAt', label: 'Sent', kind: 'datetime' },
];

const BY_NAME = new Map(FIELDS.map(field => [field.name, field]));

const field = (name: string): AnalysisExpression => ({
  type: Expr.FIELD,
  field: name,
});
const binary =
  (operator: Op) =>
  (
    left: AnalysisExpression | string,
    right: AnalysisExpression | string,
  ): AnalysisExpression => ({
    type: Expr.BINARY,
    operator,
    left: typeof left === 'string' ? field(left) : left,
    right: typeof right === 'string' ? field(right) : right,
  });
const plus = binary(Op.ADD);
const minus = binary(Op.SUBTRACT);
const times = binary(Op.MULTIPLY);
const over = binary(Op.DIVIDE);
const number = (value: number): AnalysisExpression => ({
  type: Expr.CONSTANT,
  value,
});

const numeric = (
  expression: AnalysisExpression,
  fn: AggregationFunction = AggregationFunction.SUM,
  alias = 'm',
): AnalysisMetric => ({
  type: AggregationMetricType.NUMERIC,
  alias,
  function: fn,
  expression,
});

const moneyIn = (expression: AnalysisExpression) =>
  rowMoneyOf(numeric(expression), BY_NAME);

/** The parts of a `RowMoney` a case is about, in its currency `low` to `high` times. */
const amount = (
  currencies: string[],
  operands: string[],
  low = 1,
  high = low,
): RowMoney => ({ currencies, operands, fixed: [], low, high, crossed: false });

describe('rowMoneyOf: the currency of a metric’s number', () => {
  it.each<[string, AnalysisExpression, RowMoney]>([
    ['a field', field('price'), amount(['currency'], ['price'])],
    [
      'an amount times a quantity',
      times('price', 'qty'),
      amount(['currency'], ['price', 'qty']),
    ],
    [
      'a quantity times an amount',
      times('qty', 'price'),
      amount(['currency'], ['qty', 'price']),
    ],
    [
      'an amount scaled by a number',
      times('price', number(1.13)),
      amount(['currency'], ['price']),
    ],
    [
      'two amounts in one currency added',
      plus('price', 'fee'),
      amount(['currency'], ['price', 'fee']),
    ],
    [
      'an amount less a number',
      minus('price', number(5)),
      amount(['currency'], ['price']),
    ],
    [
      'a number less an amount',
      minus(number(5), 'price'),
      amount(['currency'], ['price']),
    ],
    [
      'an amount per time between two moments',
      over('price', {
        type: Expr.DATE_DIFF,
        from: 'paidAt',
        to: 'sentAt',
        unit: DateDiffUnit.HOUR,
      }),
      amount(['currency'], ['price', 'paidAt', 'sentAt']),
    ],
    [
      'an amount times an amount',
      times('price', 'fee'),
      amount(['currency'], ['price', 'fee'], 2),
    ],
    [
      'a quantity per amount',
      over('qty', 'price'),
      amount(['currency'], ['qty', 'price'], -1),
    ],
    [
      'an amount another currency cancelled out of',
      times(over('price', 'fee'), 'cost'),
      amount(['costCurrency'], ['price', 'fee', 'cost']),
    ],
    [
      // No unit at all, so it must not cancel later or be written as one.
      'an amount plus its square',
      plus('price', times('price', 'fee')),
      amount(['currency'], ['price', 'fee'], 1, 2),
    ],
    [
      'an amount per amount squared, plus the amount',
      plus(over('price', times('price', 'fee')), 'price'),
      amount(['currency'], ['price', 'fee'], -1, 1),
    ],
  ])('%s', (_, expression, expected) => {
    expect(moneyIn(expression)).toEqual(expected);
  });

  it.each<[string, AnalysisExpression]>([
    ['a plain field', field('qty')],
    ['a field the scope lacks', field('gone')],
    ['a field in a fixed currency', field('yuan')],
    ['a field formatted by its author', field('written')],
    ['a ratio of two amounts in one currency', over('price', 'fee')],
    [
      'a margin: a difference over an amount',
      over(minus('price', 'fee'), 'price'),
    ],
    ['one fixed currency added to itself', plus('yuan', 'yuan')],
    ['one fixed currency less itself', minus('dollars', 'dollars')],
    ['a ratio within one fixed currency', over('dollars', 'dollars')],
    ['a number', number(3)],
  ])('is null for %s', (_, expression) => {
    expect(moneyIn(expression)).toBeNull();
  });

  it.each<[string, AnalysisExpression, string[], string[]]>([
    ['added', plus('price', 'cost'), ['currency', 'costCurrency'], []],
    ['multiplied', times('price', 'cost'), ['currency', 'costCurrency'], []],
    ['divided', over('price', 'cost'), ['currency', 'costCurrency'], []],
    ['with a fixed currency', minus('price', 'yuan'), ['currency'], ['CNY']],
    [
      'with the currency an author wrote',
      times('dollars', 'price'),
      ['currency'],
      ['USD'],
    ],
    ['fixed both, subtracted', minus('yuan', 'dollars'), [], ['CNY', 'USD']],
    ['fixed both, divided', over('dollars', 'yuan'), [], ['USD', 'CNY']],
  ])('is crossed for two currencies %s', (_, expression, currencies, fixed) => {
    expect(moneyIn(expression)).toMatchObject({
      crossed: true,
      low: 0,
      high: 0,
      currencies: expect.arrayContaining(currencies),
      fixed,
    });
  });

  it('stays crossed once a sum mixed two currencies, whatever divides it', () => {
    const spread = minus('price', 'cost');
    for (const expression of [
      times(spread, 'qty'),
      plus(number(1), spread),
      over(spread, 'cost'),
      over(spread, spread),
    ])
      expect(moneyIn(expression)).toMatchObject({
        crossed: true,
        currencies: expect.arrayContaining(['currency', 'costCurrency']),
      });
  });

  it('finds the currency beside an element’s own field', () => {
    const items = new Map([
      ['items.price', { ...money('price', 'currency'), name: 'items.price' }],
    ]);
    expect(
      rowMoneyOf(numeric(times('items.price', number(2))), items)?.currencies,
    ).toEqual(['items.currency']);
  });

  it('reads every metric in its field’s unit, and no count', () => {
    const p = { expression: times('price', 'qty') };
    expect(
      rowMoneyOf(
        {
          type: AggregationMetricType.PERCENTILE,
          alias: 'p90',
          percentile: 90,
          ...p,
        },
        BY_NAME,
      )?.currencies,
    ).toEqual(['currency']);
    expect(
      rowMoneyOf(
        { type: AggregationMetricType.ANY, alias: 'any', field: 'price' },
        BY_NAME,
      )?.operands,
    ).toEqual(['price']);
    for (const metric of [
      { type: AggregationMetricType.COUNT, alias: 'n' },
      { type: AggregationMetricType.DISTINCT_COUNT, alias: 'd', ...p },
    ] as AnalysisMetric[])
      expect(rowMoneyOf(metric, BY_NAME)).toBeNull();
  });

  it('reads a stored formula that lacks a part without throwing', () => {
    const broken = [
      undefined,
      null,
      { type: Expr.BINARY, operator: Op.ADD, left: field('price') },
      { type: 'LATER', field: 'price' },
    ] as unknown as AnalysisExpression[];
    expect(broken.map(one => moneyIn(one)?.currencies ?? null)).toEqual([
      null,
      null,
      ['currency'],
      null,
    ]);
  });
});

/** The definition of the fields above, which the source answers fully about. */
function definition(
  currencies: { any: boolean; distinctCount: boolean } = {
    any: true,
    distinctCount: true,
  },
): DataViewDefinition {
  return analysisDefinition({
    fields: FIELDS,
    analysis: {
      count: true,
      expressions: true,
      fields: FIELDS.map(({ name, kind }) => ({
        field: name,
        groups: kind === 'number' ? [] : [AggregationGroupType.TERMS],
        functions:
          kind === 'number'
            ? [
                AggregationFunction.SUM,
                AggregationFunction.AVG,
                AggregationFunction.VARIANCE,
              ]
            : [],
        ...(name === 'currency' || name === 'costCurrency' ? currencies : {}),
      })),
    },
  });
}

const config = (
  metrics: AnalysisViewConfig['metrics'],
  groups: string[] = ['warehouse'],
): AnalysisViewConfig =>
  analysisKernelConfig({
    groups: groups.map(name => ({
      type: AggregationGroupType.TERMS,
      field: name,
      alias: name,
    })),
    metrics,
    sort: [],
    layout: 'table',
  });

describe('a formula’s companions', () => {
  it('counts a record as lacking a currency only where every operand is held', () => {
    const query = compileAnalysis(
      definition(),
      config([
        {
          ...numeric(times('price', 'qty')),
          filter: {
            op: 'and',
            children: [
              { field: 'warehouse', operator: FilterOperator.EQ, value: 'A' },
            ],
          },
        } as AnalysisMetric,
      ]),
      { kinds: builtinFieldKindRegistry, context: analysisContext },
    );
    const missing = query.metrics.find(
      metric => metric.alias === 'm__currencyMissing',
    );
    const predicate = (missing as { filter?: unknown }).filter as {
      operands: { op: string; field: string }[];
    };
    expect(predicate.operands.map(({ op, field: on }) => [op, on])).toEqual([
      [FilterOperator.IS_NOT_NULL, 'price'],
      [FilterOperator.IS_NOT_NULL, 'qty'],
      [FilterOperator.IS_NULL, 'currency'],
      [FilterOperator.EQ, 'warehouse'],
    ]);
  });

  it('takes one amount or several', () => {
    expect(missingCurrencyFilter('price', 'currency')).toEqual(
      missingCurrencyFilter(['price'], 'currency'),
    );
    expect(missingCurrencyFilter(['price', 'qty'], 'currency')).toEqual(
      filter.and([
        filter.isNotNull('price'),
        filter.isNotNull('qty'),
        filter.isNull('currency'),
      ]),
    );
  });

  it('asks none for a formula in two currencies', () => {
    expect(
      currencyCompanions(
        definition(),
        config([numeric(plus('price', 'cost'))]),
      ),
    ).toEqual({ companions: [], unchecked: ['m'] });
  });
});

describe('a formula’s column', () => {
  /** The column of the last metric asked for. */
  const columnOf = (
    metrics: AnalysisViewConfig['metrics'],
    row: RecordData,
  ) => {
    const { alias } = metrics[metrics.length - 1]!;
    return projectAnalysis(definition(), config(metrics), [
      { warehouse: 'A', ...row },
    ]).columns.find(column => column.alias === alias)!;
  };
  const told = { m__currencies: 1, m__currency: 'EUR', m__currencyMissing: 0 };

  it('is written in the records’ one currency where it is an amount', () => {
    const column = columnOf([numeric(times('price', 'qty'))], {
      m: 5,
      ...told,
    });
    expect(column.currency?.writes).toBe(true);
    expect(column.numberFormat).toMatchObject({ currency: 'EUR' });
  });

  it.each<[string, AnalysisMetric]>([
    ['an amount times an amount', numeric(times('price', 'fee'))],
    ['a quantity per amount', numeric(over('qty', 'price'))],
    [
      'a variance',
      numeric(times('price', 'qty'), AggregationFunction.VARIANCE),
    ],
  ])('is checked yet written in no currency for %s', (_, metric) => {
    const column = columnOf([metric], { m: 5, ...told });
    expect(column.currency).toMatchObject({ writes: false });
    expect(column.numberFormat?.currency).toBeUndefined();
  });

  /** The formula per record counted, asked to read as money. */
  const derived = (
    formula: AnalysisExpression,
  ): AnalysisViewConfig['metrics'] => [
    numeric(formula),
    { type: AggregationMetricType.COUNT, alias: 'n' },
    {
      type: AggregationMetricType.DERIVED,
      alias: 'each',
      expression: {
        type: DerivedExpressionType.BINARY,
        operator: Op.DIVIDE,
        left: { type: DerivedExpressionType.METRIC_REF, metric: 'm' },
        right: { type: DerivedExpressionType.METRIC_REF, metric: 'n' },
      },
      format: { style: 'currency' },
    },
  ];
  const problems = (metrics: AnalysisViewConfig['metrics']) =>
    errorCodes(
      validateAnalysis(definition(), config(metrics), builtinFieldKindRegistry),
    );

  it('lends a derived metric its currency, as an amount does', () => {
    const metrics = derived(times('price', 'qty'));
    expect(problems(metrics)).toEqual([]);
    const column = columnOf(metrics, { m: 6, n: 2, each: 3, ...told });
    expect(column.currency?.writes).toBe(true);
    expect(column.numberFormat).toMatchObject({ currency: 'EUR' });
  });

  it.each<[string, AnalysisExpression]>([
    ['in two currencies', plus('price', 'cost')],
    ['in two fixed currencies', plus('dollars', 'yuan')],
    ['times an amount', times('price', 'fee')],
    ['a ratio', over('price', 'fee')],
  ])('leaves a derived metric without one for a formula %s', (_, formula) => {
    expect(problems(derived(formula))).toEqual([
      'analysis.derived.currency-unknown',
    ]);
  });
});

describe('what a reader is told of a formula’s money', () => {
  const codes = (
    expression: AnalysisExpression,
    groups: string[],
    source = definition(),
  ) =>
    currencyIssues(source, config([numeric(expression)], groups), []).map(
      found => [found.code, found.params],
    );
  const unasked = definition({ any: false, distinctCount: true });

  it('says a currency nobody could check, until grouped by it', () => {
    const revenue = times('price', 'qty');
    expect(codes(revenue, ['warehouse'], unasked)).toEqual([
      [
        'analysis.metric.currency-unchecked',
        { metric: 'm', field: 'currency', currencyField: 'currency' },
      ],
    ]);
    expect(codes(revenue, ['currency'], unasked)).toEqual([]);
  });

  it('says two currencies in one record whatever the grouping, and offers none', () => {
    const crossed = (otherCurrency: string) => [
      [
        'analysis.metric.currency-crossed',
        { metric: 'm', field: 'currency', otherCurrency },
      ],
    ];
    for (const groups of [['warehouse'], ['currency', 'costCurrency']]) {
      expect(codes(minus('price', 'cost'), groups)).toEqual(
        crossed('costCurrency'),
      );
      expect(codes(minus('price', 'yuan'), groups)).toEqual(crossed('CNY'));
    }
  });

  it('says two fixed currencies in one record, by their codes', () => {
    for (const source of [definition(), unasked])
      expect(codes(plus('dollars', 'yuan'), ['warehouse'], source)).toEqual([
        [
          'analysis.metric.currency-crossed',
          { metric: 'm', field: 'USD', otherCurrency: 'CNY' },
        ],
      ]);
    expect(codes(plus('dollars', 'dollars'), ['warehouse'])).toEqual([]);
  });

  const editor = (metrics: AnalysisMetric[]) =>
    ({
      groups: [],
      metrics,
      fields: FIELDS.map(({ name, label }) => ({
        field: name,
        label,
        groups: [AggregationGroupType.TERMS],
      })),
      editNow: vi.fn(),
    }) as unknown as AnalysisEditorController;

  it.each([
    [
      defaultMessages,
      /\(Currency and Cost currency\).*grouping by currency does not separate them/,
    ],
    [zhCN, /（Currency 与 Cost currency）.*按币种分组也分不开/],
  ])('names both currency fields as the screen does', (messages, wording) => {
    const metrics: AnalysisViewConfig['metrics'] = [
      numeric(minus('price', 'cost')),
    ];
    const said = formattersFor(messages);
    const named = analysisIssueNamer(editor(metrics), said);
    const [found] = currencyIssues(definition(), config(metrics), []);
    expect(said.issue(named(found!))).toMatch(wording);
  });

  it('offers to group by a currency only where that parts the amounts', () => {
    const strip = (expression: AnalysisExpression) => {
      const metrics: AnalysisViewConfig['metrics'] = [numeric(expression)];
      return (
        <CurrencyStrip
          issues={currencyIssues(unasked, config(metrics), [])}
          analysis={editor(metrics)}
        />
      );
    };
    const { rerender } = render(strip(times('price', 'qty')));
    expect(
      screen.getByRole('button', { name: 'Group by Currency' }),
    ).toBeDefined();
    rerender(strip(minus('price', 'cost')));
    expect(screen.queryByRole('button')).toBeNull();
    expect(screen.getByText(/may be in neither/)).toBeDefined();
  });
});
