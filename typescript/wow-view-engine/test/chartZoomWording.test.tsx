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

import { act, cleanup, render, waitFor } from '@testing-library/react';
import { getInstanceByDom } from 'echarts/core';
import type { ComponentProps } from 'react';
import { afterEach, describe, expect, it } from 'vitest';
import { text, type CartesianData, type ChartSpec } from '../src/index.js';
import { AnalysisChart, ViewSurface } from '../src/ui/index.js';

afterEach(cleanup);

type Wording = NonNullable<ComponentProps<typeof ViewSurface>['messages']>;
type Zoomed = { dataZoom: { start: number; end: number }[] };

const day = (n: number) => Date.UTC(2026, 0, 1) + n * 86_400_000;
const WORD = 'label.summary.unavailable';

function makeData(offset = 0): CartesianData {
  return {
    type: 'cartesian',
    chart: 'line',
    timeline: true,
    points: Array.from({ length: 70 }, (_, index) => ({
      x: day(index),
      values: { amount: 100 + offset + (index % 7) },
    })),
    series: [{ key: 'amount', label: text(WORD), metric: 'amount' }],
  };
}

const data = makeData();
const spec: ChartSpec = {
  type: 'line',
  cartesian: { x: 'day', series: [{ metric: 'amount' }] },
};

const surface = (messages: Wording, chartData: CartesianData = data) => (
  <ViewSurface locale="zh-CN" timeZone="UTC" messages={messages}>
    <AnalysisChart data={chartData} spec={spec} />
  </ViewSurface>
);

async function zoomed(first: Wording) {
  const view = render(surface(first));
  const plot = await waitFor(() => {
    const found = view.container.querySelector<HTMLElement>(
      '[data-slot="chart"] [_echarts_instance_]',
    );
    expect(found).not.toBeNull();
    return found!;
  });
  const chart = getInstanceByDom(plot)!;
  await act(async () => {
    chart.dispatchAction({ type: 'dataZoom', start: 40, end: 60 });
  });
  const range = () => {
    const zoom = (chart.getOption() as Zoomed).dataZoom[0];
    return [zoom.start, zoom.end];
  };
  await waitFor(() => expect(range()).toEqual([40, 60]));
  return { view, range };
}

describe('a chart zoom survives wording redraws of the same result (#9103)', () => {
  it('is kept when the host renders again with the same words in a new object', async () => {
    const { view, range } = await zoomed({ [WORD]: 'n/a' });
    view.rerender(surface({ [WORD]: 'n/a' }));
    expect(range()).toEqual([40, 60]);
  });

  it('is kept when a word of the chart changes and the result does not', async () => {
    const { view, range } = await zoomed({ [WORD]: 'n/a' });
    view.rerender(surface({ [WORD]: 'N/A' }));
    expect(range()).toEqual([40, 60]);
  });

  it('resets to the full range when a new result arrives', async () => {
    const { view, range } = await zoomed({ [WORD]: 'n/a' });
    view.rerender(surface({ [WORD]: 'n/a' }, makeData(10)));
    await waitFor(() => expect(range()).toEqual([0, 100]));
  });
});
