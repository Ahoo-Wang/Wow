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
import {
  groupKeyText,
  type TreemapData,
  type TreemapTile,
} from '../../analysis/index.js';
import { CHART_COLOR_SLOTS, type ChartSpec } from '../../model/index.js';
import type { RecordData } from '../../model/index.js';
import { formatShare } from './axis.js';
import type { ColumnTitle, ValueLabel } from './family.js';
import { FADED_OPACITY } from './highlight.js';
import { color, pinnedColor } from './palette.js';
import {
  emphasized,
  inkOn,
  mixColor,
  type ChartTheme,
  chartText,
} from './theme.js';
import { tooltipFrame, tooltipHtml } from './tooltip.js';

/** What a treemap reads besides its tiles. */
interface TreemapContext {
  spec?: ChartSpec;
  label: ValueLabel;
  column: ColumnTitle;
  locale?: string;
  animate: boolean;
  pickable: boolean;
  /** The group a press set the board's filter to (D22 I): the rest faint. */
  highlight?: (row: RecordData) => boolean;
}

/**
 * How far the smallest tile of a level fades toward the ground when the
 * tiles share one hue: shaded by rank, the biggest in the full colour.
 */
export const PALEST = 0.4;

/** One drawn tile, as the tooltip, the press and the reading take it. */
interface DrawnTile {
  /** The group values it stands for: its own, and its outer tile's. */
  row: RecordData;
  /** Its name, and its outer tile's first where it has one. */
  name: string;
  path: string;
  value: number;
  /** Its number as its column reads it, whole. */
  text: string;
  /** Its share of the whole drawn. */
  share: string;
}

/**
 * Every innermost tile, in the order drawn: each with the groups it stands
 * for, its name, its number and its share of the whole. Its id in the
 * option is its place here, which is how a press is read back.
 */
/** The air a tile's two lines take above their text: 16 over 12. */
const LEADING = 4;

export function drawnTiles(
  data: TreemapData,
  { spec, label, locale }: Pick<TreemapContext, 'spec' | 'label' | 'locale'>,
): DrawnTile[] {
  const treemap = spec?.treemap;
  const whole = data.tiles.reduce((sum, tile) => sum + tile.value, 0);
  const leaf = (tile: TreemapTile, outer?: TreemapTile): DrawnTile => {
    const name = label(treemap?.category, tile.group);
    const parent =
      outer === undefined ? undefined : label(treemap?.parent, outer.group);
    return {
      row: {
        ...(treemap ? { [treemap.category]: tile.group } : {}),
        ...(outer && treemap?.parent !== undefined
          ? { [treemap.parent]: outer.group }
          : {}),
      },
      name,
      path: parent === undefined ? name : `${parent} · ${name}`,
      value: tile.value,
      text: label(treemap?.value, tile.value),
      share: formatShare(whole > 0 ? tile.value / whole : 0, locale),
    };
  };
  return data.nested
    ? data.tiles.flatMap(outer =>
        (outer.tiles ?? []).map(tile => leaf(tile, outer)),
      )
    : data.tiles.map(tile => leaf(tile));
}

/**
 * The colours of one level's tiles. Up to the palette's size each takes a
 * slot of its own, in order; past it, each subsequent wave of slots steps
 * progressively toward the ground (floored at `PALEST`) so every tile stays
 * distinct without collapsing Top 15–20 treemaps into a single monochrome hue.
 */
const WAVE_STEP = 0.28;

export function levelColors(theme: ChartTheme, count: number): string[] {
  if (count <= CHART_COLOR_SLOTS)
    return Array.from({ length: count }, (_, index) =>
      theme.resolve(color(index)),
    );
  const waves = Math.ceil(count / CHART_COLOR_SLOTS);
  const step = Math.min(WAVE_STEP, (1 - PALEST) / Math.max(1, waves - 1));
  return Array.from({ length: count }, (_, index) => {
    const base = theme.resolve(color(index));
    const wave = Math.floor(index / CHART_COLOR_SLOTS);
    return wave === 0
      ? base
      : mixColor(theme.ground, base, Math.max(PALEST, 1 - wave * step));
  });
}

/**
 * A treemap as the library draws it: the whole cut into tiles by area,
 * each named on itself with its number under the name, the ground's colour
 * between them. Two levels nest the inner tiles inside a block per outer
 * value, headed by that value's name; an inner tile wears its block's
 * colour, shaded toward the ground by rank within it. The library's own
 * zoom, pan and breadcrumb are off: a press opens the follow-up menu on
 * the tile, as a press on a bar does, and the result never moves under
 * the reader.
 */
