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

/**
 * What a view tool sent and got no answer to is told as unknown, record by
 * record, never as failed or cancelled (#10401): a record action, an action
 * form, and a write of a view, which goes out again under its request id.
 */
import { describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  actions,
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  type RecordAction,
  type RecordViewRuntime,
  type ViewInstance,
} from '@ahoo-wang/wow-view-engine';
import type {
  PendingAction,
  RecordActionsController,
} from '@ahoo-wang/wow-view-engine/react';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { createViewToolRegistry } from '../../src/view/index.js';
import { createViewRunActionTool } from '../../src/view/runAction.js';
import { createFormSubmitTool } from '../../src/view/submitForm.js';
import type { WorkbenchActionProvider } from '../../src/view/types.js';
import { waitForRuntimeQueryOutcome } from '../../src/view/wait.js';
import { ordersDefinition } from '../fixtures.js';
import { ctx, fixture } from './manageFixture.js';

const KEYS = ['o1', 'o2', 'o3'];

const hang = () => new Promise<never>(() => {});
const cutBy = ({ signal }: { signal: AbortSignal }) =>
  new Promise<never>((_, reject) => {
    signal.addEventListener('abort', () => reject(signal.reason as Error));
  });
const gateway = () =>
  Promise.reject(
    Object.assign(new Error('502 Bad Gateway'), {
      problem: { status: 502, title: 'Bad Gateway' },
      status: 502,
    }),
  );
const dropped = () => Promise.reject(new TypeError('Failed to fetch'));

/** `view_run_action` over three orders, and what it answers for `rowKeys`. */
async function actionTool(
  action: Partial<RecordAction>,
  actionProvider?: WorkbenchActionProvider,
) {
  const engine = new ViewEngine({
    resources: [
      {
        definition: ordersDefinition(),
        source: memorySource(
          KEYS.map(id => ({ id, warehouse: 'CN', status: 'NEW', amount: 1 })),
        ),
      },
    ],
    store: new MemoryViewStore(),
  });
  const runtime = (await engine.open('system:orders:all')) as RecordViewRuntime;
  await waitForRuntimeQueryOutcome(runtime, () => runtime.apply(), ctx());
  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind: 'record',
    targetId: 'orders',
    surfaceRole: 'workbench',
    engine,
    runtime,
    ...(actionProvider
      ? { actionProvider }
      : {
          declaredActions: actions([
            {
              id: 'refund',
              label: 'Refund',
              on: ['row', 'bulk'],
              run: () => Promise.resolve(),
              ...action,
            } as RecordAction,
          ]),
        }),
  });
  let clock = 1_000;
  const tool = createViewRunActionTool({
    registry,
    policy: { enabled: true, allowedActions: ['refund'] },
    now: () => clock,
  });
  const refresh = vi.spyOn(runtime, 'refresh');
  const run = async (rowKeys: string[], stop = new AbortController()) => {
    const args = { actionId: 'refund', place: 'bulk', rowKeys };
    const call = { callId: 'c', signal: stop.signal };
    await tool.confirmation!(args, call);
    clock += 10;
    return (await tool.execute(args, {
      ...call,
      confirmedAt: clock,
    })) as ToolJsonObject;
  };
  return Object.assign(run, { refresh });
}

