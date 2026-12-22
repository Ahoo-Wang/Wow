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

import type { ToolJsonObject } from '../core/contract.js';
import type { NewPanel } from '@ahoo-wang/wow-view-engine';
import type { OwnedView } from '@ahoo-wang/wow-view-engine';
import { analysisScope } from '@ahoo-wang/wow-view-engine/spi';
import { validateDataConfig } from '@ahoo-wang/wow-view-engine/spi';
import type { ViewEngine } from '@ahoo-wang/wow-view-engine';
import {
  entryFilterFields,
  entryFiltersRefusal,
  filterInputRefusal,
} from './filterMembers.js';
import { blankConditionRefusal } from './filterShape.js';
import { ownedLaneRefusal } from './inspectRecord.js';
import { normalizeAdHocConfig } from './normalizeConfig.js';
import { buildAdHocValidationError } from './normalizeDateValue.js';
import { isRecordObject, toolError } from './text.js';
import { withheldPaths } from './withheldConditions.js';
import { shownMaskRefusal } from './withheldToken.js';

/**
 * A panel whose owned view the model wrote, its filters read as `view_query`
 * and `open_ad_hoc` read theirs: the view's own, its elements' and its
 * metrics'. One that cannot be read as one meaning, that says what a view
 * cannot hold, that admission refuses, or that holds a condition with no
 * value is refused. Any other member of the
 * view is left as it was written, for admission to judge.
 */
function readOwnedFilters(
  engine: ViewEngine,
  panel: NewPanel,
): { readonly panel: NewPanel } | { readonly error: ToolJsonObject } {
  if (!('owned' in panel) || !panel.owned) return { panel };
  const { owned } = panel;
  const definition = engine.definitions.get(owned.definitionId);
  const raw: unknown = owned.config;
  if (definition?.kind !== 'data' || !isRecordObject(raw)) return { panel };
  const mask = shownMaskRefusal(withheldPaths(definition), raw);
  if (mask) return { error: mask };
  const unheld =
    filterInputRefusal(raw.filter, definition.fields) ??
    entryFiltersRefusal(
      raw.elements,
      raw.metrics,
      entryFilterFields(definition, raw.elements),
    );
  if (unheld) return { error: toolError('invalid_arguments', unheld) };
  // Without a kind its filters are read as an analysis's, the only view a
  // panel owns; admission then says the kind is missing.
  const read = normalizeAdHocConfig(
    definition,
    engine.limits,
    raw.kind ?? 'analysis',
    raw,
  );
  // What admission takes for no condition is refused, as elsewhere.
  const scope =
    read.kind === 'analysis' &&
    definition.analysis &&
    (read.elements === undefined || Array.isArray(read.elements))
      ? analysisScope(definition, definition.analysis, read)
      : null;
  const blank = [
    blankConditionRefusal(read.filter, definition.fields, engine.kinds),
    ...filtersOf(read, 'metrics').map(filter =>
      blankConditionRefusal(
        filter,
        scope ? [...scope.fields.values()] : definition.fields,
        engine.kinds,
      ),
    ),
    ...filtersOf(read, 'elements').map((filter, at) =>
      blankConditionRefusal(
        filter,
        [...(scope?.elements[at]?.fields.values() ?? [])],
        engine.kinds,
      ),
    ),
  ].find(found => found !== undefined);
  if (blank) return { error: toolError('invalid_arguments', blank) };
  const refused = validateDataConfig(
    { definition, kinds: engine.kinds, limits: engine.limits },
    read,
  ).filter(
    found =>
      found.severity === 'error' &&
      // The view's own filter is judged at its own paths, by these codes.
      (found.code.startsWith('filter.') || found.path.includes('filter')),
  );
  if (refused.length > 0)
    return { error: buildAdHocValidationError(definition, refused) };
  const members = read as unknown as Record<string, unknown>;
  const config: Record<string, unknown> = { ...raw };
  for (const member of ['filter', 'elements', 'metrics'])
    if (raw[member] !== undefined) config[member] = members[member];
  return {
    panel: {
      ...panel,
      owned: { ...owned, config } as unknown as OwnedView,
    },
  };
}

/** A panel a tool adds: its owned view's filters read, and no sensitive lanes. */
export function readOwnedPanel(
  engine: ViewEngine,
  panel: NewPanel,
): { readonly panel: NewPanel } | { readonly error: ToolJsonObject } {
  const read = readOwnedFilters(engine, panel);
  if ('error' in read) return read;
  const lane = ownedLaneRefusal(engine, read.panel);
  return lane ? { error: lane } : read;
}

/** Each entry's filter, of the elements or the metrics `view` has; by place. */
function filtersOf(view: unknown, member: 'elements' | 'metrics'): unknown[] {
  const entries = isRecordObject(view) ? view[member] : undefined;
  return Array.isArray(entries)
    ? entries.map((entry: unknown) =>
        isRecordObject(entry) ? entry.filter : undefined,
      )
    : [];
}
