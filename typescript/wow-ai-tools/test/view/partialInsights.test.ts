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
import type { CartesianData } from '@ahoo-wang/wow-view-engine';
import { describe, expect, it } from 'vitest';
import { extractChartInsights } from '../../src/view/insights.js';

const line = (extra: Partial<CartesianData> = {}): CartesianData => ({
  type: 'cartesian',
  chart: 'line',
  points: [
    { x: '2026-07', values: { orders: 40 } },
    { x: '2026-08', values: { orders: 300 } },
    { x: '2026-09', values: { orders: 90 } },
  ],
  series: [{ key: 'orders', label: 'Orders', metric: 'orders' }],
  timeline: true,
  ...extra,
});

describe('the periods a line’s insights were read without (#10247)', () => {
  it('names each one that is not whole, and the one under way', () => {
    expect(
      extractChartInsights(
        line({
          partial: ['2026-07', '2026-09'],
          unfinished: { at: '2026-09' },
        }),
      ),
    ).toMatchObject({
      partial: ['2026-07', '2026-09'],
      unfinished: { at: '2026-09' },
    });
  });

  it('names none where every period is whole', () => {
    expect(extractChartInsights(line())).toMatchObject({
      partial: [],
      unfinished: null,
    });
  });
});
