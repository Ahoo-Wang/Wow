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
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  AggregationExpressionType,
} from '@ahoo-wang/wow-client/dsl';
import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisGroup,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type CartesianSpec,
  type ChartSpec,
  type RecordData,
  type ViewInstance,
  type ViewSource,
} from '../src/index.js';
import { DataWorkbench } from '../src/ui/index.js';
import { ordersDefinition, testSource, resourcesOf } from './fixtures.js';
import { describedText } from './fixtures/ui.js';

afterEach(cleanup);

/**
 * The display page's two settings of audit P1-10 — what a missing point
 * draws as, and a stack read as shares — and the combo's right axis picked
 * by what its metrics measure (todo 「组合图的右轴」). Each redraws the rows
 * on screen and asks the source nothing (D20).
 */

const WAREHOUSE: AnalysisGroup = {
  alias: 'warehouse',
  field: 'warehouse',
  type: AggregationGroupType.TERMS,
};
const STATUS: AnalysisGroup = {
  alias: 'status',
  field: 'status',
  type: AggregationGroupType.TERMS,
};
const ORDERS: AnalysisMetric = {
  alias: 'orders',
  type: AggregationMetricType.COUNT,
};
const TOTAL: AnalysisMetric = {
  alias: 'total',
  type: AggregationMetricType.NUMERIC,
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
};
const AVERAGE: AnalysisMetric = {
  alias: 'average',
  type: AggregationMetricType.NUMERIC,
  function: AggregationFunction.AVG,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
};

const ROWS: RecordData[] = [
  { warehouse: 'CN', status: 'OPEN', orders: 3, total: 30, average: 10 },
  { warehouse: 'CN', status: 'DONE', orders: 1, total: 10, average: 10 },
  { warehouse: 'US', status: 'OPEN', orders: 2, total: 40, average: 20 },
];

async function open(
  chart: ChartSpec,
  overrides: Partial<AnalysisViewConfig>,
  rows: readonly RecordData[] = ROWS,
  /** Whether the warehouse's values are declared the steps of a process. */
  steps = false,
) {
  const source: ViewSource = testSource({
    aggregate: vi.fn((query: { groupBy?: unknown[] }) =>
      Promise.resolve({
        rows:
          (query.groupBy?.length ?? 0) > 0
            ? rows.map(row => ({ ...row }))
            : [{ orders: 6, total: 80, average: 13 }],
      }),
    ) as ViewSource['aggregate'],
  });
  const config = {
    kind: 'analysis',
    filter: { op: 'and', children: [] },
    filterMode: 'simple',
    refresh: { interval: null },
    groups: [WAREHOUSE],
    metrics: [ORDERS, TOTAL],
    sort: [],
    limit: 100,
    layout: 'chart',
    table: { columns: [] },
    chart,
    ...overrides,
  } as AnalysisViewConfig;
  const instance: ViewInstance = {
    id: 'orders-1',
    definitionId: 'orders',
    title: 'By warehouse',
    scope: 'personal',
    revision: '1',
    config,
  };
  const definition = ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'warehouse', label: 'Warehouse', kind: 'string' },
      { name: 'status', label: 'Status', kind: 'string' },
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        summary: [AggregationFunction.SUM],
        // Money: what tells a sum of it from a count of orders.
        numberFormat: { style: 'currency', currency: 'CNY' },
      },
    ],
    analysis: {
      count: true,
      fields: [
        {
          field: 'warehouse',
          groups: [AggregationGroupType.TERMS],
          functions: [],
          ...(steps ? { steps: true } : {}),
        },
        {
          field: 'status',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'amount',
          groups: [],
          functions: [AggregationFunction.SUM, AggregationFunction.AVG],
        },
      ],
    },
  });
  const engine = new ViewEngine({
    resources: resourcesOf([definition], () => source),
    store: new MemoryViewStore({ instances: [instance] }),
  });
  render(
    <DataWorkbench
      engine={engine}
      definitionId="orders"
      instanceId="orders-1"
      viewKinds={['analysis']}
    />,
  );
  fireEvent.click(await screen.findByRole('button', { name: 'Visualize' }));
  return {
    queries: () => vi.mocked(source.aggregate).mock.calls.length,
    draft: () =>
      engine.openRuntimes()[0]!.getSnapshot().draft as AnalysisViewConfig,
  };
}

