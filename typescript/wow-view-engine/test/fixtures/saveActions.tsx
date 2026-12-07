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
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import { expect } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type AnyViewRuntime,
  type ViewPermissions,
} from '../../src/index.js';
import { useSaveCommands, useViewRuntime } from '../../src/react/index.js';
import { ViewHeader } from '../../src/ui/workbench/ViewHeader.js';
import { ViewSurface } from '../../src/ui/kit/ViewSurface.js';
import {
  editApplied,
  ordersDefinition,
  recordConfig,
  testSource,
  resourcesOf,
} from '../fixtures.js';
import { mine } from './ui.js';
import { tracked } from './writes.js';

/** The engine, the header and the gestures the save-action suites share. */

export function permitting(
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

export function setup(permissions = permitting()) {
  const store = tracked(
    new MemoryViewStore({ instances: [mine], permissions }),
  );
  const engine = new ViewEngine({
    resources: resourcesOf([ordersDefinition()], () => testSource()),
    store,
  });
  return { engine, store };
}

export function Harness({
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
export async function open(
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
export const editIt = (runtime: AnyViewRuntime, pageSize = 25) =>
  act(() => editApplied(runtime, { pageSize }));
/**
 * An outcome reaches the screen one render before the command's own
 * `pending` clears — the runtime's write lands first, the progress after —
 * and every button that answers an outcome is disabled while it is set. A
 * click in that gap hits a disabled button and is swallowed, so a recovery
 * or a copy waits for the button it is aimed at.
 */
export async function clickWhenEnabled(name: string) {
  const button = screen.getByRole('button', { name });
  await waitFor(() => expect(button.hasAttribute('disabled')).toBe(false));
  fireEvent.click(button);
  return button;
}

/** Someone else saved the view between opening it and saving it. */
export async function conflicted() {
  const opened = await open();
  await opened.store.save('orders-1', recordConfig({ pageSize: 30 }), '1', {
    requestId: 'other',
  });
  editIt(opened.runtime);
  fireEvent.click(screen.getByRole('button', { name: 'Save' }));
  await screen.findByText('Someone else saved this view first');
  return opened;
}
