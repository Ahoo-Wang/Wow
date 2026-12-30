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
 * Every write of a config into a stored system board asks the system-board
 * rule (D81) at the scope of the board it writes, whatever runtime it goes
 * out through — a panel added from the manager goes out through none — and
 * the refusal names each panel by its own view (#8071).
 */

import { describe, expect, it, vi } from 'vitest';
import {
  isViewWriteError,
  MemoryViewStore,
  ViewEngine,
  type DashboardViewConfig,
  type Issue,
  type ViewInstance,
  type ViewPermissions,
} from '../src/index.js';
import { en, formatIssue, zhCN } from '../src/ui/index.js';
import type { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
import { requireSystemPanels } from '../src/runtime/publish.js';
import {
  WriteLedger,
  type WriteLedgerHost,
} from '../src/runtime/writeLedger.js';
import type { ViewStore } from '../src/store/ViewStore.js';
import {
  dashboardConfig,
  deferred,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  resourcesOf,
  testSource,
} from './fixtures.js';

const ADMIN = (): ViewPermissions => ({
  createPersonal: true,
  createShared: true,
  reorder: true,
  setDefault: true,
  editSystem: true,
  instance: () => ({ save: true, rename: true, delete: true }),
});

const view = (
  id: string,
  title: string,
  scope: ViewInstance['scope'],
): ViewInstance => ({
  id,
  definitionId: 'orders',
  title,
  scope,
  revision: '1',
  config: recordConfig(),
  // A system view the store keeps, and so one it can write and delete.
  ...(scope === 'system' ? { stored: true as const } : {}),
});

const SYSTEM_ORDERS = view('sys-orders', 'Every order', 'system');
const SYSTEM_RETURNS = view('sys-returns', 'All returns', 'system');
const TEAM_ORDERS = view('team-orders', 'Team orders', 'shared');

const viewPanel = (
  id: string,
  instanceId: unknown,
  extra: Record<string, unknown> = {},
) => ({
  id,
  kind: 'view',
  instanceId,
  bindings: [],
  layout: { x: 0, y: 0, w: 12, h: 4 },
  ...extra,
});

/**
 * An engine over a store seeded with the board `board-1` at `scope`. The
 * seed path asks nothing of a board, as one written through an older
 * release's hole arrives.
 */
function boardAt(
  scope: ViewInstance['scope'],
  panels: unknown[] = [viewPanel('p1', 'sys-orders', { title: 'Totals' })],
) {
  const board: ViewInstance = {
    id: 'board-1',
    definitionId: 'overview',
    title: 'Ops',
    scope,
    revision: '1',
    config: dashboardConfig({ panels: panels as never }),
    ...(scope === 'system' ? { stored: true as const } : {}),
  };
  const store = new MemoryViewStore({
    instances: [SYSTEM_ORDERS, SYSTEM_RETURNS, TEAM_ORDERS, board],
    permissions: ADMIN,
  });
  const engine = new ViewEngine({
    resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
      testSource(),
    ),
    store,
  });
  return { engine, store };
}

const failureOf = (promise: Promise<unknown>) =>
  promise.then(
    () => null,
    (error: unknown) => error,
  );

const panelsOf = (instance: ViewInstance) =>
  (instance.config as DashboardViewConfig).panels;

/** What the admin reads: the refusal's code and its sentence. */
function said(refusal: unknown) {
  const issue = (refusal as { issue?: Issue } | null)?.issue;
  return issue && { code: issue.code, text: formatIssue(en, issue) };
}

const NON_SYSTEM =
  'These panels reference views that are not system views; publish those as system views first: ';

describe('放进仪表盘 into a stored system board asks the system-board rule (#8071)', () => {
  it('refuses a shared view, naming the panel by the view it shows, and writes nothing', async () => {
    const { engine, store } = boardAt('system');
    const save = vi.spyOn(store, 'save');

    const refusal = await failureOf(
      engine.addToDashboard('board-1', 'team-orders'),
    );

    expect(said(refusal)).toEqual({
      code: 'dashboard.system.non-system-panels',
      text: `${NON_SYSTEM}Team orders`,
    });
    expect(save).not.toHaveBeenCalled();
    expect(panelsOf(await store.get('board-1'))).toHaveLength(1);
  });

  it.each([
    ['declared, by that view’s title', 'system:orders:all', 'All orders'],
    [
      'no longer declared, by its reading-order place',
      'system:orders:gone',
      'Panel 1',
    ],
  ])(
    'names an untitled panel showing a code-declared view %s',
    async (_name, shown, name) => {
      const { engine } = boardAt('system', [
        viewPanel('p1', shown, {
          click: { kind: 'view', instanceId: 'team-orders' },
        }),
      ]);
      const refusal = await failureOf(
        engine.addToDashboard('board-1', 'sys-returns'),
      );
      expect(said(refusal)).toEqual({
        code: 'dashboard.system.non-system-panels',
        text: `${NON_SYSTEM}${name}`,
      });
    },
  );

  it.each([
    ['one its definition no longer declares', 'system:orders:gone'],
    ['a malformed one', 'system:orders'],
  ])(
    'counts a panel showing a code-declared view, %s, as a system view, asking the store nothing of it',
    async (_name, shown) => {
      const { engine, store } = boardAt('system', [viewPanel('p1', shown)]);
      const get = vi.spyOn(store, 'get');
      const saved = await engine.addToDashboard('board-1', 'sys-returns');
      expect(panelsOf(saved)).toHaveLength(2);
      expect(get.mock.calls.map(([id]) => id)).not.toContain(shown);
    },
  );

  it('still adds a system view to a system board', async () => {
    const { engine } = boardAt('system');
    const saved = await engine.addToDashboard('board-1', 'sys-returns');
    expect(panelsOf(saved)).toHaveLength(2);
  });

  it('still adds a shared view to a shared board, which the rule lets pass', async () => {
    const { engine } = boardAt('shared');
    const saved = await engine.addToDashboard('board-1', 'team-orders');
    expect(panelsOf(saved)).toHaveLength(2);
  });

  it('asks the rule again of an overwrite, at the board’s scope', async () => {
    const { engine, store } = boardAt('system', [
      viewPanel('p1', 'sys-orders', { title: 'Totals' }),
      viewPanel('p2', 'sys-returns', { title: 'Returns' }),
    ]);
    // The list read the board at its first revision; another writer moved
    // it on, so the add meets a newer version.
    await engine.list('overview');
    const stored = await store.get('board-1');
    await store.save('board-1', stored.config, stored.revision, {
      requestId: 'elsewhere',
    });

    const conflict = await failureOf(
      engine.addToDashboard('board-1', 'sys-orders'),
    );
    if (!isViewWriteError(conflict) || conflict.state.kind !== 'conflict')
      throw new Error('expected a conflict');
    // While the reader chose, a view a panel shows stopped being readable.
    await engine.delete('sys-returns');

    const refusal = await failureOf(
      engine.resolveConflict(conflict.handle, 'overwrite'),
    );
    expect(said(refusal)).toEqual({
      code: 'dashboard.system.non-system-panels',
      text: `${NON_SYSTEM}Returns`,
    });
    expect(panelsOf(await store.get('board-1'))).toHaveLength(2);
  });

  it('overwrites a shared board’s add as its own scope, not as a system board’s', async () => {
    const { engine, store } = boardAt('shared', [
      viewPanel('p1', 'team-orders', { title: 'Team' }),
    ]);
    await engine.list('overview');
    const stored = await store.get('board-1');
    await store.save('board-1', stored.config, stored.revision, {
      requestId: 'elsewhere',
    });

    const conflict = await failureOf(
      engine.addToDashboard('board-1', 'team-orders'),
    );
    if (!isViewWriteError(conflict)) throw new Error('expected a conflict');

    const saved = (await engine.resolveConflict(
      conflict.handle,
      'overwrite',
    )) as ViewInstance;
    expect(panelsOf(saved)).toHaveLength(2);
  });

  it('holds the in-flight lock across requireSystemPanels so overlapping creates cannot duplicate a system board', async () => {
    const { engine, store } = boardAt('shared');
    const get = store.get.bind(store);
    const entered = deferred<void>();
    const slow = deferred<ViewInstance>();
    let ordersReads = 0;
    vi.spyOn(store, 'get').mockImplementation(async (id, options) => {
      if (id === 'sys-orders' && ++ordersReads === 1) {
        entered.resolve();
        return slow.promise;
      }
      return get(id, options);
    });
    const create = vi.spyOn(store, 'create');

    const first = engine.publishAsSystem('board-1');
    await entered.promise;
    const second = failureOf(engine.publishAsSystem('board-1'));
    expect(said(await second)?.code).toBe('view.write.in-flight');

    slow.resolve(await get('sys-orders'));
    await expect(first).resolves.toMatchObject({ scope: 'system' });
    expect(create).toHaveBeenCalledTimes(1);
  });

  it('decides between two adds to one system board without letting the second race past the first’s panel check', async () => {
    const { engine, store } = boardAt('system');
    // The first add's read of the view it adds, made again by the rule, is
    // slow; the second's is not.
    const entered = deferred<void>();
    const slow = deferred<ViewInstance>();
    const get = store.get.bind(store);
    let returnsReads = 0;
    vi.spyOn(store, 'get').mockImplementation(async (id, options) => {
      if (id === 'sys-returns' && ++returnsReads === 2) {
        entered.resolve();
        return slow.promise;
      }
      return get(id, options);
    });

    const first = engine.addToDashboard('board-1', 'sys-returns');
    await entered.promise;
    const second = failureOf(engine.addToDashboard('board-1', 'sys-orders'));

    expect(said(await second)?.code).toBe('view.write.in-flight');
    slow.resolve(await get('sys-returns'));
    const landed = await first;
    expect(
      panelsOf(landed).map(panel => 'instanceId' in panel && panel.instanceId),
    ).toEqual(['sys-orders', 'sys-returns']);
    expect(panelsOf(await get('board-1'))).toHaveLength(2);
  });
});

describe('a stored system board that already holds a non-system panel (#8071)', () => {
  const holding = () =>
    boardAt('system', [
      viewPanel('p1', 'sys-orders', { title: 'Totals' }),
      viewPanel('p2', 'team-orders', { title: 'Team panel' }),
    ]);

  it('refuses a system view added to it, naming the panel already there', async () => {
    const { engine, store } = holding();
    const save = vi.spyOn(store, 'save');

    const refusal = await failureOf(
      engine.addToDashboard('board-1', 'sys-returns'),
    );

    expect(said(refusal)).toEqual({
      code: 'dashboard.system.non-system-panels',
      text: `${NON_SYSTEM}Team panel`,
    });
    expect(save).not.toHaveBeenCalled();
  });

  it('opens, refuses its own save naming that panel, and takes the add once it is out', async () => {
    const { engine } = holding();
    const runtime = (await engine.open('board-1')) as DashboardViewRuntime;
    await runtime.ready();
    const refusal = await failureOf(engine.save(runtime));
    expect(said(refusal)).toEqual({
      code: 'dashboard.system.non-system-panels',
      text: `${NON_SYSTEM}Team panel`,
    });

    runtime.setBuilding(true);
    runtime.removePanel('p2');
    runtime.apply();
    await expect(engine.save(runtime)).resolves.toMatchObject({
      scope: 'system',
    });
    runtime.dispose();
    const saved = await engine.addToDashboard('board-1', 'sys-returns');
    expect(panelsOf(saved)).toHaveLength(2);
  });
});

describe('the system-board rule names each panel by its own view (#8071)', () => {
  const references = async (id: string) =>
    ({
      'team-orders': { scope: 'shared' as const, title: 'Team orders' },
      'sys-orders': { scope: 'system' as const, title: 'All orders' },
    })[id];

  const named = (panels: unknown[]) =>
    requireSystemPanels(
      dashboardConfig({ panels: panels as never }),
      references,
      'system',
    ).then(
      () => null,
      (error: unknown) => said(error)?.text,
    );

  it.each([
    [
      'shows no saved view and opens a shared one',
      viewPanel('p1', 42, { opens: 'team-orders' }),
    ],
    [
      'shows a code-declared view nothing declares and opens a shared one',
      viewPanel('p1', 'system:orders:all', {
        click: { kind: 'view', instanceId: 'team-orders' },
      }),
    ],
    [
      'shows nothing and is pressed open onto a shared view',
      viewPanel('p1', '', {
        click: { kind: 'view', instanceId: 'team-orders' },
      }),
    ],
  ])(
    'names an untitled panel that %s by its reading-order place (#8150)',
    async (_name, panel) => {
      expect(await named([panel])).toBe(`${NON_SYSTEM}Panel 1`);
    },
  );

  it('counts untitled panels in reading order across all panels, matching panelName in EN and ZH (#8150)', async () => {
    const panels = [
      // Listed first in config, sits second in reading order (y = 4).
      viewPanel('p-bottom', 'system:orders:gone', {
        layout: { x: 0, y: 4, w: 12, h: 4 },
        click: { kind: 'view', instanceId: 'team-orders' },
      }),
      // Listed second in config, sits first in reading order (y = 0).
      {
        id: 'heading-top',
        kind: 'heading',
        content: 'Overview',
        layout: { x: 0, y: 0, w: 24, h: 2 },
      },
      // Sits third in reading order (y = 4, x = 12).
      viewPanel('p-right', 'team-orders', {
        title: 'Totals',
        layout: { x: 12, y: 4, w: 12, h: 4 },
      }),
    ];
    const refusal = await failureOf(
      requireSystemPanels(
        dashboardConfig({ panels: panels as never }),
        references,
        'system',
      ),
    );
    const issue = (refusal as { issue: Issue }).issue;
    expect(formatIssue(en, issue)).toBe(`${NON_SYSTEM}Panel 2 and Totals`);
    expect(formatIssue(zhCN, issue)).toBe(
      '这些面板引用了非系统视图，先把它们发布为系统视图：面板 2和Totals',
    );
  });

  it('handles a stored board with a missing layout without throwing (#8150)', async () => {
    const malformed = {
      id: 'p-no-layout',
      kind: 'view',
      instanceId: 'system:orders:gone',
      bindings: [],
      click: { kind: 'view', instanceId: 'team-orders' },
    };
    expect(await named([malformed])).toBe(`${NON_SYSTEM}Panel 1`);
  });

  it.each([
    ['empty', ''],
    ['a number', 42],
  ])(
    'names a panel whose title is %s by the view it shows',
    async (_name, title) => {
      expect(await named([viewPanel('p1', 'team-orders', { title })])).toBe(
        `${NON_SYSTEM}Team orders`,
      );
    },
  );

  it('lets pass a panel whose reference is empty and opens a system view', async () => {
    expect(
      await named([viewPanel('p1', '', { opens: 'sys-orders' })]),
    ).toBeNull();
  });

  it('still names an untitled panel by the shared view it shows', async () => {
    expect(
      await named([viewPanel('p1', 'team-orders', { opens: 'sys-orders' })]),
    ).toBe(`${NON_SYSTEM}Team orders`);
  });
});

describe('a save the ledger is given no scope for (#8071)', () => {
  function ledgerOver(until: () => Promise<void> = async () => {}) {
    const save = vi.fn(async () => ({
      ...TEAM_ORDERS,
      id: 'board-1',
      revision: '2',
    }));
    const host = {
      store: { save } as unknown as ViewStore,
      noteInstance: () => {},
      dropInstance: () => {},
      notePreferences: () => {},
      readPreferences: async () => {
        throw new Error('not read');
      },
      holders: () => [],
      noteChange: () => {},
      referenceOf: async (id: string) => {
        await until();
        return id === 'team-orders'
          ? { scope: 'shared' as const, title: 'Team orders' }
          : undefined;
      },
    } satisfies WriteLedgerHost;
    return { ledger: new WriteLedger(host), save };
  }
  const payload = {
    action: 'save' as const,
    id: 'board-1',
    revision: '1',
    config: dashboardConfig({
      panels: [viewPanel('p1', 'team-orders', { title: 'Team' })] as never,
    }),
  };

  it('asks it as a system board’s, so the rule is never skipped for want of one', async () => {
    const { ledger, save } = ledgerOver();
    const refusal = await failureOf(ledger.dispatch(payload, undefined));
    expect(said(refusal)).toEqual({
      code: 'dashboard.system.non-system-panels',
      text: `${NON_SYSTEM}Team`,
    });
    expect(save).not.toHaveBeenCalled();
  });

  it.each([
    ['refuses the board', 'team-orders'],
    ['lets the board pass', 'system:orders:all'],
  ])(
    'says that the caller changed while it was asked, where it %s',
    async (_name, shown) => {
      const go = deferred<void>();
      const { ledger, save } = ledgerOver(() => go.promise);
      const refused = failureOf(
        ledger.dispatch(
          {
            ...payload,
            config: dashboardConfig({
              panels: [viewPanel('p1', shown)] as never,
            }),
          },
          undefined,
        ),
      );
      ledger.forget();
      go.resolve();
      expect(await refused).toMatchObject({
        issue: { code: 'view.write.caller-changed' },
      });
      expect(save).not.toHaveBeenCalled();
    },
  );

  it('asks it at the scope it is given', async () => {
    const { ledger, save } = ledgerOver();
    await ledger.dispatch(payload, undefined, { scope: 'shared' });
    expect(save).toHaveBeenCalledTimes(1);
  });
});
