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

import { describe, expect, it, vi } from 'vitest';
import {
  isViewCommandError,
  isViewWriteError,
  ViewStoreError,
  type ViewInstance,
  type ViewPreferences,
} from '../src/index.js';
import type { ManagedViewRuntime } from '../src/runtime/viewRuntimeTypes.js';
import type { ViewStore, WriteOptions } from '../src/store/ViewStore.js';
import {
  blockingCreateOf,
  ledgerOf,
  settledOutcomeOf,
} from '../src/runtime/ledgerFeed.js';
import {
  WriteLedger,
  type WriteLedgerHost,
} from '../src/runtime/writeLedger.js';
import type { ViewChange } from '../src/runtime/viewChanges.js';
import { dashboardConfig, recordConfig } from './fixtures.js';

const mine: ViewInstance = {
  id: 'orders-1',
  definitionId: 'orders',
  title: 'Mine',
  scope: 'personal',
  revision: '1',
  config: recordConfig(),
};

const preferences: ViewPreferences = {
  order: ['orders-1'],
  defaultInstanceId: null,
  revision: '1',
};

/**
 * The little of `ManagedViewRuntime` the ledger touches, with the same
 * "stopped means no-op" rule the real runtimes apply, so a test can dispose
 * an owner while its write is still out.
 */
interface FakeRuntime extends ManagedViewRuntime {
  dispose(): void;
}

function fakeRuntime(id = 'runtime-1'): FakeRuntime {
  const state: { write: { requestId: string } | null; saved: ViewInstance } = {
    write: null,
    saved: mine,
  };
  let stopped = false;
  const runtime = {
    id,
    getSnapshot: () => state,
    setWrite: vi.fn((write: { requestId: string } | null) => {
      if (!stopped) state.write = write;
    }),
    // As the real runtimes do: marking saved settles what the view shows.
    markSaved: vi.fn(() => {
      if (!stopped) state.write = null;
    }),
    moveBaseline: vi.fn(),
    adoptSaved: vi.fn(),
    dispose: () => {
      stopped = true;
    },
  };
  return runtime as unknown as FakeRuntime;
}

interface Harness {
  ledger: WriteLedger;
  store: {
    create: ReturnType<typeof vi.fn>;
    save: ReturnType<typeof vi.fn>;
    rename: ReturnType<typeof vi.fn>;
    get: ReturnType<typeof vi.fn>;
    getPreferences: ReturnType<typeof vi.fn>;
    setPreferences: ReturnType<typeof vi.fn>;
    delete: ReturnType<typeof vi.fn>;
  };
  noted: ViewInstance[];
  dropped: string[];
  notedPreferences: ViewPreferences[];
  reloaded: string[];
  changes: ViewChange[];
}

function harness(
  holders: ManagedViewRuntime[] = [],
  options: { referenceOf?: WriteLedgerHost['referenceOf'] } = {},
): Harness {
  const store = {
    create: vi.fn(async () => ({ ...mine, id: 'created-1', revision: '1' })),
    save: vi.fn(async () => ({ ...mine, revision: '2' })),
    rename: vi.fn(async () => ({ ...mine, title: 'Renamed', revision: '2' })),
    get: vi.fn(async () => ({ ...mine, revision: '9' })),
    getPreferences: vi.fn(async () => preferences),
    setPreferences: vi.fn(async () => preferences),
    delete: vi.fn(async () => undefined),
  };
  const noted: ViewInstance[] = [];
  const dropped: string[] = [];
  const notedPreferences: ViewPreferences[] = [];
  const reloaded: string[] = [];
  const changes: ViewChange[] = [];
  let sequence = 0;

  const host: WriteLedgerHost = {
    store: store as unknown as ViewStore,
    newRequestId: () => `request-${(sequence += 1)}`,
    noteInstance: instance => void noted.push(instance),
    dropInstance: id => void dropped.push(id),
    notePreferences: (_definitionId, next) => void notedPreferences.push(next),
    readPreferences: async definitionId => {
      reloaded.push(definitionId);
      return preferences;
    },
    holders: () => holders,
    noteChange: change => void changes.push(change),
    referenceOf: options.referenceOf ?? (() => Promise.resolve(undefined)),
  };

  return {
    ledger: new WriteLedger(host),
    store,
    noted,
    dropped,
    notedPreferences,
    reloaded,
    changes,
  };
}

function savePayload(revision = mine.revision) {
  return {
    action: 'save' as const,
    id: mine.id,
    revision,
    config: recordConfig(),
  };
}

