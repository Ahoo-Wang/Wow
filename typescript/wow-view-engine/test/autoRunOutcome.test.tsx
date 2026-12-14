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
 * The tray's auto-run switch when the preferences write behind it fails
 * (#7919), in both of its hosts: the data workbench and the new-analysis
 * dialog.
 *
 * Nothing on screen can retry, overwrite or abandon the switch's write, so
 * the host settles it: the outcome is let go and the preferences read again,
 * and the switch reads what the store holds — only when that read fails too,
 * what it showed before the press. A line under the switch says which. No
 * rejection goes unhandled, and nothing stays in `engine.pendingWrites()` to
 * refuse the manager's reorder and set-default (`view.write.unknown-pending`).
 */

import { useState } from 'react';
import {
  AggregationFunction,
  AggregationGroupType,
} from '@ahoo-wang/wow-client/dsl';
import {
  cleanup,
  fireEvent,
  render,
  renderHook,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  type ViewInstance,
} from '../src/index.js';
import {
  isPreferencesUnread,
  PreferencesUnread,
  useWorkbench,
} from '../src/react/index.js';
import { DataWorkbench } from '../src/ui/index.js';
import { NewAnalysisDialog } from '../src/ui/dashboard/NewAnalysisDialog.js';
import {
  analysisConfig,
  deferred,
  nextTask,
  ordersDefinition,
  resourcesOf,
  testSource,
} from './fixtures.js';
import { openTray } from './fixtures/workbench.js';

afterEach(cleanup);

const UNSAVED =
  'Run automatically was not saved. The switch shows the saved setting.';
const UNREAD =
  'Run automatically was not saved, and the saved setting could not be read. The switch shows it as before.';

/** Rejections nobody handled, heard by the process while a row runs. */
const unhandled: unknown[] = [];
const hear = (reason: unknown) => unhandled.push(reason);
beforeEach(() => {
  unhandled.length = 0;
  process.on('unhandledRejection', hear);
  return () => {
    process.off('unhandledRejection', hear);
  };
});

/**
 * How the store answers the switch's one write:
 * - `conflict`: another tab moved first (`CONFLICT`), the store's state not
 *   on the error, so the ledger reads it; `conflict-carried`: carried on it;
 *   `conflict-unreadable`: and the ledger's read of it fails (`rejected`);
 * - `unavailable`: it could not be reached, nothing written; `storage`: the
 *   browser's storage would not keep it;
 * - `landed`: it was written, the answer lost — an unknown outcome over a
 *   write that did land;
 * - `unread`: it could not be reached, and neither can the preferences be
 *   read from then on;
 * - `list-unread`: it could not be reached; the read after it answers, the
 *   list's reload after that does not.
 */
type Fault =
  | 'conflict'
  | 'conflict-carried'
  | 'conflict-unreadable'
  | 'unavailable'
  | 'storage'
  | 'landed'
  | 'unread'
  | 'list-unread';

/** The store's next preferences write fails as `fault` says; later ones go through. */
function failNextWrite(store: MemoryViewStore, fault: Fault) {
  const write = store.setPreferences.bind(store);
  const read = store.getPreferences.bind(store);
  const offline = () => new ViewStoreError('UNAVAILABLE', 'offline');
  return vi
    .spyOn(store, 'setPreferences')
    .mockImplementationOnce(async (definitionId, next, context) => {
      const reads = vi.spyOn(store, 'getPreferences');
      switch (fault) {
        case 'landed':
          await write(definitionId, next, context);
          throw new ViewStoreError('UNAVAILABLE', 'the answer was lost');
        case 'conflict':
          throw new ViewStoreError('CONFLICT', 'another tab moved first');
        case 'conflict-carried':
          throw new ViewStoreError('CONFLICT', 'another tab moved first', {
            preferences: await read(definitionId),
          });
        case 'conflict-unreadable':
          reads.mockRejectedValueOnce(offline());
          throw new ViewStoreError('CONFLICT', 'another tab moved first');
        case 'storage':
          throw new ViewStoreError('UNAVAILABLE', 'full', { storage: true });
        case 'unread':
          reads.mockRejectedValue(offline());
          throw offline();
        case 'list-unread':
          reads.mockImplementationOnce(read).mockRejectedValue(offline());
          throw offline();
        default:
          throw offline();
      }
    });
}

const analysisView: ViewInstance = {
  id: 'orders-2',
  definitionId: 'orders',
  title: 'By warehouse',
  scope: 'personal',
  revision: '1',
  config: analysisConfig(),
};

function analysable(id = 'orders', title = 'Orders') {
  return ordersDefinition({
    id,
    title,
    analysis: {
      count: true,
      fields: [
        {
          field: 'warehouse',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'amount',
          groups: [],
          functions: [AggregationFunction.SUM],
        },
      ],
    },
  });
}

function engineOver(store: MemoryViewStore, definitions = [analysable()]) {
  const source = testSource();
  return new ViewEngine({
    resources: resourcesOf(definitions, () => source),
    store,
  });
}

/** What auto-run is stored as before the press; `unsaid`, never written. */
type Start = boolean | 'unsaid';

/** The workbench on a saved analysis, its tray open. */
async function workbench(fault: Fault, start: Start = false) {
  const store = new MemoryViewStore({ instances: [analysisView] });
  const engine = engineOver(store);
  if (start !== 'unsaid') await engine.setAutoRun('orders', start);
  const view = render(
    <DataWorkbench
      engine={engine}
      definitionId="orders"
      instanceId={analysisView.id}
      viewKinds={['analysis']}
    />,
  );
  await openTray();
  await shows(start !== false);
  const write = failNextWrite(store, fault);
  return { store, engine, write, view };
}

const autoRunSwitch = (scope: HTMLElement = document.body) =>
  scope.querySelector<HTMLElement>('[data-slot="auto-run"] [role="checkbox"]')!;
const failure = () =>
  document.querySelector<HTMLElement>('[data-slot="auto-run-failed"]');
const shows = (on: boolean) =>
  waitFor(() =>
    expect(autoRunSwitch()?.getAttribute('aria-checked')).toBe(String(on)),
  );
/** What the analysis surface's one voice said. */
const said = () =>
  document.querySelector('[data-slot="analysis-announcement"]')?.textContent ??
  '';

/**
 * Presses the switch, waits for its write to be sent, and long enough after
 * for a rejection nobody handles to reach the process.
 */
async function press(write: { mock: { calls: unknown[] } }): Promise<void> {
  const before = write.mock.calls.length;
  fireEvent.click(autoRunSwitch());
  await waitFor(() => expect(write.mock.calls.length).toBe(before + 1));
  for (let turn = 0; turn < 5; turn++) await nextTask();
}

/** Presses the switch and waits for the line its failed write leaves. */
async function pressAndFail(
  write: Parameters<typeof press>[0],
): Promise<HTMLElement> {
  await press(write);
  return await waitFor(() => {
    expect(failure()).not.toBeNull();
    return failure()!;
  });
}

const ROWS: { fault: Fault; start: Start; ends: boolean; says: string }[] = [
  // The store holds what it held before the press: off.
  { fault: 'conflict', start: false, ends: false, says: UNSAVED },
  { fault: 'conflict-carried', start: false, ends: false, says: UNSAVED },
  { fault: 'conflict-unreadable', start: false, ends: false, says: UNSAVED },
  { fault: 'unavailable', start: false, ends: false, says: UNSAVED },
  { fault: 'storage', start: false, ends: false, says: UNSAVED },
  // A reload that fails after the read does not drop it to the default.
  { fault: 'list-unread', start: false, ends: false, says: UNSAVED },
  // Never said: the store says nothing, which reads as on.
  { fault: 'conflict', start: 'unsaid', ends: true, says: UNSAVED },
  // The write landed: the store holds the pressed value.
  { fault: 'landed', start: false, ends: true, says: UNSAVED },
  { fault: 'landed', start: true, ends: false, says: UNSAVED },
  // Nothing could be read: the value before the press, not the default.
  { fault: 'unread', start: false, ends: false, says: UNREAD },
];
describe('the workbench: a failed auto-run write (#7919)', () => {
  it('leaves no rejection unhandled and nothing pending', async () => {
    const { engine, write } = await workbench('unavailable');
    await press(write);
    expect(unhandled).toEqual([]);
    expect(engine.pendingWrites().size).toBe(0);
  });

  it.each(ROWS)(
    '$fault from $start: ends $ends, says so, leaves nothing unhandled or pending',
    async ({ fault, start, ends, says }) => {
      const { engine, write } = await workbench(fault, start);
      const line = await pressAndFail(write);

      expect(write).toHaveBeenCalledTimes(1);
      expect(line.textContent).toBe(says);
      await waitFor(() => expect(said()).toContain(says));
      await shows(ends);
      expect(
        autoRunSwitch().getAttribute('aria-describedby')?.split(' '),
      ).toContain(line.id);
      expect(unhandled).toEqual([]);
      expect(engine.pendingWrites().size).toBe(0);
    },
  );

  it('accepts the reorder and the default after a write that did not land', async () => {
    const { store, engine, write } = await workbench('unavailable');
    await pressAndFail(write);

    await expect(engine.reorder('orders', ['orders-2'])).resolves.toEqual(
      expect.objectContaining({ order: ['orders-2'], autoRun: false }),
    );
    await expect(engine.setDefault('orders', 'orders-2')).resolves.toEqual(
      expect.objectContaining({ defaultInstanceId: 'orders-2' }),
    );
    expect(await store.getPreferences('orders')).toEqual(
      expect.objectContaining({
        order: ['orders-2'],
        defaultInstanceId: 'orders-2',
        autoRun: false,
      }),
    );
  });

  it('accepts the reorder over the refreshed revision after a write that landed, with no conflict', async () => {
    const { store, engine, write } = await workbench('landed');
    await pressAndFail(write);
    const landed = await store.getPreferences('orders');
    expect(landed.autoRun).toBe(true);

    // Over the revision the landed write left, not the one before it: no
    // conflict for the reader to resolve, and the landed value kept.
    await expect(engine.reorder('orders', ['orders-2'])).resolves.toEqual(
      expect.objectContaining({ order: ['orders-2'], autoRun: true }),
    );
    expect(write).toHaveBeenLastCalledWith(
      'orders',
      expect.objectContaining({ revision: landed.revision }),
      expect.anything(),
    );
    expect(engine.pendingWrites().size).toBe(0);
  });

  it('says the failure once, keeps it over a re-render, and takes it away at the next press', async () => {
    const { engine, view, write } = await workbench('unavailable');
    const line = await pressAndFail(write);

    view.rerender(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId={analysisView.id}
        viewKinds={['analysis']}
      />,
    );
    expect(failure()).toBe(line);
    expect(
      document.querySelectorAll('[data-slot="auto-run-failed"]'),
    ).toHaveLength(1);
    // Not an alert of its own: the voice said it, once.
    expect(line.getAttribute('role')).toBeNull();

    // The next press goes through: the line goes, the switch is on.
    fireEvent.click(autoRunSwitch());
    expect(failure()).toBeNull();
    await shows(true);
    expect(write).toHaveBeenCalledTimes(2);
    expect(failure()).toBeNull();
    expect(unhandled).toEqual([]);
  });

  it('takes no second press while one is out', async () => {
    const { store, engine, write: failing } = await workbench('unavailable');
    failing.mockRestore();
    const held = deferred<void>();
    const write = store.setPreferences.bind(store);
    const sent = vi
      .spyOn(store, 'setPreferences')
      .mockImplementation(async (definitionId, next, context) => {
        await held.promise;
        return write(definitionId, next, context);
      });
    fireEvent.click(autoRunSwitch());
    await waitFor(() => expect(sent).toHaveBeenCalledTimes(1));
    expect(autoRunSwitch().getAttribute('aria-readonly')).toBe('true');
    fireEvent.click(autoRunSwitch());
    for (let turn = 0; turn < 5; turn++) await nextTask();
    held.resolve();

    await shows(true);
    expect(sent).toHaveBeenCalledTimes(1);
    expect(failure()).toBeNull();
    expect(engine.pendingWrites().size).toBe(0);
    expect(unhandled).toEqual([]);
  });

  it('lets the list take over the kept value once it answers anew', async () => {
    const { store, engine, write } = await workbench('unread');
    await pressAndFail(write);
    await shows(false);

    // The store answers again, and another write brings the list round.
    vi.mocked(store.getPreferences).mockRestore();
    await engine.setAutoRun('orders', true);
    await engine.rename(analysisView.id, 'Renamed');
    await shows(true);
  });

  it('lets go of nothing that is not its own: a press refused before it is sent', async () => {
    const { store, engine, write } = await workbench('unavailable');
    // The manager's reorder ends unknown, and stays the manager's to settle.
    write.mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'offline'));
    await expect(engine.reorder('orders', ['orders-2'])).rejects.toThrow();
    expect(engine.pendingWrites().size).toBe(1);
    const calls = write.mock.calls.length;
    const reads = vi.spyOn(store, 'getPreferences');

    fireEvent.click(autoRunSwitch());
    await waitFor(() => expect(failure()?.textContent).toBe(UNSAVED));
    expect(write.mock.calls.length).toBe(calls);
    expect(engine.pendingWrites().size).toBe(1);
    // Read again, all the same: the press's own failure is settled.
    expect(reads).toHaveBeenCalled();
    await shows(false);
    expect(unhandled).toEqual([]);
  });

  it('empties the analysis live region when the failure line leaves the screen (#8106)', async () => {
    const { store, write } = await workbench('unavailable', true);
    await pressAndFail(write);
    await waitFor(() => expect(said()).toBe(UNSAVED));

    // A second press succeeds and turns auto-run off (starting no query):
    // both the visible line and the live region clear the old failure.
    fireEvent.click(autoRunSwitch());
    await shows(false);
    expect(failure()).toBeNull();
    await waitFor(() => expect(said()).toBe(''));

    // If a newer query announcement replaced the failure before the next press,
    // clearing the old failure leaves the query announcement intact.
    const nextFail = failNextWrite(store, 'unavailable');
    await pressAndFail(nextFail);
    await waitFor(() => expect(said()).toBe(UNSAVED));
    fireEvent.click(screen.getByRole('button', { name: 'Refresh' }));
    await waitFor(() => expect(said()).toMatch(/group/i));
    const announced = said();
    fireEvent.click(autoRunSwitch());
    await shows(true);
    expect(failure()).toBeNull();
    expect(said()).toBe(announced);
    expect(unhandled).toEqual([]);
  });

  it('keeps the newly saved setting when the list reload after a successful press fails (#8106)', async () => {
    const { store, write } = await workbench('unavailable', true);
    write.mockRestore();
    const realWrite = store.setPreferences.bind(store);
    const offline = () => new ViewStoreError('UNAVAILABLE', 'offline');
    const writes = vi
      .spyOn(store, 'setPreferences')
      .mockImplementationOnce(async (definitionId, next, context) => {
        const saved = await realWrite(definitionId, next, context);
        // The write landed; the list's preferences reload after it fails.
        vi.spyOn(store, 'getPreferences').mockRejectedValue(offline());
        return saved;
      });

    fireEvent.click(autoRunSwitch());
    await waitFor(() => expect(writes).toHaveBeenCalledTimes(1));
    for (let turn = 0; turn < 10; turn++) await nextTask();
    await shows(false);
    expect(failure()).toBeNull();
    expect(unhandled).toEqual([]);
  });
});

