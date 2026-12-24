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

/**
 * Vertical compaction and writing updated panel boxes onto a board config:
 * the part of grid layout that panel removal needs, kept separate from the
 * drag/arrange routines so `./spi` stays small.
 */

import { isPlainObject } from '../filter/index.js';
import {
  DASHBOARD_GRID_COLUMNS,
  type DashboardPanel,
  type DashboardViewConfig,
  type PanelLayout,
  hasFixedHeight,
  overlaid,
} from '../model/index.js';
import { fitsGrid } from './grid.js';
import { panelsOf } from './panels.js';

/** A panel's geometry under its id: what `placePanel` reads and returns. */
export interface PlacedPanel extends PanelLayout {
  id: string;
}

/** Whether two boxes share at least one cell. */
export function overlaps(a: PanelLayout, b: PanelLayout): boolean {
  return (
    a.x < b.x + b.w && b.x < a.x + a.w && a.y < b.y + b.h && b.y < a.y + a.h
  );
}

/** Whether two layouts are the same four numbers. */
export function sameLayout(a: PanelLayout, b: PanelLayout): boolean {
  return a.x === b.x && a.y === b.y && a.w === b.w && a.h === b.h;
}

export function geometry({ x, y, w, h }: PanelLayout): PanelLayout {
  return { x, y, w, h };
}

/**
 * The panels floated up: each, in reading order, rises as far as it can
 * without touching one already settled, and one that overlaps a settled
 * panel (a stored config may hold two on one cell) drops below it instead.
 * No panel passes another on the way up, so the order a reader sees down a
 * column is kept; only the holes go.
 */
export function compactLayout(panels: readonly PlacedPanel[]): PlacedPanel[] {
  return compactAround(panels, [], -1);
}

/**
 * `panels` with every box but `skip` settled in reading order against
 * `settled` and each other; `skip` keeps its place (`-1` skips nothing).
 * `held` is the panel a hand is placing, if any (see `settle`).
 */
export function compactAround(
  panels: readonly PlacedPanel[],
  settled: PlacedPanel[],
  skip: number,
  held?: PlacedPanel,
): PlacedPanel[] {
  const out = [...panels];
  const order = panels
    .map((_, index) => index)
    .filter(index => index !== skip)
    .sort(
      (a, b) => panels[a].y - panels[b].y || panels[a].x - panels[b].x || a - b,
    );
  for (const index of order) {
    const box = settle(panels[index], settled, held);
    out[index] = box;
    settled.push(box);
  }
  return out;
}

/**
 * One box floated up until the row above it is taken, then dropped below
 * whatever it still overlaps.
 *
 * Except that a box the panel in hand has landed on first tries the room
 * just above that panel, as react-grid-layout's vertical compactor does for
 * the item being dragged: so a panel put down squarely on the one below it
 * trades places with it, rather than both going back where they were.
 */
export function settle(
  box: PlacedPanel,
  settled: readonly PlacedPanel[],
  held?: PlacedPanel,
): PlacedPanel {
  let y = box.y;
  while (y > 0 && !settled.some(other => overlaps(other, { ...box, y: y - 1 })))
    y -= 1;
  let placed = y === box.y ? box : { ...box, y };
  if (held && overlaps(held, placed)) {
    const above = { ...placed, y: held.y - placed.h };
    if (above.y >= 0 && !settled.some(other => overlaps(other, above)))
      return settle(above, settled);
  }
  let hit = settled.find(other => overlaps(other, placed));
  while (hit) {
    placed = { ...placed, y: hit.y + hit.h };
    hit = settled.find(other => overlaps(other, placed));
  }
  return placed;
}

/**
 * A config with these boxes written into the panels they name, or the same
 * config when none of them moves. A panel no box names, or a box that does
 * not fit the grid, is left as it is; a panel whose stored layout did not fit
 * is written back once given a fitting box (#10239). A box that says
 * `fixedHeight` sets it; one that does not keeps the panel's own (D68).
 */
export function withLayouts(
  config: DashboardViewConfig,
  boxes: readonly PlacedPanel[],
  columns: number = DASHBOARD_GRID_COLUMNS,
): DashboardViewConfig {
  const panels: readonly unknown[] = panelsOf(config);
  const moved = new Map(boxes.map(box => [box.id, box]));
  let changed = false;
  const next = panels.map(panel => {
    if (!isPlainObject(panel) || typeof panel.id !== 'string') return panel;
    const box = moved.get(panel.id);
    if (!box || !fitsGrid(box, columns)) return panel;
    const raw = isPlainObject(panel.layout) ? panel.layout : {};
    const fixed = hasFixedHeight(box.fixedHeight === undefined ? raw : box);
    const layout = overlaid(raw as unknown as PanelLayout, {
      ...geometry(box),
      fixedHeight: fixed ? true : undefined,
    });
    if (
      fitsGrid(raw, columns) &&
      sameLayout(raw, layout) &&
      hasFixedHeight(raw) === fixed
    )
      return panel;
    changed = true;
    return { ...panel, layout };
  });
  return changed ? { ...config, panels: next as DashboardPanel[] } : config;
}
