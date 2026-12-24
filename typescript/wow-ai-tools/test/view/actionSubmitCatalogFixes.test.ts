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
} from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
  WowCatalogProvider,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  actions,
  emptyDashboardConfig,
  type AnalysisViewConfig,
  type DataViewDefinition,
} from '@ahoo-wang/wow-view-engine';
import type { RecordViewRuntime } from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { buildActionPlan } from '../../src/view/actionPlan.js';
import { createCatalogDiscoverTool } from '../../src/view/catalog.js';
import { createViewExploreTool } from '../../src/view/exploreView.js';
import { createViewToolRegistry } from '../../src/view/index.js';
import { createViewRunActionTool } from '../../src/view/runAction.js';
import { createFormSubmitTool } from '../../src/view/submitForm.js';
import type {
  FormSnapshot,
  FormSubmitPolicy,
  FormSubmitResult,
  FormToolHandle,
  WorkbenchActionProvider,
} from '../../src/view/types.js';
import { waitForRuntimeQueryOutcome } from '../../src/view/wait.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(extra: Partial<ToolCallContext> = {}): ToolCallContext {
  return {
    signal: new AbortController().signal,
    ...extra,
  };
}

function makeFormHandle(
  overrides: Partial<FormSnapshot> = {},
  extra: Partial<FormToolHandle> = {},
): FormToolHandle {
  const snap: FormSnapshot = {
    formId: 'order-form',
    sessionId: 'sess-1',
    title: 'Order Form',
    commandName: 'sales.CreateOrder',
    aggregateId: 'ord-1',
    mode: 'create',
    risk: 'confirm',
    readOnly: false,
    submitting: false,
    dirty: false,
    dirtyFields: [],
    valid: true,
    submitBlockedReason: null,
    fields: [
      {
        path: 'note',
        label: 'Note',
        type: 'string',
        required: false,
        visible: true,
        readOnly: false,
        disabled: false,
      },
    ],
    values: { note: 'hello' },
    fieldErrors: {},
    formErrors: [],
    ...overrides,
  };
  return {
    formId: snap.formId,
    isOpen: () => true,
    snapshot: () => snap,
    validate: vi.fn(async () => []),
    prefill: vi.fn(() => ({
      applied: [],
      skipped: [],
      rejected: [],
      valid: true,
      dirtyFields: [],
      fieldErrors: {},
      formErrors: [],
    })),
    submit: vi.fn(async (): Promise<FormSubmitResult> => ({
      ok: true,
      commandId: 'cmd-1',
      aggregateId: 'ord-1',
      message: 'Created',
      data: { id: 'ord-1' },
    })),
    ...extra,
  };
}

