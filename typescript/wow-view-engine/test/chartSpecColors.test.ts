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

import { describe, expect, it } from 'vitest';
import type {
  BoxplotData,
  CalendarData,
  FunnelData,
  GaugeData,
  HeatmapData,
  HierarchyData,
  MapData,
  SankeyData,
  ScatterData,
  TreemapData,
} from '../src/analysis/index.js';
import type { ChartSpec } from '../src/model/index.js';
import { boxplotOption } from '../src/ui/charts/boxplotOption.js';
import { funnelOption } from '../src/ui/charts/funnelOption.js';
import { gaugeOption } from '../src/ui/charts/gaugeOption.js';
import { heatmapOption } from '../src/ui/charts/heatmapOption.js';
import {
  sankeyOption,
  sunburstOption,
  treeOption,
} from '../src/ui/charts/hierarchyOption.js';
import { mapOption } from '../src/ui/charts/mapOption.js';
import { scatterOption } from '../src/ui/charts/scatterOption.js';
import { sparklineOption } from '../src/ui/charts/sparklineOption.js';
import { sunburstFit } from '../src/ui/charts/sunburstFit.js';
import { CHART_FALLBACK, type ChartTheme } from '../src/ui/charts/theme.js';
import { calendarOption } from '../src/ui/charts/timeOption.js';
import { levelColors, treemapOption } from '../src/ui/charts/treemapOption.js';

// eslint-disable-next-line @typescript-eslint/no-explicit-any
type Loose = Record<string, any>;

const TOKENS: Record<string, string> = {
  'var(--chart-1)': 'rgb(38, 117, 211)',
  'var(--chart-2)': 'rgb(235, 104, 52)',
  'var(--chart-3)': 'rgb(27, 175, 122)',
  'var(--chart-4)': 'rgb(237, 161, 0)',
  'var(--chart-5)': 'rgb(232, 123, 164)',
  'var(--chart-6)': 'rgb(0, 131, 0)',
  'var(--chart-7)': 'rgb(74, 58, 167)',
  'var(--chart-8)': 'rgb(227, 73, 72)',
  'var(--success)': 'rgb(20, 108, 53)',
  'var(--warning)': 'rgb(146, 64, 14)',
  'var(--destructive)': 'rgb(185, 28, 28)',
  'var(--info)': 'rgb(3, 105, 161)',
};

const theme: ChartTheme = {
  ...CHART_FALLBACK,
  palette: Object.values(TOKENS).slice(0, 8),
  foreground: 'rgb(15, 23, 42)',
  muted: 'rgb(100, 116, 139)',
  axis: { color: 'rgb(100, 116, 139)' },
  grid: { ...CHART_FALLBACK.grid, color: 'rgb(226, 232, 240)' },
  ground: 'rgb(255, 255, 255)',
  key: 'test',
  resolve: token => TOKENS[token] ?? token,
};

const label = (_alias: string | undefined, value: unknown) => String(value);
const column = (alias: string | undefined) => alias ?? '';

