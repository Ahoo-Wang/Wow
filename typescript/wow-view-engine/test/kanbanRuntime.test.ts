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

import { describe, expect, it, vi } from 'vitest';
import type { CursorPage, CursorQuery } from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  type RecordData,
  ViewEngine,
  type RecordLaneView,
  type RecordViewRuntime,
  type ViewSource,
} from '../src/index.js';
import { memorySource } from '../src/testing/index.js';
import { restyledOnly } from '../src/runtime/restyle.js';
import { executeLanePage } from '../src/runtime/kanban.js';
import { recordSource } from '../src/runtime/source.js';
import {
  builtinFieldKindRegistry,
  DEFAULT_RUNTIME_LIMITS,
} from '../src/index.js';
import { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
import {
  dashboardConfig,
  deferred,
  nextTask,
  overviewDefinition,
  resourcesOf,
  testEnvironment,
} from './fixtures.js';
import {
  DEALS,
  dealsDefinition,
  dealsKanban,
  kanbanConfig,
  manyStagesDefinition,
  manyStagesKanban,
} from './fixtures/kanban.js';
import { AggregationFunction, FilterOperator } from '@ahoo-wang/wow-client/dsl';

async function openKanban(
  source: ViewSource = memorySource(DEALS),
  definition = dealsDefinition(),
  instance = dealsKanban,
) {
  const engine = new ViewEngine({
    resources: resourcesOf([definition], () => source),
    store: new MemoryViewStore({ instances: [instance] }),
  });
  const runtime = (await engine.open(instance.id)) as RecordViewRuntime;
  await vi.waitFor(() =>
    expect(runtime.getSnapshot().query.status).toBe('success'),
  );
  return runtime;
}

function lanesOf(runtime: RecordViewRuntime): RecordLaneView[] {
  const data = runtime.getSnapshot().result?.data;
  return data?.kind === 'record' ? (data.view.lanes ?? []) : [];
}

function keys(lane: RecordLaneView | undefined) {
  return lane?.rows.map(row => row.key);
}

describe('a kanban run', () => {
  it('asks every lane its first page and counts the option lanes in one aggregation', async () => {
    const runtime = await openKanban();
    const [lead, won, lost, other] = lanesOf(runtime);
    expect(keys(lead)).toEqual(['d-1', 'd-2']);
    expect(lead).toMatchObject({ total: 3, next: { cursor: '2' } });
    expect(keys(won)).toEqual(['d-4']);
    expect(won).toMatchObject({ total: 1, next: null });
    expect(lost).toMatchObject({ total: 0, rows: [] });
    // Neither a stage the options list, nor any stage at all.
    expect(keys(other)).toEqual(['d-5', 'd-6']);
    expect(other).toMatchObject({ value: null, total: null });
    expect(runtime.getSnapshot().result?.data.issues).toEqual([]);
    runtime.dispose();
  });

  it('keeps the cards when the counts fail, and says what is missing', async () => {
    const memory = memorySource(DEALS);
    const runtime = await openKanban({
      ...memory,
      aggregate: () => Promise.reject(new Error('no counts here')),
    });
    const [lead] = lanesOf(runtime);
    expect(keys(lead)).toEqual(['d-1', 'd-2']);
    expect(lead?.total).toBeNull();
    expect(runtime.getSnapshot().result?.data.issues).toEqual([
      expect.objectContaining({
        code: 'runtime.kanban.counts-unavailable',
        severity: 'warning',
      }),
    ]);
    runtime.dispose();
  });

  // #10664: nothing is asked for a folded lane, and「其他」does not hold its
  // records either, so the answer says how many lanes it is short of.
  it('says how many lanes the default folded away', async () => {
    const runtime = await openKanban(
      memorySource(DEALS),
      manyStagesDefinition(),
      manyStagesKanban,
    );
    expect(runtime.getSnapshot().result?.data.issues).toEqual([
      {
        code: 'runtime.kanban.lanes-folded',
        severity: 'note',
        path: ['kanban'],
        params: { count: 2 },
      },
    ]);
    runtime.dispose();
  });

  it('counts the options a reader folded, not a value that is none any more', async () => {
    const runtime = await openKanban(memorySource(DEALS), dealsDefinition(), {
      ...dealsKanban,
      config: kanbanConfig({
        pageSize: 2,
        kanban: { lane: 'stage', hidden: ['WON', 'GONE'] },
      }),
    });
    const issues = () => runtime.getSnapshot().result?.data.issues;
    expect(issues()).toMatchObject([{ params: { count: 1 } }]);
    // A lane's next page answers for the same lanes.
    const lead = lanesOf(runtime)[0]!;
    runtime.loadLane(lead.id);
    await vi.waitFor(() =>
      expect(keys(lanesOf(runtime)[0])).toEqual(['d-1', 'd-2', 'd-3']),
    );
    expect(issues()).toMatchObject([{ params: { count: 1 } }]);
    runtime.dispose();
  });

  it("puts one lane's next page after it, quietly, and leaves the rest", async () => {
    const runtime = await openKanban();
    const before = lanesOf(runtime);
    runtime.loadLane(before[0]!.id);
    // Asked without the board turning to 「正在查询」.
    expect(runtime.getSnapshot().query.status).toBe('success');
    await vi.waitFor(() =>
      expect(keys(lanesOf(runtime)[0])).toEqual(['d-1', 'd-2', 'd-3']),
    );
    const after = lanesOf(runtime);
    expect(after[0]).toMatchObject({ total: 3, next: null });
    expect(after[1]).toBe(before[1]);
    runtime.dispose();
  });

  // #6909: a redraw (a column's width) while the lane is out re-projects the
  // rows and makes `applied` the config they answer; the lane page that
  // lands after it is put on that, not on the board from before.
  it('puts a lane page that lands after a redraw on the redrawn board', async () => {
    const memory = memorySource(DEALS);
    const held = deferred<CursorPage<RecordData>>();
    let holding = false;
    const source: ViewSource = {
      ...memory,
      cursor: (query: CursorQuery, options) =>
        holding ? held.promise : memory.cursor(query, options),
    };
    const runtime = await openKanban(source);
    const lead = lanesOf(runtime)[0]!;

    holding = true;
    runtime.loadLane(lead.id);
    runtime.edit({
      table: { columns: [{ field: 'id', width: 240 }, { field: 'amount' }] },
    });
    runtime.apply();
    const redrawn = runtime.getSnapshot();
    expect(redrawn.result?.own).toBe(redrawn.applied);

    held.resolve({
      list: [{ id: 'd-3', stage: 'LEAD', amount: 30 }],
      nextCursor: null,
    });
    await vi.waitFor(() => expect(lanesOf(runtime)[0]?.rows).toHaveLength(3));

    const after = runtime.getSnapshot();
    expect(after.result?.own).toBe(after.applied);
    expect(after.result?.config.table?.columns?.[0]).toEqual({
      field: 'id',
      width: 240,
    });
    // Not stale, so the next redraw is no query either.
    const asked = vi.spyOn(source, 'cursor');
    runtime.edit({
      table: { columns: [{ field: 'id', width: 200 }, { field: 'amount' }] },
    });
    runtime.apply();
    expect(runtime.getSnapshot().result?.own).toBe(
      runtime.getSnapshot().applied,
    );
    expect(asked).not.toHaveBeenCalled();
    runtime.dispose();
  });

  it('asks nothing for a lane with nothing more', async () => {
    const source = memorySource(DEALS);
    const cursor = vi.spyOn(source, 'cursor');
    const runtime = await openKanban(source);
    const calls = cursor.mock.calls.length;
    runtime.loadLane(lanesOf(runtime)[1]!.id);
    runtime.loadLane('nope');
    expect(cursor.mock.calls.length).toBe(calls);
    runtime.dispose();
  });

  it('starts every lane over on a refresh', async () => {
    const runtime = await openKanban();
    runtime.loadLane(lanesOf(runtime)[0]!.id);
    await vi.waitFor(() => expect(keys(lanesOf(runtime)[0])).toHaveLength(3));
    runtime.refresh();
    await vi.waitFor(() =>
      expect(keys(lanesOf(runtime)[0])).toEqual(['d-1', 'd-2']),
    );
    runtime.dispose();
  });

  it('runs a switch into a table as a page again', async () => {
    const runtime = await openKanban();
    runtime.edit({ layout: 'table' });
    runtime.apply();
    await vi.waitFor(() =>
      expect(runtime.getSnapshot().result?.own.layout).toBe('table'),
    );
    const data = runtime.getSnapshot().result?.data;
    expect(data?.kind === 'record' && data.view.lanes).toBeUndefined();
    runtime.dispose();
  });
});

describe('a kanban over a paged source', () => {
  const paged = dealsDefinition({
    record: {
      rowKey: 'id',
      paging: 'paged',
      layouts: ['table', 'card', 'kanban'],
    },
  });

  it('pages each lane by index, and loads the next one after it', async () => {
    const source = memorySource(DEALS);
    const asked = vi.spyOn(source, 'paged');
    const runtime = await openKanban(source, paged);
    const [lead] = lanesOf(runtime);
    expect(lead).toMatchObject({ total: 3, next: { index: 2 } });
    runtime.loadLane(lead!.id);
    await vi.waitFor(() =>
      expect(keys(lanesOf(runtime)[0])).toEqual(['d-1', 'd-2', 'd-3']),
    );
    expect(
      asked.mock.calls[asked.mock.calls.length - 1]?.[0].pagination,
    ).toEqual({
      index: 2,
      size: 2,
    });
    expect(lanesOf(runtime)[0]).toMatchObject({ next: null });
    runtime.dispose();
  });

  it("falls back on a lane's own total when the counts fail", async () => {
    const memory = memorySource(DEALS);
    const runtime = await openKanban(
      { ...memory, aggregate: () => Promise.reject(new Error('no')) },
      paged,
    );
    // The「其他」lane too: a paged source counts every lane it pages.
    expect(lanesOf(runtime).map(lane => lane.total)).toEqual([3, 1, 0, 2]);
    runtime.dispose();
  });

  it('ignores page() under a kanban so loaded lane cards and selection stay untouched (#10505)', async () => {
    const twoLaneDef = dealsDefinition({
      fields: [
        { name: 'id', label: 'Deal', kind: 'string', sortable: true },
        {
          name: 'stage',
          label: 'Stage',
          kind: 'enum',
          options: [
            { value: 'LEAD', label: 'Lead' },
            { value: 'WON', label: 'Won' },
          ],
        },
        { name: 'amount', label: 'Amount', kind: 'number', sortable: true },
      ],
      record: {
        rowKey: 'id',
        paging: 'paged',
        layouts: ['table', 'card', 'kanban'],
      },
    });
    const rows = [
      { id: 'l-1', stage: 'LEAD', amount: 10 },
      { id: 'w-1', stage: 'WON', amount: 20 },
      { id: 'w-2', stage: 'WON', amount: 30 },
      { id: 'w-3', stage: 'WON', amount: 40 },
    ];
    const source = memorySource(rows);
    const asked = vi.spyOn(source, 'paged');
    const runtime = await openKanban(source, twoLaneDef);
    const [, won] = lanesOf(runtime);
    expect(keys(won)).toEqual(['w-1', 'w-2']);

    runtime.loadLane(won!.id);
    await vi.waitFor(() =>
      expect(keys(lanesOf(runtime)[1])).toEqual(['w-1', 'w-2', 'w-3']),
    );
    runtime.select(['w-3']);
    const callsBefore = asked.mock.calls.length;

    runtime.page({ index: 2 });
    runtime.page({ cursor: 'c-2' });

    expect(asked.mock.calls.length).toBe(callsBefore);
    expect(runtime.getSnapshot().query.status).toBe('success');
    expect(keys(lanesOf(runtime)[0])).toEqual(['l-1']);
    expect(keys(lanesOf(runtime)[1])).toEqual(['w-1', 'w-2', 'w-3']);
    expect(runtime.getSnapshot().selection).toEqual(['w-3']);
    runtime.dispose();
  });
});

describe('one lane loading more', () => {
  it('hands the board back as it is for a lane it has not, or one with no more', async () => {
    const runtime = await openKanban();
    const data = runtime.getSnapshot().result!.data;
    if (data.kind !== 'record') throw new Error('record');
    const context = {
      definition: dealsDefinition(),
      kinds: builtinFieldKindRegistry,
      limits: DEFAULT_RUNTIME_LIMITS,
      environment: runtime.environment,
      source: recordSource(memorySource(DEALS)),
      queryFailed: () => Promise.resolve(),
    };
    const config = runtime.getSnapshot().applied;
    for (const id of ['nope', lanesOf(runtime)[1]!.id]) {
      const answer = await executeLanePage(
        context,
        config,
        data.view,
        id,
        data.issues,
        new AbortController(),
      );
      expect(answer.kind === 'record' && answer.view).toBe(data.view);
    }
    const bareProjection = { ...data.view };
    delete bareProjection.askedAt;
    const loadedFromBare = await executeLanePage(
      context,
      config,
      bareProjection,
      lanesOf(runtime)[0]!.id,
      data.issues,
      new AbortController(),
    );
    expect(
      loadedFromBare.kind === 'record' &&
        typeof loadedFromBare.view.askedAt === 'number',
    ).toBe(true);
    runtime.dispose();
  });

  it('pins relative dates on loadLane to the moment the first page ran, even across midnight and restyles (#9896)', async () => {
    const beforeMidnight = new Date('2026-06-10T23:55:00.000Z');
    const clock = testEnvironment(beforeMidnight);
    const definition = dealsDefinition({
      fields: [
        ...dealsDefinition().fields,
        { name: 'createdAt', label: 'Created', kind: 'datetime' },
      ],
    });
    const base = memorySource(
      DEALS.map(row => ({
        ...row,
        createdAt: beforeMidnight.getTime() - 1000,
      })),
    );
    const cursor = vi.fn((query: CursorQuery) => base.cursor!(query));
    const source: ViewSource = { ...base, cursor };
    const instance = {
      ...dealsKanban,
      config: kanbanConfig({
        pageSize: 2,
        filter: {
          op: 'and' as const,
          children: [
            {
              field: 'createdAt',
              operator: FilterOperator.BETWEEN,
              value: { type: 'preset', preset: 'today' },
            },
          ],
        },
      }),
    };
    const engine = new ViewEngine({
      resources: resourcesOf([definition], () => source),
      store: new MemoryViewStore({ instances: [instance] }),
      environment: clock.environment,
    });
    const runtime = (await engine.open(instance.id)) as RecordViewRuntime;
    await vi.waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
    const firstPageFilter = cursor.mock.calls[0]?.[0].filter;
    const beforeCount = cursor.mock.calls.length;

    // Cross midnight UTC into 2026-06-11.
    clock.advance(10 * 60 * 1000);
    // Restyle column widths (drawn-only change: does not re-query) before
    // loading the next lane page.
    runtime.edit({
      table: { columns: [{ field: 'id', width: 240 }, { field: 'amount' }] },
    });
    runtime.apply();
    expect(cursor).toHaveBeenCalledTimes(beforeCount);

    const lead = lanesOf(runtime)[0]!;
    const beforeRows = lead.rows.length;
    runtime.loadLane(lead.id);
    await vi.waitFor(() => {
      expect(cursor.mock.calls.length).toBeGreaterThan(beforeCount);
      expect(lanesOf(runtime)[0]?.rows.length).toBeGreaterThan(beforeRows);
    });
    const nextPageFilter = cursor.mock.calls[beforeCount]?.[0].filter;
    expect(nextPageFilter).toEqual(firstPageFilter);

    const currentData = runtime.getSnapshot().result?.data;
    expect(currentData?.kind).toBe('record');
    if (currentData?.kind === 'record') {
      const cloned = { ...currentData.view };
      expect(cloned.askedAt).toBe(beforeMidnight.getTime());
    }

    // Refresh starts a fresh window at the new clock time.
    const beforeRefresh = cursor.mock.calls.length;
    runtime.refresh();
    await vi.waitFor(() =>
      expect(cursor.mock.calls.length).toBeGreaterThan(beforeRefresh),
    );
    const refreshedFilter = cursor.mock.calls[beforeRefresh]?.[0].filter;
    expect(refreshedFilter).not.toEqual(firstPageFilter);
    runtime.dispose();
  });
});

describe('restyledOnly under a kanban', () => {
  const table = kanbanConfig({ layout: 'table' });

  it('calls a switch into or out of the kanban a question, and table to cards drawn', () => {
    expect(
      restyledOnly(dealsDefinition(), table, { ...table, layout: 'kanban' }),
    ).toBeNull();
    expect(
      restyledOnly(dealsDefinition(), { ...table, layout: 'kanban' }, table),
    ).toBeNull();
    expect(
      restyledOnly(dealsDefinition(), table, { ...table, layout: 'card' }),
    ).toBe('drawn');
  });

  it("calls its lanes a question, but not a table's stored half", () => {
    const kanban = kanbanConfig();
    expect(
      restyledOnly(dealsDefinition(), kanban, {
        ...kanban,
        kanban: { lane: 'stage', hidden: ['WON'] },
      }),
    ).toBeNull();
    expect(
      restyledOnly(dealsDefinition(), table, {
        ...table,
        kanban: { lane: 'stage', hidden: [] },
      }),
    ).toBe('drawn');
  });

  it('runs its summaries with its lanes', () => {
    const kanban = kanbanConfig();
    expect(
      restyledOnly(dealsDefinition(), kanban, {
        ...kanban,
        summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
      }),
    ).toBeNull();
  });
});

describe("a board's record panel looked at as a kanban", () => {
  it('runs again into its lanes and back, since the lanes are questions of their own', async () => {
    const source = memorySource(DEALS);
    const table = {
      ...dealsKanban,
      id: 'deals-table',
      config: kanbanConfig({ layout: 'table', pageSize: 2 }),
    };
    const store = new MemoryViewStore({ instances: [table] });
    const engine = new ViewEngine({
      resources: resourcesOf(
        [dealsDefinition(), overviewDefinition()],
        () => source,
      ),
      store,
    });
    const board = await store.create(
      {
        definitionId: 'overview',
        title: 'Overview',
        scope: 'personal',
        config: dashboardConfig({
          panels: [
            {
              id: 'p',
              kind: 'view',
              instanceId: table.id,
              bindings: [],
              layout: { x: 0, y: 0, w: 12, h: 4 },
            },
          ],
        }),
      },
      { requestId: 'r' },
    );
    const runtime = await engine.open(board.id);
    if (!(runtime instanceof DashboardViewRuntime)) throw new Error('board');
    runtime.setBuilding(true);
    await nextTask();
    const child = () =>
      runtime.getSnapshot().panels[0]!.runtime as RecordViewRuntime;
    await vi.waitFor(() =>
      expect(child().getSnapshot().query.status).toBe('success'),
    );

    runtime.setPresentation('p', { layout: 'kanban' });
    await vi.waitFor(() =>
      expect(lanesOf(child()).map(lane => lane.label)).toEqual([
        'Lead',
        'Won',
        'Lost',
        '',
      ]),
    );

    runtime.setPresentation('p', null);
    await vi.waitFor(() => expect(lanesOf(child())).toEqual([]));
    runtime.dispose();
  });
});
