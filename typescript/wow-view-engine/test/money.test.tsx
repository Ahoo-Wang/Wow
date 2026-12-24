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

import { act, cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  AggregationFunction,
  AggregationGroupType,
  type QueryModelDescriptor,
  type QuerySemanticType,
  AggregationMetricType,
  AggregationExpressionType,
  QuerySemanticTypes,
  TimeUnit,
  AggregationExpressionOperator,
  DerivedExpressionType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  builtinFieldKindRegistry,
  compileAnalysis,
  compileRecord,
  projectAnalysis,
  serializeCsv,
  validateDefinition,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type FieldDefinition,
  type RecordColumnView,
  type RecordData,
} from '../src/index.js';
import { compileSummaries, recordProjection } from '../src/record/compile.js';
import { compileKanbanCounts, projectKanban } from '../src/record/kanban.js';
import { memorySource } from '../src/testing/index.js';
import { numberFormatOf } from '../src/model/fieldNumeric.js';
import { pageSummaries, projectSummaries } from '../src/record/summaries.js';
import { narrowDefinition } from '../src/capabilities/index.js';
import { numericOf, semanticText } from '../src/capabilities/semantic.js';
import { currencyIssues } from '../src/analysis/currency.js';
import { rowCurrency } from '../src/analysis/columns.js';
import { cellText, csvCellText } from '../src/ui/kit/display.js';
import { formatNumber } from '../src/runtime/reading/numbers.js';
import { inRowCurrency } from '../src/ui/kit/currency.js';
import { analysisCellText } from '../src/ui/analysis/tableColumns.js';
import { analysisFile } from '../src/ui/analysis/exportOffer.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import { DataWorkbench, zhCN } from '../src/ui/index.js';
import {
  analysisConfig,
  ordersDefinition,
  recordConfig,
  testSource,
  resourcesOf,
} from './fixtures.js';
import { formattersFor } from './fixtures/columns.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

const en = formattersFor(defaultMessages);
const zh = formattersFor(zhCN);
const EN = { locale: 'en-US', timeZone: 'UTC' };
const ZH = { locale: 'zh-CN', timeZone: 'UTC' };

const CONTEXT = { timeZone: 'UTC', now: new Date('2026-09-25T00:00:00Z') };

/** Orders whose amount is money in the currency each order holds. */
function moneyDefinition(
  overrides: Partial<DataViewDefinition> = {},
): DataViewDefinition {
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'warehouse', label: 'Warehouse', kind: 'string' },
      { name: 'currency', label: 'Currency', kind: 'string' },
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        summary: [AggregationFunction.SUM],
        numeric: { type: 'money', scale: 2, currencyField: 'currency' },
      },
    ],
    analysis: {
      count: true,
      fields: [
        {
          field: 'warehouse',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'currency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
        {
          field: 'amount',
          groups: [],
          functions: [AggregationFunction.SUM],
        },
      ],
    },
    ...overrides,
  });
}

function sumConfig(
  overrides: Partial<AnalysisViewConfig> = {},
): AnalysisViewConfig {
  return analysisConfig({
    metrics: [
      {
        alias: 'total',
        type: AggregationMetricType.NUMERIC,
        function: AggregationFunction.SUM,
        expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
      },
    ],
    chart: {
      type: 'bar',
      cartesian: { x: 'warehouse', series: [{ metric: 'total' }] },
    },
    ...overrides,
  });
}

