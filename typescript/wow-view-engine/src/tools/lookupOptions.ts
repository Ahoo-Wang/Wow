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
  DataViewConfig,
  DataViewDefinition,
  FieldDefinition,
  FieldOption,
  TextWords,
} from '../model/index.js';
import type {
  OptionSource,
  ViewEngine,
  ViewRuntime,
} from '../runtime/index.js';
import type { ViewToolRegistry } from './types.js';
import { isSensitiveFieldDefinition } from './redact.js';
import {
  formatBoundedList,
  rankClosestNames,
  resolveText,
  toolError,
  toToolJsonObject,
} from './text.js';

const PAGE_CURSOR_PREFIX = '__fve_page__:';
const MAX_AVAILABLE_DEFINITIONS = 20;

interface EncodedPageCursor {
  readonly c?: string;
  readonly o: number;
}

/** Target descriptor shared by surface-backed and definition-backed field lookups. */
export interface DataFieldLookupTarget {
  readonly source: 'surface' | 'definition';
  readonly definition: DataViewDefinition;
  readonly engine: ViewEngine;
  readonly runtime?: ViewRuntime<DataViewConfig>;
  readonly words?: TextWords;
  readonly hostWords?: TextWords;
}

/** Resolves a remote `OptionSource` from a runtime or engine, returning `null` if unregistered or throwing. */
export function safeResolveOptionSource(
  runtime:
    { optionSource(remote: string): OptionSource | null } | null | undefined,
  engine: ViewEngine | null | undefined,
  remote: string,
): OptionSource | null {
  const fromRuntime = runtime?.optionSource(remote) ?? null;
  if (fromRuntime) return fromRuntime;
  if (!engine) return null;
  try {
    return engine.optionSource(remote) ?? null;
  } catch {
    return null;
  }
}

function decodePageCursor(cursor: string | undefined): {
  readonly baseCursor: string | undefined;
  readonly offset: number;
} {
  if (!cursor || !cursor.startsWith(PAGE_CURSOR_PREFIX)) {
    return { baseCursor: cursor, offset: 0 };
  }
  try {
    const parsed = JSON.parse(
      cursor.slice(PAGE_CURSOR_PREFIX.length),
    ) as Partial<EncodedPageCursor>;
    const offset =
      typeof parsed.o === 'number' &&
      Number.isInteger(parsed.o) &&
      parsed.o >= 0
        ? parsed.o
        : 0;
    const baseCursor =
      typeof parsed.c === 'string' && parsed.c !== '' ? parsed.c : undefined;
    return { baseCursor, offset };
  } catch {
    return { baseCursor: cursor, offset: 0 };
  }
}

function encodePageCursor(
  baseCursor: string | undefined,
  offset: number,
): string {
  const payload: EncodedPageCursor = baseCursor
    ? { c: baseCursor, o: offset }
    : { o: offset };
  return `${PAGE_CURSOR_PREFIX}${JSON.stringify(payload)}`;
}

/** Searches a remote `OptionSource` without skipping items when a page exceeds `limit`. */
export async function searchOptionSourcePage(
  optionSource: OptionSource,
  query: string,
  cursor: string | undefined,
  limit: number,
  signal: AbortSignal,
): Promise<{
  readonly items: readonly FieldOption[];
  readonly nextCursor: string | null;
}> {
  const { baseCursor, offset } = decodePageCursor(cursor);
  const result = await optionSource.search(
    { query, ...(baseCursor ? { cursor: baseCursor } : {}) },
    { signal },
  );
  const pageItems = result.items.slice(offset, offset + limit);
  const nextOffset = offset + pageItems.length;
  const nextCursor =
    nextOffset < result.items.length
      ? encodePageCursor(baseCursor, nextOffset)
      : (result.nextCursor ?? null);
  return { items: pageItems, nextCursor };
}

