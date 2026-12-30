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

import { parseJson } from '@ahoo-wang/wow-client';
import {
  AggregationMetricType,
  AggregationFunction,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  validateRecord,
  type DataViewDefinition,
  type Issue,
  type RecordViewConfig,
} from '../src/index.js';
import { pageSummaries, projectSummaries } from '../src/record/summaries.js';
import { summaryMetrics } from '../src/record/compile.js';
import { summaryCurrency } from '../src/record/summaryCurrency.js';
import { formatNumber } from '../src/runtime/reading/numbers.js';

function definition(
  overrides: Partial<DataViewDefinition> = {},
): DataViewDefinition {
  return {
    id: 'orders',
    title: 'Orders',
    kind: 'data',
    source: 'orders',
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        summary: [AggregationFunction.SUM, AggregationFunction.AVG],
        numberFormat: { style: 'currency', currency: 'CNY' },
      },
      { name: 'warehouse', label: 'Warehouse', kind: 'string', cell: 'status' },
      {
        name: 'createdAt',
        label: 'Created',
        kind: 'datetime',
        sortable: true,
        // A date carries its earliest and its latest, and no maths.
        summary: [AggregationFunction.MIN, AggregationFunction.MAX],
      },
    ],
    record: { rowKey: 'id', paging: 'paged', layouts: ['table', 'card'] },
    ...overrides,
  };
}

function config(overrides: Partial<RecordViewConfig> = {}): RecordViewConfig {
  return {
    filter: { op: 'and', children: [] },
    filterMode: 'simple',
    refresh: { interval: null },
    kind: 'record',
    sort: [],
    pageSize: 20,
    layout: 'table',
    table: { columns: [{ field: 'id' }, { field: 'amount' }] },
    card: { title: 'id', fields: ['amount'] },
    ...overrides,
  };
}

const codes = (issues: Issue[]) =>
  issues.filter(i => i.severity === 'error').map(i => i.code);

