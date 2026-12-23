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
 * A funnel stage or a waterfall step nothing measured keeps a 0 in its
 * `value`, which the frozen type cannot widen (#7900). What matters is what
 * a reader is shown, so these read the drawing, its tooltip and its reading
 * table — never the data's `value`: a stage or a step with no number is no
 * band and no bar, reads 「—」, converts nothing, adds nothing, and the
 * total says what it is of.
 */

import {
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import { cleanup, render, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import type {
  AnalysisGroup,
  AnalysisMetric,
  AnalysisViewConfig,
  ChartData,
  ChartSpec,
  RecordData,
} from '../src/index.js';
import { withProjectedNulls } from '../src/analysis/chartRows.js';
import { shapeChart } from '../src/analysis/chart.js';
import {
  funnelOption,
  type FunnelWords,
} from '../src/ui/charts/funnelOption.js';
import { CHART_FALLBACK, type ChartTheme } from '../src/ui/charts/theme.js';
import { waterfallOption } from '../src/ui/charts/waterfallOption.js';
import { AnalysisChart, ViewSurface } from '../src/ui/index.js';
import { analysisConfig } from './fixtures.js';
import { overNoRecords } from './fixtures/analysis.js';

afterEach(cleanup);

const ST: AnalysisGroup = {
  type: AggregationGroupType.TERMS,
  field: 'status',
  alias: 'st',
};
const WH: AnalysisGroup = {
  type: AggregationGroupType.TERMS,
  field: 'warehouse',
  alias: 'wh',
};

const sum = (alias: string): AnalysisMetric => ({
  type: AggregationMetricType.NUMERIC,
  alias,
  function: AggregationFunction.SUM,
  expression: { type: AggregationExpressionType.FIELD, field: 'amount' },
});

function shaped(
  config: Partial<AnalysisViewConfig>,
  rows: RecordData[],
  totals?: RecordData,
): ChartData {
  const data = shapeChart(
    analysisConfig({ sort: [], layout: 'chart', ...config }),
    rows,
    totals,
    { timeZone: 'UTC' },
  );
  expect(data).toBeDefined();
  return data!;
}

async function drawn(data: ChartData, spec: ChartSpec, cutShort = false) {
  const { container } = render(
    <ViewSurface>
      <AnalysisChart data={data} spec={spec} cutShort={cutShort} />
    </ViewSurface>,
  );
  const chart = await waitFor(() => {
    const found = container.querySelector<HTMLElement>(
      `[data-slot="chart"][data-chart="${data.type}"]`,
    );
    expect(found?.querySelector('[data-slot="chart-plot"] svg')).toBeTruthy();
    return found!;
  });
  const reading = [
    ...(container
      .querySelector('[data-slot="chart-reading"] table')
      ?.querySelectorAll('tbody tr') ?? []),
  ].map(row => [...row.children].map(cell => cell.textContent));
  return { chart, reading };
}

const theme: ChartTheme = {
  ...CHART_FALLBACK,
  key: 'test',
  resolve: color => color,
};
const label = (_alias: string | undefined, value: unknown) =>
  typeof value === 'number' ? value.toLocaleString('en') : String(value);

// eslint-disable-next-line @typescript-eslint/no-explicit-any
type Loose = Record<string, any>;

describe('a funnel stage nothing measured', () => {
  const words: FunnelWords = {
    value: 'Value',
    fromPrevious: 'From previous',
    fromFirst: 'From first',
    drop: 'Drop',
    largest: 'Largest drop',
  };
  const byStatus = (
    order: string[],
    cumulative = false,
  ): AnalysisViewConfig['chart'] => ({
    type: 'funnel',
    funnel: {
      stages: {
        from: 'group',
        category: 'st',
        value: 'a',
        order,
        ...(cumulative ? { cumulative: true } : {}),
      },
    },
  });
  const ORDER = ['placed', 'paid', 'shipped'];

  it('is a band of nothing that says 「—」 and converts nothing', async () => {
    const chart = byStatus(ORDER);
    const data = shaped({ groups: [ST], metrics: [sum('a')], chart }, [
      { st: 'placed', a: 100 },
      { st: 'paid', a: null },
      { st: 'shipped', a: 60 },
    ]);

    const { chart: drawing, reading } = await drawn(data, chart);
    // Two bands are drawn: the stage with no number stands in its place
    // filled with nothing, and is no mark.
    expect(drawing.getAttribute('data-marks')).toBe('2');
    expect(reading).toEqual([
      ['placed', '100', '100.0%', '100.0%', '—'],
      ['paid', '—', '—', '—', '—'],
      // Against the first it is still a share; against the one before, and
      // as a drop from it, it is nothing.
      ['shipped', '60', '—', '60.0%', '—'],
    ]);

    const option = funnelOption(
      data as Extract<ChartData, { type: 'funnel' }>,
      { spec: chart, label, column: () => undefined, words, animate: false },
      theme,
    ) as Loose;
    const bands = option.series[0].data as Loose[];
    // Drawn as wide as the stage before it, and filled with nothing: the
    // stage before keeps its width to its foot, rather than run to a point
    // that would read as everything lost.
    expect(bands[1]).toMatchObject({
      value: 100,
      itemStyle: { color: 'transparent', borderColor: 'transparent' },
    });
    expect(bands[0].itemStyle).toBeUndefined();
    const tip = option.tooltip.formatter({ dataIndex: 1 }) as string;
    expect(tip).toContain('—');
    expect(tip).not.toContain('Drop');
    expect(option.tooltip.formatter({ dataIndex: 2 })).not.toContain('Drop');
  });

  it('is a 0 where the rows lack it only when its group is known empty', async () => {
    const chart = byStatus(ORDER);
    const rows = [
      { st: 'placed', a: 100 },
      { st: 'shipped', a: 60 },
    ];
    const paid = async (config: Partial<AnalysisViewConfig>) =>
      (
        await drawn(
          shaped({ groups: [ST], metrics: [sum('a')], chart, ...config }, rows),
          chart,
        )
      ).reading[1];

    // Fewer rows than the limit: every group there is came back.
    expect(await paid({})).toEqual([
      'paid',
      '0',
      '0.0%',
      '0.0%',
      '−100 · −100.0% · Largest drop',
    ]);
    cleanup();
    // As many as the limit: the rest may have been cut.
    expect(await paid({ limit: 2 })).toEqual(['paid', '—', '—', '—', '—']);
  });

  it('leaves every stage that would add it up with no number', async () => {
    const chart = byStatus(ORDER, true);
    const data = shaped({ groups: [ST], metrics: [sum('a')], chart }, [
      { st: 'placed', a: 40 },
      { st: 'paid', a: null },
      { st: 'shipped', a: 60 },
    ]);
    const { reading } = await drawn(data, chart);
    expect(reading.map(row => row.slice(0, 2))).toEqual([
      ['placed', '—'],
      ['paid', '—'],
      ['shipped', '60'],
    ]);
  });

  it('reads an ungrouped question by its one row, or by none', async () => {
    const chart: AnalysisViewConfig['chart'] = {
      type: 'funnel',
      funnel: {
        stages: {
          from: 'metrics',
          items: [
            { metric: 'n', label: 'count' },
            { metric: 's', label: 'amount' },
          ],
        },
      },
    };
    const config: Partial<AnalysisViewConfig> = {
      groups: [],
      metrics: [{ type: AggregationMetricType.COUNT, alias: 'n' }, sum('s')],
      chart,
    };
    const stages = async (rows: RecordData[]) =>
      (await drawn(shaped(config, rows), chart)).reading.map(row =>
        row.slice(0, 2),
      );
    // A sum the projection could not put one number on (several
    // currencies) is no number beside a count that is one.
    expect(await stages([withProjectedNulls({ n: 3, s: 7 }, ['s'])])).toEqual([
      ['count', '3'],
      ['amount', '—'],
    ]);
    cleanup();
    // Nothing matched, and the source sent no row: both are 0.
    expect(await stages([])).toEqual([
      ['count', '0'],
      ['amount', '0'],
    ]);
    cleanup();
    // Nothing matched, and the source answered its empty summary (#7970).
    expect(await stages([overNoRecords({ n: 0 }, 's')])).toEqual([
      ['count', '0'],
      ['amount', '0'],
    ]);
  });
});

describe('a waterfall step nothing measured', () => {
  const chart: AnalysisViewConfig['chart'] = {
    type: 'waterfall',
    waterfall: { x: 'wh', value: 'a' },
  };
  const config: Partial<AnalysisViewConfig> = {
    groups: [WH],
    metrics: [sum('a')],
    chart,
  };
  const ROWS = [
    { wh: 'north', a: 3 },
    { wh: 'mid', a: null },
    { wh: 'south', a: 5 },
  ];
  const words = {
    total: 'Total',
    increase: 'Increase',
    decrease: 'Decrease',
    running: 'Running total',
    basis: 'The total is of the groups shown',
    measured: 'Of the steps with a number only',
  };

  it('is no bar, which the running total and the total step over', async () => {
    const data = shaped(config, ROWS);
    const { chart: frame, reading } = await drawn(data, chart);
    // A step with no number has no running total of its own to read: the
    // table says 「—」 there, and every running total past it and the total
    // say what they are of.
    expect(reading).toEqual([
      ['north', '+3', '3'],
      ['mid', '—', '—'],
      ['south', '+5', '8 · Of the steps with a number only'],
      ['Total', '', '8 · Of the steps with a number only'],
    ]);
    expect(frame.getAttribute('data-marks')).toBe('3');
    expect(
      frame.querySelector('[data-slot="waterfall-notes"]')?.textContent,
    ).toBe(
      '1 step without a number is not drawn; the running total leaves it out',
    );

    const option = waterfallOption(
      data as Extract<ChartData, { type: 'waterfall' }>,
      {
        spec: chart,
        label,
        column: () => undefined,
        animate: false,
        pickable: false,
        words,
      },
      theme,
    ) as Loose;
    // No datum, so no sliver and no label: its name stays on the axis.
    expect(option.series[0].data[1]).toBe('-');
    expect(option.series[1].data[1].value).toBe('-');
    expect(option.tooltip.formatter({ dataIndex: 1 })).toBe('');
    expect(option.tooltip.formatter({ dataIndex: 3 })).toContain(
      'Of the steps with a number only',
    );
    // A measured step past it: its running total is of the steps measured.
    expect(option.tooltip.formatter({ dataIndex: 2 })).toContain(
      'Of the steps with a number only',
    );
    // The group is still shown, on the axis: "of the groups shown" would be
    // false of a total that left it out.
    expect(option.tooltip.formatter({ dataIndex: 3 })).not.toContain(
      'The total is of the groups shown',
    );
    expect(option.tooltip.formatter({ dataIndex: 0 })).not.toContain(
      'Of the steps with a number only',
    );
  });

  it('says both bases over rows cut short past a step with no number', async () => {
    const { chart: frame, reading } = await drawn(
      shaped(config, ROWS),
      chart,
      true,
    );
    expect(reading[reading.length - 1]).toEqual([
      'Total',
      '',
      '8 · Of the steps with a number only',
    ]);
    expect(
      frame.querySelector('[data-slot="waterfall-total-basis"]')?.textContent,
    ).toBe('The total is of the groups shown');
  });

  it('closes on the whole the totals row measured, which needs no basis', async () => {
    const data = shaped(
      { ...config, table: { columns: [], totals: true } },
      ROWS,
      { a: 10 },
    );
    const { chart: frame, reading } = await drawn(data, chart, true);
    expect(reading[reading.length - 1]).toEqual(['Total', '', '10']);
    // The whole is of every group, cut short or not.
    expect(
      frame.querySelector('[data-slot="waterfall-total-basis"]'),
    ).toBeNull();
  });

  it('closes on the shown steps sum with truncation note when every shown step is measured, even with a totals row (#7951)', async () => {
    const data = shaped(
      { ...config, table: { columns: [], totals: true } },
      [
        { wh: 'north', a: 3 },
        { wh: 'south', a: 5 },
      ],
      { a: 100 },
    );
    const { chart: frame, reading } = await drawn(data, chart, true);
    expect(reading[reading.length - 1]).toEqual(['Total', '', '8']);
    expect(
      frame.querySelector('[data-slot="waterfall-total-basis"]')?.textContent,
    ).toBe('The total is of the groups shown');
  });

  it('closes on no number when nothing measured any step or the whole', async () => {
    const data = shaped(config, [
      { wh: 'north', a: null },
      { wh: 'south', a: null },
    ]);
    const { chart: frame, reading } = await drawn(data, chart);
    expect(reading).toEqual([
      ['north', '—', '—'],
      ['south', '—', '—'],
      ['Total', '', '—'],
    ]);
    expect(frame.getAttribute('data-marks')).toBe('0');
    expect(
      frame.querySelector('[data-slot="waterfall-notes"]')?.textContent,
    ).toBe(
      '2 steps without a number are not drawn; the running total leaves them out',
    );
  });
});
