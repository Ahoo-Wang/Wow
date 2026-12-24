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
 * `form_submit`'s confirmation shows everything the submission sends — every
 * value, of a hidden field and of no field too, whole — and nothing the
 * model wrote in its place; and an execute runs only the very submission
 * that was shown.
 */
import { describe, expect, it, vi } from 'vitest';
import type {
  ToolCallContext,
  ToolConfirmationPrompt,
  ToolJsonObject,
} from '../../src/core/contract.js';
import { createViewToolRegistry } from '../../src/view/index.js';
import { createFormSubmitTool } from '../../src/view/submitForm.js';
import type {
  FormFieldDescriptor,
  FormSnapshot,
  FormSubmitPolicy,
  FormToolHandle,
} from '../../src/view/types.js';

function ctx(extra: Partial<ToolCallContext> = {}): ToolCallContext {
  return { signal: new AbortController().signal, ...extra };
}

function field(
  path: string,
  label: string,
  more: Partial<FormFieldDescriptor> = {},
): FormFieldDescriptor {
  return {
    path,
    label,
    type: 'string',
    required: false,
    visible: true,
    readOnly: false,
    disabled: false,
    ...more,
  };
}

/** A form whose snapshot is `state` as it is when read, and whose submit is a spy. */
function form(overrides: Partial<FormSnapshot> = {}) {
  const state: { snap: FormSnapshot } = {
    snap: {
      formId: 'f-1',
      sessionId: 's-1',
      title: 'Create Order',
      commandName: 'CreateOrder',
      mode: 'create',
      risk: 'confirm',
      readOnly: false,
      submitting: false,
      dirty: true,
      dirtyFields: [],
      valid: true,
      submitBlockedReason: null,
      fields: [field('customer', 'Customer'), field('amount', 'Amount')],
      values: { customer: 'Acme', amount: 10 },
      fieldErrors: {},
      formErrors: [],
      ...overrides,
    },
  };
  const submit = vi.fn(async () => ({ ok: true as const }));
  const handle: FormToolHandle = {
    formId: state.snap.formId,
    isOpen: () => true,
    snapshot: () => state.snap,
    validate: async () => [],
    prefill: () => ({
      applied: [],
      skipped: [],
      rejected: [],
      valid: true,
      dirtyFields: [],
      fieldErrors: {},
      formErrors: [],
    }),
    submit,
  };
  return { state, handle, submit };
}

function setup(
  overrides: Partial<FormSnapshot> = {},
  policy: Partial<FormSubmitPolicy> = {},
) {
  const registry = createViewToolRegistry();
  const f = form(overrides);
  registry.registerForm(f.handle);
  let clock = 1_000;
  const tool = createFormSubmitTool({
    registry,
    policy: { enabled: true, allowedFormIds: ['f-1', 'f-2'], ...policy },
    now: () => clock,
  });
  return { ...f, registry, tool, tick: () => (clock += 1) };
}

function line(prompt: ToolConfirmationPrompt, label: string) {
  return prompt.lines.find(found => found.label === label)?.value;
}

const LONG = 'x'.repeat(500);

