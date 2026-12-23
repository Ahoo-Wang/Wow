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

/*
 * A period that is not whole — the one still under way, or one the
 * question's window cuts short — is drawn and read for nothing (#9905): a
 * cartesian chart does not compare it with the period before it, average it
 * into a reference line, mark it as a series' high or low, or fit the trend
 * through it, as the metric card already does not.
 */

import {
  AggregationDateUnit,
  AggregationGroupType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import type {
  AnalysisGroup,
  AnalysisViewConfig,
  CartesianData,
} from '../src/index.js';
import { bucketChange } from '../src/analysis/bucketChange.js';
import { shapeChart } from '../src/analysis/chart.js';
import { cartesianOption } from '../src/ui/charts/cartesianOption.js';
import { markWords } from '../src/ui/charts/markWords.js';
import { CHART_FALLBACK } from '../src/ui/charts/theme.js';
import { readChart } from '../src/ui/charts/reading.js';
import { formatMessage } from '../src/ui/kit/messages.js';
import { zhCN } from '../src/ui/messages/zh-CN.js';
import { analysisConfig } from './fixtures.js';

const MONTH: AnalysisGroup = {
  type: AggregationGroupType.DATE_HISTOGRAM,
  field: 'paidAt',
  alias: 'month',
  unit: AggregationDateUnit.MONTH,
};
const month = (n: number) => Date.UTC(2026, n - 1, 1);
// Read on 10 November, over the records paid from 19 July on.
const NOW = new Date('2026-11-10T10:00:00Z');
const FROM_19_JULY: AnalysisViewConfig['filter'] = {
  op: 'and',
  children: [
    {
      field: 'paidAt',
      operator: FilterOperator.GTE,
      value: { type: 'absolute', from: '2026-07-19' },
    },
  ],
};

const config = analysisConfig({
  groups: [MONTH],
  layout: 'chart',
  filter: FROM_19_JULY,
  chart: {
    type: 'line',
    cartesian: {
      x: 'month',
      series: [{ metric: 'orders' }],
      referenceLines: [
        { axis: 'left', statistic: 'average', metric: 'orders' },
        { axis: 'left', statistic: 'median', metric: 'orders' },
      ],
      derived: [{ kind: 'trend', metric: 'orders' }],
      extremes: true,
    },
  },
});

// July from the 19th, three whole months, and November so far.
const ROWS = [
  { month: month(7), orders: 40 },
  { month: month(8), orders: 300 },
  { month: month(9), orders: 320 },
  { month: month(10), orders: 330 },
  { month: month(11), orders: 90 },
];

const shaped = () =>
  shapeChart(config, ROWS, undefined, {
    timeZone: 'UTC',
    now: NOW,
  }) as CartesianData;

describe('a period that is not whole (#9905)', () => {
  it('is named on the data: the clipped first and the one under way', () => {
    expect(shaped().partial).toEqual([month(7), month(11)]);
  });

  it('is not compared with the period before it, nor the one after with it', () => {
    const data = shaped();
    // August against a July of thirteen days.
    expect(bucketChange(data, 'orders', 1)).toBeUndefined();
    // November so far against October.
    expect(bucketChange(data, 'orders', 4)).toBeUndefined();
    expect(bucketChange(data, 'orders', 2)).toEqual({
      delta: 20,
      ratio: 20 / 300,
    });
  });

  it('is so named in the tooltip, each by why it is not whole (#10247)', () => {
    const label = (key: string, params?: Record<string, string | number>) =>
      formatMessage(zhCN, key as never, params);
    const option = cartesianOption(
      shaped(),
      {
        spec: config.chart,
        label: (alias, value) =>
          alias === 'month'
            ? `${new Date(value as number).getUTCMonth() + 1}月`
            : String(value),
        column: alias => alias,
        locale: 'zh-CN',
        animate: false,
        pickable: false,
        words: markWords({
          label,
          say: value => value,
          issue: () => '',
          issues: () => '',
        }),
      },
      { ...CHART_FALLBACK, key: 'test', resolve: color => color },
    ) as {
      tooltip: { formatter(at: { dataIndex: number }[]): string };
    };
    const titled = (dataIndex: number) =>
      /\d+月(?:（[^）]*）)?/.exec(
        option.tooltip.formatter([{ dataIndex }]),
      )?.[0];
    expect([0, 1, 2, 3, 4].map(titled)).toEqual([
      '7月（只含一段）',
      '8月',
      '9月',
      '10月',
      '11月（进行中）',
    ]);
  });

  it('is averaged into no reference line', () => {
    const lines = shaped().references ?? [];
    expect(lines.map(line => [line.statistic, line.value])).toEqual([
      ['average', (300 + 320 + 330) / 3],
      ['median', 320],
    ]);
  });

  it('is marked as no series’ high or low', () => {
    expect(shaped().extremes?.orders).toEqual({ high: 3, low: 1 });
  });

  it('is fitted no trend through, which still runs over the whole axis', () => {
    const trend = shaped().derived?.[0]?.values ?? [];
    // Through August, September and October: 15 a month, 316⅔ in September.
    const mean = (300 + 320 + 330) / 3;
    const expected = [-2, -1, 0, 1, 2].map(step => mean + 15 * step);
    expect(trend).toHaveLength(5);
    trend.forEach((value, index) =>
      expect(value).toBeCloseTo(expected[index]!, 9),
    );
  });

  it('leaves too few whole periods for a trend: none is drawn, and it says why', () => {
    for (const from of ['2026-10-19', '2026-09-19']) {
      // September to November so far, the window cutting October or
      // September short: one whole month at most.
      const short = {
        ...config,
        filter: {
          op: 'and' as const,
          children: [
            {
              field: 'paidAt',
              operator: FilterOperator.GTE,
              value: { type: 'absolute' as const, from },
            },
          ],
        },
      };
      const data = shapeChart(short, ROWS.slice(2), undefined, {
        timeZone: 'UTC',
        now: NOW,
      }) as CartesianData;
      expect(data.derived ?? []).toEqual([]);
      expect(data.gaps).toContainEqual(
        expect.objectContaining({ kind: 'trend', gap: 'too-few' }),
      );
    }
  });

  it('is read for nothing in the sentence, which says it left it out', () => {
    const name = (value: unknown) =>
      `${new Date(value as number).getUTCMonth() + 1}月`;
    const read = readChart(shaped(), config.chart, {
      messages: {
        label: (key: string, params?: Record<string, string | number>) =>
          formatMessage(zhCN, key as never, params),
        say: (value: string) => value,
        issue: () => '',
        issues: () => '',
      },
      label: (alias, value) =>
        alias === 'month' ? name(value) : String(value),
      column: alias => alias,
      locale: 'zh-CN',
    });
    expect(read?.sentence).toBe(
      '共 3 期，从 8月 到 10月，总体上升；最高 10月 330，最低 8月 300。7月只取了其中一段，未计入。11月还没结束，未计入。',
    );
  });
});
