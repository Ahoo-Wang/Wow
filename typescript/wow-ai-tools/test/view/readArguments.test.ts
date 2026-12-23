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
 * What `view_query` does not read, by a preset, on a record view and on an
 * analysis, is refused by its name before anything runs; what it reads, or
 * what asks nothing, is taken as before; and a column, a lane or a row the
 * view has not is named in the answer (#10461).
 */

import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewRuntime,
  type RecordViewRuntime,
  type ViewSource,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

const ROWS = [
  { id: 'o1', status: 'NEW', warehouse: 'CN', amount: 1 },
  { id: 'o2', status: 'PAID', warehouse: 'US', amount: 2 },
  { id: 'o3', status: 'PAID', warehouse: 'CN', amount: 3 },
];

type View = 'all' | 'count' | 'paid' | 'board' | 'cursor';

type Args = Record<string, unknown>;

async function viewQuery(
  view: View,
  args: Args | ((runtime: RecordViewRuntime) => Args),
) {
  const memory = memorySource(ROWS);
  const asked: unknown[] = [];
  const source: ViewSource = {
    ...memory,
    paged: (query, options) => {
      asked.push(query);
      return memory.paged!(query, options);
    },
    cursor: (query, options) => {
      asked.push(query);
      return memory.cursor!(query, options);
    },
    aggregate: (query, options) => {
      asked.push(query);
      return memory.aggregate!(query, options);
    },
  };
  const base = ordersDefinition();
  const engine = new ViewEngine({
    resources: [
      {
        definition: ordersDefinition({
          fields: base.fields.map(field =>
            field.name === 'status'
              ? {
                  ...field,
                  kind: 'enum',
                  options: ['NEW', 'PAID'].map(value => ({
                    value,
                    label: value,
                  })),
                }
              : field,
          ),
          record: {
            ...base.record!,
            layouts: ['table', 'card', 'kanban'],
            ...(view === 'cursor' ? { paging: 'cursor' } : {}),
          },
          views: [
            {
              id: 'all',
              title: 'All',
              config: recordConfig(view === 'cursor' ? { pageSize: 2 } : {}),
            },
            { id: 'count', title: 'Count', config: analysisConfig() },
            {
              id: 'paid',
              title: 'Paid',
              config: analysisConfig({
                filter: {
                  op: 'and',
                  children: [
                    { field: 'status', operator: 'in', value: ['PAID'] },
                  ],
                },
                sort: [{ alias: 'orders', direction: 'desc' }],
                table: { columns: [], totals: true },
              }),
            },
            {
              id: 'board',
              title: 'Board',
              config: {
                ...recordConfig(),
                layout: 'kanban',
                kanban: { lane: 'status' },
              },
            },
          ],
        }),
        source,
      },
    ],
    store: new MemoryViewStore(),
  });
  const runtime = (await engine.open(
    `system:orders:${view === 'cursor' ? 'all' : view}`,
  )) as RecordViewRuntime | AnalysisViewRuntime;
  const switchView = vi.fn((instanceId: string) =>
    Promise.resolve({ ok: true as const, instanceId, title: 'Opened' }),
  );
  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind: view === 'count' || view === 'paid' ? 'analysis' : 'record',
    targetId: 'view',
    surfaceRole: 'workbench',
    engine,
    runtime,
    switchView,
  } as unknown as Parameters<typeof registry.registerSurface>[0]);
  runtime.apply();
  await vi.waitFor(() =>
    expect(runtime.getSnapshot().query.status).toBe('success'),
  );
  asked.length = 0;
  const before = runtime.getSnapshot();
  const out = (await createViewEngineTools({ registry })
    .find(tool => tool.name === 'view_query')!
    .execute(
      {
        targetId: 'view',
        ...(typeof args === 'function'
          ? args(runtime as RecordViewRuntime)
          : args),
      } as ToolJsonObject,
      { signal: new AbortController().signal },
    )) as ToolJsonObject;
  return {
    out,
    asked,
    switchView,
    changed: runtime.getSnapshot() !== before,
  };
}

const PAID_TREE = {
  op: 'and',
  children: [{ field: 'status', operator: 'in', value: ['PAID'] }],
} as const;
const PAID = {
  conditions: [{ field: 'status', operator: 'in', value: ['PAID'] }],
};

