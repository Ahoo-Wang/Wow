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

import type {
  AnalysisColumnView,
  ChartData,
  HierarchyNode,
} from '../../analysis/index.js';
import type { ChartSpec } from '../../model/index.js';
import type { MessageFormatters } from '../kit/MessagesProvider.js';
import type { ValueLabel } from './family.js';
import { cutPeriodNotes } from './markWords.js';

interface DrawnDimension {
  alias: string | undefined;
  drawn: ReadonlySet<unknown>;
  /** Key of the ongoing period the chart already marks on its own plot or face. */
  marksOngoing?: unknown;
}

/**
 * Quiet lines above any chart naming the periods the question's dates cut
 * short across every date dimension the chart draws (the split included), and
 * the period still under way where the chart marks it nowhere else (#10310).
 */
export function chartPeriodNotes(
  data: ChartData,
  spec: ChartSpec | undefined,
  columns: readonly AnalysisColumnView[] | undefined,
  messages: MessageFormatters,
  label: ValueLabel,
): string[] {
  const join = messages.label('label.filter.join');
  if (columns === undefined)
    return data.type === 'cartesian'
      ? cutPeriodNotes(messages, data, x => label(spec?.cartesian?.x, x))
      : [];
  const byAlias = new Map(columns.map(column => [column.alias, column]));
  const cutNames: string[] = [];
  const ongoingNames: string[] = [];
  const pushUnique = (list: string[], text: string) => {
    if (!list.includes(text)) list.push(text);
  };
  for (const { alias, drawn, marksOngoing } of drawnDimensions(data, spec)) {
    if (alias === undefined || drawn.size === 0) continue;
    const column = byAlias.get(alias);
    if (!column) continue;
    for (const key of column.cutPeriods ?? [])
      if (drawn.has(key)) pushUnique(cutNames, label(alias, key));
    if (
      column.unfinished !== undefined &&
      drawn.has(column.unfinished) &&
      marksOngoing !== column.unfinished
    )
      pushUnique(ongoingNames, label(alias, column.unfinished));
  }
  return [
    ...(cutNames.length > 0
      ? [
          messages.label('label.chart.cut-period.note', {
            count: cutNames.length,
            periods: cutNames.join(join),
          }),
        ]
      : []),
    ...(ongoingNames.length > 0
      ? [
          messages.label('label.chart.ongoing.note', {
            count: ongoingNames.length,
            periods: ongoingNames.join(join),
          }),
        ]
      : []),
  ];
}

function drawnDimensions(
  data: ChartData,
  spec: ChartSpec | undefined,
): DrawnDimension[] {
  switch (data.type) {
    case 'cartesian':
      return [
        {
          alias: spec?.cartesian?.x,
          drawn: new Set(data.points.map(point => point.x)),
          marksOngoing: data.unfinished?.at,
        },
        ...(spec?.cartesian?.splitBy === undefined
          ? []
          : [
              {
                alias: spec.cartesian.splitBy,
                drawn: new Set(
                  data.series.flatMap(entry =>
                    entry.value !== undefined && entry.other !== true
                      ? [entry.value]
                      : [],
                  ),
                ),
              },
            ]),
      ];
    case 'pie':
      return [
        {
          alias: spec?.pie?.category,
          drawn: new Set(
            data.slices.flatMap(slice =>
              slice.other === true ? [] : [slice.category],
            ),
          ),
        },
      ];
    case 'heatmap':
      return [
        { alias: spec?.heatmap?.x, drawn: new Set(data.xs) },
        { alias: spec?.heatmap?.y, drawn: new Set(data.ys) },
      ];
    case 'scatter':
      return [
        {
          alias: spec?.scatter?.category,
          drawn: new Set(data.points.map(point => point.category)),
        },
      ];
    case 'metric':
      return [
        {
          alias: spec?.metric?.trend?.x,
          drawn: new Set((data.trend ?? []).map(point => point.x)),
          marksOngoing:
            data.period?.skipped ??
            (data.period?.unfinished ? data.period.at : undefined),
        },
      ];
    case 'waterfall':
      return [
        {
          alias: spec?.waterfall?.x,
          drawn: new Set(data.steps.map(step => step.x)),
        },
      ];
    case 'treemap':
      return spec?.treemap?.parent === undefined
        ? [
            {
              alias: spec?.treemap?.category,
              drawn: new Set(data.tiles.map(tile => tile.group)),
            },
          ]
        : [
            {
              alias: spec.treemap.parent,
              drawn: new Set(data.tiles.map(tile => tile.group)),
            },
            {
              alias: spec.treemap.category,
              drawn: new Set(
                data.tiles.flatMap(tile =>
                  (tile.tiles ?? []).map(inner => inner.group),
                ),
              ),
            },
          ];
    case 'boxplot':
      return [
        {
          alias: spec?.boxplot?.category,
          drawn: new Set(data.boxes.map(box => box.group)),
        },
      ];
    case 'candlestick':
      return [
        {
          alias: spec?.candlestick?.x,
          drawn: new Set(data.candles.map(candle => candle.x)),
        },
      ];
    case 'radar':
    case 'parallel':
      return [
        {
          alias: spec?.[data.type]?.category,
          drawn: new Set(data.profiles.map(profile => profile.group)),
        },
      ];
    case 'sunburst':
    case 'tree': {
      const levels = spec?.[data.type]?.levels ?? [];
      const byDepth = levels.map(() => new Set<unknown>());
      const visit = (nodes: readonly HierarchyNode[], depth: number) => {
        const bucket = byDepth[depth];
        if (!bucket) return;
        for (const node of nodes) {
          bucket.add(node.group);
          if (node.children) visit(node.children, depth + 1);
        }
      };
      visit(data.nodes, 0);
      return levels.map((alias, depth) => ({ alias, drawn: byDepth[depth] }));
    }
    case 'sankey': {
      const levels = spec?.sankey?.levels ?? [];
      const byDepth = levels.map(() => new Set<unknown>());
      for (const node of data.nodes) byDepth[node.level]?.add(node.group);
      return levels.map((alias, depth) => ({ alias, drawn: byDepth[depth] }));
    }
    case 'calendar':
      return [
        {
          alias: spec?.calendar?.date,
          drawn: new Set(data.days.map(day => day.at)),
          marksOngoing: data.unfinished?.at,
        },
      ];
    case 'themeRiver':
      return [
        {
          alias: spec?.themeRiver?.x,
          drawn: new Set(data.times),
          marksOngoing: data.unfinished?.at,
        },
        {
          alias: spec?.themeRiver?.splitBy,
          drawn: new Set(
            data.streams.flatMap(stream =>
              stream.other === true ? [] : [stream.value],
            ),
          ),
        },
      ];
    case 'funnel':
    case 'gauge':
    case 'map':
      return [];
  }
}
