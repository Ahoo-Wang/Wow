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
} from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
  WowCatalogProvider,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
} from '../../src/index.js';
import type {
  AnalysisViewConfig,
  DashboardDefinition,
  DataViewDefinition,
  FieldDefinition,
} from '../../src/model/index.js';
import type { ChartData } from '../../src/analysis/index.js';
import type {
  AnalysisViewRuntime,
  DashboardRuntime,
  RecordViewRuntime,
} from '../../src/runtime/index.js';
import { memorySource } from '../../src/testing/index.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/tools/index.js';
import type { FormToolHandle } from '../../src/tools/types.js';
import { applyOutputBudget } from '../../src/tools/budget.js';
import {
  describeDataDefinition,
  summarizeDefinition,
} from '../../src/tools/catalogSchema.js';
import { extractChartInsights } from '../../src/tools/insights.js';
import { buildRecordActionsSummary } from '../../src/tools/inspectRecordActions.js';
import {
  isSensitiveFieldDefinition,
  redactObjectFields,
  redactRecordCells,
} from '../../src/tools/redact.js';
import {
  ConfirmationSnapshotStore,
  stableFingerprint,
} from '../../src/tools/snapshots.js';
import {
  normalizeSortDirection,
  toToolJson,
  truncateText,
} from '../../src/tools/text.js';
import {
  resolveSurfaceOrError,
  waitForRuntimeQuery,
} from '../../src/tools/wait.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(aborted = false): ToolCallContext {
  const controller = new AbortController();
  if (aborted) controller.abort();
  return { signal: controller.signal };
}

function makeFormHandle(formId: string, open = true): FormToolHandle {
  return {
    formId,
    isOpen: () => open,
    snapshot: () => ({
      formId,
      sessionId: `sess-${formId}`,
      title: `Form ${formId}`,
      mode: 'action',
      risk: 'confirm',
      readOnly: false,
      submitting: false,
      dirty: false,
      dirtyFields: [],
      valid: true,
      submitBlockedReason: null,
      formErrors: [],
      fields: [],
      values: {},
      fieldErrors: {},
    }),
    validate: async () => [],
    prefill: async () => ({
      applied: [],
      skipped: [],
      rejected: [],
      valid: true,
      dirtyFields: [],
      fieldErrors: {},
      formErrors: [],
    }),
    submit: async () => ({ ok: true }),
  };
}

