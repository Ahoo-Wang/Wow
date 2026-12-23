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
import {
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
  SortDirection,
} from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  actions,
  emptyDashboardConfig,
  type DataViewDefinition,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { REDACTED_VALUE } from '../../src/view/redact.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(): ToolCallContext {
  return { signal: new AbortController().signal };
}

function makeRichOrdersDef(
  ...more: NonNullable<DataViewDefinition['views']>
): DataViewDefinition {
  return ordersDefinition({
    fields: [
      ...ordersDefinition().fields.map(field =>
        field.name === 'status'
          ? {
              ...field,
              kind: 'enum' as const,
              options: [
                { value: 'NEW', label: 'New' },
                { value: 'PAID', label: 'Paid' },
              ],
            }
          : field,
      ),
      {
        name: 'keyword',
        label: 'Search',
        kind: 'search',
        searchFields: ['id', 'warehouse'],
      },
      {
        name: 'customerPhone',
        label: 'Phone',
        kind: 'string',
        sensitivity: { level: 'pii', comparable: false },
      },
    ],
    record: {
      rowKey: 'id',
      paging: 'paged',
      layouts: ['table', 'card', 'kanban'],
    },
    views: [
      {
        id: 'all',
        title: 'All orders',
        config: recordConfig({
          table: {
            columns: [
              { field: 'id' },
              { field: 'warehouse' },
              { field: 'status' },
              { field: 'amount' },
              { field: 'customerPhone' },
            ],
          },
        }),
      },
      {
        id: 'by-warehouse',
        title: 'By Warehouse',
        config: analysisConfig({ layout: 'chart' }),
      },
      ...more,
    ],
  });
}

