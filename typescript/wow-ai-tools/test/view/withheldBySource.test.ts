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
 * What only the source marks as withheld, told by no definition: withheld by
 * every tool, of a view nobody has opened too.
 */

import {
  AggregationGroupType,
  SensitivityLevel,
  type FieldDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardViewConfig,
  type DataViewDefinition,
  type RecordViewRuntime,
  type RuntimeEnvironment,
} from '@ahoo-wang/wow-view-engine';
import { definitionInForce } from '@ahoo-wang/wow-view-engine/spi';
import { describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { ownedLaneRefusal } from '../../src/view/inspectRecord.js';
import { resolveManageEffect } from '../../src/view/manageViewConfirm.js';
import { readOwnedPanel } from '../../src/view/ownedPanelFilters.js';
import { REDACTED_VALUE } from '../../src/view/redact.js';
import {
  analysisConfig,
  dashboardConfig,
  deferred,
  ordersDefinition,
  recordConfig,
  testEnvironment,
  testSource,
} from '../fixtures.js';
import {
  describedField,
  ordersDescriptor,
  read,
} from '../fixtures/descriptor.js';
import { is, toolsOver } from './withheldOrdersFixture.js';

const pii = {
  sensitivity: { level: 'pii', comparable: true, aggregatable: true },
} as const;
const byBuyer = analysisConfig({
  groups: [{ alias: 'g', field: 'buyer', type: AggregationGroupType.TERMS }],
  layout: 'chart',
  chart: { type: 'pie', pie: { category: 'g', value: 'orders' } },
} as never);
const byCustomer = recordConfig({ filter: is('customer', 'Ada') });

/** Orders whose definition marks nothing. */
function orders(more: Partial<DataViewDefinition> = {}): DataViewDefinition {
  const base = ordersDefinition();
  return ordersDefinition({
    fields: [
      ...base.fields,
      {
        name: 'buyer',
        label: 'Buyer',
        kind: 'enum',
        options: [{ value: 'A', label: 'Ada' }],
      },
      { name: 'place', label: 'Place', kind: 'string' },
    ],
    record: { ...base.record!, layouts: ['table', 'kanban'] },
    analysis: {
      count: true,
      fields: [
        ...base.analysis!.fields,
        { field: 'buyer', groups: [AggregationGroupType.TERMS], functions: [] },
      ],
    },
    metrics: [
      'buyer',
      'customer',
      'place.phone',
      'place.tel',
      'place.hall',
    ].map(field => ({
      name: field,
      title: field,
      metric: {
        type: 'count',
        alias: 'n',
        filter: { op: 'eq', field, value: 'Ada' },
      },
    })) as never,
    views: [
      { id: 'all', title: 'All', config: recordConfig() },
      {
        id: 'hers',
        title: 'Orders of Ada',
        config: recordConfig({ filter: is('buyer', 'A') }),
      },
    ],
    ...more,
  });
}

/** What the source says of itself: a buyer, and a phone inside a place, are personal. */
const described = () => {
  const said = ordersDescriptor();
  return read({
    ...said,
    fields: [
      ...said.fields,
      describedField('buyer', pii),
      describedField('place'),
      describedField('place.phone', { ...pii, aliases: ['place.tel'] }),
    ],
  });
};

/** The tools over an engine none of whose views is open, and its source's reads. */
function closed({
  definition = orders(),
  board,
  describe = vi.fn(() => Promise.resolve(described())),
  answer = Promise.resolve(),
  environment,
  saved = byCustomer,
}: {
  readonly definition?: DataViewDefinition;
  readonly board?: Partial<DashboardViewConfig>;
  readonly describe?: (() => Promise<ReturnType<typeof read>>) | null;
  readonly answer?: Promise<void>;
  readonly environment?: RuntimeEnvironment;
  readonly saved?: typeof byCustomer;
} = {}) {
  const engine = new ViewEngine({
    ...(environment ? { environment } : {}),
    resources: [
      {
        definition,
        source: testSource({
          ...(describe ? { describe } : {}),
          aggregate: () =>
            answer.then(() => ({ rows: [{ g: 'A', orders: 2 }] })) as never,
          paged: () =>
            Promise.resolve({
              total: 1,
              exact: true,
              list: [
                {
                  id: 'o-1',
                  buyer: 'A',
                  place: { hall: 'H1', phone: '138', tel: '138' },
                },
              ],
            }),
        }),
      },
      {
        definition: {
          id: 'board',
          kind: 'dashboard',
          title: 'Board',
          views: [
            { id: 'main', title: 'Main', config: dashboardConfig(board) },
          ],
        },
      },
    ],
    store: new MemoryViewStore({
      instances: [
        {
          id: 'dropped',
          definitionId: 'orders',
          title: 'For Ada',
          scope: 'personal',
          revision: '1',
          config: saved,
        },
      ],
    }),
  });
  const registry = createViewToolRegistry();
  registry.setHostContext({ engine });
  const tools = createViewEngineTools({ registry, profile: 'full' });
  const tool = (name: string) => tools.find(each => each.name === name)!;
  const call = async (name: string, args: ToolJsonObject) =>
    (await tool(name).execute(args, {
      signal: new AbortController().signal,
    })) as ToolJsonObject;
  const open = async (id: string, more: object = {}) => {
    const runtime = await engine.open(id);
    registry.registerSurface({
      kind: runtime.kind,
      targetId: id,
      surfaceRole: 'workbench',
      engine,
      runtime,
      ...more,
    } as Parameters<typeof registry.registerSurface>[0]);
    return runtime;
  };
  return { engine, describe, tool, call, open };
}

const adHoc = (config: object) => ({
  action: 'open_ad_hoc',
  targetDefinitionId: 'orders',
  resolveLabels: true,
  adHoc: {
    kind: (config as { kind: string }).kind,
    config,
    showInWorkbench: false,
  },
});

describe('a field only the source marks, in a view nobody has opened', () => {
  it('is withheld in an analysis asked beside the page', async () => {
    // Unknown sensitivity levels are read as confidential and refused from
    // aggregation by narrowing; display with aggregatable: true still runs
    // and is withheld from the assistant's insights.
    const { call: callUnknown } = closed();
    const refused = await callUnknown('view_explore', adHoc(byBuyer) as never);
    expect(refused).toMatchObject({ ok: false, code: 'validation_failed' });
    expect(JSON.stringify(refused)).not.toContain('Ada');

    const aggregatableDisplay = {
      sensitivity: {
        level: SensitivityLevel.DISPLAY,
        comparable: true,
        aggregatable: true,
      },
    } as const;
    const said = ordersDescriptor();
    const { call } = closed({
      describe: () =>
        Promise.resolve(
          read({
            ...said,
            fields: [
              ...said.fields,
              describedField('buyer', aggregatableDisplay),
            ],
          }),
        ),
    });
    const answer = await call('view_explore', adHoc(byBuyer) as never);
    expect(answer).toMatchObject({
      ok: true,
      insights: { withheld: expect.any(String) },
    });
    expect(JSON.stringify(answer)).not.toContain('Ada');
  });

  /** What an analysis tells whose source describes itself while it runs. */
  const describedMeanwhile = async (said: ReturnType<typeof read>) => {
    const { environment, advance } = testEnvironment();
    const describe = deferred<ReturnType<typeof read>>();
    const answer = deferred<void>();
    const { engine, call } = closed({
      describe: () => describe.promise,
      answer: answer.promise,
      environment,
    });
    const told = call('view_explore', adHoc(byBuyer) as never);
    // Asked past the time an opening view waits for its source's words.
    await expect
      .poll(() => {
        advance(10_000);
        return engine.openRuntimes()[0]?.getSnapshot().query.status;
      })
      .toBe('loading');
    describe.resolve(said);
    await expect
      .poll(() => engine.openRuntimes()[0]?.definition)
      .toHaveProperty('narrowing');
    answer.resolve();
    return told;
  };

  it('is withheld in one asked before the source said so, by when it answers', async () => {
    const answer = await describedMeanwhile(described());
    expect(answer).toMatchObject({
      ok: true,
      insights: { withheld: expect.any(String) },
    });
    expect(JSON.stringify(answer)).not.toContain('Ada');
  });

  it('is told by its label where the source renames it and marks nothing', async () => {
    const said = ordersDescriptor();
    const answer = await describedMeanwhile(
      read({
        ...said,
        fields: [
          ...said.fields,
          { ...describedField('customer'), aliases: ['buyer'] },
        ],
      }),
    );
    expect(answer).toMatchObject({ resolvedLabels: { g: { A: 'Ada' } } });
  });

  it('opens nothing for a call taken back while the source is asked', async () => {
    const describe = deferred<ReturnType<typeof read>>();
    const { tool, open } = closed({ describe: () => describe.promise });
    const navigate = vi.fn();
    await open('system:board:main', { explore: { navigate } });
    const call = new AbortController();
    const { adHoc: asked, ...rest } = adHoc(byBuyer);
    const answer = tool('view_explore').execute(
      { ...rest, adHoc: { ...asked, showInWorkbench: true } } as never,
      { signal: call.signal },
    );
    call.abort();
    describe.resolve(described());
    expect(await answer).toMatchObject({ code: 'aborted' });
    expect(navigate).not.toHaveBeenCalled();
  });

  it('is no lane of a kanban asked beside the page', async () => {
    const { call } = closed();
    const kanban = recordConfig({
      layout: 'kanban',
      kanban: { lane: 'buyer' },
    } as never);
    expect(await call('view_explore', adHoc(kanban) as never)).toMatchObject({
      ok: false,
    });
  });

  it('is withheld in the titles the catalogue lists', async () => {
    const { call } = closed();
    const { views } = await call('catalog_discover', {
      action: 'list',
      scope: 'views',
      definitionId: 'orders',
    });
    expect(views).toEqual([
      expect.objectContaining({ id: 'system:orders:all', title: 'All' }),
      expect.objectContaining({ id: 'system:orders:hers', title: 'Orders' }),
      // Its condition is on a name the definition lacks.
      expect.objectContaining({ id: 'dropped', title: 'Orders' }),
    ]);
  });

  it('is withheld in the schema of its definition, a part of a field too', async () => {
    const { call } = closed();
    const schema = await call('catalog_discover', {
      action: 'view_schema',
      definitionId: 'orders',
    });
    expect(schema.systemViews).toMatchObject([
      { title: 'All' },
      { title: 'Orders' },
    ]);
    expect(
      (schema.metrics as readonly { metric: ToolJsonObject }[]).map(
        ({ metric }) => metric.filter,
      ),
    ).toEqual([
      { op: 'eq', field: 'buyer', withheld: true },
      { op: 'eq', field: 'customer', withheld: true },
      { op: 'eq', field: 'place.phone', withheld: true },
      { op: 'eq', field: 'place.tel', withheld: true },
      { op: 'eq', field: 'place.hall', withheld: true },
    ]);
  });

  it.each<[string, (() => Promise<ReturnType<typeof read>>) | null, object]>([
    ['fails', () => Promise.reject(new Error('down')), { value: 'Ada' }],
    ['never answers', () => new Promise(() => {}), { value: 'Ada' }],
    ['does not describe itself', null, { value: 'Ada' }],
    [
      'marks nothing',
      () => Promise.resolve(read(ordersDescriptor())),
      { value: 'Ada' },
    ],
    ['marks it', () => Promise.resolve(described()), { withheld: true }],
  ])(
    'has a condition shown in the schema by the paths its definition lists alone, where the source %s',
    async (_does, describe, listed) => {
      const { environment, advance } = testEnvironment();
      const { call } = closed({ describe, environment });
      const asked = call('catalog_discover', {
        action: 'view_schema',
        definitionId: 'orders',
      });
      const answered = vi.fn();
      void asked.then(answered);
      await vi.waitFor(() => {
        advance(10_000);
        expect(answered).toHaveBeenCalled();
      });
      const { metrics } = await asked;
      expect(metrics).toMatchObject(
        [
          ['buyer', listed],
          ['customer', { withheld: true }],
          ['place.phone', { withheld: true }],
          ['place.tel', { withheld: true }],
          ['place.hall', { withheld: true }],
        ].map(([field, says]) => ({
          metric: { filter: { field, ...(says as object) } },
        })),
      );
      expect(JSON.stringify(metrics).match(/Ada/g) ?? []).toHaveLength(
        'value' in listed ? 1 : 0,
      );
    },
  );

  it.each<[string, object, object]>([
    ['marks nothing', {}, { query: 'Ada' }],
    ['marks it', pii, { withheld: true }],
  ])(
    'has a search in the schema read by the name in force of a field its source renames, where the source %s',
    async (_does, mark, says) => {
      const said = ordersDescriptor();
      const { call } = closed({
        definition: orders({
          metrics: [
            {
              name: 'hers',
              title: 'Hers',
              metric: {
                type: 'count',
                alias: 'n',
                filter: { op: 'search', query: 'Ada', fields: ['buyer'] },
              },
            },
          ] as never,
        }),
        describe: () =>
          Promise.resolve(
            read({
              ...said,
              fields: [
                ...said.fields,
                describedField('purchaser', { ...mark, aliases: ['buyer'] }),
                describedField('place'),
              ],
            }),
          ),
      });
      const { metrics } = await call('catalog_discover', {
        action: 'view_schema',
        definitionId: 'orders',
      });
      expect(metrics).toMatchObject([
        { metric: { filter: { op: 'search', ...says } } },
      ]);
    },
  );

  it('has no values looked up by its definition', async () => {
    const { call, describe } = closed();
    expect(
      await call('field_lookup_values', {
        definitionId: 'orders',
        field: 'buyer',
        mode: 'resolve_ids',
        ids: ['A'],
      }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(describe).toHaveBeenCalledTimes(1);
  });

  it('is withheld in the title a view is managed under', async () => {
    const { engine } = closed();
    const asked = await resolveManageEffect(
      engine,
      null,
      { action: 'rename', instanceId: 'dropped', title: 'Hers' },
      new AbortController().signal,
      {},
    );
    expect(asked).toMatchObject({ effect: { view: { title: 'Orders' } } });
    const declared = await resolveManageEffect(
      engine,
      null,
      { action: 'duplicate', instanceId: 'system:orders:hers' },
      new AbortController().signal,
      {},
    );
    expect(declared).toMatchObject({ effect: { view: { title: 'Orders' } } });
  });

  it('is withheld in the title an open view is saved under', async () => {
    const { engine, open } = closed();
    const runtime = await open('system:orders:hers');
    const asked = await resolveManageEffect(
      engine,
      {
        targetId: 'hers',
        binding: { kind: 'record', targetId: 'hers', engine, runtime },
      } as never,
      { action: 'save' },
      new AbortController().signal,
      {},
    );
    expect(asked).toMatchObject({ effect: { view: { title: 'Orders' } } });
  });

  it('is no lane of a panel a board owns, once the source has said so', async () => {
    const { engine, open } = closed();
    const panel = {
      owned: {
        definitionId: 'orders',
        config: recordConfig({
          layout: 'kanban',
          kanban: { lane: 'buyer' },
        } as never),
      },
    };
    expect(ownedLaneRefusal(engine, panel)).toBeUndefined();
    await open('system:orders:all');
    expect(ownedLaneRefusal(engine, panel)).toMatchObject({ ok: false });
  });
});

describe('a field only the source marks, beside a board', () => {
  it('hides what a filter wired to nothing holds, once the source has said so', async () => {
    const { call, open } = closed({
      board: {
        fields: [
          { name: 'who', label: 'Who', kind: 'string' },
        ] as DashboardViewConfig['fields'],
      },
    });
    const board = await open('system:board:main');
    if (board.kind !== 'dashboard') throw new Error('expected dashboard');
    board.setFilterValue('who', ['Ada']);
    const who = async () =>
      JSON.stringify(
        (await call('view_inspect', { targetId: 'system:board:main' })).filters,
      );
    expect(await who()).toContain('Ada');
    await open('system:orders:all');
    expect(await who()).not.toContain('Ada');
  });

  it('hides the entities a filter lists where only marked fields name them', async () => {
    const people = { remote: 'people' } as const;
    const base = orders();
    const { call, open } = closed({
      definition: orders({
        fields: base.fields.map(field =>
          field.name === 'buyer' ? { ...field, ...people } : field,
        ),
      }),
      board: {
        fields: [
          { name: 'who', label: 'Who', kind: 'reference', ...people },
        ] as DashboardViewConfig['fields'],
      },
    });
    await open('system:board:main');
    const filters = async () =>
      (await call('view_inspect', { targetId: 'system:board:main' })).filters;
    expect(await filters()).not.toMatchObject([
      { withheld: expect.anything() },
    ]);
    await open('system:orders:all');
    expect(await filters()).toMatchObject([
      { withheld: 'lists the entities of sensitive fields' },
    ]);
  });

  it('takes no wire of a filter to it off by showing another view of its data', async () => {
    const { engine, open } = closed({
      board: {
        fields: [
          { name: 'who', label: 'Who', kind: 'enum' },
        ] as DashboardViewConfig['fields'],
        panels: [
          {
            id: 'p0',
            kind: 'view',
            instanceId: 'system:orders:all',
            bindings: [{ dashboardField: 'who', panelField: 'buyer' }],
            layout: { x: 0, y: 0, w: 6, h: 4 },
          },
        ] as DashboardViewConfig['panels'],
      },
    });
    const board = await open('system:board:main');
    if (board.kind !== 'dashboard') throw new Error('expected dashboard');
    await board.ready();
    board.setFilterValue('who', ['A']);
    expect(
      await toolsOver(engine, board)('dashboard_control', {
        action: 'update_panel',
        panelId: 'p0',
        panelSpec: { instanceId: 'system:orders:hers' },
      }),
    ).toMatchObject({ ok: true });
  });
});

describe('a board open while its source describes itself anew', () => {
  const PANELS = {
    'refers to': { instanceId: 'system:orders:all' },
    owns: { owned: { definitionId: 'orders', config: byBuyer } },
  };
  type Panel = keyof typeof PANELS;
  const panels = Object.keys(PANELS) as Panel[];
  const customer = (more = {}) =>
    describedField('customer', { ...more, aliases: ['buyer'] });
  const WITHHELD = {
    value: REDACTED_VALUE,
    withheld: 'is wired to a sensitive field',
  };
  const text = { name: 'buyer', label: 'Buyer', kind: 'string' };
  /** Orders whose buyer is any text, and whose definition marks a field. */
  const marking = (name: string) =>
    orders({
      record: ordersDefinition().record,
      fields: orders().fields.map(field => ({
        ...(field.name === 'buyer' ? text : field),
        ...(field.name === name ? pii : {}),
      })),
    });

  /**
   * Such a board, whose filter `who` holds Ada over a panel's `buyer`, open
   * once the source said `first`, or, without, once it was waited for in vain.
   */
  async function anew(
    panel: Panel,
    buyer: FieldDescriptor,
    {
      definition = orders(),
      first,
    }: {
      readonly definition?: DataViewDefinition;
      readonly first?: FieldDescriptor;
    } = { first: describedField('buyer') },
  ) {
    const said = (version: string, field: FieldDescriptor) => {
      const base = ordersDescriptor({ version });
      const others = [
        describedField('place'),
        describedField('place.phone', pii),
      ];
      return read({ ...base, fields: [...base.fields, field, ...others] });
    };
    const late = deferred<ReturnType<typeof read>>();
    const describe = vi
      .fn()
      .mockReturnValue(
        first ? Promise.resolve(said('1', first)) : late.promise,
      );
    const { environment, advance } = testEnvironment();
    const { engine } = closed({
      definition,
      describe,
      environment,
      board: {
        fields: [
          { name: 'who', label: 'Who', kind: 'string' },
          { name: 'where', label: 'Where', kind: 'string' },
        ] as DashboardViewConfig['fields'],
        panels: [
          {
            id: 'p0',
            kind: 'view',
            ...PANELS[panel],
            bindings: [
              { dashboardField: 'who', panelField: 'buyer' },
              { dashboardField: 'where', panelField: 'warehouse' },
            ],
            layout: { x: 0, y: 0, w: 6, h: 4 },
          },
        ] as DashboardViewConfig['panels'],
      },
    });
    const open = async () => {
      const board = await engine.open('system:board:main');
      if (board.kind !== 'dashboard') throw new Error('expected dashboard');
      board.setFilterValue('who', ['A']);
      const call = toolsOver(engine, board);
      return {
        board,
        call,
        control: (args: ToolJsonObject) => call('dashboard_control', args),
        who: async () =>
          ((await call('view_inspect')).filters as ToolJsonObject[])[0],
      };
    };
    const opening = open();
    const isOpen = vi.fn();
    void opening.then(isOpen);
    // No opening waits for its source's words past their deadline.
    await vi.waitFor(() => {
      if (!first) advance(10_000);
      expect(isOpen).toHaveBeenCalled();
    });
    const opened = await opening;
    // What the tools read of it before is no answer to what they read after.
    await opened.call('view_inspect');
    if (first) {
      describe.mockResolvedValue(said('2', buyer));
      // As long as a descriptor is held before it is asked for again.
      advance(5 * 60 * 1000);
      opened.board.refresh();
    } else late.resolve(said('2', buyer));
    await expect
      .poll(() => definitionInForce(engine, 'orders'))
      .toMatchObject({ narrowing: { version: '2' } });
    return { ...opened, open };
  }

  it.each(
    panels.flatMap(panel => [
      [panel, 'again', { first: describedField('buyer') }] as const,
      [
        panel,
        'later than it opened',
        { definition: marking('place') },
      ] as const,
    ]),
  )(
    'is judged by the name it read of a field in a panel it %s, the source describing itself %s',
    async (panel, _when, more) => {
      const edits: ToolJsonObject[] = [
        {
          action: 'manage_filter',
          filterSpec: { op: 'unbind', name: 'who', panelId: 'p0' },
        },
        { action: 'remove_panel', panelId: 'p0' },
      ];
      for (const edit of edits) {
        const { who, control } = await anew(panel, customer(), more);
        expect(await who()).toMatchObject({ value: ['A'] });
        expect(await who()).not.toHaveProperty('withheld');
        expect(await control(edit)).toMatchObject({ ok: true });
      }
    },
  );

  it.each(panels)(
    'withholds what its definition marks, and shows another view of it than the one it %s',
    async panel => {
      const { control, who } = await anew(panel, customer(), {
        definition: marking('buyer'),
        first: describedField('buyer'),
      });
      expect(await who()).toMatchObject(WITHHELD);
      expect(
        await control({
          action: 'update_panel',
          panelId: 'p0',
          panelSpec: { instanceId: 'system:orders:hers' },
        }),
      ).toMatchObject({ ok: true });
    },
  );

  it.each(panels)(
    'has no values of a field its definition marks looked up, in a panel it %s',
    async panel => {
      const { call, who } = await anew(panel, customer(), {
        definition: marking('buyer'),
      });
      const lookUp = (field: string) =>
        call('field_lookup_values', { source: 'dashboard_filter', field });
      expect(await lookUp('who')).toMatchObject({ code: 'forbidden' });
      expect(await lookUp('where')).toMatchObject({ ok: true });
      expect(await who()).toMatchObject(WITHHELD);
    },
  );

  it.each(panels)(
    'is judged by the new description once it is loaded again, for a panel it %s',
    async panel => {
      const shown = await anew(panel, customer());
      expect(await (await shown.open()).who()).toMatchObject({ value: ['A'] });
      const marked = await anew(panel, customer(pii));
      expect(await (await marked.open()).who()).toMatchObject(WITHHELD);
    },
  );
});

describe('a mask shown for what only the source marks', () => {
  it('is no value of a panel a board owns', async () => {
    const { engine, open } = closed();
    await open('system:orders:all');
    expect(
      readOwnedPanel(engine, {
        kind: 'view',
        owned: {
          definitionId: 'orders',
          config: analysisConfig({ filter: is('buyer', REDACTED_VALUE) }),
        },
      } as never),
    ).toMatchObject({ error: { code: 'invalid_arguments' } });
  });
});

describe('a part of a field that names none, which the source marks', () => {
  it('is masked in the record, under each of its names', async () => {
    const { call, open } = closed();
    const runtime = (await open('system:orders:all')) as RecordViewRuntime;
    await expect.poll(() => runtime.getSnapshot().query.status).toBe('success');
    const { rows } = await call('view_inspect', {
      targetId: 'system:orders:all',
      include: ['data'],
    });
    expect(rows).toMatchObject({
      items: [
        {
          cells: {
            buyer: REDACTED_VALUE,
            place: { hall: 'H1', phone: REDACTED_VALUE, tel: REDACTED_VALUE },
          },
        },
      ],
    });
  });
});

describe('another name of a withheld field, inside a field that names no part', () => {
  const masked = { scoped: true, maskedColumns: ['phone'] };
  const joined = {
    scoped: true,
    joinMasks: [{ source: 'crm.c', columns: ['phone'] }],
  };

  it.each<
    [
      string,
      {
        readonly field?: typeof pii;
        readonly source?: typeof pii;
        readonly declared?: DataViewDefinition['access'];
        readonly live?: DataViewDefinition['access'];
      },
    ]
  >([
    ['the source', { source: pii }],
    ['the definition', { field: pii }],
    ["the definition's masked columns", { declared: masked }],
    ["the source's masked columns", { live: masked }],
    ["the definition's join masks", { declared: joined }],
    ["the source's join masks", { live: joined }],
  ])(
    'is withheld in a record, a condition and a title, by %s',
    async (_by, { field, source, declared, live }) => {
      const base = orders();
      const said = ordersDescriptor(live ? { access: live } : {});
      const { call, open } = closed({
        saved: recordConfig({ filter: is('place.tel', 'Ada') }),
        definition: orders({
          fields: [
            ...base.fields,
            { name: 'phone', label: 'Phone', kind: 'string', ...field },
          ],
          ...(declared ? { access: declared } : {}),
        }),
        describe: () =>
          Promise.resolve(
            read({
              ...said,
              fields: [
                ...said.fields,
                describedField('buyer'),
                describedField('place'),
                describedField('phone', { ...source, aliases: ['place.tel'] }),
              ],
            }),
          ),
      });
      await open('dropped');
      const { target } = await call('view_inspect', { targetId: 'dropped' });
      expect(target).toMatchObject({ title: 'Orders' });
      const { metrics } = await call('catalog_discover', {
        action: 'view_schema',
        definitionId: 'orders',
      });
      expect(metrics).toMatchObject([
        { metric: { filter: { field: 'buyer', value: 'Ada' } } },
        {},
        {},
        { metric: { filter: { field: 'place.tel', withheld: true } } },
        {},
      ]);
      const runtime = (await open('system:orders:all')) as RecordViewRuntime;
      await expect
        .poll(() => runtime.getSnapshot().query.status)
        .toBe('success');
      const { rows } = await call('view_inspect', {
        targetId: 'system:orders:all',
        include: ['data'],
      });
      expect(rows).toMatchObject({
        items: [{ cells: { place: { hall: 'H1', tel: REDACTED_VALUE } } }],
      });
    },
  );
});
