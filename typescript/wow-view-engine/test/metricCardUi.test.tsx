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

import {
  cleanup,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  projectAnalysis,
  type AnalysisViewConfig,
  type MetricCardSpec,
  type RecordData,
  type ViewInstance,
  type ViewSource,
} from '../src/index.js';
import {
  AnalysisChart,
  DataWorkbench,
  ViewSurface,
  zhCN,
} from '../src/ui/index.js';
import {
  analysisConfig,
  dailyOrdersDefinition,
  testSource,
  resourcesOf,
} from './fixtures.js';
import {
  AggregationDateUnit,
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';

afterEach(cleanup);

/**
 * The trend card as it reads (user ruling 2026-09-23, audit P1-6): which
 * span the big number is, said over it; the change from the period before,
 * signed, as a share, pointing the way it went and coloured by whether that
 * is good; and the whole range as the other reading, picked in the options.
 */

const day = (n: number) => Date.UTC(2026, 8, n);

const ROWS: RecordData[] = [
  { day: day(22), orders: 12 },
  { day: day(21), orders: 10 },
  { day: day(20), orders: 8 },
];

function daily(spec: Partial<MetricCardSpec> = {}): AnalysisViewConfig {
  return analysisConfig({
    groups: [
      {
        alias: 'day',
        field: 'createdAt',
        type: AggregationGroupType.DATE_HISTOGRAM,
        unit: AggregationDateUnit.DAY,
      },
    ],
    layout: 'chart',
    chart: {
      type: 'metric',
      metric: { metric: 'orders', trend: { x: 'day' }, ...spec },
    },
  });
}

/** The card as the workbench draws it: projected, then read in UTC. */
function card(
  config: AnalysisViewConfig,
  rows: RecordData[] = ROWS,
  context: { now?: Date } = {},
) {
  const view = projectAnalysis(dailyOrdersDefinition(), config, rows, {
    totals: [{ orders: 99 }],
    context: { timeZone: 'UTC', ...context },
  });
  return render(
    <ViewSurface locale="en-US" timeZone="UTC">
      <AnalysisChart
        data={view.chart!}
        spec={config.chart}
        columns={view.columns}
      />
    </ViewSurface>,
  );
}

const slot = (name: string) =>
  document.querySelector<HTMLElement>(`[data-slot="${name}"]`);

describe('a trend card read as its last period', () => {
  it('names the period, then the number, then the change against the one before', () => {
    card(daily());
    expect(slot('metric-period')?.textContent).toBe('Sep 22, 2026');
    expect(slot('metric-value')?.textContent).toBe('12');
    const change = slot('metric-change')!;
    expect(change.getAttribute('data-direction')).toBe('up');
    // Against the period it is compared with, by its unit: 「较前一日」, not
    // 「较上一期」 (retail home, scenarios.md 4.2).
    expect(change.textContent).toBe('+2 · +20.0%vs the day before');
    // A rise is good unless the card says otherwise.
    expect(
      change.querySelector('[data-slot="badge"]')?.getAttribute('data-tone'),
    ).toBe('success');
  });

  // Review 2026-09-26 P1-4: at 390px wide a figure ran past a tile half the
  // phone wide, and the badge wrapped to two lines and pushed the trend out.
  // The stylesheet sizes the figure by its characters and, on a card that
  // narrow, shows the badge's share alone; what it reads is said here, and
  // the browser checks the pixels at 390px (the review's walk).
  it('says how long its figure is, and the share a narrow card shows alone', () => {
    card(daily());
    expect(
      slot('metric-value')?.style.getPropertyValue('--_fve-metric-ems'),
    ).toBe('1.44');
    const badge = slot('metric-change')!.querySelector('[data-slot="badge"]')!;
    // The share a narrow card draws in its place, and the whole for a pointer.
    expect(badge.getAttribute('data-share')).toBe('+20.0%');
    expect(badge.getAttribute('title')).toBe('+2 · +20.0%');
    // The words stay the badge's text: a screen reader still reads them.
    expect(badge.textContent).toBe('+2 · +20.0%');
  });

  it('colours a fall as good where a fall is the good way', () => {
    card(daily({ lowerIsBetter: true }), [
      { day: day(22), orders: 6 },
      { day: day(21), orders: 10 },
    ]);
    const change = slot('metric-change')!;
    expect(change.getAttribute('data-direction')).toBe('down');
    expect(change.textContent).toContain('-4 · -40.0%');
    expect(
      change.querySelector('[data-slot="badge"]')?.getAttribute('data-tone'),
    ).toBe('success');
  });

  /**
   * The change convention (themes.md 2.6, 5.3) picks the badge's colour in
   * the stylesheet — by tone, or by direction — and red and green are one
   * colour to a red–green colour-blind eye, so under every convention the
   * direction is also said without colour: the arrow and the sign. The
   * badge says both halves on itself for the stylesheet to read.
   */
  it.each(['semantic', 'green-up', 'red-up'])(
    'says the direction without colour under %s',
    convention => {
      document.documentElement.setAttribute(
        'data-fve-change-colors',
        convention,
      );
      try {
        for (const [rows, direction, sign, icon] of [
          [ROWS, 'up', '+2', 'lucide-trending-up'],
          [
            [
              { day: day(22), orders: 6 },
              { day: day(21), orders: 10 },
            ],
            'down',
            '-4',
            'lucide-trending-down',
          ],
        ] as const) {
          const { unmount } = card(daily(), [...rows]);
          const badge = slot('metric-change')!.querySelector(
            '[data-slot="badge"]',
          )!;
          expect(badge.getAttribute('data-change')).toBe(direction);
          expect(badge.textContent).toMatch(new RegExp(`^\\${sign}`));
          expect(badge.querySelector(`svg.${icon}`)).not.toBeNull();
          unmount();
        }
      } finally {
        document.documentElement.removeAttribute('data-fve-change-colors');
      }
    },
  );

  it('says which period it left out because it was under way', () => {
    card(daily(), ROWS, { now: new Date(Date.UTC(2026, 8, 22, 9)) });
    expect(slot('metric-period')?.textContent).toBe('Sep 21, 2026');
    expect(slot('metric-value')?.textContent).toBe('10');
    expect(slot('metric-skipped')?.textContent).toBe(
      'Sep 22, 2026 is not over yet and is not counted',
    );
  });

  it('reads the only period there is as the period so far, with no change', () => {
    card(daily(), [{ day: day(22), orders: 3 }], {
      now: new Date(Date.UTC(2026, 8, 22, 9)),
    });
    expect(slot('metric-period')?.textContent).toBe('Sep 22, 2026 so far');
    expect(slot('metric-change')).toBeNull();
  });

  it('says when there is nothing before it to compare with', () => {
    card(daily(), [{ day: day(22), orders: 3 }]);
    expect(slot('metric-change')?.textContent).toBe(
      'No previous period to compare with',
    );
    cleanup();
    card(daily(), [
      { day: day(22), orders: 3 },
      { day: day(21), orders: null },
    ]);
    expect(slot('metric-change')?.textContent).toBe(
      'No number in the previous period to compare with',
    );
  });

  it('names a week by the day it starts', () => {
    const weekly = analysisConfig({
      ...daily(),
      groups: [
        {
          alias: 'day',
          field: 'createdAt',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.WEEK,
        },
      ],
    });
    card(weekly, [
      { day: day(14), orders: 3 },
      { day: day(21), orders: 4 },
    ]);
    expect(slot('metric-period')?.textContent).toMatch(/^Week of Sep 21/);
  });

  it('says the whole is the whole', () => {
    card(daily({ trend: { x: 'day', headline: 'whole' } }));
    expect(slot('metric-period')?.textContent).toBe('All in range');
    expect(slot('metric-value')?.textContent).toBe('99');
    expect(slot('metric-change')).toBeNull();
  });

  it('keeps a card without a trend as it was', () => {
    render(
      <ViewSurface locale="en-US">
        <AnalysisChart
          data={{ type: 'metric', value: 5 }}
          spec={{ type: 'metric', metric: { metric: 'orders' } }}
        />
      </ViewSurface>,
    );
    expect(slot('metric-period')).toBeNull();
    expect(slot('metric-change')).toBeNull();
  });
});

describe('the trend card’s options', () => {
  async function open(config: AnalysisViewConfig) {
    const source: ViewSource = testSource({
      aggregate: vi.fn((query: { groupBy?: unknown[] }) =>
        Promise.resolve({
          rows:
            (query.groupBy?.length ?? 0) > 0
              ? ROWS.map(row => ({ ...row }))
              : [{ orders: 30 }],
        }),
      ) as ViewSource['aggregate'],
    });
    const instance: ViewInstance = {
      id: 'orders-daily',
      definitionId: 'orders',
      title: 'Daily',
      scope: 'personal',
      revision: '1',
      config,
    };
    const engine = new ViewEngine({
      resources: resourcesOf([dailyOrdersDefinition()], () => source),
      store: new MemoryViewStore({ instances: [instance] }),
    });
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-daily"
        viewKinds={['analysis']}
        messages={zhCN}
      />,
    );
    const user = userEvent.setup();
    await user.click(
      await screen.findByRole('button', {
        name: zhCN['label.analysis.visualize'],
      }),
    );
    await user.click(
      screen.getByRole('button', {
        name: `${zhCN['label.chart.type.metric']}选项`,
      }),
    );
    return {
      user,
      queries: () =>
        vi
          .mocked(source.aggregate)
          .mock.calls.filter(([query]) => query.groupBy === undefined).length,
      draft: () =>
        engine.openRuntimes()[0]!.getSnapshot().draft as AnalysisViewConfig,
    };
  }

  it('switches the big number to the whole, asks for it once, and back', async () => {
    const { user, queries, draft } = await open(daily());
    const options = document.querySelector<HTMLElement>(
      '[data-slot="chart-options"]',
    )!;
    const headline = within(options).getByRole('group', {
      name: zhCN['label.chart.headline'],
    });
    // The reading chosen says what the comparison and the target are over.
    expect(options.textContent).toContain(
      zhCN['label.chart.headline.last.hint'],
    );
    expect(queries()).toBe(0);

    await user.click(
      within(headline).getByRole('button', {
        name: zhCN['label.chart.headline.whole'],
      }),
    );
    expect(draft().chart.metric?.trend).toEqual({
      x: 'day',
      headline: 'whole',
    });
    await waitFor(() => expect(queries()).toBe(1));
    await waitFor(() =>
      expect(slot('metric-period')?.textContent).toBe(
        zhCN['label.chart.period.whole'],
      ),
    );
    expect(slot('metric-value')?.textContent).toBe('30');
    expect(options.textContent).toContain(
      zhCN['label.chart.headline.whole.hint'],
    );

    await user.click(
      within(headline).getByRole('button', {
        name: zhCN['label.chart.headline.last'],
      }),
    );
    expect(draft().chart.metric?.trend).toEqual({ x: 'day' });
  });

  it('offers which way is good only where a change is drawn', async () => {
    const { user, draft } = await open(daily());
    const options = document.querySelector<HTMLElement>(
      '[data-slot="chart-options"]',
    )!;
    await user.click(
      within(options).getByRole('tab', {
        name: zhCN['label.chart.tab.display'],
      }),
    );
    const lower = await within(options).findByRole('checkbox', {
      name: zhCN['label.chart.lower-is-better'],
    });
    await user.click(lower);
    // Which way is good is the card's: its change and its comparison alike.
    expect(draft().chart.metric?.lowerIsBetter).toBe(true);
    expect(draft().chart.metric?.trend).toEqual({ x: 'day' });
    await user.click(lower);
    expect('lowerIsBetter' in draft().chart.metric!).toBe(false);
  });

  it('asks nothing of a card read as the whole for which way is good', async () => {
    const { user } = await open(
      daily({ trend: { x: 'day', headline: 'whole' } }),
    );
    const options = document.querySelector<HTMLElement>(
      '[data-slot="chart-options"]',
    )!;
    await user.click(
      within(options).getByRole('tab', {
        name: zhCN['label.chart.tab.display'],
      }),
    );
    expect(
      within(options).queryByRole('checkbox', {
        name: zhCN['label.chart.lower-is-better'],
      }),
    ).toBeNull();
  });
});