describe('view_query refuses what it does not read', () => {
  it.each<[string, View, Record<string, unknown>, string, string]>([
    [
      'an analysis on a record view',
      'all',
      { analysis: { layout: 'table' } },
      'analysis',
      'the open view is a record view',
    ],
    [
      'an analysis beside a refresh, which does not run',
      'all',
      { refresh: true, analysis: { limit: 5 } },
      'analysis',
      'the open view is a record view',
    ],
    [
      'a search on an analysis',
      'count',
      { search: 'fox' },
      'search',
      'operator "search" or "contains"',
    ],
    [
      'a page on an analysis',
      'count',
      { record: { page: { index: 2 } } },
      'record',
      'the open view is an analysis',
    ],
    ['an argument there is not', 'all', { limit: 10 }, 'limit', ''],
    [
      'a page size beside the page',
      'all',
      { record: { pageSize: 50 } },
      'pageSize',
      'give it as the size of record.page',
    ],
    [
      'the next page of a kanban',
      'board',
      { record: { page: { index: 2 } } },
      'index',
      'record.kanban.loadMoreLaneId',
    ],
    [
      'the next page of a table laid out as a kanban',
      'all',
      {
        record: {
          layout: 'kanban',
          kanban: { laneField: 'status' },
          page: { page: 2 },
        },
      },
      'page',
      'record.kanban.loadMoreLaneId',
    ],
    [
      'a cursor beside an index',
      'all',
      { record: { page: { index: 1, cursor: 'c' } } },
      'cursor',
      'this view pages by index',
    ],
    [
      'a page beside the record, on a view that pages by index',
      'all',
      { page: { index: 2 } },
      'page',
      'give record.page as { index, size }',
    ],
    [
      'an index in the record, on a view that pages by index',
      'all',
      { record: { index: 2 } },
      'index',
      'give record.page as { index, size }',
    ],
    [
      'a cursor beside the record, on a view that pages by cursor',
      'cursor',
      { cursor: 'c' },
      'cursor',
      'give record.page as { cursor, size }',
    ],
    [
      'a page beside a kanban',
      'board',
      { page: 2 },
      'page',
      'record.kanban.loadMoreLaneId',
    ],
    [
      'a page size on an analysis',
      'count',
      { pageSize: 50 },
      'pageSize',
      'an analysis has no pages',
    ],
    [
      'the filter in force, in a call that takes it off',
      'paid',
      { clearFilter: true, analysis: { filter: PAID_TREE, limit: 5 } },
      'filter',
      'of the call itself',
    ],
    [
      'the filter in force, in the wrong place',
      'paid',
      { analysis: { filter: PAID_TREE } },
      'filter',
      'of the call itself',
    ],
    [
      'the sort in force, in the wrong place',
      'paid',
      { analysis: { sort: [{ alias: 'orders', direction: 'desc' }] } },
      'sort',
      'of the call itself',
    ],
    [
      'totals by the name view_inspect gives them, on a view that has none',
      'count',
      { analysis: { totalsEnabled: true } },
      'totalsEnabled',
      'give it as totals',
    ],
    [
      'no totals by that name, on a view that has them',
      'paid',
      { analysis: { totalsEnabled: false } },
      'totalsEnabled',
      'give it as totals',
    ],
    [
      'another lane by the name a configuration gives it',
      'board',
      { record: { kanban: { lane: 'warehouse' } } },
      'lane',
      'give it as laneField',
    ],
    [
      'an index beside a cursor',
      'cursor',
      { record: { page: { index: 2, cursor: 'c' } } },
      'index',
      'this view pages by cursor',
    ],
    [
      'a page by a name there is not',
      'all',
      { record: { page: { number: 2 } } },
      'number',
      'of record.page',
    ],
    [
      'a sort that is no list',
      'all',
      { sort: { field: 'amount', direction: 'asc' } },
      'sort',
      'none that is taken there',
    ],
    [
      'a member of a sort',
      'all',
      { sort: [{ field: 'amount', direction: 'asc', nulls: 'last' }] },
      'nulls',
      'of sort[0]',
    ],
    [
      'the keys of a selection that is cleared',
      'all',
      { record: { selection: { mode: 'clear', keys: ['o1'] } } },
      'keys',
      'use "remove"',
    ],
    [
      'a sort inside the analysis',
      'count',
      { analysis: { sort: [{ field: 'orders', direction: 'desc' }] } },
      'sort',
      'give it as the "sort" of the call itself',
    ],
    [
      'a search inside the record',
      'all',
      { record: { search: 'fox' } },
      'search',
      'give it as the "search" of the call itself',
    ],
    [
      'a layout there is not',
      'count',
      { analysis: { layout: 'pie' } },
      'layout',
      'none that is taken there',
    ],
    [
      'a chart’s own family beside its options',
      'count',
      { analysis: { chart: { type: 'line', cartesian: { x: 'warehouse' } } } },
      'cartesian',
      'as the options of analysis.chart',
    ],
    [
      'a member of a top',
      'count',
      {
        analysis: {
          top: { within: 'a', metric: 'orders', count: 1, by: 'x' },
        },
      },
      'by',
      'of analysis.top',
    ],
    [
      'a filter beside a preset',
      'all',
      { presetId: 'system:orders:count', filter: PAID },
      'filter',
      'in a second call without it',
    ],
    [
      'a page beside a preset',
      'all',
      { presetId: 'system:orders:count', record: { page: { index: 2 } } },
      'record',
      'in a second call without it',
    ],
    [
      'a refresh beside the preset that is open',
      'all',
      { presetId: 'system:orders:all', refresh: true },
      'refresh',
      'in a second call without it',
    ],
    ['a preset that is no text', 'all', { presetId: 5 }, 'presetId', 'as text'],
  ])('%s', async (_n, view, args, member, instead) => {
    const { out, asked, changed, switchView } = await viewQuery(view, args);
    expect(out, JSON.stringify(out)).toMatchObject({
      ok: false,
      code: 'invalid_arguments',
      message: expect.stringContaining(`"${member}"`),
    });
    expect(out.message).toContain(instead);
    expect(asked).toEqual([]);
    expect(changed).toBe(false);
    expect(switchView).not.toHaveBeenCalled();
  });
});