const panel = () =>
  document.querySelector<HTMLElement>('[data-slot="chart-options"]')!;

/** Level two of the panel, on its display page. */
async function displayPage(type: string) {
  fireEvent.click(screen.getByRole('button', { name: `${type} options` }));
  await waitFor(() => expect(panel()).not.toBeNull());
  fireEvent.click(within(panel()).getByRole('tab', { name: 'Display' }));
}

describe('the display page', () => {
  it('stacks a split to 100% in one press, and asks for nothing', async () => {
    const { draft, queries } = await open(
      {
        type: 'bar',
        cartesian: {
          x: 'warehouse',
          splitBy: 'status',
          series: [{ metric: 'orders' }],
        },
      },
      { groups: [WAREHOUSE, STATUS] },
    );
    await displayPage('bar');
    const ran = queries();

    const box = () =>
      within(panel()).getByRole('checkbox', { name: 'Stacked to 100%' });
    expect(box().getAttribute('aria-checked')).toBe('false');
    expect(describedText(box())).toBe(
      'Each stack reads as shares of its total; the tooltip keeps the values',
    );
    fireEvent.click(box());
    await waitFor(() =>
      expect(draft().chart.cartesian).toMatchObject({
        percentStack: true,
        series: [{ metric: 'orders', stack: 'all' }],
      }),
    );
    // Stacked with it: the one box says both.
    expect(
      within(panel())
        .getByRole('checkbox', { name: 'Stacked' })
        .getAttribute('aria-checked'),
    ).toBe('true');
    fireEvent.click(box());
    await waitFor(() =>
      expect(draft().chart.cartesian?.percentStack).toBeUndefined(),
    );
    expect(queries()).toBe(ran);
  });

  it('offers no 100% stack where a share would mean nothing', async () => {
    await open(
      {
        type: 'bar',
        cartesian: {
          x: 'warehouse',
          series: [{ metric: 'orders' }, { metric: 'average' }],
        },
      },
      { metrics: [ORDERS, AVERAGE] },
    );
    await displayPage('bar');
    expect(
      within(panel()).getByRole('checkbox', { name: 'Stacked' }),
    ).toBeDefined();
    expect(
      within(panel()).queryByRole('checkbox', { name: 'Stacked to 100%' }),
    ).toBeNull();
  });

  it('leaves the missing points empty, or back to the rule, on a press', async () => {
    const { draft, queries } = await open(
      {
        type: 'line',
        cartesian: { x: 'warehouse', series: [{ metric: 'orders' }] },
      },
      {},
    );
    await displayPage('line');
    const ran = queries();
    const choice = within(panel()).getByRole('group', {
      name: 'Missing values',
    });
    const zero = within(choice).getByRole('button', { name: 'Zero' });
    const gap = within(choice).getByRole('button', { name: 'Leave a gap' });
    expect(zero.getAttribute('aria-pressed')).toBe('true');
    // What the default does is said under it: not every hole is a 0.
    expect(describedText(choice)).toContain('Zero where the group is known');

    fireEvent.click(gap);
    await waitFor(() => expect(draft().chart.cartesian?.missing).toBe('gap'));
    expect(describedText(choice)).toBe(
      'A point with no rows is not drawn, and a line breaks there',
    );
    fireEvent.click(zero);
    await waitFor(() =>
      expect(draft().chart.cartesian?.missing).toBeUndefined(),
    );
    expect(queries()).toBe(ran);
  });
});

describe('a combo’s right axis', () => {
  const tile = (type: string) =>
    document.querySelector<HTMLButtonElement>(
      `[data-slot="chart-tile"][data-chart-type="${type}"]`,
    )!;

  it('puts the amount beside a count on the right, from the picker', async () => {
    const { draft } = await open(
      {
        type: 'bar',
        cartesian: { x: 'warehouse', series: [{ metric: 'orders' }] },
      },
      {},
    );
    fireEvent.click(tile('combo'));
    await waitFor(() =>
      expect(draft().chart.cartesian?.series).toEqual([
        { metric: 'orders', type: 'bar' },
        { metric: 'total', type: 'line', axis: 'right' },
      ]),
    );
  });

  it('puts a series added to a combo on the axis its measure asks for', async () => {
    const { draft } = await open(
      {
        type: 'combo',
        cartesian: {
          x: 'warehouse',
          series: [{ metric: 'orders', type: 'bar' }],
        },
      },
      { metrics: [ORDERS, TOTAL, AVERAGE] },
    );
    fireEvent.click(screen.getByRole('button', { name: 'combo options' }));
    await waitFor(() => expect(panel()).not.toBeNull());
    fireEvent.click(
      within(panel()).getByRole('button', { name: 'Add series' }),
    );
    fireEvent.click(
      await screen.findByRole('menuitem', { name: 'Sum of Amount' }),
    );
    await waitFor(() =>
      expect(draft().chart.cartesian?.series).toEqual([
        { metric: 'orders', type: 'bar' },
        { metric: 'total', type: 'line', axis: 'right' },
      ]),
    );
  });
});

