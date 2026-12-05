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
import { valueLabelsOn, type WaterfallData } from '../../analysis/index.js';
import { stepValue } from '../../analysis/waterfall.js';
import type { ChartSpec } from '../../model/index.js';
import { categoryFrame } from './categoryFrame.js';
import type { ColumnTitle, ValueLabel } from './family.js';
import { color } from './palette.js';
import { emphasized, type ChartTheme } from './theme.js';
import { tooltipHtml } from './tooltip.js';

/** What a waterfall reads besides its steps. */
interface WaterfallContext {
  spec?: ChartSpec;
  label: ValueLabel;
  column: ColumnTitle;
  animate: boolean;
  pickable: boolean;
  /** The words the drawing writes itself, in the surface's language. */
  words: WaterfallWords;
}

/** The words a waterfall writes that are not its data's. */
export interface WaterfallWords {
  total: string;
  increase: string;
  decrease: string;
  running: string;
  /** What the total is of over rows cut short: the groups shown (`total-basis`). */
  basis: string;
  /**
   * What a running total and the total are of past a step with no number:
   * the steps measured (`measured`) — the step's group is still shown, on
   * the axis.
   */
  measured: string;
}

/** What a bar with no number says where its number would be. */
const NONE = '\u2014';

/** One bar as drawn: a step, or the closing total. */
interface DrawnBar {
  /** The name under it: the step's group, or 「合计」. */
  name: string;
  /** Where it runs from and to on the value axis. */
  from: number;
  to: number;
  /** A rise, a fall, or the total the steps arrive at. */
  kind: 'up' | 'down' | 'total';
  /**
   * Set on a bar nothing measured — a step, or a total with no step to sum
   * and no whole (#7900): no bar is drawn, its name stays on the axis, and
   * its number reads 「—」.
   */
  unmeasured?: true;
  /** Its number as a label writes it: a step signed, the total not. */
  text: string;
  /** The same, whole, for the tooltip. */
  whole: string;
  /** The running total after it, whole; a step only. */
  running?: string;
  /**
   * What its running total, or the total, is of, said with it wherever it
   * is read: past a step with no number it is the sum of the steps
   * measured, not the whole.
   */
  basis?: string;
}

/** A change written with its sign: a rise is 「+12」, a fall 「-12」. */
function signed(value: number, text: string): string {
  return value > 0 ? `+${text}` : text;
}

/**
 * The bars a waterfall draws, in order: one a step, floating from the
 * running total before it to the one after, and — unless the spec asked
 * for none — the total the steps arrive at, standing on zero. A step that
 * changes nothing is a rise of nothing, drawn as a sliver; a step nothing
 * measured is no bar at all, and the running total steps over it. Past such
 * a step the total is the whole the totals row measured, else the sum of
 * the steps measured, which it says (`basis`), else no number.
 */
export function drawnBars(
  data: WaterfallData,
  { spec, label, words }: Pick<WaterfallContext, 'spec' | 'label' | 'words'>,
): DrawnBar[] {
  const alias = spec?.waterfall?.value;
  // Whether a step with no number came before: every running total from
  // there on is of the steps measured, and says so as the total does.
  let past = false;
  const bars: DrawnBar[] = data.steps.map(step => {
    const name = label(spec?.waterfall?.x, step.x);
    const value = stepValue(step);
    // A step with no number has no running total of its own: the one it
    // stands at is the one before it, and reads as a step that changed
    // nothing (or as 0 before anything was measured).
    if (value === null) {
      past = true;
      return {
        name,
        from: step.start,
        to: step.end,
        kind: 'up',
        unmeasured: true,
        text: '',
        whole: NONE,
        running: NONE,
      };
    }
    return {
      name,
      from: step.start,
      to: step.end,
      kind: value < 0 ? 'down' : 'up',
      text: signed(value, label(alias, value, true)),
      whole: signed(value, label(alias, value)),
      running: label(alias, step.end),
      ...(past ? { basis: words.measured } : {}),
    };
  });
  // A sum of the steps measured says so; the data tell it apart from the
  // whole (`totalPartial`), so the steps are not scanned for it here.
  const partial = data.totalPartial === true;
  if (data.total !== undefined)
    bars.push({
      name: words.total,
      from: 0,
      to: data.total,
      kind: 'total',
      text: label(alias, data.total, true),
      whole: label(alias, data.total),
      ...(partial ? { basis: words.measured } : {}),
    });
  else if (data.totalUnmeasured === true)
    bars.push({
      name: words.total,
      from: 0,
      to: 0,
      kind: 'total',
      unmeasured: true,
      text: '',
      whole: NONE,
    });
  return bars;
}

