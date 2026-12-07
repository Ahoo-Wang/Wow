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
 * What the record detail shows under a record is that record's own (#8002):
 * nothing said for the record it left — a command's line, a failure the
 * host's drawing threw — stands under the record it steps to, and it is
 * there again when the reader steps back.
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
import userEvent from '@testing-library/user-event';
import type { ReactNode } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  actions,
  text,
  type RecordAction,
  type RecordActions,
  type RecordKey,
} from '../src/index.js';
import type {
  RecordDetailSection,
  RecordDetailSectionContext,
} from '../src/react/index.js';
import {
  DataWorkbench,
  EmbeddedView,
  MessagesProvider,
  zhCN,
  type RecordDetailOptions,
} from '../src/ui/index.js';
import { CopyButton } from '../src/ui/kit/CopyButton.js';
import { deferred } from './fixtures.js';
import { setup } from './fixtures/ui.js';

afterEach(cleanup);

const WORDS = {
  'orders.retry': 'Retry',
  'orders.sent': '{count} sent to the warehouse',
  'orders.sent-one': '{record} sent to the warehouse',
};

/** An action every record takes, worded as the ops console's retry is. */
function retry(
  run: RecordAction['run'] = vi.fn(() => Promise.resolve()),
): RecordAction {
  return {
    id: 'retry',
    label: text('orders.retry'),
    primary: true,
    done: text('orders.sent'),
    run,
  };
}

async function workbench(
  declared: RecordActions,
  {
    zh = false,
    words = WORDS,
  }: { zh?: boolean; words?: Record<string, string> } = {},
) {
  const harness = setup();
  render(
    <MessagesProvider
      messages={zh ? { ...zhCN, ...words } : words}
      {...(zh ? { locale: 'zh-CN' } : {})}
    >
      <DataWorkbench
        engine={harness.engine}
        definitionId="orders"
        instanceId="orders-1"
        record={{ actions: declared }}
      />
    </MessagesProvider>,
  );
  await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));
}

function rowOf(key: string) {
  return document.querySelector<HTMLElement>(`tr[data-row-key="${key}"]`)!;
}

/** The detail open on `key`. */
async function opened(key: string) {
  fireEvent.keyDown(rowOf(key), { key: 'Enter' });
  const panel = await screen.findByRole('dialog');
  await within(panel).findByRole('heading', { name: key });
  return panel;
}

/** Steps the open detail with J (next) or K (previous) to `key`. */
async function step(panel: HTMLElement, to: 'j' | 'k', key: string) {
  fireEvent.keyDown(panel, { key: to });
  await within(panel).findByRole('heading', { name: key });
}

/** The command line drawn in the detail, and what state it is in. */
function lineIn(panel: HTMLElement) {
  return panel.querySelector<HTMLElement>('[data-slot="bulk-status"]');
}