export function treemapOption(
  data: TreemapData,
  context: TreemapContext,
  theme: ChartTheme,
): EChartsCoreOption {
  const { spec, label, column, animate, pickable, highlight } = context;
  const tiles = drawnTiles(data, context);
  const lit = (row: RecordData) => !highlight || highlight(row);
  const anyLit = highlight ? tiles.some(tile => highlight(tile.row)) : false;
  // What each tile is painted, by its place, for its tooltip's swatch.
  const fills: string[] = [];
  let at = 0;
  const node = (tile: TreemapTile, fill: string) => {
    const drawn = tiles[at];
    const id = `t${at}`;
    fills[at] = fill;
    at += 1;
    return {
      id,
      name: drawn?.name ?? '',
      value: tile.value,
      itemStyle: {
        color: fill,
        ...(anyLit && drawn && !lit(drawn.row)
          ? { opacity: FADED_OPACITY }
          : {}),
      },
      label: { color: inkOn(theme, fill) },
      emphasis: { itemStyle: { color: emphasized(theme, fill) } },
    };
  };
  const outer = levelColors(theme, data.tiles.length);
  const outerFill = (group: unknown, index: number) => {
    const pinned = pinnedColor(spec, groupKeyText(group));
    return pinned === undefined
      ? (outer[index] ?? theme.resolve(color(0)))
      : theme.resolve(pinned);
  };
  const nodes = data.nested
    ? data.tiles.map((block, index) => {
        const fill = outerFill(block.group, index);
        const inner = block.tiles ?? [];
        return {
          id: `p${index}`,
          name: label(spec?.treemap?.parent, block.group),
          value: block.value,
          itemStyle: { color: fill, borderColor: fill },
          upperLabel: { color: inkOn(theme, fill) },
          children: inner.map((tile, rank) =>
            node(
              tile,
              inner.length > 1
                ? mixColor(
                    theme.ground,
                    fill,
                    1 - (rank / (inner.length - 1)) * (1 - PALEST),
                  )
                : fill,
            ),
          ),
        };
      })
    : data.tiles.map((tile, index) => node(tile, outerFill(tile.group, index)));
  const measured = column(spec?.treemap?.value) ?? '';
  /** Which innermost tile a datum is (`t{n}`); an outer block is none. */
  const tileOf = (datum: { id?: string } | undefined) =>
    datum?.id?.startsWith('t') ? Number(datum.id.slice(1)) : undefined;
  return {
    animation: animate,
    animationDuration: 300,
    textStyle: chartText(theme),
    tooltip: {
      ...tooltipFrame(theme),
      trigger: 'item',
      formatter: ({ data: datum }: { data?: { id?: string } }) => {
        const place = tileOf(datum);
        const tile = place === undefined ? undefined : tiles[place];
        if (!tile || place === undefined) return '';
        return tooltipHtml(tile.path, [
          {
            color: fills[place] ?? 'transparent',
            name: measured,
            value: `${tile.text} · ${tile.share}`,
          },
        ]);
      },
    },
    series: [
      {
        type: 'treemap',
        cursor: pickable ? 'pointer' : 'default',
        left: 0,
        top: 0,
        right: 0,
        bottom: 0,
        roam: false,
        nodeClick: false,
        breadcrumb: { show: false },
        // Largest first, as the kernel ordered them.
        sort: false,
        data: nodes,
        label: {
          show: true,
          position: 'insideTopLeft',
          fontSize: theme.text.size,
          lineHeight: theme.text.size + LEADING,
          overflow: 'truncate',
          formatter: ({ data: datum }: { data?: { id?: string } }) => {
            const place = tileOf(datum);
            const tile = place === undefined ? undefined : tiles[place];
            return tile
              ? `${richText('name', tile.name)}\n${richText('value', label(spec?.treemap?.value, tile.value, true))}`
              : '';
          },
          rich: {
            name: {
              fontSize: theme.text.size,
              lineHeight: theme.text.size + LEADING,
            },
            value: {
              fontSize: theme.text.labelSize,
              lineHeight: theme.text.labelSize + LEADING,
              opacity: 0.85,
            },
          },
        },
        upperLabel: {
          show: data.nested,
          // Its own words: left to itself it takes the tiles' formatter,
          // which names tiles only, and a block's header stood empty.
          formatter: '{b}',
          height: 20,
          fontSize: theme.text.size,
          fontWeight: 500,
          overflow: 'truncate',
        },
        itemStyle: { borderColor: theme.ground, borderWidth: 1, gapWidth: 2 },
        levels: data.nested
          ? [
              { itemStyle: { borderWidth: 0, gapWidth: 3 } },
              { itemStyle: { borderWidth: 2, gapWidth: 1 } },
              { itemStyle: { borderColor: theme.ground, borderWidth: 1 } },
            ]
          : [],
      },
    ],
  };
}

/**
 * Wraps `text` in an ECharts rich-text style without letting `{style|...}` or
 * `}` inside the value break out of its style: neutralize `{word|` openers
 * with a zero-width space and leave literal `}` outside the style spans so
 * zrender draws them in the label's own base font.
 */
function richText(style: string, text: string): string {
  return text
    .replace(/\{(?=[a-zA-Z0-9_]+\|)/g, '{\u200b')
    .split('}')
    .map(part => (part.length > 0 ? `{${style}|${part}}` : ''))
    .join('}');
}
