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
 * No edit of a tool leaves a board on which nothing says any more that a value
 * it holds is withheld: whatever the edit is called, and nothing else refused.
 */

import { describe, expect, it } from 'vitest';
import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
import type { DashboardViewConfig, FilterNode } from '../../src/index.js';
import { REDACTED_VALUE } from '../../src/tools/redact.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/tools/index.js';
import { ordersDefinition } from '../fixtures.js';
import { engineOf, is, openBoard, orders, PHONE } from './withheldFixture.js';

const text = (name: string, value?: string) => ({
  name,
  label: name,
  kind: 'string',
  ...(value === undefined ? {} : { default: [value] }),
});
/** A panel of `view`, each of its fields wired to the filter named. */
const panel = (
  id: string,
  wires: Record<string, string>,
  { view = 'system:orders:all', tab }: { view?: string; tab?: string } = {},
) => ({
  id,
  kind: 'view',
  instanceId: view,
  ...(tab === undefined ? {} : { tab }),
  bindings: Object.entries(wires).map(([panelField, dashboardField]) => ({
    dashboardField,
    panelField,
  })),
  layout: { x: 0, y: Number(id.slice(1)) * 4, w: 6, h: 4 },
});
const board = (
  panels: unknown,
  { fields = [text('who', PHONE)], ...more }: Record<string, unknown> = {},
) =>
  ({
    fields,
    fixed: { op: 'and', children: [] as FilterNode[] },
    panels,
    ...more,
  }) as unknown as Partial<DashboardViewConfig>;

const filter = (op: string, more: ToolJsonObject = {}): ToolJsonObject => ({
  action: 'manage_filter',
  filterSpec: { op, name: 'who', ...more },
});
const bind = (panelId: string, panelField: string) =>
  filter('bind', { panelId, panelField });
const unbind = (panelId: string) => filter('unbind', { panelId });
const show = (panelId: string, instanceId: string): ToolJsonObject => ({
  action: 'update_panel',
  panelId,
  panelSpec: { instanceId },
});
const tabs = [
  { id: 't1', title: 'One' },
  { id: 't2', title: 'Two' },
];
const GONE = { view: 'gone' };

