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

import { describe, expect, it } from 'vitest';
import {
  AggregationGroupType,
  FilterOperator,
  SortDirection,
  type ToolCallContext,
  type ToolJsonObject,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  actions,
  emptyDashboardConfig,
  type DataViewDefinition,
} from '../../src/index.js';
import { memorySource } from '../../src/testing/index.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
  type FormToolHandle,
  type WorkbenchActionProvider,
} from '../../src/tools/index.js';
import {
  ConfirmationSnapshotStore,
  snapshotKeyOf,
} from '../../src/tools/snapshots.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(overrides?: {
  aborted?: boolean;
  callId?: string;
  turnId?: string;
  confirmedAt?: number;
}): ToolCallContext {
  const controller = new AbortController();
  if (overrides?.aborted) controller.abort();
  return {
    signal: controller.signal,
    ...(overrides?.callId ? { callId: overrides.callId } : {}),
    ...(overrides?.turnId ? { turnId: overrides.turnId } : {}),
    ...(overrides?.confirmedAt !== undefined
      ? { confirmedAt: overrides.confirmedAt }
      : {}),
  };
}

describe('tools behavioral coverage for inspect, drill, manage, form_submit, and actionPlan', () => {
  it('inspects declared bulk/row actions with refusals, primary, movesField, and hidden filtering', async () => {
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition(),
          source: memorySource([
            { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 100 },
            { id: 'o2', warehouse: 'US', status: 'PAID', amount: 200 },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const rt = await engine.open('system:orders:all');
    if (rt.kind !== 'record') throw new Error('expected record');
    const declared = actions([
      {
        id: 'approve',
        label: 'Approve',
        primary: true,
        on: ['row', 'bulk'],
        available: row =>
          row.data.amount === 100 ? true : 'Already processed',
        run: () => Promise.resolve(),
      },
      {
        id: 'ship',
        label: 'Ship',
        moves: 'status',
        on: ['row', 'bulk'],
        available: () => 'Warehouse closed',
        run: () => Promise.resolve(),
      },
      {
        id: 'secret',
        label: 'Hidden',
        hidden: () => true,
        run: () => Promise.resolve(),
      },
    ]);

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-act',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      declaredActions: declared,
    });
    const tools = createViewEngineTools({ registry, profile: 'readonly' });
    const query = tools.find(t => t.name === 'view_query')!;
    const inspect = tools.find(t => t.name === 'view_inspect')!;

    await query.execute({ targetId: 'rec-act', refresh: true }, callCtx());
    await query.execute(
      {
        targetId: 'rec-act',
        record: { selection: { mode: 'replace', keys: ['o1', 'o2'] } },
      },
      callCtx(),
    );

    const out = (await inspect.execute(
      { targetId: 'rec-act', include: ['actions'] },
      callCtx(),
    )) as ToolJsonObject;
    expect(out.ok).toBe(true);
    const acts = out.actions as {
      bulk: {
        id: string;
        available: boolean;
        disabledReason: string | null;
        bulkSummary?: {
          ableCount: number;
          refusedCount: number;
          topRefusalReasons: { reason: string; count: number }[];
        };
      }[];
      byRow: {
        rowKey: string;
        actions: { id: string; movesField?: string; primary?: boolean }[];
      }[];
    };
    const approveBulk = acts.bulk.find(a => a.id === 'approve')!;
    expect(approveBulk.available).toBe(true);
    expect(approveBulk.bulkSummary?.ableCount).toBe(1);
    expect(approveBulk.bulkSummary?.refusedCount).toBe(1);
    expect(approveBulk.bulkSummary?.topRefusalReasons[0]?.reason).toBe(
      'Already processed',
    );

    const shipBulk = acts.bulk.find(a => a.id === 'ship')!;
    expect(shipBulk.available).toBe(false);
    expect(shipBulk.disabledReason).toBe('Warehouse closed');

    expect(acts.byRow[0]?.actions.some(a => a.id === 'secret')).toBe(false);
    expect(acts.byRow[0]?.actions.find(a => a.id === 'ship')?.movesField).toBe(
      'status',
    );

    engine.dispose();
  });

  it('inspects dashboard filters, fixed scope, static panels, bindings, and panelDetail edge states', async () => {
    const def: DataViewDefinition = ordersDefinition({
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
        {
          name: 'customerId',
          label: 'Customer',
          kind: 'reference',
          remote: 'customers',
        },
      ],
    });
    const boardConfig = {
      ...emptyDashboardConfig(),
      fields: [
        {
          name: 'status',
          label: 'Status',
          kind: 'enum' as const,
          options: [
            { value: 'NEW', label: 'New' },
            { value: 'PAID', label: 'Paid' },
          ],
        },
      ],
      fixed: {
        op: FilterOperator.AND,
        children: [
          { field: 'status', operator: FilterOperator.EQ, value: 'NEW' },
        ],
      },
      tabs: [
        { id: 'tab-1', title: 'First Tab' },
        { id: 'tab-2', title: 'Second Tab' },
      ],
      panels: [
        {
          id: 'p-tab2',
          kind: 'view' as const,
          tab: 'tab-2',
          title: 'Tab2 View',
          instanceId: 'system:orders:all',
          layout: { x: 0, y: 0, w: 12, h: 6 },
          bindings: [],
        },
      ],
      timeGrouping: {
        units: ['day' as const, 'month' as const],
        default: 'day' as const,
      },
    };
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
            id: 'dash-full',
            title: 'Full Board',
            kind: 'dashboard',
            views: [{ id: 'main', title: 'Main', config: boardConfig }],
          },
        },
      ],
      store: new MemoryViewStore(),
    });
    const boardRt = await engine.open('system:dash-full:main');
    if (boardRt.kind !== 'dashboard') throw new Error('expected dashboard');
    boardRt.setBuilding(true);
    const fCust = boardRt.addFilter({ label: 'Customer', type: 'id' })!;
    const pHead = boardRt.addPanel({ kind: 'heading', content: 'Overview' })!;
    const pImg = boardRt.addPanel({
      kind: 'image',
      src: 'https://example.com/logo.png',
      alt: 'Logo',
    })!;
    const pLinks = boardRt.addPanel({
      kind: 'links',
      title: 'Quick Links',
      items: [{ label: 'Docs', href: 'https://example.com' }],
    })!;
    const pOwned = boardRt.addPanel({
      kind: 'view',
      title: 'Owned Orders',
      owned: { definitionId: 'orders', config: analysisConfig() },
    })!;
    boardRt.bindPanel('status', pOwned, 'status');
    boardRt.bindPanel(fCust, pOwned, 'customerId');

    const pTab2 = 'p-tab2';

    for (let i = 0; i < 20 && !boardRt.panelRuntime(pOwned); i += 1) {
      await new Promise(resolve => setTimeout(resolve, 5));
    }

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-full',
      surfaceRole: 'workbench',
      engine,
      runtime: boardRt,
      editable: true,
    });
    const inspect = createViewEngineTools({
      registry,
      profile: 'readonly',
    }).find(t => t.name === 'view_inspect')!;

    const overview = (await inspect.execute(
      { targetId: 'dash-full', include: ['panels'], panelId: pOwned },
      callCtx(),
    )) as ToolJsonObject;
    expect(overview.ok).toBe(true);
    expect((overview.filters as unknown[]).length).toBe(2);
    expect(
      (overview.fixedScopeSummary as unknown[]).length,
    ).toBeGreaterThanOrEqual(1);
    expect(overview.timeGrouping).toEqual({
      units: ['day', 'month'],
      currentUnit: 'day',
      lockedByHost: false,
    });
    const panels = overview.panels as {
      id: string;
      kind: string;
      contentPreview?: string;
      bindings?: unknown[];
    }[];
    expect(panels.find(p => p.id === pHead)?.contentPreview).toBe('Overview');
    expect(panels.find(p => p.id === pImg)?.contentPreview).toBe('Logo');
    expect(panels.find(p => p.id === pLinks)?.contentPreview).toBe('1 links');
    expect(panels.find(p => p.id === pOwned)?.bindings?.length).toBe(2);
    expect((overview.panelDetail as ToolJsonObject).ok).toBe(true);

    // panelDetail on non-view panel -> unsupported, missing panel -> not_found, inactive tab panel -> waiting_inactive_tab
    const nonViewDetail = (await inspect.execute(
      { targetId: 'dash-full', panelId: pHead },
      callCtx(),
    )) as ToolJsonObject;
    expect((nonViewDetail.panelDetail as ToolJsonObject).code).toBe(
      'unsupported',
    );
    const missingDetail = (await inspect.execute(
      { targetId: 'dash-full', panelId: 'nope' },
      callCtx(),
    )) as ToolJsonObject;
    expect((missingDetail.panelDetail as ToolJsonObject).code).toBe(
      'not_found',
    );
    const inactiveDetail = (await inspect.execute(
      { targetId: 'dash-full', panelId: pTab2 },
      callCtx(),
    )) as ToolJsonObject;
    expect((inactiveDetail.panelDetail as ToolJsonObject).code).toBe(
      'waiting_inactive_tab',
    );

    engine.dispose();
  });

  it('inspects analysis with scopeFilter, sort, and draft issues, and covers explore drill error branches', async () => {
    const def = ordersDefinition({
      views: [
        {
          id: 'ana-sorted',
          title: 'Sorted Analysis',
          config: analysisConfig({
            sort: [{ alias: 'orders', direction: SortDirection.DESC }],
          }),
        },
      ],
    });
    const unrelatedDef: DataViewDefinition = {
      id: 'users',
      title: 'Users',
      kind: 'data',
      source: 'users',
      fields: [{ name: 'userId', label: 'User', kind: 'string' }],
      record: { rowKey: 'userId', paging: 'paged', layouts: ['table'] },
      views: [
        {
          id: 'all',
          title: 'All',
          config: recordConfig({ table: { columns: [{ field: 'userId' }] } }),
        },
      ],
    };
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 100 },
          ]),
        },
        { definition: unrelatedDef, source: memorySource([{ userId: 'u1' }]) },
      ],
      store: new MemoryViewStore(),
    });
    const anaRt = await engine.open('system:orders:ana-sorted', {
      scopeFilter: {
        op: FilterOperator.AND,
        children: [
          { field: 'status', operator: FilterOperator.EQ, value: 'NEW' },
        ],
      },
    });
    if (anaRt.kind !== 'analysis') throw new Error('expected analysis');

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-plain',
      surfaceRole: 'workbench',
      engine,
      runtime: anaRt,
    });
    const tools = createViewEngineTools({ registry, profile: 'analyst' });
    const query = tools.find(t => t.name === 'view_query')!;
    const inspect = tools.find(t => t.name === 'view_inspect')!;
    const explore = tools.find(t => t.name === 'view_explore')!;

    await query.execute({ targetId: 'ana-plain', refresh: true }, callCtx());
    const insp = (await inspect.execute(
      { targetId: 'ana-plain', include: ['schema', 'data', 'insights'] },
      callCtx(),
    )) as ToolJsonObject;
    expect(insp.ok).toBe(true);
    const question = insp.question as {
      lockedScopeFilterSummary: string[];
      sort: unknown[];
    };
    expect(question.lockedScopeFilterSummary.length).toBeGreaterThanOrEqual(1);
    expect(question.sort.length).toBe(1);

    // Cross-dataset drill missing targetDefinitionId, unknown target, and unmappable target
    expect(
      (
        (await explore.execute(
          {
            targetId: 'ana-plain',
            action: 'cross_dataset_drill',
            row: { warehouse: 'CN' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await explore.execute(
          {
            targetId: 'ana-plain',
            action: 'cross_dataset_drill',
            row: { warehouse: 'CN' },
            targetDefinitionId: 'unknown',
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('not_found');
    expect(
      (
        (await explore.execute(
          {
            targetId: 'ana-plain',
            action: 'cross_dataset_drill',
            row: { warehouse: 'CN' },
            targetDefinitionId: 'users',
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('unsupported');

    // Missing explore bridge on drill_records, focus_group, split_by + unknown splitField
    expect(
      (
        (await explore.execute(
          {
            targetId: 'ana-plain',
            action: 'drill_records',
            row: { warehouse: 'CN' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('unsupported');
    expect(
      (
        (await explore.execute(
          {
            targetId: 'ana-plain',
            action: 'focus_group',
            row: { warehouse: 'CN' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('unsupported');
    expect(
      (
        (await explore.execute(
          {
            targetId: 'ana-plain',
            action: 'split_by',
            row: { warehouse: 'CN' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    const badSplit = (await explore.execute(
      {
        targetId: 'ana-plain',
        action: 'split_by',
        row: { warehouse: 'CN' },
        splitField: 'nonexistent',
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(badSplit.code).toBe('not_found');
    expect((badSplit.availableSplitFields as string[]).length).toBeGreaterThan(
      0,
    );
    expect(
      (
        (await explore.execute(
          {
            targetId: 'ana-plain',
            action: 'split_by',
            row: { warehouse: 'CN' },
            splitField: 'warehouse',
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('unsupported');

    // Uninvertible bucket row
    expect(
      (
        (await explore.execute(
          { targetId: 'ana-plain', action: 'drill_records', row: {} },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('unsupported');

    // Draft with invalid group triggers issue reporting in view_inspect
    anaRt.edit({
      groups: [
        {
          field: 'nonexistent',
          type: AggregationGroupType.TERMS,
          alias: 'bad',
        },
      ],
    });
    const withIssues = (await inspect.execute(
      { targetId: 'ana-plain' },
      callCtx(),
    )) as ToolJsonObject;
    expect(
      (withIssues.question as { issues: unknown[] }).issues.length,
    ).toBeGreaterThan(0);

    engine.dispose();
  });

  it('covers view_manage error branches, form_submit confirmation/gate paths, and actionPlan rejections', async () => {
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
            { id: 'o2', warehouse: 'US', status: 'PAID', amount: 200 },
          ]),
        },
      ],
      store,
    });
    const rt = await engine.open('system:orders:all');
    if (rt.kind !== 'record') throw new Error('expected record');
    const saved = await engine.saveAs(rt, { title: 'Mine', scope: 'personal' });

    const provider: WorkbenchActionProvider = {
      listGlobalActions: () => [
        {
          id: 'nuke',
          label: 'Nuke',
          place: 'global',
          tone: 'danger',
          available: true,
          disabledReason: null,
          asksFirst: true,
          hasForm: false,
        },
        {
          id: 'locked',
          label: 'Locked',
          place: 'global',
          tone: 'default',
          available: false,
          disabledReason: 'Locked now',
          asksFirst: false,
          hasForm: false,
        },
      ],
    };
    const declared = actions([
      {
        id: 'bulkRefuse',
        label: 'Bulk Refuse',
        on: ['row', 'bulk'],
        available: () => 'Cannot run on NEW',
        run: () => Promise.resolve(),
      },
    ]);

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-cov',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      actionProvider: provider,
      declaredActions: declared,
    });

    const tools = createViewEngineTools({
      registry,
      profile: 'full',
      viewManagePolicy: {
        enabled: true,
        allowPublishSystem: true,
        allowDelete: true,
      },
      submitPolicy: {
        enabled: true,
        allowedFormIds: ['f-sub'],
        allowDestructive: true,
      },
      actionPolicy: {
        enabled: true,
        allowedActions: ['nuke', 'locked', 'bulkRefuse'],
        allowDanger: false,
        maxBulkCount: 2,
      },
    });
    const query = tools.find(t => t.name === 'view_query')!;
    const manage = tools.find(t => t.name === 'view_manage')!;
    const submit = tools.find(t => t.name === 'form_submit')!;
    const runAction = tools.find(t => t.name === 'view_run_action')!;
    await query.execute({ targetId: 'rec-cov', refresh: true }, callCtx());

    // view_manage: publish_as_system, missing args, kind_mismatch on save_owned_view, resolve_conflict with no pending write
    const confirmManage = async (args: ToolJsonObject) => {
      await manage.confirmation?.(args, callCtx());
      return (await manage.execute(
        args,
        callCtx({ confirmedAt: Date.now() }),
      )) as ToolJsonObject;
    };
    const pub = await confirmManage({
      action: 'publish_as_system',
      instanceId: saved.id,
    });
    expect(pub.ok).toBe(true);
    expect(pub.scope).toBe('system');
    expect(
      (
        await confirmManage({
          action: 'save_owned_view',
          panelId: 'p1',
          title: 'T',
        })
      ).code,
    ).toBe('kind_mismatch');
    expect((await confirmManage({ action: 'delete' })).code).toBe('forbidden');
    expect(
      (
        await confirmManage({
          action: 'add_to_dashboard',
          instanceId: saved.id,
        })
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        await confirmManage({
          action: 'resolve_conflict',
          conflictResolution: 'retry',
        })
      ).code,
    ).toBe('not_found');

    // form_submit confirmation when no form open -> danger prompt, then open destructive form with commandName/aggregateId/displayValues
    const closedPrompt = await submit.confirmation!(
      { formId: 'f-sub' },
      callCtx(),
    );
    expect(closedPrompt.tone).toBe('danger');
    expect(
      (
        (await submit.execute(
          { formId: 'f-sub' },
          callCtx({ confirmedAt: Date.now() }),
        )) as ToolJsonObject
      ).code,
    ).toBe('not_found');

    const formHandle: FormToolHandle = {
      formId: 'f-sub',
      isOpen: () => true,
      snapshot: () => ({
        formId: 'f-sub',
        sessionId: 's-1',
        title: 'Delete Order',
        commandName: 'DeleteOrder',
        mode: 'action',
        aggregateId: 'o1',
        risk: 'destructive',
        readOnly: false,
        submitting: false,
        dirty: true,
        dirtyFields: ['reason'],
        valid: true,
        submitBlockedReason: null,
        fields: [
          {
            path: 'reason',
            label: 'Reason',
            type: 'string',
            required: true,
            visible: true,
            readOnly: false,
            disabled: false,
          },
          {
            path: 'token',
            label: 'Token',
            type: 'secret',
            required: false,
            visible: true,
            readOnly: false,
            disabled: false,
            sensitive: true,
          },
        ],
        values: { reason: 'Duplicate', token: 'shh' },
        displayValues: { reason: 'Duplicate Order' },
        fieldErrors: {},
        formErrors: [],
      }),
      validate: () => Promise.resolve([]),
      prefill: () => ({
        applied: [],
        skipped: [],
        rejected: [],
        valid: true,
        dirtyFields: ['reason'],
        fieldErrors: {},
        formErrors: [],
      }),
      submit: () =>
        Promise.resolve({ ok: true, commandId: 'cmd-1', aggregateId: 'o1' }),
    };
    registry.registerForm(formHandle);

    const openPrompt = await submit.confirmation!(
      { formId: 'f-sub', summary: 'Confirm deletion' },
      callCtx({ callId: 'c-sub' }),
    );
    expect(openPrompt.tone).toBe('danger');
    expect(openPrompt.note).toBe('Confirm deletion');
    expect(
      openPrompt.lines.some(
        l => l.label === 'Command' && l.value === 'DeleteOrder',
      ),
    ).toBe(true);
    expect(
      openPrompt.lines.some(l => l.label === 'Target ID' && l.value === 'o1'),
    ).toBe(true);
    expect(
      openPrompt.lines.some(
        l => l.label === 'Reason' && l.value === 'Duplicate Order',
      ),
    ).toBe(true);
    expect(openPrompt.lines.some(l => l.label === 'Token')).toBe(false);

    // Secret-bearing forms are fail-closed by default
    const subBlocked = (await submit.execute(
      { formId: 'f-sub' },
      callCtx({ callId: 'c-sub', confirmedAt: Date.now() }),
    )) as ToolJsonObject;
    expect(subBlocked.code).toBe('forbidden');

    // actionPlan rejections: non-whitelisted, danger blocked, unavailable provider action, missing rowKeys, bulk > maxBulkCount, declared bulk refused
    expect(
      (
        (await runAction.execute(
          { actionId: 'other' },
          callCtx({ confirmedAt: Date.now() }),
        )) as ToolJsonObject
      ).code,
    ).toBe('forbidden');
    expect(
      (
        (await runAction.execute(
          { actionId: 'nuke', place: 'global' },
          callCtx({ confirmedAt: Date.now() }),
        )) as ToolJsonObject
      ).code,
    ).toBe('forbidden');
    expect(
      (
        (await runAction.execute(
          { actionId: 'locked', place: 'global' },
          callCtx({ confirmedAt: Date.now() }),
        )) as ToolJsonObject
      ).code,
    ).toBe('disabled');
    expect(
      (
        (await runAction.execute(
          { actionId: 'bulkRefuse', place: 'row' },
          callCtx({ confirmedAt: Date.now() }),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await runAction.execute(
          {
            actionId: 'bulkRefuse',
            place: 'bulk',
            rowKeys: ['o1', 'o2', 'o3'],
          },
          callCtx({ confirmedAt: Date.now() }),
        )) as ToolJsonObject
      ).code,
    ).toBe('forbidden');
    expect(
      (
        (await runAction.execute(
          { actionId: 'bulkRefuse', place: 'bulk', rowKeys: ['o1'] },
          callCtx({ confirmedAt: Date.now() }),
        )) as ToolJsonObject
      ).code,
    ).toBe('disabled');
    expect(
      (
        (await runAction.execute(
          { actionId: 'bulkRefuse', place: 'bulk', rowKeys: ['o1', 'o2'] },
          callCtx({ confirmedAt: Date.now() }),
        )) as ToolJsonObject
      ).code,
    ).toBe('refused');

    engine.dispose();
  });

  it('prevents cross-turn callId collision via composite snapshot keys and reclaims via LRU/TTL without relying on signal', async () => {
    expect(snapshotKeyOf({})).toBeUndefined();
    expect(snapshotKeyOf({ callId: 'c1' })).toBe('#c1');
    expect(snapshotKeyOf({ turnId: 't1', callId: 'c1' })).toBe('t1#c1');
    expect(snapshotKeyOf({ turnId: 't2', callId: 'c1' })).toBe('t2#c1');
    expect(snapshotKeyOf({ turnId: 't1', callId: 'c1' })).not.toBe(
      snapshotKeyOf({ turnId: 't2', callId: 'c1' }),
    );

    // LRU (maxEntries) and TTL reclaim entries even when no AbortSignal fires
    let clock = 1_000;
    const store = new ConfirmationSnapshotStore<string>({
      maxEntries: 2,
      ttlMs: 100,
      now: () => clock,
    });
    store.set('t1#c1', 'v1');
    store.set('t2#c1', 'v2');
    store.set('t3#c1', 'v3');
    expect(store.size).toBe(2);
    expect(store.take('t1#c1')).toBeUndefined(); // evicted by LRU
    clock += 150;
    expect(store.take('t2#c1')).toBeUndefined(); // expired by TTL
    expect(store.size).toBe(0);

    // End-to-end form_submit: same callId in turn-1 vs turn-2 does not collide!
    const registry = createViewToolRegistry();
    let formTitle = 'Turn 1 Title';
    const values: Record<string, unknown> = { memo: 'turn-1' };
    const handle: FormToolHandle = {
      formId: 'f-turn',
      isOpen: () => true,
      snapshot: () => ({
        formId: 'f-turn',
        sessionId: 's1',
        title: formTitle,
        mode: 'action',
        risk: 'safe',
        readOnly: false,
        submitting: false,
        dirty: true,
        dirtyFields: ['memo'],
        valid: true,
        submitBlockedReason: null,
        fields: [
          {
            path: 'memo',
            label: 'Memo',
            type: 'string',
            required: true,
            visible: true,
            readOnly: false,
            disabled: false,
          },
        ],
        values: { ...values },
        fieldErrors: {},
        formErrors: [],
      }),
      validate: () => Promise.resolve([]),
      prefill: () => ({
        applied: [],
        skipped: [],
        rejected: [],
        valid: true,
        dirtyFields: ['memo'],
        fieldErrors: {},
        formErrors: [],
      }),
      submit: () => Promise.resolve({ ok: true, commandId: 'cmd-turn' }),
    };
    registry.registerForm(handle);

    const submit = createViewEngineTools({
      registry,
      profile: 'operator',
      submitPolicy: { enabled: true, allowedFormIds: ['f-turn'] },
    }).find(t => t.name === 'form_submit')!;

    // Turn 1 confirms with memo='turn-1'
    submit.confirmation!(
      { formId: 'f-turn' },
      callCtx({ turnId: 'turn-1', callId: 'call-1' }),
    );

    // Turn 2 mutates memo='turn-2' and confirms with the SAME callId='call-1'
    formTitle = 'Turn 2 Title';
    values.memo = 'turn-2';
    submit.confirmation!(
      { formId: 'f-turn' },
      callCtx({ turnId: 'turn-2', callId: 'call-1' }),
    );

    // Executing turn-1 now MUST detect stale state (turn-1 snapshot was NOT overwritten by turn-2!)
    const turn1Res = (await submit.execute(
      { formId: 'f-turn' },
      callCtx({ turnId: 'turn-1', callId: 'call-1', confirmedAt: Date.now() }),
    )) as ToolJsonObject;
    expect(turn1Res.code).toBe('stale_confirmation');

    // Executing turn-2 MUST succeed with its own intact snapshot
    const turn2Res = (await submit.execute(
      { formId: 'f-turn' },
      callCtx({ turnId: 'turn-2', callId: 'call-1', confirmedAt: Date.now() }),
    )) as ToolJsonObject;
    expect(turn2Res.ok).toBe(true);
  });
});
