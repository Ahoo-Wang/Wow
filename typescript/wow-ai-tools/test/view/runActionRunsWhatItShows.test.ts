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
 * `view_run_action` runs only a press the screen offers, shown and bound: a
 * choice action runs with one of its declared options, which the
 * confirmation shows and the confirmed snapshot binds.
 */

import { describe, expect, it, vi } from 'vitest';
import type {
  ToolCallContext,
  ToolConfirmationPrompt,
  ToolJsonObject,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  actions,
  text,
  type RecordActions,
  type ViewSource,
} from '@ahoo-wang/wow-view-engine';
import type { RecordViewRuntime } from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import type { WorkbenchActionProvider } from '../../src/view/types.js';
import { createViewRunActionTool } from '../../src/view/runAction.js';
import type { ToolLocale } from '../../src/view/titles.js';
import { waitForRuntimeQueryOutcome } from '../../src/view/wait.js';
import { ordersDefinition } from '../fixtures.js';

const ROWS = [
  { id: 'o1', warehouse: 'CN', status: 'NEW', stage: 1, amount: 100 },
  { id: 'o2', warehouse: 'US', status: 'NEW', stage: 1, amount: 200 },
  ...['o3', 'o4', 'o5', 'o6', 'o\u200b7'].map(id => ({
    id,
    warehouse: 'CN',
    status: 'NEW',
    stage: 1,
    amount: 300,
  })),
];

/** Orders whose status and stage are fields of options: a kanban's lanes. */
function laneDefinition() {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [
      ...base.fields.map(field =>
        field.name === 'status'
          ? {
              ...field,
              options: [
                { value: 'NEW', label: 'New' },
                { value: 'DONE', label: 'Done' },
              ],
            }
          : field,
      ),
      {
        name: 'stage',
        label: 'Stage',
        kind: 'number' as const,
        options: [
          { value: 1, label: 'One' },
          { value: 2, label: 'Two' },
        ],
      },
    ],
  };
}

async function setup(
  declared: RecordActions,
  allowed: readonly string[],
  actionProvider?: WorkbenchActionProvider,
  allowDanger = false,
  source: ViewSource = memorySource(ROWS),
  textWords?: Readonly<Record<string, string>>,
  locale: ToolLocale = 'en',
) {
  const engine = new ViewEngine({
    resources: [{ definition: laneDefinition(), source }],
    store: new MemoryViewStore(),
  });
  const runtime = (await engine.open('system:orders:all')) as RecordViewRuntime;
  await waitForRuntimeQueryOutcome(runtime, () => runtime.apply(), {
    signal: new AbortController().signal,
  });
  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind: 'record',
    targetId: 'orders',
    surfaceRole: 'workbench',
    engine,
    runtime,
    declaredActions: declared,
    ...(actionProvider ? { actionProvider } : {}),
  });
  let clock = 1000;
  const tool = createViewRunActionTool({
    registry,
    policy: { enabled: true, allowedActions: [...allowed], allowDanger },
    now: () => clock,
    ...(textWords ? { textWords } : {}),
    locale,
  });
  const ctx = (extra: Partial<ToolCallContext> = {}): ToolCallContext => ({
    signal: new AbortController().signal,
    ...extra,
  });
  return {
    tool,
    registry,
    runtime,
    /** The prompt for `args`, under `callId` (`null`: a host passing none). */
    async ask(args: ToolJsonObject, callId: string | null = 'c1') {
      return (await tool.confirmation!(
        args,
        ctx(callId === null ? {} : { callId }),
      )) as ToolConfirmationPrompt;
    },
    /** Execute `args` as confirmed under `callId`. */
    async run(args: ToolJsonObject, callId: string | null = 'c1') {
      clock += 10;
      return (await tool.execute(
        args,
        ctx(
          callId === null
            ? { confirmedAt: clock }
            : { callId, confirmedAt: clock },
        ),
      )) as ToolJsonObject;
    },
    /** The host's word that the prompt for `args` was not approved. */
    async discard(args: ToolJsonObject, callId: string | null = 'c1') {
      await tool.discardConfirmation!(
        args,
        ctx(callId === null ? {} : { callId }),
      );
    },
  };
}

