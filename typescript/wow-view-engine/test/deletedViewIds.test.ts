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
 * A deleted view's id is never another view's (#10465). A board's panels and
 * the preferences keep the id of a view that is deleted, on purpose: the
 * panel says its view is gone, and the default falls back to the first of
 * the list. A store that gave the id to the next view would have both show
 * that one, with nothing saying so.
 */

import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import {
  localStorageSnapshot,
  localViewStore,
  MemoryViewStore,
  ViewEngine,
  type ViewInstance,
  type ViewStore,
} from '../src/index.js';
import {
  dashboardConfig,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';

const KEY = 'host:views';

type NewView = Omit<ViewInstance, 'id' | 'revision'>;

const view = (title: string): NewView => ({
  definitionId: 'orders',
  title,
  scope: 'personal',
  config: recordConfig(),
});

/** A board whose one panel shows the view `instanceId`. */
const boardOf = (instanceId: string): NewView => ({
  definitionId: 'overview',
  title: 'Board',
  scope: 'personal',
  config: dashboardConfig({
    panels: [
      {
        id: 'panel',
        kind: 'view',
        instanceId,
        bindings: [],
        layout: { x: 0, y: 0, w: 6, h: 4 },
      },
    ],
  }),
});

/** The view and its board under numbers, as a seed or a document kept by an earlier release holds them. */
const NUMBERED: ViewInstance[] = [
  { ...view('Named'), id: 'orders-1', revision: '1' },
  { ...boardOf('orders-1'), id: 'overview-1', revision: '1' },
];

/** The store as each page load opens it, and the one the next view is saved in. */
interface Page {
  open(): ViewStore;
  saver(): ViewStore;
}

const overLocalStorage = (instances?: ViewInstance[]) => () =>
  new MemoryViewStore({
    instances,
    snapshot: localStorageSnapshot(KEY, { events: null }),
  });

const PLACES: [string, (instances?: ViewInstance[]) => Page][] = [
  [
    'a store over localStorageSnapshot, on the next page load',
    instances => {
      const open = overLocalStorage(instances);
      return { open, saver: open };
    },
  ],
  [
    'a store over localStorageSnapshot, in a tab that never saw the view',
    instances => {
      const open = overLocalStorage(instances);
      const tab = overLocalStorage()();
      return { open, saver: () => tab };
    },
  ],
  [
    'localViewStore, on the next page load',
    instances => {
      const open = () => localViewStore('host', { instances, events: null });
      return { open, saver: open };
    },
  ],
  [
    'a store that keeps its views in memory alone',
    instances => {
      const store = new MemoryViewStore({ instances });
      return { open: () => store, saver: () => store };
    },
  ],
];

const VIEWS: [string, ViewInstance[] | undefined][] = [
  ['saved through the store', undefined],
  ['it was handed under a number', NUMBERED],
];

beforeEach(() => localStorage.clear());
afterEach(() => localStorage.clear());

let writes = 0;
const write = () => ({ requestId: `write-${(writes += 1)}` });

describe.each(PLACES)('%s', (_, place) => {
  it.each(VIEWS)(
    'gives the id of a deleted view %s to no other',
    async (_views, instances) => {
      const { open, saver } = place(instances);
      const first = open();
      const named =
        instances?.[0] ?? (await first.create(view('Named'), write()));
      const board =
        instances?.[1] ?? (await first.create(boardOf(named.id), write()));
      await first.setPreferences(
        'orders',
        { order: [], defaultInstanceId: named.id, revision: '0' },
        write(),
      );

      await open().delete(named.id, named.revision, write());
      const next = await saver().create(view('Next'), write());

      const engine = new ViewEngine({
        resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
          testSource(),
        ),
        store: open(),
        environment: testEnvironment().environment,
      });
      const opened = await engine.open(board.id);
      await nextTask();
      if (opened.kind !== 'dashboard')
        throw new Error(`expected a dashboard, got ${opened.kind}`);
      const [panel] = opened.getSnapshot().panels;
      const { items } = await engine.list('orders');
      expect({
        listed: items.map(item => item.title),
        reused: next.id === named.id,
        panel: panel.issues.map(issue => issue.code),
        panelRuns: panel.runtime !== null,
        opensByDefault: engine.resolveDefault(
          items,
          await engine.preferences('orders'),
        ),
      }).toEqual({
        listed: ['All orders', 'Next'],
        reused: false,
        panel: ['dashboard.panel.unavailable'],
        panelRuns: false,
        opensByDefault: 'system:orders:all',
      });
    },
  );
});