describe('an edit of a tool on a filter that holds a withheld value', () => {
  it.each<[string, Partial<DashboardViewConfig>, ToolJsonObject]>([
    [
      'the tab of its last withheld field is removed',
      board(
        [
          panel('p1', { contact: 'who' }, { tab: 't1' }),
          panel('p2', { warehouse: 'who' }, { tab: 't2' }),
        ],
        { tabs },
      ),
      { action: 'manage_tab', tabSpec: { op: 'remove', tabId: 't1' } },
    ],
    [
      'it is given another type and the fixed scope still names it',
      board([panel('p1', { contact: 'who' })], {
        fields: [text('who')],
        fixed: is('who', PHONE),
      }),
      filter('retype', { type: 'number' }),
    ],
    [
      'it is removed and the fixed scope still names it',
      board([panel('p1', { contact: 'who' })], { fixed: is('who', PHONE) }),
      filter('remove'),
    ],
    [
      'a withheld field goes and one that cannot be read is left',
      board([
        panel('p1', { contact: 'who' }),
        panel('p2', { contact: 'who' }, GONE),
      ]),
      { action: 'remove_panel', panelId: 'p1' },
    ],
    [
      'one of two that cannot be read goes',
      board([
        panel('p1', { contact: 'who' }, GONE),
        panel('p2', { contact: 'who' }, { view: 'gone-too' }),
      ]),
      unbind('p1'),
    ],
    [
      'a view that cannot be read is replaced by one of plain data',
      board([panel('p1', { contact: 'who' }, GONE)]),
      show('p1', 'system:plain:all'),
    ],
  ])('is refused where %s', async (_what, config, edit) => {
    const { runtime, call } = await openBoard(config, undefined, [
      { ...orders({}), id: 'plain' },
    ]);
    const before = runtime.getSnapshot();
    const refused = await call('dashboard_control', edit);
    expect(refused).toMatchObject({ ok: false, code: 'forbidden' });
    expect(refused.message).toContain('"who"');
    expect(JSON.stringify(refused)).not.toContain(PHONE);
    expect(refused.hint).toContain('ask the user');
    // Tried on a rehearsal: the board and its history are as they were.
    expect(runtime.getSnapshot()).toBe(before);
    const seen = await call('view_inspect');
    expect(JSON.stringify(seen)).not.toContain(PHONE);
  });

  it.each<[string, Partial<DashboardViewConfig>, ToolJsonObject]>([
    [
      'one that cannot be read goes and a withheld field still says it',
      board([
        panel('p1', { contact: 'who' }),
        panel('p2', { contact: 'who' }, GONE),
      ]),
      { action: 'remove_panel', panelId: 'p2' },
    ],
    [
      'a withheld field is exchanged for another',
      board([panel('p1', { contact: 'who' })], {
        fields: [text('who', PHONE)],
      }),
      bind('p1', 'phone2'),
    ],
    [
      'the field it has is bound again',
      board([panel('p1', { contact: 'who' })]),
      bind('p1', 'contact'),
    ],
    [
      'its panel is given the view it has',
      board([panel('p1', { contact: 'who' })]),
      show('p1', 'system:orders:all'),
    ],
    [
      'the filter goes, and its value with it',
      board([panel('p1', { contact: 'who' })]),
      filter('remove'),
    ],
  ])('goes through where %s', async (_what, config, edit) => {
    const pii = { level: 'pii', comparable: true } as const;
    const base = orders({ sensitivity: pii });
    const { call } = await openBoard(config, {
      ...base,
      fields: [
        ...base.fields,
        { name: 'phone2', label: 'Other', kind: 'string', sensitivity: pii },
      ],
    });
    expect(await call('dashboard_control', edit)).toMatchObject({ ok: true });
    expect(JSON.stringify(await call('view_inspect'))).not.toContain(PHONE);
  });

  it('says of a wire that cannot be read that it cannot be read yet', async () => {
    const { call } = await openBoard(
      board([panel('p1', { contact: 'who' }, GONE)]),
    );
    const refused = await call('dashboard_control', unbind('p1'));
    expect(refused.message).toContain('cannot be read yet');
    expect(refused.message).not.toContain('to a withheld field');
    expect(refused.hint).toContain('view_inspect');
  });

  it('goes by what an undo or a redo leaves, not by its name', async () => {
    const { runtime, call } = await openBoard(
      board([panel('p1', { contact: 'who' }), panel('p2', {})]),
    );
    const plainly = async (action: string) =>
      (await call('dashboard_control', { action })).code;
    // The user rewires the filter to a plain field, and takes it back.
    runtime.setBuilding(true);
    runtime.bindPanel('who', 'p2', 'warehouse');
    runtime.unbindPanels('who', ['p1']);
    expect(await plainly('undo')).toBeUndefined();
    expect(runtime.wiredFields('who')).toHaveLength(2);
    const { history } = runtime.getSnapshot();
    expect(await plainly('redo')).toBe('forbidden');
    expect(runtime.getSnapshot().history).toBe(history);
    expect(runtime.redo()).toMatchObject({ command: 'unbindPanels' });
  });

  it('leaves the next filter of its name nothing it held', async () => {
    const { runtime, call } = await openBoard(
      board([panel('p1', { contact: 'filter-1', warehouse: 'where' })], {
        fields: [text('filter-1'), text('where')],
      }),
    );
    runtime.setFilterValue('filter-1', [PHONE]);
    const manage = (filterSpec: ToolJsonObject) =>
      call('dashboard_control', { action: 'manage_filter', filterSpec });
    expect(await manage({ op: 'remove', name: 'filter-1' })).toMatchObject({
      ok: true,
    });
    expect(await manage({ op: 'add', label: 'Next' })).toMatchObject({
      filterName: 'filter-1',
    });
    expect(
      await manage({
        op: 'bind',
        name: 'filter-1',
        panelId: 'p1',
        panelField: 'status',
      }),
    ).toMatchObject({ ok: true });
    expect(runtime.getSnapshot().filters.values).toEqual({});
  });

  it('is built by a tool with its default first, as any other', async () => {
    const { call } = await openBoard(board([panel('p1', {})], { fields: [] }));
    const added = await call('dashboard_control', {
      action: 'manage_filter',
      filterSpec: { op: 'add', label: 'Where', defaultValue: ['CN'] },
    });
    const name = added.filterName as string;
    expect(
      await call('dashboard_control', {
        action: 'manage_filter',
        filterSpec: { op: 'bind', name, panelId: 'p1', panelField: 'status' },
      }),
    ).toMatchObject({ ok: true });
    const [seen] = (await call('view_inspect')).filters as ToolJsonObject[];
    expect(seen).toMatchObject({ name, value: ['CN'] });
  });
});