/** The `requestId` each call to the store carried, in order. */
function requestIds(call: ReturnType<typeof vi.fn>): string[] {
  return call.mock.calls.map(
    args => (args[args.length - 1] as WriteOptions).requestId,
  );
}

async function expectWriteError(promise: Promise<unknown>) {
  const error = await promise.catch((thrown: unknown) => thrown);
  if (!isViewWriteError(error)) throw new Error('expected a ViewWriteError');
  return error;
}

async function expectCommandError(promise: Promise<unknown>) {
  const error = await promise.catch((thrown: unknown) => thrown);
  if (!isViewCommandError(error))
    throw new Error('expected a ViewCommandError');
  return error;
}

describe('WriteLedger replaying', () => {
  it('mints one request id per logical write', async () => {
    const { ledger, store } = harness();
    await ledger.dispatch(savePayload(), undefined);
    await ledger.dispatch(savePayload(), undefined);
    expect(requestIds(store.save)).toEqual(['request-1', 'request-2']);
  });

  it('retries the same payload under the original request id', async () => {
    const { ledger, store } = harness();
    const runtime = fakeRuntime();
    store.save.mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'down'));

    const failure = await expectWriteError(
      ledger.dispatch(savePayload(), runtime),
    );
    expect(failure.state.kind).toBe('unknown');
    expect(runtime.setWrite).toHaveBeenCalledWith(failure.state);

    await ledger.retryWrite(failure.handle);
    // The same intent, so the same key: this is what lets a server that saw
    // the first attempt deduplicate the second.
    expect(requestIds(store.save)).toEqual(['request-1', 'request-1']);
    expect(store.save.mock.calls[1][1]).toEqual(savePayload().config);
    expect(ledger.pendingWrites().size).toBe(0);
  });

  it('addresses a write through its owning runtime as well as its handle', async () => {
    const { ledger, store } = harness();
    const runtime = fakeRuntime();
    store.save.mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'down'));

    await expectWriteError(ledger.dispatch(savePayload(), runtime));
    await ledger.retryWrite(runtime);
    expect(requestIds(store.save)).toEqual(['request-1', 'request-1']);
  });

  it('refuses a recovery action when nothing is pending', async () => {
    const { ledger } = harness();
    const error = await expectCommandError(ledger.retryWrite({ id: 'nobody' }));
    expect(error.issue.code).toBe('view.write.not-pending');
  });
});

