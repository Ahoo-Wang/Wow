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
 * A dashboard filter lists the values of the panels' fields it is wired to,
 * so a lookup of it is withheld wherever one of those fields is: by its
 * declared sensitivity, by its name, or by the dataset's access policy.
 */

import { describe, expect, it } from 'vitest';
import {
  AggregationGroupType,
  FilterOperator,
  type ToolJsonObject,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardField,
  type DashboardViewConfig,
  type DataViewDefinition,
  type FieldDefinition,
} from '../../src/index.js';
import { memorySource } from '../../src/testing/index.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/tools/index.js';
import { dashboardConfig, ordersDefinition } from '../fixtures.js';

const OPTIONS = [{ value: '13800001111', label: 'Ms Li, 13800001111' }];

const ROWS = [
  { id: '1', contact: '13800001111', amount: 1 },
  { id: '2', contact: '13900002222', amount: 2 },
];

/** Orders with one more field, its values offered from the data. */
function ordersWith(
  field: Partial<FieldDefinition>,
  more: Partial<DataViewDefinition> = {},
): DataViewDefinition {
  const base = ordersDefinition();
  const name = field.name ?? 'contact';
  return {
    ...base,
    fields: [
      ...base.fields,
      { label: 'Contact', kind: 'string', ...field, name },
    ],
    analysis: {
      ...base.analysis!,
      fields: [
        ...base.analysis!.fields,
        {
          field: name,
          groups: [AggregationGroupType.TERMS],
          functions: [],
          expressionInput: false,
        },
      ],
    },
    ...more,
  } as DataViewDefinition;
}

async function board(
  definition: DataViewDefinition,
  panelField = 'contact',
  {
    filter = {},
    config = {},
    bindings,
  }: {
    filter?: Partial<DashboardField>;
    config?: Partial<DashboardViewConfig>;
    bindings?: string[];
  } = {},
) {
  const engine = new ViewEngine({
    resources: [
      {
        definition,
        source: memorySource(
          ROWS.map(({ contact, ...row }) => ({
            ...row,
            [panelField]: contact,
          })),
        ),
      },
      {
        definition: {
          id: 'board',
          kind: 'dashboard',
          title: 'Board',
        },
      },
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
            fields: [{ name: 'who', label: 'Who', kind: 'string', ...filter }],
            panels: [
              {
                id: 'p1',
                kind: 'view',
                instanceId: 'system:orders:all',
                bindings: (bindings ?? [panelField]).map(field => ({
                  dashboardField: 'who',
                  panelField: field,
                })),
                layout: { x: 0, y: 0, w: 6, h: 4 },
              },
            ],
            ...config,
          }),
        },
      ],
    }),
    optionSource: () => ({
      search: () =>
        Promise.resolve({ items: [...OPTIONS], nextCursor: null }) as never,
      resolve: () => Promise.resolve([...OPTIONS]),
    }),
  });
  const runtime = await engine.open('b1');
  if (runtime.kind !== 'dashboard') throw new Error('expected dashboard');
  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind: 'dashboard',
    targetId: 'board',
    surfaceRole: 'workbench',
    engine,
    runtime,
  });
  await expect
    .poll(() => runtime.wiredFields('who').length, { timeout: 2_000 })
    .toBe(bindings?.length ?? 1);
  const tools = createViewEngineTools({
    registry,
    allowDashboardDraftEdit: true,
  });
  const call = async (name: string, args: ToolJsonObject) =>
    (await tools
      .find(tool => tool.name === name)!
      .execute(args, {
        signal: new AbortController().signal,
      })) as ToolJsonObject;
  return {
    runtime,
    call,
    lookup: (args: ToolJsonObject = {}) =>
      call('field_lookup_values', {
        source: 'dashboard_filter',
        field: 'who',
        ...args,
      }),
    async filter() {
      const seen = await call('view_inspect', { targetId: 'board' });
      return (seen.filters as ToolJsonObject[])[0];
    },
  };
}