describe('the descriptor’s numeric semantics (#3552)', () => {
  const narrowed = (semantic: QuerySemanticType, field?: FieldDefinition) => {
    const definition = ordersDefinition(
      field
        ? {
            fields: ordersDefinition().fields.map(one =>
              one.name === 'amount' ? field : one,
            ),
          }
        : {},
    );
    const descriptor: QueryModelDescriptor = ordersDescriptor({
      fields: [
        ...ordersDescriptor().fields.filter(one => one.path !== 'amount'),
        describedField('amount', { types: ['number'] as never, semantic }),
      ],
    });
    return narrowDefinition(
      definition,
      descriptor,
      builtinFieldKindRegistry,
    ).definition.fields.find(one => one.name === 'amount');
  };

  it('writes DECIMAL and MONEY onto the field as its `numeric`', () => {
    expect(
      narrowed({ type: QuerySemanticTypes.DECIMAL, scale: 3 })?.numeric,
    ).toEqual({
      type: 'decimal',
      scale: 3,
    });
    expect(
      narrowed({ type: QuerySemanticTypes.MONEY, scale: 0, currency: 'jpy' })
        ?.numeric,
    ).toEqual({ type: 'money', scale: 0, currency: 'JPY' });
    expect(
      narrowed({
        type: QuerySemanticTypes.MONEY,
        scale: 2,
        currencyField: 'currency',
      })?.numeric,
    ).toEqual({ type: 'money', scale: 2, currencyField: 'currency' });
  });

  it('keeps what the definition declares, and its own format wins', () => {
    const declared: FieldDefinition = {
      name: 'amount',
      label: 'Amount',
      kind: 'number',
      numberFormat: { style: 'currency', currency: 'USD' },
    };
    const field = narrowed(
      { type: QuerySemanticTypes.MONEY, scale: 0, currency: 'JPY' },
      declared,
    );
    expect(numberFormatOf(field)).toEqual({
      style: 'currency',
      currency: 'USD',
    });
  });

  it('reads a semantic it could not write as none, rather than guessing', () => {
    expect(
      numericOf({ type: QuerySemanticTypes.DECIMAL, scale: -1 }),
    ).toBeUndefined();
    expect(
      numericOf({ type: QuerySemanticTypes.DECIMAL, scale: 1.5 }),
    ).toBeUndefined();
    expect(
      numericOf({ type: QuerySemanticTypes.MONEY, scale: 2, currency: 'yuan' }),
    ).toBeUndefined();
    expect(
      numericOf({
        type: QuerySemanticTypes.MONEY,
        scale: 2,
        currencyField: 'a b',
      }),
    ).toBeUndefined();
    expect(
      numericOf({ type: QuerySemanticTypes.TEMPORAL_DATE }),
    ).toBeUndefined();
  });

  it('names every semantic in a mismatch — money is never called a date', () => {
    expect(semanticText({ type: QuerySemanticTypes.TEMPORAL_DATE })).toBe(
      'date',
    );
    expect(semanticText({ type: QuerySemanticTypes.DECIMAL, scale: 2 })).toBe(
      'decimal scale 2',
    );
    expect(
      semanticText({
        type: QuerySemanticTypes.MONEY,
        scale: 2,
        currency: 'CNY',
      }),
    ).toBe('money CNY scale 2');
    expect(
      semanticText({
        type: QuerySemanticTypes.MONEY,
        scale: 2,
        currencyField: 'currency',
      }),
    ).toBe('money by currency scale 2');
  });

  it('names a time semantic by its unit, milliseconds where it names none', () => {
    expect(semanticText({ type: QuerySemanticTypes.TEMPORAL_EPOCH })).toBe(
      'epoch milliseconds',
    );
    expect(
      semanticText({
        type: QuerySemanticTypes.TEMPORAL_EPOCH,
        timeUnit: TimeUnit.SECONDS,
      }),
    ).toBe('epoch seconds');
    expect(
      semanticText({
        type: QuerySemanticTypes.TEMPORAL_FORMATTED,
        pattern: 'yyyy-MM-dd',
      }),
    ).toBe('text yyyy-MM-dd');
    // A semantic this engine does not know yet is named by its type.
    expect(
      semanticText({ type: QuerySemanticTypes.DURATION } as QuerySemanticType),
    ).toBe('duration');
  });

  it('says so when a date field is described as money', () => {
    const descriptor = ordersDescriptor({
      fields: [
        ...ordersDescriptor().fields,
        describedField('placedAt', {
          types: ['number'] as never,
          semantic: {
            type: QuerySemanticTypes.MONEY,
            scale: 2,
            currency: 'CNY',
          },
        }),
      ],
    });
    const definition = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        { name: 'placedAt', label: 'Placed', kind: 'datetime' },
      ],
    });
    const { findings } = narrowDefinition(
      definition,
      descriptor,
      builtinFieldKindRegistry,
    );
    expect(
      findings.find(
        found => found.code === 'capability.field.temporal-mismatch',
      )?.params,
    ).toEqual({
      field: 'placedAt',
      declared: 'epoch milliseconds',
      described: 'money CNY scale 2',
    });
  });

  it('refuses a `numeric` the engine cannot write, at admission', () => {
    const definition = ordersDefinition({
      fields: [
        ...ordersDefinition().fields.filter(one => one.name !== 'amount'),
        {
          name: 'amount',
          label: 'Amount',
          kind: 'number',
          numeric: { type: 'money', scale: 2, currency: 'yuan' },
        },
      ],
    });
    expect(
      validateDefinition(definition, builtinFieldKindRegistry).map(
        found => found.code,
      ),
    ).toContain('definition.field.numeric-invalid');
    expect(
      validateDefinition(moneyDefinition(), builtinFieldKindRegistry).filter(
        found => found.severity === 'error',
      ),
    ).toEqual([]);
  });
});

