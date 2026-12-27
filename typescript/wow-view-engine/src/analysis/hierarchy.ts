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
  AnalysisViewConfig,
  HierarchySpec,
  RecordData,
  SankeySpec,
} from '../model/index.js';
import {
  rowReader,
  seriesKey,
  UNMEASURED,
  type RowReader,
} from './chartRows.js';
import { forwardInTime, timeGroup } from './timeAxis.js';

/**
 * One part of a hierarchy: a value of its level's dimension, its number —
 * a leaf's own row's, a parent's the sum of its parts — and the group
 * values from the outermost level down to it.
 */
export interface HierarchyNode {
  /** The group value it stands for, on its own level. */
  group: unknown;
  value: number;
  /** Its own and its parents' group values, by alias: what a press drills. */
  path: RecordData;
  /** Its parts, on the next level; left out on the innermost one. */
  children?: HierarchyNode[];
  /**
   * A parent one of whose rows had no number (`unmeasured`): its number is
   * the sum of its parts drawn, not of all its groups (#7970).
   */
  partial?: true;
}

/**
 * What a sunburst or tree chart draws: the nested groups and their values.
 * @experimental
 */
export interface HierarchyData {
  type: 'sunburst' | 'tree';
  /** The outermost level's parts, each holding the next. */
  nodes: HierarchyNode[];
  /** How many levels deep: the spec's levels. */
  depth: number;
  /**
   * How many rows have no size to draw: a number that is not above zero,
   * which no part of a whole can be, or no number at all. They stay in the
   * table.
   */
  omitted: number;
  /** How many of `omitted` had no number at all; absent when none (#7970). */
  unmeasured?: number;
}

/**
 * The rows with a size, in the order a level is laid out: largest first,
 * which is how a part-of-whole reads — except over time, which runs
 * forward, as every time axis does. `read` is the question's
 * (`rowReader`): a bucket the source answered empty is its known 0, a
 * number not above zero, and no row with no number.
 */
export function sized(
  spec: { value: string },
  rows: readonly RecordData[],
  read: RowReader,
): {
  drawn: { row: RecordData; value: number }[];
  omitted: number;
  unmeasured: RecordData[];
} {
  let omitted = 0;
  const drawn: { row: RecordData; value: number }[] = [];
  const unmeasured: RecordData[] = [];
  for (const row of rows) {
    const value = read(row, spec.value);
    if (value === UNMEASURED) unmeasured.push(row);
    if (value === UNMEASURED || !(value > 0)) omitted += 1;
    else drawn.push({ row, value });
  }
  return { drawn, omitted, unmeasured };
}

/** `unmeasured` as the data's optional count: absent when none. */
export function counted(unmeasured: readonly RecordData[]): {
  unmeasured?: number;
} {
  return unmeasured.length > 0 ? { unmeasured: unmeasured.length } : {};
}

/**
 * A sunburst's or a tree's parts: every row a leaf under its parents, one
 * level a dimension, each parent the sum of its parts; each level laid out
 * largest first, a date level earliest first.
 */
export function shapeHierarchy(
  type: 'sunburst' | 'tree',
  spec: HierarchySpec,
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  numericMetrics?: readonly string[],
): HierarchyData {
  const { drawn, omitted, unmeasured } = sized(
    spec,
    rows,
    rowReader(config, numericMetrics),
  );
  type Building = HierarchyNode & { parts?: Map<string, Building> };
  const roots = new Map<string, Building>();
  for (const { row, value } of drawn) {
    let level = roots;
    const path: RecordData = {};
    spec.levels.forEach((alias, depth) => {
      const group = row[alias];
      path[alias] = group;
      const key = seriesKey(group);
      const node: Building = level.get(key) ?? {
        group,
        value: 0,
        path: { ...path },
      };
      node.value += value;
      level.set(key, node);
      if (depth < spec.levels.length - 1) {
        node.parts ??= new Map();
        level = node.parts;
      }
    });
  }
  // Every parent a row with no number would have been part of.
  for (const row of unmeasured) {
    let level: Map<string, Building> | undefined = roots;
    for (const alias of spec.levels) {
      const node: Building | undefined = level?.get(seriesKey(row[alias]));
      if (!node) break;
      node.partial = true;
      level = node.parts;
    }
  }
  const ordered = (level: Map<string, Building>, depth: number) => {
    const alias = spec.levels[depth];
    const nodes = [...level.values()];
    const sorted =
      alias !== undefined && timeGroup(config, alias)
        ? forwardInTime(nodes, node => node.group)
        : nodes.sort((a, b) => b.value - a.value);
    return sorted.map(({ parts, ...node }): HierarchyNode =>
      parts ? { ...node, children: ordered(parts, depth + 1) } : node,
    );
  };
  return {
    type,
    nodes: ordered(roots, 0),
    depth: spec.levels.length,
    omitted,
    ...counted(unmeasured),
  };
}

