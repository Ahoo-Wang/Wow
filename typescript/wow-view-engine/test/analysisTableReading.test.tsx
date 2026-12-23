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
 * One number has one reading everywhere (#7978 d). Every chart reads a
 * metric through one reader (`rowReader`): a sum the source answered null
 * over no records is its known 0 (`answeredEmpty`); one over records that
 * hold no value (#10469), a null the projection wrote — a sum of several
 * currencies, a metric out of the question's dates — and a metric that does
 * not add have no number. The result table, its totals row and the file it
 * exports read the same row the same way, and the chart beside the table
 * draws what the table says.
 */

import {
  AggregationDateUnit,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { cleanup, render } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import {
  projectAnalysis,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisProjection,
  type AnalysisViewConfig,
  type DataViewDefinition,
  type FilterTree,
  type RecordData,
} from '../src/index.js';
import { AnalysisTable } from '../src/ui/index.js';
import { analysisFile } from '../src/ui/analysis/exportOffer.js';
import {
  defaultMessages,
  formatIssue,
  formatMessage,
} from '../src/ui/kit/messages.js';
import type { MessageFormatters } from '../src/ui/kit/MessagesProvider.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';
import { overNoRecords } from './fixtures/analysis.js';

afterEach(cleanup);

const MESSAGES: MessageFormatters = {
  label: (key, params) => formatMessage(defaultMessages, key, params),
  say: value => value,
  issue: found => formatIssue(defaultMessages, found),
  issues: found =>
    found.map(each => formatIssue(defaultMessages, each)).join(' '),
};

const DAY: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'createdAt',
  alias: 'day',
  unit: AggregationDateUnit.DAY,
  timeZone: 'UTC',
  dense: true,
};
const WAREHOUSE: AnalysisGroup = {
  type: AggregationGroupType.TERMS,
  field: 'warehouse',
  alias: 'warehouse',
};

const numeric = (
  alias: string,
  fn: typeof AggregationFunction.SUM | typeof AggregationFunction.AVG,
): AnalysisMetric => ({
  type: AggregationMetricType.NUMERIC,
  alias,
  function: fn,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
});
const TOTAL = numeric('total', AggregationFunction.SUM);
const MEAN = numeric('mean', AggregationFunction.AVG);
const ANY_WAREHOUSE: AnalysisMetric = {
  type: AggregationMetricType.ANY,
  alias: 'some',
  field: 'warehouse',
};

/** Orders whose amount is money in each record's own currency. */
function money(): DataViewDefinition {
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'warehouse', label: 'Warehouse', kind: 'string' },
      { name: 'currency', label: 'Currency', kind: 'string' },
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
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
          any: true,
        },
        {
          field: 'currency',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          any: true,
          distinctCount: true,
        },
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          functions: [],
        },
        {
          field: 'amount',
          groups: [],
          functions: [AggregationFunction.SUM],
        },
      ],
    },
  });
}

const between = (from: string, to: string): FilterTree => ({
  op: 'and',
  children: [
    {
      field: 'createdAt',
      operator: FilterOperator.BETWEEN,
      value: { type: 'absolute', from, to },
    },
  ],
});

/** December's sum, asked of two days in January. */
const LAST_MONTH = {
  ...TOTAL,
  filter: between('2025-12-01', '2025-12-31'),
} as AnalysisMetric;

const D1 = '2026-01-01T00:00:00.000Z';
const D2 = '2026-01-02T00:00:00.000Z';

interface Case {
  name: string;
  definition?: DataViewDefinition;
  config: Partial<AnalysisViewConfig>;
  result: RecordData[];
  totals?: RecordData[];
  /** The metric read in every row and in the totals row. */
  alias: string;
  /** The table's cells of `alias`, row by row, then its totals cell. */
  table: { rows: string[]; totals?: string };
  /** The file's cells of `alias`, row by row, then its totals row's. */
  file: { rows: string[]; totals?: string };
  /** What a bar chart over the rows draws for `alias`, where one is drawn. */
  chart?: (number | null)[];
}