describe('projectSummaries', () => {
  const withSummaries = config({
    summaries: [
      { field: 'amount', function: AggregationFunction.SUM },
      { field: 'amount', function: AggregationFunction.AVG },
      { field: 'id', function: AggregationMetricType.COUNT },
    ],
  });

  it('computes page totals from the rows on screen', () => {
    const row = projectSummaries(definition(), withSummaries, {
      scope: 'page',
      rows: [{ amount: 10 }, { amount: 30 }, { amount: null }],
    });
    expect(row.over).toBe('page');
    expect(row.cells.map(cell => cell.value)).toEqual([40, 20, 3]);
    expect(row.cells[0].label).toBe('Amount');
    expect(row.cells[0].numberFormat).toEqual({
      style: 'currency',
      currency: 'CNY',
    });
  });

  it('reads range totals back by alias', () => {
    const row = projectSummaries(definition(), withSummaries, {
      scope: 'total',
      result: [{ amount_sum: 400, amount_avg: 20, id_count: 20 }],
    });
    expect(row.over).toBe('total');
    expect(row.cells.map(cell => cell.value)).toEqual([400, 20, 20]);
  });

  it('reports a missing number rather than inventing one', () => {
    expect(
      projectSummaries(definition(), withSummaries, {
        scope: 'total',
        result: [],
      }).cells.map(cell => cell.value),
    ).toEqual([null, null, null]);

    expect(
      projectSummaries(definition(), withSummaries, {
        scope: 'page',
        rows: [{ amount: 'x' }],
      }).cells.map(cell => cell.value),
    ).toEqual([null, null, 1]);
  });

  it('handles min and max and a field the definition lost', () => {
    const row = projectSummaries(
      definition(),
      config({
        summaries: [
          { field: 'amount', function: AggregationFunction.MIN },
          { field: 'amount', function: AggregationFunction.MAX },
          { field: 'gone', function: AggregationFunction.SUM },
        ],
      }),
      { scope: 'page', rows: [{ amount: 5 }, { amount: 9 }] },
    );
    expect(row.cells.map(cell => cell.value)).toEqual([5, 9, null]);
    expect(row.cells[2].label).toBe('gone');
  });

  // #6904: wow-client reads an int64 or a decimal field as its exact text,
  // so a Kotlin `Long` or `BigDecimal` amount arrives as "10.50".
  it('adds up the amounts the wire gave as exact text, on a page and beside a total', () => {
    const rows = [
      { id: 'o-1', amount: '10.50' },
      { id: 'o-2', amount: '20.25' },
      { id: 'o-3', amount: 'x' },
    ];
    const sum = config({
      summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
    });
    expect(
      projectSummaries(definition(), sum, { scope: 'page', rows }).cells[0]
        ?.value,
    ).toBe(30.75);
    const total = projectSummaries(definition(), sum, {
      scope: 'total',
      result: [{ amount_sum: 100 }],
    });
    expect(
      pageSummaries(
        total.cells,
        rows.map(data => ({ key: data.id, data })),
      ).cells[0]?.value,
    ).toBe(30.75);
    // The least and the most are the values as they came, digits and all.
    const ends = projectSummaries(
      definition(),
      config({
        summaries: [
          { field: 'amount', function: AggregationFunction.MIN },
          { field: 'amount', function: AggregationFunction.MAX },
        ],
      }),
      { scope: 'page', rows: [...rows, { amount: 15 }] },
    );
    expect(ends.cells.map(cell => cell.value)).toEqual(['10.50', '20.25']);
  });

  it('adds page SUM and AVG in exact decimal arithmetic through both entry points (#10669)', () => {
    const sumAndAvg = config({
      summaries: [
        { field: 'amount', function: AggregationFunction.SUM },
        { field: 'amount', function: AggregationFunction.AVG },
      ],
    });
    const total = projectSummaries(definition(), sumAndAvg, {
      scope: 'total',
      result: [{ amount_sum: 0, amount_avg: 0 }],
    });

    const cases: readonly {
      name: string;
      rows: readonly Record<string, unknown>[];
      sum: number | string | null;
      avg: number | null;
    }[] = [
      {
        name: 'decimal texts whose binary sum would drift (10.10 + 20.20)',
        rows: [
          { id: '1', amount: '10.10' },
          { id: '2', amount: '20.20' },
        ],
        sum: 30.3,
        avg: 15.15,
      },
      {
        name: 'plain decimal numbers whose binary sum would drift (10.1 + 20.2)',
        rows: [
          { id: '1', amount: 10.1 },
          { id: '2', amount: 20.2 },
        ],
        sum: 30.3,
        avg: 15.15,
      },
      {
        name: 'int64 texts past 2^53 whose sum double cannot hold',
        rows: [
          { id: '1', amount: '9007199254740993' },
          { id: '2', amount: '2' },
        ],
        sum: '9007199254740995',
        avg: Number('9007199254740995') / 2,
      },
      {
        name: 'int64 text and plain number past 2^53',
        rows: [
          { id: '1', amount: '9007199254740993' },
          { id: '2', amount: 2 },
        ],
        sum: '9007199254740995',
        avg: Number('9007199254740995') / 2,
      },
      {
        name: 'int64 text whose sum settles back into a double',
        rows: [
          { id: '1', amount: '9007199254740993' },
          { id: '2', amount: 1 },
        ],
        sum: 9007199254740994,
        avg: 9007199254740994 / 2,
      },
      {
        name: 'high-precision decimal texts past double precision',
        rows: [
          { id: '1', amount: '123456789012345.67' },
          { id: '2', amount: '0.01' },
        ],
        sum: '123456789012345.68',
        avg: Number('123456789012345.68') / 2,
      },
      {
        name: 'non-finite numbers yield null rather than NaN',
        rows: [
          { id: '1', amount: Number.NaN },
          { id: '2', amount: 10 },
        ],
        sum: null,
        avg: null,
      },
    ];

    for (const entry of cases) {
      const projected = projectSummaries(definition(), sumAndAvg, {
        scope: 'page',
        rows: entry.rows,
      });
      expect(
        projected.cells.map(cell => cell.value),
        `projectSummaries: ${entry.name}`,
      ).toEqual([entry.sum, entry.avg]);

      const paged = pageSummaries(
        total.cells,
        entry.rows.map((data, index) => ({
          key: String(data.id ?? index),
          data,
        })),
      );
      expect(
        paged.cells.map(cell => cell.value),
        `pageSummaries: ${entry.name}`,
      ).toEqual([entry.sum, entry.avg]);
    }
  });

  it('picks exact MIN and MAX for integers past 2^53 regardless of row order (#9031)', () => {
    const minMax = config({
      summaries: [
        { field: 'amount', function: AggregationFunction.MIN },
        { field: 'amount', function: AggregationFunction.MAX },
      ],
    });
    const ask = (rows: readonly Record<string, unknown>[]) =>
      projectSummaries(definition(), minMax, { scope: 'page', rows }).cells.map(
        cell => cell.value,
      );

    // Two integers one double cannot distinguish, in both orders.
    expect(
      ask([{ amount: '9007199254740992' }, { amount: '9007199254740993' }]),
    ).toEqual(['9007199254740992', '9007199254740993']);
    expect(
      ask([{ amount: '9007199254740993' }, { amount: '9007199254740992' }]),
    ).toEqual(['9007199254740992', '9007199254740993']);

    // Mixed column of numbers and exact texts.
    expect(
      ask([{ amount: 9007199254740992 }, { amount: '9007199254740993' }]),
    ).toEqual([9007199254740992, '9007199254740993']);
    expect(
      ask([{ amount: '9007199254740993' }, { amount: 9007199254740992 }]),
    ).toEqual([9007199254740992, '9007199254740993']);

    // Decimal texts stay exact and keep their text form.
    expect(
      ask([{ amount: '1.0000000000000000' }, { amount: '1.0000000000000001' }]),
    ).toEqual(['1.0000000000000000', '1.0000000000000001']);
  });

  it('includes small scientific-notation decimals normalized by wow-client in page sums, averages and formatting', () => {
    const wire =
      '[{"id":"d-1","amount":1E-7},{"id":"d-2","amount":0E-8},{"id":"d-3","amount":1.2300E-8}]';
    const rows = parseJson(wire, {
      '*': { amount: true },
    }) as { id: string; amount: string }[];
    expect(rows.map(row => row.amount)).toEqual([
      '0.0000001',
      '0.00000000',
      '0.000000012300',
    ]);

    const summaryConfig = config({
      summaries: [
        { field: 'amount', function: AggregationFunction.SUM },
        { field: 'amount', function: AggregationFunction.AVG },
        { field: 'amount', function: AggregationFunction.MIN },
        { field: 'amount', function: AggregationFunction.MAX },
      ],
    });
    const projected = projectSummaries(definition(), summaryConfig, {
      scope: 'page',
      rows,
    });
    const expectedSum = 0.0000001123;
    const expectedAvg = expectedSum / 3;
    expect(projected.cells.map(cell => cell.value)).toEqual([
      expectedSum,
      expectedAvg,
      '0.00000000',
      '0.0000001',
    ]);

    const total = projectSummaries(definition(), summaryConfig, {
      scope: 'total',
      result: [{ amount_sum: 0, amount_avg: 0, amount_min: 0, amount_max: 0 }],
    });
    const paged = pageSummaries(
      total.cells,
      rows.map(data => ({ key: data.id, data })),
    );
    expect(paged.cells.map(cell => cell.value)).toEqual([
      expectedSum,
      expectedAvg,
      '0.00000000',
      '0.0000001',
    ]);

    // Formatted cleanly without raw exponent notation.
    expect(
      formatNumber(rows[0]!.amount as `${number}`, undefined, 'en-US'),
    ).toBe('0.0000001');
    expect(
      formatNumber(rows[1]!.amount as `${number}`, undefined, 'en-US'),
    ).toBe('0');
    expect(
      formatNumber(rows[2]!.amount as `${number}`, undefined, 'en-US'),
    ).toBe('0.0000000123');
    expect(formatNumber(expectedSum, undefined, 'en-US')).toBe('0.0000001123');
  });

  it('returns an empty row when the config asks for no summary', () => {
    expect(
      projectSummaries(definition(), config(), { scope: 'page', rows: [] })
        .cells,
    ).toEqual([]);
  });
});

