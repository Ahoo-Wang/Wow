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
 * A masked value is no id: no chip is drawn over it and no name is asked for
 * it, however the mask is known.
 */

import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DataViewDefinition,
  type RecordViewRuntime,
} from '../src/index.js';
import type { FieldDescriptor } from '@ahoo-wang/wow-client/dsl';
import { detailSections, projectRecord } from '../src/record/index.js';
import { filterIds } from '../src/runtime/labelIds.js';
import { memorySource } from '../src/testing/index.js';
import { DataWorkbench, ViewHost, bindEntity } from '../src/ui/index.js';
import { analysisConfig, ordersDefinition, recordConfig } from './fixtures.js';
import { projectAnalysis } from '../src/analysis/index.js';
import { ordersDescriptor, read } from './fixtures/descriptor.js';

afterEach(cleanup);

const MASKED = {
  level: 'display',
  comparable: false,
  mask: 'keep',
} as never;

describe('an entity’s chip on a reference field', () => {
  interface Row {
    name: string;
    sensitivity?: { level: string; comparable: boolean; mask?: string };
    access?: DataViewDefinition['access'];
    /** What the source's own description says of the field. */
    described?: FieldDescriptor['sensitivity'];
    /** What it says it masks of the dataset. */
    live?: DataViewDefinition['access'];
    chip: boolean;
  }
  const ROWS: Row[] = [
    { name: 'a plain reference', chip: true },
    {
      name: 'one masked by its sensitivity',
      sensitivity: { level: 'display', comparable: false, mask: 'keep' },
      chip: false,
    },
    {
      name: 'one masked by the dataset’s access',
      access: { scoped: true, maskedColumns: ['warehouse'] },
      chip: false,
    },
    {
      name: 'one masked where its dataset is joined',
      access: {
        scoped: true,
        joinMasks: [{ source: 'wms.w', columns: ['warehouse'] }],
      },
      chip: false,
    },
    {
      name: 'one the source describes as masked',
      described: MASKED,
      chip: false,
    },
    {
      name: 'one the source masks and the definition calls sensitive only',
      sensitivity: { level: 'display', comparable: false },
      described: MASKED,
      chip: false,
    },
    {
      name: 'one the source’s access masks',
      live: { scoped: false, maskedColumns: ['warehouse'] },
      chip: false,
    },
    {
      name: 'one the source masks where its dataset is joined',
      live: {
        scoped: false,
        joinMasks: [{ source: 'wms.w', columns: ['warehouse'] }],
      },
      chip: false,
    },
  ];

  it.each(
    ROWS.flatMap(row => [
      { ...row, layout: 'table' as const },
      { ...row, layout: 'card' as const },
    ]),
  )(
    '$name, as a $layout: $chip',
    async ({ sensitivity, access, described, live, layout, chip }) => {
      const base = ordersDefinition();
      const definition: DataViewDefinition = {
        ...base,
        ...(access ? { access } : {}),
        views: [
          {
            id: 'all',
            title: 'All orders',
            config: recordConfig({
              layout,
              table: { columns: [{ field: 'warehouse' }] },
              card: { title: 'id', fields: ['warehouse'] },
            }),
          },
        ],
        fields: base.fields.map(field =>
          field.name === 'warehouse'
            ? {
                ...field,
                kind: 'reference',
                remote: 'warehouses',
                reference: { contextName: 'wms', aggregateName: 'warehouse' },
                ...(sensitivity ? { sensitivity } : {}),
              }
            : field,
        ),
      };
      const source = memorySource([{ id: 'o-1', warehouse: 'C*', amount: 1 }]);
      const descriptor = ordersDescriptor();
      const resolve = vi.fn(async (ids: readonly (string | number)[]) =>
        ids.map(value => ({ value, label: `NAME-${value}` })),
      );
      const engine = new ViewEngine({
        resources: [
          {
            definition,
            source:
              described || live
                ? Object.assign(source, {
                    describe: () =>
                      Promise.resolve(
                        read({
                          ...descriptor,
                          ...(live ? { access: live } : {}),
                          fields: descriptor.fields.map(field =>
                            field.path === 'warehouse' && described
                              ? { ...field, sensitivity: described }
                              : field,
                          ),
                        }),
                      ),
                  })
                : source,
          },
        ],
        store: new MemoryViewStore(),
        optionSource: () => ({ search: async () => [], resolve }) as never,
      });
      const renderChip = vi.fn((id: string) => <a href={`/w/${id}`}>{id}</a>);
      render(
        <ViewHost
          engine={engine}
          entities={[bindEntity('wms.warehouse', { renderChip })]}
        >
          <DataWorkbench definitionId="orders" />
        </ViewHost>,
      );
      expect((await screen.findAllByText('C*')).length).toBeGreaterThan(0);
      expect(screen.queryByRole('link', { name: 'C*' }) !== null).toBe(chip);

      // The table's cell, the record read whole, a card, a group and an export
      // ask no name by it either.
      const view = engine.openRuntimes()[0] as RecordViewRuntime;
      await view.fetchRecord('o-1');
      await view.exportRows();
      const { columns, card } = projectRecord(
        view.definition,
        recordConfig({
          table: { columns: [{ field: 'warehouse' }] },
          card: { title: 'warehouse', fields: ['warehouse'] },
        }),
        { list: [], total: 0, exact: true },
      );
      const named = [
        columns[0].remote,
        card.titleField?.remote,
        card.fields[0].remote,
        detailSections(view.definition)
          .flatMap(section => section.fields)
          .find(field => field.field === 'warehouse')?.remote,
      ];
      const [group] = projectAnalysis(
        view.definition,
        analysisConfig(),
        [],
      ).columns;
      named.push(group.remote);
      expect(named).toEqual(named.map(() => (chip ? 'warehouses' : undefined)));
      expect(resolve.mock.calls.length > 0).toBe(chip);
      expect(screen.queryByText('NAME-C*')).toBeNull();
    },
  );

  it('asks no name for a masked key a condition holds', () => {
    const leaves = [
      {
        field: 'warehouse',
        value: { items: [{ id: 'C*', label: 'C*' }] },
      },
    ];
    const field = {
      name: 'warehouse',
      kind: 'reference',
      remote: 'warehouses',
    };
    const asked = (access?: DataViewDefinition['access']) => [
      ...filterIds([field], leaves, undefined, access).keys(),
    ];
    expect(asked()).toEqual(['warehouses']);
    expect(asked({ scoped: false, maskedColumns: ['warehouse'] })).toEqual([]);
  });
});
