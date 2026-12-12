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

import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { useState } from 'react';
import { afterEach, describe, expect, it } from 'vitest';
import type { EditorDescriptor, FilterValue } from '../src/index.js';
import { numberFieldKind } from '../src/filter/kinds/number.js';
import { FilterOperators } from '../src/model/index.js';
import { FilterValueEditor } from '../src/ui/filter/FilterValueEditor.js';
import { ViewSurface } from '../src/ui/index.js';

/**
 * A number typed into a condition on a field the source reads exactly
 * (#9015): an integer field takes the digits as typed, a decimal field
 * keeps the number field and shows a value a double cannot hold as it is,
 * and any other field is the number field as ever.
 */

const PAST_SAFE = '9007199254740993';

afterEach(cleanup);

function editor(descriptor: EditorDescriptor, initial: FilterValue = null) {
  const changes: FilterValue[] = [];
  function Host() {
    const [current, setCurrent] = useState<FilterValue>(initial);
    return (
      <ViewSurface>
        <FilterValueEditor
          kind="number"
          editor={descriptor}
          value={current}
          label="amount"
          onChange={next => {
            changes.push(next);
            setCurrent(next);
          }}
        />
      </ViewSurface>
    );
  }
  render(<Host />);
  return changes;
}

const last = (changes: FilterValue[]) => changes[changes.length - 1];

describe('the number kind asks for the box the field takes', () => {
  it('says the source reads the field exactly, and how', () => {
    const field = { name: 'amount', label: 'Amount', kind: 'number' };
    expect(numberFieldKind.editor(FilterOperators.EQ, field)).toEqual({
      input: 'number',
      multiple: false,
    });
    expect(
      numberFieldKind.editor(FilterOperators.BETWEEN, {
        ...field,
        exactNumbers: 'integer',
      }),
    ).toEqual({ input: 'number', range: true, exactNumbers: 'integer' });
    expect(
      numberFieldKind.editor(FilterOperators.IN, {
        ...field,
        exactNumbers: 'decimal',
      }),
    ).toEqual({ input: 'number', multiple: true, exactNumbers: 'decimal' });
  });
});

describe('an integer field read exactly', () => {
  it('keeps every digit typed past what a double holds, and a small one a number', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' });
    const box = screen.getByLabelText('amount') as HTMLInputElement;

    await user.type(box, PAST_SAFE);
    expect(last(changes)).toBe(PAST_SAFE);
    expect(box.value).toBe(PAST_SAFE);

    await user.clear(box);
    expect(last(changes)).toBeNull();
    await user.type(box, '-42');
    expect(last(changes)).toBe(-42);
    expect(changes).not.toContain('-');
  });

  it('takes a pasted number trimmed, and refuses one with grouping in it', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' });
    const box = screen.getByLabelText('amount') as HTMLInputElement;

    await user.click(box);
    await user.paste(` ${PAST_SAFE} `);
    expect(last(changes)).toBe(PAST_SAFE);

    await user.clear(box);
    const before = changes.length;
    await user.paste('9,007,199,254,740,993');
    expect(changes).toHaveLength(before);
    expect(box.value).toBe('');
  });

  it('shows a value held as its text whole, and writes it back with the other end of a range', () => {
    const changes = editor(
      { input: 'number', range: true, exactNumbers: 'integer' },
      ['1', PAST_SAFE],
    );
    expect((screen.getByLabelText('amount to') as HTMLInputElement).value).toBe(
      PAST_SAFE,
    );

    fireEvent.change(screen.getByLabelText('amount from'), {
      target: { value: '5' },
    });

    expect(last(changes)).toEqual([5, PAST_SAFE]);
  });
});

describe('a decimal field read exactly', () => {
  it('keeps the number field and its stepping for a value a double holds', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'decimal' }, 3);

    await user.click(screen.getByLabelText('amount'));
    await user.keyboard('{ArrowUp}');

    expect(last(changes)).toBe(4);
  });

  it('shows a value a double cannot hold as it is, and keeps the box while it is edited', async () => {
    const user = userEvent.setup();
    const long = '12345678901234567.125';
    const changes = editor({ input: 'number', exactNumbers: 'decimal' }, long);
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    expect(box.value).toBe(long);

    // Down to a value a double holds, and on past it: the same box.
    await user.click(box);
    await user.keyboard('{Backspace>16/}');
    expect(screen.getByLabelText('amount')).toBe(box);
    expect(box.value).toBe('12345');
    expect(last(changes)).toBe(12345);

    // Left, a value a double holds: the number field again, stepping.
    await user.tab();
    const field = screen.getByLabelText('amount');
    expect(field).not.toBe(box);
    await user.click(field);
    await user.keyboard('{ArrowUp}');
    expect(last(changes)).toBe(12346);
  });
});

describe('an integer field read exactly, holding numbers', () => {
  it('shows a number as its digits, and nothing as nothing', () => {
    editor({ input: 'number', exactNumbers: 'integer' }, 42);
    expect((screen.getByLabelText('amount') as HTMLInputElement).value).toBe(
      '42',
    );
    cleanup();
    editor({ input: 'number', exactNumbers: 'integer' });
    expect((screen.getByLabelText('amount') as HTMLInputElement).value).toBe(
      '',
    );
  });

  it('keeps half a number typed, and drops it on leaving', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' }, 5);
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    await user.clear(box);
    await user.type(box, '-');
    expect(box.value).toBe('-');
    expect(last(changes)).toBeNull();
    await user.tab();
    expect(box.value).toBe('');
  });
});

describe('a field the source does not read exactly', () => {
  it('shows a number held as text as the number it reads as', () => {
    editor({ input: 'number' }, '42');
    expect((screen.getByLabelText('amount') as HTMLInputElement).value).toBe(
      '42',
    );
  });

  it('is the number field, stepping, as ever', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number' }, 3);

    await user.click(screen.getByLabelText('amount'));
    await user.keyboard('{ArrowUp}');

    expect(last(changes)).toBe(4);
  });
});

describe('a list of numbers', () => {
  async function add(descriptor: EditorDescriptor) {
    const user = userEvent.setup();
    const changes = editor(descriptor, []);
    await user.type(
      screen.getByRole('combobox', { name: 'New amount' }),
      `${PAST_SAFE}{Enter}`,
    );
    return last(changes);
  }

  it('keeps the digits of a value past what a double holds on a field read exactly', async () => {
    expect(
      await add({ input: 'number', multiple: true, exactNumbers: 'decimal' }),
    ).toEqual([PAST_SAFE]);
  });

  it('reads it as the number it rounds to on any other', async () => {
    expect(await add({ input: 'number', multiple: true })).toEqual([
      9007199254740992,
    ]);
  });
});
