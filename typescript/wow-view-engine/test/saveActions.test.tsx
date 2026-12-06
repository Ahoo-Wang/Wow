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

import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MAX_VIEW_TITLE_LENGTH,
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  systemInstanceId,
  type AnyViewRuntime,
  type ViewInstance,
  type ViewPermissions,
} from '../src/index.js';
import { useSaveCommands, useViewRuntime } from '../src/react/index.js';
import { MessagesProvider, ViewHost, zhCN } from '../src/ui/index.js';
import { DataWorkbench } from '../src/ui/DataWorkbench.js';
import type { SaveActionsProps } from '../src/ui/workbench/SaveActions.js';
import { ViewHeader } from '../src/ui/workbench/ViewHeader.js';
import { ViewSurface } from '../src/ui/kit/ViewSurface.js';
import {
  WriteOutcome,
  type ViewWriteCallbacks,
  type WriteOutcomeProps,
} from '../src/ui/workbench/WriteOutcome.js';
import {
  deferred,
  editApplied,
  ordersDefinition,
  recordConfig,
  testSource,
  resourcesOf,
} from './fixtures.js';
import {
  dataColumnHeaders,
  mine,
  setup as workbenchSetup,
} from './fixtures/ui.js';
import { landed, tracked } from './fixtures/writes.js';

afterEach(cleanup);

function permitting(
  overrides: Partial<ViewPermissions> = {},
): () => ViewPermissions {
  return () => ({
    createPersonal: true,
    createShared: true,
    reorder: true,
    setDefault: true,
    instance: () => ({ save: true, rename: true, delete: true }),
    ...overrides,
  });
}

function setup(permissions = permitting()) {
  const store = tracked(
    new MemoryViewStore({ instances: [mine], permissions }),
  );
  const engine = new ViewEngine({
    resources: resourcesOf([ordersDefinition()], () => testSource()),
    store,
  });
  return { engine, store };
}

function Harness({
  engine,
  runtime,
}: {
  engine: ViewEngine;
  runtime: AnyViewRuntime;
}) {
  const state = useViewRuntime(runtime);
  const commands = useSaveCommands(engine, runtime);
  return (
    <ViewSurface>
      <ViewHeader state={state} kind="record" commands={commands} />
    </ViewSurface>
  );
}

/** One open view with its header on screen, ready to be edited and saved. */
async function open(
  instanceId = 'orders-1',
  permissions = permitting(),
): Promise<{
  engine: ViewEngine;
  store: MemoryViewStore;
  runtime: AnyViewRuntime;
}> {
  const { engine, store } = setup(permissions);
  const runtime = await engine.open(instanceId);
  render(<Harness engine={engine} runtime={runtime} />);
  return { engine, store, runtime };
}

/** An edit the user made and applied, so there is something to save. */
const editIt = (runtime: AnyViewRuntime, pageSize = 25) =>
  act(() => editApplied(runtime, { pageSize }));

/** Compile-time key equality: `true` only when both sides name the same set. */
type SameKeys<A, B> = [A] extends [B]
  ? [B] extends [A]
    ? true
    : false
  : false;

/** The callbacks of a props type, whatever else it carries. */
type Callbacks<P> = Extract<keyof P, `on${string}`>;