describe('ChartSpec.colors across all chart families (#9508)', () => {
  it('honours spec.colors on gauge and sparkline, falling back to --chart-1', () => {
    const gaugeData: GaugeData = {
      type: 'gauge',
      value: 0.92,
      min: 0,
      max: 1,
      target: 0.95,
    };
    const pinnedGauge = gaugeOption(
      gaugeData,
      {
        spec: {
          type: 'gauge',
          gauge: { metric: 'successRate' },
          colors: { successRate: 'var(--success)' },
        },
        label,
        animate: false,
      },
      theme,
    ) as Loose;
    expect(pinnedGauge.series[0].progress.itemStyle.color).toBe(
      TOKENS['var(--success)'],
    );

    const defaultGauge = gaugeOption(
      gaugeData,
      {
        spec: { type: 'gauge', gauge: { metric: 'successRate' } },
        label,
        animate: false,
      },
      theme,
    ) as Loose;
    expect(defaultGauge.series[0].progress.itemStyle.color).toBe(
      TOKENS['var(--chart-1)'],
    );

    const spark = sparklineOption(
      [
        { x: '2026-12-01', value: 10 },
        { x: '2026-12-02', value: 18 },
      ],
      {
        spec: {
          type: 'metric',
          metric: { metric: 'failureRate' },
          colors: { failureRate: 'var(--destructive)' },
        },
        label,
        x: 'day',
        metric: 'failureRate',
        name: '趋势',
        animate: false,
      },
      theme,
    ) as Loose;
    expect(spark.series[0].lineStyle.color).toBe(TOKENS['var(--destructive)']);
    expect(spark.series[0].areaStyle.color).toBe(TOKENS['var(--destructive)']);
  });

  it('honours spec.colors on heatmap, calendar, and map continuous scales', () => {
    const heatmapData: HeatmapData = {
      type: 'heatmap',
      xs: ['Mon', 'Tue'],
      ys: ['Jan'],
      cells: [[2, 8]],
    };
    const heatmap = heatmapOption(
      heatmapData,
      {
        spec: {
          type: 'heatmap',
          heatmap: { x: 'day', y: 'month', value: 'risk' },
          colors: { risk: 'var(--chart-2)' },
        },
        label,
        column,
        animate: false,
        pickable: false,
      },
      theme,
    ) as Loose;
    expect(heatmap.visualMap.inRange.color[1]).toBe(TOKENS['var(--chart-2)']);

    const calendarData: CalendarData = {
      type: 'calendar',
      years: [2026],
      days: [
        { at: '2026-12-01', date: '2026-12-01', value: 3 },
        { at: '2026-12-02', date: '2026-12-02', value: 9 },
      ],
      low: 3,
      high: 9,
    };
    const cal = calendarOption(
      calendarData,
      {
        spec: {
          type: 'calendar',
          calendar: { date: 'day', value: 'orders' },
          colors: { orders: 'var(--chart-3)' },
        },
        label,
        column,
        animate: false,
        pickable: false,
        other: 'Other',
      },
      theme,
    ) as Loose;
    expect(cal.visualMap.inRange.color[1]).toBe(TOKENS['var(--chart-3)']);

    const mapData: MapData = {
      type: 'map',
      regions: [
        { group: '上海', value: 10 },
        { group: '北京', value: 30 },
      ],
      low: 10,
      high: 30,
      omitted: 0,
    };
    const geo = mapOption(
      mapData,
      'china',
      {
        spec: {
          type: 'map',
          map: { region: 'province', value: 'gmv' },
          colors: { gmv: 'var(--chart-7)' },
        },
        label,
        column,
        animate: false,
        pickable: false,
      },
      theme,
    ) as Loose;
    expect(geo.visualMap.inRange.color[1]).toBe(TOKENS['var(--chart-7)']);
  });

  it('honours spec.colors per group and per metric on boxplot and scatter', () => {
    const boxplotData: BoxplotData = {
      type: 'boxplot',
      boxes: [
        { group: 'OVERDUE', low: 10, q1: 30, median: 50, q3: 90, high: 150 },
        { group: 'ON_TIME', low: 2, q1: 10, median: 20, q3: 35, high: 60 },
      ],
      approximate: true,
      omitted: 0,
    };
    const box = boxplotOption(
      boxplotData,
      {
        spec: {
          type: 'boxplot',
          boxplot: {
            category: 'status',
            low: 'minDays',
            q1: 'p25',
            median: 'p50',
            q3: 'p75',
            high: 'maxDays',
          },
          colors: {
            p50: 'var(--chart-7)',
            OVERDUE: 'var(--destructive)',
          },
        },
        label,
        column,
        animate: false,
        pickable: false,
      },
      theme,
    ) as Loose;
    expect(box.series[0].itemStyle.borderColor).toBe(TOKENS['var(--chart-7)']);
    expect(box.series[0].data[0].itemStyle.borderColor).toBe(
      TOKENS['var(--destructive)'],
    );
    expect(box.series[0].data[1].itemStyle).toBeUndefined();
    expect(box.tooltip.formatter({ dataIndex: 0 })).toContain(
      TOKENS['var(--destructive)'],
    );

    const scatterData: ScatterData = {
      type: 'scatter',
      points: [
        { category: 'VIP', x: 10, y: 80 },
        { category: 'STD', x: 5, y: 20 },
      ],
    };
    const scatter = scatterOption(
      scatterData,
      {
        spec: {
          type: 'scatter',
          scatter: { category: 'tier', x: 'orders', y: 'revenue' },
          colors: {
            revenue: 'var(--chart-3)',
            VIP: 'var(--chart-2)',
          },
        },
        label,
        column,
        fallback: { x: 'X', y: 'Y' },
        animate: false,
        pickable: false,
      },
      theme,
    ) as Loose;
    expect(scatter.series[0].itemStyle.color).toBe(TOKENS['var(--chart-3)']);
    expect(scatter.series[0].data[0].itemStyle.color).toBe(
      TOKENS['var(--chart-2)'],
    );
    expect(scatter.series[0].data[1].itemStyle).toBeUndefined();
  });

  it('honours spec.colors per stage on funnel and keeps inner text contrast', () => {
    const data: FunnelData = {
      type: 'funnel',
      stages: [
        { label: '应收', value: 100, share: 1 },
        {
          label: '开票',
          value: 80,
          share: 0.8,
          conversion: 0.8,
          drop: 20,
        },
        {
          label: '回款',
          value: 60,
          share: 0.6,
          conversion: 0.75,
          drop: 20,
        },
      ],
    };
    const spec: ChartSpec = {
      type: 'funnel',
      funnel: {
        stages: {
          from: 'metrics',
          items: [
            { metric: 'receivable', label: '应收' },
            { metric: 'invoiced', label: '开票' },
            { metric: 'paid', label: '回款' },
          ],
        },
      },
      colors: {
        receivable: 'var(--chart-1)',
        invoiced: 'var(--chart-4)',
        paid: 'var(--chart-3)',
      },
    };
    const option = funnelOption(
      data,
      {
        spec,
        label,
        column,
        animate: false,
        words: {
          value: '值',
          fromPrevious: '较上一步',
          fromFirst: '较首步',
          drop: '流失',
          largest: '最大流失',
        },
      },
      theme,
    ) as Loose;
    expect(option.series[0].data[0].itemStyle).toBeUndefined();
    expect(option.series[0].data[1].itemStyle.color).toBe(
      TOKENS['var(--chart-4)'],
    );
    expect(option.series[0].data[2].itemStyle.color).toBe(
      TOKENS['var(--chart-3)'],
    );
    expect(option.tooltip.formatter({ dataIndex: 2 })).toContain(
      TOKENS['var(--chart-3)'],
    );
    // Bright amber (--chart-4) needs dark ink inside the stage, while blue uses light ink.
    const in0 = option.graphic.elements.find(
      (el: Loose) => el.id === 'stage-in-0',
    );
    const in1 = option.graphic.elements.find(
      (el: Loose) => el.id === 'stage-in-1',
    );
    expect(in0.style.fill).toBe(theme.ink.light);
    expect(in1.style.fill).toBe(theme.ink.dark);
  });

  it('cycles palette hues in tinted waves past 8 tiles and honours spec.colors on treemap', () => {
    const colours = levelColors(theme, 20);
    expect(new Set(colours).size).toBe(20);
    // First 8 tiles get all 8 palette hues.
    expect(colours.slice(0, 8)).toEqual(theme.palette);
    // Wave 2 (indices 8..15) tints each corresponding hue toward ground rather than collapsing to monochrome blue.
    expect(colours[8]).not.toBe(colours[0]);
    expect(colours[9]).not.toBe(colours[8]);
    expect(colours[19]).not.toBe(theme.ground);

    const treemapData: TreemapData = {
      type: 'treemap',
      tiles: [
        { group: 'ABB', value: 100 },
        { group: 'SIEMENS', value: 80 },
      ],
      nested: false,
      omitted: 0,
    };
    const tm = treemapOption(
      treemapData,
      {
        spec: {
          type: 'treemap',
          treemap: { category: 'brand', value: 'count' },
          colors: { ABB: 'var(--chart-3)' },
        },
        label,
        column,
        animate: false,
        pickable: false,
      },
      theme,
    ) as Loose;
    expect(tm.series[0].data[0].itemStyle.color).toBe(TOKENS['var(--chart-3)']);
    expect(tm.series[0].data[1].itemStyle.color).toBe(TOKENS['var(--chart-2)']);
  });

  it('honours spec.colors on sunburst, tree, and sankey top-level nodes', () => {
    const hierarchyData: HierarchyData = {
      type: 'sunburst',
      depth: 2,
      omitted: 0,
      nodes: [
        {
          group: 'EMAIL',
          value: 70,
          path: { channel: 'EMAIL' },
          children: [
            {
              group: 'SENT',
              value: 50,
              path: { channel: 'EMAIL', status: 'SENT' },
            },
            {
              group: 'FAILED',
              value: 20,
              path: { channel: 'EMAIL', status: 'FAILED' },
            },
          ],
        },
        {
          group: 'SMS',
          value: 30,
          path: { channel: 'SMS' },
          children: [
            {
              group: 'SENT',
              value: 30,
              path: { channel: 'SMS', status: 'SENT' },
            },
          ],
        },
      ],
    };
    const sb = sunburstOption(
      hierarchyData,
      {
        spec: {
          type: 'sunburst',
          sunburst: { levels: ['channel', 'status'], value: 'count' },
          colors: { EMAIL: 'var(--chart-7)', SMS: 'var(--chart-3)' },
        },
        label,
        column,
        animate: false,
        pickable: false,
      },
      theme,
    ) as Loose;
    expect(sb.series[0].data[0].itemStyle.color).toBe(TOKENS['var(--chart-7)']);
    expect(sb.series[0].data[1].itemStyle.color).toBe(TOKENS['var(--chart-3)']);

    const tr = treeOption(
      { ...hierarchyData, type: 'tree' },
      {
        spec: {
          type: 'tree',
          tree: { levels: ['channel', 'status'], value: 'count' },
          colors: { EMAIL: 'var(--chart-7)' },
        },
        label,
        column,
        animate: false,
        pickable: false,
      },
      theme,
    ) as Loose;
    expect(tr.series[0].data[0].children[0].itemStyle.color).toBe(
      TOKENS['var(--chart-7)'],
    );

    const sankeyData: SankeyData = {
      type: 'sankey',
      omitted: 0,
      nodes: [
        { level: 0, group: 'APP', value: 80 },
        { level: 1, group: 'WECHAT', value: 80 },
      ],
      links: [{ from: 0, to: 1, value: 80 }],
    };
    const sk = sankeyOption(
      sankeyData,
      {
        spec: {
          type: 'sankey',
          sankey: { levels: ['channel', 'pay'], value: 'amount' },
          colors: { APP: 'var(--chart-3)' },
        },
        label,
        column,
        animate: false,
        pickable: false,
      },
      theme,
    ) as Loose;
    expect(sk.series[0].data[0].itemStyle.color).toBe(TOKENS['var(--chart-3)']);
    expect(sk.series[0].links[0].lineStyle.color).toBe(
      TOKENS['var(--chart-3)'],
    );
  });

  it('rotates dominant sunburst arcs tangentially and constrains ring label widths in sunburstFit', () => {
    const dominant: HierarchyData = {
      type: 'sunburst',
      depth: 2,
      omitted: 0,
      nodes: [
        {
          group: '买道传感科技（上海）有限公司',
          value: 100,
          path: { entity: '买道传感科技（上海）有限公司' },
          children: [
            {
              group: '三流已平',
              value: 80,
              path: {
                entity: '买道传感科技（上海）有限公司',
                status: '三流已平',
              },
            },
            {
              group: '待回款',
              value: 20,
              path: {
                entity: '买道传感科技（上海）有限公司',
                status: '待回款',
              },
            },
          ],
        },
      ],
    };
    const option = sunburstOption(
      dominant,
      {
        spec: {
          type: 'sunburst',
          sunburst: { levels: ['entity', 'status'], value: 'amount' },
        },
        label,
        column,
        animate: false,
        pickable: false,
      },
      theme,
    ) as Loose;
    // Inner dominant arc (100% share) and dominant child (80% share) rotate tangentially;
    // narrow child (20% <= 25%) stays radial.
    expect(option.series[0].data[0].label.rotate).toBe('tangential');
    expect(option.series[0].data[0].children[0].label.rotate).toBe(
      'tangential',
    );
    expect(option.series[0].data[0].children[1].label.rotate).toBeUndefined();

    const fit = sunburstFit(dominant)(520, 300) as Loose;
    const radialWidth = fit.series[0].label.width;
    // R = 150, span = 120, band = 60 => radialWidth = 52
    expect(radialWidth).toBe(52);
    // Level 1 (all-tangential inner ring) gets a chord-bounded width wider than radialWidth yet strictly inside the ring.
    expect(fit.series[0].levels[1].label.width).toBeGreaterThan(radialWidth);
    expect(fit.series[0].levels[1].label.overflow).toBe('truncate');
    // Level 2 (mixed tangential + radial outer ring) caps width at radialWidth so narrow slices cannot bleed.
    expect(fit.series[0].levels[2].label.width).toBe(radialWidth);
    expect(sunburstFit(dominant)(0, 300)).toBeUndefined();
  });
});