describe('the axes page says the title the chart draws', () => {
  /** The placeholder of each axis's title box, left then right. */
  async function placeholders(
    chart: ChartSpec,
    metrics: AnalysisViewConfig['metrics'] = [ORDERS, TOTAL],
  ) {
    await open(chart, { metrics });
    fireEvent.click(
      screen.getByRole('button', { name: `${chart.type} options` }),
    );
    await waitFor(() => expect(panel()).not.toBeNull());
    fireEvent.click(within(panel()).getByRole('tab', { name: 'Axes' }));
    return within(panel())
      .getAllByLabelText('Axis title')
      .map(box => (box as HTMLInputElement).placeholder);
  }

  it('shows the column an axis measures while the box is empty (audit)', async () => {
    // The box stood empty, and an empty box reads as "no title" when the
    // axis is in fact titled 「金额的总和」.
    expect(
      await placeholders({
        type: 'bar',
        cartesian: { x: 'warehouse', series: [{ metric: 'total' }] },
      }),
    ).toEqual(['Sum of Amount']);
  });

  it('says the legend names two metrics on the one axis', async () => {
    expect(
      await placeholders({
        type: 'bar',
        cartesian: {
          x: 'warehouse',
          series: [{ metric: 'orders' }, { metric: 'total' }],
        },
      }),
    ).toEqual(['None — the legend names the series']);
  });

  it('names every metric on each of two axes', async () => {
    expect(
      await placeholders(
        {
          type: 'combo',
          cartesian: {
            x: 'warehouse',
            series: [
              { metric: 'orders', type: 'bar' },
              { metric: 'total', type: 'line', axis: 'right' },
              { metric: 'average', type: 'line', axis: 'right' },
            ],
          },
        },
        [ORDERS, TOTAL, AVERAGE],
      ),
    ).toEqual(['Record count', 'Sum of Amount, Average of Amount']);
  });
});

describe('a ranking of long names lies on its side (audit)', () => {
  const LONG: RecordData[] = [
    { warehouse: 'OrderItemReservedTrackEventProcessor', orders: 9, total: 1 },
    { warehouse: 'PaymentSettledProjectionHandler', orders: 4, total: 1 },
  ];

  it('draws horizontal bars until the analyst stands them up', async () => {
    const { draft } = await open(
      {
        type: 'bar',
        cartesian: { x: 'warehouse', series: [{ metric: 'orders' }] },
      },
      {},
      LONG,
    );
    const frame = () =>
      document.querySelector('[data-slot="chart"][data-chart="bar"]');
    await waitFor(() =>
      expect(frame()?.getAttribute('data-orientation')).toBe('horizontal'),
    );
    // Nothing was written: the names laid it down.
    expect(draft().chart.cartesian?.orientation).toBeUndefined();

    await displayPage('bar');
    const box = within(panel()).getByRole('checkbox', { name: 'Horizontal' });
    // The box says what is drawn.
    expect(box.getAttribute('aria-checked')).toBe('true');
    fireEvent.click(box);
    await waitFor(() =>
      expect(draft().chart.cartesian?.orientation).toBe('vertical'),
    );
    await waitFor(() =>
      expect(frame()?.getAttribute('data-orientation')).toBe('vertical'),
    );
  });

  it('keeps short names upright', async () => {
    await open(
      {
        type: 'bar',
        cartesian: { x: 'warehouse', series: [{ metric: 'orders' }] },
      },
      {},
    );
    await waitFor(() =>
      expect(
        document
          .querySelector('[data-slot="chart"][data-chart="bar"]')
          ?.getAttribute('data-orientation'),
      ).toBe('vertical'),
    );
  });
});

