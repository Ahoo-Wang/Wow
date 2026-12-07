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
import { ViewHost } from '../src/ui/index.js';
import { recordConfig } from './fixtures.js';
import {
  Harness,
  clickWhenEnabled,
  conflicted,
  editIt,
  setup,
} from './fixtures/saveActions.js';

afterEach(cleanup);

/**
 * #8104: what the conflict's copy lets go of in the ledger — through the
 * commands' own engine, and nothing while no copy was made.
 */

describe('WriteOutcome', () => {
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
});