function promptText(prompt: ToolConfirmationPrompt): string {
  return JSON.stringify(prompt);
}

/** A choice action: one field of options, run with the option picked. */
function choiceActions(spies: {
  run: (input: unknown) => void;
  available?: (input: unknown) => void;
}) {
  return actions([
    {
      id: 'setPriority',
      label: 'Set priority',
      on: ['row', 'bulk'],
      form: {
        priority: {
          label: 'Priority',
          options: [
            { value: 'LOW', label: 'Low' },
            { value: 'HIGH', label: 'High' },
          ],
        },
      },
      available: (_row, ctx) => {
        spies.available?.(ctx.input);
        return true;
      },
      run: (_row, input) => {
        spies.run(input);
        return Promise.resolve();
      },
    },
    {
      id: 'setLevel',
      label: 'Set level',
      on: ['row'],
      form: {
        level: {
          label: 'Level',
          options: [
            { value: 1, label: 'One' },
            { value: 2, label: 'Two' },
          ],
        },
      },
      run: (_row, input) => {
        spies.run(input);
        return Promise.resolve();
      },
    },
  ]);
}

describe('view_run_action runs a choice action with a declared option (#9911)', () => {
  it.each([
    ['no choice', {}],
    ['an option that is not declared', { choice: 'MEDIUM' }],
    ['an option of another type than declared', { choice: true }],
  ])('refuses %s and sends nothing', async (_name, extra) => {
    const run = vi.fn();
    const t = await setup(choiceActions({ run }), ['setPriority']);
    const args = {
      actionId: 'setPriority',
      place: 'row',
      rowKeys: ['o1'],
      ...extra,
    };
    const prompt = await t.ask(args);
    expect(promptText(prompt)).not.toContain('Set priority (setPriority)');
    const out = await t.run(args);
    expect(out.code).toBe('invalid_arguments');
    expect(run).not.toHaveBeenCalled();
  });

  it('shows the option, asks availability with it, and runs with it', async () => {
    const run = vi.fn();
    const available = vi.fn();
    const t = await setup(choiceActions({ run, available }), ['setPriority']);
    const args = {
      actionId: 'setPriority',
      place: 'row',
      rowKeys: ['o1'],
      choice: 'HIGH',
    };
    const text = promptText(await t.ask(args));
    expect(text).toContain('High');
    expect(text).toContain('HIGH');
    expect(await t.run(args)).toMatchObject({
      ok: true,
      succeededKeys: ['o1'],
    });
    expect(run).toHaveBeenCalledWith({ priority: 'HIGH' });
    expect(available).toHaveBeenCalledWith({ priority: 'HIGH' });
  });

  it('runs a numeric option with its own value, written as a number or its text', async () => {
    for (const choice of [2, '2']) {
      const run = vi.fn();
      const t = await setup(choiceActions({ run }), ['setLevel']);
      const args = { actionId: 'setLevel', rowKeys: ['o1'], choice };
      await t.ask(args);
      expect(await t.run(args)).toMatchObject({ ok: true });
      expect(run).toHaveBeenCalledWith({ level: 2 });
    }
  });

  it('runs a bulk choice with the option on every record', async () => {
    const run = vi.fn();
    const t = await setup(choiceActions({ run }), ['setPriority']);
    const args = {
      actionId: 'setPriority',
      place: 'bulk',
      rowKeys: ['o1', 'o2'],
      choice: 'LOW',
    };
    await t.ask(args);
    expect(await t.run(args)).toMatchObject({ ok: true });
    expect(run.mock.calls).toEqual([
      [{ priority: 'LOW' }],
      [{ priority: 'LOW' }],
    ]);
  });

  it('refuses an execute whose option differs from the one shown', async () => {
    const run = vi.fn();
    const t = await setup(choiceActions({ run }), ['setPriority']);
    const shown = {
      actionId: 'setPriority',
      place: 'row',
      rowKeys: ['o1'],
      choice: 'LOW',
    };
    await t.ask(shown);
    const out = await t.run({ ...shown, choice: 'HIGH' });
    expect(out.code).toBe('stale_confirmation');
    expect(run).not.toHaveBeenCalled();
  });
});