describe('SaveActions, the split button group', () => {
  /**
   * The type promises what the component calls, and nothing more.
   * `onRenamed`, `onDeleted` and `onRecovered` were declared here, documented
   * here, and never destructured: a host that wired them to this component
   * waited for calls that could not come. They belong to
   * `ViewWriteCallbacks`, which `WriteOutcome` — the component that does call
   * them — takes whole.
   *
   * The annotations are the assertions: putting a prop back on
   * `SaveActionsProps` that the component never reads, or dropping one of the
   * group from `WriteOutcomeProps`, makes one of them `false` and fails
   * `test:type`.
   */
  it('promises a host only the two landings it reports', () => {
    const twoOfTheGroup: SameKeys<
      Callbacks<SaveActionsProps>,
      'onSaved' | 'onCreated'
    > = true;
    const theWholeGroup: SameKeys<
      Callbacks<WriteOutcomeProps>,
      keyof ViewWriteCallbacks
    > = true;

    expect([twoOfTheGroup, theWholeGroup]).toEqual([true, true]);
  });

  /**
   * A view made from nothing has no instance to write over, so its first
   * save is the create the copy dialog already asks the two questions for:
   * the title it opens under is the answer on offer, not "{title} copy".
   */
  it('asks for a title and an audience on the first save', async () => {
    const { engine, store } = setup();
    const runtime = engine.create('orders', {
      title: 'New view',
      audience: 'personal',
      config: recordConfig(),
    });
    render(<Harness engine={engine} runtime={runtime} />);

    // Never saved, so nothing to copy either: one button, no menu.
    expect(
      screen.queryByRole('button', { name: 'More view actions' }),
    ).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));

    const dialog = await screen.findByRole('dialog', {
      name: 'Save this view',
    });
    const title = within(dialog).getByRole('textbox', { name: 'Title' });
    expect((title as HTMLInputElement).value).toBe('New view');
    fireEvent.change(title, { target: { value: 'Big ones' } });
    fireEvent.click(within(dialog).getByRole('button', { name: 'Save' }));

    await landed(store);
    expect(
      (await store.list('orders')).items.map(item => item.title),
    ).toContain('Big ones');
  });

  it('has nothing to save until the view is edited', async () => {
    const { runtime } = await open();

    expect(
      screen.getByRole('button', { name: 'Save' }).hasAttribute('disabled'),
    ).toBe(true);

    editIt(runtime);
    expect(
      screen.getByRole('button', { name: 'Save' }).hasAttribute('disabled'),
    ).toBe(false);
  });

  it('saves in place and says so', async () => {
    const { store, runtime } = await open();
    editIt(runtime);

    fireEvent.click(screen.getByRole('button', { name: 'Save' }));

    await landed(store);
    expect((await store.get('orders-1')).revision).toBe('2');
    // Said on the button, and announced separately: a screen reader does not
    // re-read the control the user has just pressed.
    expect(await screen.findByRole('button', { name: 'Saved' })).toBeDefined();
    expect(screen.getByRole('status').textContent).toBe('View saved');
  });

  /**
   * A save in place over a shared view changes it for everyone who sees
   * it, with one click (2026-09-23 audit). So that one asks first, naming
   * the view; Cancel writes nothing, the confirmation writes it. A personal
   * view — the one above — saves on the press as it always did.
   */
  it('asks before saving over a shared view, naming it', async () => {
    const store = tracked(
      new MemoryViewStore({
        instances: [
          { ...mine, id: 'orders-9', title: 'Ours', scope: 'shared' },
        ],
        permissions: permitting(),
      }),
    );
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store,
    });
    const runtime = await engine.open('orders-9');
    render(<Harness engine={engine} runtime={runtime} />);
    editIt(runtime);

    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    const dialog = await screen.findByRole('alertdialog', {
      name: 'Update it for everyone?',
    });
    expect(dialog.textContent).toContain(
      'This updates “Ours” for everyone who can see it.',
    );

    // Cancel: nothing written.
    fireEvent.click(within(dialog).getByRole('button', { name: 'Cancel' }));
    await waitFor(() => expect(screen.queryByRole('alertdialog')).toBeNull());
    expect((await store.get('orders-9')).revision).toBe('1');

    // Confirmed: written.
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    fireEvent.click(
      within(
        await screen.findByRole('alertdialog', {
          name: 'Update it for everyone?',
        }),
      ).getByRole('button', { name: 'Update for everyone' }),
    );
    await waitFor(() => expect(screen.queryByRole('alertdialog')).toBeNull());
    await waitFor(async () =>
      expect((await store.get('orders-9')).revision).toBe('2'),
    );
  });

  it('leaves the keyboard on the view title once the shared save is confirmed', async () => {
    const store = tracked(
      new MemoryViewStore({
        instances: [
          { ...mine, id: 'orders-9', title: 'Ours', scope: 'shared' },
        ],
        permissions: permitting(),
      }),
    );
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store,
    });
    const runtime = await engine.open('orders-9');
    render(<Harness engine={engine} runtime={runtime} />);
    editIt(runtime);

    const save = screen.getByRole('button', { name: 'Save' });
    save.focus();
    fireEvent.click(save);
    fireEvent.click(
      within(
        await screen.findByRole('alertdialog', {
          name: 'Update it for everyone?',
        }),
      ).getByRole('button', { name: 'Update for everyone' }),
    );
    await waitFor(() => expect(screen.queryByRole('alertdialog')).toBeNull());
    await waitFor(() => expect(runtime.getSnapshot().dirty).toBe(false));

    // Not the Save button, which the write disabled, and not <body>.
    await waitFor(() =>
      expect(document.activeElement?.getAttribute('data-slot')).toBe(
        'view-title',
      ),
    );
  });

  it('stops saying it the moment the view is edited again', async () => {
    const { runtime } = await open();
    editIt(runtime);
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await screen.findByRole('button', { name: 'Saved' });

    editIt(runtime, 40);

    expect(screen.queryByRole('status')).toBeNull();
    expect(screen.getByRole('button', { name: 'Save' })).toBeDefined();
  });

  it('stops saying it once the moment has passed', async () => {
    const { runtime } = await open();
    editIt(runtime);
    // The word is timed, so time is driven rather than waited on: the store
    // here resolves on microtasks, which a fake clock does not hold up.
    vi.useFakeTimers();
    try {
      await act(async () => {
        fireEvent.click(screen.getByRole('button', { name: 'Save' }));
      });
      expect(screen.getByRole('button', { name: 'Saved' })).toBeDefined();

      act(() => {
        vi.advanceTimersByTime(3000);
      });

      expect(screen.getByRole('button', { name: 'Save' })).toBeDefined();
      expect(screen.queryByRole('status')).toBeNull();
    } finally {
      vi.useRealTimers();
    }
  });

  it('says it is saving while the write is in flight', async () => {
    const { engine, store } = setup();
    const held = deferred<ViewInstance>();
    vi.spyOn(store, 'save').mockReturnValueOnce(held.promise);
    const runtime = await engine.open('orders-1');
    render(<Harness engine={engine} runtime={runtime} />);
    editIt(runtime);

    fireEvent.click(screen.getByRole('button', { name: 'Save' }));

    // The spinner names itself, so the button reads as both at once.
    const saving = await screen.findByRole('button', { name: /Saving/ });
    expect(saving.hasAttribute('disabled')).toBe(true);
    act(() => held.resolve({ ...mine, revision: '2' }));
    await waitFor(() =>
      expect(screen.queryByRole('button', { name: /Saving/ })).toBeNull(),
    );
  });

  /**
   * That spinner is vendored and names itself `Loading` in English, which no
   * host catalogue could reach until the call site handed it a name.
   */
  it('announces the write in the host catalogue, not in English', async () => {
    const { engine, store } = setup();
    const held = deferred<ViewInstance>();
    vi.spyOn(store, 'save').mockReturnValueOnce(held.promise);
    const runtime = await engine.open('orders-1');
    render(
      <MessagesProvider messages={zhCN}>
        <Harness engine={engine} runtime={runtime} />
      </MessagesProvider>,
    );
    editIt(runtime);

    fireEvent.click(
      screen.getByRole('button', { name: zhCN['label.save.save'] }),
    );

    const spinner = await screen.findByRole('status');
    expect(spinner.getAttribute('aria-label')).toBe('加载中');
    act(() => held.resolve({ ...mine, revision: '2' }));
    await waitFor(() => expect(screen.queryByRole('status')).toBeNull());
  });

  /**
   * A save in flight is about to become the baseline. Reverting under it
   * would put the config the save is writing *away* back into the draft, and
   * the moment the write lands that draft is dirty over the very edits it
   * was meant to undo.
   */
  it('holds the menu shut while a write is in flight', async () => {
    const { engine, store } = setup();
    const held = deferred<ViewInstance>();
    vi.spyOn(store, 'save').mockReturnValueOnce(held.promise);
    const runtime = await engine.open('orders-1');
    render(<Harness engine={engine} runtime={runtime} />);
    editIt(runtime);

    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await screen.findByRole('button', { name: /Saving/ });

    expect(
      screen.getByRole('button', { name: 'More view actions' }),
    ).toHaveProperty('disabled', true);

    act(() => held.resolve({ ...mine, revision: '2' }));
    await waitFor(() =>
      expect(
        screen.getByRole('button', { name: 'More view actions' }),
      ).toHaveProperty('disabled', false),
    );
  });

  /**
   * A refusal is over: the store never took the write, nothing is pending,
   * and the next thing the user should be able to do is try again. The
   * primary button used to stay disabled for the rest of the session.
   */
  it('lets a refused save be made again', async () => {
    const { store, runtime } = await open();
    vi.spyOn(store, 'save').mockRejectedValueOnce(
      new ViewStoreError('FORBIDDEN', 'not yours'),
    );
    editIt(runtime);

    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await screen.findByRole('alert');

    // The refusal reaches the screen one render before the command's own
    // pending flag clears, and until it does the button reads "Saving…".
    const save = await screen.findByRole('button', { name: 'Save' });
    await waitFor(() => expect(save.hasAttribute('disabled')).toBe(false));
    fireEvent.click(save);

    await landed(store);
    expect((await store.get('orders-1')).revision).toBe('2');
  });

  it('takes the edits back from the button on the "edited" mark', async () => {
    const { runtime } = await open();
    // Nothing to take back, no mark and no button.
    expect(screen.queryByRole('button', { name: 'Revert' })).toBeNull();
    editIt(runtime);

    // On the mark itself rather than two presses deep in the Save menu: the
    // command stands beside the fact it undoes.
    const mark = await screen.findByText('Edited');
    const revert = screen.getByRole('button', { name: 'Revert' });
    expect(mark.closest('[data-slot="view-unsaved"]')).toBe(
      revert.closest('[data-slot="view-unsaved"]'),
    );
    fireEvent.click(screen.getByRole('button', { name: 'More view actions' }));
    expect(screen.queryByRole('menuitem', { name: 'Revert' })).toBeNull();
    fireEvent.keyDown(document.activeElement ?? document.body, {
      key: 'Escape',
    });

    // The press asks before it throws the draft away — the same question
    // the leave guard asks about the same edits, drawn by `ViewHeader`
    // (test/viewHeader.test.tsx «taking the edits back»). What this suite
    // holds is that the button on the mark is wired to the command.
    fireEvent.click(revert);
    const asked = await screen.findByRole('alertdialog');
    fireEvent.click(within(asked).getByRole('button', { name: 'Revert' }));

    await waitFor(() => expect(runtime.getSnapshot().dirty).toBe(false));
    // The mark goes with the edits, and the button on it goes with the mark.
    expect(screen.queryByText('Edited')).toBeNull();
    expect(document.querySelector('[data-slot="view-unsaved"]')).toBeNull();
  });

  /**
   * A system view is nobody's to write to, so the group is a copy rather than
   * a disabled Save: a control that can never be pressed teaches nothing.
   */
  it('offers a copy when saving in place is not allowed', async () => {
    await open(systemInstanceId('orders', 'all'));

    expect(screen.queryByRole('button', { name: 'Save' })).toBeNull();
    expect(screen.getByRole('button', { name: 'Save as' })).toBeDefined();
    expect(
      screen.queryByRole('button', { name: 'More view actions' }),
    ).toBeNull();
  });

  it('drops the menu when there is nothing to put in it', async () => {
    // May save this view, may create none: no copy to offer, and nothing
    // edited yet, so nothing to take back either.
    await open(
      'orders-1',
      permitting({ createPersonal: false, createShared: false }),
    );

    expect(screen.getByRole('button', { name: 'Save' })).toBeDefined();
    expect(
      screen.queryByRole('button', { name: 'More view actions' }),
    ).toBeNull();
  });

  /**
   * `hasErrors` judges the draft for the audience it already sits in, which
   * is what a save in place asks. The primary button asks something else
   * when the user may not write here — Save As creates a copy somewhere else
   * — and the dialog judges its own target. Disabling it for the current
   * audience's verdict locked the only way out a reader of a system view has.
   */
  it('still offers a copy when the draft is invalid where it sits', async () => {
    const { runtime } = await open(systemInstanceId('orders', 'all'));
    // Not a page size any view may have, so `hasErrors` is true.
    act(() => runtime.edit({ pageSize: 0 }));

    await waitFor(() =>
      expect(runtime.getSnapshot().issues.some(f => f.severity === 'error')),
    );
    expect(
      screen.getByRole('button', { name: 'Save as' }).hasAttribute('disabled'),
    ).toBe(false);
  });

  it('keeps only the way back when nothing may be written', async () => {
    const { runtime } = await open(
      systemInstanceId('orders', 'all'),
      permitting({ createPersonal: false, createShared: false }),
    );

    expect(screen.queryByRole('button', { name: 'Save' })).toBeNull();
    expect(screen.queryByRole('button', { name: 'Save as' })).toBeNull();

    editIt(runtime);
    expect(screen.getByRole('button', { name: 'Revert' })).toBeDefined();

    fireEvent.click(screen.getByRole('button', { name: 'Revert' }));
    fireEvent.click(
      within(await screen.findByRole('alertdialog')).getByRole('button', {
        name: 'Revert',
      }),
    );
    await waitFor(() => expect(runtime.getSnapshot().dirty).toBe(false));
    expect(document.querySelector('[data-slot="view-unsaved"]')).toBeNull();
  });
});

