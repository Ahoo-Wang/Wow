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
 * A file written where no surface is (`plainFile`) holds, column by column,
 * what the view's own export holds: the same times, names, formats and
 * currencies (#10473). What was taken away stands as it was put there, with
 * no name and no currency read for it.
 */

import {
  AggregationDateUnit,
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi } from 'vitest';
import {
  builtinFieldKindRegistry,
  projectAnalysis,
  projectRecord,
  type DataViewDefinition,
  type FieldDefinition,
  type RecordData,
  type ReferenceLabelReader,
} from '../src/index.js';
import {
  plainFile,
  viewFile,
  type PlainReading,
} from '../src/runtime/viewFile.js';
import { analysisFile } from '../src/ui/analysis/exportOffer.js';
import { csvCell } from '../src/ui/kit/display.js';
import {
  defaultMessages,
  formatIssue,
  formatMessage,
  type ViewMessages,
} from '../src/ui/kit/messages.js';
import type { MessageFormatters } from '../src/ui/kit/MessagesProvider.js';
import { zhCN } from '../src/ui/index.js';
import { analysisConfig, ordersDefinition, recordConfig } from './fixtures.js';

function formatters(catalogue: ViewMessages): MessageFormatters {
  return {
    label: (key, params) => formatMessage(catalogue, key, params),
    say: value => value,
    issue: found => formatIssue(catalogue, found),
    issues: found => found.map(each => formatIssue(catalogue, each)).join(' '),
  };
}

const FIELDS: FieldDefinition[] = [
  { name: 'id', label: 'Order', kind: 'string', sortable: true },
  { name: 'paidAt', label: 'Paid', kind: 'datetime' },
  {
    name: 'sentAt',
    label: 'Sent',
    kind: 'datetime',
    temporal: { type: 'epoch', timeUnit: 'seconds' },
  },
  { name: 'buyer', label: 'Buyer', kind: 'reference', remote: 'people' },
  {
    name: 'step',
    label: 'Step',
    kind: 'enum',
    options: [{ value: 1, label: 'Paid' }],
  },
  { name: 'qty', label: 'Quantity', kind: 'number' },
  {
    name: 'share',
    label: 'Share',
    kind: 'number',
    numberFormat: { style: 'percent', maximumFractionDigits: 1 },
  },
  {
    name: 'amount',
    label: 'Amount',
    kind: 'number',
    numeric: { type: 'money', scale: 2, currencyField: 'currency' },
  },
  {
    name: 'fee',
    label: 'Fee',
    kind: 'number',
    numeric: { type: 'money', scale: 2, currency: 'cny' },
  },
  { name: 'currency', label: 'Currency', kind: 'string' },
  { name: 'gift', label: 'Gift', kind: 'boolean' },
  {
    name: 'tags',
    label: 'Tags',
    kind: 'array',
    cell: 'tags',
    options: [{ value: 'vip', label: 'VIP' }],
  },
];

const ROWS: RecordData[] = [
  {
    id: 'o-1',
    paidAt: 1789723315014,
    sentAt: 1789723315,
    buyer: 'c-1',
    step: 1,
    qty: 12345,
    share: -0.125,
    amount: 1204.5,
    fee: 3,
    currency: 'CNY',
    gift: true,
    tags: ['vip', 'late'],
  },
  {
    id: 'o-2',
    paidAt: null,
    buyer: 'c-9',
    step: 2,
    qty: 0.0004,
    share: 1,
    amount: '90071992547409.93',
    fee: 0,
    currency: 'jpy',
    gift: false,
    tags: [],
  },
  // What the source answered is no currency, and no amount.
  { id: 'o-3', amount: null, currency: 'unknown' },
];

const labels: ReferenceLabelReader = {
  label: () => ({ status: 'unresolved' }),
  text: (_remote, id) => (id === 'c-1' ? 'Ada' : String(id)),
  subscribe: () => () => undefined,
  version: 0,
};

const definition = (): DataViewDefinition =>
  ordersDefinition({
    fields: FIELDS,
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
        {
          field: 'buyer',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'paidAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          dateUnits: [AggregationDateUnit.DAY],
          functions: [],
        },
        ...['amount', 'fee', 'share', 'qty'].map(field => ({
          field,
          groups: [],
          functions: [AggregationFunction.SUM, AggregationFunction.AVG],
        })),
      ],
    },
  });

