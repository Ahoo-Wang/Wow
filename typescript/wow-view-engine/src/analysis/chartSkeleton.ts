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

import {
  CHART_FAMILY,
  type ChartFamily,
  type ChartType,
  type Issue,
  type IssuePath,
} from '../model/index.js';
import { issue } from '../filter/index.js';

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/**
 * The family a chart type draws with, or `undefined` for a type this version
 * does not know — one only an object's prototype has (`constructor`)
 * included, which a bare lookup would resolve to `Object` (#9909).
 */
export function chartFamilyOf(type: unknown): ChartFamily | undefined {
  return typeof type === 'string' &&
    Object.prototype.hasOwnProperty.call(CHART_FAMILY, type)
    ? CHART_FAMILY[type as ChartType]
    : undefined;
}

/**
 * The lists each family's rules walk, required or optional, and whether
 * each entry is an object (the rest are aliases, which the rules compare).
 */
const LISTS: Partial<
  Record<
    ChartFamily,
    readonly { key: string; required: boolean; objects: boolean }[]
  >
> = {
  cartesian: [
    { key: 'series', required: true, objects: true },
    { key: 'referenceLines', required: false, objects: true },
    { key: 'referenceBands', required: false, objects: true },
    { key: 'derived', required: false, objects: true },
  ],
  radar: [{ key: 'metrics', required: true, objects: false }],
  parallel: [{ key: 'metrics', required: true, objects: false }],
  sunburst: [{ key: 'levels', required: true, objects: false }],
  tree: [{ key: 'levels', required: true, objects: false }],
  sankey: [{ key: 'levels', required: true, objects: false }],
};

/** The members of a family that are objects when present. */
const OBJECTS: Partial<Record<ChartFamily, readonly string[]>> = {
  metric: ['compare', 'trend'],
};

/**
 * Whether a chart's family object has the skeleton its rules read through:
 * an object, its lists arrays (of objects where the rules read members off
 * each), its funnel's stages one of the two shapes, its nested members
 * objects. A stored chart written by another version may have none of it,
 * and the rules dereference without looking: each wrong piece is
 * `analysis.config.malformed` at its path, never a `TypeError` (#9909).
 * A type this version does not know has no skeleton to check: its rules
 * say so (`chart.type.unknown`).
 */
export function chartSkeletonIssues(chart: Record<string, unknown>): Issue[] {
  const family = chartFamilyOf(chart.type);
  if (!family) return [];
  const spec = chart[family];
  // A missing family object is its rules' own finding (`chart.family.missing`).
  if (spec === undefined) return [];
  const at: IssuePath = ['chart', family];
  const malformed = (path: IssuePath) => [
    issue('analysis.config.malformed', path),
  ];
  if (!isObject(spec)) return malformed(at);
  const issues: Issue[] = [];
  for (const { key, required, objects } of LISTS[family] ?? []) {
    const value = spec[key];
    if (value === undefined && !required) continue;
    if (!Array.isArray(value)) {
      issues.push(...malformed([...at, key]));
      continue;
    }
    if (objects)
      value.forEach((entry, index) => {
        if (!isObject(entry)) issues.push(...malformed([...at, key, index]));
      });
  }
  for (const key of OBJECTS[family] ?? [])
    if (spec[key] !== undefined && !isObject(spec[key]))
      issues.push(...malformed([...at, key]));
  if (family === 'funnel') issues.push(...funnelStages(spec.stages, at));
  return issues;
}

function funnelStages(stages: unknown, at: IssuePath): Issue[] {
  const path: IssuePath = [...at, 'stages'];
  const malformed = (where: IssuePath) => [
    issue('analysis.config.malformed', where),
  ];
  if (!isObject(stages)) return malformed(path);
  if (stages.from === 'group')
    return Array.isArray(stages.order) ? [] : malformed([...path, 'order']);
  if (stages.from !== 'metrics') return malformed([...path, 'from']);
  if (!Array.isArray(stages.items)) return malformed([...path, 'items']);
  return stages.items.flatMap((item, index) =>
    isObject(item) ? [] : malformed([...path, 'items', index]),
  );
}
