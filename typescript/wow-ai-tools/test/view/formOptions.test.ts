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
  ToolJsonValue,
} from '../../src/core/contract.js';
import {
  createViewToolRegistry,
  type FormFieldDescriptor,
  type FormPrefillPatch,
  type FormToolHandle,
} from '../../src/view/index.js';
import { createFormPrefillTool } from '../../src/view/prefillForm.js';

function ctx(): ToolCallContext {
  return { signal: new AbortController().signal };
}

function setupOptionsForm(
  fields: readonly FormFieldDescriptor[],
  dirtyFields: readonly string[] = [],
) {
  const received: FormPrefillPatch[] = [];
  const prefill = vi.fn((patch: FormPrefillPatch) => {
    received.push(patch);
    return {
      applied: Object.entries(patch.values).map(([path, value]) => ({
        path,
        value,
      })),
      skipped: [],
      rejected: [],
      valid: true,
      dirtyFields: [],
      fieldErrors: {},
      formErrors: [],
    };
  });
  const handle: FormToolHandle = {
    formId: 'opts',
    isOpen: () => true,
    snapshot: () => ({
      formId: 'opts',
      sessionId: 's1',
      title: 'Options Form',
      mode: 'create',
      risk: 'confirm',
      readOnly: false,
      submitting: false,
      dirty: false,
      dirtyFields,
      valid: true,
      submitBlockedReason: null,
      fields,
      values: {},
      fieldErrors: {},
      formErrors: [],
    }),
    validate: () => Promise.resolve([]),
    prefill,
  };
  const registry = createViewToolRegistry();
  registry.registerForm(handle);
  return { tool: createFormPrefillTool({ registry }), received, prefill };
}

describe('GT-AI-02 form_prefill option value normalization and label matching', () => {
  const FIELDS: readonly FormFieldDescriptor[] = [
    {
      path: 'priority',
      label: 'Priority',
      type: 'enum',
      required: true,
      visible: true,
      readOnly: false,
      disabled: false,
      options: [
        { value: 1, label: 'High' },
        { value: 2, label: 'Medium' },
        { value: 3, label: 'Archived', disabled: true },
      ],
    },
    {
      path: 'code',
      label: 'Code',
      type: 'enum',
      required: false,
      visible: true,
      readOnly: false,
      disabled: false,
      options: [
        { value: '1', label: 'First' },
        { value: '2', label: 'Second' },
      ],
    },
    {
      path: 'tags',
      label: 'Tags',
      type: 'multi_enum',
      required: false,
      visible: true,
      readOnly: false,
      disabled: false,
      options: [
        { value: 1, label: 'Red' },
        { value: 'blue', label: 'Blue' },
      ],
    },
    {
      path: 'dup',
      label: 'Duplicate Label',
      type: 'enum',
      required: false,
      visible: true,
      readOnly: false,
      disabled: false,
      options: [
        { value: 'a', label: 'Same' },
        { value: 'b', label: 'Same' },
      ],
    },
    {
      path: 'flag',
      label: 'Flag',
      type: 'enum',
      required: false,
      visible: true,
      readOnly: false,
      disabled: false,
      options: [
        { value: true, label: 'Yes' },
        { value: false, label: 'No' },
      ],
    },
  ];

  it('normalizes unambiguous string/number coercions, boolean text, and unique labels to canonical option values', async () => {
    const { tool, received } = setupOptionsForm(FIELDS);
    const out = (await tool.execute(
      {
        values: {
          priority: '1',
          code: 2,
          tags: ['1', 'Blue', 1],
          flag: 'true',
        },
      },
      ctx(),
    )) as ToolJsonObject;

    expect(out.ok).toBe(true);
    expect(out.rejected).toEqual([]);
    expect(received).toHaveLength(1);
    expect(received[0].values).toEqual({
      priority: 1,
      code: '2',
      tags: [1, 'blue'],
      flag: true,
    });
  });

  it('matches unambiguous case-insensitive trimmed option labels', async () => {
    const { tool, received } = setupOptionsForm(FIELDS);
    const out = (await tool.execute(
      { values: { priority: '  high ' } },
      ctx(),
    )) as ToolJsonObject;

    expect(out.ok).toBe(true);
    expect(out.rejected).toEqual([]);
    expect(received[0].values).toEqual({ priority: 1 });
  });

  it('rejects ambiguous labels, disabled options, non-canonical numeric strings, and invalid values', async () => {
    const { tool, prefill } = setupOptionsForm(FIELDS);
    const out = (await tool.execute(
      {
        values: {
          dup: 'Same',
          priority: 'Archived',
          code: '01',
          flag: 1,
        } as Record<string, ToolJsonValue>,
      },
      ctx(),
    )) as ToolJsonObject;

    expect(out.ok).toBe(true);
    expect(prefill).not.toHaveBeenCalled();
    const rejected = out.rejected as readonly {
      path: string;
      reason: string;
      message: string;
    }[];
    expect(rejected.map(r => r.path).sort()).toEqual([
      'code',
      'dup',
      'flag',
      'priority',
    ]);
    expect(rejected.every(r => r.reason === 'invalid_option')).toBe(true);
    expect(rejected.find(r => r.path === 'dup')!.message).toMatch(
      /ambiguous|multiple/i,
    );
    expect(rejected.find(r => r.path === 'priority')!.message).toMatch(
      /disabled/i,
    );
  });
});

