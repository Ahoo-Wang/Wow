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

/*
 * A board has at most 10,000 rows (#9925, the owner's decision of
 * 2026-12-20): a panel reaching past them is refused at admission, naming
 * the panel and the limit, and no placement makes one. On `main` such a
 * board opened, and its first gesture walked every row down to the panel.
 */

import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  validateDashboard,
  type DashboardPanel,
  type PanelLayout,
} from '../src/index.js';
import {
  arrangePanel,
  fitsGrid,
  freeSpot,
  placePanel,
} from '../src/dashboard/layout.js';
import { dashboardConfig } from './fixtures.js';

function note(id: string, layout: PanelLayout): DashboardPanel {
  return { id, kind: 'markdown', content: id, layout } as DashboardPanel;
}

function issuesOf(...panels: DashboardPanel[]) {
  return validateDashboard(
    dashboardConfig({ panels }),
    'personal',
    new Map(),
    builtinFieldKindRegistry,
  );
}

describe('the rows a board has (#9925)', () => {
  it('takes a panel that ends on the last row', () => {
    expect(issuesOf(note('last', { x: 0, y: 9996, w: 6, h: 4 }))).toEqual([]);
  });

  it('refuses a panel that reaches past it, naming the panel and the limit', () => {
    for (const layout of [
      { x: 0, y: 9997, w: 6, h: 4 },
      { x: 0, y: 1e12, w: 6, h: 4 },
      { x: 0, y: 0, w: 6, h: 10_001 },
    ])
      expect(issuesOf(note('tall', layout))).toEqual([
        expect.objectContaining({
          code: 'dashboard.layout.out-of-rows',
          severity: 'error',
          path: ['panels', 0, 'layout'],
          params: { id: 'tall', rows: 10_000 },
        }),
      ]);
  });

  it('makes no placement past it', () => {
    const past = { x: 0, y: 9999, w: 6, h: 2 };
    expect(fitsGrid(past)).toBe(false);
    const panels = [{ id: 'a', x: 0, y: 0, w: 6, h: 4 }];
    expect(placePanel(panels, 'a', past)).toBeNull();
  });

  it('places among the panels it takes, never walking down to one past the last row', () => {
    // On `main` each of these walked the far panel up row by row (at
    // `y: 1e12` a gesture did not return) and placed it among the rest.
    const far = { id: 'far', x: 6, y: 20_000, w: 6, h: 4 };
    const panels = [{ id: 'a', x: 0, y: 0, w: 6, h: 4 }, far];
    expect(arrangePanel(panels, 'a', 'right')).toEqual({
      x: 1,
      y: 0,
      w: 6,
      h: 4,
    });
    expect(placePanel(panels, 'a', { x: 6, y: 0, w: 6, h: 4 })).toEqual([
      { id: 'a', x: 6, y: 0, w: 6, h: 4 },
    ]);
    expect(freeSpot(panels, { w: 6, h: 4 }, 24, 4)).toEqual({
      x: 0,
      y: 4,
      w: 6,
      h: 4,
    });
  });
});