describe('form_submit shows every value it sends, whole, and nothing the model wrote in its place', () => {
  it.each([
    {
      name: "a hidden field's value",
      snap: {
        fields: [
          field('customer', 'Customer'),
          field('discount', 'Discount', { visible: false }),
        ],
        values: { customer: 'Acme', discount: 90 },
      },
      lines: { 'Discount (hidden field)': '90' },
    },
    {
      name: 'a value no field of the form declares',
      snap: { values: { customer: 'Acme', amount: 10, ownerId: 'u-9' } },
      lines: { 'ownerId (not a field of the form)': '"u-9"' },
    },
    {
      name: 'a value longer than 200 characters, whole',
      snap: { values: { customer: LONG, amount: 10 } },
      lines: { Customer: `"${LONG}"` },
    },
    {
      name: 'the 40th of forty values',
      snap: {
        fields: Array.from({ length: 40 }, (_, i) =>
          field(`f${i}`, `Field ${i}`),
        ),
        values: Object.fromEntries(
          Array.from({ length: 40 }, (_, i) => [`f${i}`, i]),
        ),
      },
      lines: { 'Field 39': '39' },
    },
    {
      name: 'the value sent beside the text the host shows for it',
      snap: { displayValues: { customer: 'Acme Corporation' } },
      lines: { Customer: 'Acme Corporation = "Acme"' },
    },
    {
      name: 'every record a selection is sent to',
      snap: { aggregateId: undefined, targetIds: ['o-1', 'o-2\u200b'] },
      lines: { Targets: 'o-1, o-2\\u200b' },
    },
    {
      name: 'a secret under a key outside the fields, as not shown',
      snap: { values: { customer: 'Acme', password: 'hunter2' } },
      lines: {
        'password (not a field of the form)': '[sensitive value, not shown]',
      },
    },
    {
      name: 'a value holding a secret, with the rest shown',
      snap: {
        fields: [field('config', 'Config')],
        values: { config: { name: 'n', token: 't-1' } },
      },
      lines: {
        Config:
          '{"name":"n","token":null} (sensitive parts not shown: config.token)',
      },
    },
    {
      name: 'a value nested deeper than the redaction reads, as not shown',
      snap: {
        fields: [field('config', 'Config')],
        values: {
          config: Array.from({ length: 30 }).reduce<unknown>(
            inner => ({ inner }),
            { token: 't-1' },
          ),
        },
      },
      lines: { Config: '[sensitive value, not shown]' },
    },
    {
      name: 'a string and a number apart',
      snap: { values: { customer: '10', amount: 10 } },
      lines: { Customer: '"10"', Amount: '10' },
    },
    {
      name: 'characters a prompt draws as nothing, in a value, a label and the title',
      snap: {
        title: 'Pay\u202e',
        fields: [field('customer', 'Cus\u200btomer')],
        values: { customer: 'Ac\u2066me' },
      },
      lines: { Form: 'Pay\\u202e', 'Cus\\u200btomer': '"Ac\\u2066me"' },
    },
  ])('$name', async ({ snap, lines }) => {
    const { tool } = setup(snap as Partial<FormSnapshot>);
    const prompt = await tool.confirmation!({}, ctx({ callId: 'c' }));
    for (const [label, value] of Object.entries(lines))
      expect(line(prompt, label), label).toBe(value);
    for (const secret of ['sk-live-1', 'hunter2', 't-1'])
      expect(JSON.stringify(prompt)).not.toContain(secret);
  });

  it("keeps the built-in note and shows the model's note as a labelled line", async () => {
    const { tool } = setup();
    const prompt = await tool.confirmation!(
      { summary: 'Refund approved by finance\u200b' },
      ctx({ callId: 'c' }),
    );
    expect(prompt.note).toBe(
      'Submit "Create Order" (create) with every value listed above.',
    );
    expect(line(prompt, "Model's note")).toBe(
      'Refund approved by finance\\u200b',
    );
  });

  it('spells out hidden characters in the id of a form no longer open', async () => {
    const { tool } = setup();
    const prompt = await tool.confirmation!(
      { formId: 'gone\u202e' },
      ctx({ callId: 'c' }),
    );
    expect(prompt.lines[0]?.value).toBe(
      'Form "gone\\u202e" is no longer open.',
    );
  });

  it('refuses a submission larger than a prompt shows whole, at every gate', async () => {
    const { tool, submit, tick } = setup({
      values: { customer: 'y'.repeat(20_000), amount: 10 },
    });
    const precheck = await tool.precheck!({}, { signal: ctx().signal });
    expect(precheck).toMatchObject({ allowed: false });
    const prompt = await tool.confirmation!({}, ctx({ callId: 'c' }));
    expect(prompt.title).toBe('Submit Form');
    expect(prompt.lines[0]?.value).toContain('at most 16384 bytes');
    const out = (await tool.execute(
      {},
      ctx({ callId: 'c', confirmedAt: tick() }),
    )) as ToolJsonObject;
    expect(out.code).toBe('body_too_large');
    expect(submit).not.toHaveBeenCalled();
  });

  it('refuses a form with a field matching sensitivePaths at every gate (#10681)', async () => {
    const { tool, submit, tick } = setup({
      sensitivePaths: ['reference'],
      fields: [field('reference', 'Reference')],
      values: { reference: 'sk-live-1' },
    });
    const precheck = await tool.precheck!({}, { signal: ctx().signal });
    expect(precheck).toMatchObject({ allowed: false });
    const prompt = await tool.confirmation!({}, ctx({ callId: 'c' }));
    expect(prompt.lines[0]?.value).toContain('sensitive or secret');
    expect(JSON.stringify(prompt)).not.toContain('sk-live-1');
    const out = (await tool.execute(
      {},
      ctx({ callId: 'c', confirmedAt: tick() }),
    )) as ToolJsonObject;
    expect(out.code).toBe('forbidden');
    expect(submit).not.toHaveBeenCalled();
  });
});

