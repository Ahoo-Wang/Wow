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
 * What a reader is told of a group a scatter or a pie left out for want of a
 * number (#7900): one quiet line above the plot, as a map or a boxplot says
 * it, and a reading table of the marks drawn.
 */

import { cleanup, render, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import type { ChartData, ChartSpec } from '../src/index.js';
import { AnalysisChart, ViewSurface } from '../src/ui/index.js';
import { fittedDirection } from '../src/ui/charts/sentenceParts.js';

afterEach(cleanup);

function draw(data: ChartData, spec: ChartSpec) {
  return render(
    <ViewSurface>
      <AnalysisChart data={data} spec={spec} />
    </ViewSurface>,
  );
}

const frame = (container: HTMLElement, type: string) =>
  waitFor(() => {
    const found = container.querySelector<HTMLElement>(
      `[data-slot="chart"][data-chart="${type}"]`,
    );
    expect(found).not.toBeNull();
    expect(found!.querySelector('[data-slot="chart-plot"] svg')).not.toBeNull();
    return found!;
  });

const readingRows = (container: ParentNode) =>
  [
    ...(container
      .querySelector('[data-slot="chart-reading"] table')
      ?.querySelectorAll('tbody tr') ?? []),
  ].map(row => [...row.children].map(cell => cell.textContent));

describe('a group with nothing measured', () => {
  const scatter: ChartSpec = {
    type: 'scatter',
    scatter: { category: 'wh', x: 'avg', y: 'orders' },
  };

  it('is said over a scatter, and is no row of its reading', async () => {
    const { container } = draw(
      {
        type: 'scatter',
        points: [{ category: 'south', x: 10, y: 2 }],
        omitted: 1,
      },
      scatter,
    );
    const chart = await frame(container, 'scatter');
    expect(chart.getAttribute('data-marks')).toBe('1');
    expect(
      [...chart.querySelectorAll('[data-slot="chart-gap-note"]')].map(
        note => note.textContent,
      ),
    ).toEqual(['1 group missing a number is not drawn']);
    expect(readingRows(container)).toEqual([['south', '10', '2']]);
  });

  it('says nothing over a scatter that measured every group', async () => {
    const { container } = draw(
      { type: 'scatter', points: [{ category: 'south', x: 10, y: 2 }] },
      scatter,
    );
    const chart = await frame(container, 'scatter');
    expect(chart.querySelector('[data-slot="chart-gap-note"]')).toBeNull();
  });

  it('is said beside a pie’s legend, and above a pie that has none', async () => {
    const data: ChartData = {
      type: 'pie',
      slices: [
        { category: 'south', value: 20 },
        { category: 'east', value: 5 },
      ],
      omitted: 2,
    };
    const pie = (legend?: ChartSpec['legend']): ChartSpec => ({
      type: 'pie',
      pie: { category: 'wh', value: 'total' },
      ...(legend ? { legend } : {}),
    });

    const keyed = draw(data, pie());
    const withLegend = await frame(keyed.container, 'pie');
    expect(
      withLegend.querySelector('[data-slot="pie-notes"]')?.textContent,
    ).toBe('2 groups without a number are not drawn');
    expect(readingRows(keyed.container).map(row => row[0])).toEqual([
      'south',
      'east',
    ]);
    cleanup();

    const bare = draw(data, pie('none'));
    const withoutLegend = await frame(bare.container, 'pie');
    expect(
      withoutLegend.querySelector('[data-slot="pie-notes"]')?.textContent,
    ).toBe('2 groups without a number are not drawn');
  });

  it('leaves a pie’s legend as it was when every group was measured', async () => {
    const { container } = draw(
      { type: 'pie', slices: [{ category: 'south', value: 20 }] },
      { type: 'pie', pie: { category: 'wh', value: 'total' } },
    );
    const chart = await frame(container, 'pie');
    expect(chart.querySelector('[data-slot="pie-notes"]')).toBeNull();
  });
});

/**
 * The way a run went is the line through what was measured: a period
 * nothing measured keeps its place and pulls the line nowhere. Read as 0,
 * three rising periods and an unmeasured fourth said 「falling overall」.
 */
describe('the way a run went, over a period nothing measured', () => {
  it('fits the line through the measured periods only', () => {
    expect(fittedDirection([10, 12, 14, null])).toBe('up');
    expect(fittedDirection([null, 14, 12, 10])).toBe('down');
    expect(fittedDirection([10, null])).toBe('flat');
    // Its place is kept: two points a period apart or three apart are the
    // same line, which only the measured ones decide.
    expect(fittedDirection([10, null, null, 20])).toBe('up');
  });

  const sentence = (container: HTMLElement) =>
    container.querySelector('[data-slot="chart-sentence"]')?.textContent ?? '';

  it('says a line rose when its last period had no number', async () => {
    const { container } = draw(
      {
        type: 'cartesian',
        chart: 'line',
        timeline: true,
        points: [
          { x: '2026-01-01T00:00:00.000Z', values: { avg: 10 } },
          { x: '2026-01-02T00:00:00.000Z', values: { avg: 12 } },
          { x: '2026-01-03T00:00:00.000Z', values: { avg: 14 } },
          { x: '2026-01-04T00:00:00.000Z', values: { avg: null } },
        ],
        series: [{ key: 'avg', label: 'avg', metric: 'avg' }],
      },
      { type: 'line', cartesian: { x: 'day', series: [{ metric: 'avg' }] } },
    );
    await frame(container, 'line');
    expect(sentence(container)).toContain('rising overall');
  });
});
