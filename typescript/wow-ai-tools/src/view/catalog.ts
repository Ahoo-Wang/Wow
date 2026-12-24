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
  ToolJsonValue,
  ToolSchemaObject,
  WowCatalogModelKind,
  WowCatalogProvider,
  WowCatalogScope,
  WowTool,
} from '../core/contract.js';
import {
  isSystemInstanceId,
  isViewCommandError,
} from '@ahoo-wang/wow-view-engine';
import type { TextWords } from '@ahoo-wang/wow-view-engine/spi';
import type { ViewEngine, ViewListing } from '@ahoo-wang/wow-view-engine';
import type { ViewToolRegistry } from './types.js';
import { missingServices } from './hostDatasets.js';
import { viewListingFields, viewListingWarnings } from './viewListing.js';
import { safeListedTitle } from './withheldTitles.js';
import { applyOutputBudget, DEFAULT_MAX_OUTPUT_BYTES } from '../core/budget.js';
import { missingListingNote } from '../core/textUtils.js';
import {
  describeViewSchemaPayload,
  shrinkProtocolLists,
  summarizeDefinition,
} from './catalogSchema.js';
import {
  ABORTED_HINT,
  buildTextResolver,
  isRecordObject,
  resolveJsonText,
  resolveText,
  toolError,
  toToolJsonObject,
} from './text.js';

const DEFAULT_LIMIT = 30;
const MAX_LIMIT = 100;
/** How many definitions are asked for their views when none is named. */
const MAX_LISTED_DEFINITIONS = 5;
const CATALOG_SCOPES = [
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
const CATALOG_SCOPE_SET = new Set<string>(CATALOG_SCOPES);
const MODEL_KINDS = ['snapshot', 'events', 'dataset'] as const;
const MODEL_KIND_SET = new Set<string>(MODEL_KINDS);

const CATALOG_DISCOVER_SCHEMA: ToolSchemaObject = {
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
      maximum: MAX_LIMIT,
      description: 'Maximum items returned per section; defaults to 30.',
    },
  },
};

export interface CatalogToolDeps {
  readonly registry: ViewToolRegistry;
  readonly catalogProvider?: WowCatalogProvider;
  readonly textWords?: TextWords;
  readonly maxOutputBytes?: number;
}

function findEngine(registry: ViewToolRegistry): ViewEngine | undefined {
  const host = registry.getHostContext();
  if (host.engine) return host.engine;
  const resolved = registry.resolveSurface();
  if (resolved.status === 'ok') return resolved.entry.binding.engine;
  return registry.getSnapshot().surfaces[0]?.binding.engine;
}

function matchesKeyword(
  keyword: string | undefined,
  fields: readonly (string | undefined)[],
): boolean {
  if (!keyword) return true;
  const needle = keyword.trim().toLowerCase();
  if (needle === '') return true;
  return fields.some(
    entry => entry !== undefined && entry.toLowerCase().includes(needle),
  );
}

/**
 * The views of one definition. A definition the engine refuses, one it does
 * not know included, takes only its own views with it.
 */
function listViewsOf(
  engine: ViewEngine,
  definitionId: string,
  signal: AbortSignal,
): Promise<ViewListing> {
  return engine.list(definitionId, { signal }).catch((error: unknown) => {
    if (!isViewCommandError(error)) throw error;
    return { items: [], failed: error.issue };
  });
}