/**
 * A waterfall as the library draws it: bars stacked on an unseen base, so
 * each floats where the steps before it left the running total (the library's
 * own bars, nothing more to load). A rise is filled with `--_fve-rise-fill`
 * and a fall with `--_fve-fall-fill` — a direction, whose colours the host's
 * change convention picks (success and destructive unless `red-up` crosses
 * them, themes.md 2.6), as fills rather than the inks its words are in —
 * and the closing total the palette's first slot, as one series does.
 *
 * Its number is written past the bar's end, over a rise and under a fall,
 * in the foreground ink: on the page rather than on the fill, so it reads
 * on either colour in either mode. The stack adds whatever the sign
 * (`stackStrategy: 'all'`), so a step that crosses zero floats across it.
 */
export function waterfallOption(
  data: WaterfallData,
  context: WaterfallContext,
  theme: ChartTheme,
): EChartsCoreOption {
  const { spec, label, column, animate, pickable } = context;
  const bars = drawnBars(data, context);
  const fills = {
    up: theme.resolve('var(--_fve-rise-fill)'),
    down: theme.resolve('var(--_fve-fall-fill)'),
    total: theme.resolve(color(0)),
  };
  const kindWord = {
    up: context.words.increase,
    down: context.words.decrease,
    total: context.words.total,
  };
  const labelled = valueLabelsOn(spec);
  const alias = spec?.waterfall?.value;
  const stacked = {
    type: 'bar',
    stack: 'waterfall',
    stackStrategy: 'all',
  };
  const frame = categoryFrame({
    theme,
    animate,
    categories: bars.map(bar => bar.name),
    categoryTitle: column(spec?.waterfall?.x),
    valueTitle: column(alias),
    valueTick: value => label(alias, value, 'tick'),
    scaled: false,
    bottom: 8,
  });
  return {
    ...frame,
    tooltip: {
      ...frame.tooltip,
      formatter: ({ dataIndex }: { dataIndex: number }) => {
        const bar = bars[dataIndex];
        // A bar with no number is no mark, and nothing to point at.
        if (!bar || bar.unmeasured) return '';
        return tooltipHtml(
          bar.name,
          [
            {
              color: fills[bar.kind],
              name: kindWord[bar.kind],
              value: bar.whole,
            },
            ...(bar.running === undefined
              ? []
              : [
                  {
                    color: 'transparent',
                    name: context.words.running,
                    value: bar.running,
                  },
                ]),
          ],
          bar.basis,
        );
      },
    },
    series: [
      {
        ...stacked,
        id: 'base',
        silent: true,
        tooltip: { show: false },
        itemStyle: { color: 'transparent' },
        emphasis: { disabled: true },
        data: bars.map(bar =>
          bar.unmeasured ? '-' : Math.min(bar.from, bar.to),
        ),
      },
      {
        ...stacked,
        // `s0`: the one series whose every datum is a group (`faded`).
        id: 's0',
        cursor: pickable ? 'pointer' : 'default',
        barCategoryGap: '24%',
        // A step of nothing keeps a sliver, so it reads as a step of zero.
        barMinHeight: 2,
        // A bar with no number is no datum: no sliver, no label, its
        // category kept on the axis.
        data: bars.map(bar => ({
          value: bar.unmeasured ? '-' : Math.abs(bar.to - bar.from),
          itemStyle: {
            color: fills[bar.kind],
            borderRadius: theme.bar.radius,
          },
          emphasis: {
            itemStyle: { color: emphasized(theme, fills[bar.kind]) },
          },
          label: {
            show: labelled,
            position: bar.to < bar.from ? 'bottom' : 'top',
            color: theme.foreground,
            fontSize: theme.text.labelSize,
            formatter: () => bar.text,
          },
        })),
        labelLayout: { hideOverlap: true },
      },
    ],
  };
}
