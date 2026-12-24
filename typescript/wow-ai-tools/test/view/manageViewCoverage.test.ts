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
  ViewStoreError,
  emptyDashboardConfig,
  type DashboardViewConfig,
  type ViewPermissions,
} from '@ahoo-wang/wow-view-engine';
import type { ViewStore } from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { createViewToolRegistry } from '../../src/view/index.js';
import { createViewManageTool } from '../../src/view/manageView.js';
import { executeManageAction } from '../../src/view/manageViewExec.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(extra: Partial<ToolCallContext> = {}): ToolCallContext {
  return {
    signal: new AbortController().signal,
    ...extra,
  };
}

function fullPermissions(
  overrides: Partial<ViewPermissions> = {},
): () => ViewPermissions {
  return () => ({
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
    ...overrides,
  });
}

function ownedAnalysisConfig() {
  return analysisConfig();
}

function createFixtureEngine(options?: {
  permissions?: () => ViewPermissions;
  store?: ViewStore;
  boardConfig?: DashboardViewConfig;
}) {
  const store =
    options?.store ??
    new MemoryViewStore({
      permissions: options?.permissions ?? fullPermissions(),
    });
  const boardConfig = options?.boardConfig ?? emptyDashboardConfig();
  return new ViewEngine({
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
          views: [{ id: 'main', title: 'Main Board', config: boardConfig }],
        },
      },
    ],
    store,
  });
}

