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

import { useCallback, useMemo } from 'react';
import { hasMixedChartCurrencies } from '../../analysis/chartCurrencies.js';
import type { ScatterData } from '../../analysis/index.js';
import { estimateNotes } from '../kit/estimated.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { useSurfaceDisplay } from '../kit/ViewSurface.js';
import { ChartNotes } from './ChartNotes.js';
import { EChart } from './EChart.js';
import { faded, type Lit } from './highlight.js';
import type { FamilyProps } from './family.js';
import { useChartMotion } from './motion.js';
import {
  scatterAxesOutside,
  scatterLogOn,
  scatterLogRefused,
  scatterOption,
} from './scatterOption.js';
import type { ChartTheme } from './theme.js';

/** A scatter, drawn by ECharts from `scatterOption`. */
export function ScatterPoints({
  data,
  spec,
  className,
  label,
  column,
  name,
  onPick,
  highlight,
  periodNotes,
}: FamilyProps<ScatterData>) {
  const animate = useChartMotion();
  const messages = useViewMessages();
  const { locale } = useSurfaceDisplay();
  const x = messages.label('label.chart.column.x');
  const y = messages.label('label.chart.column.y');
  const pickable = onPick !== undefined;
  // The point pressed, when a press set the board's filter (D22 I).
  const category = spec?.scatter?.category;
  const lit = useMemo<Lit | undefined>(
    () =>
      highlight && category !== undefined
        ? (_series, at) => {
            const point = data.points[at];
            return (
              point !== undefined && highlight({ [category]: point.category })
            );
          }
        : undefined,
    [highlight, category, data],
  );
  const option = useCallback(
    (theme: ChartTheme) =>
      faded(
        scatterOption(
          data,
          {
            spec,
            label,
            column,
            fallback: { x, y },
            animate,
            pickable,
            locale,
          },
          theme,
        ),
        lit,
      ),
    [data, spec, label, column, x, y, animate, pickable, locale, lit],
  );
  // A log scale the points refuse is drawn linear, and says why over the
  // plot, as a cartesian chart's does (D33 batch E); so do the groups left
  // out for want of a number, as a map's are.
  const notes = [
    // The axes name theirs; a point's size has no title on the plot.
    ...estimateNotes(messages, [column(spec?.scatter?.size)]),
    ...(hasMixedChartCurrencies(data)
      ? [messages.label('label.chart.mixed-currencies')]
      : []),
    ...scatterLogRefused(data, spec).map(which =>
      messages.label('label.chart.log-refused', {
        axis: messages.label(`label.chart.axis.${which}`),
      }),
    ),
    ...scatterAxesOutside(data, spec).map(which =>
      messages.label('label.chart.axis.marks-outside', {
        axis: messages.label(`label.chart.axis.${which}`),
      }),
    ),
    ...(data.omitted
      ? [messages.label('label.chart.scatter.omitted', { count: data.omitted })]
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
        const point = data.points[click.dataIndex];
        return point && category !== undefined
          ? { [category]: point.category }
          : undefined;
      }}
      notes={notes}
      legend={
        notes.length > 0
          ? { at: 'top', node: <ChartNotes notes={notes} /> }
          : undefined
      }
      data={{
        'data-chart': 'scatter',
        'data-log':
          (['x', 'y'] as const)
            .filter(which => scatterLogOn(data, spec, which))
            .join(' ') || undefined,
        'data-marks': data.points.length,
        ...(lit
          ? {
              'data-highlighted': data.points.filter((_point, at) => lit(0, at))
                .length,
            }
          : {}),
      }}
    />
  );
}
