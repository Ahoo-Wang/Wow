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

import { cleanup, render } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import { cardPerRow } from '../src/model/record.js';
import { projectRecord } from '../src/record/project.js';
import { RecordCards } from '../src/ui/index.js';
import { ViewSurface } from '../src/ui/kit/ViewSurface.js';
import { ordersDefinition, recordConfig } from './fixtures.js';
import { recordTableController } from './fixtures/ui.js';

afterEach(cleanup);

describe('RecordCards per row (#7923)', () => {
  it('falls back to three cards a row when the stored perRow is none of the four', () => {
    for (const invalid of [6, 0, -1, Number.NaN, '2', undefined]) {
      expect(cardPerRow(invalid)).toBe(3);
    }
    const table = recordTableController({
      card: { title: 'amount', fields: [], perRow: 6 as unknown as 3 },
    });
    render(
      <ViewSurface>
        <RecordCards table={table} />
      </ViewSurface>,
    );
    const grid = document.querySelector('[data-slot="record-cards"]');
    expect(grid).not.toBeNull();
    expect(grid?.className).toContain('fve:lg:grid-cols-3');
    expect(grid?.className).toContain('fve:sm:grid-cols-2');
  });

  it('normalizes an out-of-range stored perRow in projectRecord', () => {
    const config = recordConfig({
      card: { title: 'id', fields: ['amount'], perRow: 6 as unknown as 3 },
    });
    const projected = projectRecord(ordersDefinition(), config, {
      list: [],
      total: 0,
      exact: true,
    });
    expect(projected.card.perRow).toBe(3);
  });

  it('keeps the four widths the control writes', () => {
    const expected: Record<1 | 2 | 3 | 4, string> = {
      1: 'fve:grid-cols-1',
      2: 'fve:sm:grid-cols-2',
      3: 'fve:lg:grid-cols-3',
      4: 'fve:lg:grid-cols-4',
    };
    for (const perRow of [1, 2, 3, 4] as const) {
      expect(cardPerRow(perRow)).toBe(perRow);
      const table = recordTableController({
        card: { title: 'amount', fields: [], perRow },
      });
      render(
        <ViewSurface>
          <RecordCards table={table} />
        </ViewSurface>,
      );
      const grid = document.querySelector('[data-slot="record-cards"]');
      expect(grid?.className).toContain('fve:grid');
      expect(grid?.className).toContain(expected[perRow]);
      cleanup();
    }
  });
});