/** Resolves the active `ViewEngine` from host context or registered surfaces. */
export function findLookupEngine(
  registry: ViewToolRegistry,
  targetId?: string,
): ViewEngine | undefined {
  const host = registry.getHostContext();
  if (host.engine) return host.engine;
  const resolved = registry.resolveSurface(targetId);
  if (resolved.status === 'ok') return resolved.entry.binding.engine;
  return registry.getSnapshot().surfaces[0]?.binding.engine;
}

/** Returns `true` when `fieldName` is masked by definition-level `access.maskedColumns` or `access.joinMasks`. */
export function isMaskedFieldInDefinition(
  definition: DataViewDefinition,
  fieldName: string,
): boolean {
  if (definition.access?.maskedColumns?.includes(fieldName)) return true;
  return (
    definition.access?.joinMasks?.some(mask =>
      mask.columns.includes(fieldName),
    ) === true
  );
}

function lookupSourceMeta(target: DataFieldLookupTarget) {
  return target.source === 'definition'
    ? { source: 'definition' as const, definitionId: target.definition.id }
    : { source: 'surface' as const };
}

async function resolveDataFieldIds(
  target: DataFieldLookupTarget,
  fieldDef: FieldDefinition,
  fieldName: string,
  ids: readonly (string | number)[],
  signal: AbortSignal,
): Promise<ToolJsonObject> {
  if (ids.length === 0) {
    return toolError(
      'invalid_arguments',
      'mode="resolve_ids" requires a non-empty ids array.',
      {
        hint: 'Pass a non-empty ids array of entity IDs to resolve to display labels.',
      },
    );
  }
  const { engine, runtime, words, hostWords } = target;
  const meta = lookupSourceMeta(target);
  const remote = fieldDef.remote;
  if (!remote) {
    const resolved = ids.map(id => {
      const option = fieldDef.options?.find(item => Object.is(item.value, id));
      return {
        id,
        label: option
          ? resolveText(option.label, words, hostWords, engine)
          : String(id),
      };
    });
    return toToolJsonObject({
      ok: true,
      ...meta,
      field: fieldName,
      mode: 'resolve_ids',
      items: resolved,
    });
  }
  const optionSource = safeResolveOptionSource(runtime, engine, remote);
  const labelMap = optionSource?.resolve
    ? new Map(
        (await optionSource.resolve([...ids], { signal })).map(o => [
          o.value,
          resolveText(o.label, words, hostWords, engine),
        ]),
      )
    : undefined;
  const labelReader = runtime?.labels ?? engine.openRuntimes()[0]?.labels;
  return toToolJsonObject({
    ok: true,
    ...meta,
    field: fieldName,
    mode: 'resolve_ids',
    items: ids.map(id => {
      const cached = labelReader?.label(remote, id);
      const cachedLabel =
        cached?.status === 'resolved'
          ? resolveText(cached.option.label, words, hostWords, engine)
          : undefined;
      return {
        id,
        label: labelMap?.get(id) ?? cachedLabel ?? String(id),
      };
    }),
  });
}

function buildStaticOptionsPayload(
  target: DataFieldLookupTarget,
  fieldDef: FieldDefinition,
  fieldName: string,
  query: string,
  limit: number,
): ToolJsonObject {
  const { engine, words, hostWords } = target;
  const needle = query.trim().toLowerCase();
  const items = (fieldDef.options ?? [])
    .filter(
      option =>
        needle === '' ||
        resolveText(option.label, words, hostWords, engine)
          .toLowerCase()
          .includes(needle) ||
        String(option.value).toLowerCase().includes(needle),
    )
    .slice(0, limit)
    .map(option => ({
      value: option.value,
      label: resolveText(option.label, words, hostWords, engine),
    }));
  return toToolJsonObject({
    ok: true,
    ...lookupSourceMeta(target),
    field: fieldName,
    mode: 'static_options',
    items,
    nextCursor: null,
  });
}