/** The new-analysis dialog, open on Orders. */
async function dialog(fault: Fault, start: Start = false) {
  const store = new MemoryViewStore();
  const engine = engineOver(store);
  if (start !== 'unsaid') await engine.setAutoRun('orders', start);
  function Harness() {
    const [open, setOpen] = useState(true);
    return (
      <NewAnalysisDialog
        engine={engine}
        open={open}
        onOpenChange={setOpen}
        onAdd={() => true}
      />
    );
  }
  render(<Harness />);
  await screen.findByRole('dialog');
  await shows(start !== false);
  const write = failNextWrite(store, fault);
  return { store, engine, write };
}

describe('the new-analysis dialog: a failed auto-run write (#7919)', () => {
  it('leaves no rejection unhandled and nothing pending', async () => {
    const { engine, write } = await dialog('unavailable');
    await press(write);
    expect(unhandled).toEqual([]);
    expect(engine.pendingWrites().size).toBe(0);
  });

  it.each(ROWS)(
    '$fault from $start: ends $ends, says so, leaves nothing unhandled or pending',
    async ({ fault, start, ends, says }) => {
      const { engine, write } = await dialog(fault, start);
      const line = await pressAndFail(write);

      expect(write).toHaveBeenCalledTimes(1);
      expect(line.textContent).toBe(says);
      await shows(ends);
      expect(unhandled).toEqual([]);
      expect(engine.pendingWrites().size).toBe(0);
    },
  );

  it('accepts the reorder over the refreshed revision after a write that landed', async () => {
    const { store, engine, write } = await dialog('landed');
    await pressAndFail(write);
    const landed = await store.getPreferences('orders');
    await expect(engine.reorder('orders', [])).resolves.toEqual(
      expect.objectContaining({ autoRun: true }),
    );
    expect(write).toHaveBeenLastCalledWith(
      'orders',
      expect.objectContaining({ revision: landed.revision }),
      expect.anything(),
    );
  });

  it("does not put one data's settled value on another's switch", async () => {
    const user = userEvent.setup({ pointerEventsCheck: 0 });
    const store = new MemoryViewStore();
    const engine = engineOver(store, [
      analysable(),
      analysable('returns', 'Returns'),
    ]);
    await engine.setAutoRun('orders', true);
    await engine.setAutoRun('returns', false);
    render(
      <NewAnalysisDialog
        engine={engine}
        open
        onOpenChange={() => undefined}
        onAdd={() => true}
      />,
    );
    const opened = await screen.findByRole('dialog');
    const choose = async (name: string) => {
      await user.click(within(opened).getByRole('combobox', { name: 'Data' }));
      await user.click(await screen.findByRole('option', { name }));
    };
    await choose('Orders');
    await shows(true);
    const held = deferred<never>();
    vi.spyOn(store, 'setPreferences').mockReturnValueOnce(held.promise);

    fireEvent.click(autoRunSwitch());
    await shows(false);
    await choose('Returns');
    await shows(false);
    // Orders' write fails, and its settle reads Orders' stored `true`.
    held.reject(new ViewStoreError('UNAVAILABLE', 'offline'));
    for (let turn = 0; turn < 10; turn++) await nextTask();
    await shows(false);
    expect(unhandled).toEqual([]);
  });
});