describe('a lookup of a dashboard filter wired to a withheld field', () => {
  it.each<{
    name: string;
    definition: DataViewDefinition;
    panelField?: string;
    says: string;
  }>([
    ...['pii', 'confidential', 'secret', 'restricted'].map(level => ({
      name: `declared ${level}`,
      definition: ordersWith({ sensitivity: { level, comparable: true } }),
      says: 'is wired to a sensitive field',
    })),
    {
      name: 'masked by its definition',
      definition: ordersWith({
        sensitivity: { level: 'display', mask: 'phone', comparable: true },
      }),
      says: 'is wired to a sensitive field',
    },
    {
      name: 'named as a credential',
      definition: ordersWith({ name: 'accessToken' }),
      panelField: 'accessToken',
      says: 'is wired to a sensitive field',
    },
    {
      name: 'masked by the access policy',
      definition: ordersWith(
        {},
        { access: { scoped: false, maskedColumns: ['contact'] } },
      ),
      says: 'is wired to a field masked by access policy',
    },
    {
      name: 'listing its values as options',
      definition: ordersWith({
        kind: 'enum',
        options: OPTIONS,
        sensitivity: { level: 'pii', comparable: true },
      }),
      says: 'is wired to a sensitive field',
    },
  ])('answers none of its values: $name', async row => {
    const { lookup, filter } = await board(row.definition, row.panelField);
    for (const mode of ['auto', 'value_candidates', 'remote_options']) {
      const answer = await lookup({ mode });
      expect(answer).toMatchObject({ ok: false, code: 'forbidden' });
      expect(answer.message).toContain(row.says);
      expect(JSON.stringify(answer)).not.toContain('13800001111');
    }
    expect(
      await lookup({ mode: 'resolve_ids', ids: ['13800001111'] }),
    ).toMatchObject({ code: 'forbidden' });
    const shown = await filter();
    expect(shown.lookupModes).toBeUndefined();
    expect(JSON.stringify(shown)).not.toContain('13800001111');
  });

  it('answers the values of an ordinary field as before', async () => {
    const { lookup, filter } = await board(ordersWith({}));
    expect(await lookup()).toMatchObject({
      ok: true,
      mode: 'value_candidates',
      values: [{ value: '13800001111' }, { value: '13900002222' }],
    });
    expect((await filter()).lookupModes).toEqual(['value_candidates']);
  });

  it('answers the options of an ordinary field as before', async () => {
    const { lookup, filter } = await board(
      ordersWith({ kind: 'enum', options: OPTIONS }),
    );
    expect(await lookup()).toMatchObject({
      ok: true,
      mode: 'static_options',
      items: OPTIONS,
    });
    expect((await filter()).options).toEqual(OPTIONS);
  });

  const PII = ordersWith({ sensitivity: { level: 'pii', comparable: true } });

  it('withholds also on a board whose stored shape does not hold', async () => {
    const { lookup } = await board(PII, 'contact', {
      config: { columns: 12 } as never,
    });
    for (const mode of ['auto', 'value_candidates'])
      expect(await lookup({ mode })).toMatchObject({ code: 'forbidden' });
  });

  it('withholds where one field of several it is wired to is withheld', async () => {
    const { lookup } = await board(PII, 'contact', {
      bindings: ['warehouse', 'contact'],
    });
    expect(await lookup()).toMatchObject({ code: 'forbidden' });
  });

  describe('a filter with a list of its own', () => {
    const remote = ordersWith({
      remote: 'customers',
      sensitivity: { level: 'pii', comparable: true },
    });
    const own = { remote: 'customers', kind: 'reference' } as const;

    it('is withheld once its wire to the sensitive field is gone', async () => {
      const { lookup, call, runtime } = await board(remote, 'contact', {
        filter: own,
      });
      runtime.setBuilding(true);
      expect(await lookup()).toMatchObject({ code: 'forbidden' });
      expect(
        await call('dashboard_control', {
          action: 'remove_panel',
          panelId: 'p1',
        }),
      ).toMatchObject({ ok: true });
      for (const mode of ['auto', 'remote_options'])
        expect(await lookup({ mode })).toMatchObject({ code: 'forbidden' });
      expect(
        await lookup({ mode: 'resolve_ids', ids: ['13800001111'] }),
      ).toMatchObject({ code: 'forbidden' });
    });

    it('is withheld while a wire of it cannot be read, its remote or its options', async () => {
      const plain = ordersWith({ remote: 'customers' });
      for (const filter of [own, { options: OPTIONS }]) {
        const { lookup } = await board(plain, 'gone', { filter });
        expect(await lookup()).toMatchObject({ code: 'forbidden' });
      }
    });

    it('answers as before where an ordinary field names the remote', async () => {
      const { lookup } = await board(
        ordersWith({ remote: 'customers' }),
        'contact',
        { filter: own },
      );
      expect(await lookup()).toMatchObject({ ok: true, items: OPTIONS });
    });
  });

  it('shows no value a withheld filter holds, and an ordinary one’s as it is', async () => {
    for (const [definition, shown] of [
      [PII, '[REDACTED]'],
      [ordersWith({}), ['13800001111']],
    ] as const) {
      const { runtime, filter, call } = await board(definition);
      runtime.holdFilters({ values: { who: ['13800001111'] } });
      expect((await filter()).value).toEqual(shown);
      const cleared = await call('dashboard_control', {
        action: 'clear_filters',
      });
      expect(cleared.filters).toEqual({ who: shown });
    }
  });

  it('takes back an edit that would show the value a withheld filter holds', async () => {
    for (const edit of [
      {
        action: 'manage_filter',
        filterSpec: { op: 'unbind', name: 'who', panelId: 'p1' },
      },
      { action: 'remove_panel', panelId: 'p1' },
    ] as ToolJsonObject[]) {
      const { runtime, call, filter } = await board(PII);
      runtime.setBuilding(true);
      runtime.setFilterValue('who', ['13800001111']);
      const answer = await call('dashboard_control', edit);
      expect(answer).toMatchObject({ ok: false, code: 'forbidden' });
      expect(JSON.stringify(answer)).not.toContain('13800001111');
      expect((await filter()).value).toBe('[REDACTED]');
      // Without a value there is nothing to show, and the edit goes through.
      runtime.setFilterValue('who', null);
      expect(await call('dashboard_control', edit)).toMatchObject({ ok: true });
    }
  });

  it('names no value of a fixed condition on a withheld filter', async () => {
    const fixed = {
      op: 'and' as const,
      children: [
        {
          field: 'who',
          operator: FilterOperator.IN,
          value: ['13800001111'],
        },
      ],
    };
    for (const [definition, shown] of [
      [PII, false],
      [ordersWith({}), true],
    ] as const) {
      const { call } = await board(definition, 'contact', {
        config: { fixed },
      });
      const seen = await call('view_inspect', { targetId: 'board' });
      expect(JSON.stringify(seen.fixedScopeSummary).includes('138')).toBe(
        shown,
      );
    }
  });
});
