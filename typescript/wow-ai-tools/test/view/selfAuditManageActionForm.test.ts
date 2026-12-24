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
  type DashboardDefinition,
  type DashboardRuntime,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
  type FormSnapshot,
  type FormToolHandle,
  type WorkbenchActionDescriptor,
} from '../../src/view/index.js';
import { buildActionPlan } from '../../src/view/actionPlan.js';
import { waitForRuntimeQueryOutcome } from '../../src/view/wait.js';
import { ordersDefinition } from '../fixtures.js';

function callCtx(overrides?: Partial<ToolCallContext>): ToolCallContext {
  return {
    signal: new AbortController().signal,
    ...overrides,
  };
}

function abortedCtx(): ToolCallContext {
  const ac = new AbortController();
  ac.abort();
  return { signal: ac.signal };
}

function makeFormHandle(overrides?: {
  readonly formId?: string;
  readonly snapshot?: Partial<FormSnapshot>;
}): FormToolHandle {
  const formId = overrides?.formId ?? 'form-audit';
  const snap: FormSnapshot = {
    formId,
    sessionId: 'sess-1',
    title: 'Edit Order',
    commandName: 'orders.EditOrder',
    mode: 'edit',
    risk: 'safe',
    readOnly: false,
    submitting: false,
    dirty: false,
    dirtyFields: [],
    valid: true,
    submitBlockedReason: null,
    fields: [
      {
        path: 'customerName',
        label: 'Customer Name',
        type: 'string',
        required: true,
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
          { value: 'PAID', label: 'Paid' },
        ],
      },
      {
        path: 'apiKey',
        label: 'API Key',
        type: 'secret',
        required: false,
        visible: true,
        readOnly: false,
        disabled: false,
      },
    ],
    values: { customerName: 'Acme', status: 'OPEN' },
    fieldErrors: {},
    formErrors: [],
    ...overrides?.snapshot,
  };
  return {
    formId,
    isOpen: () => true,
    snapshot: () => snap,
    validate: () => Promise.resolve([]),
    prefill: patch => ({
      applied: Object.entries(patch.values).map(([path, value]) => ({
        path,
        value,
      })),
      skipped: [],
      rejected: [],
      valid: true,
      dirtyFields: Object.keys(patch.values),
      fieldErrors: {},
      formErrors: [],
    }),
  };
}

