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
 * The one sentence a screen reader hears of a time chart split by a list
 * field (BI-01): an order of two tags is in two series, so the series added
 * up say nothing of the orders, and no way they went is said.
 */
import {
  AggregationDateUnit,
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  projectAnalysis,
  type AnalysisGroup,
  type AnalysisViewConfig,
  type CartesianData,
  type ChartSpec,
  type DataViewDefinition,
  type RecordData,
} from '../src/index.js';
import { readChart } from '../src/ui/charts/reading.js';
import { zhCN } from '../src/ui/index.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import { analysisConfig, ordersDefinition } from './fixtures.js';
import { formattersFor } from './fixtures/columns.js';

const JANUARY = Date.UTC(2026, 0, 1);
const FEBRUARY = Date.UTC(2026, 1, 1);
const MARCH = Date.UTC(2026, 2, 1);
const MONTHS = new Map([
  [JANUARY, 'Jan'],
  [FEBRUARY, 'Feb'],
  [MARCH, 'Mar'],
]);

/** Orders holding several tags, and one channel each. */
function definition(): DataViewDefinition {
  const groups = [AggregationGroupType.TERMS];
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
      { name: 'tags', label: 'Tags', kind: 'string', list: true },
      { name: 'channel', label: 'Channel', kind: 'string' },
    ],
    analysis: {
      count: true,
      fields: [
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          functions: [],
          dateUnits: [AggregationDateUnit.MONTH],
        },
        { field: 'tags', groups, functions: [] },
        { field: 'channel', groups, functions: [] },
      ],
    },
  });
}

/**
 * 100 orders of one value each in January, 60 and 40; then 90 of both values
 * in February. Orders fell, and the two series add up to 100 and then 180.
 */
const wholeMonths = (field: string): RecordData[] => [
  { month: JANUARY, [field]: 'vip', orders: 60 },
  { month: JANUARY, [field]: 'rush', orders: 40 },
  { month: FEBRUARY, [field]: 'vip', orders: 90 },
  { month: FEBRUARY, [field]: 'rush', orders: 90 },
];

const CATALOGUES = { en: defaultMessages, 'zh-CN': zhCN };
type Locale = keyof typeof CATALOGUES;

function heard(
  locale: Locale,
  field: string,
  {
    type = 'line',
    rows = wholeMonths(field),
    now = new Date('2026-06-01T00:00:00Z'),
  }: { type?: ChartSpec['type']; rows?: RecordData[]; now?: Date } = {},
) {
  const month: AnalysisGroup = {
    type: AggregationGroupType.DATE_HISTOGRAM,
    field: 'createdAt',
    alias: 'month',
    unit: AggregationDateUnit.MONTH,
  };
  const config: AnalysisViewConfig = analysisConfig({
    groups: [month, { type: AggregationGroupType.TERMS, field, alias: field }],
    metrics: [{ type: AggregationMetricType.COUNT, alias: 'orders' }],
    sort: [],
    layout: 'chart',
    chart: {
      type,
      cartesian: { x: 'month', splitBy: field, series: [{ metric: 'orders' }] },
    },
  });
  const chart = projectAnalysis(definition(), config, rows, {
    context: { now, timeZone: 'UTC' },
  }).chart as CartesianData;
  const { sentence } = readChart(chart, config.chart, {
    messages: formattersFor(CATALOGUES[locale]),
    label: (_alias, value) => MONTHS.get(value as number) ?? String(value),
    column: alias => alias,
    locale,
  });
  return { chart, sentence };
}

const EN =
  '2 periods from Jan to Feb; highest Feb · vip, 90; lowest Jan · rush, 40.';
const ZH = '共 2 期，从 Jan 到 Feb；最高 Feb · vip 90，最低 Jan · rush 40。';

describe('a time chart split by values that overlap', () => {
  it.each<[Locale, ChartSpec['type'], string]>(
    (['line', 'bar', 'area'] as const).flatMap(
      (type): [Locale, ChartSpec['type'], string][] => [
        ['en', type, EN],
        ['zh-CN', type, ZH],
      ],
    ),
  )('says in %s of a %s chart no way it went', (locale, type, sentence) => {
    const found = heard(locale, 'tags', { type });
    expect(found.chart.splitOverlapping).toBe(true);
    expect(found.sentence).toBe(sentence);
  });

  it.each<[Locale, string]>([
    [
      'en',
      '2 periods from Jan to Feb, rising overall; highest Feb · vip, 90; lowest Jan · rush, 40.',
    ],
    [
      'zh-CN',
      '共 2 期，从 Jan 到 Feb，总体上升；最高 Feb · vip 90，最低 Jan · rush 40。',
    ],
  ])('says it in %s where each order is in one series', (locale, sentence) => {
    const found = heard(locale, 'channel');
    expect(found.chart).not.toHaveProperty('splitOverlapping');
    expect(found.sentence).toBe(sentence);
  });

  it.each<[Locale, string]>([
    ['en', `${EN} Mar is not over yet and is not counted.`],
    ['zh-CN', `${ZH}Mar还没结束，未计入。`],
  ])('still says in %s which month it left out', (locale, sentence) => {
    const found = heard(locale, 'tags', {
      rows: [
        ...wholeMonths('tags'),
        { month: MARCH, tags: 'vip', orders: 200 },
        { month: MARCH, tags: 'rush', orders: 5 },
      ],
      now: new Date('2026-03-10T00:00:00Z'),
    });
    expect(found.sentence).toBe(sentence);
  });
});
