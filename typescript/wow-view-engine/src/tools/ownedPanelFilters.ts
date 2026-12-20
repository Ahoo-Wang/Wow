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

import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
import type { NewPanel } from '../dashboard/index.js';
import type { OwnedView } from '../model/index.js';
import type { ViewEngine } from '../runtime/index.js';
import {
  entryFiltersShapeRefusal,
  filterShapeRefusal,
} from './filterInputShape.js';
import { blankConditionRefusal } from './filterShape.js';
import { ownedLaneRefusal } from './inspectRecord.js';
import { normalizeAdHocConfig } from './normalizeConfig.js';
import { isRecordObject, toolError } from './text.js';

/**
 * A panel whose owned view the model wrote, its filters read as `view_query`
 * and `open_ad_hoc` read theirs: the view's own, its elements' and its
 * metrics'. One that cannot be read as one meaning, or a condition with no
 * value, which would match every record, is refused. Any other member of the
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
  const shape =
    filterShapeRefusal(raw.filter) ??
    entryFiltersShapeRefusal(raw.elements, raw.metrics);
  if (shape) return { error: toolError('invalid_arguments', shape) };
  const read = normalizeAdHocConfig(
    definition,
    engine.limits,
    undefined,
    raw,
  ) as unknown as Record<string, unknown>;
  const config: Record<string, unknown> = { ...raw };
  for (const member of ['filter', 'elements', 'metrics'])
    if (raw[member] !== undefined) config[member] = read[member];
  const blank = [config.filter, ...metricFilters(config.metrics)]
    .map(filter =>
      blankConditionRefusal(filter, definition.fields, engine.kinds),
    )
    .find(found => found !== undefined);
  if (blank) return { error: toolError('invalid_arguments', blank) };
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

function metricFilters(metrics: unknown): unknown[] {
  return Array.isArray(metrics)
    ? metrics.map((metric: unknown) =>
        isRecordObject(metric) ? metric.filter : undefined,
      )
    : [];
}