describe('the change against the period before, by its unit', () => {
  it.each([
    // Two Mondays in a row, and two month starts.
    [
      AggregationDateUnit.WEEK,
      Date.UTC(2026, 8, 7),
      Date.UTC(2026, 8, 14),
      'vs the week before',
    ],
    [
      AggregationDateUnit.MONTH,
      Date.UTC(2026, 7, 1),
      Date.UTC(2026, 8, 1),
      'vs the month before',
    ],
  ] as const)(
    'says a %s card is measured against its previous one',
    (unit, before, at, said) => {
      const config = daily();
      card({ ...config, groups: [{ ...config.groups[0]!, unit } as never] }, [
        { day: before, orders: 10 },
        { day: at, orders: 12 },
      ]);
      expect(slot('metric-change')!.textContent).toContain(said);
    },
  );

  it('says it in Chinese', () => {
    const view = projectAnalysis(dailyOrdersDefinition(), daily(), ROWS, {
      context: { timeZone: 'UTC' },
    });
    render(
      <ViewSurface messages={zhCN} timeZone="UTC">
        <AnalysisChart
          data={view.chart!}
          spec={daily().chart}
          columns={view.columns}
        />
      </ViewSurface>,
    );
    expect(slot('metric-change')!.textContent).toContain('较前一日');
  });
});