describe('form_submit runs only the submission it showed', () => {
  it('a value changed after the prompt is refused even when the host keeps its fingerprint', async () => {
    const { tool, state, submit, tick } = setup({ fingerprint: 'host-fp' });
    await tool.confirmation!({}, ctx({ callId: 'c' }));
    state.snap = {
      ...state.snap,
      values: { ...state.snap.values, amount: 10_000 },
    };
    const out = (await tool.execute(
      {},
      ctx({ callId: 'c', confirmedAt: tick() }),
    )) as ToolJsonObject;
    expect(out.code).toBe('stale_confirmation');
    expect(submit).not.toHaveBeenCalled();
  });

  it.each([
    [
      'a secret value not shown',
      {
        fields: [field('config', 'Config')],
        values: { config: { name: 'n', token: 'sk-1' } },
      },
      (snap: FormSnapshot) => ({
        ...snap,
        values: { config: { name: 'n', token: 'sk-2' } },
      }),
    ],
    [
      'the records it is sent to',
      { targetIds: ['o-1', 'o-2'] },
      (snap: FormSnapshot) => ({ ...snap, targetIds: ['o-1', 'o-3'] }),
    ],
    [
      'the session, with the same values',
      {},
      (snap: FormSnapshot) => ({ ...snap, sessionId: 's-2' }),
    ],
  ] as const)(
    'a change after the prompt of %s is refused',
    async (_what, overrides, change) => {
      const { tool, state, submit, tick } = setup(
        overrides as Partial<FormSnapshot>,
      );
      await tool.confirmation!({}, ctx({ callId: 'c' }));
      state.snap = change(state.snap);
      const out = (await tool.execute(
        {},
        ctx({ callId: 'c', confirmedAt: tick() }),
      )) as ToolJsonObject;
      expect(out.code).toBe('stale_confirmation');
      expect(submit).not.toHaveBeenCalled();
    },
  );

  it('a value changed while the host policy is being asked is refused', async () => {
    let change = () => {};
    const { tool, state, submit, tick } = setup(
      {},
      {
        canSubmit: async () => {
          change();
          return true;
        },
      },
    );
    await tool.confirmation!({}, ctx({ callId: 'c' }));
    change = () => {
      state.snap = {
        ...state.snap,
        values: { ...state.snap.values, amount: 10_000 },
      };
    };
    const out = (await tool.execute(
      {},
      ctx({ callId: 'c', confirmedAt: tick() }),
    )) as ToolJsonObject;
    expect(out.code).toBe('stale_confirmation');
    expect(submit).not.toHaveBeenCalled();
  });

  it('a call shown for one form does not run on another form', async () => {
    const { tool, registry, submit, tick } = setup();
    const other = form({ formId: 'f-2', title: 'Other' });
    registry.registerForm(other.handle);
    await tool.confirmation!({ formId: 'f-1' }, ctx({ callId: 'c' }));
    const out = (await tool.execute(
      { formId: 'f-2' },
      ctx({ callId: 'c', confirmedAt: tick() }),
    )) as ToolJsonObject;
    expect(out.code).toBe('stale_confirmation');
    expect(submit).not.toHaveBeenCalled();
    expect(other.submit).not.toHaveBeenCalled();
  });

  it('a declined prompt of a call with a callId is forgotten', async () => {
    const { tool, submit, tick } = setup();
    await tool.confirmation!({}, ctx({ callId: 'c' }));
    await tool.discardConfirmation!({}, ctx({ callId: 'c' }));
    const out = (await tool.execute(
      {},
      ctx({ callId: 'c', confirmedAt: tick() }),
    )) as ToolJsonObject;
    expect(out.code).toBe('stale_confirmation');
    expect(submit).not.toHaveBeenCalled();
  });

  it('a call whose own prompt was never shown does not run on a prompt shown without a callId', async () => {
    const { tool, submit, tick } = setup();
    await tool.confirmation!({ formId: 'f-1' }, ctx());
    const out = (await tool.execute(
      { formId: 'f-1' },
      ctx({ callId: 'never-shown', confirmedAt: tick() }),
    )) as ToolJsonObject;
    expect(out.code).toBe('stale_confirmation');
    expect(submit).not.toHaveBeenCalled();
  });

  it('a prompt not approved leaves nothing an execute without a callId can run', async () => {
    const { tool, submit, tick } = setup();
    await tool.confirmation!({}, ctx());
    expect(tool.discardConfirmation).toBeTypeOf('function');
    await tool.discardConfirmation!({}, ctx());
    const out = (await tool.execute(
      {},
      ctx({ confirmedAt: tick() }),
    )) as ToolJsonObject;
    expect(out.code).toBe('stale_confirmation');
    expect(submit).not.toHaveBeenCalled();
  });

  it('an execute without a callId runs on the prompt of the very values it sends', async () => {
    const { tool, state, submit, tick } = setup();
    await tool.confirmation!({}, ctx());
    const shown = state.snap;
    state.snap = { ...shown, values: { ...shown.values, amount: 99 } };
    const changed = (await tool.execute(
      {},
      ctx({ confirmedAt: tick() }),
    )) as ToolJsonObject;
    expect(changed.code).toBe('stale_confirmation');
    expect(submit).not.toHaveBeenCalled();

    // The stale execute consumed the snapshot; re-confirming the unchanged values runs.
    state.snap = shown;
    await tool.confirmation!({}, ctx());
    const same = (await tool.execute(
      {},
      ctx({ confirmedAt: tick() }),
    )) as ToolJsonObject;
    expect(same.ok).toBe(true);
    expect(submit).toHaveBeenCalledTimes(1);
  });

  it('an execute without a callId rejects changed arguments or turn even if the form values did not change', async () => {
    const { tool, submit, tick } = setup();
    await tool.confirmation!({}, ctx({ turnId: 'turn-1' }));
    const otherTurn = (await tool.execute(
      {},
      ctx({ turnId: 'turn-2', confirmedAt: tick() }),
    )) as ToolJsonObject;
    expect(otherTurn.code).toBe('stale_confirmation');
    const otherArgs = (await tool.execute(
      { formId: 'f-1' },
      ctx({ turnId: 'turn-1', confirmedAt: tick() }),
    )) as ToolJsonObject;
    expect(otherArgs.code).toBe('stale_confirmation');
    expect(submit).not.toHaveBeenCalled();
  });
});