describe('view_run_action', () => {
  it.each<[string, Partial<RecordAction>, string]>([
    ['a gateway answered for the service', { run: gateway }, 'Bad Gateway'],
    [
      "the action's own time ran out",
      { run: hang, timeout: 5 },
      'No answer in time',
    ],
    [
      'the connection dropped before an answer came back',
      { run: dropped },
      'The server could not be reached.',
    ],
  ])('tells a record as unknown when %s', async (_how, action, reason) => {
    const run = await actionTool(action);

    expect(await run(['o1'])).toMatchObject({
      ok: false,
      code: 'outcome_unknown',
      message: reason,
      succeededKeys: [],
      unknown: [{ key: 'o1', reason }],
      hint: expect.stringContaining('a new run is a new request'),
    });
    // Read again: what the record holds now is what there is to go by.
    expect(run.refresh).toHaveBeenCalledTimes(1);
  });

  it.each([
    ['gives up the request', cutBy],
    ['does not listen', hang],
  ])(
    'tells the record under way apart from those not started when it is stopped and the action %s',
    async (_how, pending) => {
      const stop = new AbortController();
      const run = await actionTool({
        run: (row, _input, options) => {
          if (row.key === 'o1') return Promise.resolve();
          setTimeout(() => stop.abort());
          return pending(options);
        },
      });

      expect(await run(KEYS, stop)).toMatchObject({
        ok: false,
        code: 'outcome_unknown',
        succeededKeys: ['o1'],
        unknown: [{ key: 'o2' }],
        notStarted: ['o3'],
      });
    },
  );

  it('keeps unknown, refused and done apart in a run that went through', async () => {
    const run = await actionTool({
      run: row =>
        row.key === 'o1'
          ? Promise.resolve()
          : row.key === 'o2'
            ? gateway()
            : Promise.reject(
                Object.assign(new Error('refused'), {
                  name: 'ActionRefusedError',
                  reason: 'Already refunded',
                }),
              ),
    });

    expect(await run(KEYS)).toMatchObject({
      ok: true,
      succeededKeys: ['o1'],
      unknown: [{ key: 'o2', reason: 'Bad Gateway' }],
      failed: [{ key: 'o3', reason: 'Already refunded' }],
      warnings: [
        expect.stringContaining('1 failed'),
        expect.stringMatching(
          /what came of them is not known.*still shows its old state proves nothing/,
        ),
      ],
    });
  });

  /** A host's own runner of the action, which opens a form where it has one. */
  const hosted = (
    runAction: NonNullable<WorkbenchActionProvider['runAction']>,
    hasForm = false,
  ) =>
    actionTool(
      {},
      {
        listBulkActions: () => [
          {
            id: 'refund',
            label: 'Refund',
            place: 'bulk',
            tone: 'default',
            available: true,
            disabledReason: null,
            asksFirst: false,
            hasForm,
          },
        ],
        runAction,
      },
    );

  it.each<[string, NonNullable<WorkbenchActionProvider['runAction']>]>([
    ['throws without an answer', gateway],
    [
      'says so itself',
      () =>
        Promise.resolve({
          ok: false,
          code: 'outcome_unknown',
          message: 'Bad Gateway',
        }),
    ],
  ])(
    "tells a host's own runner that %s as unknown",
    async (_how, runAction) => {
      const run = await hosted(runAction);
      expect(await run(['o1'])).toMatchObject({
        ok: false,
        code: 'outcome_unknown',
        message: 'Bad Gateway',
      });
    },
  );

  it("tells a host's own runner stopped with a reason of the host's as unknown", async () => {
    const stop = new AbortController();
    const run = await hosted(({ signal }) => {
      setTimeout(() => stop.abort(new Error('The user left')));
      return cutBy({ signal });
    });
    expect(await run(['o1'], stop)).toMatchObject({
      code: 'outcome_unknown',
      message: 'The user left',
    });
  });

  it("leaves a host's own runner that failed to open a form as it was: nothing was sent", async () => {
    const run = await hosted(gateway, true);
    await expect(run(['o1'])).rejects.toThrow('502 Bad Gateway');
  });
});

