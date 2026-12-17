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
 * Lightweight, zero-runtime-overhead `/tool-registry` entry for wiring a shared
 * {@link ViewToolRegistry}, {@link ToolRegistryContext}, form/detail bridge
 * hooks, and pure security/fingerprint primitives without pulling `ViewEngine`,
 * UI components, filter runtime, or any tool builders into the initial bundle.
 */
export { createViewToolRegistry } from './registry.js';
export {
  ToolRegistryContext,
  ToolSurfaceScope,
  useRegisterForm,
  useScopedToolRegistry,
  useToolRegistry,
  type ToolSurfaceScopeProps,
} from './context.js';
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
export {
  type RedactSensitiveValuesOptions,
  computeStableFingerprint,
  isSensitiveFieldName,
  redactSensitiveValues,
} from './security.js';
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
} from '../tools/types.js';