describe('wow-view-engine tools self-audit: manage, action, form, lookup, catalog, inspect', () => {
  it('hardens view_manage audience policy hints, invalid/system audience, and blank titles', async () => {
    const def = ordersDefinition();
    const store = new MemoryViewStore();
    const engine = new ViewEngine({
      resources: [{ definition: def, source: memorySource([]) }],
      store,
    });
    const sysRt = await engine.open('system:orders:all');
    const personalSaved = await engine.saveAs(sysRt, {
      title: 'Personal View',
      scope: 'personal',
    });
    const sharedSaved = await engine.saveAs(sysRt, {
      title: 'Shared View',
      scope: 'shared',
    });
    const personalRt = await engine.open(personalSaved.id);
    const sharedRt = await engine.open(sharedSaved.id);
    if (
      sysRt.kind !== 'record' ||
      personalRt.kind !== 'record' ||
      sharedRt.kind !== 'record'
    ) {
      throw new Error('expected record runtimes');
    }

    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerSurface({
      kind: 'record',
      targetId: 'sys-s',
      surfaceRole: 'workbench',
      engine,
      runtime: sysRt,
    });
    registry.registerSurface({
      kind: 'record',
      targetId: 'personal-s',
      surfaceRole: 'embed',
      engine,
      runtime: personalRt,
    });
    registry.registerSurface({
      kind: 'record',
      targetId: 'shared-s',
      surfaceRole: 'embed',
      engine,
      runtime: sharedRt,
    });

    const clock = 1000;
    const personalOnlyManage = createViewEngineTools({
      registry,
      profile: 'full',
      now: () => clock,
      viewManagePolicy: {
        enabled: true,
        allowSavePersonal: true,
        allowSaveShared: false,
        allowPublishSystem: false,
      },
    }).find(t => t.name === 'view_manage')!;

    // 1. save_as with audience: "shared" when only personal allowed -> hints retry with audience: "personal"
    const sharedDenied = (await personalOnlyManage.execute(
      {
        action: 'save_as',
        targetId: 'sys-s',
        title: 'Team View',
        audience: 'shared',
      },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(sharedDenied.code).toBe('forbidden');
    expect(sharedDenied.allowedAudiences).toEqual(['personal']);
    expect(String(sharedDenied.hint)).toContain('audience: "personal"');

    // 2. save on shared view when allowSaveShared=false -> hints save_as with audience: "personal"
    const saveSharedDenied = (await personalOnlyManage.execute(
      { action: 'save', targetId: 'shared-s' },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(saveSharedDenied.code).toBe('forbidden');
    expect(String(saveSharedDenied.hint)).toContain('save_as');
    expect(String(saveSharedDenied.hint)).toContain('audience: "personal"');

    // 3. save_as / change_audience with audience: "system" or invalid audience
    const sysAudience = (await personalOnlyManage.execute(
      {
        action: 'save_as',
        targetId: 'sys-s',
        title: 'Sys',
        audience: 'system',
      },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(sysAudience.code).toBe('forbidden');
    expect(String(sysAudience.hint)).toContain('audience: "personal"');

    const badAudience = (await personalOnlyManage.execute(
      {
        action: 'change_audience',
        targetId: 'personal-s',
        audience: 'team',
      },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(badAudience.code).toBe('forbidden');
    expect(String(badAudience.hint)).toContain('audience: "personal"');

    // 4. publish_as_system blocked -> hints save_as with personal
    const pubBlocked = (await personalOnlyManage.execute(
      { action: 'publish_as_system', instanceId: personalSaved.id },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(pubBlocked.code).toBe('forbidden');
    expect(String(pubBlocked.hint)).toContain('save_as');
    expect(String(pubBlocked.hint)).toContain('audience: "personal"');

    // 5. Shared-only policy: personal denied -> hints shared; save on system -> hints shared; audience: "system" with allowPublishSystem=true hints publish_as_system
    const sharedOnlyManage = createViewEngineTools({
      registry,
      profile: 'full',
      now: () => clock,
      viewManagePolicy: {
        enabled: true,
        allowSavePersonal: false,
        allowSaveShared: true,
        allowPublishSystem: true,
      },
    }).find(t => t.name === 'view_manage')!;

    const personalDenied = (await sharedOnlyManage.execute(
      {
        action: 'save_as',
        targetId: 'sys-s',
        title: 'P',
        audience: 'personal',
      },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(String(personalDenied.hint)).toContain('audience: "shared"');

    const savePersonalDenied = (await sharedOnlyManage.execute(
      { action: 'save', targetId: 'personal-s' },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(String(savePersonalDenied.hint)).toContain('audience: "shared"');

    const sysViewSave = (await sharedOnlyManage.execute(
      { action: 'save', targetId: 'sys-s' },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(String(sysViewSave.hint)).toContain('audience: "shared"');

    const sysAudienceWithPub = (await sharedOnlyManage.execute(
      { action: 'save_as', targetId: 'sys-s', title: 'S', audience: 'system' },
      callCtx({ confirmedAt: clock }),
    )) as ToolJsonObject;
    expect(String(sysAudienceWithPub.hint)).toContain('publish_as_system');

    // 6. All-disabled policy fallback branches
    const lockedManage = createViewEngineTools({
      registry,
      profile: 'full',
      now: () => clock,
      viewManagePolicy: {
        enabled: true,
        allowSavePersonal: false,
        allowSaveShared: false,
        allowPublishSystem: false,
      },
    }).find(t => t.name === 'view_manage')!;
    expect(
      String(
        (
          (await lockedManage.execute(
            {
              action: 'save_as',
              targetId: 'sys-s',
              title: 'X',
              audience: 'shared',
            },
            callCtx({ confirmedAt: clock }),
          )) as ToolJsonObject
        ).hint,
      ),
    ).toContain('do not retry');
    expect(
      String(
        (
          (await lockedManage.execute(
            { action: 'publish_as_system', instanceId: personalSaved.id },
            callCtx({ confirmedAt: clock }),
          )) as ToolJsonObject
        ).hint,
      ),
    ).toContain('do not retry');
    expect(
      String(
        (
          (await lockedManage.execute(
            {
              action: 'save_as',
              targetId: 'sys-s',
              title: 'X',
              audience: 'system',
            },
            callCtx({ confirmedAt: clock }),
          )) as ToolJsonObject
        ).hint,
      ),
    ).toContain('No view audiences');
    expect(
      String(
        (
          (await lockedManage.execute(
            { action: 'save', targetId: 'sys-s' },
            callCtx({ confirmedAt: clock }),
          )) as ToolJsonObject
        ).hint,
      ),
    ).toContain('save_as');

    // 7. Whitespace-only title on save_as rejected cleanly after confirmation
    await personalOnlyManage.confirmation!(
      { action: 'save_as', targetId: 'sys-s', title: '   ' },
      callCtx({ callId: 'blank-title' }),
    );
    const blankTitleRes = (await personalOnlyManage.execute(
      { action: 'save_as', targetId: 'sys-s', title: '   ' },
      callCtx({ callId: 'blank-title', confirmedAt: clock + 10 }),
    )) as ToolJsonObject;
    expect(blankTitleRes.code).toBe('invalid_arguments');
    expect(String(blankTitleRes.hint)).toContain('non-empty title');
  });

  it('hardens view_run_action (available IDs & titles across declared+provider, alt places, disabledReason)', async () => {
    const def = ordersDefinition();
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource([
            {
              id: 'r1',
              warehouse: 'CN',
              status: 'paid',
              amount: 50,
              createdAt: '2026-09-17T00:00:00Z',
            },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const rt = await engine.open('system:orders:all');
    if (rt.kind !== 'record') throw new Error('expected record');
    await waitForRuntimeQueryOutcome(rt, () => rt.apply(), {
      signal: callCtx().signal,
    });

    const declaredActions = actions([
      {
        id: 'archive',
        label: 'Archive Order',
        on: ['row'],
        available: () => 'Already paid orders cannot be archived.',
        run: () => Promise.resolve(),
      },
    ]);
    const providerDesc = (
      overrides: Partial<WorkbenchActionDescriptor>,
    ): WorkbenchActionDescriptor => ({
      id: 'sync',
      label: 'Sync Now',
      place: 'global',
      tone: 'default',
      available: true,
      disabledReason: null,
      asksFirst: false,
      hasForm: false,
      ...overrides,
    });

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-act',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      declaredActions,
      actionProvider: {
        listGlobalActions: () => [
          providerDesc({
            id: 'exportAll',
            label: 'Export All',
            place: 'global',
          }),
        ],
        listBulkActions: () => [
          providerDesc({ id: 'bulkTag', label: 'bulkTag', place: 'bulk' }),
        ],
        listRowActions: () => [
          providerDesc({
            id: 'refund',
            label: 'Refund Order',
            place: 'row',
            available: false,
            disabledReason: 'Refund window expired.',
          }),
        ],
      },
    });

    const policy = {
      enabled: true,
      allowedActions: ['archive', 'exportAll', 'bulkTag', 'refund', 'ghost'],
    };
    const now = new Date(1000);

    // Unknown action at global lists provider action ID + title
    const missGlobal = buildActionPlan(
      { registry, policy },
      { actionId: 'ghost', place: 'global' },
      now,
    );
    expect(missGlobal.ok).toBe(false);
    if (!missGlobal.ok) {
      // Ids only: a title is the application's text.
      expect(missGlobal.hint).toContain('exportAll');
      expect(missGlobal.hint).not.toContain('Export All');
      expect(missGlobal.details?.availableActions).toEqual(['exportAll']);
    }

    // Unknown action at bulk lists provider action (id === title formatted cleanly without parens)
    const missBulk = buildActionPlan(
      { registry, policy },
      { actionId: 'ghost', place: 'bulk', rowKeys: ['r1'] },
      now,
    );
    expect(missBulk.ok).toBe(false);
    if (!missBulk.ok) {
      expect(missBulk.hint).toContain('bulkTag');
    }

    // Unknown action at row lists BOTH declared and provider actions with titles
    const missRow = buildActionPlan(
      { registry, policy },
      { actionId: 'ghost', place: 'row', rowKeys: ['r1'] },
      now,
    );
    expect(missRow.ok).toBe(false);
    if (!missRow.ok) {
      expect(missRow.hint).toContain('archive');
      expect(missRow.hint).not.toContain('Archive Order');
      expect(missRow.hint).toContain('refund');
    }

    // Disabled declared action surfaces exact disabledReason
    const disabledDecl = buildActionPlan(
      { registry, policy },
      { actionId: 'archive', place: 'row', rowKeys: ['r1'] },
      now,
    );
    expect(disabledDecl.ok).toBe(false);
    if (!disabledDecl.ok) {
      expect(disabledDecl.code).toBe('disabled');
      expect(disabledDecl.message).toBe(
        'Already paid orders cannot be archived.',
      );
      expect(disabledDecl.details?.disabledReason).toBe(
        'Already paid orders cannot be archived.',
      );
      // The application's reason stays in its fields, never in the hint.
      expect(disabledDecl.hint).not.toContain(
        'Already paid orders cannot be archived.',
      );
    }

    // Disabled provider action surfaces exact disabledReason
    const disabledProv = buildActionPlan(
      { registry, policy },
      { actionId: 'refund', place: 'row', rowKeys: ['r1'] },
      now,
    );
    expect(disabledProv.ok).toBe(false);
    if (!disabledProv.ok) {
      expect(disabledProv.code).toBe('disabled');
      expect(disabledProv.details?.disabledReason).toBe(
        'Refund window expired.',
      );
      expect(disabledProv.hint).not.toContain('Refund window expired.');
    }
  });

  it('hardens form_inspect, form_prefill, field_lookup_values, catalog_discover, and view_inspect dashboard panelDetail', async () => {
    const registry = createViewToolRegistry();
    const tools = createViewEngineTools({
      registry,
      profile: 'full',
      catalogProvider: {
        listCatalog: () => Promise.reject(new Error('list down')),
        describeModel: () => Promise.reject(new Error('model down')),
        describeCommand: () => Promise.reject(new Error('cmd down')),
        listRoutes: () => Promise.reject(new Error('routes down')),
      } satisfies WowCatalogProvider,
    });
    const inspectForm = tools.find(t => t.name === 'form_inspect')!;
    const prefillForm = tools.find(t => t.name === 'form_prefill')!;
    const lookup = tools.find(t => t.name === 'field_lookup_values')!;
    const catalog = tools.find(t => t.name === 'catalog_discover')!;
    const viewInspect = tools.find(t => t.name === 'view_inspect')!;

    // 1. form_inspect: abort, empty-state probe, and explicit formId not_found
    expect(
      ((await inspectForm.execute({}, abortedCtx())) as ToolJsonObject).hint,
    ).toBeTruthy();
    const noFormInspect = (await inspectForm.execute(
      {},
      callCtx(),
    )) as ToolJsonObject;
    expect(noFormInspect.ok).toBe(true);
    expect(noFormInspect.hasOpenForm).toBe(false);
    expect(noFormInspect.openForms).toEqual([]);
    expect(String(noFormInspect.hint)).toContain('view_run_action');
    const explicitMissingInspect = (await inspectForm.execute(
      { formId: 'missing-form' },
      callCtx(),
    )) as ToolJsonObject;
    expect(explicitMissingInspect.ok).toBe(false);
    expect(explicitMissingInspect.code).toBe('not_found');
    expect(String(explicitMissingInspect.hint)).toContain('view_run_action');

    // 2. form_prefill: abort, empty values, not_found (empty)
    expect(
      ((await prefillForm.execute({}, abortedCtx())) as ToolJsonObject).hint,
    ).toBeTruthy();
    const emptyVals = (await prefillForm.execute(
      { values: {} },
      callCtx(),
    )) as ToolJsonObject;
    expect(emptyVals.code).toBe('invalid_arguments');
    expect(String(emptyVals.hint)).toContain('form_inspect');

    const noFormPrefill = (await prefillForm.execute(
      { values: { customerName: 'X' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(noFormPrefill.code).toBe('not_found');
    expect(String(noFormPrefill.hint)).toContain('view_run_action');

    // Register open form + test not_found with openForms, closest editable path suggestion, invalid labels filtering, readOnly, submitting
    const unregisterForm = registry.registerForm(makeFormHandle());
    const missingNamedInspect = (await inspectForm.execute(
      { formId: 'wrong-id' },
      callCtx(),
    )) as ToolJsonObject;
    expect(String(missingNamedInspect.hint)).toContain('form-audit');

    const missingNamedPrefill = (await prefillForm.execute(
      { formId: 'wrong-id', values: { customerName: 'B' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(String(missingNamedPrefill.hint)).toContain('form-audit');

    const unknownFieldPrefill = (await prefillForm.execute(
      {
        values: { customerNam: 'Typo', customerName: 'Valid' },
        labels: { customerName: 123 as unknown as string },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(unknownFieldPrefill.ok).toBe(true);
    const rejected = unknownFieldPrefill.rejected as readonly ToolJsonObject[];
    expect(rejected[0].reason).toBe('unknown_path');
    expect(String(rejected[0].message)).toContain('customerName');
    expect(String(rejected[0].message)).not.toContain('apiKey');
    expect(String(unknownFieldPrefill.hint)).toContain('customerName');

    // Form with zero editable fields still rejects unknown_path cleanly
    const unregNoEdit = registry.registerForm(
      makeFormHandle({
        formId: 'locked-fields',
        snapshot: {
          fields: [
            {
              path: 'id',
              label: 'ID',
              type: 'string',
              required: true,
              visible: true,
              readOnly: true,
              disabled: false,
            },
          ],
        },
      }),
    );
    const noEditableUnknown = (await prefillForm.execute(
      { formId: 'locked-fields', values: { ghost: 'x' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(noEditableUnknown.ok).toBe(true);
    expect(String(noEditableUnknown.hint)).toContain('form_inspect');
    unregNoEdit();

    const unregReadOnly = registry.registerForm(
      makeFormHandle({ formId: 'ro-form', snapshot: { readOnly: true } }),
    );
    expect(
      String(
        (
          (await prefillForm.execute(
            { formId: 'ro-form', values: { customerName: 'X' } },
            callCtx(),
          )) as ToolJsonObject
        ).hint,
      ),
    ).toContain('Read-only');
    unregReadOnly();

    const unregSub = registry.registerForm(
      makeFormHandle({ formId: 'sub-form', snapshot: { submitting: true } }),
    );
    expect(
      String(
        (
          (await prefillForm.execute(
            { formId: 'sub-form', values: { customerName: 'X' } },
            callCtx(),
          )) as ToolJsonObject
        ).hint,
      ),
    ).toContain('in-flight');
    unregSub();

    // 3. field_lookup_values: invalid source, invalid mode, ranked form field not_found
    const badSource = (await lookup.execute(
      { field: 'status', source: 'bogus_source' },
      callCtx(),
    )) as ToolJsonObject;
    expect(badSource.code).toBe('invalid_arguments');
    expect(String(badSource.hint)).toContain('dashboard_filter');

    const badMode = (await lookup.execute(
      { field: 'status', mode: 'bogus_mode' },
      callCtx(),
    )) as ToolJsonObject;
    expect(badMode.code).toBe('invalid_arguments');
    expect(String(badMode.hint)).toContain('resolve_ids');

    const formFieldMiss = (await lookup.execute(
      { field: 'customerNam', source: 'form' },
      callCtx(),
    )) as ToolJsonObject;
    expect(formFieldMiss.code).toBe('not_found');
    expect(String(formFieldMiss.hint)).toContain('customerName');
    unregisterForm();

    // 4. catalog_discover: aborted, invalid scope, invalid model.kind, all 4 catch blocks return hints
    expect(
      (
        (await catalog.execute(
          { action: 'list' },
          abortedCtx(),
        )) as ToolJsonObject
      ).hint,
    ).toBeTruthy();

    const badScope = (await catalog.execute(
      { action: 'list', scope: 'invalid_scope' },
      callCtx(),
    )) as ToolJsonObject;
    expect(badScope.code).toBe('invalid_arguments');
    expect(String(badScope.hint)).toContain('definitions');

    const badModelKind = (await catalog.execute(
      {
        action: 'model_descriptor',
        model: { kind: 'bogus', context: 'c', name: 'n' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(badModelKind.code).toBe('invalid_arguments');
    expect(String(badModelKind.hint)).toContain('"snapshot"');

    const catalogCalls: readonly ToolJsonObject[] = [
      { action: 'list' },
      {
        action: 'model_descriptor',
        model: { kind: 'snapshot', context: 'c', name: 'n' },
      },
      { action: 'command_schema', command: 'c.Cmd' },
      { action: 'routes' },
    ];
    for (const args of catalogCalls) {
      const failed = (await catalog.execute(args, callCtx())) as ToolJsonObject;
      expect(failed.code).toBe('failed');
      expect(typeof failed.hint).toBe('string');
      expect(Array.isArray(failed.hints)).toBe(true);
    }

    // 5. view_inspect dashboard panelDetail errors carry hints on both empty and populated dashboards
    const emptyBoardDef: DashboardDefinition = {
      id: 'empty-board',
      kind: 'dashboard',
      title: 'Empty Board',
      views: [{ id: 'main', title: 'Main', config: emptyDashboardConfig() }],
    };
    const staticOnlyBoardDef: DashboardDefinition = {
      id: 'static-board',
      kind: 'dashboard',
      title: 'Static Board',
      views: [
        {
          id: 'main',
          title: 'Main',
          config: {
            ...emptyDashboardConfig(),
            panels: [
              {
                id: 'md-1',
                kind: 'markdown',
                title: 'Doc',
                tab: 'overview',
                layout: { x: 0, y: 0, w: 12, h: 4 },
                content: 'Text',
              },
            ],
          },
        },
      ],
    };
    const boardEngine = new ViewEngine({
      resources: [
        { definition: emptyBoardDef },
        { definition: staticOnlyBoardDef },
      ],
      store: new MemoryViewStore(),
    });
    const emptyDashRt = (await boardEngine.open(
      'system:empty-board:main',
    )) as DashboardRuntime;
    const staticDashRt = (await boardEngine.open(
      'system:static-board:main',
    )) as DashboardRuntime;
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'empty-dash',
      surfaceRole: 'workbench',
      engine: boardEngine,
      runtime: emptyDashRt,
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'static-dash',
      surfaceRole: 'embed',
      engine: boardEngine,
      runtime: staticDashRt,
    });

    const emptyMissing = (await viewInspect.execute(
      { targetId: 'empty-dash', panelId: 'nope' },
      callCtx(),
    )) as ToolJsonObject;
    expect(String((emptyMissing.panelDetail as ToolJsonObject).hint)).toContain(
      'no panels',
    );

    const staticUnsupported = (await viewInspect.execute(
      { targetId: 'static-dash', panelId: 'md-1' },
      callCtx(),
    )) as ToolJsonObject;
    expect(
      String((staticUnsupported.panelDetail as ToolJsonObject).hint),
    ).toContain('panels[]');
  });
});