/** A text as it is; anything else is what no reading says, and shows. */
const other = (value: unknown) =>
  typeof value === 'string' ? value : `?${JSON.stringify(value)}`;

const LANGUAGES = [
  ['en', defaultMessages],
  ['zh-CN', zhCN],
] as const;

describe('plainFile', () => {
  const columns = projectRecord(
    definition(),
    recordConfig({
      table: { columns: FIELDS.map(({ name }) => ({ field: name })) },
    }),
    { list: [], total: 0, exact: true },
  ).columns;
  const read = (
    locale: 'en' | 'zh-CN',
    shown: readonly RecordData[] = ROWS,
  ): PlainReading => ({
    context: { locale, timeZone: 'Asia/Shanghai', labels },
    other,
    shown,
    withholds: () => false,
    unsaid: () => false,
  });

  it.each(LANGUAGES)(
    'writes records as their export does: %s',
    (locale, catalogue) => {
      const messages = formatters(catalogue);
      const context = { locale, timeZone: 'Asia/Shanghai', labels };
      const own = viewFile(ROWS, columns, {
        words: messages,
        cell: (value, column) => csvCell(value, column, messages, context),
      });

      const plain = plainFile(ROWS, columns, read(locale));

      expect(plain).toMatchObject(own);
      expect(plain.titles).toEqual(FIELDS.map(({ label }) => label));
      expect(plain.text).not.toContain('?');
      expect(plain.text).toContain('Ada');
      expect(plain.text).toContain('1204.5,CNY');
      expect(plain.text).toContain('90071992547409.93,JPY');
      expect(plain.text).toContain('-12.5%');
    },
  );

  const sum = (
    field: string,
    fn: AggregationFunction = AggregationFunction.SUM,
  ) => ({
    alias: `${field}_${fn}`,
    type: AggregationMetricType.NUMERIC,
    function: fn,
    expression: { type: AggregationExpressionType.FIELD, field },
  });
  const config = analysisConfig({
    groups: [
      {
        alias: 'day',
        field: 'paidAt',
        type: AggregationGroupType.DATE_HISTOGRAM,
        unit: AggregationDateUnit.DAY,
      },
      { alias: 'buyer', field: 'buyer', type: AggregationGroupType.TERMS },
    ],
    metrics: [
      { alias: 'orders', type: AggregationMetricType.COUNT },
      sum('amount'),
      sum('amount', AggregationFunction.AVG),
      sum('fee'),
      sum('share', AggregationFunction.AVG),
      // Counted under a condition, and money computed from money: the title
      // of each says so, and the second is written in the currency it is in.
      {
        alias: 'paid',
        type: AggregationMetricType.COUNT,
        filter: {
          op: 'and',
          children: [
            { field: 'step', operator: FilterOperator.IN, value: [1] },
          ],
        },
      },
      {
        alias: 'each',
        type: AggregationMetricType.DERIVED,
        format: { style: 'currency' },
        expression: {
          type: DerivedExpressionType.BINARY,
          operator: AggregationExpressionOperator.DIVIDE,
          left: {
            type: DerivedExpressionType.METRIC_REF,
            metric: `amount_${AggregationFunction.SUM}`,
          },
          right: { type: DerivedExpressionType.METRIC_REF, metric: 'paid' },
        },
      },
    ],
  });
  /** An answer of one group, its amounts in `count` currencies. */
  const answered = (
    code: string,
    count: number,
    over: RecordData = {},
  ): RecordData => {
    const empty = projectAnalysis(definition(), config, []);
    const currencies = empty.columns.flatMap(column =>
      (column.currency?.companions ?? []).flatMap(told => [
        [told.code, code],
        [told.count, count],
      ]),
    );
    expect(currencies).not.toEqual([]);
    return {
      day: Date.UTC(2026, 8, 17, 16),
      buyer: 'c-1',
      orders: 1204,
      [`amount_${AggregationFunction.SUM}`]: 1204.5,
      [`amount_${AggregationFunction.AVG}`]: 1.5,
      [`fee_${AggregationFunction.SUM}`]: 3,
      [`share_${AggregationFunction.AVG}`]: 0.125,
      paid: 2,
      each: 602.25,
      ...Object.fromEntries(currencies),
      ...over,
    };
  };
  const project = (...rows: RecordData[]) =>
    projectAnalysis(definition(), config, rows, {
      kinds: builtinFieldKindRegistry,
      // The day after the first group's is under way.
      context: {
        now: new Date(Date.UTC(2026, 8, 18, 20)),
        timeZone: 'Asia/Shanghai',
      },
    });

  it.each(LANGUAGES)(
    'heads and writes groups as their export does: %s',
    (locale, catalogue) => {
      const messages = formatters(catalogue);
      const view = project(
        answered('CNY', 1),
        answered('JPY', 1, { buyer: 'c-9', day: Date.UTC(2026, 8, 18, 16) }),
        answered('JPY', 2, { buyer: null }),
      );
      const context = { locale, timeZone: 'Asia/Shanghai', labels };

      const plain = plainFile(view.rows, view.columns, {
        ...read(locale),
        shown: view.rows,
      });

      expect(plain.text).toBe(analysisFile(view, messages, context).text);
      expect(plain.text).not.toContain('?');
      expect(plain.text).toContain('Ada');
      expect(plain.text).toContain(',1204.5,CNY,');
      expect(plain.text).toContain(',1204.5,JPY,');
      // Several currencies in one group are no amount, and that is said.
      expect(plain.text).toContain(
        `,,${messages.label('label.value.mixed-currencies')},`,
      );
      // What tells two columns of one field apart, and what a row is not yet.
      expect(new Set(plain.header).size).toBe(plain.header.length);
      expect(plain.text).toContain(
        messages.label('label.chart.ongoing', { period: '' }).trim(),
      );
      expect(plain.text).toContain(
        messages.label('label.analysis.missing-group'),
      );
    },
  );

  it('says that a column has a condition, not which, where it may not be told', () => {
    const view = project(answered('CNY', 1));
    const file = (unsaid: boolean) =>
      plainFile(view.rows, view.columns, {
        ...read('en'),
        shown: view.rows,
        unsaid: () => unsaid,
      }).titles;
    expect(file(false)).toContain('Record count · Paid');
    expect(file(true)).toContain('Record count · conditioned');
    // The one computed from it names its operands, conditions included.
    expect(file(false).join()).toContain('÷ Record count · Paid');
    expect(file(true).join()).toContain('÷ Record count · conditioned');
  });

  it('reads neither a name nor a currency for what was taken away', () => {
    const asked = vi.fn(labels.text);
    const [row] = ROWS;
    const rows = [row!, { ...row!, amount: null, fee: null }];
    const held = columns.filter(({ field }) =>
      ['buyer', 'amount', 'fee'].includes(field),
    );
    const { header, text } = plainFile(rows, held, {
      ...read('en', [
        { ...row!, buyer: '[X]', amount: '[X]', fee: '[X]' },
        { ...row!, buyer: '[X]', amount: null, fee: null },
      ]),
      context: {
        locale: 'en',
        timeZone: 'UTC',
        labels: { ...labels, text: asked },
      },
      withholds: () => true,
    });

    expect(header).toEqual([
      'Buyer',
      'Amount',
      'Amount (currency)',
      'Fee',
      'Fee (currency)',
    ]);
    expect(text.replace('\uFEFF', '').split('\r\n').slice(1, 3)).toEqual([
      '[X],[X],,[X],',
      // Nor beside an amount that is missing: its currency is there to read.
      '[X],,,,',
    ]);
    expect(asked).not.toHaveBeenCalled();
  });
});
