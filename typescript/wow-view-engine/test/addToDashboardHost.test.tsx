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
  cleanup,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it } from 'vitest';
import type { AnyViewRuntime, Issue, ViewEngine } from '../src/index.js';
import { useSaveCommands, useViewRuntime } from '../src/react/index.js';
import { ViewHeader, ViewHost, ViewSurface } from '../src/ui/index.js';
import {
  AddToDashboardDialog,
  addAnswered,
} from '../src/ui/workbench/AddToDashboardDialog.js';
import { engineWith, row } from './fixtures/addToDashboard.js';

afterEach(cleanup);

/**
 * #8104, 放进仪表盘 under a host's own header, what the header still says
 * of an add, and with no engine in reach.
 */

/** A host's own header under `ViewHost`, with no workbench around it. */
function HostHeader({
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

describe('放进仪表盘 under a host’s own header in ViewHost (#8104)', () => {
  it('draws the held add from the host’s engine', async () => {
    const { engine, answers } = engineWith();
    answers.push('lost');
    await engine.addToDashboard('board-1', 'orders-1').catch(() => null);
    const runtime = await engine.open('orders-1');
    const user = userEvent.setup();
    render(
      <ViewHost engine={engine}>
        <HostHeader engine={engine} runtime={runtime} />
      </ViewHost>,
    );

    await user.click(
      await screen.findByRole('button', { name: 'More view actions' }),
    );
    await user.click(
      await screen.findByRole('menuitem', { name: 'Add to dashboard…' }),
    );
    const dialog = await screen.findByRole('dialog');

    expect(
      await within(row(dialog, 'board-1')).findByRole('button', {
        name: 'Try again',
      }),
    ).toBeTruthy();
  });
});

/** {@link HostHeader}, whose `ViewHeader` is mounted afresh for each `mount`. */
function RemountedHeader({
  engine,
  runtime,
  mount,
}: {
  engine: ViewEngine;
  runtime: AnyViewRuntime;
  mount: number;
}) {
  const state = useViewRuntime(runtime);
  const commands = useSaveCommands(engine, runtime);
  return (
    <ViewSurface>
      <ViewHeader key={mount} state={state} kind="record" commands={commands} />
    </ViewSurface>
  );
}

describe('what the header still says of an add (#8104)', () => {
  const failure = (code: string): Issue => ({
    code,
    severity: 'error',
    path: [],
  });
  const unknownAdd = failure('view.addToDashboard.failed.unknown');

  it('stops saying an add left unknown once the ledger holds none of the view', async () => {
    const { engine, answers } = engineWith();
    // A refused add stays held beside it: only an `unknown` keeps the line.
    answers.push('forbidden', 'lost');
    await engine.addToDashboard('board-1', 'orders-1').catch(() => null);
    await engine.addToDashboard('board-1', 'orders-1').catch(() => null);
    expect(addAnswered(unknownAdd, engine.pendingWrites(), 'orders-1')).toBe(
      false,
    );

    const unknown = [...engine.pendingWrites().values()].find(
      state => state.kind === 'unknown',
    )!;
    engine.abandonWrite({ id: unknown.requestId });

    expect(engine.pendingWrites().size).toBe(1);
    expect(addAnswered(unknownAdd, engine.pendingWrites(), 'orders-1')).toBe(
      true,
    );
  });

  it('keeps every other failure, and an add’s with no ledger or view in reach', () => {
    const { engine } = engineWith();
    const rename = failure('view.rename.failed.rejected');
    expect(addAnswered(rename, engine.pendingWrites(), 'orders-1')).toBe(false);
    expect(addAnswered(null, engine.pendingWrites(), 'orders-1')).toBe(false);
    expect(addAnswered(unknownAdd, null, 'orders-1')).toBe(false);
    expect(addAnswered(unknownAdd, engine.pendingWrites(), null)).toBe(false);
  });
});

describe('the header’s add failure across a remount (#8104)', () => {
  it('does not say again an add that landed once the header is mounted afresh', async () => {
    const { engine, answers } = engineWith();
    const runtime = await engine.open('orders-1');
    const user = userEvent.setup();
    const host = (mount: number) => (
      <ViewHost engine={engine}>
        <RemountedHeader engine={engine} runtime={runtime} mount={mount} />
      </ViewHost>
    );
    const view = render(host(0));
    await user.click(
      await screen.findByRole('button', { name: 'More view actions' }),
    );
    await user.click(
      await screen.findByRole('menuitem', { name: 'Add to dashboard…' }),
    );
    const dialog = await screen.findByRole('dialog');
    answers.push('lost');
    await user.click(
      await within(dialog).findByRole('button', { name: 'Daily' }),
    );
    const failure = 'It could not be added to the dashboard.';
    await user.click(
      await within(row(dialog, 'board-1')).findByRole('button', {
        name: 'Try again',
      }),
    );
    await waitFor(() => expect(engine.pendingWrites().size).toBe(0));
    await waitFor(() =>
      expect(document.body.textContent).not.toContain(failure),
    );

    view.rerender(host(1));

    expect(
      await screen.findByRole('button', { name: 'More view actions' }),
    ).toBeTruthy();
    expect(document.body.textContent).not.toContain(failure);
  });
});

describe('放进仪表盘 with no engine in reach (#8104 not-place)', () => {
  it('draws what main drew: the failure line, and nothing from the ledger', async () => {
    const { engine, answers } = engineWith();
    answers.push('lost');
    await engine.addToDashboard('board-1', 'orders-1').catch(() => null);
    const user = userEvent.setup();
    const issue = {
      code: 'view.write.unavailable',
      params: {},
    } as const;
    render(
      <AddToDashboardDialog
        open
        onOpenChange={() => {}}
        title="Mine"
        onAdded={() => {}}
        commands={{
          dashboards: async () => ({
            items: [
              {
                id: 'board-1',
                title: 'Daily',
                definitionId: 'overview',
                definitionTitle: 'Overview',
              },
            ],
            failed: [],
          }),
          addToDashboard: async () => null,
          state: { error: issue } as never,
        }}
      />,
    );
    const dialog = await screen.findByRole('dialog');
    await user.click(
      await within(dialog).findByRole('button', { name: 'Daily' }),
    );

    expect((await within(dialog).findByRole('alert')).textContent).toBe(
      'The server could not be reached.',
    );
    expect(dialog.querySelector('[data-slot="write-outcome"]')).toBeNull();
    expect(engine.pendingWrites().size).toBe(1);
  });
});