describe('#9661/#9663: form_submit omitted formId/callId, recursive data redaction, and output budget', () => {
  it('succeeds when both formId and callId are omitted, and fails closed if top form changes', async () => {
    const registry = createViewToolRegistry();
    let clock = 5000;
    const policy: FormSubmitPolicy = {
      enabled: true,
      allowedCommands: ['sales.CreateOrder'],
      allowedFormIds: ['form-a', 'form-b'],
    };
    const submitTool = createFormSubmitTool({
      registry,
      policy,
      now: () => clock,
    });

    const handleA = makeFormHandle({ formId: 'form-a', sessionId: 's-a' });
    const unregA = registry.registerForm(handleA);

    // Confirm WITHOUT formId and WITHOUT ctx.callId
    await submitTool.confirmation!({}, callCtx());
    clock += 10;
    const okRes = (await submitTool.execute(
      {},
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(okRes.ok).toBe(true);
    expect(okRes.formId).toBe('form-a');
    expect(okRes.outputTruncated).toBe(false);

    // Fail-closed: confirm form-a without formId/callId, then form-b opens on top -> stale_confirmation!
    await submitTool.confirmation!({}, callCtx());
    const unregB = registry.registerForm(
      makeFormHandle({ formId: 'form-b', sessionId: 's-b' }),
    );
    clock += 10;
    const staleRes = (await submitTool.execute(
      {},
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(staleRes.ok).toBe(false);
    expect(staleRes.code).toBe('stale_confirmation');

    unregB();
    unregA();
  });

  it('recursively redacts sensitive keys in result.data and enforces output budget', async () => {
    const registry = createViewToolRegistry();
    let clock = 1000;
    const policy: FormSubmitPolicy = {
      enabled: true,
      allowedFormIds: ['redact-form'],
    };
    const submitTool = createFormSubmitTool({
      registry,
      policy,
      now: () => clock,
      maxOutputBytes: 600,
    });

    const sensitiveHandle = makeFormHandle(
      { formId: 'redact-form' },
      {
        submit: vi.fn(async () => ({
          ok: true as const,
          commandId: 'cmd-99',
          data: {
            id: 'ord-99',
            tokenizer: 'safe-word',
            apiKey: 'sk-live-secret',
            emptyPassword: '',
            nullToken: null,
            nested: {
              clientSecret: 'cs-123',
              okField: 'visible',
            },
            items: [
              { id: 'i1', accessToken: 'tok-abc', label: 'Keep' },
              'plain-entry',
            ],
          },
        })),
      },
    );
    const unreg = registry.registerForm(sensitiveHandle);
    await submitTool.confirmation!({}, callCtx());
    clock += 5;
    const redactedRes = (await submitTool.execute(
      {},
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(redactedRes.ok).toBe(true);
    expect(redactedRes.data).toEqual({
      id: 'ord-99',
      tokenizer: 'safe-word',
      apiKey: '[REDACTED]',
      emptyPassword: null,
      nullToken: null,
      nested: {
        clientSecret: '[REDACTED]',
        okField: 'visible',
      },
      items: [
        { id: 'i1', accessToken: '[REDACTED]', label: 'Keep' },
        'plain-entry',
      ],
    });

    // Oversized result.data gets truncated by applyOutputBudget
    vi.mocked(sensitiveHandle.submit!).mockResolvedValueOnce({
      ok: true,
      data: { blob: 'x'.repeat(2000) },
    });
    await submitTool.confirmation!({}, callCtx());
    clock += 5;
    const truncatedRes = (await submitTool.execute(
      {},
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(truncatedRes.ok).toBe(true);
    expect(truncatedRes.outputTruncated).toBe(true);
    expect(truncatedRes.data).toBe('[truncated]');

    // Oversized payload WITHOUT result.data (e.g. long message) exercises null shrink-step path
    vi.mocked(sensitiveHandle.submit!).mockResolvedValueOnce({
      ok: true,
      message: 'm'.repeat(1000),
    });
    await submitTool.confirmation!({}, callCtx());
    clock += 5;
    const noDataBigRes = (await submitTool.execute(
      {},
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(noDataBigRes.ok).toBe(true);
    expect(noDataBigRes.outputTruncated).toBe(true);
    expect(noDataBigRes.data).toBeUndefined();

    unreg();
  });
});

describe('#9664: view_run_action declaredActions dispatch & surface error hints', () => {
  it('runs declaredActions directly instead of being shadowed by actionProvider.runAction, while delegating form-bearing declaredActions to actionProvider', async () => {
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition(),
          source: memorySource([
            { id: 'r1', warehouse: 'CN', status: 'NEW', amount: 100 },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const rt = (await engine.open('system:orders:all')) as RecordViewRuntime;
    await waitForRuntimeQueryOutcome(rt, () => rt.apply(), {
      signal: new AbortController().signal,
    });

    const declaredRunSpy = vi.fn(() => Promise.resolve());
    const providerRunSpy = vi.fn(async () => ({
      ok: true as const,
      kind: 'opened_form' as const,
      formId: 'dlg-form',
      title: 'Action Dialog',
    }));

    const declared = actions([
      {
        id: 'directApprove',
        label: 'Direct Approve',
        on: ['row'],
        run: declaredRunSpy,
      },
      {
        id: 'formApprove',
        label: 'Form Approve',
        on: ['row'],
        form: { note: { label: 'Note' } },
        run: () => Promise.resolve(),
      },
    ]);
    const actionProvider: WorkbenchActionProvider = {
      listGlobalActions: () => [
        {
          id: 'customGlobal',
          label: 'Custom Global',
          place: 'global',
          tone: 'default',
          available: true,
          disabledReason: null,
          asksFirst: false,
          hasForm: false,
        },
      ],
      runAction: providerRunSpy,
    };

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-both',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      declaredActions: declared,
      actionProvider,
    });

    let clock = 2000;
    const runTool = createViewRunActionTool({
      registry,
      policy: {
        enabled: true,
        allowedActions: ['directApprove', 'formApprove', 'customGlobal'],
      },
      now: () => clock,
    });

    // 1. Direct declared action MUST run declaredRunSpy, NOT providerRunSpy
    await runTool.confirmation!(
      { actionId: 'directApprove', place: 'row', rowKeys: ['r1'] },
      callCtx({ callId: 'c1' }),
    );
    clock += 10;
    const directRes = (await runTool.execute(
      { actionId: 'directApprove', place: 'row', rowKeys: ['r1'] },
      callCtx({ callId: 'c1', confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(directRes.ok).toBe(true);
    expect(directRes.kind).toBe('completed');
    expect(directRes.succeededKeys).toEqual(['r1']);
    expect(declaredRunSpy).toHaveBeenCalledTimes(1);
    expect(providerRunSpy).not.toHaveBeenCalled();

    // 2. Form-bearing declared action delegates to actionProvider.runAction to open its dialog
    await runTool.confirmation!(
      { actionId: 'formApprove', place: 'row', rowKeys: ['r1'] },
      callCtx({ callId: 'c2' }),
    );
    clock += 10;
    const formRes = (await runTool.execute(
      { actionId: 'formApprove', place: 'row', rowKeys: ['r1'] },
      callCtx({ callId: 'c2', confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(formRes.ok).toBe(true);
    expect(formRes.kind).toBe('opened_form');
    expect(formRes.formId).toBe('dlg-form');
    expect(providerRunSpy).toHaveBeenCalledTimes(1);

    engine.dispose();
  });

  it('preserves kind_mismatch and ambiguous codes and hints from resolveSurfaceOrError', async () => {
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition(),
          source: memorySource([
            { id: 'r1', warehouse: 'CN', status: 'NEW', amount: 100 },
          ]),
        },
        {
          definition: {
            id: 'board',
            title: 'Board',
            kind: 'dashboard',
            views: [
              { id: 'main', title: 'Main', config: emptyDashboardConfig() },
            ],
          },
        },
      ],
      store: new MemoryViewStore(),
    });
    const rec1 = (await engine.open('system:orders:all')) as RecordViewRuntime;
    const rec2 = (await engine.open('system:orders:all')) as RecordViewRuntime;
    const dash = await engine.open('system:board:main');
    if (dash.kind !== 'dashboard') throw new Error('expected dashboard');

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-1',
      surfaceRole: 'workbench',
      engine,
      runtime: dash,
    });
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-1',
      surfaceRole: 'workbench',
      engine,
      runtime: rec1,
    });
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-2',
      surfaceRole: 'workbench',
      engine,
      runtime: rec2,
    });

    const policy = { enabled: true, allowedActions: ['approve'] };
    const runTool = createViewRunActionTool({ registry, policy });

    // kind_mismatch preserved in buildActionPlan & view_run_action.execute with hints
    const planMismatch = buildActionPlan(
      { registry, policy },
      { actionId: 'approve', targetId: 'dash-1' },
      new Date(),
    );
    expect(planMismatch.ok).toBe(false);
    if (!planMismatch.ok) {
      expect(planMismatch.code).toBe('kind_mismatch');
      expect(planMismatch.error?.actualKind).toBe('dashboard');
      expect(planMismatch.error?.expectedKinds).toEqual(['record']);
    }
    const execMismatch = (await runTool.execute(
      { actionId: 'approve', targetId: 'dash-1' },
      callCtx({ confirmedAt: Date.now() }),
    )) as ToolJsonObject;
    expect(execMismatch.ok).toBe(false);
    expect(execMismatch.code).toBe('kind_mismatch');
    expect(execMismatch.targetId).toBe('dash-1');
    expect(execMismatch.expectedKinds).toEqual(['record']);

    // ambiguous preserved with candidates hint
    const execAmbiguous = (await runTool.execute(
      { actionId: 'approve' },
      callCtx({ confirmedAt: Date.now() }),
    )) as ToolJsonObject;
    expect(execAmbiguous.ok).toBe(false);
    expect(execAmbiguous.code).toBe('ambiguous');
    expect(Array.isArray(execAmbiguous.candidates)).toBe(true);
    expect((execAmbiguous.candidates as unknown[]).length).toBe(2);

    engine.dispose();
  });
});

describe('#9664: exploreDrill cross_dataset_drill navigate check & catalog routes + scope=all', () => {
  it('exposes routes (rejecting removed list_routes) and filters dashboards before slicing in scope=all', async () => {
    const makeDataDef = (id: string, title: string): DataViewDefinition => ({
      ...ordersDefinition(),
      id,
      title,
      views: [{ id: 'all', title: 'All', config: recordConfig() }],
    });
    const makeDashDef = (id: string, title: string) => ({
      id,
      title,
      kind: 'dashboard' as const,
      views: [{ id: 'main', title: 'Main', config: emptyDashboardConfig() }],
    });

    const engine = new ViewEngine({
      resources: [
        { definition: makeDataDef('d1', 'Data One'), source: memorySource([]) },
        { definition: makeDataDef('d2', 'Data Two'), source: memorySource([]) },
        {
          definition: makeDataDef('d3', 'Data Three'),
          source: memorySource([]),
        },
        { definition: makeDashDef('b1', 'Board One') },
        { definition: makeDashDef('b2', 'Board Two') },
      ],
      store: new MemoryViewStore(),
    });
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });

    const listRoutes = vi.fn(async () => ({
      ok: true,
      routes: ['/custom/health'],
    }));
    const catalogProvider: WowCatalogProvider = {
      listCatalog: vi.fn(async () => ({ ok: true })),
      describeModel: vi.fn(async () => ({ ok: true })),
      describeCommand: vi.fn(async () => ({ ok: true })),
      listRoutes,
    };

    const discover = createCatalogDiscoverTool({ registry, catalogProvider });

    // Schema exposes 'routes' and no longer exposes 'list_routes'
    const actionEnum = (
      discover.parameters.properties as Record<string, { enum?: string[] }>
    ).action.enum;
    expect(actionEnum).toContain('routes');
    expect(actionEnum).not.toContain('list_routes');

    // 'routes' invokes catalogProvider.listRoutes; 'list_routes' is refused
    const routesRes = (await discover.execute(
      { action: 'routes', service: 'orders', context: 'sales' },
      callCtx(),
    )) as ToolJsonObject;
    expect(routesRes.ok).toBe(true);
    expect(routesRes.routes).toEqual(['/custom/health']);

    const listRoutesRes = (await discover.execute(
      { action: 'list_routes', service: 'orders', context: 'sales' },
      callCtx(),
    )) as ToolJsonObject;
    expect(listRoutesRes).toMatchObject({
      ok: false,
      code: 'invalid_arguments',
    });
    expect(listRoutes).toHaveBeenCalledTimes(1);

    // scope='all' with limit=2: 3 data defs precede 2 dashboards -> dashboards MUST NOT be truncated to []
    const listAll = (await discover.execute(
      { action: 'list', scope: 'all', limit: 2 },
      callCtx(),
    )) as ToolJsonObject;
    expect(listAll.ok).toBe(true);
    expect((listAll.definitions as { id: string }[]).map(d => d.id)).toEqual([
      'd1',
      'd2',
    ]);
    expect((listAll.dashboards as { id: string }[]).map(d => d.id)).toEqual([
      'b1',
      'b2',
    ]);

    // scope='dashboards' with limit=1
    const listDash = (await discover.execute(
      { action: 'list', scope: 'dashboards', limit: 1 },
      callCtx(),
    )) as ToolJsonObject;
    expect(listDash.ok).toBe(true);
    expect((listDash.dashboards as { id: string }[]).map(d => d.id)).toEqual([
      'b1',
    ]);

    engine.dispose();
  });

  it('returns structured unsupported error for cross_dataset_drill when explore.navigate is absent and succeeds when present', async () => {
    const cfg: AnalysisViewConfig = {
      ...analysisConfig(),
      groups: [
        {
          field: 'warehouse',
          type: AggregationGroupType.TERMS,
          alias: 'wh',
        },
      ],
      metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
    };
    const srcDef = ordersDefinition({
      views: [{ id: 'byWh', title: 'By Warehouse', config: cfg }],
    });
    const targetDef: DataViewDefinition = {
      ...ordersDefinition(),
      id: 'shipments',
      title: 'Shipments',
      views: [{ id: 'all', title: 'All Shipments', config: recordConfig() }],
    };
    const engine = new ViewEngine({
      resources: [
        {
          definition: srcDef,
          source: memorySource([
            { id: '1', warehouse: 'CN', status: 'PAID', amount: 100 },
          ]),
        },
        { definition: targetDef, source: memorySource([]) },
      ],
      store: new MemoryViewStore(),
    });
    const anaRt = await engine.open('system:orders:byWh');
    if (anaRt.kind !== 'analysis') throw new Error('expected analysis');
    await waitForRuntimeQueryOutcome(anaRt, () => anaRt.apply(), {
      signal: new AbortController().signal,
    });

    const registry = createViewToolRegistry();
    const unregNoNav = registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-no-nav',
      surfaceRole: 'workbench',
      engine,
      runtime: anaRt,
      explore: { canBack: false, canReturnToDashboard: false },
    });

    const explore = createViewExploreTool({ registry });
    const blocked = (await explore.execute(
      {
        targetId: 'ana-no-nav',
        action: 'cross_dataset_drill',
        targetDefinitionId: 'shipments',
        row: { wh: 'CN' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(blocked.ok).toBe(false);
    expect(blocked.code).toBe('unsupported');
    expect(String(blocked.message)).toContain('navigate bridge');
    unregNoNav();

    const navigateSpy = vi.fn();
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-with-nav',
      surfaceRole: 'workbench',
      engine,
      runtime: anaRt,
      explore: {
        canBack: false,
        canReturnToDashboard: false,
        navigate: navigateSpy,
      },
    });
    const allowed = (await explore.execute(
      {
        targetId: 'ana-with-nav',
        action: 'cross_dataset_drill',
        targetDefinitionId: 'shipments',
        row: { wh: 'CN' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(allowed.ok).toBe(true);
    expect(allowed.action).toBe('cross_dataset_drill');
    expect(allowed.targetDefinitionId).toBe('shipments');
    expect(navigateSpy).toHaveBeenCalledTimes(1);

    engine.dispose();
  });
});
