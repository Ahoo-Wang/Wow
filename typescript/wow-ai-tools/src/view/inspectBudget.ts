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

import type { ToolJsonObject, ToolJsonValue } from '../core/contract.js';
import { jsonByteLength, type BudgetShrinkStep } from '../core/budget.js';
import { RESOLVED_LABELS_SHRINK_STEPS } from './resolveLabels.js';

/** What a panel's summary lists beside the counts that stay when it is cut. */
const PANEL_LISTS: ReadonlySet<string> = new Set([
  'sampleRows',
  'topRows',
  'topSlices',
  'stages',
]);

const shrinkRecordRows = (
  current: ToolJsonObject,
  min: number,
): ToolJsonObject | null => {
  if (!current.rows || typeof current.rows !== 'object') return null;
  const rowsObj = current.rows as ToolJsonObject;
  const items = Array.isArray(rowsObj.items) ? rowsObj.items : [];
  if (items.length <= min) return null;
  const nextItems = items.slice(0, Math.max(min, Math.floor(items.length / 2)));
  return {
    ...current,
    rows: {
      ...rowsObj,
      items: nextItems,
      returnedCount: nextItems.length,
      truncated: true,
    },
  };
};

const shrinkAnalysisRows = (
  current: ToolJsonObject,
  min: number,
): ToolJsonObject | null => {
  if (!current.result || typeof current.result !== 'object') return null;
  const resObj = current.result as ToolJsonObject;
  const rows = Array.isArray(resObj.rows) ? resObj.rows : [];
  if (rows.length <= min) return null;
  const nextRows = rows.slice(0, Math.max(min, Math.floor(rows.length / 2)));
  return {
    ...current,
    result: { ...resObj, rows: nextRows, truncated: true },
  };
};

const SURFACE_SHRINK_STEPS: readonly BudgetShrinkStep<ToolJsonObject>[] = [
  current => shrinkRecordRows(current, 5),
  current => shrinkAnalysisRows(current, 5),
  ...RESOLVED_LABELS_SHRINK_STEPS,
  current => {
    if (!current.fields) return null;
    const next = { ...current };
    delete next.fields;
    return next;
  },
  current => {
    if (!current.fieldOptions) return null;
    const next = { ...current };
    delete next.fieldOptions;
    return next;
  },
];

const shrinkPanelDetail =
  (step: BudgetShrinkStep<ToolJsonObject>): BudgetShrinkStep<ToolJsonObject> =>
  current => {
    if (
      !current.panelDetail ||
      typeof current.panelDetail !== 'object' ||
      Array.isArray(current.panelDetail)
    ) {
      return null;
    }
    const shrunk = step(current.panelDetail as ToolJsonObject);
    return shrunk ? { ...current, panelDetail: shrunk } : null;
  };

const DASHBOARD_PANEL_STEPS: readonly BudgetShrinkStep<ToolJsonObject>[] = [
  current => {
    if (!Array.isArray(current.panels)) return null;
    let changed = false;
    const panels = current.panels as readonly ToolJsonValue[];
    const nextPanels: ToolJsonValue[] = panels.map(panel => {
      const panelObj = panel as ToolJsonObject;
      const summary = panelObj.dataSummary;
      if (!summary || typeof summary !== 'object' || Array.isArray(summary)) {
        return panelObj;
      }
      const summaryObj = summary as ToolJsonObject;
      const trimmed = Object.fromEntries(
        Object.entries(summaryObj).filter(([name]) => !PANEL_LISTS.has(name)),
      );
      if (Object.keys(trimmed).length === Object.keys(summaryObj).length) {
        return panelObj;
      }
      changed = true;
      return { ...panelObj, dataSummary: trimmed };
    });
    return changed ? { ...current, panels: nextPanels } : null;
  },
  current => {
    if (!Array.isArray(current.panels)) return null;
    let changed = false;
    const panels = current.panels as readonly ToolJsonValue[];
    const nextPanels: ToolJsonValue[] = panels.map(panel => {
      const panelObj = panel as ToolJsonObject;
      if (!('dataSummary' in panelObj)) return panelObj;
      changed = true;
      const stripped = { ...panelObj };
      delete stripped.dataSummary;
      return stripped;
    });
    return changed ? { ...current, panels: nextPanels } : null;
  },
];

/**
 * Ordered byte-budget shrink steps for `view_inspect`: shrinks `panelDetail`
 * first (when inspecting a dashboard panel) so the board's own filters, tabs,
 * and panels stay whole, then falls back to top-level surface and panel steps.
 */
export function inspectShrinkSteps(
  maxBytes: number,
): readonly BudgetShrinkStep<ToolJsonObject>[] {
  return [
    ...SURFACE_SHRINK_STEPS.map(shrinkPanelDetail),
    current => {
      if (
        !current.panelDetail ||
        typeof current.panelDetail !== 'object' ||
        Array.isArray(current.panelDetail)
      ) {
        return null;
      }
      let candidate = current;
      for (let i = 0; i < 6 && jsonByteLength(candidate) > maxBytes; i += 1) {
        const detail = candidate.panelDetail as ToolJsonObject;
        const nextDetail =
          shrinkRecordRows(detail, 1) ?? shrinkAnalysisRows(detail, 1);
        if (!nextDetail) break;
        candidate = { ...candidate, panelDetail: nextDetail };
      }
      return candidate === current ? null : candidate;
    },
    ...SURFACE_SHRINK_STEPS,
    ...DASHBOARD_PANEL_STEPS,
  ];
}