describe('WriteLedger unknown outcomes', () => {
  it('holds a new intent back while the last one may have landed', async () => {
    const { ledger, store } = harness();
    const runtime = fakeRuntime();
    store.save.mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'down'));

    await expectWriteError(ledger.dispatch(savePayload(), runtime));
    const error = await expectCommandError(
      ledger.dispatch(savePayload(), runtime),
    );
    expect(error.issue.code).toBe('view.write.unknown-pending');
    expect(store.save).toHaveBeenCalledTimes(1);
  });

  it('holds a write with no runtime back by the instance it names', async () => {
    const { ledger, store } = harness();
    store.save.mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'down'));

    await expectWriteError(ledger.dispatch(savePayload(), undefined));
    const error = await expectCommandError(
      ledger.dispatch(savePayload(), undefined),
    );
    expect(error.issue.code).toBe('view.write.unknown-pending');
  });

  it('lets a new intent through once the unknown one is abandoned', async () => {
    const { ledger, store } = harness();
    const runtime = fakeRuntime();
    store.save.mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'down'));

    const failure = await expectWriteError(
      ledger.dispatch(savePayload(), runtime),
    );
    ledger.abandonWrite(failure.handle);
    expect(ledger.pendingWrites().size).toBe(0);
    expect(runtime.setWrite).toHaveBeenLastCalledWith(null);

    await ledger.dispatch(savePayload(), runtime);
    expect(requestIds(store.save)).toEqual(['request-1', 'request-2']);
  });

  it.each([
    'INVALID',
    'FORBIDDEN',
    'NOT_FOUND',
    'UNSUPPORTED',
    'CONFLICT',
  ] as const)(
    'stays unknown when its retry is refused by what is not the store: %s (#10541, #10972)',
    async code => {
      const { ledger, store } = harness();
      const refused = new ViewStoreError(code, 'Blocked', {
        undecided: true,
        ...(code === 'CONFLICT'
          ? { instance: { ...mine, revision: '2' } }
          : {}),
      });
      store.create
        .mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'Timeout'))
        .mockRejectedValueOnce(refused);
      const intent = 'first-save';
      const create = { action: 'create', input: mine, intent } as const;
      const lost = await expectWriteError(ledger.dispatch(create, undefined));

      const again = await expectWriteError(ledger.retryWrite(lost.handle));

      // The first may have landed: neither a refusal nor a conflict, and the
      // reader is told why the retry did not settle it.
      expect(again.state).toMatchObject({
        kind: 'unknown',
        requestId: lost.handle.id,
        issue: { params: { reason: 'Blocked' } },
      });
      const held = await expectCommandError(ledger.dispatch(create, undefined));
      expect(held.issue.code).toBe('view.write.unknown-pending');
      await ledger.retryWrite(lost.handle);
      expect(store.create.mock.calls.map(call => call[1].requestId)).toEqual([
        'request-1',
        'request-1',
        'request-1',
      ]);
      expect(ledger.pendingWrites().size).toBe(0);
    },
  );

  it('is unknown over a refusal only after an attempt that may have landed, which one nothing took is not (#10749)', async () => {
    const { ledger, store } = harness();
    const lost = new ViewStoreError('UNAVAILABLE', 'Timeout');
    const busy = new ViewStoreError('UNAVAILABLE', 'Too many requests', {
      reachable: true,
      undecided: true,
    });
    const refused = new ViewStoreError('FORBIDDEN', 'No', { undecided: true });
    const settled = new ViewStoreError('INVALID', 'Bad title');
    const intent = 'first-save';
    const create = { action: 'create', input: mine, intent } as const;
    /** How a create and its retries end that meet `answers`, one after the other. */
    const kindsOver = async (...answers: ViewStoreError[]) => {
      store.create.mockRejectedValueOnce(answers[0]);
      const { handle, state } = await expectWriteError(
        ledger.dispatch(create, undefined),
      );
      const kinds = [state.kind];
      for (const answer of answers.slice(1)) {
        store.create.mockRejectedValueOnce(answer);
        const again = await expectWriteError(ledger.retryWrite(handle));
        kinds.push(again.state.kind);
      }
      ledger.abandonWrite(handle);
      return kinds;
    };
    expect(await kindsOver(busy, refused)).toEqual(['unknown', 'rejected']);
    expect(await kindsOver(lost, busy, refused)).toEqual([
      'unknown',
      'unknown',
      'unknown',
    ]);
    expect(await kindsOver(busy, lost, refused)).toEqual([
      'unknown',
      'unknown',
      'unknown',
    ]);
    // Once an answer settled the lost one, a refusal speaks for the write.
    expect(await kindsOver(lost, settled, refused)).toEqual([
      'unknown',
      'rejected',
      'rejected',
    ]);
    // So it does where the answer settled it and only a read after it was lost.
    const unread = new ViewStoreError('UNAVAILABLE', 'Timeout', {
      undecided: false,
    });
    expect(await kindsOver(lost, unread, refused)).toEqual([
      'unknown',
      'unknown',
      'rejected',
    ]);
  });

  it('is refused at once by what is not the store, as nothing came before it', async () => {
    const { ledger, store } = harness();
    const refused = new ViewStoreError('INVALID', 'No', { undecided: true });
    store.create.mockRejectedValue(refused);
    const intent = 'first-save';
    const create = { action: 'create', input: mine, intent } as const;
    const first = await expectWriteError(ledger.dispatch(create, undefined));
    expect(first.state.kind).toBe('rejected');
    const again = await expectWriteError(ledger.retryWrite(first.handle));
    expect(again.state.kind).toBe('rejected');
  });

  it('does not hold a rejection against a new intent', async () => {
    const { ledger, store } = harness();
    const runtime = fakeRuntime();
    store.save.mockRejectedValueOnce(new ViewStoreError('FORBIDDEN', 'no'));

    const failure = await expectWriteError(
      ledger.dispatch(savePayload(), runtime),
    );
    expect(failure.state).toMatchObject({ kind: 'rejected' });
    await ledger.dispatch(savePayload(), runtime);
    expect(store.save).toHaveBeenCalledTimes(2);
  });
});