describe('a board whose panels cannot be read', () => {
  // Orders with no field withheld.
  const free = ordersDefinition();

  it('lets a tool take off or replace a dead one where nothing is withheld', async () => {
    for (const edit of [
      { action: 'remove_panel', panelId: 'p1' },
      show('p1', 'system:orders:all'),
      unbind('p1'),
    ]) {
      const { call } = await openBoard(
        board(
          [
            panel('p1', { warehouse: 'who' }, GONE),
            panel('p2', { warehouse: 'who' }),
          ],
          { fields: [text('who', 'CN')] },
        ),
        free,
      );
      expect(await call('dashboard_control', edit)).toMatchObject({ ok: true });
    }
    // A filter with no wire is shown there too.
    const { call } = await openBoard(
      board([], { fields: [text('who', 'CN')] }),
      free,
    );
    const [who] = (await call('view_inspect')).filters as ToolJsonObject[];
    expect(who).toMatchObject({ value: ['CN'] });
  });

  it('is not taken for one that withholds nothing while its data is unknown', async () => {
    const own = (id: string, definitionId: string, panelField: string) => ({
      id,
      kind: 'view',
      owned: {
        definitionId,
        config: { kind: 'record', filter: { op: 'and', children: [] } },
      },
      bindings: [{ dashboardField: 'who', panelField }],
      layout: { x: 0, y: 0, w: 6, h: 4 },
    });
    for (const waits of [
      own('p1', 'late', 'contact'),
      panel('p1', { contact: 'who' }, { view: 'system:late:all' }),
    ]) {
      const { engine, call } = await openBoard(board([waits]), free);
      expect(engine.definitions.has('late')).toBe(false);
      expect(await call('dashboard_control', unbind('p1'))).toMatchObject({
        code: 'forbidden',
      });
    }
  });

  it.each<[string, unknown]>([
    ['no bindings', [{ ...panel('p1', {}), bindings: undefined }]],
    ['bindings that are no list', [{ ...panel('p1', {}), bindings: {} }]],
    ['a binding that is none', [{ ...panel('p1', {}), bindings: [null] }]],
    ['a panel that is none', [null]],
    ['no panels', undefined],
  ])(
    'is registered and read where it is stored with %s',
    async (_w, panels) => {
      const engine = engineOf(orders({}), board(panels));
      const runtime = await engine.open('b1');
      const registry = createViewToolRegistry();
      createViewEngineTools({ registry });
      expect(() =>
        registry.registerSurface({
          kind: 'dashboard',
          targetId: 'it',
          surfaceRole: 'workbench',
          engine,
          runtime,
        } as Parameters<typeof registry.registerSurface>[0]),
      ).not.toThrow();
      const inspect = createViewEngineTools({ registry }).find(
        tool => tool.name === 'view_inspect',
      )!;
      const seen = await inspect.execute(
        { include: ['filters'] },
        { signal: new AbortController().signal },
      );
      expect(JSON.stringify(seen)).not.toContain(PHONE);
    },
  );
});

describe('what a board handed a panel', () => {
  it('is not shown for the value of another filter wired there since', async () => {
    const { runtime, call } = await openBoard(
      board(
        [
          panel('p1', { contact: 'who' }, { tab: 't1' }),
          panel('p2', { warehouse: 'who' }, { tab: 't2' }),
        ],
        { tabs, fields: [text('who'), text('where')] },
      ),
    );
    runtime.setFilterValue('who', [PHONE]);
    runtime.showTab('t2');
    const scope = () =>
      JSON.stringify(runtime.panelRuntime('p2')?.scopeFilter ?? null);
    await expect.poll(scope, { timeout: 2_000 }).toContain(PHONE);
    runtime.showTab('t1');
    // The other panel's wire still says it is withheld, so this one may go.
    expect(await call('dashboard_control', unbind('p2'))).toMatchObject({
      ok: true,
    });
    await call('dashboard_control', {
      action: 'manage_filter',
      filterSpec: {
        op: 'bind',
        name: 'where',
        panelId: 'p2',
        panelField: 'warehouse',
      },
    });
    await call('dashboard_control', {
      action: 'set_filter',
      filterName: 'where',
      filterValue: ['CN'],
    });
    expect(scope()).toContain(PHONE);
    const read = async () =>
      (
        (await call('view_inspect', { panelId: 'p2' })).panelDetail as {
          query: ToolJsonObject;
        }
      ).query.lockedScopeFilterSummary as string[];
    expect((await read()).join()).toContain(REDACTED_VALUE);
    expect(
      await call('dashboard_control', { action: 'open_panel', panelId: 'p2' }),
    ).not.toMatchObject({ ok: true });
    // Run again, it is under the filter it has now, which is shown.
    runtime.showTab('t2');
    await expect.poll(scope, { timeout: 2_000 }).toContain('CN');
    expect((await read()).join()).toContain('CN');
  });

  it('is in no message of a source that repeats a lookup’s query', async () => {
    const definition = orders({
      sensitivity: { level: 'pii', comparable: true },
    });
    for (const [marked, isShown] of [
      [definition, false],
      [ordersDefinition(), true],
    ] as const) {
      const { runtime, call } = await openBoard(
        board([panel('p2', { warehouse: 'who' })], {
          fields: [text('who')],
        }),
        marked,
      );
      runtime.setFilterValue('who', [PHONE]);
      runtime.apply();
      const child = runtime.panelRuntime('p2')!;
      child.valueCandidates = field => ({
        field,
        search: () => Promise.reject(new Error(`no: ${PHONE}`)),
      });
      const asked = call('field_lookup_values', {
        panelId: 'p2',
        field: 'status',
        mode: 'value_candidates',
      });
      if (isShown) await expect(asked).rejects.toThrow('no:');
      else expect(JSON.stringify(await asked)).not.toContain(PHONE);
    }
  });
});
