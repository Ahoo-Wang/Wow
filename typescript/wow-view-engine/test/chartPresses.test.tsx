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

import { cleanup, render, waitFor } from '@testing-library/react';
import { getInstanceByDom, type ECharts } from 'echarts/core';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ChartData, ChartSpec } from '../src/index.js';
import { AnalysisChart, ViewSurface } from '../src/ui/index.js';
import { ChartNotes } from '../src/ui/charts/ChartNotes.js';
import { clickPoint } from '../src/ui/charts/frameClass.js';

afterEach(cleanup);

async function chartOf(container: HTMLElement): Promise<ECharts> {
  return waitFor(() => {
    const dom = container.querySelector<HTMLElement>(
      '[data-slot="chart"] [_echarts_instance_]',
    );
    expect(dom).not.toBeNull();
    const instance = getInstanceByDom(dom!);
    expect(instance).toBeDefined();
    return instance!;
  });
}

function fireChartClick(chart: ECharts, params: Record<string, unknown>) {
  // ECharts binds `created.on('click', handler)` on its internal Eventful mixin.
  const eventful = chart as unknown as {
    trigger(type: string, ...args: unknown[]): void;
  };
  eventful.trigger('click', params);
}

describe('EChart unified mark presses and ChartNotes', () => {
  it('hides the tooltip on dead marks and non-series clicks without calling onPick', async () => {
    const onPick = vi.fn();
    const { container } = render(
      <ViewSurface>
        <AnalysisChart
          data={{
            type: 'cartesian',
            chart: 'bar',
            series: [
              { key: 'CN', label: 'CN', metric: 'orders', value: 'CN' },
              { key: 'other', label: 'Other', metric: 'orders', other: true },
            ],
            points: [{ x: 'East', values: { CN: 10, other: 2 } }],
          }}
          spec={{
            type: 'bar',
            cartesian: {
              x: 'region',
              splitBy: 'warehouse',
              series: [{ metric: 'orders' }],
            },
          }}
          onPick={onPick}
        />
      </ViewSurface>,
    );
    const chart = await chartOf(container);
    const dispatch = vi.spyOn(chart, 'dispatchAction');

    // Non-series click: tooltip hides, no pick.
    fireChartClick(chart, { componentType: 'xAxis', dataIndex: 0 });
    expect(dispatch).toHaveBeenCalledWith({ type: 'hideTip' });
    expect(onPick).not.toHaveBeenCalled();

    // Folded "Other" series mark: tooltip still hides, no pick.
    dispatch.mockClear();
    fireChartClick(chart, {
      componentType: 'series',
      seriesIndex: 1,
      dataIndex: 0,
      event: { event: { clientX: 12, clientY: 24 } },
    });
    expect(dispatch).toHaveBeenCalledWith({ type: 'hideTip' });
    expect(onPick).not.toHaveBeenCalled();

    // Live series mark: picks the group.
    fireChartClick(chart, {
      componentType: 'series',
      seriesIndex: 0,
      dataIndex: 0,
      event: { event: { clientX: 12, clientY: 24 } },
    });
    expect(onPick).toHaveBeenCalledTimes(1);
    expect(onPick.mock.calls[0]![0]).toEqual({
      region: 'East',
      warehouse: 'CN',
    });

    // Missing seriesIndex falls back to -1 (no pick).
    fireChartClick(chart, { componentType: 'series', dataIndex: 0 });
    expect(onPick).toHaveBeenCalledTimes(1);
  });

  it('ignores clicks when onPick is omitted', async () => {
    const { container } = render(
      <ViewSurface>
        <AnalysisChart
          data={{
            type: 'pie',
            slices: [{ category: 'CN', value: 10 }],
          }}
          spec={{
            type: 'pie',
            pie: { category: 'warehouse', value: 'orders' },
          }}
        />
      </ViewSurface>,
    );
    const chart = await chartOf(container);
    const dispatch = vi.spyOn(chart, 'dispatchAction');
    fireChartClick(chart, { componentType: 'series', dataIndex: 0 });
    expect(dispatch).not.toHaveBeenCalledWith({ type: 'hideTip' });
  });

  it('resolves pressed rows for pie, scatter, heatmap, and waterfall charts', async () => {
    const cases: {
      name: string;
      data: ChartData;
      spec: ChartSpec;
      liveClick: Record<string, unknown>;
      deadClick: Record<string, unknown>;
      expected: Record<string, unknown>;
    }[] = [
      {
        name: 'pie',
        data: {
          type: 'pie',
          slices: [
            { category: 'CN', value: 10 },
            { category: 'Other', value: 2, other: true },
          ],
        },
        spec: { type: 'pie', pie: { category: 'warehouse', value: 'orders' } },
        liveClick: { componentType: 'series', dataIndex: 0 },
        deadClick: { componentType: 'series', dataIndex: 1 },
        expected: { warehouse: 'CN' },
      },
      {
        name: 'scatter',
        data: {
          type: 'scatter',
          points: [{ category: 'CN', x: 5, y: 12 }],
        },
        spec: {
          type: 'scatter',
          scatter: { category: 'warehouse', x: 'a', y: 'b' },
        },
        liveClick: { componentType: 'series', dataIndex: 0 },
        deadClick: { componentType: 'series', dataIndex: 9 },
        expected: { warehouse: 'CN' },
      },
      {
        name: 'heatmap',
        data: {
          type: 'heatmap',
          xs: ['East'],
          ys: ['CN'],
          cells: [[42]],
        },
        spec: {
          type: 'heatmap',
          heatmap: { x: 'region', y: 'warehouse', value: 'orders' },
        },
        liveClick: { componentType: 'series', dataIndex: 0, value: [0, 0, 42] },
        deadClick: { componentType: 'series', dataIndex: 0, value: 'none' },
        expected: { region: 'East', warehouse: 'CN' },
      },
      {
        name: 'waterfall',
        data: {
          type: 'waterfall',
          steps: [{ x: 'Q1', value: 10, start: 0, end: 10 }],
          total: 10,
        },
        spec: {
          type: 'waterfall',
          waterfall: { x: 'quarter', value: 'orders' },
        },
        liveClick: { componentType: 'series', dataIndex: 0 },
        deadClick: { componentType: 'series', dataIndex: 1 },
        expected: { quarter: 'Q1' },
      },
      {
        name: 'candlestick',
        data: {
          type: 'candlestick',
          candles: [
            {
              x: '2026-09-01',
              open: 10,
              close: 15,
              low: 8,
              high: 16,
              direction: 'rise',
            },
          ],
          omitted: 0,
        },
        spec: {
          type: 'candlestick',
          candlestick: {
            x: 'day',
            open: 'o',
            close: 'c',
            low: 'l',
            high: 'h',
          },
        },
        liveClick: { componentType: 'series', dataIndex: 0 },
        deadClick: { componentType: 'series', dataIndex: 5 },
        expected: { day: '2026-09-01' },
      },
      {
        name: 'treemap',
        data: {
          type: 'treemap',
          nested: false,
          omitted: 0,
          tiles: [{ group: 'CN', value: 10 }],
        },
        spec: {
          type: 'treemap',
          treemap: { category: 'warehouse', value: 'orders' },
        },
        liveClick: {
          componentType: 'series',
          dataIndex: 0,
          data: { id: 't0' },
        },
        deadClick: {
          componentType: 'series',
          dataIndex: 0,
          data: { id: 'other' },
        },
        expected: { warehouse: 'CN' },
      },
    ];

    for (const entry of cases) {
      const onPick = vi.fn();
      const { container, unmount } = render(
        <ViewSurface>
          <AnalysisChart data={entry.data} spec={entry.spec} onPick={onPick} />
        </ViewSurface>,
      );
      const chart = await chartOf(container);
      fireChartClick(chart, entry.deadClick);
      expect(onPick, `${entry.name} dead`).not.toHaveBeenCalled();
      fireChartClick(chart, entry.liveClick);
      expect(onPick, `${entry.name} live`).toHaveBeenCalledTimes(1);
      expect(onPick.mock.calls[0]![0]).toEqual(entry.expected);
      unmount();
    }
  });

  it('resolves pressed rows for hierarchy (sunburst and sankey) charts', async () => {
    const sunburstPick = vi.fn();
    const { container: sunburstContainer, unmount: unmountSunburst } = render(
      <ViewSurface>
        <AnalysisChart
          data={{
            type: 'sunburst',
            depth: 2,
            omitted: 0,
            nodes: [
              {
                group: 'East',
                value: 10,
                path: { region: 'East' },
                children: [
                  {
                    group: 'CN',
                    value: 10,
                    path: { region: 'East', warehouse: 'CN' },
                  },
                ],
              },
            ],
          }}
          spec={{
            type: 'sunburst',
            sunburst: { levels: ['region', 'warehouse'], value: 'orders' },
          }}
          onPick={sunburstPick}
        />
      </ViewSurface>,
    );
    const sunburst = await chartOf(sunburstContainer);
    // Parent node (non-leaf, h0) and unknown datum produce no pick.
    fireChartClick(sunburst, {
      componentType: 'series',
      dataIndex: 0,
      data: { id: 'h0' },
    });
    fireChartClick(sunburst, {
      componentType: 'series',
      dataIndex: 0,
      data: undefined,
    });
    expect(sunburstPick).not.toHaveBeenCalled();
    // Leaf node (h1) picks its full path.
    fireChartClick(sunburst, {
      componentType: 'series',
      dataIndex: 1,
      data: { id: 'h1' },
    });
    expect(sunburstPick).toHaveBeenCalledTimes(1);
    expect(sunburstPick.mock.calls[0]![0]).toEqual({
      region: 'East',
      warehouse: 'CN',
    });
    unmountSunburst();

    const sankeyPick = vi.fn();
    const { container: sankeyContainer } = render(
      <ViewSurface>
        <AnalysisChart
          data={{
            type: 'sankey',
            omitted: 0,
            nodes: [
              { level: 0, group: 'East', value: 10 },
              { level: 1, group: 'CN', value: 10 },
            ],
            links: [{ from: 0, to: 1, value: 10 }],
          }}
          spec={{
            type: 'sankey',
            sankey: { levels: ['region', 'warehouse'], value: 'orders' },
          }}
          onPick={sankeyPick}
        />
      </ViewSurface>,
    );
    const sankey = await chartOf(sankeyContainer);
    fireChartClick(sankey, {
      componentType: 'series',
      dataType: 'node',
      dataIndex: 0,
    });
    expect(sankeyPick).not.toHaveBeenCalled();
    fireChartClick(sankey, {
      componentType: 'series',
      dataType: 'edge',
      dataIndex: 0,
    });
    expect(sankeyPick).toHaveBeenCalledTimes(1);
    expect(sankeyPick.mock.calls[0]![0]).toEqual({
      region: 'East',
      warehouse: 'CN',
    });
  });

  it('resolves pressed rows for calendar and themeRiver charts', async () => {
    const calendarPick = vi.fn();
    const { container: calContainer, unmount: unmountCal } = render(
      <ViewSurface>
        <AnalysisChart
          data={{
            type: 'calendar',
            days: [{ at: '2026-09-01', date: '2026-09-01', value: 12 }],
            years: [2026],
            low: 12,
            high: 12,
          }}
          spec={{
            type: 'calendar',
            calendar: { date: 'day', value: 'orders' },
          }}
          onPick={calendarPick}
        />
      </ViewSurface>,
    );
    const calendar = await chartOf(calContainer);
    fireChartClick(calendar, {
      componentType: 'series',
      dataIndex: 0,
      data: undefined,
    });
    expect(calendarPick).not.toHaveBeenCalled();
    fireChartClick(calendar, {
      componentType: 'series',
      dataIndex: 0,
      data: { id: 'd0' },
    });
    expect(calendarPick).toHaveBeenCalledTimes(1);
    expect(calendarPick.mock.calls[0]![0]).toEqual({ day: '2026-09-01' });
    unmountCal();

    const riverPick = vi.fn();
    const { container: riverContainer } = render(
      <ViewSurface>
        <AnalysisChart
          data={{
            type: 'themeRiver',
            times: ['2026-09-01'],
            streams: [
              { key: 'CN', value: 'CN' },
              { key: 'other', other: true },
            ],
            values: [[10, 2]],
            uncertain: 0,
          }}
          spec={{
            type: 'themeRiver',
            themeRiver: { x: 'day', splitBy: 'warehouse', value: 'orders' },
          }}
          onPick={riverPick}
        />
      </ViewSurface>,
    );
    const river = await chartOf(riverContainer);
    fireChartClick(river, {
      componentType: 'series',
      dataIndex: 1,
      data: [0, 2, 'other'],
    });
    expect(riverPick).not.toHaveBeenCalled();
    fireChartClick(river, {
      componentType: 'series',
      dataIndex: 0,
      data: [0, 10, 'CN'],
    });
    expect(riverPick).toHaveBeenCalledTimes(1);
    expect(riverPick.mock.calls[0]![0]).toEqual({
      day: '2026-09-01',
      warehouse: 'CN',
    });
  });

  it('renders ChartNotes empty or populated and falls back clickPoint coordinates on touch', () => {
    const empty = render(<ChartNotes notes={[]} />);
    expect(empty.container.innerHTML).toBe('');
    empty.unmount();

    const populated = render(
      <ChartNotes notes={['Missing values']}>
        <span>Legend</span>
      </ChartNotes>,
    );
    expect(
      populated.container.querySelector('[data-slot="chart-gap-note"]')
        ?.textContent,
    ).toBe('Missing values');
    expect(populated.container.textContent).toContain('Legend');

    const element = document.createElement('div');
    vi.spyOn(element, 'getBoundingClientRect').mockReturnValue({
      left: 10,
      top: 20,
      width: 100,
      height: 60,
      right: 110,
      bottom: 80,
      x: 10,
      y: 20,
      toJSON: () => ({}),
    });
    expect(
      clickPoint(
        {
          componentType: 'series',
          dataIndex: 0,
          event: { offsetX: 15, offsetY: 25 } as never,
        },
        element,
      ),
    ).toEqual({ clientX: 25, clientY: 45 });
    expect(
      clickPoint({ componentType: 'series', dataIndex: 0 }, element),
    ).toEqual({ clientX: 60, clientY: 50 });
  });
});