describe('view_inspect and view_query', () => {
  it('inspects and queries record views (table, filter, search, sort, page, summaries, kanban loadLane, selection, detail, actions) while preserving scopeFilter', async () => {
    const def = makeRichOrdersDef();
    const rows = [
      {
        id: 'o1',
        warehouse: 'CN',
        status: 'NEW',
        amount: 100,
        keyword: 'alpha',
        customerPhone: '13800001111',
      },
      {
        id: 'o2',
        warehouse: 'CN',
        status: 'PAID',
        amount: 250,
        keyword: 'beta',
        customerPhone: '13800002222',
      },
      {
        id: 'o3',
        warehouse: 'US',
        status: 'NEW',
        amount: 400,
        keyword: 'alpha',
        customerPhone: '13800003333',
      },
      {
        id: 'o4',
        warehouse: 'CN',
        status: 'NEW',
        amount: 50,
        keyword: 'gamma',
        customerPhone: '13800004444',
      },
    ];
    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource(rows) }],
      store: new MemoryViewStore(),
    });

    const scopeFilter = {
      op: FilterOperator.AND,
      children: [
        { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
      ],
    };
    const rt = await engine.open('system:orders:all', { scopeFilter });
    if (rt.kind !== 'record') throw new Error('expected record runtime');

    let openDetailKey: string | number | null = null;
    const declared = actions([
      {
        id: 'approve',
        label: 'Approve',
        available: row =>
          row.data.status === 'NEW' ? true : 'Only NEW orders can be approved',
        run: () => Promise.resolve(),
      },
    ]);

    const switchView = vi.fn(() =>
      Promise.resolve({
        ok: false as const,
        blockedBy: 'dirty' as const,
        message: 'Unsaved edits present',
      }),
    );

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-1',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      declaredActions: declared,
      listViews: () => [
        {
          id: 'system:orders:all',
          definitionId: 'orders',
          title: 'All orders',
          kind: 'record',
          scope: 'system',
          revision: 'code',
        },
      ],
      switchView,
      detail: {
        get openKey() {
          return openDetailKey;
        },
        status: 'success',
        get record() {
          return openDetailKey
            ? (rows.find(r => r.id === openDetailKey) ?? null)
            : null;
        },
        open: key => {
          openDetailKey = key;
          return Promise.resolve({ ok: true });
        },
        close: () => {
          openDetailKey = null;
        },
      },
    });

    const tools = createViewEngineTools({ registry, profile: 'readonly' });
    const inspect = tools.find(t => t.name === 'view_inspect')!;
    const query = tools.find(t => t.name === 'view_query')!;

    // Trigger initial query
    await query.execute({ refresh: true }, callCtx());

    // Inspect record: PII phone redacted, locked scopeFilter shown, disabledReason reported
    const inspected = (await inspect.execute(
      { targetId: 'rec-1', actionRowKeys: ['o1', 'o2'] },
      callCtx(),
    )) as ToolJsonObject;
    expect(inspected.ok).toBe(true);
    expect(inspected.kind).toBe('record');
    const items = (
      inspected.rows as {
        items: { key: string; cells: Record<string, unknown> }[];
      }
    ).items;
    // scopeFilter restricts to warehouse=CN (3 rows: o1, o2, o4)
    expect(items.length).toBe(3);
    expect(items[0].cells.customerPhone).toBe(REDACTED_VALUE);
    const byRow = (
      inspected.actions as {
        byRow: {
          rowKey: string;
          actions: {
            id: string;
            available: boolean;
            disabledReason: string | null;
          }[];
        }[];
      }
    ).byRow;
    const o2Approve = byRow
      .find(r => r.rowKey === 'o2')
      ?.actions.find(a => a.id === 'approve');
    expect(o2Approve?.available).toBe(false);
    expect(o2Approve?.disabledReason).toBe('Only NEW orders can be approved');

    // Filter + sort + summaries + columns + page + selection + detail
    const qRes = (await query.execute(
      {
        filter: {
          mode: 'replace',
          op: FilterOperator.AND,
          conditions: [
            { field: 'status', operator: FilterOperator.EQ, value: 'NEW' },
          ],
        },
        sort: [{ field: 'amount', direction: 'DESC' }],
        record: {
          page: { size: 2, index: 1 },
          columns: {
            hide: ['warehouse'],
            pin: ['id'],
            order: ['id', 'amount'],
          },
          summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
          selection: { mode: 'replace', keys: ['o1'] },
          detail: { action: 'open', rowKey: 'o1' },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(qRes.ok).toBe(true);
    expect(qRes.rowCount).toBe(2);
    expect(qRes.selectionCount).toBe(1);
    expect((qRes.detail as Record<string, unknown>).open).toBe(true);
    // scopeFilter untouched!
    expect(rt.scopeFilter).toEqual(scopeFilter);

    // clearFilter clears user filters but NEVER clears scopeFilter
    await query.execute({ clearFilter: true }, callCtx());
    expect(rt.scopeFilter).toEqual(scopeFilter);

    // Search + kanban + quiet loadLane
    await query.execute({ search: 'alpha' }, callCtx());
    await query.execute({ search: null }, callCtx());
    const kanbanRes = (await query.execute(
      {
        record: {
          layout: 'kanban',
          kanban: { laneField: 'status', loadMoreLaneId: 'NEW' },
          selection: { mode: 'add', keys: ['o2'] },
          detail: { action: 'close' },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(kanbanRes.ok).toBe(true);
    expect(kanbanRes.layout).toBe('kanban');

    // Validation failure leaves applied query intact
    const badRes = (await query.execute(
      {
        filter: {
          mode: 'replace',
          op: FilterOperator.AND,
          conditions: [
            { field: 'nonexistent', operator: FilterOperator.EQ, value: 1 },
          ],
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(badRes.ok).toBe(false);
    expect(badRes.code).toBe('validation_failed');

    // Invalid sort direction
    const badSort = (await query.execute(
      { sort: [{ field: 'amount', direction: 'up' }] },
      callCtx(),
    )) as ToolJsonObject;
    expect(badSort.code).toBe('invalid_arguments');

    // Preset switch blocked by dirty LeaveGuard
    const switchBlocked = (await query.execute(
      { presetId: 'system:orders:all' },
      callCtx(),
    )) as ToolJsonObject;
    expect(switchBlocked.ok).toBe(false);
    expect(switchBlocked.code).toBe('blocked_dirty');

    // A reset over unsaved changes is refused
    const resetRes = (await query.execute(
      { reset: true },
      callCtx(),
    )) as ToolJsonObject;
    expect(resetRes.code).toBe('blocked_dirty');

    engine.dispose();
  });

  it('inspects and queries analysis views and dashboard panelId drill-in', async () => {
    const def = makeRichOrdersDef();
    const boardDef = {
      id: 'board-def',
      title: 'Sales Board',
      kind: 'dashboard' as const,
      views: [
        { id: 'main', title: 'Main Board', config: emptyDashboardConfig() },
      ],
    };
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 100 },
            { id: 'o2', warehouse: 'US', status: 'PAID', amount: 300 },
          ]),
        },
        { definition: boardDef },
      ],
      store: new MemoryViewStore(),
    });

    const analysisRt = await engine.open('system:orders:by-warehouse');
    if (analysisRt.kind !== 'analysis') throw new Error('expected analysis');

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-1',
      surfaceRole: 'workbench',
      engine,
      runtime: analysisRt,
    });

    const tools = createViewEngineTools({ registry, profile: 'readonly' });
    const inspect = tools.find(t => t.name === 'view_inspect')!;
    const query = tools.find(t => t.name === 'view_query')!;

    await query.execute({ refresh: true }, callCtx());

    const anaInspected = (await inspect.execute(
      { targetId: 'ana-1' },
      callCtx(),
    )) as ToolJsonObject;
    expect(anaInspected.ok).toBe(true);
    expect(anaInspected.kind).toBe('analysis');
    expect(anaInspected.fitCharts).toBeDefined();
    expect(anaInspected.insights).toBeDefined();

    // Update analysis groups/metrics/chart/sort/limit/totals/layout
    const qAna = (await query.execute(
      {
        targetId: 'ana-1',
        sort: [{ field: 'total', direction: SortDirection.DESC }],
        analysis: {
          groups: [
            {
              type: AggregationGroupType.TERMS,
              field: 'warehouse',
              alias: 'warehouse',
            },
          ],
          metrics: [
            {
              type: AggregationMetricType.NUMERIC,
              alias: 'total',
              function: AggregationFunction.SUM,
              expression: { type: 'field', field: 'amount' },
            },
          ],
          limit: 10,
          totals: true,
          layout: 'chart',
          chart: { type: 'pie' },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(qAna.ok).toBe(true);
    expect(qAna.chartType).toBe('pie');

    // Dashboard inspect + panelId drill-in
    const boardRt = await engine.open('system:board-def:main');
    if (boardRt.kind !== 'dashboard') throw new Error('expected dashboard');
    boardRt.setBuilding(true);
    const panelId = boardRt.addPanel({
      kind: 'view',
      instanceId: 'system:orders:by-warehouse',
      title: 'Warehouse Panel',
    })!;
    const tab2 = boardRt.addTab('Tab 2', 'Tab 1')!;
    const inactivePanelId = boardRt.addPanel(
      {
        kind: 'view',
        instanceId: 'system:orders:all',
        title: 'Hidden Tab Panel',
      },
      { tab: tab2 },
    )!;

    const firstTabId = boardRt.getSnapshot().draft.tabs[0]?.id ?? null;
    boardRt.showTab(firstTabId);
    for (let i = 0; i < 20 && !boardRt.panelRuntime(panelId); i += 1) {
      await new Promise(resolve => setTimeout(resolve, 5));
    }

    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-1',
      surfaceRole: 'workbench',
      engine,
      runtime: boardRt,
    });

    const dashInspected = (await inspect.execute(
      { targetId: 'dash-1', panelId },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashInspected.ok).toBe(true);
    expect(dashInspected.kind).toBe('dashboard');
    expect((dashInspected.tabs as unknown[]).length).toBe(2);
    expect((dashInspected.panels as unknown[]).length).toBe(2);
    expect((dashInspected.panelDetail as Record<string, unknown>).ok).toBe(
      true,
    );

    // Inactive tab panel reports waiting_inactive_tab
    const inactiveInspect = (await inspect.execute(
      { targetId: 'dash-1', panelId: inactivePanelId },
      callCtx(),
    )) as ToolJsonObject;
    expect((inactiveInspect.panelDetail as Record<string, unknown>).code).toBe(
      'waiting_inactive_tab',
    );

    engine.dispose();
  });

  // Each lane says its own count; the view and the panel say no total, and
  // nothing calls one approximate.
  it.each([
    {
      name: 'lanes of different totals',
      statuses: ['NEW', 'NEW', 'NEW', 'PAID'],
      counts: [3, 1, 0],
    },
    {
      name: 'an empty first lane',
      statuses: ['PAID', 'PAID', 'PAID'],
      counts: [0, 3, 0],
    },
  ])(
    'gives no lane’s count as that of a kanban, viewed or on a board: $name',
    async ({ statuses, counts }) => {
      const engine = new ViewEngine({
        resources: [
          {
            definition: makeRichOrdersDef({
              id: 'by-status',
              title: 'By status',
              config: recordConfig({
                layout: 'kanban',
                kanban: { lane: 'status' },
                pageSize: 2,
              }),
            }),
            source: memorySource(
              statuses.map((status, at) => ({ id: `o${at + 1}`, status })),
            ),
          },
          {
            definition: {
              id: 'board-def',
              title: 'Sales Board',
              kind: 'dashboard',
              views: [
                {
                  id: 'main',
                  title: 'Main Board',
                  config: emptyDashboardConfig(),
                },
              ],
            },
          },
        ],
        store: new MemoryViewStore(),
      });
      const kanban = await engine.open('system:orders:by-status');
      const board = await engine.open('system:board-def:main');
      if (kanban.kind !== 'record') throw new Error('expected record');
      if (board.kind !== 'dashboard') throw new Error('expected dashboard');
      board.setBuilding(true);
      const panelId = board.addPanel({
        kind: 'view',
        instanceId: 'system:orders:by-status',
        title: 'By status',
      })!;
      await vi.waitFor(() => {
        expect(kanban.getSnapshot().query.status).toBe('success');
        expect(board.panelRuntime(panelId)?.getSnapshot().query.status).toBe(
          'success',
        );
      });
      const registry = createViewToolRegistry();
      registry.registerSurface({
        kind: 'record',
        targetId: 'rec-1',
        surfaceRole: 'workbench',
        engine,
        runtime: kanban,
      });
      registry.registerSurface({
        kind: 'dashboard',
        targetId: 'dash-1',
        surfaceRole: 'workbench',
        engine,
        runtime: board,
      });
      const inspect = createViewEngineTools({
        registry,
        profile: 'readonly',
      }).find(tool => tool.name === 'view_inspect')!;

      const viewed = (await inspect.execute(
        { targetId: 'rec-1' },
        callCtx(),
      )) as ToolJsonObject;
      expect(viewed.query).toMatchObject({
        paging: { total: null, pages: null, hasNext: true },
        kanban: { lanes: counts.map(count => ({ count })) },
      });
      expect(JSON.stringify(viewed.warnings ?? [])).not.toContain(
        'Total row count',
      );

      const boarded = (await inspect.execute(
        { targetId: 'dash-1', include: ['panels', 'data'] },
        callCtx(),
      )) as ToolJsonObject;
      expect(boarded.panels).toMatchObject([
        {
          dataSummary: { total: null, lanes: counts.map(count => ({ count })) },
        },
      ]);
      engine.dispose();
    },
  );
});
