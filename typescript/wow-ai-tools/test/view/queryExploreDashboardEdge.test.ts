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
  AggregationDateUnit,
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
  emptyDashboardConfig,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(aborted = false): ToolCallContext {
  const controller = new AbortController();
  if (aborted) controller.abort();
  return { signal: controller.signal };
}

describe('view_query edge cases (record, analysis, dashboard panelId, presets)', () => {
  it('covers merge filters, column unpin/show, selection remove/clear, detail errors, preset switches, and dashboard panelId query', async () => {
    const def = ordersDefinition({
      fields: [
        ...ordersDefinition().fields.map(f =>
          f.name === 'status'
            ? {
                ...f,
                kind: 'enum' as const,
                options: [
                  { value: 'NEW', label: 'New' },
                  { value: 'PAID', label: 'Paid' },
                ],
              }
            : f,
        ),
        { name: 'createdAt', label: 'Created', kind: 'datetime' },
      ],
      record: {
        rowKey: 'id',
        paging: 'paged',
        layouts: ['table', 'card', 'kanban'],
      },
      analysis: {
        count: true,
        having: true,
        fields: [
          {
            field: 'warehouse',
            groups: [AggregationGroupType.TERMS],
            functions: [],
          },
          {
            field: 'status',
            groups: [AggregationGroupType.TERMS],
            functions: [],
          },
          {
            field: 'amount',
            groups: [],
            functions: [AggregationFunction.SUM, AggregationFunction.AVG],
          },
          {
            field: 'createdAt',
            groups: [AggregationGroupType.DATE_HISTOGRAM],
            dateUnits: [AggregationDateUnit.DAY, AggregationDateUnit.MONTH],
            functions: [],
          },
        ],
      },
      views: [
        {
          id: 'all',
          title: 'All',
          config: recordConfig({
            table: {
              columns: [
                { field: 'id' },
                { field: 'warehouse' },
                { field: 'status' },
                { field: 'amount' },
              ],
            },
          }),
        },
        {
          id: 'ana',
          title: 'Ana',
          config: analysisConfig({ layout: 'chart' }),
        },
      ],
    });
    const rows = [
      {
        id: 'o1',
        warehouse: 'CN',
        status: 'NEW',
        amount: 100,
        createdAt: 1704067200000,
      },
      {
        id: 'o2',
        warehouse: 'US',
        status: 'PAID',
        amount: 200,
        createdAt: 1706745600000,
      },
    ];
    const engine = new ViewEngine({
      resources: [
        { definition: def, source: memorySource(rows) },
        {
          definition: {
            id: 'dash-q',
            title: 'Dash',
            kind: 'dashboard',
            views: [
              { id: 'main', title: 'Main', config: emptyDashboardConfig() },
            ],
          },
        },
      ],
      store: new MemoryViewStore(),
    });
    const recRt = await engine.open('system:orders:all');
    if (recRt.kind !== 'record') throw new Error('expected record');
    const anaRt = await engine.open('system:orders:ana');
    if (anaRt.kind !== 'analysis') throw new Error('expected analysis');
    const boardRt = await engine.open('system:dash-q:main');
    if (boardRt.kind !== 'dashboard') throw new Error('expected dashboard');
    boardRt.setBuilding(true);
    const p1 = boardRt.addPanel({
      kind: 'view',
      instanceId: 'system:orders:all',
      title: 'Panel',
    })!;
    for (let i = 0; i < 20 && !boardRt.panelRuntime(p1); i += 1) {
      await new Promise(resolve => setTimeout(resolve, 5));
    }

    const switchOk = vi.fn(() =>
      Promise.resolve({ ok: true as const, instanceId: 'v1', title: 'V1' }),
    );
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-q',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
      switchView: switchOk,
      detail: {
        openKey: null,
        status: 'idle',
        record: null,
        open: key =>
          Promise.resolve(
            key === 'fail'
              ? { ok: false, message: 'Cannot open' }
              : { ok: true },
          ),
        close: () => {},
      },
    });
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-q',
      surfaceRole: 'embed',
      engine,
      runtime: anaRt,
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-q',
      surfaceRole: 'embed',
      engine,
      runtime: boardRt,
    });

    const tools = createViewEngineTools({ registry, profile: 'readonly' });
    const query = tools.find(t => t.name === 'view_query')!;

    // Aborted
    expect(
      ((await query.execute({}, callCtx(true))) as ToolJsonObject).code,
    ).toBe('aborted');

    // Merge filter (AND then OR), column show/unpin, card layout, selection add/remove/clear
    expect(
      (
        (await query.execute(
          {
            targetId: 'rec-q',
            filter: {
              mode: 'merge',
              op: FilterOperator.AND,
              conditions: [
                {
                  field: 'warehouse',
                  operator: FilterOperator.EQ,
                  value: 'CN',
                },
              ],
            },
            record: {
              columns: { show: ['warehouse'], pin: ['id'], unpin: ['id'] },
              layout: 'card',
              selection: { mode: 'replace', keys: ['o1'] },
            },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await query.execute(
          {
            targetId: 'rec-q',
            filter: {
              mode: 'merge',
              op: FilterOperator.OR,
              conditions: [
                { field: 'status', operator: FilterOperator.EQ, value: 'PAID' },
              ],
            },
            record: { selection: { mode: 'remove', keys: ['o1'] } },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await query.execute(
          { targetId: 'rec-q', record: { selection: { mode: 'clear' } } },
          callCtx(),
        )) as ToolJsonObject
      ).selectionCount,
    ).toBe(0);

    // Detail error paths
    expect(
      (
        (await query.execute(
          { targetId: 'rec-q', record: { detail: { action: 'open' } } },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await query.execute(
          {
            targetId: 'rec-q',
            record: { detail: { action: 'open', rowKey: 'fail' } },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('failed');

    // Search when definition has no search field -> unsupported
    expect(
      (
        (await query.execute(
          { targetId: 'rec-q', search: 'hello' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('unsupported');

    // Preset switch success & unsupported when missing switchView
    expect(
      (
        (await query.execute(
          { targetId: 'rec-q', presetId: 'system:orders:all' },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(switchOk).toHaveBeenCalledWith('system:orders:all');
    expect(
      (
        (await query.execute(
          { targetId: 'ana-q', presetId: 'system:orders:ana' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('unsupported');

    // Dashboard surface rejects view_query with kind_mismatch (use dashboard_control instead)
    expect(
      (
        (await query.execute(
          { targetId: 'dash-q', refresh: true },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('kind_mismatch');

    // Analysis query edge cases: filter, clearFilter, invalid sort, invalid top direction, chart options, having null, top null, validation error
    expect(
      (
        (await query.execute(
          {
            targetId: 'ana-q',
            filter: {
              mode: 'replace',
              op: FilterOperator.AND,
              conditions: [
                {
                  field: 'warehouse',
                  operator: FilterOperator.EQ,
                  value: 'CN',
                },
              ],
            },
            analysis: {
              groups: [
                {
                  type: AggregationGroupType.DATE_HISTOGRAM,
                  field: 'createdAt',
                  alias: 'day',
                  unit: AggregationDateUnit.DAY,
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
              chart: { type: 'line', options: { smooth: true } },
              layout: 'chart',
              having: null,
              top: null,
            },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await query.execute(
          { targetId: 'ana-q', clearFilter: true },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await query.execute(
          {
            targetId: 'ana-q',
            sort: [{ field: 'total', direction: 'sideways' }],
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await query.execute(
          {
            targetId: 'ana-q',
            analysis: {
              top: {
                within: 'day',
                metric: 'total',
                count: 3,
                direction: 'bad',
              },
            },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await query.execute(
          {
            targetId: 'ana-q',
            analysis: {
              groups: [
                {
                  type: AggregationGroupType.TERMS,
                  field: 'nonexistent',
                  alias: 'x',
                },
              ],
              sort: [{ alias: 'total', direction: SortDirection.DESC }],
            },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('validation_failed');

    engine.dispose();
  });
});

describe('view_explore and dashboard_control edge cases', () => {
  it('covers explore error paths, selected CSV export, dashboard panel CSV export, and open_ad_hoc errors', async () => {
    const def = ordersDefinition({
      views: [
        { id: 'all', title: 'All', config: recordConfig() },
        {
          id: 'ana',
          title: 'Ana',
          config: analysisConfig({ layout: 'chart' }),
        },
      ],
    });
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 100 },
          ]),
        },
        {
          definition: {
            id: 'dash-e',
            title: 'Dash',
            kind: 'dashboard',
            views: [
              { id: 'main', title: 'Main', config: emptyDashboardConfig() },
            ],
          },
        },
      ],
      store: new MemoryViewStore(),
    });
    const recRt = await engine.open('system:orders:all');
    if (recRt.kind !== 'record') throw new Error('expected record');
    const anaRt = await engine.open('system:orders:ana');
    if (anaRt.kind !== 'analysis') throw new Error('expected analysis');
    const boardRt = await engine.open('system:dash-e:main');
    if (boardRt.kind !== 'dashboard') throw new Error('expected dashboard');
    boardRt.setBuilding(true);
    const p1 = boardRt.addPanel({
      kind: 'view',
      instanceId: 'system:orders:all',
      title: 'Panel',
    })!;
    for (let i = 0; i < 20 && !boardRt.panelRuntime(p1); i += 1) {
      await new Promise(resolve => setTimeout(resolve, 5));
    }

    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-e',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
    });
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-e',
      surfaceRole: 'embed',
      engine,
      runtime: anaRt,
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-e',
      surfaceRole: 'embed',
      engine,
      runtime: boardRt,
    });

    const tools = createViewEngineTools({ registry, profile: 'analyst' });
    const explore = tools.find(t => t.name === 'view_explore')!;
    const query = tools.find(t => t.name === 'view_query')!;

    // Aborted & unsupported action
    expect(
      (
        (await explore.execute(
          { action: 'back' },
          callCtx(true),
        )) as ToolJsonObject
      ).code,
    ).toBe('aborted');
    expect(
      (
        (await explore.execute(
          { targetId: 'ana-e', action: 'unknown_op' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');

    // Missing handlers -> unsupported
    expect(
      (
        (await explore.execute(
          { targetId: 'rec-e', action: 'back' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('unsupported');
    expect(
      (
        (await explore.execute(
          { targetId: 'rec-e', action: 'to_dashboard' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('unsupported');
    expect(
      (
        (await explore.execute(
          { targetId: 'rec-e', action: 'navigate', navigation: { path: '/x' } },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('unsupported');
    expect(
      (
        (await explore.execute(
          { targetId: 'rec-e', action: 'open_view' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await explore.execute(
          {
            targetId: 'rec-e',
            action: 'open_view',
            navigation: { instanceId: 'system:orders:all' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('unsupported');

    // Export on dashboard without panelId -> unsupported; record & dashboard panelId export succeed
    expect(
      (
        (await explore.execute(
          { targetId: 'dash-e', action: 'export_csv' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('unsupported');
    await query.execute(
      {
        targetId: 'rec-e',
        refresh: true,
        record: { selection: { mode: 'replace', keys: ['o1'] } },
      },
      callCtx(),
    );
    const selCsv = (await explore.execute(
      {
        targetId: 'rec-e',
        action: 'export_csv',
        export: { scope: 'selected', filename: 'custom.csv' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(selCsv.ok).toBe(true);
    expect(selCsv.rowCount).toBe(1);
    expect(selCsv.filename).toBe('custom.csv');

    const panelCsv = (await explore.execute(
      { targetId: 'dash-e', panelId: p1, action: 'export_csv' },
      callCtx(),
    )) as ToolJsonObject;
    expect(panelCsv.ok).toBe(true);

    // Drill errors on non-analysis & missing row/field
    expect(
      (
        (await explore.execute(
          { targetId: 'rec-e', action: 'drill_records' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('kind_mismatch');
    expect(
      (
        (await explore.execute(
          { targetId: 'ana-e', action: 'drill_records' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await explore.execute(
          { targetId: 'ana-e', action: 'focus_group' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await explore.execute(
          { targetId: 'ana-e', action: 'split_by' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await explore.execute(
          { targetId: 'ana-e', action: 'cross_dataset_drill' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');

    // open_ad_hoc: invalid args, invalid definition, valid record & analysis
    expect(
      (
        (await explore.execute(
          { action: 'open_ad_hoc' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await explore.execute(
          {
            action: 'open_ad_hoc',
            targetDefinitionId: 'missing',
            adHoc: { config: recordConfig() as unknown as ToolJsonObject },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('not_found');
    const adHocRec = (await explore.execute(
      {
        action: 'open_ad_hoc',
        adHoc: {
          definitionId: 'orders',
          kind: 'record',
          config: recordConfig() as unknown as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(adHocRec.ok).toBe(true);
    const adHocAna = (await explore.execute(
      {
        action: 'open_ad_hoc',
        adHoc: {
          definitionId: 'orders',
          kind: 'analysis',
          config: analysisConfig({
            layout: 'chart',
          }) as unknown as ToolJsonObject,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(adHocAna.ok).toBe(true);

    engine.dispose();
  });

  it('covers dashboard_control full reading and draft authoring error and mutation matrix', async () => {
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition(),
          source: memorySource([
            { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 100 },
          ]),
        },
        {
          definition: {
            id: 'dash-c',
            title: 'Dash C',
            kind: 'dashboard',
            views: [
              { id: 'main', title: 'Main', config: emptyDashboardConfig() },
            ],
          },
        },
      ],
      store: new MemoryViewStore(),
    });
    const boardRt = await engine.open('system:dash-c:main');
    if (boardRt.kind !== 'dashboard') throw new Error('expected dashboard');

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-c',
      surfaceRole: 'workbench',
      editable: true,
      engine,
      runtime: boardRt,
      openPanelInWorkbench: id => id === 'ok-panel',
    });

    const tools = createViewEngineTools({
      registry,
      profile: 'analyst',
      allowDashboardDraftEdit: true,
    });
    const control = tools.find(t => t.name === 'dashboard_control')!;

    // Aborted & unknown action
    expect(
      (
        (await control.execute(
          { action: 'refresh' },
          callCtx(true),
        )) as ToolJsonObject
      ).code,
    ).toBe('aborted');
    expect(
      (
        (await control.execute(
          { action: 'invalid_action' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');

    // Reading validation errors
    expect(
      (
        (await control.execute(
          { action: 'set_filter' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await control.execute(
          { action: 'set_time_grouping' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await control.execute(
          { action: 'cross_filter' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await control.execute(
          { action: 'brush_span' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await control.execute(
          { action: 'refresh_panel' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await control.execute(
          { action: 'open_panel' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await control.execute(
          { action: 'open_panel', panelId: 'nope' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('not_found');
    expect(
      (
        (await control.execute(
          { action: 'open_panel', panelId: 'ok-panel' },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          { action: 'show_tab', tabId: null },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);

    // Draft authoring full coverage: enter/exit, set_width, add/update/duplicate/remove panel, tabs, filters, undo/redo/revert
    expect(
      (
        (await control.execute(
          { action: 'enter_edit' },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          { action: 'exit_edit' },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          { action: 'set_width', width: 'bad' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await control.execute(
          { action: 'set_width', width: 'full' },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);

    expect(
      (
        (await control.execute(
          { action: 'add_panel' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    const addedP = (await control.execute(
      {
        action: 'add_panel',
        panelSpec: {
          kind: 'view',
          instanceId: 'system:orders:all',
          title: 'Orders',
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(addedP.ok).toBe(true);
    const panelId = addedP.panelId as string;

    const mdP = (await control.execute(
      {
        action: 'add_panel',
        panelSpec: { kind: 'markdown', title: 'Doc', content: 'hi' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(mdP.ok).toBe(true);
    const mdId = mdP.panelId as string;

    expect(
      (
        (await control.execute(
          { action: 'update_panel' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await control.execute(
          {
            action: 'update_panel',
            panelId,
            panelSpec: {
              title: 'Renamed Panel',
              layout: { x: 0, y: 0, w: 12, h: 4 },
              presentation: null,
              click: null,
              instanceId: 'system:orders:all',
            },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          {
            action: 'update_panel',
            panelId: mdId,
            panelSpec: { content: 'updated' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);

    expect(
      (
        (await control.execute(
          { action: 'duplicate_panel' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    const dupP = (await control.execute(
      { action: 'duplicate_panel', panelId },
      callCtx(),
    )) as ToolJsonObject;
    expect(dupP.ok).toBe(true);
    expect(
      (
        (await control.execute(
          { action: 'remove_panel' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await control.execute(
          { action: 'remove_panel', panelId: dupP.duplicatedPanelId as string },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);

    // Tab management
    expect(
      (
        (await control.execute(
          { action: 'manage_tab' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    const tabAdd = (await control.execute(
      { action: 'manage_tab', tabSpec: { op: 'add', title: 'Tab B' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(tabAdd.ok).toBe(true);
    const tabId = tabAdd.tabId as string;
    expect(
      (
        (await control.execute(
          { action: 'manage_tab', tabSpec: { op: 'rename' } },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await control.execute(
          {
            action: 'manage_tab',
            tabSpec: { op: 'rename', tabId, title: 'Tab B2' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          { action: 'manage_tab', tabSpec: { op: 'move', tabId, toIndex: 0 } },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          { action: 'update_panel', panelId: mdId, panelSpec: { tabId } },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          { action: 'manage_tab', tabSpec: { op: 'remove', tabId } },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);

    // Filter management
    expect(
      (
        (await control.execute(
          { action: 'manage_filter' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    const fAdd = (await control.execute(
      {
        action: 'manage_filter',
        filterSpec: { op: 'add', label: 'WH', type: 'text' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(fAdd.ok).toBe(true);
    const fName = fAdd.filterName as string;
    expect(
      (
        (await control.execute(
          { action: 'manage_filter', filterSpec: { op: 'rename' } },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await control.execute(
          {
            action: 'manage_filter',
            filterSpec: { op: 'rename', name: fName, label: 'Warehouse' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          {
            action: 'manage_filter',
            filterSpec: { op: 'retype', name: fName, type: 'text' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          {
            action: 'manage_filter',
            filterSpec: {
              op: 'update',
              name: fName,
              defaultValue: 'CN',
              required: false,
              multiple: true,
            },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          {
            action: 'manage_filter',
            filterSpec: {
              op: 'bind',
              name: fName,
              panelId,
              panelField: 'warehouse',
            },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          {
            action: 'manage_filter',
            filterSpec: { op: 'unbind', name: fName, panelId },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          { action: 'cross_filter', panelId, row: { warehouse: 'CN' } },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          {
            action: 'brush_span',
            panelId,
            filterName: fName,
            row: { warehouse: 'CN' },
            throughRow: { warehouse: 'US' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          {
            action: 'manage_filter',
            filterSpec: { op: 'remove', name: fName },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);

    // Undo, redo; a revert over unsaved changes is refused
    expect(
      ((await control.execute({ action: 'undo' }, callCtx())) as ToolJsonObject)
        .ok,
    ).toBe(true);
    expect(
      ((await control.execute({ action: 'redo' }, callCtx())) as ToolJsonObject)
        .ok,
    ).toBe(true);
    expect(
      (
        (await control.execute(
          { action: 'revert' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('blocked_dirty');

    engine.dispose();
  });
});
