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

import type {
  PendingAction,
  RecordActionsController,
} from '@ahoo-wang/wow-view-engine/react';
import { describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { createPendingActionHandle } from '../../src/registry/pendingActionForm.js';
import {
  settlePendingSubmitWaiter,
  type PendingSubmitWaiter,
} from '../../src/registry/pendingSubmit.js';
import { createViewToolRegistry } from '../../src/registry/registry.js';
import { createFormSubmitTool } from '../../src/view/submitForm.js';
import { CHECK_UNKNOWN_HINT } from '../../src/view/text.js';
import type { FormSubmitResult } from '../../src/view/types.js';

type Outcome = NonNullable<RecordActionsController['outcome']>;

function makeBulkPending(overrides?: Partial<PendingAction>): PendingAction {
  return {
    action: {
      id: 'ship',
      label: 'Ship Orders',
      form: {
        carrier: { label: 'Carrier' },
      },
      run: () => Promise.resolve(),
    },
    place: 'bulk',
    keys: ['o1', 'o2', 'o3'],
    input: { carrier: 'UPS' },
    confirm: null,
    form: true,
    able: ['o1', 'o2', 'o3'],
    refused: [],
    missing: [],
    invalid: {},
    value: null,
    fieldOptions: {},
    ...overrides,
  };
}

function makeController(
  pending: PendingAction | null,
  overrides?: Partial<RecordActionsController>,
): RecordActionsController {
  return {
    row: () => [],
    bulk: [],
    pending,
    running: null,
    outcome: null,
    busy: () => false,
    start: vi.fn(),
    setInput: vi.fn(),
    confirm: vi.fn(),
    cancel: vi.fn(),
    stop: vi.fn(),
    clearOutcome: vi.fn(),
    retryOptions: vi.fn(),
    ...overrides,
  } as unknown as RecordActionsController;
}

/** What a run came to, the records of each kind left out being none. */
function outcomeOf(parts: Partial<Outcome>): Outcome {
  return {
    succeeded: [],
    failed: [],
    refused: [],
    unknown: [],
    skipped: [],
    ...parts,
  } as unknown as Outcome;
}

/** The form as it came back over `keys`. */
function returnedOver(
  keys: readonly string[],
  reason: string | null,
  invalid: Readonly<Record<string, string>> = { carrier: 'Invalid carrier' },
): PendingAction {
  return makeBulkPending({
    keys,
    able: keys,
    invalid,
    returned: { reason },
  });
}

/**
 * Submits the bulk form over `sent` (three records) and gives the run's end:
 * the form that came back, if any, and the outcome, in one update.
 */
async function submitted(
  end: {
    readonly returned?: PendingAction;
    readonly outcome?: Partial<Outcome>;
  },
  sent: PendingAction = makeBulkPending(),
): Promise<Extract<FormSubmitResult, { readonly ok: false }>> {
  const controllerBox: { current: RecordActionsController | null } = {
    current: makeController(sent),
  };
  const waiterBox: { current: PendingSubmitWaiter | null } = { current: null };
  const handle = createPendingActionHandle('ship-form', {
    controllerRef: controllerBox,
    waiterRef: waiterBox,
    sessionIdRef: { current: 'sess-1' },
  });
  const answer = handle.submit!({ signal: new AbortController().signal });

  // While it runs, nothing is answered.
  const running = makeController(null, {
    running: {} as unknown as RecordActionsController['running'],
  });
  settlePendingSubmitWaiter(waiterBox, running, false);
  expect(waiterBox.current?.sawRunning).toBe(true);

  const next = makeController(end.returned ?? null, {
    outcome: end.outcome ? outcomeOf(end.outcome) : null,
  });
  controllerBox.current = next;
  settlePendingSubmitWaiter(waiterBox, next, end.returned !== undefined);
  expect(waiterBox.current).toBeNull();
  const result = await answer;
  if (result.ok) throw new Error('expected a refusal');
  return result;
}

describe('G1-H05 bulk action submit with mixed returned + outcome', () => {
  it('reports outcome_unknown (not validation_failed) when bulk run has succeeded, unknown, and returned keys', async () => {
    const result = await submitted({
      returned: returnedOver(['o3'], 'Carrier refused for o3', {
        carrier: 'Invalid carrier for o3',
      }),
      outcome: {
        succeeded: ['o1'],
        failed: [{ key: 'o3', reason: 'Invalid carrier for o3' }],
        unknown: [{ key: 'o2', reason: '504 Gateway Timeout' }],
      },
    });
    expect(result.code).toBe('outcome_unknown');
    expect(result.message).toBe('504 Gateway Timeout');
    expect(result.data).toEqual({
      doneCount: 1,
      doneKeys: ['o1'],
      failed: [{ key: 'o3', reason: 'Invalid carrier for o3' }],
      unknown: [{ key: 'o2', reason: '504 Gateway Timeout' }],
      returnedKeys: ['o3'],
    });
    expect(result.fieldErrors).toEqual({ carrier: 'Invalid carrier for o3' });
    expect(result.formErrors).toEqual(['Carrier refused for o3']);
  });

  it('reports failed with doneKeys (not validation_failed) when some bulk records succeeded and one returned', async () => {
    const result = await submitted({
      returned: returnedOver(['o3'], null),
      outcome: {
        succeeded: ['o1', 'o2'],
        failed: [{ key: 'o3', reason: 'Invalid carrier' }],
      },
    });
    expect(result.code).toBe('failed');
    expect(result.data).toEqual({
      doneCount: 2,
      doneKeys: ['o1', 'o2'],
      failed: [{ key: 'o3', reason: 'Invalid carrier' }],
      returnedKeys: ['o3'],
    });
    expect(result.formErrors).toBeUndefined();
  });

  it('reports aborted with notStarted when bulk run was stopped part way with a returned form', async () => {
    const result = await submitted({
      returned: returnedOver(['o2'], 'Invalid'),
      outcome: {
        succeeded: ['o1'],
        failed: [{ key: 'o2', reason: 'Invalid' }],
        skipped: ['o3'],
      },
    });
    expect(result.code).toBe('aborted');
    expect(result.data).toEqual({
      doneCount: 1,
      doneKeys: ['o1'],
      failed: [{ key: 'o2', reason: 'Invalid' }],
      notStarted: ['o3'],
      returnedKeys: ['o2'],
    });
  });

  it('reports outcome_unknown when form returns without an outcome and some sent keys are missing', async () => {
    const result = await submitted({
      returned: returnedOver(['o3'], 'Input rejected'),
    });
    expect(result.code).toBe('outcome_unknown');
    expect(result.data).toEqual({
      doneCount: 0,
      doneKeys: [],
      failed: [{ key: 'o3', reason: 'Input rejected' }],
      unknown: [
        { key: 'o1', reason: expect.stringContaining('unknown') },
        { key: 'o2', reason: expect.stringContaining('unknown') },
      ],
      returnedKeys: ['o3'],
    });
  });

  it('never answers done where the outcome leaves a sent record out', async () => {
    const result = await submitted({
      returned: returnedOver(['o3'], 'Input rejected'),
      outcome: { succeeded: ['o1'] },
    });
    expect(result.code).toBe('outcome_unknown');
    expect(result.data).toMatchObject({
      doneKeys: ['o1'],
      unknown: [{ key: 'o2' }],
      returnedKeys: ['o3'],
    });
  });

  it('tells of a record the rules refused beside the ones that came back', async () => {
    const result = await submitted(
      {
        returned: returnedOver(['o1', 'o2'], null),
        outcome: {
          failed: [
            { key: 'o1', reason: 'Invalid carrier' },
            { key: 'o2', reason: 'Invalid carrier' },
          ],
          refused: [{ key: 'o3', reason: 'Already shipped' }],
        },
      },
      makeBulkPending({ able: ['o1', 'o2'] }),
    );
    expect(result.code).toBe('failed');
    expect(result.data).toMatchObject({
      refused: [{ key: 'o3', reason: 'Already shipped' }],
      returnedKeys: ['o1', 'o2'],
    });
  });

  it('answers a run whose every record came back as before, with or without an outcome', async () => {
    const all = ['o1', 'o2', 'o3'];
    const pure = {
      ok: false,
      code: 'validation_failed',
      message: 'Carrier refused',
      fieldErrors: { carrier: 'Invalid carrier' },
      formErrors: ['Carrier refused'],
    };
    const returned = returnedOver(all, 'Carrier refused');
    expect(await submitted({ returned })).toEqual(pure);
    expect(
      await submitted({
        returned,
        outcome: {
          failed: all.map(key => ({ key, reason: 'Invalid carrier' })),
        },
      }),
    ).toEqual(pure);
  });

  it('answers the outcome alone where no form came back, and unknown where neither did', async () => {
    const failed = await submitted({
      outcome: {
        succeeded: ['o1', 'o2'],
        failed: [{ key: 'o3', reason: 'Gone' }],
      },
    });
    expect(failed.code).toBe('failed');
    expect(failed.data).not.toHaveProperty('returnedKeys');
    expect((await submitted({})).code).toBe('outcome_unknown');
  });

  it('tells a sent record the outcome leaves out as unknown, where no form came back too', async () => {
    const result = await submitted({
      outcome: {
        succeeded: ['o1'],
        refused: [{ key: 'o2', reason: 'Already shipped' }],
      },
    });
    expect(result.code).toBe('outcome_unknown');
    expect(result.data).toEqual({
      doneCount: 1,
      doneKeys: ['o1'],
      refused: [{ key: 'o2', reason: 'Already shipped' }],
      unknown: [{ key: 'o3', reason: expect.stringContaining('unknown') }],
    });
  });

  it('names no returned record where the form came back over none', async () => {
    const returned = returnedOver([], 'Carrier refused');
    const inPart = await submitted({
      returned,
      outcome: { succeeded: ['o1'] },
    });
    expect(inPart).toMatchObject({
      code: 'outcome_unknown',
      formErrors: ['Carrier refused'],
    });
    const unknown = (key: string) => ({
      key,
      reason: expect.stringContaining('unknown') as string,
    });
    expect(inPart.data).toEqual({
      doneCount: 1,
      doneKeys: ['o1'],
      unknown: [unknown('o2'), unknown('o3')],
    });
    // Nor is all of it taken for refused input where nothing was reported.
    expect((await submitted({ returned })).data).toEqual({
      doneCount: 0,
      doneKeys: [],
      unknown: ['o1', 'o2', 'o3'].map(unknown),
    });
  });

  it('answers that the input was refused where the form was sent for no record', async () => {
    expect(
      await submitted(
        { returned: returnedOver([], 'Carrier refused') },
        makeBulkPending({ keys: [], able: [] }),
      ),
    ).toEqual({
      ok: false,
      code: 'validation_failed',
      message: 'Carrier refused',
      fieldErrors: { carrier: 'Invalid carrier' },
      formErrors: ['Carrier refused'],
    });
  });
});

describe('form_submit over a run that came back in part', () => {
  /** What `form_submit` answers of a form whose submission answers `result`. */
  async function answerOf(result: FormSubmitResult): Promise<ToolJsonObject> {
    const registry = createViewToolRegistry();
    registry.registerForm({
      ...createPendingActionHandle('ship-form', {
        controllerRef: { current: makeController(makeBulkPending()) },
        waiterRef: { current: null },
        sessionIdRef: { current: 'sess-1' },
      }),
      submit: () => Promise.resolve(result),
    });
    const tool = createFormSubmitTool({
      registry,
      policy: { enabled: true, allowedFormIds: ['ship-form'] },
    });
    const ctx = { signal: new AbortController().signal, callId: 'c1' };
    await tool.confirmation!({}, ctx);
    return (await tool.execute(
      {},
      { ...ctx, confirmedAt: Date.now() + 1 },
    )) as ToolJsonObject;
  }

  it('says which records the form is open for, which are done, and to check the unknown first', async () => {
    const out = await answerOf(
      await submitted({
        returned: returnedOver(['o3'], null),
        outcome: {
          succeeded: ['o1'],
          failed: [{ key: 'o3', reason: 'Invalid carrier' }],
          unknown: [{ key: 'o2', reason: '504' }],
        },
      }),
    );
    expect(out).toMatchObject({
      ok: false,
      code: 'outcome_unknown',
      fieldErrors: { carrier: 'Invalid carrier' },
      data: { doneKeys: ['o1'], returnedKeys: ['o3'] },
    });
    expect(out.hint).toContain('data.returnedKeys');
    expect(out.hint).toContain('data.doneKeys');
    expect(out.hint).toContain(CHECK_UNKNOWN_HINT);
  });

  it('says that the open form does not cover the records not started', async () => {
    const out = await answerOf(
      await submitted({
        returned: returnedOver(['o2'], null),
        outcome: {
          succeeded: ['o1'],
          failed: [{ key: 'o2', reason: 'Invalid carrier' }],
          skipped: ['o3'],
        },
      }),
    );
    expect(out.code).toBe('aborted');
    expect(out.hint).toContain('data.notStarted');
    expect(out.hint).not.toContain(CHECK_UNKNOWN_HINT);
  });
});