describe('formatting by scale and currency', () => {
  const format = (numeric: FieldDefinition['numeric']) =>
    numberFormatOf({ numeric });

  it('writes JPY with no decimals and CNY with two', () => {
    const jpy = format({ type: 'money', scale: 0, currency: 'JPY' });
    const cny = format({ type: 'money', scale: 2, currency: 'CNY' });
    expect(formatNumber(1234.5, jpy, 'en-US')).toBe('¥1,235');
    expect(formatNumber(1234.5, cny, 'zh-CN')).toBe('¥1,234.50');
    // In the surface's language: yen on a Chinese page is marked as yen.
    expect(formatNumber(1234.5, jpy, 'zh-CN')).toBe('JP¥1,235');
  });

  it('writes a decimal to its scale, in no currency', () => {
    const decimal = format({ type: 'decimal', scale: 3 });
    expect(formatNumber(1234.5, decimal, 'en-US')).toBe('1,234.500');
  });

  it('writes a record’s amount in the currency that record holds', () => {
    const column = {
      kind: 'number',
      numberFormat: format({
        type: 'money',
        scale: 2,
        currencyField: 'currency',
      }),
      currencyPath: 'currency',
    };
    const text = (row: RecordData) =>
      cellText(row.amount, inRowCurrency(column, row), en, EN);
    expect(text({ amount: 12, currency: 'USD' })).toBe('$12.00');
    expect(text({ amount: 10, currency: 'cny' })).toBe('CN¥10.00');
    // A currency the engine cannot write is never guessed: digits only.
    expect(text({ amount: 12, currency: 'dollars' })).toBe('12.00');
    expect(text({ amount: 12 })).toBe('12.00');
  });

  it('writes a nested amount in the currency beside it', () => {
    const column = {
      kind: 'number',
      numberFormat: { minimumFractionDigits: 2, maximumFractionDigits: 2 },
      currencyPath: 'price.currency',
    };
    const row = { price: { amount: 5, currency: 'EUR' } };
    expect(cellText(5, inRowCurrency(column, row), en, EN)).toBe('€5.00');
  });
});

describe('record views of row-currency money', () => {
  it('ask for the currency with the amount, shown or not', () => {
    const definition = moneyDefinition();
    const config = recordConfig({
      table: { columns: [{ field: 'id' }, { field: 'amount' }] },
    });
    expect(recordProjection(definition, config).include).toContain('currency');
    const query = compileRecord(definition, config, {
      kinds: builtinFieldKindRegistry,
      context: CONTEXT,
      page: { index: 1 },
    });
    expect(JSON.stringify(query)).toContain('currency');
  });

  it('total a page in its one currency, and refuse a total across several', () => {
    const definition = moneyDefinition();
    const config = recordConfig({
      summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
    });
    const one = projectSummaries(definition, config, {
      scope: 'page',
      rows: [
        { amount: 1, currency: 'JPY' },
        { amount: 2, currency: 'JPY' },
      ],
    });
    expect(one.cells[0]).toMatchObject({
      value: 3,
      currency: { type: 'one', code: 'JPY' },
    });
    const mixed = pageSummaries(one.cells, [
      { key: 1, data: { amount: 1, currency: 'JPY' } },
      { key: 2, data: { amount: 2, currency: 'USD' } },
    ]);
    expect(mixed.cells[0]).toMatchObject({
      value: null,
      currency: { type: 'mixed', count: 2 },
    });
  });

  it('ask the whole range which currencies it holds', () => {
    const definition = moneyDefinition();
    const config = recordConfig({
      summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
    });
    const query = compileSummaries(
      definition,
      config,
      builtinFieldKindRegistry,
      CONTEXT,
    );
    expect(query?.metrics.map(metric => metric.alias)).toEqual([
      'amount_sum',
      'amount_sum__currencies',
      'amount_sum__currency',
      'amount_sum__currencyMissing',
    ]);
    const total = projectSummaries(definition, config, {
      scope: 'total',
      result: [
        {
          amount_sum: 30,
          amount_sum__currencies: 2,
          amount_sum__currency: 'JPY',
        },
      ],
    });
    expect(total.cells[0]).toMatchObject({
      value: null,
      currency: { type: 'mixed', count: 2 },
    });
  });

  it('write the amount raw in a file, its currency in a column beside it', () => {
    const column: RecordColumnView & { currencyOf?: RecordColumnView } = {
      field: 'amount',
      label: 'Amount',
      kind: 'number',
      cell: 'number',
      sortable: false,
      numberFormat: { minimumFractionDigits: 2, maximumFractionDigits: 2 },
      numeric: { type: 'money', scale: 2, currencyField: 'currency' },
      currencyPath: 'currency',
    };
    expect(csvCellText(1204.5, column, en, EN)).toBe('1204.5');
    // A format the author wrote stays the file's too.
    expect(
      csvCellText(
        1204.5,
        { numberFormat: { style: 'currency', currency: 'USD' } },
        en,
        EN,
      ),
    ).toBe('$1,204.50');
    const text = serializeCsv(
      [{ amount: 1204.5, currency: 'USD' }],
      [
        column,
        {
          ...column,
          field: 'currency',
          label: 'Amount (currency)',
          currencyOf: column,
        },
      ],
      (value, one) =>
        one.currencyOf ? String(value) : csvCellText(value, one, en, EN),
    );
    expect(text).toContain('Amount,Amount (currency)\r\n1204.5,USD\r\n');
  });
});

