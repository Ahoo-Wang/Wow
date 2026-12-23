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
 * `@ahoo-wang/wow-ai-tools/registry`: lightweight registry, React provider,
 * surface/form/detail bridge hooks, and security/fingerprint primitives for
 * wiring host shells without eagerly loading view tool builders or client
 * tools into the initial bundle.
 */
export {
  ToolRegistryContext,
  ToolRegistryProvider,
  ToolSurfaceScope,
  computeStableFingerprint,
  createViewToolRegistry,
  isSensitiveFieldName,
  redactSensitiveValues,
  useAttachSurfaceCapabilities,
  useRecordDetailBridge,
  useRegisterDashboard,
  useRegisterForm,
  useRegisterPendingActionForm,
  useRegisterSurface,
  useRegisterWorkbench,
  useReportRecordDetail,
  useScopedToolRegistry,
  useToolRegistry,
  type AnalysisSurfaceBinding,
  type CreateViewToolRegistryOptions,
  type DashboardSurfaceBinding,
  type FormFieldConstraints,
  type FormFieldDescriptor,
  type FormFieldOption,
  type FormFieldType,
  type FormMode,
  type FormOptionCandidate,
  type FormOptionSearchResult,
  type FormPrefillOptions,
  type FormPrefillPatch,
  type FormPrefillResult,
  type FormRegistrationEntry,
  type FormRiskLevel,
  type FormSnapshot,
  type FormSubmitResult,
  type FormToolHandle,
  type HostDatasetList,
  type HostDatasetSummary,
  type PendingActionFormOptions,
  type RecordDetailBridge,
  type RecordDetailBridgeHandle,
  type RecordDetailReport,
  type RecordDetailStatus,
  type RecordSurfaceBinding,
  type RedactSensitiveValuesOptions,
  type RegistryResolveResult,
  type ReportRecordDetail,
  type SurfaceBindingBase,
  type SurfaceCapabilitiesOverlay,
  type SurfaceKind,
  type SurfaceRegistrationEntry,
  type SurfaceResolveResult,
  type SurfaceRole,
  type SurfaceToolBinding,
  type ToolHostContext,
  type ToolRegistryProviderProps,
  type ToolSurfaceScopeProps,
  type ViewToolRegistry,
  type WorkbenchActionDescriptor,
  type WorkbenchActionPlace,
  type WorkbenchActionProvider,
  type WorkbenchActionRunInput,
  type WorkbenchActionRunResult,
  type WorkbenchActionTone,
  type WorkbenchBulkActionSummary,
  type WorkbenchExploreBridge,
  type WorkbenchSwitchResult,
} from './registry/index.js';
