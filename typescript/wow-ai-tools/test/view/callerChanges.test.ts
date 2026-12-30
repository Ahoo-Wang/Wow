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

import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import {
  actions,
  isExportCancelledError,
  MemoryViewStore,
  ViewEngine,
  type RecordKey,
  type RecordViewRuntime,
  type ViewSource,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { describe, expect, it, vi } from 'vitest';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import type {
  FormSnapshot,
  FormToolHandle,
  SurfaceRole,
  ViewToolRegistry,
} from '../../src/view/index.js';
import { defineConfirmedTool } from '../../src/core/confirmedTool.js';
import { createViewExportTool } from '../../src/view/exportView.js';
import { createViewExploreTool } from '../../src/view/exploreView.js';
import { createViewToolRegistry } from '../../src/view/index.js';
import { createViewManageTool } from '../../src/view/manageView.js';
import { createViewRunActionTool } from '../../src/view/runAction.js';
import { createFormSubmitTool } from '../../src/view/submitForm.js';
import { waitForRuntimeQueryOutcome } from '../../src/view/wait.js';
import { deferred, ordersDefinition, recordConfig } from '../fixtures.js';

function ctx(extra: Partial<ToolCallContext> = {}): ToolCallContext {
  return { signal: new AbortController().signal, ...extra };
}

describe('G1-H04 cross-caller TOCTOU protection', () => {
  it('refuses export delivery when forgetCaller() runs mid-exportRows during confirmation', async () => {
    const baseSource = memorySource([
      { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 100 },
    ]);
    let forgetDuringRead: (() => void) | undefined;
    let firstReadDone = false;
    const source: ViewSource = {
      ...baseSource,
      paged: (query, opts) => {
        if (firstReadDone && forgetDuringRead) {
          const fn = forgetDuringRead;
          forgetDuringRead = undefined;
          fn();
        }
        return baseSource.paged!(query, opts);
      },
    };
    const engine = new ViewEngine({
      resources: [{ definition: ordersDefinition(), source }],
      store: new MemoryViewStore(),
    });
    const runtime = (await engine.open(
      'system:orders:all',
    )) as RecordViewRuntime;
    await waitForRuntimeQueryOutcome(runtime, () => runtime.apply(), ctx());
    firstReadDone = true;

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'orders',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });

    const onExportCsv = vi.fn(() => true);
    const tool = createViewExportTool({
      registry,
      onExportCsv,
      locale: 'en',
    });

    forgetDuringRead = () => engine.forgetCaller();
    const prompt = await tool.confirmation!({}, ctx({ callId: 'exp-1' }));
    expect(prompt.tone).toBe('danger');
    expect(prompt.lines.some(l => l.label === 'Rows')).toBe(false);

    const out = (await tool.execute(
      {},
      ctx({ callId: 'exp-1', confirmedAt: Date.now() }),
    )) as ToolJsonObject;
    expect(out.ok).toBe(false);
    expect(out.code).toBe('stale_confirmation');
    expect(onExportCsv).not.toHaveBeenCalled();
  });

  it('refuses export delivery when the ViewEngine instance is swapped (same epoch 0)', async () => {
    const makeEngine = (id: string) =>
      new ViewEngine({
        resources: [
          {
            definition: ordersDefinition(),
            source: memorySource([
              { id, warehouse: 'CN', status: 'NEW', amount: 10 },
            ]),
          },
        ],
        store: new MemoryViewStore(),
      });
    const engineA = makeEngine('alice-order');
    const engineB = makeEngine('bob-order');
    const rtA = (await engineA.open('system:orders:all')) as RecordViewRuntime;
    const rtB = (await engineB.open('system:orders:all')) as RecordViewRuntime;
    await waitForRuntimeQueryOutcome(rtA, () => rtA.apply(), ctx());
    await waitForRuntimeQueryOutcome(rtB, () => rtB.apply(), ctx());

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'orders',
      surfaceRole: 'workbench',
      engine: engineA,
      runtime: rtA,
    });

    const onExportCsv = vi.fn(() => true);
    const tool = createViewExportTool({
      registry,
      onExportCsv,
      locale: 'en',
    });

    await tool.confirmation!({}, ctx({ callId: 'swap-1' }));
    // Swap to a fresh ViewEngine whose callerEpoch is also 0.
    registry.updateSurface({
      kind: 'record',
      targetId: 'orders',
      surfaceRole: 'workbench',
      engine: engineB,
      runtime: rtB,
    });

    const out = (await tool.execute(
      {},
      ctx({ callId: 'swap-1', confirmedAt: Date.now() }),
    )) as ToolJsonObject;
    expect(out.ok).toBe(false);
    expect(out.code).toBe('stale_confirmation');
    expect(onExportCsv).not.toHaveBeenCalled();
  });

  it.each<[string, (engine: ViewEngine, registry: ViewToolRegistry) => void]>([
    ['the caller is forgotten', engine => engine.forgetCaller()],
    [
      'the host takes another engine',
      (_engine, registry) => registry.setHostContext({ engine: engineOf() }),
    ],
  ])(
    'returns conflict from export_csv preview when %s mid-read',
    async (_what, change) => {
      const baseSource = memorySource([
        { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 100 },
      ]);
      let forgetDuringRead: (() => void) | undefined;
      let firstReadDone = false;
      const source: ViewSource = {
        ...baseSource,
        paged: (query, opts) => {
          if (firstReadDone && forgetDuringRead) {
            const fn = forgetDuringRead;
            forgetDuringRead = undefined;
            fn();
          }
          return baseSource.paged!(query, opts);
        },
      };
      const engine = new ViewEngine({
        resources: [{ definition: ordersDefinition(), source }],
        store: new MemoryViewStore(),
      });
      const runtime = (await engine.open(
        'system:orders:all',
      )) as RecordViewRuntime;
      await waitForRuntimeQueryOutcome(runtime, () => runtime.apply(), ctx());
      firstReadDone = true;

      const registry = createViewToolRegistry();
      registry.registerSurface({
        kind: 'record',
        targetId: 'orders',
        surfaceRole: 'workbench',
        engine,
        runtime,
      });
      registry.setHostContext({ engine });
      const explore = createViewExploreTool({ registry, locale: 'en' });

      forgetDuringRead = () => change(engine, registry);
      const out = (await explore.execute(
        { action: 'export_csv' },
        ctx(),
      )) as ToolJsonObject;
      expect(out.ok).toBe(false);
      expect(out.code).toBe('conflict');
    },
  );

  describe.each([
    ['', false],
    [' that holds a withheld condition', true],
  ])('an export read off a view%s', (_which, withheld) => {
    /** Both export tools over the view; `during` runs as the export reads. */
    async function exporting(
      during: (engine: ViewEngine, abort: AbortController) => void,
    ) {
      const base = memorySource([
        { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 100 },
      ]);
      let isExporting = false;
      const abort = new AbortController();
      const filter = {
        op: FilterOperator.AND,
        children: [
          { field: 'status', operator: FilterOperator.EQ, value: 'NEW' },
        ],
      };
      const engine = new ViewEngine({
        resources: [
          {
            definition: ordersDefinition({
              views: [
                { id: 'all', title: 'All', config: recordConfig({ filter }) },
              ],
              ...(withheld
                ? { access: { scoped: false, maskedColumns: ['status'] } }
                : {}),
            }),
            source: {
              ...base,
              paged: (query, options) => {
                if (isExporting) during(engine, abort);
                return base.paged!(query, options);
              },
            },
          },
        ],
        store: new MemoryViewStore(),
      });
      const runtime = (await engine.open(
        'system:orders:all',
      )) as RecordViewRuntime;
      await waitForRuntimeQueryOutcome(runtime, () => runtime.apply(), ctx());
      const registry = createViewToolRegistry();
      registry.registerSurface({
        kind: 'record',
        targetId: 'orders',
        surfaceRole: 'workbench',
        engine,
        runtime,
      });
      registry.setHostContext({ engine });
      const onExportCsv = vi.fn(() => true);
      const call = ctx({ callId: 'x', signal: abort.signal });
      const explore = createViewExploreTool({ registry, locale: 'en' });
      const file = createViewExportTool({
        registry,
        onExportCsv,
        locale: 'en',
      });
      isExporting = true;
      return {
        onExportCsv,
        preview: async () => explore.execute({ action: 'export_csv' }, call),
        confirm: async () => file.confirmation!({}, call),
        run: async () => file.execute({}, { ...call, confirmedAt: Date.now() }),
      };
    }

    it.each<[string, (engine: ViewEngine) => void]>([
      ['the caller is forgotten', engine => engine.forgetCaller()],
      ['the engine is disposed', engine => engine.dispose()],
    ])('is a conflict, and no failure, once %s', async (_what, during) => {
      const preview = await (await exporting(during)).preview();
      expect(preview).toMatchObject({
        ok: false,
        code: 'conflict',
        hint: expect.stringContaining('view_inspect'),
      });

      const { confirm, run, onExportCsv } = await exporting(during);
      const prompt = await confirm();
      expect(prompt.tone).toBe('danger');
      expect(JSON.stringify(prompt.lines)).toContain('signed in changed');
      expect(await run()).toMatchObject({
        ok: false,
        code: 'stale_confirmation',
      });
      expect(onExportCsv).not.toHaveBeenCalled();
    });

    it.each<[string, (engine: ViewEngine, abort: AbortController) => void]>([
      ['the call is aborted', (_engine, abort) => abort.abort()],
      [
        'the call is aborted and the caller forgotten',
        (engine, abort) => {
          abort.abort();
          engine.forgetCaller();
        },
      ],
    ])('is cancelled, and no conflict, once %s', async (_what, during) => {
      const { preview } = await exporting(during);
      await expect(preview()).rejects.toSatisfy(isExportCancelledError);
      const { confirm, onExportCsv } = await exporting(during);
      await expect(confirm()).rejects.toSatisfy(isExportCancelledError);
      expect(onExportCsv).not.toHaveBeenCalled();
    });

    it('still tells a failure of the source as one', async () => {
      const { preview } = await exporting(() => {
        throw new Error('refused status = NEW');
      });
      if (withheld)
        expect(await preview()).toMatchObject({ ok: false, code: 'failed' });
      else await expect(preview()).rejects.toThrow('refused status = NEW');
    });
  });

  it('fails closed in defineConfirmedTool when the caller cannot be read at confirmation and can at execute', async () => {
    let epoch: number | undefined = undefined;
    const source = {};
    const executed = vi.fn(() => ({ ok: true }));
    const tool = defineConfirmedTool({
      name: 'test_export',
      title: 'Test Export',
      description: 'Test',
      domain: 'view',
      risk: 'confirm',
      parameters: { type: 'object' },
      replanOnExecute: false,
      abortedMessage: 'aborted',
      staleMissingMessage: 'missing',
      staleChangedMessage: 'changed',
      staleHint: 'retry',
      plan: () => ({ ok: true, plan: { epoch } }),
      freeze: p => p,
      callerOf: () => (epoch === undefined ? undefined : { source, epoch }),
      prompt: () => ({ title: 'Confirm', lines: [] }),
      unavailablePrompt: r => ({ title: r, lines: [] }),
      execute: executed,
    });

    const prompt = await tool.confirmation!({}, ctx({ callId: 'undef-1' }));
    expect(prompt.title).toContain('could not be read');
    epoch = 1;
    const out = (await tool.execute(
      {},
      ctx({ callId: 'undef-1', confirmedAt: Date.now() }),
    )) as ToolJsonObject;
    expect(out.ok).toBe(false);
    expect(out.code).toBe('stale_confirmation');
    expect(executed).not.toHaveBeenCalled();
  });

  it('asks for no approval of a view_manage whose caller changes while it reads the view', async () => {
    const store = new MemoryViewStore({
      instances: [
        {
          id: 'mine',
          definitionId: 'orders',
          title: 'Orders of Alice',
          scope: 'personal',
          revision: '1',
          config: recordConfig(),
        },
      ],
    });
    const engine = new ViewEngine({
      resources: [{ definition: ordersDefinition(), source: memorySource([]) }],
      store,
    });
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const manage = createViewManageTool({
      registry,
      policy: { enabled: true },
    });
    const rename = { action: 'rename', instanceId: 'mine', title: 'Mine' };

    const go = deferred<void>();
    const get = store.get.bind(store);
    const read = vi.spyOn(store, 'get').mockImplementation(async (...args) => {
      const found = await get(...args);
      await go.promise;
      return found;
    });
    const renamed = vi.spyOn(store, 'rename');
    const asked = manage.confirmation!(rename, ctx({ callId: 'm' }));
    await vi.waitFor(() => expect(read).toHaveBeenCalled());
    engine.forgetCaller();
    go.resolve();

    const prompt = await asked;
    expect(prompt.tone).toBe('danger');
    expect(JSON.stringify(prompt)).not.toContain('Orders of Alice');
    expect(
      await manage.execute(
        rename,
        ctx({ callId: 'm', confirmedAt: Date.now() }),
      ),
    ).toMatchObject({ ok: false, code: 'stale_confirmation' });
    expect(renamed).not.toHaveBeenCalled();
  });

  /** An open form, and how often it was sent; `validating` runs as it is checked. */
  function submitting(validating: () => void = () => {}) {
    const submit = vi.fn(() => Promise.resolve({ ok: true as const }));
    const snapshot: FormSnapshot = {
      formId: 'f1',
      sessionId: 's1',
      title: 'New order',
      mode: 'create',
      risk: 'confirm',
      readOnly: false,
      submitting: false,
      dirty: true,
      dirtyFields: [],
      valid: true,
      submitBlockedReason: null,
      fields: [],
      values: {},
      fieldErrors: {},
      formErrors: [],
    };
    const handle: FormToolHandle = {
      formId: 'f1',
      isOpen: () => true,
      snapshot: () => snapshot,
      validate: () => {
        validating();
        return Promise.resolve([]);
      },
      prefill: () => {
        throw new Error('not asked for');
      },
      submit,
    };
    const registry = createViewToolRegistry();
    registry.registerForm(handle);
    const tool = createFormSubmitTool({
      registry,
      policy: { enabled: true, allowedFormIds: ['f1'] },
    });
    return {
      registry,
      submit,
      confirm: () => tool.confirmation!({}, ctx({ callId: 'f' })),
      run: () =>
        tool.execute({}, ctx({ callId: 'f', confirmedAt: Date.now() })),
    };
  }

  const engineOf = () =>
    new ViewEngine({
      resources: [{ definition: ordersDefinition(), source: memorySource([]) }],
      store: new MemoryViewStore(),
    });

  describe('a view_run_action over several records', () => {
    const KEYS = ['o1', 'o2', 'o3'];

    /** The answer of a run that was stopped after its first record. */
    const STOPPED = {
      ok: false,
      code: 'aborted',
      message: expect.stringContaining('signed in changed'),
      succeededKeys: ['o1'],
      notStarted: ['o2', 'o3'],
      hint: expect.stringContaining('never again'),
    };

    /** What a test does to the view, and to the engine of the host. */
    interface RunSurface {
      readonly engine: ViewEngine;
      readonly swapEngine: () => void;
      readonly close: () => void;
      readonly openAs: (
        targetId: string,
        engine: ViewEngine,
        surfaceRole?: SurfaceRole,
      ) => void;
      readonly setHostEngine: (engine: ViewEngine | undefined) => void;
    }

    /**
     * What the run answers where `during` happens as the first record is run;
     * `hostHasEngine`: the host context holds the engine of the view as well.
     * `confirmed` happens before the call is run, `planned` once it has read
     * the view it runs over, and has not yet asked who is signed in.
     */
    async function bulkRun(
      during: (surface: RunSurface) => Promise<void> | void,
      hostHasEngine = false,
      {
        confirmed,
        planned,
      }: {
        readonly confirmed?: (surface: RunSurface) => void;
        readonly planned?: (surface: RunSurface) => void;
      } = {},
    ) {
      const source = memorySource(
        KEYS.map(id => ({ id, warehouse: 'CN', status: 'NEW', amount: 1 })),
      );
      const engine = new ViewEngine({
        resources: [{ definition: ordersDefinition(), source }],
        store: new MemoryViewStore(),
      });
      const runtime = (await engine.open(
        'system:orders:all',
      )) as RecordViewRuntime;
      await waitForRuntimeQueryOutcome(runtime, () => runtime.apply(), ctx());
      const registry = createViewToolRegistry();
      const ran: RecordKey[] = [];
      const surface = {
        kind: 'record' as const,
        targetId: 'orders',
        surfaceRole: 'workbench' as const,
        runtime,
        declaredActions: actions([
          {
            id: 'ship',
            label: 'Ship',
            on: ['row', 'bulk'],
            run: async row => {
              ran.push(row.key);
              if (ran.length === 1) await during(handles);
            },
          },
        ]),
      };
      const close = registry.registerSurface({ ...surface, engine });
      const handles: RunSurface = {
        engine,
        swapEngine: () =>
          registry.updateSurface({ ...surface, engine: engineOf() }),
        close,
        openAs: (targetId, other, surfaceRole = 'workbench') =>
          registry.registerSurface({
            ...surface,
            targetId,
            surfaceRole,
            engine: other,
          }),
        setHostEngine: other => registry.setHostContext({ engine: other }),
      };
      if (hostHasEngine) registry.setHostContext({ engine });
      const tool = createViewRunActionTool({
        registry,
        policy: { enabled: true, allowedActions: ['ship'] },
      });
      const args = { actionId: 'ship', place: 'bulk', rowKeys: KEYS };
      await tool.confirmation!(args, ctx({ callId: 'b' }));
      confirmed?.(handles);
      const running = tool.execute(
        args,
        ctx({ callId: 'b', confirmedAt: Date.now() }),
      );
      planned?.(handles);
      return { ran, out: (await running) as ToolJsonObject };
    }

    it.each<[string, Parameters<typeof bulkRun>[0]]>([
      ['the caller is forgotten', ({ engine }) => engine.forgetCaller()],
      ['the surface gets another engine', ({ swapEngine }) => swapEngine()],
      [
        'the caller can no longer be read',
        ({ engine }) => {
          Object.defineProperty(engine, 'callerEpoch', { value: undefined });
        },
      ],
    ])(
      'sends nothing more once %s, and says what it did',
      async (_, during) => {
        const { ran, out } = await bulkRun(during);
        expect(ran).toEqual(['o1']);
        expect(out).toMatchObject(STOPPED);
      },
    );

    it.each<[string, Parameters<typeof bulkRun>[0]]>([
      [
        'the view is closed and the host has another engine',
        ({ close, setHostEngine }) => {
          close();
          setHostEngine(engineOf());
        },
      ],
      [
        'the view is opened again over another engine, as another target',
        ({ close, openAs, setHostEngine }) => {
          const other = engineOf();
          close();
          openAs('orders-of-bob', other);
          setHostEngine(other);
        },
      ],
      [
        'the host has another engine before the view is closed',
        ({ setHostEngine }) => setHostEngine(engineOf()),
      ],
      [
        'the view is closed and the host has no engine any more',
        ({ close, setHostEngine }) => {
          close();
          setHostEngine(undefined);
        },
      ],
      [
        'the view is closed and the caller forgotten',
        ({ close, engine }) => {
          close();
          engine.forgetCaller();
        },
      ],
    ])(
      'sends nothing more, where the host gave its engine, once %s',
      async (_, during) => {
        const { ran, out } = await bulkRun(during, true);
        expect(ran).toEqual(['o1']);
        expect(out).toMatchObject(STOPPED);
      },
    );

    it('sends nothing more once the host has another engine than it gave after the confirmation', async () => {
      const { ran, out } = await bulkRun(
        ({ close, setHostEngine }) => {
          close();
          setHostEngine(engineOf());
        },
        false,
        { confirmed: ({ engine, setHostEngine }) => setHostEngine(engine) },
      );
      expect(ran).toEqual(['o1']);
      expect(out).toMatchObject(STOPPED);
    });

    it('sends nothing where the view it runs over is not the confirmed caller’s any more, whoever has the active one', async () => {
      const { ran, out } = await bulkRun(() => {}, true, {
        planned: ({ engine, swapEngine, openAs }) => {
          openAs('dialog', engine, 'modal');
          swapEngine();
        },
      });
      expect(ran).toEqual([]);
      expect(out).toMatchObject({
        ...STOPPED,
        succeededKeys: [],
        notStarted: KEYS,
      });
    });

    it('keeps a record of unknown outcome told as unknown', async () => {
      const { ran, out } = await bulkRun(({ engine }) => {
        engine.forgetCaller();
        return Promise.reject(new TypeError('Failed to fetch'));
      });
      expect(ran).toEqual(['o1']);
      expect(out).toMatchObject({
        ok: false,
        code: 'outcome_unknown',
        succeededKeys: [],
        unknown: [{ key: 'o1' }],
        notStarted: ['o2', 'o3'],
        hint: expect.stringMatching(/signed in changed.*new run/),
      });
    });

    it('goes on for the same caller where the view is only closed', async () => {
      const { ran, out } = await bulkRun(({ close }) => close());
      expect(ran).toEqual(KEYS);
      expect(out).toMatchObject({ ok: true, succeededKeys: KEYS });
    });

    it('goes on where the view is only closed and the host keeps its engine', async () => {
      const { ran, out } = await bulkRun(({ close, engine, setHostEngine }) => {
        close();
        setHostEngine(engine);
      }, true);
      expect(ran).toEqual(KEYS);
      expect(out).toMatchObject({ ok: true, succeededKeys: KEYS });
      expect(out).not.toHaveProperty('notStarted');
    });
  });

  describe.each(['view_run_action', 'view_export', 'view_manage'] as const)(
    'an approved %s, whose view is still open over its former engine',
    name => {
      /** The call over an open view; `done` is what it does once approved. */
      async function approving() {
        const store = new MemoryViewStore({
          instances: [
            {
              id: 'mine',
              definitionId: 'orders',
              title: 'Orders of Alice',
              scope: 'personal',
              revision: '1',
              config: recordConfig(),
            },
          ],
        });
        const source = memorySource([
          { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 1 },
        ]);
        const engine = new ViewEngine({
          resources: [{ definition: ordersDefinition(), source }],
          store,
        });
        const runtime = (await engine.open(
          'system:orders:all',
        )) as RecordViewRuntime;
        await waitForRuntimeQueryOutcome(runtime, () => runtime.apply(), ctx());
        const ship = vi.fn(() => Promise.resolve());
        const onExportCsv = vi.fn(() => true);
        const rename = vi.spyOn(store, 'rename');
        const registry = createViewToolRegistry();
        registry.registerSurface({
          kind: 'record',
          targetId: 'orders',
          surfaceRole: 'workbench',
          engine,
          runtime,
          declaredActions: actions([
            { id: 'ship', label: 'Ship', on: ['row', 'bulk'], run: ship },
          ]),
        });
        const { tool, args, done } = {
          view_run_action: () => ({
            tool: createViewRunActionTool({
              registry,
              policy: { enabled: true, allowedActions: ['ship'] },
            }),
            args: { actionId: 'ship', place: 'bulk', rowKeys: ['o1'] },
            done: ship,
          }),
          view_export: () => ({
            tool: createViewExportTool({ registry, onExportCsv }),
            args: {},
            done: onExportCsv,
          }),
          view_manage: () => ({
            tool: createViewManageTool({ registry, policy: { enabled: true } }),
            args: { action: 'rename', instanceId: 'mine', title: 'Mine' },
            done: rename,
          }),
        }[name]();
        return {
          engine,
          done,
          setHostEngine: (other: ViewEngine | undefined) =>
            registry.setHostContext({ engine: other }),
          confirm: async () =>
            tool.confirmation!(args, ctx({ callId: 'approved' })),
          run: async () =>
            tool.execute(
              args,
              ctx({ callId: 'approved', confirmedAt: Date.now() }),
            ),
        };
      }

      const unreadable = () =>
        Object.defineProperty(engineOf(), 'callerEpoch', { value: undefined });

      it.each<[string, () => ViewEngine | undefined]>([
        ['has another engine', engineOf],
        ['has no engine any more', () => undefined],
        ['has one that does not tell its caller', unreadable],
      ])('does nothing once the host %s', async (_what, next) => {
        const { engine, done, setHostEngine, confirm, run } = await approving();
        setHostEngine(engine);
        expect((await confirm()).tone).not.toBe('danger');
        setHostEngine(next());
        expect(await run()).toMatchObject({
          ok: false,
          code: 'stale_confirmation',
        });
        expect(done).not.toHaveBeenCalled();
      });

      it('does nothing once an engine of the host’s own has another caller', async () => {
        const { done, setHostEngine, confirm, run } = await approving();
        const own = engineOf();
        setHostEngine(own);
        await confirm();
        own.forgetCaller();
        expect(await run()).toMatchObject({
          ok: false,
          code: 'stale_confirmation',
        });
        expect(done).not.toHaveBeenCalled();
      });

      it('asks for no approval where the engine of the host does not tell its caller', async () => {
        const { done, setHostEngine, confirm, run } = await approving();
        setHostEngine(unreadable());
        const prompt = await confirm();
        expect(prompt.tone).toBe('danger');
        expect(JSON.stringify(prompt)).toContain('could not be read');
        expect(await run()).toMatchObject({ code: 'stale_confirmation' });
        expect(done).not.toHaveBeenCalled();
      });

      it.each<[string, (engine: ViewEngine) => ViewEngine | undefined]>([
        ['keeps the engine it had', engine => engine],
        ['had none as it was approved', () => undefined],
      ])('runs where the host %s', async (_what, hostEngine) => {
        const { engine, done, setHostEngine, confirm, run } = await approving();
        const before = hostEngine(engine);
        setHostEngine(before);
        await confirm();
        setHostEngine(before ?? engineOf());
        expect(await run()).toMatchObject({ ok: true });
        expect(done).toHaveBeenCalledTimes(1);
      });
    },
  );

  it('still submits a form where the host gave no engine to tell callers by', async () => {
    const { submit, confirm, run } = submitting();
    expect((await confirm()).tone).not.toBe('danger');
    expect(await run()).toMatchObject({ ok: true });
    expect(submit).toHaveBeenCalledTimes(1);
  });

  it('submits no form for another caller than the one who approved it', async () => {
    const forgotten = submitting();
    const engine = engineOf();
    forgotten.registry.setHostContext({ engine });
    await forgotten.confirm();
    engine.forgetCaller();

    const swapped = submitting();
    swapped.registry.setHostContext({ engine: engineOf() });
    await swapped.confirm();
    swapped.registry.setHostContext({ engine: engineOf() });

    // The form is checked again as it is sent: here somebody else comes then.
    const midway: ReturnType<typeof submitting> = submitting(() =>
      midway.registry.setHostContext({ engine: engineOf() }),
    );
    midway.registry.setHostContext({ engine: engineOf() });
    await midway.confirm();

    for (const { submit, run } of [forgotten, swapped, midway]) {
      expect(await run()).toMatchObject({
        ok: false,
        code: 'stale_confirmation',
      });
      expect(submit).not.toHaveBeenCalled();
    }
  });
});