describe('WriteLedger conflicts', () => {
  it('reloads the server state, replacing the draft of a save', async () => {
    const { ledger, store, noted } = harness();
    const runtime = fakeRuntime();
    const remote = { ...mine, revision: '9', title: 'Theirs' };
    store.save.mockRejectedValueOnce(
      new ViewStoreError('CONFLICT', 'moved', { instance: remote }),
    );

    const failure = await expectWriteError(
      ledger.dispatch(savePayload(), runtime),
    );
    expect(failure.state).toMatchObject({ kind: 'conflict', remote });

    const reloaded = await ledger.resolveConflict(failure.handle, 'reload');
    expect(reloaded).toEqual(remote);
    expect(runtime.adoptSaved).toHaveBeenCalledWith(remote);
    expect(runtime.moveBaseline).not.toHaveBeenCalled();
    expect(noted).toEqual([remote]);
    expect(ledger.pendingWrites().size).toBe(0);
    // Reloading takes what the server holds; it sends nothing of its own.
    expect(store.save).toHaveBeenCalledTimes(1);
  });

  it('overwrites by replaying the intent at the reported revision', async () => {
    const { ledger, store } = harness();
    const runtime = fakeRuntime();
    const remote = { ...mine, revision: '9', title: 'Theirs' };
    store.save.mockRejectedValueOnce(
      new ViewStoreError('CONFLICT', 'moved', { instance: remote }),
    );

    const failure = await expectWriteError(
      ledger.dispatch(savePayload(), runtime),
    );
    await ledger.resolveConflict(failure.handle, 'overwrite');

    expect(store.save.mock.calls[1][2]).toBe('9');
    // A new expectation is a new logical write, so it takes a new key.
    expect(requestIds(store.save)).toEqual(['request-1', 'request-2']);
    expect(ledger.pendingWrites().size).toBe(0);
  });

  it('asks the store for a remote state the conflict did not carry', async () => {
    const { ledger, store } = harness();
    store.save.mockRejectedValueOnce(new ViewStoreError('CONFLICT', 'moved'));

    const failure = await expectWriteError(
      ledger.dispatch(savePayload(), undefined),
    );
    expect(store.get).toHaveBeenCalledWith(mine.id);
    expect(failure.state).toMatchObject({
      kind: 'conflict',
      remote: { revision: '9' },
    });
  });

  /**
   * The two members are read by what was written, not by what happens to be
   * on the error. A store that filled in the wrong one is not believed: the
   * ledger reads nothing from it and goes to the store for the real state,
   * where the one member used to be taken at face value and a preference
   * conflict could reach the screen carrying an instance.
   */
  it('ignores a conflict state the write was not about', async () => {
    const { ledger, store } = harness();
    store.setPreferences.mockRejectedValueOnce(
      new ViewStoreError('CONFLICT', 'moved', { instance: mine }),
    );

    const failure = await expectWriteError(
      ledger.dispatch(
        { action: 'preferences', definitionId: 'orders', next: preferences },
        undefined,
      ),
    );

    expect(store.getPreferences).toHaveBeenCalledWith('orders');
    expect(failure.state).toMatchObject({
      kind: 'conflict',
      remote: preferences,
    });
  });

  it('reports a conflict it cannot read back as a rejection', async () => {
    const { ledger, store } = harness();
    store.save.mockRejectedValueOnce(new ViewStoreError('CONFLICT', 'moved'));
    store.get.mockRejectedValueOnce(new Error('offline'));

    const failure = await expectWriteError(
      ledger.dispatch(savePayload(), undefined),
    );
    expect(failure.state).toMatchObject({
      kind: 'rejected',
      issue: { code: 'view.write.conflict-unreadable' },
    });
  });

  it('reloads a preferences conflict through the host', async () => {
    const { ledger, store, reloaded } = harness();
    store.setPreferences.mockRejectedValueOnce(
      new ViewStoreError('CONFLICT', 'moved', {
        preferences: { ...preferences, revision: '9' },
      }),
    );

    const failure = await expectWriteError(
      ledger.dispatch(
        { action: 'preferences', definitionId: 'orders', next: preferences },
        undefined,
      ),
    );
    const result = await ledger.resolveConflict(failure.handle, 'reload');
    expect(result).toEqual(preferences);
    expect(reloaded).toEqual(['orders']);
  });

  it('refuses to resolve an outcome that is not a conflict', async () => {
    const { ledger, store } = harness();
    store.save.mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'down'));

    const failure = await expectWriteError(
      ledger.dispatch(savePayload(), undefined),
    );
    const error = await expectCommandError(
      ledger.resolveConflict(failure.handle, 'reload'),
    );
    expect(error.issue.code).toBe('view.write.not-a-conflict');
  });

  it('refreshes the summary on a delete conflict', async () => {
    const { ledger, store, noted } = harness();
    const remote = { ...mine, revision: '9', title: 'Theirs' };
    store.delete.mockRejectedValueOnce(
      new ViewStoreError('CONFLICT', 'moved', { instance: remote }),
    );

    await expectWriteError(
      ledger.dispatch(
        {
          action: 'delete',
          id: mine.id,
          definitionId: 'orders',
          revision: '1',
        },
        undefined,
      ),
    );
    expect(noted).toEqual([remote]);
  });
});