/** Looks up remote options, static options, value candidates, or resolved IDs for a data view field. */
export async function lookupFromDataField(
  target: DataFieldLookupTarget,
  fieldName: string,
  mode: string,
  query: string,
  ids: readonly (string | number)[],
  cursor: string | undefined,
  limit: number,
  signal: AbortSignal,
): Promise<ToolJsonObject> {
  const { definition, engine, runtime, words, hostWords } = target;
  const meta = lookupSourceMeta(target);
  const fieldDef: FieldDefinition | undefined = definition.fields.find(
    entry => entry.name === fieldName,
  );
  if (!fieldDef) {
    const availableFields = definition.fields.map(entry => entry.name);
    const ranked = rankClosestNames(fieldName, availableFields);
    return toolError(
      'not_found',
      `Field "${fieldName}" was not found in definition "${definition.id}".`,
      {
        availableFields,
        hint: `Pick field from availableFields (closest: ${formatBoundedList(ranked)}).`,
      },
    );
  }
  if (isSensitiveFieldDefinition(fieldDef)) {
    return toolError(
      'forbidden',
      `Field "${fieldName}" is sensitive and cannot be queried for lookup values.`,
      {
        hint: 'Sensitive fields cannot be enumerated; do not retry this lookup.',
      },
    );
  }
  if (isMaskedFieldInDefinition(definition, fieldName)) {
    return toolError(
      'forbidden',
      `Field "${fieldName}" is masked by access policy and cannot be queried for lookup values.`,
      {
        hint: 'Masked fields cannot be enumerated; do not retry this lookup.',
      },
    );
  }

  if (mode === 'resolve_ids') {
    return resolveDataFieldIds(target, fieldDef, fieldName, ids, signal);
  }

  const effectiveMode =
    mode === 'auto'
      ? fieldDef.remote
        ? 'remote_options'
        : 'value_candidates'
      : mode;

  if (effectiveMode === 'remote_options') {
    if (!fieldDef.remote) {
      if (fieldDef.options) {
        return buildStaticOptionsPayload(
          target,
          fieldDef,
          fieldName,
          query,
          limit,
        );
      }
      return toolError(
        'unsupported',
        `Field "${fieldName}" does not declare a remote optionSource.`,
        {
          hint: 'Retry with mode: "value_candidates" or "auto" to discover frequent values, or filter directly with view_query.',
        },
      );
    }
    const optionSource = safeResolveOptionSource(
      runtime,
      engine,
      fieldDef.remote,
    );
    if (!optionSource) {
      return toolError(
        'unsupported',
        `No OptionSource is wired for remote key "${fieldDef.remote}".`,
        {
          hint: 'Try mode: "value_candidates" to inspect existing values in the dataset, or ask the user for the exact ID.',
        },
      );
    }
    const page = await searchOptionSourcePage(
      optionSource,
      query,
      cursor,
      limit,
      signal,
    );
    return toToolJsonObject({
      ok: true,
      ...meta,
      field: fieldName,
      mode: 'remote_options',
      items: page.items.map(option => ({
        value: option.value,
        label: resolveText(option.label, words, hostWords, engine),
        group: option.group,
        disabled: option.disabled,
      })),
      nextCursor: page.nextCursor,
    });
  }

  const candidateSource = runtime?.valueCandidates(fieldName) ?? null;
  if (candidateSource) {
    const found = await candidateSource.search(query, { signal });
    return toToolJsonObject({
      ok: true,
      ...meta,
      field: fieldName,
      mode: 'value_candidates',
      complete: found.complete,
      values: found.values.slice(0, limit).map(item => ({
        value: item.value,
        count: item.count,
      })),
      ...(!found.complete
        ? {
            warnings: [
              'Value candidates are incomplete (complete: false); pass a narrower query string to search for specific values.',
            ],
          }
        : {}),
    });
  }

  if (fieldDef.options) {
    return buildStaticOptionsPayload(target, fieldDef, fieldName, query, limit);
  }

  const unsupportedHint =
    target.source === 'definition'
      ? fieldDef.remote
        ? `Field "${fieldName}" on definition "${definition.id}" uses a remote optionSource; retry with mode: "remote_options", "auto", or "resolve_ids".`
        : `Field "${fieldName}" on definition "${definition.id}" has no static options or remote optionSource; inspect live values via wow_aggregate or view_explore(action: "open_ad_hoc", targetDefinitionId: "${definition.id}", adHoc: { kind: "record", config: {}, showInWorkbench: false }).`
      : 'This field has no enumerated options; inspect sample values via view_inspect(include: ["data"]) or apply a free-text/range filter via view_query.';

  return toolError(
    'unsupported',
    `Field "${fieldName}" does not support value candidates or static options.`,
    {
      hint: unsupportedHint,
    },
  );
}