/** An open enum field `f` of `options`. */
function enumField(
  options: FormFieldDescriptor['options'],
  more: Partial<FormFieldDescriptor> = {},
): FormFieldDescriptor {
  return {
    path: 'f',
    label: 'F',
    type: 'enum',
    required: false,
    visible: true,
    readOnly: false,
    disabled: false,
    options,
    ...more,
  };
}

/** What `f` was given for `raw`, or why nothing was, and what the answer warns of. */
async function prefilled(field: FormFieldDescriptor, raw: unknown) {
  const { tool, received } = setupOptionsForm([field]);
  const out = (await tool.execute(
    { values: { f: raw as ToolJsonValue } },
    ctx(),
  )) as ToolJsonObject;
  const [rejected] = out.rejected as readonly {
    reason: string;
    message: string;
  }[];
  return {
    given: received.map(patch => patch.values.f),
    reason: rejected?.reason,
    message: rejected?.message ?? '',
    warnings: (out.warnings ?? []) as readonly string[],
  };
}

const WIDE = 9007199254740992;

const LEVELS = [
  { value: 1, label: 'High' },
  { value: 2, label: 'Low' },
  { value: 1000, label: '3' },
  { value: 4, label: 'Gone', disabled: true },
];

describe('which option of a form a value names', () => {
  it.each<[string, FormFieldDescriptor, unknown, ToolJsonValue]>([
    ['the value itself', enumField(LEVELS), 1, 1],
    ['the text of a number', enumField(LEVELS), '1', 1],
    [
      'the number of a text',
      enumField([{ value: '1', label: 'First' }]),
      1,
      '1',
    ],
    [
      'the text of a boolean',
      enumField([{ value: true, label: 'Y' }]),
      'true',
      true,
    ],
    ['a label', enumField(LEVELS), 'High', 1],
    [
      'a label in another case, with spaces around',
      enumField(LEVELS),
      ' hIGH ',
      1,
    ],
    [
      'a value that is the label of another',
      enumField([
        { value: 'a', label: 'b' },
        { value: 'b', label: 'c' },
      ]),
      'b',
      'b',
    ],
    [
      'a label before one in another case',
      enumField([
        { value: 1, label: 'us' },
        { value: 2, label: 'US' },
      ]),
      'US',
      2,
    ],
    [
      'an empty value, which is an option',
      enumField([{ value: '', label: 'None' }]),
      '',
      '',
    ],
    ['null, which clears', enumField(LEVELS), null, null],
    [
      'an option listed twice, once disabled',
      enumField([
        { value: 1, label: 'Old', disabled: true },
        { value: 1, label: 'New' },
      ]),
      'Old',
      1,
    ],
    [
      'several, each once and in their order',
      enumField(LEVELS, { type: 'multi_enum' }),
      ['Low', 1, '2', 'high'],
      [2, 1],
    ],
    ['anything, where no option is listed', enumField([]), 'x', 'x'],
    [
      'anything, where the options are not known',
      enumField(undefined, { type: 'multi_enum' }),
      ['x', 'x'],
      ['x', 'x'],
    ],
  ])('takes %s', async (_what, field, raw, value) => {
    const { given, reason } = await prefilled(field, raw);
    expect(reason).toBeUndefined();
    expect(given).toEqual([value]);
  });

  it.each<[string, FormFieldDescriptor, unknown, RegExp]>([
    ['an empty text', enumField(LEVELS), '', /or null to clear/],
    ['a blank text', enumField(LEVELS), '  ', /or null to clear/],
    ['digits with a zero before', enumField(LEVELS), '01', /not among/],
    ['digits with a zero after', enumField(LEVELS), '1.0', /not among/],
    ['digits with an exponent', enumField(LEVELS), '1e3', /not among/],
    [
      'no number',
      enumField([{ value: 'NaN', label: 'n' }]),
      Number.NaN,
      /not among/,
    ],
    [
      'an endless number',
      enumField([{ value: 'Infinity', label: 'i' }]),
      Number.POSITIVE_INFINITY,
      /not among/,
    ],
    [
      'a number too wide, whose text is an option',
      enumField([{ value: String(WIDE), label: 'w' }]),
      WIDE,
      /too wide.*as a string/,
    ],
    ['one for true', enumField([{ value: true, label: 'Y' }]), 1, /not among/],
    ['a number that is only a label', enumField(LEVELS), 3, /not among/],
    ['a disabled value', enumField(LEVELS), 4, /4 \(Gone\), which is disabled/],
    [
      'a disabled label',
      enumField(LEVELS),
      'gone',
      /4 \(Gone\), which is disabled/,
    ],
    [
      'the value of one that is the label of another',
      enumField([
        { value: 5, label: 'Five' },
        { value: 6, label: '5' },
      ]),
      '5',
      /ambiguous: it names 5 \(Five\), 6 \("?5"?\)/,
    ],
    [
      'the label of two in another case',
      enumField([
        { value: 1, label: 'us' },
        { value: 2, label: 'US' },
      ]),
      'Us',
      /ambiguous/,
    ],
    [
      'null where one is required',
      enumField(LEVELS, { required: true }),
      null,
      /cannot be cleared with null/,
    ],
    ['an object', enumField(LEVELS), { value: 1 }, /not among/],
    [
      'one where several are asked',
      enumField(LEVELS, { type: 'multi_enum' }),
      1,
      /must be an array/,
    ],
    [
      'several with one that is none',
      enumField(LEVELS, { type: 'multi_enum' }),
      [1, 'nope'],
      /Entry 1 of the value for "f" is not among/,
    ],
  ])('refuses %s', async (_what, field, raw, why) => {
    const { given, reason, message } = await prefilled(field, raw);
    expect(given).toEqual([]);
    expect(reason).toBe('invalid_option');
    expect(message).toMatch(why);
  });

  it('says which option it read, only where the value given is not its own', async () => {
    const several = enumField(LEVELS, { type: 'multi_enum' });
    expect((await prefilled(several, [1, 'low'])).warnings).toEqual([
      'Read the value given for "f" as option 2 (Low).',
    ]);
    expect((await prefilled(several, [1, 2])).warnings).toEqual([]);
  });

  it('lists the options that may be chosen, with their labels, and no more than 15', async () => {
    const { message } = await prefilled(enumField(LEVELS), 'nope');
    expect(message).toContain(
      '1 (High), 2 (Low), 1000 (3) (or null to clear).',
    );
    const many = Array.from({ length: 20 }, (_, index) => ({
      value: index,
      label: `L${index}`,
    }));
    const long = (await prefilled(enumField(many), 'nope')).message;
    expect(long).toContain('14 (L14), ... (or null to clear).');
    expect(long).not.toContain('15 (L15)');
  });

  it('keeps a field the user edited, whatever option the value names', async () => {
    const { tool, prefill } = setupOptionsForm(
      [enumField(LEVELS), enumField(LEVELS, { path: 'g', readOnly: true })],
      ['f'],
    );
    const out = (await tool.execute(
      { values: { f: 'High', g: 'High' } },
      ctx(),
    )) as ToolJsonObject;
    expect(prefill).not.toHaveBeenCalled();
    expect(out.skipped).toEqual([{ path: 'f', reason: 'user_dirty' }]);
    expect(out.rejected).toMatchObject([{ path: 'g', reason: 'read_only' }]);
  });
});