describe('WriteLedger effects', () => {
  it('advances the owner and every other holder of the instance', async () => {
    const other = fakeRuntime('runtime-2');
    const { ledger, noted } = harness([other]);
    const runtime = fakeRuntime();

    await ledger.dispatch(savePayload(), runtime);
    const saved = { ...mine, revision: '2' };
    expect(runtime.markSaved).toHaveBeenCalledWith(saved);
    expect(other.moveBaseline).toHaveBeenCalledWith(saved);
    expect(noted).toEqual([saved]);
  });

  // A board's save that added a panel (放进仪表盘) treats an open board as
  // a board; any other holder of the instance moves its baseline, as every
  // holder does after a save.
  it('advances a holder that is no board after a save that added a panel', async () => {
    const other = fakeRuntime('runtime-2');
    const { ledger } = harness([other]);

    await ledger.dispatch(
      { ...savePayload(), addedPanel: 'panel-2' },
      undefined,
    );

    expect(other.moveBaseline).toHaveBeenCalledWith({ ...mine, revision: '2' });
    expect(other.adoptSaved).not.toHaveBeenCalled();
  });

  it('drops a deleted instance and remembers confirmed preferences', async () => {
    const { ledger, dropped, notedPreferences, changes } = harness();
    await ledger.dispatch(
      { action: 'delete', id: mine.id, definitionId: 'orders', revision: '1' },
      undefined,
    );
    expect(dropped).toEqual([mine.id]);
    // Nothing else in a delete names the list it changed, which is why the
    // definition travels in the body.
    expect(changes).toEqual([
      { definitionId: 'orders', kind: 'delete', id: mine.id },
    ]);

    await ledger.dispatch(
      { action: 'preferences', definitionId: 'orders', next: preferences },
      undefined,
    );
    expect(notedPreferences).toEqual([preferences]);
  });

  it('binds a first save to its runtime and leaves a copy alone', async () => {
    const { ledger } = harness();
    const runtime = fakeRuntime();
    const store = {
      create: vi.fn(async () => mine),
    } as unknown as ViewStore;
    const bound = new WriteLedger({
      store,
      newRequestId: () => 'request-1',
      noteInstance: () => {},
      dropInstance: () => {},
      notePreferences: () => {},
      readPreferences: async () => preferences,
      holders: () => [],
      noteChange: () => {},
      referenceOf: () => Promise.resolve(undefined),
    });
    const input = {
      definitionId: 'orders',
      title: 'Mine',
      scope: 'personal' as const,
      config: recordConfig(),
    };

    await bound.dispatch(
      { action: 'create', input, intent: 'save-as' },
      runtime,
    );
    expect(runtime.markSaved).not.toHaveBeenCalled();

    await bound.dispatch(
      { action: 'create', input, intent: 'first-save' },
      runtime,
    );
    expect(runtime.markSaved).toHaveBeenCalledWith(mine);
    expect(ledger.pendingWrites().size).toBe(0);
  });
});

describe('WriteLedger writes the manager sends through an open view', () => {
  const rename = (revision = mine.revision) => ({
    action: 'rename' as const,
    id: mine.id,
    revision,
    title: 'Renamed',
  });

  async function conflicted(h: Harness, runtime: FakeRuntime) {
    const remote = { ...mine, revision: '9', title: 'Theirs' };
    h.store.save.mockRejectedValueOnce(
      new ViewStoreError('CONFLICT', 'moved', { instance: remote }),
    );
    return expectWriteError(h.ledger.dispatch(savePayload(), runtime));
  }

  it('moves the baseline of a rename and marks nothing saved', async () => {
    const runtime = fakeRuntime();
    const h = harness([runtime]);

    await h.ledger.dispatch(rename(), runtime);

    const renamed = { ...mine, title: 'Renamed', revision: '2' };
    // Marking saved would settle the view's own outcome and, on a board,
    // forget its undo history; a rename carries no config.
    expect(runtime.markSaved).not.toHaveBeenCalled();
    expect(runtime.moveBaseline).toHaveBeenCalledWith(renamed);
  });

  it("leaves the view's own conflict in place when a rename lands", async () => {
    const runtime = fakeRuntime();
    const h = harness([runtime]);
    const conflict = await conflicted(h, runtime);

    await h.ledger.dispatch(rename(), runtime);

    expect(runtime.getSnapshot().write).toBe(conflict.state);
    expect(h.ledger.pendingWrites().get(conflict.handle.id)).toBe(
      conflict.state,
    );
  });

  it("does not replace the view's own conflict with a failed rename", async () => {
    const runtime = fakeRuntime();
    const h = harness([runtime]);
    const conflict = await conflicted(h, runtime);
    h.store.rename.mockRejectedValueOnce(new ViewStoreError('INVALID', 'no'));

    const failed = await expectWriteError(h.ledger.dispatch(rename(), runtime));

    expect(runtime.getSnapshot().write).toBe(conflict.state);
    // The rename's outcome is still held, and its handle reaches it.
    expect(h.ledger.pendingWrites().get(failed.handle.id)).toBe(failed.state);
    h.ledger.abandonWrite(failed.handle);
    expect(runtime.getSnapshot().write).toBe(conflict.state);
  });

  it('shows a failed rename on a view with nothing of its own waiting', async () => {
    const runtime = fakeRuntime();
    const h = harness([runtime]);
    h.store.rename.mockRejectedValueOnce(new ViewStoreError('INVALID', 'no'));

    const failed = await expectWriteError(h.ledger.dispatch(rename(), runtime));

    expect(runtime.getSnapshot().write).toBe(failed.state);
  });
});

