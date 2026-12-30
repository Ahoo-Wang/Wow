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
 * Groups over a field holding a list (BI-01): an order with two tags is in
 * two of them, so no chart that adds its groups up is offered, kept or asked
 * for over them, by any tool.
 */

import {
  AggregationFunction,
  AggregationGroupType,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisGroup,
  type AnalysisViewConfig,
  type AnalysisViewRuntime,
  type ChartSpec,
  type DataViewDefinition,
} from '@ahoo-wang/wow-view-engine';
import { describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { overlappingGroupsIn } from '../../src/view/overlappingGroups.js';
import {
  analysisConfig,
  ordersDefinition,
  testEnvironment,
  testSource,
} from '../fixtures.js';

const terms = (field: string, alias = field): AnalysisGroup => ({
  type: AggregationGroupType.TERMS,
  field,
  alias,
});
const SHOP = terms('shop');
const STATUS = terms('status');
const TAGS = terms('tags');

/** Orders holding tags, and lines holding labels of their own. */
function definition(): DataViewDefinition {
  const groups = [AggregationGroupType.TERMS];
  const functions = [AggregationFunction.SUM];
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      { name: 'shop', label: 'Shop', kind: 'string' },
      { name: 'status', label: 'Status', kind: 'string' },
      { name: 'tags', label: 'Tags', kind: 'string', list: true },
      { name: 'amount', label: 'Amount', kind: 'number' },
      {
        name: 'lines',
        label: 'Lines',
        kind: 'elementMatch',
        list: true,
        elements: [
          { name: 'sku', label: 'SKU', kind: 'string' },
          { name: 'labels', label: 'Labels', kind: 'string', list: true },
        ],
      },
    ],
    analysis: {
      count: true,
      rootGroups: true,
      fields: [
        { field: 'shop', groups, functions: [] },
        { field: 'status', groups, functions: [] },
        { field: 'tags', groups, functions: [] },
        { field: 'amount', groups: [], functions },
      ],
      elements: [
        {
          path: 'lines',
          aggregations: [
            { field: 'sku', groups, functions: [] },
            { field: 'labels', groups, functions: [] },
          ],
        },
      ],
    },
    views: [],
  });
}

const PIE = (category: string): ChartSpec => ({
  type: 'pie',
  pie: { category, value: 'orders' },
});

/** An open analysis answered with `rows`, and the tools over it. */
async function opened(
  over: Partial<AnalysisViewConfig>,
  rows: readonly Record<string, unknown>[],
) {
  const source = testSource({
    aggregate: vi.fn(() => Promise.resolve({ rows: [...rows] })),
  });
  const engine = new ViewEngine({
    environment: testEnvironment().environment,
    resources: [{ definition: definition(), source }],
    store: new MemoryViewStore(),
  });
  const runtime = engine.create('orders', {
    title: 'Orders',
    audience: 'personal',
    config: analysisConfig({ layout: 'chart', ...over }),
  }) as AnalysisViewRuntime;
  await expect.poll(() => runtime.getSnapshot().query.status).toBe('success');
  const follow = vi.fn();
  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind: 'analysis',
    targetId: 'an',
    surfaceRole: 'workbench',
    engine,
    runtime,
    explore: { canBack: false, canReturnToDashboard: false, follow },
  });
  const tools = createViewEngineTools({ registry, profile: 'analyst' });
  const run = async (name: string, args: ToolJsonObject) =>
    (await tools
      .find(tool => tool.name === name)!
      .execute(args, {
        signal: new AbortController().signal,
      })) as ToolJsonObject;
  return { engine, runtime, source, follow, run };
}

describe('overlappingGroupsIn', () => {
  const over = (
    groups: readonly AnalysisGroup[],
    elements?: AnalysisViewConfig['elements'],
  ) => [
    ...overlappingGroupsIn(definition(), {
      groups: groups as AnalysisGroup[],
      elements,
    }),
  ];

  it('finds a list the record holds by its alias, and none that each record is in once', () => {
    expect(over([SHOP, terms('tags', 'by_tag')])).toEqual(['by_tag']);
    expect(over([SHOP, STATUS])).toEqual([]);
  });

  it('under an expansion, finds the element’s own list and the record’s, not the element', () => {
    const lines = [{ path: 'lines' }];
    expect(
      over([terms('lines.sku'), terms('lines.labels'), TAGS, SHOP], lines),
    ).toEqual(['lines.labels', 'tags']);
  });

  it('finds none in what is no group, nor without an analysis', () => {
    const odd = [null, 'tags', {}, { alias: 'gone', field: 'gone' }];
    expect(over(odd as unknown as AnalysisGroup[])).toEqual([]);
    expect(over('tags' as unknown as AnalysisGroup[])).toEqual([]);
    expect(
      overlappingGroupsIn(
        { ...definition(), analysis: undefined },
        { groups: [TAGS] },
      ).size,
    ).toBe(0);
  });
});