describe('the value labels, as the chart draws them (review P1-6)', () => {
  const choice = () =>
    within(panel()).getByRole('group', { name: 'Value labels' });
  const buttons = () => within(choice()).getAllByRole('button');
  const pressed = () =>
    buttons()
      .filter(button => button.getAttribute('aria-pressed') === 'true')
      .map(button => button.textContent);
  const choices = () => buttons().map(button => button.textContent);
  const press = (name: string) =>
    fireEvent.click(within(choice()).getByRole('button', { name }));
  /** The numbers the chart writes: a halo marks a value label. */
  const written = () =>
    [
      ...document.querySelectorAll('[data-slot="chart-plot"] svg text[stroke]'),
    ].map(text => text.textContent ?? '');
  /** `count` warehouses, the fourth the highest and the eighth the lowest. */
  const bars = (count: number) =>
    Array.from({ length: count }, (_, index) => ({
      warehouse: `W${String(index).padStart(2, '0')}`,
      orders: index === 3 ? 40 : index === 7 ? 1 : 10 + (index % 5),
    }));
  const upright = (cartesian: Partial<CartesianSpec> = {}): ChartSpec => ({
    type: 'bar',
    cartesian: { x: 'warehouse', series: [{ metric: 'orders' }], ...cartesian },
  });

  it('offers 「auto」 on a long upright row, saying it marks only the peak and trough', async () => {
    const { draft, queries } = await open(
      upright(),
      { metrics: [ORDERS] },
      bars(14),
    );
    await displayPage('bar');
    const ran = queries();
    expect(choices()).toEqual(['Auto', 'Every value', 'None']);
    expect(pressed()).toEqual(['Auto']);
    expect(describedText(choice())).toBe(
      '14 bars: only the highest and the lowest are labelled',
    );
    await waitFor(() => expect(written().sort()).toEqual(['High 40', 'Low 1']));

    press('Every value');
    await waitFor(() => expect(draft().chart.labels).toBe(true));
    expect(pressed()).toEqual(['Every value']);
    await waitFor(() => expect(written()).toHaveLength(14));

    press('None');
    await waitFor(() => expect(draft().chart.labels).toBe(false));
    await waitFor(() => expect(written()).toHaveLength(0));

    press('Auto');
    await waitFor(() => expect(draft().chart).not.toHaveProperty('labels'));
    expect(pressed()).toEqual(['Auto']);
    await waitFor(() => expect(written()).toHaveLength(2));
    expect(queries()).toBe(ran);
  });

  it('says what 「auto」 does on a short row, and on a combo’s line', async () => {
    await open(upright(), { metrics: [ORDERS] }, bars(5));
    await displayPage('bar');
    expect(pressed()).toEqual(['Auto']);
    expect(describedText(choice())).toBe(
      'Under 12 bars, every bar is labelled; from 12 on, only the highest and the lowest',
    );
    await waitFor(() => expect(written()).toHaveLength(5));
    cleanup();

    await open(
      {
        type: 'combo',
        cartesian: {
          x: 'warehouse',
          series: [
            { metric: 'orders', type: 'bar' },
            { metric: 'total', type: 'line' },
          ],
        },
      },
      {},
    );
    await displayPage('combo');
    expect(describedText(choice())).toContain('lines and areas are not');
  });

  it('offers 「auto」 over stacks, whose totals thin past twelve', async () => {
    await open(
      upright({
        splitBy: 'status',
        series: [{ metric: 'orders', stack: 's' }],
      }),
      { groups: [WAREHOUSE, STATUS] },
    );
    await displayPage('bar');
    expect(choices()).toEqual(['Auto', 'Every value', 'None']);
    expect(pressed()).toEqual(['Auto']);
    expect(describedText(choice())).toBe(
      'Each part is labelled; under 12 stacks every total, from 12 on only the highest and the lowest',
    );
  });

  it('says every total is written over a long row of stacks with no highest', async () => {
    const stacksOf = (total: (index: number) => number) =>
      Array.from({ length: 14 }, (_, index) => [
        { warehouse: `W${index}`, status: 'OPEN', orders: total(index) - 1 },
        { warehouse: `W${index}`, status: 'DONE', orders: 1 },
      ]).flat();
    const stacked = upright({
      splitBy: 'status',
      series: [{ metric: 'orders', stack: 's' }],
    });
    await open(
      stacked,
      { groups: [WAREHOUSE, STATUS] },
      stacksOf(() => 5),
    );
    await displayPage('bar');
    await waitFor(() =>
      expect(describedText(choice())).toBe(
        'Each part is labelled; under 12 stacks every total, from 12 on only the highest and the lowest',
      ),
    );
    cleanup();

    await open(
      stacked,
      { groups: [WAREHOUSE, STATUS] },
      stacksOf(index => (index === 3 ? 9 : 5)),
    );
    await displayPage('bar');
    await waitFor(() =>
      expect(describedText(choice())).toBe(
        '14 stacks: each part is labelled, and only the highest and the lowest total',
      ),
    );
  });

  it('offers two choices where 「auto」 is one of them whatever the rows', async () => {
    // Lying on its side, a row of bars writes a number on every row.
    await open(
      upright({ orientation: 'horizontal' }),
      { metrics: [ORDERS] },
      bars(14),
    );
    await displayPage('bar');
    expect(choices()).toEqual(['Every value', 'None']);
    expect(pressed()).toEqual(['Every value']);
    cleanup();

    // Stacked to 100%: every segment, and no total to thin.
    await open(
      upright({
        splitBy: 'status',
        series: [{ metric: 'orders', stack: 's' }],
        percentStack: true,
      }),
      { groups: [WAREHOUSE, STATUS] },
    );
    await displayPage('bar');
    expect(choices()).toEqual(['Every value', 'None']);
    cleanup();

    // A line writes none unasked; a press asks.
    const { draft } = await open(
      {
        type: 'line',
        cartesian: { x: 'warehouse', series: [{ metric: 'orders' }] },
      },
      {},
    );
    await displayPage('line');
    expect(pressed()).toEqual(['None']);
    press('Every value');
    await waitFor(() => expect(draft().chart.labels).toBe(true));
    expect(pressed()).toEqual(['Every value']);
  });

  it('asks a pie whether the value goes with the share', async () => {
    const { draft } = await open(
      { type: 'pie', pie: { category: 'warehouse', value: 'orders' } },
      {},
    );
    await displayPage('pie');
    expect(choices()).toEqual(['Share only', 'Value and share']);
    expect(pressed()).toEqual(['Share only']);
    press('Value and share');
    await waitFor(() => expect(draft().chart.labels).toBe(true));
    expect(pressed()).toEqual(['Value and share']);
  });
});

