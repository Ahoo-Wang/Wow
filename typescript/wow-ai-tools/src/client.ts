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
 * `@ahoo-wang/wow-ai-tools/client`: headless, protocol-neutral Wow client tool
 * factories ({@link createWowClientTools}, {@link createWowCatalogProvider})
 * over Manifests, query descriptors, snapshot/event/dataset queries,
 * aggregations, allowlisted commands, and custom service routes.
 *
 * Runs in browsers, Node, MCP servers, and CLI agents with zero React, DOM,
 * `wow-view-engine`, or third-party AI SDK dependencies.
 */
export {
  asksForApproval,
  createWowCatalogProvider,
  createWowClientTools,
  formatWowToolError,
  inspectWowToolResult,
  resolveToolRisk,
  runWowToolWithApproval,
  toToolJsonValue,
  type CreateWowClientToolsOptions,
  type FormatWowToolErrorOptions,
  type ToolApprovalPolicy,
  type ToolApprovalRequest,
  type ToolApprovalRunResult,
  type WowAggregateOutput,
  type WowCatalogAccessSubject,
  type WowCatalogDegradedItem,
  type WowCatalogProviderOptions,
  type WowCommandExecuteOutput,
  type WowCommandExecutionContext,
  type WowCommandPolicy,
  type WowModelTarget,
  type WowQueryLimits,
  type WowQueryMode,
  type WowQueryOutput,
  type WowRoutePolicy,
  type WowServiceEndpoint,
  type WowServiceRouteOutput,
  type WowToolErrorOutput,
  type WowToolObservation,
  type WowToolObserver,
  type WowToolResultInspection,
  type WowVisualSuggestion,
} from './client/index.js';
