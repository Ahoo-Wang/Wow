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

function editor(
  descriptor: EditorDescriptor,
  initial: FilterValue = null,
  locale?: string,
) {
  const changes: FilterValue[] = [];
  function Host() {
    const [current, setCurrent] = useState<FilterValue>(initial);
    return (
      <ViewSurface {...(locale ? { locale } : {})}>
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

  it('takes a pasted number with its grouping, full-width digits and a plus sign left out', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' });
    const box = screen.getByLabelText('amount') as HTMLInputElement;

    await user.click(box);
    await user.paste(` ${PAST_SAFE} `);
    expect(last(changes)).toBe(PAST_SAFE);

    for (const [pasted, read] of [
      ['9,007,199,254,740,993', PAST_SAFE],
      ['9 007 199 254 740 993', PAST_SAFE],
      ['１２３', 123],
      ['+5', 5],
    ] as const) {
      await user.clear(box);
      await user.paste(pasted);
      expect(last(changes)).toBe(read);
    }

    await user.clear(box);
    const before = changes.length;
    await user.paste('12abc');
    expect(changes).toHaveLength(before);
    expect(box.value).toBe('');
  });

  it('reads grouping and the decimal mark in the surface language', async () => {
    const user = userEvent.setup();
    const changes: FilterValue[] = [];
    render(
      <ViewSurface locale="de-DE">
        <FilterValueEditor
          kind="number"
          editor={{ input: 'number', exactNumbers: 'integer' }}
          value={null}
          label="amount"
          onChange={next => changes.push(next)}
        />
      </ViewSurface>,
    );
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    await user.click(box);
    await user.paste('9.007.199.254.740.993');
    expect(last(changes)).toBe(PAST_SAFE);
    await user.clear(box);
    await user.paste('12,5');
    expect(last(changes)).toBe(12.5);
  });

  it('reads half a number as the number it would be finished as', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' }, 42);
    const box = screen.getByLabelText('amount') as HTMLInputElement;

    // A sign alone is not a number yet: 42 stays in force.
    await user.tripleClick(box);
    await user.keyboard('-');
    expect(box.value).toBe('-');
    expect(changes).toEqual([]);

    await user.clear(box);
    await user.type(box, '.5');
    expect(last(changes)).toBe(0.5);
    await user.clear(box);
    await user.type(box, '12.');
    expect(box.value).toBe('12.');
    expect(last(changes)).toBe(12);
  });

  it('sends each number once as it is typed', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' });
    await user.type(screen.getByLabelText('amount'), '12.0');
    expect(changes).toEqual([1, 12]);
  });

  it('reads a German number typed key by key as German, and shows what was typed', async () => {
    const user = userEvent.setup();
    const changes = editor(
      { input: 'number', exactNumbers: 'integer' },
      null,
      'de-DE',
    );
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    await user.type(box, '12,5');
    expect(changes).toEqual([1, 12, 12.5]);
    expect(box.value).toBe('12,5');
    await user.clear(box);
    await user.type(box, '9.007.199.254.740.993');
    expect(last(changes)).toBe(PAST_SAFE);
  });

  it('shows a value from outside with the language decimal mark, and reads an edit of it so', async () => {
    const user = userEvent.setup();
    const long = '12345678901234567.5';
    const changes = editor(
      { input: 'number', exactNumbers: 'decimal' },
      long,
      'de-DE',
    );
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    expect(box.value).toBe('12345678901234567,5');
    await user.click(box);
    await user.keyboard('{End}1');
    expect(last(changes)).toBe('12345678901234567.51');
  });

  it('reads Arabic-Indic digits and a trailing minus, as the number field does', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' });
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    await user.click(box);
    await user.paste('١٢٣');
    expect(last(changes)).toBe(123);
    await user.clear(box);
    await user.paste('12-');
    expect(last(changes)).toBe(-12);
  });

  it('reads a negative with the bidi mark Hebrew writes before it, and Swiss grouping with a trailing minus', async () => {
    const user = userEvent.setup();
    const hebrew = editor(
      { input: 'number', exactNumbers: 'integer' },
      null,
      'he',
    );
    await user.click(screen.getByLabelText('amount'));
    await user.paste('\u200E-42');
    expect(last(hebrew)).toBe(-42);
    cleanup();
    const swiss = editor(
      { input: 'number', exactNumbers: 'integer' },
      null,
      'de-CH',
    );
    await user.click(screen.getByLabelText('amount'));
    await user.paste("1'234-");
    expect(last(swiss)).toBe(-1234);
  });

  it('takes a long negative pasted with a bidi mark into a decimal field', async () => {
    const user = userEvent.setup();
    const changes = editor(
      { input: 'number', exactNumbers: 'decimal' },
      null,
      'he',
    );
    await user.click(screen.getByLabelText('amount'));
    await user.paste('\u200E-12345678901234567890');
    expect(changes).toEqual(['-12345678901234567890']);
  });

  it('reads a decimal mark of another script one key at a time, as the number field does', async () => {
    const user = userEvent.setup();
    const japanese = editor(
      { input: 'number', exactNumbers: 'integer' },
      null,
      'ja',
    );
    await user.type(screen.getByLabelText('amount'), '１．５');
    expect(last(japanese)).toBe(1.5);
    cleanup();
    const arabic = editor(
      { input: 'number', exactNumbers: 'integer' },
      null,
      'ar',
    );
    await user.type(screen.getByLabelText('amount'), '١٢٫٥');
    expect(last(arabic)).toBe(12.5);
    cleanup();
    const decimal = editor(
      { input: 'number', exactNumbers: 'decimal' },
      '12345678901234567890',
    );
    await user.click(screen.getByLabelText('amount'));
    await user.keyboard('{End}．５');
    expect(last(decimal)).toBe('12345678901234567890.5');
  });

  it('reads every dash as a minus, Han numerals as digits, and the last point as the decimal', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' });
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    for (const [pasted, read] of [
      ['\u20135', -5],
      ['\uFE635', -5],
      ['一二三', 123],
      ['1.234.567', 1234.567],
      ['\uFF0B5', 5],
    ] as const) {
      await user.clear(box);
      await user.paste(pasted);
      expect(last(changes)).toBe(read);
    }
  });

  it('refuses a second decimal mark typed, as the number field does, and takes the last one pasted', async () => {
    const user = userEvent.setup();
    const english = editor({ input: 'number', exactNumbers: 'integer' });
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    await user.type(box, '1.2.5');
    expect(box.value).toBe('1.25');
    expect(last(english)).toBe(1.25);
    cleanup();
    const german = editor(
      { input: 'number', exactNumbers: 'integer' },
      null,
      'de-DE',
    );
    const deBox = screen.getByLabelText('amount') as HTMLInputElement;
    await user.type(deBox, '12,5,');
    expect(last(german)).toBe(12.5);
    await user.clear(deBox);
    await user.paste('1.234.567,5');
    expect(last(german)).toBe(1234567.5);
  });

  it('shows the value again for composed text that is no number, and takes composed text left before it ended', () => {
    const changes = editor({ input: 'number', exactNumbers: 'integer' }, 42);
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    const setValue = Object.getOwnPropertyDescriptor(
      HTMLInputElement.prototype,
      'value',
    )!.set!;
    const compose = (text: string) => {
      setValue.call(box, text);
      box.dispatchEvent(
        new InputEvent('input', { bubbles: true, isComposing: true }),
      );
    };
    fireEvent.compositionStart(box);
    compose('十二ー');
    fireEvent.compositionEnd(box);
    expect(changes).toEqual([]);
    expect(box.value).toBe('42');

    fireEvent.compositionStart(box);
    compose('１２');
    fireEvent.blur(box);
    expect(last(changes)).toBe(12);
  });

  it('reads typing after a paste that changed nothing as typing, and lets a paste read by its last point be edited', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' }, 12.5);
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    await user.click(box);
    await user.keyboard('{End}.7');
    expect(last(changes)).toBe(12.57);
    await user.clear(box);
    await user.paste('1.234.567');
    expect(last(changes)).toBe(1234.567);
    expect(box.value).toBe('1234.567');
    await user.keyboard('{Backspace}');
    expect(last(changes)).toBe(1234.56);
  });

  it('keeps the value in force for a plus sign alone', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' }, 42);
    await user.tripleClick(screen.getByLabelText('amount'));
    await user.keyboard('+');
    expect(changes).toEqual([]);
  });

  it('reads what an input method composes once it is composed', () => {
    const changes = editor({ input: 'number', exactNumbers: 'integer' });
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    const setValue = Object.getOwnPropertyDescriptor(
      HTMLInputElement.prototype,
      'value',
    )!.set!;
    fireEvent.compositionStart(box);
    setValue.call(box, '１２ｘ');
    box.dispatchEvent(
      new InputEvent('input', { bubbles: true, isComposing: true }),
    );
    expect(changes).toEqual([]);
    expect(box.value).toBe('１２ｘ');
    setValue.call(box, '１２３');
    box.dispatchEvent(
      new InputEvent('input', { bubbles: true, isComposing: true }),
    );
    fireEvent.compositionEnd(box);
    expect(last(changes)).toBe(123);
  });

  it('shows a number past what String writes plainly as its digits', () => {
    editor({ input: 'number', exactNumbers: 'integer' }, 1e21);
    expect((screen.getByLabelText('amount') as HTMLInputElement).value).toBe(
      '1000000000000000000000',
    );
    cleanup();
    editor({ input: 'number', exactNumbers: 'integer' }, 1.5e-7);
    expect((screen.getByLabelText('amount') as HTMLInputElement).value).toBe(
      '0.00000015',
    );
  });

  it('takes a minus sign and full-width digits pasted', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' });
    await user.click(screen.getByLabelText('amount'));
    await user.paste('\u22129007199254740993');
    expect(last(changes)).toBe(`-${PAST_SAFE}`);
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

  it('takes the digits box, focus and caret with it, the moment a typed number passes what a double holds', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'decimal' });
    const field = screen.getByLabelText('amount') as HTMLInputElement;

    await user.type(field, '900719925474099');
    expect(last(changes)).toBe(900719925474099);
    await user.keyboard('3');
    expect(last(changes)).toBe(PAST_SAFE);
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    expect(box).not.toBe(field);
    expect(document.activeElement).toBe(box);
    expect(box.value).toBe(PAST_SAFE);

    await user.keyboard('.25');
    expect(last(changes)).toBe(`${PAST_SAFE}.25`);
  });

  it('takes a number pasted past what a double holds, whole with what the field held', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'decimal' });
    const field = screen.getByLabelText('amount') as HTMLInputElement;
    await user.click(field);
    await user.paste('12345678901234.56789');
    expect(changes).toEqual(['12345678901234.56789']);
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    expect(box).not.toBe(field);
    expect(document.activeElement).toBe(box);
    expect(box.value).toBe('12345678901234.56789');
  });

  it('reads the number field in its language: grouping, a comma decimal', async () => {
    const user = userEvent.setup();
    const english = editor({ input: 'number', exactNumbers: 'decimal' });
    await user.type(screen.getByLabelText('amount'), '9,007,199,254,740,993');
    expect(last(english)).toBe(PAST_SAFE);
    cleanup();
    const german = editor(
      { input: 'number', exactNumbers: 'decimal' },
      null,
      'de-DE',
    );
    await user.type(screen.getByLabelText('amount'), '1234567890,123456789');
    expect(last(german)).toBe('1234567890.123456789');
  });

  it('sends an integer a double holds past 2^53 as it is, and shows it so after leaving', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'decimal' });
    await user.type(screen.getByLabelText('amount'), '9007199254740994');
    expect(last(changes)).toBe(9007199254740994);
    await user.tab();
    expect(last(changes)).toBe(9007199254740994);
    expect((screen.getByLabelText('amount') as HTMLInputElement).value).toBe(
      '9007199254740994',
    );
  });

  it('keeps Home and End moving the caret, unbounded no further than Base UI', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'decimal' }, 12);
    await user.click(screen.getByLabelText('amount'));
    await user.keyboard('{Home}5');
    expect(last(changes)).toBe(512);
  });

  it('reads a decimal typed from its point', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'decimal' });
    await user.type(screen.getByLabelText('amount'), '.12345678901234567891');
    expect(last(changes)).toBe('0.12345678901234567891');
  });

  it('keeps the number field for a text a double holds', () => {
    editor({ input: 'number', exactNumbers: 'decimal' }, '12.50');
    expect(
      (screen.getByLabelText('amount') as HTMLInputElement).value,
    ).not.toBe('12.50');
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

  it('takes a typed number already listed as its text as the one listed', async () => {
    const user = userEvent.setup();
    const changes = editor(
      { input: 'number', multiple: true, exactNumbers: 'integer' },
      ['42'],
    );
    await user.type(
      screen.getByRole('combobox', { name: 'New amount' }),
      '42{Enter}',
    );
    expect(changes).toEqual([]);
  });

  it('keeps the digits of a long number written with a leading zero or a point', async () => {
    const user = userEvent.setup();
    const changes = editor(
      { input: 'number', multiple: true, exactNumbers: 'integer' },
      [],
    );
    await user.type(
      screen.getByRole('combobox', { name: 'New amount' }),
      `0${PAST_SAFE}{Enter}`,
    );
    expect(last(changes)).toEqual([PAST_SAFE]);
  });

  it('reads it as the number it rounds to on any other', async () => {
    expect(await add({ input: 'number', multiple: true })).toEqual([
      9007199254740992,
    ]);
  });
});