/** One node of a sankey: a value of one level's dimension. */
export interface SankeyNode {
  /** Which level, from the left: the index into the spec's levels. */
  level: number;
  /** The group value it stands for. */
  group: unknown;
  /** Its size: the larger of what flows in and what flows out. */
  value: number;
  /** A row through it had no number: its size leaves that row out (#7970). */
  partial?: true;
}

/** One band of a sankey, between two nodes of neighbouring levels. */
export interface SankeyLink {
  /** Index into `nodes`: where it flows from. */
  from: number;
  /** Index into `nodes`: where it flows to. */
  to: number;
  value: number;
  /** A row along it had no number: its value leaves that row out (#7970). */
  partial?: true;
}

/**
 * What a sankey chart draws: its nodes and the links between them.
 * @experimental
 */
export interface SankeyData {
  type: 'sankey';
  /** Level by level, each level largest first (a date level earliest first). */
  nodes: SankeyNode[];
  /** Largest first. */
  links: SankeyLink[];
  /** How many rows are no band: not above zero, or no number at all. */
  omitted: number;
  /** How many of `omitted` had no number at all; absent when none (#7970). */
  unmeasured?: number;
}

/**
 * A sankey's nodes and bands: every row adds its number to the band between
 * each two neighbouring levels' values; a node is as large as the larger of
 * what flows in and out. A value that appears on two levels is two nodes —
 * a flow runs left to right and never back. Rows not above zero are no
 * band and are counted.
 */
export function shapeSankey(
  spec: SankeySpec,
  config: AnalysisViewConfig,
  rows: readonly RecordData[],
  numericMetrics?: readonly string[],
): SankeyData {
  const { drawn, omitted, unmeasured } = sized(
    spec,
    rows,
    rowReader(config, numericMetrics),
  );
  const levels = spec.levels.map(
    () => new Map<string, { group: unknown; into: number; out: number }>(),
  );
  const bands = new Map<
    string,
    { from: string; to: string; level: number; value: number }
  >();
  for (const { row, value } of drawn)
    spec.levels.forEach((alias, level) => {
      const key = seriesKey(row[alias]);
      const node = levels[level].get(key) ?? {
        group: row[alias],
        into: 0,
        out: 0,
      };
      if (level > 0) node.into += value;
      if (level < spec.levels.length - 1) {
        node.out += value;
        const next = seriesKey(row[spec.levels[level + 1]]);
        const band = `${level}:${key.length}:${key}${next}`;
        const entry = bands.get(band) ?? {
          from: key,
          to: next,
          level,
          value: 0,
        };
        entry.value += value;
        bands.set(band, entry);
      }
      levels[level].set(key, node);
    });
  // The nodes and bands a row with no number would have flowed through.
  const touchedNodes = new Set<string>();
  const touchedBands = new Set<string>();
  for (const row of unmeasured)
    spec.levels.forEach((alias, level) => {
      const key = seriesKey(row[alias]);
      touchedNodes.add(`${level}:${key}`);
      if (level < spec.levels.length - 1) {
        const next = seriesKey(row[spec.levels[level + 1]]);
        touchedBands.add(`${level}:${key.length}:${key}${next}`);
      }
    });
  const nodes: SankeyNode[] = [];
  const at = new Map<string, number>();
  levels.forEach((level, index) => {
    const alias = spec.levels[index];
    const entries = [...level.entries()].map(([key, node]) => ({
      key,
      group: node.group,
      value: Math.max(node.into, node.out),
    }));
    const sorted = timeGroup(config, alias)
      ? forwardInTime(entries, entry => entry.group)
      : entries.sort((a, b) => b.value - a.value);
    for (const entry of sorted) {
      at.set(`${index}:${entry.key}`, nodes.length);
      nodes.push({
        level: index,
        group: entry.group,
        value: entry.value,
        ...(touchedNodes.has(`${index}:${entry.key}`) ? { partial: true } : {}),
      });
    }
  });
  const links = [...bands.entries()]
    .map(([key, band]) => ({
      from: at.get(`${band.level}:${band.from}`)!,
      to: at.get(`${band.level + 1}:${band.to}`)!,
      value: band.value,
      ...(touchedBands.has(key) ? { partial: true as const } : {}),
    }))
    .sort((a, b) => b.value - a.value);
  return { type: 'sankey', nodes, links, omitted, ...counted(unmeasured) };
}

/**
 * The levels a hierarchy or a flow draws (`fitChartSlots`): the ones the
 * spec lists that are still dimensions, in its order — the analyst's — and
 * every other dimension after them, since a chart consumes every group.
 */
export function chartLevels(
  listed: readonly string[] | undefined,
  groups: readonly string[],
): string[] {
  const kept = [...new Set(listed ?? [])].filter(alias =>
    groups.includes(alias),
  );
  return [...kept, ...groups.filter(alias => !kept.includes(alias))];
}
