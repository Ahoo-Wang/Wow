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
 * What is on its way when the caller changes or the engine is disposed
 * (RT-02): a view opening, a file being read, a record read whole. Each is
 * called off, hands over nothing it read, and leaves the engine able to do
 * the same again for whoever asks next.
 */
import type { DescriptorResult } from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi, type Mock } from 'vitest';
import {
  emptyDashboardConfig,
  isExportCancelledError,
  MemoryViewStore,
  ViewEngine,
  type RecordViewRuntime,
  type ViewInstance,
  type ViewStore,
} from '../src/index.js';
import {
  callerChangedAbort,
  Lifetime,
  waitedBy,
} from '../src/runtime/lifetime.js';
import { onCallerForgotten } from '../src/runtime/viewChanges.js';
import {
  deferred,
  mine,
  namedOrdersDefinition,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';
import { ordersDescriptor, read } from './fixtures/descriptor.js';

describe('Lifetime', () => {
  it('ends the span held with its reason, and has the next one ready', () => {
    const caller = new Lifetime();
    const first = caller.signal;
    expect(caller.signal).toBe(first);
    let during: AbortSignal | undefined;
    first.addEventListener('abort', () => (during = caller.signal));
    const why = callerChangedAbort();
    caller.renew(why);
    expect(first.reason).toBe(why);
    expect(caller.signal.aborted).toBe(false);
    // Whoever hears of the end already asks under the next span.
    expect(during).toBe(caller.signal);
    expect(during).not.toBe(first);
  });
});

describe('waitedBy', () => {
  it('is the promise itself where nobody may leave it', () => {
    const promise = Promise.resolve(1);
    expect(waitedBy(promise)).toBe(promise);
  });

  it('answers as the promise does, and listens no longer', async () => {
    const { signal } = new AbortController();
    const remove = vi.spyOn(signal, 'removeEventListener');
    await expect(waitedBy(Promise.resolve(1), signal)).resolves.toBe(1);
    await expect(
      waitedBy(Promise.reject(new Error('down')), signal),
    ).rejects.toThrow('down');
    await nextTask();
    expect(remove).toHaveBeenCalledTimes(2);
  });

  it('is left with the reason, and what comes after is nobody’s', async () => {
    const leaving = new AbortController();
    const late = deferred<number>();
    const waiting = waitedBy(late.promise, leaving.signal);
    leaving.abort(new Error('gone'));
    await expect(waiting).rejects.toThrow('gone');
    // Left before it began: the failure is not reported as unhandled either.
    const failing = Promise.reject(new Error('down'));
    await expect(waitedBy(failing, leaving.signal)).rejects.toThrow('gone');
    late.resolve(1);
    await nextTask();
  });
});

const BOARD: ViewInstance = {
  ...mine,
  id: 'overview-1',
  definitionId: 'overview',
  config: {
    ...emptyDashboardConfig(),
    panels: [
      {
        id: 'orders',
        kind: 'view',
        instanceId: mine.id,
        bindings: [],
        layout: { x: 0, y: 0, w: 6, h: 4 },
      },
    ],
  },
};

function engineOver(source = testSource()) {
  const store: ViewStore = new MemoryViewStore({ instances: [mine, BOARD] });
  const { environment } = testEnvironment();
  const onError = vi.fn();
  const engine = new ViewEngine({
    resources: resourcesOf(
      [namedOrdersDefinition(), overviewDefinition()],
      () => source,
    ),
    store,
    environment: { ...environment, onError },
  });
  return { engine, store, source, onError };
}

const ENDS = [
  ['the caller changes', (engine: ViewEngine) => engine.forgetCaller()],
  ['the engine is disposed', (engine: ViewEngine) => engine.dispose()],
] as const;

describe.each(ENDS)('a view opening when %s', (_, end) => {
  /** Holds back one answer the open waits for; answers what lets it go. */
  type Held = ReturnType<typeof engineOver>;
  const WAITS: [string, string, (held: Held) => () => void][] = [
    [
      'the view itself',
      mine.id,
      ({ store }) => {
        const late = deferred<ViewInstance>();
        vi.spyOn(store, 'get').mockReturnValueOnce(late.promise);
        return () => late.resolve(mine);
      },
    ],
    [
      'what its source admits',
      mine.id,
      ({ source }) => {
        const late = deferred<DescriptorResult>();
        source.describe = vi.fn().mockReturnValueOnce(late.promise);
        return () => late.resolve(read(ordersDescriptor()));
      },
    ],
    [
      'the tab it opens on',
      BOARD.id,
      ({ store }) => {
        const late =
          deferred<Awaited<ReturnType<ViewStore['getPreferences']>>>();
        vi.spyOn(store, 'getPreferences').mockReturnValueOnce(late.promise);
        return () =>
          late.resolve({ revision: '1', defaultInstanceId: null, order: [] });
      },
    ],
    [
      'the views its panels show',
      BOARD.id,
      ({ store }) => {
        const late = deferred<ViewInstance>();
        const get = store.get.bind(store);
        let first = true;
        vi.spyOn(store, 'get').mockImplementation((id, options) => {
          if (id !== mine.id || !first) return get(id, options);
          first = false;
          return late.promise;
        });
        return () => late.resolve(mine);
      },
    ],
  ];

  it.each(WAITS)(
    'is dropped while it waits for %s, and opens again',
    async (_what, id, hold) => {
      const held = engineOver();
      const go = hold(held);
      const opening = held.engine.open(id).catch((error: unknown) => error);
      await nextTask();
      const asked = vi.mocked(held.source.paged).mock.calls.length;
      end(held.engine);
      expect(await opening).toMatchObject({ name: 'AbortError' });
      expect(held.engine.openRuntimes()).toEqual([]);
      go();
      await nextTask();
      expect(held.engine.openRuntimes()).toEqual([]);
      expect(held.source.paged).toHaveBeenCalledTimes(asked);
      // Nothing is latched: the next to ask is answered.
      await held.engine.open(id);
      expect(held.engine.openRuntimes().length).toBeGreaterThan(0);
      held.engine.dispose();
    },
  );

  it.each([
    ['a signal of the opener’s own', new AbortController().signal],
    ['none', undefined],
  ])('calls the store off at once, given %s', async (_what, signal) => {
    const { engine, store, onError } = engineOver();
    const handed = calledOffWith(vi.spyOn(store, 'get'));
    const opening = engine
      .open(mine.id, { signal })
      .catch((error: unknown) => error);
    await nextTask();
    expect(handed()?.aborted).toBe(false);
    end(engine);
    expect(handed()?.aborted).toBe(true);
    expect(await opening).toMatchObject({ name: 'AbortError' });
    await nextTask();
    expect(onError).not.toHaveBeenCalled();
    engine.dispose();
  });
});

/**
 * Has the next call of `read` answer only by ending with the signal it is
 * handed, as a `fetch` does; answers that signal once it was called.
 */
function calledOffWith(
  read: Pick<Mock<(...args: never[]) => unknown>, 'mockImplementationOnce'>,
): () => AbortSignal | undefined {
  let handed: AbortSignal | undefined;
  read.mockImplementationOnce(((
    _asked: unknown,
    options?: { signal?: AbortSignal },
  ) => {
    handed = options?.signal;
    return new Promise((_, reject) =>
      handed?.addEventListener('abort', () => reject(handed?.reason as Error)),
    );
  }) as never);
  return () => handed;
}

type Page = { total: number; exact: boolean; list: Record<string, unknown>[] };

describe.each([
  ...ENDS,
  [
    'the view is closed',
    (_engine: ViewEngine, view: RecordViewRuntime) => view.dispose(),
  ] as const,
])('what a view reads beside its rows when %s', (_, end) => {
  async function opened() {
    const late = deferred<Page>();
    const over = engineOver();
    const view = (await over.engine.open(mine.id)) as RecordViewRuntime;
    await nextTask();
    vi.mocked(over.source.paged).mockReturnValueOnce(late.promise as never);
    return { ...over, view, late };
  }
  const ONE: Page = { total: 1, exact: true, list: [{ id: 'o-1' }] };

  it('gives no file', async () => {
    const { engine, view, late, onError } = await opened();
    const onProgress = vi.fn();
    const exporting = view
      .exportRows({ onProgress })
      .catch((error: unknown) => error);
    end(engine, view);
    late.resolve(ONE);
    expect(isExportCancelledError(await exporting)).toBe(true);
    expect(onProgress).not.toHaveBeenCalled();
    expect(onError).not.toHaveBeenCalled();
    engine.dispose();
  });

  it.each([
    ['a signal of the reader’s own', new AbortController().signal],
    ['none', undefined],
  ])(
    'leaves a file at once though the source ignores its signal, given %s',
    async (_what, signal) => {
      const { engine, view, late, onError } = await opened();
      const onProgress = vi.fn();
      const exporting = view
        .exportRows({ onProgress, signal })
        .catch((error: unknown) => error);
      await nextTask();
      end(engine, view);
      // The source has not answered, and may never.
      expect(isExportCancelledError(await exporting)).toBe(true);
      late.resolve(ONE);
      await nextTask();
      expect(onProgress).not.toHaveBeenCalled();
      expect(onError).not.toHaveBeenCalled();
      engine.dispose();
    },
  );

  it('reports no failure of a source that goes down after a file was left', async () => {
    const { engine, view, late, onError } = await opened();
    const exporting = view.exportRows().catch((error: unknown) => error);
    end(engine, view);
    expect(isExportCancelledError(await exporting)).toBe(true);
    late.reject(new Error('down'));
    await nextTask();
    expect(onError).not.toHaveBeenCalled();
    engine.dispose();
  });

  it('gives no record, says nothing of it, and reports no failure', async () => {
    const { engine, view, late, onError } = await opened();
    const onFreshness = vi.fn();
    const reading = view
      .fetchRecord('o-1', { onFreshness })
      .catch((error: unknown) => error);
    end(engine, view);
    expect(await reading).toMatchObject({ name: 'AbortError' });
    late.resolve(ONE);
    await nextTask();
    expect(onFreshness).not.toHaveBeenCalled();
    expect(onError).not.toHaveBeenCalled();
    engine.dispose();
  });

  it.each([
    ['a signal of the reader’s own', new AbortController().signal],
    ['none', undefined],
  ])('calls the source off at once, given %s', async (_what, signal) => {
    const { engine, source, onError } = engineOver();
    const view = (await engine.open(mine.id)) as RecordViewRuntime;
    await nextTask();
    const handed = calledOffWith(vi.mocked(source.paged));
    const reading = view
      .fetchRecord('o-1', { signal })
      .catch((error: unknown) => error);
    expect(handed()?.aborted).toBe(false);
    end(engine, view);
    expect(handed()?.aborted).toBe(true);
    expect(await reading).toMatchObject({ name: 'AbortError' });
    await nextTask();
    expect(onError).not.toHaveBeenCalled();
    engine.dispose();
  });
});

describe('what a view reads beside its rows after the caller changed', () => {
  it('is the next caller’s, read as before', async () => {
    const { engine, source } = engineOver();
    const view = (await engine.open(mine.id)) as RecordViewRuntime;
    await nextTask();
    engine.forgetCaller();
    vi.mocked(source.paged).mockImplementation((_query, options) => {
      options?.onFreshness?.('current');
      return Promise.resolve({
        total: 1,
        exact: true,
        list: [{ id: 'o-1' }],
      }) as never;
    });
    const onFreshness = vi.fn();
    expect(await view.fetchRecord('o-1', { onFreshness })).toMatchObject({
      id: 'o-1',
    });
    expect(onFreshness).toHaveBeenCalledExactlyOnceWith('current');
    expect(await view.exportRows()).toMatchObject({
      rows: [{ id: 'o-1' }],
      freshness: 'current',
    });
    engine.dispose();
  });

  it('is called off by the reader’s own signal without a word of freshness', async () => {
    const { engine, source } = engineOver();
    const view = (await engine.open(mine.id)) as RecordViewRuntime;
    await nextTask();
    const leaving = new AbortController();
    const late = deferred<Page>();
    vi.mocked(source.paged).mockReturnValueOnce(late.promise as never);
    const onFreshness = vi.fn();
    const reading = view.fetchRecord('o-1', {
      signal: leaving.signal,
      onFreshness,
    });
    leaving.abort();
    late.resolve({ total: 0, exact: true, list: [] });
    await reading;
    expect(onFreshness).not.toHaveBeenCalled();
    engine.dispose();
  });
});

describe('onCallerForgotten', () => {
  it('is told after a dispose as well, until it stops listening', () => {
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore(),
    });
    const told = vi.fn();
    const also = vi.fn();
    const stop = onCallerForgotten(engine, told);
    onCallerForgotten(engine, also);
    engine.forgetCaller();
    engine.dispose();
    // An app React StrictMode disposed and uses again forgets its caller too.
    engine.forgetCaller();
    expect(told).toHaveBeenCalledTimes(2);
    stop();
    engine.forgetCaller();
    expect(told).toHaveBeenCalledTimes(2);
    expect(also).toHaveBeenCalledTimes(3);
  });
});