/**
 * A card compared with another metric (`compare`) — this month against the
 * same days of last month — said what it is compared with and coloured by
 * whether the change is good, as the change against the period before is
 * (retail home, scenarios.md 4.2): a bare 「+21.6%」 said neither.
 */
describe('a card compared with another metric', () => {
  const compared = (
    mode: 'delta' | 'percent',
    spec: Partial<MetricCardSpec> = {},
  ): AnalysisViewConfig =>
    analysisConfig({
      groups: [],
      metrics: [
        { alias: 'orders', type: AggregationMetricType.COUNT },
        {
          alias: 'before',
          type: AggregationMetricType.COUNT,
          label: 'Last month',
        },
      ],
      layout: 'chart',
      chart: {
        type: 'metric',
        metric: {
          metric: 'orders',
          compare: { metric: 'before', mode },
          ...spec,
        },
      },
    });

  it('says what it is compared with, and colours a rise as good', () => {
    card(compared('percent'), [{ orders: 12, before: 10 }]);
    const said = slot('metric-compare')!;
    expect(said.textContent).toBe('+20.0%vs Last month');
    expect(said.getAttribute('data-direction')).toBe('up');
    expect(
      said.querySelector('[data-slot="badge"]')?.getAttribute('data-tone'),
    ).toBe('success');
  });

  it('colours a rise as bad where a fall is the good way', () => {
    card(compared('delta', { lowerIsBetter: true }), [
      { orders: 12, before: 10 },
    ]);
    const said = slot('metric-compare')!;
    expect(said.textContent).toContain('+2');
    expect(
      said.querySelector('[data-slot="badge"]')?.getAttribute('data-tone'),
    ).toBe('danger');
  });

  it('says there is nothing to compare with rather than a bare dash', () => {
    card(compared('percent'), [{ orders: 12, before: null }]);
    expect(slot('metric-compare')!.textContent).toBe('—vs Last month');
  });
});

