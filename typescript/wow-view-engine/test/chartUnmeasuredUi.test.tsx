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
 * it, and a reading table of the marks drawn. And what is read off values
 * where one has no number: the way a run went, and a stack's whole.
 */

import { AggregationDateUnit } from '@ahoo-wang/wow-client/dsl';
import { cleanup, render, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import type { CartesianData, ChartData, ChartSpec } from '../src/index.js';
import { AnalysisChart, ViewSurface } from '../src/ui/index.js';
import { stackSums } from '../src/ui/charts/cartesianSeries.js';
import { stackPlan } from '../src/ui/charts/cartesianStacks.js';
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

  it('is said after a log scale the points refuse', async () => {
    const { container } = draw(
      {
        type: 'scatter',
        points: [{ category: 'south', x: 0, y: 2 }],
        omitted: 1,
      },
      { ...scatter, scatter: { ...scatter.scatter!, xAxis: { scale: 'log' } } },
    );
    const chart = await frame(container, 'scatter');
    const notes = [
      ...chart.querySelectorAll('[data-slot="chart-gap-note"]'),
    ].map(note => note.textContent);
    expect(notes).toHaveLength(2);
    expect(notes[0]).toContain('Horizontal axis');
    expect(notes[1]).toBe('1 group missing a number is not drawn');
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
    // No column names the measure, so the legend has no lead to say the
    // share basis in: it is a note, as with no legend at all.
    expect(
      [
        ...(withLegend.querySelector('[data-slot="pie-notes"]')?.children ??
          []),
      ].map(note => note.textContent),
    ).toEqual([
      'Shares of the groups shown',
      '2 groups without a number are not drawn',
    ]);
    expect(readingRows(keyed.container).map(row => row[0])).toEqual([
      'south',
      'east',
    ]);
    cleanup();

    const bare = draw(data, pie('none'));
    const withoutLegend = await frame(bare.container, 'pie');
    // With no legend's lead to say it in, the share basis is a note too.
    expect(
      [
        ...(withoutLegend.querySelector('[data-slot="pie-notes"]')?.children ??
          []),
      ].map(note => note.textContent),
    ).toEqual([
      'Shares of the groups shown',
      '2 groups without a number are not drawn',
    ]);
  });

  it('says a pie’s shares are of the groups drawn when it left some out', async () => {
    const columns = [
      {
        alias: 'total',
        label: 'Total',
        role: 'metric' as const,
        named: true as const,
      },
    ];
    const spec: ChartSpec = {
      type: 'pie',
      pie: { category: 'wh', value: 'total' },
    };
    const lead = async (data: ChartData, cutShort = false) => {
      const { container } = render(
        <ViewSurface>
          <AnalysisChart
            data={data}
            spec={spec}
            columns={columns}
            cutShort={cutShort}
          />
        </ViewSurface>,
      );
      const chart = await frame(container, 'pie');
      const text = chart.querySelector(
        '[data-slot="pie-measure"]',
      )?.textContent;
      cleanup();
      return text;
    };
    const slices = [
      { category: 'south', value: 20 },
      { category: 'east', value: 5 },
    ];
    // A share of 80% is of the 25 drawn, not of a whole that holds groups
    // with no number: the lead says which, as it does over rows cut short.
    expect(await lead({ type: 'pie', slices, omitted: 1 })).toBe(
      'Total · Shares of the groups shown',
    );
    // Cut short as well, the basis is said once.
    expect(await lead({ type: 'pie', slices, omitted: 1 }, true)).toBe(
      'Total · Shares of the groups shown',
    );
    expect(await lead({ type: 'pie', slices })).toBe('Total');
  });

  it('says a pie of no group with a number is that, not a range of no group', async () => {
    const { container } = draw(
      { type: 'pie', slices: [], omitted: 2 },
      { type: 'pie', pie: { category: 'wh', value: 'total' } },
    );
    await waitFor(() =>
      expect(
        container.querySelector('[data-slot="analysis-unmeasured"]')
          ?.textContent,
      ).toBe('2 groups without a number are not drawn'),
    );
    expect(container.querySelector('[data-slot="analysis-empty"]')).toBeNull();
    cleanup();

    const none = draw(
      { type: 'pie', slices: [] },
      { type: 'pie', pie: { category: 'wh', value: 'total' } },
    );
    expect(
      none.container.querySelector('[data-slot="analysis-empty"]'),
    ).not.toBeNull();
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
    // One measured period is no line: the run went no way anyone can say.
    expect(fittedDirection([10, null])).toBe('uncertain');
    expect(fittedDirection([null, null])).toBe('uncertain');
    // Its place is kept: two points a period apart or three apart are the
    // same line, which only the measured ones decide.
    expect(fittedDirection([10, null, null, 20])).toBe('up');
    // Closed up, these read as rising (10, 20, 12); at their own places the
    // late 12 pulls the line down.
    expect(fittedDirection([10, 20, null, null, null, null, null, 12])).toBe(
      'down',
    );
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

  it('says no way a line went when one period alone had a number', async () => {
    const { container } = draw(
      {
        type: 'cartesian',
        chart: 'line',
        timeline: true,
        points: [
          { x: '2026-01-01T00:00:00.000Z', values: { avg: null } },
          { x: '2026-01-02T00:00:00.000Z', values: { avg: 12 } },
          { x: '2026-01-03T00:00:00.000Z', values: { avg: null } },
        ],
        series: [{ key: 'avg', label: 'avg', metric: 'avg' }],
      },
      { type: 'line', cartesian: { x: 'day', series: [{ metric: 'avg' }] } },
    );
    await frame(container, 'line');
    expect(sentence(container)).toContain(
      'with some points that have no number',
    );
    expect(sentence(container)).not.toContain('level');
  });

  it('says no way a card’s sparkline went over periods nothing measured', async () => {
    // The card's sentence is its sparkline's; three periods, the middle one
    // measured alone, and a rising run whose last period has no number
    // (read as 0, it falls).
    const card = (values: (number | null)[]) =>
      draw(
        {
          type: 'metric',
          value: null,
          trend: values.map((value, day) => ({
            x: `2026-01-0${day + 1}T00:00:00.000Z`,
            value,
          })),
          whole: true,
        },
        {
          type: 'metric',
          metric: { metric: 'avg', trend: { x: 'day', headline: 'whole' } },
        },
      ).container;
    const said = (container: HTMLElement) =>
      waitFor(() => {
        const text = sentence(container);
        expect(text).not.toBe('');
        return text;
      });
    const lone = await said(card([null, 12, null]));
    expect(lone).toContain('with some points that have no number');
    expect(lone).not.toContain('level');
    cleanup();
    expect(await said(card([10, 20, 30, null]))).toContain('rising overall');
  });

  it('leaves the period under way out of a card’s sentence (#9939)', async () => {
    const { container } = draw(
      {
        type: 'metric',
        value: 10000,
        period: {
          at: '2026-01-03T00:00:00.000Z',
          unit: AggregationDateUnit.DAY,
          skipped: '2026-01-04T00:00:00.000Z',
        },
        trend: [
          { x: '2026-01-01T00:00:00.000Z', value: 9000 },
          { x: '2026-01-02T00:00:00.000Z', value: 9500 },
          { x: '2026-01-03T00:00:00.000Z', value: 10000 },
          { x: '2026-01-04T00:00:00.000Z', value: 800 },
        ],
      },
      {
        type: 'metric',
        metric: { metric: 'sum', trend: { x: 'day' } },
      },
    );
    const text = await waitFor(() => {
      const said = sentence(container);
      expect(said).not.toBe('');
      return said;
    });
    expect(text).toContain('rising overall');
    expect(text).not.toContain('800');
    expect(text).toContain('not over yet');
  });

  it('says why a card read as the whole has no number over some of the groups', async () => {
    const card = (wholeUnknown: boolean) =>
      draw(
        {
          type: 'metric',
          value: null,
          trend: [
            { x: '2026-01-01T00:00:00.000Z', value: 1 },
            { x: '2026-01-02T00:00:00.000Z', value: 2 },
          ],
          whole: true,
          ...(wholeUnknown ? { wholeUnknown: true as const } : {}),
        },
        {
          type: 'metric',
          metric: { metric: 'avg', trend: { x: 'day', headline: 'whole' } },
        },
      ).container;
    const unknown = card(true);
    const note = await waitFor(() => {
      const found = unknown.querySelector('[data-slot="metric-whole-unknown"]');
      expect(found).not.toBeNull();
      return found!.textContent;
    });
    expect(note).toContain('only some of the groups');
    cleanup();
    const plain = card(false);
    await waitFor(() =>
      expect(plain.querySelector('[data-slot="metric-value"]')).not.toBeNull(),
    );
    expect(
      plain.querySelector('[data-slot="metric-whole-unknown"]'),
    ).toBeNull();
  });

  it('reads a split’s period as no point when one of its parts has no number', async () => {
    // East and West added up: the third month's West has no number, so the
    // month's whole is not known, and is no point of the trend rather than
    // East alone, which read as a fall.
    const { container } = draw(
      {
        type: 'cartesian',
        chart: 'line',
        timeline: true,
        points: [
          { x: '2026-01-01T00:00:00.000Z', values: { E: 100, W: 100 } },
          { x: '2026-02-01T00:00:00.000Z', values: { E: 100, W: 100 } },
          { x: '2026-03-01T00:00:00.000Z', values: { E: 100, W: null } },
        ],
        series: [
          { key: 'E', label: 'East', metric: 'total', value: 'East' },
          { key: 'W', label: 'West', metric: 'total', value: 'West' },
        ],
      },
      {
        type: 'line',
        cartesian: {
          x: 'month',
          splitBy: 'region',
          series: [{ metric: 'total' }],
        },
      },
    );
    await frame(container, 'line');
    expect(sentence(container)).toContain('about level overall');
  });

  it('says no way a river went where it drew points it could not measure', async () => {
    const { container } = draw(
      {
        type: 'themeRiver',
        times: [
          '2026-01-01T00:00:00.000Z',
          '2026-01-02T00:00:00.000Z',
          '2026-01-03T00:00:00.000Z',
        ],
        streams: [
          { key: 'A', value: 'A' },
          { key: 'B', value: 'B' },
        ],
        // A's third point is drawn at 0 for want of a number.
        values: [
          [100, 50],
          [100, 50],
          [0, 50],
        ],
        uncertain: 1,
      },
      {
        type: 'themeRiver',
        themeRiver: { x: 'day', splitBy: 'wh', value: 'a' },
      },
    );
    await frame(container, 'themeRiver');
    const said = sentence(container);
    expect(said).toContain('with some points that have no number');
    expect(said).not.toMatch(/overall/);
  });
});

/**
 * A stack's whole is all of its parts: where one has no number the whole is
 * not known, so the total over the stack is not written and a stack to 100%
 * has no shares there — the parts that were measured, added up, read as the
 * whole made each share too large. A filled part is a known 0 and adds as one.
 */
describe('a stack one of whose parts has no number', () => {
  const data: CartesianData = {
    type: 'cartesian',
    chart: 'bar',
    points: [
      { x: 'D1', values: { E: 10, W: 30 } },
      { x: 'D2', values: { E: 10, W: null } },
      { x: 'D3', values: { E: 0, W: 20 }, filled: ['E'] },
      { x: 'D4', values: { E: 0, W: 0 }, filled: ['E', 'W'] },
    ],
    series: [
      { key: 'E', label: 'East', metric: 'total', value: 'East' },
      { key: 'W', label: 'West', metric: 'total', value: 'West' },
    ],
  };
  const spec: ChartSpec = {
    type: 'bar',
    cartesian: {
      x: 'day',
      splitBy: 'region',
      series: [{ metric: 'total', stack: 'all' }],
      percentStack: true,
    },
  };
  const { shareAt } = stackPlan(data, spec);
  const totals = stackSums(data.series, data.points);

  it.each([
    // point, total over the stack, East's share, West's share
    [0, 40, 0.25, 0.75],
    [1, null, undefined, undefined],
    [2, 20, 0, 1],
    // Only filled parts: nothing measured, nothing to share.
    [3, null, undefined, undefined],
  ])('at point %i: total %s, shares %s and %s', (at, total, east, west) => {
    expect(totals[at]).toBe(total);
    expect(shareAt('E', at)).toBe(east);
    expect(shareAt('W', at)).toBe(west);
  });
});