describe('WriteLedger abandoning a conflict', () => {
  it('remembers the instance the store holds, and leaves the view alone', async () => {
    const runtime = fakeRuntime();
    const { ledger, store, noted } = harness([runtime]);
    const remote = { ...mine, revision: '9', title: 'Theirs' };
    store.save.mockRejectedValueOnce(
      new ViewStoreError('CONFLICT', 'moved', { instance: remote }),
    );
    const failure = await expectWriteError(
      ledger.dispatch(savePayload(), runtime),
    );

    ledger.abandonWrite(failure.handle);

    expect(noted).toEqual([remote]);
    expect(runtime.moveBaseline).not.toHaveBeenCalled();
    expect(runtime.adoptSaved).not.toHaveBeenCalled();
  });

  it('remembers the preferences the store holds', async () => {
    const { ledger, store, notedPreferences } = harness();
    const remote = { ...preferences, revision: '9' };
    store.setPreferences.mockRejectedValueOnce(
      new ViewStoreError('CONFLICT', 'moved', { preferences: remote }),
    );
    const failure = await expectWriteError(
      ledger.dispatch(
        { action: 'preferences', definitionId: 'orders', next: preferences },
        undefined,
      ),
    );

    ledger.abandonWrite(failure.handle);

    expect(notedPreferences).toEqual([remote]);
  });

  it('remembers nothing for an outcome that was not a conflict', async () => {
    const { ledger, store, noted } = harness();
    store.save.mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'down'));
    const failure = await expectWriteError(
      ledger.dispatch(savePayload(), undefined),
    );

    ledger.abandonWrite(failure.handle);

    expect(noted).toEqual([]);
  });
});

describe('WriteLedger with a disposed owner', () => {
  it('keeps the outcome when the owner goes before the answer arrives', async () => {
    const { ledger, store } = harness();
    const runtime = fakeRuntime();
    store.save.mockImplementationOnce(async () => {
      // The user closed the view while the request was out.
      runtime.dispose();
      throw new ViewStoreError('UNAVAILABLE', 'down');
    });

    const failure = await expectWriteError(
      ledger.dispatch(savePayload(), runtime),
    );
    // The runtime refuses the outcome, but the ledger still holds it, so the
    // handle stays the way to retry or abandon what may have landed.
    expect(runtime.getSnapshot().write).toBeNull();
    expect(ledger.pendingWrites().get(failure.handle.id)).toBe(failure.state);

    await ledger.retryWrite(failure.handle);
    expect(requestIds(store.save)).toEqual(['request-1', 'request-1']);
    expect(runtime.markSaved).toHaveBeenCalled();
    expect(ledger.pendingWrites().size).toBe(0);
  });

  it('settles a write only while the owner still reports it', async () => {
    const { ledger, store } = harness();
    const runtime = fakeRuntime();
    store.save.mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'down'));

    const failure = await expectWriteError(
      ledger.dispatch(savePayload(), runtime),
    );
    // The runtime has moved on to a later write of its own; settling the one
    // behind it must not take that later outcome off the screen.
    runtime.setWrite({ requestId: 'request-9' } as never);
    ledger.abandonWrite(failure.handle);
    expect(runtime.getSnapshot().write).toEqual({ requestId: 'request-9' });
  });
});

