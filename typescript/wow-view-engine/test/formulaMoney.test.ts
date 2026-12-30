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
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
  aggregation,
  filter,
  type FieldDescriptor,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import {
  builtinFieldKindRegistry,
  compileAnalysis,
  projectAnalysis,
  type AnalysisCapability,
  type AnalysisExpression,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type DataViewDefinition,
} from '../src/index.js';
import { rowCurrency } from '../src/analysis/columns.js';
import {
  companionAliases,
  currencyCompanions,
  currencyIssues,
} from '../src/analysis/currency.js';
import { narrowDefinition } from '../src/capabilities/index.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';
import { analysisContext } from './fixtures/analysis.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

function multiCurrencyDefinition(): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [
      ...base.fields,
      {
        name: 'price',
        label: 'Price',
        kind: 'number',
        numeric: { type: 'money', scale: 2, currencyField: 'currency' },
      },
      {
        name: 'cost',
        label: 'Cost',
        kind: 'number',
        numeric: { type: 'money', scale: 2, currencyField: 'currency' },
      },
      {
        name: 'foreignCost',
        label: 'Foreign Cost',
        kind: 'number',
        numeric: { type: 'money', scale: 2, currencyField: 'costCurrency' },
      },
      {
        name: 'usd',
        label: 'Dollars',
        kind: 'number',
        numeric: { type: 'money', scale: 2, currency: 'USD' },
      },
      {
        name: 'cny',
        label: 'Yuan',
        kind: 'number',
        numeric: { type: 'money', scale: 2, currency: 'CNY' },
      },
      { name: 'qty', label: 'Qty', kind: 'number' },
      { name: 'currency', label: 'Currency', kind: 'string' },
      { name: 'costCurrency', label: 'Cost Currency', kind: 'string' },
    ],
    analysis: {
      ...base.analysis!,
      count: true,
      expressions: true,
      fields: [
        ...base.analysis!.fields,
        {
          field: 'price',
          groups: [],
          functions: [AggregationFunction.SUM, AggregationFunction.AVG],
        },
        {
          field: 'cost',
          groups: [],
          functions: [AggregationFunction.SUM, AggregationFunction.AVG],
        },
        {
          field: 'foreignCost',
          groups: [],
          functions: [AggregationFunction.SUM],
        },
        {
          field: 'qty',
          groups: [],
          functions: [AggregationFunction.SUM],
        },
        {
          field: 'currency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
        {
          field: 'costCurrency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
      ],
    },
  };
}

