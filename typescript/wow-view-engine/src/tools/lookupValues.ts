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
  ToolJsonObject,
  ToolSchemaObject,
  WowTool,
} from '@ahoo-wang/wow-client/dsl';
import type {
  DataViewConfig,
  FieldDefinition,
  TextWords,
} from '../model/index.js';
import type { ViewEngine, ViewRuntime } from '../runtime/index.js';
import type { SurfaceRegistrationEntry, ViewToolRegistry } from './types.js';
import { applyOutputBudget, DEFAULT_MAX_OUTPUT_BYTES } from './budget.js';
import {
  lookupFromDashboardFilter,
  lookupFromForm,
  safeResolveOptionSource,
  searchOptionSourcePage,
} from './lookupDashboard.js';
import { isSensitiveFieldDefinition } from './redact.js';
import {
  buildTextResolver,
  formatBoundedList,
  rankClosestNames,
  resolveJsonText,
  resolveText,
  toolError,
  toToolJsonObject,
} from './text.js';
import { resolveSurfaceOrError } from './wait.js';

const DEFAULT_LIMIT = 20;
const MAX_LIMIT = 50;

const LOOKUP_VALUES_SCHEMA: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['field'],
  properties: {
    source: {
      type: 'string',
      enum: ['auto', 'surface', 'form', 'dashboard_filter'],
      description: 'Where to resolve candidates from; defaults to auto.',
    },
    targetId: { type: 'string', description: 'Target view surface ID.' },
    panelId: {
      type: 'string',
      description:
        'Optional dashboard data panel ID when targeting a dashboard.',
    },
    formId: { type: 'string', description: 'Target open form ID.' },
    field: {
      type: 'string',
      description: 'Field name, dot path, or dashboard filter name.',
    },
    mode: {
      type: 'string',
      enum: ['auto', 'remote_options', 'value_candidates', 'resolve_ids'],
      description:
        'auto picks remote_options when available else value_candidates; resolve_ids maps IDs to display labels.',
    },
    query: {
      type: 'string',
      maxLength: 120,
      description: 'Search keyword (empty string lists default top values).',
    },
    ids: {
      type: 'array',
      maxItems: MAX_LIMIT,
      items: { type: ['string', 'number'] },
      description:
        'Entity IDs to resolve into display labels when mode=resolve_ids.',
    },
    cursor: { type: 'string' },
    limit: { type: 'integer', minimum: 1, maximum: MAX_LIMIT },
  },
};

export interface LookupValuesDeps {
  readonly registry: ViewToolRegistry;
  readonly textWords?: TextWords;
  readonly maxOutputBytes?: number;
}

async function resolveRuntimeFieldIds(
  runtime: ViewRuntime<DataViewConfig>,
  engine: ViewEngine,
  fieldDef: FieldDefinition,
  fieldName: string,
  ids: readonly (string | number)[],
  signal: AbortSignal,
  words?: TextWords,
  hostWords?: TextWords,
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
      source: 'surface',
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
          o.label,
        ]),
      )
    : undefined;
  return toToolJsonObject({
    ok: true,
    source: 'surface',
    field: fieldName,
    mode: 'resolve_ids',
    items: ids.map(id => {
      const cached = runtime.labels.label(remote, id);
      const cachedLabel =
        cached.status === 'resolved' ? cached.option.label : undefined;
      return {
        id,
        label: labelMap?.get(id) ?? cachedLabel ?? String(id),
      };
    }),
  });
}