/** Kanban moves: each sets its field to the lane it is dropped on. */
function moveActions(spies: {
  run: (input: unknown) => void;
  available?: (input: unknown) => void;
}) {
  return actions(
    (['status', 'stage'] as const).map(field => ({
      id: `move-${field}`,
      label: `Move ${field}`,
      on: ['row' as const],
      moves: field,
      available: (_row: unknown, ctx: { input?: unknown }) => {
        spies.available?.(ctx.input);
        return true;
      },
      run: (_row: unknown, input: unknown) => {
        spies.run(input);
        return Promise.resolve();
      },
    })),
  );
}

describe('view_run_action moves a card only to a lane its field offers', () => {
  it('refuses a lane the field does not offer and sends nothing', async () => {
    const run = vi.fn();
    const t = await setup(moveActions({ run }), ['move-status']);
    const args = {
      actionId: 'move-status',
      rowKeys: ['o1'],
      moveToLane: 'ARCHIVED',
    };
    await t.ask(args);
    expect((await t.run(args)).code).toBe('invalid_arguments');
    expect(run).not.toHaveBeenCalled();
  });

  it('shows the lane and moves with its option', async () => {
    const run = vi.fn();
    const available = vi.fn();
    const t = await setup(moveActions({ run, available }), ['move-status']);
    const args = {
      actionId: 'move-status',
      rowKeys: ['o1'],
      moveToLane: 'DONE',
    };
    expect(promptText(await t.ask(args))).toContain('Done');
    expect(await t.run(args)).toMatchObject({ ok: true });
    expect(run).toHaveBeenCalledWith({ status: 'DONE' });
    expect(available).toHaveBeenCalledWith({ status: 'DONE' });
  });

  it("moves to a numeric lane with the option's own value", async () => {
    const run = vi.fn();
    const available = vi.fn();
    const t = await setup(moveActions({ run, available }), ['move-stage']);
    const args = { actionId: 'move-stage', rowKeys: ['o1'], moveToLane: '2' };
    await t.ask(args);
    expect(await t.run(args)).toMatchObject({ ok: true });
    expect(run).toHaveBeenCalledWith({ stage: 2 });
    expect(available).toHaveBeenCalledWith({ stage: 2 });
  });
});

describe('view_run_action runs only on records loaded on screen, each once', () => {
  const plain = (run: (key: unknown) => void) =>
    actions([
      {
        id: 'approve',
        label: 'Approve',
        on: ['row', 'bulk'],
        run: row => {
          run(row.key);
          return Promise.resolve();
        },
      },
    ]);

  it.each([
    ['a bulk run naming a record not loaded', ['o1', 'zz'], 'not_found'],
    ['a bulk run naming a record twice', ['o1', 'o1'], 'invalid_arguments'],
  ])('refuses %s and sends nothing', async (_name, rowKeys, code) => {
    const run = vi.fn();
    const t = await setup(plain(run), ['approve']);
    const args = { actionId: 'approve', place: 'bulk', rowKeys };
    await t.ask(args);
    expect((await t.run(args)).code).toBe(code);
    expect(run).not.toHaveBeenCalled();
  });

  it('refuses a host action on a record not loaded', async () => {
    const runAction = vi.fn(async () => ({
      ok: true as const,
      kind: 'completed' as const,
    }));
    const provider: WorkbenchActionProvider = {
      listBulkActions: () => [
        {
          id: 'hostBulk',
          label: 'Host bulk',
          place: 'bulk',
          tone: 'default',
          available: true,
          disabledReason: null,
          asksFirst: false,
          hasForm: false,
        },
      ],
      runAction,
    };
    const t = await setup(actions([]), ['hostBulk'], provider);
    const args = { actionId: 'hostBulk', place: 'bulk', rowKeys: ['o1', 'zz'] };
    await t.ask(args);
    expect((await t.run(args)).code).toBe('not_found');
    expect(runAction).not.toHaveBeenCalled();
  });
});