describe('formula money expressions in currency checking (BI-02)', () => {
  it('checks single-currency formula SUM(price * qty) via companions and masks mixed-currency rows', () => {
    const def = multiCurrencyDefinition();
    const config: AnalysisViewConfig = analysisConfig({
      groups: [
        {
          type: AggregationGroupType.TERMS,
          field: 'warehouse',
          alias: 'warehouse',
        },
      ],
      metrics: [
        {
          type: AggregationMetricType.NUMERIC,
          alias: 'revenue',
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.BINARY,
            operator: AggregationExpressionOperator.MULTIPLY,
            left: { type: AggregationExpressionType.FIELD, field: 'price' },
            right: { type: AggregationExpressionType.FIELD, field: 'qty' },
          },
        },
      ],
    });

    const { companions } = currencyCompanions(def, config);
    expect(companions.map(c => c.metric)).toEqual(['revenue']);

    const aliases = companionAliases('revenue');
    const rows = [
      {
        warehouse: 'CN',
        revenue: 300,
        [aliases.count]: 2,
        [aliases.code]: 'USD',
        [aliases.missing]: 0,
      },
    ];
    const projection = projectAnalysis(def, config, rows, {
      kinds: builtinFieldKindRegistry,
    });
    expect(projection.rows[0]?.revenue).toBeNull();
    expect(currencyIssues(def, config, rows).map(i => i.code)).toContain(
      'analysis.result.mixed-currency',
    );
  });

  it('reports a currency warning for formulas combining two distinct currency fields even when grouped by both', () => {
    const def = multiCurrencyDefinition();
    const config: AnalysisViewConfig = analysisConfig({
      groups: [
        {
          type: AggregationGroupType.TERMS,
          field: 'currency',
          alias: 'currency',
        },
        {
          type: AggregationGroupType.TERMS,
          field: 'costCurrency',
          alias: 'costCurrency',
        },
      ],
      metrics: [
        {
          type: AggregationMetricType.NUMERIC,
          alias: 'spread',
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.BINARY,
            operator: AggregationExpressionOperator.SUBTRACT,
            left: { type: AggregationExpressionType.FIELD, field: 'price' },
            right: {
              type: AggregationExpressionType.FIELD,
              field: 'foreignCost',
            },
          },
        },
      ],
    });

    const issues = currencyIssues(def, config, [
      { currency: 'USD', costCurrency: 'CNY', spread: 50 },
    ]);
    expect(issues.length).toBeGreaterThan(0);
  });

  it.each([
    ['usd', 'cny', ['analysis.metric.currency-crossed']],
    ['usd', 'usd', []],
  ])(
    'warns of SUM(%s + %s), both in a fixed currency, only where they differ',
    (left, right, codes) => {
      const def = multiCurrencyDefinition();
      const config: AnalysisViewConfig = analysisConfig({
        groups: [],
        metrics: [
          {
            type: AggregationMetricType.NUMERIC,
            alias: 'sum',
            function: AggregationFunction.SUM,
            expression: {
              type: AggregationExpressionType.BINARY,
              operator: AggregationExpressionOperator.ADD,
              left: { type: AggregationExpressionType.FIELD, field: left },
              right: { type: AggregationExpressionType.FIELD, field: right },
            },
          },
        ],
      });

      // No record holds its currency, so nothing is asked beside it.
      expect(currencyCompanions(def, config)).toEqual({
        companions: [],
        unchecked: codes.length > 0 ? ['sum'] : [],
      });
      expect(
        currencyIssues(def, config, [{ sum: 107 }]).map(found => found.code),
      ).toEqual(codes);
    },
  );

  it('treats same-currency ratio SUM(price / cost) as pure and asks no currency companion', () => {
    const def = multiCurrencyDefinition();
    const config: AnalysisViewConfig = analysisConfig({
      groups: [],
      metrics: [
        {
          type: AggregationMetricType.NUMERIC,
          alias: 'ratio',
          function: AggregationFunction.AVG,
          expression: {
            type: AggregationExpressionType.BINARY,
            operator: AggregationExpressionOperator.DIVIDE,
            left: { type: AggregationExpressionType.FIELD, field: 'price' },
            right: { type: AggregationExpressionType.FIELD, field: 'cost' },
          },
        },
      ],
    });

    const { companions, unchecked } = currencyCompanions(def, config);
    expect(companions).toEqual([]);
    expect(unchecked).toEqual([]);
  });
});

/**
 * What a source says of the fields of money decides which companions it can
 * be asked: PostgreSQL and ClickHouse refuse the whole query when a condition
 * tests a `NOT NULL` column for null, and a source that hides the groups of
 * few records drops each group a counted condition holds too few of. What a
 * field's `operators` offer a reader decides none of it.
 */
