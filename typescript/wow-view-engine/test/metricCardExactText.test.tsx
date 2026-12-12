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
 * A metric card whose headline the source sent as a number's exact text
 * (#9149): the figure is the text, and the bar toward its target is drawn
 * at the double it is measured by, its words that number as a chart's own
 * words are.
 */

import { cleanup, render } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import type { AnalysisProjection, ChartData, ChartSpec } from '../src/index.js';
import { AnalysisChart, ViewSurface } from '../src/ui/index.js';

afterEach(cleanup);

const SPEC: ChartSpec = { type: 'metric', metric: { metric: 'orders' } };
const COLUMNS: AnalysisProjection['columns'] = [
  { alias: 'orders', label: 'Orders', role: 'metric' },
];

const draw = (data: ChartData) =>
  render(
    <ViewSurface>
      <AnalysisChart data={data} spec={SPEC} columns={COLUMNS} />
    </ViewSurface>,
  );

describe("a metric card's target over a headline sent as its exact text", () => {
  it('draws the bar at the double, the figure as the text', () => {
    const { container } = draw({
      type: 'metric',
      value: '9007199254740993',
      measured: 9007199254740992,
      target: 9007199254740992 * 2,
    });
    const bar = container.querySelector('[role="progressbar"]')!;
    expect(bar).not.toBeNull();
    expect(Number(bar.getAttribute('aria-valuenow'))).toBeCloseTo(50, 5);
    expect(
      container.querySelector('[data-slot="metric-value"]')?.textContent,
    ).toContain('9007199254740993');
  });

  it('draws no bar over a text that is no number, as before', () => {
    const { container } = draw({
      type: 'metric',
      value: '12345',
      target: 20000,
    });
    expect(container.querySelector('[role="progressbar"]')).toBeNull();
  });

  it('draws the bar over a number as before', () => {
    const { container } = draw({ type: 'metric', value: 8201, target: 9000 });
    const bar = container.querySelector('[role="progressbar"]')!;
    expect(Number(bar.getAttribute('aria-valuenow'))).toBeCloseTo(91.12, 2);
  });
});
