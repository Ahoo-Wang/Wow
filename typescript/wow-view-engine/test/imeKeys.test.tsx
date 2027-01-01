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
 * A key that belongs to an input method's composition is never a command
 * (#7922). The Enter that accepts a reading, the Escape that drops the
 * candidates and the arrow that walks them are the input method's; a field
 * that commits, cancels or moves the focus on such a key leaves it alone.
 *
 * A composing key reaches the page in one of two spellings, and every row
 * presses both: `isComposing` set (Chrome, Firefox), and WebKit's (Safari),
 * which delivers the confirming keydown after `compositionend` with
 * `isComposing` already false and `keyCode` still 229. One helper reads the
 * two (`src/ui/kit/composing.ts`); each field below asks it.
 *
 * Every row ends with the same key pressed plainly, which does act: the
 * guard holds back the composition and nothing else.
 */

import { useState, type ComponentProps } from 'react';
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import type { KeyboardEvent as ReactKeyboardEvent } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { MemoryViewStore, ViewEngine } from '../src/index.js';
import { useFilterEditor } from '../src/react/index.js';
import { FilterPanel } from '../src/ui/index.js';
import { FilterValueEditor } from '../src/ui/filter/FilterValueEditor.js';
import type { FilterValue, ValueCandidateSource } from '../src/index.js';
import userEvent from '@testing-library/user-event';
import { CardName } from '../src/ui/analysis/CardMenu.js';
import { WidthInput } from '../src/ui/columns/WidthInput.js';
import { NewAnalysisDialog } from '../src/ui/dashboard/NewAnalysisDialog.js';
import { isPlainEnter } from '../src/ui/filter/enter.js';
import { isComposingKey } from '../src/ui/kit/composing.js';
import { RenameInput } from '../src/ui/kit/RenameInput.js';
import { ViewSurface } from '../src/ui/kit/ViewSurface.js';
import { RecordPagination } from '../src/ui/record/RecordPagination.js';
import { SaveAsDialog } from '../src/ui/workbench/SaveAsDialog.js';
import { pagedPaging } from '../src/record/index.js';
import {
  mine,
  ordersDefinition,
  recordConfig,
  resourcesOf,
  testSource,
} from './fixtures.js';
import { recordTableController as tableController } from './fixtures/ui.js';

afterEach(cleanup);

/** The two ways a browser hands the page a key the input method holds. */
const COMPOSING = [
  ['with isComposing set (Chrome, Firefox)', { isComposing: true }],
  ['with keyCode 229 after compositionend (Safari)', { keyCode: 229 }],
] as const;

describe('isComposingKey', () => {
  it.each(COMPOSING)('is the input method’s key %s', (_name, init) => {
    const native = new KeyboardEvent('keydown', { key: 'Enter', ...init });
    expect(isComposingKey(native)).toBe(true);
    // React's event carries no `isComposing`; its native event is read.
    const synthetic = { nativeEvent: native } as ReactKeyboardEvent<Element>;
    expect(isComposingKey(synthetic)).toBe(true);
  });

  it('is not for a key pressed outside a composition', () => {
    const native = new KeyboardEvent('keydown', { key: 'Enter', keyCode: 13 });
    expect(isComposingKey(native)).toBe(false);
    expect(
      isComposingKey({ nativeEvent: native } as ReactKeyboardEvent<Element>),
    ).toBe(false);
  });
});

describe('isPlainEnter, which the filter editor and the search box ask', () => {
  const press = (init: KeyboardEventInit) =>
    ({
      key: 'Enter',
      altKey: false,
      ctrlKey: false,
      metaKey: false,
      shiftKey: false,
      nativeEvent: new KeyboardEvent('keydown', { key: 'Enter', ...init }),
    }) as unknown as ReactKeyboardEvent<HTMLElement>;

  it.each(COMPOSING)('is no Enter %s', (_name, init) => {
    expect(isPlainEnter(press(init))).toBe(false);
  });

  it('is an Enter pressed plainly', () => {
    expect(isPlainEnter(press({ keyCode: 13 }))).toBe(true);
  });
});

/**
 * One field that acts on a key: where the key is pressed, and how many times
 * the field has acted on it so far.
 */
interface Place {
  field: HTMLElement;
  acted(): number;
  /** The event the field acts on; a keydown unless it says otherwise. */
  on?: 'keyDown' | 'keyUp';
}

function Dialog(props: Omit<ComponentProps<typeof NewAnalysisDialog>, 'open'>) {
  const [open, setOpen] = useState(true);
  return (
    <NewAnalysisDialog
      {...props}
      open={open}
      onOpenChange={next => {
        setOpen(next);
        props.onOpenChange(next);
      }}
    />
  );
}

async function newAnalysisTitle(): Promise<Place> {
  const onAdd = vi.fn(() => true);
  const engine = new ViewEngine({
    resources: resourcesOf([ordersDefinition()], () => testSource()),
    store: new MemoryViewStore(),
  });
  render(<Dialog engine={engine} onAdd={onAdd} onOpenChange={() => {}} />);
  const dialog = await screen.findByRole('dialog');
  const field = within(dialog).getByRole('textbox', { name: 'Title' });
  // The title the analysis names itself: a composition's Enter would
  // otherwise find a field it could commit.
  await waitFor(() =>
    expect((field as HTMLInputElement).value).toBe(
      'By Warehouse · Record count',
    ),
  );
  fireEvent.change(field, { target: { value: '仓库' } });
  return { field, acted: () => onAdd.mock.calls.length };
}

async function saveAsTitle(): Promise<Place> {
  const saveAs = vi.fn(() => Promise.resolve(null));
  render(
    <ViewSurface>
      <SaveAsDialog
        open
        onOpenChange={() => {}}
        title="Mine"
        commands={{
          can: { createPersonal: true, createShared: true },
          state: { pending: false, error: null },
          saveAs,
        }}
      />
    </ViewSurface>,
  );
  const dialog = await screen.findByRole('dialog');
  const field = within(dialog).getByRole('textbox', { name: /Title/ });
  fireEvent.change(field, { target: { value: '订单' } });
  return { field, acted: () => saveAs.mock.calls.length };
}

function renameField(key: 'Enter' | 'Escape'): () => Promise<Place> {
  return async () => {
    const onCommit = vi.fn();
    const onCancel = vi.fn();
    render(
      <ViewSurface>
        <RenameInput
          initial="Orders"
          label="Name"
          onCommit={onCommit}
          onCancel={onCancel}
        />
      </ViewSurface>,
    );
    const field = screen.getByRole('textbox', { name: 'Name' });
    fireEvent.change(field, { target: { value: '订单' } });
    const ended = key === 'Enter' ? onCommit : onCancel;
    return { field, acted: () => ended.mock.calls.length };
  };
}

function cardName(key: 'Enter' | 'Escape'): () => Promise<Place> {
  return async () => {
    const onRename = vi.fn();
    const onDone = vi.fn();
    render(
      <CardName
        name="Record count"
        given={undefined}
        renaming
        label="Name of the card"
        onRename={onRename}
        onDone={onDone}
      />,
    );
    const field = screen.getByRole('textbox', { name: 'Name of the card' });
    fireEvent.change(field, { target: { value: '数量' } });
    // Enter keeps the name, Escape leaves without it; both are done.
    const ended = key === 'Enter' ? onRename : onDone;
    return { field, acted: () => ended.mock.calls.length };
  };
}

async function columnWidth(): Promise<Place> {
  const onWidth = vi.fn();
  render(
    <WidthInput
      label="Amount"
      width={120}
      errorId="width-error"
      invalid={false}
      onInvalid={() => {}}
      onWidth={onWidth}
    />,
  );
  const field = screen.getByRole('textbox', {
    name: 'Width of Amount, in pixels',
  });
  fireEvent.change(field, { target: { value: '160' } });
  return { field, acted: () => onWidth.mock.calls.length };
}

async function goToPage(): Promise<Place> {
  const goTo = vi.fn();
  render(
    <RecordPagination
      table={tableController({
        paging: pagedPaging({ index: 2, size: 20, total: 42, exact: true }),
        goTo,
      })}
    />,
  );
  const field = screen.getByRole('textbox', { name: 'Go to page' });
  fireEvent.change(field, { target: { value: '3' } });
  return { field, acted: () => goTo.mock.calls.length };
}

/**
 * The field picker's search, narrowed to one field: Enter there ticks it,
 * and ArrowDown leads into the list.
 */
function fieldSearch(key: 'Enter' | 'ArrowDown'): () => Promise<Place> {
  return async () => {
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore({ instances: [mine] }),
    });
    const runtime = engine.create('orders', {
      title: 'Scratch',
      audience: 'personal',
      config: recordConfig(),
    });
    function Probe() {
      return <FilterPanel filter={useFilterEditor(runtime)} />;
    }
    render(<Probe />);
    fireEvent.click(screen.getByRole('button', { name: 'Add' }));
    const picker = await screen.findByRole('dialog', { name: 'Choose fields' });
    const field = within(picker).getByRole('textbox', {
      name: 'Search fields',
    });
    field.focus();
    fireEvent.change(field, { target: { value: 'sta' } });
    await waitFor(() =>
      expect(within(picker).getAllByRole('checkbox')).toHaveLength(1),
    );
    // Ticking the one field left is what adds its condition.
    const ticked = () =>
      within(picker)
        .getAllByRole('checkbox')
        .filter(box => box.getAttribute('aria-checked') === 'true').length;
    return {
      field,
      acted: () =>
        key === 'Enter' ? ticked() : document.activeElement === field ? 0 : 1,
    };
  };
}

