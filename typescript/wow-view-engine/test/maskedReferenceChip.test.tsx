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

/** A reference field's chip is drawn over an id, never over a masked value. */

import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DataViewDefinition,
} from '../src/index.js';
import { memorySource } from '../src/testing/index.js';
import { DataWorkbench, ViewHost, bindEntity } from '../src/ui/index.js';
import { ordersDefinition, recordConfig } from './fixtures.js';

afterEach(cleanup);

describe('an entity’s chip on a reference field', () => {
  it.each<{
    name: string;
    sensitivity?: { level: string; comparable: boolean; mask?: string };
    access?: DataViewDefinition['access'];
    chip: boolean;
  }>([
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
  ])('$name: $chip', async ({ sensitivity, access, chip }) => {
    const base = ordersDefinition();
    const definition: DataViewDefinition = {
      ...base,
      ...(access ? { access } : {}),
      views: [
        {
          id: 'all',
          title: 'All orders',
          config: recordConfig({
            table: { columns: [{ field: 'warehouse' }] },
          }),
        },
      ],
      fields: base.fields.map(field =>
        field.name === 'warehouse'
          ? {
              ...field,
              reference: { contextName: 'wms', aggregateName: 'warehouse' },
              ...(sensitivity ? { sensitivity } : {}),
            }
          : field,
      ),
    };
    const engine = new ViewEngine({
      resources: [
        {
          definition,
          source: memorySource([{ id: 'o-1', warehouse: 'C*', amount: 1 }]),
        },
      ],
      store: new MemoryViewStore(),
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
  });
});
