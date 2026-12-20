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
  WowCatalogProvider,
  WowCatalogScope,
} from '@ahoo-wang/wow-client/dsl';
import { toToolJsonValue } from '../core/budget.js';
import type {
  ToolJsonValue,
  ToolSchemaObject,
  WowTool,
} from '../core/contract.js';
import { VALID_CATALOG_SCOPES } from './catalogHelpers.js';
import { parseModelTarget } from './descriptorValidation.js';
import { isPlainObject } from './fieldLookup.js';
import { rejectForbiddenArgs, toolError } from './serviceRegistry.js';

const CATALOG_DISCOVER_PARAMETERS: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['action'],
  properties: {
    action: {
      type: 'string',
      enum: [
        'list',
        'model_descriptor',
        'command_schema',
        'routes',
        'list_routes',
      ],
      description:
        'Discovery operation: list catalog items, inspect a query model descriptor, inspect a command schema, or list custom service routes ("routes" or "list_routes").',
    },
    scope: {
      type: 'string',
      enum: ['contexts', 'aggregates', 'commands', 'datasets', 'routes', 'all'],
      description: 'Subset to list when action="list" (defaults to "all").',
    },
    service: {
      type: 'string',
      description: 'Optional logical service name in a multi-service setup.',
    },
    context: {
      type: 'string',
      description: 'Optional bounded context filter.',
    },
    keyword: {
      type: 'string',
      maxLength: 100,
      description:
        'Optional case-insensitive keyword filter for action="list" (matches names, titles, tags, or descriptions) and action="model_descriptor" (filters returned descriptor fields by path, title, description, or type).',
    },
    tag: {
      type: 'string',
      maxLength: 64,
      description: 'Optional dataset discovery tag filter.',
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
      description:
        'Target query model required when action="model_descriptor" (pass "model", not "target").',
    },
    command: {
      type: 'string',
      description: 'Full command name when action="command_schema".',
    },
    limit: {
      type: 'integer',
      minimum: 1,
      maximum: 100,
      description: 'Maximum items returned per list section (defaults to 30).',
    },
  },
};

/**
 * Builds the standalone `catalog_discover` tool for headless or client-only hosts.
 */
export function createCatalogDiscoverTool(
  provider: WowCatalogProvider,
): WowTool {
  return {
    name: 'catalog_discover',
    title: 'Discover Wow Catalog',
    description:
      'Discover Wow contexts, aggregates, commands, datasets, custom service routes, query model descriptors, and command JSON Schemas.',
    domain: 'catalog',
    safety: 'read',
    risk: 'safe',
    parameters: CATALOG_DISCOVER_PARAMETERS,
    async execute(args, ctx): Promise<ToolJsonValue> {
      const forbidden = rejectForbiddenArgs(args);
      if (forbidden) return toToolJsonValue(forbidden);
      const action = args.action;
      const service =
        typeof args.service === 'string' ? args.service : undefined;
      const context =
        typeof args.context === 'string' ? args.context : undefined;

      if (action === 'list') {
        if (
          args.scope !== undefined &&
          (typeof args.scope !== 'string' ||
            !VALID_CATALOG_SCOPES.has(args.scope))
        ) {
          return toToolJsonValue(
            toolError(
              'invalid_arguments',
              `Invalid catalog_discover scope "${String(args.scope)}". Expected one of: ${[...VALID_CATALOG_SCOPES].join(', ')}.`,
              {
                hints: [
                  `Set scope to one of: ${[...VALID_CATALOG_SCOPES].join(', ')} (or omit scope for "all").`,
                ],
              },
            ),
          );
        }
        return provider.listCatalog({
          scope:
            typeof args.scope === 'string'
              ? (args.scope as WowCatalogScope)
              : undefined,
          service,
          context,
          keyword: typeof args.keyword === 'string' ? args.keyword : undefined,
          tag: typeof args.tag === 'string' ? args.tag : undefined,
          limit: typeof args.limit === 'number' ? args.limit : undefined,
          signal: ctx.signal,
        });
      }
      if (action === 'model_descriptor') {
        if (args.model === undefined && isPlainObject(args.target)) {
          return toToolJsonValue(
            toolError(
              'invalid_arguments',
              'action="model_descriptor" uses "model" (not "target"): { kind, context, name }.',
              {
                hints: [
                  'Rename "target" to "model": { "action": "model_descriptor", "model": { "kind": "snapshot" | "events" | "dataset", "context": "<context>", "name": "<name>" } }.',
                ],
              },
            ),
          );
        }
        const parsedModel = parseModelTarget(args.model);
        if (!parsedModel.ok) {
          return toToolJsonValue(
            toolError(
              'invalid_arguments',
              `action="model_descriptor" requires valid model: { kind, context, name } (${parsedModel.message}).`,
              {
                hints: [
                  'Pass model: { kind: "snapshot" | "events" | "dataset", context: "<context>", name: "<name>" } from catalog_discover(action: "list").',
                ],
              },
            ),
          );
        }
        const keyword =
          typeof args.keyword === 'string' && args.keyword.trim() !== ''
            ? args.keyword.trim()
            : undefined;
        return provider.describeModel({
          kind: parsedModel.target.kind,
          context: parsedModel.target.context,
          name: parsedModel.target.name,
          service,
          ...(keyword !== undefined ? { keyword } : {}),
          signal: ctx.signal,
        });
      }
      if (action === 'command_schema') {
        if (typeof args.command !== 'string' || args.command.trim() === '') {
          return toToolJsonValue(
            toolError(
              'invalid_arguments',
              'action="command_schema" requires a non-empty command name.',
              {
                hints: [
                  'Call catalog_discover(action: "list", scope: "commands") to list exact full command names, then pass command.',
                ],
              },
            ),
          );
        }
        return provider.describeCommand({
          command: args.command,
          service,
          signal: ctx.signal,
        });
      }
      if (action === 'routes' || action === 'list_routes') {
        return provider.listRoutes({
          service,
          context,
          signal: ctx.signal,
        });
      }
      return toToolJsonValue(
        toolError(
          'invalid_arguments',
          `Unsupported catalog_discover action "${String(action)}".`,
          {
            hints: [
              'Use one of the supported catalog_discover actions: "list", "model_descriptor", "command_schema", "routes", or "list_routes".',
            ],
          },
        ),
      );
    },
  };
}