describe('the detail’s command line', () => {
  it('is the record’s it was pressed on: gone under the next record, there again on stepping back', async () => {
    await workbench(actions([retry()]));
    const panel = await opened('o-1');
    await userEvent.click(within(panel).getByRole('button', { name: 'Retry' }));
    await waitFor(() =>
      expect(lineIn(panel)?.textContent).toContain(
        'Retry · o-1 sent to the warehouse',
      ),
    );

    // Said once, on the surface's voice: the detail's line is no live
    // region of its own, so a step back to it does not say it again.
    expect(lineIn(panel)?.getAttribute('role')).toBeNull();

    await step(panel, 'j', 'o-2');
    expect(lineIn(panel)).toBeNull();
    // The surface's own line, under the rows, keeps the whole outcome.
    const surface = document.querySelectorAll('[data-slot="bulk-status"]');
    expect(surface).toHaveLength(1);
    expect(surface[0]!.getAttribute('role')).toBe('status');

    await step(panel, 'k', 'o-1');
    expect(lineIn(panel)?.textContent).toContain(
      'Retry · o-1 sent to the warehouse',
    );
  });

  it('is not said under the next record where the wording has no one form to name the record by', async () => {
    // Without a `-one` form, the line reads 「1 …」, which under another
    // record would say that record was sent.
    await workbench(actions([retry()]), {
      zh: true,
      words: {
        'orders.retry': '重试',
        'orders.sent': '{count} 项已发往仓库',
      },
    });
    const panel = await opened('o-1');
    await userEvent.click(within(panel).getByRole('button', { name: '重试' }));
    await waitFor(() =>
      expect(lineIn(panel)?.textContent).toContain('1 项已发往仓库'),
    );

    await step(panel, 'j', 'o-2');

    expect(lineIn(panel)).toBeNull();
  });

  it('names the record in zh-CN when a one-record form is given, including in the spoken outcome (#8106)', async () => {
    const sent = deferred<void>();
    await workbench(actions([retry(() => sent.promise)]), {
      zh: true,
      words: {
        'orders.retry': '重试',
        'orders.sent': '{count} 项已发往仓库',
        'orders.sent-one': '{record} 已发往仓库',
      },
    });
    const panel = await opened('o-1');
    await userEvent.click(within(panel).getByRole('button', { name: '重试' }));
    await waitFor(() =>
      expect(lineIn(panel)?.getAttribute('data-state')).toBe('running'),
    );

    // Step to record B while record A's command is still in flight; when A's
    // command settles, the spoken voice must name o-1 rather than 「1 项…」.
    await step(panel, 'j', 'o-2');
    await act(async () => {
      sent.resolve();
      await sent.promise;
    });
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="record-announcement"]')
          ?.textContent,
      ).toContain('重试 · o-1 已发往仓库'),
    );
    expect(lineIn(panel)).toBeNull();

    await step(panel, 'k', 'o-1');
    expect(lineIn(panel)?.textContent).toContain('重试 · o-1 已发往仓库');
  });

  it('is the whole command’s line under every record of its selection, and under no other', async () => {
    const run = vi.fn(() => Promise.resolve());
    await workbench(actions([retry(run)]));
    await userEvent.click(screen.getByLabelText('Select o-1'));
    // The selection's, not a row's.
    await userEvent.click(
      await waitFor(() => {
        const found = screen
          .getAllByRole('button', { name: /Retry/ })
          .find(button => !button.closest('tr'));
        if (!found) throw new Error('no selection bar');
        return found;
      }),
    );
    // A selection's command is asked first, in the engine's words.
    const asked = await screen.findByRole('dialog', {
      name: 'Run “Retry” on o-1?',
    });
    await userEvent.click(
      within(asked).getByRole('button', { name: /^Retry/ }),
    );
    await waitFor(() => expect(run).toHaveBeenCalledTimes(1));
    const surface = await waitFor(() => {
      const found = document.querySelector<HTMLElement>(
        '[data-slot="bulk-status"][data-state="settled"]',
      );
      if (!found) throw new Error('not settled');
      return found;
    });

    const panel = await opened('o-1');
    expect(lineIn(panel)?.textContent).toBe(surface.textContent);
    await step(panel, 'j', 'o-2');
    expect(lineIn(panel)).toBeNull();
  });

  it('says another command is running under a record it does not run on, and goes when it settles', async () => {
    const sent = deferred<void>();
    await workbench(actions([retry(() => sent.promise)]));
    const panel = await opened('o-1');
    await userEvent.click(within(panel).getByRole('button', { name: 'Retry' }));
    await waitFor(() =>
      expect(lineIn(panel)?.getAttribute('data-state')).toBe('running'),
    );

    await step(panel, 'j', 'o-2');
    const elsewhere = lineIn(panel);
    expect(elsewhere?.getAttribute('data-state')).toBe('elsewhere');
    expect(elsewhere?.textContent).toBe(
      'Another command is running, not on this record. The actions here wait until it is done.',
    );
    // Not o-1's line: no count, no stop, and no voice of its own.
    expect(within(elsewhere!).queryByRole('button')).toBeNull();
    expect(elsewhere?.getAttribute('role')).toBeNull();
    expect(
      within(panel)
        .getByRole('button', { name: 'Retry' })
        .getAttribute('aria-disabled'),
    ).toBe('true');

    await act(async () => {
      sent.resolve();
      await sent.promise;
    });
    await waitFor(() => expect(lineIn(panel)).toBeNull());

    await step(panel, 'k', 'o-1');
    expect(lineIn(panel)?.textContent).toContain(
      'Retry · o-1 sent to the warehouse',
    );
  });
});