describe('form_submit of an action form', () => {
  type Outcome = NonNullable<RecordActionsController['outcome']>;

  /** What the tool answers once the run it started came to `outcome`, or was left. */
  async function submitted(outcome: Partial<Outcome> | 'stopped' | 'closed') {
    const pending = {
      action: { id: 'refund', label: 'Refund', form: {}, run: hang },
      place: 'bulk',
      keys: KEYS,
      input: {},
      confirm: null,
      form: true,
      able: KEYS,
      refused: [],
      missing: [],
      invalid: {},
      value: null,
      fieldOptions: {},
    } as unknown as PendingAction;
    const stop = new AbortController();
    const registry = createViewToolRegistry();
    const controller = (state: object) =>
      ({ pending: null, running: null, outcome: null, ...state }) as never;
    const open = {
      pending,
      stop: vi.fn(),
      confirm: () =>
        queueMicrotask(() => {
          if (outcome === 'stopped') return stop.abort();
          if (outcome === 'closed')
            return registry.syncActionController!('s', null);
          registry.syncActionController!('s', controller({ running: {} }));
          registry.syncActionController!(
            's',
            controller({
              outcome: {
                succeeded: [],
                failed: [],
                refused: [],
                unknown: [],
                skipped: [],
                ...outcome,
              },
            }),
          );
        }),
    };
    registry.syncActionController!('s', controller(open));
    let clock = 1_000;
    const tool = createFormSubmitTool({
      registry,
      policy: { enabled: true, allowedCommands: ['refund'] },
      now: () => clock,
    });
    const call = { callId: 'c', signal: stop.signal };
    await tool.confirmation!({}, call);
    clock += 10;
    return (await tool.execute(
      {},
      { ...call, confirmedAt: clock },
    )) as ToolJsonObject;
  }

  it.each<[string, Parameters<typeof submitted>[0], object]>([
    [
      'a record without an answer',
      {
        succeeded: ['o1'],
        failed: [{ key: 'o2', reason: 'No stock' }],
        unknown: [{ key: 'o3', reason: 'Gone quiet' }],
      },
      {
        code: 'outcome_unknown',
        message: 'Gone quiet',
        data: {
          doneKeys: ['o1'],
          failed: [{ key: 'o2', reason: 'No stock' }],
          unknown: [{ key: 'o3', reason: 'Gone quiet' }],
        },
      },
    ],
    [
      'a run stopped with records not started',
      { succeeded: ['o1'], skipped: ['o2', 'o3'] },
      {
        code: 'aborted',
        message:
          'Action run was stopped: done for 1 record(s), not started for 2.',
        data: { doneKeys: ['o1'], notStarted: ['o2', 'o3'] },
        hint: expect.stringContaining('stopped part way'),
      },
    ],
    [
      'a call stopped after it was sent',
      'stopped',
      { code: 'outcome_unknown', message: expect.stringMatching(/unknown/) },
    ],
    [
      'a dialog that went away after it was sent',
      'closed',
      { code: 'outcome_unknown', message: expect.stringMatching(/unknown/) },
    ],
  ])('tells %s as it is', async (_what, outcome, told) => {
    expect(await submitted(outcome)).toMatchObject({ ok: false, ...told });
  });
});

