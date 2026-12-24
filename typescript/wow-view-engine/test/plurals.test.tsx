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

import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import type { FilterSummaryItem, FilterValue } from '../src/index.js';
import { ViewSurface } from '../src/ui/index.js';
import type { MessageFormatters } from '../src/ui/index.js';
import { summaryText } from '../src/ui/kit/summary.js';
import { en } from '../src/ui/messages/en.js';
import { zhCN } from '../src/ui/messages/zh-CN.js';
import { formatMessage, type MessageKey } from '../src/ui/kit/messages.js';
import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import { FilterValueEditor } from '../src/ui/filter/FilterValueEditor.js';

afterEach(cleanup);

const say = (key: MessageKey, params: Record<string, string | number>) =>
  formatMessage(en, key, params, 'en');

/**
 * English says 「1 record」 and 「2 records」; the catalogue words each form
 * and the language's rule picks one by `count` (`pluralForm`), so no caller
 * decides it. The console's walkthrough read 「1 records in all」 and 「last 30
 * day」 (compensation view-engine-rebuild.md, W10).
 */
describe('a count picks its form', () => {
  it('reads the one form for one and the general form otherwise', () => {
    expect(say('label.pagination.total', { count: 1 })).toBe('1 record in all');
    expect(say('label.pagination.total', { count: 0 })).toBe(
      '0 records in all',
    );
    expect(say('label.pagination.total', { count: 2 })).toBe(
      '2 records in all',
    );
  });

  it('follows the language: Chinese has one form, Polish has three', () => {
    expect(
      formatMessage(zhCN, 'label.pagination.total', { count: 1 }, 'zh-CN'),
    ).toBe('共 1 条记录');
    const polish = {
      files: '{count} plików',
      'files-one': '{count} plik',
      'files-few': '{count} pliki',
    };
    const files = (count: number) =>
      formatMessage(polish, 'files', { count }, 'pl');
    expect([1, 3, 5, 22].map(files)).toEqual([
      '1 plik',
      '3 pliki',
      '5 plików',
      '22 pliki',
    ]);
  });

  it('keeps the general form without a number to count by', () => {
    expect(formatMessage(en, 'label.export.rows', { count: '1' })).toBe(
      '1 records',
    );
    expect(formatMessage(en, 'label.export.rows')).toBe('{count} records');
    // A locale the runtime cannot read counts as English.
    expect(
      formatMessage(en, 'label.export.rows', { count: 1 }, 'not a locale!'),
    ).toBe('1 record');
  });

  /** Every sentence that read 「1 <plural>」 before, one case each. */
  it.each<[MessageKey, Record<string, string | number>, string]>([
    ['label.pagination.total', {}, '1 record in all'],
    ['label.export.rows', {}, '1 record'],
    ['label.export.columns', { names: 'Order' }, '1 column: Order'],
    ['label.export.done', {}, '1 record exported'],
    ['label.export.groups', {}, '1 group'],
    [
      'label.export.groups-first',
      {},
      'The first group (there are more; the file leaves them out)',
    ],
    ['label.filter.value-count', { value: 'Paid' }, 'Paid (1 record)'],
    ['label.status.groups', {}, '1 group'],
    ['label.conflict.summary.dashboard', {}, '1 panel'],
    ['label.view.warnings-count', {}, '1 thing worth noting'],
    ['label.value.items', {}, '1 item'],
    ['label.value.fields', {}, '1 field'],
    ['label.panel.columns', {}, '1 column'],
    ['label.panel.rows', {}, '1 row'],
    ['label.bulk.more-reasons', {}, 'one more reason'],
    [
      'label.analysis.caption',
      { seconds: '0.2' },
      'Showing 1 group · took 0.2 s',
    ],
    ['label.chart.treemap.omitted', {}, '1 group not above zero is not drawn'],
    [
      'label.chart.boxplot.omitted',
      {},
      '1 group without all five numbers is not drawn',
    ],
    ['label.chart.radar.omitted', {}, '1 more group is only in the table'],
    [
      'label.chart.candlestick.omitted',
      {},
      '1 period without all four numbers is not drawn',
    ],
    [
      'label.chart.parallel.omitted',
      {},
      '1 group missing a number is not drawn',
    ],
    [
      'label.chart.sentence',
      { high: 'A', highValue: '3', low: 'A', lowValue: '3' },
      '1 group; highest A, 3; lowest A, 3.',
    ],
    [
      'label.chart.sentence.scatter',
      { x: 'X', xLow: '1', xHigh: '1', y: 'Y', yLow: '2', yHigh: '2' },
      '1 point; X from 1 to 1, Y from 2 to 2.',
    ],
    [
      'label.chart.sentence.boxplot',
      { high: 'A', highValue: '3', low: 'A', lowValue: '3' },
      '1 group; highest median A, 3; lowest median A, 3.',
    ],
    [
      'label.chart.sentence.sankey',
      { high: 'A → B', highValue: '3' },
      '1 flow; the largest A → B, 3.',
    ],
    ['label.chart.map.unplaced', {}, '1 region is not on this map'],
    ['label.chart.map.omitted', {}, '1 region without a number is not drawn'],
    [
      'label.chart.themeRiver.uncertain',
      {},
      '1 point has no number and is drawn as 0; the result may be incomplete',
    ],
    ['label.relative.unit.day', {}, 'day'],
    ['label.kanban.lane', { lane: 'Won' }, 'Won, 1 record'],
    ['label.pagination.total-at-least', {}, 'At least 1 record'],
    [
      'label.pagination.window',
      {},
      'Only the first record can be paged through; narrow the conditions to see the rest',
    ],
    [
      'record.kanban.too-many-lanes',
      { max: 6 },
      'The kanban shows 1 lane; it shows at most 6. Fold some away.',
    ],
    [
      'runtime.query.too-many-nodes',
      { max: 10 },
      'These conditions make a query of 1 part; the source takes at most 10. Remove some conditions.',
    ],
    [
      'runtime.query.too-many-values',
      { max: 10 },
      'One condition lists 1 value; the source takes at most 10 in one condition.',
    ],
    ['label.analysis.dropped.metrics', { names: 'Amount' }, '1 metric: Amount'],
    [
      'label.analysis.dropped.dimensions',
      { names: 'Region' },
      '1 dimension: Region',
    ],
    [
      'label.chart.labels.auto.peaks',
      {},
      '1 bar: only the highest and the lowest are labelled',
    ],
    [
      'label.chart.labels.auto.peaks.lines',
      {},
      '1 bar: only the highest and the lowest are labelled; lines and areas are not',
    ],
    [
      'label.chart.labels.auto.totals',
      {},
      '1 stack: each part is labelled, and only the highest and the lowest total',
    ],
    [
      'label.chart.labels.auto.totals.lines',
      {},
      '1 stack: each part is labelled, and only the highest and the lowest total; lines and areas are not',
    ],
    [
      'label.chart.sentence.time',
      {
        first: 'Jan',
        last: 'Jan',
        trend: 'steady',
        high: 'Jan',
        highValue: '10',
        low: 'Jan',
        lowValue: '10',
      },
      '1 period from Jan to Jan, steady; highest Jan, 10; lowest Jan, 10.',
    ],
    [
      'label.chart.sentence.funnel',
      {
        first: 'Visit',
        firstValue: '100',
        last: 'Visit',
        lastValue: '100',
        overall: '100%',
      },
      '1 stage from Visit, 100, to Visit, 100; 100% overall.',
    ],
    [
      'label.chart.sentence.candlestick',
      {
        first: 'Jan',
        last: 'Jan',
        open: '1',
        close: '2',
        high: '3',
        low: '1',
      },
      '1 period, from Jan to Jan; opened at 1, closed at 2; highest 3, lowest 1.',
    ],
    [
      'label.chart.sentence.profiles',
      { metrics: 3 },
      '1 group across 3 metrics.',
    ],
    [
      'label.chart.sentence.themeRiver',
      { streams: 2, first: 'Jan', last: 'Jan', trend: 'steady' },
      '2 streams over 1 period from Jan to Jan, steady.',
    ],
    [
      'label.dataset.access.masked',
      {},
      '1 sensitive field is masked for your account.',
    ],
    [
      'label.dataset.access.scoped-and-masked',
      {},
      'Showing data within your access scope; 1 sensitive field is masked.',
    ],
    [
      'label.action.confirm',
      { action: 'Archive' },
      'Run “Archive” on 1 record?',
    ],
  ])('%s says one as one', (key, params, one) => {
    expect(say(key, { ...params, count: 1 })).toBe(one);
    expect(say(key, { ...params, count: 0 })).not.toBe(one);
    expect(say(key, { ...params, count: 2 })).not.toBe(one);
  });

  it('gives every English {count} sentence with a plural noun a -one form', () => {
    const missing = Object.entries(en)
      .filter(
        ([key, value]) =>
          !key.endsWith('-one') &&
          value.includes('{count}') &&
          !(`${key}-one` in en) &&
          /\{count\}\s+[a-z]+(?:s|\(s\))\b/i.test(value),
      )
      .map(([key]) => key);
    expect(missing).toEqual([]);
  });
});