describe('analyses of row-currency money', () => {
  it('ask each money metric which currencies its records hold', () => {
    const query = compileAnalysis(moneyDefinition(), sumConfig(), {
      kinds: builtinFieldKindRegistry,
      context: CONTEXT,
    });
    expect(query.metrics.map(metric => metric.alias)).toEqual([
      'total',
      'total__currencies',
      'total__currency',
      'total__currencyMissing',
    ]);
  });

  it('ask nothing the source cannot answer, and say the total is unchecked', () => {
    const definition = moneyDefinition({
      analysis: {
        ...moneyDefinition().analysis!,
        fields: moneyDefinition().analysis!.fields.map(field =>
          field.field === 'currency'
            ? { ...field, any: false, distinctCount: false }
            : field,
        ),
      },
    });
    const query = compileAnalysis(definition, sumConfig(), {
      kinds: builtinFieldKindRegistry,
      context: CONTEXT,
    });
    expect(query.metrics.map(metric => metric.alias)).toEqual(['total']);
    expect(
      currencyIssues(definition, sumConfig(), []).map(found => found.code),
    ).toEqual(['analysis.metric.currency-unchecked']);
  });

  it('writes a result in its one currency, axis and all', () => {
    const view = projectAnalysis(moneyDefinition(), sumConfig(), [
      {
        warehouse: 'A',
        total: 1234.5,
        total__currencies: 1,
        total__currency: 'JPY',
      },
      {
        warehouse: 'B',
        total: 10,
        total__currencies: 1,
        total__currency: 'JPY',
      },
    ]);
    const total = view.columns.find(column => column.alias === 'total')!;
    expect(total.numberFormat).toMatchObject({
      style: 'currency',
      currency: 'JPY',
    });
    expect(
      analysisCellText(view.rows[0].total, total, en, EN, view.rows[0]),
    ).toBe('¥1,234.50');
  });

  it('shows no sum where a group mixes currencies, and says why', () => {
    const definition = moneyDefinition();
    const view = projectAnalysis(definition, sumConfig(), [
      {
        warehouse: 'A',
        total: 1234.5,
        total__currencies: 2,
        total__currency: 'JPY',
      },
      {
        warehouse: 'B',
        total: 10,
        total__currencies: 1,
        total__currency: 'USD',
      },
    ]);
    const total = view.columns.find(column => column.alias === 'total')!;
    expect(view.rows[0].total).toBeNull();
    // What is drawn is in one currency, so the axis is in it.
    expect(total.numberFormat?.currency).toBe('USD');
    expect(analysisCellText(null, total, zh, ZH, view.rows[0])).toBe(
      '多种货币',
    );
    expect(analysisCellText(10, total, en, EN, view.rows[1])).toBe('$10.00');
    expect(currencyIssues(definition, sumConfig(), view.rows)).toEqual([
      expect.objectContaining({
        code: 'analysis.result.mixed-currency',
        severity: 'warning',
        params: {
          metric: 'total',
          field: 'currency',
          currencyField: 'currency',
        },
      }),
    ]);
  });

  it('reads each currency in its own row once grouped by currency', () => {
    const config = sumConfig({
      groups: [
        {
          alias: 'currency',
          field: 'currency',
          type: AggregationGroupType.TERMS,
        },
      ],
      chart: {
        type: 'bar',
        cartesian: { x: 'currency', series: [{ metric: 'total' }] },
      },
    });
    const view = projectAnalysis(moneyDefinition(), config, [
      {
        currency: 'JPY',
        total: 1234.5,
        total__currencies: 1,
        total__currency: 'JPY',
      },
      {
        currency: 'CNY',
        total: 10,
        total__currencies: 1,
        total__currency: 'CNY',
      },
    ]);
    const total = view.columns.find(column => column.alias === 'total')!;
    const texts = view.rows.map(row =>
      analysisCellText(row.total, total, zh, ZH, row),
    );
    // The field's scale holds for every currency it is in (#3552).
    expect(texts).toEqual(['JP¥1,234.50', '¥10.00']);
    expect(currencyIssues(moneyDefinition(), config, view.rows)).toEqual([]);
    // The file: the number itself, and its currency beside it.
    const file = analysisFile(view, zh, ZH);
    expect(file.rows).toEqual([
      ['JPY', '1234.5', 'JPY'],
      ['CNY', '10', 'CNY'],
    ]);
    expect(file.columns.map(column => column.label).slice(2)).toEqual([
      expect.stringContaining('（币种）'),
    ]);
  });

  it('keeps a derived ratio of mixed amounts off the screen too', () => {
    const config = sumConfig({
      metrics: [
        ...sumConfig().metrics,
        { alias: 'orders', type: AggregationMetricType.COUNT },
        {
          alias: 'aov',
          type: AggregationMetricType.DERIVED,
          expression: {
            type: DerivedExpressionType.BINARY,
            operator: AggregationExpressionOperator.DIVIDE,
            left: { type: DerivedExpressionType.METRIC_REF, metric: 'total' },
            right: { type: DerivedExpressionType.METRIC_REF, metric: 'orders' },
          } as never,
          format: { style: 'currency' },
        },
      ],
    });
    const view = projectAnalysis(moneyDefinition(), config, [
      {
        warehouse: 'A',
        total: 30,
        orders: 3,
        aov: 10,
        total__currencies: 2,
        total__currency: 'JPY',
      },
      {
        warehouse: 'B',
        total: 30,
        orders: 3,
        aov: 10,
        total__currencies: 1,
        total__currency: 'USD',
      },
    ]);
    const aov = view.columns.find(column => column.alias === 'aov')!;
    expect(view.rows[0].aov).toBeNull();
    expect(analysisCellText(null, aov, en, EN, view.rows[0])).toBe(
      'Mixed currencies',
    );
    expect(analysisCellText(10, aov, en, EN, view.rows[1])).toBe('$10.00');
  });
});

