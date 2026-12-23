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
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi } from 'vitest';
import {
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
    temporal: { type: 'epoch', timeUnit: 'SECONDS' },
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

/** Text for what no reading says; a test that reaches it says so. */
const other = (value: unknown) =>
  value === null || value === undefined ? '' : `?${JSON.stringify(value)}`;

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
    { list: [], total: 0 },
  ).columns;
  const read = (
    locale: 'en' | 'zh-CN',
    shown: readonly RecordData[] = ROWS,
  ): PlainReading => ({
    context: { locale, timeZone: 'Asia/Shanghai', labels },
    other,
    shown,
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

      expect(plain).toEqual(own);
      expect(plain.text).not.toContain('?');
      expect(plain.text).toContain('Ada');
      expect(plain.text).toContain('1204.5,CNY');
      expect(plain.text).toContain('90071992547409.93,JPY');
      expect(plain.text).toContain('-12.5%');
    },
  );

  const sum = (field: string, fn = AggregationFunction.SUM) => ({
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
      sum('fee'),
      sum('share', AggregationFunction.AVG),
    ],
  });
  /** What the source answers: the currency each group's amounts are in. */
  const answered = (over: RecordData): RecordData => ({
    day: Date.UTC(2026, 8, 17, 16),
    buyer: 'c-1',
    orders: 1204,
    [`amount_${AggregationFunction.SUM}`]: 1204.5,
    [`fee_${AggregationFunction.SUM}`]: 3,
    [`share_${AggregationFunction.AVG}`]: 0.125,
    ...over,
  });

  it.each(LANGUAGES)(
    'writes groups as their export does: %s',
    (locale, catalogue) => {
      const empty = projectAnalysis(definition(), config, []);
      const companion = empty.columns.find(column => column.currency)?.currency
        ?.companions[0];
      if (!companion) throw new Error('the amount has no currency companion');
      const { code, count } = companion;
      const view = projectAnalysis(definition(), config, [
        answered({ [code]: 'CNY', [count]: 1 }),
        answered({ buyer: 'c-9', [code]: 'JPY', [count]: 1 }),
        answered({ buyer: 'c-8', [code]: 'JPY', [count]: 2 }),
      ]);
      const context = { locale, timeZone: 'Asia/Shanghai', labels };
      const own = analysisFile(view, formatters(catalogue), context);

      const plain = plainFile(view.rows, view.columns, {
        ...read(locale),
        shown: view.rows,
      });

      const lines = (text: string) => text.replace('\uFEFF', '').split('\r\n');
      expect(lines(plain.text).slice(1)).toEqual(lines(own.text).slice(1));
      expect(plain.text).not.toContain('?');
      expect(plain.text).toContain('Ada');
      expect(plain.text).toContain(',1204.5,CNY,');
      expect(plain.text).toContain(',1204.5,JPY,');
      // Several currencies in one group are no amount, and that is said.
      expect(plain.text).toContain(
        `,,${formatters(catalogue).label('label.value.mixed-currencies')},`,
      );
    },
  );

  it('reads neither a name nor a currency for what was taken away', () => {
    const asked = vi.fn(labels.text);
    const [row] = ROWS;
    const shown = [{ ...row!, buyer: '[X]', amount: '[X]', fee: '[X]' }];

    const held = columns.filter(({ field }) =>
      ['buyer', 'amount', 'fee'].includes(field),
    );
    const { header, text } = plainFile([row!], held, {
      context: {
        locale: 'en',
        timeZone: 'UTC',
        labels: { ...labels, text: asked },
      },
      other: value => String(value),
      shown,
    });

    const [, line] = text.replace('\uFEFF', '').split('\r\n');
    const cell = (label: string) => line!.split(',')[header.indexOf(label)];
    expect(cell('Buyer')).toBe('[X]');
    expect(asked).not.toHaveBeenCalled();
    expect(cell('Amount')).toBe('[X]');
    expect(cell('Amount (currency)')).toBe('');
    expect(cell('Fee (currency)')).toBe('');
  });
});
