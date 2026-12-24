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
 * What a board withholds: a filter's value, its default and the fixed scope,
 * in the board, in each panel it narrows and in what a tool opens or copies of
 * it, whatever is rewired.
 */

import { describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import type {
  AnalysisViewConfig,
  DashboardField,
  DashboardViewConfig,
  FilterNode,
  ViewEngine,
} from '@ahoo-wang/wow-view-engine';
import { REDACTED_VALUE } from '../../src/view/redact.js';
import { analysisConfig } from '../fixtures.js';
import {
  engineOf,
  is,
  orders,
  PHONE,
  toolsOver,
} from './withheldOrdersFixture.js';

const pii = { level: 'pii', comparable: true } as const;

describe('a board’s filter wired to a withheld field', () => {
  const nothing = { op: 'and', children: [] as FilterNode[] };
  const board = (more: object = {}) =>
    ({
      fields: [
        { name: 'who', label: 'Who', kind: 'string' } as DashboardField,
        { name: 'where', label: 'Where', kind: 'string' } as DashboardField,
      ],
      fixed: is('who', PHONE),
      panels: [
        {
          id: 'p1',
          kind: 'view',
          instanceId: 'system:orders:all',
          bindings: [
            { dashboardField: 'who', panelField: 'contact' },
            { dashboardField: 'where', panelField: 'warehouse' },
          ],
          layout: { x: 0, y: 0, w: 6, h: 4 },
        },
      ],
      ...more,
    }) as unknown as Partial<DashboardViewConfig>;

  /** `board` with the withheld value as the default of `who`. */
  const withDefault = (more: object = {}) =>
    board({
      fixed: nothing,
      fields: [
        { name: 'who', label: 'Who', kind: 'string', default: [PHONE] },
        { name: 'where', label: 'Where', kind: 'string' },
      ],
      ...more,
    });

  const openBoard = async (
    config: Partial<DashboardViewConfig>,
    definition = orders({ sensitivity: pii }),
  ) => {
    const engine: ViewEngine = engineOf(definition, config);
    const runtime = await engine.open('b1');
    if (runtime.kind !== 'dashboard') throw new Error('expected dashboard');
    await expect
      .poll(() => runtime.wiredFields('where').every(wire => wire.definition), {
        timeout: 2_000,
      })
      .toBe(true);
    return { engine, runtime, call: toolsOver(engine, runtime) };
  };

  it.each([
    [
      'unbound',
      {
        action: 'manage_filter',
        filterSpec: { op: 'unbind', name: 'who', panelId: 'p1' },
      },
    ],
    ['left without its panel', { action: 'remove_panel', panelId: 'p1' }],
  ])(
    'is not %s by a tool while it holds a value, and is once cleared',
    async (_how, edit: ToolJsonObject) => {
      const { runtime, call } = await openBoard(board({ fixed: nothing }));
      const set = (filterValue: unknown) =>
        call('dashboard_control', {
          action: 'set_filter',
          filterName: 'who',
          filterValue: filterValue as never,
        });
      expect(await set([PHONE])).toMatchObject({
        ok: true,
        value: REDACTED_VALUE,
        note: expect.stringContaining('not shown back'),
      });
      const before = runtime.getSnapshot();
      const refused = await call('dashboard_control', edit);
      expect(refused).toMatchObject({ ok: false, code: 'forbidden' });
      expect(JSON.stringify(refused)).not.toContain(PHONE);
      // Nothing was tried on the board itself.
      expect(runtime.getSnapshot()).toBe(before);
      await set(null);
      expect(await call('dashboard_control', edit)).toMatchObject({ ok: true });
      expect(runtime.wiredFields('who')).toEqual([]);
      // With no wire nothing says what a value is, so one is not shown back.
      expect(await set(['x'])).toMatchObject({ value: REDACTED_VALUE });
    },
  );

  it('stays withheld when the user takes the wire away between two reads', async () => {
    const { runtime, call } = await openBoard(board({ fixed: nothing }));
    await call('view_inspect');
    runtime.setFilterValue('who', [PHONE]);
    runtime.setBuilding(true);
    runtime.unbindPanels('who', ['p1']);
    expect(runtime.getSnapshot().filters.values.who).toEqual([PHONE]);
    expect(JSON.stringify(await call('view_inspect'))).not.toContain(PHONE);
  });

  it('is withheld while the field it is wired to cannot be read', async () => {
    const { call } = await openBoard(
      board({
        panels: [
          {
            id: 'p1',
            kind: 'view',
            instanceId: 'system:orders:all',
            bindings: [
              { dashboardField: 'who', panelField: 'gone' },
              { dashboardField: 'where', panelField: 'warehouse' },
            ],
            layout: { x: 0, y: 0, w: 6, h: 4 },
          },
        ],
      }),
      orders({}),
    );
    expect(JSON.stringify(await call('view_inspect'))).not.toContain(PHONE);
  });

  /** `who` wired to the withheld field on p1 and to a plain one on p2. */
  const twice = () => twiceOn({});
  const twiceOn = ({ tabs }: { tabs?: { id: string; title: string }[] }) =>
    board({
      ...(tabs ? { tabs, fixed: nothing } : {}),
      panels: ['contact', 'warehouse'].map((panelField, at) => ({
        id: `p${at + 1}`,
        kind: 'view',
        instanceId: 'system:orders:all',
        bindings: [{ dashboardField: 'who', panelField }],
        ...(tabs ? { tab: tabs[at]!.id } : {}),
        layout: { x: at * 6, y: 0, w: 6, h: 4 },
      })),
    });

  it('is withheld in every panel it narrows, whatever the field there', async () => {
    const { engine, runtime } = await openBoard(twice());
    const openPanelInWorkbench = vi.fn(async () => true);
    const call = toolsOver(engine, runtime, { openPanelInWorkbench });
    await call('dashboard_control', {
      action: 'set_filter',
      filterName: 'who',
      filterValue: [PHONE],
    });
    await expect
      .poll(
        () =>
          JSON.stringify(runtime.panelRuntime('p2')?.scopeFilter).split(PHONE)
            .length,
        { timeout: 2_000 },
      )
      .toBeGreaterThan(2);
    const seen = await call('view_inspect', { panelId: 'p2' });
    const query = (seen.panelDetail as ToolJsonObject).query as ToolJsonObject;
    expect(query.lockedScopeFilterSummary).toEqual([
      expect.stringContaining(REDACTED_VALUE),
      expect.stringContaining(REDACTED_VALUE),
    ]);
    const refused = [
      await call('dashboard_control', { action: 'open_panel', panelId: 'p2' }),
      await call('view_explore', {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: { kind: 'record', config: {} },
      }),
    ];
    expect(refused.map(answer => answer.code)).toEqual([
      'forbidden',
      'forbidden',
    ]);
    expect(JSON.stringify([seen, refused])).not.toContain(PHONE);
    // Where the panel's own view withholds it too, nothing is shown there.
    expect(
      await call('dashboard_control', { action: 'open_panel', panelId: 'p1' }),
    ).toMatchObject({ ok: true });
    expect(openPanelInWorkbench).toHaveBeenCalledTimes(1);
  });

  const broken = (panelField: string) =>
    board({
      fields: [
        { name: 'who', label: 'Who', kind: 'string', default: ['v-1'] },
        { name: 'where', label: 'Where', kind: 'string' },
      ],
      fixed: is('who', 'v-1'),
      panels: [
        {
          id: 'p1',
          kind: 'view',
          instanceId: 'not-there',
          bindings: [{ dashboardField: 'who', panelField }],
          layout: { x: 0, y: 0, w: 6, h: 4 },
        },
      ],
    });

  it.each(['contact', 'warehouse'])(
    'is withheld, whatever the field (%s), while nothing of it can be read',
    async panelField => {
      const { runtime, call } = await openBoard(broken(panelField));
      expect(runtime.panelDefinition('p1')).toBeNull();
      const seen = await call('view_inspect');
      const [who, where] = seen.filters as ToolJsonObject[];
      expect(who).toMatchObject({
        value: REDACTED_VALUE,
        withheld: 'is wired to a panel field that cannot be read',
      });
      // One with no wire has no value here, and says why one would be masked.
      expect(where).toMatchObject({
        value: null,
        withheld: 'is wired to no panel',
      });
      // The user takes the broken panel off: the value is no more known.
      runtime.setBuilding(true);
      runtime.removePanel('p1');
      expect(JSON.stringify(await call('view_inspect'))).not.toContain('v-1');
    },
  );

  it.each([
    [
      'unbind',
      {
        action: 'manage_filter',
        filterSpec: { op: 'unbind', name: 'who', panelId: 'p1' },
      },
    ],
    [
      'bind to another field',
      {
        action: 'manage_filter',
        filterSpec: {
          op: 'bind',
          name: 'who',
          panelId: 'p1',
          panelField: 'status',
        },
      },
    ],
    ['remove its panel', { action: 'remove_panel', panelId: 'p1' }],
    [
      'give it another type',
      {
        action: 'manage_filter',
        filterSpec: { op: 'retype', name: 'who', type: 'number' },
      },
    ],
  ])(
    'keeps its last wire to the field while its value is stored: a tool may not %s',
    async (_what, edit: ToolJsonObject) => {
      const stored = [
        board(),
        board({
          fixed: nothing,
          fields: [
            { name: 'who', label: 'Who', kind: 'string', default: [PHONE] },
            { name: 'where', label: 'Where', kind: 'string' },
          ],
        }),
      ];
      // Given another type a default goes, and with it what it held.
      const isRetyped = JSON.stringify(edit).includes('retype');
      for (const config of isRetyped ? [stored[0]!] : stored) {
        const { runtime, call } = await openBoard(config);
        const refused = await call('dashboard_control', edit);
        expect(refused).toMatchObject({ ok: false, code: 'forbidden' });
        expect(JSON.stringify(refused)).toContain('who');
        expect(JSON.stringify(refused)).toContain('p1');
        expect(JSON.stringify(refused)).not.toContain(PHONE);
        expect(runtime.wiredFields('who')[0]?.field?.name).toBe('contact');
      }
      // Nothing withheld, nothing to keep: the same step on a plain field.
      const plain = await openBoard(stored[1]!, orders({}));
      expect(await plain.call('dashboard_control', edit)).toMatchObject({
        ok: true,
      });
    },
  );

  it('stays withheld when a tool shows another view of the same data in its panel', async () => {
    for (const config of [board(), withDefault()]) {
      const { call } = await openBoard(config);
      // The wire still leads to the withheld field of that data.
      expect(
        await call('dashboard_control', {
          action: 'update_panel',
          panelId: 'p1',
          panelSpec: { instanceId: 'system:orders:sums' },
        }),
      ).toMatchObject({ ok: true });
      expect(JSON.stringify(await call('view_inspect'))).not.toContain(PHONE);
    }
  });

  it('stays withheld in a panel not in front, which runs under the old scope', async () => {
    const { runtime, call } = await openBoard(
      twiceOn({
        tabs: [
          { id: 't1', title: 'One' },
          { id: 't2', title: 'Two' },
        ],
      }),
    );
    await call('view_inspect');
    runtime.setFilterValue('who', [PHONE]);
    runtime.showTab('t2');
    await expect
      .poll(() => JSON.stringify(runtime.panelRuntime('p2')?.scopeFilter), {
        timeout: 2_000,
      })
      .toContain(PHONE);
    runtime.showTab('t1');
    const off = await call('dashboard_control', {
      action: 'manage_filter',
      filterSpec: { op: 'unbind', name: 'who', panelId: 'p2' },
    });
    expect(off.ok).toBe(true);
    expect(JSON.stringify(runtime.panelRuntime('p2')?.scopeFilter)).toContain(
      PHONE,
    );
    const answers = [
      await call('view_inspect', { panelId: 'p2' }),
      await call('dashboard_control', { action: 'open_panel', panelId: 'p2' }),
    ];
    expect(answers[0]!.panelDetail).toMatchObject({
      query: {
        lockedScopeFilterSummary: [expect.stringContaining(REDACTED_VALUE)],
      },
    });
    expect(JSON.stringify(answers)).not.toContain(PHONE);
  });

  it('is shown once the user wires it to a field everybody may read', async () => {
    const { runtime, call } = await openBoard(board({ fixed: nothing }));
    runtime.setFilterValue('who', [PHONE]);
    runtime.setBuilding(true);
    runtime.unbindPanels('who', ['p1']);
    runtime.bindPanel('who', 'p1', 'status');
    const [who] = (await call('view_inspect')).filters as ToolJsonObject[];
    expect(who).toMatchObject({ name: 'who', value: [PHONE] });
    expect(who).not.toHaveProperty('withheld');
  });

  it('stays withheld in a copy a tool makes, which has the same wires', async () => {
    const { engine, runtime } = await openBoard(withDefault());
    const { executeManageAction } =
      await import('../../src/view/manageViewExec.js');
    const { resolveManageEffect } =
      await import('../../src/view/manageViewConfirm.js');
    const { signal } = new AbortController();
    const entry = {
      targetId: 'it',
      binding: { kind: 'dashboard', engine, runtime },
    } as never;
    const copyPlan = await resolveManageEffect(
      engine,
      entry,
      { action: 'save_as', title: 'Copy' },
      signal,
      {},
    );
    if (!copyPlan.ok) throw new Error('expected save_as effect');
    const copied = await executeManageAction(
      copyPlan.effect,
      entry,
      engine,
      signal,
    );
    const twinPlan = await resolveManageEffect(
      engine,
      null,
      { action: 'duplicate', instanceId: copied.instanceId! },
      signal,
      {},
    );
    if (!twinPlan.ok) throw new Error('expected duplicate effect');
    const twin = await executeManageAction(
      twinPlan.effect,
      undefined,
      engine,
      signal,
    );
    for (const id of [copied.instanceId, twin.instanceId]) {
      const opened = await engine.open(id as string);
      const seen = await toolsOver(engine, opened)('view_inspect');
      expect(JSON.stringify(seen)).not.toContain(PHONE);
      expect((seen.filters as ToolJsonObject[])[0]!.value).toBe(REDACTED_VALUE);
    }
  });

  it('stays withheld on the board closed and opened again', async () => {
    const { engine, runtime, call } = await openBoard(board());
    await call('view_inspect');
    runtime.setBuilding(true);
    runtime.unbindPanels('who', ['p1']);
    await engine.save(runtime);
    engine.close(runtime);
    const again = await engine.open('b1');
    expect(again).not.toBe(runtime);
    const seen = await toolsOver(engine, again)('view_inspect');
    expect(seen.fixedScopeSummary).toEqual([`Who is ${REDACTED_VALUE}`]);
  });

  it('is handed to no view a tool drills a panel into', async () => {
    const { engine, runtime } = await openBoard(
      board({
        fixed: nothing,
        panels: ['contact', 'warehouse'].map((panelField, at) => ({
          id: `p${at + 1}`,
          kind: 'view',
          owned: { definitionId: 'orders', config: analysisConfig({}) },
          bindings: [{ dashboardField: 'who', panelField }],
          layout: { x: at * 6, y: 0, w: 6, h: 4 },
        })),
      }),
    );
    const explore = { navigate: vi.fn(), drill: vi.fn(), follow: vi.fn() };
    const call = toolsOver(engine, runtime, { explore });
    runtime.setFilterValue('who', [PHONE]);
    await expect
      .poll(() => JSON.stringify(runtime.panelRuntime('p2')?.scopeFilter), {
        timeout: 2_000,
      })
      .toContain(PHONE);
    const drill = (panelId: string) =>
      call('view_explore', {
        action: 'drill_records',
        panelId,
        row: { warehouse: 'CN' },
      });
    expect(await drill('p2')).toMatchObject({ ok: false, code: 'forbidden' });
    expect(explore.drill).not.toHaveBeenCalled();
    // Where the panel's own data withholds it too, nothing is shown there.
    expect(await drill('p1')).toMatchObject({ ok: true });
  });

  it('is pressed by a tool in no withheld group, whatever the value', async () => {
    const { runtime, call } = await openBoard(
      board({
        fixed: nothing,
        panels: [
          {
            id: 'p1',
            kind: 'view',
            owned: {
              definitionId: 'orders',
              config: analysisConfig({
                groups: [
                  { type: 'terms', field: 'contact', alias: 'c' },
                  { type: 'terms', field: 'warehouse', alias: 'w' },
                ],
              } as unknown as Partial<AnalysisViewConfig>),
            },
            click: { kind: 'filter', filter: 'who' },
            bindings: [
              { dashboardField: 'who', panelField: 'contact' },
              { dashboardField: 'where', panelField: 'warehouse' },
            ],
            layout: { x: 0, y: 0, w: 6, h: 4 },
          },
        ],
      }),
    );
    await expect
      .poll(() => runtime.panelRuntime('p1')?.getSnapshot().query.status, {
        timeout: 2_000,
      })
      .toBe('success');
    const press = (c: string) =>
      call('dashboard_control', {
        action: 'cross_filter',
        panelId: 'p1',
        row: { c, w: 'CN', count: 1 },
      });
    expect(await press(REDACTED_VALUE)).toMatchObject({
      ok: false,
      code: 'forbidden',
    });
    expect(runtime.getSnapshot().filters.values.who).toBeUndefined();
    // A value the filter holds would clear it, any other set it: both are
    // refused alike, and the filter keeps what the user gave it.
    runtime.crossFilter('p1', { c: PHONE, w: 'CN', count: 1 });
    const held = runtime.getSnapshot().filters.values.who;
    const answers = [await press('13900000000'), await press(PHONE)];
    for (const answer of answers) {
      expect(answer).toMatchObject({ ok: false, code: 'forbidden' });
    }
    expect(answers[0]).toEqual(answers[1]);
    expect(runtime.getSnapshot().filters.values.who).toEqual(held);
  });

  it('takes no default from the mask', async () => {
    const { call } = await openBoard(board());
    expect(
      await call('dashboard_control', {
        action: 'manage_filter',
        filterSpec: {
          op: 'update',
          name: 'who',
          defaultValue: [REDACTED_VALUE],
        },
      }),
    ).toMatchObject({ ok: false, code: 'invalid_arguments' });
  });

  it('takes no default from a tool, whatever the value, and answers alike', async () => {
    const answersOn = async (config: Partial<DashboardViewConfig>) => {
      const { call, runtime } = await openBoard(config);
      const before = structuredClone(runtime.getSnapshot().draft);
      const edit = (filterSpec: ToolJsonObject) =>
        call('dashboard_control', {
          action: 'manage_filter',
          filterSpec: { name: 'who', ...filterSpec },
        });
      const answers = [
        await edit({ op: 'update', defaultValue: [PHONE] }),
        await edit({ op: 'update', defaultValue: ['13900000000'] }),
        await edit({ op: 'update', defaultValue: null }),
        await edit({ op: 'update', multiple: false }),
        await edit({ op: 'update', multiple: true }),
        await edit({ op: 'retype', type: 'number' }),
      ];
      // Nothing the board holds moved: no default, no step, nothing unsaved.
      expect(runtime.getSnapshot().draft).toEqual(before);
      // What is not the default is still the tool's to change.
      expect(await edit({ op: 'update', required: true })).toMatchObject({
        ok: true,
      });
      return answers;
    };
    const held = await answersOn(withDefault());
    const none = await answersOn(board());
    for (const answer of [...held, ...none])
      expect(answer).toMatchObject({ ok: false, code: 'forbidden' });
    // One answer to a default, whatever the value and whatever the board
    // holds; a retype is refused first for the wire it would lose.
    for (const answer of [...held.slice(0, 5), ...none.slice(0, 5)])
      expect(answer).toEqual(held[0]);
  });
});