/** Resolves a registered `DataViewDefinition` by ID and runs field value lookup against it. */
export async function lookupFromDefinition(params: {
  readonly registry: ViewToolRegistry;
  readonly definitionId: string | undefined;
  readonly targetId: string | undefined;
  readonly field: string;
  readonly mode: string;
  readonly query: string;
  readonly ids: readonly (string | number)[];
  readonly cursor: string | undefined;
  readonly limit: number;
  readonly signal: AbortSignal;
  readonly words?: TextWords;
  readonly hostWords?: TextWords;
}): Promise<{
  readonly payload: ToolJsonObject;
  readonly engine?: ViewEngine;
}> {
  const {
    registry,
    definitionId,
    targetId,
    field,
    mode,
    query,
    ids,
    cursor,
    limit,
    signal,
    words,
    hostWords,
  } = params;
  if (!definitionId) {
    return {
      payload: toolError(
        'invalid_arguments',
        'source="definition" requires definitionId.',
        {
          hint: 'Call catalog_discover(action: "list", scope: "definitions") and pass a data definition id as definitionId.',
        },
      ),
    };
  }
  const engine = findLookupEngine(registry, targetId);
  if (!engine) {
    return {
      payload: toolError(
        'not_found',
        'No ViewEngine is registered in ViewToolRegistry.',
        {
          hint: 'Mount a view surface or register a ViewEngine in host context before looking up by definitionId.',
        },
      ),
    };
  }
  const def = engine.definitions.get(definitionId);
  if (!def || def.kind !== 'data') {
    const dataDefIds = [...engine.definitions.values()]
      .filter(entry => entry.kind === 'data')
      .map(entry => entry.id);
    const rankedDefIds = rankClosestNames(
      definitionId,
      dataDefIds,
      MAX_AVAILABLE_DEFINITIONS,
    );
    const isDashboard = def?.kind === 'dashboard';
    const message = isDashboard
      ? `Definition "${definitionId}" is a dashboard definition, not a data view definition.`
      : `Data view definition "${definitionId}" was not found.`;
    const hint = isDashboard
      ? dataDefIds.length > 0
        ? `Pass a data definitionId from availableDefinitionIds (${formatBoundedList(rankedDefIds)}), or omit definitionId and use source: "dashboard_filter" / panelId on a dashboard surface.`
        : 'Omit definitionId and use source: "dashboard_filter" or panelId on a dashboard surface.'
      : dataDefIds.length > 0
        ? `Choose definitionId from availableDefinitionIds (closest: ${formatBoundedList(rankedDefIds)}), or call catalog_discover(action: "list", scope: "definitions").`
        : 'No data view definitions are registered in ViewEngine.';
    return {
      engine,
      payload: toolError('not_found', message, {
        availableDefinitionIds: rankedDefIds,
        hint,
      }),
    };
  }
  const payload = await lookupFromDataField(
    {
      source: 'definition',
      definition: def,
      engine,
      words,
      hostWords,
    },
    field,
    mode,
    query,
    ids,
    cursor,
    limit,
    signal,
  );
  return { engine, payload };
}
