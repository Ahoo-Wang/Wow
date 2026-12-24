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

import {
  MemoryViewStore,
  ViewEngine,
  type DashboardRuntime,
  type DashboardViewConfig,
  type DataViewDefinition,
  type RecordAction,
  type RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { describe, expect, it } from 'vitest';
import { jsonByteLength } from '../../src/core/budget.js';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import {
  dashboardConfig,
  ordersDefinition,
  recordConfig,
  testEnvironment,
} from '../fixtures.js';

describe('#10681 Boxes 1-2: view_inspect detail actions and panelDetail byte budget', () => {
  it('Box 1: lists actions with on: ["detail"] under actions.detail for the open detail record', async () => {
    const rows = [
      { id: 'o1', warehouse: 'CN', status: 'OPEN', amount: 100 },
      { id: 'o2', warehouse: 'US', status: 'CLOSED', amount: 200 },
    ];
    const engine = new ViewEngine({
      environment: testEnvironment().environment,
      resources: [
        {
          definition: ordersDefinition(),
          source: memorySource(rows),
        },
      ],
      store: new MemoryViewStore(),
    });
    const runtime = (await engine.open(
      'system:orders:all',
    )) as RecordViewRuntime;
    await expect.poll(() => runtime.getSnapshot().query.status).toBe('success');

    const detailOnly: RecordAction = {
      id: 'escalate',
      label: 'Escalate',
      on: ['detail'],
      available: row =>
        row.data.status === 'OPEN' ? true : 'Only open orders can escalate',
      run: async () => ({ ok: true }),
    };
    const hiddenDetail: RecordAction = {
      id: 'secret-detail',
      label: 'Hidden Detail',
      on: ['detail'],
      hidden: () => true,
      run: async () => ({ ok: true }),
    };
    const rowOnly: RecordAction = {
      id: 'quick-archive',
      label: 'Quick Archive',
      on: ['row'],
      run: async () => ({ ok: true }),
    };

    const registry = createViewToolRegistry();
    let detailState: {
      openKey: string | null;
      status: 'idle' | 'success';
      record: Record<string, unknown> | null;
      open: () => void;
      close: () => void;
    } = {
      openKey: 'o1',
      status: 'success',
      record: rows[0],
      open: () => {},
      close: () => {},
    };
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec',
      surfaceRole: 'workbench',
      engine,
      runtime,
      declaredActions: [detailOnly, hiddenDetail, rowOnly],
      get detail() {
        return detailState;
      },
    });
    const inspect = createViewEngineTools({ registry }).find(
      tool => tool.name === 'view_inspect',
    )!;
    const signal = new AbortController().signal;

    // Open detail record o1 (status=OPEN): detail-only action appears under actions.detail, available=true
    const out1 = (await inspect.execute(
      { targetId: 'rec', include: ['actions'] },
      { signal },
    )) as ToolJsonObject;
    const actions1 = out1.actions as ToolJsonObject;
    expect(actions1.detail).toEqual({
      rowKey: 'o1',
      actions: [
        expect.objectContaining({
          id: 'escalate',
          label: 'Escalate',
          place: 'detail',
          available: true,
          disabledReason: null,
        }),
      ],
    });
    // Row-only action is in byRow, not in detail; detail-only action is not in byRow
    const byRow1 = actions1.byRow as ToolJsonObject[];
    expect(
      (byRow1[0].actions as ToolJsonObject[]).map(action => action.id),
    ).toEqual(['quick-archive']);

    // Open detail record o2 (status=CLOSED): detail action reports disabledReason
    detailState = {
      openKey: 'o2',
      status: 'success',
      record: rows[1],
      open: () => {},
      close: () => {},
    };
    const out2 = (await inspect.execute(
      { targetId: 'rec', include: ['actions'] },
      { signal },
    )) as ToolJsonObject;
    const actions2 = out2.actions as ToolJsonObject;
    expect(actions2.detail).toEqual({
      rowKey: 'o2',
      actions: [
        expect.objectContaining({
          id: 'escalate',
          place: 'detail',
          available: false,
          disabledReason: 'Only open orders can escalate',
        }),
      ],
    });

    // Closed detail drawer: actions.detail is omitted
    detailState = {
      openKey: null,
      status: 'idle',
      record: null,
      open: () => {},
      close: () => {},
    };
    const outClosed = (await inspect.execute(
      { targetId: 'rec', include: ['actions'] },
      { signal },
    )) as ToolJsonObject;
    expect((outClosed.actions as ToolJsonObject).detail).toBeUndefined();
  });

  it('Box 2: shrinks panelDetail first under the 24 KB budget so a 40-field 20-row panel fits and board lists stay whole', async () => {
    const extraFields = Array.from({ length: 40 }, (_, i) => ({
      name: `col_${i}`,
      label: `Column Field Label Number ${i}`,
      kind: 'string' as const,
      filterable: true,
      sortable: true,
    }));
    const wideDef: DataViewDefinition = {
      kind: 'data',
      id: 'wide',
      source: 'wide',
      title: 'Wide Orders',
      record: { rowKey: 'id', paging: 'paged', layouts: ['table'] },
      fields: [
        { name: 'id', label: 'ID', kind: 'string', sortable: true },
        ...extraFields,
      ],
      views: [
        {
          id: 'table',
          title: 'Wide Table',
          config: recordConfig({
            pageSize: 20,
            table: {
              columns: [
                { field: 'id' },
                ...extraFields.map(field => ({ field: field.name })),
              ],
            },
            card: { title: 'id', fields: [] },
          }),
        },
      ],
    };
    const wideRows = Array.from({ length: 20 }, (_, rowIndex) => {
      const row: Record<string, unknown> = { id: `row-${rowIndex}` };
      for (let i = 0; i < 40; i += 1) {
        row[`col_${i}`] = `value-${rowIndex}-field-${i}-payload-padding`;
      }
      return row;
    });

    const boardDef = {
      id: 'wide-board',
      kind: 'dashboard' as const,
      title: 'Wide Board',
      views: [
        {
          id: 'main',
          title: 'Main',
          config: dashboardConfig({
            fields: [
              { name: 'f1', label: 'Filter 1', kind: 'string' },
              { name: 'f2', label: 'Filter 2', kind: 'string' },
              { name: 'f3', label: 'Filter 3', kind: 'string' },
            ] as DashboardViewConfig['fields'],
            tabs: [
              { id: 't1', title: 'Overview' },
              { id: 't2', title: 'Details' },
              { id: 't3', title: 'Audit' },
            ],
            panels: [
              {
                id: 'p-wide',
                kind: 'view',
                title: 'Wide Panel',
                instanceId: 'system:wide:table',
                tab: 't1',
                bindings: [],
                layout: { x: 0, y: 0, w: 6, h: 4 },
              },
              {
                id: 'p-h1',
                kind: 'heading',
                content: 'Section 1',
                tab: 't1',
                layout: { x: 6, y: 0, w: 6, h: 2 },
              },
              {
                id: 'p-h2',
                kind: 'heading',
                content: 'Section 2',
                tab: 't2',
                layout: { x: 0, y: 0, w: 6, h: 2 },
              },
            ] as DashboardViewConfig['panels'],
          }),
        },
      ],
    };

    const engine = new ViewEngine({
      environment: testEnvironment().environment,
      resources: [
        { definition: wideDef, source: memorySource(wideRows) },
        { definition: boardDef },
      ],
      store: new MemoryViewStore(),
    });
    const board = (await engine.open(
      'system:wide-board:main',
    )) as DashboardRuntime;
    await board.ready();
    expect(board.getSnapshot().issues).toEqual([]);
    const panelRt = board.panelRuntime('p-wide') as RecordViewRuntime;
    await expect.poll(() => panelRt.getSnapshot().query.status).toBe('success');

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'board',
      surfaceRole: 'workbench',
      engine,
      runtime: board,
    });
    const inspect = createViewEngineTools({ registry }).find(
      tool => tool.name === 'view_inspect',
    )!;
    const out = (await inspect.execute(
      {
        targetId: 'board',
        panelId: 'p-wide',
        rowLimit: 20,
      },
      { signal: new AbortController().signal },
    )) as ToolJsonObject;

    expect(out.ok).toBe(true);
    expect(out.outputTruncated).toBe(true);
    expect(jsonByteLength(out)).toBeLessThanOrEqual(24_576);
    // Board's own lists stay whole because panelDetail was shrunk first
    expect((out.filters as unknown[]).length).toBe(3);
    expect((out.tabs as unknown[]).length).toBe(3);
    expect((out.panels as unknown[]).length).toBe(3);
  });

  it('Box 3: view_query filter description documents that omitting mode replaces every condition in force', () => {
    const registry = createViewToolRegistry();
    const queryTool = createViewEngineTools({ registry }).find(
      tool => tool.name === 'view_query',
    )!;
    const filterDesc = String(
      (
        (queryTool.parameters.properties as Record<string, ToolJsonObject>)
          .filter as ToolJsonObject
      ).description,
    );
    expect(filterDesc).toMatch(/without mode.*replaces every condition/i);
    expect(filterDesc).toMatch(/"merge" adds to them/i);
  });
});