/**
 * The hour of a time of day: a whole hour typed moves the keyboard on to
 * the minutes, on the digit's way up.
 */
async function timeHour(): Promise<Place> {
  function Host() {
    const [value, setValue] = useState<FilterValue>({
      type: 'absolute',
      from: '2026-09-20',
    } as never);
    return (
      <ViewSurface>
        <FilterValueEditor
          kind="datetime"
          editor={{ input: 'date', withTime: true }}
          value={value}
          label="Signed"
          onChange={setValue}
        />
      </ViewSurface>
    );
  }
  render(<Host />);
  fireEvent.click(screen.getByRole('button', { name: /^Signed: / }));
  fireEvent.click(await screen.findByRole('button', { name: 'Set a time' }));
  const field = screen.getByRole('textbox', { name: 'Time hour' });
  fireEvent.change(field, { target: { value: '12' } });
  const minute = screen.getByRole('textbox', { name: 'Time minute' });
  return {
    field,
    on: 'keyUp',
    acted: () => (document.activeElement === minute ? 1 : 0),
  };
}

/**
 * A list of values typed in as chips, with the list shut: Enter adds what
 * was typed. Written by hand, or over the field's own values.
 */
function chips(over: 'typed' | 'suggested'): () => Promise<Place> {
  return async () => {
    const changes: FilterValue[] = [];
    const candidates: ValueCandidateSource = {
      field: 'processor',
      search: () => Promise.resolve({ values: [], complete: true }),
    };
    function Host() {
      const [value, setValue] = useState<FilterValue>([]);
      return (
        <ViewSurface>
          <FilterValueEditor
            kind="string"
            editor={{ input: 'text', multiple: true }}
            value={value}
            label="processor"
            {...(over === 'suggested' ? { candidates } : {})}
            onChange={next => {
              changes.push(next);
              setValue(next);
            }}
          />
        </ViewSurface>
      );
    }
    render(<Host />);
    const user = userEvent.setup();
    const field = screen.getByRole('combobox');
    await user.type(field, 'RareSaga');
    // The list shut: Enter is the box's own, not the list's.
    await user.keyboard('{Escape}');
    return { field, acted: () => changes.length };
  };
}

