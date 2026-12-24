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
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  actions,
  emptyDashboardConfig,
  type DashboardDefinition,
  type DashboardRuntime,
  type DataViewDefinition,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
  type FormSnapshot,
  type FormToolHandle,
  type SurfaceRegistrationEntry,
} from '../../src/view/index.js';
import { buildActionPlan } from '../../src/view/actionPlan.js';
import { handleAnalysisDrillAction } from '../../src/view/exploreDrill.js';
import { REDACTED_VALUE } from '../../src/view/redact.js';
import { containsMarkerValue, formatBoundedList } from '../../src/view/text.js';
import { resolveSurfaceOrError } from '../../src/view/wait.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function makeBoardDef(config = emptyDashboardConfig()): DashboardDefinition {
  return {
    id: 'board',
    kind: 'dashboard',
    title: 'Board',
    views: [{ id: 'main', title: 'Main', config }],
  };
}

function callCtx(overrides?: Partial<ToolCallContext>): ToolCallContext {
  return {
    signal: new AbortController().signal,
    ...overrides,
  };
}

function makeFormHandle(overrides?: {
  readonly formId?: string;
  readonly open?: boolean;
  readonly snapshot?: Partial<FormSnapshot>;
  readonly submitResult?: Parameters<
    NonNullable<FormToolHandle['submit']>
  >[0] extends never
    ? never
    : Awaited<ReturnType<NonNullable<FormToolHandle['submit']>>>;
  readonly omitSubmit?: boolean;
}): FormToolHandle {
  const formId = overrides?.formId ?? 'form-1';
  const baseSnap: FormSnapshot = {
    formId,
    sessionId: 'sess-1',
    title: 'Create Order',
    commandName: 'orders.CreateOrder',
    mode: 'create',
    risk: 'safe',
    readOnly: false,
    submitting: false,
    dirty: false,
    dirtyFields: [],
    valid: true,
    submitBlockedReason: null,
    fields: [
      {
        path: 'customer',
        label: 'Customer',
        type: 'string',
        required: true,
        visible: true,
        readOnly: false,
        disabled: false,
      },
    ],
    values: { customer: 'Acme' },
    fieldErrors: {},
    formErrors: [],
    ...overrides?.snapshot,
  };
  const handle: FormToolHandle = {
    formId,
    isOpen: () => overrides?.open ?? true,
    snapshot: () => baseSnap,
    validate: () => Promise.resolve([]),
    prefill: () => ({
      applied: [],
      skipped: [],
      rejected: [],
      valid: baseSnap.valid,
      dirtyFields: [],
      fieldErrors: baseSnap.fieldErrors,
      formErrors: baseSnap.formErrors,
    }),
    ...(overrides?.omitSubmit
      ? {}
      : {
          submit: () =>
            Promise.resolve(
              overrides?.submitResult ?? {
                ok: true,
                commandId: 'cmd-1',
                aggregateId: 'agg-1',
              },
            ),
        }),
  };
  return handle;
}

