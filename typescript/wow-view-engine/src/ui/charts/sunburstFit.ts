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
import type { HierarchyData, HierarchyNode } from '../../analysis/index.js';

/** Inner and outer radii of a sunburst, as shares of half the plot's shorter side. */
export const SUNBURST_INNER = 0.12;
export const SUNBURST_OUTER = 0.92;
/** Arcs wider than a quarter circle read tangentially along their ring rather than radially across the center hole. */
export const WIDE_ARC_SHARE = 0.25;
/** Minimum arc angle in degrees for which ECharts draws a sunburst label (`minAngle: 8`). */
const MIN_LABEL_ANGLE_SHARE = 8 / 360;
/** Padding kept inside each ring boundary when fitting sunburst labels, in pixels. */
const RING_PAD = 8;
/** Floor for truncated sunburst label width on very small plots, in pixels. */
const MIN_LABEL_WIDTH = 12;

/**
 * Constrains sunburst labels to their ring's radial thickness (or tangential
 * chord width where every visible arc on a ring is wide enough to rotate
 * tangentially) so long names on a dominant inner ring never bleed across
 * the center hole or into neighbouring rings.
 */
export function sunburstFit(
  data: HierarchyData,
): (width: number, height: number) => EChartsCoreOption | undefined {
  const depth = Math.max(1, data.depth);
  const whole = data.nodes.reduce((sum, entry) => sum + entry.value, 0);
  const allTangential = Array.from({ length: depth }, () => true);
  const hasVisible = Array.from({ length: depth }, () => false);
  const minWideShare = Array.from({ length: depth }, () => 1);
  const walk = (nodes: readonly HierarchyNode[], level: number) => {
    if (level >= depth) return;
    for (const entry of nodes) {
      const share = whole > 0 ? entry.value / whole : 0;
      if (share >= MIN_LABEL_ANGLE_SHARE) {
        hasVisible[level] = true;
        if (share <= WIDE_ARC_SHARE) {
          allTangential[level] = false;
        } else {
          minWideShare[level] = Math.min(minWideShare[level], share);
        }
      }
      if (entry.children) walk(entry.children, level + 1);
    }
  };
  walk(data.nodes, 0);
  return (width, height) => {
    if (width <= 0 || height <= 0 || data.nodes.length === 0) return undefined;
    const radius = Math.min(width, height) / 2;
    const span = radius * (SUNBURST_OUTER - SUNBURST_INNER);
    const band = span / depth;
    const radialWidth = Math.max(MIN_LABEL_WIDTH, Math.floor(band - RING_PAD));
    const levels = Array.from({ length: depth }, (_, level) => {
      if (!hasVisible[level] || !allTangential[level]) {
        return { label: { width: radialWidth, overflow: 'truncate' } };
      }
      const r0 = radius * SUNBURST_INNER + level * band;
      const r1 = r0 + band;
      const rMid = (r0 + r1) / 2;
      const outerLimit = Math.max(rMid, r1 - RING_PAD / 2);
      const chord =
        2 * Math.sqrt(Math.max(0, outerLimit * outerLimit - rMid * rMid));
      const arc =
        2 *
        rMid *
        Math.sin(
          Math.min(minWideShare[level] * 2 * Math.PI, Math.PI * 0.6) / 2,
        );
      const tangentialWidth = Math.max(
        radialWidth,
        Math.floor(Math.min(chord, arc) - RING_PAD),
      );
      return { label: { width: tangentialWidth, overflow: 'truncate' } };
    });
    return {
      series: [
        {
          label: { width: radialWidth, overflow: 'truncate' },
          levels: [{}, ...levels],
        },
      ],
    };
  };
}