describe('view_manage policy, confirmation, and anti-TOCTOU coverage', () => {
  it('blocks when no ViewEngine is registered and handles non-string actions and system view deletes', async () => {
    const emptyRegistry = createViewToolRegistry();
    const manageNoEngine = createViewManageTool({
      registry: emptyRegistry,
      policy: {
        enabled: true,
        allowSavePersonal: true,
        allowSaveShared: true,
        allowPublishSystem: true,
        allowDelete: true,
      },
    });

    // No engine registered -> precheck refuses
    expect(
      await manageNoEngine.precheck?.({ action: 'save' }, callCtx()),
    ).toEqual({
      allowed: false,
      reason: 'No ViewEngine is registered.',
    });

    // A confirmation that cannot resolve what the call does says why
    const promptNoSurface = await manageNoEngine.confirmation?.(
      { action: 123 as unknown as string },
      callCtx(),
    );
    expect(promptNoSurface?.title).toBe('View action unavailable');
    expect(promptNoSurface?.lines).toEqual([
      { value: 'No ViewEngine is registered.' },
    ]);

    const engine = createFixtureEngine();
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const manage = createViewManageTool({
      registry,
      policy: {
        enabled: true,
        allowSavePersonal: true,
        allowSaveShared: true,
        allowPublishSystem: true,
        allowDelete: true,
      },
    });

    // Non-string action -> unsupported
    expect(
      await manage.precheck?.({ action: null as unknown as string }, callCtx()),
    ).toEqual({
      allowed: false,
      reason: 'Unsupported view_manage action "".',
    });

    // Delete code-declared system view -> blocked
    expect(
      await manage.precheck?.(
        { action: 'delete', instanceId: 'system:orders:all' },
        callCtx(),
      ),
    ).toEqual({
      allowed: false,
      reason: 'Code-declared system views cannot be deleted.',
    });

    // Save without active surface -> blocked
    expect(await manage.precheck?.({ action: 'save' }, callCtx())).toEqual({
      allowed: false,
      reason: 'save requires an active view surface.',
    });

    // duplicate without active surface or definitionId -> perms is undefined, allowed by policy
    expect(
      await manage.precheck?.(
        { action: 'duplicate', instanceId: 'v-1', audience: 'personal' },
        callCtx(),
      ),
    ).toEqual({ allowed: true });

    // add_to_dashboard reads the board and the view: ids that name no saved view are not shown as if they did
    const boardPrompt = await manage.confirmation?.(
      {
        action: 'add_to_dashboard',
        instanceId: 'view-42',
        dashboardId: 'board-99',
      },
      callCtx(),
    );
    expect(boardPrompt?.title).toBe('View action unavailable');
    expect(boardPrompt?.lines[0]?.value).toContain('"board-99"');

    // Empty dashboardId or removed boardId alias: the prompt says what is missing
    const emptyBoardPrompt = await manage.confirmation?.(
      {
        action: 'add_to_dashboard',
        dashboardId: '',
      },
      callCtx(),
    );
    expect(emptyBoardPrompt?.lines).toEqual([
      { value: 'add_to_dashboard requires dashboardId and instanceId.' },
    ]);
    const aliasBoardPrompt = await manage.confirmation?.(
      {
        action: 'add_to_dashboard',
        instanceId: 'view-42',
        boardId: 'board-99',
      },
      callCtx(),
    );
    expect(aliasBoardPrompt?.lines).toEqual([
      { value: 'add_to_dashboard requires dashboardId and instanceId.' },
    ]);
  });

  it('enforces scope policies and create permissions across save, change_audience, and save_as', async () => {
    const engine = createFixtureEngine();
    const rt = await engine.open('system:orders:all');
    if (rt.kind !== 'record') throw new Error('expected record');
    const personalSaved = await engine.saveAs(rt, {
      title: 'Personal View',
      scope: 'personal',
    });
    const sharedSaved = await engine.saveAs(rt, {
      title: 'Shared View',
      scope: 'shared',
    });
    const systemSaved = await engine.publishAsSystem(sharedSaved.id);

    const personalRt = await engine.open(personalSaved.id);
    const sharedRt = await engine.open(sharedSaved.id);
    const systemRt = await engine.open(systemSaved.id);
    if (
      personalRt.kind !== 'record' ||
      sharedRt.kind !== 'record' ||
      systemRt.kind !== 'record'
    ) {
      throw new Error('expected record runtimes');
    }

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'personal-s',
      surfaceRole: 'workbench',
      engine,
      runtime: personalRt,
    });
    registry.registerSurface({
      kind: 'record',
      targetId: 'shared-s',
      surfaceRole: 'workbench',
      engine,
      runtime: sharedRt,
    });
    registry.registerSurface({
      kind: 'record',
      targetId: 'system-s',
      surfaceRole: 'workbench',
      engine,
      runtime: systemRt,
    });

    const restricted = createViewManageTool({
      registry,
      policy: {
        enabled: true,
        allowSavePersonal: false,
        allowSaveShared: false,
        allowPublishSystem: false,
      },
    });

    // change_audience -> personal blocked when allowSavePersonal=false
    expect(
      await restricted.precheck?.(
        {
          action: 'change_audience',
          targetId: 'shared-s',
          audience: 'personal',
        },
        callCtx(),
      ),
    ).toEqual({
      allowed: false,
      reason:
        'Personal view updates are disabled by viewManagePolicy.allowSavePersonal.',
    });

    // save on stored system view blocked when allowPublishSystem=false
    expect(
      await restricted.precheck?.(
        { action: 'save', targetId: 'system-s' },
        callCtx(),
      ),
    ).toEqual({
      allowed: false,
      reason: 'Saving stored system views is disabled by policy.',
    });

    // save on shared view blocked when allowSaveShared=false
    expect(
      await restricted.precheck?.(
        { action: 'save', targetId: 'shared-s' },
        callCtx(),
      ),
    ).toEqual({
      allowed: false,
      reason:
        'Saving shared views is disabled by viewManagePolicy.allowSaveShared.',
    });

    // save on personal view blocked when allowSavePersonal=false
    expect(
      await restricted.precheck?.(
        { action: 'save', targetId: 'personal-s' },
        callCtx(),
      ),
    ).toEqual({
      allowed: false,
      reason:
        'Saving personal views is disabled by viewManagePolicy.allowSavePersonal.',
    });

    // Unsaved draft permission checks (personal & shared create permissions)
    const noCreateEngine = createFixtureEngine({
      permissions: fullPermissions({
        createPersonal: false,
        createShared: false,
      }),
    });
    const unsavedPersonal = noCreateEngine.create('orders', {
      title: 'Unsaved Personal',
      audience: 'personal',
      config: recordConfig(),
    });
    const unsavedShared = noCreateEngine.create('orders', {
      title: 'Unsaved Shared',
      audience: 'shared',
      config: recordConfig(),
    });

    const permRegistry = createViewToolRegistry();
    permRegistry.registerSurface({
      kind: 'record',
      targetId: 'new-personal',
      surfaceRole: 'workbench',
      engine: noCreateEngine,
      runtime: unsavedPersonal,
    });
    permRegistry.registerSurface({
      kind: 'record',
      targetId: 'new-shared',
      surfaceRole: 'workbench',
      engine: noCreateEngine,
      runtime: unsavedShared,
    });

    const permissivePolicy = createViewManageTool({
      registry: permRegistry,
      policy: {
        enabled: true,
        allowSavePersonal: true,
        allowSaveShared: true,
        allowPublishSystem: true,
      },
    });

    // save on unsaved personal view without createPersonal permission
    expect(
      await permissivePolicy.precheck?.(
        { action: 'save', targetId: 'new-personal' },
        callCtx(),
      ),
    ).toEqual({
      allowed: false,
      reason: 'Current user lacks permission to create personal views.',
    });

    // save on unsaved shared view without createShared permission
    expect(
      await permissivePolicy.precheck?.(
        { action: 'save', targetId: 'new-shared' },
        callCtx(),
      ),
    ).toEqual({
      allowed: false,
      reason: 'Current user lacks permission to create shared views.',
    });

    // save_as shared without createShared permission
    expect(
      await permissivePolicy.precheck?.(
        {
          action: 'save_as',
          targetId: 'new-personal',
          audience: 'shared',
          title: 'X',
        },
        callCtx(),
      ),
    ).toEqual({
      allowed: false,
      reason: 'Current user lacks permission to create shared views.',
    });

    // Unsaved personal view WITH createPersonal=true is allowed
    const canCreateEngine = createFixtureEngine();
    const unsavedAllowed = canCreateEngine.create('orders', {
      title: 'Unsaved Allowed',
      audience: 'personal',
      config: recordConfig(),
    });
    const allowedRegistry = createViewToolRegistry();
    allowedRegistry.registerSurface({
      kind: 'record',
      targetId: 'new-ok',
      surfaceRole: 'workbench',
      engine: canCreateEngine,
      runtime: unsavedAllowed,
    });
    const allowedManage = createViewManageTool({
      registry: allowedRegistry,
      policy: { enabled: true, allowSavePersonal: true },
    });
    expect(
      await allowedManage.precheck?.(
        { action: 'save', targetId: 'new-ok' },
        callCtx(),
      ),
    ).toEqual({ allowed: true });
  });

  it('handles fallback snapshot keys without callId, engine disappearing mid-execute, and Error / non-Error catches', async () => {
    const engine = createFixtureEngine();
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const now = () => 1_700_000_000_000;
    const manage = createViewManageTool({
      registry,
      policy: {
        enabled: true,
        allowSavePersonal: true,
        allowSaveShared: true,
      },
      now,
    });
    const source = await engine.open('system:orders:all');
    const v1 = await engine.saveAs(source, { title: 'V1', scope: 'personal' });

    // 1. No active surface, no callId -> key bound to the effect, executes set_default with null instanceId
    await manage.confirmation?.(
      { action: 'set_default', definitionId: 'orders' },
      callCtx(),
    );
    const cleared = (await manage.execute(
      { action: 'set_default', definitionId: 'orders' },
      callCtx({ confirmedAt: now() }),
    )) as ToolJsonObject;
    expect(cleared).toEqual({
      ok: true,
      action: 'set_default',
      definitionId: 'orders',
      defaultInstanceId: null,
    });

    // 2. Key bound to the effect when no active surface and no callId, and engine throws Error
    vi.spyOn(engine, 'rename').mockRejectedValueOnce(
      new Error('rename failed in store'),
    );
    await manage.confirmation?.(
      { action: 'rename', instanceId: v1.id, title: 'New Name' },
      callCtx(),
    );
    const errRes = (await manage.execute(
      { action: 'rename', instanceId: v1.id, title: 'New Name' },
      callCtx({ confirmedAt: now() }),
    )) as ToolJsonObject;
    expect(errRes).toMatchObject({
      ok: false,
      code: 'failed',
      message: 'rename failed in store',
      hint: expect.any(String),
    });

    // 3. Engine throws non-Error value -> String(error)
    vi.spyOn(engine, 'rename').mockRejectedValueOnce('raw-failure');
    await manage.confirmation?.(
      { action: 'rename', instanceId: v1.id, title: 'New Name 2' },
      callCtx({ callId: 'c-non-err' }),
    );
    const nonErrRes = (await manage.execute(
      { action: 'rename', instanceId: v1.id, title: 'New Name 2' },
      callCtx({ callId: 'c-non-err', confirmedAt: now() }),
    )) as ToolJsonObject;
    expect(nonErrRes).toMatchObject({
      ok: false,
      code: 'failed',
      message: 'raw-failure',
      hint: expect.any(String),
    });

    // 4. Engine disappears between precheck/captureState and execution lookup -> not_found
    await manage.confirmation?.(
      { action: 'set_default', definitionId: 'orders' },
      callCtx({ callId: 'c-vanish' }),
    );
    let hostCalls = 0;
    const hostSpy = vi
      .spyOn(registry, 'getHostContext')
      .mockImplementation(() => {
        hostCalls += 1;
        // Call 1 is the policy check; call 2 resolves what the call does
        return hostCalls <= 1 ? { engine } : {};
      });
    const vanished = (await manage.execute(
      { action: 'set_default', definitionId: 'orders' },
      callCtx({ callId: 'c-vanish', confirmedAt: now() }),
    )) as ToolJsonObject;
    hostSpy.mockRestore();
    expect(vanished).toMatchObject({
      ok: false,
      code: 'not_found',
      message: 'No ViewEngine is registered.',
      hint: expect.any(String),
    });
  });
});

