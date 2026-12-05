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
  screen,
  waitFor,
} from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  type ViewInstance,
} from '../src/index.js';
import { DataWorkbench } from '../src/ui/index.js';
import { NewAnalysisDialog } from '../src/ui/dashboard/NewAnalysisDialog.js';
import {
  analysisConfig,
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
 * - `conflict`: another tab moved first (`CONFLICT`);
 * - `unavailable`: it could not be reached, and nothing was written;
 * - `landed`: it was written, but the answer was lost (`UNAVAILABLE`): an
 *   unknown outcome over a write that did land;
 * - `unread`: it could not be reached, and from then on neither can its
 *   preferences be read.
 */
type Fault = 'conflict' | 'unavailable' | 'landed' | 'unread';

/** The store's next preferences write fails as `fault` says; later ones go through. */
function failNextWrite(store: MemoryViewStore, fault: Fault) {
  const write = store.setPreferences.bind(store);
  return vi
    .spyOn(store, 'setPreferences')
    .mockImplementationOnce(async (definitionId, next, context) => {
      if (fault === 'landed') {
        await write(definitionId, next, context);
        throw new ViewStoreError('UNAVAILABLE', 'the answer was lost');
      }
      if (fault === 'conflict')
        throw new ViewStoreError('CONFLICT', 'another tab moved first');
      if (fault === 'unread')
        vi.spyOn(store, 'getPreferences').mockRejectedValue(
          new ViewStoreError('UNAVAILABLE', 'offline'),
        );
      throw new ViewStoreError('UNAVAILABLE', 'offline');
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

function analysable() {
  return ordersDefinition({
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

function engineOver(store: MemoryViewStore) {
  const source = testSource();
  return new ViewEngine({
    resources: resourcesOf([analysable()], () => source),
    store,
  });
}

/** The workbench on a saved analysis, its tray open; auto-run stored on. */
async function workbench(fault: Fault) {
  const store = new MemoryViewStore({ instances: [analysisView] });
  const engine = engineOver(store);
  await engine.setAutoRun('orders', true);
  const view = render(
    <DataWorkbench
      engine={engine}
      definitionId="orders"
      instanceId={analysisView.id}
      viewKinds={['analysis']}
    />,
  );
  await openTray();
  const write = failNextWrite(store, fault);
  return { store, engine, write, view };
}

const autoRunSwitch = (scope: HTMLElement = document.body) =>
  scope.querySelector<HTMLElement>('[data-slot="auto-run"] [role="checkbox"]')!;
const failure = () =>
  document.querySelector<HTMLElement>('[data-slot="auto-run-failed"]');

/**
 * Presses the switch, waits for its write to be sent, and long enough after
 * for a rejection nobody handles to reach the process.
 */
async function press(write: { mock: { calls: unknown[] } }): Promise<void> {
  const toggle = await waitFor(() => {
    expect(autoRunSwitch()?.getAttribute('aria-checked')).toBe('true');
    return autoRunSwitch();
  });
  const before = write.mock.calls.length;
  fireEvent.click(toggle);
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

const ROWS: { fault: Fault; ends: 'true' | 'false'; says: string }[] = [
  // The store holds what it held: on.
  { fault: 'conflict', ends: 'true', says: UNSAVED },
  { fault: 'unavailable', ends: 'true', says: UNSAVED },
  // The write landed: the store holds off, and the switch says so.
  { fault: 'landed', ends: 'false', says: UNSAVED },
  // Nothing could be read: the switch stays as it was before the press.
  { fault: 'unread', ends: 'true', says: UNREAD },
];

describe('the workbench: a failed auto-run write (#7919)', () => {
  it('leaves no rejection unhandled and nothing pending', async () => {
    const { engine, write } = await workbench('unavailable');
    await press(write);
    expect(unhandled).toEqual([]);
    expect(engine.pendingWrites().size).toBe(0);
  });

  it.each(ROWS)(
    '$fault: ends $ends, says so, leaves nothing unhandled or pending',
    async ({ fault, ends, says }) => {
      const { engine, write } = await workbench(fault);
      const line = await pressAndFail(write);

      expect(write).toHaveBeenCalledTimes(1);
      expect(line.textContent).toBe(says);
      expect(line.getAttribute('role')).toBe('alert');
      await waitFor(() =>
        expect(autoRunSwitch().getAttribute('aria-checked')).toBe(ends),
      );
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
      expect.objectContaining({ order: ['orders-2'], autoRun: true }),
    );
    await expect(engine.setDefault('orders', 'orders-2')).resolves.toEqual(
      expect.objectContaining({ defaultInstanceId: 'orders-2' }),
    );
    expect(await store.getPreferences('orders')).toEqual(
      expect.objectContaining({
        order: ['orders-2'],
        defaultInstanceId: 'orders-2',
        autoRun: true,
      }),
    );
  });

  it('accepts the reorder over the refreshed revision after a write that landed, with no conflict', async () => {
    const { store, engine, write } = await workbench('landed');
    await pressAndFail(write);
    const landed = await store.getPreferences('orders');
    expect(landed.autoRun).toBe(false);

    // Over the revision the landed write left, not the one before it: no
    // conflict for the reader to resolve, and the landed value kept.
    await expect(engine.reorder('orders', ['orders-2'])).resolves.toEqual(
      expect.objectContaining({ order: ['orders-2'], autoRun: false }),
    );
    expect(write).toHaveBeenLastCalledWith(
      'orders',
      expect.objectContaining({ revision: landed.revision }),
      expect.anything(),
    );
    await expect(engine.setDefault('orders', 'orders-2')).resolves.toEqual(
      expect.objectContaining({ defaultInstanceId: 'orders-2' }),
    );
    expect(engine.pendingWrites().size).toBe(0);
  });

  it('says the failure once, and takes it away at the next press', async () => {
    const { engine, view, write } = await workbench('unavailable');
    const line = await pressAndFail(write);

    // A render that changes nothing keeps the one line it had: an alert is
    // read as it appears, not on every render.
    view.rerender(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId={analysisView.id}
        viewKinds={['analysis']}
      />,
    );
    expect(failure()).toBe(line);
    expect(screen.getAllByText(UNSAVED)).toHaveLength(1);

    // The next press goes through: the line goes, the switch is off.
    fireEvent.click(autoRunSwitch());
    expect(failure()).toBeNull();
    await waitFor(() =>
      expect(autoRunSwitch().getAttribute('aria-checked')).toBe('false'),
    );
    expect(write).toHaveBeenCalledTimes(2);
    expect(failure()).toBeNull();
    expect(unhandled).toEqual([]);
  });
});

/** The new-analysis dialog, open; auto-run stored on. */
async function dialog(fault: Fault) {
  const store = new MemoryViewStore();
  const engine = engineOver(store);
  await engine.setAutoRun('orders', true);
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
  const opened = await screen.findByRole('dialog');
  await waitFor(() => expect(autoRunSwitch(opened)).not.toBeNull());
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
    '$fault: ends $ends, says so, leaves nothing unhandled or pending',
    async ({ fault, ends, says }) => {
      const { engine, store, write } = await dialog(fault);
      const line = await pressAndFail(write);

      expect(write).toHaveBeenCalledTimes(1);
      expect(line.textContent).toBe(says);
      await waitFor(() =>
        expect(autoRunSwitch().getAttribute('aria-checked')).toBe(ends),
      );
      expect(unhandled).toEqual([]);
      expect(engine.pendingWrites().size).toBe(0);
      // What it shows is what the store holds, where the store could be read.
      if (fault !== 'unread')
        expect(String((await store.getPreferences('orders')).autoRun)).toBe(
          ends,
        );
    },
  );
});
