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
  render,
  renderHook,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { StrictMode, type ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ViewStoreError } from '../src/index.js';
import { useOpenView, useSaveCommands } from '../src/react/index.js';
import { DataWorkbench } from '../src/ui/index.js';
import { WriteOutcome } from '../src/ui/workbench/WriteOutcome.js';
import { deferred, recordConfig } from './fixtures.js';
import { engineWith } from './fixtures/hooks.js';

afterEach(cleanup);

/**
 * #8104: a rename, an audience change or a delete sent through the open view
 * waits while the view's band shows an outcome the engine holds, and says
 * which. On `main` a conflict or a refusal on the band let it through, to be
 * recorded on nothing; an `unknown` stopped it with nothing said.
 */

type Band = 'conflict' | 'rejected' | 'unknown';

const ANSWER: Record<Band, ViewStoreError> = {
  conflict: new ViewStoreError('CONFLICT', 'moved on'),
  rejected: new ViewStoreError('FORBIDDEN', 'not yours'),
  unknown: new ViewStoreError('UNAVAILABLE', 'no answer'),
};

const CODE: Record<Band, string> = {
  conflict: 'view.write.conflict-pending',
  rejected: 'view.write.rejected-pending',
  unknown: 'view.write.unknown-pending',
};

async function withBand(band: Band) {
  const { engine, store } = engineWith();
  const { result } = renderHook(() => {
    const opened = useOpenView(engine, 'orders-1');
    return { opened, commands: useSaveCommands(engine, opened.runtime) };
  });
  await waitFor(() => expect(result.current.opened.runtime).not.toBeNull());
  const save = store.save.bind(store);
  const spy = vi.spyOn(store, 'save');
  spy.mockImplementationOnce(async (...args) => {
    // A conflict is read from what the store holds: another reader's save.
    if (band === 'conflict') await save(...args);
    throw ANSWER[band];
  });
  act(() => result.current.opened.runtime?.edit({ pageSize: 44 }));
  await act(async () => {
    await result.current.commands.save();
  });
  expect(result.current.commands.state.write?.kind).toBe(band);
  spy.mockImplementation(save);
  return { engine, store, result, spy };
}

type Commands = ReturnType<typeof useSaveCommands>;
const COMMANDS: [string, (c: Commands) => Promise<unknown>, unknown][] = [
  ['rename', c => c.rename('Renamed'), null],
  ['changeAudience', c => c.changeAudience!('shared'), null],
  ['delete', c => c.delete(), false],
];

/** The way out of what the band shows, as the band offers it. */
async function settle(band: Band, commands: Commands) {
  if (band === 'conflict') await commands.resolveConflict('reload');
  else if (band === 'rejected') commands.abandon(commands.state.write!);
  else await commands.retry();
}