describe('wow-view-engine tools LLM self-correcting errors and structured warnings', () => {
  it('formatBoundedList and containsMarkerValue handle overflow, dedup, and nested markers', () => {
    expect(formatBoundedList(['a', 'b', 'a', 'c'], 2)).toBe('a, b (+1 more)');
    expect(formatBoundedList(['a', 'b'], 2)).toBe('a, b');
    expect(containsMarkerValue(REDACTED_VALUE, REDACTED_VALUE)).toBe(true);
    expect(
      containsMarkerValue({ x: [1, { y: REDACTED_VALUE }] }, REDACTED_VALUE),
    ).toBe(true);
    expect(containsMarkerValue({ x: ['ok', 2, null] }, REDACTED_VALUE)).toBe(
      false,
    );
  });

  it('resolveSurfaceOrError returns actionable 1-step hints across empty, not_found, kind_mismatch, and ambiguous', async () => {
    const registry = createViewToolRegistry();
    const empty = resolveSurfaceOrError(registry, undefined);
    expect(empty.ok).toBe(false);
    if (!empty.ok) {
      expect(String(empty.error.hint)).toContain('open_ad_hoc');
    }

    const emptyNamed = resolveSurfaceOrError(registry, 'ghost');
    expect(emptyNamed.ok).toBe(false);
    if (!emptyNamed.ok) {
      expect(String(emptyNamed.error.hint)).toContain('open_ad_hoc');
    }

    const def = ordersDefinition();
    const boardDef = makeBoardDef();
    const engine = new ViewEngine({
      resources: [
        { definition: def, source: memorySource([]) },
        { definition: boardDef },
      ],
      store: new MemoryViewStore(),
    });
    const boardRt = (await engine.open(
      'system:board:main',
    )) as DashboardRuntime;
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-1',
      surfaceRole: 'workbench',
      engine,
      runtime: boardRt,
    });

    const missing = resolveSurfaceOrError(registry, 'nope');
    expect(missing.ok).toBe(false);
    if (!missing.ok) {
      expect(String(missing.error.hint)).toContain('dash-1');
    }

    const dashMismatch = resolveSurfaceOrError(registry, 'dash-1', ['record']);
    expect(dashMismatch.ok).toBe(false);
    if (!dashMismatch.ok) {
      expect(String(dashMismatch.error.hint)).toContain('dashboard_control');
    }

    const recRt = await engine.open('system:orders:all');
    if (recRt.kind !== 'record') throw new Error('expected record');
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-1',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
    });
    const recMismatch = resolveSurfaceOrError(registry, 'rec-1', ['analysis']);
    expect(recMismatch.ok).toBe(false);
    if (!recMismatch.ok) {
      expect(String(recMismatch.error.hint)).toContain('analysis');
    }

    const ambiguous = resolveSurfaceOrError(registry, undefined);
    expect(ambiguous.ok).toBe(false);
    if (!ambiguous.ok) {
      expect(String(ambiguous.error.hint)).toContain('dash-1');
      expect(String(ambiguous.error.hint)).toContain('rec-1');
    }
  });

  it('view_manage and manageViewExec return specific 1-step hints across precheck denials and failures', async () => {
    const def = ordersDefinition();
    const store = new MemoryViewStore();
    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource([]) }],
      store,
    });
    const rt = await engine.open('system:orders:all');
    if (rt.kind !== 'record') throw new Error('expected record');

    let clock = 1000;
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const unregister = registry.registerSurface({
      kind: 'record',
      targetId: 'rec-1',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
    });

    const manage = createViewEngineTools({
      registry,
      profile: 'full',
      now: () => clock,
      viewManagePolicy: {
        enabled: true,
        allowSavePersonal: true,
        allowSaveShared: false,
        allowDelete: true,
      },
    }).find(t => t.name === 'view_manage')!;

    // 1. Code-declared system view save -> hint to use save_as
    const sysSave = (await manage.execute(
      { action: 'save' },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(sysSave.code).toBe('forbidden');
    expect(String(sysSave.hint)).toContain('save_as');

    // 2. delete without instanceId -> hint to inspect views
    const badDel = (await manage.execute(
      { action: 'delete' },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(badDel.code).toBe('forbidden');
    expect(String(badDel.hint)).toContain('view_inspect');

    // 3. Unsupported action -> lists supported actions
    const badAct = (await manage.execute(
      { action: 'bogus_action' },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(badAct.code).toBe('forbidden');
    expect(String(badAct.hint)).toContain('resolve_conflict');

    // 4. Policy-blocked shared save_as -> do not retry hint
    const blockedShared = (await manage.execute(
      { action: 'save_as', title: 'Shared', audience: 'shared' },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(blockedShared.code).toBe('forbidden');
    expect(String(blockedShared.hint)).toContain('do not retry');

    // 5. Conflict error in execute catch -> resolve_conflict hint
    const renameTarget = await engine.saveAs(rt, {
      title: 'Rename target',
      scope: 'personal',
    });
    vi.spyOn(engine, 'rename').mockRejectedValueOnce(
      new Error('revision conflict while saving'),
    );
    await manage.confirmation!(
      { action: 'rename', instanceId: renameTarget.id, title: 'Renamed' },
      callCtx({ callId: 'c-conf' }),
    );
    clock += 10;
    const conflictErr = (await manage.execute(
      { action: 'rename', instanceId: renameTarget.id, title: 'Renamed' },
      callCtx({ callId: 'c-conf', confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(conflictErr.code).toBe('failed');
    expect(String(conflictErr.hint)).toContain('resolve_conflict');

    // 6. Save without active surface -> hint to mount/pass targetId
    unregister();
    const noSurfaceSave = (await manage.execute(
      { action: 'save' },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(String(noSurfaceSave.hint)).toContain('targetId');

    // 7. No ViewEngine -> hint to register ViewEngine
    registry.setHostContext({ engine: undefined });
    const noEngine = (await manage.execute(
      { action: 'rename', instanceId: 'v-1', title: 'T' },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(String(noEngine.hint)).toContain('ViewEngine');
  });

  it('actionPlan & view_run_action emit 1-step hints (alt place, kanban lanes, provider codes) and partial-failure warnings', async () => {
    const def = ordersDefinition({
      fields: ordersDefinition().fields.map(f =>
        f.name === 'status'
          ? {
              ...f,
              kind: 'enum' as const,
              options: [
                { value: 'NEW', label: 'New' },
                { value: 'DONE', label: 'Done' },
              ],
            }
          : f,
      ),
    });
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            { id: 'r1', status: 'NEW', warehouse: 'CN', amount: 10 },
            { id: 'r2', status: 'NEW', warehouse: 'CN', amount: 20 },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const rt = await engine.open('system:orders:all');
    if (rt.kind !== 'record') throw new Error('expected record');
    await new Promise(resolve => setTimeout(resolve, 10));

    let calls = 0;
    const declared = actions([
      {
        id: 'approve',
        label: 'Approve',
        on: ['row', 'bulk'],
        run: row => {
          calls += 1;
          if (row.key === 'r2') {
            return Promise.reject(new Error('r2 locked'));
          }
          return Promise.resolve();
        },
      },
      {
        id: 'moveStatus',
        label: 'Move Status',
        on: ['row'],
        moves: 'status',
        run: () => Promise.resolve(),
      },
    ]);

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-1',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      declaredActions: declared,
    });

    const policy = {
      enabled: true,
      allowedActions: ['approve', 'moveStatus', 'other'],
      maxBulkCount: 5,
    };

    // 1. Action exists at another place -> hint names exact place
    const wrongPlace = buildActionPlan(
      { registry, policy },
      { actionId: 'moveStatus', place: 'bulk', rowKeys: ['r1', 'r2'] },
      new Date(1000),
    );
    expect(wrongPlace.ok).toBe(false);
    if (!wrongPlace.ok) {
      expect(wrongPlace.hint).toContain('"row"');
    }

    // 2. Unknown action at place with available actions -> lists available actions
    const unknownAtPlace = buildActionPlan(
      { registry, policy },
      { actionId: 'other', place: 'row', rowKeys: ['r1'] },
      new Date(1000),
    );
    expect(unknownAtPlace.ok).toBe(false);
    if (!unknownAtPlace.ok) {
      expect(unknownAtPlace.hint).toContain('approve');
      expect(unknownAtPlace.details?.availableActions).toContain('approve');
    }

    // 3. Kanban move without moveToLane lists valid enum lane values
    const missingLane = buildActionPlan(
      { registry, policy },
      { actionId: 'moveStatus', place: 'row', rowKeys: ['r1'] },
      new Date(1000),
    );
    expect(missingLane.ok).toBe(false);
    if (!missingLane.ok) {
      expect(missingLane.hint).toContain('NEW, DONE');
    }

    // 4. Empty allowedActions hint when non-whitelisted
    const emptyWhitelist = buildActionPlan(
      { registry, policy: { enabled: true, allowedActions: [] } },
      { actionId: 'approve', place: 'row', rowKeys: ['r1'] },
      new Date(1000),
    );
    expect(emptyWhitelist.ok).toBe(false);
    if (!emptyWhitelist.ok) {
      expect(emptyWhitelist.hint).toContain('No actions are whitelisted');
    }

    // 5. Partial bulk failure emits structured warning
    let clock = 1000;
    const runActionTool = createViewEngineTools({
      registry,
      profile: 'full',
      now: () => clock,
      actionPolicy: policy,
    }).find(t => t.name === 'view_run_action')!;
    const bulkArgs = {
      actionId: 'approve',
      place: 'bulk',
      rowKeys: ['r1', 'r2'],
    };
    await runActionTool.confirmation!(bulkArgs, callCtx({ callId: 'act-1' }));
    clock += 10;
    const partial = (await runActionTool.execute(
      bulkArgs,
      callCtx({ callId: 'act-1', confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(calls).toBe(2);
    expect(partial.ok).toBe(true);
    expect(partial.warnings).toEqual([
      expect.stringContaining('Action completed partially'),
    ]);

    // 6. Provider partial failure warning & provider error code hints
    let providerResponse:
      | {
          readonly ok: true;
          readonly kind: 'completed';
          readonly succeededKeys?: readonly string[];
          readonly failed?: readonly {
            readonly key: string;
            readonly reason: string;
          }[];
          readonly unknown?: readonly {
            readonly key: string;
            readonly reason: string;
          }[];
        }
      | {
          readonly ok: false;
          readonly code: 'not_found' | 'disabled' | 'refused' | 'failed';
          readonly message: string;
        } = {
      ok: true,
      kind: 'completed',
      succeededKeys: ['r1'],
      failed: [{ key: 'r2', reason: 'locked' }],
    };
    registry.updateSurface({
      kind: 'record',
      targetId: 'rec-1',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      actionProvider: {
        listBulkActions: () => [
          {
            id: 'customBulk',
            label: 'Custom Bulk',
            place: 'bulk',
            tone: 'default',
            available: true,
            disabledReason: null,
            asksFirst: false,
            hasForm: false,
          },
        ],
        runAction: () => Promise.resolve(providerResponse),
      },
    });
    const runProviderTool = createViewEngineTools({
      registry,
      profile: 'full',
      now: () => clock,
      actionPolicy: { enabled: true, allowedActions: ['customBulk'] },
    }).find(t => t.name === 'view_run_action')!;

    const pArgs = {
      actionId: 'customBulk',
      place: 'bulk',
      rowKeys: ['r1', 'r2'],
    };
    await runProviderTool.confirmation!(pArgs, callCtx({ callId: 'p1' }));
    clock += 10;
    const pPartial = (await runProviderTool.execute(
      pArgs,
      callCtx({ callId: 'p1', confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(pPartial.ok).toBe(true);
    expect(pPartial.warnings).toEqual([
      expect.stringContaining('Action completed partially'),
    ]);

    // Provider runner where every asked record failed (even with succeededKeys omitted) -> failed
    providerResponse = {
      ok: true,
      kind: 'completed',
      failed: [
        { key: 'r1', reason: 'locked' },
        { key: 'r2', reason: 'denied' },
      ],
    };
    await runProviderTool.confirmation!(
      pArgs,
      callCtx({ callId: 'p-all-fail' }),
    );
    clock += 10;
    const pAllFailed = (await runProviderTool.execute(
      pArgs,
      callCtx({ callId: 'p-all-fail', confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(pAllFailed.ok).toBe(false);
    expect(pAllFailed.code).toBe('failed');
    expect(pAllFailed.message).toBe('locked');

    // Provider runner where no record succeeded and one is unknown -> outcome_unknown
    providerResponse = {
      ok: true,
      kind: 'completed',
      succeededKeys: [],
      failed: [{ key: 'r1', reason: 'locked' }],
      unknown: [{ key: 'r2', reason: 'timed out' }],
    };
    await runProviderTool.confirmation!(
      pArgs,
      callCtx({ callId: 'p-all-unk' }),
    );
    clock += 10;
    const pAllUnknown = (await runProviderTool.execute(
      pArgs,
      callCtx({ callId: 'p-all-unk', confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(pAllUnknown.ok).toBe(false);
    expect(pAllUnknown.code).toBe('outcome_unknown');
    expect(pAllUnknown.message).toBe('timed out');

    for (const code of [
      'not_found',
      'disabled',
      'refused',
      'failed',
    ] as const) {
      providerResponse = { ok: false, code, message: `err-${code}` };
      await runProviderTool.confirmation!(
        pArgs,
        callCtx({ callId: `p-${code}` }),
      );
      clock += 10;
      const res = (await runProviderTool.execute(
        pArgs,
        callCtx({ callId: `p-${code}`, confirmedAt: clock }),
      )) as ToolJsonObject;
      expect(res.code).toBe(code);
      expect(typeof res.hint).toBe('string');
    }
  });

  it('form_submit returns 1-step hints across gates, validation errors, submit codes, and truncated data warning', async () => {
    const registry = createViewToolRegistry();
    let clock = 1000;

    // 1. Open form with validation errors exposes fieldErrors, formErrors, and hint
    const invalidHandle = makeFormHandle({
      formId: 'f-invalid',
      snapshot: {
        valid: false,
        fieldErrors: { customer: 'Customer is required' },
        formErrors: ['Fill required fields'],
      },
    });
    registry.registerForm(invalidHandle);

    const submitTool = createViewEngineTools({
      registry,
      profile: 'full',
      now: () => clock,
      maxOutputBytes: 220,
      submitPolicy: {
        enabled: true,
        allowedFormIds: ['f-invalid', 'f-big', 'f-err'],
      },
    }).find(t => t.name === 'form_submit')!;

    // Wrong formId lists open availableFormIds in hint
    const missingForm = (await submitTool.execute(
      { formId: 'f-missing' },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(missingForm.code).toBe('not_found');
    expect(missingForm.availableFormIds).toContain('f-invalid');
    expect(String(missingForm.hint)).toContain('f-invalid');

    const validationFail = (await submitTool.execute(
      { formId: 'f-invalid' },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(validationFail.code).toBe('validation_failed');
    expect(validationFail.fieldErrors).toEqual({
      customer: 'Customer is required',
    });
    expect(validationFail.formErrors).toEqual(['Fill required fields']);
    expect(String(validationFail.hint)).toContain('form_prefill');

    // 2. Oversized submit response data emits truncation warning
    const bigHandle = makeFormHandle({
      formId: 'f-big',
      submitResult: {
        ok: true,
        commandId: 'c1',
        data: { huge: 'x'.repeat(26_000) },
      },
    });
    registry.registerForm(bigHandle);
    await submitTool.confirmation!(
      { formId: 'f-big' },
      callCtx({ callId: 'b1' }),
    );
    clock += 10;
    const bigRes = (await submitTool.execute(
      { formId: 'f-big' },
      callCtx({ callId: 'b1', confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(bigRes.ok).toBe(true);
    expect(bigRes.outputTruncated).toBe(true);
    expect(bigRes.warnings).toEqual([
      expect.stringContaining('response data was truncated'),
    ]);

    // 3. handle.submit failure returns mapped 1-step hint
    const errHandle = makeFormHandle({
      formId: 'f-err',
      submitResult: {
        ok: false,
        code: 'conflict',
        message: 'stale version',
      },
    });
    registry.registerForm(errHandle);
    await submitTool.confirmation!(
      { formId: 'f-err' },
      callCtx({ callId: 'e1' }),
    );
    clock += 10;
    const conflictRes = (await submitTool.execute(
      { formId: 'f-err' },
      callCtx({ callId: 'e1', confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(conflictRes.code).toBe('conflict');
    expect(String(conflictRes.hint)).toContain('form_inspect');
  });

  it('view_explore & exploreDrill return 1-step hints and cross-dataset unmatched warnings', async () => {
    const baseOrders = ordersDefinition();
    const ordersDef = ordersDefinition({
      analysis: {
        ...baseOrders.analysis!,
        fields: [
          ...baseOrders.analysis!.fields,
          {
            field: 'status',
            groups: [AggregationGroupType.TERMS],
            functions: [],
          },
        ],
      },
      views: [
        ...(baseOrders.views ?? []),
        {
          id: 'by-wh-status',
          title: 'By WH and Status',
          config: analysisConfig({
            groups: [
              {
                type: AggregationGroupType.TERMS,
                field: 'warehouse',
                alias: 'wh',
              },
              {
                type: AggregationGroupType.TERMS,
                field: 'status',
                alias: 'st',
              },
            ],
            metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
          }),
        },
      ],
    });
    const shipmentsDef: DataViewDefinition = ordersDefinition({
      id: 'shipments',
      title: 'Shipments',
      fields: [
        { name: 'id', label: 'ID', kind: 'string' },
        { name: 'warehouse', label: 'Warehouse', kind: 'string' },
      ],
      views: [{ id: 'all', title: 'All Shipments', config: recordConfig() }],
    });
    const boardDef = makeBoardDef();
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDef,
          source: memorySource([
            { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 10 },
          ]),
        },
        { definition: shipmentsDef, source: memorySource([]) },
        { definition: boardDef },
      ],
      store: new MemoryViewStore(),
    });
    const analysisRt = await engine.open('system:orders:by-wh-status');
    if (analysisRt.kind !== 'analysis') throw new Error('expected analysis');

    const registry = createViewToolRegistry();
    const navigate = vi.fn();
    const switchView = vi.fn().mockResolvedValue({
      ok: false,
      blockedBy: 'dirty',
      message: 'Unsaved edits',
    });
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'an-1',
      surfaceRole: 'workbench',
      engine,
      runtime: analysisRt,
      switchView,
      explore: {
        canBack: false,
        canReturnToDashboard: false,
        navigate,
      },
    });

    const explore = createViewEngineTools({ registry, profile: 'full' }).find(
      t => t.name === 'view_explore',
    )!;

    // 1. Missing row names exact group aliases
    const missingRow = (await explore.execute(
      { action: 'drill_records' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingRow.code).toBe('invalid_arguments');
    expect(String(missingRow.hint)).toContain('wh, st');

    // 2. cross_dataset_drill missing & unknown targetDefinitionId list availableDefinitions
    const missingTarget = (await explore.execute(
      { action: 'cross_dataset_drill', row: { wh: 'CN', st: 'NEW' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingTarget.availableDefinitions).toContain('shipments');
    expect(String(missingTarget.hint)).toContain('shipments');

    const badTarget = (await explore.execute(
      {
        action: 'cross_dataset_drill',
        row: { wh: 'CN', st: 'NEW' },
        targetDefinitionId: 'nonexistent',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(badTarget.code).toBe('not_found');
    expect(String(badTarget.hint)).toContain('shipments');

    // 3. cross_dataset_drill with unmatched group emits structured warning
    const partialDrill = (await explore.execute(
      {
        action: 'cross_dataset_drill',
        row: { wh: 'CN', st: 'NEW' },
        targetDefinitionId: 'shipments',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(partialDrill.ok).toBe(true);
    expect(partialDrill.warnings).toEqual([
      expect.stringContaining('could not be mapped'),
    ]);

    // 4. split_by missing splitField lists availableSplitFields
    const missingSplit = (await explore.execute(
      { action: 'split_by', row: { wh: 'CN', st: 'NEW' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingSplit.code).toBe('invalid_arguments');
    expect(Array.isArray(missingSplit.availableSplitFields)).toBe(true);
    expect(String(missingSplit.hint)).toContain('available groupable fields');

    // 5. navigate blocked_dirty asks the user to save or discard
    const dirtyNav = (await explore.execute(
      { action: 'open_view', navigation: { instanceId: 'v-2' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(dirtyNav.code).toBe('blocked_dirty');
    expect(String(dirtyNav.hint)).toContain('save or discard');
    expect(String(dirtyNav.hint)).not.toContain('forceDiscardDirty');

    // 6. Direct handleAnalysisDrillAction unsupported action hint
    const surface = registry.resolveSurface('an-1');
    if (surface.status !== 'ok') throw new Error('expected surface');
    const badExplore = await handleAnalysisDrillAction(
      surface.entry as SurfaceRegistrationEntry,
      analysisRt,
      'unknown_drill',
      { row: { wh: 'CN', st: 'NEW' } },
      () => undefined,
      24_576,
      () => undefined,
      {},
    );
    expect(badExplore.code).toBe('invalid_arguments');
    expect(String(badExplore.hint)).toContain('drill_records');
  });

  it('field_lookup_values emits incomplete value_candidates warnings and availablePanels/availableFormIds hints', async () => {
    const def = ordersDefinition();
    const boardDef = makeBoardDef();
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 10 },
          ]),
        },
        { definition: boardDef },
      ],
      store: new MemoryViewStore(),
    });
    const recRt = await engine.open('system:orders:all');
    if (recRt.kind !== 'record') throw new Error('expected record');
    vi.spyOn(recRt, 'valueCandidates').mockReturnValue({
      field: 'region',
      search: () =>
        Promise.resolve({
          complete: false,
          values: [{ value: 'CN', count: 1 }],
        }),
    });

    const boardRt = (await engine.open(
      'system:board:main',
    )) as DashboardRuntime;
    boardRt.setBuilding(true);
    const filterName = boardRt.addFilter({
      label: 'Region',
      type: 'text',
    })!;
    vi.spyOn(boardRt, 'valueCandidates').mockReturnValue({
      field: 'region',
      search: () =>
        Promise.resolve({
          complete: false,
          values: [{ value: 'APAC', count: 3 }],
        }),
    });

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-1',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-1',
      surfaceRole: 'embed',
      engine,
      runtime: boardRt,
    });
    registry.registerForm(makeFormHandle({ formId: 'open-form-1' }));

    const lookup = createViewEngineTools({ registry, profile: 'full' }).find(
      t => t.name === 'field_lookup_values',
    )!;

    // 1. Surface incomplete value_candidates warning
    const surfCand = (await lookup.execute(
      { targetId: 'rec-1', field: 'warehouse', mode: 'value_candidates' },
      callCtx(),
    )) as ToolJsonObject;
    expect(surfCand.ok).toBe(true);
    expect(surfCand.warnings).toEqual([
      expect.stringContaining('complete: false'),
    ]);

    // 2. Dashboard filter incomplete value_candidates warning (explicit & auto fallback)
    const dashCand = (await lookup.execute(
      {
        targetId: 'dash-1',
        source: 'dashboard_filter',
        field: filterName,
        mode: 'value_candidates',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashCand.warnings).toEqual([
      expect.stringContaining('complete: false'),
    ]);

    const dashAutoCand = (await lookup.execute(
      { targetId: 'dash-1', source: 'dashboard_filter', field: filterName },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashAutoCand.warnings).toEqual([
      expect.stringContaining('complete: false'),
    ]);

    // 3. Missing open form lists availableFormIds in hint
    const missingForm = (await lookup.execute(
      { source: 'form', formId: 'nope', field: 'customer' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingForm.availableFormIds).toEqual(['open-form-1']);
    expect(String(missingForm.hint)).toContain('open-form-1');

    // 4. Missing dashboard panelId includes hint
    const missingPanel = (await lookup.execute(
      { targetId: 'dash-1', panelId: 'bad-panel', field: 'warehouse' },
      callCtx(),
    )) as ToolJsonObject;
    expect(missingPanel.code).toBe('not_found');
    expect(String(missingPanel.hint)).toContain('panelId');
  });
});
