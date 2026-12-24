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
 * Removing a panel and replacing a view panel's target view, plus the panel
 * lookup and compaction helpers shared with `edit.ts`; kept in its own module
 * so `./spi` does not pull in panel-adding or content-editing code.
 */

import { isPlainObject } from '../filter/index.js';
import {
  type DashboardPanel,
  type DashboardViewConfig,
  type DashboardViewPanel,
  without,
} from '../model/index.js';
import { compactLayout, type PlacedPanel, withLayouts } from './compact.js';
import { fitsGrid } from './grid.js';
import { isViewPanel, panelTab } from './panels.js';

/**
 * The board without one panel, its tab compacted where the panel stood.
 * @experimental
 */
export function removePanel(
  config: DashboardViewConfig,
  id: string,
): DashboardViewConfig {
  const panel = findPanel(config, id);
  if (!panel) return config;
  const tab = panelTab(config, panel);
  const rest = {
    ...config,
    panels: config.panels.filter(entry => entry !== panel),
  };
  return compactTab(rest, tab);
}

/**
 * A data panel showing another saved view (「替换视图」). The title
 * and the wiring stay the panel's — a replaced view is usually the same
 * data asked better, and a binding the new view cannot carry is reported by
 * admission. The override goes: it said how to look at the view replaced;
 * so does `opens`.
 * An owned view is let go with it.
 * @experimental
 */
export function replacePanelView(
  config: DashboardViewConfig,
  id: string,
  instanceId: string,
): DashboardViewConfig {
  return mapViewPanel(config, id, panel => {
    if (
      panel.instanceId === instanceId &&
      panel.presentation === undefined &&
      panel.opens === undefined
    )
      return panel;
    // So does a view opened in its stead: it stood for the one replaced.
    const rest = without(
      without(without(panel, 'owned'), 'presentation'),
      'opens',
    );
    // And a time wire made from the old view (D1), whatever the board's
    // filters: the new one's, if it says when its records happen, is made
    // when the board is read.
    const stored: unknown = panel.bindings;
    const bindings = Array.isArray(stored)
      ? (stored as unknown[]).filter(
          entry => !(isPlainObject(entry) && entry.derived === true),
        )
      : stored;
    return { ...rest, instanceId, bindings } as DashboardViewPanel;
  });
}

/** The panels of one tab floated up, holes and all gone. */
export function compactTab(
  config: DashboardViewConfig,
  tab: string | null,
): DashboardViewConfig {
  return withLayouts(config, compactLayout(boxesOn(config, tab)));
}

/** The boxes of the panels on one tab (`null`: a board without tabs). */
export function boxesOn(
  config: DashboardViewConfig,
  tab: string | null,
): PlacedPanel[] {
  return config.panels.flatMap(panel =>
    isPlainObject(panel) &&
    typeof panel.id === 'string' &&
    fitsGrid(panel.layout) &&
    panelTab(config, panel) === tab
      ? [{ id: panel.id, ...panel.layout }]
      : [],
  );
}

export function findPanel(
  config: DashboardViewConfig,
  id: string,
): DashboardPanel | undefined {
  return config.panels.find(panel => isPlainObject(panel) && panel.id === id);
}

export function mapPanel(
  config: DashboardViewConfig,
  id: string,
  change: (panel: DashboardPanel) => DashboardPanel,
): DashboardViewConfig {
  const panel = findPanel(config, id);
  if (!panel) return config;
  const next = change(panel);
  return next === panel
    ? config
    : {
        ...config,
        panels: config.panels.map(entry => (entry === panel ? next : entry)),
      };
}

export function mapViewPanel(
  config: DashboardViewConfig,
  id: string,
  change: (panel: DashboardViewPanel) => DashboardViewPanel,
): DashboardViewConfig {
  return mapPanel(config, id, panel =>
    isViewPanel(panel) ? change(panel) : panel,
  );
}
