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

import { cleanup, fireEvent, render, waitFor } from '@testing-library/react';
import { getInstanceByDom } from 'echarts/core';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type {
  AnalysisProjection,
  CartesianData,
  ChartSpec,
} from '../src/index.js';
import { AnalysisChart, ViewSurface } from '../src/ui/index.js';

afterEach(cleanup);

describe('chart edge cases (#9940)', () => {
  it('says when a heatmap’s log scale is refused for 0 or negative cells', () => {
    const spec: ChartSpec = {
      type: 'heatmap',
      heatmap: { x: 'day', y: 'wh', value: 'orders', scale: 'log' },
    };
    const { container, rerender } = render(
      <ViewSurface>
        <AnalysisChart
          data={{
            type: 'heatmap',
            xs: ['Mon', 'Tue'],
            ys: ['CN'],
            cells: [[0, 10]],
          }}
          spec={spec}
        />
      </ViewSurface>,
    );
    expect(
      container.querySelector('[data-slot="heatmap-notes"]')?.textContent,
    ).toContain(
      'A log scale has no place for 0 or a negative number, and a cell here holds one: the cells are shaded linearly.',
    );

    rerender(
      <ViewSurface>
        <AnalysisChart
          data={{
            type: 'heatmap',
            xs: ['Mon', 'Tue'],
            ys: ['CN'],
            cells: [[1, 10]],
          }}
          spec={spec}
        />
      </ViewSurface>,
    );
    expect(container.querySelector('[data-slot="heatmap-notes"]')).toBeNull();
  });

  it('writes a percentage column’s change from 0 in points in the cartesian tooltip', () => {
    const rateSpec: ChartSpec = {
      type: 'line',
      cartesian: {
        x: 'day',
        series: [{ metric: 'rate' }],
      },
    };
    const rateColumns: AnalysisProjection['columns'] = [
      { alias: 'day', label: 'Day', role: 'group' },
      {
        alias: 'rate',
        label: 'Rate',
        role: 'metric',
        numberFormat: { style: 'percent' },
      },
    ];
    const rateData: CartesianData = {
      type: 'cartesian',
      chart: 'line',
      timeline: true,
      points: [
        { x: Date.UTC(2026, 0, 1), values: { rate: 0 } },
        { x: Date.UTC(2026, 0, 2), values: { rate: 0.05 } },
      ],
      series: [{ key: 'rate', label: 'Rate', metric: 'rate' }],
      derived: [
        {
          key: 'previous:rate',
          kind: 'previous',
          metric: 'rate',
          values: [null, 0],
        },
      ],
    };
    const { container } = render(
      <ViewSurface locale="en-US">
        <AnalysisChart data={rateData} spec={rateSpec} columns={rateColumns} />
      </ViewSurface>,
    );
    const plot = container.querySelector<HTMLElement>(
      '[data-slot="chart"] [_echarts_instance_]',
    )!;
    const option = getInstanceByDom(plot)?.getOption() as {
      tooltip: { formatter: (params: unknown) => string }[];
    };
    const tip = option.tooltip[0]!.formatter([{ dataIndex: 1 }]);
    expect(tip).toContain('pp');
    expect(tip).not.toContain('+5%');
  });

  it('disarms a first touch tap when the chart redraws', async () => {
    const tapSpec: ChartSpec = {
      type: 'bar',
      cartesian: { x: 'warehouse', series: [{ metric: 'orders' }] },
    };
    const tapData: CartesianData = {
      type: 'cartesian',
      chart: 'bar',
      points: [{ x: 'CN', values: { orders: 3 } }],
      series: [{ key: 'orders', label: 'Orders', metric: 'orders' }],
    };
    const tapBar = async (container: HTMLElement) => {
      const bar = await waitFor(() => {
        const found = [
          ...container.querySelectorAll('[data-slot="chart-plot"] svg path'),
        ].find(path => path.getAttribute('fill') === 'rgb(38, 117, 211)');
        expect(found).toBeDefined();
        return found!;
      });
      const xs = [
        ...(bar.getAttribute('d') ?? '').matchAll(
          /[ML]\s*(-?[\d.]+)[\s,](-?[\d.]+)/g,
        ),
      ].map(([, x, y]) => [Number(x), Number(y)]);
      const clientX =
        (Math.min(...xs.map(p => p[0]!)) + Math.max(...xs.map(p => p[0]!))) / 2;
      const clientY =
        (Math.min(...xs.map(p => p[1]!)) + Math.max(...xs.map(p => p[1]!))) / 2;
      const plot = container.querySelector<HTMLElement>(
        '[data-slot="chart-plot"] > div',
      )!;
      const down = new MouseEvent('pointerdown', { bubbles: true });
      Object.defineProperty(down, 'pointerType', { value: 'touch' });
      plot.dispatchEvent(down);
      const surface = container.querySelector<HTMLElement>(
        '[data-slot="chart-plot"] svg',
      )!;
      for (const type of ['mousemove', 'mousedown', 'mouseup', 'click'])
        fireEvent(
          surface,
          new MouseEvent(type, { bubbles: true, clientX, clientY }),
        );
    };

    const onPick = vi.fn();
    const { container, rerender } = render(
      <ViewSurface>
        <AnalysisChart data={tapData} spec={tapSpec} onPick={onPick} />
      </ViewSurface>,
    );
    const frame = container.querySelector<HTMLElement>('[data-slot="chart"]')!;
    await tapBar(container);
    expect(onPick).not.toHaveBeenCalled();
    expect(frame.getAttribute('data-tap-armed')).toBe('true');

    rerender(
      <ViewSurface>
        <AnalysisChart
          data={{
            ...tapData,
            points: [{ x: 'US', values: { orders: 9 } }],
          }}
          spec={tapSpec}
          onPick={onPick}
        />
      </ViewSurface>,
    );
    expect(frame.hasAttribute('data-tap-armed')).toBe(false);

    // First tap on the redrawn mark must only arm it, never fire immediately.
    await tapBar(container);
    expect(onPick).not.toHaveBeenCalled();
    expect(frame.getAttribute('data-tap-armed')).toBe('true');
  });
});
