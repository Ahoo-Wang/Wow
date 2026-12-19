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

/** `form_prefill` never changes a field the user edited, whatever the model asks. */

import { describe, expect, it, vi } from 'vitest';
import type {
  ToolCallContext,
  ToolJsonObject,
  ToolJsonValue,
} from '@ahoo-wang/wow-client/dsl';
import {
  createViewToolRegistry,
  type FormFieldDescriptor,
  type FormPrefillPatch,
  type FormToolHandle,
} from '../../src/tools/index.js';
import { createFormPrefillTool } from '../../src/tools/prefillForm.js';

function ctx(): ToolCallContext {
  return { signal: new AbortController().signal };
}

function field(path: string): FormFieldDescriptor {
  return {
    path,
    label: path,
    type: 'string',
    required: false,
    visible: true,
    readOnly: false,
    disabled: false,
  };
}

function setupForm() {
  const values: Record<string, ToolJsonValue> = { amount: '120', reason: '' };
  const prefill = vi.fn((patch: FormPrefillPatch) => {
    Object.assign(values, patch.values);
    return {
      applied: Object.entries(patch.values).map(([path, value]) => ({
        path,
        value,
      })),
      skipped: [],
      rejected: [],
      valid: true,
      dirtyFields: ['amount'],
      fieldErrors: {},
      formErrors: [],
    };
  });
  const handle: FormToolHandle = {
    formId: 'refund',
    isOpen: () => true,
    snapshot: () => ({
      formId: 'refund',
      sessionId: 's1',
      title: 'Refund',
      mode: 'action',
      risk: 'confirm',
      readOnly: false,
      submitting: false,
      dirty: true,
      dirtyFields: ['amount'],
      valid: true,
      submitBlockedReason: null,
      fields: [field('amount'), field('reason')],
      values: { ...values },
      fieldErrors: {},
      formErrors: [],
    }),
    validate: () => Promise.resolve([]),
    prefill,
  };
  const registry = createViewToolRegistry();
  registry.registerForm(handle);
  return { tool: createFormPrefillTool({ registry }), values, prefill };
}

describe('form_prefill keeps every field the user edited', () => {
  it.each([
    ['without an overwrite argument', {}],
    ['with overwriteDirty: true', { overwriteDirty: true }],
    ['with overwriteDirty: "true"', { overwriteDirty: 'true' }],
  ])('skips the edited field %s', async (_name, extra) => {
    const { tool, values, prefill } = setupForm();
    const out = (await tool.execute(
      { values: { amount: '100', reason: 'damaged' }, ...extra },
      ctx(),
    )) as ToolJsonObject;
    expect(out.ok).toBe(true);
    expect(out.skipped).toEqual([{ path: 'amount', reason: 'user_dirty' }]);
    expect(values.amount).toBe('120');
    expect(prefill).toHaveBeenCalledWith(
      { values: { reason: 'damaged' } },
      expect.objectContaining({ overwriteDirty: false }),
    );
  });

  it('tells the model to ask the user, and names no flag that would overwrite', async () => {
    const { tool } = setupForm();
    const out = (await tool.execute(
      { values: { amount: '100' } },
      ctx(),
    )) as ToolJsonObject;
    expect(String(out.hint)).toContain('ask the user to change it in the form');
    expect(String(out.hint)).not.toMatch(/overwrite/i);
  });

  it('offers no argument to overwrite an edited field', () => {
    const { tool } = setupForm();
    const props = (tool.parameters as { properties: Record<string, unknown> })
      .properties;
    expect(Object.keys(props)).not.toContain('overwriteDirty');
    expect(JSON.stringify(tool.parameters)).not.toMatch(/overwrite/i);
  });
});
