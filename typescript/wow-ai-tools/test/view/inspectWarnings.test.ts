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
  AggregationGroupType,
  AggregationMetricType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
  type AnalysisViewRuntime,
  type DashboardDefinition,
  type DashboardRuntime,
  type RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { buildAnalysisInspect } from '../../src/view/inspectAnalysis.js';
import { buildRecordInspect } from '../../src/view/inspectRecord.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(): ToolCallContext {
  return { signal: new AbortController().signal };
}

function makeBoardDef(config = emptyDashboardConfig()): DashboardDefinition {
  return {
    id: 'board',
    kind: 'dashboard',
    title: 'Board',
    views: [{ id: 'main', title: 'Main', config }],
  };
}

describe('view_inspect, inspectRecord, and inspectAnalysis structured warnings', () => {
  it('emits structured warnings for loading/error, exact:false, truncation, redaction, and budget', async () => {
    const baseOrdersDef = ordersDefinition();
    const def = ordersDefinition({
      fields: [
        ...baseOrdersDef.fields,
        {
          name: 'secretToken',
          label: 'Secret Token',
          kind: 'string',
          sensitivity: { level: 'pii', comparable: false },
        },
      ],
      views: [
        ...(baseOrdersDef.views ?? []),
        {
          id: 'by-warehouse',
          title: 'By Warehouse',
          config: analysisConfig(),
        },
      ],
    });
    const rows = Array.from({ length: 55 }, (_, i) => ({
      id: `o-${i}`,
      warehouse: 'CN',
      status: 'NEW',
      amount: 10 + i,
      secretToken: `tok-${i}`,
    }));
    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource(rows) }],
      store: new MemoryViewStore(),
    });
    const recRt = (await engine.open('system:orders:all')) as RecordViewRuntime;
    const base = {
      ok: true as const,
      targets: [],
      target: {
        targetId: 'rec-1',
        kind: 'record' as const,
        runtimeId: recRt.id,
        definitionId: def.id,
        title: 'Orders',
        surfaceRole: 'workbench' as const,
        instanceId: null,
        dirty: false,
      },
      outputTruncated: false,
    };

    const baseRecSnap = recRt.getSnapshot();
    const recSnapSpy = vi.spyOn(recRt, 'getSnapshot');
    recSnapSpy.mockReturnValue({
      ...baseRecSnap,
      query: { status: 'loading' as const, requestId: 'req-1' },
    });
    const recLoading = buildRecordInspect({
      base,
      runtime: recRt,
      include: new Set(['data']),
      rowLimit: 5,
      resolver: () => undefined,
    }) as unknown as ToolJsonObject;
    expect(recLoading.warnings).toEqual(
      expect.arrayContaining([expect.stringContaining('currently loading')]),
    );

    recSnapSpy.mockReturnValue({
      ...baseRecSnap,
      query: {
        status: 'error' as const,
        requestId: 'req-2',
        error: { severity: 'error' as const, code: 'query.timeout', path: [] },
      },
    });
    const recError = buildRecordInspect({
      base,
      runtime: recRt,
      include: new Set(['data']),
      rowLimit: 5,
      resolver: () => undefined,
    }) as unknown as ToolJsonObject;
    expect(recError.warnings).toEqual(
      expect.arrayContaining([expect.stringContaining('query.timeout')]),
    );

    recSnapSpy.mockReturnValue({
      ...baseRecSnap,
      query: { status: 'success' as const, requestId: 'req-3' },
      selection: rows.map(r => r.id),
      result: {
        own: baseRecSnap.applied,
        receivedAt: 1000,
        elapsedMs: 1,
        config: baseRecSnap.applied,
        data: {
          kind: 'record' as const,
          view: {
            columns: [],
            card: { title: '', fields: [] },
            rows: rows.slice(0, 10).map(r => ({ key: r.id, data: r })),
            paging: {
              mode: 'paged' as const,
              index: 1,
              size: 10,
              total: 55,
              exact: false,
              pages: 6,
              hasNext: true,
            },
          },
          summaries: null,
          issues: [],
        },
      },
    });
    const recRich = buildRecordInspect({
      base,
      runtime: recRt,
      include: new Set(['data']),
      rowLimit: 3,
      resolver: () => undefined,
    }) as unknown as ToolJsonObject;
    expect(recRich.warnings).toEqual(
      expect.arrayContaining([
        expect.stringContaining('exact: false'),
        expect.stringContaining('capped at rowLimit'),
        expect.stringContaining('Selected row keys were truncated'),
        expect.stringContaining('[REDACTED]'),
      ]),
    );

    const anRt = (await engine.open(
      'system:orders:by-warehouse',
    )) as AnalysisViewRuntime;
    const baseAnSnap = anRt.getSnapshot();
    const anSnapSpy = vi.spyOn(anRt, 'getSnapshot');
    const anBase = {
      ...base,
      target: { ...base.target, kind: 'analysis' as const },
    };

    anSnapSpy.mockReturnValue({
      ...baseAnSnap,
      query: { status: 'loading' as const, requestId: 'a-1' },
    });
    const anLoading = buildAnalysisInspect({
      base: anBase,
      runtime: anRt,
      include: new Set(['data']),
      rowLimit: 5,
      resolver: () => undefined,
    }) as unknown as ToolJsonObject;
    expect(anLoading.warnings).toEqual(
      expect.arrayContaining([expect.stringContaining('currently loading')]),
    );

    anSnapSpy.mockReturnValue({
      ...baseAnSnap,
      query: {
        status: 'error' as const,
        requestId: 'a-2',
        error: {
          severity: 'error' as const,
          code: 'analysis.failed',
          path: [],
        },
      },
      issues: [
        {
          severity: 'error' as const,
          code: 'analysis.invalid',
          path: ['groups'],
        },
      ],
    });
    const anError = buildAnalysisInspect({
      base: anBase,
      runtime: anRt,
      include: new Set(['data']),
      rowLimit: 5,
      resolver: () => undefined,
    }) as unknown as ToolJsonObject;
    expect(anError.warnings).toEqual(
      expect.arrayContaining([
        expect.stringContaining('analysis.failed'),
        expect.stringContaining('validation issue(s)'),
      ]),
    );

    anSnapSpy.mockReturnValue({
      ...baseAnSnap,
      query: { status: 'success' as const, requestId: 'a-3' },
      result: {
        own: baseAnSnap.draft,
        receivedAt: 1000,
        elapsedMs: 1,
        config: baseAnSnap.draft,
        data: {
          kind: 'analysis' as const,
          view: {
            columns: [
              {
                alias: 'warehouse',
                label: 'Warehouse',
                role: 'group' as const,
              },
              {
                alias: 'secretToken',
                label: 'Secret',
                role: 'metric' as const,
                approximate: true,
              },
            ],
            rows: [{ warehouse: 'CN', secretToken: 'secret' }],
            truncated: true,
            atLimit: 120,
          },
          issues: [
            {
              severity: 'warning' as const,
              code: 'analysis.truncated',
              path: [],
            },
          ],
        },
      },
    });
    const anAtLimit = buildAnalysisInspect({
      base: anBase,
      runtime: anRt,
      include: new Set(['data']),
      rowLimit: 5,
      resolver: () => undefined,
    }) as unknown as ToolJsonObject;
    expect(anAtLimit.warnings).toEqual(
      expect.arrayContaining([
        expect.stringContaining('120 groups'),
        expect.stringContaining('approximate'),
        expect.stringContaining('result.resultIssues'),
        expect.stringContaining('[REDACTED]'),
      ]),
    );

    anSnapSpy.mockReturnValue({
      ...baseAnSnap,
      query: { status: 'success' as const, requestId: 'a-4' },
      result: {
        own: baseAnSnap.draft,
        receivedAt: 1000,
        elapsedMs: 1,
        config: baseAnSnap.draft,
        data: {
          kind: 'analysis' as const,
          view: {
            columns: [],
            rows: [{ warehouse: 'CN' }],
            truncated: true,
          },
          issues: [],
        },
      },
    });
    const anTruncNoLimit = buildAnalysisInspect({
      base: anBase,
      runtime: anRt,
      include: new Set(['data']),
      rowLimit: 5,
      resolver: () => undefined,
    }) as unknown as ToolJsonObject;
    expect(anTruncNoLimit.warnings).toEqual(
      expect.arrayContaining([
        expect.stringContaining('truncated by the backend'),
      ]),
    );

    anSnapSpy.mockReturnValue({
      ...baseAnSnap,
      query: { status: 'success' as const, requestId: 'a-5' },
      result: {
        own: baseAnSnap.draft,
        receivedAt: 1000,
        elapsedMs: 1,
        config: baseAnSnap.draft,
        data: {
          kind: 'analysis' as const,
          view: {
            columns: [],
            rows: [{ warehouse: 'CN' }, { warehouse: 'US' }],
            truncated: false,
          },
          issues: [],
        },
      },
    });
    const anRowCapped = buildAnalysisInspect({
      base: anBase,
      runtime: anRt,
      include: new Set(['data']),
      rowLimit: 1,
      resolver: () => undefined,
    }) as unknown as ToolJsonObject;
    expect(anRowCapped.warnings).toEqual(
      expect.arrayContaining([expect.stringContaining('capped at rowLimit')]),
    );

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-tight',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
    });
    const inspectTool = createViewEngineTools({
      registry,
      profile: 'full',
      maxOutputBytes: 400,
    }).find(t => t.name === 'view_inspect')!;

    const abortController = new AbortController();
    abortController.abort();
    const aborted = (await inspectTool.execute(
      {},
      { signal: abortController.signal },
    )) as ToolJsonObject;
    expect(aborted.code).toBe('aborted');
    expect(typeof aborted.hint).toBe('string');

    const tightOut = (await inspectTool.execute(
      { targetId: 'rec-tight' },
      callCtx(),
    )) as ToolJsonObject;
    expect(tightOut.outputTruncated).toBe(true);
    expect(tightOut.warnings).toEqual(
      expect.arrayContaining([expect.stringContaining('response byte budget')]),
    );

    const boardDef = makeBoardDef({
      ...emptyDashboardConfig(),
      panels: [
        {
          id: 'p-err',
          kind: 'view',
          instanceId: 'system:orders:all',
          tab: 'main',
          bindings: [],
          layout: { x: 0, y: 0, w: 12, h: 6 },
        },
        {
          id: 'p-load',
          kind: 'view',
          instanceId: 'system:orders:all',
          tab: 'main',
          bindings: [],
          layout: { x: 12, y: 0, w: 12, h: 6 },
        },
      ],
    });
    const boardEngine = new ViewEngine({
      resources: [
        { definition: def, source: memorySource(rows) },
        { definition: boardDef },
      ],
      store: new MemoryViewStore(),
    });
    const boardRt = (await boardEngine.open(
      'system:board:main',
    )) as DashboardRuntime;
    const baseBoardSnap = boardRt.getSnapshot();
    const errChildRt = {
      ...recRt,
      definition: def,
      getSnapshot: () => ({
        ...baseRecSnap,
        query: {
          status: 'error' as const,
          requestId: 'pe-1',
          error: { severity: 'error' as const, code: 'boom', path: [] },
        },
      }),
    } as unknown as RecordViewRuntime;
    const loadChildRt = {
      ...recRt,
      definition: def,
      getSnapshot: () => ({
        ...baseRecSnap,
        query: { status: 'loading' as const, requestId: 'pl-1' },
      }),
    } as unknown as RecordViewRuntime;
    vi.spyOn(boardRt, 'getSnapshot').mockReturnValue({
      ...baseBoardSnap,
      panels: baseBoardSnap.panels.map(p =>
        p.panel.id === 'p-err'
          ? { ...p, waiting: false, issues: [], runtime: errChildRt }
          : { ...p, waiting: false, issues: [], runtime: loadChildRt },
      ),
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-warn',
      surfaceRole: 'workbench',
      engine: boardEngine,
      runtime: boardRt,
    });
    const fullInspectTool = createViewEngineTools({
      registry,
      profile: 'full',
    }).find(t => t.name === 'view_inspect')!;
    const dashOut = (await fullInspectTool.execute(
      { targetId: 'dash-warn' },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashOut.warnings).toEqual(
      expect.arrayContaining([
        expect.stringContaining('status: "error"'),
        expect.stringContaining('status: "loading"'),
      ]),
    );
  });

  it.each([
    [
      'a percentile the source says nothing of',
      [AggregationMetricType.PERCENTILE],
      true,
    ],
    ['one the source computes exactly', [], false],
  ])('says whether a number is estimated: %s', async (_of, estimated, said) => {
    const base = ordersDefinition();
    const def = ordersDefinition({
      views: [{ id: 'slow', title: 'Slow', config: analysisConfig() }],
      analysis: base.analysis,
    });
    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource([]) }],
      store: new MemoryViewStore(),
    });
    const runtime = (await engine.open(
      'system:orders:slow',
    )) as AnalysisViewRuntime;
    const snapshot = runtime.getSnapshot();
    vi.spyOn(runtime, 'getSnapshot').mockReturnValue({
      ...snapshot,
      query: { status: 'success' as const, requestId: 'p-1' },
      result: {
        own: snapshot.draft,
        receivedAt: 1000,
        elapsedMs: 1,
        config: snapshot.draft,
        data: {
          kind: 'analysis' as const,
          view: {
            columns: [
              { alias: 'warehouse', label: 'Warehouse', role: 'group' },
              {
                alias: 'p90',
                label: 'Amount',
                role: 'metric',
                function: AggregationMetricType.PERCENTILE,
              },
            ],
            rows: [{ warehouse: 'CN', p90: 3 }],
            truncated: false,
            approximate: estimated,
          },
          issues: [],
        },
      },
    } as unknown as ReturnType<AnalysisViewRuntime['getSnapshot']>);
    const inspected = buildAnalysisInspect({
      base: {
        ok: true as const,
        targets: [],
        target: {
          targetId: 'an-1',
          kind: 'analysis' as const,
          runtimeId: runtime.id,
          definitionId: def.id,
          title: 'Slow',
          surfaceRole: 'workbench' as const,
          instanceId: null,
          dirty: false,
        },
        outputTruncated: false,
      },
      runtime,
      include: new Set(['data']),
      rowLimit: 5,
      resolver: () => undefined,
    }) as unknown as ToolJsonObject;
    expect(JSON.stringify(inspected).includes('"approximate":true')).toBe(said);
    expect(
      JSON.stringify(inspected.warnings ?? []).includes('are approximate'),
    ).toBe(said);
  });

  it('reports refused record filter in query.issues without value and kanban count failure in query.resultIssues (#10702)', async () => {
    const def = ordersDefinition({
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
      ],
      record: {
        rowKey: 'id',
        paging: 'paged',
        layouts: ['table', 'card', 'kanban'],
      },
      analysis: {
        ...ordersDefinition().analysis!,
        fields: [
          ...(ordersDefinition().analysis?.fields ?? []),
          {
            field: 'status',
            groups: [AggregationGroupType.TERMS],
            functions: [],
          },
        ],
      },
      views: [
        ...(ordersDefinition().views ?? []),
        {
          id: 'kanban-view',
          title: 'Kanban',
          config: {
            ...recordConfig(),
            layout: 'kanban',
            kanban: { lane: 'status' },
          },
        },
      ],
    });
    const baseSource = memorySource([
      { id: 'o-1', warehouse: 'CN', status: 'NEW', amount: 10 },
    ]);
    vi.spyOn(baseSource, 'aggregate').mockRejectedValue(
      new Error('counts failed'),
    );
    const engine = new ViewEngine({
      resources: [{ definition: def, source: baseSource }],
      store: new MemoryViewStore({
        instances: [
          {
            id: 'bad-filter',
            definitionId: 'orders',
            title: 'Bad Filter',
            scope: 'personal',
            revision: '1',
            config: {
              ...recordConfig(),
              filter: {
                op: 'and',
                children: [
                  {
                    field: 'status',
                    operator: FilterOperator.EQ,
                    value: 'SECRET_BAD_VALUE',
                  },
                ],
              },
            },
          },
        ],
      }),
    });
    const registry = createViewToolRegistry();
    const tools = createViewEngineTools({ registry });
    const inspect = tools.find(t => t.name === 'view_inspect')!;

    // 1. Record view on a refused filter names the code in query.issues and omits params/value.
    const badRt = (await engine.open('bad-filter')) as RecordViewRuntime;
    const unregBad = registry.registerSurface({
      kind: 'record',
      targetId: 'rec-bad',
      surfaceRole: 'workbench',
      runtime: badRt,
      engine,
    });
    try {
      const badRes = (await inspect.execute(
        { targetId: 'rec-bad' },
        callCtx(),
      )) as ToolJsonObject;
      const query = badRes.query as ToolJsonObject;
      const issues = query.issues as readonly ToolJsonObject[];
      expect(Array.isArray(issues)).toBe(true);
      expect(issues.length).toBeGreaterThan(0);
      expect(issues[0]).toMatchObject({
        severity: 'error',
        code: expect.any(String),
        path: expect.any(String),
      });
      expect('params' in issues[0]).toBe(false);
      expect(JSON.stringify(issues)).not.toContain('SECRET_BAD_VALUE');
      expect(query.resultIssues).toEqual([]);
    } finally {
      unregBad();
    }

    // 2. Kanban whose lane counts fail names runtime.kanban.counts-unavailable in query.resultIssues.
    const kanbanRt = (await engine.open(
      'system:orders:kanban-view',
    )) as RecordViewRuntime;
    await vi.waitFor(() =>
      expect(kanbanRt.getSnapshot().query.status).toBe('success'),
    );
    const unregKanban = registry.registerSurface({
      kind: 'record',
      targetId: 'rec-kanban',
      surfaceRole: 'workbench',
      runtime: kanbanRt,
      engine,
    });
    try {
      const kanbanRes = (await inspect.execute(
        { targetId: 'rec-kanban' },
        callCtx(),
      )) as ToolJsonObject;
      const query = kanbanRes.query as ToolJsonObject;
      const resultIssues = query.resultIssues as readonly ToolJsonObject[];
      expect(Array.isArray(resultIssues)).toBe(true);
      expect(resultIssues).toContainEqual(
        expect.objectContaining({
          code: 'runtime.kanban.counts-unavailable',
          severity: 'warning',
        }),
      );
      expect('params' in resultIssues[0]).toBe(false);
    } finally {
      unregKanban();
    }
  });
});
