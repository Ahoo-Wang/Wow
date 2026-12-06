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
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ViewStoreError } from '../src/index.js';
import { useOpenView, useSaveCommands } from '../src/react/index.js';
import { DataWorkbench } from '../src/ui/index.js';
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

describe('the refusal on screen (#8104)', () => {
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