describe('what a result grouped by its currency says', () => {
  it('nothing, though its whole still holds several', () => {
    const config = sumConfig({
      groups: [
        {
          alias: 'currency',
          field: 'currency',
          type: AggregationGroupType.TERMS,
        },
      ],
    });
    expect(
      currencyIssues(moneyDefinition(), config, [
        {
          currency: 'JPY',
          total: 1,
          total__currencies: 1,
          total__currency: 'JPY',
        },
        { total: null, total__currencies: 2, total__currency: 'JPY' },
      ]),
    ).toEqual([]);
  });
});

describe('the analysis workbench over mixed currencies', () => {
  afterEach(cleanup);

  /** Two warehouses, one of them selling in two currencies, and the whole. */
  function source() {
    return testSource({
      aggregate: vi.fn(
        (query: {
          groupBy?: { field?: string }[];
        }): Promise<{ rows: RecordData[] }> => {
          const byCurrency = query.groupBy?.some(
            group => group.field === 'currency',
          );
          if (byCurrency)
            return Promise.resolve({
              rows: [
                {
                  warehouse: 'A',
                  currency: 'JPY',
                  total: 100,
                  total__currencies: 1,
                  total__currency: 'JPY',
                },
                {
                  warehouse: 'A',
                  currency: 'USD',
                  total: 5,
                  total__currencies: 1,
                  total__currency: 'USD',
                },
              ],
            });
          return Promise.resolve({
            rows: [
              {
                warehouse: 'A',
                total: 105,
                total__currencies: 2,
                total__currency: 'JPY',
              },
              {
                warehouse: 'B',
                total: 7,
                total__currencies: 1,
                total__currency: 'USD',
              },
            ],
          });
        },
      ),
    });
  }

  it('says which groups have no total, and groups by currency on one press', async () => {
    const from = source();
    const engine = new ViewEngine({
      resources: resourcesOf([moneyDefinition()], () => from),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'by-warehouse',
            definitionId: 'orders',
            title: 'By warehouse',
            scope: 'personal',
            revision: '1',
            config: sumConfig({ layout: 'table' }),
          },
        ],
      }),
    });
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="by-warehouse"
        viewKinds={['analysis']}
        locale="en-US"
      />,
    );
    const user = userEvent.setup({ pointerEventsCheck: 0 });

    const strip = await waitFor(() => {
      const found = document.querySelector('[data-slot="analysis-currency"]');
      expect(found).not.toBeNull();
      return found as HTMLElement;
    });
    expect(strip.textContent).toContain('several currencies');
    expect(await screen.findByText('Mixed currencies')).toBeTruthy();
    expect(screen.getByText('$7.00')).toBeTruthy();

    await user.click(screen.getByRole('button', { name: 'Group by Currency' }));
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="analysis-currency"]'),
      ).toBeNull(),
    );
    expect(await screen.findByText('¥100.00')).toBeTruthy();
    expect(screen.getByText('$5.00')).toBeTruthy();
    expect(screen.queryByText('Mixed currencies')).toBeNull();
  });

  it('groups by currency without running edits that wait for Apply (#9951)', async () => {
    const from = source();
    const engine = new ViewEngine({
      resources: resourcesOf([moneyDefinition()], () => from),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'by-warehouse',
            definitionId: 'orders',
            title: 'By warehouse',
            scope: 'personal',
            revision: '1',
            config: sumConfig({ layout: 'table' }),
          },
        ],
      }),
    });
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="by-warehouse"
        viewKinds={['analysis']}
        locale="en-US"
      />,
    );
    const user = userEvent.setup({ pointerEventsCheck: 0 });
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="analysis-currency"]'),
      ).not.toBeNull(),
    );
    const runtime = engine.openRuntimes()[0]!;
    // A condition typed and not applied.
    act(() =>
      runtime.edit({
        filter: {
          op: 'and',
          children: [
            { field: 'warehouse', operator: FilterOperator.EQ, value: 'EU' },
          ],
        },
      }),
    );
    const ran = vi.mocked(from.aggregate).mock.calls.length;

    await user.click(screen.getByRole('button', { name: 'Group by Currency' }));

    await waitFor(() =>
      expect(
        (runtime.getSnapshot().draft as AnalysisViewConfig).groups.map(
          group => group.field,
        ),
      ).toContain('currency'),
    );
    expect(vi.mocked(from.aggregate).mock.calls.length).toBe(ran);
    const applied = runtime.getSnapshot().applied as AnalysisViewConfig;
    expect(applied.groups.map(group => group.field)).not.toContain('currency');
    expect(JSON.stringify(applied.filter)).not.toContain('EU');
  });
});

