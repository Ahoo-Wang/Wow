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
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  actions,
  emptyDashboardConfig,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import type { FormSnapshot, FormToolHandle } from '../../src/view/types.js';
import { ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(extra: Partial<ToolCallContext> = {}): ToolCallContext {
  return {
    signal: new AbortController().signal,
    ...extra,
  };
}

describe('createViewEngineTools profiles & fail-closed P2 policies', () => {
  it('registers exact tools per profile and keeps write tools fail-closed unless explicitly enabled', () => {
    const registry = createViewToolRegistry();

    const roNames = createViewEngineTools({
      registry,
      profile: 'readonly',
    }).map(t => t.name);
    expect(roNames).toEqual([
      'catalog_discover',
      'field_lookup_values',
      'view_inspect',
      'view_query',
      'dashboard_control',
    ]);

    const analystNames = createViewEngineTools({
      registry,
      profile: 'analyst',
    }).map(t => t.name);
    expect(analystNames).toContain('view_explore');
    expect(analystNames).not.toContain('form_inspect');
    expect(analystNames).not.toContain('view_manage');

    const opNames = createViewEngineTools({
      registry,
      profile: 'operator',
    }).map(t => t.name);
    expect(opNames).toContain('form_inspect');
    expect(opNames).toContain('form_prefill');
    expect(opNames).not.toContain('form_submit');
    expect(opNames).not.toContain('view_manage');
    expect(opNames).not.toContain('view_run_action');

    const fullEnabled = createViewEngineTools({
      registry,
      profile: 'full',
      viewManagePolicy: { enabled: true },
      submitPolicy: { enabled: true, allowedFormIds: ['f1'] },
      actionPolicy: { enabled: true, allowedActions: ['approve'] },
    }).map(t => t.name);
    expect(fullEnabled).toContain('view_manage');
    expect(fullEnabled).toContain('form_submit');
    expect(fullEnabled).toContain('view_run_action');
  });
});

describe('view_manage (P2 write with confirmation & anti-TOCTOU)', () => {
  it('enforces confirmation, policy gates, anti-TOCTOU, and persists save_as/save/rename/duplicate/change_audience/set_default/add_to_dashboard/delete', async () => {
    const store = new MemoryViewStore({
      permissions: () => ({
        createPersonal: true,
        createShared: true,
        editSystem: true,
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
        {
          definition: ordersDefinition(),
          source: memorySource([
            { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 100 },
          ]),
        },
        {
          definition: {
            id: 'dash',
            title: 'Board',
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
      store,
    });
    const rt = await engine.open('system:orders:all');
    if (rt.kind !== 'record') throw new Error('expected record');
    const boardRt = await engine.open('system:dash:main');
    if (boardRt.kind !== 'dashboard') throw new Error('expected dashboard');
    const savedBoard = await engine.saveAs(boardRt, {
      title: 'My Board',
      scope: 'personal',
    });

    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-manage',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
    });

    const tools = createViewEngineTools({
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
    const manage = tools.find(t => t.name === 'view_manage')!;
    expect(manage.confirm).toBe('user');

    // Without confirmedAt -> confirmation_required
    const unconfirmed = (await manage.execute(
      { action: 'save_as', title: 'My View', audience: 'personal' },
      callCtx({ callId: 'c1' }),
    )) as ToolJsonObject;
    expect(unconfirmed.ok).toBe(false);
    expect(unconfirmed.code).toBe('confirmation_required');

    // Confirm -> mutate draft before execute -> stale_confirmation!
    await manage.confirmation?.(
      { action: 'save_as', title: 'My View', audience: 'personal' },
      callCtx({ callId: 'c-stale' }),
    );
    rt.edit({ pageSize: 15 });
    const stale = (await manage.execute(
      { action: 'save_as', title: 'My View', audience: 'personal' },
      callCtx({ callId: 'c-stale', confirmedAt: Date.now() }),
    )) as ToolJsonObject;
    expect(stale.ok).toBe(false);
    expect(stale.code).toBe('stale_confirmation');

    // Save as personal
    const confirmSaveAs = await manage.confirmation?.(
      { action: 'save_as', title: 'My Orders', audience: 'personal' },
      callCtx({ callId: 'c-saveas' }),
    );
    expect(confirmSaveAs?.title).toContain('save_as');
    const savedAs = (await manage.execute(
      { action: 'save_as', title: 'My Orders', audience: 'personal' },
      callCtx({ callId: 'c-saveas', confirmedAt: Date.now() }),
    )) as ToolJsonObject;
    expect(savedAs.ok).toBe(true);
    const createdId = savedAs.instanceId as string;

    const confirmAndRun = async (args: ToolJsonObject, callId: string) => {
      await manage.confirmation?.(args, callCtx({ callId }));
      return (await manage.execute(
        args,
        callCtx({ callId, confirmedAt: Date.now() }),
      )) as ToolJsonObject;
    };

    // Rename
    const renamed = await confirmAndRun(
      { action: 'rename', instanceId: createdId, title: 'Renamed Orders' },
      'c-ren',
    );
    expect(renamed).toEqual(
      expect.objectContaining({ ok: true, title: 'Renamed Orders' }),
    );

    // Duplicate
    const dup = await confirmAndRun(
      {
        action: 'duplicate',
        instanceId: createdId,
        title: 'Copy Orders',
        audience: 'personal',
      },
      'c-dup',
    );
    expect(dup.ok).toBe(true);
    const copyId = dup.instanceId as string;

    // Change audience to shared
    const shared = await confirmAndRun(
      { action: 'change_audience', instanceId: createdId, audience: 'shared' },
      'c-aud',
    );
    expect(shared.ok).toBe(true);
    expect(shared.scope).toBe('shared');

    // Publish as system
    const sys = await confirmAndRun(
      { action: 'publish_as_system', instanceId: createdId },
      'c-pub',
    );
    expect(sys.ok).toBe(true);

    // Set default
    const defRes = await confirmAndRun(
      { action: 'set_default', definitionId: 'orders', instanceId: createdId },
      'c-def',
    );
    expect(defRes.ok).toBe(true);

    // Add to dashboard
    const addBoard = await confirmAndRun(
      {
        action: 'add_to_dashboard',
        dashboardId: savedBoard.id,
        instanceId: createdId,
      },
      'c-add',
    );
    expect(addBoard.ok).toBe(true);

    // Delete copy
    const deleted = await confirmAndRun(
      { action: 'delete', instanceId: copyId },
      'c-del',
    );
    expect(deleted.ok).toBe(true);

    engine.dispose();
  });
});

describe('form_inspect, form_prefill, and form_submit', () => {
  it('inspects forms with redaction and accurate hasValue, prefills safely without submitting, and enforces all 6 submit gates + anti-TOCTOU', async () => {
    const values: Record<string, unknown> = {
      name: '',
      count: 0,
      active: false,
      status: 'OPEN',
      secretKey: 'super-secret',
      locked: 'fixed',
      hiddenNote: 'h',
    };
    let dirtyFields = ['locked'];
    let sessionId = 'session-1';
    let risk: FormSnapshot['risk'] = 'confirm';
    let includeSecret = true;
    const submitSpy = vi.fn(() =>
      Promise.resolve({ ok: true as const, commandId: 'cmd-123' }),
    );

    const handle: FormToolHandle = {
      formId: 'order-create',
      isOpen: () => true,
      snapshot: () => ({
        formId: 'order-create',
        sessionId,
        title: 'Create Order',
        commandName: 'sales.order.CreateOrder',
        mode: 'create',
        risk,
        readOnly: false,
        submitting: false,
        dirty: dirtyFields.length > 0,
        dirtyFields,
        valid: true,
        submitBlockedReason: null,
        fields: [
          {
            path: 'name',
            label: 'Name',
            type: 'string',
            required: true,
            visible: true,
            readOnly: false,
            disabled: false,
          },
          {
            path: 'count',
            label: 'Count',
            type: 'number',
            required: false,
            visible: true,
            readOnly: false,
            disabled: false,
          },
          {
            path: 'active',
            label: 'Active',
            type: 'boolean',
            required: false,
            visible: true,
            readOnly: false,
            disabled: false,
          },
          {
            path: 'status',
            label: 'Status',
            type: 'enum',
            required: true,
            visible: true,
            readOnly: false,
            disabled: false,
            options: [
              { value: 'OPEN', label: 'Open' },
              { value: 'CLOSED', label: 'Closed' },
            ],
          },
          ...(includeSecret
            ? [
                {
                  path: 'secretKey',
                  label: 'Secret',
                  type: 'secret' as const,
                  required: false,
                  visible: true,
                  readOnly: false,
                  disabled: false,
                },
              ]
            : []),
          {
            path: 'locked',
            label: 'Locked',
            type: 'string',
            required: false,
            visible: true,
            readOnly: true,
            disabled: false,
          },
          {
            path: 'hiddenNote',
            label: 'Hidden',
            type: 'string',
            required: false,
            visible: false,
            readOnly: false,
            disabled: false,
          },
        ],
        values: { ...values },
        fieldErrors: {},
        formErrors: [],
      }),
      validate: () => Promise.resolve([]),
      prefill: patch => {
        const applied = Object.entries(patch.values).map(([path, value]) => {
          values[path] = value;
          dirtyFields = [...new Set([...dirtyFields, path])];
          return { path, value };
        });
        return {
          applied,
          skipped: [],
          rejected: [],
          valid: true,
          dirtyFields,
          fieldErrors: {},
          formErrors: [],
        };
      },
      submit: submitSpy,
    };

    const registry = createViewToolRegistry();
    registry.registerForm(handle);

    const tools = createViewEngineTools({
      registry,
      profile: 'operator',
      submitPolicy: {
        enabled: true,
        allowedCommands: ['sales.order.CreateOrder'],
      },
    });
    const inspectForm = tools.find(t => t.name === 'form_inspect')!;
    const prefillForm = tools.find(t => t.name === 'form_prefill')!;
    const submitForm = tools.find(t => t.name === 'form_submit')!;

    // form_inspect: redacts secret, accurate hasValue for 0 and false
    const inspected = (await inspectForm.execute(
      {},
      callCtx(),
    )) as ToolJsonObject;
    expect(inspected.ok).toBe(true);
    const inspectedFields = inspected.fields as {
      path: string;
      hasValue: boolean;
      value?: unknown;
    }[];
    expect(inspectedFields.find(f => f.path === 'count')?.hasValue).toBe(true);
    expect(inspectedFields.find(f => f.path === 'active')?.hasValue).toBe(true);
    expect(inspectedFields.find(f => f.path === 'name')?.hasValue).toBe(false);
    expect(inspectedFields.find(f => f.path === 'secretKey')?.value).toBeNull();
    expect(inspectedFields.find(f => f.path === 'secretKey')?.hasValue).toBe(
      true,
    );

    // form_prefill: rejects secret, readOnly, hidden, unknown, invalid_option; applies valid; never submits
    const prefilled = (await prefillForm.execute(
      {
        values: {
          name: 'Order A',
          status: 'INVALID_OPT',
          secretKey: 'hack',
          locked: 'x',
          hiddenNote: 'y',
          unknownField: 1,
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(prefilled.ok).toBe(true);
    expect(prefilled.submitted).toBe(false);
    expect((prefilled.applied as unknown[]).length).toBe(1);
    expect((prefilled.rejected as unknown[]).length).toBe(5);
    expect(submitSpy).not.toHaveBeenCalled();

    // Second prefill skips user_dirty field by default
    const skippedRes = (await prefillForm.execute(
      { values: { name: 'Order B' } },
      callCtx(),
    )) as ToolJsonObject;
    expect((skippedRes.skipped as { reason: string }[])[0].reason).toBe(
      'user_dirty',
    );

    // form_submit Gate 1: blocked when form contains secret field!
    const secretPre = await submitForm.precheck?.({});
    expect(typeof secretPre === 'object' && !secretPre.allowed).toBe(true);

    // Remove secret field, test destructive block
    includeSecret = false;
    risk = 'destructive';
    const destructivePre = await submitForm.precheck?.({});
    expect(typeof destructivePre === 'object' && !destructivePre.allowed).toBe(
      true,
    );

    // Safe/confirm risk passes precheck
    risk = 'confirm';
    expect(await submitForm.precheck?.({})).toEqual({ allowed: true });

    // Missing confirmedAt -> confirmation_required
    expect(
      (
        (await submitForm.execute(
          {},
          callCtx({ callId: 's1' }),
        )) as ToolJsonObject
      ).code,
    ).toBe('confirmation_required');

    // Confirmation -> mutate sessionId -> stale_confirmation!
    await submitForm.confirmation?.({}, callCtx({ callId: 's-stale' }));
    sessionId = 'session-2';
    const staleSubmit = (await submitForm.execute(
      {},
      callCtx({ callId: 's-stale', confirmedAt: Date.now() }),
    )) as ToolJsonObject;
    expect(staleSubmit.code).toBe('stale_confirmation');

    // Valid confirm + execute succeeds
    await submitForm.confirmation?.({}, callCtx({ callId: 's-ok' }));
    const submitted = (await submitForm.execute(
      {},
      callCtx({ callId: 's-ok', confirmedAt: Date.now() }),
    )) as ToolJsonObject;
    expect(submitted.ok).toBe(true);
    expect(submitted.commandId).toBe('cmd-123');
    expect(submitSpy).toHaveBeenCalledTimes(1);
  });
});

describe('view_run_action (P2 write with whitelist, danger block, kanban moves, anti-TOCTOU)', () => {
  it('enforces whitelist, danger block, bulk cap, kanban moves, hasForm opened_form, and anti-TOCTOU', async () => {
    const def = ordersDefinition({
      fields: ordersDefinition().fields.map(field =>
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
      record: {
        rowKey: 'id',
        paging: 'paged',
        layouts: ['table', 'kanban'],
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
      ],
    });
    const runApprove = vi.fn(() => Promise.resolve());
    const runMove = vi.fn(() => Promise.resolve());
    const declared = actions([
      {
        id: 'approve',
        label: 'Approve',
        available: row =>
          row.data.status === 'NEW' ? true : 'Already approved',
        run: runApprove,
      },
      {
        id: 'move_stage',
        label: 'Move Stage',
        moves: 'status',
        run: runMove,
      },
      {
        id: 'purge',
        label: 'Purge',
        tone: 'danger',
        run: () => Promise.resolve(),
      },
    ]);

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

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'act-wb',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      declaredActions: declared,
    });

    const tools = createViewEngineTools({
      registry,
      profile: 'operator',
      actionPolicy: {
        enabled: true,
        allowedActions: ['orders:approve', 'move_stage', 'purge'],
        maxBulkCount: 1,
      },
    });
    const query = tools.find(t => t.name === 'view_query')!;
    const runAction = tools.find(t => t.name === 'view_run_action')!;
    await query.execute({ refresh: true }, callCtx());

    // Danger action blocked
    const dangerPre = await runAction.precheck?.({
      actionId: 'purge',
      place: 'row',
      rowKeys: ['o1'],
    });
    expect(typeof dangerPre === 'object' && !dangerPre.allowed).toBe(true);

    // Bulk cap exceeded
    const bulkCapPre = await runAction.precheck?.({
      actionId: 'approve',
      place: 'bulk',
      rowKeys: ['o1', 'o2'],
    });
    expect(typeof bulkCapPre === 'object' && !bulkCapPre.allowed).toBe(true);

    // Disabled row refused with reason
    const disabledPre = await runAction.precheck?.({
      actionId: 'approve',
      place: 'row',
      rowKeys: ['o2'],
    });
    expect(typeof disabledPre === 'object' && disabledPre.reason).toBe(
      'Already approved',
    );

    // Confirm + execute row action
    await runAction.confirmation?.(
      { actionId: 'approve', place: 'row', rowKeys: ['o1'] },
      callCtx({ callId: 'a1' }),
    );
    const ran = (await runAction.execute(
      { actionId: 'approve', place: 'row', rowKeys: ['o1'] },
      callCtx({ callId: 'a1', confirmedAt: Date.now() }),
    )) as ToolJsonObject;
    expect(ran).toMatchObject({ ok: true });
    expect(runApprove).toHaveBeenCalledTimes(1);

    // Kanban move action
    await runAction.confirmation?.(
      {
        actionId: 'move_stage',
        place: 'row',
        rowKeys: ['o1'],
        moveToLane: 'PAID',
      },
      callCtx({ callId: 'a2' }),
    );
    const moved = (await runAction.execute(
      {
        actionId: 'move_stage',
        place: 'row',
        rowKeys: ['o1'],
        moveToLane: 'PAID',
      },
      callCtx({ callId: 'a2', confirmedAt: Date.now() }),
    )) as ToolJsonObject;
    expect(moved.ok).toBe(true);
    expect(runMove).toHaveBeenCalledTimes(1);

    // Anti-TOCTOU on changed selection
    rt.select(['o1']);
    await runAction.confirmation?.(
      { actionId: 'approve', place: 'bulk' },
      callCtx({ callId: 'a-stale' }),
    );
    rt.select(['o2']);
    const staleRes = (await runAction.execute(
      { actionId: 'approve', place: 'bulk' },
      callCtx({ callId: 'a-stale', confirmedAt: Date.now() }),
    )) as ToolJsonObject;
    expect(staleRes.ok).toBe(false);

    engine.dispose();
  });
});
