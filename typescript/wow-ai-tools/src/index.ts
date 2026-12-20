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
 * `@ahoo-wang/wow-ai-tools`: zero-dependency protocol-neutral AI tool contract,
 * approval runner, error/result formatting, byte-budget helpers, anti-TOCTOU
 * confirmation snapshot store, deterministic fingerprinting, and sensitive
 * value redaction.
 *
 * Runs in Node, Edge Workers, MCP servers, CLI agents, and browsers with zero
 * React, DOM, `wow-client`, or `wow-view-engine` runtime imports.
 */
export {
  visibleText,
  type CommandFormOpener,
  type CommandFormOpenInput,
  type CommandFormOpenResult,
  type ToolApprovalDecision,
  type ToolApprovalMode,
  type ToolApprovalOutcome,
  type ToolCallContext,
  type ToolConfirmationLine,
  type ToolConfirmationPrompt,
  type ToolConfirmDecision,
  type ToolJsonArray,
  type ToolJsonObject,
  type ToolJsonValue,
  type ToolPrecheckContext,
  type ToolProfile,
  type ToolRisk,
  type ToolSafety,
  type ToolSchemaObject,
  type WowCatalogDescribeCommandInput,
  type WowCatalogDescribeModelInput,
  type WowCatalogListInput,
  type WowCatalogListRoutesInput,
  type WowCatalogModelKind,
  type WowCatalogProvider,
  type WowCatalogScope,
  type WowTool,
  type WowToolDomain,
  type WowToolErrorCode,
} from './core/contract.js';
export {
  asksForApproval,
  resolveToolRisk,
  runWowToolWithApproval,
  type ToolApprovalPolicy,
  type ToolApprovalRequest,
  type ToolApprovalRunResult,
  type WowToolObservation,
  type WowToolObserver,
} from './core/approval.js';
export {
  formatWowToolError,
  inspectWowToolResult,
  type FormatWowToolErrorOptions,
  type WowToolResultInspection,
} from './core/resultFormat.js';
export {
  DEFAULT_MAX_OUTPUT_BYTES,
  jsonByteLength,
  toToolJsonValue,
  utf8ByteLength,
} from './core/budget.js';
export {
  computeStableFingerprint,
  stableFingerprint,
} from './core/fingerprint.js';
export {
  REDACTED_VALUE,
  isSensitiveFieldName,
  redactSensitiveValues,
  type RedactSensitiveValuesOptions,
} from './core/redact.js';
export {
  ConfirmationSnapshotStore,
  DEFAULT_MAX_SNAPSHOTS,
  DEFAULT_SNAPSHOT_TTL_MS,
  snapshotKeyOf,
  type ConfirmationSnapshotStoreOptions,
} from './core/snapshots.js';
export {
  DEFAULT_MAX_CONFIRMATION_BODY_BYTES,
  confirmationBodyBound,
} from './core/confirmationContent.js';
