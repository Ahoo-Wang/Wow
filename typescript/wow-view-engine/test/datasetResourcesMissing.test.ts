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
  QueryModels,
  type DescriptorResult,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi } from 'vitest';
import {
  type DatasetDirectoryList,
  DatasetResources,
  type DatasetWordingStore,
  type StoredDatasetWording,
  MemoryViewStore,
  ViewEngine,
} from '../src/index.js';
import { deferred, ordersDefinition, testSource } from './fixtures.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

const ID = 'analytics.order_wide';

function descriptor(column: string, version: string): QueryModelDescriptor {
  const base = ordersDescriptor();
  return {
    ...base,
    model: QueryModels.DATASET,
    version,
    record: { ...base.record, identity: 'order_id', rootOperators: [] },
    fields: [describedField('order_id'), describedField(column)],
    elements: [],
  };
}

function sourceOf(described: QueryModelDescriptor) {
  const result: DescriptorResult = {
    notModified: false,
    descriptor: described,
    version: described.version,
  };
  return testSource({ describe: vi.fn(() => Promise.resolve(result)) });
}

function engineOf() {
  return new ViewEngine({
    resources: [{ definition: ordersDefinition(), source: testSource() }],
    store: new MemoryViewStore(),
  });
}

const entry = (dataset: string, version?: string) => ({
  context: 'analytics',
  dataset,
  ...(version ? { version } : {}),
});