describe('inspectAnalysis, inspectDashboard, inspectForm, inspectRecord, inspectRecordActions, and inspectView coverage', () => {
  it('covers inspectAnalysis elements, filter summaries, totals/overall, drawnIssues, queryError, and no-capability fallback', async () => {
    const def: DataViewDefinition = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'items',
          label: 'Items',
          kind: 'array',
          elements: [{ name: 'sku', label: 'SKU', kind: 'string' }],
        },
      ],
      analysis: {
        count: true,
        fields: [
          {
            field: 'warehouse',
            groups: [AggregationGroupType.TERMS],
            functions: [],
          },
          {
            field: 'amount',
            groups: [],
            functions: [AggregationFunction.SUM],
          },
        ],
        elements: [
          {
            path: 'items',
            aggregations: [
              {
                field: 'sku',
                groups: [AggregationGroupType.TERMS],
                functions: [],
              },
            ],
          },
        ],
      },
      views: [{ id: 'by-wh', title: 'By WH', config: analysisConfig() }],
    });

    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            {
              id: 'o1',
              warehouse: 'WH-1',
              status: 'NEW',
              amount: 10,
              items: [{ sku: 'S1' }],
            },
            {
              id: 'o2',
              warehouse: 'WH-2',
              status: 'PAID',
              amount: 20,
              items: [{ sku: 'S2' }],
            },
            {
              id: 'o3',
              warehouse: 'WH-3',
              status: 'NEW',
              amount: 30,
              items: [{ sku: 'S3' }],
            },
            {
              id: 'o4',
              warehouse: 'WH-4',
              status: 'NEW',
              amount: 40,
              items: [{ sku: 'S4' }],
            },
            {
              id: 'o5',
              warehouse: 'WH-5',
              status: 'NEW',
              amount: 50,
              items: [{ sku: 'S5' }],
            },
            {
              id: 'o6',
              warehouse: 'WH-6',
              status: 'NEW',
              amount: 60,
              items: [{ sku: 'S6' }],
            },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });

    // Unsaved analysis runtime with filter, elements (with element.filter), totals enabled
    const elConfig: AnalysisViewConfig = {
      ...analysisConfig(),
      elements: [
        {
          path: 'items',
          filter: {
            op: 'and',
            children: [{ field: 'sku', operator: 'eq', value: 'S1' }],
          },
        },
      ],
      filter: {
        op: 'and',
        children: [{ field: 'warehouse', operator: 'eq', value: 'WH-1' }],
      },
      groups: [
        {
          field: 'items.sku',
          type: AggregationGroupType.TERMS,
          alias: 'sku',
        },
      ],
      table: { columns: [], totals: true },
    };

    const anaRt = (await engine.open(
      'system:orders:by-wh',
    )) as AnalysisViewRuntime;
    await waitForRuntimeQuery(anaRt, () => anaRt.apply(), {
      signal: new AbortController().signal,
    });

    const registry = createViewToolRegistry();
    const unregAna = registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-rich',
      surfaceRole: 'workbench',
      engine,
      runtime: anaRt,
      listViews: () => [
        {
          id: 'custom-sys-view',
          definitionId: 'orders',
          kind: 'analysis',
          revision: '1',
          title: 'System View',
          scope: 'system',
        },
      ],
    });

    const tools = createViewEngineTools({ registry, maxOutputBytes: 512 });
    const inspect = tools.find(t => t.name === 'view_inspect')!;

    // Also create unsaved analysis with elements + element.filter + applied filter
    const elRt = engine.create('orders', {
      title: 'Unsaved Analysis',
      audience: 'personal',
      config: elConfig,
    }) as AnalysisViewRuntime;
    const unregEl = registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-el',
      surfaceRole: 'workbench',
      engine,
      runtime: elRt,
    });
    const elInsp = (await inspect.execute(
      { targetId: 'ana-el', rowLimit: 20 },
      callCtx(),
    )) as ToolJsonObject;
    expect(elInsp.ok).toBe(true);
    unregEl();
    engine.close(elRt);

    // Inspect saved analysis with system scope view + shrink steps
    const full = (await inspect.execute(
      { targetId: 'ana-rich', rowLimit: 20 },
      callCtx(),
    )) as ToolJsonObject;
    expect(full.ok).toBe(true);
    expect(full.kind).toBe('analysis');

    // Mock snapshot with query.error, totals, overall, drawn result issues, and element without filter
    const baseSnap = anaRt.getSnapshot();
    const origView =
      baseSnap.result?.data.kind === 'analysis'
        ? baseSnap.result.data.view
        : null;
    expect(origView).not.toBeNull();
    const snapSpy = vi.spyOn(anaRt, 'getSnapshot').mockReturnValue({
      ...baseSnap,
      applied: {
        ...baseSnap.applied,
        filter: {
          op: 'and',
          children: [{ field: 'warehouse', operator: 'eq', value: 'WH-1' }],
        },
      },
      draft: {
        ...baseSnap.draft,
        elements: [{ path: 'items' }],
      },
      query: {
        ...baseSnap.query,
        status: 'error',
        error: { code: 'QUERY_TIMEOUT', message: 'timed out' } as never,
      },
      result: {
        ...baseSnap.result!,
        data: {
          kind: 'analysis',
          view: {
            ...origView!,
            totals: { count: 6 },
            overall: { count: 6 },
            rows: [
              { sku: 'A' },
              { sku: 'B' },
              { sku: 'C' },
              { sku: 'D' },
              { sku: 'E' },
              { sku: 'F' },
              { sku: 'G' },
            ],
          },
          issues: [{ severity: 'warning', code: 'analysis.partial', path: [] }],
        },
      },
    } as never);

    const richInspect = createViewEngineTools({
      registry,
      maxOutputBytes: 600,
    }).find(t => t.name === 'view_inspect')!;
    const withErrorAndIssues = (await richInspect.execute(
      { targetId: 'ana-rich', include: ['schema', 'data', 'insights'] },
      callCtx(),
    )) as ToolJsonObject;
    expect(withErrorAndIssues.ok).toBe(true);
    expect(withErrorAndIssues.queryError).toBe('QUERY_TIMEOUT');
    // Also test analysis shrink step 2 returning null when rows.length <= 5
    const anaSmallRes = (await richInspect.execute(
      { targetId: 'ana-rich', rowLimit: 2, include: ['schema', 'data'] },
      callCtx(),
    )) as ToolJsonObject;
    expect(anaSmallRes.ok).toBe(true);
    snapSpy.mockRestore();

    // Test def.analysis === undefined (scope === null) with draft.elements present (covers L70)
    const elSnap = anaRt.getSnapshot();
    const elSnapSpy = vi.spyOn(anaRt, 'getSnapshot').mockReturnValue({
      ...elSnap,
      draft: { ...elSnap.draft, elements: [{ path: 'items' }] },
    });
    const defSpy = vi.spyOn(anaRt, 'definition', 'get').mockReturnValue({
      ...def,
      analysis: undefined,
    });
    const noCapInspect = (await inspect.execute(
      { targetId: 'ana-rich', include: ['schema', 'data'] },
      callCtx(),
    )) as ToolJsonObject;
    expect(noCapInspect.ok).toBe(true);
    defSpy.mockRestore();
    elSnapSpy.mockRestore();

    // Test capability.elementsChain where el.path is not in fieldsByName + fieldOptions missing fieldDef (L138-139)
    const defSpy2 = vi.spyOn(anaRt, 'definition', 'get').mockReturnValue({
      ...def,
      analysis: {
        ...def.analysis!,
        fields: [
          ...def.analysis!.fields,
          {
            field: 'ghost_field',
            groups: [AggregationGroupType.TERMS],
            functions: [],
          },
        ],
        elements: [
          {
            path: 'unlisted_path',
            aggregations: [],
          },
        ],
      },
    });
    const unlistedEl = (await inspect.execute(
      { targetId: 'ana-rich', include: ['schema'] },
      callCtx(),
    )) as ToolJsonObject;
    expect(unlistedEl.ok).toBe(true);
    defSpy2.mockRestore();

    unregAna();
    engine.close(anaRt);
    engine.dispose();
  });

  it('covers inspectRecord (appliedFilterSummary, summaries, sort, queryError, unknown kind, kanban fallback, shrink steps) and inspectRecordActions', async () => {
    const def = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'priority',
          label: 'Priority',
          kind: 'string',
          options: [{ value: 'high', label: 'High' }],
        },
        {
          name: 'localRef',
          label: 'Local Ref',
          kind: 'reference',
        },
      ],
      views: [
        {
          id: 'all',
          title: 'All',
          config: recordConfig({
            filter: {
              op: 'and',
              children: [{ field: 'status', operator: 'eq', value: 'NEW' }],
            },
            sort: [{ field: 'amount', direction: 'desc' }],
            summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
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
      ],
    });

    const rows = Array.from({ length: 8 }, (_, idx) => ({
      id: `o${idx + 1}`,
      warehouse: `WH-${idx + 1}`,
      status: 'NEW',
      amount: (idx + 1) * 10,
      priority: 'high',
    }));

    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource(rows) }],
      store: new MemoryViewStore(),
    });

    const recRt = (await engine.open('system:orders:all')) as RecordViewRuntime;
    await waitForRuntimeQuery(recRt, () => recRt.apply(), {
      signal: new AbortController().signal,
    });

    const registry = createViewToolRegistry();
    // Test resolveSurfaceOrError failing in view_inspect when no surface registered
    const inspectTool = createViewEngineTools({
      registry,
      maxOutputBytes: 700,
    }).find(t => t.name === 'view_inspect')!;
    const missingSurf = (await inspectTool.execute(
      { targetId: 'nope' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingSurf.ok).toBe(false);
    expect(missingSurf.code).toBe('not_found');

    const unregRec = registry.registerSurface({
      kind: 'record',
      targetId: 'rec-full',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
    });

    // Large payload (> 5 rows) under tight budget triggers INSPECT_SHRINK_STEPS[0]
    const shrunkRec = (await inspectTool.execute(
      {
        targetId: 'rec-full',
        rowLimit: 8,
        actionRowKeys: ['o1', 999],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(shrunkRec.ok).toBe(true);
    expect(shrunkRec.outputTruncated).toBe(true);

    // Small row count (<= 5 rows) with tight budget (maxOutputBytes: 512) triggers step 0 returning null (L170), then drops fields
    const tinyBudgetInspect = createViewEngineTools({
      registry,
      maxOutputBytes: 512,
    }).find(t => t.name === 'view_inspect')!;
    const smallRec = (await tinyBudgetInspect.execute(
      { rowLimit: 2 },
      callCtx(),
    )) as ToolJsonObject;
    expect(smallRec.ok).toBe(true);

    // Inspect with null result + actionProvider (covers inspectRecord L191) and paged view missing total/pages (L91, L93)
    const snap = recRt.getSnapshot();
    const recData =
      snap.result?.data.kind === 'record' ? snap.result.data : null;
    expect(recData).not.toBeNull();
    const nullResSpy = vi.spyOn(recRt, 'getSnapshot').mockReturnValue({
      ...snap,
      result: null,
    });
    const unregAct = registry.registerSurface({
      kind: 'record',
      targetId: 'rec-null-res',
      surfaceRole: 'modal',
      engine,
      runtime: recRt,
      actionProvider: { listGlobalActions: () => [] },
    });
    expect(
      (
        (await tinyBudgetInspect.execute(
          { targetId: 'rec-null-res', include: ['actions'] },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    unregAct();
    nullResSpy.mockRestore();

    const snapSpy = vi.spyOn(recRt, 'getSnapshot').mockReturnValue({
      ...snap,
      draft: {
        ...snap.draft,
        layout: 'kanban',
        kanban: undefined,
      },
      query: {
        ...snap.query,
        status: 'error',
        error: { code: 'REC_FAIL', message: 'failed' } as never,
      },
      result: {
        ...snap.result!,
        data: {
          ...recData!,
          summaries: {
            over: 'page',
            cells: {
              amount: { function: AggregationFunction.SUM, value: 360 },
            },
          },
          view: {
            ...recData!.view,
            paging: {
              mode: 'paged',
              index: 1,
              size: 20,
              hasNext: false,
            },
            lanes: [{ id: 'lane1', label: '', total: 1, rows: [], next: null }],
          },
        },
      },
    } as never);
    const origGetKind = recRt.kinds.get.bind(recRt.kinds);
    const kindSpy = vi
      .spyOn(recRt.kinds, 'get')
      .mockImplementation(k => (k === 'string' ? undefined : origGetKind(k)));
    const recErrRes = (await createViewEngineTools({ registry })
      .find(t => t.name === 'view_inspect')!
      .execute({ targetId: 'rec-full' }, callCtx())) as ToolJsonObject;
    expect(recErrRes.ok).toBe(true);
    expect(recErrRes.queryError).toBe('REC_FAIL');
    snapSpy.mockRestore();
    kindSpy.mockRestore();

    // inspectRecordActions: form + choiceOf (both choice and multi-field), bulk refusal, missing actionRowKeys
    const actionsOut = buildRecordActionsSummary({
      declaredActions: [
        {
          id: 'move',
          label: 'Move',
          on: ['row', 'bulk'],
          moves: 'status',
          form: {
            status: {
              label: 'Status',
              options: [{ value: 'PAID', label: 'Paid' }],
            },
          },
          available: () => false,
          run: async () => {},
        },
        {
          id: 'edit',
          label: 'Edit',
          on: ['row', 'bulk'],
          form: {
            a: { label: 'A' },
            b: { label: 'B' },
          },
          run: async () => {},
        },
      ] as never,
      allRows: [{ key: 'o1', data: { id: 'o1', status: 'NEW' } }],
      selectedKeys: ['o1'],
      actionRowKeys: ['o1', 'missing-row-key'],
      now: new Date(),
      resolver: () => undefined,
    });
    expect(actionsOut.byRow).toHaveLength(1);
    expect(actionsOut.bulk).toHaveLength(2);
    expect(actionsOut.bulk[0].available).toBe(false);
    expect(actionsOut.bulk[0].hasForm).toBe(false);
    expect(actionsOut.bulk[1].hasForm).toBe(true);

    unregRec();
    engine.dispose();
  });

  it('covers inspectDashboard panel states (image without alt, error issue, owned panel without runtime, grouping taken/kept, omit panels, analysis panelDetail) and inspectForm not_found with available forms', async () => {
    const def = ordersDefinition({
      views: [
        { id: 'all', title: 'All', config: recordConfig() },
        { id: 'by-wh', title: 'By WH', config: analysisConfig() },
      ],
    });
    const boardDef: DashboardDefinition = {
      id: 'dash-insp',
      kind: 'dashboard',
      title: 'Inspect Board',
      views: [
        {
          id: 'main',
          title: 'Main',
          config: {
            ...emptyDashboardConfig(),
            timeGrouping: {
              units: [AggregationDateUnit.DAY, AggregationDateUnit.MONTH],
              default: AggregationDateUnit.DAY,
            },
          },
        },
      ],
    };

    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            { id: 'o1', warehouse: 'WH-1', status: 'NEW', amount: 10 },
          ]),
        },
        { definition: boardDef },
      ],
      store: new MemoryViewStore(),
    });

    const dash = (await engine.open(
      'system:dash-insp:main',
    )) as DashboardRuntime;
    dash.setBuilding(true);
    const pAnaId = dash.addPanel({
      kind: 'view',
      instanceId: 'system:orders:by-wh',
      title: 'Analysis Panel',
    })!;
    const pRecId = dash.addPanel({
      kind: 'view',
      instanceId: 'system:orders:all',
      title: 'Record Panel',
    })!;
    dash.addPanel({
      kind: 'image',
      src: 'https://example.com/pic.png',
    });
    dash.setBuilding(false);

    await vi.waitFor(() => {
      expect(dash.panelRuntime(pAnaId)?.kind).toBe('analysis');
      expect(dash.panelRuntime(pRecId)?.kind).toBe('record');
    });
    await (dash.panelRuntime(pAnaId) as AnalysisViewRuntime).apply();
    await (dash.panelRuntime(pRecId) as RecordViewRuntime).apply();

    const registry = createViewToolRegistry();
    const unregDash = registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-1',
      surfaceRole: 'workbench',
      engine,
      runtime: dash,
    });

    const inspect = createViewEngineTools({ registry }).find(
      t => t.name === 'view_inspect',
    )!;

    // 1. Inspect dashboard with analysis panelId & record panelId (covers inspectView L323 both branches)
    const dashNoPanels = (await inspect.execute(
      {
        targetId: 'dash-1',
        panelId: pAnaId,
        include: ['schema', 'data'],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashNoPanels.ok).toBe(true);
    expect(dashNoPanels.panels).toBeUndefined();
    expect(dashNoPanels.panelDetail).toBeDefined();

    const dashRecPanel = (await inspect.execute(
      {
        targetId: 'dash-1',
        panelId: pRecId,
        include: ['data'],
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashRecPanel.ok).toBe(true);
    expect((dashRecPanel.panelDetail as ToolJsonObject).kind).toBe('record');

    // 2. Mock dashboard snapshot with error issue panel, owned panel with no runtime, grouping taken/kept, and unknown filter kind
    const baseDashSnap = dash.getSnapshot();
    const snapSpy = vi.spyOn(dash, 'getSnapshot').mockReturnValue({
      ...baseDashSnap,
      draft: {
        ...baseDashSnap.draft,
        timeGrouping: {
          units: [AggregationDateUnit.DAY, AggregationDateUnit.MONTH],
        },
        fields: [
          {
            name: 'custom',
            label: 'Custom',
            kind: 'unknown_kind_xyz' as never,
          },
        ],
      },
      filters: {
        ...baseDashSnap.filters,
        unit: undefined,
      },
      panels: [
        ...baseDashSnap.panels,
        {
          id: 'p-err',
          tab: null,
          waiting: false,
          issues: [{ severity: 'error', code: 'panel.broken', path: [] }],
          runtime: undefined,
          grouping: 'taken',
          panel: {
            id: 'p-err',
            kind: 'view',
            owned: { definitionId: 'orders', config: recordConfig() },
            layout: { x: 0, y: 0, w: 6, h: 4 },
            bindings: [],
          },
        },
        {
          id: 'p-kept',
          tab: null,
          waiting: false,
          issues: [],
          runtime: undefined,
          grouping: 'kept',
          panel: {
            id: 'p-kept',
            kind: 'view',
            instanceId: 'system:orders:all',
            layout: { x: 6, y: 0, w: 6, h: 4 },
            bindings: [],
          },
        },
      ],
    } as never);

    const dashPanelsRes = (await inspect.execute(
      { targetId: 'dash-1', include: ['panels'] },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashPanelsRes.ok).toBe(true);
    const panelsArr = dashPanelsRes.panels as ToolJsonObject[];
    expect(panelsArr.find(p => p.id === 'p-err')?.status).toBe('error');
    expect(panelsArr.find(p => p.id === 'p-err')?.grouping).toBe('taken');
    expect(panelsArr.find(p => p.id === 'p-kept')?.grouping).toBe('kept');
    snapSpy.mockRestore();

    unregDash();

    // 3. inspectForm: formId not_found while another open form exists -> lists available openForms
    const unregForm = registry.registerForm(makeFormHandle('open-1', true));
    const formInspect = createViewEngineTools({ registry }).find(
      t => t.name === 'form_inspect',
    )!;
    const missingForm = (await formInspect.execute(
      { formId: 'does-not-exist' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingForm.ok).toBe(false);
    expect(missingForm.code).toBe('not_found');
    expect(missingForm.openForms).toEqual([
      { formId: 'open-1', title: 'Form open-1' },
    ]);
    unregForm();

    engine.dispose();
  });
});

describe('catalog, catalogSchema, budget, insights, redact, registry, snapshots, text, and wait coverage', () => {
  it('covers catalog and catalogSchema edge branches', async () => {
    const def = ordersDefinition({
      recordNoun: 'Order',
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'tier',
          label: 'Tier',
          kind: 'string',
          options: [{ value: 'gold', label: 'Gold' }],
        },
      ],
      views: [
        { id: 'all', title: 'All', config: recordConfig() },
        { id: 'second', title: 'Second', config: recordConfig() },
      ],
    });
    const dashDef: DashboardDefinition = {
      id: 'board-1',
      kind: 'dashboard',
      title: 'Main Board',
    };

    const engine = new ViewEngine({
      resources: [
        { definition: def, source: memorySource([]) },
        { definition: dashDef },
      ],
      store: new MemoryViewStore(),
    });

    // catalogSchema direct edge cases: undefined views/metrics/record/analysis/access, unknown field kind
    const dashSummary = summarizeDefinition(dashDef);
    expect(dashSummary.systemViewCount).toBe(0);

    const minDataDef: DataViewDefinition = {
      id: 'minimal',
      title: 'Minimal',
      kind: 'data',
      source: 'minimal',
      recordNoun: 'Item',
      fields: [
        {
          name: 'f1',
          label: 'F1',
          kind: 'unknown_kind_abc' as never,
          options: [{ value: 'v1', label: 'V1' }],
        },
      ],
    };
    expect(summarizeDefinition(minDataDef).metricCount).toBe(0);
    const minDesc = describeDataDefinition(minDataDef, engine);
    expect(minDesc.record).toBeNull();
    expect(minDesc.analysis).toBeNull();
    expect(minDesc.access).toBeNull();
    expect(minDesc.metrics).toEqual([]);
    expect(minDesc.systemViews).toEqual([]);

    // catalog.ts: findEngine from active surface (no host engine) & from surfaces[0] when ambiguous
    const registry = createViewToolRegistry();
    const recRt = (await engine.open('system:orders:all')) as RecordViewRuntime;
    const unregS1 = registry.registerSurface({
      kind: 'record',
      targetId: 's1',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
    });

    const provider: WowCatalogProvider = {
      listCatalog: vi.fn(async () => ({ ok: true, items: [] })),
      describeModel: vi.fn(async () => ({ ok: true, model: 'orders' })),
      describeCommand: vi.fn(async () => ({ ok: true, command: 'create' })),
      listRoutes: vi.fn(async () => ({ ok: true, routes: [] })),
    };

    const catalog = createViewEngineTools({
      registry,
      catalogProvider: provider,
    }).find(t => t.name === 'catalog_discover')!;

    // findEngine via resolved surface + scope='dashboards' + whitespace keyword
    const dashList = (await catalog.execute(
      { action: 'list', scope: 'dashboards', keyword: '   ', limit: 1 },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashList.ok).toBe(true);
    expect((dashList.dashboards as unknown[]).length).toBe(1);

    // Ambiguous surfaces -> findEngine falls back to surfaces[0]?.binding.engine
    const unregS2 = registry.registerSurface({
      kind: 'record',
      targetId: 's2',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
    });
    const ambigList = (await catalog.execute(
      {
        action: 'list',
        scope: 'views',
        definitionId: 'nonexistent-def',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(ambigList.ok).toBe(true);
    expect(ambigList.views).toEqual([]);

    // scope='views' with limit=1 (hits inner & outer break) and keyword mismatch
    const viewsLimit = (await catalog.execute(
      {
        action: 'list',
        scope: 'views',
        keyword: 'Second',
        limit: 1,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(viewsLimit.ok).toBe(true);
    expect((viewsLimit.views as unknown[]).length).toBe(1);

    // datasets without tags & description, plus service/context/tag passed to protocol
    registry.setHostContext({
      listDatasets: async () => [{ id: 'ds1', title: 'DS 1' }],
    });
    const protoList = (await catalog.execute(
      {
        action: 'list',
        service: 'svc-a',
        context: 'sales',
        tag: 'finance',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(protoList.ok).toBe(true);

    // view_schema missing definitionId, and dashboard with no views
    expect(
      (
        (await catalog.execute(
          { action: 'view_schema' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await catalog.execute(
          { action: 'view_schema', definitionId: 'board-1' },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);

    // model_descriptor missing model, with service, and throwing non-Error
    expect(
      (
        (await catalog.execute(
          { action: 'model_descriptor' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await catalog.execute(
          {
            action: 'model_descriptor',
            model: { kind: 'snapshot', context: 'sales', name: 'order' },
            service: 'svc-a',
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    vi.mocked(provider.describeModel).mockRejectedValueOnce('raw-model-err');
    expect(
      (
        (await catalog.execute(
          {
            action: 'model_descriptor',
            model: { kind: 'snapshot', context: 'sales', name: 'order' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).message,
    ).toBe('raw-model-err');

    // command_schema missing command, with service, and throwing non-Error
    expect(
      (
        (await catalog.execute(
          { action: 'command_schema' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await catalog.execute(
          {
            action: 'command_schema',
            command: 'sales.CreateOrder',
            service: 'svc-a',
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    vi.mocked(provider.describeCommand).mockRejectedValueOnce('raw-cmd-err');
    expect(
      (
        (await catalog.execute(
          { action: 'command_schema', command: 'sales.CreateOrder' },
          callCtx(),
        )) as ToolJsonObject
      ).message,
    ).toBe('raw-cmd-err');

    // routes with service & context, and throwing non-Error
    expect(
      (
        (await catalog.execute(
          { action: 'routes', service: 'svc-a', context: 'sales' },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    vi.mocked(provider.listRoutes).mockRejectedValueOnce('raw-route-err');
    expect(
      (
        (await catalog.execute(
          { action: 'routes' },
          callCtx(),
        )) as ToolJsonObject
      ).message,
    ).toBe('raw-route-err');

    // list throwing non-Error & non-string action
    vi.mocked(provider.listCatalog).mockRejectedValueOnce('raw-list-err');
    expect(
      ((await catalog.execute({ action: 'list' }, callCtx())) as ToolJsonObject)
        .message,
    ).toBe('raw-list-err');
    expect(
      (
        (await catalog.execute(
          { action: 123 as unknown as string },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');

    unregS1();
    unregS2();
    engine.dispose();
  });

  it('covers budget, insights, redact, registry, snapshots, text, and wait edge branches', async () => {
    // 1. budget.ts: step 1 shrinks below limit -> loop breaks before step 2 and returns truncated: true
    const step2 = vi.fn(() => null);
    const bigPayload: ToolJsonObject = {
      ok: true,
      blob: 'x'.repeat(800),
    };
    const budgeted = applyOutputBudget(bigPayload, 512, [
      cur => ({ ...cur, blob: 'ok' }),
      step2,
    ]);
    expect(budgeted.outputTruncated).toBe(true);
    expect(step2).not.toHaveBeenCalled();

    // 2. insights.ts edge branches across chart types
    const cartesian = extractChartInsights({
      type: 'cartesian',
      chart: 'line',
      points: [],
      series: [{ key: 's1', label: 'S1', metric: 'm1' }],
      derived: [{ kind: 'trend', metric: 'm1', values: [null, Number.NaN] }],
    } as unknown as ChartData)!;
    expect(
      (cartesian.derivedSummaries as ToolJsonObject[])[0].first,
    ).toBeNull();
    expect((cartesian.derivedSummaries as ToolJsonObject[])[0].last).toBeNull();

    const heatmap = extractChartInsights({
      type: 'heatmap',
      xs: ['x1', 'x2'],
      ys: ['y1'],
      cells: [[5, 10]],
    } as unknown as ChartData)!;
    expect((heatmap.topCells as { value: number }[])[0].value).toBe(10);

    const funnel = extractChartInsights({
      type: 'funnel',
      stages: [{ label: 'Visit', value: 100 }],
      largestDrop: 99,
    } as unknown as ChartData)!;
    expect(funnel.largestDropStage).toBeNull();

    const funnelNoDrop = extractChartInsights({
      type: 'funnel',
      stages: [{ label: 'Visit', value: 100 }],
    } as unknown as ChartData)!;
    expect(funnelNoDrop.largestDropIndex).toBeNull();

    const gauge = extractChartInsights({
      type: 'gauge',
      value: 50,
      min: 0,
      max: 100,
    } as unknown as ChartData)!;
    expect(gauge.target).toBeNull();
    expect(gauge.reached).toBeNull();

    const pieZero = extractChartInsights({
      type: 'pie',
      slices: [{ category: 'A', value: 0 }],
    } as unknown as ChartData)!;
    expect((pieZero.topSlices as ToolJsonObject[])[0].share).toBeNull();

    const waterfall = extractChartInsights({
      type: 'waterfall',
      steps: [],
    } as unknown as ChartData)!;
    expect(waterfall.total).toBeNull();

    const boxplot = extractChartInsights({
      type: 'boxplot',
      boxes: [],
    } as unknown as ChartData)!;
    expect(boxplot.approximate).toBe(false);

    const candle = extractChartInsights({
      type: 'candlestick',
      candles: [],
    } as unknown as ChartData)!;
    expect(candle.latest).toBeNull();

    const calendar = extractChartInsights({
      type: 'calendar',
      days: [],
      years: [2026],
    } as unknown as ChartData)!;
    expect(calendar.min).toBeNull();
    expect(calendar.max).toBeNull();

    // 3. redact.ts: empty fallbackName, empty sensitive record cell & nested object field
    expect(isSensitiveFieldDefinition(undefined)).toBe(false);
    const piiFields = new Map<string, FieldDefinition>([
      [
        'ssn',
        {
          name: 'ssn',
          label: 'SSN',
          kind: 'string',
          sensitivity: { level: 'pii', comparable: false },
        },
      ],
    ]);
    expect(redactRecordCells({ ssn: '' }, piiFields)).toEqual({ ssn: null });
    expect(redactObjectFields({ user: { ssn: '' } }, piiFields)).toEqual({
      user: { ssn: null },
    });

    // 4. registry.ts: updateSurface/updateForm/focusForm on missing ids, stale form unreg, two focused top-tier surfaces, ambiguous resolveSurfaceOrError
    let regClock = 1000;
    const reg = createViewToolRegistry({ now: () => (regClock += 10) });
    const def = ordersDefinition();
    const eng = new ViewEngine({
      resources: [{ definition: def, source: memorySource([]) }],
      store: new MemoryViewStore(),
    });
    const rt = (await eng.open('system:orders:all')) as RecordViewRuntime;

    reg.updateSurface({
      kind: 'record',
      targetId: 'missing-surface',
      surfaceRole: 'workbench',
      engine: eng,
      runtime: rt,
    });
    reg.updateForm(makeFormHandle('missing-form'));
    reg.focusForm('missing-form');

    // Stale form unregister no-op when replaced by newer registration
    const unregOldForm = reg.registerForm(makeFormHandle('f1'));
    const unregNewForm = reg.registerForm(makeFormHandle('f1'));
    unregOldForm();
    expect(reg.resolveForm('f1').status).toBe('ok');
    unregNewForm();

    // Two top-tier surfaces: first ambiguous (covers wait.ts L194-208), then both focused (covers registry.ts L226)
    const unregA = reg.registerSurface({
      kind: 'record',
      targetId: 'a',
      surfaceRole: 'workbench',
      engine: eng,
      runtime: rt,
    });
    const unregB = reg.registerSurface({
      kind: 'record',
      targetId: 'b',
      surfaceRole: 'workbench',
      engine: eng,
      runtime: rt,
    });
    const ambigErr = resolveSurfaceOrError(reg, undefined);
    expect(ambigErr.ok).toBe(false);
    if (!ambigErr.ok) {
      expect(ambigErr.error.code).toBe('ambiguous');
      expect((ambigErr.error.candidates as unknown[]).length).toBe(2);
    }
    reg.focusSurface('a');
    reg.focusSurface('b');
    const resolvedFocused = reg.resolveSurface();
    expect(resolvedFocused.status).toBe('ok');
    if (resolvedFocused.status === 'ok') {
      expect(resolvedFocused.entry.targetId).toBe('b');
    }
    unregA();
    unregB();

    // 5. snapshots.ts: aborted signal set, negative maxEntries break, take expiring between prune & return, undefined key in stableFingerprint
    const abortedCtrl = new AbortController();
    abortedCtrl.abort();
    const snapStore = new ConfirmationSnapshotStore<string>({ maxEntries: -1 });
    snapStore.set('k1', 'v1', abortedCtrl.signal);
    expect(snapStore.size).toBe(0);
    snapStore.set('k2', 'v2');
    expect(snapStore.size).toBe(0);

    // In take(): pruneExpired checks expiresAt < now (110 < 110 false), then line 83 checks expiresAt >= now (110 >= 120 false)
    let calls = 0;
    const expiryStore2 = new ConfirmationSnapshotStore<string>({
      ttlMs: 10,
      now: () => {
        calls += 1;
        if (calls === 1) return 100; // set -> pruneExpired
        if (calls === 2) return 100; // set -> expiresAt = 110
        if (calls === 3) return 110; // take -> pruneExpired (110 < 110 false)
        return 120; // take -> L83 (110 >= 120 false)
      },
    });
    expiryStore2.set('k3', 'v3');
    expect(expiryStore2.take('k3')).toBeUndefined();

    expect(stableFingerprint({ b: 2, a: 1, skip: undefined })).toBe(
      '{"a":1,"b":2}',
    );

    // 6. text.ts: non-string sort direction, depth > 24, invalid Date, truncateText maxChars <= 1
    expect(normalizeSortDirection(42)).toBeNull();
    let deep: Record<string, unknown> = { leaf: true };
    for (let i = 0; i < 26; i += 1) deep = { child: deep };
    expect(JSON.stringify(toToolJson(deep))).toContain('[depth_limit]');
    expect(toToolJson(new Date('not-a-date'))).toBeNull();
    expect(truncateText('hello', 1)).toBe('h');

    // 7. wait.ts: non-quiet no-op trigger microtask, quiet no-op trigger microtask, immediate sync finish inside subscribe
    const fakeState = {
      query: { status: 'idle', requestId: 1 },
      result: null,
    } as never;
    const fakeRt = {
      getSnapshot: () => fakeState,
      subscribe: () => () => {},
    };
    const noopRes = await waitForRuntimeQuery(fakeRt, () => {}, {
      signal: new AbortController().signal,
      quiet: false,
      timeoutMs: 500,
    });
    expect(noopRes).toBe(fakeState);

    const noopQuiet = await waitForRuntimeQuery(fakeRt, () => {}, {
      signal: new AbortController().signal,
      quiet: true,
      timeoutMs: 500,
    });
    expect(noopQuiet).toBe(fakeState);

    // Immediate error during subscribe triggers initial no-op unsubscribe
    const errState = {
      query: { status: 'error', requestId: 2 },
      result: null,
    } as never;
    const syncErrRt = {
      getSnapshot: () => errState,
      subscribe: (cb: () => void) => {
        cb();
        return () => {};
      },
    };
    const syncErrRes = await waitForRuntimeQuery(syncErrRt, () => {}, {
      signal: new AbortController().signal,
      timeoutMs: 500,
    });
    expect(syncErrRes).toBe(errState);

    eng.dispose();
  });
});