describe('a header write while the band shows an outcome (#8104)', () => {
  const rows = (['conflict', 'rejected', 'unknown'] as const).flatMap(band =>
    COMMANDS.map(
      ([name, send, fallback]) => [band, name, send, fallback] as const,
    ),
  );

  it.each(rows)(
    'band %s: %s is refused with a sentence naming it, and goes once that is settled',
    async (band, name, send, fallback) => {
      const { store, result, spy } = await withBand(band);
      const before = await store.get('orders-1');
      const calls = spy.mock.calls.length;

      let answer: unknown;
      await act(async () => {
        answer = await send(result.current.commands);
      });

      expect(answer).toBe(fallback);
      expect(result.current.commands.state.error).toMatchObject({
        code: CODE[band],
        params: { action: 'save' },
      });
      expect(result.current.commands.state.write?.kind).toBe(band);
      expect(await store.get('orders-1')).toEqual(before);
      expect(spy.mock.calls.length).toBe(calls);

      // The way out, then the same command again, to its landing.
      await act(async () => {
        await settle(band, result.current.commands);
      });
      expect(result.current.commands.state.write).toBeNull();
      await act(async () => {
        answer = await send(result.current.commands);
      });
      expect(result.current.commands.state.error).toBeNull();
      if (name === 'delete') {
        expect(answer).toBe(true);
        expect((await store.list('orders')).items).toEqual([]);
      } else if (name === 'rename') {
        expect((await store.get('orders-1')).title).toBe('Renamed');
      } else {
        expect((await store.get('orders-1')).scope).toBe('shared');
      }
    },
  );

  it.each(['conflict', 'rejected', 'unknown'] as const)(
    'band %s: the refusal goes when another entrance settles the band',
    async band => {
      const { engine, result } = await withBand(band);
      await act(async () => {
        await result.current.commands.rename('Renamed');
      });
      expect(result.current.commands.state.error?.code).toBe(CODE[band]);

      // The manager's row settles through the engine, not these commands.
      const { requestId } = result.current.commands.state.write!;
      act(() => engine.abandonWrite({ id: requestId }));

      expect(result.current.commands.state.write).toBeNull();
      expect(result.current.commands.state.error).toBeNull();
    },
  );

  it('says the band’s outcome as it is now, while the band still shows the write it was refused over', async () => {
    const { engine, store, result, spy } = await withBand('unknown');
    await act(async () => {
      await result.current.commands.rename('Renamed');
    });
    expect(result.current.commands.state.error?.code).toBe(CODE.unknown);
    const { requestId } = result.current.commands.state.write!;

    // Retried from the manager's row: the same request, answered `conflict`.
    const save = store.save.bind(store);
    spy.mockImplementationOnce(async (...args) => {
      await save(...args);
      throw ANSWER.conflict;
    });
    await act(async () => {
      await engine.retryWrite({ id: requestId }).catch(() => null);
    });

    expect(result.current.commands.state.write).toMatchObject({
      requestId,
      kind: 'conflict',
    });
    expect(result.current.commands.state.error?.code).toBe(CODE.conflict);
  });

  it('does not come back for a later outcome on the band that it was not refused over', async () => {
    const { engine, store, result } = await withBand('rejected');
    await act(async () => {
      await result.current.commands.rename('Renamed');
    });
    expect(result.current.commands.state.error?.code).toBe(CODE.rejected);
    const first = result.current.commands.state.write!;
    act(() => engine.abandonWrite({ id: first.requestId }));
    expect(result.current.commands.state.error).toBeNull();

    // The manager's rename of the open view fails and lands on the band.
    vi.spyOn(store, 'rename').mockRejectedValueOnce(ANSWER.rejected);
    await act(async () => {
      await engine.rename('orders-1', 'Other').catch(() => null);
    });

    expect(result.current.commands.state.write?.kind).toBe('rejected');
    expect(result.current.commands.state.write?.requestId).not.toBe(
      first.requestId,
    );
    expect(result.current.commands.state.error).toBeNull();
  });

  it('sends nothing for a command whose view was released while it waited', async () => {
    const { engine, store } = engineWith();
    const { result, rerender } = renderHook(
      ({ id }: { id: string | null }) => {
        const opened = useOpenView(engine, id);
        return { opened, commands: useSaveCommands(engine, opened.runtime) };
      },
      { initialProps: { id: 'orders-1' as string | null } },
    );
    await waitFor(() => expect(result.current.opened.runtime).not.toBeNull());
    const runtime = result.current.opened.runtime!;
    const held = deferred<void>();
    const save = store.save.bind(store);
    vi.spyOn(store, 'save').mockImplementationOnce(async (...args) => {
      await held.promise;
      return save(...args);
    });
    const rename = vi.spyOn(store, 'rename');
    act(() => runtime.edit({ pageSize: 44 }));
    const commands = result.current.commands;
    let saved!: Promise<unknown>;
    let renamed!: Promise<unknown>;
    act(() => {
      saved = commands.save();
      renamed = commands.rename('Renamed');
    });

    rerender({ id: null });
    await waitFor(() => expect(runtime.disposed).toBe(true));
    held.resolve();
    await act(async () => {
      await saved;
    });

    expect(await renamed).toBeNull();
    expect(rename).not.toHaveBeenCalled();
    expect(result.current.commands.state.error).toBeNull();
  });

  it('says nothing of the band’s outcome once the view is disposed under the commands', async () => {
    const { engine, store } = engineWith();
    const runtime = await engine.open('orders-1');
    const { result, rerender } = renderHook(() =>
      useSaveCommands(engine, runtime),
    );
    vi.spyOn(store, 'save').mockRejectedValueOnce(ANSWER.rejected);
    act(() => runtime.edit({ pageSize: 44 }));
    await act(async () => {
      await result.current.save();
    });
    await act(async () => {
      await result.current.rename('Renamed');
    });
    expect(result.current.state.error?.code).toBe(CODE.rejected);

    // The host releases the view; the commands still hold it.
    act(() => runtime.dispose());
    rerender();

    expect(engine.pendingWrites().size).toBe(1);
    expect(result.current.state.error).toBeNull();
  });

  it('sends a header write as before when the band shows nothing', async () => {
    const { engine, store } = engineWith();
    const { result } = renderHook(() => {
      const opened = useOpenView(engine, 'orders-1');
      return { opened, commands: useSaveCommands(engine, opened.runtime) };
    });
    await waitFor(() => expect(result.current.opened.runtime).not.toBeNull());
    await act(async () => {
      await result.current.commands.rename('Renamed');
    });
    expect((await store.get('orders-1')).title).toBe('Renamed');
  });
});

