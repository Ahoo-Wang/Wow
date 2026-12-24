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
 * Lightweight `@ahoo-wang/wow-ai-tools/registry` entry for wiring a shared
 * {@link ViewToolRegistry}, {@link ToolRegistryProvider}, {@link ToolRegistryContext},
 * surface/form/detail bridge hooks, and security/fingerprint primitives without
 * pulling view tool builders, client tools, or markdown parsers into the
 * initial bundle.
 */
export { createViewToolRegistry } from './registry.js';
export {
  ToolRegistryContext,
  ToolRegistryProvider,
  ToolSurfaceScope,
  useRegisterForm,
  useScopedToolRegistry,
  useToolRegistry,
  type ToolRegistryProviderProps,
  type ToolSurfaceScopeProps,
} from './context.js';
export {
  type PendingActionFormOptions,
  useRegisterDashboard,
  useRegisterPendingActionForm,
  useRegisterSurface,
  useRegisterWorkbench,
} from './hooks.js';
export {
  type RecordDetailBridgeHandle,
  type RecordDetailReport,
  type RecordDetailStatus,
  type ReportRecordDetail,
  type SurfaceCapabilitiesOverlay,
  useAttachSurfaceCapabilities,
  useRecordDetailBridge,
  useReportRecordDetail,
} from './detailBridge.js';
export { computeStableFingerprint } from '../core/fingerprint.js';
export {
  type RedactSensitiveValuesOptions,
  isSensitiveFieldName,
  redactSensitiveValues,
} from '../core/redact.js';
export type {
  AnalysisSurfaceBinding,
  CreateViewToolRegistryOptions,
  DashboardSurfaceBinding,
  FormFieldConstraints,
  FormFieldDescriptor,
  FormFieldOption,
  FormFieldType,
  FormMode,
  FormOptionCandidate,
  FormOptionSearchResult,
  FormPrefillOptions,
  FormPrefillPatch,
  FormPrefillResult,
  FormRegistrationEntry,
  FormRiskLevel,
  FormSnapshot,
  FormSubmitResult,
  FormToolHandle,
  HostDatasetList,
  HostDatasetSummary,
  RecordDetailBridge,
  RecordSurfaceBinding,
  RegistryResolveResult,
  SurfaceBindingBase,
  SurfaceKind,
  SurfaceRegistrationEntry,
  SurfaceResolveResult,
  SurfaceRole,
  SurfaceToolBinding,
  ToolHostContext,
  ViewToolRegistry,
  WorkbenchActionDescriptor,
  WorkbenchActionPlace,
  WorkbenchActionProvider,
  WorkbenchActionRunInput,
  WorkbenchActionRunResult,
  WorkbenchActionTone,
  WorkbenchBulkActionSummary,
  WorkbenchExploreBridge,
  WorkbenchSwitchResult,
} from '../view/types.js';
