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
import type {
  DataViewDefinition,
  FieldOption,
} from '@ahoo-wang/wow-view-engine';
import type { TextWords } from '@ahoo-wang/wow-view-engine/spi';
import type { DashboardRuntime, ViewEngine } from '@ahoo-wang/wow-view-engine';
import type { FormRegistrationEntry } from './types.js';
import { currentPath } from './definitionFields.js';
import { buildValueCandidatesResponse } from './lookupCandidates.js';
import {
  dataDefinitionsOf,
  filterHidesGroups,
  resolveDashboardFilterLookupModes,
  safeResolveOptionSource,
  withheldFilterReason,
} from './lookupModes.js';
import {
  buildStaticOptionsResponse,
  searchOptionSourcePage,
} from './lookupOptions.js';
import { isFormPathDeclaredSensitive, isSensitiveFormField } from './redact.js';
import {
  formatBoundedList,
  rankClosestNames,
  resolveText,
  toolError,
  toToolJsonObject,
} from './text.js';

const MAX_FORM_RESOLVE_LIMIT = 50;

async function searchFormOptions(
  handle: FormRegistrationEntry['handle'],
  field: string,
  query: string,
  opts: {
    readonly cursor?: string;
    readonly limit: number;
    readonly signal: AbortSignal;
  },
): Promise<
  | {
      readonly ok: true;
      readonly page: Awaited<
        ReturnType<
          NonNullable<FormRegistrationEntry['handle']['searchOptions']>
        >
      >;
    }
  | { readonly ok: false; readonly error: ToolJsonObject }
> {
  try {
    return { ok: true, page: await handle.searchOptions!(field, query, opts) };
  } catch (error) {
    if (opts.signal.aborted) throw error;
    return {
      ok: false,
      error: toolError(
        'failed',
        error instanceof Error ? error.message : String(error),
        {
          hint: 'Inspect the form via form_inspect or wait for options to finish loading before retrying.',
        },
      ),
    };
  }
}

async function resolveDashboardFilterIds(params: {
  readonly runtime: DashboardRuntime;
  readonly engine: ViewEngine;
  readonly filterName: string;
  readonly remote?: string;
  readonly staticOpts?: readonly FieldOption[] | null;
  readonly ids: readonly (string | number)[];
  readonly signal: AbortSignal;
  readonly words?: TextWords;
  readonly hostWords?: TextWords;
}): Promise<ToolJsonObject> {
  const {
    runtime,
    engine,
    filterName,
    remote,
    staticOpts,
    ids,
    signal,
    words,
    hostWords,
  } = params;
  if (ids.length === 0) {
    return toolError(
      'invalid_arguments',
      'mode="resolve_ids" requires a non-empty ids array.',
      {
        hint: 'Pass a non-empty ids array of entity IDs to resolve into display labels.',
      },
    );
  }
  const staticLabelOf = (id: string | number): string | undefined => {
    const option = staticOpts?.find(item => Object.is(item.value, id));
    return option
      ? resolveText(option.label, words, hostWords, engine)
      : undefined;
  };
  if (!remote) {
    return toToolJsonObject({
      ok: true,
      source: 'dashboard_filter',
      field: filterName,
      mode: 'resolve_ids',
      items: ids.map(id => ({ id, label: staticLabelOf(id) ?? String(id) })),
    });
  }
  const optionSource = safeResolveOptionSource(runtime, engine, remote);
  let labelMap: Map<string | number, string> | undefined;
  if (optionSource?.resolve) {
    const resolvedOptions = await optionSource.resolve([...ids], { signal });
    labelMap = new Map(
      resolvedOptions.map(option => [
        option.value,
        resolveText(option.label, words, hostWords, engine),
      ]),
    );
  }
  return toToolJsonObject({
    ok: true,
    source: 'dashboard_filter',
    field: filterName,
    mode: 'resolve_ids',
    items: ids.map(id => {
      const cached = runtime.labels.label(remote, id);
      const cachedLabel =
        cached.status === 'resolved'
          ? resolveText(cached.option.label, words, hostWords, engine)
          : undefined;
      return {
        id,
        label:
          labelMap?.get(id) ?? cachedLabel ?? staticLabelOf(id) ?? String(id),
      };
    }),
  });
}