describe('the companions a source can answer', () => {
  /** The definition above, as a source that says this of it narrows it. */
  function offering({
    operators = {},
    nonNull = [],
    presenceDenied = [],
    outOfFilters = [],
    ...policy
  }: {
    operators?: Record<string, FilterOperator[]>;
    /** Fields that hold a value in every record. */
    nonNull?: string[];
    /** Fields that may be empty and take no check for it. */
    presenceDenied?: string[];
    /** Fields that no metric's condition may name. */
    outOfFilters?: string[];
  } & Partial<AnalysisCapability>): DataViewDefinition {
    const base = multiCurrencyDefinition();
    return {
      ...base,
      narrowing: { version: 'v1', findings: [], nonNull, presenceDenied },
      fields: base.fields.map(entry =>
        entry.name in operators
          ? { ...entry, operators: operators[entry.name] }
          : entry,
      ),
      analysis: {
        ...base.analysis!,
        ...policy,
        fields: base.analysis!.fields.map(entry =>
          outOfFilters.includes(entry.field)
            ? { ...entry, inMetricFilter: false }
            : entry,
        ),
      },
    };
  }

  const field = (name: string): AnalysisExpression => ({
    type: AggregationExpressionType.FIELD,
    field: name,
  });
  const sum = (
    alias: string,
    expression: AnalysisExpression,
  ): AnalysisMetric => ({
    type: AggregationMetricType.NUMERIC,
    alias,
    function: AggregationFunction.SUM,
    expression,
  });
  const PLAIN = sum('m', field('price'));
  const FORMULA = sum('m', {
    type: AggregationExpressionType.BINARY,
    operator: AggregationExpressionOperator.MULTIPLY,
    left: field('price'),
    right: field('qty'),
  });
  const KINDS: [string, AnalysisMetric][] = [
    ['a plain amount', PLAIN],
    ['a formula', FORMULA],
  ];

  const over = (...metrics: AnalysisMetric[]): AnalysisViewConfig =>
    analysisConfig({ metrics: metrics as AnalysisViewConfig['metrics'] });
  const asked = (def: DataViewDefinition, config: AnalysisViewConfig) =>
    compileAnalysis(def, config, {
      kinds: builtinFieldKindRegistry,
      context: analysisContext,
    }).metrics;
  const aliases = (def: DataViewDefinition, config: AnalysisViewConfig) =>
    asked(def, config).map(metric => metric.alias);
  const missingOf = (def: DataViewDefinition, metric: AnalysisMetric) =>
    asked(def, over(metric)).find(
      one => one.alias === companionAliases('m').missing,
    );

  /** Nothing is asked beside `m`, and a reader is told so. */
  function expectUnchecked(def: DataViewDefinition, metric: AnalysisMetric) {
    const config = over(metric);
    expect(currencyCompanions(def, config)).toEqual({
      companions: [],
      unchecked: ['m'],
    });
    expect(aliases(def, config)).toEqual(['m']);
    expect(currencyIssues(def, config, [{ m: 5 }])).toEqual([
      expect.objectContaining({
        code: 'analysis.metric.currency-unchecked',
        severity: 'warning',
        params: { metric: 'm', field: 'currency', currencyField: 'currency' },
      }),
    ]);
  }

  it('tests no operand for null that never is', () => {
    const def = offering({
      nonNull: ['qty'],
      // The condition does not name it, so whether it might is not asked.
      outOfFilters: ['qty'],
    });
    expect(missingOf(def, FORMULA)).toEqual(
      aggregation.count('m__currencyMissing', {
        filter: filter.and([
          filter.isNotNull('price'),
          filter.isNull('currency'),
        ]),
      }),
    );
  });

  it('tests the currency alone where no operand can be null', () => {
    const def = offering({ nonNull: ['price', 'qty'] });
    expect(missingOf(def, FORMULA)).toEqual(
      aggregation.count('m__currencyMissing', {
        filter: filter.isNull('currency'),
      }),
    );
    const conditioned = {
      ...FORMULA,
      filter: {
        op: 'and',
        children: [
          { field: 'warehouse', operator: FilterOperator.EQ, value: 'A' },
        ],
      },
    } as AnalysisMetric;
    expect(missingOf(def, conditioned)).toEqual(
      aggregation.count('m__currencyMissing', {
        filter: filter.and([
          filter.isNull('currency'),
          filter.eq('warehouse', 'A'),
        ]),
      }),
    );
  });

  it.each(KINDS)(
    'counts no missing currency beside %s whose currency is never null',
    (_, metric) => {
      // Nor does it need a count, or a condition on the currency.
      const def = offering({
        nonNull: ['currency'],
        outOfFilters: ['currency'],
        count: false,
      });
      const config = over(metric);
      expect(aliases(def, config)).toEqual([
        'm',
        'm__currencies',
        'm__currency',
      ]);
      const rows = [
        { warehouse: 'A', m: 7, m__currencies: 2, m__currency: 'USD' },
        { warehouse: 'B', m: 5, m__currencies: 1, m__currency: 'EUR' },
      ];
      const view = projectAnalysis(def, config, rows);
      expect(view.rows.map(row => row.m)).toEqual([null, 5]);
      const column = view.columns.find(one => one.alias === 'm')!;
      expect(column.currency?.writes).toBe(true);
      expect(rowCurrency(view.rows[1]!, column)).toEqual({
        type: 'one',
        code: 'EUR',
      });
      expect(currencyIssues(def, config, rows).map(one => one.code)).toEqual([
        'analysis.result.mixed-currency',
      ]);
    },
  );

  it.each<[number, string[], string[]]>([
    [7, ['m', 'cost'], []],
    [6, ['m'], ['cost']],
    [4, ['m'], ['cost']],
    [3, [], ['m', 'cost']],
  ])(
    'of %i metrics, takes two for a currency that is never null and three for one that may be',
    (maxMetrics, told, unchecked) => {
      const def = offering({
        nonNull: ['currency'],
        limits: { maxMetrics },
      });
      const config = over(FORMULA, sum('cost', field('foreignCost')));
      const found = currencyCompanions(def, config);
      expect(found.companions.map(one => one.metric)).toEqual(told);
      expect(found.unchecked).toEqual(unchecked);
      const beside = told.reduce(
        (slots, alias) => slots + (alias === 'm' ? 2 : 3),
        0,
      );
      expect(asked(def, config)).toHaveLength(2 + beside);
    },
  );

  it.each(KINDS)(
    'leaves %s unchecked where no condition may name what may be null',
    (_, metric) => {
      expectUnchecked(offering({ outOfFilters: ['currency'] }), metric);
      expectUnchecked(offering({ outOfFilters: ['price'] }), metric);
      expectUnchecked(offering({ presenceDenied: ['currency'] }), metric);
      expectUnchecked(offering({ presenceDenied: ['price'] }), metric);
    },
  );

  it('leaves a formula unchecked over any one such operand', () => {
    expectUnchecked(offering({ outOfFilters: ['qty'] }), FORMULA);
    expectUnchecked(offering({ presenceDenied: ['qty'] }), FORMULA);
  });

  it.each(KINDS)(
    'counts no missing currency beside %s over a source that hides small groups',
    (_, metric) => {
      const hiding = (...nonNull: string[]) =>
        offering({ hidesGroups: true, nonNull });
      expectUnchecked(hiding(), metric);
      expectUnchecked(hiding('price', 'qty'), metric);
      expect(aliases(hiding('currency'), over(metric))).toEqual([
        'm',
        'm__currencies',
        'm__currency',
      ]);
    },
  );

  /** The definition as a host writes it, `currency` offering `operators`. */
  const hosted = (operators?: FilterOperator[]) =>
    offering({ operators: operators ? { currency: operators } : {} });
  /** It over a source that takes `operators`, but as `fields` say. */
  function narrowed(
    def: DataViewDefinition,
    operators: FilterOperator[],
    fields: Record<string, Partial<FieldDescriptor>> = {},
    policy: Partial<QueryModelDescriptor['analysis']> = {},
  ): DataViewDefinition {
    const descriptor = ordersDescriptor({
      fields: def.fields.map(({ name }) =>
        describedField(name, { filter: { operators }, ...fields[name] }),
      ),
      analysis: { ...ordersDescriptor().analysis, ...policy },
    });
    return narrowDefinition(def, descriptor, builtinFieldKindRegistry)
      .definition;
  }
  const CHEAP = [FilterOperator.EQ, FilterOperator.IN];
  const EVERY = [...CHEAP, FilterOperator.IS_NULL, FilterOperator.IS_NOT_NULL];
  const NOT_NULL = { nullable: false, filter: { operators: CHEAP } };
  /** Declared as `NOT_NULL` is, but `null` to a reader it is masked for. */
  const MASKED = { nullable: false, filter: { operators: EVERY } };
  /** The same with the expensive operators off, which leaves `EXISTS`. */
  const MASKED_CHEAP = {
    nullable: false,
    filter: { operators: [...CHEAP, FilterOperator.EXISTS] },
  };
  const TWO = ['m', 'm__currencies', 'm__currency'];

  it.each(KINDS)(
    'leaves %s unchecked over a source with its expensive operators off',
    (_, metric) => {
      const def = narrowed(hosted(), CHEAP);
      expectUnchecked(def, metric);
      // 100 dollars and 50 in no currency are not 「$150.00」.
      const view = projectAnalysis(def, over(metric), [{ m: 150 }]);
      const column = view.columns.find(one => one.alias === 'm')!;
      expect(column.numberFormat?.currency).toBeUndefined();
      expect(rowCurrency(view.rows[0]!, column)).toBeUndefined();
    },
  );

  it.each(
    [CHEAP, []].flatMap(menu =>
      KINDS.flatMap(([kind, metric]) => [
        { kind, menu, by: 'nothing', def: hosted(menu), metric },
        { kind, menu, by: 'all', def: narrowed(hosted(menu), EVERY), metric },
      ]),
    ),
  )(
    'checks $kind whose currency the host offers $menu on, narrowed to $by',
    ({ def, metric }) => {
      expect(aliases(def, over(metric))).toEqual([
        ...TWO,
        'm__currencyMissing',
      ]);
      const row = (m: number, count: number, missing: number) => ({
        m,
        m__currencies: count,
        m__currency: 'USD',
        m__currencyMissing: missing,
      });
      // Dollars and 50 in no currency, dollars and yen, dollars alone.
      const rows = [row(150, 1, 1), row(1100, 2, 0), row(100, 1, 0)];
      const view = projectAnalysis(def, over(metric), rows);
      const column = view.columns.find(one => one.alias === 'm')!;
      expect(
        view.rows.map(one => [one.m, rowCurrency(one, column)?.type]),
      ).toEqual([
        [150, undefined],
        [null, 'mixed'],
        [100, 'one'],
      ]);
      expect(column.numberFormat?.currency).toBeUndefined();
    },
  );

  it('names in the count only what a NOT NULL column lets it', () => {
    const def = narrowed(hosted(), EVERY, { qty: NOT_NULL });
    expect(missingOf(def, FORMULA)).toEqual(
      aggregation.count('m__currencyMissing', {
        filter: filter.and([
          filter.isNotNull('price'),
          filter.isNull('currency'),
        ]),
      }),
    );
  });

  it.each(KINDS)(
    'counts none beside %s where the source holds one in every record',
    (_, metric) => {
      const def = narrowed(hosted(), CHEAP, { currency: NOT_NULL });
      expect(aliases(def, over(metric))).toEqual(TWO);
    },
  );

  it.each(KINDS)(
    'counts the records beside %s whose currency is masked, though declared non-null',
    (_, metric) => {
      const def = narrowed(hosted(), EVERY, { currency: MASKED });
      const config = over(metric);
      expect(aliases(def, config)).toEqual([...TWO, 'm__currencyMissing']);
      // 100 dollars and 50 whose currency this reader may not see.
      const rows = [
        {
          m: 150,
          m__currencies: 1,
          m__currency: 'USD',
          m__currencyMissing: 1,
        },
      ];
      const view = projectAnalysis(def, config, rows);
      const column = view.columns.find(one => one.alias === 'm')!;
      expect(view.rows[0]!.m).toBe(150);
      expect(rowCurrency(view.rows[0]!, column)).toBeUndefined();
      expect(column.numberFormat?.currency).toBeUndefined();
    },
  );

  it.each(KINDS)(
    'leaves %s unchecked whose masked currency takes no check for null',
    (_, metric) => {
      // Whether the rest of the source takes the checks or not.
      for (const operators of [EVERY, MASKED_CHEAP.filter.operators])
        expectUnchecked(
          narrowed(hosted(), operators, { currency: MASKED_CHEAP }),
          metric,
        );
    },
  );

  it('tests a masked operand for null, and none that is NOT NULL', () => {
    const { EQ, GT, LT } = FilterOperator;
    const def = narrowed(hosted(), EVERY, {
      price: MASKED,
      qty: { nullable: false, filter: { operators: [EQ, GT, LT] } },
    });
    expect(missingOf(def, FORMULA)).toEqual(
      aggregation.count('m__currencyMissing', {
        filter: filter.and([
          filter.isNotNull('price'),
          filter.isNull('currency'),
        ]),
      }),
    );
  });

  it.each(KINDS)(
    'checks %s over a source that hides small groups only where its currency is NOT NULL',
    (_, metric) => {
      const hiding = (currency: Partial<FieldDescriptor>) =>
        narrowed(hosted(), EVERY, { currency }, { hidesGroups: true });
      expectUnchecked(hiding(MASKED), metric);
      const config = over(metric);
      expect(aliases(hiding(NOT_NULL), config)).toEqual(TWO);
      expect(
        asked(hiding(NOT_NULL), config)
          .slice(1)
          .map(({ type }) => type),
      ).toEqual([
        AggregationMetricType.DISTINCT_COUNT,
        AggregationMetricType.ANY,
      ]);
    },
  );
});
