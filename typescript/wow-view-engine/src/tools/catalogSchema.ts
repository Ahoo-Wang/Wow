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
import type {
  DataViewDefinition,
  FieldDefinition,
  TextWords,
  ViewDefinition,
} from '../model/index.js';
import { operatorsOf } from '../filter/index.js';
import type { ViewEngine } from '../runtime/index.js';
import { resolveText, toToolJsonObject } from './text.js';

/** Summarizes a view or dashboard definition for `catalog_discover(action="list")`. */
export function summarizeDefinition(
  def: ViewDefinition,
  words?: TextWords,
  hostWords?: TextWords,
  engine?: ViewEngine,
): ToolJsonObject {
  const title = resolveText(def.title, words, hostWords, engine);
  if (def.kind === 'dashboard') {
    return toToolJsonObject({
      id: def.id,
      kind: 'dashboard',
      title,
      systemViewCount: def.views?.length ?? 0,
    });
  }
  return toToolJsonObject({
    id: def.id,
    kind: 'data',
    title,
    recordNoun: def.recordNoun
      ? resolveText(def.recordNoun, words, hostWords, engine)
      : null,
    supportsRecord: def.record !== undefined,
    supportsAnalysis: def.analysis !== undefined,
    fieldCount: def.fields.length,
    metricCount: def.metrics?.length ?? 0,
    hasAccessPolicy: def.access !== undefined,
    systemViewCount: def.views?.length ?? 0,
  });
}

function describeField(
  field: FieldDefinition,
  engine: ViewEngine,
  words?: TextWords,
  hostWords?: TextWords,
): ToolJsonObject {
  const kind = engine.kinds.get(field.kind);
  return toToolJsonObject({
    name: field.name,
    label: resolveText(field.label, words, hostWords, engine),
    description: field.description
      ? resolveText(field.description, words, hostWords, engine)
      : undefined,
    kind: field.kind,
    operators: kind ? operatorsOf(field, kind) : [],
    sortable: field.sortable === true,
    searchable: field.kind === 'reference' && Boolean(field.remote),
    remote: field.remote,
    options: field.options?.map(option => ({
      value: option.value,
      label: resolveText(option.label, words, hostWords, engine),
    })),
    reference: field.reference,
    duration: field.duration,
    sensitivity: field.sensitivity,
    exactNumbers: field.exactNumbers,
    summary: field.summary,
  });
}

/** Describes full schema, metrics, access, and limits of a `DataViewDefinition`. */
export function describeDataDefinition(
  def: DataViewDefinition,
  engine: ViewEngine,
  words?: TextWords,
  hostWords?: TextWords,
): ToolJsonObject {
  const permissions = engine.permissions(def.id);
  return toToolJsonObject({
    ok: true,
    id: def.id,
    kind: 'data',
    title: resolveText(def.title, words, hostWords, engine),
    recordNoun: def.recordNoun
      ? resolveText(def.recordNoun, words, hostWords, engine)
      : null,
    timeField: def.timeField ?? null,
    permissions,
    record: def.record
      ? {
          rowKey: def.record.rowKey,
          rowName: def.record.rowName ?? null,
          paging: def.record.paging,
          layouts: def.record.layouts,
          requiresFilter: def.record.requiresFilter ?? false,
          maxWindow: def.record.maxWindow ?? null,
        }
      : null,
    analysis: def.analysis
      ? {
          count: def.analysis.count,
          expressions: def.analysis.expressions ?? false,
          having: def.analysis.having ?? false,
          metricSort: def.analysis.metricSort ?? true,
          dense: def.analysis.dense ?? true,
          rootGroups: def.analysis.rootGroups ?? false,
          windows: def.analysis.windows ?? [],
          dateDiffUnits: def.analysis.dateDiffUnits ?? [],
          limits: def.analysis.limits ?? {},
          fields: def.analysis.fields,
          elements: def.analysis.elements ?? [],
        }
      : null,
    metrics: def.metrics ?? [],
    access: def.access ?? null,
    fields: def.fields.map(field =>
      describeField(field, engine, words, hostWords),
    ),
    systemViews: (def.views ?? []).map(view => ({
      id: `system:${def.id}:${view.id}`,
      title: resolveText(view.title, words, hostWords, engine),
      kind: view.config.kind,
    })),
    limits: {
      maxExportRows: engine.limits.maxExportRows,
      maxListedViews: engine.limits.maxListedViews,
    },
  });
}
