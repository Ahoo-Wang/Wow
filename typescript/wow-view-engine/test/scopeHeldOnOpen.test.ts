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

import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type FilterTree,
  type RecordViewRuntime,
} from '../src/index.js';
import { blankScopeIssues } from '../src/runtime/scope.js';
import { ScopeHold, scopeHandedOn } from '../src/runtime/scopeHold.js';
import {
  ordersDefinition,
  recordConfig,
  resourcesOf,
  testSource,
} from './fixtures.js';

const nextTask = () => new Promise(resolve => setTimeout(resolve));

describe('a view opened on a scope its definition refuses', () => {
  const unknownField: FilterTree = {
    op: 'and',
    children: [{ field: 'nope', operator: `${FilterOperator.EQ}`, value: 'x' }],
  };

  const warehouseCN: FilterTree = {
    op: 'and',
    children: [
      { field: 'warehouse', operator: `${FilterOperator.EQ}`, value: 'CN' },
    ],
  };

  /** A view made under `scopeFilter`, as the engine opens one: applied at once. */
  function openedOn({
    scopeFilter,
    definition = ordersDefinition(),
  }: {
    scopeFilter: FilterTree;
    definition?: ReturnType<typeof ordersDefinition>;
  }) {
    const source = testSource({
      cursor: vi.fn(() => Promise.reject(new Error('not asked'))),
      aggregate: vi.fn(() => Promise.reject(new Error('not asked'))),
    });
    const engine = new ViewEngine({
      resources: resourcesOf([definition], () => source),
      store: new MemoryViewStore(),
    });
    const runtime = engine.create('orders', {
      title: 'Mine',
      audience: 'personal',
      config: recordConfig(),
      scopeFilter,
    });
    return { runtime, source };
  }

  /**
   * D17-5 as amended (#9902): a condition the definition cannot take is the
   * host's and not this view's, so it does not become an error of the config.
   * The view asks nothing until the host gives one it can take, for its
   * answer would be wider than the page says.
   */
  it.each<[string, FilterTree, string, string]>([
    ['a field it has not', unknownField, 'filter.field.unknown', 'nope'],
    [
      'an operator in another case',
      {
        op: 'and',
        children: [{ field: 'warehouse', operator: 'EQ', value: 'CN' }],
      } as unknown as FilterTree,
      'filter.operator.unsupported',
      'Warehouse',
    ],
    ...(
      [
        ['null', FilterOperator.EQ, null],
        ['left out', FilterOperator.EQ, undefined],
        ['empty text', FilterOperator.EQ, ''],
        ['an empty list', FilterOperator.IN, []],
      ] as const
    ).map(
      ([what, operator, value]) =>
        [
          `a value that is blank, ${what}`,
          {
            op: 'and',
            children: [
              value === undefined
                ? { field: 'warehouse', operator }
                : { field: 'warehouse', operator, value },
            ],
          } as unknown as FilterTree,
          'filter.scope.blank',
          'Warehouse',
        ] as [string, FilterTree, string, string],
    ),
  ])(
    'is held by a scope it refuses on open: %s',
    async (_what, scopeFilter, code, named) => {
      const { runtime, source } = openedOn({ scopeFilter });

      expect(runtime.getSnapshot().issues).toEqual([]);
      expect(runtime.scopeFilter).toBeNull();
      expect(runtime.refusedScopeFilter.map(found => found.code)).toEqual([
        code,
      ]);
      const held = {
        status: 'error',
        error: { code: 'runtime.scope.refused', params: { fields: named } },
      };

      const record = runtime as unknown as RecordViewRuntime;
      runtime.apply();
      runtime.refresh();
      record.page({ index: 2 });
      runtime.apply({ filter: warehouseCN });
      await nextTask();
      expect(runtime.getSnapshot().query).toMatchObject(held);
      await expect(record.exportRows()).rejects.toMatchObject({
        issue: { code: 'runtime.scope.refused' },
      });
      await expect(record.fetchRecord('1')).rejects.toMatchObject({
        issue: { code: 'runtime.scope.refused' },
      });
      expect(runtime.valueCandidates('warehouse')).toBeNull();
      // Another it cannot take holds it still.
      runtime.setScopeFilter(unknownField);
      expect(runtime.getSnapshot().query.error?.params).toEqual({
        fields: 'nope',
      });
      expect(source.paged).not.toHaveBeenCalled();
      expect(source.cursor).not.toHaveBeenCalled();
      expect(source.aggregate).not.toHaveBeenCalled();
    },
  );

  it.each([
    [
      'one nested past every limit',
      () => {
        let tree: unknown = {
          op: 'and',
          children: [{ field: 'warehouse', operator: 'eq', value: '' }],
        };
        for (let i = 0; i < 20_000; i += 1)
          tree = { op: 'and', children: [tree] };
        return tree;
      },
    ],
  ])('refuses at once a scope of no shape: %s', (_what, scope) => {
    const { runtime } = openedOn({ scopeFilter: scope() as FilterTree });
    expect(runtime.refusedScopeFilter.map(found => found.code).join()).toMatch(
      /filter\.tree\./,
    );
    expect(runtime.getSnapshot().query.error?.code).toBe(
      'runtime.scope.refused',
    );
  });

  it.each([[''], [null], [[]]])(
    'is held by an enum field narrowed to no value: %j',
    value => {
      const base = ordersDefinition();
      const { runtime, source } = openedOn({
        scopeFilter: {
          op: 'and',
          children: [{ field: 'state', operator: 'eq', value }],
        } as unknown as FilterTree,
        definition: {
          ...base,
          fields: [
            ...base.fields,
            {
              name: 'state',
              label: 'State',
              kind: 'enum',
              options: [{ value: 'OPEN', label: 'Open' }],
            },
          ],
        } as typeof base,
      });
      expect(runtime.refusedScopeFilter.map(found => found.code)).toEqual([
        'filter.scope.blank',
      ]);
      runtime.apply();
      expect(source.paged).not.toHaveBeenCalled();
    },
  );

  it('walks no scope that holds itself to judge or name it', () => {
    const loop = { op: 'and', children: [] as unknown[] };
    loop.children.push(loop);
    const { runtime } = openedOn({ scopeFilter: warehouseCN });
    const engine = { kinds: runtime.kinds, limits: runtime.limits };
    expect(
      blankScopeIssues(loop as unknown as FilterTree, {
        definition: ordersDefinition(),
        ...engine,
      }),
    ).toEqual([]);
    expect(
      new ScopeHold(loop as unknown as FilterTree, () => []).issue?.params,
    ).toEqual({ fields: 'scopeFilter' });
  });

  it('takes a scope of an operator that asks without a value', async () => {
    const { runtime, source } = openedOn({
      scopeFilter: {
        op: 'and',
        children: [{ field: 'warehouse', operator: 'is-null' }],
      } as unknown as FilterTree,
    });
    expect(runtime.refusedScopeFilter).toEqual([]);
    runtime.apply();
    await nextTask();
    expect(source.paged).toHaveBeenCalled();
    expect(runtime.getSnapshot().query.status).toBe('success');
  });

  it.each([
    ['one it can take', () => warehouseCN, 'CN'],
    ['none', () => null, undefined],
  ])('runs once the host gives %s', async (_what, next, value) => {
    const { runtime, source } = openedOn({ scopeFilter: unknownField });
    runtime.apply();

    expect(runtime.setScopeFilter(next())).toEqual([]);
    await nextTask();

    expect(source.paged).toHaveBeenCalledTimes(1);
    expect(runtime.getSnapshot().query.status).toBe('success');
    const asked = JSON.stringify(runtime.getSnapshot().result?.config);
    expect(asked).not.toContain('nope');
    expect(asked.includes('"CN"')).toBe(value === 'CN');
  });

  it('keeps the scope in force when one given later is refused', async () => {
    const { runtime, source } = openedOn({ scopeFilter: warehouseCN });
    await nextTask();

    expect(runtime.setScopeFilter(unknownField)).toHaveLength(1);
    runtime.refresh();
    await nextTask();

    expect(runtime.scopeFilter).toEqual(warehouseCN);
    expect(runtime.getSnapshot().query.status).toBe('success');
    expect(source.paged).toHaveBeenCalledTimes(2);
  });

  it('is asked again once the reader makes room for it', async () => {
    const source = testSource();
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => source),
      store: new MemoryViewStore(),
      limits: { maxFilterNodes: 4 },
    });
    const leaf = (field: string) => ({
      field,
      operator: `${FilterOperator.EQ}`,
      value: 'x',
    });
    const runtime = engine.create('orders', {
      title: 'Mine',
      audience: 'personal',
      config: recordConfig({
        filter: {
          op: 'and',
          children: ['id', 'status', 'warehouse'].map(leaf),
        } as FilterTree,
      }),
      scopeFilter: warehouseCN,
    });
    runtime.apply();
    expect(runtime.getSnapshot().issues).toEqual([]);
    expect(runtime.getSnapshot().query.error?.code).toBe(
      'runtime.scope.refused',
    );
    (runtime as RecordViewRuntime).edit({
      filter: { op: 'and', children: [] },
    });
    runtime.apply();
    await nextTask();
    expect(runtime.getSnapshot().query.status).toBe('success');
    expect(runtime.scopeFilter).toEqual(warehouseCN);
    expect(source.paged).toHaveBeenCalledTimes(1);
  });

  it('names itself where none of its conditions can be read', () => {
    const { runtime } = openedOn({ scopeFilter: { op: 'x' } as never });
    expect(runtime.getSnapshot().query.error?.params).toEqual({
      fields: 'scopeFilter',
    });
  });

  it('hands the refused scope on to what is opened from the view', async () => {
    const { runtime, source } = openedOn({ scopeFilter: unknownField });
    expect(scopeHandedOn(runtime)).toEqual(unknownField);
    expect(source.paged).not.toHaveBeenCalled();
    // Held no more, it hands on what is in force.
    runtime.setScopeFilter(warehouseCN);
    expect(scopeHandedOn(runtime)).toEqual(warehouseCN);
  });
});