async function executeCatalogList(
  deps: CatalogToolDeps,
  args: Readonly<Record<string, unknown>>,
  ctx: { readonly signal: AbortSignal },
  engine: ViewEngine | undefined,
  maxBytes: number,
): Promise<ToolJsonObject> {
  const hostCtx = deps.registry.getHostContext();
  const resolver = buildTextResolver(deps.textWords, hostCtx.textWords, engine);
  const limit = Math.min(
    MAX_LIMIT,
    Math.max(
      1,
      typeof args.limit === 'number' ? Math.floor(args.limit) : DEFAULT_LIMIT,
    ),
  );
  const keyword = typeof args.keyword === 'string' ? args.keyword : undefined;
  const tag = typeof args.tag === 'string' ? args.tag : undefined;
  const service = typeof args.service === 'string' ? args.service : undefined;
  const context = typeof args.context === 'string' ? args.context : undefined;
  const definitionId =
    typeof args.definitionId === 'string' ? args.definitionId : undefined;
  const scope = typeof args.scope === 'string' ? args.scope : 'all';
  if (!CATALOG_SCOPE_SET.has(scope)) {
    return toolError(
      'invalid_arguments',
      `Invalid catalog list scope "${scope}".`,
      {
        hint: `Set scope to one of: ${CATALOG_SCOPES.join(', ')}.`,
      },
    );
  }
  const out: Record<string, ToolJsonValue> = { ok: true, scope };
  const warnings: string[] = [];

  if (
    engine &&
    (scope === 'all' || scope === 'definitions' || scope === 'dashboards')
  ) {
    const matched = [...engine.definitions.values()].filter(def =>
      matchesKeyword(keyword, [
        def.id,
        resolveText(def.title, deps.textWords, hostCtx.textWords, engine),
      ]),
    );
    if (scope === 'dashboards') {
      out.dashboards = matched
        .filter(def => def.kind === 'dashboard')
        .slice(0, limit)
        .map(def =>
          summarizeDefinition(def, deps.textWords, hostCtx.textWords, engine),
        );
    } else {
      out.definitions = matched
        .slice(0, limit)
        .map(def =>
          summarizeDefinition(def, deps.textWords, hostCtx.textWords, engine),
        );
      if (scope === 'all') {
        out.dashboards = matched
          .filter(def => def.kind === 'dashboard')
          .slice(0, limit)
          .map(def =>
            summarizeDefinition(def, deps.textWords, hostCtx.textWords, engine),
          );
      }
    }
  }

  const listed =
    scope === 'all' || scope === 'datasets'
      ? await hostCtx.listDatasets?.()
      : undefined;
  // A dataset is a definition, too, and has views.
  const missing =
    scope === 'definitions' || scope === 'views'
      ? await missingServices(hostCtx)
      : (listed?.missing ?? []);
  if (missing === 'unread')
    warnings.push(
      'The list of datasets could not be read: some may exist that are not in this list.',
    );
  else if (missing.length > 0) warnings.push(missingListingNote(missing));
  if (listed) {
    out.datasets = listed.datasets
      .filter(item => (!tag ? true : (item.tags ?? []).includes(tag)))
      .filter(item =>
        matchesKeyword(keyword, [
          item.id,
          item.title,
          item.description,
          ...(item.tags ?? []),
        ]),
      )
      .slice(0, limit)
      .map(item =>
        toToolJsonObject({
          id: item.id,
          title: resolveText(
            item.title,
            deps.textWords,
            hostCtx.textWords,
            engine,
          ),
          tags: item.tags ?? [],
          description: item.description
            ? resolveText(
                item.description,
                deps.textWords,
                hostCtx.textWords,
                engine,
              )
            : undefined,
        }),
      );
  }

  if (engine && (scope === 'views' || (scope === 'all' && definitionId))) {
    const all = [...engine.definitions.keys()];
    const targetDefs = definitionId
      ? [definitionId]
      : all.slice(0, MAX_LISTED_DEFINITIONS);
    const failed: { definitionId: string; code: string }[] = [];
    const cut: { definitionId: string; at: number }[] = [];
    const beyondLimit: { definitionId: string; found: number }[] = [];
    const views: ToolJsonObject[] = [];
    for (const defId of targetDefs) {
      const listing = await listViewsOf(engine, defId, ctx.signal);
      if (listing.failed)
        failed.push({ definitionId: defId, code: listing.failed.code });
      if (listing.cut !== undefined)
        cut.push({ definitionId: defId, at: listing.cut });
      const definition = engine.definitions.get(defId);
      if (!definition) continue;
      const permissions = engine.permissions(defId);
      const words = (text: Parameters<typeof resolveText>[0]) =>
        resolveText(text, deps.textWords, hostCtx.textWords, engine);
      const held = views.length;
      let found = 0;
      for (const summary of listing.items) {
        const title = safeListedTitle(
          words(summary.title),
          summary.config,
          definition,
          words(definition.title),
        );
        if (!matchesKeyword(keyword, [summary.id, title, defId])) continue;
        found += 1;
        if (views.length >= limit) continue;
        views.push(
          toToolJsonObject({
            id: summary.id,
            definitionId: summary.definitionId,
            title,
            kind: summary.kind,
            scope: summary.scope,
            isSystem:
              isSystemInstanceId(summary.id) || summary.scope === 'system',
            stored: summary.stored ?? false,
            permissions: {
              createPersonal: permissions.createPersonal,
              createShared: permissions.createShared,
              editSystem: permissions.editSystem,
            },
          }),
        );
      }
      if (views.length - held < found)
        beyondLimit.push({ definitionId: defId, found });
    }
    const gaps = {
      notAsked: definitionId ? [] : all.slice(MAX_LISTED_DEFINITIONS),
      failed,
      cut,
      beyondLimit,
    };
    Object.assign(out, { views }, viewListingFields(gaps));
    warnings.push(...viewListingWarnings(gaps));
  }

  const protocolScopes = new Set<string>([
    'all',
    'contexts',
    'aggregates',
    'commands',
    'datasets',
    'routes',
  ]);
  if (deps.catalogProvider && protocolScopes.has(scope)) {
    const protocolScope = scope as WowCatalogScope;
    out.protocol = await deps.catalogProvider.listCatalog({
      scope: protocolScope,
      ...(service ? { service } : {}),
      ...(context ? { context } : {}),
      ...(keyword ? { keyword } : {}),
      ...(tag ? { tag } : {}),
      limit,
      signal: ctx.signal,
    });
  }

  const budgeted = applyOutputBudget(
    resolveJsonText(toToolJsonObject(out), resolver) as ToolJsonObject,
    maxBytes,
    [current => shrinkProtocolLists(current, maxBytes)],
  );
  // Said after the cut: the budget halves every list, this one too.
  return warnings.length > 0 ? { ...budgeted, warnings } : budgeted;
}

