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

/*
 * A board, or a data view, that takes the store's state whole — 「重新载入」
 * on a save conflict, 放进仪表盘 on a board open and clean here — shows
 * what it took (#9067). The data view's half is in `autoApply.test.ts`.
 */

import { FilterOperator, type PagedQuery } from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  type DashboardViewConfig,
  type FilterTree,
  type Issue,
  type ViewInstance,
  type ViewSource,
} from '../src/index.js';
import {
  blocksBoard,
  DashboardViewRuntime,
} from '../src/runtime/dashboardRuntime.js';
import { NO_HISTORY } from '../src/runtime/dashboard/history.js';
import {
  dashboardConfig,
  deferred,
  mine,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';
import { panel, pending } from './fixtures/dashboard.js';

/** A board whose one panel carries the global `region` onto `warehouse`. */
function boundConfig(
  overrides: Partial<DashboardViewConfig> = {},
): DashboardViewConfig {
  return dashboardConfig({
    fields: [{ name: 'region', label: 'Region', kind: 'string' }],
    fixed: {
      op: 'and',
      children: [{ field: 'region', operator: FilterOperator.NE, value: 'CN' }],
    },
    panels: [
      panel({
        bindings: [{ dashboardField: 'region', panelField: 'warehouse' }],
      }),
    ],
    ...overrides,
  });
}

function harness(instances: ViewInstance[] = [pending]) {
  const source = testSource();
  const store = new MemoryViewStore({ instances });
  const engine = new ViewEngine({
    resources: resourcesOf(
      [ordersDefinition(), overviewDefinition()],
      () => source,
    ),
    store,
    environment: testEnvironment().environment,
  });
  return {
    engine,
    store,
    source,
    /** A personal board saved with `config`, opened and settled. */
    async open(config = boundConfig()): Promise<DashboardViewRuntime> {
      const instance = await store.create(
        {
          definitionId: 'overview',
          title: 'Overview',
          scope: 'personal',
          config,
        },
        { requestId: 'r' },
      );
      const runtime = await engine.open(instance.id);
      await nextTask();
      if (!(runtime instanceof DashboardViewRuntime))
        throw new Error(`expected a dashboard, got ${runtime.kind}`);
      return runtime;
    },
  };
}

/** Every paged query the source was asked for, newest last. */
function pagedQueries(source: ViewSource): PagedQuery[] {
  return vi.mocked(source.paged).mock.calls.map(call => call[0] as PagedQuery);
}

function lastQuery(source: ViewSource): PagedQuery {
  const queries = pagedQueries(source);
  return queries[queries.length - 1];
}

function codes(issues: readonly Issue[]): string[] {
  return issues.map(found => found.code);
}

/** Panel ids in order, of a config or of the panels on screen. */
function idsOf(panels: readonly { id: string }[]): string[] {
  return panels.map(entry => entry.id);
}

/** The board as the store holds it, with `changes` over it: another writer's revision. */
function revisionOf(
  runtime: DashboardViewRuntime,
  changes: Partial<ViewInstance>,
): ViewInstance {
  const saved = runtime.getSnapshot().saved;
  if (!saved) throw new Error('expected a saved board');
  return { ...saved, revision: '9', ...changes };
}

describe('DashboardViewRuntime adopting the stored board (#9067)', () => {
  it('shows the panel 放进仪表盘 added to a board open and clean here', async () => {
    const board = harness([pending, mine]);
    const runtime = await board.open(dashboardConfig({ panels: [panel()] }));
    const boardId = runtime.getSnapshot().saved!.id;

    const saved = await board.engine.addToDashboard(boardId, mine.id);
    await runtime.ready();
    await nextTask();

    const config = saved.config as DashboardViewConfig;
    const added = config.panels[config.panels.length - 1];
    const state = runtime.getSnapshot();
    expect(state.dirty).toBe(false);
    expect(idsOf(state.applied.panels)).toEqual(idsOf(config.panels));
    expect(state.panels.find(entry => entry.id === added.id)?.runtime).not.toBe(
      null,
    );
  });

  it('applies the adopted config with the draft, as one state, and starts no history', async () => {
    const board = harness();
    const runtime = await board.open(dashboardConfig({ panels: [panel()] }));
    runtime.setBuilding(true);
    runtime.renamePanel('orders', 'Mine');
    expect(runtime.getSnapshot().history).not.toEqual(NO_HISTORY);
    const seen: DashboardViewConfig[] = [];
    runtime.subscribe(() => {
      const { draft, applied } = runtime.getSnapshot();
      if (draft !== applied) seen.push(draft);
    });

    runtime.adoptSaved(
      revisionOf(runtime, {
        config: dashboardConfig({
          panels: [panel(), panel({ id: 'theirs' })],
        }),
      }),
    );
    await runtime.ready();
    await nextTask();

    const state = runtime.getSnapshot();
    expect(state.dirty).toBe(false);
    expect(state.history).toEqual(NO_HISTORY);
    expect(state.building).toBe(true);
    expect(idsOf(state.draft.panels)).toEqual(['orders', 'theirs']);
    expect(state.applied).toBe(state.draft);
    expect(idsOf(state.panels)).toEqual(['orders', 'theirs']);
    expect(state.panels.every(entry => entry.runtime !== null)).toBe(true);
    // No subscriber ever saw a draft the screen did not show.
    expect(seen).toEqual([]);
  });

  it('shows the server’s board once a save conflict is answered 重新载入', async () => {
    const board = harness();
    const runtime = await board.open(dashboardConfig({ panels: [panel()] }));
    runtime.setBuilding(true);
    runtime.renamePanel('orders', 'Mine');
    runtime.setBuilding(false);
    const saved = runtime.getSnapshot().saved!;
    await board.store.save(
      saved.id,
      dashboardConfig({ panels: [panel(), panel({ id: 'theirs' })] }),
      saved.revision,
      { requestId: 'theirs' },
    );

    expect(await board.engine.save(runtime).catch(() => null)).toBeNull();
    expect(runtime.getSnapshot().write?.kind).toBe('conflict');
    expect(
      await board.engine.resolveConflict(runtime, 'reload'),
    ).not.toBeNull();
    await runtime.ready();
    await nextTask();

    const state = runtime.getSnapshot();
    expect(state.dirty).toBe(false);
    expect(state.write).toBeNull();
    expect(idsOf(state.applied.panels)).toEqual(['orders', 'theirs']);
    expect(idsOf(state.panels)).toEqual(['orders', 'theirs']);
  });

  it('keeps an open clean board’s own pending write when 放进仪表盘 confirms (#9133)', async () => {
    const board = harness([pending, mine]);
    const runtime = await board.open(dashboardConfig({ panels: [panel()] }));
    const saved = runtime.getSnapshot().saved!;

    // Simulate a rename conflict on the clean open board while the store stays
    // writable at the board's revision (e.g. conflict or rejected outcome).
    const rename = vi
      .spyOn(board.store, 'rename')
      .mockRejectedValueOnce(
        new ViewStoreError('CONFLICT', 'conflict', { instance: saved }),
      );
    expect(
      await board.engine.rename(saved.id, 'Mine').catch(() => null),
    ).toBeNull();
    rename.mockRestore();

    const conflict = runtime.getSnapshot().write;
    expect(conflict?.kind).toBe('conflict');
    expect(board.engine.pendingWrites().has(conflict!.requestId)).toBe(true);

    // Confirming 放进仪表盘 adopts the new panel on the clean board without
    // wiping the board's own unsettled write outcome.
    await board.engine.addToDashboard(saved.id, mine.id);
    await runtime.ready();
    await nextTask();

    const after = runtime.getSnapshot();
    expect(after.dirty).toBe(false);
    expect(after.applied.panels).toHaveLength(2);
    expect(after.write).toEqual(conflict);
    expect(board.engine.pendingWrites().has(conflict!.requestId)).toBe(true);

    // Recovery actions on the board still settle the ledger entry cleanly.
    board.engine.abandonWrite(runtime);
    expect(runtime.getSnapshot().write).toBeNull();
    expect(board.engine.pendingWrites().size).toBe(0);
  });

  it('shows the first tab when the tab on screen is gone from the adopted board', async () => {
    const board = harness();
    const tabs = [
      { id: 'a', title: 'A' },
      { id: 'b', title: 'B' },
    ];
    const runtime = await board.open(
      dashboardConfig({
        tabs,
        panels: [panel({ tab: 'a' }), panel({ id: 'second', tab: 'b' })],
      }),
    );
    runtime.showTab('b');
    expect(runtime.getSnapshot().tab).toBe('b');

    runtime.adoptSaved(
      revisionOf(runtime, {
        config: dashboardConfig({
          tabs: [tabs[0]],
          panels: [panel({ tab: 'a' })],
        }),
      }),
    );

    expect(runtime.getSnapshot().tab).toBe('a');
    expect(runtime.getSnapshot().panels[0].runtime).not.toBeNull();
  });

  it('disposes the child of a panel the adopted board dropped, whose answer then lands nowhere', async () => {
    const board = harness();
    const runtime = await board.open(
      dashboardConfig({ panels: [panel(), panel({ id: 'dropped' })] }),
    );
    const dropped = runtime.getSnapshot().panels[1].runtime!;
    const real = vi.mocked(board.source.paged).getMockImplementation()!;
    const gate = deferred<void>();
    vi.mocked(board.source.paged).mockImplementation(async query => {
      await gate.promise;
      return real(query);
    });
    runtime.refresh();
    expect(dropped.getSnapshot().query.status).toBe('loading');

    runtime.adoptSaved(
      revisionOf(runtime, { config: dashboardConfig({ panels: [panel()] }) }),
    );
    gate.resolve();
    await nextTask();
    await nextTask();

    expect(dropped.disposed).toBe(true);
    expect(dropped.getSnapshot().query.status).toBe('loading');
    expect(idsOf(runtime.getSnapshot().panels)).toEqual(['orders']);
  });

  it('runs a kept panel whose question changed once, in the same child', async () => {
    const board = harness();
    const runtime = await board.open();
    const child = runtime.getSnapshot().panels[0].runtime;
    const before = pagedQueries(board.source).length;
    const fixed: FilterTree = {
      op: 'and',
      children: [{ field: 'region', operator: FilterOperator.NE, value: 'US' }],
    };

    runtime.adoptSaved(revisionOf(runtime, { config: boundConfig({ fixed }) }));
    await runtime.ready();
    await nextTask();

    expect(runtime.getSnapshot().panels[0].runtime).toBe(child);
    expect(pagedQueries(board.source).length).toBe(before + 1);
    expect(JSON.stringify(lastQuery(board.source))).toContain('"US"');
  });

  it('shows a board that does not admit here as opening it would: its panels, none running', async () => {
    const board = harness();
    const runtime = await board.open(dashboardConfig({ panels: [panel()] }));
    const child = runtime.getSnapshot().panels[0].runtime;

    runtime.adoptSaved(
      revisionOf(runtime, {
        config: dashboardConfig({
          refresh: { interval: -1 },
          panels: [panel(), panel({ id: 'theirs' })],
        }),
      }),
    );
    await runtime.ready();
    await nextTask();

    const state = runtime.getSnapshot();
    expect(blocksBoard(state.issues)).toBe(true);
    expect(state.applied).toBe(state.draft);
    expect(idsOf(state.panels)).toEqual(['orders', 'theirs']);
    expect(state.panels.map(entry => entry.runtime)).toEqual([null, null]);
    expect(child?.disposed).toBe(true);
  });

  it('judges the adopted board’s panels at the audience it was saved in', async () => {
    const board = harness([{ ...pending, scope: 'personal' }]);
    const runtime = await board.open(dashboardConfig({ panels: [panel()] }));
    expect(runtime.getSnapshot().panels[0].issues).toEqual([]);

    runtime.adoptSaved(
      revisionOf(runtime, {
        scope: 'shared',
        config: dashboardConfig({ panels: [panel()] }),
      }),
    );

    const state = runtime.getSnapshot();
    expect(state.scope).toBe('shared');
    expect(codes(state.panels[0].issues)).toContain(
      'dashboard.panel.scope-too-narrow',
    );
  });

  it('brings panels in line when a board’s audience moves elsewhere (#9132)', async () => {
    const board = harness([{ ...pending, scope: 'personal' }]);
    const runtime = await board.open(dashboardConfig({ panels: [panel()] }));
    const child = runtime.panelRuntime('orders');
    expect(child).not.toBeNull();
    expect(runtime.getSnapshot().panels[0].issues).toEqual([]);

    // Moving the board to shared from elsewhere (e.g. changeAudience in the
    // list) re-judges both the board and its panels in the same change.
    runtime.moveBaseline(
      revisionOf(runtime, {
        scope: 'shared',
        config: dashboardConfig({ panels: [panel()] }),
      }),
    );

    const shared = runtime.getSnapshot();
    expect(shared.scope).toBe('shared');
    expect(codes(shared.issues)).toContain('dashboard.panel.scope-too-narrow');
    expect(codes(shared.panels[0].issues)).toContain(
      'dashboard.panel.scope-too-narrow',
    );
    // Warning only (D22 B): the author's panel keeps running while carrying the finding.
    expect(shared.panels[0].runtime).toBe(child);
    expect(child?.disposed).toBe(false);

    // Moving back to personal clears the panel finding in the same change.
    runtime.moveBaseline(
      revisionOf(runtime, {
        revision: '3',
        scope: 'personal',
        config: dashboardConfig({ panels: [panel()] }),
      }),
    );

    const personal = runtime.getSnapshot();
    expect(personal.scope).toBe('personal');
    expect(personal.issues).toEqual([]);
    expect(personal.panels[0].issues).toEqual([]);
    expect(personal.panels[0].runtime).toBe(child);
  });

  it('adopts nothing once disposed', async () => {
    const board = harness();
    const runtime = await board.open(dashboardConfig({ panels: [panel()] }));
    const before = runtime.getSnapshot();
    runtime.dispose();
    const asked = vi.spyOn(board.store, 'get');

    // A board naming a view this one never loaded: nothing goes to fetch it.
    runtime.adoptSaved(
      revisionOf(runtime, {
        config: dashboardConfig({
          panels: [panel({ id: 'theirs', instanceId: 'shipped' })],
        }),
      }),
    );

    const after = runtime.getSnapshot();
    expect(after.draft).toBe(before.draft);
    expect(after.applied).toBe(before.applied);
    expect(after.saved).toBe(before.saved);
    expect(asked).not.toHaveBeenCalled();
  });
});