describe('the save-as dialog', () => {
  async function openCopy(runtime?: AnyViewRuntime) {
    void runtime;
    fireEvent.click(screen.getByRole('button', { name: 'More view actions' }));
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Save as' }));
    return screen.findByRole('dialog');
  }

  it('keeps the dialog open and says why when the store refuses', async () => {
    const { store } = await open();
    vi.spyOn(store, 'create').mockRejectedValueOnce(
      new ViewStoreError('FORBIDDEN', 'not yours'),
    );

    const dialog = await openCopy();
    fireEvent.click(
      within(dialog).getByRole('button', { name: 'Create view' }),
    );

    const alert = await within(dialog).findByRole('alert');
    expect(alert.textContent).toContain('You may not write to this view.');
    // Still open: the reason belongs beside the form it belongs to.
    expect(
      within(dialog).getByRole('button', { name: 'Create view' }),
    ).toBeDefined();
  });

  it('will not create a view with no title', async () => {
    await open();

    const dialog = await openCopy();
    fireEvent.change(within(dialog).getByLabelText('Title'), {
      target: { value: '   ' },
    });
    expect(
      within(dialog)
        .getByRole('button', { name: 'Create view' })
        .hasAttribute('disabled'),
    ).toBe(true);
  });

  it('opens on the proposed title selected, and takes no longer one than the store keeps', async () => {
    await open();

    const dialog = await openCopy();
    const field = within(dialog).getByLabelText('Title') as HTMLInputElement;
    field.blur();
    field.focus();

    // Typing replaces 「… copy」 rather than landing after it.
    expect(field.selectionStart).toBe(0);
    expect(field.selectionEnd).toBe(field.value.length);
    expect(field.maxLength).toBe(MAX_VIEW_TITLE_LENGTH);
  });

  it('forgets the last answer the next time it is asked', async () => {
    await open();

    const first = await openCopy();
    fireEvent.change(within(first).getByLabelText('Title'), {
      target: { value: 'Something else' },
    });
    fireEvent.click(within(first).getByRole('button', { name: 'Cancel' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());

    const second = await openCopy();
    expect(
      (within(second).getByLabelText('Title') as HTMLInputElement).value,
    ).toBe('Mine copy');
  });

  /**
   * Where the keyboard is left once the copy lands.
   *
   * The dialog is controlled and has no trigger of its own — it is opened
   * from a menu item that closes with the menu — so there was nothing to
   * return focus to and it fell to `<body>`: no position in the document at
   * all, while the screen had just changed to a different view. The view
   * that was created is what the user is now looking at, so its name is
   * where reading resumes. It cannot be done when the copy lands, either:
   * opening it releases the previous runtime and the header unmounts until
   * the new one is open, which is why `WorkbenchShell` holds the intent and
   * spends it on the first render that has a title to spend it on.
   */
  it('puts focus on the new view’s title once the copy is open', async () => {
    const { engine } = setup();
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
      />,
    );
    await screen.findByRole('heading', { name: 'Mine' });

    const dialog = await openCopy();
    fireEvent.click(
      within(dialog).getByRole('button', { name: 'Create view' }),
    );

    const title = await screen.findByRole('heading', { name: 'Mine copy' });
    expect(title.dataset.slot).toBe('view-title');
    await waitFor(() => expect(document.activeElement).toBe(title));
  });
});

describe('WriteOutcome', () => {
  /**
   * An outcome reaches the screen one render before the command's own
   * `pending` clears — the runtime's write lands first, the progress after —
   * and every button that answers an outcome is disabled while it is set. A
   * click in that gap hits a disabled button and is swallowed, so a recovery
   * or a copy waits for the button it is aimed at.
   */
  async function clickWhenEnabled(name: string) {
    const button = screen.getByRole('button', { name });
    await waitFor(() => expect(button.hasAttribute('disabled')).toBe(false));
    fireEvent.click(button);
    return button;
  }

  /** Someone else saved the view between opening it and saving it. */
  async function conflicted() {
    const opened = await open();
    await opened.store.save('orders-1', recordConfig({ pageSize: 30 }), '1', {
      requestId: 'other',
    });
    editIt(opened.runtime);
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await screen.findByText('Someone else saved this view first');
    return opened;
  }

  /**
   * D12 Ⅰ. None of the three is recommended, and they are drawn in the order
   * of what they cost: adopt the server's copy, keep a copy of your own, put
   * yours over theirs. The overwrite used to be the solid primary — the most
   * dangerous of the three, and the only emphasised thing on the screen.
   *
   * Pinned by role, name and order, with the variant read off the class
   * only to say that none of them is the primary: jsdom loads no stylesheet,
   * so nothing here is painted and the colour itself belongs to the browser
   * stories.
   */
  it('offers the three ways out of a conflict, safest first and none of them emphasised', async () => {
    await conflicted();

    const strip = document.querySelector<HTMLElement>(
      '[data-slot="write-outcome"]',
    )!;
    const buttons = [...strip.querySelectorAll<HTMLElement>('button')];

    expect(buttons.map(button => button.textContent)).toEqual([
      'Take theirs',
      'Save my copy',
      'Keep mine',
    ]);
    // **Surviving class assertions**: "none of them emphasised" is a fill,
    // and a button carries no state saying which variant it is — see
    // `test/analysisUi.test.tsx` for the same exception.
    expect(
      buttons.filter(button => button.classList.contains('fve:bg-primary')),
    ).toEqual([]);
    for (const button of buttons)
      expect(button.classList.contains('fve:border-border')).toBe(true);
  });

  it('puts the choice once more, with both ways of looking side by side', async () => {
    await conflicted();

    await clickWhenEnabled('Take theirs');

    const dialog = await screen.findByRole('alertdialog');
    expect(dialog.textContent).toContain('Take their version?');
    // Neither config is readable, so each is summarised by what differs.
    expect(dialog.textContent).toContain('25 per page');
    expect(dialog.textContent).toContain('30 per page');
  });

  it('adopts the server version once that choice is confirmed', async () => {
    const { runtime } = await conflicted();

    await clickWhenEnabled('Take theirs');
    const dialog = await screen.findByRole('alertdialog');
    fireEvent.click(
      within(dialog).getByRole('button', { name: 'Take theirs' }),
    );

    await waitFor(() =>
      expect(runtime.getSnapshot().saved?.revision).toBe('2'),
    );
  });

  it('writes over the server version once that choice is confirmed', async () => {
    const { store } = await conflicted();

    await clickWhenEnabled('Keep mine');
    const dialog = await screen.findByRole('alertdialog');
    fireEvent.click(within(dialog).getByRole('button', { name: 'Keep mine' }));

    await landed(store);
    expect((await store.get('orders-1')).revision).toBe('3');
  });

  it('lets the conflict be settled by making a copy instead', async () => {
    const { store } = await conflicted();

    await clickWhenEnabled('Save my copy');
    const dialog = await screen.findByRole('dialog');
    fireEvent.change(within(dialog).getByLabelText('Title'), {
      target: { value: 'Mine after all' },
    });
    fireEvent.click(
      within(dialog).getByRole('button', { name: 'Create view' }),
    );

    await landed(store);
    expect(
      (await store.list('orders')).items.map(item => item.title),
    ).toContain('Mine after all');
  });

  /**
   * A copy is one of the three ways out of a conflict, and the only one that
   * leaves the original write untouched unless it is settled here. The host
   * opens the copy next, which releases this runtime — and a pending write
   * whose runtime is gone can never be retried, overwritten or abandoned by
   * anybody again, while the engine goes on holding the slot against the
   * next write to the same view.
   */
  it('settles the write the copy came out of', async () => {
    const { engine, store, runtime } = await conflicted();
    expect(engine.pendingWrites().size).toBe(1);

    await clickWhenEnabled('Save my copy');
    const dialog = await screen.findByRole('dialog');
    fireEvent.change(within(dialog).getByLabelText('Title'), {
      target: { value: 'Mine after all' },
    });
    fireEvent.click(
      within(dialog).getByRole('button', { name: 'Create view' }),
    );

    await landed(store);
    expect(
      (await store.list('orders')).items.map(item => item.title),
    ).toContain('Mine after all');
    await waitFor(() => expect(runtime.getSnapshot().write).toBeNull());
    expect(engine.pendingWrites().size).toBe(0);
    // And the line that offered the three ways out is gone with it.
    expect(screen.queryByText('Someone else saved this view first')).toBeNull();
  });

  /**
   * Revert while a conflict is on screen would put the saved config back and
   * then be undone by whichever answer the user is still about to give. The
   * menu was locked on `pending` alone, and a conflict is not pending — it is
   * waiting, which is worse: nothing is in flight to finish it.
   */
  it('locks the menu while the outcome is still unsettled', async () => {
    await conflicted();

    expect(
      screen
        .getByRole('button', { name: 'More view actions' })
        .hasAttribute('disabled'),
    ).toBe(true);
  });

  it('locks the menu while the result of a write is unknown', async () => {
    const { store, runtime } = await open();
    vi.spyOn(store, 'save').mockRejectedValueOnce(new Error('socket closed'));
    editIt(runtime);

    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await screen.findByText(/got no answer; it may already have gone through/);

    expect(
      screen
        .getByRole('button', { name: 'More view actions' })
        .hasAttribute('disabled'),
    ).toBe(true);
  });

  /**
   * The copy is how the conflict ends however the copy itself goes. Once the
   * create has an outcome, the runtime reports *that* one, and the conflict's
   * handle is unreachable from the screen: settling it only on the happy path
   * left the original write in `engine.pendingWrites()` for the session.
   */
  it('settles the write the copy came out of even when the copy fails', async () => {
    const { engine, store } = await conflicted();
    expect(engine.pendingWrites().size).toBe(1);
    vi.spyOn(store, 'create').mockRejectedValueOnce(new Error('socket closed'));

    await clickWhenEnabled('Save my copy');
    const dialog = await screen.findByRole('dialog');
    fireEvent.click(
      within(dialog).getByRole('button', { name: 'Create view' }),
    );

    // The copy's own outcome is what the view reports now, and it is the
    // only write left for anyone to answer for.
    await screen.findByText(/got no answer; it may already have gone through/);
    await waitFor(() => expect(engine.pendingWrites().size).toBe(1));
    expect([...engine.pendingWrites().values()][0].payload.action).toBe(
      'create',
    );
    expect(screen.queryByText('Someone else saved this view first')).toBeNull();
  });

  /**
   * #8104: the conflict is let go through the engine the commands were
   * built on. A host's header under a `ViewHost` of another engine read the
   * conflict back from that one, found nothing, and left it in the commands'
   * ledger for the session.
   */
  it('settles the write the copy came out of through the commands’ own engine, under a host of another engine', async () => {
    const { engine, store } = setup();
    const runtime = await engine.open('orders-1');
    render(
      <ViewHost engine={setup().engine}>
        <Harness engine={engine} runtime={runtime} />
      </ViewHost>,
    );
    await store.save('orders-1', recordConfig({ pageSize: 30 }), '1', {
      requestId: 'other',
    });
    editIt(runtime);
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await screen.findByText('Someone else saved this view first');
    vi.spyOn(store, 'create').mockRejectedValueOnce(new Error('socket closed'));

    await clickWhenEnabled('Save my copy');
    const dialog = await screen.findByRole('dialog');
    fireEvent.click(
      within(dialog).getByRole('button', { name: 'Create view' }),
    );

    await screen.findByText(/got no answer; it may already have gone through/);
    await waitFor(() => expect(engine.pendingWrites().size).toBe(1));
    expect([...engine.pendingWrites().values()][0].payload.action).toBe(
      'create',
    );
  });

  /**
   * #8104: only a copy lets the conflict go. A dialog closed without one
   * leaves it the user's, however the band moves on afterwards.
   */
  it('lets nothing go for a copy dialog closed without a copy, as a later save takes the band', async () => {
    const { engine, runtime } = await conflicted();
    const [conflict] = engine.pendingWrites().values();

    await clickWhenEnabled('Save my copy');
    const dialog = await screen.findByRole('dialog');
    fireEvent.click(within(dialog).getByRole('button', { name: 'Cancel' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    // Saved again against the same baseline (the host's own save; the
    // header's waits on the conflict): another conflict, under a new
    // request, takes the band.
    editIt(runtime, 26);
    await act(async () => {
      await engine.save(runtime).catch(() => null);
    });
    await waitFor(() =>
      expect(runtime.getSnapshot().write?.requestId).not.toBe(
        conflict!.requestId,
      ),
    );

    expect(runtime.getSnapshot().write?.kind).toBe('conflict');
    expect(engine.pendingWrites().get(conflict!.requestId)).toBe(conflict);
    expect(engine.pendingWrites().size).toBe(2);
  });

  it('lets nothing go when the header is taken down while its copy dialog is open', async () => {
    const { engine } = await conflicted();
    const [conflict] = engine.pendingWrites().values();
    await clickWhenEnabled('Save my copy');
    await screen.findByRole('dialog');

    cleanup();

    expect([...engine.pendingWrites().values()]).toEqual([conflict]);
  });

  /**
   * Two clicks, one handle: the engine refuses the second with
   * `view.write.in-flight`, and the line would report that as the failure of
   * a click that was only impatient.
   */
  it('takes one recovery at a time', async () => {
    const { store, runtime } = await open();
    vi.spyOn(store, 'save').mockRejectedValueOnce(new Error('socket closed'));
    editIt(runtime);
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await screen.findByText(/got no answer; it may already have gone through/);

    const held = deferred<ViewInstance>();
    vi.spyOn(store, 'save').mockReturnValueOnce(held.promise);
    await clickWhenEnabled('Try again');

    await waitFor(() =>
      expect(
        screen
          .getByRole('button', { name: 'Try again' })
          .hasAttribute('disabled'),
      ).toBe(true),
    );
    expect(
      screen.getByRole('button', { name: 'Abandon' }).hasAttribute('disabled'),
    ).toBe(true);
    await act(async () => {
      held.resolve({ ...mine, revision: '2' });
    });
  });

  it('takes one conflict answer at a time', async () => {
    const { store } = await conflicted();
    // The copy is the one way out that leaves the conflict on screen while it
    // runs, so it is the window in which a second answer could be given. The
    // dialog over it is modal, so the strip is read off the document rather
    // than through the accessibility tree.
    const held = deferred<ViewInstance>();
    vi.spyOn(store, 'create').mockReturnValueOnce(held.promise);

    await clickWhenEnabled('Save my copy');
    const dialog = await screen.findByRole('dialog');
    fireEvent.click(
      within(dialog).getByRole('button', { name: 'Create view' }),
    );

    const strip = document.querySelector('[data-slot="write-outcome"]');
    await waitFor(() =>
      expect(
        [...(strip?.querySelectorAll('button') ?? [])].map(button => [
          button.textContent,
          button.hasAttribute('disabled'),
        ]),
      ).toEqual([
        ['Take theirs', true],
        ['Save my copy', true],
        ['Keep mine', true],
      ]),
    );
    await act(async () => {
      held.resolve({ ...mine, id: 'orders-2', title: 'Mine copy' });
    });
  });

  it('offers a retry when the result never came back', async () => {
    const { store, runtime } = await open();
    vi.spyOn(store, 'save').mockRejectedValueOnce(new Error('socket closed'));
    editIt(runtime);

    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    // What was asked, that it may have landed, and what each way out does —
    // the edits a save carried stay if it is given up on (R2-100).
    await screen.findByText(
      'Saving got no answer; it may already have gone through',
    );
    expect(
      document.querySelector('[data-slot="write-unknown-hint"]')?.textContent,
    ).toBe(
      'Try again sends the same request, which cannot take effect twice. Abandon stops waiting; your edits stay here, unsaved.',
    );

    // Snapshot before the click: the helper awaits the button, and a memory
    // store lands the retried write within the same tick as the press.
    const retried = landed(store);
    await clickWhenEnabled('Try again');
    await retried;
    expect((await store.get('orders-1')).revision).toBe('2');
  });

  it('says a browser store that would not keep the write, and still offers the retry', async () => {
    const { store, runtime } = await open();
    vi.spyOn(store, 'save').mockRejectedValueOnce(
      new ViewStoreError(
        'UNAVAILABLE',
        'The view store could not keep this write: QuotaExceededError',
        { storage: true },
      ),
    );
    editIt(runtime);

    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await screen.findByText(
      'This browser could not keep the change: its storage is full or turned off.',
    );
    expect(
      screen.queryByText(/got no answer; it may already have gone through/),
    ).toBeNull();

    const retried = landed(store);
    await clickWhenEnabled('Try again');
    await retried;
    expect((await store.get('orders-1')).revision).toBe('2');
  });

  it('lets an unknown result be left alone', async () => {
    const { store, runtime } = await open();
    vi.spyOn(store, 'save').mockRejectedValueOnce(new Error('socket closed'));
    editIt(runtime);

    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await screen.findByText(/got no answer; it may already have gone through/);

    await clickWhenEnabled('Abandon');
    await waitFor(() =>
      expect(
        screen.queryByText(/got no answer; it may already have gone through/),
      ).toBeNull(),
    );
  });

  /**
   * A refusal has nothing to retry or overwrite, but it does have to go: the
   * engine holds it until it is settled, and the line sits over the view
   * until someone takes it down.
   */
  it('lets a refusal be dismissed once it has been read', async () => {
    const { engine, store, runtime } = await open();
    vi.spyOn(store, 'save').mockRejectedValueOnce(
      new ViewStoreError('FORBIDDEN', 'not yours'),
    );
    editIt(runtime);

    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    await screen.findByText(/You may not write to this view/);
    expect(engine.pendingWrites().size).toBe(1);

    await clickWhenEnabled('Dismiss');

    await waitFor(() =>
      expect(screen.queryByText(/You may not write to this view/)).toBeNull(),
    );
    expect(engine.pendingWrites().size).toBe(0);
    expect(runtime.getSnapshot().write).toBeNull();
  });

  it('says why a write was refused, in words rather than a code', async () => {
    const { store, runtime } = await open();
    vi.spyOn(store, 'save').mockRejectedValueOnce(
      new ViewStoreError('FORBIDDEN', 'not yours'),
    );
    editIt(runtime);

    fireEvent.click(screen.getByRole('button', { name: 'Save' }));

    const alert = await screen.findByRole('alert');
    expect(alert.textContent).toContain('You may not write to this view.');
    expect(alert.textContent).toContain('not yours');
  });

  /**
   * A host may wire only the generic callback and keep its list fresh there;
   * a recovered delete is still a recovered write, and the view it deleted is
   * still gone.
   */
  it('tells onRecovered about a recovered delete too', async () => {
    const onDeleted = vi.fn();
    const onRecovered = vi.fn();
    const commands = {
      can: { save: true, saveAs: true },
      state: {
        pending: false,
        error: null,
        dirty: false,
        blocked: true,
        lastSavedAt: null,
        write: {
          kind: 'unknown',
          requestId: 'r1',
          payload: {
            action: 'delete',
            id: 'orders-1',
            definitionId: 'orders',
            revision: '1',
          },
        },
      },
      retry: vi.fn().mockResolvedValue({ landed: true, instance: null }),
      abandon: vi.fn(),
    };
    render(
      <ViewSurface>
        <WriteOutcome
          commands={commands as never}
          title="Mine"
          onDeleted={onDeleted}
          onRecovered={onRecovered}
        />
      </ViewSurface>,
    );

    await clickWhenEnabled('Try again');

    await waitFor(() => expect(onDeleted).toHaveBeenCalled());
    expect(onRecovered).toHaveBeenCalledWith('delete');
  });

  it('tells onRenamed about a recovered rename', async () => {
    const onRenamed = vi.fn();
    const renamed: ViewInstance = { ...mine, title: 'Renamed', revision: '2' };
    const commands = {
      can: { save: true, saveAs: true },
      state: {
        pending: false,
        error: null,
        dirty: false,
        blocked: true,
        lastSavedAt: null,
        write: {
          kind: 'unknown',
          requestId: 'r1',
          payload: {
            action: 'rename',
            id: 'orders-1',
            revision: '1',
            title: 'Renamed',
          },
        },
      },
      retry: vi.fn().mockResolvedValue({ landed: true, instance: renamed }),
      abandon: vi.fn(),
    };
    render(
      <ViewSurface>
        <WriteOutcome
          commands={commands as never}
          title="Mine"
          onRenamed={onRenamed}
        />
      </ViewSurface>,
    );

    await clickWhenEnabled('Try again');

    await waitFor(() => expect(onRenamed).toHaveBeenCalledWith(renamed));
  });
});

/**
 * The same commands seen from the workbench they are used in: the button
 * group sits in a real header, over a view that was opened, saved and left.
 * They moved here from `recordWorkbench.test.tsx`, where they were about
 * saving rather than about the workbench.
 */
describe('save actions', () => {
  async function open() {
    const harness = workbenchSetup();
    render(
      <DataWorkbench
        engine={harness.engine}
        definitionId="orders"
        instanceId="orders-1"
      />,
    );
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));
    return harness;
  }

  /**
   * Save as lives in the split button's menu whenever saving in place is also
   * allowed: one button says the thing to do now, the menu holds the rest.
   */
  async function openSaveAs() {
    fireEvent.click(screen.getByRole('button', { name: 'More view actions' }));
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Save as' }));
    return screen.findByRole('dialog');
  }

  /** An edit the toolbar can make, so the draft has something to save. */
  async function dropAColumn() {
    fireEvent.click(screen.getByRole('button', { name: /Columns/ }));
    fireEvent.click(
      await screen.findByRole('checkbox', { name: 'Show Warehouse' }),
    );
    await waitFor(() => expect(dataColumnHeaders()).toHaveLength(4));
    // The column menu stays open after a pick; close it before the next
    // click, which the open menu would swallow.
    fireEvent.keyDown(document.body, { key: 'Escape' });
  }

  it('has nothing to save until the view is edited', async () => {
    await open();

    const save = screen.getByRole('button', { name: 'Save' });
    expect(save.hasAttribute('disabled')).toBe(true);

    await dropAColumn();
    await waitFor(() =>
      expect(
        screen.getByRole('button', { name: 'Save' }).hasAttribute('disabled'),
      ).toBe(false),
    );
  });

  it('saves the open view in place', async () => {
    const { store } = await open();
    await dropAColumn();

    fireEvent.click(screen.getByRole('button', { name: 'Save' }));

    await landed(store);
    expect((await store.get('orders-1')).revision).toBe('2');
    // The landing is said once, on the button that was pressed and to a
    // screen reader, which does not re-read a control it already announced.
    // Addressed as the one that is not a live region of its own: the result
    // block carries the workbench's announcer, which is a `status` too.
    await waitFor(() =>
      expect(
        document.querySelector('[role="status"]:not([aria-live])')?.textContent,
      ).toBe('View saved'),
    );
  });

  it('takes the edits back to the last saved config', async () => {
    await open();
    await dropAColumn();

    fireEvent.click(await screen.findByRole('button', { name: 'Revert' }));
    // Asked first: the press loses the whole draft, and nothing puts one
    // back (test/viewHeader.test.tsx «taking the edits back»).
    fireEvent.click(
      within(await screen.findByRole('alertdialog')).getByRole('button', {
        name: 'Revert',
      }),
    );

    await waitFor(() => expect(dataColumnHeaders()).toHaveLength(3));
  });

  it('saves a copy under a new title', async () => {
    const { store } = await open();

    const dialog = await openSaveAs();
    fireEvent.change(within(dialog).getByLabelText('Title'), {
      target: { value: 'Pending only' },
    });
    fireEvent.click(
      within(dialog).getByRole('button', { name: 'Create view' }),
    );

    await landed(store);
    expect(
      (await store.list('orders')).items.map(item => item.title),
    ).toContain('Pending only');
  });

  it('opens on a copy of the title it was asked from', async () => {
    await open();

    const dialog = await openSaveAs();
    expect(
      (within(dialog).getByLabelText('Title') as HTMLInputElement).value,
    ).toBe('Mine copy');
  });

  it('saves a copy everyone can see', async () => {
    const { store } = await open();

    const dialog = await openSaveAs();
    fireEvent.change(within(dialog).getByLabelText('Title'), {
      target: { value: 'Ours' },
    });
    fireEvent.click(within(dialog).getByRole('radio', { name: 'Everyone' }));
    fireEvent.click(
      within(dialog).getByRole('button', { name: 'Create view' }),
    );

    await landed(store);
    expect(
      (await store.list('orders')).items.find(item => item.title === 'Ours')
        ?.scope,
    ).toBe('shared');
  });

  /**
   * Save as defaulted to "Only me" whatever the store allowed, so a user who
   * may only publish shared views pressed Save and was refused by the engine
   * for a scope the dialog had picked on their behalf. The option stays on
   * offer — disabled, and saying why — because a scope that simply vanished
   * reads as one this view cannot have rather than one this user cannot make.
   */
  it('offers only the audience the user may create in', async () => {
    const store = tracked(
      new MemoryViewStore({
        instances: [mine],
        permissions: () => ({
          createPersonal: false,
          createShared: true,
          reorder: true,
          setDefault: true,
          instance: () => ({ save: true, rename: true, delete: true }),
        }),
      }),
    );
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store,
    });
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
      />,
    );
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    const dialog = await openSaveAs();
    const onlyMe = within(dialog).getByRole('radio', { name: 'Only me' });
    expect(onlyMe.getAttribute('aria-disabled')).toBe('true');
    expect(dialog.textContent).toContain('(no permission to create)');
    expect(
      within(dialog).getByRole('radio', { name: 'Everyone' }).ariaChecked,
    ).toBe('true');

    fireEvent.change(within(dialog).getByLabelText('Title'), {
      target: { value: 'Ours' },
    });
    fireEvent.click(
      within(dialog).getByRole('button', { name: 'Create view' }),
    );

    await landed(store);
    expect(
      (await store.list('orders')).items.find(item => item.title === 'Ours')
        ?.scope,
    ).toBe('shared');
  });

  /**
   * A system view is nobody's to write to, so there is no button group at
   * all — only the copy that is the one thing that can be done with it.
   */
  it('offers only a copy of a view nobody may write to', async () => {
    const { engine } = workbenchSetup();
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId={systemInstanceId('orders', 'all')}
      />,
    );
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));

    expect(screen.queryByRole('button', { name: 'Save' })).toBeNull();
    expect(
      screen.queryByRole('button', { name: 'More view actions' }),
    ).toBeNull();
    expect(screen.getByRole('button', { name: 'Save as' })).toBeDefined();
  });
});