describe('a derived amount over money in each record’s currency', () => {
  it('is admitted without a currency of its own: its rows say theirs', async () => {
    const { validateAnalysis } = await import('../src/index.js');
    const config = sumConfig({
      metrics: [
        ...sumConfig().metrics,
        { alias: 'orders', type: AggregationMetricType.COUNT },
        {
          alias: 'aov',
          type: AggregationMetricType.DERIVED,
          expression: {
            type: DerivedExpressionType.BINARY,
            operator: AggregationExpressionOperator.DIVIDE,
            left: { type: DerivedExpressionType.METRIC_REF, metric: 'total' },
            right: { type: DerivedExpressionType.METRIC_REF, metric: 'orders' },
          } as never,
          format: { style: 'currency' },
        },
      ],
    });
    const codes = (definition: DataViewDefinition) =>
      validateAnalysis(definition, config, builtinFieldKindRegistry).map(
        found => found.code,
      );
    expect(codes(moneyDefinition())).not.toContain(
      'analysis.derived.currency-unknown',
    );
    const plain = moneyDefinition({
      fields: moneyDefinition().fields.map(field =>
        field.name === 'amount' ? { ...field, numeric: undefined } : field,
      ),
    });
    expect(codes(plain)).toContain('analysis.derived.currency-unknown');
  });
});

