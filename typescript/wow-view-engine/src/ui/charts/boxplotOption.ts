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

import type { EChartsCoreOption } from 'echarts/core';
import { boxplotCurrencyAt } from '../../analysis/chartCurrencies.js';
import { groupKeyText, type BoxplotData } from '../../analysis/index.js';
import type { ChartSpec, RecordData } from '../../model/index.js';
import { categoryFrame } from './categoryFrame.js';
import type { ColumnTitle, ValueLabel } from './family.js';
import { FADED_OPACITY } from './highlight.js';
import { colorOf, pinnedColor } from './palette.js';
import { emphasized, mixColor, type ChartTheme } from './theme.js';
import { tooltipHtml } from './tooltip.js';

/** What a boxplot reads besides its boxes. */
interface BoxplotContext {
  spec?: ChartSpec;
  label: ValueLabel;
  column: ColumnTitle;
  animate: boolean;
  pickable: boolean;
  /** The group a press set the board's filter to (D22 I): the rest faint. */
  highlight?: (row: RecordData) => boolean;
}

/** The five slots in the order the library reads a box's value. */
const FIVE = ['low', 'q1', 'median', 'q3', 'high'] as const;

/**
 * How strong a box's fill is against the ground: pale enough that the
 * median's line reads across it, the edge in the full slot colour.
 */
const BOX_FILL = 0.25;

/** One drawn box, as the tooltip, the press and the reading take it. */
interface DrawnBox {
  /** The group value it stands for, keyed by the dimension's alias. */
  row: RecordData;
  /** Its name, as its column reads it. */
  name: string;
}

/**
 * The widest a box grows: a box is read by its ends and its median, and a
 * wide one on few groups was a slab. The box's geometry, not the theme's.
 */
const BOX_MAX_WIDTH = 48;

/** Every box, in the order drawn; its place is how a press is read back. */
export function drawnBoxes(
  data: BoxplotData,
  { spec, label }: Pick<BoxplotContext, 'spec' | 'label'>,
): DrawnBox[] {
  const category = spec?.boxplot?.category;
  return data.boxes.map(box => ({
    row: category === undefined ? {} : { [category]: box.group },
    name: label(category, box.group),
  }));
}

/**
 * A boxplot as the library draws it: a box per group from the lower to the
 * upper quartile with the median across it, whiskers to the lowest and the
 * highest — the five numbers Wow computed, never recomputed from records
 * here. The value axis is the field's, read as its column reads it, and
 * does not start at 0: a spread is read against itself.
 */
export function boxplotOption(
  data: BoxplotData,
  context: BoxplotContext,
  theme: ChartTheme,
): EChartsCoreOption {
  const { spec, label, column, animate, pickable, highlight } = context;
  const boxplot = spec?.boxplot;
  const boxes = drawnBoxes(data, context);
  const measured = boxplot?.median;
  const defaultEdge = theme.resolve(
    colorOf(spec, 0, ...(measured ? [measured] : [])),
  );
  const defaultFill = mixColor(theme.ground, defaultEdge, BOX_FILL);
  const edges = data.boxes.map(box => {
    const pinned = pinnedColor(spec, groupKeyText(box.group));
    return pinned === undefined ? defaultEdge : theme.resolve(pinned);
  });
  const fills = edges.map(edge =>
    edge === defaultEdge ? defaultFill : mixColor(theme.ground, edge, BOX_FILL),
  );
  const anyLit = highlight ? boxes.some(box => highlight(box.row)) : false;
  const frame = categoryFrame({
    theme,
    animate,
    categories: boxes.map(box => box.name),
    categoryTitle: column(boxplot?.category),
    valueTitle: column(measured),
    valueTick: value => label(measured, value, 'tick'),
    scaled: true,
  });
  return {
    ...frame,
    tooltip: {
      ...frame.tooltip,
      formatter: ({ dataIndex }: { dataIndex: number }) => {
        const box = data.boxes[dataIndex];
        if (!box || !boxplot) return '';
        // Each number named by its column — 「实付的第 25 百分位」, never a
        // 「下四分位」 the metrics may not be — highest first, as the box
        // reads from the top.
        const boxEdge = edges[dataIndex] ?? defaultEdge;
        const boxFill = fills[dataIndex] ?? defaultFill;
        return tooltipHtml(
          boxes[dataIndex]?.name ?? '',
          [...FIVE].reverse().map(slot => ({
            color: slot === 'median' ? boxEdge : boxFill,
            name: column(boxplot[slot]) ?? slot,
            value: label(
              boxplot[slot],
              box[slot],
              undefined,
              boxplotCurrencyAt(data, dataIndex, slot),
            ),
          })),
        );
      },
    },
    series: [
      {
        type: 'boxplot',
        cursor: pickable ? 'pointer' : 'default',
        boxWidth: ['20%', BOX_MAX_WIDTH],
        data: data.boxes.map((box, index) => {
          const boxEdge = edges[index] ?? defaultEdge;
          const boxFill = fills[index] ?? defaultFill;
          const faint = anyLit && !highlight?.(boxes[index].row);
          const custom = boxEdge !== defaultEdge;
          return {
            value: FIVE.map(slot => box[slot]),
            ...(custom || faint
              ? {
                  itemStyle: {
                    ...(custom ? { color: boxFill, borderColor: boxEdge } : {}),
                    ...(faint ? { opacity: FADED_OPACITY } : {}),
                  },
                }
              : {}),
            ...(custom
              ? {
                  emphasis: {
                    itemStyle: {
                      color: mixColor(theme.ground, boxEdge, BOX_FILL * 2),
                      borderColor: emphasized(theme, boxEdge),
                      borderWidth: theme.line.width,
                    },
                  },
                }
              : {}),
          };
        }),
        // A box's outline is drawn as a derived line is, three quarters of
        // a line; under the pointer, a whole one.
        itemStyle: {
          color: defaultFill,
          borderColor: defaultEdge,
          borderWidth: theme.line.width * 0.75,
        },
        emphasis: {
          itemStyle: {
            color: mixColor(theme.ground, defaultEdge, BOX_FILL * 2),
            borderColor: emphasized(theme, defaultEdge),
            borderWidth: theme.line.width,
          },
        },
      },
    ],
  };
}