describe('view_run_action shows everything the run depends on', () => {
  it('lists every record, each key with its hidden characters spelled out', async () => {
    const t = await setup(
      actions([
        {
          id: 'approve',
          label: 'Approve',
          on: ['bulk'],
          run: () => Promise.resolve(),
        },
      ]),
      ['approve'],
    );
    const keys = ['o1', 'o2', 'o3', 'o4', 'o5', 'o6', 'o\u200b7'];
    const text = promptText(
      await t.ask({ actionId: 'approve', place: 'bulk', rowKeys: keys }),
    );
    for (const key of ['o1', 'o2', 'o3', 'o4', 'o5', 'o6']) {
      expect(text).toContain(key);
    }
    expect(text).not.toContain('o\u200b7');
    // Spelled `\\u200b` in the prompt, which JSON writes with its backslash doubled.
    expect(text).toContain('o\\\\u200b7');
  });

  it('shows the question the action asks before it runs', async () => {
    const t = await setup(
      actions([
        {
          id: 'ship',
          label: 'Ship',
          on: ['row'],
          confirm: {
            title: 'Ship this order?',
            body: 'It leaves the warehouse today.',
          },
          run: () => Promise.resolve(),
        },
      ]),
      ['ship'],
    );
    const text = promptText(await t.ask({ actionId: 'ship', rowKeys: ['o1'] }));
    expect(text).toContain('Ship this order?');
    expect(text).toContain('It leaves the warehouse today.');
  });

  it('says the question as its dialog does: counted, over the records it is for, in their words', async () => {
    const t = await setup(
      actions([
        {
          id: 'ship',
          label: 'Ship',
          on: ['row', 'bulk'],
          available: row => row.key !== 'o2' || 'Not here.',
          confirm: (_input, rows = []) => ({
            title: text('shipTitle'),
            body: 'From {where}; {unknown} stays.',
            values: {
              where: rows
                .map(row => `${row.key} at ${String(row.data.amount)}`)
                .join(', '),
              // The engine's own count is the one said.
              count: '99',
            },
          }),
          run: () => Promise.resolve(),
        },
        {
          id: 'grade',
          label: 'Grade',
          on: ['row'],
          form: {
            grade: {
              label: 'Grade',
              options: [{ value: 'A', label: text('gradeA') }],
            },
          },
          confirm: { title: 'Grade {record} as {value}?' },
          run: () => Promise.resolve(),
        },
      ]),
      ['ship', 'grade'],
      undefined,
      false,
      memorySource(ROWS),
      {
        shipTitle: 'Ship {count} orders?',
        'shipTitle-one': 'Ship {count} order, {record}?',
        gradeA: 'Excellent',
      },
    );
    const one = promptText(await t.ask({ actionId: 'ship', rowKeys: ['o1'] }));
    expect(one).toContain('Ship 1 order, o1? From o1 at 100; {unknown} stays.');
    // o2 takes no shipping: neither counted nor named.
    const many = promptText(
      await t.ask({
        actionId: 'ship',
        place: 'bulk',
        rowKeys: ['o1', 'o2', 'o3'],
      }),
    );
    expect(many).toContain('Ship 2 orders? From o1 at 100, o3 at 300;');
    expect(
      promptText(
        await t.ask({ actionId: 'grade', rowKeys: ['o1'], choice: 'A' }),
      ),
    ).toContain('Grade o1 as Excellent?');
  });

  it('takes the plural form of its language, a key inside words said as it is, and a form’s initial', async () => {
    const t = await setup(
      actions([
        {
          id: 'ship',
          label: 'Ship',
          on: ['row'],
          form: { mode: { label: 'Mode', initial: 'hard' } },
          confirm: ({ mode }) => ({
            title: text('shipTitle'),
            body: `${text('note')} {mode}`,
            values: { mode: String(mode) },
          }),
          run: () => Promise.resolve(),
        },
      ]),
      ['ship'],
      undefined,
      false,
      memorySource(ROWS),
      {
        shipTitle: '发货 {count} 单？',
        'shipTitle-one': 'one',
        note: 'Note {mode}:',
      },
      'zh-CN',
    );
    // As the dialog does: only the words around a key are filled.
    expect(
      promptText(await t.ask({ actionId: 'ship', rowKeys: ['o1'] })),
    ).toContain('发货 1 单？ Note {mode}: hard');
  });

  it('draws the prompt in the tone of the question the action asks', async () => {
    const t = await setup(
      actions([
        {
          id: 'archive',
          label: 'Archive',
          on: ['row'],
          confirm: { title: 'Archive this order?', tone: 'danger' },
          run: () => Promise.resolve(),
        },
      ]),
      ['archive'],
    );
    const prompt = await t.ask({ actionId: 'archive', rowKeys: ['o1'] });
    expect(prompt).toMatchObject({ tone: 'danger', risk: 'destructive' });
  });
});

