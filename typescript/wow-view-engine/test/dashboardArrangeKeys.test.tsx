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
  renderHook,
  screen,
} from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardRuntime,
} from '../src/index.js';
import { useDashboard } from '../src/react/index.js';
import { DashboardGrid } from '../src/ui/index.js';
import {
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';
import { panel, pending } from './fixtures/dashboard.js';

afterEach(cleanup);

/** A board of two panels, being built. */
async function openBuilding() {
  const store = new MemoryViewStore({ instances: [pending] });
  const engine = new ViewEngine({
    resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
      testSource(),
    ),
    store,
    environment: testEnvironment().environment,
  });
  const board = await store.create(
    {
      definitionId: 'overview',
      title: 'Overview',
      scope: 'personal',
      config: dashboardConfig({
        panels: [
          panel(),
          panel({ id: 'other', layout: { x: 12, y: 0, w: 6, h: 4 } }),
        ],
      }),
    },
    { requestId: 'r' },
  );
  const runtime = (await engine.open(board.id)) as DashboardRuntime;
  const view = renderHook(() => useDashboard(runtime));
  await act(async () => {
    await Promise.resolve();
  });
  act(() => runtime.setBuilding(true));
  return { controller: () => view.result.current, runtime };
}

function LiveGrid({ runtime }: { runtime: DashboardRuntime }) {
  return <DashboardGrid dashboard={useDashboard(runtime)} editable />;
}

async function key(element: Element, init: KeyboardEventInit) {
  await act(async () => {
    fireEvent.keyDown(element, init);
    await Promise.resolve();
  });
}

describe("a panel's handle while it arranges the panel", () => {
  it('keeps the history keys from the board, so Escape takes back only its own steps (#9941)', async () => {
    const { controller, runtime } = await openBuilding();
    act(() => runtime.removePanel('other'));
    // The board's history reads Ctrl+Z as `useEditHistory` does: a press
    // a control below it has already answered is left alone.
    render(
      <div
        onKeyDown={event => {
          if (event.defaultPrevented) return;
          if (event.ctrlKey && event.key === 'z') runtime.undo();
        }}
      >
        <LiveGrid runtime={runtime} />
      </div>,
    );
    const handle = screen.getByLabelText('Move or resize “Pending orders”');

    // Enter or Space: a click with no pointer behind it.
    await act(async () => {
      fireEvent.click(handle, { detail: 0 });
      await Promise.resolve();
    });
    await key(handle, { key: 'ArrowRight' });
    await key(handle, { key: 'ArrowRight' });
    await key(handle, { key: 'z', ctrlKey: true });
    await key(handle, { key: 'Escape' });

    expect(controller().panels.map(each => each.id)).toEqual(['orders']);
    expect(controller().panels[0].layout).toEqual({ x: 0, y: 0, w: 6, h: 4 });
  });
});