describe('executeManageAction branch coverage (manageViewExec)', () => {
  it('covers dashboard panel copy, save_owned_view, add_to_dashboard dashboardId validation, default copy title, and surface fallbacks', async () => {
    const dashEngine = createFixtureEngine();
    const dashRec = await dashEngine.open('system:orders:all');
    if (dashRec.kind !== 'record') throw new Error('expected record');
    const savedOnDashEngine = await dashEngine.saveAs(dashRec, {
      title: 'Orders Base',
      scope: 'personal',
    });

    const baseDash = emptyDashboardConfig();
    const boardConfig: DashboardViewConfig = {
      ...baseDash,
      panels: [
        {
          id: 'p-ref',
          kind: 'view',
          instanceId: savedOnDashEngine.id,
          bindings: [],
          layout: { x: 0, y: 0, w: 12, h: 6 },
        },
        {
          id: 'p-owned',
          kind: 'view',
          owned: {
            definitionId: 'orders',
            config: ownedAnalysisConfig(),
          },
          bindings: [],
          layout: { x: 12, y: 0, w: 12, h: 6 },
        },
        {
          id: 'p-owned-2',
          kind: 'view',
          owned: {
            definitionId: 'orders',
            config: ownedAnalysisConfig(),
          },
          bindings: [],
          layout: { x: 0, y: 6, w: 12, h: 6 },
        },
      ],
    };
    const dashRt = dashEngine.create('dash', {
      title: 'Ops Board',
      audience: 'personal',
      config: boardConfig,
    });
    const savedDash = await dashEngine.saveAs(dashRt, {
      title: 'Ops Board',
      scope: 'personal',
    });
    // Wait deterministically via subscribe until the child panel finishes loading its saved view
    if (
      dashRt.panelRuntime('p-ref')?.getSnapshot().saved?.id !==
      savedOnDashEngine.id
    ) {
      await new Promise<void>(resolve => {
        const unsub = dashRt.subscribe(() => {
          if (
            dashRt.panelRuntime('p-ref')?.getSnapshot().saved?.id ===
            savedOnDashEngine.id
          ) {
            unsub();
            resolve();
          }
        });
      });
    }
    const savedRecRt = await dashEngine.open(savedOnDashEngine.id);
    if (savedRecRt.kind !== 'record') throw new Error('expected record');

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash-surface',
      surfaceRole: 'workbench',
      engine: dashEngine,
      runtime: dashRt,
    });
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-surface',
      surfaceRole: 'workbench',
      engine: dashEngine,
      runtime: savedRecRt,
    });

    const dashSurface = registry.resolveSurface('dash-surface');
    const recSurface = registry.resolveSurface('rec-surface');
    if (dashSurface.status !== 'ok' || recSurface.status !== 'ok') {
      throw new Error('expected registered surfaces');
    }
    const signal = new AbortController().signal;

    // 1. duplicate on dashboard panel -> copyPanelView (shared scope)
    const copiedPanel = await executeManageAction(
      'duplicate',
      { panelId: 'p-ref', title: 'Shared Panel Copy', audience: 'shared' },
      dashSurface.entry,
      dashEngine,
      signal,
    );
    expect(copiedPanel).toEqual(
      expect.objectContaining({
        ok: true,
        action: 'duplicate',
        title: 'Shared Panel Copy',
        scope: 'shared',
      }),
    );

    // 2. duplicate by instanceId with omitted title -> default `${title} (Copy)`
    const dupDefaultTitle = await executeManageAction(
      'duplicate',
      { instanceId: savedOnDashEngine.id },
      undefined,
      dashEngine,
      signal,
    );
    expect(dupDefaultTitle).toEqual(
      expect.objectContaining({
        ok: true,
        action: 'duplicate',
        title: 'Orders Base (Copy)',
        scope: 'personal',
      }),
    );

    // 3. save_owned_view validation & success (personal and shared)
    expect(
      await executeManageAction(
        'save_owned_view',
        { title: 'Missing Panel' },
        dashSurface.entry,
        dashEngine,
        signal,
      ),
    ).toEqual(
      expect.objectContaining({ ok: false, code: 'invalid_arguments' }),
    );
    expect(
      await executeManageAction(
        'save_owned_view',
        { panelId: 'p-owned' },
        dashSurface.entry,
        dashEngine,
        signal,
      ),
    ).toEqual(
      expect.objectContaining({ ok: false, code: 'invalid_arguments' }),
    );

    const savedOwned = await executeManageAction(
      'save_owned_view',
      { panelId: 'p-owned', title: 'Promoted Analysis', audience: 'shared' },
      dashSurface.entry,
      dashEngine,
      signal,
    );
    expect(savedOwned).toEqual(
      expect.objectContaining({
        ok: true,
        action: 'save_owned_view',
        panelId: 'p-owned',
        title: 'Promoted Analysis',
        scope: 'shared',
      }),
    );

    // Promote a second owned panel as personal
    const savedOwnedPersonal = await executeManageAction(
      'save_owned_view',
      { panelId: 'p-owned-2', title: 'Personal Analysis' },
      dashSurface.entry,
      dashEngine,
      signal,
    );
    expect(savedOwnedPersonal).toEqual(
      expect.objectContaining({
        ok: true,
        action: 'save_owned_view',
        panelId: 'p-owned-2',
        scope: 'personal',
      }),
    );

    // 4. save_as with shared audience
    const savedShared = await executeManageAction(
      'save_as',
      { title: 'Team Orders', audience: 'shared' },
      recSurface.entry,
      dashEngine,
      signal,
    );
    expect(savedShared).toEqual(
      expect.objectContaining({
        ok: true,
        action: 'save_as',
        scope: 'shared',
      }),
    );

    // 5. add_to_dashboard using dashboardId (empty dashboardId and removed boardId alias are rejected)
    const addedByDashboardId = await executeManageAction(
      'add_to_dashboard',
      { dashboardId: savedDash.id, instanceId: savedOnDashEngine.id },
      undefined,
      dashEngine,
      signal,
    );
    expect(addedByDashboardId).toEqual({
      ok: true,
      action: 'add_to_dashboard',
      dashboardId: savedDash.id,
      instanceId: savedOnDashEngine.id,
    });
    expect(
      await executeManageAction(
        'add_to_dashboard',
        { dashboardId: '', instanceId: savedOnDashEngine.id },
        undefined,
        dashEngine,
        signal,
      ),
    ).toEqual(
      expect.objectContaining({ ok: false, code: 'invalid_arguments' }),
    );
    expect(
      await executeManageAction(
        'add_to_dashboard',
        { boardId: savedDash.id, instanceId: savedOnDashEngine.id },
        undefined,
        dashEngine,
        signal,
      ),
    ).toEqual(
      expect.objectContaining({ ok: false, code: 'invalid_arguments' }),
    );

    // 6. Surface fallbacks for change_audience (personal), publish_as_system, and set_default
    const changedToPersonal = await executeManageAction(
      'change_audience',
      { audience: 'personal' },
      recSurface.entry,
      dashEngine,
      signal,
    );
    expect(changedToPersonal).toEqual(
      expect.objectContaining({
        ok: true,
        action: 'change_audience',
        instanceId: savedOnDashEngine.id,
        scope: 'personal',
      }),
    );

    const publishedFromSurface = await executeManageAction(
      'publish_as_system',
      {},
      recSurface.entry,
      dashEngine,
      signal,
    );
    expect(publishedFromSurface).toEqual(
      expect.objectContaining({
        ok: true,
        action: 'publish_as_system',
        scope: 'system',
      }),
    );

    const setDefaultFromSurface = await executeManageAction(
      'set_default',
      {},
      recSurface.entry,
      dashEngine,
      signal,
    );
    expect(setDefaultFromSurface).toEqual({
      ok: true,
      action: 'set_default',
      definitionId: 'orders',
      defaultInstanceId: null,
    });

    // 7. Guard errors for missing entry / missing arguments / unsupported action
    expect(
      await executeManageAction('save', {}, undefined, dashEngine, signal),
    ).toEqual(expect.objectContaining({ ok: false, code: 'not_found' }));
    expect(
      await executeManageAction(
        'save_as',
        { title: 'X' },
        undefined,
        dashEngine,
        signal,
      ),
    ).toEqual(expect.objectContaining({ ok: false, code: 'not_found' }));
    expect(
      await executeManageAction(
        'save_as',
        { title: 123 as unknown as string },
        recSurface.entry,
        dashEngine,
        signal,
      ),
    ).toEqual(
      expect.objectContaining({
        ok: false,
        code: 'invalid_arguments',
        hint: expect.any(String),
      }),
    );
    expect(
      await executeManageAction(
        'rename',
        { instanceId: savedOnDashEngine.id },
        undefined,
        dashEngine,
        signal,
      ),
    ).toEqual(
      expect.objectContaining({ ok: false, code: 'invalid_arguments' }),
    );
    expect(
      await executeManageAction(
        'change_audience',
        { audience: 'shared' },
        undefined,
        dashEngine,
        signal,
      ),
    ).toEqual(
      expect.objectContaining({ ok: false, code: 'invalid_arguments' }),
    );
    expect(
      await executeManageAction(
        'publish_as_system',
        {},
        undefined,
        dashEngine,
        signal,
      ),
    ).toEqual(
      expect.objectContaining({ ok: false, code: 'invalid_arguments' }),
    );
    expect(
      await executeManageAction(
        'set_default',
        {},
        undefined,
        dashEngine,
        signal,
      ),
    ).toEqual(
      expect.objectContaining({ ok: false, code: 'invalid_arguments' }),
    );
    expect(
      await executeManageAction('delete', {}, undefined, dashEngine, signal),
    ).toEqual(
      expect.objectContaining({ ok: false, code: 'invalid_arguments' }),
    );
    expect(
      await executeManageAction(
        'bogus_action',
        {},
        undefined,
        dashEngine,
        signal,
      ),
    ).toEqual(
      expect.objectContaining({ ok: false, code: 'invalid_arguments' }),
    );
  });

  it('resolves pending writes for retry, abandon, reload, overwrite, and rejects invalid resolutions', async () => {
    const baseStore = new MemoryViewStore({ permissions: fullPermissions() });
    let failMode: 'none' | 'unknown' | 'conflict' = 'none';

    const faultyStore: ViewStore = {
      list: (defId, opts) => baseStore.list(defId, opts),
      get: (id, opts) => baseStore.get(id, opts),
      create: (input, opts) => baseStore.create(input, opts),
      save: async (id, revision, config, opts) => {
        if (failMode === 'unknown') {
          failMode = 'none';
          throw new ViewStoreError('UNAVAILABLE', 'network blip');
        }
        if (failMode === 'conflict') {
          failMode = 'none';
          const current = await baseStore.get(id, opts);
          throw new ViewStoreError('CONFLICT', 'stale revision', {
            instance: { ...current, revision: 'rev-remote' },
          });
        }
        return baseStore.save(id, revision, config, opts);
      },
      rename: async (id, revision, title, opts) => {
        if (failMode === 'unknown') {
          failMode = 'none';
          throw new ViewStoreError('UNAVAILABLE', 'network blip');
        }
        if (failMode === 'conflict') {
          failMode = 'none';
          const current = await baseStore.get(id, opts);
          throw new ViewStoreError('CONFLICT', 'stale revision', {
            instance: {
              ...current,
              revision: 'rev-remote',
              title: 'Remote Title',
            },
          });
        }
        return baseStore.rename(id, revision, title, opts);
      },
      changeAudience: (id, rev, aud, opts) =>
        baseStore.changeAudience(id, rev, aud, opts),
      delete: (id, rev, opts) => baseStore.delete(id, rev, opts),
      getPreferences: (defId, opts) => baseStore.getPreferences(defId, opts),
      setPreferences: (defId, prefs, opts) =>
        baseStore.setPreferences(defId, prefs, opts),
      ...(baseStore.permissions
        ? { permissions: (defId: string) => baseStore.permissions!(defId) }
        : {}),
    };

    const engine = createFixtureEngine({ store: faultyStore });
    const rt = await engine.open('system:orders:all');
    if (rt.kind !== 'record') throw new Error('expected record');
    const saved = await engine.saveAs(rt, {
      title: 'Conflict View',
      scope: 'personal',
    });
    const signal = new AbortController().signal;

    // 1. Trigger unknown write failure -> invalid resolution -> retry succeeds
    failMode = 'unknown';
    await expect(engine.rename(saved.id, 'Retry Title')).rejects.toThrow();
    expect(engine.pendingWrites().size).toBe(1);

    const pendingId = () => [...engine.pendingWrites().keys()][0];
    const badRes = await executeManageAction(
      'resolve_conflict',
      { writeId: pendingId() },
      undefined,
      engine,
      signal,
    );
    expect(badRes).toEqual(
      expect.objectContaining({ ok: false, code: 'invalid_arguments' }),
    );

    const retryRes = await executeManageAction(
      'resolve_conflict',
      { conflictResolution: 'retry', writeId: pendingId() },
      undefined,
      engine,
      signal,
    );
    expect(retryRes).toEqual({
      ok: true,
      action: 'resolve_conflict',
      resolution: 'retry',
    });
    expect(engine.pendingWrites().size).toBe(0);

    // 2. Trigger unknown write failure -> abandon clears pending write
    failMode = 'unknown';
    await expect(engine.rename(saved.id, 'Abandon Title')).rejects.toThrow();
    expect(engine.pendingWrites().size).toBe(1);

    const abandonRes = await executeManageAction(
      'resolve_conflict',
      { conflictResolution: 'abandon', writeId: pendingId() },
      undefined,
      engine,
      signal,
    );
    expect(abandonRes).toEqual({
      ok: true,
      action: 'resolve_conflict',
      resolution: 'abandon',
    });
    expect(engine.pendingWrites().size).toBe(0);

    // 3. Trigger conflict -> reload
    failMode = 'conflict';
    await expect(engine.rename(saved.id, 'Reload Title')).rejects.toThrow();
    expect(engine.pendingWrites().size).toBe(1);

    const reloadRes = await executeManageAction(
      'resolve_conflict',
      { conflictResolution: 'reload', writeId: pendingId() },
      undefined,
      engine,
      signal,
    );
    expect(reloadRes).toEqual({
      ok: true,
      action: 'resolve_conflict',
      resolution: 'reload',
    });
    expect(engine.pendingWrites().size).toBe(0);

    // 4. Trigger conflict -> overwrite (bump baseStore revision to match remote conflict current)
    const latest = await baseStore.get(saved.id);
    const conflictSpy = vi.spyOn(faultyStore, 'rename').mockRejectedValueOnce(
      new ViewStoreError('CONFLICT', 'stale revision', {
        instance: latest,
      }),
    );
    await expect(engine.rename(saved.id, 'Overwrite Title')).rejects.toThrow();
    conflictSpy.mockRestore();
    expect(engine.pendingWrites().size).toBe(1);

    const overwriteRes = await executeManageAction(
      'resolve_conflict',
      { conflictResolution: 'overwrite', writeId: pendingId() },
      undefined,
      engine,
      signal,
    );
    expect(overwriteRes).toEqual({
      ok: true,
      action: 'resolve_conflict',
      resolution: 'overwrite',
    });
    expect(engine.pendingWrites().size).toBe(0);
  });
});