describe('view_run_action runs only what a confirmation showed, with or without a callId', () => {
  const base = { actionId: 'setPriority', place: 'row', rowKeys: ['o1'] };

  it('keeps a prompt shown with no callId apart from another for the same action', async () => {
    const run = vi.fn();
    const t = await setup(choiceActions({ run }), ['setPriority']);
    await t.ask({ ...base, choice: 'LOW' }, null);
    await t.ask({ ...base, choice: 'HIGH' }, null);
    expect(await t.run({ ...base, choice: 'LOW' }, null)).toMatchObject({
      ok: true,
    });
    expect(run).toHaveBeenCalledWith({ priority: 'LOW' });
  });

  it.each([
    ['with a callId', 'c9'],
    ['with no callId', null],
  ])(
    'leaves nothing to run for a prompt not approved, %s',
    async (_name, callId) => {
      const run = vi.fn();
      const t = await setup(choiceActions({ run }), ['setPriority']);
      const args = { ...base, choice: 'LOW' };
      await t.ask(args, callId);
      await t.discard(args, callId);
      expect((await t.run(args, callId)).code).toBe('stale_confirmation');
      expect(run).not.toHaveBeenCalled();
    },
  );
});

describe('view_run_action takes only the arguments the action runs with', () => {
  /** A move whose form is the choice of its own field (its card menu). */
  const formMove = (
    run: (input: unknown) => void,
    field: 'status' | 'warehouse',
  ) =>
    actions([
      {
        id: 'move',
        label: 'Move',
        on: ['row'],
        moves: field,
        form: {
          [field]: {
            label: 'Lane',
            options: [
              { value: field === 'status' ? 'NEW' : 'CN', label: 'First' },
              { value: field === 'status' ? 'DONE' : 'US', label: 'Second' },
            ],
          },
        },
        run: (_row, input) => {
          run(input);
          return Promise.resolve();
        },
      },
    ]);

  it('moves a card with moveToLane alone when the move is also a choice', async () => {
    const run = vi.fn();
    const t = await setup(formMove(run, 'status'), ['move']);
    const args = { actionId: 'move', rowKeys: ['o1'], moveToLane: 'DONE' };
    await t.ask(args);
    expect(await t.run(args)).toMatchObject({ ok: true });
    expect(run).toHaveBeenCalledWith({ status: 'DONE' });
  });

  it('takes the lanes of a move from its own options where the field has none', async () => {
    const run = vi.fn();
    const t = await setup(formMove(run, 'warehouse'), ['move']);
    const args = { actionId: 'move', rowKeys: ['o1'], moveToLane: 'US' };
    await t.ask(args);
    expect(await t.run(args)).toMatchObject({ ok: true });
    expect(run).toHaveBeenCalledWith({ warehouse: 'US' });
  });

  it.each([
    ['a choice on a move', 'move', { moveToLane: 'DONE', choice: 'NEW' }],
    ['a lane on an action that is no move', 'ship', { moveToLane: 'DONE' }],
    ['a choice on an action that is no choice', 'ship', { choice: 'X' }],
  ])('refuses %s and sends nothing', async (_name, actionId, extra) => {
    const run = vi.fn();
    const t = await setup(
      actions([
        ...formMove(run, 'status'),
        {
          id: 'ship',
          label: 'Ship',
          on: ['row'],
          run: (_row, input) => {
            run(input);
            return Promise.resolve();
          },
        },
      ]),
      ['move', 'ship'],
    );
    const args = { actionId, rowKeys: ['o1'], ...extra };
    await t.ask(args);
    expect((await t.run(args)).code).toBe('invalid_arguments');
    expect(run).not.toHaveBeenCalled();
  });

  it('asks availability with the option before anything is shown', async () => {
    const run = vi.fn();
    const t = await setup(
      actions([
        {
          id: 'setPriority',
          label: 'Set priority',
          on: ['row'],
          form: {
            priority: {
              label: 'Priority',
              options: [
                { value: 'LOW', label: 'Low' },
                { value: 'HIGH', label: 'High\u200b' },
              ],
            },
          },
          // Only the option HIGH may be run: asked with {}, it is refused.
          available: (_row, ctx) =>
            (ctx.input as { priority?: string } | undefined)?.priority ===
            'HIGH'
              ? true
              : 'Only HIGH',
          run: (_row, input) => {
            run(input);
            return Promise.resolve();
          },
        },
      ]),
      ['setPriority'],
    );
    const low = { actionId: 'setPriority', rowKeys: ['o1'], choice: 'LOW' };
    const high = { ...low, choice: 'HIGH' };
    expect(promptText(await t.ask(low))).not.toContain('(setPriority)');
    const text = promptText(await t.ask(high, 'c2'));
    expect(text).toContain('High\\\\u200b');
    expect(await t.run(high, 'c2')).toMatchObject({ ok: true });
  });

  it('refuses a choice on a host action, which takes none', async () => {
    const runAction = vi.fn(async () => ({
      ok: true as const,
      kind: 'completed' as const,
    }));
    const t = await setup(actions([]), ['hostRow'], {
      listRowActions: () => [
        {
          id: 'hostRow',
          label: 'Host row',
          place: 'row',
          tone: 'default',
          available: true,
          disabledReason: null,
          asksFirst: false,
          hasForm: false,
        },
      ],
      runAction,
    });
    const args = { actionId: 'hostRow', rowKeys: ['o1'], choice: 'B' };
    await t.ask(args);
    expect((await t.run(args)).code).toBe('invalid_arguments');
    expect(runAction).not.toHaveBeenCalled();
  });

  it('holds a host move to the lanes of its field', async () => {
    const runAction = vi.fn(async () => ({
      ok: true as const,
      kind: 'completed' as const,
    }));
    const t = await setup(actions([]), ['hostMove'], {
      listRowActions: () => [
        {
          id: 'hostMove',
          label: 'Host move',
          place: 'row',
          tone: 'default',
          available: true,
          disabledReason: null,
          asksFirst: false,
          hasForm: false,
          movesField: 'status',
        },
      ],
      runAction,
    });
    const bad = { actionId: 'hostMove', rowKeys: ['o1'], moveToLane: 'BOGUS' };
    await t.ask(bad);
    expect((await t.run(bad)).code).toBe('invalid_arguments');
    const good = { ...bad, moveToLane: 'DONE' };
    expect(promptText(await t.ask(good, 'c2'))).toContain('Done');
    expect(await t.run(good, 'c2')).toMatchObject({ ok: true });
    expect(runAction).toHaveBeenCalledTimes(1);
  });
});

