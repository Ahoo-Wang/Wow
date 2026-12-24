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
 * The view manager's wording tab (D91): where the host grants
 * `editDatasetWording` and the dataset was registered with a store of
 * wording, an administrator renames the dataset and its fields, hides one,
 * moves one, and saves; the dataset registers again in the new words.
 */

import {
  FilterOperator,
  QueryModels,
  type DescriptorResult,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  DatasetResources,
  type DatasetOverrides,
  type DatasetWordingStore,
  type DataViewDefinition,
  type FieldSpec,
  MemoryViewStore,
  type StoredDatasetWording,
  text,
  ViewEngine,
  ViewStoreError,
  type ViewPermissions,
} from '../src/index.js';
import { DataWorkbench } from '../src/ui/index.js';
import { testSource } from './fixtures.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

afterEach(cleanup);

const ID = 'analytics.order_wide';

function descriptor(): QueryModelDescriptor {
  const base = ordersDescriptor();
  return {
    ...base,
    model: QueryModels.DATASET,
    version: 'sha256:1',
    record: { ...base.record, identity: 'order_id', rootOperators: [] },
    fields: [
      describedField('order_id'),
      describedField('city'),
      describedField('channel'),
    ],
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

function permitting(editDatasetWording?: boolean) {
  return (): ViewPermissions => ({
    createPersonal: true,
    createShared: true,
    reorder: true,
    setDefault: true,
    ...(editDatasetWording === undefined ? {} : { editDatasetWording }),
    instance: () => ({ save: true, rename: true, delete: true }),
  });
}

/** Where the wording in force comes from: the store, else the host's code. */
interface Wording {
  /** The wording the store holds for the dataset, at revision `'1'`. */
  stored?: DatasetOverrides;
  /** The host's `overrides`, in force while nothing is stored. */
  overrides?: DatasetOverrides;
}

async function setup(
  editDatasetWording?: boolean,
  { stored, overrides }: Wording = {},
) {
  const engine = new ViewEngine({
    resources: [],
    store: new MemoryViewStore({ permissions: permitting(editDatasetWording) }),
  });
  const set = vi.fn(
    (_dataset: string, _wording: DatasetOverrides, revision: string) =>
      Promise.resolve(String(Number(revision) + 1)),
  );
  const wordings: DatasetWordingStore = {
    list: () =>
      Promise.resolve(
        new Map(stored ? [[ID, { wording: stored, revision: '1' }]] : []),
      ),
    set,
  };
  await new DatasetResources(engine, {
    catalogs: {
      list: () =>
        Promise.resolve({
          datasets: [
            {
              context: 'analytics',
              dataset: 'order_wide',
              title: 'Orders',
              version: 'sha256:1',
            },
          ],
        }),
      source: () => sourceOf(descriptor()),
      wordings,
      ...(overrides ? { overrides: () => overrides } : {}),
    },
  }).refresh();
  render(
    <DataWorkbench engine={engine} definitionId={ID} defaultSidebarOpen />,
  );
  return { engine, set };
}

describe('the wording tab of the view manager (D91)', () => {
  it('renames, hides and moves fields, and saves the wording whole', async () => {
    const { engine, set } = await setup(true);
    fireEvent.click(
      await screen.findByRole('button', { name: 'Manage views' }),
    );
    const manager = await screen.findByRole('dialog');
    fireEvent.click(within(manager).getByRole('tab', { name: 'Wording' }));

    const title = within(manager).getByLabelText('Title');
    expect(title).toHaveProperty('placeholder', 'Orders');
    fireEvent.change(title, { target: { value: '订单' } });
    fireEvent.change(within(manager).getByLabelText('Name of city'), {
      target: { value: '城市' },
    });
    fireEvent.click(
      within(manager).getByRole('checkbox', { name: 'Show channel' }),
    );
    fireEvent.click(
      within(manager).getByRole('button', { name: 'Move city up' }),
    );
    fireEvent.click(
      within(manager).getByRole('button', { name: 'Save wording' }),
    );

    await waitFor(() =>
      expect(within(manager).getByRole('status').textContent).toBe(
        'Saved. Views opened from now on read the new words.',
      ),
    );
    expect(set).toHaveBeenCalledWith(
      ID,
      {
        title: '订单',
        fields: {
          city: { label: '城市', position: 0 },
          order_id: { position: 1 },
          channel: { hidden: true, position: 2 },
        },
      },
      '0',
      expect.objectContaining({ requestId: expect.any(String) }),
    );
    const definition = engine.definitions.get(ID) as DataViewDefinition;
    expect(definition.title).toBe('订单');
    expect(definition.fields.map(field => field.name)).toEqual([
      'city',
      'order_id',
    ]);
    expect(engine.wordingOf(ID)?.revision).toBe('1');
  });

  it('says so when the store refuses the wording', async () => {
    const { set } = await setup(true);
    set.mockRejectedValueOnce(new Error('stale'));
    fireEvent.click(
      await screen.findByRole('button', { name: 'Manage views' }),
    );
    const manager = await screen.findByRole('dialog');
    fireEvent.click(within(manager).getByRole('tab', { name: 'Wording' }));
    fireEvent.click(
      within(manager).getByRole('button', { name: 'Save wording' }),
    );

    await waitFor(() =>
      expect(within(manager).getByRole('status').textContent).toBe(
        'The wording could not be saved. Try again.',
      ),
    );
  });

  it('distinguishes UNAVAILABLE and CONFLICT store failures by error code (#9920)', async () => {
    const { set } = await setup(true);
    set.mockRejectedValueOnce(new ViewStoreError('UNAVAILABLE', 'lost'));
    set.mockRejectedValueOnce(new ViewStoreError('CONFLICT', 'moved'));
    fireEvent.click(
      await screen.findByRole('button', { name: 'Manage views' }),
    );
    const manager = await screen.findByRole('dialog');
    fireEvent.click(within(manager).getByRole('tab', { name: 'Wording' }));

    fireEvent.click(
      within(manager).getByRole('button', { name: 'Save wording' }),
    );
    await waitFor(() =>
      expect(within(manager).getByRole('status').textContent).toBe(
        'The wording may have been saved, but no answer came back. Save again to retry the same request.',
      ),
    );

    fireEvent.click(
      within(manager).getByRole('button', { name: 'Save wording' }),
    );
    await waitFor(() =>
      expect(within(manager).getByRole('status').textContent).toBe(
        'Somebody saved newer wording first. Reload to read it before saving again.',
      ),
    );
  });

  it('clears the wording save error when the workbench switches to another definition (#8110)', async () => {
    const SECOND_ID = 'analytics.returns_wide';
    const engine = new ViewEngine({
      resources: [],
      store: new MemoryViewStore({ permissions: permitting(true) }),
    });
    const set = vi.fn(
      (_dataset: string, _wording: DatasetOverrides, revision: string) =>
        Promise.resolve(String(Number(revision) + 1)),
    );
    set.mockRejectedValueOnce(new Error('stale'));
    await new DatasetResources(engine, {
      catalogs: {
        list: () =>
          Promise.resolve({
            datasets: [
              {
                context: 'analytics',
                dataset: 'order_wide',
                title: 'Orders',
                version: 'sha256:1',
              },
              {
                context: 'analytics',
                dataset: 'returns_wide',
                title: 'Returns',
                version: 'sha256:1',
              },
            ],
          }),
        source: () => sourceOf(descriptor()),
        wordings: {
          list: () => Promise.resolve(new Map()),
          set,
        },
      },
    }).refresh();

    const { rerender } = render(
      <DataWorkbench engine={engine} definitionId={ID} defaultSidebarOpen />,
    );
    fireEvent.click(
      await screen.findByRole('button', { name: 'Manage views' }),
    );
    const manager = await screen.findByRole('dialog');
    fireEvent.click(within(manager).getByRole('tab', { name: 'Wording' }));
    fireEvent.click(
      within(manager).getByRole('button', { name: 'Save wording' }),
    );
    await waitFor(() =>
      expect(within(manager).getByRole('status').textContent).toBe(
        'The wording could not be saved. Try again.',
      ),
    );

    rerender(
      <DataWorkbench
        engine={engine}
        definitionId={SECOND_ID}
        defaultSidebarOpen
      />,
    );
    await waitFor(() =>
      expect(within(manager).getByRole('status').textContent).toBe(''),
    );

    // Returning to the first definition does not resurrect the earlier error,
    // and an in-flight failure from the previous definition never lands on the next.
    rerender(
      <DataWorkbench engine={engine} definitionId={ID} defaultSidebarOpen />,
    );
    expect(within(manager).getByRole('status').textContent).toBe('');

    let fail!: (error: Error) => void;
    set.mockImplementationOnce(
      () =>
        new Promise<string>((_resolve, reject) => {
          fail = reject;
        }),
    );
    fireEvent.click(
      within(manager).getByRole('button', { name: 'Save wording' }),
    );
    rerender(
      <DataWorkbench
        engine={engine}
        definitionId={SECOND_ID}
        defaultSidebarOpen
      />,
    );
    fail(new Error('late'));
    await waitFor(() =>
      expect(
        within(manager).getByRole('button', { name: 'Save wording' }),
      ).toHaveProperty('disabled', false),
    );
    expect(within(manager).getByRole('status').textContent).toBe('');
  });

  it('offers no wording tab without editDatasetWording', async () => {
    await setup();
    fireEvent.click(
      await screen.findByRole('button', { name: 'Manage views' }),
    );
    const manager = await screen.findByRole('dialog');
    expect(within(manager).queryByRole('tab', { name: 'Wording' })).toBeNull();
  });

  /**
   * An emptied box means the derived word, whatever form the field's wording
   * has (#7920): it loses its `label` and keeps its other members. The stored wording replaces the host's overrides
   * and is not merged with them, so a field whose label came from code reads
   * the derived word once it is saved without one.
   */
  it.each([
    {
      row: "a stored spec's label emptied (#7920)",
      wording: { stored: { fields: { city: { label: '城市' } } } },
      typed: '',
      saved: {},
      revision: '1',
    },
    {
      row: "a stored spec's label emptied, its other members kept",
      wording: {
        stored: { fields: { city: { label: '城市', sortable: false } } },
      },
      typed: '',
      saved: { sortable: false },
      revision: '1',
    },
    {
      row: "a stored spec's label left as spaces",
      wording: {
        stored: { fields: { city: { label: '城市', sortable: false } } },
      },
      typed: '   ',
      saved: { sortable: false },
      revision: '1',
    },
    {
      row: "the host's spec in code, nothing stored, its label emptied",
      wording: { overrides: { fields: { city: { label: '城市' } } } },
      typed: '',
      saved: {},
      revision: '0',
    },
    {
      row: 'a stored spec relabelled',
      wording: {
        stored: { fields: { city: { label: '城市', sortable: false } } },
      },
      typed: ' 市区 ',
      saved: { label: '市区', sortable: false },
      revision: '1',
    },
    {
      row: 'a stored string emptied',
      wording: { stored: { fields: { city: '城市' } } },
      typed: '',
      saved: {},
      revision: '1',
    },
  ] satisfies {
    row: string;
    wording: Wording;
    typed: string;
    saved: FieldSpec;
    revision: string;
  }[])('$row', async ({ wording, typed, saved, revision }) => {
    const { engine, set } = await setup(true, wording);
    fireEvent.click(
      await screen.findByRole('button', { name: 'Manage views' }),
    );
    const manager = await screen.findByRole('dialog');
    fireEvent.click(within(manager).getByRole('tab', { name: 'Wording' }));

    const city = within(manager).getByLabelText('Name of city');
    expect(city).toHaveProperty('value', '城市');
    const derived = city.getAttribute('placeholder');
    expect(derived).toBeTruthy();
    expect(derived).not.toBe('城市');
    fireEvent.change(city, { target: { value: typed } });
    fireEvent.click(
      within(manager).getByRole('button', { name: 'Save wording' }),
    );

    await waitFor(() =>
      expect(within(manager).getByRole('status').textContent).toBe(
        'Saved. Views opened from now on read the new words.',
      ),
    );
    expect(set).toHaveBeenCalledWith(
      ID,
      {
        fields: {
          city: { ...saved, position: 0 },
          order_id: { position: 1 },
          channel: { position: 2 },
        },
      },
      revision,
      expect.objectContaining({ requestId: expect.any(String) }),
    );
    // Strict: a `label` left as `undefined` is not a label taken out.
    expect(set.mock.calls[0][1].fields?.city).toStrictEqual({
      ...saved,
      position: 0,
    });
    const definition = engine.definitions.get(ID) as DataViewDefinition;
    expect(definition.fields.find(field => field.name === 'city')?.label).toBe(
      saved.label ?? derived,
    );
  });

  it('keeps stored wording of paths the descriptor no longer lists (#8101)', async () => {
    const { set } = await setup(true, {
      stored: {
        fields: {
          city: '城市',
          dropped_label: '已删列',
          dropped_spec: { label: '已删规格', sortable: false },
          dropped_items: {
            elements: {
              sku: '货号',
              state: { options: { USED: '旧', NEW: '新' } },
            },
          },
          dropped_hidden: false,
        },
      },
    });
    fireEvent.click(
      await screen.findByRole('button', { name: 'Manage views' }),
    );
    const manager = await screen.findByRole('dialog');
    fireEvent.click(within(manager).getByRole('tab', { name: 'Wording' }));
    fireEvent.change(within(manager).getByLabelText('Name of city'), {
      target: { value: '市区' },
    });
    fireEvent.click(
      within(manager).getByRole('button', { name: 'Save wording' }),
    );

    await waitFor(() =>
      expect(within(manager).getByRole('status').textContent).toBe(
        'Saved. Views opened from now on read the new words.',
      ),
    );
    expect(set).toHaveBeenCalledWith(
      ID,
      {
        fields: {
          city: { label: '市区', position: 0 },
          order_id: { position: 1 },
          channel: { position: 2 },
          dropped_label: '已删列',
          dropped_spec: { label: '已删规格', sortable: false },
          // The values of a category as a list, which keeps their order (#10475).
          dropped_items: {
            elements: {
              sku: '货号',
              state: {
                options: [
                  ['USED', '旧'],
                  ['NEW', '新'],
                ],
              },
            },
          },
          dropped_hidden: false,
        },
      },
      '1',
      expect.objectContaining({ requestId: expect.any(String) }),
    );
  });

  it('shows message keys in words and keeps untouched keys on save (#8100)', async () => {
    const words: Record<string, string> = {
      'orders.title': 'Order wide table',
      'orders.noun': 'order row',
      'orders.city': 'Delivery city',
      'orders.channel': 'Sales channel',
    };
    const engine = new ViewEngine({
      resources: [],
      store: new MemoryViewStore({ permissions: permitting(true) }),
      text: key => words[key],
    });
    const set = vi.fn(
      (_dataset: string, _wording: DatasetOverrides, revision: string) =>
        Promise.resolve(String(Number(revision) + 1)),
    );
    await new DatasetResources(engine, {
      catalogs: {
        list: () =>
          Promise.resolve({
            datasets: [
              {
                context: 'analytics',
                dataset: 'order_wide',
                title: 'Orders',
                version: 'sha256:1',
              },
            ],
          }),
        source: () => sourceOf(descriptor()),
        wordings: {
          list: () =>
            Promise.resolve(
              new Map([
                [
                  ID,
                  {
                    wording: {
                      title: text('orders.title'),
                      recordNoun: text('orders.noun'),
                      fields: {
                        city: text('orders.city'),
                        channel: {
                          label: text('orders.channel'),
                          sortable: false,
                        },
                      },
                    },
                    revision: '1',
                  },
                ],
              ]),
            ),
          set,
        },
      },
    }).refresh();

    render(
      <DataWorkbench engine={engine} definitionId={ID} defaultSidebarOpen />,
    );
    fireEvent.click(
      await screen.findByRole('button', { name: 'Manage views' }),
    );
    const manager = await screen.findByRole('dialog');
    fireEvent.click(within(manager).getByRole('tab', { name: 'Wording' }));

    // Every box displays the resolved words, never the raw key.
    expect(within(manager).getByLabelText('Title')).toHaveProperty(
      'value',
      'Order wide table',
    );
    expect(within(manager).getByLabelText('A record is called')).toHaveProperty(
      'value',
      'order row',
    );
    const cityBox = within(manager).getByLabelText('Name of city');
    const channelBox = within(manager).getByLabelText('Name of channel');
    expect(cityBox).toHaveProperty('value', 'Delivery city');
    expect(channelBox).toHaveProperty('value', 'Sales channel');

    // Editing one field and restoring another back to its shown words keeps keys where not changed.
    fireEvent.change(cityBox, { target: { value: 'Ship city' } });
    fireEvent.change(channelBox, { target: { value: 'Channel X' } });
    fireEvent.change(channelBox, { target: { value: 'Sales channel' } });
    fireEvent.click(
      within(manager).getByRole('button', { name: 'Save wording' }),
    );

    await waitFor(() =>
      expect(within(manager).getByRole('status').textContent).toBe(
        'Saved. Views opened from now on read the new words.',
      ),
    );
    expect(set).toHaveBeenCalledWith(
      ID,
      {
        title: text('orders.title'),
        recordNoun: text('orders.noun'),
        fields: {
          city: { label: 'Ship city', position: 0 },
          channel: {
            label: text('orders.channel'),
            sortable: false,
            position: 1,
          },
          order_id: { position: 2 },
        },
      },
      '1',
      expect.objectContaining({ requestId: expect.any(String) }),
    );
  });

  it('falls back to derived words for stored blank wording and skips null field entries safely (#8099)', async () => {
    const onError = vi.fn();
    const engine = new ViewEngine({
      resources: [],
      store: new MemoryViewStore({ permissions: permitting(true) }),
    });
    const stored: DatasetOverrides = {
      title: '   ',
      recordNoun: '',
      fields: {
        city: '   ',
        channel: null as never,
        order_id: { label: '', sortable: false },
      },
    };
    await new DatasetResources(engine, {
      onError,
      catalogs: {
        list: () =>
          Promise.resolve({
            datasets: [
              {
                context: 'analytics',
                dataset: 'order_wide',
                title: 'Orders',
                version: 'sha256:1',
              },
            ],
          }),
        source: () => sourceOf(descriptor()),
        wordings: {
          list: () =>
            Promise.resolve(
              new Map([[ID, { wording: stored, revision: '1' }]]),
            ),
          set: vi.fn(() => Promise.resolve('2')),
        },
      },
    }).refresh();

    expect(onError).not.toHaveBeenCalled();
    const definition = engine.definitions.get(ID) as DataViewDefinition;
    expect(definition).toBeDefined();
    expect(definition.title).toBe('Orders');
    expect(definition.recordNoun).toBeUndefined();
    expect(
      Object.fromEntries(
        definition.fields.map(field => [field.name, field.label]),
      ),
    ).toMatchObject({
      city: 'city',
      channel: 'channel',
      order_id: 'order_id',
    });
    expect(definition.described?.findings).toContainEqual({
      code: 'definition.field.invalid',
      severity: 'warning',
      path: ['fields', 'channel'],
      params: { field: 'channel' },
    });

    render(
      <DataWorkbench engine={engine} definitionId={ID} defaultSidebarOpen />,
    );
    fireEvent.click(
      await screen.findByRole('button', { name: 'Manage views' }),
    );
    const manager = await screen.findByRole('dialog');
    fireEvent.click(within(manager).getByRole('tab', { name: 'Wording' }));

    expect(within(manager).getByLabelText('Title')).toHaveProperty('value', '');
    expect(within(manager).getByLabelText('Title')).toHaveProperty(
      'placeholder',
      'Orders',
    );
    expect(within(manager).getByLabelText('A record is called')).toHaveProperty(
      'value',
      '',
    );
    expect(within(manager).getByLabelText('Name of city')).toHaveProperty(
      'value',
      '',
    );
    expect(within(manager).getByLabelText('Name of channel')).toHaveProperty(
      'value',
      '',
    );
  });

  it('preserves a field spec narrowing across hide, save, reload, and unhide (#8087)', async () => {
    const narrowed: FieldSpec = {
      label: '销售渠道',
      operators: [FilterOperator.EQ, FilterOperator.IN],
      sortable: false,
      options: { online: '线上', store: '门店' },
    };
    // The values as a list: a store may order an object's keys itself (#10475).
    const saved = {
      ...narrowed,
      options: [
        ['online', '线上'],
        ['store', '门店'],
      ],
    };
    const storedMap = new Map<
      string,
      { wording: DatasetOverrides; revision: string }
    >();
    const set = vi.fn(
      (dataset: string, wording: DatasetOverrides, revision: string) => {
        const next = String(Number(revision) + 1);
        storedMap.set(dataset, { wording: jsonb(wording), revision: next });
        return Promise.resolve(next);
      },
    );
    const makeEngine = async () => {
      const engine = new ViewEngine({
        resources: [],
        store: new MemoryViewStore({ permissions: permitting(true) }),
      });
      await new DatasetResources(engine, {
        catalogs: {
          list: () =>
            Promise.resolve({
              datasets: [
                {
                  context: 'analytics',
                  dataset: 'order_wide',
                  title: 'Orders',
                  version: 'sha256:1',
                },
              ],
            }),
          source: () => sourceOf(descriptor()),
          overrides: () => ({ fields: { channel: narrowed } }),
          wordings: {
            list: () => Promise.resolve(new Map(storedMap)),
            set,
          },
        },
      }).refresh();
      return engine;
    };

    // 1. Open with host code overrides (nothing stored yet), hide channel, save.
    const first = await makeEngine();
    const view1 = render(
      <DataWorkbench engine={first} definitionId={ID} defaultSidebarOpen />,
    );
    fireEvent.click(
      await screen.findByRole('button', { name: 'Manage views' }),
    );
    let manager = await screen.findByRole('dialog');
    fireEvent.click(within(manager).getByRole('tab', { name: 'Wording' }));
    fireEvent.click(
      within(manager).getByRole('checkbox', { name: 'Show channel' }),
    );
    fireEvent.change(within(manager).getByLabelText('Name of city'), {
      target: { value: '配送城市' },
    });
    fireEvent.click(
      within(manager).getByRole('checkbox', { name: 'Show city' }),
    );
    fireEvent.click(
      within(manager).getByRole('button', { name: 'Save wording' }),
    );
    await waitFor(() =>
      expect(within(manager).getByRole('status').textContent).toBe(
        'Saved. Views opened from now on read the new words.',
      ),
    );
    expect(set.mock.calls[0][1].fields?.channel).toStrictEqual({
      ...saved,
      hidden: true,
      position: 0,
    });
    expect(set.mock.calls[0][1].fields?.city).toStrictEqual({
      label: '配送城市',
      hidden: true,
      position: 2,
    });
    expect(
      (first.definitions.get(ID) as DataViewDefinition).fields.map(f => f.name),
    ).toEqual(['order_id']);
    view1.unmount();

    // 2. Reload fresh engine from stored wording: channel stays hidden with its
    //    custom label shown in the form, and unhiding restores every narrowing
    //    member while omitting `hidden`.
    const second = await makeEngine();
    expect(
      (second.definitions.get(ID) as DataViewDefinition).fields.map(
        f => f.name,
      ),
    ).toEqual(['order_id']);
    render(
      <DataWorkbench engine={second} definitionId={ID} defaultSidebarOpen />,
    );
    fireEvent.click(
      await screen.findByRole('button', { name: 'Manage views' }),
    );
    manager = await screen.findByRole('dialog');
    fireEvent.click(within(manager).getByRole('tab', { name: 'Wording' }));
    expect(within(manager).getByLabelText('Name of channel')).toHaveProperty(
      'value',
      '销售渠道',
    );
    const checkbox = within(manager).getByRole('checkbox', {
      name: 'Show channel',
    });
    expect(checkbox.getAttribute('aria-checked')).toBe('false');

    fireEvent.click(checkbox);
    fireEvent.click(
      within(manager).getByRole('button', { name: 'Save wording' }),
    );
    await waitFor(() =>
      expect(within(manager).getByRole('status').textContent).toBe(
        'Saved. Views opened from now on read the new words.',
      ),
    );
    const restoredSpec = set.mock.calls[1][1].fields?.channel;
    expect(restoredSpec).toStrictEqual({ ...saved, position: 0 });
    expect('hidden' in (restoredSpec as object)).toBe(false);
    const restoredField = (
      second.definitions.get(ID) as DataViewDefinition
    ).fields.find(f => f.name === 'channel');
    expect(restoredField).toMatchObject({
      name: 'channel',
      label: '销售渠道',
      operators: [FilterOperator.EQ, FilterOperator.IN],
    });
    expect(restoredField?.sortable).toBeUndefined();
    expect(restoredField?.options?.map(option => option.value)).toEqual([
      'online',
      'store',
    ]);
  });

  it('still reads legacy stored false as hidden and writes cleanly when unhidden (#8087)', async () => {
    const { engine, set } = await setup(true, {
      stored: {
        fields: {
          channel: false,
          city: { label: '城市', hidden: false },
        },
      },
    });
    expect(
      (engine.definitions.get(ID) as DataViewDefinition).fields.map(
        f => f.name,
      ),
    ).toEqual(['city', 'order_id']);

    fireEvent.click(
      await screen.findByRole('button', { name: 'Manage views' }),
    );
    const manager = await screen.findByRole('dialog');
    fireEvent.click(within(manager).getByRole('tab', { name: 'Wording' }));
    const checkbox = within(manager).getByRole('checkbox', {
      name: 'Show channel',
    });
    expect(checkbox.getAttribute('aria-checked')).toBe('false');

    // Unhide legacy false and save -> omits hidden cleanly, and explicit hidden: false is also stripped.
    fireEvent.click(checkbox);
    fireEvent.click(
      within(manager).getByRole('button', { name: 'Save wording' }),
    );
    await waitFor(() =>
      expect(within(manager).getByRole('status').textContent).toBe(
        'Saved. Views opened from now on read the new words.',
      ),
    );
    expect(set.mock.calls[0][1].fields).toStrictEqual({
      channel: { position: 0 },
      city: { label: '城市', position: 1 },
      order_id: { position: 2 },
    });
    expect(
      (engine.definitions.get(ID) as DataViewDefinition).fields.map(
        f => f.name,
      ),
    ).toEqual(['channel', 'city', 'order_id']);
  });

  /** `value` as PostgreSQL's `jsonb` answers it: an object's shorter keys first. */
  function jsonb<T>(value: T): T {
    if (typeof value !== 'object' || value === null || Array.isArray(value))
      return value;
    return Object.fromEntries(
      Object.entries(value)
        .sort(([a], [b]) => a.length - b.length || (a < b ? -1 : 1))
        .map(([key, member]) => [key, jsonb(member as unknown)]),
    ) as T;
  }

  it.each([
    ['a store that keeps the order of the keys', <T,>(value: T) => value],
    ['a store that orders the keys itself', jsonb],
  ])('keeps the order saved on %s (#10474)', async (_store, kept) => {
    let stored: StoredDatasetWording | undefined;
    /** Opens a page of its own, edits and saves; answers the order it opened with. */
    const visit = async (edit: (manager: HTMLElement) => void) => {
      const engine = new ViewEngine({
        resources: [],
        store: new MemoryViewStore({ permissions: permitting(true) }),
      });
      await new DatasetResources(engine, {
        catalogs: {
          list: () =>
            Promise.resolve({
              datasets: [{ context: 'analytics', dataset: 'order_wide' }],
            }),
          source: () => sourceOf(descriptor()),
          wordings: {
            list: () => Promise.resolve(new Map(stored && [[ID, stored]])),
            set: (_dataset, wording, revision) => {
              const next = String(Number(revision) + 1);
              stored = { wording: kept(wording), revision: next };
              return Promise.resolve(next);
            },
          },
        },
      }).refresh();
      const page = render(
        <DataWorkbench engine={engine} definitionId={ID} defaultSidebarOpen />,
      );
      fireEvent.click(
        await screen.findByRole('button', { name: 'Manage views' }),
      );
      const manager = await screen.findByRole('dialog');
      fireEvent.click(within(manager).getByRole('tab', { name: 'Wording' }));
      const listed = [
        ...manager.querySelectorAll('[data-slot="dataset-wording-field"] code'),
      ].map(name => name.textContent);
      const definition = engine.definitions.get(ID) as DataViewDefinition;
      edit(manager);
      fireEvent.click(
        within(manager).getByRole('button', { name: 'Save wording' }),
      );
      await waitFor(() =>
        expect(within(manager).getByRole('status').textContent).toBe(
          'Saved. Views opened from now on read the new words.',
        ),
      );
      page.unmount();
      return { listed, defined: definition.fields.map(field => field.name) };
    };

    const moveUp = (manager: HTMLElement, field: string) =>
      fireEvent.click(
        within(manager).getByRole('button', { name: `Move ${field} up` }),
      );
    const inOrder = (...names: string[]) => ({ listed: names, defined: names });
    await visit(manager => {
      moveUp(manager, 'channel');
      moveUp(manager, 'channel');
    });
    // Saving the title alone leaves the order as it was.
    expect(
      await visit(manager =>
        fireEvent.change(within(manager).getByLabelText('Title'), {
          target: { value: '订单' },
        }),
      ),
    ).toEqual(inOrder('channel', 'order_id', 'city'));
    // A field moved again takes its new place, not the one it was stored at.
    expect(await visit(manager => moveUp(manager, 'city'))).toEqual(
      inOrder('channel', 'order_id', 'city'),
    );
    expect(await visit(() => {})).toEqual(
      inOrder('channel', 'city', 'order_id'),
    );
  });

  it('reuses the same requestId when retrying failed wording and prevents overlapping saves (#9920)', async () => {
    const { set } = await setup(true);
    let rejectFirst!: (reason?: unknown) => void;
    set.mockImplementationOnce(
      () =>
        new Promise<string>((_resolve, reject) => {
          rejectFirst = reject;
        }),
    );

    fireEvent.click(
      await screen.findByRole('button', { name: 'Manage views' }),
    );
    const manager = await screen.findByRole('dialog');
    fireEvent.click(within(manager).getByRole('tab', { name: 'Wording' }));

    fireEvent.change(within(manager).getByLabelText('Title'), {
      target: { value: 'Orders V2' },
    });
    const form = manager.querySelector(
      '[data-slot="dataset-wording"]',
    ) as HTMLFormElement;
    // Submit twice while the first save is still in flight — must not overlap.
    fireEvent.submit(form);
    fireEvent.submit(form);
    expect(set).toHaveBeenCalledTimes(1);
    const requestIdAt = (index: number) =>
      (
        (set.mock.calls[index] as unknown[] | undefined)?.[3] as
          { requestId?: string } | undefined
      )?.requestId;
    const firstRequestId = requestIdAt(0);
    expect(typeof firstRequestId).toBe('string');

    rejectFirst(new Error('network lost'));
    await waitFor(() =>
      expect(within(manager).getByRole('status').textContent).toBe(
        'The wording could not be saved. Try again.',
      ),
    );

    // Retrying the exact same wording sends the exact same requestId.
    fireEvent.click(
      within(manager).getByRole('button', { name: 'Save wording' }),
    );
    await waitFor(() =>
      expect(within(manager).getByRole('status').textContent).toBe(
        'Saved. Views opened from now on read the new words.',
      ),
    );
    expect(set).toHaveBeenCalledTimes(2);
    expect(requestIdAt(1)).toBe(firstRequestId);

    // Editing after a successful save mints a fresh requestId.
    fireEvent.change(within(manager).getByLabelText('Title'), {
      target: { value: 'Orders V3' },
    });
    fireEvent.click(
      within(manager).getByRole('button', { name: 'Save wording' }),
    );
    await waitFor(() => expect(set).toHaveBeenCalledTimes(3));
    expect(requestIdAt(2)).not.toBe(firstRequestId);
  });

  it('keeps unsaved edits across tab switches and hides Saved when edited mid-save (#9920)', async () => {
    const { set } = await setup(true);
    let resolveSave!: (revision: string) => void;
    set.mockImplementationOnce(
      () =>
        new Promise<string>(resolve => {
          resolveSave = resolve;
        }),
    );

    fireEvent.click(
      await screen.findByRole('button', { name: 'Manage views' }),
    );
    const manager = await screen.findByRole('dialog');
    fireEvent.click(within(manager).getByRole('tab', { name: 'Wording' }));

    fireEvent.change(within(manager).getByLabelText('Title'), {
      target: { value: 'Draft Title' },
    });
    // Switch to Views tab and back — unsaved edits must stay intact.
    fireEvent.click(within(manager).getByRole('tab', { name: 'Views' }));
    fireEvent.click(within(manager).getByRole('tab', { name: 'Wording' }));
    expect(
      (within(manager).getByLabelText('Title') as HTMLInputElement).value,
    ).toBe('Draft Title');

    // Start saving, then edit the box before the save lands — "Saved." must not appear.
    fireEvent.click(
      within(manager).getByRole('button', { name: 'Save wording' }),
    );
    expect(set).toHaveBeenCalledTimes(1);
    fireEvent.change(within(manager).getByLabelText('Title'), {
      target: { value: 'Newer Draft Title' },
    });
    resolveSave('1');

    await waitFor(() =>
      expect(
        (
          within(manager).getByRole('button', {
            name: 'Save wording',
          }) as HTMLButtonElement
        ).disabled,
      ).toBe(false),
    );
    expect(within(manager).getByRole('status').textContent).toBe('');
  });
});
