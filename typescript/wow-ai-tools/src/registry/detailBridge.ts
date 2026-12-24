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

import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type { RecordData, RecordKey } from '@ahoo-wang/wow-view-engine';
import type {
  RecordDetailBridge,
  RecordSurfaceBinding,
  ViewToolRegistry,
  WorkbenchActionProvider,
} from '../view/types.js';
import { useToolRegistry } from './context.js';

/**
 * Loading state reported by a host record detail drawer.
 * @experimental
 */
export type RecordDetailStatus = 'idle' | 'loading' | 'success' | 'error';

/**
 * Snapshot reported by a custom host detail drawer into {@link useRecordDetailBridge}.
 * @experimental
 */
export interface RecordDetailReport {
  /** Optional close callback delegated to `RecordDetailBridge.close()`. */
  readonly close?: () => void;
  /** Row key currently open in the host detail drawer, or `null` when closed. */
  readonly openKey: RecordKey | null;
  /** Current record data held by the detail drawer, or `null` when unavailable. */
  readonly record: RecordData | null;
  /** Loading state of the active detail record. */
  readonly status: RecordDetailStatus;
}

/**
 * Callback returned by {@link useRecordDetailBridge} to synchronize host detail state.
 * @experimental
 */
export type ReportRecordDetail = (snapshot: RecordDetailReport) => void;

/**
 * Live {@link RecordDetailBridge} paired with its stable {@link ReportRecordDetail} callback.
 * @experimental
 */
export interface RecordDetailBridgeHandle {
  /** Live bridge passed to `RecordSurfaceBinding.detail` or `useAttachSurfaceCapabilities`. */
  readonly bridge: RecordDetailBridge;
  /** Stable callback passed to a host detail drawer or `useReportRecordDetail`. */
  readonly report: ReportRecordDetail;
}

/**
 * Capabilities overlaid onto an existing record surface in {@link ViewToolRegistry}.
 * @experimental
 */
export interface SurfaceCapabilitiesOverlay {
  /** Host action provider exposed via `view_inspect(include: ['actions'])` and `view_run_action`. */
  readonly actionProvider?: WorkbenchActionProvider;
  /** Host detail-drawer bridge exposed via `view_inspect(include: ['detail'])` and `view_explore`. */
  readonly detail?: RecordDetailBridge;
}

/**
 * Creates a live {@link RecordDetailBridge} and stable {@link ReportRecordDetail} callback
 * for synchronizing a custom host detail drawer with a record surface.
 * @experimental
 */
export function useRecordDetailBridge(
  openDetail: RecordDetailBridge['open'],
  onClose?: () => void,
): RecordDetailBridgeHandle {
  const openRef = useRef<RecordDetailBridge['open']>(openDetail);
  const fallbackCloseRef = useRef<(() => void) | undefined>(onClose);
  const reportedCloseRef = useRef<(() => void) | undefined>(undefined);

  useEffect(() => {
    openRef.current = openDetail;
  }, [openDetail]);

  useEffect(() => {
    fallbackCloseRef.current = onClose;
  }, [onClose]);

  const [state, setState] = useState<{
    readonly openKey: RecordKey | null;
    readonly status: RecordDetailStatus;
    readonly record: RecordData | null;
  }>({ openKey: null, status: 'idle', record: null });

  const report = useCallback<ReportRecordDetail>(next => {
    reportedCloseRef.current = next.close;
    const normalizedKey = next.openKey;
    const normalizedStatus: RecordDetailStatus =
      normalizedKey === null ? 'idle' : next.status;
    const normalizedRecord = normalizedKey === null ? null : next.record;
    setState(prev => {
      if (
        prev.openKey === normalizedKey &&
        prev.status === normalizedStatus &&
        prev.record === normalizedRecord
      ) {
        return prev;
      }
      return {
        openKey: normalizedKey,
        status: normalizedStatus,
        record: normalizedRecord,
      };
    });
  }, []);

  const bridge = useMemo<RecordDetailBridge>(
    () => ({
      openKey: state.openKey,
      status: state.status,
      record: state.record,
      open(rowKey) {
        return openRef.current(rowKey);
      },
      close() {
        const activeClose =
          reportedCloseRef.current ?? fallbackCloseRef.current;
        activeClose?.();
      },
    }),
    [state],
  );

  return useMemo(() => ({ bridge, report }), [bridge, report]);
}

/**
 * Synchronizes a custom host detail drawer's live state into a {@link ReportRecordDetail}
 * callback and automatically resets it to idle on unmount.
 * @experimental
 */
export function useReportRecordDetail(
  snapshot: RecordDetailReport | null,
  report?: ReportRecordDetail | null,
): void {
  const closeRef = useRef<(() => void) | undefined>(undefined);

  useEffect(() => {
    closeRef.current = snapshot?.close;
  }, [snapshot?.close]);

  const openKey = snapshot?.openKey ?? null;
  const status: RecordDetailStatus = snapshot?.status ?? 'idle';
  const record = snapshot?.record ?? null;
  const hasClose = snapshot?.close !== undefined;

  useEffect(() => {
    if (!report) return;
    report({
      openKey,
      status,
      record,
      ...(hasClose
        ? {
            close: () => {
              closeRef.current?.();
            },
          }
        : {}),
    });
  }, [openKey, status, record, hasClose, report]);

  useEffect(() => {
    if (!report) return;
    return () => {
      report({ openKey: null, status: 'idle', record: null });
    };
  }, [report]);
}

