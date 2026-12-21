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
 * A pie's slice not above zero is left out and counted, as a treemap's tile
 * is (#9933): no part of a whole is negative or nothing, so the slices'
 * shares are of the slices above zero, and the drawing says how many groups
 * it left out and why. The insights read the same shaped slices, so they
 * agree with the drawing.
 */

import { AggregationGroupType } from '@ahoo-wang/wow-client/dsl';
import { cleanup, render, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import type { ChartData, ChartSpec, RecordData } from '../src/index.js';
import { shapeChart } from '../src/analysis/chart.js';
import { AnalysisChart, ViewSurface } from '../src/ui/index.js';
import { analysisConfig } from './fixtures.js';

afterEach(cleanup);

const pie = (rows: RecordData[], maxSlices?: number) =>
  shapeChart(
    analysisConfig({
      groups: [{ type: AggregationGroupType.TERMS, field: 'g', alias: 'g' }],
      sort: [],
      chart: {
        type: 'pie',
        pie: {
          category: 'g',
          value: 'v',
          ...(maxSlices === undefined ? {} : { maxSlices }),
        },
      },
    }),
    rows,
    undefined,
    { timeZone: 'UTC' },
  );

describe('a pie slice not above zero', () => {
  it('is left out and counted apart from a group with no number', () => {
    expect(
      pie([
        { g: 'a', v: 100 },
        { g: 'b', v: -40 },
        { g: 'c', v: 0 },
        { g: 'd', v: null },
      ]),
    ).toEqual({
      type: 'pie',
      slices: [{ category: 'a', value: 100 }],
      omitted: 1,
      notAboveZero: 2,
    });
  });

  it('is no part of the folded remainder', () => {
    expect(
      pie(
        [
          { g: 'a', v: 5 },
          { g: 'b', v: 4 },
          { g: 'c', v: 3 },
          { g: 'd', v: -10 },
        ],
        2,
      ),
    ).toEqual({
      type: 'pie',
      slices: [
        { category: 'a', value: 5 },
        { category: null, value: 7, other: true },
      ],
      notAboveZero: 1,
    });
  });

  it('is said over the pie, with the shares’ basis', async () => {
    const data: ChartData = {
      type: 'pie',
      slices: [{ category: 'a', value: 100 }],
      notAboveZero: 1,
    };
    const spec: ChartSpec = {
      type: 'pie',
      pie: { category: 'g', value: 'v' },
      legend: 'none',
    };
    const { container } = render(
      <ViewSurface>
        <AnalysisChart data={data} spec={spec} />
      </ViewSurface>,
    );
    const notes = await waitFor(() => {
      const found = container.querySelector('[data-slot="pie-notes"]');
      expect(found).not.toBeNull();
      return [...found!.children].map(note => note.textContent);
    });
    expect(notes).toEqual([
      'Shares of the groups shown',
      '1 group not above zero is not drawn',
    ]);
  });

  it('leaves no slice where every group is at or below zero, and says why rather than that there are no groups', async () => {
    const spec: ChartSpec = { type: 'pie', pie: { category: 'g', value: 'v' } };
    const said = async (data: ChartData) => {
      const { container } = render(
        <ViewSurface>
          <AnalysisChart data={data} spec={spec} />
        </ViewSurface>,
      );
      const text = await waitFor(() => {
        const found = container.querySelector(
          '[data-slot="analysis-unmeasured"]',
        );
        expect(found).not.toBeNull();
        return found!.textContent;
      });
      cleanup();
      return text;
    };
    expect(await said({ type: 'pie', slices: [], notAboveZero: 2 })).toBe(
      '2 groups not above zero are not drawn',
    );
    expect(
      await said({ type: 'pie', slices: [], omitted: 1, notAboveZero: 1 }),
    ).toBe(
      '1 group without a number is not drawn1 group not above zero is not drawn',
    );
  });
});