describe('the keyboard across a step', () => {
  it('lands on the next record’s key when the step takes away the line it was on', async () => {
    await workbench(actions([retry()]));
    const panel = await opened('o-1');
    await userEvent.click(within(panel).getByRole('button', { name: 'Retry' }));
    const dismiss = await waitFor(() =>
      within(lineIn(panel)!).getByRole('button', { name: 'Dismiss' }),
    );
    dismiss.focus();

    fireEvent.keyDown(dismiss, { key: 'j' });

    const key = await within(panel).findByRole('heading', { name: 'o-2' });
    await waitFor(() => expect(document.activeElement).toBe(key));
    // And the next K still steps.
    fireEvent.keyDown(key, { key: 'k' });
    await within(panel).findByRole('heading', { name: 'o-1' });
  });

  it('leaves the detail underneath alone when J is pressed in a detail opened over it', async () => {
    const { engine } = setup();
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
        record={{
          detail: {
            sections: () => [
              {
                id: 'same-warehouse',
                title: 'Same warehouse',
                render: () => (
                  <EmbeddedView
                    engine={engine}
                    instanceId="orders-1"
                    interaction="interactive"
                    headingLevel={4}
                    detail
                  />
                ),
              },
            ],
          },
        }}
      />,
    );
    await waitFor(() => expect(rowOf('o-1')).toBeTruthy());
    const outer = await opened('o-1');
    const embedded = await within(outer).findByRole('region', {
      name: 'Same warehouse',
    });
    const inner = await waitFor(() => {
      const found = embedded.querySelector<HTMLElement>(
        'tr[data-row-key="o-2"]',
      );
      if (!found) throw new Error('no inner row');
      return found;
    });
    fireEvent.keyDown(inner, { key: 'Enter' });
    const layer = await waitFor(() => {
      const found = [
        ...document.querySelectorAll<HTMLElement>(
          '[data-slot="record-detail"]',
        ),
      ].find(one => one !== outer);
      if (!found) throw new Error('no second layer');
      return found;
    });

    fireEvent.keyDown(layer, { key: 'j' });

    // The outer one is inert behind the layer, and still on o-1.
    expect(
      within(outer).getByRole('heading', { name: 'o-1', hidden: true }),
    ).toBeTruthy();
    expect(
      within(outer).queryByRole('heading', { name: 'o-2', hidden: true }),
    ).toBeNull();
  });
});

