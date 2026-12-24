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

import { useCallback } from 'react';
import type { TreemapData } from '../../analysis/index.js';
import { estimateNotes } from '../kit/estimated.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { useSurfaceDisplay } from '../kit/ViewSurface.js';
import { chartNotes } from './ChartNotes.js';
import { EChart } from './EChart.js';
import type { FamilyProps } from './family.js';
import { useChartMotion } from './motion.js';
import type { ChartTheme } from './theme.js';
import { drawnTiles, treemapOption } from './treemapOption.js';

/**
 * A treemap, drawn by ECharts from `treemapOption`: tiles by area, each
 * named on itself. A pressed tile is its group — both of them, when it
 * nests — as a pressed cell of a heatmap is. What it could not draw is
 * said over it: the groups whose number is not above zero, which have no
 * area, and — over rows cut short — that the shares are of the groups
 * shown.
 */
export function Treemap({
  data,
  spec,
  className,
  label,
  column,
  name,
  onPick,
  cutShort,
  highlight,
  periodNotes,
}: FamilyProps<TreemapData>) {
  const animate = useChartMotion();
  const messages = useViewMessages();
  const { locale } = useSurfaceDisplay();
  const pickable = onPick !== undefined;
  const option = useCallback(
    (theme: ChartTheme) =>
      treemapOption(
        data,
        { spec, label, column, locale, animate, pickable, highlight },
        theme,
      ),
    [data, spec, label, column, locale, animate, pickable, highlight],
  );
  // A group left out — not above zero, or with no number — leaves the
  // shares of the tiles drawn, as a cut does; each cause is said apart.
  const unmeasured = data.unmeasured ?? 0;
  const notes = [
    ...estimateNotes(messages, [column(spec?.treemap?.value)]),
    ...(cutShort || data.omitted > 0
      ? [messages.label('label.chart.share-basis')]
      : []),
    ...(unmeasured > 0
      ? [
          messages.label('label.chart.treemap.unmeasured', {
            count: unmeasured,
          }),
        ]
      : []),
    ...(data.omitted > unmeasured
      ? [
          messages.label('label.chart.treemap.omitted', {
            count: data.omitted - unmeasured,
          }),
        ]
      : []),
    ...(periodNotes ?? []),
  ];
  return (
    <EChart
      name={name}
      className={className}
      option={option}
      onPick={onPick}
      rowAt={click => {
        const id = (click.data as { id?: string } | undefined)?.id;
        return id?.startsWith('t')
          ? drawnTiles(data, { spec, label, locale })[Number(id.slice(1))]?.row
          : undefined;
      }}
      notes={notes}
      legend={chartNotes(notes, 'treemap-notes')}
      data={{
        'data-chart': 'treemap',
        'data-marks': drawnTiles(data, { spec, label, locale }).length,
        'data-nested': data.nested ? 'on' : 'off',
      }}
    />
  );
}