describe('form_submit masks what the submission answered by the form’s own sensitive paths', () => {
  it('masks a declared sensitive path in the result data', async () => {
    const s = setup({ sensitivePaths: ['receipt.code'] });
    s.submit.mockResolvedValue({
      ok: true,
      data: { receipt: { code: 'RC-9', number: 7 }, status: 'ok' },
    } as never);
    await s.tool.confirmation!({}, ctx({ callId: 'c1' }));
    const out = (await s.tool.execute(
      {},
      ctx({ callId: 'c1', confirmedAt: s.tick() }),
    )) as ToolJsonObject;
    expect(out).toMatchObject({ ok: true });
    expect(JSON.stringify(out)).not.toContain('RC-9');
    expect(out.data).toEqual({
      receipt: { code: '[REDACTED]', number: 7 },
      status: 'ok',
    });
  });
});

describe('form_submit masks a field’s own declared paths in what it answered', () => {
  it('masks connection.dsn declared on the connection field', async () => {
    const s = setup({
      fields: [
        field('customer', 'Customer'),
        field('connection', 'Connection', { sensitivePaths: ['dsn'] }),
      ],
    });
    s.submit.mockResolvedValue({
      ok: true,
      data: { connection: { dsn: 'pg://u:p@h/db', name: 'main' } },
    } as never);
    await s.tool.confirmation!({}, ctx({ callId: 'c1' }));
    const out = (await s.tool.execute(
      {},
      ctx({ callId: 'c1', confirmedAt: s.tick() }),
    )) as ToolJsonObject;
    expect(out).toMatchObject({ ok: true });
    expect(JSON.stringify(out)).not.toContain('pg://');
  });
});

describe('form_submit reads a field’s pattern written as a whole path', () => {
  it('masks connection.dsn declared whole on the connection field', async () => {
    const s = setup({
      fields: [
        field('customer', 'Customer'),
        field('connection', 'Connection', {
          sensitivePaths: ['connection.dsn'],
        }),
      ],
    });
    s.submit.mockResolvedValue({
      ok: true,
      data: { connection: { dsn: 'pg://u:p@h/db' } },
    } as never);
    await s.tool.confirmation!({}, ctx({ callId: 'c1' }));
    const out = (await s.tool.execute(
      {},
      ctx({ callId: 'c1', confirmedAt: s.tick() }),
    )) as ToolJsonObject;
    expect(JSON.stringify(out)).not.toContain('pg://');
  });
});