describe('view_manage', () => {
  it('sends a write of unknown outcome again under its request id', async () => {
    const { store, manage, mine, tick } = await fixture();
    const rename = vi.spyOn(store, 'rename');
    const ask = async (args: ToolJsonObject) => {
      await manage.confirmation!(args, ctx({ callId: 'c' }));
      return (await manage.execute(
        args,
        ctx({ callId: 'c', confirmedAt: tick() }),
      )) as ToolJsonObject;
    };
    const renaming = { action: 'rename', instanceId: mine.id, title: 'New' };
    store.loseNextRename = true;

    const lost = await ask(renaming);

    const [, , , { requestId }] = rename.mock.calls[0];
    expect(lost).toMatchObject({
      ok: false,
      code: 'outcome_unknown',
      requestId,
      hint: expect.stringContaining(`writeId: "${requestId}"`),
    });
    // Asked for once more, it is not sent as another write.
    expect(await ask(renaming)).toMatchObject({
      ok: false,
      code: 'refused',
      requestId,
      hint: expect.stringContaining(`writeId: "${requestId}"`),
    });

    const retrying = {
      action: 'resolve_conflict',
      conflictResolution: 'retry',
      writeId: requestId,
    };
    expect(await ask(retrying)).toMatchObject({ ok: true });
    // Settled: no advice to save, which would be a new write.
    expect(await ask(retrying)).toMatchObject({
      ok: false,
      code: 'not_found',
      message: expect.stringContaining('it was sent again or given up'),
      hint: expect.stringContaining('only if it does not show'),
    });
    expect(rename.mock.calls.map(call => call[3].requestId)).toEqual([
      requestId,
      requestId,
    ]);
  });

  type Fixture = Awaited<ReturnType<typeof fixture>>;
  type Lost = 'loseNextPreferences' | 'loseNextCreate' | 'loseNextSave';

  it.each<
    [string, Lost, (f: Fixture) => ToolJsonObject | Promise<ToolJsonObject>]
  >([
    [
      'the default of one of two definitions',
      'loseNextPreferences',
      ({ board }) => ({
        action: 'set_default',
        definitionId: 'dash',
        instanceId: board.id,
      }),
    ],
    [
      "a copy of a panel's view",
      'loseNextCreate',
      async f => ({
        action: 'duplicate',
        targetId: 'B',
        panelId: (await f.boardOnScreen()).panelId,
        title: 'Copied',
      }),
    ],
    [
      'a view added to a board',
      'loseNextSave',
      ({ board, mine }) => ({
        action: 'add_to_dashboard',
        targetId: 'screen',
        dashboardId: board.id,
        instanceId: mine.id,
      }),
    ],
    [
      'a view published as a system one',
      'loseNextCreate',
      ({ team }) => ({
        action: 'publish_as_system',
        targetId: 'screen',
        instanceId: team.id,
      }),
    ],
  ])(
    'names the write that was lost when it is asked for again: %s',
    async (_what, lose, argsOf) => {
      const f = await fixture();
      const args = await argsOf(f);
      const ask = async (asked: ToolJsonObject) => {
        await f.manage.confirmation!(asked, ctx({ callId: 'c' }));
        return (await f.manage.execute(
          asked,
          ctx({ callId: 'c', confirmedAt: f.tick() }),
        )) as ToolJsonObject;
      };
      // Another definition's default is lost beside it.
      f.store.loseNextPreferences = true;
      await ask({
        action: 'set_default',
        definitionId: 'orders',
        instanceId: f.mine.id,
      });

      f.store[lose] = true;
      const lost = await ask(args);
      expect(lost).toMatchObject({ code: 'outcome_unknown' });

      expect(await ask(args)).toMatchObject({
        code: 'refused',
        requestId: lost.requestId,
        hint: expect.stringContaining(`writeId: "${String(lost.requestId)}"`),
      });
    },
  );

  it('says that nothing was saved when the browser kept nothing', async () => {
    const { store, manage, mine, tick } = await fixture();
    vi.spyOn(store, 'rename').mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'quota', { storage: true }),
    );
    const args = { action: 'rename', instanceId: mine.id, title: 'New' };
    await manage.confirmation!(args, ctx({ callId: 'c' }));
    expect(
      await manage.execute(args, ctx({ callId: 'c', confirmedAt: tick() })),
    ).toMatchObject({
      ok: false,
      code: 'failed',
      hint: expect.stringContaining('Nothing was saved'),
    });
  });

  it.each([
    ['never listed here', false],
    ['listed here first', true],
  ])(
    'surfaces saved: false when retrying an unknown create whose view was deleted since, %s',
    async (_, listed) => {
      const f = await fixture();
      const ask = async (asked: ToolJsonObject) => {
        await f.manage.confirmation!(asked, ctx({ callId: 'c' }));
        return (await f.manage.execute(
          asked,
          ctx({ callId: 'c', confirmedAt: f.tick() }),
        )) as ToolJsonObject;
      };
      const origCreate = f.store.create.bind(f.store);
      let created: ViewInstance | undefined;
      vi.spyOn(f.store, 'create').mockImplementationOnce(
        async (input, opts) => {
          created = await origCreate(input, opts);
          throw new ViewStoreError('UNAVAILABLE', 'lost response');
        },
      );
      const lost = await ask({
        action: 'save_as',
        targetId: 'screen',
        title: 'Ephemeral Copy',
        audience: 'personal',
      });
      expect(lost).toMatchObject({ ok: false, code: 'outcome_unknown' });
      expect(created).toBeDefined();
      if (listed) {
        const { items } = await f.engine.list('orders');
        expect(items.map(item => item.id)).toContain(created!.id);
      }
      // Delete the view that had actually been created on the server before retrying.
      await f.store.delete(created!.id, created!.revision, {
        requestId: 'del-ephemeral',
      });

      const retried = await ask({
        action: 'resolve_conflict',
        conflictResolution: 'retry',
        writeId: String(lost.requestId),
      });
      expect(retried).toMatchObject({
        ok: true,
        action: 'resolve_conflict',
        resolution: 'retry',
        saved: false,
      });
    },
  );
});
