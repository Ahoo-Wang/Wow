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
 * The rules the workbench, a dashboard panel and an embedded view draw a
 * result by (#10806). What each puts on screen is
 * test/hiddenGroupsSurfaces.test.tsx.
 */

import { describe, expect, it } from 'vitest';
import type { ChartData } from '../src/index.js';
import {
  drawnResult,
  groupsLeftOut,
  tableIsEmpty,
} from '../src/ui/analysis/resultDrawn.js';

const PIE: ChartData = { type: 'pie', slices: [] };
const card = (value: number | null): ChartData => ({ type: 'metric', value });
const gauge = (value: number | null): ChartData => ({
  type: 'gauge',
  value,
  min: 0,
  max: 10,
});

describe('drawnResult', () => {
  const none = { rows: [] };
  const hidden = { ...none, hidesGroups: true as const };

  it('draws the layout asked for where there are groups', () => {
    const view = { rows: [{ orders: 1 }], hidesGroups: true as const };
    expect(drawnResult(view, 'chart', PIE)).toEqual({
      kind: 'chart',
      data: PIE,
    });
    expect(drawnResult(view, 'table', PIE)).toEqual({ kind: 'table' });
    // A chart that cannot draw its shape is its table.
    expect(drawnResult(view, 'chart', undefined)).toEqual({ kind: 'table' });
  });

  it('is the empty state for a chart of marks with no group', () => {
    for (const view of [none, hidden])
      expect(drawnResult(view, 'chart', PIE)).toEqual({ kind: 'empty' });
  });

  it.each([
    ['card', card],
    ['gauge', gauge],
  ])('keeps a %s that has a number', (_, of) => {
    for (const view of [none, hidden])
      expect(drawnResult(view, 'chart', of(31))).toEqual({
        kind: 'chart',
        data: of(31),
      });
    // Its 「—」 says that there is no number; over hidden groups, why.
    expect(drawnResult(none, 'chart', of(null)).kind).toBe('chart');
    expect(drawnResult(hidden, 'chart', of(null)).kind).toBe('empty');
  });

  it('keeps a table for the totals of groups the source hid', () => {
    const totals = { orders: 31 };
    expect(drawnResult({ ...hidden, totals }, 'table', undefined)).toEqual({
      kind: 'table',
    });
    expect(tableIsEmpty({ ...hidden, totals })).toBe(false);
    expect(tableIsEmpty(hidden)).toBe(true);
    // No record at all, over a source that hides none: nothing to total.
    expect(tableIsEmpty({ ...none, totals })).toBe(true);
    expect(tableIsEmpty({ rows: [{ orders: 1 }] })).toBe(false);
  });
});

describe('groupsLeftOut', () => {
  const whole = { truncated: false };

  it('says nothing is left out of a whole result', () => {
    expect(groupsLeftOut(whole)).toEqual({
      cutShort: false,
      hidesGroups: false,
    });
  });

  it.each([
    ['past the limit', { truncated: true }],
    ['maybe past the limit', { ...whole, atLimit: 5 }],
    ['dropped by 「只保留」', { ...whole, narrowed: true as const }],
  ])('says groups are cut: %s', (_, view) => {
    expect(groupsLeftOut(view)).toEqual({ cutShort: true, hidesGroups: false });
  });

  it('tells the ones the source may have hidden apart', () => {
    expect(groupsLeftOut({ ...whole, hidesGroups: true })).toEqual({
      cutShort: false,
      hidesGroups: true,
    });
  });
});
