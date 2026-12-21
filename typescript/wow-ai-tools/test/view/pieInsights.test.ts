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

import { describe, expect, it } from 'vitest';
import { pieSummary } from '../../src/view/inspectDashboard.js';
import { extractChartInsights } from '../../src/view/insights.js';

describe('a pie’s insights (#9933)', () => {
  it('are of the slices above zero, as the drawing’s shares are, and count the groups left out', () => {
    // The pie of A = 100 and B = -40, as the engine shapes it.
    expect(
      extractChartInsights({
        type: 'pie',
        slices: [{ category: 'A', value: 100 }],
        notAboveZero: 1,
      }),
    ).toEqual({
      type: 'pie',
      sliceCount: 1,
      total: 100,
      omitted: 0,
      notAboveZero: 1,
      topSlices: [{ category: 'A', value: 100, share: 1, other: false }],
    });
  });

  it('are said on a dashboard panel too, with the groups left out counted', () => {
    expect(
      pieSummary({
        type: 'pie',
        slices: [{ category: 'A', value: 100 }],
        omitted: 1,
        notAboveZero: 1,
      }),
    ).toEqual({
      kind: 'analysis',
      chartType: 'pie',
      sliceCount: 1,
      total: 100,
      omitted: 1,
      notAboveZero: 1,
      topSlices: [{ category: 'A', value: 100 }],
    });
  });
});
