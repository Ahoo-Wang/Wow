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

import { jsonByteLength } from '../core/budget.js';
import type {
  ToolJsonObject,
  ToolJsonValue,
  ToolSchemaObject,
} from '../core/contract.js';
import { maskConditions } from '../core/maskConditions.js';
import type {
  DataViewDefinition,
  FieldDefinition,
  ViewDefinition,
} from '@ahoo-wang/wow-view-engine';
import type { TextWords } from '@ahoo-wang/wow-view-engine/spi';
import {
  definitionOnceDescribed,
  operatorsOf,
} from '@ahoo-wang/wow-view-engine/spi';
import type { ViewEngine } from '@ahoo-wang/wow-view-engine';
import type { ViewToolRegistry } from './types.js';
import { collectDefinitionFields, currentPath } from './definitionFields.js';
import { resolveFieldLookupModes } from './lookupModes.js';
import { unknownDefinition } from './unknownDefinition.js';
import { withheldOrUnnamed } from './withheldConditions.js';
import { safeListedTitle } from './withheldTitles.js';
import {
  formatBoundedList,
  isRecordObject,
  resolveText,
  toolError,
  toToolJsonObject,
} from './text.js';

export const CATALOG_SCOPES = [
  'all',
  'definitions',
  'datasets',
  'dashboards',
  'views',
  'contexts',
  'aggregates',
  'commands',
  'routes',
] as const;
export const CATALOG_SCOPE_SET = new Set<string>(CATALOG_SCOPES);
export const MODEL_KINDS = ['snapshot', 'events', 'dataset'] as const;
export const MODEL_KIND_SET = new Set<string>(MODEL_KINDS);
export const MAX_CATALOG_LIMIT = 100;

export const CATALOG_DISCOVER_SCHEMA: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['action'],
  properties: {
    action: {
      type: 'string',
      enum: [
        'list',
        'view_schema',
        'model_descriptor',
        'command_schema',
        'routes',
      ],
      description:
        'list: discover definitions, datasets, dashboards, views, aggregates, and commands; view_schema: expand one view definition; model_descriptor: fetch one QueryModelDescriptor; command_schema: expand one command schema; routes: list custom service routes.',
    },
    scope: {
      type: 'string',
      enum: [
        'all',
        'definitions',
        'datasets',
        'dashboards',
        'views',
        'contexts',
        'aggregates',
        'commands',
        'routes',
      ],
      description: 'Listing scope when action=list; defaults to all.',
    },
    keyword: {
      type: 'string',
      maxLength: 100,
      description:
        'Optional case-insensitive filter across id, title, tags, and description (for action="list") or across descriptor field path, title, description, and type (for action="model_descriptor").',
    },
    tag: {
      type: 'string',
      maxLength: 64,
      description: 'Optional dataset topic tag filter.',
    },
    service: {
      type: 'string',
      description: 'Optional service key for multi-service setups.',
    },
    context: {
      type: 'string',
      description: 'Optional bounded context filter.',
    },
    definitionId: {
      type: 'string',
      description:
        'Target view or dataset definition ID for view_schema or list(scope=views).',
    },
    model: {
      type: 'object',
      additionalProperties: false,
      required: ['kind', 'context', 'name'],
      properties: {
        kind: { type: 'string', enum: ['snapshot', 'events', 'dataset'] },
        context: { type: 'string' },
        name: { type: 'string' },
      },
      description: 'Target query model for action=model_descriptor.',
    },
    command: {
      type: 'string',
      description: 'Fully qualified command name for action=command_schema.',
    },
    limit: {
      type: 'integer',
      minimum: 1,
      maximum: MAX_CATALOG_LIMIT,
      description: 'Maximum items returned per section; defaults to 30.',
    },
  },
};

/** Halves the longest list inside `protocol` until `current` fits `maxBytes`. */
export function shrinkProtocolLists(
  current: ToolJsonObject,
  maxBytes: number,
): ToolJsonObject | null {
  if (!isRecordObject(current.protocol)) return null;
  let protocol: ToolJsonObject = { ...current.protocol };
  let next: ToolJsonObject = current;
  let changed = false;
  while (jsonByteLength(next) > maxBytes) {
    let longestKey: string | null = null;
    let longestLen = 0;
    for (const [key, value] of Object.entries(protocol)) {
      if (key === 'warnings' || key === 'degraded') continue;
      if (Array.isArray(value) && value.length > longestLen) {
        longestKey = key;
        longestLen = value.length;
      }
    }
    if (longestKey === null) break;
    const list = protocol[longestKey] as readonly ToolJsonValue[];
    protocol = {
      ...protocol,
      [longestKey]: list.slice(0, Math.floor(list.length / 2)),
      outputTruncated: true,
    };
    next = { ...next, protocol };
    changed = true;
  }
  if (!changed) return null;
  const budgetNote =
    'Catalog output was truncated to fit the response byte budget. Narrow the query with scope, context, keyword, tag, or a smaller limit.';
  const priorWarnings = Array.isArray(protocol.warnings)
    ? protocol.warnings.filter(
        w => typeof w !== 'string' || !w.startsWith('Catalog listing was cut'),
      )
    : [];
  const nextWarnings = priorWarnings.includes(budgetNote)
    ? priorWarnings
    : [...priorWarnings, budgetNote];
  return { ...next, protocol: { ...protocol, warnings: nextWarnings } };
}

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
  definition: DataViewDefinition,
  engine: ViewEngine,
  words?: TextWords,
  hostWords?: TextWords,
): ToolJsonObject {
  const kind = engine.kinds.get(field.kind);
  const lookupModes = resolveFieldLookupModes(field, definition, { engine });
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
    ...(lookupModes.length > 0 ? { lookupModes } : {}),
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
  const listedPaths = collectDefinitionFields(def.fields);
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
          hidesGroups: def.analysis.hidesGroups ?? false,
          windows: def.analysis.windows ?? [],
          dateDiffUnits: def.analysis.dateDiffUnits ?? [],
          limits: def.analysis.limits ?? {},
          fields: def.analysis.fields,
          elements: def.analysis.elements ?? [],
        }
      : null,
    // A definition lists only some of its dataset's fields (not those the
    // host hides): a condition on another one cannot be judged here, so it
    // is masked. An element's fields are listed by their path.
    metrics: maskConditions(def.metrics ?? [], withheldOrUnnamed(def), {
      listed: path => listedPaths.has(currentPath(def, path)),
    }),
    access: def.access ?? null,
    fields: def.fields.map(field =>
      describeField(field, def, engine, words, hostWords),
    ),
    systemViews: (def.views ?? []).map(view => ({
      id: `system:${def.id}:${view.id}`,
      title: safeListedTitle(
        resolveText(view.title, words, hostWords, engine),
        view.config,
        def,
        resolveText(def.title, words, hostWords, engine),
      ),
      kind: view.config.kind,
    })),
    limits: {
      maxExportRows: engine.limits.maxExportRows,
      maxListedViews: engine.limits.maxListedViews,
    },
  });
}