describe('view_inspect over groups that overlap', () => {
  type Fits = {
    recommended: string | null;
    currentFit: boolean;
    compatible: string[];
    incompatibleReasons: Record<string, string>;
  };
  const fitsOver = async (groups: AnalysisGroup[], chart: ChartSpec) => {
    const at = await opened({ groups, chart }, [
      { shop: 'a', tags: 'x', status: 'NEW', orders: 3 },
      { shop: 'b', tags: 'y', status: 'PAID', orders: 2 },
    ]);
    const { fitCharts } = await at.run('view_inspect', { include: ['schema'] });
    at.engine.dispose();
    return fitCharts as unknown as Fits;
  };

  it('offers no chart that is a whole of them, and says why', async () => {
    const fits = await fitsOver([TAGS], PIE('tags'));
    expect(fits.recommended).toBe('bar');
    expect(fits.currentFit).toBe(false);
    expect(fits.compatible).toContain('bar');
    for (const whole of ['pie', 'treemap', 'waterfall']) {
      expect(fits.compatible).not.toContain(whole);
      expect(fits.incompatibleReasons[whole]).toBe(
        'chart.fit.overlapping-groups',
      );
    }
  });

  it('nor one of two dimensions where either overlaps', async () => {
    const chart: ChartSpec = {
      type: 'bar',
      cartesian: { x: 'shop', splitBy: 'tags', series: [{ metric: 'orders' }] },
    };
    const fits = await fitsOver([SHOP, TAGS], chart);
    expect(fits.compatible).toContain('bar');
    for (const whole of ['sunburst', 'tree', 'sankey']) {
      expect(fits.compatible).not.toContain(whole);
      expect(fits.incompatibleReasons[whole]).toBe(
        'chart.fit.overlapping-groups',
      );
    }
  });

  it('offers them over groups each record is in once', async () => {
    const fits = await fitsOver([STATUS], PIE('status'));
    expect(fits.currentFit).toBe(true);
    expect(fits.compatible).toEqual(
      expect.arrayContaining(['pie', 'treemap', 'waterfall']),
    );
  });
});

describe('view_explore split_by from a pie', () => {
  it.each([
    ['tags', 'bar'],
    ['status', 'pie'],
  ])('by %s draws a %s', async (splitField, drawn) => {
    const { engine, follow, run } = await opened(
      { groups: [SHOP], chart: PIE('shop') },
      [{ shop: 'a', orders: 3 }],
    );
    expect(
      await run('view_explore', {
        action: 'split_by',
        row: { shop: 'a' },
        splitField,
      }),
    ).toMatchObject({ ok: true, splitField });
    const [patched] = follow.mock.lastCall as [AnalysisViewConfig];
    expect(patched.groups).toEqual([
      expect.objectContaining({ field: splitField }),
    ]);
    expect(patched.chart.type).toBe(drawn);
    engine.dispose();
  });
});

describe('view_query over groups that overlap', () => {
  it('advertises no chart that is a whole of them where it refuses the query', async () => {
    const { engine, run } = await opened(
      { groups: [SHOP], chart: PIE('shop') },
      [{ shop: 'a', orders: 3 }],
    );
    const refused = await run('view_query', {
      analysis: { groups: [TAGS as unknown as ToolJsonObject], limit: 0 },
    });
    expect(refused).toMatchObject({ ok: false, code: 'validation_failed' });
    const { recommendedChart, compatibleCharts } = refused.hints as {
      recommendedChart: string | null;
      compatibleCharts: string[];
    };
    expect(recommendedChart).toBe('bar');
    expect(compatibleCharts).toContain('bar');
    for (const whole of ['pie', 'treemap', 'waterfall'])
      expect(compatibleCharts).not.toContain(whole);
    engine.dispose();
  });

  it.each([
    // Folding needs each shop's whole, which is one query more; over tags
    // nothing folds, so the rows on hand are all the chart draws.
    ['status', 'asks again', true],
    ['tags', 'asks nothing more', false],
  ])(
    'a chart that splits by more %s than it has colours %s',
    async (split, _what, asks) => {
      const rows = Array.from({ length: 10 }, (_, at) => ({
        shop: 'a',
        [split]: `v${at}`,
        orders: at + 1,
      }));
      const { engine, runtime, source, run } = await opened(
        {
          groups: [SHOP, terms(split)],
          chart: {
            type: 'heatmap',
            heatmap: { x: 'shop', y: split, value: 'orders' },
          },
        },
        rows,
      );
      const asked = vi.mocked(source.aggregate).mock.calls.length;
      expect(
        await run('view_query', { analysis: { chart: { type: 'bar' } } }),
      ).toMatchObject({ ok: true, chartType: 'bar', rowCount: 10 });
      expect(runtime.getSnapshot().draft.chart.cartesian?.splitBy).toBe(split);
      expect(vi.mocked(source.aggregate).mock.calls.length > asked).toBe(asks);
      engine.dispose();
    },
  );
});
