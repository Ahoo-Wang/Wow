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
  type DatasetCatalog,
  type DatasetDirectoryList,
  type DatasetDuplicate,
  DatasetResources,
  type DatasetOverrides,
  type DatasetWordingStore,
  type StoredDatasetWording,
  MemoryViewStore,
  ViewEngine,
  defaultRecordConfig,
  defineDataset,
  type DataViewDefinition,
  type Issue,
} from '../src/index.js';
import {
  deferred,
  nextTask,
  ordersDefinition,
  testSource,
} from './fixtures.js';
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

function datasetOf(described: QueryModelDescriptor): DataViewDefinition {
  return defineDataset(described, { id: ID, source: ID, title: 'Orders' });
}

function sourceOf(described: QueryModelDescriptor) {
  const result: DescriptorResult = {
    notModified: false,
    descriptor: described,
    version: described.version,
  };
  return testSource({ describe: vi.fn(() => Promise.resolve(result)) });
}

function engineOf(issues: Issue[] = []) {
  return new ViewEngine({
    resources: [{ definition: ordersDefinition(), source: testSource() }],
    store: new MemoryViewStore(),
    onIssue: found => issues.push(found),
  });
}

function create(engine: ViewEngine) {
  const definition = engine.definitions.get(ID) as DataViewDefinition;
  return engine.create(ID, {
    title: 'New',
    audience: 'personal',
    config: defaultRecordConfig(definition),
  });
}

const names = (fields: readonly { name: string }[]) => fields.map(f => f.name);

describe('ViewEngine.register', () => {
  it('serves a dataset published after the engine was built', async () => {
    const engine = engineOf();
    expect(engine.definitions.has(ID)).toBe(false);
    const first = descriptor('city', 'sha256:1');
    const source = sourceOf(first);

    engine.register({ definition: datasetOf(first), source });

    expect(engine.definitions.has(ID)).toBe(true);
    expect(
      engine.definitionIssues(ID).filter(f => f.severity === 'error'),
    ).toEqual([]);
    const runtime = create(engine);
    expect(names(runtime.fields)).toEqual(['order_id', 'city']);
    await nextTask();
    expect(source.paged).toHaveBeenCalled();
  });

  it('replaces a dataset whole: new views run on the new definition, open ones keep theirs', async () => {
    const engine = engineOf();
    const first = descriptor('city', 'sha256:1');
    engine.register({ definition: datasetOf(first), source: sourceOf(first) });
    const before = create(engine);
    await nextTask();

    const second = descriptor('region', 'sha256:2');
    const replacing = sourceOf(second);
    engine.register({ definition: datasetOf(second), source: replacing });
    const after = create(engine);
    await nextTask();

    expect(names(before.fields)).toEqual(['order_id', 'city']);
    expect(names(after.fields)).toEqual(['order_id', 'region']);
    expect(replacing.paged).toHaveBeenCalled();
    expect(replacing.describe).toHaveBeenCalled();
  });

  it('describes a newly registered source after unregistering the previous one', async () => {
    const engine = engineOf();
    const first = descriptor('city', 'sha256:1');
    const firstSource = sourceOf(first);
    engine.register({ definition: datasetOf(first), source: firstSource });
    create(engine);
    await nextTask();
    expect(firstSource.describe).toHaveBeenCalledTimes(1);

    engine.unregister(ID);
    const second = descriptor('region', 'sha256:2');
    const secondSource = sourceOf(second);
    engine.register({ definition: datasetOf(second), source: secondSource });
    create(engine);
    await nextTask();

    expect(secondSource.describe).toHaveBeenCalledTimes(1);
    expect(firstSource.describe).toHaveBeenCalledTimes(1);
  });

  it('judges what it registers as it judges the resources it was built with', () => {
    const issues: Issue[] = [];
    const engine = engineOf(issues);
    engine.register({ definition: datasetOf(descriptor('city', 'sha256:1')) });
    expect(issues.map(found => found.code)).toContain(
      'definition.source.unregistered',
    );
    expect(() => create(engine)).toThrow();
  });

  it('removes a resource: open views keep running, opening another reports it unknown', () => {
    const issues: Issue[] = [];
    const engine = engineOf(issues);
    const described = descriptor('city', 'sha256:1');
    engine.register({
      definition: datasetOf(described),
      source: sourceOf(described),
    });
    const open = create(engine);

    expect(engine.unregister(ID)).toBe(true);
    expect(engine.unregister(ID)).toBe(false);
    expect(engine.definitions.has(ID)).toBe(false);
    expect(names(open.fields)).toEqual(['order_id', 'city']);
    expect(() => create(engine)).toThrow();
    // Its source went with it: registered again without one, the
    // definition's rows come from nowhere.
    engine.register({ definition: datasetOf(described) });
    expect(issues.map(found => found.code)).toContain(
      'definition.source.unregistered',
    );
    engine.unregister(ID);
    // A source another definition still reads is kept.
    expect(engine.unregister('orders')).toBe(true);
  });
});