function findDashboardFilterSuggestions(
  runtime: DashboardRuntime,
  engine: ViewEngine,
  filterName: string,
): {
  readonly matchingPanels: readonly {
    readonly panelId: string;
    readonly definitionId: string;
  }[];
  readonly matchingDefinitionIds: readonly string[];
} {
  const isNamedIn = (def: DataViewDefinition) =>
    def.fields.some(entry => entry.name === currentPath(def, filterName));
  const matchingPanels: {
    readonly panelId: string;
    readonly definitionId: string;
  }[] = [];
  for (const panel of runtime.getSnapshot().draft.panels) {
    const panelRt = runtime.panelRuntime(panel.id);
    if (panelRt && isNamedIn(panelRt.definition)) {
      matchingPanels.push({
        panelId: panel.id,
        definitionId: panelRt.definition.id,
      });
    }
  }
  const matchingDefinitionIds = dataDefinitionsOf(engine)
    .filter(isNamedIn)
    .map(def => def.id);
  return { matchingPanels, matchingDefinitionIds };
}

function buildMissingDashboardFilterError(
  runtime: DashboardRuntime,
  engine: ViewEngine,
  filterName: string,
): ToolJsonObject {
  const availableFilters = runtime.fields.map(entry => entry.name);
  const { matchingPanels, matchingDefinitionIds } =
    findDashboardFilterSuggestions(runtime, engine, filterName);
  const prefix =
    availableFilters.length > 0
      ? `Pick field from dashboard filters (${formatBoundedList(availableFilters)})`
      : 'This dashboard declares no global filters';
  let suffix: string;
  if (matchingPanels.length > 0) {
    const first = matchingPanels[0];
    const others = matchingPanels.slice(1).map(p => p.panelId);
    suffix = `retry with panelId: "${first.panelId}" (definitionId: "${first.definitionId}") which defines "${filterName}"${others.length > 0 ? ` (other matching panels: ${formatBoundedList(others)})` : ''}.`;
  } else if (matchingDefinitionIds.length > 0) {
    const [firstDef, ...otherDefs] = matchingDefinitionIds;
    suffix = `retry with definitionId: "${firstDef}"${otherDefs.length > 0 ? ` (also defined in: ${formatBoundedList(otherDefs)})` : ''} or pass panelId to look up a panel field.`;
  } else {
    suffix =
      'pass panelId or definitionId (from catalog_discover) to look up a panel, dataset, or record field.';
  }
  const separator = availableFilters.length > 0 ? ', or ' : '; ';
  return toolError(
    'not_found',
    `Dashboard filter "${filterName}" was not found.`,
    {
      availableFilters,
      ...(matchingPanels.length > 0
        ? { matchingPanels: matchingPanels.slice(0, 10) }
        : {}),
      ...(matchingDefinitionIds.length > 0
        ? { matchingDefinitionIds: matchingDefinitionIds.slice(0, 10) }
        : {}),
      hint: `${prefix}${separator}${suffix}`,
    },
  );
}

