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

import { fireEvent, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  type ViewInstance,
} from '../../src/index.js';
import { DataWorkbench } from '../../src/ui/index.js';
import { ledgerOf } from '../../src/runtime/ledgerFeed.js';
import {
  dashboardConfig,
  mine,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testSource,
} from '../fixtures.js';
import { panel, pending } from './dashboard.js';

/**
 * The engine, the dialog and the presses the 放进仪表盘 held-add suites
 * share (#8104).
 */

const board = (id: string, title: string): ViewInstance => ({
  id,
  definitionId: 'overview',
  title,
  scope: 'personal',
  revision: '1',
  config: dashboardConfig({
    panels: [panel({ id: 'p0', layout: { x: 0, y: 0, w: 6, h: 4 } })],
  }),
});

type Answer = 'ok' | 'lost' | 'conflict' | 'forbidden' | 'hold' | 'hold-lost';

export function engineWith() {
  const store = new MemoryViewStore({
    instances: [
      mine,
      pending,
      board('board-1', 'Daily'),
      board('board-2', 'Weekly'),
    ],
  });
  const engine = new ViewEngine({
    resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
      testSource(),
    ),
    store,
  });
  const save = store.save.bind(store);
  const answers: Answer[] = [];
  let release: () => void = () => {};
  vi.spyOn(store, 'save').mockImplementation(async (...args) => {
    const answer = answers.shift() ?? 'ok';
    if (answer === 'conflict') throw new ViewStoreError('CONFLICT', 'moved on');
    if (answer === 'forbidden')
      throw new ViewStoreError('FORBIDDEN', 'not yours');
    if (answer === 'hold' || answer === 'hold-lost')
      await new Promise<void>(resolve => {
        release = resolve;
      });
    const saved = await save(...args);
    if (answer === 'lost' || answer === 'hold-lost')
      throw new ViewStoreError('UNAVAILABLE', 'Answer lost after commit');
    return saved;
  });
  return {
    store,
    engine,
    answers,
    release: () => release(),
  };
}

export async function openDialog(engine: ViewEngine) {
  const user = userEvent.setup();
  render(
    <DataWorkbench
      engine={engine}
      definitionId="orders"
      instanceId="orders-1"
    />,
  );
  await screen.findAllByRole('row');
  const reopen = async () => {
    await user.click(screen.getByRole('button', { name: 'More view actions' }));
    await user.click(
      await screen.findByRole('menuitem', { name: 'Add to dashboard…' }),
    );
    const dialog = await screen.findByRole('dialog');
    await within(dialog).findByRole('button', { name: 'Daily' });
    return dialog;
  };
  return { user, dialog: await reopen(), reopen };
}

/**
 * A press that lands in the turn after the ledger next moves: once the write
 * that moved it is done, and before React draws what it moved to — this
 * listener is subscribed before anything is rendered, so its turn is queued
 * ahead of React's. What it presses is found then, as drawn before the move.
 */
export function pressAsTheLedgerMoves(engine: ViewEngine) {
  let armed: (() => HTMLElement) | null = null;
  ledgerOf(engine)!.subscribe(() => {
    const target = armed;
    armed = null;
    if (target) queueMicrotask(() => fireEvent.click(target()));
  });
  return (target: () => HTMLElement) => {
    armed = target;
  };
}

export const row = (dialog: HTMLElement, id: string) =>
  dialog.querySelector<HTMLElement>(`[data-board="${id}"]`)!;
// By the board's title alone: a spinner joins the name while its add is out.
export const button = (dialog: HTMLElement, name: string) =>
  within(dialog).getByRole('button', {
    name: new RegExp(`${name}$`),
  }) as HTMLButtonElement;
