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
 * An action dialog's dirty set is what the reader edited in it: a tool's own
 * prefill never counts as the reader's, and what the reader typed is never
 * overwritten by a prefill.
 */

import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { StrictMode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import {
  ActionInputError,
  actions,
  type RecordAction,
} from '@ahoo-wang/wow-view-engine';
import {
  ToolRegistryProvider,
  useRegisterPendingActionForm,
} from '../../src/registry/index.js';
import {
  useRecordActions,
  type RecordActionsController,
} from '@ahoo-wang/wow-view-engine/react';
import {
  createViewToolRegistry,
  type FormPrefillResult,
  type FormToolHandle,
} from '../../src/view/index.js';
import { createFormPrefillTool } from '../../src/view/prefillForm.js';
import { DataWorkbench } from '@ahoo-wang/wow-view-engine/ui';
import { setup } from '../fixtures/ui.js';

afterEach(() => cleanup());

function ctx(): ToolCallContext {
  return { signal: new AbortController().signal };
}

function refund(run: RecordAction['run']): RecordAction {
  return {
    id: 'refund',
    label: 'Refund',
    form: {
      amount: { label: 'Amount', input: 'number' },
      reason: { label: 'Reason' },
    },
    run,
  };
}

async function openRefund(run: RecordAction['run'] = vi.fn()) {
  const harness = setup();
  const registry = createViewToolRegistry();
  const prefill = createFormPrefillTool({ registry });
  render(
    <ToolRegistryProvider registry={registry}>
      <DataWorkbench
        engine={harness.engine}
        definitionId="orders"
        instanceId="orders-1"
        record={{ actions: actions([refund(run)]) }}
      />
    </ToolRegistryProvider>,
  );
  await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));
  const row = screen
    .getAllByRole('row')
    .find(item => within(item).queryByLabelText('Select o-1'))!;
  await userEvent.click(
    within(row).getByRole('button', { name: 'Actions for o-1' }),
  );
  await userEvent.click(
    await screen.findByRole('menuitem', { name: 'Refund' }),
  );
  const dialog = await screen.findByRole('dialog');
  const form = (): FormToolHandle => {
    const resolved = registry.resolveForm();
    if (resolved.status !== 'ok') throw new Error('no open action form');
    return resolved.entry.handle;
  };
  await waitFor(() => expect(form().isOpen()).toBe(true));
  const type = (label: string, value: string) =>
    act(() => {
      fireEvent.change(within(dialog).getByLabelText(label), {
        target: { value },
      });
    });
  const fill = async (values: ToolJsonObject) => {
    let out: ToolJsonObject | undefined;
    await act(async () => {
      out = (await prefill.execute({ values }, ctx())) as ToolJsonObject;
    });
    return out!;
  };
  return { dialog, form, type, fill };
}

describe('an action dialog’s dirty set is the reader’s edits', () => {
  it('keeps what the reader typed when a prefill names the same field, and sends it', async () => {
    const run = vi.fn(() => Promise.resolve());
    const { dialog, form, type, fill } = await openRefund(run);
    type('Amount', '120');
    expect(form().snapshot().dirtyFields).toEqual(['amount']);

    const out = await fill({ amount: 100, reason: 'damaged' });
    expect(out.skipped).toEqual([{ path: 'amount', reason: 'user_dirty' }]);
    expect(out.applied).toEqual([{ path: 'reason', value: 'damaged' }]);
    expect(form().snapshot().values).toMatchObject({
      amount: 120,
      reason: 'damaged',
    });

    await userEvent.click(
      within(dialog).getByRole('button', { name: 'Refund' }),
    );
    await waitFor(() =>
      expect(run).toHaveBeenCalledWith(
        expect.objectContaining({ key: 'o-1' }),
        { amount: 120, reason: 'damaged' },
        { signal: expect.any(AbortSignal) },
      ),
    );
  });

  it('lets a tool correct its own earlier prefill: the tool’s writes are not the reader’s', async () => {
    const { form, fill } = await openRefund();
    await fill({ reason: 'damaged' });
    expect(form().snapshot().dirtyFields).toEqual([]);
    expect(form().snapshot().dirty).toBe(false);

    const out = await fill({ reason: 'late' });
    expect(out.skipped).toEqual([]);
    expect(out.applied).toEqual([{ path: 'reason', value: 'late' }]);
    expect(form().snapshot().values.reason).toBe('late');
  });

  it('counts a field the reader typed over the tool’s prefill as the reader’s', async () => {
    const { form, type, fill } = await openRefund();
    await fill({ reason: 'damaged' });
    type('Reason', 'broken in transit');
    expect(form().snapshot().dirtyFields).toEqual(['reason']);

    const out = await fill({ reason: 'late' });
    expect(out.skipped).toEqual([{ path: 'reason', reason: 'user_dirty' }]);
    expect(form().snapshot().values.reason).toBe('broken in transit');
  });

  it('keeps a field the reader edited and then typed back to how it opened as edited', async () => {
    const { form, type, fill } = await openRefund();
    type('Reason', 'x');
    type('Reason', '');
    expect(form().snapshot().dirtyFields).toEqual(['reason']);
    const out = await fill({ reason: 'late' });
    expect(out.skipped).toEqual([{ path: 'reason', reason: 'user_dirty' }]);
  });

  it('opens with nothing edited', async () => {
    const { form } = await openRefund();
    expect(form().snapshot().dirty).toBe(false);
    expect(form().snapshot().dirtyFields).toEqual([]);
  });
});