const CASES: Case[] = [
  {
    name: 'an ungrouped question over no records: a sum is its known 0',
    config: { groups: [], metrics: [TOTAL] },
    result: [overNoRecords({}, 'total')],
    alias: 'total',
    table: { rows: ['0'] },
    file: { rows: ['0'] },
  },
  {
    name: 'an ungrouped average over no records has no number',
    config: { groups: [], metrics: [MEAN] },
    result: [{ mean: null }],
    alias: 'mean',
    table: { rows: [''] },
    file: { rows: [''] },
  },
  {
    name: 'a dense bucket with no records: a sum is 0, as the chart draws it',
    config: {
      groups: [DAY],
      metrics: [TOTAL],
      layout: 'chart',
      chart: {
        type: 'bar',
        cartesian: { x: 'day', series: [{ metric: 'total' }] },
      },
    },
    result: [{ day: D1, total: 5 }, overNoRecords({ day: D2 }, 'total')],
    alias: 'total',
    table: { rows: ['5', '0'] },
    file: { rows: ['5', '0'] },
    chart: [5, 0],
  },
  {
    name: 'a dense bucket with no records: an average has no number on the chart or in the table',
    config: {
      groups: [DAY],
      metrics: [MEAN],
      layout: 'chart',
      chart: {
        type: 'bar',
        cartesian: { x: 'day', series: [{ metric: 'mean' }] },
      },
    },
    result: [
      { day: D1, mean: 5 },
      { day: D2, mean: null },
    ],
    alias: 'mean',
    table: { rows: ['5.00', ''] },
    file: { rows: ['5.00', ''] },
    chart: [5, null],
  },
  {
    name: 'a group the source cut over records: a null sum is no number',
    config: { groups: [WAREHOUSE], metrics: [TOTAL] },
    result: [
      { warehouse: 'A', total: 5 },
      { warehouse: 'B', total: null },
    ],
    alias: 'total',
    table: { rows: ['5', ''] },
    file: { rows: ['5', ''] },
  },
  {
    name: 'the totals row over a range with no records: a sum is 0 under every 0',
    config: {
      groups: [DAY],
      // An ANY the totals row leaves out: it reads a copy of the whole.
      metrics: [TOTAL, ANY_WAREHOUSE],
      table: { columns: [], totals: true },
    },
    result: [
      overNoRecords({ day: D1, some: null }, 'total'),
      overNoRecords({ day: D2, some: null }, 'total'),
    ],
    totals: [overNoRecords({ some: null }, 'total')],
    alias: 'total',
    table: { rows: ['0', '0'], totals: '0' },
    file: { rows: ['0', '0'], totals: '0' },
  },
  {
    name: 'the totals row is the whole, read as an ungrouped answer: a null sum is 0 under groups the source cut over records',
    config: {
      groups: [WAREHOUSE],
      metrics: [TOTAL],
      table: { columns: [], totals: true },
    },
    result: [
      { warehouse: 'A', total: 5 },
      { warehouse: 'B', total: null },
    ],
    totals: [overNoRecords({}, 'total')],
    alias: 'total',
    table: { rows: ['5', ''], totals: '0' },
    file: { rows: ['5', ''], totals: '0' },
  },
  {
    name: 'a sum out of the question’s dates has no number, in the totals row either, beside an ANY it leaves out',
    config: {
      filter: between('2026-01-01', '2026-01-02'),
      groups: [DAY],
      metrics: [LAST_MONTH, ANY_WAREHOUSE],
      table: { columns: [], totals: true },
    },
    result: [
      overNoRecords({ day: D1, some: 'A' }, 'total'),
      overNoRecords({ day: D2, some: 'B' }, 'total'),
    ],
    totals: [overNoRecords({ some: 'A' }, 'total')],
    alias: 'total',
    table: { rows: ['', ''], totals: '' },
    file: { rows: ['', ''], totals: '' },
  },
  {
    name: 'a dense bucket whose records mix currencies has no amount, never a 0',
    definition: money(),
    config: { groups: [DAY], metrics: [TOTAL] },
    result: [
      { day: D1, total: 5, total__currencies: 1, total__currency: 'JPY' },
      { day: D2, total: 12, total__currencies: 2, total__currency: 'JPY' },
    ],
    alias: 'total',
    table: { rows: ['¥5.00', 'Mixed currencies'] },
    file: { rows: ['5', ''] },
  },
  {
    name: 'the totals row of amounts in several currencies, beside an ANY it leaves out, has no amount',
    definition: money(),
    config: {
      groups: [WAREHOUSE],
      metrics: [TOTAL, ANY_WAREHOUSE],
      table: { columns: [], totals: true },
    },
    result: [
      {
        warehouse: 'A',
        total: 5,
        some: 'A',
        total__currencies: 1,
        total__currency: 'JPY',
      },
      {
        warehouse: 'B',
        total: 7,
        some: 'B',
        total__currencies: 1,
        total__currency: 'USD',
      },
    ],
    totals: [
      { total: 12, some: 'A', total__currencies: 2, total__currency: 'JPY' },
    ],
    alias: 'total',
    table: { rows: ['¥5.00', '$7.00'], totals: 'Mixed currencies' },
    file: { rows: ['5', '7'], totals: '' },
  },
];

/** The text of each cell of `alias` in the drawn table, rows then totals. */
function tableCells(view: AnalysisProjection, alias: string) {
  const { container } = render(<AnalysisTable view={view} scrolls={false} />);
  const at = view.columns.findIndex(column => column.alias === alias);
  const cellOf = (row: Element) => row.querySelectorAll('td')[at]?.textContent;
  const totals = container.querySelector('tfoot tr');
  return {
    rows: [...container.querySelectorAll('tbody tr[data-index]')].map(cellOf),
    ...(totals ? { totals: cellOf(totals) } : {}),
  };
}

/** The text of each cell of `alias` in the exported file, rows then totals. */
function fileCells(view: AnalysisProjection, alias: string, totals: boolean) {
  const file = analysisFile(view, MESSAGES, { timeZone: 'UTC' });
  // Groups first, then metrics; money takes its currency's column beside it.
  const ordered = [
    ...view.columns.filter(column => column.role === 'group'),
    ...view.columns.filter(column => column.role === 'metric'),
  ];
  const before = ordered.slice(
    0,
    ordered.findIndex(column => column.alias === alias),
  );
  const at = before.reduce(
    (sum, column) => sum + (column.numeric?.type === 'money' ? 2 : 1),
    0,
  );
  const rows = file.rows.map(row => row[at]);
  return totals
    ? { rows: rows.slice(0, -1), totals: rows[rows.length - 1] }
    : { rows };
}

describe('the table, its totals row and its file read a number as the chart does', () => {
  it.each(CASES)('$name', one => {
    const view = projectAnalysis(
      one.definition ?? ordersDefinition(),
      analysisConfig(one.config),
      one.result,
      {
        totals: one.totals,
        context: { timeZone: 'UTC', now: new Date('2026-01-03T00:00:00.000Z') },
      },
    );
    expect(tableCells(view, one.alias)).toEqual(one.table);
    expect(fileCells(view, one.alias, one.table.totals !== undefined)).toEqual(
      one.file,
    );
    if (one.chart) {
      const chart = view.chart;
      expect(chart?.type).toBe('cartesian');
      if (chart?.type !== 'cartesian') return;
      expect(chart.points.map(point => point.values[one.alias])).toEqual(
        one.chart,
      );
    }
  });
});