describe('/react entry exports PreferencesUnread (#8107)', () => {
  it('distinguishes failed write + failed read from failed write alone via PreferencesUnread and isPreferencesUnread', async () => {
    const saved: ViewInstance = {
      id: 'orders-analysis',
      definitionId: 'orders',
      title: 'By warehouse',
      scope: 'personal',
      revision: '1',
      config: analysisConfig(),
    };
    const store = new MemoryViewStore({ instances: [saved] });
    const engine = engineOver(store, [analysable()]);
    const { result } = renderHook(() =>
      useWorkbench(engine, 'orders', { viewKinds: ['analysis'] }),
    );
    await waitFor(() => expect(result.current.state).not.toBeNull());

    // Case 1: write fails, follow-up read succeeds -> rejects with the write error, not PreferencesUnread.
    const writeError = new ViewStoreError('UNAVAILABLE', 'write offline');
    vi.spyOn(store, 'setPreferences').mockRejectedValueOnce(writeError);
    let caught: unknown;
    try {
      await result.current.setAutoRun(true);
    } catch (error) {
      caught = error;
    }
    expect(caught).toBeDefined();
    expect(caught instanceof PreferencesUnread).toBe(false);
    expect(isPreferencesUnread(caught)).toBe(false);

    // Case 2: write fails AND follow-up read fails -> rejects with PreferencesUnread carrying both causes.
    const readError = new ViewStoreError('UNAVAILABLE', 'read offline');
    vi.spyOn(store, 'setPreferences').mockImplementationOnce(async () => {
      vi.spyOn(store, 'getPreferences').mockRejectedValue(readError);
      throw writeError;
    });
    let unread: unknown;
    try {
      await result.current.setAutoRun(true);
    } catch (error) {
      unread = error;
    }
    expect(unread instanceof PreferencesUnread).toBe(true);
    expect(isPreferencesUnread(unread)).toBe(true);
    if (isPreferencesUnread(unread)) {
      expect(unread.name).toBe('PreferencesUnread');
      expect(unread.written).toBeDefined();
      expect(unread.read).toBe(readError);
    }
  });
});
