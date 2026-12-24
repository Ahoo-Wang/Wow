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

/**
 * Public export list of `@ahoo-wang/wow-ai-tools/client` (re-exported via
 * `export *` from `../client.ts`): every value and type export is named
 * explicitly here so the published entry surface stays audited.
 */

import type {
  ToolProfile,
  WowCatalogProvider,
  WowTool,
} from '../core/contract.js';
import { createWowAggregateTool } from './aggregate.js';
import {
  buildWowCatalogProvider,
  createCatalogDiscoverTool,
} from './catalog.js';
import { createWowCommandTool } from './command.js';
import { createWowQueryTool } from './query.js';
import { createWowServiceRouteTool } from './route.js';
import { localizeTools, type ToolLocale } from '../core/approval.js';
import { ServiceRegistry } from './serviceRegistry.js';
import { ZH_CN_CLIENT_TOOL_TITLES } from './titles.js';
import type {
  CreateWowClientToolsOptions,
  WowCatalogProviderOptions,
} from './types.js';

function allowsWrites(profile: ToolProfile): boolean {
  return profile === 'operator' || profile === 'full';
}

/**
 * Creates protocol-neutral Wow client tools (`wow_query`, `wow_aggregate`,
 * optional `catalog_discover`, and fail-closed P2 `wow_command_execute` /
 * `wow_service_route`) runnable in browsers, Node, MCP servers, and CLIs with
 * zero React or DOM dependencies.
 *
 * @experimental
 */
export function createWowClientTools(
  options: CreateWowClientToolsOptions,
): readonly WowTool[] {
  const profile: ToolProfile = options.profile ?? 'full';
  const locale: ToolLocale = options.locale ?? 'en';
  const registry = new ServiceRegistry(
    options.services,
    options.defaultService,
  );
  const tools: WowTool[] = [];

  if (options.includeCatalogTool === true) {
    const provider = buildWowCatalogProvider(registry, options);
    tools.push(createCatalogDiscoverTool(provider));
  }

  tools.push(
    createWowQueryTool(registry, {
      maxOutputBytes: options.maxOutputBytes,
      queryLimits: options.queryLimits,
      canAccess: options.canAccess,
    }),
  );

  tools.push(
    createWowAggregateTool(registry, {
      maxOutputBytes: options.maxOutputBytes,
      resolveDefinitionId: options.resolveDefinitionId,
      canAccess: options.canAccess,
    }),
  );

  if (allowsWrites(profile) && options.commandPolicy?.enabled === true) {
    tools.push(
      createWowCommandTool(registry, options.commandPolicy, {
        confirmationTtlMs: options.confirmationTtlMs,
        now: options.now,
        canAccess: options.canAccess,
        locale,
      }),
    );
  }

  if (allowsWrites(profile) && options.routePolicy?.enabled === true) {
    tools.push(
      createWowServiceRouteTool(registry, options.routePolicy, {
        maxOutputBytes: options.maxOutputBytes,
        confirmationTtlMs: options.confirmationTtlMs,
        now: options.now,
        canAccess: options.canAccess,
        locale,
      }),
    );
  }

  return localizeTools(
    tools,
    locale,
    ZH_CN_CLIENT_TOOL_TITLES,
    options.toolTitles,
  );
}

export {
  asksForApproval,
  resolveToolRisk,
  runWowToolWithApproval,
  type ToolApprovalPolicy,
  type ToolApprovalRequest,
  type ToolApprovalRunResult,
  type WowToolObservation,
  type WowToolObserver,
} from '../core/approval.js';

/**
 * Creates a protocol-side {@link WowCatalogProvider} over full Manifests,
 * `DatasetClient`, and `QueryModelClient.describe()` with ETag caching.
 *
 * @experimental
 */
export function createWowCatalogProvider(
  options: WowCatalogProviderOptions,
): WowCatalogProvider {
  const registry = new ServiceRegistry(
    options.services,
    options.defaultService,
  );
  return buildWowCatalogProvider(registry, options);
}

export { toToolJsonValue } from '../core/budget.js';
export {
  formatWowToolError,
  inspectWowToolResult,
  type FormatWowToolErrorOptions,
  type WowToolResultInspection,
} from '../core/resultFormat.js';
export type {
  CreateWowClientToolsOptions,
  WowAggregateOutput,
  WowCatalogAccessSubject,
  WowCatalogDegradedItem,
  WowCatalogProviderOptions,
  WowCommandExecuteOutput,
  WowCommandExecutionContext,
  WowCommandPolicy,
  WowModelTarget,
  WowQueryLimits,
  WowQueryMode,
  WowQueryOutput,
  WowRoutePolicy,
  WowServiceEndpoint,
  WowServiceRouteOutput,
  WowToolErrorOutput,
  WowVisualSuggestion,
} from './types.js';
