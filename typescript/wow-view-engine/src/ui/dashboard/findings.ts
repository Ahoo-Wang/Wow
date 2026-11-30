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
  DashboardField,
  DashboardPanel,
  Issue,
  ViewConfig,
} from '../../model/index.js';
import type { DashboardController } from '../../react/index.js';
import { panelName, panelNames } from './DashboardPanelCard.js';
import type { MessageFormatters } from '../kit/MessagesProvider.js';
import { outPanelNamer } from './PanelUnavailable.js';

/**
 * The kernel's findings about a board's filters that name one in their
 * `field`: the kernel says the filter by its key, which is what the config
 * holds — and a filter added on the bar is keyed `filter-1`, a word nobody
 * reading the board ever typed (X-03). Not the two about the key itself —
 * one that cannot be a key, or one two filters share — where the key is
 * what is wrong and the name would point past it.
 */
const NAMES_A_FILTER: ReadonlySet<string> = new Set([
  'dashboard.binding.dashboard-field-duplicate',
  'dashboard.binding.dashboard-field-unknown',
  'dashboard.binding.missing',
  'dashboard.field.not-multiple',
  'dashboard.field.options-empty',
  'dashboard.field.required-no-default',
  'dashboard.filter.held',
  'dashboard.filter.unknown',
]);

/**
 * A finding about one of the board's filters, saying it the way the bar
 * does — by its name, 「仓库」 — rather than by its key. A key the board
 * has no filter for (an address naming one since removed) is all there is
 * to say, and stays.
 */
export function filterNamer(
  fields: readonly DashboardField[],
): (found: Issue) => Issue {
  return found => {
    const key = found.params?.field;
    if (!NAMES_A_FILTER.has(found.code) || typeof key !== 'string')
      return found;
    const label = fields.find(field => field.name === key)?.label;
    return label && label !== key
      ? { ...found, params: { ...found.params, field: label } }
      : found;
  };
}

/**
 * How a finding the board says above its panels (`DashboardController.issues`)
 * is said there — the one reading the workbench's status line and an
 * embed's strips share. A filter by its name on the bar
 * (`filterNamer`). A panel by its name: the kernel's sentence says
 * 「这个面板」, plain in a panel's own frame and naming nothing up here;
 * and the fields in it by the names that frame gives them (「状态」不支持
 * 「等于」, `outPanelNamer`), never the keys the config holds. It
 * is the draft the finding was raised against, so the draft's panel is the
 * one named — by the name the grid gives it, or, for a panel only the draft
 * holds, by its own title or kind, counted where the draft has it.
 */
export function boardFindingNamer(
  dashboard: Pick<DashboardController, 'panels' | 'filterFields'>,
  draft: ViewConfig | undefined,
  messages: MessageFormatters,
): (found: Issue) => Issue {
  const drafted: unknown[] =
    draft?.kind === 'dashboard' && Array.isArray(draft.panels)
      ? draft.panels
      : [];
  const shown = panelNames(dashboard.panels, messages);
  const nameFilter = filterNamer(dashboard.filterFields);
  return said => {
    const found = nameFilter(said);
    const at = found.path[0] === 'panels' ? found.path[1] : undefined;
    const panel = typeof at === 'number' ? drafted[at] : undefined;
    if (typeof at !== 'number' || !isPlainPanel(panel)) return found;
    // Its sentence names the fields as the panel's own frame does — 「状态」
    // 不支持「等于」, never the keys its config holds (`outPanelNamer`).
    const fields =
      dashboard.panels.find(entry => entry.id === panel.id)?.fields ?? [];
    return {
      ...found,
      code: 'label.panel.finding',
      params: {
        panel:
          shown.get(panel.id) ??
          panelName({ title: panel.title, panel, runtime: null }, at, messages),
        finding: messages.issue(outPanelNamer(fields, messages)(found)),
      },
    };
  };
}

/**
 * Whether a draft's entry is a panel to name. A draft is data that came
 * from a store, and admission reports an entry that is no panel at its
 * index; there is nothing to call that one but its place, which the
 * finding's own sentence already gives.
 */
function isPlainPanel(value: unknown): value is DashboardPanel {
  return (
    typeof value === 'object' &&
    value !== null &&
    typeof (value as { id?: unknown }).id === 'string' &&
    typeof (value as { kind?: unknown }).kind === 'string'
  );
}