/**
 * A rate's change is a difference of two percentages: in points, beside the
 * relative change, so 「-14.4% · -15%」 no longer reads as two versions of
 * one number (the second review, R2-22).
 */
describe('a rate’s change against the period before', () => {
  const rate = (locale: string, messages?: typeof zhCN) =>
    render(
      <ViewSurface locale={locale} timeZone="UTC" messages={messages}>
        <AnalysisChart
          data={{
            type: 'metric',
            value: 0.656,
            period: {
              at: day(22),
              unit: AggregationDateUnit.DAY,
              change: { delta: -0.144, ratio: -0.18 },
            },
          }}
          spec={{ type: 'metric', metric: { metric: 'rate' } }}
          columns={[
            {
              alias: 'rate',
              label: 'On time',
              role: 'metric',
              numberFormat: {
                style: 'percent',
                minimumFractionDigits: 1,
                maximumFractionDigits: 1,
              },
            },
          ]}
        />
      </ViewSurface>,
    );

  it('writes the difference in points, beside the share', () => {
    rate('en-US');
    const badge = slot('metric-change')!.querySelector('[data-slot="badge"]')!;
    expect(badge.textContent).toBe('-14.4 pp · -18.0%');
    expect(slot('metric-value')?.textContent).toBe('65.6%');
  });

  it('says 个百分点 in Chinese', () => {
    rate('zh-CN', zhCN);
    const badge = slot('metric-change')!.querySelector('[data-slot="badge"]')!;
    expect(badge.textContent).toBe('-14.4 个百分点 · -18.0%');
  });

  it('writes a card formatted as a percentage in points too', () => {
    render(
      <ViewSurface locale="en-US" timeZone="UTC">
        <AnalysisChart
          data={{
            type: 'metric',
            value: 0.4,
            period: {
              at: day(22),
              unit: AggregationDateUnit.DAY,
              change: { delta: 0.0001, ratio: 0.0003 },
            },
          }}
          spec={{
            type: 'metric',
            metric: { metric: 'rate', format: 'percent' },
          }}
        />
      </ViewSurface>,
    );
    const badge = slot('metric-change')!.querySelector('[data-slot="badge"]')!;
    // Too small for a tenth: a bound, not 「+0%」 under an arrow.
    expect(badge.textContent).toBe('<+0.1 pp · <+0.1%');
  });
});