/**
 * Builds a self-correcting error when `catalog_discover(action="view_schema")`
 * receives an unknown `definitionId` (including saved view `instanceId`s or surface IDs).
 */
async function buildMissingViewDefinitionError(
  requestedId: string,
  engine: ViewEngine,
  registry: ViewToolRegistry,
): Promise<ToolJsonObject> {
  const availableDefinitionIds = [...engine.definitions.keys()];
  let matchedDefId: string | undefined = availableDefinitionIds.find(id =>
    requestedId.startsWith(`system:${id}:`),
  );
  if (!matchedDefId) {
    for (const surface of registry.getSnapshot().surfaces) {
      if (
        surface.targetId === requestedId ||
        surface.binding.runtime.getSnapshot().saved?.id === requestedId
      ) {
        matchedDefId = surface.binding.runtime.definition.id;
        break;
      }
    }
  }
  if (!matchedDefId) {
    for (const def of engine.definitions.values()) {
      if (def.views?.some(view => view.id === requestedId)) {
        matchedDefId = def.id;
        break;
      }
    }
  }
  const hint = matchedDefId
    ? `"${requestedId}" is a saved view or surface ID, not a definitionId. Call catalog_discover(action: "view_schema", definitionId: "${matchedDefId}") instead.`
    : availableDefinitionIds.length > 0
      ? `view_schema expects a definitionId (not a view instanceId or targetId). Choose definitionId from availableDefinitionIds: ${formatBoundedList(availableDefinitionIds)}.`
      : 'No view definitions are registered in ViewEngine.';
  const message = `View definition "${requestedId}" was not found.`;
  const extra = {
    availableDefinitions: availableDefinitionIds,
    availableDefinitionIds,
    ...(matchedDefId ? { suggestedDefinitionId: matchedDefId } : {}),
    hint,
  };
  return matchedDefId
    ? toolError('not_found', message, extra)
    : unknownDefinition(registry.getHostContext(), requestedId, message, extra);
}

/** Handles `catalog_discover(action="view_schema")` with self-correcting missing-definition hints. */
export async function describeViewSchemaPayload(
  definitionId: string | undefined,
  engine: ViewEngine | undefined,
  registry: ViewToolRegistry,
  textWords?: TextWords,
  hostWords?: TextWords,
): Promise<
  | { readonly ok: true; readonly payload: ToolJsonObject }
  | { readonly ok: false; readonly error: ToolJsonObject }
> {
  if (!definitionId) {
    return {
      ok: false,
      error: toolError(
        'invalid_arguments',
        'action="view_schema" requires definitionId.',
        {
          hint: 'Call catalog_discover(action: "list", scope: "definitions") and pass one definition id as definitionId.',
        },
      ),
    };
  }
  if (!engine) {
    return {
      ok: false,
      error: toolError(
        'not_found',
        'No ViewEngine is registered in ViewToolRegistry.',
        {
          hint: 'No ViewEngine is active; use action="model_descriptor" or "command_schema" for protocol models.',
        },
      ),
    };
  }
  const def = await definitionOnceDescribed(engine, definitionId);
  if (!def) {
    return {
      ok: false,
      error: await buildMissingViewDefinitionError(
        definitionId,
        engine,
        registry,
      ),
    };
  }
  const payload =
    def.kind === 'data'
      ? describeDataDefinition(def, engine, textWords, hostWords)
      : toToolJsonObject({
          ok: true,
          id: def.id,
          kind: 'dashboard',
          title: resolveText(def.title, textWords, hostWords, engine),
          permissions: engine.permissions(def.id),
          systemViews: (def.views ?? []).map(view => ({
            id: `system:${def.id}:${view.id}`,
            title: resolveText(view.title, textWords, hostWords, engine),
            kind: view.config.kind,
          })),
        });
  return { ok: true, payload };
}