/** Creates the `catalog_discover` read-only progressive discovery tool. */
export function createCatalogDiscoverTool(deps: CatalogToolDeps): WowTool {
  const maxBytes = deps.maxOutputBytes ?? DEFAULT_MAX_OUTPUT_BYTES;

  return {
    name: 'catalog_discover',
    title: 'Discover Catalog & Schemas',
    description:
      'Progressively discover view definitions, datasets, dashboards, saved views, Wow aggregates, commands, and service routes. Call action="list" first, then expand one item via view_schema, model_descriptor, or command_schema.',
    domain: 'catalog',
    safety: 'read',
    risk: 'safe',
    parameters: CATALOG_DISCOVER_SCHEMA,
    execute: async (args, ctx) => {
      if (ctx.signal.aborted) {
        return toolError('aborted', 'Catalog discovery was aborted.', {
          hint: ABORTED_HINT,
        });
      }
      const action = typeof args.action === 'string' ? args.action : '';
      const engine = findEngine(deps.registry);
      const hostCtx = deps.registry.getHostContext();
      const resolver = buildTextResolver(
        deps.textWords,
        hostCtx.textWords,
        engine,
      );
      const service =
        typeof args.service === 'string' ? args.service : undefined;
      const context =
        typeof args.context === 'string' ? args.context : undefined;
      const definitionId =
        typeof args.definitionId === 'string' ? args.definitionId : undefined;

      if (action === 'view_schema') {
        const schemaResult = await describeViewSchemaPayload(
          definitionId,
          engine,
          deps.registry,
          deps.textWords,
          hostCtx.textWords,
        );
        if (!schemaResult.ok) return schemaResult.error;
        return applyOutputBudget(
          resolveJsonText(schemaResult.payload, resolver) as ToolJsonObject,
          maxBytes,
        );
      }

      if (action === 'model_descriptor') {
        if (!deps.catalogProvider) {
          return toolError(
            'unsupported',
            'No WowCatalogProvider is configured for model_descriptor queries.',
            {
              hint: 'Use action="list" or action="view_schema" for registered ViewEngine definitions.',
            },
          );
        }
        const model = isRecordObject(args.model) ? args.model : null;
        if (
          !model ||
          typeof model.kind !== 'string' ||
          typeof model.context !== 'string' ||
          typeof model.name !== 'string' ||
          !MODEL_KIND_SET.has(model.kind)
        ) {
          return toolError(
            'invalid_arguments',
            'action="model_descriptor" requires model { kind, context, name }.',
            {
              hint: `Pass model: { kind: ${MODEL_KINDS.map(k => `"${k}"`).join(' | ')}, context, name } from catalog_discover(action: "list").`,
            },
          );
        }
        const trimmedKeyword =
          typeof args.keyword === 'string' ? args.keyword.trim() : '';
        try {
          const result = await deps.catalogProvider.describeModel({
            kind: model.kind as WowCatalogModelKind,
            context: model.context,
            name: model.name,
            ...(service ? { service } : {}),
            ...(trimmedKeyword !== '' ? { keyword: trimmedKeyword } : {}),
            signal: ctx.signal,
          });
          return applyOutputBudget(result, maxBytes);
        } catch (error) {
          return toolError(
            'failed',
            error instanceof Error ? error.message : String(error),
            {
              hint: 'Verify model { kind, context, name } via catalog_discover(action: "list") and check service availability before retrying.',
            },
          );
        }
      }

      if (action === 'command_schema') {
        if (!deps.catalogProvider) {
          return toolError(
            'unsupported',
            'No WowCatalogProvider is configured for command_schema queries.',
            {
              hint: 'Use action="list" or action="view_schema" for registered ViewEngine definitions.',
            },
          );
        }
        const command = typeof args.command === 'string' ? args.command : '';
        if (!command) {
          return toolError(
            'invalid_arguments',
            'action="command_schema" requires command.',
            {
              hint: 'Call catalog_discover(action: "list", scope: "commands") and pass a canonical command name.',
            },
          );
        }
        try {
          const result = await deps.catalogProvider.describeCommand({
            command,
            ...(service ? { service } : {}),
            signal: ctx.signal,
          });
          return applyOutputBudget(result, maxBytes);
        } catch (error) {
          return toolError(
            'failed',
            error instanceof Error ? error.message : String(error),
            {
              hint: 'Verify the canonical command name via catalog_discover(action: "list", scope: "commands") before retrying.',
            },
          );
        }
      }

      if (action === 'routes') {
        if (!deps.catalogProvider) {
          return toolError(
            'unsupported',
            'No WowCatalogProvider is configured for routes queries.',
            {
              hint: 'Use action="list" or action="view_schema" for registered ViewEngine definitions.',
            },
          );
        }
        try {
          const result = await deps.catalogProvider.listRoutes({
            ...(service ? { service } : {}),
            ...(context ? { context } : {}),
            signal: ctx.signal,
          });
          return applyOutputBudget(result, maxBytes);
        } catch (error) {
          return toolError(
            'failed',
            error instanceof Error ? error.message : String(error),
            {
              hint: 'Verify service/context filters or check service connectivity before retrying.',
            },
          );
        }
      }

      if (action !== 'list') {
        return toolError(
          'invalid_arguments',
          `Unsupported catalog_discover action "${action}".`,
          {
            hint: 'Use action: "list", "view_schema", "model_descriptor", "command_schema", or "routes".',
          },
        );
      }

      try {
        return await executeCatalogList(deps, args, ctx, engine, maxBytes);
      } catch (error) {
        return toolError(
          'failed',
          error instanceof Error ? error.message : String(error),
          {
            hint: 'Verify scope, keyword, and service filters or retry with a narrower scope such as "definitions".',
          },
        );
      }
    },
  };
}