interface HookHarness {
  ctrl: () => RecordActionsController;
  form: () => FormToolHandle;
  fill: (values: ToolJsonObject) => Promise<ToolJsonObject>;
}

function hookHarness(
  declared: readonly RecordAction[],
  selection: readonly string[] = [],
): HookHarness {
  const registry = createViewToolRegistry();
  const prefill = createFormPrefillTool({ registry });
  const rows = [
    { key: 'o1', data: { id: 'o1', status: 'NEW' } },
    { key: 'o2', data: { id: 'o2', status: 'SHIPPED' } },
  ];
  let ctrl!: RecordActionsController;
  function Harness() {
    const c = useRecordActions({
      actions: actions([...declared]),
      table: {
        rows,
        selection,
        selectedRows: rows.filter(row => selection.includes(row.key)),
        select: () => {},
        refresh: () => {},
      },
    });
    ctrl = c;
    useRegisterPendingActionForm(c);
    return null;
  }
  render(
    <StrictMode>
      <ToolRegistryProvider registry={registry}>
        <Harness />
      </ToolRegistryProvider>
    </StrictMode>,
  );
  return {
    ctrl: () => ctrl,
    form: () => {
      const resolved = registry.resolveForm();
      if (resolved.status !== 'ok') throw new Error('no open action form');
      return resolved.entry.handle;
    },
    fill: async values => {
      let out: ToolJsonObject | undefined;
      await act(async () => {
        out = (await prefill.execute({ values }, ctx())) as ToolJsonObject;
      });
      return out!;
    },
  };
}

const refundForm = {
  amount: { label: 'Amount', input: 'number' as const },
  reason: { label: 'Reason' },
};

