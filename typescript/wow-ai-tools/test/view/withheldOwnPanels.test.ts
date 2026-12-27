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
 * A panel whose own view holds a withheld condition, on a board whose
 * filters hold nothing withheld: what the tools say of it.
 */

import { describe, expect, it } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardViewConfig,
  type FilterNode,
  type RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  recordConfig,
} from '../fixtures.js';
import {
  is,
  openBoard,
  orders,
  PHONE,
  toolsOver,
} from './withheldOrdersFixture.js';

const pii = { level: 'pii', comparable: true } as const;
/** Orders whose system view `calls` reads the calls to one withheld number. */
const definition = () => {
  const base = orders({ sensitivity: pii });
  return orders(
    { sensitivity: pii },
    {
      views: [
        ...(base.views ?? []),
        {
          id: 'calls',
          title: 'Calls',
          config: recordConfig({ filter: is('contact', PHONE) } as never),
        },
      ],
    },
  );
};
const at = (id: string) => ({ x: 0, y: Number(id.slice(1)) * 4, w: 6, h: 4 });
/** An analysis the board owns, narrowed to the withheld number. */
const owned = (id: string, more: object = {}) => ({
  id,
  kind: 'view',
  owned: {
    definitionId: 'orders',
    config: analysisConfig({ filter: is('contact', PHONE) } as never),
  },
  bindings: [],
  layout: at(id),
  ...more,
});
const calls = (id: string, more: object = {}) => ({
  id,
  kind: 'view',
  instanceId: 'system:orders:calls',
  bindings: [],
  layout: at(id),
  ...more,
});
const board = (panels: unknown[], more: object = {}) =>
  ({
    fields: [],
    fixed: { op: 'and', children: [] as FilterNode[] },
    panels,
    ...more,
  }) as unknown as Partial<DashboardViewConfig>;

describe('a panel whose own view holds a withheld condition', () => {
  it('hands on no failure of a source that repeats its query', async () => {
    const { runtime, call } = await openBoard(
      board([owned('p1'), calls('p2')]),
      definition(),
    );
    runtime.apply();
    for (const id of ['p1', 'p2']) {
      await expect
        .poll(() => runtime.panelRuntime(id)?.getSnapshot().query.status, {
          timeout: 2_000,
        })
        .toBe('success');
    }
    runtime.panelRuntime('p1')!.valueCandidates = field => ({
      field,
      search: () => Promise.reject(new Error(`no: ${PHONE}`)),
    });
    (runtime.panelRuntime('p2') as RecordViewRuntime).exportRows = () =>
      Promise.reject(new Error(`no: ${PHONE}`));
    const answers = [
      await call('field_lookup_values', {
        panelId: 'p1',
        field: 'status',
        mode: 'value_candidates',
      }),
      await call('view_explore', { action: 'export_csv', panelId: 'p2' }),
    ];
    expect(answers).toMatchObject([
      { ok: false, code: 'failed' },
      { ok: false, code: 'failed' },
    ]);
    expect(JSON.stringify(answers)).not.toContain(PHONE);
  });
});

describe('the title of a panel whose view is not running', () => {
  it('says no value its own view holds', async () => {
    const tabs = [
      { id: 't1', title: 'One' },
      { id: 't2', title: 'Two' },
    ];
    const { runtime, call } = await openBoard(
      board(
        [
          owned('p1', { tab: 't1' }),
          owned('p2', { tab: 't2', title: `Calls to ${PHONE}` }),
          // Held on a name the definition lacks.
          owned('p3', {
            tab: 't2',
            title: 'Calls to Ada',
            owned: {
              definitionId: 'orders',
              config: analysisConfig({
                filter: is('customer', 'Ada'),
              } as never),
            },
          }),
        ],
        { tabs },
      ),
      definition(),
    );
    expect(runtime.panelRuntime('p2')).toBeNull();
    const seen = JSON.stringify(await call('view_inspect'));
    expect(seen).toContain('"p3"');
    expect(seen).not.toContain(PHONE);
    expect(seen).not.toContain('Ada');
  });
});