const SENTENCE: Record<Band, string> = {
  conflict:
    'Someone else saved this view after your last save. Answer that first, then try again.',
  rejected: 'Your last save was refused. Dismiss it first, then try again.',
  unknown:
    'The last save has not been confirmed yet. Retry it or abandon it before writing again.',
};

describe('the refusal on screen (#8104)', () => {
  it.each(['conflict', 'rejected', 'unknown'] as const)(
    'band %s: is said under the band, and goes when the manager settles the band',
    async band => {
      const { engine, result } = await withBand(band);
      const outcome = () => (
        <WriteOutcome commands={result.current.commands} title="Mine" />
      );
      const view = render(outcome());
      await act(async () => {
        await result.current.commands.changeAudience!('shared');
      });
      view.rerender(outcome());
      expect(screen.getByText(SENTENCE[band])).toBeTruthy();

      const { requestId } = result.current.commands.state.write!;
      act(() => engine.abandonWrite({ id: requestId }));
      view.rerender(outcome());

      expect(screen.queryByText(SENTENCE[band])).toBeNull();
    },
  );

  it('is said under the band in the workbench, and goes with the band', async () => {
    const { engine, store } = engineWith();
    const user = userEvent.setup();
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
      />,
    );
    await screen.findAllByRole('row');
    vi.spyOn(store, 'save').mockRejectedValueOnce(ANSWER.rejected);
    const runtime = engine.openRuntimes()[0]!;
    act(() => runtime.edit({ pageSize: 44 }));
    await act(async () => {
      await engine.save(runtime).catch(() => null);
    });
    await screen.findByRole('button', { name: 'Dismiss' });

    await user.click(screen.getByRole('button', { name: 'More view actions' }));
    await user.click(
      await screen.findByRole('menuitem', { name: /Make (shared|personal)/ }),
    );

    expect(
      await screen.findByText(
        'Your last save was refused. Dismiss it first, then try again.',
      ),
    ).toBeTruthy();
    await user.click(screen.getByRole('button', { name: 'Dismiss' }));
    await waitFor(() =>
      expect(
        screen.queryByText(
          'Your last save was refused. Dismiss it first, then try again.',
        ),
      ).toBeNull(),
    );
  });
});

describe('the band’s own unknown, settled elsewhere (#8104)', () => {
  it('says no more that the save got no answer once another entrance settles it', async () => {
    const { engine, result } = await withBand('unknown');
    const outcome = () => (
      <WriteOutcome commands={result.current.commands} title="Mine" />
    );
    const view = render(outcome());
    expect(result.current.commands.state.error?.code).toBe(
      'view.save.failed.unknown',
    );
    expect(screen.getByRole('button', { name: 'Try again' })).toBeTruthy();

    // The host settles it through the engine, by its id.
    const { requestId } = result.current.commands.state.write!;
    act(() => engine.abandonWrite({ id: requestId }));
    view.rerender(outcome());

    expect(result.current.commands.state.write).toBeNull();
    expect(result.current.commands.state.error).toBeNull();
    expect(screen.queryByRole('alert')).toBeNull();
    expect(view.container.textContent).toBe('');
  });

  it('says no more that the save got no answer once another entrance retries it into a refusal', async () => {
    const { engine, result, spy } = await withBand('unknown');
    expect(result.current.commands.state.error?.code).toBe(
      'view.save.failed.unknown',
    );
    const { requestId } = result.current.commands.state.write!;

    // Retried through the engine by its id, and refused this time: the
    // ledger holds a definite answer under the id the sentence was left for.
    spy.mockRejectedValueOnce(ANSWER.rejected);
    await act(async () => {
      await engine.retryWrite({ id: requestId }).catch(() => null);
    });

    expect(result.current.commands.state.write).toMatchObject({
      requestId,
      kind: 'rejected',
    });
    expect(result.current.commands.state.error).toBeNull();
  });
});

/**
 * The open view's save ends in a conflict (another reader saved first), and
 * the user opens the copy dialog on it.
 */