describe('DatasetResources', () => {
  const entry = (dataset: string, version?: string, title?: string) => ({
    context: 'analytics',
    dataset,
    ...(version === undefined ? {} : { version }),
    ...(title === undefined ? {} : { title }),
  });

  function catalogOf(listed: { current: ReturnType<typeof entry>[] }) {
    const described = new Map<string, QueryModelDescriptor>();
    const sources = vi.fn((found: ReturnType<typeof entry>) => {
      const column = found.version === 'sha256:2' ? 'region' : 'city';
      const result = descriptor(column, found.version ?? '');
      described.set(found.dataset, result);
      return sourceOf(result);
    });
    return {
      catalog: {
        list: () => Promise.resolve({ datasets: listed.current }),
        source: sources,
      },
      sources,
    };
  }

  it('registers what the directory lists, again when its entry changes, and removes what it drops', async () => {
    const engine = engineOf();
    const listed = {
      current: [
        entry('order_wide', 'sha256:1', 'Orders'),
        // A directory that keeps no version of a dataset still serves it.
        entry('unversioned'),
      ],
    };
    const { catalog, sources } = catalogOf(listed);
    const datasets = new DatasetResources(engine, { catalogs: catalog });

    const { datasets: first } = await datasets.refresh();
    expect(first.map(found => found.id)).toEqual([ID, 'analytics.unversioned']);
    expect(engine.definitions.get(ID)?.title).toBe('Orders');
    expect(engine.definitions.get('analytics.unversioned')?.title).toBe(
      'unversioned',
    );

    // Unchanged, neither is described again: no version is a version too.
    await datasets.refresh();
    expect(sources).toHaveBeenCalledTimes(2);

    // New words over the same columns: a version tells of the columns alone.
    const reworded = {
      ...entry('order_wide', 'sha256:1', 'All orders'),
      tags: ['sales'],
    };
    listed.current = [reworded, entry('unversioned')];
    expect((await datasets.refresh()).datasets[0]?.entry).toEqual(reworded);
    expect(engine.definitions.get(ID)?.title).toBe('All orders');
    expect(sources).toHaveBeenCalledTimes(3);

    listed.current = [
      entry('order_wide', 'sha256:2', 'Orders'),
      entry('returns', 'sha256:1'),
    ];
    const { datasets: second } = await datasets.refresh();
    expect(second.map(found => found.id)).toEqual([ID, 'analytics.returns']);
    expect(
      names((engine.definitions.get(ID) as DataViewDefinition).fields),
    ).toEqual(['order_id', 'region']);
    expect(engine.definitions.get('analytics.returns')?.title).toBe('returns');

    listed.current = [];
    expect((await datasets.refresh()).datasets).toEqual([]);
    expect(datasets.resources).toEqual([]);
    expect(engine.definitions.has(ID)).toBe(false);
  });

  it('leaves out a dataset it cannot describe, or one a definition the host registered already names', async () => {
    const engine = engineOf();
    const own = descriptor('city', 'sha256:own');
    const definition = datasetOf(own);
    engine.register({ definition, source: sourceOf(own) });
    const errors: unknown[] = [];
    const datasets = new DatasetResources(engine, {
      catalogs: {
        list: () =>
          Promise.resolve({
            datasets: [
              entry('order_wide', 'sha256:1'),
              entry('returns', 'sha256:1'),
            ],
          }),
        // A source without `describe`: there is no descriptor to derive from.
        source: () => testSource(),
      },
      onError: (_, error) => errors.push(error),
    });
    expect((await datasets.refresh()).datasets).toEqual([]);
    expect(errors).toHaveLength(1);
    expect(engine.definitions.get(ID)).toBe(definition);
    expect(engine.definitions.has('analytics.returns')).toBe(false);
  });

  it('fails on an answer that is no listing, and keeps what it serves', async () => {
    const engine = engineOf();
    const listed = { datasets: [entry('order_wide', 'sha256:1')] };
    const list = vi.fn<DatasetCatalog['list']>(() => Promise.resolve(listed));
    const datasets = new DatasetResources(engine, {
      catalogs: {
        list,
        source: () => sourceOf(descriptor('city', 'sha256:1')),
      },
    });
    await datasets.refresh();

    // A host built without a type check: the bare list `list` once answered.
    list.mockResolvedValue(listed.datasets as never);
    await expect(datasets.refresh()).rejects.toThrow(TypeError);
    expect(datasets.resources.map(({ id }) => id)).toEqual([ID]);
    expect(engine.definitions.has(ID)).toBe(true);
  });

  it('forgets one caller’s datasets and wording for the next, what is on its way included', async () => {
    const engine = engineOf();
    const { catalog } = catalogOf({
      current: [entry('order_wide', 'sha256:1', 'Orders')],
    });
    let worded: () => Promise<Map<string, never>> = () =>
      Promise.resolve(
        new Map([
          [
            ID,
            { wording: { title: 'Alice’s orders' }, revision: '9' } as never,
          ],
        ]),
      );
    const saved = deferred<string>();
    const datasets = new DatasetResources(engine, {
      catalogs: {
        ...catalog,
        wordings: { list: () => worded(), set: () => saved.promise },
      },
    });
    await datasets.refresh();
    expect(engine.definitions.get(ID)?.title).toBe('Alice’s orders');
    const saving = engine
      .wordingOf(ID)!
      .save({ title: 'Alice again' }, { requestId: 'r' });
    const told = expect(datasets.refresh()).rejects.toThrow(
      'The caller changed.',
    );

    datasets.forgetCaller();
    expect(engine.definitions.has(ID)).toBe(false);
    expect(datasets.resources).toEqual([]);
    await told;
    saved.resolve('10');
    await saving;
    expect(engine.definitions.has(ID)).toBe(false);

    // The next caller may not read the wording: none of the last one's stands.
    worded = () => Promise.reject(new Error('403'));
    await datasets.refresh();
    expect(engine.definitions.get(ID)?.title).toBe('Orders');
    expect(engine.wordingOf(ID)?.revision).toBe('0');
  });

  describe('over several catalogs (D238 ⑨)', () => {
    const at = (context: string, dataset: string, version = 'sha256:1') => ({
      context,
      dataset,
      version,
    });
    const catalog = (
      listed: () => Promise<ReturnType<typeof at>[]>,
      column = 'city',
    ) => ({
      list: async () => ({ datasets: await listed() }),
      source: (found: ReturnType<typeof at>) =>
        sourceOf(descriptor(column, found.version)),
    });

    it('serves every catalog in one engine, the first winning an id two list, and reports the other', async () => {
      const engine = engineOf();
      const reported: DatasetDuplicate[] = [];
      const datasets = new DatasetResources(engine, {
        catalogs: [
          catalog(() =>
            Promise.resolve([
              at('analytics', 'order_wide'),
              at('shop', 'carts'),
            ]),
          ),
          catalog(
            () =>
              Promise.resolve([
                at('analytics', 'order_wide', 'sha256:9'),
                at('crm', 'members'),
              ]),
            'region',
          ),
        ],
        onDuplicate: found => reported.push(found),
      });
      const served = await datasets.refresh();
      expect(
        served.datasets.map(({ id, catalog: from }) => [id, from]),
      ).toEqual([
        [ID, 0],
        ['shop.carts', 0],
        ['crm.members', 1],
      ]);
      expect(
        names((engine.definitions.get(ID) as DataViewDefinition).fields),
      ).toEqual(['order_id', 'city']);
      const duplicate = {
        id: ID,
        entry: at('analytics', 'order_wide', 'sha256:9'),
        dropped: 1,
        kept: 0,
      };
      expect(reported).toEqual([duplicate]);
      expect(served.duplicates).toEqual([duplicate]);
    });

    it('keeps what a catalog it cannot read served, says so, and fails only when none can be read', async () => {
      const engine = engineOf();
      const down = { current: false };
      const errors: [number, unknown][] = [];
      const datasets = new DatasetResources(engine, {
        catalogs: [
          catalog(() => Promise.resolve([at('shop', 'carts')])),
          catalog(() =>
            down.current
              ? Promise.reject(new Error('crm is down'))
              : Promise.resolve([at('crm', 'members')]),
          ),
        ],
        onCatalogError: (index, error) => errors.push([index, error]),
      });
      await datasets.refresh();
      down.current = true;
      const { datasets: served } = await datasets.refresh();
      expect(served.map(found => found.id)).toEqual([
        'shop.carts',
        'crm.members',
      ]);
      expect(engine.definitions.has('crm.members')).toBe(true);
      expect(errors).toEqual([[1, new Error('crm is down')]]);

      const none = new DatasetResources(engine, {
        catalogs: [
          catalog(() => Promise.reject(new Error('first'))),
          catalog(() => Promise.reject(new Error('second'))),
        ],
      });
      await expect(none.refresh()).rejects.toThrow('first');
      expect(() => new DatasetResources(engine, { catalogs: [] })).toThrow(
        'at least one catalog',
      );
    });

    it('keeps an id with the catalog that served it while its upstream, or all of it, gives no listing', async () => {
      const engine = engineOf();
      const first: { list: DatasetCatalog['list'] } = {
        list: () =>
          Promise.resolve({
            datasets: [
              {
                ...at('analytics', 'order_wide'),
                path: '/api/datasets/up/wow/dataset/analytics/order_wide/query',
              },
            ],
          }),
      };
      const errors: unknown[] = [];
      const datasets = new DatasetResources(engine, {
        catalogs: [
          {
            list: options => first.list(options),
            source: () => sourceOf(descriptor('city', 'sha256:1')),
          },
          catalog(
            () => Promise.resolve([at('analytics', 'order_wide')]),
            'region',
          ),
        ],
        onCatalogError: (_catalog, error) => errors.push(error),
      });
      const columns = () =>
        names((engine.definitions.get(ID) as DataViewDefinition).fields);
      await datasets.refresh();

      first.list = () => Promise.resolve({ datasets: [], missing: ['up'] });
      const missed = await datasets.refresh();
      expect(missed.missing).toEqual([
        { kind: 'upstream', catalog: 0, upstream: 'up' },
      ]);
      expect(missed.datasets.map(({ catalog: from }) => from)).toEqual([0]);
      expect(missed.duplicates).toMatchObject([
        { id: ID, dropped: 1, kept: 0 },
      ]);
      expect(columns()).toEqual(['order_id', 'city']);

      first.list = () => Promise.reject(new Error('down'));
      const failed = await datasets.refresh();
      expect(errors).toHaveLength(1);
      expect(failed.datasets.map(({ catalog: from }) => from)).toEqual([0]);
      expect(columns()).toEqual(['order_id', 'city']);

      // It lists again, without the dataset: the other catalog's is served.
      first.list = () => Promise.resolve({ datasets: [] });
      const listed = await datasets.refresh();
      expect(listed.datasets.map(({ catalog: from }) => from)).toEqual([1]);
      expect(columns()).toEqual(['order_id', 'region']);
    });

    it("reads each dataset's wording from its own catalog's store", async () => {
      const engine = engineOf();
      const store = (title: string): DatasetWordingStore => ({
        list: () =>
          Promise.resolve(
            new Map([
              [ID, { wording: { title }, revision: '1' }],
              ['crm.members', { wording: { title }, revision: '1' }],
            ]),
          ),
        set: vi.fn(() => Promise.resolve('2')),
      });
      const labels = (label: string) => () => ({
        valueLabels: { city: { HZ: label } },
      });
      const options = (id: string) =>
        (engine.definitions.get(id) as DataViewDefinition).fields.find(
          field => field.name === 'city',
        )?.options;
      const datasets = new DatasetResources(engine, {
        catalogs: [
          {
            ...catalog(() => Promise.resolve([at('analytics', 'order_wide')])),
            wordings: store('From the first'),
            overrides: labels('First'),
          },
          {
            ...catalog(() => Promise.resolve([at('crm', 'members')])),
            wordings: store('From the second'),
            overrides: labels('Second'),
          },
        ],
      });
      await datasets.refresh();
      expect(engine.definitions.get(ID)?.title).toBe('From the first');
      expect(engine.definitions.get('crm.members')?.title).toBe(
        'From the second',
      );
      expect(options(ID)).toEqual([{ value: 'HZ', label: 'First' }]);
      expect(options('crm.members')).toEqual([
        { value: 'HZ', label: 'Second' },
      ]);
    });
  });

  it("registers a dataset again when the host's words over it change", async () => {
    const engine = engineOf();
    const words = { current: { title: 'Orders' } as DatasetOverrides };
    const source = vi.fn(() => sourceOf(descriptor('city', 'sha256:1')));
    const datasets = new DatasetResources(engine, {
      catalogs: {
        list: () =>
          Promise.resolve({ datasets: [entry('order_wide', 'sha256:1')] }),
        source,
        overrides: () => words.current,
      },
    });
    await datasets.refresh();
    expect(engine.definitions.get(ID)?.title).toBe('Orders');
    await datasets.refresh();
    expect(source).toHaveBeenCalledTimes(1);

    words.current = {
      title: 'Order wide table',
      fields: { city: 'Ship-to city' },
    };
    await datasets.refresh();
    expect(source).toHaveBeenCalledTimes(2);
    const definition = engine.definitions.get(ID) as DataViewDefinition;
    expect(definition.title).toBe('Order wide table');
    expect(definition.fields.map(field => field.label)).toEqual([
      'Ship-to city',
      'order_id',
    ]);
  });

  describe('with a store of wording (D91)', () => {
    function storeOf(initial: Record<string, StoredDatasetWording>) {
      const stored = new Map(Object.entries(initial));
      const store: DatasetWordingStore = {
        list: vi.fn(() => Promise.resolve(new Map(stored))),
        set: vi.fn(
          (dataset: string, wording: DatasetOverrides, revision: string) => {
            const next = String(Number(revision) + 1);
            stored.set(dataset, { wording, revision: next });
            return Promise.resolve(next);
          },
        ),
      };
      return store;
    }

    it("registers a dataset in its stored wording, over the host's", async () => {
      const engine = engineOf();
      const store = storeOf({
        [ID]: {
          wording: { title: 'Orders', fields: { city: 'City' } },
          revision: '2',
        },
      });
      const datasets = new DatasetResources(engine, {
        catalogs: {
          list: () =>
            Promise.resolve({ datasets: [entry('order_wide', 'sha256:1')] }),
          source: () => sourceOf(descriptor('city', 'sha256:1')),
          overrides: () => ({ title: 'From code' }),
          wordings: store,
        },
      });
      await datasets.refresh();

      expect(engine.definitions.get(ID)?.title).toBe('Orders');
      const editor = engine.wordingOf(ID)!;
      expect(editor).toMatchObject({
        dataset: ID,
        derivedTitle: 'order_wide',
        wording: { title: 'Orders', fields: { city: 'City' } },
        revision: '2',
      });
      expect(editor.fields.map(field => field.name)).toEqual([
        'order_id',
        'city',
      ]);
    });

    it('saves at the revision in force and registers again in the new words, without describing again', async () => {
      const engine = engineOf();
      const store = storeOf({});
      const source = vi.fn(() => sourceOf(descriptor('city', 'sha256:1')));
      const datasets = new DatasetResources(engine, {
        catalogs: {
          list: () =>
            Promise.resolve({
              datasets: [entry('order_wide', 'sha256:1', 'Orders')],
            }),
          source,
          wordings: store,
        },
      });
      await datasets.refresh();
      const editor = engine.wordingOf(ID)!;
      expect(editor.revision).toBe('0');

      await editor.save(
        { title: '订单', fields: { city: '城市' } },
        { requestId: 'r1' },
      );

      expect(store.set).toHaveBeenCalledWith(
        ID,
        { title: '订单', fields: { city: '城市' } },
        '0',
        { requestId: 'r1' },
      );
      expect(source).toHaveBeenCalledTimes(1);
      const definition = engine.definitions.get(ID) as DataViewDefinition;
      expect(definition.title).toBe('订单');
      expect(definition.fields.map(field => field.label)).toContain('城市');
      expect(engine.wordingOf(ID)?.revision).toBe('1');
      // The next refresh reads it back and changes nothing.
      await datasets.refresh();
      expect(source).toHaveBeenCalledTimes(1);
    });

    /** A page of its own over `store`, whose host says `overrides` in code. */
    async function pageOf(
      store: DatasetWordingStore,
      overrides: () => DatasetOverrides,
    ) {
      const engine = engineOf();
      const source = vi.fn(() => sourceOf(descriptor('city', 'sha256:1')));
      const datasets = new DatasetResources(engine, {
        catalogs: {
          list: () =>
            Promise.resolve({ datasets: [entry('order_wide', 'sha256:1')] }),
          source,
          overrides,
          wordings: store,
        },
      });
      await datasets.refresh();
      return {
        datasets,
        source,
        editor: () => engine.wordingOf(ID)!,
        options: (name = 'city') =>
          (engine.definitions.get(ID) as DataViewDefinition).fields.find(
            field => field.name === name,
          )?.options,
      };
    }

    const HOST: DatasetOverrides = {
      valueLabels: { city: { HZ: { label: 'Hangzhou', tone: 'success' } } },
    };
    const LABELLED = [{ value: 'HZ', label: 'Hangzhou', tone: 'success' }];

    it.each<[string, DatasetOverrides, DatasetOverrides]>([
      ['a title', { title: 'Orders' }, { title: 'Orders' }],
      [
        'a field renamed',
        { fields: { city: { label: 'City', position: 0 } } },
        { fields: { city: { label: 'City', position: 0 } } },
      ],
      ['a cleared wording, which says nothing', {}, {}],
      [
        'labels of its own for the same field',
        { valueLabels: { city: { HZ: 'Stored' } } },
        { valueLabels: { city: { HZ: 'Stored' } } },
      ],
      ['no wording at all', null as unknown as DatasetOverrides, {}],
    ])(
      "keeps the host's labels for the values beside what is stored: %s (#10475, #10792)",
      async (_what, wording, expectedEditorWording) => {
        const store = storeOf({ [ID]: { wording, revision: '1' } });
        const page = await pageOf(store, () => HOST);
        expect(page.options()).toEqual(LABELLED);
        // The editor's is what is stored (normalized when null/non-object, #10792),
        // never the host's overrides, or its form would send the host's too.
        expect(page.editor().wording).toEqual(expectedEditorWording);
      },
    );

    it("keeps the host's labels for the values when a wording is saved, and takes new ones (#10475)", async () => {
      const store = storeOf({
        [ID]: {
          wording: { valueLabels: { order_id: { 1: 'First' } } },
          revision: '1',
        },
      });
      let host = HOST;
      const page = await pageOf(store, () => host);
      // Labels a store has for a field the host says nothing of stand.
      expect(page.options('order_id')).toEqual([
        { value: '1', label: 'First' },
      ]);

      await page.editor().save({ title: 'Orders' }, { requestId: 'r1' });
      expect(page.options()).toEqual(LABELLED);
      await page.datasets.refresh();
      expect(page.options()).toEqual(LABELLED);
      // Nothing changed since: it is not asked for again.
      expect(page.source).toHaveBeenCalledTimes(1);
      expect((await pageOf(store, () => host)).options()).toEqual(LABELLED);

      host = { valueLabels: { city: { HZ: 'Hangzhou City' } } };
      await page.datasets.refresh();
      expect(page.options()).toEqual([{ value: 'HZ', label: 'Hangzhou City' }]);
    });

    it('keeps the wording read last when the store cannot be read, and says so', async () => {
      const engine = engineOf();
      const store = storeOf({
        [ID]: { wording: { title: 'Orders' }, revision: '1' },
      });
      const errors: unknown[] = [];
      const datasets = new DatasetResources(engine, {
        catalogs: {
          list: () =>
            Promise.resolve({ datasets: [entry('order_wide', 'sha256:1')] }),
          source: () => sourceOf(descriptor('city', 'sha256:1')),
          wordings: store,
        },
        onWordingError: error => errors.push(error),
      });
      await datasets.refresh();
      vi.mocked(store.list).mockRejectedValueOnce(new Error('down'));
      await datasets.refresh();

      expect(errors).toHaveLength(1);
      expect(engine.definitions.get(ID)?.title).toBe('Orders');
    });

    it('registers no editor where the catalog keeps no wording', async () => {
      const engine = engineOf();
      const datasets = new DatasetResources(engine, {
        catalogs: {
          list: () =>
            Promise.resolve({ datasets: [entry('order_wide', 'sha256:1')] }),
          source: () => sourceOf(descriptor('city', 'sha256:1')),
        },
      });
      await datasets.refresh();
      expect(engine.wordingOf(ID)).toBeUndefined();
      engine.unregister(ID);
      expect(engine.wordingOf(ID)).toBeUndefined();
    });
  });

  it('hands the signal of a refresh to every read it makes: the directory, the wording and each describe', async () => {
    const engine = engineOf();
    const source = sourceOf(descriptor('city', 'sha256:1'));
    const list = vi.fn<DatasetCatalog['list']>(() =>
      Promise.resolve({ datasets: [entry('order_wide', 'sha256:1')] }),
    );
    const wordings: DatasetWordingStore = {
      list: vi.fn(() => Promise.resolve(new Map())),
      set: vi.fn(() => Promise.resolve('1')),
    };
    const datasets = new DatasetResources(engine, {
      catalogs: { list, source: () => source, wordings },
    });
    const { signal } = new AbortController();

    await datasets.refresh({ signal });

    expect(list).toHaveBeenCalledWith({ signal });
    expect(wordings.list).toHaveBeenCalledWith({ signal });
    expect(source.describe).toHaveBeenCalledWith(undefined, { signal });
    expect(engine.definitions.has(ID)).toBe(true);
  });

  it('rejects a refresh called off while the directory is read, and registers nothing', async () => {
    const engine = engineOf();
    const listed = deferred<DatasetDirectoryList>();
    const source = vi.fn(() => sourceOf(descriptor('city', 'sha256:1')));
    const datasets = new DatasetResources(engine, {
      catalogs: { list: () => listed.promise, source },
    });
    const controller = new AbortController();

    const refreshing = datasets.refresh({ signal: controller.signal });
    controller.abort();
    listed.resolve({ datasets: [entry('order_wide', 'sha256:1')] });

    await expect(refreshing).rejects.toMatchObject({ name: 'AbortError' });
    expect(source).not.toHaveBeenCalled();
    expect(engine.definitions.has(ID)).toBe(false);
  });
  /**
   * #5472 / #5473: what a refresh registers is what the store and the
   * directory hold now. A refresh overtaken by a newer one, or called off,
   * leaves the engine as the newer one put it; and a wording read again at
   * a newer revision is the revision the next save expects, its words the
   * same or not.
   */
  describe('read against what is newer', () => {
    it('leaves the dataset a newer refresh registered when an older, called-off one is described late', async () => {
      const engine = engineOf();
      const listed = { current: [entry('order_wide', 'sha256:1')] };
      const late = deferred<DescriptorResult>();
      const source = vi.fn((found: ReturnType<typeof entry>) =>
        found.version === 'sha256:1'
          ? testSource({ describe: vi.fn(() => late.promise) })
          : sourceOf(descriptor('region', 'sha256:2')),
      );
      const datasets = new DatasetResources(engine, {
        catalogs: {
          list: () => Promise.resolve({ datasets: listed.current }),
          source,
        },
      });
      const controller = new AbortController();
      const older = datasets.refresh({ signal: controller.signal });
      await vi.waitFor(() => expect(source).toHaveBeenCalledTimes(1));
      controller.abort();

      listed.current = [entry('order_wide', 'sha256:2')];
      await datasets.refresh();
      expect(
        names((engine.definitions.get(ID) as DataViewDefinition).fields),
      ).toEqual(['order_id', 'region']);
      late.resolve({
        notModified: false,
        descriptor: descriptor('city', 'sha256:1'),
        version: 'sha256:1',
      });
      await older.catch(() => undefined);

      expect(
        names((engine.definitions.get(ID) as DataViewDefinition).fields),
      ).toEqual(['order_id', 'region']);
      expect(datasets.resources[0]?.entry.version).toBe('sha256:2');
    });

    it('answers an overtaken refresh with what the later one served, and registers nothing of its own', async () => {
      const engine = engineOf();
      const listed = { current: [entry('order_wide', 'sha256:1')] };
      const late = deferred<DescriptorResult>();
      const source = vi.fn((found: ReturnType<typeof entry>) =>
        found.version === 'sha256:1'
          ? testSource({ describe: vi.fn(() => late.promise) })
          : sourceOf(descriptor('region', 'sha256:2')),
      );
      const datasets = new DatasetResources(engine, {
        catalogs: {
          list: () => Promise.resolve({ datasets: listed.current }),
          source,
        },
      });
      const older = datasets.refresh();
      await vi.waitFor(() => expect(source).toHaveBeenCalledTimes(1));

      listed.current = [entry('order_wide', 'sha256:2')];
      const later = await datasets.refresh();
      late.resolve({
        notModified: false,
        descriptor: descriptor('city', 'sha256:1'),
        version: 'sha256:1',
      });

      expect(await older).toEqual(later);
      expect(later.datasets[0]?.entry.version).toBe('sha256:2');
      expect(
        names((engine.definitions.get(ID) as DataViewDefinition).fields),
      ).toEqual(['order_id', 'region']);
    });

    it('keeps the revision an editor saved over a wording read that was out', async () => {
      const engine = engineOf();
      let held: StoredDatasetWording = {
        wording: { title: 'Orders' },
        revision: '1',
      };
      const reading = deferred<void>();
      const answer = deferred<ReadonlyMap<string, StoredDatasetWording>>();
      let reads = 0;
      const store: DatasetWordingStore = {
        list: vi.fn(() => {
          if (++reads === 1) return Promise.resolve(new Map([[ID, held]]));
          reading.resolve();
          return answer.promise;
        }),
        set: vi.fn((_dataset, wording, revision) => {
          if (revision !== held.revision)
            return Promise.reject(new Error(`CONFLICT ${held.revision}`));
          held = { wording, revision: String(Number(revision) + 1) };
          return Promise.resolve(held.revision);
        }),
      };
      const datasets = new DatasetResources(engine, {
        catalogs: {
          list: () =>
            Promise.resolve({ datasets: [entry('order_wide', 'sha256:1')] }),
          source: () => sourceOf(descriptor('city', 'sha256:1')),
          wordings: store,
        },
      });
      await datasets.refresh();

      const refreshing = datasets.refresh();
      await reading.promise;
      const stale = new Map([[ID, held]]);
      await engine
        .wordingOf(ID)!
        .save({ title: 'Sales' }, { requestId: 's-1' });
      answer.resolve(stale);
      await refreshing;

      expect(engine.wordingOf(ID)).toMatchObject({
        wording: { title: 'Sales' },
        revision: '2',
      });
      await engine
        .wordingOf(ID)!
        .save({ title: 'Sales again' }, { requestId: 's-2' });
      expect(held.revision).toBe('3');
    });

    /** A wording store whose listings the case answers one by one. */
    function listedByHand() {
      const listings: ReturnType<
        typeof deferred<ReadonlyMap<string, StoredDatasetWording>>
      >[] = [];
      let revision = 0;
      const store: DatasetWordingStore = {
        list: vi.fn(() => {
          const listing = deferred<ReadonlyMap<string, StoredDatasetWording>>();
          listings.push(listing);
          return listing.promise;
        }),
        set: vi.fn(() => Promise.resolve(String((revision += 1)))),
      };
      const engine = engineOf();
      const datasets = new DatasetResources(engine, {
        catalogs: {
          list: () =>
            Promise.resolve({ datasets: [entry('order_wide', 'sha256:1')] }),
          source: () => sourceOf(descriptor('city', 'sha256:1')),
          wordings: store,
        },
      });
      return { engine, datasets, listings };
    }

    it('forgets a wording the store lists no more', async () => {
      const { engine, datasets, listings } = listedByHand();
      const first = datasets.refresh();
      listings[0]!.resolve(
        new Map([[ID, { wording: { title: 'Orders' }, revision: '2' }]]),
      );
      await first;
      expect(engine.wordingOf(ID)?.revision).toBe('2');

      const second = datasets.refresh();
      listings[1]!.resolve(new Map());
      await second;

      expect(engine.wordingOf(ID)).toMatchObject({
        wording: {},
        revision: '0',
      });
      expect(engine.definitions.get(ID)?.title).toBe('order_wide');
    });

    it('keeps a wording saved while a listing without it was out', async () => {
      const { engine, datasets, listings } = listedByHand();
      const first = datasets.refresh();
      listings[0]!.resolve(new Map());
      await first;

      const second = datasets.refresh();
      await vi.waitFor(() => expect(listings).toHaveLength(2));
      await engine.wordingOf(ID)!.save({ title: 'Sales' }, { requestId: 's' });
      listings[1]!.resolve(new Map());
      await second;

      expect(engine.wordingOf(ID)).toMatchObject({
        wording: { title: 'Sales' },
        revision: '1',
      });
    });

    it('takes a wording read again at a newer revision as the one a save expects, the same words or not', async () => {
      const engine = engineOf();
      let held: StoredDatasetWording = {
        wording: { title: 'Orders' },
        revision: '1',
      };
      const store: DatasetWordingStore = {
        list: vi.fn(() => Promise.resolve(new Map([[ID, held]]))),
        set: vi.fn((_dataset, wording, revision) => {
          if (revision !== held.revision)
            return Promise.reject(new Error(`CONFLICT ${held.revision}`));
          held = { wording, revision: String(Number(revision) + 1) };
          return Promise.resolve(held.revision);
        }),
      };
      const datasets = new DatasetResources(engine, {
        catalogs: {
          list: () =>
            Promise.resolve({ datasets: [entry('order_wide', 'sha256:1')] }),
          source: () => sourceOf(descriptor('city', 'sha256:1')),
          wordings: store,
        },
      });
      await datasets.refresh();
      expect(engine.wordingOf(ID)?.revision).toBe('1');

      // Changed and changed back elsewhere: the same words, two revisions on.
      held = { wording: { title: 'Orders' }, revision: '3' };
      await datasets.refresh();

      expect(engine.wordingOf(ID)?.revision).toBe('3');
      await engine
        .wordingOf(ID)!
        .save({ title: 'Sales' }, { requestId: 'save-1' });
      expect(engine.definitions.get(ID)?.title).toBe('Sales');
    });
  });
});