describe('WriteLedger settled outcomes and blocking create lookup (#8179)', () => {
  it('records landed, abandoned and resolved outcomes and bounds history to 256 entries', async () => {
    const { ledger, store } = harness();
    const feed = ledgerOf(ledger)!;

    store.save.mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'down'));
    const landed = await expectWriteError(
      ledger.dispatch(savePayload(), undefined),
    );
    await ledger.retryWrite(landed.handle);
    expect(settledOutcomeOf(feed.snapshot(), landed.handle.id)).toBe('landed');
    expect(settledOutcomeOf(ledger.pendingWrites(), landed.handle.id)).toBe(
      'landed',
    );

    store.save.mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'down'));
    const abandoned = await expectWriteError(
      ledger.dispatch(savePayload(), undefined),
    );
    ledger.abandonWrite(abandoned.handle);
    expect(settledOutcomeOf(feed.snapshot(), abandoned.handle.id)).toBe(
      'abandoned',
    );

    store.save.mockRejectedValueOnce(
      new ViewStoreError('CONFLICT', 'moved', {
        instance: { ...mine, revision: '2' },
      }),
    );
    const resolved = await expectWriteError(
      ledger.dispatch(savePayload(), undefined),
    );
    await ledger.resolveConflict(resolved.handle, 'reload');
    expect(settledOutcomeOf(feed.snapshot(), resolved.handle.id)).toBe(
      'resolved',
    );

    // Fill beyond the 256-entry cap and confirm oldest entries are evicted.
    for (let i = 0; i < 260; i++) {
      store.save.mockRejectedValueOnce(
        new ViewStoreError('UNAVAILABLE', 'down'),
      );
      const next = await expectWriteError(
        ledger.dispatch(savePayload(), undefined),
      );
      ledger.abandonWrite(next.handle);
    }
    expect(settledOutcomeOf(feed.snapshot(), landed.handle.id)).toBeUndefined();
    expect(
      settledOutcomeOf(feed.snapshot(), abandoned.handle.id),
    ).toBeUndefined();
  });

  it('finds unowned unknown creates and ignores runtime-owned ones', async () => {
    const runtime = fakeRuntime();
    const { ledger, store } = harness([runtime]);
    const feed = ledgerOf(ledger)!;
    const input = {
      definitionId: 'orders',
      title: 'Shared',
      scope: 'shared' as const,
      config: recordConfig(),
    };

    store.create.mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'down'),
    );
    await expectWriteError(
      ledger.dispatch({ action: 'create', input, intent: 'save-as' }, runtime),
    );
    expect(
      blockingCreateOf(feed.snapshot(), 'orders', 'Shared'),
    ).toBeUndefined();
    expect(
      blockingCreateOf(ledger.pendingWrites(), 'orders', 'Shared'),
    ).toBeUndefined();

    store.create.mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'down'),
    );
    const unowned = await expectWriteError(
      ledger.dispatch(
        { action: 'create', input, intent: 'save-as' },
        undefined,
      ),
    );
    expect(blockingCreateOf(feed.snapshot(), 'orders', 'Shared')).toBe(
      unowned.state,
    );
    expect(blockingCreateOf(ledger.pendingWrites(), 'orders', 'Shared')).toBe(
      unowned.state,
    );
  });

  it('keeps the conflict pending when overwrite is refused before send (#9904)', async () => {
    const runtime = fakeRuntime();
    const { ledger, store } = harness([runtime]);

    // 1) Refused by a write in flight on the same target.
    store.save.mockRejectedValueOnce(
      new ViewStoreError('CONFLICT', 'moved', {
        instance: { ...mine, revision: '2' },
      }),
    );
    const conflict = await expectWriteError(
      ledger.dispatch(savePayload(), runtime),
    );
    let releaseRename!: (value: ViewInstance) => void;
    store.rename.mockImplementationOnce(
      () => new Promise(resolve => (releaseRename = resolve)),
    );
    const renamePromise = ledger.dispatch(
      { action: 'rename', id: mine.id, title: 'Next', revision: '2' },
      runtime,
    );
    await expect(
      ledger.resolveConflict(conflict.handle, 'overwrite'),
    ).rejects.toMatchObject({ issue: { code: 'view.write.in-flight' } });
    expect(ledger.pendingWrites().has(conflict.handle.id)).toBe(true);
    expect(runtime.getSnapshot().write?.requestId).toBe(conflict.handle.id);

    releaseRename({ ...mine, title: 'Next', revision: '3' });
    await renamePromise;

    // 2) Refused by an unknown pending write on the same target.
    store.rename.mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'down'),
    );
    const unknown = await expectWriteError(
      ledger.dispatch(
        { action: 'rename', id: mine.id, title: 'Later', revision: '3' },
        runtime,
      ),
    );
    await expect(
      ledger.resolveConflict(conflict.handle, 'overwrite'),
    ).rejects.toMatchObject({ issue: { code: 'view.write.unknown-pending' } });
    expect(ledger.pendingWrites().has(conflict.handle.id)).toBe(true);
    expect(runtime.getSnapshot().write?.requestId).toBe(conflict.handle.id);

    // Abandon the unknown write; now the still-pending conflict overwrites cleanly.
    ledger.abandonWrite(unknown.handle);
    await ledger.resolveConflict(conflict.handle, 'overwrite');
    expect(ledger.pendingWrites().has(conflict.handle.id)).toBe(false);
    expect(runtime.getSnapshot().write).toBeNull();
  });

  it('keeps the conflict pending when overwrite fails a system board panel rule or is abandoned mid-check (#9904)', async () => {
    const runtime = fakeRuntime();
    let allowPanel = false;
    const referenceOf = vi.fn(async () => ({
      scope: allowPanel ? ('system' as const) : ('personal' as const),
      title: 'Panel view',
    }));
    const { ledger, store } = harness([runtime], { referenceOf });
    const boardConfig = dashboardConfig({
      panels: [
        {
          id: 'p1',
          kind: 'view',
          instanceId: 'panel-view',
          bindings: [],
          layout: { x: 0, y: 0, w: 12, h: 4 },
        },
      ],
    });
    const systemSave = {
      action: 'save' as const,
      id: 'sys-board',
      config: boardConfig,
      revision: '1',
    };

    allowPanel = true;
    store.save.mockRejectedValueOnce(
      new ViewStoreError('CONFLICT', 'moved', {
        instance: {
          ...mine,
          id: 'sys-board',
          scope: 'system',
          revision: '2',
          config: boardConfig,
        },
      }),
    );
    const conflict = await expectWriteError(
      ledger.dispatch(systemSave, runtime, { scope: 'system' }),
    );

    // Panel became personal before overwrite: system board rule refuses before send.
    allowPanel = false;
    await expect(
      ledger.resolveConflict(conflict.handle, 'overwrite'),
    ).rejects.toMatchObject({
      issue: { code: 'dashboard.system.non-system-panels' },
    });
    expect(ledger.pendingWrites().has(conflict.handle.id)).toBe(true);
    expect(runtime.getSnapshot().write?.requestId).toBe(conflict.handle.id);

    // If the conflict is abandoned while the async panel check is awaiting, nothing is sent.
    allowPanel = true;
    const callsBefore = store.save.mock.calls.length;
    let resume!: () => void;
    referenceOf.mockImplementationOnce(
      () =>
        new Promise(resolve => {
          resume = () => resolve({ scope: 'system', title: 'Panel view' });
        }),
    );
    const pendingOverwrite = ledger.resolveConflict(
      conflict.handle,
      'overwrite',
    );
    await Promise.resolve();
    ledger.abandonWrite(conflict.handle);
    resume();
    await expect(pendingOverwrite).rejects.toMatchObject({
      issue: { code: 'view.write.not-pending' },
    });
    expect(store.save).toHaveBeenCalledTimes(callsBefore);
  });

  it('blocks a write on an open view while an unowned unknown write on the same instance is pending (RT-03)', async () => {
    const runtime = fakeRuntime('runtime-1');
    const { ledger, store } = harness([runtime]);

    store.rename.mockRejectedValueOnce(
      new ViewStoreError('UNAVAILABLE', 'down'),
    );
    await expectWriteError(
      ledger.dispatch(
        { action: 'rename', id: mine.id, title: 'Renamed', revision: '1' },
        undefined,
      ),
    );

    const refused = await expectCommandError(
      ledger.dispatch(savePayload(), runtime),
    );
    expect(refused.issue.code).toBe('view.write.unknown-pending');
    expect(store.save).not.toHaveBeenCalled();
  });

  it('does not rewind another holder whose baseline is already past the replayed write (RT-03)', async () => {
    const newer = fakeRuntime('runtime-2');
    newer.getSnapshot().saved = { ...mine, revision: '9' };
    const { ledger } = harness([newer]);

    await ledger.dispatch(savePayload(), fakeRuntime('runtime-1'));

    expect(newer.moveBaseline).not.toHaveBeenCalled();
  });
});