describe('a relative window counts its unit', () => {
  const words: MessageFormatters = {
    label: (key, params) => formatMessage(en, key, params, 'en'),
    say: value => value,
    issue: () => '',
    issues: () => '',
  };
  const window = (amount: number, unit: 'day' | 'hour', bound = 'window') =>
    summaryText(
      {
        path: ['children', 0],
        text: '',
        unresolved: false,
        field: 'createdAt',
        label: 'Created',
        kind: 'datetime',
        operator:
          bound === 'window' ? FilterOperator.BETWEEN : FilterOperator.LTE,
        value: {
          kind: 'relative',
          amount,
          unit,
          direction: 'past',
          bound: bound as 'window' | 'instant',
        },
      } as FilterSummaryItem,
      words,
      {},
    );

  it('in the summary: 「last 1 day」, 「last 30 days」', () => {
    expect(window(1, 'day')).toBe('Created in the last 1 day');
    expect(window(30, 'day')).toBe('Created in the last 30 days');
    expect(window(1, 'hour', 'instant')).toBe('Created at most 1 hour ago');
  });

  it('in the editor, as the amount beside it counts', () => {
    const value = { type: 'relative', amount: 1, unit: 'day' };
    function Editor({ current }: { current: FilterValue }) {
      return (
        <ViewSurface>
          <FilterValueEditor
            kind="datetime"
            editor={{ input: 'relativeDate' }}
            value={current}
            label="Created"
            onChange={() => undefined}
          />
        </ViewSurface>
      );
    }
    const { rerender } = render(
      <Editor current={value as unknown as FilterValue} />,
    );
    const unit = () => screen.getByLabelText('Created unit').textContent;
    expect(unit()).toContain('day');
    expect(unit()).not.toContain('days');
    rerender(
      <Editor current={{ ...value, amount: 30 } as unknown as FilterValue} />,
    );
    expect(unit()).toContain('days');
  });
});
