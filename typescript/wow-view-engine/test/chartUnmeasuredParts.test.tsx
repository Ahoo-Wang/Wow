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
 * A group nothing measured under a parent (#7970): the treemap, sunburst,
 * tree and sankey leave its row out, as they leave out a row not above
 * zero, but count the two causes apart and say each; a parent, node or band
 * whose number leaves it out is marked `partial` and says its basis where
 * the number is read; and the shares of the parts drawn say so whenever a
 * group was left out — as a pie's do, with or without its legend.
 */

import { AggregationGroupType } from '@ahoo-wang/wow-client/dsl';
import { cleanup, render, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import type {
  AnalysisGroup,
  AnalysisViewConfig,
  ChartData,
  ChartSpec,
  HierarchyData,
  RecordData,
  SankeyData,
  TreemapData,
} from '../src/index.js';
import { shapeChart } from '../src/analysis/chart.js';
import { AnalysisChart, ViewSurface } from '../src/ui/index.js';
import {
  sankeyOption,
  sunburstOption,
  treeOption,
} from '../src/ui/charts/hierarchyOption.js';
import { CHART_FALLBACK, type ChartTheme } from '../src/ui/charts/theme.js';
import { analysisConfig } from './fixtures.js';

afterEach(cleanup);

const terms = (alias: string): AnalysisGroup => ({
  type: AggregationGroupType.TERMS,
  field: alias,
  alias,
});

const shape = (
  aliases: string[],
  chart: AnalysisViewConfig['chart'],
  rows: RecordData[],
) =>
  shapeChart(
    analysisConfig({ groups: aliases.map(terms), sort: [], chart }),
    rows,
    undefined,
    { timeZone: 'UTC' },
  );

/** East's north had no number; west's south a sum below zero. */
const ROWS: RecordData[] = [
  { region: 'east', wh: 'north', v: null },
  { region: 'east', wh: 'south', v: 5 },
  { region: 'west', wh: 'north', v: 3 },
  { region: 'west', wh: 'south', v: -1 },
];

describe('a parent over a group nothing measured', () => {
  it('is a treemap block marked partial, the two causes counted apart', () => {
    const data = shape(
      ['region', 'wh'],
      {
        type: 'treemap',
        treemap: { parent: 'region', category: 'wh', value: 'v' },
      },
      ROWS,
    ) as TreemapData;
    expect(
      data.tiles.map(tile => [tile.group, tile.value, tile.partial]),
    ).toEqual([
      ['east', 5, true],
      ['west', 3, undefined],
    ]);
    expect([data.omitted, data.unmeasured]).toEqual([2, 1]);
  });

  it('is a sunburst parent marked partial, its part drawn not', () => {
    const data = shape(
      ['region', 'wh'],
      { type: 'sunburst', sunburst: { levels: ['region', 'wh'], value: 'v' } },
      ROWS,
    ) as HierarchyData;
    const east = data.nodes.find(node => node.group === 'east');
    expect([east?.value, east?.partial]).toEqual([5, true]);
    expect(east?.children?.map(node => node.partial)).toEqual([undefined]);
    expect(data.nodes.find(node => node.group === 'west')?.partial).toBe(
      undefined,
    );
    expect([data.omitted, data.unmeasured]).toEqual([2, 1]);
  });

  it('is a sankey node and band marked partial wherever the row would have flowed', () => {
    const data = shape(
      ['channel', 'pay', 'shop'],
      {
        type: 'sankey',
        sankey: { levels: ['channel', 'pay', 'shop'], value: 'v' },
      },
      [
        { channel: 'app', pay: 'card', shop: 'x', v: null },
        { channel: 'app', pay: 'card', shop: 'y', v: 5 },
        { channel: 'web', pay: 'cash', shop: 'x', v: 2 },
      ],
    ) as SankeyData;
    const node = (group: string) =>
      data.nodes.find(one => one.group === group)?.partial;
    expect(['app', 'card', 'x', 'y', 'web', 'cash'].map(node)).toEqual([
      true,
      true,
      true,
      undefined,
      undefined,
      undefined,
    ]);
    const band = (from: string, to: string) =>
      data.links.find(
        link =>
          data.nodes[link.from]?.group === from &&
          data.nodes[link.to]?.group === to,
      )?.partial;
    expect([
      band('app', 'card'),
      band('card', 'y'),
      band('web', 'cash'),
    ]).toEqual([true, undefined, undefined]);
    expect([data.omitted, data.unmeasured]).toEqual([1, 1]);
  });

  it('counts nothing apart where every row was measured', () => {
    const data = shape(
      ['region', 'wh'],
      {
        type: 'treemap',
        treemap: { parent: 'region', category: 'wh', value: 'v' },
      },
      ROWS.filter(row => row.v !== null),
    ) as TreemapData;
    expect(data.unmeasured).toBeUndefined();
    expect(data.tiles.some(tile => tile.partial)).toBe(false);
  });
});

const theme: ChartTheme = {
  ...CHART_FALLBACK,
  palette: ['p1', 'p2'],
  key: 'test',
  resolve: () => 'c',
};
const words = {
  label: (_alias: string | undefined, value: unknown) => String(value),
  column: (alias: string | undefined) => alias,
  animate: false,
  pickable: false,
  basis: 'Of the groups with a number only',
};
type Tip = (params: unknown) => string;
const tipOf = (option: Record<string, unknown>) =>
  (option.tooltip as { formatter: Tip }).formatter;

describe('a number that leaves out a group with none, in its tooltip', () => {
  it('says its basis under a sunburst parent, and nowhere else', () => {
    const data: HierarchyData = {
      type: 'sunburst',
      nodes: [
        {
          group: 'east',
          value: 5,
          path: { region: 'east' },
          partial: true,
          children: [
            { group: 'south', value: 5, path: { region: 'east', wh: 'south' } },
          ],
        },
      ],
      depth: 2,
      omitted: 1,
      unmeasured: 1,
    };
    const tip = tipOf(
      sunburstOption(
        data,
        {
          ...words,
          spec: {
            type: 'sunburst',
            sunburst: { levels: ['region', 'wh'], value: 'v' },
          },
        },
        theme,
      ),
    );
    expect(tip({ data: { id: 'h0' } })).toContain(words.basis);
    expect(tip({ data: { id: 'h1' } })).not.toContain(words.basis);
  });

  it('says its basis under a sankey node and band marked partial', () => {
    const data: SankeyData = {
      type: 'sankey',
      nodes: [
        { level: 0, group: 'app', value: 5, partial: true },
        { level: 1, group: 'card', value: 5, partial: true },
        { level: 0, group: 'web', value: 2 },
        { level: 1, group: 'cash', value: 2 },
      ],
      links: [
        { from: 0, to: 1, value: 5, partial: true },
        { from: 2, to: 3, value: 2 },
      ],
      omitted: 1,
      unmeasured: 1,
    };
    const tip = tipOf(
      sankeyOption(
        data,
        {
          ...words,
          spec: {
            type: 'sankey',
            sankey: { levels: ['channel', 'pay'], value: 'v' },
          },
        },
        theme,
      ),
    );
    expect(tip({ dataType: 'edge', dataIndex: 0 })).toContain(words.basis);
    expect(tip({ dataType: 'node', dataIndex: 0 })).toContain(words.basis);
    expect(tip({ dataType: 'edge', dataIndex: 1 })).not.toContain(words.basis);
    expect(tip({ dataType: 'node', dataIndex: 2 })).not.toContain(words.basis);
  });
});

type Label = (params: unknown) => string;
const labelOf = (option: Record<string, unknown>) =>
  (option.series as { label: { formatter: Label } }[])[0]!.label.formatter;

describe('a number that leaves out a group with none, on the plot', () => {
  it('is marked on a tree’s parent, and nowhere else', () => {
    const data: HierarchyData = {
      type: 'tree',
      nodes: [
        {
          group: 'east',
          value: 5,
          path: { region: 'east' },
          partial: true,
          children: [
            { group: 'south', value: 5, path: { region: 'east', wh: 'south' } },
          ],
        },
      ],
      depth: 2,
      omitted: 1,
      unmeasured: 1,
    };
    const name = labelOf(
      treeOption(
        data,
        {
          ...words,
          spec: {
            type: 'tree',
            tree: { levels: ['region', 'wh'], value: 'v' },
          },
        },
        theme,
      ),
    );
    expect(name({ data: { id: 'h0' } })).toBe('east  5 *');
    expect(name({ data: { id: 'h1' } })).toBe('south  5');
  });

  it('is marked on a sankey node marked partial', () => {
    const data: SankeyData = {
      type: 'sankey',
      nodes: [
        { level: 0, group: 'app', value: 5, partial: true },
        { level: 1, group: 'card', value: 5 },
      ],
      links: [{ from: 0, to: 1, value: 5 }],
      omitted: 1,
      unmeasured: 1,
    };
    const name = labelOf(
      sankeyOption(
        data,
        {
          ...words,
          spec: {
            type: 'sankey',
            sankey: { levels: ['channel', 'pay'], value: 'v' },
          },
        },
        theme,
      ),
    );
    expect([name({ dataIndex: 0 }), name({ dataIndex: 1 })]).toEqual([
      'app  5 *',
      'card  5',
    ]);
  });
});

function draw(data: ChartData, spec: ChartSpec, cutShort = false) {
  return render(
    <ViewSurface>
      <AnalysisChart data={data} spec={spec} cutShort={cutShort} />
    </ViewSurface>,
  );
}

const noted = (container: HTMLElement, slot: string) =>
  waitFor(() => {
    const notes = container.querySelector(`[data-slot="${slot}"]`);
    expect(notes).not.toBeNull();
    return [...notes!.children].map(note => note.textContent);
  });

describe('what the drawing says over parts it left out', () => {
  it('says a treemap’s shares are of the tiles drawn, and each cause apart', async () => {
    const { container } = draw(
      {
        type: 'treemap',
        tiles: [{ group: 'south', value: 5 }],
        nested: false,
        omitted: 2,
        unmeasured: 1,
      },
      { type: 'treemap', treemap: { category: 'wh', value: 'v' } },
    );
    expect(await noted(container, 'treemap-notes')).toEqual([
      'Shares of the groups shown',
      '1 group without a number is not drawn',
      '1 group not above zero is not drawn',
    ]);
  });

  it('says a sunburst’s, and only the cause there is', async () => {
    const { container } = draw(
      {
        type: 'sunburst',
        nodes: [
          { group: 'east', value: 5, path: { region: 'east' }, partial: true },
        ],
        depth: 1,
        omitted: 2,
        unmeasured: 2,
      },
      { type: 'sunburst', sunburst: { levels: ['region'], value: 'v' } },
    );
    const notes = await waitFor(() => {
      const found = container.querySelector('[data-chart="sunburst"]');
      expect(found).not.toBeNull();
      return found!.textContent ?? '';
    });
    expect(notes).toContain('Shares of the groups shown');
    expect(notes).toContain('2 groups without a number are not drawn');
    expect(notes).not.toContain('not above zero');
    // Its arcs write names, not numbers: nothing is marked.
    expect(notes).not.toContain('marked');
  });

  it('reads a sankey band that leaves out a group with no number with its basis', async () => {
    const { container } = draw(
      {
        type: 'sankey',
        nodes: [
          { level: 0, group: 'app', value: 5, partial: true },
          { level: 1, group: 'card', value: 5, partial: true },
        ],
        links: [{ from: 0, to: 1, value: 5, partial: true }],
        omitted: 1,
        unmeasured: 1,
      },
      { type: 'sankey', sankey: { levels: ['channel', 'pay'], value: 'v' } },
    );
    const rows = await waitFor(() => {
      const found = [
        ...container.querySelectorAll('[data-slot="chart-reading"] tbody tr'),
      ];
      expect(found).toHaveLength(1);
      return found.map(row => [...row.children].map(cell => cell.textContent));
    });
    expect(rows[0]?.[2]).toBe('5 · Of the groups with a number only');
    expect(await noted(container, 'sankey-notes')).toEqual([
      '1 group without a number is not drawn',
      '* A marked number is of the groups with a number only',
    ]);
  });

  it('says a pie’s share basis with no legend to say it in', async () => {
    const data: ChartData = {
      type: 'pie',
      slices: [{ category: 'south', value: 20 }],
      omitted: 1,
    };
    const spec: ChartSpec = {
      type: 'pie',
      pie: { category: 'wh', value: 'v' },
      legend: 'none',
    };
    expect(await noted(draw(data, spec).container, 'pie-notes')).toEqual([
      'Shares of the groups shown',
      '1 group without a number is not drawn',
    ]);
    cleanup();
    // Cut short, every group measured: the basis alone.
    expect(
      await noted(
        draw({ type: 'pie', slices: data.slices }, spec, true).container,
        'pie-notes',
      ),
    ).toEqual(['Shares of the groups shown']);
  });
});
