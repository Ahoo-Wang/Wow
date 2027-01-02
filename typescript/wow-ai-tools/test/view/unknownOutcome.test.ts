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
import {
  CommandClient,
  CommandFailedError,
  CommandRejectedError,
  FrameworkErrorCodes,
  type Manifest,
  readProblem,
  WowProblemError,
  WowRequestError,
} from '@ahoo-wang/wow-client';
import { ServiceRoutes } from '@ahoo-wang/wow-client/routes';
import { stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_MANIFEST } from '../client/fixtures.js';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  runWowToolWithApproval,
  type WowToolObservation,
} from '../../src/core/approval.js';
import {
  ActionInputError,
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

describe('form_submit of a custom registered FormToolHandle', () => {
  function registerCustomForm(
    submit: (options: { signal: AbortSignal }) => Promise<never>,
  ) {
    const registry = createViewToolRegistry();
    registry.registerForm({
      formId: 'custom-order-form',
      isOpen: () => true,
      snapshot: () => ({
        formId: 'custom-order-form',
        sessionId: 'sess-1',
        title: 'Create Order',
        mode: 'create',
        commandName: 'orders.order.CreateOrder',
        risk: 'confirm',
        readOnly: false,
        submitting: false,
        valid: true,
        dirty: false,
        dirtyFields: [],
        submitBlockedReason: null,
        values: { amount: 42 },
        fields: [
          {
            path: 'amount',
            label: 'Amount',
            type: 'number',
            required: true,
            visible: true,
            readOnly: false,
            disabled: false,
          },
        ],
        fieldErrors: {},
        formErrors: [],
      }),
      prefill: () => ({
        applied: [],
        rejected: [],
        skipped: [],
        valid: true,
        dirtyFields: [],
        fieldErrors: {},
        formErrors: [],
      }),
      validate: async () => [],
      submit,
    });
    let clock = 1_000;
    const tool = createFormSubmitTool({
      registry,
      policy: { enabled: true, allowedCommands: ['orders.order.CreateOrder'] },
      now: () => clock,
    });
    return {
      tool,
      tick: () => {
        clock += 10;
        return clock;
      },
    };
  }

  it.each<
    [string, (signal: AbortSignal, stop: AbortController) => Promise<never>]
  >([
    ['502 gateway rejection', () => gateway()],
    ['dropped network connection', () => dropped()],
    [
      'unstructured post-send Error',
      () => Promise.reject(new Error('socket closed after POST')),
    ],
    [
      '503 wow.storage.unavailable on a custom route form',
      () =>
        Promise.reject(
          new WowProblemError({
            type: 'urn:wow:error:wow.storage.unavailable',
            title: 'Service Unavailable',
            status: 503,
            code: 'wow.storage.unavailable',
            detail: 'Storage temporarily unavailable',
          }),
        ),
    ],
    [
      'caller abort after submit started',
      (signal, stop) => {
        setTimeout(() => stop.abort(new Error('user cancelled')));
        return cutBy({ signal });
      },
    ],
    [
      'hanging submit when caller aborts after submit started',
      (_signal, stop) => {
        setTimeout(() => stop.abort());
        return hang();
      },
    ],
  ])(
    'returns outcome_unknown without escaping confirmation executor on %s',
    async (_how, onSubmit) => {
      const stop = new AbortController();
      const { tool, tick } = registerCustomForm(({ signal }) =>
        onSubmit(signal, stop),
      );
      const events: WowToolObservation[] = [];

      const run = await runWowToolWithApproval(
        tool,
        { formId: 'custom-order-form' },
        { callId: 'custom-1', signal: stop.signal },
        {
          mode: 'review',
          now: tick,
          requestApproval: () => 'confirmed',
          observer: event => events.push(event),
        },
      );

      expect(run).toMatchObject({
        status: 'executed',
        ok: false,
        errorCode: 'outcome_unknown',
        approval: 'confirmed',
        output: {
          ok: false,
          code: 'outcome_unknown',
          hint: expect.stringContaining(
            'still shows its old state proves nothing',
          ),
        },
      });
      expect(events).toMatchObject([
        {
          toolName: 'form_submit',
          approval: 'confirmed',
          ok: false,
          errorCode: 'outcome_unknown',
        },
      ]);
    },
  );

  it('preserves `this` receiver for a class-based FormToolHandle reading instance state', async () => {
    const dispatches: number[] = [];
    class ClassOrderForm {
      readonly formId = 'class-order-form';
      private readonly values = { amount: 77 };
      isOpen() {
        return true;
      }
      snapshot() {
        return {
          formId: this.formId,
          sessionId: 'sess-class',
          title: 'Class Order',
          mode: 'create' as const,
          commandName: 'orders.order.CreateOrder',
          risk: 'confirm' as const,
          readOnly: false,
          submitting: false,
          valid: true,
          dirty: false,
          dirtyFields: [],
          submitBlockedReason: null,
          values: this.values,
          fields: [
            {
              path: 'amount',
              label: 'Amount',
              type: 'number' as const,
              required: true,
              visible: true,
              readOnly: false,
              disabled: false,
            },
          ],
          fieldErrors: {},
          formErrors: [],
        };
      }
      prefill() {
        return {
          applied: [],
          rejected: [],
          skipped: [],
          valid: true,
          dirtyFields: [],
          fieldErrors: {},
          formErrors: [],
        };
      }
      async validate() {
        return [];
      }
      async submit() {
        dispatches.push(this.values.amount);
        return { ok: true as const, commandId: 'cmd-class-1' };
      }
    }

    const registry = createViewToolRegistry();
    registry.registerForm(new ClassOrderForm());
    let clock = 1_000;
    const tool = createFormSubmitTool({
      registry,
      policy: { enabled: true, allowedCommands: ['orders.order.CreateOrder'] },
      now: () => clock,
    });
    const run = await runWowToolWithApproval(
      tool,
      { formId: 'class-order-form' },
      { callId: 'class-1', signal: new AbortController().signal },
      {
        mode: 'review',
        now: () => (clock += 10),
        requestApproval: () => 'confirmed',
      },
    );

    expect(dispatches).toEqual([77]);
    expect(run).toMatchObject({
      status: 'executed',
      ok: true,
      output: { ok: true, commandId: 'cmd-class-1' },
    });
  });

  it('preserves a cooperative bulk handle structured partial result when aborted', async () => {
    const stop = new AbortController();
    const { tool, tick } = registerCustomForm(({ signal }) => {
      return new Promise(resolve => {
        signal.addEventListener(
          'abort',
          () => {
            resolve({
              ok: false,
              code: 'aborted',
              message: 'Stopped after record o1.',
              data: { doneKeys: ['o1'], notStarted: ['o2', 'o3'] },
            } as never);
          },
          { once: true },
        );
        setTimeout(() => stop.abort());
      });
    });

    const run = await runWowToolWithApproval(
      tool,
      { formId: 'custom-order-form' },
      { callId: 'coop-abort', signal: stop.signal },
      {
        mode: 'review',
        now: tick,
        requestApproval: () => 'confirmed',
      },
    );

    expect(run).toMatchObject({
      status: 'executed',
      ok: false,
      errorCode: 'aborted',
      output: {
        ok: false,
        code: 'aborted',
        data: { doneKeys: ['o1'], notStarted: ['o2', 'o3'] },
        hint: expect.stringContaining('stopped part way'),
      },
    });
  });

  it('does not invoke submit when cancelled during asynchronous validation', async () => {
    const stop = new AbortController();
    const submitSpy = vi.fn(async () => ({ ok: true as const }));
    let validateCalls = 0;
    const registry = createViewToolRegistry();
    registry.registerForm({
      formId: 'async-val-form',
      isOpen: () => true,
      snapshot: () => ({
        formId: 'async-val-form',
        sessionId: 'sess-val',
        title: 'Create Order',
        mode: 'create',
        commandName: 'orders.order.CreateOrder',
        risk: 'confirm',
        readOnly: false,
        submitting: false,
        valid: true,
        dirty: false,
        dirtyFields: [],
        submitBlockedReason: null,
        values: { amount: 10 },
        fields: [],
        fieldErrors: {},
        formErrors: [],
      }),
      prefill: () => ({
        applied: [],
        rejected: [],
        skipped: [],
        valid: true,
        dirtyFields: [],
        fieldErrors: {},
        formErrors: [],
      }),
      validate: async () => {
        validateCalls += 1;
        // Abort during execute-phase validation (second call after precheck).
        if (validateCalls === 2) stop.abort();
        return [];
      },
      submit: submitSpy,
    });
    let clock = 1_000;
    const tool = createFormSubmitTool({
      registry,
      policy: { enabled: true, allowedCommands: ['orders.order.CreateOrder'] },
      now: () => clock,
    });
    const run = await runWowToolWithApproval(
      tool,
      { formId: 'async-val-form' },
      { callId: 'val-abort', signal: stop.signal },
      {
        mode: 'review',
        now: () => (clock += 10),
        requestApproval: () => 'confirmed',
      },
    );

    expect(submitSpy).not.toHaveBeenCalled();
    expect(run).toMatchObject({
      status: 'executed',
      ok: false,
      errorCode: 'aborted',
      output: { ok: false, code: 'aborted' },
    });
  });

  it.each<[string, (secret: string) => Error, string]>([
    [
      'plain Error',
      secret => new Error(`Host submit threw: ${secret}`),
      'outcome_unknown',
    ],
    [
      'status-bearing arbitrary Error fails closed to outcome_unknown',
      secret =>
        Object.assign(new Error(`Invalid dsn=${secret}`), { status: 400 }),
      'outcome_unknown',
    ],
    [
      'code-bearing arbitrary Error fails closed to outcome_unknown',
      secret =>
        Object.assign(new Error(`Failed for secret=${secret}`), {
          code: 'wow.command.failed',
        }),
      'outcome_unknown',
    ],
    [
      'body-less ExchangeError-shaped 403 fails closed to outcome_unknown',
      secret =>
        Object.assign(new Error(`Forbidden token=${secret}`), {
          exchange: { response: { status: 403 } },
        }),
      'outcome_unknown',
    ],
    [
      'body-less ExchangeError-shaped 400 fails closed to outcome_unknown',
      secret =>
        Object.assign(new Error(`Bad request token=${secret}`), {
          exchange: { response: { status: 400 } },
        }),
      'outcome_unknown',
    ],
    [
      'ActionInputError with nested sensitive text',
      secret => new ActionInputError(`Invalid connection dsn=${secret}`),
      'validation_failed',
    ],
    [
      'WowProblemError 400 with nested sensitive detail',
      secret =>
        new WowProblemError({
          type: 'urn:wow:error:validation',
          title: 'Bad Request',
          status: 400,
          detail: `Rejected secret=${secret}`,
        }),
      'validation_failed',
    ],
    [
      'HTTP 504 wow.command.decide-timeout',
      secret =>
        new WowProblemError({
          type: 'urn:wow:error:wow.command.decide-timeout',
          title: 'Decide Timeout',
          status: 504,
          code: 'wow.command.decide-timeout',
          detail: `Timeout detail=${secret}`,
        }),
      'failed',
    ],
    [
      'HTTP 503 wow.auth.unavailable known service refusal',
      secret =>
        new WowProblemError({
          type: 'urn:wow:error:wow.auth.unavailable',
          title: 'Auth Unavailable',
          status: 503,
          code: 'wow.auth.unavailable',
          detail: `Auth detail=${secret}`,
        }),
      'failed',
    ],
    [
      'saga-derived wow.command.failed after root commit returns outcome_unknown',
      secret =>
        new WowProblemError({
          type: 'urn:wow:error:wow.command.failed',
          title: 'Failed',
          status: 500,
          code: 'wow.command.failed',
          detail: `Derived secret=${secret}`,
          result: {
            format: 1,
            commandId: 'c-2',
            requestId: 'r-1',
            correlationId: 'c-1',
            ref: {
              type: { context: 'orders', name: 'order' },
              tenantId: 't1',
              id: 'o1',
            },
            hop: { stage: 'committed' },
            function: {
              kind: 'command',
              context: 'orders',
              processor: 'order',
              name: 'Derived',
            },
            status: 'failed',
            duplicate: false,
            error: { code: 'wow.command.failed', message: `secret=${secret}` },
            results: {},
            derived: [],
            signalTime: 1000,
          },
        }),
      'outcome_unknown',
    ],
    [
      'handled-hop wow.command.decide-timeout after commit returns outcome_unknown',
      secret =>
        new WowProblemError({
          type: 'urn:wow:error:wow.command.decide-timeout',
          title: 'Timeout',
          status: 504,
          code: 'wow.command.decide-timeout',
          detail: `Handler secret=${secret}`,
          result: {
            format: 1,
            commandId: 'c-1',
            requestId: 'r-1',
            correlationId: 'c-1',
            ref: {
              type: { context: 'orders', name: 'order' },
              tenantId: 't1',
              id: 'o1',
            },
            hop: { stage: 'handled' },
            function: {
              kind: 'command',
              context: 'orders',
              processor: 'order',
              name: 'Submit',
            },
            status: 'failed',
            duplicate: false,
            error: {
              code: 'wow.command.decide-timeout',
              message: `secret=${secret}`,
            },
            results: {},
            derived: [],
            signalTime: 1000,
          },
        }),
      'outcome_unknown',
    ],
    [
      'wrapped unsent ExchangeError with WowRequestError cause',
      secret =>
        Object.assign(new Error(`Unsent secret=${secret}`), {
          exchange: {},
          cause: new WowRequestError(`Network secret=${secret}`),
        }),
      'failed',
    ],
    [
      'wrapped unsent ExchangeError with null response and WowRequestError cause',
      secret =>
        Object.assign(new Error(`Unsent null secret=${secret}`), {
          exchange: { response: null },
          cause: new WowRequestError(`Network secret=${secret}`),
        }),
      'failed',
    ],
    [
      'plain Problem object with resultUnreadable: true returns outcome_unknown',
      secret =>
        Object.assign(new Error(`Unreadable secret=${secret}`), {
          status: 500,
          code: 'wow.command.failed',
          resultUnreadable: true,
        }),
      'outcome_unknown',
    ],
    [
      'ExchangeError 409 whose extractResult returns a saga-derived problem returns outcome_unknown',
      secret =>
        Object.assign(new Error(`Derived conflict secret=${secret}`), {
          exchange: {
            response: { status: 409 },
            extractResult: async () => ({
              type: 'urn:wow:error:orders.conflict',
              title: 'Conflict',
              status: 409,
              code: 'orders.conflict',
              detail: `secret=${secret}`,
              result: {
                format: 1,
                commandId: 'c-2',
                requestId: 'r-1',
                correlationId: 'c-1',
                ref: {
                  type: { context: 'orders', name: 'order' },
                  tenantId: 't1',
                  id: 'o1',
                },
                hop: { stage: 'committed' },
                function: {
                  kind: 'command',
                  context: 'orders',
                  processor: 'order',
                  name: 'Derived',
                },
                status: 'rejected',
                duplicate: false,
                error: { code: 'orders.conflict', message: `secret=${secret}` },
                results: {},
                derived: [],
                signalTime: 1000,
              },
            }),
          },
        }),
      'outcome_unknown',
    ],
  ])(
    'never leaks raw unstructured host exception text (%s)',
    async (_label, buildError, expectedCode) => {
      const secret = 'INTERNAL_SENSITIVE_DETAIL_SENTINEL';
      const { tool, tick } = registerCustomForm(() =>
        Promise.reject(buildError(secret)),
      );

      const run = await runWowToolWithApproval(
        tool,
        { formId: 'custom-order-form' },
        {
          callId: `redact-${expectedCode}`,
          signal: new AbortController().signal,
        },
        {
          mode: 'review',
          now: tick,
          requestApproval: () => 'confirmed',
        },
      );

      expect(run).toMatchObject({
        status: 'executed',
        ok: false,
        errorCode: expectedCode,
      });
      expect(JSON.stringify(run)).not.toContain(secret);
    },
  );

  it('bounds async rejection classification on abort when exchange.extractResult never settles', async () => {
    const controller = new AbortController();
    const { tool, tick } = registerCustomForm(() => {
      controller.abort('user_cancelled');
      return Promise.reject(
        Object.assign(new Error('aborted exchange'), {
          exchange: {
            response: { status: 409 },
            extractResult: () => new Promise(() => {}),
          },
        }),
      );
    });

    const run = await runWowToolWithApproval(
      tool,
      { formId: 'custom-order-form' },
      { callId: 'abort-hanging-classify', signal: controller.signal },
      {
        mode: 'review',
        now: tick,
        requestApproval: () => 'confirmed',
      },
    );

    expect(run).toMatchObject({
      status: 'executed',
      ok: false,
      errorCode: 'outcome_unknown',
    });
  });

  it('never escapes confirmation executor when a rejected or synchronous error has a throwing property getter', async () => {
    const makeThrowingError = () => {
      const err = new Error('transport');
      Object.defineProperty(err, 'status', {
        get() {
          throw new TypeError('cannot read response.status of undefined');
        },
      });
      return err;
    };

    const rejected = registerCustomForm(() =>
      Promise.reject(makeThrowingError()),
    );
    const runRejected = await runWowToolWithApproval(
      rejected.tool,
      { formId: 'custom-order-form' },
      { callId: 'getter-rej', signal: new AbortController().signal },
      {
        mode: 'review',
        now: rejected.tick,
        requestApproval: () => 'confirmed',
      },
    );
    expect(runRejected).toMatchObject({
      status: 'executed',
      ok: false,
      errorCode: 'outcome_unknown',
    });

    const syncThrow = registerCustomForm(() => {
      throw makeThrowingError();
    });
    const runSync = await runWowToolWithApproval(
      syncThrow.tool,
      { formId: 'custom-order-form' },
      { callId: 'getter-sync', signal: new AbortController().signal },
      {
        mode: 'review',
        now: syncThrow.tick,
        requestApproval: () => 'confirmed',
      },
    );
    expect(runSync).toMatchObject({
      status: 'executed',
      ok: false,
      errorCode: 'outcome_unknown',
    });
  });

  it.each<[string, () => Promise<never>, string]>([
    [
      'ActionInputError',
      () => Promise.reject(new ActionInputError('Amount must be positive')),
      'validation_failed',
    ],
    [
      'ActionRefusedError',
      () =>
        Promise.reject(
          Object.assign(new Error('refused'), {
            name: 'ActionRefusedError',
            reason: 'Insufficient balance',
          }),
        ),
      'rejected',
    ],
    [
      'CommandRejectedError',
      () =>
        Promise.reject(
          new CommandRejectedError({
            format: 1,
            commandId: 'c1',
            requestId: 'r1',
            correlationId: 'c1',
            ref: {
              type: { context: 'orders', name: 'order' },
              tenantId: 't1',
              id: 'o1',
            },
            hop: { stage: 'committed' },
            function: {
              kind: 'command',
              context: 'orders',
              processor: 'order',
              name: 'CreateOrder',
            },
            status: 'rejected',
            duplicate: false,
            error: { code: 'orders.invalid', message: 'Invalid amount' },
            results: {},
            derived: [],
            signalTime: 1000,
          }),
        ),
      'rejected',
    ],
    [
      'CommandFailedError',
      () =>
        Promise.reject(
          new CommandFailedError({
            format: 1,
            commandId: 'c1',
            requestId: 'r1',
            correlationId: 'c1',
            ref: {
              type: { context: 'orders', name: 'order' },
              tenantId: 't1',
              id: 'o1',
            },
            hop: { stage: 'committed' },
            function: {
              kind: 'command',
              context: 'orders',
              processor: 'order',
              name: 'CreateOrder',
            },
            status: 'failed',
            duplicate: false,
            error: { code: 'wow.command.failed', message: 'Command failed' },
            results: {},
            derived: [],
            signalTime: 1000,
          }),
        ),
      'failed',
    ],
    [
      'HTTP 400 WowProblemError',
      () =>
        Promise.reject(
          new WowProblemError({
            type: 'urn:wow:error:wow.command.invalid',
            title: 'Bad Request',
            status: 400,
            code: 'wow.command.invalid',
            detail: 'Invalid field',
          }),
        ),
      'validation_failed',
    ],
    [
      'HTTP 403 WowProblemError',
      () =>
        Promise.reject(
          new WowProblemError({
            type: 'urn:wow:error:wow.command.forbidden',
            title: 'Forbidden',
            status: 403,
            code: 'wow.command.forbidden',
            detail: 'Not permitted',
          }),
        ),
      'forbidden',
    ],
    [
      'HTTP 404 WowProblemError',
      () =>
        Promise.reject(
          new WowProblemError({
            type: 'urn:wow:error:wow.aggregate.not-found',
            title: 'Not Found',
            status: 404,
            code: 'wow.aggregate.not-found',
            detail: 'Order not found',
          }),
        ),
      'not_found',
    ],
    [
      'HTTP 409 WowProblemError',
      () =>
        Promise.reject(
          new WowProblemError({
            type: 'urn:wow:error:wow.aggregate.version-mismatch',
            title: 'Conflict',
            status: 409,
            code: 'wow.aggregate.version-mismatch',
            detail: 'Version conflict',
          }),
        ),
      'conflict',
    ],
    [
      'HTTP 422 WowProblemError',
      () =>
        Promise.reject(
          new WowProblemError({
            type: 'urn:wow:error:orders.rule',
            title: 'Unprocessable',
            status: 422,
            code: 'orders.rule',
            detail: 'Rule violated',
          }),
        ),
      'rejected',
    ],
    [
      'HTTP 500 wow.command.failed WowProblemError',
      () =>
        Promise.reject(
          new WowProblemError({
            type: 'urn:wow:error:wow.command.failed',
            title: 'Command Failed',
            status: 500,
            code: 'wow.command.failed',
            detail: 'Decide failed without committing',
          }),
        ),
      'failed',
    ],
    [
      'unsent WowRequestError',
      () => Promise.reject(new WowRequestError('Invalid client body')),
      'failed',
    ],
  ])(
    'preserves known refusal or unsent classification on %s',
    async (_how, onSubmit, expectedCode) => {
      const { tool, tick } = registerCustomForm(() => onSubmit());
      const run = await runWowToolWithApproval(
        tool,
        { formId: 'custom-order-form' },
        { callId: 'custom-2', signal: new AbortController().signal },
        {
          mode: 'review',
          now: tick,
          requestApproval: () => 'confirmed',
        },
      );

      expect(run).toMatchObject({
        status: 'executed',
        ok: false,
        errorCode: expectedCode,
        output: {
          ok: false,
          code: expectedCode,
        },
      });
    },
  );

  it('bounds synchronous throwing exchange errors with a hanging extractResult under the abort grace window', async () => {
    const stop = new AbortController();
    const { tool, tick } = registerCustomForm(() => {
      throw Object.assign(new Error('sync exchange failure'), {
        exchange: {
          response: { status: 409 },
          extractResult: () => {
            queueMicrotask(() => stop.abort(new Error('user cancelled')));
            return new Promise<never>(() => {});
          },
        },
      });
    });

    const run = await runWowToolWithApproval(
      tool,
      { formId: 'custom-order-form' },
      { callId: 'custom-sync-hang', signal: stop.signal },
      {
        mode: 'review',
        now: tick,
        requestApproval: () => 'confirmed',
      },
    );
    expect(run).toMatchObject({
      status: 'executed',
      ok: false,
      errorCode: 'outcome_unknown',
      output: {
        ok: false,
        code: 'outcome_unknown',
      },
    });
  });

  const completeRefusedResult = (overrides: Record<string, unknown> = {}) => ({
    format: 1,
    commandId: 'c-2',
    requestId: 'r-1',
    correlationId: 'c-1',
    ref: {
      type: { context: 'orders', name: 'order' },
      tenantId: 't1',
      id: 'o-1',
    },
    version: 1,
    status: 'rejected',
    hop: { stage: 'committed' },
    function: {
      kind: 'command',
      context: 'orders',
      processor: 'order',
      name: 'ApproveOrder',
    },
    derived: [],
    signalTime: 1000,
    duplicate: false,
    results: {},
    error: { code: 'orders.conflict', message: 'derived conflict' },
    ...overrides,
  });

  const derivedConflictProblem = (overrides: Record<string, unknown> = {}) => ({
    type: 'urn:wow:error:orders.conflict',
    title: 'Conflict',
    status: 409,
    code: 'orders.conflict',
    result: completeRefusedResult(overrides),
  });

  it('control: a canonical root-command WowProblemError (correlationId === commandId) stays conflict while non-canonical wrappers fail closed to outcome_unknown', async () => {
    const rootProblem = derivedConflictProblem({
      commandId: 'c-1',
      correlationId: 'c-1',
    });
    const canonicalRun = await (async () => {
      const { tool, tick } = registerCustomForm(() =>
        Promise.reject(new WowProblemError(rootProblem as never)),
      );
      return runWowToolWithApproval(
        tool,
        { formId: 'custom-order-form' },
        {
          callId: 'custom-root-canonical',
          signal: new AbortController().signal,
        },
        { mode: 'review', now: tick, requestApproval: () => 'confirmed' },
      );
    })();
    expect(canonicalRun).toMatchObject({
      status: 'executed',
      ok: false,
      errorCode: 'conflict',
      output: { ok: false, code: 'conflict' },
    });

    const nonCanonicalCases: Array<() => Promise<never>> = [
      () =>
        Promise.reject(
          Object.assign(new Error('Root wrapper'), {
            status: 409,
            code: 'orders.conflict',
            problem: rootProblem,
          }),
        ),
      () =>
        Promise.reject(
          Object.assign(new Error('Root cause wrapper'), {
            status: 409,
            cause: Object.assign(new Error('inner'), { problem: rootProblem }),
          }),
        ),
      () =>
        Promise.reject(
          new Response(JSON.stringify(rootProblem), { status: 409 }),
        ),
    ];

    for (const onSubmit of nonCanonicalCases) {
      const { tool, tick } = registerCustomForm(() => onSubmit());
      const run = await runWowToolWithApproval(
        tool,
        { formId: 'custom-order-form' },
        { callId: 'custom-root-wrapper', signal: new AbortController().signal },
        { mode: 'review', now: tick, requestApproval: () => 'confirmed' },
      );
      expect(run).toMatchObject({
        status: 'executed',
        ok: false,
        errorCode: 'outcome_unknown',
        output: { ok: false, code: 'outcome_unknown' },
      });
    }
  });

  it.each<[string, () => Promise<never>]>([
    [
      'outer 409 status/code wrapping a nested problem with a rejected derived command',
      () =>
        Promise.reject(
          Object.assign(new Error('Conflict wrapper'), {
            status: 409,
            code: 'orders.conflict',
            problem: derivedConflictProblem(),
          }),
        ),
    ],
    [
      'outer 409 status/code wrapping an exchange with a rejected derived command',
      () =>
        Promise.reject(
          Object.assign(new Error('Exchange wrapper'), {
            status: 409,
            code: 'orders.conflict',
            exchange: {
              response: { status: 409 },
              extractResult: () => Promise.resolve(derivedConflictProblem()),
            },
          }),
        ),
    ],
    [
      'outer 409 without code whose cause is an ExchangeError carrying a derived command rejection',
      () =>
        Promise.reject(
          Object.assign(new Error('Submit failed'), {
            status: 409,
            cause: Object.assign(new Error('ExchangeError'), {
              exchange: {
                response: new Response(
                  JSON.stringify(derivedConflictProblem()),
                  { status: 409 },
                ),
              },
            }),
          }),
        ),
    ],
    [
      'outer 409 with code whose cause is a status-validation wrapper carrying a derived command problem',
      () =>
        Promise.reject(
          Object.assign(new Error('Submit failed'), {
            status: 409,
            code: 'orders.conflict',
            cause: Object.assign(new Error('HttpStatusValidationError'), {
              problem: derivedConflictProblem(),
            }),
          }),
        ),
    ],
    [
      'outer 409 with code whose cause is an ExchangeError with a truncated JSON body',
      () =>
        Promise.reject(
          Object.assign(new Error('Submit failed'), {
            status: 409,
            code: 'orders.conflict',
            cause: Object.assign(new Error('ExchangeError'), {
              exchange: {
                response: new Response('{"status":409,"result":', {
                  status: 409,
                  headers: { 'content-type': 'application/problem+json' },
                }),
              },
            }),
          }),
        ),
    ],
    [
      'outer 409 with code wrapping a cross-copy WowProblemError two causes deep',
      () =>
        Promise.reject(
          Object.assign(new Error('Outer'), {
            status: 409,
            code: 'orders.conflict',
            cause: Object.assign(new Error('Middle'), {
              cause: Object.assign(new Error('CrossCopy'), {
                name: 'WowProblemError',
                status: 503,
                code: 'wow.command.unknown',
              }),
            }),
          }),
        ),
    ],
    [
      'directly thrown 409 Response carrying a derived command rejection',
      () =>
        Promise.reject(
          new Response(JSON.stringify(derivedConflictProblem()), {
            status: 409,
          }),
        ),
    ],
    [
      'directly thrown 409 Response carrying truncated JSON',
      () =>
        Promise.reject(
          new Response('{"status":409,"result":', {
            status: 409,
            headers: { 'content-type': 'application/problem+json' },
          }),
        ),
    ],
    [
      'exchange whose extractResult yields a 409 Response with a derived command rejection',
      () =>
        Promise.reject(
          Object.assign(new Error('Response exchange'), {
            status: 409,
            exchange: {
              extractResult: () =>
                Promise.resolve(
                  new Response(JSON.stringify(derivedConflictProblem()), {
                    status: 409,
                  }),
                ),
            },
          }),
        ),
    ],
    [
      'exchange returning a raw 409 problem whose nested result has an unsupported format',
      () =>
        Promise.reject(
          Object.assign(new Error('Unsupported format'), {
            exchange: {
              response: { status: 409 },
              extractResult: () =>
                Promise.resolve(
                  derivedConflictProblem({
                    format: 99,
                    commandId: 'c-1',
                    correlationId: 'c-1',
                  }),
                ),
            },
          }),
        ),
    ],
    [
      'constructed WowProblemError carrying a 409 problem with an unsupported result format',
      () =>
        Promise.reject(
          new WowProblemError(
            derivedConflictProblem({
              format: 99,
              commandId: 'c-1',
              correlationId: 'c-1',
            }) as never,
          ),
        ),
    ],
    [
      'plain problem object carrying a 409 problem with an unsupported result format',
      () =>
        Promise.reject(
          derivedConflictProblem({
            format: 99,
            commandId: 'c-1',
            correlationId: 'c-1',
          }),
        ),
    ],
    [
      'dropped request reported as status 0 with a transport error code',
      () =>
        Promise.reject(
          Object.assign(new Error('Connection reset'), {
            status: 0,
            code: 'ECONNRESET',
          }),
        ),
    ],
    [
      'HTTP 408 timeout without a command refusal result',
      () =>
        Promise.reject(
          new WowProblemError({
            type: 'about:blank',
            title: 'Request Timeout',
            status: 408,
          }),
        ),
    ],
    [
      'exchange with a truncated JSON 409 Response body',
      () =>
        Promise.reject(
          Object.assign(new Error('Truncated 409'), {
            exchange: {
              response: new Response('{"status":409,"result":', {
                status: 409,
                headers: { 'content-type': 'application/problem+json' },
              }),
            },
          }),
        ),
    ],
    [
      'exchange with an already-consumed Response and no extractResult fallback',
      async () => {
        const consumed = new Response(
          JSON.stringify({ status: 409, code: 'orders.conflict' }),
          { status: 409 },
        );
        await consumed.text();
        throw Object.assign(new Error('Consumed 409'), {
          status: 409,
          exchange: { response: consumed },
        });
      },
    ],
    [
      'exchange with an already-consumed Response whose extractResult returns a non-problem object',
      async () => {
        const consumed = new Response(
          JSON.stringify({ status: 409, code: 'orders.conflict' }),
          { status: 409 },
        );
        await consumed.text();
        throw Object.assign(new Error('Consumed 409 with exchange object'), {
          status: 409,
          exchange: {
            response: consumed,
            extractResult: () => Promise.resolve({ request: {} }),
          },
        });
      },
    ],
  ])(
    'maps %s to outcome_unknown instead of a definitive refusal',
    async (_how, onSubmit) => {
      const { tool, tick } = registerCustomForm(() => onSubmit());
      const run = await runWowToolWithApproval(
        tool,
        { formId: 'custom-order-form' },
        { callId: 'custom-edge', signal: new AbortController().signal },
        {
          mode: 'review',
          now: tick,
          requestApproval: () => 'confirmed',
        },
      );

      expect(run).toMatchObject({
        status: 'executed',
        ok: false,
        errorCode: 'outcome_unknown',
        output: {
          ok: false,
          code: 'outcome_unknown',
        },
      });
    },
  );

  it('recognizes a wrapped unsent WowRequestError before calling exchange.extractResult', async () => {
    const extractResult = vi.fn(() => Promise.reject(new Error('no response')));
    const { tool, tick } = registerCustomForm(() =>
      Promise.reject(
        Object.assign(new Error('Exchange failed before dispatch'), {
          cause: new WowRequestError('Invalid request payload'),
          exchange: {
            response: undefined,
            extractResult,
          },
        }),
      ),
    );

    const run = await runWowToolWithApproval(
      tool,
      { formId: 'custom-order-form' },
      {
        callId: 'custom-unsent-extractor',
        signal: new AbortController().signal,
      },
      { mode: 'review', now: tick, requestApproval: () => 'confirmed' },
    );

    expect(extractResult).not.toHaveBeenCalled();
    expect(run).toMatchObject({
      status: 'executed',
      ok: false,
      errorCode: 'failed',
      output: {
        ok: false,
        code: 'failed',
        message: 'The form submission failed before it was sent.',
      },
    });
  });

  it('fails closed to outcome_unknown for raw Response, extractResult, and attached error.response objects (canonical errors only)', async () => {
    const cleanBody = JSON.stringify({
      type: 'urn:wow:error:orders.conflict',
      title: 'Conflict',
      status: 409,
      code: 'orders.conflict',
      detail: 'Version mismatch',
    });
    const rawCases: Array<[string, () => Promise<never>]> = [
      [
        'directly thrown 409 Response',
        () => Promise.reject(new Response(cleanBody, { status: 409 })),
      ],
      [
        'exchange with extractResult returning 409 Response',
        () =>
          Promise.reject(
            Object.assign(new Error('Clean 409'), {
              exchange: {
                extractResult: () =>
                  Promise.resolve(new Response(cleanBody, { status: 409 })),
              },
            }),
          ),
      ],
      [
        'Error with attached 409 Response',
        () =>
          Promise.reject(
            Object.assign(new Error('HTTP 409'), {
              status: 409,
              response: new Response(cleanBody, { status: 409 }),
            }),
          ),
      ],
      [
        'attached 409 Response with derived command rejection',
        () =>
          Promise.reject(
            Object.assign(new Error('HTTP 409'), {
              status: 409,
              response: new Response(JSON.stringify(derivedConflictProblem()), {
                status: 409,
              }),
            }),
          ),
      ],
      [
        'attached 409 Response with truncated JSON body',
        () =>
          Promise.reject(
            Object.assign(new Error('HTTP 409'), {
              status: 409,
              response: new Response('{"status":409,"result":', {
                status: 409,
                headers: { 'content-type': 'application/problem+json' },
              }),
            }),
          ),
      ],
      [
        'attached already-consumed 409 Response',
        async () => {
          const consumed = new Response(cleanBody, { status: 409 });
          await consumed.text();
          throw Object.assign(new Error('HTTP 409'), {
            status: 409,
            response: consumed,
          });
        },
      ],
      [
        'Axios-style error with non-Response response.data carrying a derived rejection',
        () =>
          Promise.reject(
            Object.assign(new Error('Request failed with status code 409'), {
              name: 'AxiosError',
              status: 409,
              code: 'ERR_BAD_REQUEST',
              response: { status: 409, data: derivedConflictProblem() },
            }),
          ),
      ],
      [
        'root plain 409 derived problem carrying an HTTP adapter cause',
        () =>
          Promise.reject(
            Object.assign(derivedConflictProblem(), {
              cause: { status: 409, code: 'ERR_BAD_REQUEST' },
            }),
          ),
      ],
      [
        'outer 409 wrapper carrying a code-less 502 gateway problem as cause',
        () =>
          Promise.reject(
            Object.assign(new Error('Outer 409'), {
              status: 409,
              code: 'orders.conflict',
              cause: {
                type: 'about:blank',
                title: 'Bad Gateway',
                status: 502,
              },
            }),
          ),
      ],
      [
        'exchange extractResult returning an object with nested derived problem',
        () =>
          Promise.reject(
            Object.assign(new Error('Extracted nested'), {
              exchange: {
                response: { status: 409 },
                extractResult: () =>
                  Promise.resolve({
                    status: 409,
                    problem: derivedConflictProblem(),
                  }),
              },
            }),
          ),
      ],
    ];

    for (const [label, onSubmit] of rawCases) {
      const { tool, tick } = registerCustomForm(() => onSubmit());
      const run = await runWowToolWithApproval(
        tool,
        { formId: 'custom-order-form' },
        {
          callId: 'custom-attached-unknown',
          signal: new AbortController().signal,
        },
        { mode: 'review', now: tick, requestApproval: () => 'confirmed' },
      );
      expect(run, label).toMatchObject({
        status: 'executed',
        ok: false,
        errorCode: 'outcome_unknown',
        output: { ok: false, code: 'outcome_unknown' },
      });
    }
  });

  it('never inherits another command refusal from an AbortError cause when cancelled', async () => {
    const otherRefusal = new WowProblemError({
      type: 'urn:wow:error:wow.command.request-voided',
      title: 'Voided',
      status: 409,
      code: 'wow.command.request-voided',
    });
    const controller = new AbortController();
    const { tool, tick } = registerCustomForm(({ signal }) => {
      controller.abort(otherRefusal);
      const abortErr = Object.assign(new Error('Aborted'), {
        name: 'AbortError',
        cause: signal.reason,
      });
      return Promise.reject(abortErr);
    });

    const run = await runWowToolWithApproval(
      tool,
      { formId: 'custom-order-form' },
      { callId: 'custom-abort-cause', signal: controller.signal },
      { mode: 'review', now: tick, requestApproval: () => 'confirmed' },
    );
    expect(run).toMatchObject({
      status: 'executed',
      ok: false,
      errorCode: 'outcome_unknown',
      output: { ok: false, code: 'outcome_unknown' },
    });
  });

  it('preserves CommandRejectedError code when carrying its 409 problem and direct WowRequestError with exchange metadata', async () => {
    const rejectedWithProblem = new CommandRejectedError(
      completeRefusedResult({
        commandId: 'c-1',
        correlationId: 'c-1',
      }) as never,
      {
        problem: derivedConflictProblem({
          commandId: 'c-1',
          correlationId: 'c-1',
        }) as never,
      },
    );
    const rejRun = await (async () => {
      const { tool, tick } = registerCustomForm(() =>
        Promise.reject(rejectedWithProblem),
      );
      return runWowToolWithApproval(
        tool,
        { formId: 'custom-order-form' },
        {
          callId: 'custom-rej-with-problem',
          signal: new AbortController().signal,
        },
        { mode: 'review', now: tick, requestApproval: () => 'confirmed' },
      );
    })();
    expect(rejRun).toMatchObject({
      status: 'executed',
      ok: false,
      errorCode: 'rejected',
      output: { ok: false, code: 'rejected' },
    });

    const extractResult = vi.fn(() => Promise.reject(new Error('No response')));
    const directUnsent = Object.assign(new WowRequestError('Invalid request'), {
      exchange: { response: undefined, extractResult },
    });
    const unsentRun = await (async () => {
      const { tool, tick } = registerCustomForm(() =>
        Promise.reject(directUnsent),
      );
      return runWowToolWithApproval(
        tool,
        { formId: 'custom-order-form' },
        {
          callId: 'custom-direct-unsent',
          signal: new AbortController().signal,
        },
        { mode: 'review', now: tick, requestApproval: () => 'confirmed' },
      );
    })();
    expect(extractResult).not.toHaveBeenCalled();
    expect(unsentRun).toMatchObject({
      status: 'executed',
      ok: false,
      errorCode: 'failed',
      output: {
        ok: false,
        code: 'failed',
        message: 'The form submission failed before it was sent.',
      },
    });
  });

  it('keeps post-send sentFailure (Error with WowRequestError cause), nested serialized responses, canonical wrappers over derived rejections, transport status precedence, and title-less cause problems as outcome_unknown', async () => {
    const cleanConflict = {
      type: 'urn:wow:error:orders.conflict',
      title: 'Conflict',
      status: 409,
    };
    const serializedEnvelope = JSON.stringify({
      status: 409,
      problem: derivedConflictProblem(),
    });
    const derivedRejection = new CommandRejectedError(
      completeRefusedResult() as never,
    );

    const unknownCases: Array<[string, () => Promise<never>]> = [
      [
        'sentFailure Error carrying a WowRequestError as its cause',
        () =>
          Promise.reject(
            Object.assign(new Error('Signed out.'), {
              cause: new WowRequestError('Signed out.'),
            }),
          ),
      ],
      [
        'directly thrown Response containing a serialized nested derived problem',
        () => Promise.reject(new Response(serializedEnvelope, { status: 409 })),
      ],
      [
        'attached error.response containing a serialized nested derived problem',
        () =>
          Promise.reject(
            Object.assign(new Error('HTTP 409'), {
              status: 409,
              response: new Response(serializedEnvelope, { status: 409 }),
            }),
          ),
      ],
      [
        'exchange.response containing a serialized nested derived problem',
        () =>
          Promise.reject(
            Object.assign(new Error('Exchange 409'), {
              exchange: {
                response: new Response(serializedEnvelope, { status: 409 }),
              },
            }),
          ),
      ],
      [
        'WowProblemError 409 wrapping a derived CommandRejectedError in cause',
        () =>
          Promise.reject(
            new WowProblemError(
              { type: 'about:blank', title: 'Conflict', status: 409 },
              { cause: derivedRejection },
            ),
          ),
      ],
      [
        'ActionInputError wrapping a derived CommandRejectedError in cause',
        () =>
          Promise.reject(
            Object.assign(new ActionInputError('Invalid input'), {
              cause: derivedRejection,
            }),
          ),
      ],
      [
        'exchange with HTTP 502 transport status overriding embedded 409 nested problem',
        () =>
          Promise.reject(
            Object.assign(new Error('Gateway 502'), {
              exchange: {
                response: { status: 502 },
                extractResult: () =>
                  Promise.resolve({
                    problem: {
                      type: 'about:blank',
                      title: 'Conflict',
                      status: 409,
                    },
                  }),
              },
            }),
          ),
      ],
      [
        'outer 409 problem competing with a title-less code-only 503 wow.command.unknown cause',
        () =>
          Promise.reject(
            Object.assign(new Error('Wrapped conflict'), {
              problem: cleanConflict,
              cause: { status: 503, code: 'wow.command.unknown' },
            }),
          ),
      ],
      [
        'outer 409 problem competing with a title-less type-only 503 wow.command.unknown cause',
        () =>
          Promise.reject(
            Object.assign(new Error('Wrapped conflict'), {
              problem: cleanConflict,
              cause: {
                status: 503,
                type: 'urn:wow:error:wow.command.unknown',
              },
            }),
          ),
      ],
    ];

    for (const [label, onSubmit] of unknownCases) {
      const { tool, tick } = registerCustomForm(() => onSubmit());
      const run = await runWowToolWithApproval(
        tool,
        { formId: 'custom-order-form' },
        {
          callId: 'custom-non-canonical-unknown',
          signal: new AbortController().signal,
        },
        { mode: 'review', now: tick, requestApproval: () => 'confirmed' },
      );
      expect(run, label).toMatchObject({
        status: 'executed',
        ok: false,
        errorCode: 'outcome_unknown',
        output: { ok: false, code: 'outcome_unknown' },
      });
    }

    // Non-canonical extracted envelopes and non-canonical exchange.error wrappers fail closed to outcome_unknown.
    for (const [label, onSubmit] of [
      [
        'extracted nested problem without status',
        () =>
          Promise.reject(
            Object.assign(new Error('Nested without status'), {
              exchange: {
                response: { status: 409 },
                extractResult: () =>
                  Promise.resolve({
                    problem: {
                      type: 'urn:wow:error:orders.conflict',
                      title: 'Conflict',
                    },
                  }),
              },
            }),
          ),
      ],
      [
        'empty exchange with exchange.error',
        () =>
          Promise.reject({
            exchange: {
              error: new WowProblemError({
                type: 'about:blank',
                title: 'Forbidden',
                status: 403,
              }),
            },
          }),
      ],
      [
        'plain Error carrying ViewStoreError({ storage: true }) as cause',
        () =>
          Promise.reject(
            Object.assign(new Error('Post-submit snapshot save failed'), {
              cause: new ViewStoreError('UNAVAILABLE', 'quota', {
                storage: true,
              }),
            }),
          ),
      ],
      [
        'ActionInputError carrying a TimeoutError cause',
        () =>
          Promise.reject(
            Object.assign(new ActionInputError('Invalid'), {
              cause: Object.assign(new Error('Timed out'), {
                name: 'TimeoutError',
              }),
            }),
          ),
      ],
      [
        'ActionInputError carrying a FetchTimeoutError cause',
        () =>
          Promise.reject(
            Object.assign(new ActionInputError('Invalid'), {
              cause: Object.assign(new Error('Timed out'), {
                name: 'FetchTimeoutError',
              }),
            }),
          ),
      ],
      [
        'WowProblemError 409 produced by readProblem with a derived rejection in its problem extension',
        async () => {
          const problem = await readProblem(
            new Response(
              JSON.stringify({
                status: 409,
                problem: derivedConflictProblem(),
              }),
              { status: 409 },
            ),
          );
          throw new WowProblemError(problem);
        },
      ],
      [
        'WowProblemError 409 carrying a raw derived command result as cause',
        () =>
          Promise.reject(
            new WowProblemError(
              { type: 'about:blank', title: 'Conflict', status: 409 },
              { cause: completeRefusedResult() },
            ),
          ),
      ],
    ] as Array<[string, () => Promise<never>]>) {
      const { tool, tick } = registerCustomForm(() => onSubmit());
      const run = await runWowToolWithApproval(
        tool,
        { formId: 'custom-order-form' },
        {
          callId: 'custom-allowlist-unknown',
          signal: new AbortController().signal,
        },
        { mode: 'review', now: tick, requestApproval: () => 'confirmed' },
      );
      expect(run, label).toMatchObject({
        status: 'executed',
        ok: false,
        errorCode: 'outcome_unknown',
        output: { ok: false, code: 'outcome_unknown' },
      });
    }
  });

  it('never reads a response body rejected after grace expiry, keeps abort-reason WowRequestError unknown, preserves domain string extensions, and preserves real CommandClient refusals', async () => {
    // 1. Response-like 409 rejected after grace expiry: text() is never called.
    const lateText = vi.fn(() => Promise.resolve('{}'));
    let rejectLate: (err: unknown) => void = () => {};
    const abortAfterGrace = new AbortController();
    const { tool: lateTool, tick: lateTick } = registerCustomForm(
      () =>
        new Promise<never>((_resolve, reject) => {
          rejectLate = reject;
          queueMicrotask(() => abortAfterGrace.abort(new Error('cancelled')));
        }),
    );
    const lateRun = await runWowToolWithApproval(
      lateTool,
      { formId: 'custom-order-form' },
      { callId: 'custom-late-resp', signal: abortAfterGrace.signal },
      { mode: 'review', now: lateTick, requestApproval: () => 'confirmed' },
    );
    rejectLate({ status: 409, text: lateText });
    await new Promise(resolve => setTimeout(resolve, 10));
    expect(lateRun).toMatchObject({
      status: 'executed',
      ok: false,
      errorCode: 'outcome_unknown',
    });
    expect(lateText).not.toHaveBeenCalled();

    // 2. Exchange wrapper whose WowRequestError cause IS the abort reason stays outcome_unknown.
    const abortWithReq = new AbortController();
    const abortReqErr = new WowRequestError('Aborted');
    const { tool: abortReqTool, tick: abortReqTick } = registerCustomForm(
      () => {
        abortWithReq.abort(abortReqErr);
        return Promise.reject(
          Object.assign(new Error('Aborted exchange'), {
            cause: abortReqErr,
            exchange: { response: undefined },
          }),
        );
      },
    );
    const abortReqRun = await runWowToolWithApproval(
      abortReqTool,
      { formId: 'custom-order-form' },
      { callId: 'custom-abort-req-cause', signal: abortWithReq.signal },
      { mode: 'review', now: abortReqTick, requestApproval: () => 'confirmed' },
    );
    expect(abortReqRun).toMatchObject({
      status: 'executed',
      ok: false,
      errorCode: 'outcome_unknown',
    });

    // 3. CommandRejectedError with domain string extension { cause: 'OUT_OF_STOCK' } stays rejected.
    const domainExtRejected = new CommandRejectedError(
      completeRefusedResult({
        commandId: 'c-1',
        correlationId: 'c-1',
      }) as never,
      {
        problem: {
          ...derivedConflictProblem({
            commandId: 'c-1',
            correlationId: 'c-1',
          }),
          extensions: { cause: 'OUT_OF_STOCK' },
        } as never,
      },
    );
    const { tool: extTool, tick: extTick } = registerCustomForm(() =>
      Promise.reject(domainExtRejected),
    );
    const extRun = await runWowToolWithApproval(
      extTool,
      { formId: 'custom-order-form' },
      { callId: 'custom-domain-ext', signal: new AbortController().signal },
      { mode: 'review', now: extTick, requestApproval: () => 'confirmed' },
    );
    expect(extRun).toMatchObject({
      status: 'executed',
      ok: false,
      errorCode: 'rejected',
      output: { ok: false, code: 'rejected' },
    });

    // 4. Real CommandClient refusals (409 rejected result, 500 wow.command.failed, Manifest 403)
    // keep their exact refusal codes even though wow-client attaches WowProblemError / sanitized causes.
    const cmdCases: Array<[string, () => Response, string, boolean]> = [
      [
        'real CommandClient 409 rejected result',
        () =>
          new Response(
            JSON.stringify(
              derivedConflictProblem({
                commandId: 'c-1',
                correlationId: 'c-1',
              }),
            ),
            {
              status: 409,
              headers: { 'content-type': 'application/problem+json' },
            },
          ),
        'rejected',
        true,
      ],
      [
        'real CommandClient 500 wow.command.failed',
        () =>
          new Response(
            JSON.stringify({
              type: 'urn:wow:error:wow.command.failed',
              title: 'Command Failed',
              status: 500,
              code: 'wow.command.failed',
              detail: 'Decide threw',
            }),
            {
              status: 500,
              headers: { 'content-type': 'application/problem+json' },
            },
          ),
        'failed',
        true,
      ],
      [
        'real CommandClient Manifest 403',
        () =>
          new Response(
            JSON.stringify({
              type: 'urn:wow:error:wow.command.forbidden',
              title: 'Forbidden',
              status: 403,
              code: 'wow.command.forbidden',
            }),
            {
              status: 403,
              headers: { 'content-type': 'application/problem+json' },
            },
          ),
        'forbidden',
        false,
      ],
    ];
    for (const [label, respond, expectedCode, withManifest] of cmdCases) {
      const stub = stubFetch(() => respond());
      try {
        const client = new CommandClient(
          { fetcher: testFetcher() },
          withManifest
            ? { manifest: TEST_MANIFEST as unknown as Manifest }
            : undefined,
        );
        const { tool, tick } = registerCustomForm(async ({ signal }) => {
          await client.wait({
            command: 'crm.customer.UpdateCustomer',
            aggregateId: 'cust-1',
            body: { name: 'Acme' },
            signal,
          });
          throw new Error('expected rejection');
        });
        const run = await runWowToolWithApproval(
          tool,
          { formId: 'custom-order-form' },
          { callId: 'custom-real-cmd', signal: new AbortController().signal },
          { mode: 'review', now: tick, requestApproval: () => 'confirmed' },
        );
        expect(run, label).toMatchObject({
          status: 'executed',
          ok: false,
          errorCode: expectedCode,
          output: { ok: false, code: expectedCode },
        });
      } finally {
        stub.fetchMock.mockRestore();
      }
    }
  });

  it('handles real ServiceRoutes.call post-204 observer WowRequestError as outcome_unknown and real CommandClient manifest-503 markUnsent as failed', async () => {
    const stub = stubFetch(request => {
      if (request.url.endsWith('/wow/manifest')) {
        return new Response('Bad Gateway', { status: 503 });
      }
      return new Response(null, {
        status: 204,
        headers: { 'Wow-Freshness': 'current' },
      });
    });
    try {
      const routes = new ServiceRoutes(
        { fetcher: testFetcher() },
        { manifest: TEST_MANIFEST as unknown as Manifest },
      );
      const { tool: routeTool, tick: routeTick } = registerCustomForm(
        async ({ signal }) => {
          await routes.call(
            'crm',
            'syncWebhook',
            { body: { target: 'x' } },
            {
              signal,
              onFreshness: () => {
                throw new WowRequestError('Signed out.');
              },
            },
          );
          throw new Error('expected rejection');
        },
      );
      const routeRun = await runWowToolWithApproval(
        routeTool,
        { formId: 'custom-order-form' },
        { callId: 'custom-real-route', signal: new AbortController().signal },
        { mode: 'review', now: routeTick, requestApproval: () => 'confirmed' },
      );
      expect(routeRun).toMatchObject({
        status: 'executed',
        ok: false,
        errorCode: 'outcome_unknown',
        output: { ok: false, code: 'outcome_unknown' },
      });

      const cmdClient = new CommandClient({ fetcher: testFetcher() });
      const { tool: cmdTool, tick: cmdTick } = registerCustomForm(
        async ({ signal }) => {
          await cmdClient.wait({
            command: 'crm.customer.UpdateCustomer',
            aggregateId: 'cust-1',
            body: { name: 'Acme' },
            signal,
          });
          throw new Error('expected rejection');
        },
      );
      const cmdRun = await runWowToolWithApproval(
        cmdTool,
        { formId: 'custom-order-form' },
        {
          callId: 'custom-real-manifest',
          signal: new AbortController().signal,
        },
        { mode: 'review', now: cmdTick, requestApproval: () => 'confirmed' },
      );
      expect(cmdRun).toMatchObject({
        status: 'executed',
        ok: false,
        errorCode: 'failed',
        output: { ok: false, code: 'failed' },
      });
    } finally {
      stub.fetchMock.mockRestore();
    }
  });

  it('rejects normalized object extensions, unconfirmed transport causes, foreign attachments on action/canonical errors, and name-only spoofs', async () => {
    const responseEnvelopeProblem = await readProblem(
      new Response(
        JSON.stringify({
          status: 409,
          response: { status: 409, data: derivedConflictProblem() },
        }),
        { status: 409 },
      ),
    );
    const errorEnvelopeProblem = await readProblem(
      new Response(
        JSON.stringify({
          status: 409,
          error: derivedConflictProblem(),
        }),
        { status: 409 },
      ),
    );
    const extractor = vi.fn(() => Promise.resolve({ status: 409 }));

    const mustBeUnknown: Array<[string, () => Promise<never>]> = [
      [
        'readProblem-normalized 409 carrying nested response object extension',
        () => Promise.reject(new WowProblemError(responseEnvelopeProblem)),
      ],
      [
        'readProblem-normalized 409 carrying nested error object extension',
        () => Promise.reject(new WowProblemError(errorEnvelopeProblem)),
      ],
      [
        'readProblem-normalized 409 with explicit empty extensions and top-level response object',
        async () => {
          const problem = await readProblem(
            new Response(
              JSON.stringify({
                status: 409,
                extensions: {},
                response: { status: 409, data: derivedConflictProblem() },
              }),
              { status: 409 },
            ),
          );
          throw new WowProblemError(problem);
        },
      ],
      [
        'readProblem-normalized 409 with object-valued instance member',
        async () => {
          const problem = await readProblem(
            new Response(
              JSON.stringify({
                status: 409,
                instance: derivedConflictProblem(),
              }),
              { status: 409 },
            ),
          );
          throw new WowProblemError(problem);
        },
      ],
      [
        'codeless 409 with readable root result whose error.code is wow.command.unknown',
        () =>
          Promise.reject(
            new WowProblemError({
              type: 'about:blank',
              title: 'Conflict',
              status: 409,
              result: completeRefusedResult({
                status: 'failed',
                commandId: 'c-1',
                correlationId: 'c-1',
                error: {
                  code: FrameworkErrorCodes.COMMAND_UNKNOWN,
                  message: 'Outcome unknown',
                },
              }) as never,
            }),
          ),
      ],
      [
        'root CommandRejectedError carrying a derived problem',
        () =>
          Promise.reject(
            new CommandRejectedError(
              completeRefusedResult({
                commandId: 'c-1',
                correlationId: 'c-1',
              }) as never,
              { problem: derivedConflictProblem() as never },
            ),
          ),
      ],
      [
        'WowRequestError carrying a derived command result attachment',
        () =>
          Promise.reject(
            Object.assign(new WowRequestError('Invalid client body'), {
              result: completeRefusedResult(),
            }),
          ),
      ],
      [
        'browser storage ViewStoreError on a command form (separate local save may follow commit)',
        () =>
          Promise.reject(
            new ViewStoreError('UNAVAILABLE', 'quota exceeded', {
              storage: true,
            }),
          ),
      ],
      [
        'WowProblemError 409 with TypeError network drop cause',
        () =>
          Promise.reject(
            new WowProblemError(
              { type: 'about:blank', title: 'Conflict', status: 409 },
              { cause: new TypeError('Failed to fetch') },
            ),
          ),
      ],
      [
        'WowProblemError 409 with cause carrying resultUnreadable from readProblem',
        async () => {
          const unreadable = await readProblem(
            new Response('{"result":{"format":99}}', { status: 409 }),
          );
          throw new WowProblemError(
            { type: 'about:blank', title: 'Conflict', status: 409 },
            { cause: Object.assign(new Error('HTTP 409'), unreadable) },
          );
        },
      ],
      [
        'WowProblemError 409 with cause carrying type urn:wow:error:wow.command.unknown',
        () =>
          Promise.reject(
            new WowProblemError(
              { type: 'about:blank', title: 'Conflict', status: 409 },
              {
                cause: Object.assign(new Error('HTTP 409'), {
                  status: 409,
                  type: `urn:wow:error:${FrameworkErrorCodes.COMMAND_UNKNOWN}`,
                }),
              },
            ),
          ),
      ],
      [
        'WowProblemError 409 with status-less wow.command.unknown cause',
        () =>
          Promise.reject(
            new WowProblemError(
              { type: 'about:blank', title: 'Conflict', status: 409 },
              {
                cause: Object.assign(new Error('unknown'), {
                  code: FrameworkErrorCodes.COMMAND_UNKNOWN,
                }),
              },
            ),
          ),
      ],
      [
        'WowProblemError 409 with matching-status wow.command.unknown cause',
        () =>
          Promise.reject(
            new WowProblemError(
              { type: 'about:blank', title: 'Conflict', status: 409 },
              {
                cause: Object.assign(new Error('unknown'), {
                  status: 409,
                  code: FrameworkErrorCodes.COMMAND_UNKNOWN,
                }),
              },
            ),
          ),
      ],
      [
        'WowProblemError 409 wrapping mismatched canonical WowProblemError 400 cause',
        () =>
          Promise.reject(
            new WowProblemError(
              { type: 'about:blank', title: 'Conflict', status: 409 },
              {
                cause: new WowProblemError({
                  type: 'about:blank',
                  title: 'Bad Request',
                  status: 400,
                }),
              },
            ),
          ),
      ],
      [
        'ActionInputError carrying a derived command result attachment',
        () =>
          Promise.reject(
            Object.assign(new ActionInputError('Invalid input'), {
              result: completeRefusedResult(),
            }),
          ),
      ],
      [
        'ActionInputError carrying singular error attachment',
        () =>
          Promise.reject(
            Object.assign(new ActionInputError('Invalid input'), {
              error: new CommandRejectedError(completeRefusedResult() as never),
            }),
          ),
      ],
      [
        'ActionInputError carrying aggregate errors attachment',
        () =>
          Promise.reject(
            Object.assign(new ActionInputError('Invalid input'), {
              errors: [new Error('partial')],
            }),
          ),
      ],
      [
        'ActionRefusedError carrying a derived command result attachment',
        () =>
          Promise.reject(
            Object.assign(new Error('refused'), {
              name: 'ActionRefusedError',
              reason: 'Already refunded',
              result: completeRefusedResult(),
            }),
          ),
      ],
      [
        'ActionRefusedError carrying singular error attachment',
        () =>
          Promise.reject(
            Object.assign(new Error('refused'), {
              name: 'ActionRefusedError',
              reason: 'Already refunded',
              error: new CommandRejectedError(completeRefusedResult() as never),
            }),
          ),
      ],
      [
        'non-structural ActionRefusedError missing string reason',
        () =>
          Promise.reject(
            Object.assign(new Error('refused'), {
              name: 'ActionRefusedError',
            }),
          ),
      ],
      [
        'non-structural ViewStoreError missing valid ViewStoreErrorCode',
        () =>
          Promise.reject(
            Object.assign(new Error('quota'), {
              name: 'ViewStoreError',
              storage: true,
            }),
          ),
      ],
      [
        'name-only Error spoofed as WowRequestError',
        () =>
          Promise.reject(
            Object.assign(new Error('Signed out.'), {
              name: 'WowRequestError',
            }),
          ),
      ],
      [
        'WowProblemError 409 carrying attached exchange with gateway 502',
        () =>
          Promise.reject(
            Object.assign(
              new WowProblemError({
                type: 'about:blank',
                title: 'Conflict',
                status: 409,
              }),
              {
                exchange: {
                  response: { status: 502 },
                  extractResult: extractor,
                },
              },
            ),
          ),
      ],
    ];

    for (const [label, onSubmit] of mustBeUnknown) {
      const { tool, tick } = registerCustomForm(() => onSubmit());
      const run = await runWowToolWithApproval(
        tool,
        { formId: 'custom-order-form' },
        {
          callId: 'custom-allowlist-unknown',
          signal: new AbortController().signal,
        },
        { mode: 'review', now: tick, requestApproval: () => 'confirmed' },
      );
      expect(run, label).toMatchObject({
        status: 'executed',
        ok: false,
        errorCode: 'outcome_unknown',
        output: { ok: false, code: 'outcome_unknown' },
      });
    }
    expect(extractor).not.toHaveBeenCalled();

    // Real ServiceRoutes.call post-204 observer throwing name-only WowRequestError stays outcome_unknown.
    const stub = stubFetch(
      () =>
        new Response(null, {
          status: 204,
          headers: { 'Wow-Freshness': 'current' },
        }),
    );
    try {
      const routes = new ServiceRoutes(
        { fetcher: testFetcher() },
        { manifest: TEST_MANIFEST as unknown as Manifest },
      );
      const { tool: routeTool, tick: routeTick } = registerCustomForm(
        async ({ signal }) => {
          await routes.call(
            'crm',
            'syncWebhook',
            { body: { target: 'x' } },
            {
              signal,
              onFreshness: () => {
                throw Object.assign(new Error('Signed out.'), {
                  name: 'WowRequestError',
                });
              },
            },
          );
          throw new Error('expected rejection');
        },
      );
      const routeRun = await runWowToolWithApproval(
        routeTool,
        { formId: 'custom-order-form' },
        {
          callId: 'custom-route-name-spoof',
          signal: new AbortController().signal,
        },
        { mode: 'review', now: routeTick, requestApproval: () => 'confirmed' },
      );
      expect(routeRun).toMatchObject({
        status: 'executed',
        ok: false,
        errorCode: 'outcome_unknown',
        output: { ok: false, code: 'outcome_unknown' },
      });
    } finally {
      stub.fetchMock.mockRestore();
    }

    // Coded 422 service refusal with structured domain extensions (e.g. boards) stays rejected.
    const coded422 = new WowProblemError(
      await readProblem(
        new Response(
          JSON.stringify({
            type: 'urn:wow:error:view-store.referenced-by-shared-dashboard',
            title: 'Referenced by shared dashboard',
            status: 422,
            code: 'view-store.referenced-by-shared-dashboard',
            boards: ['Executive Board'],
          }),
          { status: 422 },
        ),
      ),
    );
    const { tool: boardsTool, tick: boardsTick } = registerCustomForm(() =>
      Promise.reject(coded422),
    );
    expect(
      await runWowToolWithApproval(
        boardsTool,
        { formId: 'custom-order-form' },
        {
          callId: 'custom-coded-422-boards',
          signal: new AbortController().signal,
        },
        { mode: 'review', now: boardsTick, requestApproval: () => 'confirmed' },
      ),
    ).toMatchObject({
      status: 'executed',
      ok: false,
      errorCode: 'rejected',
      output: { ok: false, code: 'rejected' },
    });

    // Firefox/Safari engine-owned non-enumerable Error metadata must not turn canonical refusals into outcome_unknown.
    const addEngineKeys = <T extends object>(err: T): T => {
      for (const [key, value] of [
        ['line', 12],
        ['column', 4],
        ['sourceURL', 'https://app.example/main.js'],
        ['fileName', 'https://app.example/main.js'],
        ['lineNumber', 12],
        ['columnNumber', 4],
      ] as const) {
        Object.defineProperty(err, key, {
          value,
          enumerable: false,
          configurable: true,
        });
      }
      return err;
    };
    const transportCause = addEngineKeys(
      Object.assign(new Error('HTTP 409'), { status: 409 }),
    );
    const browserEngineCases: Array<[string, () => Promise<never>, string]> = [
      [
        'ActionInputError with Firefox/Safari non-enumerable keys',
        () => Promise.reject(addEngineKeys(new ActionInputError('Invalid'))),
        'validation_failed',
      ],
      [
        'CommandRejectedError with Firefox/Safari non-enumerable keys',
        () =>
          Promise.reject(
            addEngineKeys(
              new CommandRejectedError(
                completeRefusedResult({
                  commandId: 'c-1',
                  correlationId: 'c-1',
                }) as never,
              ),
            ),
          ),
        'rejected',
      ],
      [
        'WowProblemError 409 with transport cause carrying Firefox/Safari non-enumerable keys',
        () =>
          Promise.reject(
            addEngineKeys(
              new WowProblemError(
                { type: 'about:blank', title: 'Conflict', status: 409 },
                { cause: transportCause },
              ),
            ),
          ),
        'conflict',
      ],
    ];
    for (const [label, onSubmit, expectedCode] of browserEngineCases) {
      const { tool, tick } = registerCustomForm(() => onSubmit());
      expect(
        await runWowToolWithApproval(
          tool,
          { formId: 'custom-order-form' },
          {
            callId: 'custom-browser-engine-keys',
            signal: new AbortController().signal,
          },
          { mode: 'review', now: tick, requestApproval: () => 'confirmed' },
        ),
        label,
      ).toMatchObject({
        status: 'executed',
        ok: false,
        errorCode: expectedCode,
        output: { ok: false, code: expectedCode },
      });
    }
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
