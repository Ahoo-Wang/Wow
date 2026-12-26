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

import type { ToolJsonObject, ToolJsonValue } from '../core/contract.js';
import type { RecordKey, ViewScope } from '@ahoo-wang/wow-view-engine';
import type {
  SurfaceKind,
  SurfaceRole,
  WorkbenchActionDescriptor,
} from './types.js';

/**
 * Paging metadata returned in `view_inspect` for record views.
 * @experimental
 */
export type RecordInspectPaging =
  | {
      readonly mode: 'paged';
      readonly index: number;
      readonly size: number;
      readonly total: number | null;
      readonly exact: boolean;
      readonly pages: number | null;
      readonly hasNext: boolean;
      readonly reachable: number | null;
    }
  | {
      readonly mode: 'cursor';
      readonly size: number;
      readonly nextCursor: string | null;
      readonly hasNext: boolean;
    };

/**
 * Target summary item included in `view_inspect` responses.
 * @experimental
 */
export interface ViewInspectTargetSummary {
  readonly targetId: string;
  readonly kind: SurfaceKind;
  readonly definitionId: string;
  readonly title: string;
  readonly surfaceRole: SurfaceRole;
  readonly active: boolean;
}

/**
 * Saved or system view summary entry included in `view_inspect` responses.
 * @experimental
 */
export interface ViewInspectViewEntry {
  readonly id: string;
  readonly title: string;
  readonly scope: ViewScope;
  readonly isSystem: boolean;
  /**
   * Whether it is the default view stored for its definition; absent when the
   * preferences could not be read, as `warnings` then says.
   */
  readonly isDefault?: boolean;
  readonly isCurrent: boolean;
}

/**
 * Shared base fields of polymorphic `view_inspect` outputs.
 * @experimental
 */
export interface ViewInspectBase {
  readonly ok: true;
  readonly hasActiveSurface?: true;
  readonly targets: readonly ViewInspectTargetSummary[];
  readonly target: {
    readonly targetId: string;
    readonly kind: SurfaceKind;
    readonly runtimeId: string;
    readonly definitionId: string;
    readonly title: string;
    readonly surfaceRole: SurfaceRole;
    readonly instanceId: string | null;
    readonly dirty: boolean;
    readonly page?: { readonly path?: string; readonly label?: string };
  };
  readonly views?: readonly ViewInspectViewEntry[];
  /** What `views` may lack: views still loading, not read, or cut. */
  readonly viewListing?: ToolJsonObject;
  readonly outputTruncated: boolean;
}

/**
 * Record surface output returned by `view_inspect`.
 * @experimental
 */
export interface RecordInspectOutput extends ViewInspectBase {
  readonly kind: 'record';
  readonly layout: 'table' | 'card' | 'kanban';
  readonly queryStatus: 'idle' | 'loading' | 'success' | 'error';
  readonly queryError?: string;
  readonly fields?: readonly ToolJsonObject[];
  readonly query: {
    readonly search: string | null;
    readonly appliedFilterSummary: readonly string[];
    readonly lockedScopeFilterSummary: readonly string[];
    readonly hasUnappliedDraft: boolean;
    readonly sort: readonly {
      readonly field: string;
      readonly direction: 'asc' | 'desc';
    }[];
    readonly paging: RecordInspectPaging | null;
    readonly summaries: Readonly<Record<string, ToolJsonValue>> | null;
    readonly issues: readonly ToolJsonObject[];
    readonly resultIssues: readonly ToolJsonObject[];
    readonly kanban?: {
      readonly laneField: string;
      /** Why `lanes` is empty: the lane field is sensitive. */
      readonly withheld?: string;
      readonly lanes: readonly {
        readonly id: string;
        readonly label: string;
        readonly count: number | null;
        readonly loaded: number;
        readonly hasMore: boolean;
      }[];
    };
  };
  readonly selection: {
    readonly count: number;
    readonly keys: readonly RecordKey[];
    readonly truncated: boolean;
  };
  readonly detail?: {
    readonly open: boolean;
    readonly key: RecordKey | null;
    readonly status: string;
    readonly fields?: ToolJsonObject;
  };
  readonly rows?: {
    readonly returnedCount: number;
    readonly pageRowCount: number;
    readonly truncated: boolean;
    readonly items: readonly {
      readonly key: RecordKey;
      readonly selected: boolean;
      readonly cells: ToolJsonObject;
    }[];
  };
  readonly actions?: {
    readonly global: readonly WorkbenchActionDescriptor[];
    readonly bulk: readonly WorkbenchActionDescriptor[];
    readonly byRow: readonly {
      readonly rowKey: RecordKey;
      readonly actions: readonly WorkbenchActionDescriptor[];
    }[];
    readonly detail?: {
      readonly rowKey: RecordKey;
      readonly actions: readonly WorkbenchActionDescriptor[];
    };
  };
}

/**
 * Analysis surface output returned by `view_inspect`.
 * @experimental
 */
export interface AnalysisInspectOutput extends ViewInspectBase {
  readonly kind: 'analysis';
  readonly layout: 'table' | 'chart';
  readonly chartType: string;
  readonly queryStatus: 'idle' | 'loading' | 'success' | 'error';
  readonly queryError?: string;
  readonly capability?: ToolJsonObject;
  readonly fieldOptions?: readonly ToolJsonObject[];
  readonly question: ToolJsonObject;
  readonly fitCharts?: {
    readonly recommended: string | null;
    readonly currentFit: boolean;
    readonly compatible: readonly string[];
    readonly incompatibleReasons?: Readonly<Record<string, string>>;
  };
  readonly insights?: ToolJsonObject;
  readonly result?: {
    readonly columns: readonly ToolJsonObject[];
    /** The groups the answer holds, those cut from `rows` included. */
    readonly rowCount: number;
    readonly truncated: boolean;
    readonly atLimit: number | null;
    readonly narrowed: boolean;
    /**
     * The source leaves groups of few records out: one missing here is not
     * known to have none, so it is never to be told as 0.
     */
    readonly hidesGroups: boolean;
    readonly totals: ToolJsonObject | null;
    readonly overall: ToolJsonObject | null;
    readonly resultIssues: readonly ToolJsonObject[];
    readonly rows: readonly ToolJsonObject[];
  };
}

/**
 * Dashboard surface output returned by `view_inspect`.
 * @experimental
 */
export interface DashboardInspectOutput extends ViewInspectBase {
  readonly kind: 'dashboard';
  readonly editable: boolean;
  readonly allowedDraftActions: readonly string[];
  readonly building: boolean;
  readonly width: 'fixed' | 'full';
  readonly history: { readonly canUndo: boolean; readonly canRedo: boolean };
  readonly tabs: readonly {
    readonly id: string;
    readonly title: string;
    readonly active: boolean;
    readonly panelCount: number;
  }[];
  readonly activeTabId: string | null;
  readonly timeGrouping: {
    readonly units: readonly string[];
    readonly currentUnit: string | null;
    readonly lockedByHost?: boolean;
  } | null;
  readonly filters: readonly ToolJsonObject[];
  readonly fixedScopeSummary: readonly string[];
  readonly issues?: readonly ToolJsonObject[];
  readonly panels?: readonly ToolJsonObject[];
  readonly panelDetail?: ToolJsonObject;
}

/**
 * Union of polymorphic `view_inspect` success outputs.
 * @experimental
 */
export type ViewInspectOutput =
  RecordInspectOutput | AnalysisInspectOutput | DashboardInspectOutput;