/** Looks up selectable options or value candidates for a dashboard-level global filter. */
export async function lookupFromDashboardFilter(
  runtime: DashboardRuntime,
  engine: ViewEngine,
  filterName: string,
  query: string,
  cursor: string | undefined,
  limit: number,
  signal: AbortSignal,
  words?: TextWords,
  hostWords?: TextWords,
  mode = 'auto',
  ids: readonly (string | number)[] = [],
): Promise<ToolJsonObject> {
  const fieldDef = runtime.fields.find(entry => entry.name === filterName);
  if (!fieldDef) {
    return buildMissingDashboardFilterError(runtime, engine, filterName);
  }
  const withheld = withheldFilterReason(fieldDef, runtime, engine);
  if (withheld !== null) {
    return toolError(
      'forbidden',
      `Dashboard filter "${filterName}" ${withheld} and cannot be queried for lookup values.`,
      {
        hint: 'Sensitive fields cannot be enumerated; do not retry this lookup.',
      },
    );
  }
  const wired = runtime.wiredOptions(filterName);
  const staticOpts = fieldDef.options ?? wired;

  if (mode === 'resolve_ids') {
    return resolveDashboardFilterIds({
      runtime,
      engine,
      filterName,
      remote: fieldDef.remote,
      staticOpts,
      ids,
      signal,
      words,
      hostWords,
    });
  }

  const buildStaticResponse = () =>
    buildStaticOptionsResponse({
      meta: { source: 'dashboard_filter' },
      field: filterName,
      options: staticOpts ?? [],
      query,
      limit,
      labelOf: option => resolveText(option.label, words, hostWords, engine),
    });

  const readCandidates = () => {
    const candidates = runtime.valueCandidates(filterName);
    if (!candidates) return null;
    return buildValueCandidatesResponse({
      meta: { source: 'dashboard_filter' },
      field: filterName,
      search: () => candidates.search(query, { signal }),
      scope: { boardOf: engine, board: runtime },
      limit,
      signal,
      hidesGroups: filterHidesGroups(filterName, runtime, engine),
    });
  };

  if (mode === 'value_candidates') {
    const candidatesResponse = readCandidates();
    if (candidatesResponse) return candidatesResponse;
    if (staticOpts && staticOpts.length > 0) {
      return buildStaticResponse();
    }
    const supportedModes = resolveDashboardFilterLookupModes(
      fieldDef,
      runtime,
      engine,
    );
    const hint = supportedModes.includes('remote_options')
      ? `Dashboard filter "${filterName}" uses a remote optionSource; retry with mode: "remote_options", "auto", or "resolve_ids".`
      : `Dashboard filter "${filterName}" is a plain/non-lookup filter and does not support static options, remote optionSource, or value candidates; set it directly via dashboard_control(action: "set_filter") instead of calling field_lookup_values.`;
    return toolError(
      'unsupported',
      `Dashboard filter "${filterName}" has no option source or value candidates.`,
      { hint },
    );
  }

  if (mode === 'auto' && staticOpts && staticOpts.length > 0) {
    return buildStaticResponse();
  }
  if (fieldDef.remote) {
    const optionSource = safeResolveOptionSource(
      runtime,
      engine,
      fieldDef.remote,
    );
    if (optionSource) {
      const page = await searchOptionSourcePage(
        optionSource,
        query,
        cursor,
        limit,
        signal,
      );
      return toToolJsonObject({
        ok: true,
        source: 'dashboard_filter',
        field: filterName,
        mode: 'remote_options',
        items: page.items.map(option => ({
          value: option.value,
          label: resolveText(option.label, words, hostWords, engine),
        })),
        nextCursor: page.nextCursor,
      });
    }
  }
  if (mode === 'remote_options') {
    if (staticOpts && staticOpts.length > 0) {
      return buildStaticResponse();
    }
    const supportedModes = resolveDashboardFilterLookupModes(
      fieldDef,
      runtime,
      engine,
    );
    const hint = supportedModes.includes('value_candidates')
      ? 'Retry with mode: "value_candidates" or "auto", or set the filter value directly via dashboard_control(action: "set_filter").'
      : `Dashboard filter "${filterName}" is a plain/non-lookup filter and does not support static options, remote optionSource, or value candidates; set it directly via dashboard_control(action: "set_filter") instead of calling field_lookup_values.`;
    return toolError(
      'unsupported',
      `Dashboard filter "${filterName}" has no option source or value candidates.`,
      { hint },
    );
  }
  const candidatesResponse = readCandidates();
  if (candidatesResponse) return candidatesResponse;
  return toolError(
    'unsupported',
    `Dashboard filter "${filterName}" has no option source or value candidates.`,
    {
      hint: `Dashboard filter "${filterName}" is a plain/non-lookup filter and does not support static options, remote optionSource, or value candidates; set it directly via dashboard_control(action: "set_filter") instead of calling field_lookup_values.`,
    },
  );
}