describe('view_inspect says how a choice action is run', () => {
  it('lists the options of a choice action', async () => {
    const t = await setup(choiceActions({ run: vi.fn() }), ['setPriority']);
    const inspect = createViewEngineTools({ registry: t.registry }).find(
      tool => tool.name === 'view_inspect',
    )!;
    const out = await inspect.execute(
      { include: ['actions'], actionRowKeys: ['o1'] },
      { signal: new AbortController().signal },
    );
    expect(JSON.stringify(out)).toContain(
      JSON.stringify({
        field: 'priority',
        options: [
          { value: 'LOW', label: 'Low' },
          { value: 'HIGH', label: 'High' },
        ],
      }),
    );
  });
});

describe("view_run_action, the reader's second round", () => {
  it('never draws a danger action lighter than its own tone', async () => {
    const t = await setup(
      actions([
        {
          id: 'purge',
          label: 'Purge',
          on: ['row'],
          tone: 'danger',
          confirm: { title: 'Purge?', tone: 'default' },
          run: () => Promise.resolve(),
        },
      ]),
      ['purge'],
      undefined,
      true,
    );
    const prompt = await t.ask({ actionId: 'purge', rowKeys: ['o1'] });
    expect(prompt).toMatchObject({ tone: 'danger', risk: 'destructive' });
  });

  it('refuses a lane for a host action that declares no move', async () => {
    const runAction = vi.fn(async () => ({
      ok: true as const,
      kind: 'completed' as const,
    }));
    const t = await setup(actions([]), ['h'], {
      listRowActions: () => [
        {
          id: 'h',
          label: 'Host',
          place: 'row',
          tone: 'default',
          available: true,
          disabledReason: null,
          asksFirst: false,
          hasForm: false,
        },
      ],
      runAction,
    });
    const args = { actionId: 'h', rowKeys: ['o1'], moveToLane: 'BOGUS' };
    await t.ask(args);
    expect((await t.run(args)).code).toBe('invalid_arguments');
    expect(runAction).not.toHaveBeenCalled();
  });

  it('forgets a declined prompt with no callId even when the record changed before the discard', async () => {
    let open = true;
    const run = vi.fn();
    const t = await setup(
      actions([
        {
          id: 'ship',
          label: 'Ship',
          on: ['row'],
          available: () => (open ? true : 'Closed'),
          run: () => {
            run();
            return Promise.resolve();
          },
        },
      ]),
      ['ship'],
    );
    const args = { actionId: 'ship', rowKeys: ['o1'] };
    await t.ask(args, null);
    open = false;
    await t.discard(args, null);
    open = true;
    expect((await t.run(args, null)).code).toBe('stale_confirmation');
    expect(run).not.toHaveBeenCalled();
  });

  it('finds no snapshot shown without a callId for an execute under one', async () => {
    const run = vi.fn();
    const t = await setup(choiceActions({ run }), ['setPriority']);
    const args = {
      actionId: 'setPriority',
      rowKeys: ['o1'],
      choice: 'LOW',
    };
    await t.ask(args, null);
    expect((await t.run(args, 'other')).code).toBe('stale_confirmation');
    expect(run).not.toHaveBeenCalled();
  });

  it('reads choice: null as no choice', async () => {
    const run = vi.fn();
    const t = await setup(
      actions([
        {
          id: 'ship',
          label: 'Ship',
          on: ['row'],
          run: () => {
            run();
            return Promise.resolve();
          },
        },
      ]),
      ['ship'],
    );
    const args = { actionId: 'ship', rowKeys: ['o1'], choice: null };
    await t.ask(args);
    expect(await t.run(args)).toMatchObject({ ok: true });
  });

  it('spells out the label in the title, the note and the allow label', async () => {
    const t = await setup(
      actions([
        {
          id: 'ship',
          label: 'Ship\u200b',
          on: ['row'],
          run: () => Promise.resolve(),
        },
      ]),
      ['ship'],
    );
    const prompt = await t.ask({ actionId: 'ship', rowKeys: ['o1'] });
    for (const part of [prompt.title, prompt.note, prompt.allowLabel]) {
      expect(part).not.toContain('\u200b');
    }
  });
});