describe('view_query takes what it reads, and what asks nothing', () => {
  it.each<[string, View, Record<string, unknown>]>([
    [
      'a filter of no condition in the analysis',
      'count',
      { analysis: { filter: { op: 'and', children: [] }, limit: 5 } },
    ],
    [
      'a filter of every record in the record',
      'all',
      { record: { filter: { op: 'match-all' } } },
    ],
    [
      'a where of no condition',
      'all',
      { where: { op: 'and', conditions: [] } },
    ],
    [
      'the first cards of a kanban',
      'board',
      { record: { page: { index: 1, size: 5 } } },
    ],
    [
      'the board as view_inspect shows it, sent back whole',
      'board',
      {
        record: {
          layout: 'kanban',
          kanban: { lane: 'status', laneField: 'status', lanes: [{ id: 'x' }] },
          appliedFilterSummary: ['Status is PAID'],
          lockedScopeFilterSummary: [],
          hasUnappliedDraft: true,
        },
      },
    ],
    [
      'the totals as they are, by the name view_inspect gives them',
      'paid',
      { analysis: { totalsEnabled: true, limit: 5 } },
    ],
    [
      'the question as view_inspect shows it, sent back whole',
      'count',
      {
        analysis: {
          kind: 'analysis',
          filterMode: 'advanced',
          refresh: { interval: null },
          appliedFilterSummary: ['Status is PAID'],
          lockedScopeFilterSummary: ['Warehouse is CN'],
          issues: [{ code: 'x' }],
          unavailableCount: 0,
          totalsEnabled: false,
          sort: [],
          limit: 5,
        },
      },
    ],
    [
      'an analysis and a preset left empty on a record view',
      'all',
      { analysis: {}, presetId: null, clearFilter: false },
    ],
    [
      'a record and a search left empty on an analysis',
      'count',
      { record: { page: { cursor: null } }, search: null },
    ],
    [
      'the page by either name of its members',
      'all',
      { record: { page: { page: 1, pageSize: 2 } } },
    ],
    [
      'a sort of an analysis by its alias',
      'count',
      { sort: [{ alias: 'orders', direction: 'desc' }] },
    ],
    [
      'a top and a having taken off',
      'count',
      { analysis: { top: null, having: null, totals: false } },
    ],
    [
      'a selection cleared with an empty list of keys',
      'all',
      { record: { selection: { mode: 'clear', keys: [] } } },
    ],
  ])('%s', async (_n, view, args) => {
    const { out } = await viewQuery(view, args);
    expect(out.ok, JSON.stringify(out)).toBe(true);
    expect(out.warnings).toBeUndefined();
  });

  it('goes on by the cursor of a view that pages by cursor', async () => {
    const { out, asked } = await viewQuery('cursor', runtime => {
      const data = runtime.getSnapshot().result?.data;
      const paging = data?.kind === 'record' ? data.view.paging : undefined;
      if (paging?.mode !== 'cursor') throw new Error('expected a cursor page');
      return { record: { page: { cursor: paging.nextCursor } } };
    });
    expect(out, JSON.stringify(out)).toMatchObject({ ok: true, rowCount: 1 });
    expect(asked).toHaveLength(1);
  });

  it('opens another preset with a reset and a refresh, which opening does', async () => {
    const { out, switchView } = await viewQuery('all', {
      presetId: 'system:orders:count',
      reset: true,
      refresh: true,
      filter: { conditions: [], op: 'and' },
    });
    expect(out).toMatchObject({ ok: true, switchedTo: 'system:orders:count' });
    expect(switchView).toHaveBeenCalledWith('system:orders:count');
  });
});

describe('view_query names what the view has not', () => {
  it.each<[string, View, Record<string, unknown>, string]>([
    [
      'columns',
      'all',
      { record: { columns: { show: ['nope', 'amount'], pin: ['nope'] } } },
      'no field for the columns nope,',
    ],
    [
      'rows',
      'all',
      { record: { selection: { mode: 'replace', keys: ['o1', 'o9'] } } },
      'has the keys o9,',
    ],
    [
      'a lane',
      'board',
      { record: { kanban: { loadMoreLaneId: 'GONE' } } },
      'no lane "GONE" that has more',
    ],
  ])('%s', async (_n, view, args, warning) => {
    const { out } = await viewQuery(view, args);
    expect(out.ok, JSON.stringify(out)).toBe(true);
    expect(out.warnings).toEqual([expect.stringContaining(warning)]);
  });

  it('but no row that is taken out of a selection it is not in', async () => {
    const { out } = await viewQuery('all', {
      record: { selection: { mode: 'remove', keys: ['o9'] } },
    });
    expect(out.warnings).toBeUndefined();
  });
});