async function lookupFromDataRuntime(
  runtime: ViewRuntime<DataViewConfig>,
  engine: ViewEngine,
  fieldName: string,
  mode: string,
  query: string,
  ids: readonly (string | number)[],
  cursor: string | undefined,
  limit: number,
  signal: AbortSignal,
  words?: TextWords,
  hostWords?: TextWords,
): Promise<ToolJsonObject> {
  const fieldDef: FieldDefinition | undefined = runtime.definition.fields.find(
    entry => entry.name === fieldName,
  );
  if (!fieldDef) {
    const availableFields = runtime.definition.fields.map(entry => entry.name);
    const ranked = rankClosestNames(fieldName, availableFields);
    return toolError(
      'not_found',
      `Field "${fieldName}" was not found in definition "${runtime.definition.id}".`,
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

  if (mode === 'resolve_ids') {
    return resolveRuntimeFieldIds(
      runtime,
      engine,
      fieldDef,
      fieldName,
      ids,
      signal,
      words,
      hostWords,
    );
  }

  const effectiveMode =
    mode === 'auto'
      ? fieldDef.remote
        ? 'remote_options'
        : 'value_candidates'
      : mode;

  const buildStaticOptionsResponse = () => {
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
      source: 'surface',
      field: fieldName,
      mode: 'static_options',
      items,
      nextCursor: null,
    });
  };

  if (effectiveMode === 'remote_options') {
    if (!fieldDef.remote) {
      if (fieldDef.options) {
        return buildStaticOptionsResponse();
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
      source: 'surface',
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

  const candidateSource = runtime.valueCandidates(fieldName);
  if (candidateSource) {
    const found = await candidateSource.search(query, { signal });
    return toToolJsonObject({
      ok: true,
      source: 'surface',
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
    return buildStaticOptionsResponse();
  }

  return toolError(
    'unsupported',
    `Field "${fieldName}" does not support value candidates or static options.`,
    {
      hint: 'This field has no enumerated options; inspect sample values via view_inspect(include: ["data"]) or apply a free-text/range filter via view_query.',
    },
  );
}

/** Creates the `field_lookup_values` read-only tool unifying remote options, candidates, and ID resolution. */
export function createFieldLookupValuesTool(deps: LookupValuesDeps): WowTool {
  const maxBytes = deps.maxOutputBytes ?? DEFAULT_MAX_OUTPUT_BYTES;

  return {
    name: 'field_lookup_values',
    title: 'Lookup Field Options & Values',
    description:
      'Search remote entity options (OptionSource / form searchOptions), discover top frequent field values within the active scope (valueCandidates), or resolve entity IDs to human-readable labels.',
    domain: 'catalog',
    safety: 'read',
    parameters: LOOKUP_VALUES_SCHEMA,
    execute: async (args, ctx) => {
      if (ctx.signal.aborted) {
        return toolError('aborted', 'Field value lookup was aborted.', {
          hint: 'The operation was cancelled; only retry if the user asks again.',
        });
      }
      const field = typeof args.field === 'string' ? args.field : '';
      if (!field) {
        return toolError('invalid_arguments', 'field is required.', {
          hint: 'Call view_inspect(include: ["schema"]) or form_inspect to discover field names, then pass field.',
        });
      }
      const source = typeof args.source === 'string' ? args.source : 'auto';
      const targetId =
        typeof args.targetId === 'string' ? args.targetId : undefined;
      const panelId =
        typeof args.panelId === 'string' ? args.panelId : undefined;
      const formId = typeof args.formId === 'string' ? args.formId : undefined;
      const mode = typeof args.mode === 'string' ? args.mode : 'auto';
      const query = typeof args.query === 'string' ? args.query : '';
      const cursor = typeof args.cursor === 'string' ? args.cursor : undefined;
      const limit = Math.min(
        MAX_LIMIT,
        Math.max(
          1,
          typeof args.limit === 'number'
            ? Math.floor(args.limit)
            : DEFAULT_LIMIT,
        ),
      );
      const ids = Array.isArray(args.ids)
        ? args.ids.filter(
            (item): item is string | number =>
              typeof item === 'string' || typeof item === 'number',
          )
        : [];
      const hostWords = deps.registry.getHostContext().textWords;

      const finish = (
        payload: ToolJsonObject,
        surface?: SurfaceRegistrationEntry,
      ) => {
        const resolver = buildTextResolver(
          surface?.binding.textWords ?? deps.textWords,
          hostWords,
          surface?.binding.engine,
        );
        return applyOutputBudget(
          resolveJsonText(payload, resolver) as ToolJsonObject,
          maxBytes,
        );
      };

      if (source === 'form' || (source === 'auto' && formId !== undefined)) {
        const formRes = deps.registry.resolveForm(formId);
        if (formRes.status !== 'ok') {
          const openIds = deps.registry.getSnapshot().forms.map(f => f.formId);
          return toolError(
            'not_found',
            formId
              ? `Open form "${formId}" was not found.`
              : 'No open form is currently registered.',
            {
              ...(openIds.length > 0 ? { availableFormIds: openIds } : {}),
              hint:
                openIds.length > 0
                  ? `Pass one of the open formId values (${formatBoundedList(openIds)}) or omit formId.`
                  : 'No form is open; set source: "surface" or open a form first.',
            },
          );
        }
        return finish(
          await lookupFromForm(
            formRes.entry,
            field,
            mode,
            query,
            ids,
            cursor,
            limit,
            ctx.signal,
          ),
        );
      }

      if (
        source === 'auto' &&
        targetId === undefined &&
        panelId === undefined
      ) {
        const formRes = deps.registry.resolveForm();
        if (formRes.status === 'ok') {
          const hasField = formRes.entry.handle
            .snapshot()
            .fields.some(item => item.path === field);
          if (hasField) {
            return finish(
              await lookupFromForm(
                formRes.entry,
                field,
                mode,
                query,
                ids,
                cursor,
                limit,
                ctx.signal,
              ),
            );
          }
        }
      }

      const expectedKinds =
        source === 'dashboard_filter' ? (['dashboard'] as const) : undefined;
      const surfaceRes = resolveSurfaceOrError(
        deps.registry,
        targetId,
        expectedKinds,
      );
      if (!surfaceRes.ok) {
        return surfaceRes.error;
      }
      const { entry } = surfaceRes;
      const binding = entry.binding;

      let dataRuntime: ViewRuntime<DataViewConfig>;
      if (binding.kind === 'dashboard') {
        if (source === 'dashboard_filter' || !panelId) {
          return finish(
            await lookupFromDashboardFilter(
              binding.runtime,
              binding.engine,
              field,
              query,
              cursor,
              limit,
              ctx.signal,
              binding.textWords ?? deps.textWords,
              hostWords,
              mode,
              ids,
            ),
            entry,
          );
        }
        const panelRuntime = binding.runtime.panelRuntime(panelId);
        if (!panelRuntime) {
          const availablePanels = binding.runtime
            .getSnapshot()
            .draft.panels.filter(p => binding.runtime.panelRuntime(p.id))
            .map(p => p.id);
          return toolError(
            'not_found',
            `Dashboard panel "${panelId}" is not active or has no data runtime.`,
            {
              ...(availablePanels.length > 0 ? { availablePanels } : {}),
              hint:
                availablePanels.length > 0
                  ? `Pass an active data panelId (${formatBoundedList(availablePanels)}) or omit panelId to query dashboard-level filters.`
                  : 'Omit panelId to query dashboard-level filters, or call view_inspect(include: ["panels"]).',
            },
          );
        }
        dataRuntime = panelRuntime;
      } else {
        dataRuntime = binding.runtime;
      }

      return finish(
        await lookupFromDataRuntime(
          dataRuntime,
          binding.engine,
          field,
          mode,
          query,
          ids,
          cursor,
          limit,
          ctx.signal,
          binding.textWords ?? deps.textWords,
          hostWords,
        ),
        entry,
      );
    },
  };
}