describe("view_run_action, the reader's third round", () => {
  it('forgets every prompt shown with no callId for the same arguments', async () => {
    const run = vi.fn();
    const t = await setup(
      actions([
        {
          id: 'approve',
          label: 'Approve',
          on: ['bulk'],
          run: row => {
            run(row.key);
            return Promise.resolve();
          },
        },
      ]),
      ['approve'],
    );
    const args = { actionId: 'approve', place: 'bulk' };
    t.runtime.select(['o1', 'o2']);
    await t.ask(args, null);
    t.runtime.select(['o2']);
    await t.ask(args, null);
    await t.discard(args, null);
    t.runtime.select(['o1', 'o2']);
    expect((await t.run(args, null)).code).toBe('stale_confirmation');
    expect(run).not.toHaveBeenCalled();
  });
});

describe('view_run_action runs on the records its prompt was shown over', () => {
  const asked = async (changed: Record<string, unknown>) => {
    // Each read answers from the rows as they are then.
    let rows: readonly Record<string, unknown>[] = ROWS;
    const source: ViewSource = {
      ...memorySource(ROWS),
      paged: (...query) => memorySource(rows).paged!(...query),
    };
    const run = vi.fn(() => Promise.resolve());
    const declared = actions([
      {
        id: 'ship',
        label: 'Ship',
        available: row =>
          (row.data as { amount?: number }).amount === 0
            ? 'Already done.'
            : true,
        run,
      },
    ]);
    const t = await setup(declared, ['ship'], undefined, false, source);
    const args = { actionId: 'ship', place: 'bulk', rowKeys: ['o1', 'o2'] };
    await t.ask(args);
    rows = ROWS.map(row => (row.id === 'o1' ? { ...row, ...changed } : row));
    await waitForRuntimeQueryOutcome(t.runtime, () => t.runtime.refresh(), {
      signal: new AbortController().signal,
    });
    const read = t.runtime.getSnapshot().result?.data;
    if (read?.kind !== 'record') throw new Error('not read');
    expect(read.view.rows.find(row => row.key === 'o1')?.data).toMatchObject(
      changed,
    );
    return { result: await t.run(args), run };
  };
  const amounts = (run: ReturnType<typeof vi.fn>) =>
    run.mock.calls.map(
      ([row]) => (row as { data: { amount: number } }).data.amount,
    );

  it('hands run the record confirmed, not the one read since', async () => {
    const { result, run } = await asked({ amount: 999 });
    expect(result).toMatchObject({ ok: true, succeededKeys: ['o1', 'o2'] });
    expect(amounts(run)).toEqual([100, 200]);
  });

  it('refuses a record whose newest read no longer takes it', async () => {
    const { result, run } = await asked({ amount: 0 });
    expect(result).toMatchObject({
      succeededKeys: ['o2'],
      failed: [{ key: 'o1', reason: 'Already done.' }],
    });
    expect(amounts(run)).toEqual([200]);
  });

  it('asks a record again at its turn, of what was read during the run', async () => {
    let rows: readonly Record<string, unknown>[] = ROWS;
    const source: ViewSource = {
      ...memorySource(ROWS),
      paged: (...query) => memorySource(rows).paged!(...query),
    };
    const sent: unknown[] = [];
    const declared = actions([
      {
        id: 'ship',
        label: 'Ship',
        available: row =>
          (row.data as { amount?: number }).amount === 0
            ? 'Already done.'
            : true,
        run: async row => {
          sent.push(row.key);
          rows = ROWS.map(each =>
            each.id === 'o2' ? { ...each, amount: 0 } : each,
          );
          await waitForRuntimeQueryOutcome(
            t.runtime,
            () => t.runtime.refresh(),
            {
              signal: new AbortController().signal,
            },
          );
        },
      },
    ]);
    const t = await setup(declared, ['ship'], undefined, false, source);
    const args = { actionId: 'ship', place: 'bulk', rowKeys: ['o1', 'o2'] };
    await t.ask(args);
    expect(await t.run(args)).toMatchObject({
      succeededKeys: ['o1'],
      failed: [{ key: 'o2', reason: 'Already done.' }],
    });
    expect(sent).toEqual(['o1']);
  });
});