/**
 * A date column's earliest and latest.
 *
 * They are two of that column's own cells rather than numbers about it, so
 * the kernel keeps the value the record holds and says how it reads — the
 * footer then formats it the way the column formats that cell. Everything
 * here is about that pair: what the comparison runs on, what comes back, and
 * what the two scopes have to agree about.
 */
describe('a date column summarised', () => {
  const dates = config({
    summaries: [
      { field: 'createdAt', function: AggregationFunction.MIN },
      { field: 'createdAt', function: AggregationFunction.MAX },
    ],
  });

  it('picks the earliest and the latest of the rows on screen', () => {
    const row = projectSummaries(definition(), dates, {
      scope: 'page',
      rows: [
        { createdAt: '2026-09-16T01:05:00.000Z' },
        { createdAt: '2026-09-15T02:10:00.000Z' },
        { createdAt: '2026-09-17T08:45:00.000Z' },
        { createdAt: null },
      ],
    });
    // The record's own value, not the instant it was compared as: the
    // column formats it, and a reformatted value is a second reading.
    expect(row.cells.map(cell => cell.value)).toEqual([
      '2026-09-15T02:10:00.000Z',
      '2026-09-17T08:45:00.000Z',
    ]);
    // And it says how it reads, which is how the footer knows not to run it
    // through a number format.
    expect(row.cells.map(cell => cell.cell)).toEqual(['datetime', 'datetime']);
  });

  /**
   * Text compares as text, which is the whole reason the kind's reader is
   * asked. `'2026-09-10'` sorts before `'2026-09-10T00:00:00+08:00'` as a
   * string and after it as an instant — the offset puts that one eight hours
   * earlier — and a string of epoch milliseconds is an instant `Date.parse`
   * cannot read at all.
   */
  it('orders by the instant the value names, whatever shape it came in', () => {
    const shaped = definition({
      fields: [
        ...definition().fields,
        {
          name: 'shipDate',
          label: 'Shipped',
          kind: 'date',
          summary: [AggregationFunction.MIN],
        },
      ],
    });
    const row = projectSummaries(
      shaped,
      config({
        summaries: [
          { field: 'shipDate', function: AggregationFunction.MIN },
          { field: 'createdAt', function: AggregationFunction.MAX },
        ],
      }),
      {
        scope: 'page',
        rows: [
          { shipDate: '2026-09-10', createdAt: 1789723315014 },
          { shipDate: '2026-09-10T00:00:00+08:00', createdAt: '1789723315015' },
          { shipDate: 'not a day', createdAt: 'not an instant' },
        ],
      },
    );
    expect(row.cells.map(cell => cell.value)).toEqual([
      '2026-09-10T00:00:00+08:00',
      '1789723315015',
    ]);
    expect(row.cells[0].cell).toBe('date');
  });

  it('reads the aggregated instant back as the source keeps it', () => {
    const iso = projectSummaries(definition(), dates, {
      scope: 'total',
      result: [
        {
          createdAt_min: '2026-09-15T02:10:00.000Z',
          createdAt_max: 1789723315014,
        },
      ],
    });
    // One source answers MIN on a date with an ISO instant and another with
    // epoch milliseconds; both are moments, and neither is rewritten here.
    expect(iso.cells.map(cell => cell.value)).toEqual([
      '2026-09-15T02:10:00.000Z',
      1789723315014,
    ]);
  });

  it('reports a value that is no moment as missing rather than showing it', () => {
    const row = projectSummaries(definition(), dates, {
      scope: 'total',
      result: [{ createdAt_min: 'whenever', createdAt_max: true }],
    });
    expect(row.cells.map(cell => cell.value)).toEqual([null, null]);
  });

  /**
   * The two scopes read one column one way. `pageSummaries` recomputes the
   * page from the cells the executed config named, so a date reduced to an
   * instant there and to a date here is exactly the drift the two functions
   * sit in one file to prevent.
   */
  it('reduces the page from the executed cells the same way', () => {
    const executed = projectSummaries(definition(), dates, {
      scope: 'total',
      result: [{ createdAt_min: 1789723315014 }],
    });
    const page = pageSummaries(executed.cells, [
      { key: 'A', data: { createdAt: '2026-09-16T01:05:00.000Z' } },
      { key: 'B', data: { createdAt: '2026-09-15T02:10:00.000Z' } },
    ]);
    expect(page.over).toBe('page');
    // Both cells come back from the rows on screen — including the latest,
    // which the aggregation never answered.
    expect(page.cells.map(cell => cell.value)).toEqual([
      '2026-09-15T02:10:00.000Z',
      '2026-09-16T01:05:00.000Z',
    ]);
    expect(page.cells[0].cell).toBe('datetime');
  });

  it('counts rows under a date column rather than dating the count', () => {
    const row = projectSummaries(
      definition(),
      config({
        summaries: [
          { field: 'createdAt', function: AggregationMetricType.COUNT },
        ],
      }),
      { scope: 'page', rows: [{ createdAt: '2026-09-16' }, {}] },
    );
    // A count is a number of rows wherever it is configured, so it names no
    // reading and is not formatted as the column's cells are.
    expect(row.cells[0].value).toBe(2);
    expect(row.cells[0].cell).toBeUndefined();
  });

  it('admits the earliest and the latest, and refuses the maths', () => {
    expect(
      codes(validateRecord(definition(), dates, builtinFieldKindRegistry)),
    ).toEqual([]);
    // Declared or not, a sum of instants answers nothing and an average of
    // them is a moment nothing happened at.
    const declared = definition({
      fields: definition().fields.map(field =>
        field.name === 'createdAt'
          ? {
              ...field,
              summary: [
                AggregationFunction.MIN,
                AggregationFunction.SUM,
                AggregationFunction.AVG,
              ],
            }
          : field,
      ),
    });
    expect(
      codes(
        validateRecord(
          declared,
          config({
            summaries: [
              { field: 'createdAt', function: AggregationFunction.SUM },
              { field: 'createdAt', function: AggregationFunction.AVG },
              { field: 'createdAt', function: AggregationFunction.MIN },
            ],
          }),
          builtinFieldKindRegistry,
        ),
      ),
    ).toEqual(['record.summary.unsupported', 'record.summary.unsupported']);
  });

  /**
   * A number holding an instant reads as a date under `cell: 'date'`
   * (`FieldCellId`), and the column's summary has to read as that column
   * does: its earliest, formatted as its cells are, rather than its
   * smallest thirteen-digit number.
   */
  it('follows the reading a field borrowed, not only its kind', () => {
    const borrowed = definition({
      fields: [
        ...definition().fields,
        {
          name: 'closedAt',
          label: 'Closed',
          kind: 'number',
          cell: 'date',
          summary: [AggregationFunction.MIN, AggregationFunction.SUM],
        },
      ],
    });
    const asked = config({
      summaries: [{ field: 'closedAt', function: AggregationFunction.MIN }],
    });
    const row = projectSummaries(borrowed, asked, {
      scope: 'page',
      rows: [{ closedAt: 1789723315014 }, { closedAt: 1689723315014 }],
    });
    expect(row.cells[0].value).toBe(1689723315014);
    expect(row.cells[0].cell).toBe('date');
    expect(
      codes(validateRecord(borrowed, asked, builtinFieldKindRegistry)),
    ).toEqual([]);
    expect(
      codes(
        validateRecord(
          borrowed,
          config({
            summaries: [
              { field: 'closedAt', function: AggregationFunction.SUM },
            ],
          }),
          builtinFieldKindRegistry,
        ),
      ),
    ).toEqual(['record.summary.unsupported']);
  });

  describe('summaryCurrency narrowing and hidesGroups parity', () => {
    const moneyDefinition = (
      overrides: Partial<DataViewDefinition> = {},
    ): DataViewDefinition =>
      definition({
        fields: [
          { name: 'id', label: 'Order', kind: 'string' },
          {
            name: 'amount',
            label: 'Amount',
            kind: 'number',
            numeric: { type: 'money', scale: 2, currencyField: 'currency' },
            summary: [AggregationFunction.SUM],
          },
          { name: 'currency', label: 'Currency', kind: 'string' },
        ],
        analysis: {
          count: true,
          fields: [
            {
              field: 'currency',
              groups: [],
              functions: [],
              any: true,
              distinctCount: true,
            },
          ],
        },
        ...overrides,
      });

    const sumAmount = {
      field: 'amount',
      function: AggregationFunction.SUM,
    } as const;
    const sumConfig = config({ summaries: [sumAmount] });

    it('omits missing-currency count when currency is nonNull, even without count or with hidesGroups', () => {
      const def = moneyDefinition({
        analysis: {
          count: false,
          hidesGroups: true,
          fields: [
            {
              field: 'currency',
              groups: [],
              functions: [],
              any: true,
              distinctCount: true,
            },
          ],
        },
        narrowing: { version: '1', findings: [], nonNull: ['currency'] },
      });
      const companion = summaryCurrency(def, sumAmount);
      expect(companion).toBeDefined();
      expect(companion?.checkMissing).toBe(false);
      const metrics = summaryMetrics(def, sumConfig);
      expect(metrics.map(metric => metric.alias)).toEqual([
        'amount_sum',
        companion!.count,
        companion!.code,
      ]);
    });

    it('omits IS_NOT_NULL on a nonNull amount field in the missing-currency filter', () => {
      const def = moneyDefinition({
        narrowing: { version: '1', findings: [], nonNull: ['amount'] },
      });
      const metrics = summaryMetrics(def, sumConfig);
      const missing = metrics.find(
        metric => metric.alias === 'amount_sum__currencyMissing',
      );
      expect(missing).toMatchObject({
        type: AggregationMetricType.COUNT,
        filter: { op: FilterOperator.IS_NULL, field: 'currency' },
      });
    });

    it('returns undefined when currency is nullable and presenceDenied or hidesGroups blocks the missing check', () => {
      expect(
        summaryCurrency(
          moneyDefinition({
            narrowing: {
              version: '1',
              findings: [],
              presenceDenied: ['currency'],
            },
          }),
          sumAmount,
        ),
      ).toBeUndefined();
      expect(
        summaryCurrency(
          moneyDefinition({
            narrowing: {
              version: '1',
              findings: [],
              presenceDenied: ['amount'],
            },
          }),
          sumAmount,
        ),
      ).toBeUndefined();
      const base = moneyDefinition();
      expect(
        summaryCurrency(
          moneyDefinition({
            analysis: { ...base.analysis!, hidesGroups: true },
          }),
          sumAmount,
        ),
      ).toBeUndefined();
    });

    it.each(['currency', 'amount'])(
      'returns undefined when the nullable %s takes no condition of a metric (inMetricFilter: false)',
      denied => {
        const over = (inMetricFilter: boolean, nonNull: string[] = []) => {
          const base = moneyDefinition().analysis!;
          const [currency] = base.fields;
          return moneyDefinition({
            analysis: {
              ...base,
              fields: [
                currency,
                {
                  field: 'amount',
                  groups: [],
                  functions: [AggregationFunction.SUM],
                },
              ].map(entry =>
                entry.field === denied ? { ...entry, inMetricFilter } : entry,
              ),
            },
            narrowing: { version: '1', findings: [], nonNull },
          });
        };
        expect(summaryCurrency(over(false), sumAmount)).toBeUndefined();
        // That entry alone decides it: admitted, or proven to hold a value
        // and so in no condition, the total has its currency.
        expect(summaryCurrency(over(true), sumAmount)).toMatchObject({
          checkMissing: true,
          nullableAmount: true,
        });
        expect(summaryCurrency(over(false, [denied]), sumAmount)).toMatchObject(
          { checkMissing: denied !== 'currency', nullableAmount: false },
        );
      },
    );
  });
});
