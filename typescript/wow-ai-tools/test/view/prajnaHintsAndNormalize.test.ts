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

import { AggregationFunction as AggregationFunctions } from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi } from 'vitest';
import {
  type AnalysisViewConfig,
  type DashboardDefinition,
  type DataViewDefinition,
} from '@ahoo-wang/wow-view-engine';
import {
  AggregationGroupTypes,
  AggregationMetricTypes,
} from '../../src/view/wire.js';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
  type AnalysisViewRuntime,
  type DashboardRuntime,
  type RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
  type AnalysisSurfaceBinding,
  type DashboardSurfaceBinding,
  type RecordSurfaceBinding,
} from '../../src/view/index.js';
import { normalizeAdHocConfig } from '../../src/view/normalizeConfig.js';
import {
  buildAdHocValidationError,
  validationIssueHint,
} from '../../src/view/normalizeDateValue.js';
import { rankClosestNames, toolError } from '../../src/view/text.js';
import { resolveSurfaceOrError } from '../../src/view/wait.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function createTestDataDef(): DataViewDefinition {
  const base = ordersDefinition();
  return ordersDefinition({
    id: 'trade-orders',
    title: 'Trade Orders',
    fields: [
      ...base.fields,
      { name: 'ownerId', label: 'Sales Owner', kind: 'string', sortable: true },
    ],
    analysis: {
      count: true,
      expressions: true,
      having: true,
      fields: [
        {
          field: 'status',
          groups: [AggregationGroupTypes.TERMS],
          functions: [],
        },
        {
          field: 'amount',
          groups: [AggregationGroupTypes.HISTOGRAM],
          functions: [AggregationFunctions.SUM, AggregationFunctions.AVG],
        },
      ],
    },
    views: [
      {
        id: 'sales-owner-ranking',
        title: 'Sales Owner Ranking',
        config: analysisConfig({
          groups: [
            {
              type: AggregationGroupTypes.TERMS,
              field: 'status',
              alias: 'status',
            },
          ],
          metrics: [{ type: AggregationMetricTypes.COUNT, alias: 'cnt' }],
          chart: {
            type: 'bar',
            cartesian: { x: 'status', series: [{ metric: 'cnt' }] },
          },
        }),
      },
    ],
  });
}

function createTestDashboardDef(): DashboardDefinition {
  return {
    id: 'sales-dashboard',
    kind: 'dashboard',
    title: 'Sales Dashboard',
    views: [
      {
        id: 'overview',
        title: 'Overview',
        config: emptyDashboardConfig(),
      },
    ],
  };
}

