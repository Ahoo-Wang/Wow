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
import {
  AggregationDateUnit,
  AggregationExpressionOperator,
  DerivedExpressionType,
  AggregationGroupType,
} from '@ahoo-wang/wow-client/dsl';
import type { ToolJsonObject } from '../../src/core/contract.js';
import type {
  AnalysisViewConfig,
  DashboardViewConfig,
  DataViewDefinition,
  FilterNode,
} from '@ahoo-wang/wow-view-engine';
import { REDACTED_VALUE } from '../../src/view/redact.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import {
  maskHaving,
  withheldPaths,
} from '../../src/view/withheldConditions.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  recordConfig,
} from '../fixtures.js';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardRuntime,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  engineOf,
  is,
  openBoard,
  orders,
  PHONE,
  toolsOver,
} from './withheldOrdersFixture.js';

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
    expect(refused.hint).toMatch(/ask the user/i);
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

  it('says of a wire that cannot be read whether it may be yet', async () => {
    const refusal = async (view: string) => {
      const { call } = await openBoard(
        board([panel('p1', { contact: 'who' }, { view })]),
      );
      return call('dashboard_control', unbind('p1'));
    };
    const gone = await refusal('gone');
    expect(gone.message).toContain('cannot be read:');
    expect(gone.message).not.toContain('to a withheld field');
    expect(gone.hint).not.toContain('view_inspect');
    // Its data may be registered later.
    const late = await refusal('system:late:all');
    expect(late.message).toContain('cannot be read yet');
    expect(late.hint).toContain('view_inspect');
  });

  it('offers no clearing of what a tool cannot clear', async () => {
    const own = {
      ...text('who'),
      options: [{ value: PHONE, label: 'Alice' }],
    };
    for (const held of [
      { fields: [own] },
      { fields: [text('who')], fixed: is('who', PHONE) },
    ]) {
      const { call } = await openBoard(
        board([panel('p1', { contact: 'who' })], held),
      );
      for (const edit of [
        unbind('p1'),
        { action: 'remove_panel', panelId: 'p1' },
      ]) {
        const refused = await call('dashboard_control', edit);
        expect(refused).toMatchObject({ ok: false, code: 'forbidden' });
        expect(refused.hint).not.toContain('Clear the filter');
      }
      const seen = await call('view_inspect');
      expect(JSON.stringify(seen)).not.toContain('Alice');
      expect(JSON.stringify(seen)).not.toContain(PHONE);
    }
  });

  it('gives a new filter no name the fixed scope still holds', async () => {
    const { runtime, call } = await openBoard(
      board([panel('p1', {})], {
        fields: [],
        fixed: is('filter-1', PHONE),
      }),
    );
    const added = await call('dashboard_control', {
      action: 'manage_filter',
      filterSpec: { op: 'add', label: 'Next' },
    });
    expect(added.filterName).toBe('filter-2');
    expect(runtime.getSnapshot().draft.fields).toHaveLength(1);
  });

  it('reads a stored filter whose name is none as none', async () => {
    const { call } = await openBoard(
      board([panel('p1', { contact: 'who' })], {
        fields: [{ ...text('who', PHONE) }, { ...text('x'), name: 7 }, null],
      }),
    );
    expect(await call('dashboard_control', unbind('p1'))).toMatchObject({
      code: 'forbidden',
    });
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

  it('does not make a bind again once the filter holds a value', async () => {
    const { runtime, call } = await openBoard(
      board([panel('p1', { contact: 'who' })], { fields: [text('who')] }),
    );
    expect(
      await call('dashboard_control', bind('p1', 'warehouse')),
    ).toMatchObject({ ok: true });
    expect(await call('dashboard_control', { action: 'undo' })).toMatchObject({
      ok: true,
    });
    runtime.setFilterValue('who', [PHONE]);
    expect(await call('dashboard_control', { action: 'redo' })).toMatchObject({
      code: 'forbidden',
    });
    expect(JSON.stringify(await call('view_inspect'))).not.toContain(PHONE);
  });

  it.each<[string, ToolJsonObject]>([
    ['an unknown op', filter('frob')],
    ['no filter spec', { action: 'manage_filter' }],
    ['no tab spec', { action: 'manage_tab' }],
    ['an unknown tab op', { action: 'manage_tab', tabSpec: { op: 'frob' } }],
    ['a retype with no type', filter('retype')],
    ['a retype to a type there is not', filter('retype', { type: 'colour' })],
    ['an add of a type there is not', filter('add', { type: 'colour' })],
    ['a bind with no panel', filter('bind', { panelField: 'warehouse' })],
    ['a bind with no field', filter('bind', { panelId: 'p1' })],
    ['an unbind with no panel', filter('unbind', { panelId: ' ' })],
    ['a panel removed with no id', { action: 'remove_panel' }],
    [
      'a tab removed with no id',
      { action: 'manage_tab', tabSpec: { op: 'remove' } },
    ],
  ])('is told what is wrong with an edit of %s', async (_, args) => {
    const { call } = await openBoard(board([panel('p1', { contact: 'who' })]));
    expect(await call('dashboard_control', args)).toMatchObject({
      code: 'invalid_arguments',
    });
  });

  it.each<[string, ToolJsonObject]>([
    ['given the type it has', filter('retype', { type: 'text' })],
    ['bound to a field the panel lacks', bind('p1', 'nope')],
    ['bound to a field of another type', bind('p1', 'amount')],
  ])(
    'is not refused for a filter %s, which the engine leaves as it is',
    async (_, args) => {
      const { runtime, call } = await openBoard(
        board([panel('p1', { contact: 'who' })]),
      );
      const before = runtime.getSnapshot().draft;
      expect(await call('dashboard_control', args)).not.toMatchObject({
        code: 'forbidden',
      });
      expect(runtime.wiredFields('who')).toHaveLength(1);
      expect(runtime.getSnapshot().draft.panels).toEqual(before.panels);
    },
  );

  it.each<[string, ToolJsonObject]>([
    ['a panel is removed', { action: 'remove_panel', panelId: 'p1' }],
    ['a filter is removed', filter('remove')],
    ['a filter is given another type', filter('retype', { type: 'number' })],
    ['a filter is unbound', unbind('p1')],
  ])(
    'answers when %s on a board stored with an empty entry',
    async (_, args) => {
      const { call } = await openBoard(
        board([null, panel('p1', { warehouse: 'who' })], {
          fields: [null, text('who', PHONE)],
        }),
      );
      const answer = await call('dashboard_control', args);
      expect(answer).toHaveProperty('ok');
    },
  );

  it('does not go back to a saved board where it is wired to a shown field only', async () => {
    const { engine, runtime } = await openBoard(
      board([panel('p1', { warehouse: 'who' })], { fields: [text('who')] }),
    );
    const call = toolsOver(engine, runtime, { surfaceRole: 'embed' });
    runtime.setBuilding(true);
    runtime.bindPanel('who', 'p1', 'contact');
    runtime.setFilterValue('who', [PHONE]);
    expect(await call('dashboard_control', { action: 'revert' })).toMatchObject(
      { code: 'forbidden' },
    );
    expect(runtime.wiredFields('who')).toHaveLength(1);
    expect(JSON.stringify(await call('view_inspect'))).not.toContain(PHONE);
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

  it('keeps a saved view that could not be opened as one whose data may withhold', async () => {
    const engine = new ViewEngine({
      resources: [
        { definition: { id: 'board', kind: 'dashboard', title: 'Board' } },
        { definition: free, source: memorySource([]) },
      ],
      store: new MemoryViewStore({
        instances: [
          {
            id: 'v1',
            definitionId: 'later',
            title: 'Later',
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
            config: dashboardConfig(
              board([panel('p1', { contact: 'who' }, { view: 'v1' })]),
            ),
          },
        ],
      }),
    });
    const runtime = (await engine.open('b1')) as DashboardRuntime;
    await runtime.ready();
    const call = toolsOver(engine, runtime);
    expect(JSON.stringify(await call('view_inspect'))).not.toContain(PHONE);
    expect(
      await call('dashboard_control', {
        action: 'remove_panel',
        panelId: 'p1',
      }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(JSON.stringify(await call('view_inspect'))).not.toContain(PHONE);
  });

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
    // Only where the board holds a value its rule withholds: a board whose
    // values are all shown keeps the source's reason.
    for (const [marked, wired, isShown] of [
      [definition, 'contact', false],
      [definition, 'warehouse', true],
      [ordersDefinition(), 'warehouse', true],
    ] as const) {
      const { runtime, call } = await openBoard(
        board([panel('p2', { [wired]: 'who' })], {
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

describe('what else says the value a filter holds', () => {
  const pii = { level: 'pii', comparable: true } as const;
  const DAY = {
    type: 'absolute',
    from: '1987-03-04T00:00:00.000Z',
    to: '1987-03-04T23:59:59.999Z',
  };
  /** Orders by the time they were made, or by a withheld birthday. */
  const timed = (id: string, timeField: string): DataViewDefinition => {
    const base = orders({});
    return {
      ...base,
      id,
      timeField,
      fields: [
        ...base.fields,
        { name: 'createdAt', label: 'Created', kind: 'datetime' },
        { name: 'born', label: 'Born', kind: 'datetime', sensitivity: pii },
      ],
      analysis: {
        ...base.analysis!,
        fields: [
          ...base.analysis!.fields,
          {
            field: 'createdAt',
            groups: [AggregationGroupType.DATE_HISTOGRAM],
            functions: [],
            dateUnits: [AggregationDateUnit.DAY],
          },
        ],
      },
    } as DataViewDefinition;
  };
  const when = { name: 'when', label: 'When', kind: 'datetime', default: DAY };

  it('is not the filter of a trend card that reads the day its board holds', async () => {
    const card = analysisConfig({
      filter: {
        op: 'and',
        children: [
          {
            field: 'createdAt',
            operator: 'between',
            value: { type: 'relative', amount: 7, unit: 'day' },
          },
        ],
      },
      groups: [
        {
          alias: 'day',
          field: 'createdAt',
          type: AggregationGroupType.DATE_HISTOGRAM,
          unit: AggregationDateUnit.DAY,
        },
      ],
      chart: {
        type: 'metric',
        metric: { metric: 'orders', trend: { x: 'day' } },
      },
    } as unknown as Partial<AnalysisViewConfig>);
    const { runtime, call } = await openBoard(
      board(
        [
          panel('p1', { born: 'when' }),
          {
            ...panel('p2', { createdAt: 'when' }),
            instanceId: undefined,
            owned: { definitionId: 'orders', config: card },
          },
        ],
        { fields: [when] },
      ),
      timed('orders', 'createdAt'),
    );
    runtime.apply();
    await expect
      .poll(() => runtime.panelRuntime('p2')?.getSnapshot().query.status, {
        timeout: 2_000,
      })
      .toBe('success');
    const seen = await call('view_inspect', {
      panelId: 'p2',
      include: ['data', 'insights', 'filters'],
    });
    expect(JSON.stringify(seen)).not.toContain('1987');
    expect(JSON.stringify(seen)).toContain(`Created between ${REDACTED_VALUE}`);
  });

  it('is withheld while a panel its time filter will reach is not known', async () => {
    const { call } = await openBoard(
      board(
        [
          panel('p1', {}),
          {
            ...panel('p2', {}),
            instanceId: undefined,
            owned: {
              definitionId: 'late',
              config: recordConfig(),
            },
          },
        ],
        { fields: [when] },
      ),
      timed('orders', 'createdAt'),
    );
    const seen = await call('view_inspect');
    expect(JSON.stringify(seen)).not.toContain('1987');
    expect(
      await call('dashboard_control', {
        action: 'remove_panel',
        panelId: 'p2',
      }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
  });

  it('is not the name of a metric worked out from one it narrows', async () => {
    const base = orders({ sensitivity: pii });
    const engine = engineOf({
      ...base,
      analysis: { ...base.analysis!, expressions: true },
    });
    const runtime = engine.create('orders', {
      title: 'Share',
      audience: 'personal',
      config: analysisConfig({
        metrics: [
          { type: 'count', alias: 'theirs', filter: is('contact', PHONE) },
          { type: 'count', alias: 'n' },
          {
            type: 'derived',
            alias: 'share',
            expression: {
              type: DerivedExpressionType.BINARY,
              operator: AggregationExpressionOperator.DIVIDE,
              left: {
                type: DerivedExpressionType.METRIC_REF,
                metric: 'theirs',
              },
              right: { type: DerivedExpressionType.METRIC_REF, metric: 'n' },
            },
          },
        ],
      } as unknown as Partial<AnalysisViewConfig>),
    });
    expect(runtime.getSnapshot().issues).toEqual([]);
    runtime.apply();
    await expect
      .poll(() => runtime.getSnapshot().query.status, { timeout: 2_000 })
      .toBe('success');
    const call = toolsOver(engine, runtime);
    const answers = [
      await call('view_inspect', { include: ['data', 'insights'] }),
      await call('view_explore', { action: 'export_csv' }),
    ];
    expect(answers[1]).toMatchObject({ ok: true });
    expect(JSON.stringify(answers)).not.toContain(PHONE);
    expect(JSON.stringify(answers)).toContain('with a condition');
  });

  it('is withheld by any of two metrics stored under one alias', () => {
    const withholds = withheldPaths(orders({ sensitivity: pii }));
    const shown = maskHaving(
      {
        metrics: [
          { type: 'any', alias: 'x', field: 'contact' },
          { type: 'count', alias: 'x' },
        ],
        having: { type: 'condition', metric: 'x', operator: 'gt', value: 7 },
      } as unknown as AnalysisViewConfig,
      withholds,
    );
    expect(shown).toMatchObject({ withheld: true });
  });
});