describe('cross-currency reasons on a metric card (#8052)', () => {
  it('explains why a headline value or comparison delta is withheld across currencies', () => {
    render(
      <ViewSurface locale="en-US" timeZone="UTC">
        <AnalysisChart
          data={{
            type: 'metric',
            value: null,
            mixedCurrency: true,
            compare: { value: 3000, delta: null, mixedCurrency: true },
          }}
          spec={{
            type: 'metric',
            metric: {
              metric: 'net',
              compare: { metric: 'refund', mode: 'delta' },
            },
          }}
          columns={[
            { alias: 'net', label: 'Net', role: 'metric' },
            { alias: 'refund', label: 'Refunds', role: 'metric' },
          ]}
        />
      </ViewSurface>,
    );
    expect(slot('metric-value')?.textContent).toBe('—');
    expect(slot('metric-mixed-currency')?.textContent).toBe(
      'Amounts are in different currencies and cannot be combined',
    );
    const compare = slot('metric-compare')!;
    expect(compare.dataset.change).toBe('mixed-currency');
    expect(compare.textContent).toBe(
      'In a different currency from Refunds; not compared',
    );
  });

  it('explains mixed-currency value, comparison, and period change in Chinese', () => {
    render(
      <ViewSurface locale="zh-CN" messages={zhCN} timeZone="UTC">
        <AnalysisChart
          data={{
            type: 'metric',
            value: null,
            mixedCurrency: true,
            compare: { value: 3000, delta: null, mixedCurrency: true },
            period: {
              at: day(22),
              unit: AggregationDateUnit.DAY,
              previous: { at: day(21), value: 1000 },
              change: null,
              mixedCurrency: true,
            },
          }}
          spec={{
            type: 'metric',
            metric: {
              metric: 'net',
              compare: { metric: 'refund', mode: 'delta' },
            },
          }}
          columns={[
            { alias: 'net', label: '净额', role: 'metric' },
            { alias: 'refund', label: '退款', role: 'metric' },
          ]}
        />
      </ViewSurface>,
    );
    expect(slot('metric-mixed-currency')?.textContent).toBe(
      zhCN['label.chart.metric.mixed-currency'],
    );
    expect(slot('metric-compare')?.textContent).toBe(
      '与「退款」币种不同，不作比较',
    );
    const change = slot('metric-change')!;
    expect(change.dataset.change).toBe('mixed-currency');
    expect(change.textContent).toBe(zhCN['label.chart.change.mixed-currency']);
  });
});