describe('Prajna live-test LLM hints & normalization hardening', () => {
  it('normalizes partial table, top, and chart in open_ad_hoc and returns crisp analysis/table hints on validation failure', async () => {
    const def = createTestDataDef();
    const source = memorySource([
      {
        id: '1',
        status: 'paid',
        ownerId: 'u1',
        amount: 100,
        createdAt: '2026-09-17T00:00:00Z',
      },
      {
        id: '2',
        status: 'open',
        ownerId: 'u2',
        amount: 200,
        createdAt: '2026-09-18T00:00:00Z',
      },
    ]);
    const engine = new ViewEngine({
      resources: [{ definition: def, source }],
      store: new MemoryViewStore(),
    });

    // 1. table: null, top: null, chart: null -> defaults cleanly
    const normalizedNulls = normalizeAdHocConfig(
      def,
      engine.limits,
      'analysis',
      {
        groups: [
          {
            type: AggregationGroupTypes.TERMS,
            field: 'status',
            alias: 'status',
          },
        ],
        metrics: [{ type: AggregationMetricTypes.COUNT, alias: 'cnt' }],
        table: null,
        top: null,
        chart: null,
      },
    ) as AnalysisViewConfig;
    expect(normalizedNulls.table).toEqual({ columns: [] });
    expect(normalizedNulls.top).toBeUndefined();
    expect(normalizedNulls.chart).toBeDefined();

    // 2. table.columns as string[] and chart: { type: 'bar', cartesian: null } -> derives cartesian & object columns
    const normalizedPartial = normalizeAdHocConfig(
      def,
      engine.limits,
      'analysis',
      {
        groups: [
          {
            type: AggregationGroupTypes.TERMS,
            field: 'status',
            alias: 'status',
          },
        ],
        metrics: [{ type: AggregationMetricTypes.COUNT, alias: 'cnt' }],
        table: { columns: ['status', 'cnt', { alias: 'extra' }] },
        chart: { type: 'bar', cartesian: null },
      },
    ) as AnalysisViewConfig;
    expect(normalizedPartial.table.columns).toEqual([
      { alias: 'status' },
      { alias: 'cnt' },
      { alias: 'extra' },
    ]);
    expect(normalizedPartial.chart.type).toBe('bar');
    expect(normalizedPartial.chart.cartesian).toBeDefined();

    // 3. table.columns: null -> []
    const normalizedNullCols = normalizeAdHocConfig(
      def,
      engine.limits,
      'analysis',
      {
        table: { columns: null },
        chart: { type: 'bar' },
      },
    ) as AnalysisViewConfig;
    expect(normalizedNullCols.table.columns).toEqual([]);

    // 4. ISSUE_HINTS cover analysis.config.malformed, analysis.expression.malformed, analysis.function.unsupported, chart.family.missing
    expect(validationIssueHint('analysis.config.malformed')).toContain(
      '"kind": "analysis"',
    );
    expect(validationIssueHint('analysis.expression.malformed')).toContain(
      'AggregationExpression',
    );
    expect(validationIssueHint('analysis.function.unsupported')).toContain(
      '"sum"',
    );
    expect(validationIssueHint('chart.family.missing')).toContain('cartesian');

    // Path-specific table, sort, refresh, and analysis.field.unknown hints
    const tableErr = buildAdHocValidationError(def, [
      {
        severity: 'error',
        code: 'analysis.config.malformed',
        path: ['table', 'columns', 0, 'alias'],
      },
    ]);
    expect(tableErr.hint as string).toContain('Omit "table" to use defaults');

    const sortErr = buildAdHocValidationError(def, [
      {
        severity: 'error',
        code: 'analysis.config.malformed',
        path: ['sort', 0, 'alias'],
      },
    ]);
    expect(sortErr.hint as string).toContain('use "alias" (not "field")');

    const unknownFieldErr = buildAdHocValidationError(def, [
      {
        severity: 'error',
        code: 'analysis.field.unknown',
        path: ['groups', 0, 'field'],
      },
    ]);
    expect(unknownFieldErr.hint as string).toContain('status, amount');

    expect(validationIssueHint('config.refresh.not-an-integer')).toContain(
      '"interval": null',
    );
    expect(validationIssueHint('config.refresh.too-short')).toContain(
      '"interval": null',
    );

    // Fallback top-level hint when issue code has no specific hint (and def without analysis)
    const noAnalysisDef: DataViewDefinition = {
      id: 'plain',
      kind: 'data',
      source: 'plain',
      title: 'Plain',
      fields: [{ name: 'id', label: 'ID', kind: 'string' }],
    };
    const fallbackErr = buildAdHocValidationError(noAnalysisDef, [
      { severity: 'error', code: 'custom.unknown.code', path: ['foo'] },
    ]);
    expect(fallbackErr.hint as string).toContain('view_schema');

    // 5. open_ad_hoc end-to-end validation errors + missing/unknown targetDefinitionId + export_csv warnings/hints
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const tools = createViewEngineTools({ registry });
    const explore = tools.find(t => t.name === 'view_explore')!;
    const lookupTool = tools.find(t => t.name === 'field_lookup_values')!;
    const signal = new AbortController().signal;

    const missingDef = (await explore.execute(
      { action: 'open_ad_hoc', adHoc: { kind: 'analysis', config: {} } },
      { signal },
    )) as Record<string, unknown>;
    expect(missingDef.hint).toContain('targetDefinitionId');

    const unknownDef = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'crm.customer_order_performance',
        adHoc: { kind: 'analysis', config: {} },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(unknownDef.availableDefinitionIds).toEqual(['trade-orders']);
    expect(unknownDef.hint).toContain('trade-orders');

    // Empty definitions engine
    const emptyEngine = new ViewEngine({
      resources: [],
      store: new MemoryViewStore(),
    });
    const emptyReg = createViewToolRegistry();
    emptyReg.setHostContext({ engine: emptyEngine });
    const emptyExplore = createViewEngineTools({ registry: emptyReg }).find(
      t => t.name === 'view_explore',
    )!;
    const emptyDefErr = (await emptyExplore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'missing',
        adHoc: { kind: 'analysis', config: {} },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(emptyDefErr.hint).toContain('No data view definitions');

    // Invalid numeric function in open_ad_hoc -> analysis.function.unsupported + hint
    const badFnRes = (await explore.execute(
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'trade-orders',
        adHoc: {
          kind: 'analysis',
          showInWorkbench: false,
          config: {
            kind: 'analysis',
            groups: [
              {
                type: AggregationGroupTypes.TERMS,
                field: 'status',
                alias: 'status',
              },
            ],
            metrics: [
              {
                type: AggregationMetricTypes.NUMERIC,
                function: AggregationFunctions.MAX,
                expression: { type: 'field', field: 'amount' },
                alias: 'maxAmt',
              },
            ],
            chart: { type: 'bar' },
          },
        },
      },
      { signal },
    )) as Record<string, unknown>;
    expect(badFnRes.code).toBe('validation_failed');
    expect(badFnRes.hint).toContain('numeric aggregation function');

    // export_csv hints on empty results & warnings on truncated record/analysis export
    const recordRuntime = engine.create('trade-orders', {
      title: 'Orders',
      audience: 'personal',
      config: recordConfig(),
    }) as RecordViewRuntime;
    const recReg = registry.registerSurface({
      targetId: 'orders-table',
      kind: 'record',
      surfaceRole: 'workbench',
      engine,
      runtime: recordRuntime,
    } as RecordSurfaceBinding);

    // Before apply -> no record result -> hint
    const noRecExport = (await explore.execute(
      { action: 'export_csv', targetId: 'orders-table' },
      { signal },
    )) as Record<string, unknown>;
    expect(noRecExport.hint).toContain('view_query');

    // Mock capped exportRows -> emits warning
    recordRuntime.apply();
    await new Promise(resolve => setTimeout(resolve, 25));
    vi.spyOn(recordRuntime, 'exportRows').mockResolvedValue({
      rows: [{ id: '1', status: 'paid', amount: 100 }],
      capped: true,
    });
    const cappedRecExport = (await explore.execute(
      { action: 'export_csv', targetId: 'orders-table' },
      { signal },
    )) as Record<string, unknown>;
    expect(cappedRecExport.ok).toBe(true);
    expect(cappedRecExport.warnings).toEqual(
      expect.arrayContaining([expect.stringContaining('capped')]),
    );

    // field_lookup_values unknown field ranks closest match ("sales_owner_id" -> "ownerId")
    expect(
      rankClosestNames('ownerId', ['status', 'ownerId', 'amount'])[0],
    ).toBe('ownerId');
    const unknownFieldLookup = (await lookupTool.execute(
      { field: 'sales_owner_id', targetId: 'orders-table' },
      { signal },
    )) as Record<string, unknown>;
    expect(unknownFieldLookup.code).toBe('not_found');
    expect(unknownFieldLookup.availableFields).toContain('ownerId');
    expect(unknownFieldLookup.hint as string).toMatch(/closest: ownerId/);

    recReg();
    engine.close(recordRuntime);

    // Analysis export: no result hint, then truncated warning (limit: 1 with 2 groups -> truncated: true)
    const analysisRuntime = engine.create('trade-orders', {
      title: 'Orders Analysis',
      audience: 'personal',
      config: {
        ...(def.views![0].config as AnalysisViewConfig),
        limit: 1,
      },
    }) as AnalysisViewRuntime;
    const anaReg = registry.registerSurface({
      targetId: 'orders-chart',
      kind: 'analysis',
      surfaceRole: 'workbench',
      engine,
      runtime: analysisRuntime,
    } as AnalysisSurfaceBinding);
    const noAnaExport = (await explore.execute(
      { action: 'export_csv', targetId: 'orders-chart' },
      { signal },
    )) as Record<string, unknown>;
    expect(noAnaExport.hint).toContain('view_query');

    analysisRuntime.apply();
    await new Promise(resolve => setTimeout(resolve, 25));
    const truncAnaExport = (await explore.execute(
      { action: 'export_csv', targetId: 'orders-chart' },
      { signal },
    )) as Record<string, unknown>;
    expect(truncAnaExport.ok).toBe(true);
    expect(truncAnaExport.warnings).toEqual(
      expect.arrayContaining([expect.stringContaining('truncated')]),
    );
    anaReg();
    engine.close(analysisRuntime);

    // Dashboard surface without panelId -> export_csv unsupported hint
    const dashDef = createTestDashboardDef();
    const dashEngine = new ViewEngine({
      resources: [{ definition: def, source }, { definition: dashDef }],
      store: new MemoryViewStore(),
    });
    const dashRuntime = dashEngine.create('sales-dashboard', {
      title: 'Sales Dashboard',
      audience: 'personal',
      config: dashDef.views![0].config,
    }) as DashboardRuntime;
    const dashReg = registry.registerSurface({
      targetId: 'dash-surface',
      kind: 'dashboard',
      surfaceRole: 'workbench',
      engine: dashEngine,
      runtime: dashRuntime,
    } as DashboardSurfaceBinding);
    const dashExportErr = (await explore.execute(
      { action: 'export_csv', targetId: 'dash-surface' },
      { signal },
    )) as Record<string, unknown>;
    expect(dashExportErr.hint).toContain('panelId');
    dashReg();
    dashEngine.close(dashRuntime);
  });

  it('catalog_discover(view_schema) detects saved view instanceIds/surfaceIds and provides 1-step hints across all catalog errors', async () => {
    const def = createTestDataDef();
    const dashDef = createTestDashboardDef();
    const store = new MemoryViewStore();
    const savedRecord = await store.create(
      {
        definitionId: 'trade-orders',
        title: 'My Custom Orders',
        scope: 'personal',
        config: def.views![0].config,
      },
      { requestId: 'req-create-1', signal: new AbortController().signal },
    );
    const engine = new ViewEngine({
      resources: [
        { definition: def, source: memorySource([]) },
        { definition: dashDef },
      ],
      store,
    });
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const runtime = (await engine.open(savedRecord.id)) as AnalysisViewRuntime;
    const savedId = runtime.getSnapshot().saved!.id;
    const reg = registry.registerSurface({
      targetId: 'workbench-orders',
      kind: 'analysis',
      surfaceRole: 'workbench',
      engine,
      runtime,
    } as AnalysisSurfaceBinding);

    const catalog = createViewEngineTools({ registry }).find(
      t => t.name === 'catalog_discover',
    )!;
    const signal = new AbortController().signal;

    // 1. Passing system:<defId>:<viewId> instanceId -> suggests definitionId
    const sysIdErr = (await catalog.execute(
      {
        action: 'view_schema',
        definitionId: 'system:trade-orders:sales-owner-ranking',
      },
      { signal },
    )) as Record<string, unknown>;
    expect(sysIdErr.code).toBe('not_found');
    expect(sysIdErr.suggestedDefinitionId).toBe('trade-orders');
    expect(sysIdErr.availableDefinitionIds).toEqual([
      'trade-orders',
      'sales-dashboard',
    ]);
    expect(sysIdErr.hint).toContain('definitionId: "trade-orders"');

    // 2. Passing registered surface saved.id or targetId -> suggests definitionId
    const savedIdErr = (await catalog.execute(
      { action: 'view_schema', definitionId: savedId },
      { signal },
    )) as Record<string, unknown>;
    expect(savedIdErr.suggestedDefinitionId).toBe('trade-orders');

    const targetIdErr = (await catalog.execute(
      { action: 'view_schema', definitionId: 'workbench-orders' },
      { signal },
    )) as Record<string, unknown>;
    expect(targetIdErr.suggestedDefinitionId).toBe('trade-orders');

    // 3. Passing raw view.id from def.views -> suggests definitionId
    const rawViewErr = (await catalog.execute(
      { action: 'view_schema', definitionId: 'sales-owner-ranking' },
      { signal },
    )) as Record<string, unknown>;
    expect(rawViewErr.suggestedDefinitionId).toBe('trade-orders');

    // 4. Passing unknown definitionId -> lists availableDefinitionIds & explains definitionId vs instanceId
    const unknownErr = (await catalog.execute(
      { action: 'view_schema', definitionId: 'totally-unknown' },
      { signal },
    )) as Record<string, unknown>;
    expect(unknownErr.suggestedDefinitionId).toBeUndefined();
    expect(unknownErr.availableDefinitionIds).toEqual([
      'trade-orders',
      'sales-dashboard',
    ]);
    expect(unknownErr.hint).toContain('availableDefinitionIds');

    // 5. Empty definitions engine
    const emptyEngine = new ViewEngine({
      resources: [],
      store: new MemoryViewStore(),
    });
    const emptyCatReg = createViewToolRegistry();
    emptyCatReg.setHostContext({ engine: emptyEngine });
    const emptyCatalog = createViewEngineTools({ registry: emptyCatReg }).find(
      t => t.name === 'catalog_discover',
    )!;
    const emptyErr = (await emptyCatalog.execute(
      { action: 'view_schema', definitionId: 'anything' },
      { signal },
    )) as Record<string, unknown>;
    expect(emptyErr.hint).toContain('No view definitions');

    // 6. All other catalog_discover error paths carry hints
    const missingDefArg = (await catalog.execute(
      { action: 'view_schema' },
      { signal },
    )) as Record<string, unknown>;
    expect(missingDefArg.hint).toContain('scope: "definitions"');

    const noEngineCatalog = createViewEngineTools({
      registry: createViewToolRegistry(),
    }).find(t => t.name === 'catalog_discover')!;
    const noEngineErr = (await noEngineCatalog.execute(
      { action: 'view_schema', definitionId: 'trade-orders' },
      { signal },
    )) as Record<string, unknown>;
    expect(noEngineErr.hint).toContain('model_descriptor');

    const noProviderModel = (await catalog.execute(
      { action: 'model_descriptor' },
      { signal },
    )) as Record<string, unknown>;
    expect(noProviderModel.hint).toContain('view_schema');

    const noProviderCmd = (await catalog.execute(
      { action: 'command_schema' },
      { signal },
    )) as Record<string, unknown>;
    expect(noProviderCmd.hint).toContain('view_schema');

    const noProviderRoutes = (await catalog.execute(
      { action: 'routes' },
      { signal },
    )) as Record<string, unknown>;
    expect(noProviderRoutes.hint).toContain('view_schema');

    const badAction = (await catalog.execute(
      { action: 'bogus' },
      { signal },
    )) as Record<string, unknown>;
    expect(badAction.hint).toContain('view_schema');

    reg();
    engine.close(runtime);
  });

  it('resolveSurfaceOrError always returns availableTargetIds, titles, and omit-targetId hint on not_found and ambiguous', () => {
    const def = createTestDataDef();
    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource([]) }],
      store: new MemoryViewStore(),
    });
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const rt1 = engine.create('trade-orders', {
      title: 'Orders Ranking',
      audience: 'personal',
      config: def.views![0].config,
    }) as AnalysisViewRuntime;
    const rt2 = engine.create('trade-orders', {
      title: 'Orders Summary',
      audience: 'personal',
      config: def.views![0].config,
    }) as AnalysisViewRuntime;

    const reg1 = registry.registerSurface({
      targetId: 'workbench:trade-orders',
      kind: 'analysis',
      surfaceRole: 'workbench',
      title: 'Explicit Orders Title',
      engine,
      runtime: rt1,
    } as AnalysisSurfaceBinding);

    // 1. Unknown route name targetId -> availableTargetIds + title + omit-targetId hint
    const notFound = resolveSurfaceOrError(registry, 'sales-dashboard');
    expect(notFound.ok).toBe(false);
    if (!notFound.ok) {
      const err = notFound.error as Record<string, unknown>;
      expect(err.availableTargetIds).toEqual(['workbench:trade-orders']);
      expect((err.available as Array<Record<string, unknown>>)[0].title).toBe(
        'Explicit Orders Title',
      );
      expect(err.hint).toContain(
        'Omit targetId to inspect the currently active surface, or choose one of availableTargetIds',
      );
    }

    // 2. Ambiguous surfaces -> availableTargetIds + saved title fallback
    const reg2 = registry.registerSurface({
      targetId: 'workbench:trade-orders-2',
      kind: 'analysis',
      surfaceRole: 'workbench',
      engine,
      runtime: rt2,
    } as AnalysisSurfaceBinding);
    const ambiguous = resolveSurfaceOrError(registry, undefined);
    expect(ambiguous.ok).toBe(false);
    if (!ambiguous.ok) {
      const err = ambiguous.error as Record<string, unknown>;
      expect(err.code).toBe('ambiguous');
      expect(err.availableTargetIds).toEqual([
        'workbench:trade-orders',
        'workbench:trade-orders-2',
      ]);
      expect((err.candidates as Array<Record<string, unknown>>)[1].title).toBe(
        'Trade Orders',
      );
      expect(err.hint).toContain('availableTargetIds');
      expect(err.hints).toEqual([err.hint]);
    }

    // 3. toolError always mirrors singular hint into plural hints (array & record compatibility)
    const singularOnly = toolError('not_found', 'Missing item', {
      hint: 'Call catalog_discover first.',
    });
    expect(singularOnly.hint).toBe('Call catalog_discover first.');
    expect(singularOnly.hints).toEqual(['Call catalog_discover first.']);

    const withArrayHints = toolError('validation_failed', 'Bad args', {
      hint: 'Use valid fields.',
      hints: ['Existing hint'],
    });
    expect(withArrayHints.hints).toEqual([
      'Existing hint',
      'Use valid fields.',
    ]);

    const dedupArrayHints = toolError('validation_failed', 'Bad args', {
      hint: 'Same hint',
      hints: ['Same hint'],
    });
    expect(dedupArrayHints.hints).toEqual(['Same hint']);

    const withRecordHints = toolError('validation_failed', 'Bad args', {
      hint: 'Check fields.',
      hints: { allowed: ['a', 'b'] },
    });
    expect(withRecordHints.hints).toEqual({
      allowed: ['a', 'b'],
      guidance: 'Check fields.',
    });

    reg1();
    reg2();
    engine.close(rt1);
    engine.close(rt2);
  });
});