describe('uncurrencied amounts beside currencied ones (#10776)', () => {
  it('never stamps an analysis group or column with USD when an amount has no currency', async () => {
    const def = moneyDefinition();
    const config = sumConfig();
    const query = compileAnalysis(def, config, {
      kinds: builtinFieldKindRegistry,
      context: CONTEXT,
    });
    const run = async (records: RecordData[]) => {
      const { rows } = await memorySource(records).aggregate(query);
      const view = projectAnalysis(def, config, rows as RecordData[], {
        context: CONTEXT,
      });
      const column = view.columns.find(one => one.alias === 'total')!;
      return { view, column };
    };

    // USD + null currency in the same group: unknown currency, never USD.
    const mixedNull = await run([
      { id: '1', warehouse: 'A', amount: 100, currency: 'USD' },
      { id: '2', warehouse: 'A', amount: 50, currency: null },
    ]);
    expect(mixedNull.view.rows[0]?.total).toBe(150);
    expect(
      rowCurrency(mixedNull.view.rows[0], mixedNull.column),
    ).toBeUndefined();
    expect(mixedNull.column.numberFormat?.currency).toBeUndefined();

    // Missing currency property behaves the same as null.
    const omitted = await run([
      { id: '1', warehouse: 'A', amount: 100, currency: 'USD' },
      { id: '2', warehouse: 'A', amount: 50 },
    ]);
    expect(rowCurrency(omitted.view.rows[0], omitted.column)).toBeUndefined();
    expect(omitted.column.numberFormat?.currency).toBeUndefined();

    // One group all USD beside one with USD + null: only the all-USD group reads USD.
    const twoGroups = await run([
      { id: '1', warehouse: 'A', amount: 100, currency: 'USD' },
      { id: '2', warehouse: 'A', amount: 50, currency: null },
      { id: '3', warehouse: 'B', amount: 80, currency: 'USD' },
    ]);
    expect(twoGroups.column.numberFormat?.currency).toBeUndefined();
    const rowA = twoGroups.view.rows.find(row => row.warehouse === 'A');
    const rowB = twoGroups.view.rows.find(row => row.warehouse === 'B');
    expect(rowCurrency(rowA, twoGroups.column)).toBeUndefined();
    expect(rowCurrency(rowB, twoGroups.column)).toEqual({
      type: 'one',
      code: 'USD',
    });

    // A record with no amount adds nothing to the sum, so its missing currency is ignored.
    const nullAmount = await run([
      { id: '1', warehouse: 'A', amount: 100, currency: 'USD' },
      { id: '2', warehouse: 'A', amount: null, currency: null },
    ]);
    expect(rowCurrency(nullAmount.view.rows[0], nullAmount.column)).toEqual({
      type: 'one',
      code: 'USD',
    });
    expect(nullAmount.column.numberFormat?.currency).toBe('USD');

    // Two distinct currencies plus a null currency stays mixed (mixed > unknown > one).
    const mixedAndNull = await run([
      { id: '1', warehouse: 'A', amount: 100, currency: 'USD' },
      { id: '2', warehouse: 'A', amount: 50, currency: 'EUR' },
      { id: '3', warehouse: 'A', amount: 25, currency: null },
    ]);
    expect(mixedAndNull.view.rows[0]?.total).toBeNull();
    expect(rowCurrency(mixedAndNull.view.rows[0], mixedAndNull.column)).toEqual(
      { type: 'mixed', count: 2 },
    );

    // Both records in USD keep USD.
    const allUsd = await run([
      { id: '1', warehouse: 'A', amount: 100, currency: 'USD' },
      { id: '2', warehouse: 'A', amount: 50, currency: 'USD' },
    ]);
    expect(allUsd.view.rows[0]?.total).toBe(150);
    expect(rowCurrency(allUsd.view.rows[0], allUsd.column)).toEqual({
      type: 'one',
      code: 'USD',
    });
    expect(allUsd.column.numberFormat?.currency).toBe('USD');
  });

  it('scopes the missing-currency count to a conditioned metric’s own filter', async () => {
    const def = moneyDefinition({
      fields: [
        ...moneyDefinition().fields,
        { name: 'status', label: 'Status', kind: 'string' },
      ],
    });
    const config = sumConfig({
      metrics: [
        {
          alias: 'total',
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'amount',
          },
          filter: {
            op: 'and',
            children: [
              { field: 'status', operator: FilterOperator.EQ, value: 'paid' },
            ],
          },
        },
      ],
    });
    const query = compileAnalysis(def, config, {
      kinds: builtinFieldKindRegistry,
      context: CONTEXT,
    });

    // Uncurrencied record is outside the metric's own filter -> paid total stays USD.
    const outside = await memorySource([
      { id: '1', warehouse: 'A', status: 'paid', amount: 100, currency: 'USD' },
      {
        id: '2',
        warehouse: 'A',
        status: 'unpaid',
        amount: 50,
        currency: null,
      },
    ]).aggregate(query);
    const outsideView = projectAnalysis(
      def,
      config,
      outside.rows as RecordData[],
      {
        context: CONTEXT,
      },
    );
    const outsideCol = outsideView.columns.find(one => one.alias === 'total')!;
    expect(rowCurrency(outsideView.rows[0], outsideCol)).toEqual({
      type: 'one',
      code: 'USD',
    });

    // Uncurrencied record matches the metric's own filter -> currency becomes unknown.
    const inside = await memorySource([
      { id: '1', warehouse: 'A', status: 'paid', amount: 100, currency: 'USD' },
      { id: '2', warehouse: 'A', status: 'paid', amount: 50, currency: null },
    ]).aggregate(query);
    const insideView = projectAnalysis(
      def,
      config,
      inside.rows as RecordData[],
      {
        context: CONTEXT,
      },
    );
    const insideCol = insideView.columns.find(one => one.alias === 'total')!;
    expect(rowCurrency(insideView.rows[0], insideCol)).toBeUndefined();
    expect(insideCol.numberFormat?.currency).toBeUndefined();
  });

  it('agrees between record page and total summaries for uncurrencied amounts', async () => {
    const def = moneyDefinition();
    const config = recordConfig({
      summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
    });
    const query = compileSummaries(
      def,
      config,
      builtinFieldKindRegistry,
      CONTEXT,
    )!;

    const cases: readonly {
      name: string;
      rows: RecordData[];
      value: number | null;
      currency:
        | { type: 'one'; code: string }
        | { type: 'mixed'; count: number }
        | undefined;
    }[] = [
      {
        name: 'USD + null currency',
        rows: [
          { id: '1', amount: 100, currency: 'USD' },
          { id: '2', amount: 50, currency: null },
        ],
        value: 150,
        currency: undefined,
      },
      {
        name: 'USD + null amount with null currency',
        rows: [
          { id: '1', amount: 100, currency: 'USD' },
          { id: '2', amount: null, currency: null },
        ],
        value: 100,
        currency: { type: 'one', code: 'USD' },
      },
      {
        name: 'all USD',
        rows: [
          { id: '1', amount: 100, currency: 'USD' },
          { id: '2', amount: 50, currency: 'USD' },
        ],
        value: 150,
        currency: { type: 'one', code: 'USD' },
      },
      {
        name: 'USD + EUR + null currency stays mixed',
        rows: [
          { id: '1', amount: 100, currency: 'USD' },
          { id: '2', amount: 50, currency: 'EUR' },
          { id: '3', amount: 25, currency: null },
        ],
        value: null,
        currency: { type: 'mixed', count: 2 },
      },
    ];

    for (const entry of cases) {
      const page = projectSummaries(def, config, {
        scope: 'page',
        rows: entry.rows,
      });
      const { rows: aggregated } = await memorySource(entry.rows).aggregate(
        query,
      );
      const total = projectSummaries(def, config, {
        scope: 'total',
        result: aggregated as RecordData[],
      });
      expect(page.cells[0]?.value, `page value: ${entry.name}`).toBe(
        entry.value,
      );
      expect(page.cells[0]?.currency, `page currency: ${entry.name}`).toEqual(
        entry.currency,
      );
      expect(total.cells[0]?.value, `total value: ${entry.name}`).toBe(
        entry.value,
      );
      expect(total.cells[0]?.currency, `total currency: ${entry.name}`).toEqual(
        entry.currency,
      );
    }
  });

  it('marks money unchecked when the source cannot run COUNT', () => {
    const def = moneyDefinition({
      analysis: { ...moneyDefinition().analysis!, count: false },
    });
    const query = compileAnalysis(def, sumConfig(), {
      kinds: builtinFieldKindRegistry,
      context: CONTEXT,
    });
    expect(query.metrics.map(metric => metric.alias)).toEqual(['total']);
    expect(
      currencyIssues(def, sumConfig(), []).map(found => found.code),
    ).toEqual(['analysis.metric.currency-unchecked']);

    const summaryQuery = compileSummaries(
      def,
      recordConfig({
        summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
      }),
      builtinFieldKindRegistry,
      CONTEXT,
    );
    expect(summaryQuery?.metrics.map(metric => metric.alias)).toEqual([
      'amount_sum',
    ]);
  });

  it('keeps kanban lane summaries uncurrencied when a lane holds an amount without a currency', async () => {
    const def = moneyDefinition({
      fields: [
        ...moneyDefinition().fields,
        {
          name: 'status',
          label: 'Status',
          kind: 'enum',
          options: [
            { value: 'open', label: 'Open' },
            { value: 'closed', label: 'Closed' },
          ],
        },
      ],
    });
    const config = recordConfig({
      layout: 'kanban',
      kanban: { lane: 'status' },
      summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
    });
    const query = compileKanbanCounts(
      def,
      config,
      builtinFieldKindRegistry,
      CONTEXT,
    )!;
    const records: RecordData[] = [
      { id: '1', status: 'open', amount: 100, currency: 'USD' },
      { id: '2', status: 'open', amount: 50, currency: null },
      { id: '3', status: 'closed', amount: 80, currency: 'USD' },
    ];
    const { rows: counts } = await memorySource(records).aggregate(query);
    const view = projectKanban(
      def,
      config,
      [
        {
          lane: {
            id: 'open',
            value: 'open',
            option: { value: 'open', label: 'Open' },
          },
          page: { list: records.slice(0, 2), total: 2, exact: true },
          index: 1,
        },
        {
          lane: {
            id: 'closed',
            value: 'closed',
            option: { value: 'closed', label: 'Closed' },
          },
          page: { list: records.slice(2), total: 1, exact: true },
          index: 1,
        },
      ],
      counts as RecordData[],
    );
    const open = view.lanes?.find(lane => lane.id === 'open');
    const closed = view.lanes?.find(lane => lane.id === 'closed');
    expect(open?.summaries?.cells[0]).toMatchObject({ value: 150 });
    expect(open?.summaries?.cells[0]?.currency).toBeUndefined();
    expect(closed?.summaries?.cells[0]).toMatchObject({
      value: 80,
      currency: { type: 'one', code: 'USD' },
    });
  });

  it('drops an empty metric filter tree cleanly when compiling missing-currency count', () => {
    const def = moneyDefinition();
    const config = sumConfig({
      metrics: [
        {
          alias: 'total',
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'amount',
          },
          filter: { op: 'and', children: [] },
        },
      ],
    });
    const query = compileAnalysis(def, config, {
      kinds: builtinFieldKindRegistry,
      context: CONTEXT,
    });
    const missing = query.metrics.find(
      metric => metric.alias === 'total__currencyMissing',
    );
    expect(missing).toEqual({
      type: AggregationMetricType.COUNT,
      alias: 'total__currencyMissing',
      filter: {
        op: 'and',
        operands: [
          { field: 'amount', op: FilterOperator.IS_NOT_NULL },
          { field: 'currency', op: FilterOperator.IS_NULL },
        ],
      },
    });
  });
});
