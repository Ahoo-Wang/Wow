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
 * (#9015): an integer field takes an integer's digits and nothing else, a
 * decimal field a decimal's digits in the surface language's decimal mark
 * (#9959), and any other field is the number field.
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

/** The `value` setter jsdom's input uses, past React's own. */
const setValue = Object.getOwnPropertyDescriptor(
  HTMLInputElement.prototype,
  'value',
)!.set!;

/** Text an input method has in the box, not yet composed. */
function compose(box: HTMLInputElement, text: string) {
  setValue.call(box, text);
  box.dispatchEvent(
    new InputEvent('input', { bubbles: true, isComposing: true }),
  );
}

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

  it('sends each number once as it is typed', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' });
    await user.type(screen.getByLabelText('amount'), '120');
    expect(changes).toEqual([1, 12, 120]);
  });

  it('takes a pasted number with white space and the language grouping left out', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' });
    const box = screen.getByLabelText('amount') as HTMLInputElement;

    await user.click(box);
    for (const pasted of [
      ` ${PAST_SAFE} `,
      '9,007,199,254,740,993',
      '9 007 199 254 740 993',
    ]) {
      await user.clear(box);
      await user.paste(pasted);
      expect(last(changes)).toBe(PAST_SAFE);
      expect(box.value).toBe(PAST_SAFE);
    }

    for (const [locale, pasted, read] of [
      ['de-DE', '9.007.199.254.740.993', PAST_SAFE],
      ['de-DE', '1.234.567', 1234567],
      ['en', '1,234,567', 1234567],
      ['en-IN', '12,34,567', 1234567],
      ['ar-EG', '١٬٢٣٤٬٥٦٧', 1234567],
    ] as const) {
      cleanup();
      const changes = editor(
        { input: 'number', exactNumbers: 'integer' },
        null,
        locale,
      );
      await user.click(screen.getByLabelText('amount'));
      await user.paste(pasted);
      expect(last(changes)).toBe(read);
    }
  });

  it('refuses a paste whose group marks group nothing, never reading it as another number', async () => {
    const user = userEvent.setup();
    for (const [locale, pasted] of [
      ['en', '1,5'],
      ['en', '1,23'],
      ['de-DE', '12.50'],
    ] as const) {
      cleanup();
      const changes = editor(
        { input: 'number', exactNumbers: 'integer' },
        null,
        locale,
      );
      const box = screen.getByLabelText('amount') as HTMLInputElement;
      await user.click(box);
      await user.paste(pasted);
      expect(box.value).toBe('');
      expect(changes).toEqual([]);
    }
  });

  it('refuses a paste whole when anything but digits is left, and keeps its text', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' }, 42);
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    await user.click(box);
    await user.keyboard('{End}');
    for (const pasted of [
      '1.5',
      '1.2.5',
      '+5',
      '5-',
      '1e3',
      '12abc',
      '١٫٥',
      '‏-5',
    ]) {
      await user.paste(pasted);
      expect(box.value).toBe('42');
    }
    expect(changes).toEqual([]);

    cleanup();
    const german = editor(
      { input: 'number', exactNumbers: 'integer' },
      null,
      'de-DE',
    );
    const deBox = screen.getByLabelText('amount') as HTMLInputElement;
    await user.click(deBox);
    await user.paste('1,5');
    expect(deBox.value).toBe('');
    expect(german).toEqual([]);
  });

  it('refuses a decimal mark, an exponent, a plus sign and a second minus as keys, the text left as it was', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' });
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    await user.type(box, '12');
    for (const key of ['.', ',', 'e', '+', '-', '٫', '．', ' ', 'x']) {
      await user.keyboard(key);
      expect(box.value).toBe('12');
    }
    expect(changes).toEqual([1, 12]);

    await user.clear(box);
    await user.type(box, '--');
    expect(box.value).toBe('-');
  });

  it('takes the digits of any script, and a minus sign or its full-width form, typed or pasted', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' });
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    await user.type(box, '١٢٣');
    expect(last(changes)).toBe(123);
    // Shown as typed: the digits are not rewritten under the caret.
    expect(box.value).toBe('١٢٣');

    for (const [pasted, read] of [
      ['１２３', 123],
      ['−9007199254740993', `-${PAST_SAFE}`],
      ['－１２', -12],
      ['৪২', 42],
      ['𝟗𝟗', 99],
    ] as const) {
      await user.clear(box);
      await user.paste(pasted);
      expect(last(changes)).toBe(read);
    }
  });

  it('keeps the value in force for a minus alone, and shows it again on leaving', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' }, 42);
    const box = screen.getByLabelText('amount') as HTMLInputElement;

    await user.tripleClick(box);
    await user.keyboard('-');
    expect(box.value).toBe('-');
    await user.keyboard('.');
    expect(box.value).toBe('-');
    expect(changes).toEqual([]);
    await user.tab();
    expect(box.value).toBe('42');
  });

  it('holds what it held before a composition that is no integer, and takes composed text left before it ended', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number', exactNumbers: 'integer' }, 42);
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    fireEvent.compositionStart(box);
    compose(box, '十二ー');
    fireEvent.compositionEnd(box);
    expect(changes).toEqual([]);
    expect(box.value).toBe('42');

    // Half a number typed before it stays as it was.
    await user.tripleClick(box);
    await user.keyboard('-');
    fireEvent.compositionStart(box);
    compose(box, '-ｘ');
    fireEvent.compositionEnd(box);
    expect(box.value).toBe('-');
    expect(changes).toEqual([]);

    fireEvent.compositionStart(box);
    compose(box, '１２');
    fireEvent.blur(box);
    expect(last(changes)).toBe(12);
  });

  it('reads what an input method composes once it is composed', () => {
    const changes = editor({ input: 'number', exactNumbers: 'integer' });
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    fireEvent.compositionStart(box);
    compose(box, '１２ｘ');
    expect(changes).toEqual([]);
    expect(box.value).toBe('１２ｘ');
    compose(box, '１２３');
    fireEvent.compositionEnd(box);
    expect(last(changes)).toBe(123);
  });

  it('shows a number past what String writes plainly as its digits', () => {
    editor({ input: 'number', exactNumbers: 'integer' }, 1e21);
    expect((screen.getByLabelText('amount') as HTMLInputElement).value).toBe(
      '1000000000000000000000',
    );
  });

  it('shows a value that is no integer as it is, read-only, until it is cleared', async () => {
    const user = userEvent.setup();
    const changes = editor(
      { input: 'number', exactNumbers: 'integer' },
      1.5e-7,
    );
    const held = screen.getByLabelText('amount') as HTMLInputElement;
    expect(held.value).toBe('0.00000015');
    expect(held.readOnly).toBe(true);

    await user.click(held);
    await user.keyboard('{Delete}');
    expect(changes).toEqual([null]);
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    expect(box.readOnly).toBe(false);
    expect(document.activeElement).toBe(box);
    await user.keyboard('7');
    expect(last(changes)).toBe(7);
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
  const DECIMAL = { input: 'number', exactNumbers: 'decimal' } as const;
  const LONG_FRACTION = '0.12345678901234567891';

  it('keeps every digit typed past what a double holds (#9959)', async () => {
    const user = userEvent.setup();
    const changes = editor(DECIMAL);
    const box = screen.getByLabelText('amount') as HTMLInputElement;

    await user.type(box, PAST_SAFE);
    expect(last(changes)).toBe(PAST_SAFE);
    expect(changes).not.toContain(Number.MAX_SAFE_INTEGER);
    expect(box.value).toBe(PAST_SAFE);

    await user.clear(box);
    expect(last(changes)).toBeNull();
    await user.type(box, LONG_FRACTION);
    expect(last(changes)).toBe(LONG_FRACTION);
    expect(changes).not.toContain(Number(LONG_FRACTION));
    await user.tab();
    expect(box.value).toBe(LONG_FRACTION);
  });

  it('sends a decimal a double holds as the number, a trailing decimal mark keeping the value in force', async () => {
    const user = userEvent.setup();
    const changes = editor(DECIMAL);
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    await user.type(box, '-12.5');
    expect(changes).toEqual([-1, -12, -12.5]);
    expect(box.value).toBe('-12.5');

    await user.clear(box);
    await user.type(box, '7.');
    expect(last(changes)).toBe(7);
    expect(box.value).toBe('7.');
    await user.tab();
    expect(box.value).toBe('7');
  });

  it("takes the surface language's decimal mark, and shows the value with it", async () => {
    const user = userEvent.setup();
    const changes = editor(DECIMAL, null, 'de-DE');
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    await user.type(box, '1,5');
    expect(last(changes)).toBe(1.5);
    // The mark of another language is refused, the text left as it was.
    await user.keyboard('.');
    expect(box.value).toBe('1,5');
    await user.tab();
    expect(box.value).toBe('1,5');

    cleanup();
    editor(DECIMAL, '12.50', 'de-DE');
    expect((screen.getByLabelText('amount') as HTMLInputElement).value).toBe(
      '12,50',
    );
  });

  it('refuses a second decimal mark, a group mark, an exponent, a plus sign and a percent sign as keys', async () => {
    const user = userEvent.setup();
    const changes = editor(DECIMAL);
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    await user.type(box, '1.2');
    for (const key of ['.', ',', 'e', '+', '-', '%', '٫', ' ', 'x']) {
      await user.keyboard(key);
      expect(box.value).toBe('1.2');
    }
    expect(changes).toEqual([1, 1.2]);
  });

  it('takes a pasted decimal with the language grouping left out, and refuses one whose marks are misplaced whole', async () => {
    const user = userEvent.setup();
    for (const [locale, pasted, read] of [
      ['en-US', '9,007,199,254,740,993.5', `${PAST_SAFE}.5`],
      ['en-US', ` ${LONG_FRACTION} `, LONG_FRACTION],
      ['de-DE', '1.234,5', 1234.5],
      ['de-DE', '1,5', 1.5],
    ] as const) {
      cleanup();
      const changes = editor(DECIMAL, null, locale);
      await user.click(screen.getByLabelText('amount'));
      await user.paste(pasted);
      expect(last(changes)).toBe(read);
    }

    for (const [locale, pasted] of [
      ['en-US', '1,5'],
      ['en-US', '1.2.3'],
      ['en-US', '12%'],
      ['en-US', '1e3'],
      ['de-DE', '1.5'],
    ] as const) {
      cleanup();
      const changes = editor(DECIMAL, 42, locale);
      const box = screen.getByLabelText('amount') as HTMLInputElement;
      await user.click(box);
      await user.keyboard('{End}');
      await user.paste(pasted);
      expect(box.value).toBe('42');
      expect(changes).toEqual([]);
    }
  });

  it('holds what it held before a composition that is no decimal, and reads one composed', () => {
    const changes = editor(DECIMAL, 42);
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    fireEvent.compositionStart(box);
    compose(box, '一点五');
    fireEvent.compositionEnd(box);
    expect(changes).toEqual([]);
    expect(box.value).toBe('42');

    fireEvent.compositionStart(box);
    compose(box, '１.５');
    fireEvent.compositionEnd(box);
    expect(last(changes)).toBe(1.5);
  });

  it('shows a value a double cannot hold as it is, and edits it', async () => {
    const user = userEvent.setup();
    const long = '12345678901234567.125';
    const changes = editor(DECIMAL, long);
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    expect(box.value).toBe(long);
    expect(box.readOnly).toBe(false);

    await user.click(box);
    await user.keyboard('{End}5');
    expect(last(changes)).toBe(`${long}5`);
  });

  it('writes a typed end back with the other end of a range', () => {
    const long = '12345678901234567.125';
    const changes = editor(
      { input: 'number', range: true, exactNumbers: 'decimal' },
      ['1', long],
    );
    expect((screen.getByLabelText('amount to') as HTMLInputElement).value).toBe(
      long,
    );
    fireEvent.change(screen.getByLabelText('amount from'), {
      target: { value: '0.5' },
    });
    expect(last(changes)).toEqual([0.5, long]);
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

  it('shows a text a double cannot hold as the number it is sent as, not held', () => {
    editor({ input: 'number' }, PAST_SAFE);
    const field = screen.getByLabelText('amount') as HTMLInputElement;
    expect(field.readOnly).toBe(false);
    expect(field.value).toBe('9,007,199,254,740,992');
  });

  it('is the number field, stepping, as ever', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number' }, 3);

    await user.click(screen.getByLabelText('amount'));
    await user.keyboard('{ArrowUp}');

    expect(last(changes)).toBe(4);
  });
});

describe("a number field's text read in the surface language (#9960)", () => {
  const invalid = (box: HTMLElement) => box.getAttribute('aria-invalid');

  it('refuses a group mark that groups nothing, marks the box, and shows the number in force on leaving', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number' }, null, 'en-US');
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    await user.type(box, '1,5');
    expect(changes).toEqual([1]);
    expect(changes).not.toContain(15);
    expect(box.value).toBe('1,5');
    expect(invalid(box)).toBe('true');

    await user.tab();
    expect(box.value).toBe('1');
    expect(invalid(box)).not.toBe('true');
    expect(changes).toEqual([1]);
  });

  it('lifts the mark once the text is well formed again', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number' }, null, 'en-US');
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    await user.type(box, '1,5');
    await user.keyboard('{Backspace}{Backspace}');
    expect(box.value).toBe('1');
    expect(invalid(box)).not.toBe('true');
    await user.type(box, '2');
    expect(last(changes)).toBe(12);
  });

  it('refuses a pasted text whose marks are misplaced in the language, whole', async () => {
    const user = userEvent.setup();
    for (const [locale, pasted, held, shown] of [
      ['de-DE', '1.5', null, ''],
      ['en-US', '1.2.3', 42, '42'],
      ['en-US', '12%', 42, '42'],
      ['en-US', '1,23', 42, '42'],
    ] as const) {
      cleanup();
      const changes = editor({ input: 'number' }, held, locale);
      const box = screen.getByLabelText('amount') as HTMLInputElement;
      await user.tripleClick(box);
      await user.paste(pasted);
      expect(changes).toEqual([]);
      expect(invalid(box)).toBe('true');
      await user.tab();
      expect(box.value).toBe(shown);
      expect(changes).toEqual([]);
    }
  });

  it('refuses a number typed past the safe integer range rather than clamping it', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number' }, null, 'en-US');
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    await user.type(box, PAST_SAFE);
    expect(changes).not.toContain(Number.MAX_SAFE_INTEGER);
    expect(last(changes)).toBe(900719925474099);
    expect(invalid(box)).toBe('true');
    await user.tab();
    expect(box.value).toBe('900,719,925,474,099');

    await user.tripleClick(box);
    await user.paste(`-${PAST_SAFE}`);
    expect(last(changes)).toBe(900719925474099);
  });

  it('takes a number grouped and marked as the language writes it', async () => {
    const user = userEvent.setup();
    for (const [locale, pasted, read] of [
      ['en-US', '1,234.5', 1234.5],
      ['en-US', '1234.5', 1234.5],
      ['en-US', '-0.25', -0.25],
      ['de-DE', '1.234,5', 1234.5],
      ['de-DE', '1,5', 1.5],
      ['en-IN', '12,34,567', 1234567],
    ] as const) {
      cleanup();
      const changes = editor({ input: 'number' }, null, locale);
      const box = screen.getByLabelText('amount') as HTMLInputElement;
      await user.click(box);
      await user.paste(pasted);
      expect(last(changes)).toBe(read);
      expect(invalid(box)).not.toBe('true');
    }

    cleanup();
    const typed = editor({ input: 'number' }, null, 'en-US');
    await user.type(screen.getByLabelText('amount'), '1,234.5');
    expect(last(typed)).toBe(1234.5);
  });

  it('takes a leading plus sign as the number field did on main', async () => {
    const user = userEvent.setup();
    const changes = editor({ input: 'number' }, null, 'en-US');
    const box = screen.getByLabelText('amount') as HTMLInputElement;
    await user.type(box, '+5');
    expect(last(changes)).toBe(5);
    expect(invalid(box)).not.toBe('true');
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

  it("refuses on a field read exactly what is no JSON number's text", async () => {
    const user = userEvent.setup();
    const changes = editor(
      { input: 'number', multiple: true, exactNumbers: 'integer' },
      [],
    );
    const entry = screen.getByRole('combobox', { name: 'New amount' });
    for (const typed of [`0${PAST_SAFE}`, '+5', '1,5'])
      await user.type(entry, `${typed}{Enter}{Control>}a{/Control}{Backspace}`);
    expect(changes).toEqual([]);
  });

  it('reads it as the number it rounds to on any other', async () => {
    expect(await add({ input: 'number', multiple: true })).toEqual([
      9007199254740992,
    ]);
  });
});