/** Looks up selectable options or resolves IDs for an open registered form field. */
export async function lookupFromForm(
  entry: FormRegistrationEntry,
  field: string,
  mode: string,
  query: string,
  ids: readonly (string | number)[],
  cursor: string | undefined,
  limit: number,
  signal: AbortSignal,
): Promise<ToolJsonObject> {
  const snap = entry.handle.snapshot();
  const descriptor = snap.fields.find(item => item.path === field);
  if (!descriptor) {
    const availableFields = snap.fields.map(item => item.path);
    const ranked = rankClosestNames(field, availableFields);
    return toolError(
      'not_found',
      `Field "${field}" was not found on form "${entry.formId}".`,
      {
        availableFields,
        hint: `Pick field from form fields (closest: ${formatBoundedList(ranked)}) or call form_inspect.`,
      },
    );
  }
  if (
    isSensitiveFormField(descriptor) ||
    isFormPathDeclaredSensitive(descriptor.path, snap.sensitivePaths)
  ) {
    return toolError(
      'forbidden',
      `Form field "${field}" is sensitive and cannot be queried for lookup values.`,
      {
        hint: 'Sensitive form fields cannot be enumerated; do not retry this lookup.',
      },
    );
  }
  if (mode === 'resolve_ids') {
    if (ids.length === 0) {
      return toolError(
        'invalid_arguments',
        'mode="resolve_ids" requires a non-empty ids array.',
        {
          hint: 'Pass a non-empty ids array of entity IDs to resolve into display labels.',
        },
      );
    }
    const items: { id: string | number; label: string }[] = [];
    for (const id of ids) {
      const staticMatch = descriptor.options?.find(option =>
        Object.is(option.value, id),
      );
      if (staticMatch) {
        items.push({ id, label: staticMatch.label });
        continue;
      }
      if (
        Object.is(snap.values[field], id) &&
        snap.displayValues?.[field] !== undefined &&
        snap.displayValues[field] !== ''
      ) {
        items.push({ id, label: snap.displayValues[field] });
        continue;
      }
      if (entry.handle.searchOptions && descriptor.searchable) {
        const res = await searchFormOptions(entry.handle, field, String(id), {
          limit: MAX_FORM_RESOLVE_LIMIT,
          signal,
        });
        if (!res.ok) return res.error;
        const remoteMatch = res.page.items.find(item =>
          Object.is(item.value, id),
        );
        items.push({ id, label: remoteMatch?.label ?? String(id) });
        continue;
      }
      items.push({ id, label: String(id) });
    }
    return toToolJsonObject({
      ok: true,
      source: 'form',
      formId: entry.formId,
      field,
      mode: 'resolve_ids',
      items,
    });
  }
  if (entry.handle.searchOptions && descriptor.searchable) {
    const res = await searchFormOptions(entry.handle, field, query, {
      ...(cursor ? { cursor } : {}),
      limit,
      signal,
    });
    if (!res.ok) return res.error;
    const page = res.page;
    const cut = page.items.length > limit;
    const complete = !cut && page.nextCursor == null;
    return toToolJsonObject({
      ok: true,
      source: 'form',
      formId: entry.formId,
      field,
      mode: 'remote_options',
      items: page.items.slice(0, limit),
      complete,
      ...(cut ? {} : { nextCursor: page.nextCursor }),
      ...(cut
        ? {
            warnings: [
              `Form options page was cut at limit ${limit} (${limit} of ${page.items.length}; complete: false), so nextCursor was omitted to avoid skipping options. Pass a narrower query string or a higher limit.`,
            ],
          }
        : {}),
    });
  }
  if (descriptor.options) {
    return buildStaticOptionsResponse({
      meta: { source: 'form', formId: entry.formId },
      field,
      options: descriptor.options,
      query,
      limit,
      formatItem: option => option,
    });
  }
  return toolError(
    'unsupported',
    `Form field "${field}" does not expose static options or remote search.`,
    {
      hint: `Form field "${field}" is a plain/non-lookup field without static options or remote search; check form_inspect for its type/constraints and prefill its value directly via form_prefill instead of calling field_lookup_values.`,
    },
  );
}