describe('DatasetResources missing entries & concurrency (#10476)', () => {
  it('names a new dataset and a served one that cannot be described, one catalog of two, and wordings, and clears once all read', async () => {
    const engine = engineOf();
    const servedEntryV1 = entry('order_wide', 'sha256:1');
    const servedEntryV2 = entry('order_wide', 'sha256:2');
    const brokenNewEntry = entry('broken_new', 'sha256:1');
    let failServed = false;
    let failNew = false;
    let failCatalog1 = false;
    let failWordings = false;
    let version = 'sha256:1';

    const servedErr = new Error('describe served 500');
    const newErr = new Error('describe new 500');
    const catErr = new Error('catalog 1 down');
    const wordingErr = new Error('wordings down');

    const datasets = new DatasetResources(engine, {
      catalogs: [
        {
          list: () =>
            Promise.resolve({
              datasets:
                version === 'sha256:1'
                  ? [servedEntryV1]
                  : [servedEntryV2, brokenNewEntry],
            }),
          source: e =>
            testSource({
              describe: vi.fn(() => {
                if (e.dataset === 'order_wide' && failServed)
                  return Promise.reject(servedErr);
                if (e.dataset === 'broken_new' && failNew)
                  return Promise.reject(newErr);
                return Promise.resolve({
                  notModified: false,
                  descriptor: descriptor('city', e.version ?? 'sha256:1'),
                  version: e.version ?? 'sha256:1',
                });
              }),
            }),
          wordings: {
            list: vi.fn(() =>
              failWordings
                ? Promise.reject(wordingErr)
                : Promise.resolve(new Map()),
            ),
            set: vi.fn(() => Promise.resolve('1')),
          },
        },
        {
          list: () =>
            failCatalog1
              ? Promise.reject(catErr)
              : Promise.resolve({ datasets: [] }),
          source: () => sourceOf(descriptor('city', 'sha256:1')),
        },
      ],
    });

    // First refresh succeeds and serves order_wide v1.
    const first = await datasets.refresh();
    expect(first.missing).toEqual([]);
    expect(first.datasets.map(d => d.id)).toEqual([ID]);

    // Second refresh: served dataset fails to re-describe, new dataset fails,
    // catalog 1 fails to list, wordings fail.
    version = 'sha256:2';
    failServed = true;
    failNew = true;
    failCatalog1 = true;
    failWordings = true;
    const second = await datasets.refresh();

    // Served dataset stays as v1, yet is named in missing.
    expect(second.datasets.map(d => [d.id, d.entry.version])).toEqual([
      [ID, 'sha256:1'],
    ]);
    expect(second.missing).toEqual(
      expect.arrayContaining([
        { kind: 'catalog', catalog: 1, reason: catErr },
        { kind: 'wordings', catalog: 0, reason: wordingErr },
        {
          kind: 'dataset',
          catalog: 0,
          id: ID,
          entry: servedEntryV2,
          reason: servedErr,
        },
        {
          kind: 'dataset',
          catalog: 0,
          id: 'analytics.broken_new',
          entry: brokenNewEntry,
          reason: newErr,
        },
      ]),
    );
    expect(second.missing).toHaveLength(4);

    // Recovery: next refresh reads all, missing is empty.
    failServed = false;
    failNew = false;
    failCatalog1 = false;
    failWordings = false;
    const third = await datasets.refresh();
    expect(third.missing).toEqual([]);
    expect(third.datasets.map(d => [d.id, d.entry.version])).toEqual([
      [ID, 'sha256:2'],
      ['analytics.broken_new', 'sha256:1'],
    ]);
  });

  it('restarts an overtaken refresh when the later one is aborted by its caller, unless its own signal aborted', async () => {
    const engine = engineOf();
    const firstList = deferred<DatasetDirectoryList>();
    const secondList = deferred<DatasetDirectoryList>();
    let calls = 0;
    const datasets = new DatasetResources(engine, {
      catalogs: {
        list: vi.fn((options?: { signal?: AbortSignal }) => {
          calls += 1;
          if (calls === 1) return firstList.promise;
          if (calls === 2) {
            if (options?.signal?.aborted)
              return Promise.reject(options.signal.reason);
            options?.signal?.addEventListener(
              'abort',
              () => secondList.reject(options.signal!.reason),
              { once: true },
            );
            return secondList.promise;
          }
          return Promise.resolve({
            datasets: [entry('order_wide', 'sha256:3')],
          });
        }),
        source: () => sourceOf(descriptor('region', 'sha256:3')),
      },
    });

    const first = datasets.refresh();
    await vi.waitFor(() => expect(calls).toBe(1));
    const laterController = new AbortController();
    const later = datasets.refresh({ signal: laterController.signal });
    await vi.waitFor(() => expect(calls).toBe(2));
    laterController.abort();
    await expect(later).rejects.toMatchObject({ name: 'AbortError' });

    firstList.resolve({ datasets: [entry('order_wide', 'sha256:1')] });
    const result = await first;
    expect(result.datasets.map(d => d.entry.version)).toEqual(['sha256:3']);
    expect(calls).toBe(3);

    // When the first caller's own signal also aborted, it rejects instead of restarting.
    const ownController = new AbortController();
    const thirdList = deferred<DatasetDirectoryList>();
    const fourthList = deferred<DatasetDirectoryList>();
    let calls2 = 0;
    const datasets2 = new DatasetResources(engineOf(), {
      catalogs: {
        list: vi.fn((options?: { signal?: AbortSignal }) => {
          calls2 += 1;
          if (calls2 === 1) return thirdList.promise;
          if (options?.signal?.aborted)
            return Promise.reject(options.signal.reason);
          options?.signal?.addEventListener(
            'abort',
            () => fourthList.reject(options.signal!.reason),
            { once: true },
          );
          return fourthList.promise;
        }),
        source: () => sourceOf(descriptor('region', 'sha256:3')),
      },
    });
    const own = datasets2.refresh({ signal: ownController.signal });
    await vi.waitFor(() => expect(calls2).toBe(1));
    const secondCtrl = new AbortController();
    const second = datasets2.refresh({ signal: secondCtrl.signal });
    await vi.waitFor(() => expect(calls2).toBe(2));
    secondCtrl.abort();
    await expect(second).rejects.toMatchObject({ name: 'AbortError' });
    ownController.abort();
    thirdList.resolve({ datasets: [entry('order_wide', 'sha256:1')] });
    await expect(own).rejects.toMatchObject({ name: 'AbortError' });
    expect(calls2).toBe(2);

    // When the later refresh fails with a real error (not an abort), it rethrows that error.
    const failFirst = deferred<DatasetDirectoryList>();
    const failSecond = deferred<DatasetDirectoryList>();
    let calls3 = 0;
    const datasets3 = new DatasetResources(engineOf(), {
      catalogs: {
        list: vi.fn(() => {
          calls3 += 1;
          return calls3 === 1 ? failFirst.promise : failSecond.promise;
        }),
        source: () => sourceOf(descriptor('region', 'sha256:3')),
      },
    });
    const r1 = datasets3.refresh();
    await vi.waitFor(() => expect(calls3).toBe(1));
    const r2 = datasets3.refresh();
    await vi.waitFor(() => expect(calls3).toBe(2));
    failSecond.reject(new Error('503 gateway'));
    await expect(r2).rejects.toThrow('503 gateway');
    failFirst.resolve({ datasets: [] });
    await expect(r1).rejects.toThrow('503 gateway');
    expect(calls3).toBe(2);

    // When forgetCaller() runs while awaiting an overtaken refresh that then fails,
    // it rejects with AbortError instead of restarting.
    const fc1 = deferred<DatasetDirectoryList>();
    const fc2 = deferred<DatasetDirectoryList>();
    let calls4 = 0;
    const datasets4 = new DatasetResources(engineOf(), {
      catalogs: {
        list: vi.fn((options?: { signal?: AbortSignal }) => {
          calls4 += 1;
          if (calls4 === 1) return fc1.promise;
          options?.signal?.addEventListener(
            'abort',
            () => fc2.reject(options.signal!.reason),
            { once: true },
          );
          return fc2.promise;
        }),
        source: () => sourceOf(descriptor('region', 'sha256:3')),
      },
    });
    const f1 = datasets4.refresh();
    await vi.waitFor(() => expect(calls4).toBe(1));
    const f2Ctrl = new AbortController();
    const f2 = datasets4.refresh({ signal: f2Ctrl.signal });
    await vi.waitFor(() => expect(calls4).toBe(2));
    fc1.resolve({ datasets: [] });
    await Promise.resolve();
    datasets4.forgetCaller();
    f2Ctrl.abort();
    await expect(f2).rejects.toMatchObject({ name: 'AbortError' });
    await expect(f1).rejects.toMatchObject({ name: 'AbortError' });
    expect(calls4).toBe(2);

    // When a third refresh starts before the overtaken one sees the second abort,
    // it follows the third refresh instead of starting a fourth.
    const t1 = deferred<DatasetDirectoryList>();
    const t2 = deferred<DatasetDirectoryList>();
    const t3 = deferred<DatasetDirectoryList>();
    let calls5 = 0;
    const datasets5 = new DatasetResources(engineOf(), {
      catalogs: {
        list: vi.fn((options?: { signal?: AbortSignal }) => {
          calls5 += 1;
          if (calls5 === 1) return t1.promise;
          if (calls5 === 2) {
            options?.signal?.addEventListener(
              'abort',
              () => t2.reject(options.signal!.reason),
              { once: true },
            );
            return t2.promise;
          }
          return t3.promise;
        }),
        source: () => sourceOf(descriptor('region', 'sha256:5')),
      },
    });
    const run1 = datasets5.refresh();
    await vi.waitFor(() => expect(calls5).toBe(1));
    const ctrl2 = new AbortController();
    const run2 = datasets5.refresh({ signal: ctrl2.signal });
    await vi.waitFor(() => expect(calls5).toBe(2));
    t1.resolve({ datasets: [] });
    await Promise.resolve();
    const run3 = datasets5.refresh();
    await vi.waitFor(() => expect(calls5).toBe(3));
    ctrl2.abort();
    await expect(run2).rejects.toMatchObject({ name: 'AbortError' });
    t3.resolve({ datasets: [entry('order_wide', 'sha256:5')] });
    const [res1, res3] = await Promise.all([run1, run3]);
    expect(res1).toEqual(res3);
    expect(calls5).toBe(3);
  });

  it('judges all catalogs’ wording lists against stored once all have settled, even across two catalogs or a failed read', async () => {
    // Case 1: two catalogs; catalog 0 settles before a save on catalog 0,
    // while catalog 1 is still pending.
    const engine = engineOf();
    let held0: StoredDatasetWording = {
      wording: { title: 'Orders' },
      revision: '1',
    };
    const cat1Pending = deferred<ReadonlyMap<string, StoredDatasetWording>>();
    let cat0Reads = 0;
    let cat1Reads = 0;
    const cat0Settled = deferred<void>();
    const store0: DatasetWordingStore = {
      list: vi.fn(async () => {
        cat0Reads += 1;
        const result = new Map([[ID, held0]]);
        if (cat0Reads === 2) queueMicrotask(() => cat0Settled.resolve());
        return result;
      }),
      set: vi.fn((_dataset, wording, revision) => {
        if (revision !== held0.revision)
          return Promise.reject(new Error(`CONFLICT ${held0.revision}`));
        held0 = { wording, revision: String(Number(revision) + 1) };
        return Promise.resolve(held0.revision);
      }),
    };
    const store1: DatasetWordingStore = {
      list: vi.fn(() => {
        cat1Reads += 1;
        if (cat1Reads === 1) return Promise.resolve(new Map());
        return cat1Pending.promise;
      }),
      set: vi.fn(() => Promise.resolve('1')),
    };
    const datasets = new DatasetResources(engine, {
      catalogs: [
        {
          list: () =>
            Promise.resolve({ datasets: [entry('order_wide', 'sha256:1')] }),
          source: () => sourceOf(descriptor('city', 'sha256:1')),
          wordings: store0,
        },
        {
          list: () => Promise.resolve({ datasets: [] }),
          source: () => sourceOf(descriptor('city', 'sha256:1')),
          wordings: store1,
        },
      ],
    });
    await datasets.refresh();

    const refreshing = datasets.refresh();
    await cat0Settled.promise;
    await engine
      .wordingOf(ID)!
      .save({ title: 'Sales Saved' }, { requestId: 's-two' });
    cat1Pending.resolve(new Map());
    await refreshing;

    expect(engine.wordingOf(ID)).toMatchObject({
      wording: { title: 'Sales Saved' },
      revision: '2',
    });

    // Case 2: single catalog whose wording read fails after an in-between save.
    const failingRead = deferred<ReadonlyMap<string, StoredDatasetWording>>();
    vi.mocked(store0.list).mockImplementationOnce(() => failingRead.promise);
    const refreshingFail = datasets.refresh();
    await engine
      .wordingOf(ID)!
      .save({ title: 'Sales After Fail' }, { requestId: 's-fail' });
    failingRead.reject(new Error('wording store down'));
    await refreshingFail;

    expect(engine.wordingOf(ID)).toMatchObject({
      wording: { title: 'Sales After Fail' },
      revision: '3',
    });
  });

  it('does not call onWordingError or onError when a refresh is aborted', async () => {
    // Abort while wordings are read.
    const wordingError = vi.fn();
    const wordingDeferred =
      deferred<ReadonlyMap<string, StoredDatasetWording>>();
    const datasetsW = new DatasetResources(engineOf(), {
      catalogs: {
        list: () =>
          Promise.resolve({ datasets: [entry('order_wide', 'sha256:1')] }),
        source: () => sourceOf(descriptor('city', 'sha256:1')),
        wordings: {
          list: vi.fn((options?: { signal?: AbortSignal }) => {
            options?.signal?.addEventListener(
              'abort',
              () => wordingDeferred.reject(options.signal!.reason),
              { once: true },
            );
            return wordingDeferred.promise;
          }),
          set: vi.fn(() => Promise.resolve('1')),
        },
      },
      onWordingError: wordingError,
    });
    const ctrlW = new AbortController();
    const runW = datasetsW.refresh({ signal: ctrlW.signal });
    ctrlW.abort();
    await expect(runW).rejects.toMatchObject({ name: 'AbortError' });
    expect(wordingError).not.toHaveBeenCalled();

    // Abort while a descriptor is read.
    const descError = vi.fn();
    const descDeferred = deferred<DescriptorResult>();
    let descStarted = false;
    const datasetsD = new DatasetResources(engineOf(), {
      catalogs: {
        list: () =>
          Promise.resolve({ datasets: [entry('order_wide', 'sha256:1')] }),
        source: () =>
          testSource({
            describe: vi.fn((_ifNoneMatch, options) => {
              descStarted = true;
              options?.signal?.addEventListener(
                'abort',
                () => descDeferred.reject(options.signal!.reason),
                { once: true },
              );
              return descDeferred.promise;
            }),
          }),
      },
      onError: descError,
    });
    const ctrlD = new AbortController();
    const runD = datasetsD.refresh({ signal: ctrlD.signal });
    await vi.waitFor(() => expect(descStarted).toBe(true));
    ctrlD.abort();
    await expect(runD).rejects.toMatchObject({ name: 'AbortError' });
    expect(descError).not.toHaveBeenCalled();
  });
});