describe('a failure the host’s drawing threw in the detail', () => {
  beforeEach(() => {
    vi.spyOn(console, 'error').mockImplementation(() => {});
  });

  function throwingFor(keys: readonly RecordKey[]) {
    return (key: RecordKey): ReactNode => {
      if (keys.includes(key)) throw new Error(`no history for ${key}`);
      return <p>History of {String(key)}</p>;
    };
  }

  function sectionsOf(draw: (key: RecordKey) => ReactNode) {
    return ({
      row,
    }: RecordDetailSectionContext): readonly RecordDetailSection[] => [
      { id: 'history', title: 'History', render: () => draw(row.key) },
    ];
  }

  async function host(detail: RecordDetailOptions) {
    const harness = setup();
    const onRenderFailure = vi.fn();
    const view = render(
      <DataWorkbench
        engine={harness.engine}
        definitionId="orders"
        instanceId="orders-1"
        onRenderFailure={onRenderFailure}
        record={{ detail }}
      />,
    );
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(3));
    return { onRenderFailure, view, harness };
  }

  const failedIn = (panel: HTMLElement) =>
    panel.querySelector('[data-slot="render-failed"]');

  it('is the section’s for the record it was drawn for: the next record’s is drawn', async () => {
    const { onRenderFailure } = await host({
      sections: sectionsOf(throwingFor(['o-1'])),
    });
    const panel = await opened('o-1');
    await waitFor(() => expect(failedIn(panel)).not.toBeNull());

    await step(panel, 'j', 'o-2');
    expect(within(panel).getByText('History of o-2')).toBeTruthy();
    expect(failedIn(panel)).toBeNull();

    await step(panel, 'k', 'o-1');
    expect(failedIn(panel)).not.toBeNull();
    expect(onRenderFailure).toHaveBeenCalledTimes(2);
  });

  it('is said again once a step, and not when the record is read again or the host draws again', async () => {
    const { onRenderFailure, view, harness } = await host({
      sections: sectionsOf(throwingFor(['o-1', 'o-2'])),
    });
    const panel = await opened('o-1');
    // The record read whole lands after the page's row: a new row object
    // with the same key.
    await waitFor(() =>
      expect(within(panel).queryByText('Reading the whole record…')).toBeNull(),
    );
    view.rerender(
      <DataWorkbench
        engine={harness.engine}
        definitionId="orders"
        instanceId="orders-1"
        onRenderFailure={onRenderFailure}
        record={{
          detail: { sections: sectionsOf(throwingFor(['o-1', 'o-2'])) },
        }}
      />,
    );
    expect(failedIn(panel)).not.toBeNull();
    expect(onRenderFailure).toHaveBeenCalledTimes(1);

    await step(panel, 'j', 'o-2');
    expect(failedIn(panel)).not.toBeNull();
    expect(onRenderFailure).toHaveBeenCalledTimes(2);
  });

  it('is the host’s reading’s for the record it was drawn for', async () => {
    const draw = throwingFor(['o-1']);
    const { onRenderFailure } = await host({
      render: ({ row }) => draw(row.key),
    });
    const panel = await opened('o-1');
    await waitFor(() => expect(failedIn(panel)).not.toBeNull());
    // The record read whole is the same record: not drawn again.
    await waitFor(() =>
      expect(within(panel).queryByText('Reading the whole record…')).toBeNull(),
    );
    expect(onRenderFailure).toHaveBeenCalledTimes(1);

    await step(panel, 'j', 'o-2');

    expect(within(panel).getByText('History of o-2')).toBeTruthy();
    expect(failedIn(panel)).toBeNull();
  });

  it('is the section’s for its record in an embed’s detail too', async () => {
    const { engine } = setup();
    render(
      <EmbeddedView
        engine={engine}
        instanceId="orders-1"
        interaction="interactive"
        detail={{ sections: sectionsOf(throwingFor(['o-1'])) }}
      />,
    );
    const row = await waitFor(() => {
      const found = document.querySelector<HTMLElement>(
        'tr[data-row-key="o-1"]',
      );
      if (!found) throw new Error('no row');
      return found;
    });
    fireEvent.keyDown(row, { key: 'Enter' });
    const panel = await screen.findByRole('dialog');
    await waitFor(() => expect(failedIn(panel)).not.toBeNull());

    await step(panel, 'j', 'o-2');

    expect(within(panel).getByText('History of o-2')).toBeTruthy();
    expect(failedIn(panel)).toBeNull();
  });
});

describe('a value’s copy button handed another value', () => {
  afterEach(() => {
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: undefined,
    });
  });

  // A detail field's button is the same across a step (the field keys it),
  // so its answer must be the value's it copied, not the button's.
  it('offers to copy the new value rather than saying it was copied', async () => {
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText: () => Promise.resolve() },
    });
    const { rerender } = render(<CopyButton value="SO-1001" />);
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: 'Copy SO-1001' }));
    });
    expect(screen.getByRole('button', { name: 'Copied' })).toBeTruthy();

    rerender(<CopyButton value="SO-1002" />);

    expect(screen.getByRole('button', { name: 'Copy SO-1002' })).toBeTruthy();
    expect(
      document.querySelector('[data-slot="cell-copy-announcement"]'),
    ).toBeNull();
  });
});