interface AttachedOverlayState {
  attachedDetail?: RecordDetailBridge;
  baseDetail?: RecordDetailBridge;
  hasDetailOverlay: boolean;
  attachedActionProvider?: WorkbenchActionProvider;
  baseActionProvider?: WorkbenchActionProvider;
  hasActionProviderOverlay: boolean;
}

function resetOverlayState(state: AttachedOverlayState): void {
  state.hasDetailOverlay = false;
  state.attachedDetail = undefined;
  state.baseDetail = undefined;
  state.hasActionProviderOverlay = false;
  state.attachedActionProvider = undefined;
  state.baseActionProvider = undefined;
}

function findRecordBinding(
  registry: ViewToolRegistry,
  targetId: string,
): RecordSurfaceBinding | null {
  const resolved = registry.resolveSurface(targetId, ['record']);
  if (resolved.status !== 'ok' || resolved.entry.binding.kind !== 'record') {
    return null;
  }
  return resolved.entry.binding;
}

function withRecordCapabilities(
  binding: RecordSurfaceBinding,
  nextDetail: RecordDetailBridge | undefined,
  nextActionProvider: WorkbenchActionProvider | undefined,
): RecordSurfaceBinding {
  const next: {
    -readonly [K in keyof RecordSurfaceBinding]: RecordSurfaceBinding[K];
  } = { ...binding };
  if (nextDetail === undefined) {
    delete next.detail;
  } else {
    next.detail = nextDetail;
  }
  if (nextActionProvider === undefined) {
    delete next.actionProvider;
  } else {
    next.actionProvider = nextActionProvider;
  }
  return next;
}

function syncRecordCapabilities(
  registry: ViewToolRegistry,
  targetId: string,
  state: AttachedOverlayState,
  desiredDetail: RecordDetailBridge | undefined,
  desiredActionProvider: WorkbenchActionProvider | undefined,
): void {
  const current = findRecordBinding(registry, targetId);
  if (!current) {
    resetOverlayState(state);
    return;
  }

  let nextDetail = current.detail;
  if (desiredDetail !== undefined) {
    if (!state.hasDetailOverlay || current.detail !== state.attachedDetail) {
      state.baseDetail = current.detail;
    }
    state.hasDetailOverlay = true;
    state.attachedDetail = desiredDetail;
    nextDetail = desiredDetail;
  } else if (state.hasDetailOverlay) {
    if (current.detail === state.attachedDetail) {
      nextDetail = state.baseDetail;
    }
    state.hasDetailOverlay = false;
    state.attachedDetail = undefined;
    state.baseDetail = undefined;
  }

  let nextActionProvider = current.actionProvider;
  if (desiredActionProvider !== undefined) {
    if (
      !state.hasActionProviderOverlay ||
      current.actionProvider !== state.attachedActionProvider
    ) {
      state.baseActionProvider = current.actionProvider;
    }
    state.hasActionProviderOverlay = true;
    state.attachedActionProvider = desiredActionProvider;
    nextActionProvider = desiredActionProvider;
  } else if (state.hasActionProviderOverlay) {
    if (current.actionProvider === state.attachedActionProvider) {
      nextActionProvider = state.baseActionProvider;
    }
    state.hasActionProviderOverlay = false;
    state.attachedActionProvider = undefined;
    state.baseActionProvider = undefined;
  }

  if (
    nextDetail === current.detail &&
    nextActionProvider === current.actionProvider
  ) {
    return;
  }

  registry.updateSurface(
    withRecordCapabilities(current, nextDetail, nextActionProvider),
  );
}

/**
 * Declaratively attaches `detail` and/or `actionProvider` capabilities onto a registered
 * record surface in {@link ViewToolRegistry}, re-applying across surface updates and
 * cleanly detaching on unmount.
 * @experimental
 */
export function useAttachSurfaceCapabilities(
  targetId: string | null | undefined,
  capabilities: SurfaceCapabilitiesOverlay | null | undefined,
  registry?: ViewToolRegistry | null,
): void {
  const activeRegistry = useToolRegistry(registry);
  const detail = capabilities?.detail;
  const actionProvider = capabilities?.actionProvider;

  const desiredRef = useRef<{
    readonly detail?: RecordDetailBridge;
    readonly actionProvider?: WorkbenchActionProvider;
  }>({});
  const stateRef = useRef<AttachedOverlayState>({
    hasDetailOverlay: false,
    hasActionProviderOverlay: false,
  });

  useEffect(() => {
    desiredRef.current = { detail, actionProvider };
    if (!activeRegistry || !targetId) return;
    syncRecordCapabilities(
      activeRegistry,
      targetId,
      stateRef.current,
      detail,
      actionProvider,
    );
  }, [activeRegistry, targetId, detail, actionProvider]);

  useEffect(() => {
    if (!activeRegistry || !targetId) return;
    const state = stateRef.current;
    const apply = () => {
      syncRecordCapabilities(
        activeRegistry,
        targetId,
        state,
        desiredRef.current.detail,
        desiredRef.current.actionProvider,
      );
    };
    apply();
    const unsubscribe = activeRegistry.subscribe(apply);
    return () => {
      unsubscribe();
      syncRecordCapabilities(
        activeRegistry,
        targetId,
        state,
        undefined,
        undefined,
      );
    };
  }, [activeRegistry, targetId]);
}