describe('the dialog’s edits are counted where the reader makes them', () => {
  it('never counts the tool’s write as the reader’s, even when looked at before it renders', async () => {
    const h = hookHarness([
      { id: 'refund', label: 'Refund', form: refundForm, run: vi.fn() },
    ]);
    act(() =>
      h.ctrl().start('refund', 'row', { key: 'o1', data: { id: 'o1' } }),
    );
    const tool = createFormPrefillTool({
      registry: (() => {
        const r = createViewToolRegistry();
        r.registerForm(h.form());
        return r;
      })(),
    });
    let first: ToolJsonObject | undefined;
    let second: ToolJsonObject | undefined;
    await act(async () => {
      first = (await tool.execute(
        { values: { reason: 'damaged' } },
        ctx(),
      )) as ToolJsonObject;
      expect(h.form().snapshot().dirtyFields).toEqual([]);
      second = (await tool.execute(
        { values: { reason: 'late' } },
        ctx(),
      )) as ToolJsonObject;
    });
    expect(first!.applied).toEqual([{ path: 'reason', value: 'damaged' }]);
    expect(second!.skipped).toEqual([]);
    expect(h.form().snapshot().values.reason).toBe('late');
    expect(h.form().snapshot().dirtyFields).toEqual([]);
  });

  it('keeps the reader’s edits when only the eligible records are kept', async () => {
    const h = hookHarness(
      [
        {
          id: 'refund',
          label: 'Refund',
          form: refundForm,
          available: row => (row.data.status === 'NEW' ? true : 'Shipped.'),
          run: vi.fn(),
        },
      ],
      ['o1', 'o2'],
    );
    act(() => h.ctrl().start('refund', 'bulk'));
    act(() => h.ctrl().setInput('amount', 120));
    act(() => h.ctrl().onlyAble());
    expect(h.ctrl().pending?.keys).toEqual(['o1']);
    expect(h.form().snapshot().dirtyFields).toEqual(['amount']);
    const out = await h.fill({ amount: 100 });
    expect(out.skipped).toEqual([{ path: 'amount', reason: 'user_dirty' }]);
    expect(h.ctrl().pending?.input.amount).toBe(120);
  });

  it('keeps the reader’s edits when the source hands the form back', async () => {
    const run = vi
      .fn()
      .mockRejectedValueOnce(
        new ActionInputError('Too much.', { amount: 'Over the limit.' }),
      )
      .mockResolvedValue(undefined);
    const h = hookHarness([
      { id: 'refund', label: 'Refund', form: refundForm, run },
    ]);
    act(() =>
      h.ctrl().start('refund', 'row', { key: 'o1', data: { id: 'o1' } }),
    );
    act(() => {
      h.ctrl().setInput('amount', 900);
      h.ctrl().setInput('reason', 'damaged');
    });
    act(() => h.ctrl().confirm());
    await waitFor(() => expect(h.ctrl().pending?.returned).toBeDefined());
    expect(h.form().snapshot().dirtyFields).toEqual(['amount', 'reason']);
    const out = await h.fill({ reason: 'late' });
    expect(out.skipped).toEqual([{ path: 'reason', reason: 'user_dirty' }]);
    expect(h.ctrl().pending?.input.reason).toBe('damaged');
  });

  it('does not count a value the option list cleared as the reader’s edit', async () => {
    const h = hookHarness([
      {
        id: 'tag',
        label: 'Tag',
        form: {
          kind: {
            label: 'Kind',
            optionsFor: () =>
              Promise.resolve([
                { value: 'a', label: 'A' },
                { value: 'b', label: 'B' },
              ]),
          },
        },
        run: vi.fn(),
      },
    ]);
    act(() =>
      h
        .ctrl()
        .start(
          'tag',
          'row',
          { key: 'o1', data: { id: 'o1' } },
          { kind: 'gone' },
        ),
    );
    await waitFor(() =>
      expect(h.ctrl().pending?.fieldOptions?.kind?.status).toBe('ready'),
    );
    expect(h.ctrl().pending?.input.kind).toBeUndefined();
    expect(h.form().snapshot().dirtyFields).toEqual([]);
    const out = await h.fill({ kind: 'a' });
    expect(out.applied).toEqual([{ path: 'kind', value: 'a' }]);
  });

  it('writes nothing while no action waits', () => {
    const h = hookHarness([
      { id: 'refund', label: 'Refund', form: refundForm, run: vi.fn() },
    ]);
    act(() => {
      h.ctrl().setInput('amount', 1);
      h.ctrl().fillInput?.('amount', 2);
    });
    expect(h.ctrl().pending).toBeNull();
  });

  it('keeps the reader’s entry over a tool fill applied in the same moment', () => {
    const h = hookHarness([
      { id: 'refund', label: 'Refund', form: refundForm, run: vi.fn() },
    ]);
    act(() =>
      h.ctrl().start('refund', 'row', { key: 'o1', data: { id: 'o1' } }),
    );
    act(() => {
      h.ctrl().setInput('amount', 120);
      h.ctrl().fillInput?.('amount', 100);
    });
    expect(h.ctrl().pending?.input.amount).toBe(120);
    expect(h.ctrl().pending?.edited).toEqual(['amount']);
  });

  it.each([
    ['without options', undefined],
    ['with overwriteDirty false', { overwriteDirty: false }],
    ['with overwriteDirty true', { overwriteDirty: true }],
  ])(
    'a direct prefill of the handle %s never changes a field the reader edited',
    async (_n, options) => {
      const h = hookHarness([
        { id: 'refund', label: 'Refund', form: refundForm, run: vi.fn() },
      ]);
      act(() =>
        h.ctrl().start('refund', 'row', { key: 'o1', data: { id: 'o1' } }),
      );
      act(() => h.ctrl().setInput('amount', 120));
      let out: FormPrefillResult | undefined;
      await act(async () => {
        out = await h.form().prefill({ values: { amount: 100 } }, options);
      });
      expect(out!.skipped).toEqual([{ path: 'amount', reason: 'user_dirty' }]);
      expect(h.ctrl().pending?.input.amount).toBe(120);
    },
  );
});
