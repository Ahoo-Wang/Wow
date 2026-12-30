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

import { toolTitleOf, type ToolTitleOptions } from '../core/approval.js';
import { toToolJsonValue } from '../core/budget.js';
import type {
  ToolJsonObject,
  ToolJsonValue,
  ToolSchemaObject,
  WowCatalogProvider,
  WowCatalogScope,
  WowTool,
} from '../core/contract.js';
import { isNonBlankString, isPlainObject } from './fieldLookup.js';
import { type ToolArgRule, validateToolArgs } from './schemaIssues.js';
import { rejectForbiddenArgs, toolError } from './serviceRegistry.js';
import { CLIENT_TOOL_TITLES } from './titles.js';

const CATALOG_DISCOVER_PARAMETERS: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['action'],
  properties: {
    action: {
      type: 'string',
      enum: ['list', 'model_descriptor', 'command_schema', 'routes'],
      description:
        'Discovery operation: list catalog items, inspect a query model descriptor, inspect a command schema, or list custom service routes.',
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

const CATALOG_CLAMPED = new Set(['limit']);

const MODEL_HINT =
  'Pass model: { kind: "snapshot" | "events" | "dataset", context: "<context>", name: "<name>" } from catalog_discover(action: "list").';

const CATALOG_ARG_RULES: Readonly<Record<string, ToolArgRule>> = {
  action: {
    hint: 'Use one of the supported catalog_discover actions: "list", "model_descriptor", "command_schema", or "routes".',
  },
  scope: {
    hint: 'Set scope to one of: contexts, aggregates, commands, datasets, routes, all (or omit scope for "all").',
  },
  model: { hint: MODEL_HINT },
  command: {
    hint: 'Call catalog_discover(action: "list", scope: "commands") to list exact full command names, then pass command.',
  },
};

/**
 * Builds the standalone `catalog_discover` tool for headless or client-only hosts.
 */
export function createCatalogDiscoverTool(
  provider: WowCatalogProvider,
  options?: ToolTitleOptions,
): WowTool {
  return {
    name: 'catalog_discover',
    title: toolTitleOf(CLIENT_TOOL_TITLES, 'catalog_discover', options),
    description:
      'Discover Wow contexts, aggregates, commands, datasets, custom service routes, query model descriptors, and command JSON Schemas.',
    domain: 'catalog',
    safety: 'read',
    risk: 'safe',
    parameters: CATALOG_DISCOVER_PARAMETERS,
    async execute(args, ctx): Promise<ToolJsonValue> {
      const forbidden = rejectForbiddenArgs(args);
      if (forbidden) return toToolJsonValue(forbidden);
      if (
        args.action === 'model_descriptor' &&
        args.model === undefined &&
        isPlainObject(args.target)
      ) {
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
      const argErr = validateToolArgs(args, CATALOG_DISCOVER_PARAMETERS, {
        passOverNull: ['service', 'context', 'keyword'],
        ignoreUpperBound: CATALOG_CLAMPED,
        rules: CATALOG_ARG_RULES,
      });
      if (argErr) return toToolJsonValue(argErr);

      const action = args.action as string;
      const service =
        typeof args.service === 'string' ? args.service : undefined;
      const context =
        typeof args.context === 'string' ? args.context : undefined;

      if (action === 'list') {
        return provider.listCatalog({
          scope: args.scope as WowCatalogScope | undefined,
          service,
          context,
          keyword: typeof args.keyword === 'string' ? args.keyword : undefined,
          tag: typeof args.tag === 'string' ? args.tag : undefined,
          limit: typeof args.limit === 'number' ? args.limit : undefined,
          signal: ctx.signal,
        });
      }
      if (action === 'model_descriptor') {
        const model = args.model as ToolJsonObject | undefined;
        if (
          !model ||
          !isNonBlankString(model.context) ||
          !isNonBlankString(model.name)
        ) {
          return toToolJsonValue(
            toolError(
              'invalid_arguments',
              'action="model_descriptor" requires valid model: { kind, context, name } with non-empty context and name.',
              { hints: [MODEL_HINT] },
            ),
          );
        }
        const keyword =
          typeof args.keyword === 'string' && args.keyword.trim() !== ''
            ? args.keyword.trim()
            : undefined;
        return provider.describeModel({
          kind: model.kind as 'snapshot' | 'events' | 'dataset',
          context: model.context,
          name: model.name,
          service,
          ...(keyword !== undefined ? { keyword } : {}),
          signal: ctx.signal,
        });
      }
      if (action === 'command_schema') {
        if (!isNonBlankString(args.command)) {
          return toToolJsonValue(
            toolError(
              'invalid_arguments',
              'action="command_schema" requires a non-empty command name.',
              { hints: [CATALOG_ARG_RULES.command.hint!] },
            ),
          );
        }
        return provider.describeCommand({
          command: args.command,
          service,
          signal: ctx.signal,
        });
      }
      return provider.listRoutes({
        service,
        context,
        signal: ctx.signal,
      });
    },
  };
}
