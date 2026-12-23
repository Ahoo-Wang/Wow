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

import { StrictMode } from 'react';
import { act, render, waitFor } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  actions,
  emptyDashboardConfig,
  type RecordAction,
} from '@ahoo-wang/wow-view-engine';
import {
  ToolRegistryContext,
  useRegisterDashboard,
  useRegisterForm,
  useRegisterPendingActionForm,
  useRegisterWorkbench,
} from '../../src/registry/index.js';
import {
  useRecordActions,
  type RecordActionsController,
} from '@ahoo-wang/wow-view-engine/react';
import {
  ActionRefusedError,
  memorySource,
} from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
  type FormToolHandle,
  type WorkbenchActionProvider,
} from '../../src/view/index.js';
import { ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(overrides?: {
  aborted?: boolean;
  callId?: string;
  confirmedAt?: number;
}): ToolCallContext {
  const controller = new AbortController();
  if (overrides?.aborted) controller.abort();
  return {
    signal: controller.signal,
    ...(overrides?.callId ? { callId: overrides.callId } : {}),
    ...(overrides?.confirmedAt !== undefined
      ? { confirmedAt: overrides.confirmedAt }
      : {}),
  };
}

describe('view_manage, form tools, and view_run_action edge cases', () => {
  it('covers view_manage policy denials, save on system vs personal, dashboard copyPanelView/saveOwnedView, and resolve_conflict', async () => {
    let allowCreatePersonal = false;
    const store = new MemoryViewStore({
      permissions: () => ({
        createPersonal: allowCreatePersonal,
        createShared: false,
        editSystem: false,
        setDefault: true,
        reorder: true,
        instance: () => ({
          save: true,
          rename: true,
          delete: true,
          changeAudience: true,
        }),
      }),
    });
    const engine = new ViewEngine({
      resources: [
        { definition: ordersDefinition(), source: memorySource([]) },
        {
          definition: {
            id: 'dash-m',
            title: 'Dash',
            kind: 'dashboard',
            views: [
              { id: 'main', title: 'Main', config: emptyDashboardConfig() },
            ],
          },
        },
      ],
      store,
    });
    const recRt = await engine.open('system:orders:all');
    if (recRt.kind !== 'record') throw new Error('expected record');

    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-m',
      surfaceRole: 'workbench',
      engine,
      runtime: recRt,
    });

    // Restrictive policy
    const restrictedTools = createViewEngineTools({
      registry,
      profile: 'full',
      viewManagePolicy: {
        enabled: true,
        allowSavePersonal: false,
        allowSaveShared: false,
        allowPublishSystem: false,
        allowDelete: false,
      },
    });
    const rManage = restrictedTools.find(t => t.name === 'view_manage')!;
    expect(
      (
        (await rManage.execute(
          { action: 'save' },
          callCtx({ aborted: true }),
        )) as ToolJsonObject
      ).code,
    ).toBe('aborted');
    expect(await rManage.precheck?.({ action: 'save' })).toEqual(
      expect.objectContaining({ allowed: false }),
    );
    expect(
      await rManage.precheck?.({
        action: 'save_as',
        audience: 'personal',
        title: 'x',
      }),
    ).toEqual(expect.objectContaining({ allowed: false }));
    expect(
      await rManage.precheck?.({
        action: 'save_as',
        audience: 'shared',
        title: 'x',
      }),
    ).toEqual(expect.objectContaining({ allowed: false }));
    expect(
      await rManage.precheck?.({
        action: 'publish_as_system',
        instanceId: 'x',
      }),
    ).toEqual(expect.objectContaining({ allowed: false }));
    expect(
      await rManage.precheck?.({ action: 'delete', instanceId: 'x' }),
    ).toEqual(expect.objectContaining({ allowed: false }));
    expect(
      await rManage.precheck?.({
        action: 'change_audience',
        audience: 'shared',
        instanceId: 'x',
      }),
    ).toEqual(expect.objectContaining({ allowed: false }));
    expect(
      await rManage.precheck?.({
        action: 'rename',
        instanceId: 'x',
        title: 'y',
      }),
    ).toEqual(expect.objectContaining({ allowed: false }));
    expect(await rManage.precheck?.({ action: 'bogus' })).toEqual(
      expect.objectContaining({ allowed: false }),
    );

    // Permissive policy but engine permission createPersonal=false blocks save_as
    const openTools = createViewEngineTools({
      registry,
      profile: 'full',
      viewManagePolicy: {
        enabled: true,
        allowSavePersonal: true,
        allowSaveShared: true,
        allowPublishSystem: true,
        allowDelete: true,
      },
    });
    const manage = openTools.find(t => t.name === 'view_manage')!;
    expect(
      await manage.precheck?.({
        action: 'save_as',
        audience: 'personal',
        title: 'x',
      }),
    ).toEqual(expect.objectContaining({ allowed: false }));
    expect(
      await manage.precheck?.({ action: 'publish_as_system', instanceId: 'x' }),
    ).toEqual(expect.objectContaining({ allowed: false }));

    // Grant createPersonal and save a personal view, then save in place + missing args checks
    allowCreatePersonal = true;
    const confirmManage = async (args: ToolJsonObject) => {
      await manage.confirmation?.(args, callCtx());
      return (await manage.execute(
        args,
        callCtx({ confirmedAt: Date.now() }),
      )) as ToolJsonObject;
    };
    const saved = await confirmManage({
      action: 'save_as',
      title: 'Personal 1',
      audience: 'personal',
    });
    expect(saved.ok).toBe(true);
    const savedId = saved.instanceId as string;

    const personalRt = await engine.open(savedId);
    if (personalRt.kind !== 'record') throw new Error('expected record');
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-p',
      surfaceRole: 'modal',
      engine,
      runtime: personalRt,
    });
    personalRt.edit({ pageSize: 10 });
    const inPlace = await confirmManage({ targetId: 'rec-p', action: 'save' });
    expect(inPlace.ok).toBe(true);

    // Invalid args checks
    expect((await confirmManage({ action: 'rename', title: '' })).code).toBe(
      'invalid_arguments',
    );
    expect(
      (await confirmManage({ action: 'duplicate', title: 'x' })).code,
    ).toBe('invalid_arguments');
    expect((await confirmManage({ action: 'delete' })).code).toBe('forbidden');
    expect((await confirmManage({ action: 'add_to_dashboard' })).code).toBe(
      'invalid_arguments',
    );
    expect((await confirmManage({ action: 'save_owned_view' })).code).toBe(
      'kind_mismatch',
    );
    expect(
      (
        await confirmManage({
          action: 'resolve_conflict',
          conflictResolution: 'retry',
        })
      ).code,
    ).toBe('not_found');

    engine.dispose();
  });

  it('covers form_inspect, form_prefill, and form_submit error and edge branches', async () => {
    const registry = createViewToolRegistry();
    const tools = createViewEngineTools({
      registry,
      profile: 'full',
      submitPolicy: {
        enabled: true,
        allowedFormIds: ['form-ok'],
      },
    });
    const inspectF = tools.find(t => t.name === 'form_inspect')!;
    const prefillF = tools.find(t => t.name === 'form_prefill')!;
    const submitF = tools.find(t => t.name === 'form_submit')!;

    // Aborted, empty-state probe, and explicit missing formId
    expect(
      (
        (await inspectF.execute(
          {},
          callCtx({ aborted: true }),
        )) as ToolJsonObject
      ).code,
    ).toBe('aborted');
    expect(await inspectF.execute({}, callCtx())).toEqual(
      expect.objectContaining({
        ok: true,
        hasOpenForm: false,
        openForms: [],
      }),
    );
    expect(
      (
        (await inspectF.execute(
          { formId: 'missing-form' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('not_found');
    expect(
      (
        (await prefillF.execute(
          { values: { a: 1 } },
          callCtx({ aborted: true }),
        )) as ToolJsonObject
      ).code,
    ).toBe('aborted');
    expect(
      (
        (await prefillF.execute(
          { values: { a: 1 } },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('not_found');
    expect(
      (
        (await submitF.execute(
          {},
          callCtx({ aborted: true }),
        )) as ToolJsonObject
      ).code,
    ).toBe('aborted');
    expect(await submitF.precheck?.({})).toEqual(
      expect.objectContaining({ allowed: false }),
    );

    let readOnly = false;
    let submitting = false;
    let valid = true;
    let submitMode: 'none' | 'fail' | 'validate_fail' = 'none';
    const values: Record<string, unknown> = { a: 'init', b: 'keep' };

    const handle: FormToolHandle = {
      formId: 'form-ok',
      isOpen: () => true,
      snapshot: () => ({
        formId: 'form-ok',
        sessionId: 's1',
        title: 'Test Form',
        mode: 'action',
        risk: 'safe',
        readOnly,
        submitting,
        dirty: true,
        dirtyFields: ['a'],
        valid,
        submitBlockedReason: null,
        fields: [
          {
            path: 'a',
            label: 'A',
            type: 'string',
            required: true,
            visible: true,
            readOnly: false,
            disabled: false,
          },
          {
            path: 'b',
            label: 'B',
            type: 'string',
            required: false,
            visible: true,
            readOnly: false,
            disabled: true,
          },
          {
            path: 'h',
            label: 'Hidden',
            type: 'string',
            required: false,
            visible: false,
            readOnly: false,
            disabled: false,
          },
        ],
        values: { ...values },
        fieldErrors: valid ? {} : ({ a: 'Invalid' } as Record<string, string>),
        formErrors: [],
      }),
      prefill: patch => {
        const applied: {
          path: string;
          value: (typeof patch.values)[string];
        }[] = [];
        for (const [k, v] of Object.entries(patch.values)) {
          values[k] = v;
          applied.push({ path: k, value: v });
        }
        return {
          applied,
          skipped: [],
          rejected: [],
          valid,
          dirtyFields: ['a'],
          fieldErrors: {},
          formErrors: [],
        };
      },
      validate: () =>
        Promise.resolve(valid ? [] : [{ path: 'a', message: 'Invalid' }]),
      get submit() {
        if (submitMode === 'none') return undefined;
        return () =>
          Promise.resolve(
            submitMode === 'fail'
              ? ({ ok: false, code: 'failed', message: 'Boom' } as const)
              : ({
                  ok: false,
                  code: 'validation_failed',
                  message: 'Bad',
                  fieldErrors: { a: 'Bad A' },
                } as const),
          );
      },
    };
    registry.registerForm(handle);

    // includeHidden
    const withHidden = (await inspectF.execute(
      { includeHidden: true },
      callCtx(),
    )) as ToolJsonObject;
    expect((withHidden.fields as unknown[]).length).toBe(3);

    // prefill overwriteDirty + clearFields + disabled rejection + readOnly rejection
    const p1 = (await prefillF.execute(
      {
        values: { a: 'new', b: 'nope' },
        clearFields: ['a'],
        overwriteDirty: true,
        validate: false,
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(p1.ok).toBe(true);
    expect((p1.rejected as { path: string; reason: string }[])[0].reason).toBe(
      'disabled',
    );

    readOnly = true;
    expect(
      (
        (await prefillF.execute(
          { values: { a: 'x' } },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('forbidden');
    expect(await submitF.precheck?.({})).toEqual(
      expect.objectContaining({ allowed: false }),
    );
    readOnly = false;

    submitting = true;
    expect(await submitF.precheck?.({})).toEqual(
      expect.objectContaining({ allowed: false }),
    );
    submitting = false;

    // Missing submit handler -> unsupported
    expect(await submitF.precheck?.({})).toEqual(
      expect.objectContaining({ allowed: false }),
    );

    // Invalid form blocks execute
    submitMode = 'validate_fail';
    valid = false;
    expect(
      (
        (await submitF.execute(
          {},
          callCtx({ confirmedAt: Date.now() }),
        )) as ToolJsonObject
      ).code,
    ).toBe('validation_failed');
    valid = true;

    // Submit returns validation_failed & failed
    values.a = 'restored';
    await submitF.confirmation?.({}, callCtx({ callId: 'f1' }));
    expect(
      (
        (await submitF.execute(
          {},
          callCtx({ callId: 'f1', confirmedAt: Date.now() }),
        )) as ToolJsonObject
      ).code,
    ).toBe('validation_failed');
    submitMode = 'fail';
    await submitF.confirmation?.({}, callCtx({ callId: 'f2' }));
    expect(
      (
        (await submitF.execute(
          {},
          callCtx({ callId: 'f2', confirmedAt: Date.now() }),
        )) as ToolJsonObject
      ).code,
    ).toBe('failed');
  });

  it('covers view_run_action actionProvider paths, detail/bulk fallback, ActionRefusedError, and allowDanger', async () => {
    const def = ordersDefinition({
      fields: ordersDefinition().fields.map(f =>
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
      ],
    });
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 100 },
            { id: 'o2', warehouse: 'CN', status: 'PAID', amount: 200 },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const rt = await engine.open('system:orders:all');
    if (rt.kind !== 'record') throw new Error('expected record');

    let providerOutcome: Awaited<
      ReturnType<NonNullable<WorkbenchActionProvider['runAction']>>
    > = {
      ok: true,
      kind: 'opened_form',
      formId: 'action:edit:row',
      title: 'Edit Order',
    };
    const actionProvider: WorkbenchActionProvider = {
      listGlobalActions: () => [
        {
          id: 'sync',
          label: 'Sync',
          place: 'global',
          tone: 'default',
          available: true,
          disabledReason: null,
          asksFirst: false,
          hasForm: false,
        },
      ],
      listBulkActions: () => [
        {
          id: 'bulkEdit',
          label: 'Bulk Edit',
          place: 'bulk',
          tone: 'default',
          available: true,
          disabledReason: null,
          asksFirst: false,
          hasForm: true,
        },
      ],
      listRowActions: () => [
        {
          id: 'edit',
          label: 'Edit',
          place: 'row',
          tone: 'default',
          available: true,
          disabledReason: null,
          asksFirst: false,
          hasForm: true,
        },
      ],
      runAction: () => Promise.resolve(providerOutcome),
    };

    const declared = actions([
      {
        id: 'refuseMe',
        label: 'Refuse',
        run: () => Promise.reject(new ActionRefusedError('Server refused')),
      },
      {
        id: 'dangerOp',
        label: 'Danger',
        tone: 'danger',
        run: () => Promise.resolve(),
      },
      {
        id: 'withForm',
        label: 'With Form',
        form: { note: { label: 'Note' } },
        run: () => Promise.resolve(),
      },
      {
        id: 'moveIt',
        label: 'Move',
        moves: 'status',
        run: () => Promise.resolve(),
      },
    ]);

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'prov-wb',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      actionProvider,
      declaredActions: declared,
      detail: {
        openKey: 'o1',
        status: 'success',
        record: { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 100 },
        open: () => {},
        close: () => {},
      },
    });

    const tools = createViewEngineTools({
      registry,
      profile: 'operator',
      actionPolicy: {
        enabled: true,
        allowedActions: [
          'sync',
          'edit',
          'bulkEdit',
          'refuseMe',
          'dangerOp',
          'withForm',
          'moveIt',
        ],
        allowDanger: true,
        maxBulkCount: 5,
      },
    });
    const query = tools.find(t => t.name === 'view_query')!;
    const runAction = tools.find(t => t.name === 'view_run_action')!;
    await query.execute({ refresh: true }, callCtx());

    // Aborted, missing actionId, missing confirmedAt
    expect(
      (
        (await runAction.execute(
          { actionId: 'sync' },
          callCtx({ aborted: true }),
        )) as ToolJsonObject
      ).code,
    ).toBe('aborted');
    expect(
      (
        (await runAction.execute(
          {},
          callCtx({ confirmedAt: Date.now() }),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await runAction.execute(
          { actionId: 'sync' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('confirmation_required');

    // Provider opened_form, completed, and refused
    const confirmAction = async (args: ToolJsonObject) => {
      await runAction.confirmation?.(args, callCtx());
      return (await runAction.execute(
        args,
        callCtx({ confirmedAt: Date.now() }),
      )) as ToolJsonObject;
    };
    const opened = await confirmAction({
      actionId: 'edit',
      place: 'row',
      rowKeys: ['o1'],
    });
    expect(opened.ok).toBe(true);
    expect(opened.kind).toBe('opened_form');

    providerOutcome = {
      ok: true,
      kind: 'completed',
      succeededKeys: ['o1'],
      message: 'Done',
    };
    const completed = await confirmAction({
      actionId: 'sync',
      place: 'global',
    });
    expect(completed.ok).toBe(true);
    expect(completed.kind).toBe('completed');

    providerOutcome = { ok: false, code: 'refused', message: 'Denied' };
    expect(
      (await confirmAction({ actionId: 'sync', place: 'global' })).code,
    ).toBe('refused');

    // Declared action error branches: ActionRefusedError, allowDanger=true succeeds, hasForm without provider unsupported, missing moveToLane
    registry.registerSurface({
      kind: 'record',
      targetId: 'decl-only',
      surfaceRole: 'modal',
      engine,
      runtime: rt,
      declaredActions: declared,
      detail: {
        openKey: 'o1',
        status: 'success',
        record: { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 100 },
        open: () => {},
        close: () => {},
      },
    });
    expect(
      (
        await confirmAction({
          targetId: 'decl-only',
          actionId: 'refuseMe',
          place: 'detail',
        })
      ).code,
    ).toBe('failed');
    expect(
      (
        await confirmAction({
          targetId: 'decl-only',
          actionId: 'dangerOp',
          place: 'row',
          rowKeys: ['o1'],
        })
      ).ok,
    ).toBe(true);
    expect(
      (
        await confirmAction({
          targetId: 'decl-only',
          actionId: 'withForm',
          place: 'row',
          rowKeys: ['o1'],
        })
      ).code,
    ).toBe('unsupported');
    expect(
      (
        await confirmAction({
          targetId: 'decl-only',
          actionId: 'moveIt',
          place: 'row',
          rowKeys: ['o1'],
        })
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        await confirmAction({
          targetId: 'decl-only',
          actionId: 'dangerOp',
          place: 'row',
          rowKeys: ['missing'],
        })
      ).code,
    ).toBe('not_found');

    engine.dispose();
  });
});

describe('React hooks & PendingActionForm edge cases', () => {
  it('covers useRegisterWorkbench, useRegisterDashboard, useRegisterForm, and pending action abort/cancel/validate/error states', async () => {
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
            id: 'dash-r',
            title: 'Dash R',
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
    const recordRuntime = recRt;
    const boardRt = await engine.open('system:dash-r:main');
    if (boardRt.kind !== 'dashboard') throw new Error('expected dashboard');
    const dashboardRuntime = boardRt;

    const registry = createViewToolRegistry();
    let ctrl!: RecordActionsController;
    const actionList: RecordAction[] = [
      {
        id: 'slow',
        label: 'Slow Action',
        form: {
          count: {
            label: 'Count',
            input: 'number',
            check: v => (Number(v) > 0 ? true : 'Must be > 0'),
          },
          flag: { label: 'Flag', input: 'boolean', required: false },
          badOpt: {
            label: 'Bad',
            optionsFor: () => Promise.reject(new Error('opts failed')),
          },
        },
        run: (_row, _input, opts) =>
          new Promise((resolve, reject) => {
            opts.signal.addEventListener('abort', () =>
              reject(new Error('aborted')),
            );
            setTimeout(resolve, 200);
          }),
      },
    ];

    const customForm: FormToolHandle = {
      formId: 'custom-f',
      isOpen: () => true,
      snapshot: () => ({
        formId: 'custom-f',
        sessionId: 's1',
        title: 'Custom',
        mode: 'action',
        risk: 'safe',
        readOnly: false,
        submitting: false,
        dirty: false,
        dirtyFields: [],
        valid: true,
        submitBlockedReason: null,
        fields: [],
        values: {},
        fieldErrors: {},
        formErrors: [],
      }),
      validate: () => Promise.resolve([]),
      prefill: () => ({
        applied: [],
        skipped: [],
        rejected: [],
        valid: true,
        dirtyFields: [],
        fieldErrors: {},
        formErrors: [],
      }),
    };

    function Harness() {
      useRegisterWorkbench({
        kind: 'record',
        targetId: 'hook-wb',
        surfaceRole: 'workbench',
        engine,
        runtime: recordRuntime,
      });
      useRegisterDashboard({
        kind: 'dashboard',
        targetId: 'hook-dash',
        surfaceRole: 'workbench',
        engine,
        runtime: dashboardRuntime,
        editable: true,
      });
      useRegisterForm(customForm);
      const c = useRecordActions({
        actions: actions(actionList),
        table: {
          rows: [{ key: 'o1', data: { id: 'o1', status: 'NEW' } }],
          selection: [],
          selectedRows: [],
          select: () => {},
          refresh: () => {},
        },
      });
      ctrl = c;
      useRegisterPendingActionForm(c);
      return null;
    }

    const { unmount } = render(
      <StrictMode>
        <ToolRegistryContext.Provider value={registry}>
          <Harness />
        </ToolRegistryContext.Provider>
      </StrictMode>,
    );

    expect(registry.resolveSurface('hook-wb').status).toBe('ok');
    expect(registry.resolveSurface('hook-dash').status).toBe('ok');
    expect(registry.resolveForm('custom-f').status).toBe('ok');

    // Open pending action form with erroring optionsFor + validation
    act(() => {
      ctrl.start('slow', 'row', {
        key: 'o1',
        data: { id: 'o1', status: 'NEW' },
      });
    });
    await waitFor(() => {
      expect(registry.resolveForm('action:slow:row').status).toBe('ok');
    });
    const resolved = registry.resolveForm('action:slow:row');
    if (resolved.status !== 'ok') throw new Error('expected pending form');
    const handle = resolved.entry.handle;

    // Wait for optionsFor error to surface in fieldErrors
    await waitFor(() => {
      expect(handle.snapshot().fieldErrors.badOpt).toBeDefined();
    });

    // Validate reports missing/invalid
    act(() => {
      handle.prefill({ values: { count: -1, flag: true, unknownField: 'x' } });
    });
    const val = await handle.validate?.();
    expect(val?.length).toBeGreaterThan(0);

    // Search unknown field returns empty
    expect((await handle.searchOptions?.('missing', ''))?.items).toEqual([]);

    // Pre-aborted submit
    const preAbort = await handle.submit!({
      signal: callCtx({ aborted: true }).signal,
    });
    expect(preAbort.ok).toBe(false);
    if (!preAbort.ok) expect(preAbort.code).toBe('aborted');

    // Mid-flight abort calls controller.stop(): what was sent is unknown
    const ac = new AbortController();
    let p!: ReturnType<NonNullable<typeof handle.submit>>;
    act(() => {
      p = handle.submit!({ signal: ac.signal });
    });
    // Second concurrent submit hits conflict
    const conflictRes = await handle.submit!({
      signal: new AbortController().signal,
    });
    expect(conflictRes.ok).toBe(false);
    if (!conflictRes.ok) expect(conflictRes.code).toBe('conflict');

    act(() => {
      ac.abort();
    });
    const abortedRes = await p;
    expect(abortedRes.ok).toBe(false);
    if (!abortedRes.ok) expect(abortedRes.code).toBe('outcome_unknown');

    unmount();
    expect(registry.getSnapshot().surfaces).toHaveLength(0);
    expect(registry.getSnapshot().forms).toHaveLength(0);
    engine.dispose();
  });
});
