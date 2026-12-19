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
import { afterEach, describe, expect, it, vi } from 'vitest';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '@ahoo-wang/wow-client/dsl';
import { actions, type RecordAction } from '../../src/index.js';
import { ToolRegistryContext } from '../../src/react/index.js';
import {
  createViewToolRegistry,
  type FormToolHandle,
} from '../../src/tools/index.js';
import { createFormPrefillTool } from '../../src/tools/prefillForm.js';
import { DataWorkbench } from '../../src/ui/index.js';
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
    <ToolRegistryContext.Provider value={registry}>
      <DataWorkbench
        engine={harness.engine}
        definitionId="orders"
        instanceId="orders-1"
        record={{ actions: actions([refund(run)]) }}
      />
    </ToolRegistryContext.Provider>,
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