describe('a heatmap’s colour scale (R2-P1-3)', () => {
  it('greys the log scale, and says why, over a cell of 0', async () => {
    await open(
      {
        type: 'heatmap',
        heatmap: { x: 'status', y: 'warehouse', value: 'total' },
      },
      { groups: [WAREHOUSE, STATUS] },
      [...ROWS, { warehouse: 'US', status: 'DONE', orders: 1, total: 0 }],
    );
    await displayPage('heatmap');
    const choice = within(panel()).getByRole('group', {
      name: 'Colour scale',
    });
    expect(
      within(choice).getByRole('button', { name: 'Logarithmic' }),
    ).toHaveProperty('disabled', true);
    expect(describedText(choice)).toContain('no place for 0');
  });
});

describe('a funnel over steps, and over categories (R2-P1-5)', () => {
  const groupOf = (type: string) =>
    document
      .querySelector(`[data-slot="chart-tile"][data-chart-type="${type}"]`)
      ?.closest('[data-slot="chart-group"]')
      ?.getAttribute('aria-labelledby');
  const bar: ChartSpec = {
    type: 'bar',
    cartesian: { x: 'warehouse', series: [{ metric: 'orders' }] },
  };

  it('offers it among the fitting types over declared steps', async () => {
    await open(bar, { metrics: [ORDERS] }, ROWS, true);
    await waitFor(() => expect(groupOf('funnel')).toBe(groupOf('bar')));
  });

  it('lists it among the others, pickable, with why, over categories', async () => {
    await open(bar, { metrics: [ORDERS] });
    await waitFor(() => expect(groupOf('funnel')).not.toBe(groupOf('bar')));
    const tile = document.querySelector<HTMLElement>(
      '[data-slot="chart-tile"][data-chart-type="funnel"]',
    )!;
    expect(tile.getAttribute('aria-disabled')).toBeNull();
    expect(tile.textContent).toContain('not the steps of one process');
  });
});