async function copyingOut(wrap: (node: ReactNode) => ReactNode = node => node) {
  const { engine, store } = engineWith();
  const user = userEvent.setup();
  render(
    wrap(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
      />,
    ),
  );
  await screen.findAllByRole('row');
  await store.save('orders-1', recordConfig({ pageSize: 30 }), '1', {
    requestId: 'other',
  });
  const runtime = engine.openRuntimes()[0]!;
  act(() => runtime.edit({ pageSize: 44 }));
  await act(async () => {
    await engine.save(runtime).catch(() => null);
  });
  await user.click(await screen.findByRole('button', { name: 'Save my copy' }));
  const dialog = await screen.findByRole('dialog');
  const [conflict] = engine.pendingWrites().values();
  expect(conflict?.kind).toBe('conflict');
  /** The store refuses the copy: its own refusal takes the band. */
  const refuseCopy = async () => {
    vi.spyOn(store, 'create').mockRejectedValueOnce(ANSWER.rejected);
    await user.click(
      within(dialog).getByRole('button', { name: 'Create view' }),
    );
    await screen.findByRole('button', { name: 'Dismiss' });
  };
  return { engine, user, runtime, conflict: conflict!, refuseCopy };
}

/** What the ledger holds, by the action each write carries. */
const held = (engine: ReturnType<typeof engineWith>['engine']) =>
  [...engine.pendingWrites().values()].map(
    write => `${write.payload.action}:${write.kind}`,
  );

describe('a copy out of the band’s conflict (#8104)', () => {
  it('lets nothing go once the conflict was settled elsewhere while the copy dialog was open', async () => {
    const { engine, conflict } = await copyingOut();

    // The host settles it through the engine while the dialog is open.
    act(() => engine.abandonWrite({ id: conflict.requestId }));
    await act(async () => {});

    // Nothing is let go a second time, so nothing is said of a failed one.
    expect(engine.pendingWrites().size).toBe(0);
    expect(screen.queryByText('That write is already settled.')).toBeNull();
  });

  it('lets go the conflict answered again under its own request id while the dialog was open, once the copy is refused', async () => {
    const { engine, conflict, refuseCopy } = await copyingOut();

    // The host retries it by id, and the store answers conflict again.
    await act(async () => {
      await engine.retryWrite({ id: conflict.requestId }).catch(() => null);
    });
    const again = engine.pendingWrites().get(conflict.requestId);
    expect(again?.kind).toBe('conflict');
    expect(again).not.toBe(conflict);
    // Still drawn, still answerable, and the copy is still being made. The
    // dialog over it is modal, so the band is read off the document.
    expect(screen.getByRole('dialog')).toBeTruthy();
    const band = document.querySelector('[data-slot="write-outcome"]');
    expect(
      [...(band?.querySelectorAll('button') ?? [])].map(it => it.textContent),
    ).toEqual(['Take theirs', 'Save my copy', 'Keep mine']);

    await refuseCopy();

    // The copy's refusal is on the band; the conflict it came out of is not
    // left stranded in the ledger.
    expect(held(engine)).toEqual(['create:rejected']);
  });

  it('does not open the copy dialog by itself on the next conflict once a copy was refused', async () => {
    const { engine, user, runtime, refuseCopy } = await copyingOut();
    await refuseCopy();
    expect(screen.queryByRole('dialog')).toBeNull();
    await user.click(screen.getByRole('button', { name: 'Dismiss' }));
    await waitFor(() => expect(engine.pendingWrites().size).toBe(0));

    // Saved again against the same baseline: another conflict.
    act(() => runtime.edit({ pageSize: 45 }));
    await act(async () => {
      await engine.save(runtime).catch(() => null);
    });
    expect(held(engine)).toEqual(['save:conflict']);

    expect(screen.queryByRole('dialog')).toBeNull();
    expect(
      await screen.findByRole('button', { name: 'Save my copy' }),
    ).toBeTruthy();
  });

  it('lets the conflict go once the copy is refused, under Strict Mode', async () => {
    const { engine, refuseCopy } = await copyingOut(node => (
      <StrictMode>{node}</StrictMode>
    ));

    await refuseCopy();

    expect(held(engine)).toEqual(['create:rejected']);
  });
});

describe('letting go of a state the caller drew (#8104)', () => {
  it('leaves an answer that took the drawn state’s request id since', async () => {
    const { engine, result, spy } = await withBand('unknown');
    const drawn = result.current.commands.state.write!;
    // Retried through another entrance, and refused this time.
    spy.mockRejectedValueOnce(ANSWER.rejected);
    await act(async () => {
      await engine.retryWrite({ id: drawn.requestId }).catch(() => null);
    });
    const refused = engine.pendingWrites().get(drawn.requestId)!;
    expect(refused.kind).toBe('rejected');

    act(() => result.current.commands.abandon(drawn));

    expect([...engine.pendingWrites().values()]).toEqual([refused]);
    expect(result.current.commands.state.write).toBe(refused);
  });
});