describe('a press a tool sets up on a panel', () => {
  /** Orders whose system view `byContact` groups by the withheld number. */
  const grouping = () => {
    const base = orders({ sensitivity: pii });
    return orders(
      { sensitivity: pii },
      {
        views: [
          ...(base.views ?? []),
          {
            id: 'byContact',
            title: 'By contact',
            config: analysisConfig({
              groups: [{ type: 'terms', field: 'contact', alias: 'c' }],
            } as never),
          },
        ],
      },
    );
  };
  const byWarehouse = (id: string, more: object = {}) =>
    owned(id, {
      owned: {
        definitionId: 'orders',
        config: analysisConfig({
          groups: [{ type: 'terms', field: 'warehouse', alias: 'w' }],
        } as never),
      },
      ...more,
    });
  const page = { kind: 'url', url: '/calls/{{c}}' };
  it('is judged against the view the same edit gives the panel', async () => {
    const { call } = await openBoard(board([byWarehouse('p1')]), grouping());
    expect(
      await call('dashboard_control', {
        action: 'update_panel',
        panelId: 'p1',
        panelSpec: { click: page, instanceId: 'system:orders:byContact' },
      }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
  });

  it('stays judged when a later edit gives the panel another view', async () => {
    const { runtime, call } = await openBoard(
      board([byWarehouse('p1')]),
      grouping(),
    );
    runtime.apply();
    await expect
      .poll(() => runtime.panelRuntime('p1')?.getSnapshot().query.status, {
        timeout: 2_000,
      })
      .toBe('success');
    const update = (panelSpec: object) =>
      call('dashboard_control', {
        action: 'update_panel',
        panelId: 'p1',
        panelSpec: panelSpec as ToolJsonObject,
      });
    expect(await update({ click: page })).toMatchObject({ ok: true });
    expect(
      await update({ instanceId: 'system:orders:byContact' }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(await update({ instanceId: 'system:orders:all' })).toMatchObject({
      ok: true,
    });
  });

  it('is judged by the view the board owns while that view is not running', async () => {
    const tabs = [
      { id: 't1', title: 'One' },
      { id: 't2', title: 'Two' },
    ];
    const { runtime, call } = await openBoard(
      board(
        [
          byWarehouse('p0', { tab: 't1' }),
          owned('p1', {
            tab: 't2',
            owned: {
              definitionId: 'orders',
              config: analysisConfig({
                groups: [{ type: 'terms', field: 'contact', alias: 'c' }],
              } as never),
            },
          }),
        ],
        { tabs },
      ),
      grouping(),
    );
    expect(runtime.panelRuntime('p1')).toBeNull();
    expect(
      await call('dashboard_control', {
        action: 'update_panel',
        panelId: 'p1',
        panelSpec: { click: page },
      }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
  });
});

describe('the title of a panel a withheld filter narrows through a shown field', () => {
  it('says no value of that filter', async () => {
    const { runtime, call } = await openBoard(
      board(
        [
          {
            ...calls('p1'),
            instanceId: 'system:orders:all',
            bindings: [{ dashboardField: 'who', panelField: 'contact' }],
          },
          {
            ...calls('p2'),
            instanceId: 'system:orders:all',
            title: `Stock at ${PHONE}`,
            bindings: [{ dashboardField: 'who', panelField: 'warehouse' }],
          },
          // Named by the view it shows, as the panel after it.
          {
            ...calls('p3'),
            instanceId: 'system:orders:all',
            bindings: [{ dashboardField: 'who', panelField: 'warehouse' }],
          },
          { ...calls('p4'), instanceId: 'system:orders:all' },
        ],
        {
          fields: [
            { name: 'who', label: 'Who', kind: 'string', default: [PHONE] },
          ],
        },
      ),
      definition(),
    );
    runtime.apply();
    for (const id of ['p2', 'p3'])
      await expect
        .poll(() => JSON.stringify(runtime.panelRuntime(id)?.scopeFilter), {
          timeout: 2_000,
        })
        .toContain(PHONE);
    const seen = await call('view_inspect');
    expect(JSON.stringify(seen)).not.toContain(PHONE);
    // Whatever a title says, one narrowed by the filter is the definition's.
    expect(
      (seen.panels as ToolJsonObject[]).map(({ id, title }) => [id, title]),
    ).toEqual([
      ['p1', 'Orders'],
      ['p2', 'Orders'],
      ['p3', 'Orders'],
      ['p4', 'All orders'],
    ]);
    for (const [panelId, title] of [
      ['p3', 'Orders'],
      ['p4', 'All orders'],
    ])
      expect(await call('view_inspect', { panelId })).toMatchObject({
        panelDetail: { target: { title } },
      });
  });
});

describe('the title of a panel not running that a withheld filter narrows', () => {
  it('says no value of that filter', async () => {
    const tabs = [
      { id: 't1', title: 'One' },
      { id: 't2', title: 'Two' },
    ];
    const { runtime, call } = await openBoard(
      board(
        [
          {
            ...calls('p1', { tab: 't1' }),
            instanceId: 'system:orders:all',
            bindings: [{ dashboardField: 'who', panelField: 'contact' }],
          },
          {
            ...calls('p2', { tab: 't2' }),
            instanceId: 'system:plain:all',
            title: `Stock at ${PHONE}`,
            bindings: [{ dashboardField: 'who', panelField: 'warehouse' }],
          },
        ],
        {
          tabs,
          fields: [
            { name: 'who', label: 'Who', kind: 'string', default: [PHONE] },
          ],
        },
      ),
      definition(),
      [ordersDefinition({ id: 'plain', title: 'Plain' })],
    );
    expect(runtime.panelRuntime('p2')).toBeNull();
    const seen = JSON.stringify(await call('view_inspect'));
    expect(seen).toContain('"p2"');
    expect(seen).not.toContain(PHONE);
  });

  it('keeps an explicit panel title withheld after clearing a board filter, duplicating, or swapping views', async () => {
    // (A) Clearing a withheld default filter + refresh must not expose panel.title once scopeFilter clears
    const readOnly = await openBoard(
      board(
        [
          {
            ...calls('p1'),
            instanceId: 'system:orders:all',
            bindings: [{ dashboardField: 'who', panelField: 'contact' }],
          },
          {
            ...calls('p2'),
            instanceId: 'system:orders:all',
            title: `Stock at ${PHONE}`,
            bindings: [{ dashboardField: 'who', panelField: 'warehouse' }],
          },
        ],
        {
          fields: [
            { name: 'who', label: 'Who', kind: 'string', default: [PHONE] },
          ],
        },
      ),
      definition(),
    );
    readOnly.runtime.apply();
    await expect
      .poll(
        () => JSON.stringify(readOnly.runtime.panelRuntime('p2')?.scopeFilter),
        { timeout: 2_000 },
      )
      .toContain(PHONE);
    expect(JSON.stringify(await readOnly.call('view_inspect'))).not.toContain(
      PHONE,
    );
    await readOnly.call('dashboard_control', {
      action: 'set_filter',
      filterName: 'who',
      filterValue: null,
    });
    await readOnly.call('dashboard_control', { action: 'refresh' });
    await expect
      .poll(
        () =>
          JSON.stringify(
            readOnly.runtime.panelRuntime('p2')?.scopeFilter ?? null,
          ),
        { timeout: 2_000 },
      )
      .not.toContain(PHONE);
    expect(JSON.stringify(await readOnly.call('view_inspect'))).not.toContain(
      PHONE,
    );
    await readOnly.call('dashboard_control', { action: 'clear_filters' });
    await expect
      .poll(
        () =>
          JSON.stringify(
            readOnly.runtime.panelRuntime('p2')?.scopeFilter ?? null,
          ),
        { timeout: 2_000 },
      )
      .not.toContain(PHONE);
    expect(JSON.stringify(await readOnly.call('view_inspect'))).not.toContain(
      PHONE,
    );

    // (B) Swapping a saved panel from a withheld view to a plain view must not expose panel.title
    const swapped = await openBoard(
      board([
        {
          ...calls('p1'),
          title: `Calls to ${PHONE}`,
        },
      ]),
      definition(),
    );
    expect(JSON.stringify(await swapped.call('view_inspect'))).not.toContain(
      PHONE,
    );
    await swapped.call('dashboard_control', {
      action: 'update_panel',
      panelId: 'p1',
      panelSpec: { instanceId: 'system:orders:all' },
    });
    await expect
      .poll(() => swapped.runtime.panelRuntime('p1')?.getSnapshot().saved?.id, {
        timeout: 2_000,
      })
      .toBe('system:orders:all');
    const afterSwap = await swapped.call('view_inspect');
    expect(JSON.stringify(afterSwap)).not.toContain(PHONE);
    expect((afterSwap.panels as ToolJsonObject[])[0]!.title).toBe('Orders');

    // (C) Duplicating a withheld panel and swapping the copy's view must not expose the copied title
    const duped = await openBoard(
      board([
        {
          ...calls('p1'),
          title: `Calls to ${PHONE}`,
        },
      ]),
      definition(),
    );
    const dupRes = await duped.call('dashboard_control', {
      action: 'duplicate_panel',
      panelId: 'p1',
    });
    const copyId = dupRes.duplicatedPanelId as string;
    expect(copyId).toBeTruthy();
    await duped.call('dashboard_control', {
      action: 'update_panel',
      panelId: copyId,
      panelSpec: { instanceId: 'system:orders:all' },
    });
    await expect
      .poll(() => duped.runtime.panelRuntime(copyId)?.getSnapshot().saved?.id, {
        timeout: 2_000,
      })
      .toBe('system:orders:all');
    const afterDupSwap = await duped.call('view_inspect');
    expect(JSON.stringify(afterDupSwap)).not.toContain(PHONE);
    expect(
      (afterDupSwap.panels as ToolJsonObject[]).find(p => p.id === copyId)
        ?.title,
    ).toBe('Orders');

    // (D) Duplicating a panel wired to a withheld filter (even on a plain definition) and unbinding the copy
    const dupUnbind = await openBoard(
      board(
        [
          {
            ...calls('p1'),
            instanceId: 'system:orders:all',
            bindings: [{ dashboardField: 'who', panelField: 'contact' }],
          },
          {
            ...calls('p2'),
            instanceId: 'system:plain:all',
            title: `Stock at ${PHONE}`,
            bindings: [{ dashboardField: 'who', panelField: 'warehouse' }],
          },
        ],
        {
          fields: [
            { name: 'who', label: 'Who', kind: 'string', default: [PHONE] },
          ],
        },
      ),
      definition(),
      [ordersDefinition({ id: 'plain', title: 'Plain' })],
    );
    dupUnbind.runtime.apply();
    await expect
      .poll(
        () => JSON.stringify(dupUnbind.runtime.panelRuntime('p2')?.scopeFilter),
        { timeout: 2_000 },
      )
      .toContain(PHONE);
    const dupPlainRes = await dupUnbind.call('dashboard_control', {
      action: 'duplicate_panel',
      panelId: 'p2',
    });
    const plainCopyId = dupPlainRes.duplicatedPanelId as string;
    expect(plainCopyId).toBeTruthy();
    await expect
      .poll(
        () =>
          dupUnbind.runtime.panelRuntime(plainCopyId)?.getSnapshot().saved?.id,
        { timeout: 2_000 },
      )
      .toBe('system:plain:all');
    await dupUnbind.call('dashboard_control', {
      action: 'manage_filter',
      filterSpec: { op: 'unbind', name: 'who', panelId: plainCopyId },
    });
    await expect
      .poll(
        () =>
          JSON.stringify(
            dupUnbind.runtime.panelRuntime(plainCopyId)?.scopeFilter ?? null,
          ),
        { timeout: 2_000 },
      )
      .not.toContain(PHONE);
    const afterUnbind = await dupUnbind.call('view_inspect');
    expect(JSON.stringify(afterUnbind)).not.toContain(PHONE);
    expect(
      (afterUnbind.panels as ToolJsonObject[]).find(p => p.id === plainCopyId)
        ?.title,
    ).toBe('Plain');

    // (E) An unsaved user-added panel over a withheld view swapped to a plain view must not expose its title
    const unsaved = await openBoard(board([]), definition(), [
      ordersDefinition({ id: 'plain', title: 'Plain' }),
    ]);
    unsaved.runtime.setBuilding(true);
    const userPanelId = unsaved.runtime.addPanel({
      kind: 'view',
      instanceId: 'system:orders:calls',
      title: `Calls to ${PHONE}`,
      bindings: [],
    });
    expect(userPanelId).toBeTruthy();
    await expect
      .poll(
        () =>
          unsaved.runtime.panelRuntime(userPanelId!)?.getSnapshot().saved?.id,
        { timeout: 2_000 },
      )
      .toBe('system:orders:calls');
    expect(JSON.stringify(await unsaved.call('view_inspect'))).not.toContain(
      PHONE,
    );
    await unsaved.call('dashboard_control', {
      action: 'update_panel',
      panelId: userPanelId!,
      panelSpec: { instanceId: 'system:plain:all' },
    });
    await expect
      .poll(
        () =>
          unsaved.runtime.panelRuntime(userPanelId!)?.getSnapshot().saved?.id,
        { timeout: 2_000 },
      )
      .toBe('system:plain:all');
    const afterUnsavedSwap = await unsaved.call('view_inspect');
    expect(JSON.stringify(afterUnsavedSwap)).not.toContain(PHONE);
    expect(
      (afterUnsavedSwap.panels as ToolJsonObject[]).find(
        p => p.id === userPanelId,
      )?.title,
    ).toBe('Plain');

    // (F) Titles explicitly set by a tool stay visible for the same caller and are withheld after forgetCaller()
    await unsaved.call('dashboard_control', {
      action: 'update_panel',
      panelId: userPanelId!,
      panelSpec: { title: 'Assistant Overview' },
    });
    const afterToolRename = await unsaved.call('view_inspect');
    expect(
      (afterToolRename.panels as ToolJsonObject[]).find(
        p => p.id === userPanelId,
      )?.title,
    ).toBe('Assistant Overview');
    const addedByTool = await unsaved.call('dashboard_control', {
      action: 'add_panel',
      panelSpec: {
        kind: 'view',
        instanceId: 'system:orders:all',
        title: 'Tool Added Panel',
      },
    });
    const toolPanelId = addedByTool.panelId as string;
    await expect
      .poll(
        () =>
          unsaved.runtime.panelRuntime(toolPanelId)?.getSnapshot().saved?.id,
        { timeout: 2_000 },
      )
      .toBe('system:orders:all');
    const afterToolAdd = await unsaved.call('view_inspect');
    expect(
      (afterToolAdd.panels as ToolJsonObject[]).find(p => p.id === toolPanelId)
        ?.title,
    ).toBe('Tool Added Panel');
    // Clearing title via blank update_panel stops showing the old tool title
    await unsaved.call('dashboard_control', {
      action: 'update_panel',
      panelId: toolPanelId,
      panelSpec: { title: '   ' },
    });
    const afterClearTitle = await unsaved.call('view_inspect');
    expect(
      (afterClearTitle.panels as ToolJsonObject[]).find(
        p => p.id === toolPanelId,
      )?.title,
    ).toBe('All orders');
    // Switching caller invalidates tool-given panel titles
    unsaved.engine.forgetCaller();
    const afterForget = await unsaved.call('view_inspect');
    expect(
      (afterForget.panels as ToolJsonObject[]).find(p => p.id === userPanelId)
        ?.title,
    ).toBe('Plain');
  });

  it('preserves explicit panel titles when swapping a saved view on a board with no sensitive fields', async () => {
    const plainDef = ordersDefinition();
    const store = new MemoryViewStore({
      instances: [
        {
          id: 'v1',
          definitionId: 'orders',
          title: 'Saved V1',
          scope: 'personal',
          revision: '1',
          config: recordConfig(),
        },
        {
          id: 'v2',
          definitionId: 'orders',
          title: 'Saved V2',
          scope: 'personal',
          revision: '1',
          config: recordConfig(),
        },
        {
          id: 'b1',
          definitionId: 'board',
          title: 'Main',
          scope: 'personal',
          revision: '1',
          config: dashboardConfig({
            fields: [
              {
                name: 'region',
                label: 'Region',
                kind: 'string',
                default: ['CN'],
              },
            ],
            fixed: { op: 'and', children: [] },
            panels: [
              {
                id: 'p1',
                kind: 'view',
                instanceId: 'v1',
                title: 'Q1 revenue',
                bindings: [
                  { dashboardField: 'region', panelField: 'warehouse' },
                ],
                layout: at('p1'),
              },
              {
                id: 'p2',
                kind: 'view',
                instanceId: 'system:orders:all',
                title: 'By region',
                bindings: [
                  { dashboardField: 'region', panelField: 'warehouse' },
                ],
                layout: at('p2'),
              },
            ],
          }),
        },
      ],
    });
    const engine = new ViewEngine({
      resources: [
        {
          definition: plainDef,
          source: memorySource([{ id: '1', warehouse: 'CN', amount: 1 }]),
        },
        { definition: { id: 'board', kind: 'dashboard', title: 'Board' } },
      ],
      store,
    });
    const runtime = await engine.open('b1');
    if (runtime.kind !== 'dashboard') throw new Error('expected dashboard');
    await runtime.ready();
    const call = toolsOver(engine, runtime);

    const before = await call('view_inspect');
    expect(
      (before.panels as ToolJsonObject[]).map(({ id, title }) => [id, title]),
    ).toEqual([
      ['p1', 'Q1 revenue'],
      ['p2', 'By region'],
    ]);

    await call('dashboard_control', {
      action: 'update_panel',
      panelId: 'p1',
      panelSpec: { instanceId: 'v2' },
    });
    await expect
      .poll(() => runtime.panelRuntime('p1')?.getSnapshot().saved?.id, {
        timeout: 2_000,
      })
      .toBe('v2');

    const after = await call('view_inspect');
    expect(
      (after.panels as ToolJsonObject[]).map(({ id, title }) => [id, title]),
    ).toEqual([
      ['p1', 'Q1 revenue'],
      ['p2', 'By region'],
    ]);
  });

  it('withholds an owned panel title in panel detail and after open_panel once a withheld board filter clears', async () => {
    const plainDef = ordersDefinition({ id: 'plain', title: 'Plain' });
    const engine = new ViewEngine({
      resources: [
        {
          definition: definition(),
          source: memorySource([{ id: '1', contact: PHONE, amount: 1 }]),
        },
        {
          definition: plainDef,
          source: memorySource([
            { id: '1', warehouse: 'CN', status: 'paid', amount: 10 },
          ]),
        },
        { definition: { id: 'board', kind: 'dashboard', title: 'Board' } },
      ],
      store: new MemoryViewStore({
        instances: [
          {
            id: 'b1',
            definitionId: 'board',
            title: 'Main',
            scope: 'personal',
            revision: '1',
            config: dashboardConfig({
              fields: [
                { name: 'who', label: 'Who', kind: 'string', default: [PHONE] },
              ],
              fixed: { op: 'and', children: [] },
              panels: [
                {
                  id: 'p1',
                  kind: 'view',
                  instanceId: 'system:orders:all',
                  bindings: [{ dashboardField: 'who', panelField: 'contact' }],
                  layout: at('p1'),
                },
                {
                  id: 'p2',
                  kind: 'view',
                  title: `Stock at ${PHONE}`,
                  owned: {
                    definitionId: 'plain',
                    config: analysisConfig({
                      groups: [
                        { type: 'terms', field: 'warehouse', alias: 'w' },
                      ],
                    } as never),
                  },
                  bindings: [
                    { dashboardField: 'who', panelField: 'warehouse' },
                  ],
                  layout: at('p2'),
                },
              ],
            }),
          },
        ],
      }),
    });
    const runtime = await engine.open('b1');
    if (runtime.kind !== 'dashboard') throw new Error('expected dashboard');
    await runtime.ready();
    runtime.apply();
    await expect
      .poll(
        () => JSON.stringify(runtime.panelRuntime('p2')?.scopeFilter ?? null),
        { timeout: 2_000 },
      )
      .toContain(PHONE);

    const open = (title: string) => {
      const panelRt = runtime.panelRuntime('p2')!;
      return engine.create(panelRt.definition.id, {
        title,
        audience: 'personal',
        config: panelRt.getSnapshot().applied,
        scopeFilter: panelRt.scopeFilter,
      });
    };
    const opened: ReturnType<typeof open>[] = [];
    const followed: string[] = [];
    const explore = {
      canBack: false,
      canReturnToDashboard: false,
      follow: (_config: unknown, title: string) => void followed.push(title),
    };
    const call = toolsOver(engine, runtime, {
      explore,
      openPanelInWorkbench: (panelId: string) => {
        opened.push(open(runtime.panelRuntime(panelId)!.getSnapshot().title));
        return true;
      },
    });

    // Clear withheld board filter and refresh (read-only actions)
    await call('dashboard_control', {
      action: 'set_filter',
      filterName: 'who',
      filterValue: null,
    });
    await call('dashboard_control', { action: 'refresh' });
    await expect
      .poll(
        () => JSON.stringify(runtime.panelRuntime('p2')?.scopeFilter ?? null),
        { timeout: 2_000 },
      )
      .not.toContain(PHONE);

    // Panel detail must withhold the owned panel title just as panels[] does
    const detailRes = await call('view_inspect', { panelId: 'p2' });
    expect(JSON.stringify(detailRes)).not.toContain(PHONE);
    expect(detailRes).toMatchObject({
      panelDetail: { target: { title: 'Plain' } },
    });

    // Nor may a follow-up on it name it, on the board or once it is opened
    const followUps = async (over: typeof call, panelId?: string) => {
      const row = { w: 'CN' };
      for (const [more, title] of [
        [{ action: 'split_by', splitField: 'warehouse' }, 'by Warehouse'],
        [{ action: 'focus_group' }, '(Focused)'],
      ] as const) {
        expect(
          await over('view_explore', {
            ...more,
            row,
            ...(panelId === undefined ? {} : { panelId }),
          }),
        ).toMatchObject({ ok: true, title: `Plain ${title}` });
        expect(followed.pop()).toBe(`Plain ${title}`);
      }
    };
    await followUps(call, 'p2');

    // What a reader names alike before a tool opened the panel is their own
    const authored = open('Stock by region');
    const titleOf = async (view: ReturnType<typeof open>) =>
      (await toolsOver(engine, view)('view_inspect')).target;
    expect(await titleOf(authored)).toMatchObject({ title: 'Stock by region' });

    // Opening the owned panel in workbench must not leak the panel title to view_inspect
    const openPanel = () =>
      call('dashboard_control', { action: 'open_panel', panelId: 'p2' });
    expect(await openPanel()).toMatchObject({ ok: true });
    const openedCall = toolsOver(engine, opened[0]!, { explore });
    const openedInspect = await openedCall('view_inspect');
    expect(JSON.stringify(openedInspect)).not.toContain(PHONE);
    expect(openedInspect).toMatchObject({ target: { title: 'Plain' } });
    await followUps(openedCall);
    // The workbench names what a reader follows up by the view it is open on
    expect(await titleOf(open(`Stock at ${PHONE} · CN`))).toMatchObject({
      title: 'Plain',
    });
    expect(await titleOf(authored)).toMatchObject({ title: 'Stock by region' });

    // The next caller is told no more
    engine.forgetCaller();
    expect(await titleOf(opened[0]!)).toMatchObject({ title: 'Plain' });
  });

  it('withholds the title an owned view started under once a tool renames its panel', async () => {
    const { engine, runtime, call } = await openBoard(
      board([
        owned('p1', {
          title: `Stock at ${PHONE}`,
          owned: { definitionId: 'plain', config: analysisConfig() },
        }),
      ]),
      definition(),
      [ordersDefinition({ id: 'plain', title: 'Plain' })],
    );
    const child = runtime.panelRuntime('p1')!;
    const retitle = (title: string) =>
      call('dashboard_control', {
        action: 'update_panel',
        panelId: 'p1',
        panelSpec: { title },
      });
    const seen = async () => {
      const said = await call('view_inspect', { panelId: 'p1' });
      expect(JSON.stringify(said)).not.toContain(PHONE);
      const { target } = said.panelDetail as { target: ToolJsonObject };
      return [(said.panels as ToolJsonObject[])[0]!.title, target.title];
    };
    expect(await seen()).toEqual(['Plain', 'Plain']);
    await retitle('   ');
    expect(await seen()).toEqual(['Plain', 'Plain']);
    await retitle('Assistant Overview');
    expect(await seen()).toEqual(['Assistant Overview', 'Assistant Overview']);
    // The view keeps the title it started under, and a host hands that on
    expect(runtime.panelRuntime('p1')).toBe(child);
    expect(child.getSnapshot().title).toContain(PHONE);
    const opening = toolsOver(engine, runtime, {
      unsavedWork: () => false,
      openPanelInWorkbench: () => true,
    });
    expect(
      await opening('dashboard_control', {
        action: 'open_panel',
        panelId: 'p1',
      }),
    ).toMatchObject({ ok: true });
    const opened = engine.create('plain', {
      title: child.getSnapshot().title,
      audience: 'personal',
      config: child.getSnapshot().applied,
    });
    expect(await toolsOver(engine, opened)('view_inspect')).toMatchObject({
      target: { title: 'Plain' },
    });
  });

  it('recognizes unlisted maskedColumns in withholdsAny when judging panel titles', async () => {
    const unlistedMasked = ordersDefinition({
      access: { scoped: true, maskedColumns: ['contact'] },
    });
    const store = new MemoryViewStore({
      instances: [
        {
          id: 's1',
          definitionId: 'orders',
          title: 'Saved Masked',
          scope: 'personal',
          revision: '1',
          config: recordConfig({ filter: is('contact', PHONE) } as never),
        },
        {
          id: 'b1',
          definitionId: 'board',
          title: 'Main',
          scope: 'personal',
          revision: '1',
          config: dashboardConfig({
            fields: [],
            fixed: { op: 'and', children: [] },
            panels: [
              {
                id: 'p1',
                kind: 'view',
                instanceId: 's1',
                title: `Calls to ${PHONE}`,
                bindings: [],
                layout: at('p1'),
              },
            ],
          }),
        },
      ],
    });
    const engine = new ViewEngine({
      resources: [
        { definition: unlistedMasked, source: memorySource([]) },
        { definition: { id: 'board', kind: 'dashboard', title: 'Board' } },
      ],
      store,
    });
    const runtime = await engine.open('b1');
    if (runtime.kind !== 'dashboard') throw new Error('expected dashboard');
    await runtime.ready();
    const call = toolsOver(engine, runtime);

    expect(JSON.stringify(await call('view_inspect'))).not.toContain(PHONE);
    await call('dashboard_control', {
      action: 'update_panel',
      panelId: 'p1',
      panelSpec: { instanceId: 'system:orders:all' },
    });
    await expect
      .poll(() => runtime.panelRuntime('p1')?.getSnapshot().saved?.id, {
        timeout: 2_000,
      })
      .toBe('system:orders:all');
    expect(JSON.stringify(await call('view_inspect'))).not.toContain(PHONE);
  });
});