const PLACES: [string, string, () => Promise<Place>][] = [
  ['the new analysis’s title (#7922)', 'Enter', newAnalysisTitle],
  ['the save-as title', 'Enter', saveAsTitle],
  ['a rename field, committing', 'Enter', renameField('Enter')],
  ['a rename field, cancelling', 'Escape', renameField('Escape')],
  ['a card’s name, keeping it', 'Enter', cardName('Enter')],
  ['a card’s name, leaving it', 'Escape', cardName('Escape')],
  ['a column’s width', 'Enter', columnWidth],
  ['the page to go to', 'Enter', goToPage],
  ['the field picker’s search, ticking', 'Enter', fieldSearch('Enter')],
  [
    'the field picker’s search, leading in',
    'ArrowDown',
    fieldSearch('ArrowDown'),
  ],
  ['the hour of a time of day, moving on', '2', timeHour],
  ['a value typed as a chip', 'Enter', chips('typed')],
  ['a value typed beside the field’s own', 'Enter', chips('suggested')],
];

describe.each(PLACES)('%s', (_name, key, open) => {
  it.each(COMPOSING)(
    `leaves ${key} to the input method %s`,
    async (_, init) => {
      const { field, acted, on = 'keyDown' } = await open();
      await act(async () => {
        fireEvent[on](field, { key, ...init });
      });
      expect(acted()).toBe(0);

      // Outside a composition the same key is the field's.
      await act(async () => {
        fireEvent[on](field, { key });
      });
      await waitFor(() => expect(acted()).toBe(1));
    },
  );
});
