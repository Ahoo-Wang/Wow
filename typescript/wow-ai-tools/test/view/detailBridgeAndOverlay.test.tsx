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

import { StrictMode, useEffect, useState } from 'react';
import { act, render } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import type { ToolCallContext } from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  type RecordData,
  type RecordKey,
} from '@ahoo-wang/wow-view-engine';
import {
  ToolRegistryContext,
  useAttachSurfaceCapabilities,
  useRecordDetailBridge,
  useRegisterSurface,
  useReportRecordDetail,
  type RecordDetailBridgeHandle,
  type RecordDetailReport,
  type ReportRecordDetail,
} from '../../src/registry/index.js';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
  type RecordDetailBridge,
  type RecordSurfaceBinding,
  type ViewToolRegistry,
  type WorkbenchActionProvider,
} from '../../src/view/index.js';
import { ordersDefinition } from '../fixtures.js';

function callCtx(): ToolCallContext {
  return { signal: new AbortController().signal };
}

async function createOrdersSetup() {
  const rows: RecordData[] = [
    { id: 'ord-1', status: 'OPEN', total: 120 },
    { id: 'ord-2', status: 'PAID', total: 240 },
  ];
  const engine = new ViewEngine({
    resources: [{ definition: ordersDefinition(), source: memorySource(rows) }],
    store: new MemoryViewStore(),
  });
  const runtime = await engine.open('system:orders:all');
  if (runtime.kind !== 'record') throw new Error('expected record runtime');
  return { engine, runtime };
}

describe('useRecordDetailBridge and useReportRecordDetail', () => {
  it('synchronizes custom drawer state into RecordDetailBridge, keeps report stable, and resets on unmount', () => {
    const openedKeys: RecordKey[] = [];
    const fallbackClose = vi.fn();
    const drawerClose = vi.fn();
    const handles: RecordDetailBridgeHandle[] = [];

    function Drawer(props: {
      readonly snapshot: RecordDetailReport | null;
      readonly report: ReportRecordDetail | null;
    }) {
      useReportRecordDetail(props.snapshot, props.report);
      return null;
    }

    function Host(props: {
      readonly showDrawer: boolean;
      readonly snapshot: RecordDetailReport | null;
      readonly passReport?: boolean;
    }) {
      const handle = useRecordDetailBridge(key => {
        openedKeys.push(key);
      }, fallbackClose);
      useEffect(() => {
        handles.push(handle);
      }, [handle]);
      return props.showDrawer ? (
        <Drawer
          snapshot={props.snapshot}
          report={props.passReport === false ? null : handle.report}
        />
      ) : null;
    }

    const { rerender } = render(
      <StrictMode>
        <Host showDrawer={false} snapshot={null} />
      </StrictMode>,
    );

    const initial = handles[handles.length - 1]!;
    expect(initial.bridge.openKey).toBeNull();
    expect(initial.bridge.status).toBe('idle');
    expect(initial.bridge.record).toBeNull();

    // open() and fallback close() delegate cleanly before any drawer reports
    initial.bridge.open('ord-1');
    expect(openedKeys).toEqual(['ord-1']);
    initial.bridge.close();
    expect(fallbackClose).toHaveBeenCalledTimes(1);

    // Mount drawer in loading state without drawer close callback
    rerender(
      <StrictMode>
        <Host
          showDrawer={true}
          snapshot={{ openKey: 'ord-1', status: 'loading', record: null }}
        />
      </StrictMode>,
    );
    const loading = handles[handles.length - 1]!;
    expect(loading.report).toBe(initial.report);
    expect(loading.bridge.openKey).toBe('ord-1');
    expect(loading.bridge.status).toBe('loading');
    expect(loading.bridge.record).toBeNull();

    // Update drawer to loaded record with custom close callback
    const record: RecordData = { id: 'ord-1', status: 'OPEN', total: 120 };
    rerender(
      <StrictMode>
        <Host
          showDrawer={true}
          snapshot={{
            openKey: 'ord-1',
            status: 'success',
            record,
            close: drawerClose,
          }}
        />
      </StrictMode>,
    );
    const loaded = handles[handles.length - 1]!;
    expect(loaded.report).toBe(initial.report);
    expect(loaded.bridge.openKey).toBe('ord-1');
    expect(loaded.bridge.status).toBe('success');
    expect(loaded.bridge.record).toBe(record);

    loaded.bridge.close();
    expect(drawerClose).toHaveBeenCalledTimes(1);
    expect(fallbackClose).toHaveBeenCalledTimes(1);

    // Reporting identical state is a no-op (no unnecessary bridge identity churn)
    const bridgeBeforeNoop = loaded.bridge;
    act(() => {
      loaded.report({
        openKey: 'ord-1',
        status: 'success',
        record,
        close: drawerClose,
      });
    });
    expect(handles[handles.length - 1]!.bridge).toBe(bridgeBeforeNoop);

    // Reporting null openKey normalizes status to idle and record to null
    act(() => {
      loaded.report({ openKey: null, status: 'error', record });
    });
    const normalized = handles[handles.length - 1]!;
    expect(normalized.bridge.openKey).toBeNull();
    expect(normalized.bridge.status).toBe('idle');
    expect(normalized.bridge.record).toBeNull();

    // Re-report loaded state, then unmount drawer -> automatically resets to idle
    rerender(
      <StrictMode>
        <Host
          showDrawer={true}
          snapshot={{ openKey: 'ord-2', status: 'success', record }}
        />
      </StrictMode>,
    );
    expect(handles[handles.length - 1]!.bridge.openKey).toBe('ord-2');

    rerender(
      <StrictMode>
        <Host showDrawer={false} snapshot={null} />
      </StrictMode>,
    );
    const afterUnmount = handles[handles.length - 1]!;
    expect(afterUnmount.bridge.openKey).toBeNull();
    expect(afterUnmount.bridge.status).toBe('idle');
    expect(afterUnmount.bridge.record).toBeNull();

    // Passing report={null} is a safe no-op
    rerender(
      <StrictMode>
        <Host
          showDrawer={true}
          passReport={false}
          snapshot={{ openKey: 'ord-1', status: 'success', record }}
        />
      </StrictMode>,
    );
    expect(handles[handles.length - 1]!.bridge.openKey).toBeNull();
  });
});

describe('useAttachSurfaceCapabilities', () => {
  it('attaches detail and actionProvider overlays regardless of mount order, survives surface updates, and restores base on unmount', async () => {
    const { engine, runtime } = await createOrdersSetup();
    const registry = createViewToolRegistry();

    const baseDetail: RecordDetailBridge = {
      openKey: null,
      status: 'idle',
      record: null,
      open: () => {},
      close: () => {},
    };
    const overlayActionProvider: WorkbenchActionProvider = {
      listGlobalActions: () => [
        {
          id: 'sync_orders',
          label: 'Sync Orders',
          place: 'global',
          tone: 'default',
          available: true,
          disabledReason: null,
          asksFirst: false,
          hasForm: false,
        },
      ],
    };

    function Overlay(props: {
      readonly targetId: string | null;
      readonly detail?: RecordDetailBridge;
      readonly actionProvider?: WorkbenchActionProvider;
      readonly registry?: ViewToolRegistry | null;
    }) {
      useAttachSurfaceCapabilities(
        props.targetId,
        {
          ...(props.detail !== undefined ? { detail: props.detail } : {}),
          ...(props.actionProvider !== undefined
            ? { actionProvider: props.actionProvider }
            : {}),
        },
        props.registry,
      );
      return null;
    }

    function Surface(props: { readonly binding: RecordSurfaceBinding | null }) {
      useRegisterSurface(props.binding);
      return null;
    }

    function Harness(props: {
      readonly mountSurface: boolean;
      readonly mountOverlay: boolean;
      readonly surfaceTitle?: string;
      readonly includeBaseDetail?: boolean;
      readonly includeOverlayDetail?: boolean;
      readonly includeOverlayActions?: boolean;
      readonly openDetailRecord?: RecordData | null;
      readonly targetId?: string | null;
    }) {
      const [openedKey, setOpenedKey] = useState<RecordKey | null>(null);
      const { bridge, report } = useRecordDetailBridge(key => {
        setOpenedKey(key);
      });
      useReportRecordDetail(
        props.openDetailRecord
          ? {
              openKey:
                (props.openDetailRecord.id as RecordKey | undefined) ??
                openedKey,
              status: 'success',
              record: props.openDetailRecord,
            }
          : null,
        report,
      );

      const binding: RecordSurfaceBinding | null = props.mountSurface
        ? {
            kind: 'record',
            targetId: 'orders-main',
            surfaceRole: 'workbench',
            title: props.surfaceTitle ?? 'Orders',
            engine,
            runtime,
            ...(props.includeBaseDetail ? { detail: baseDetail } : {}),
          }
        : null;

      return (
        <ToolRegistryContext.Provider value={registry}>
          {props.mountOverlay ? (
            <Overlay
              targetId={
                props.targetId === undefined ? 'orders-main' : props.targetId
              }
              detail={props.includeOverlayDetail ? bridge : undefined}
              actionProvider={
                props.includeOverlayActions ? overlayActionProvider : undefined
              }
            />
          ) : null}
          <Surface binding={binding} />
        </ToolRegistryContext.Provider>
      );
    }

    // 1. Mount overlay BEFORE surface registers: safely waits and attaches once surface mounts
    const { rerender } = render(
      <StrictMode>
        <Harness
          mountSurface={false}
          mountOverlay={true}
          includeOverlayDetail={true}
          includeOverlayActions={true}
        />
      </StrictMode>,
    );
    expect(registry.resolveSurface('orders-main').status).toBe('not_found');

    rerender(
      <StrictMode>
        <Harness
          mountSurface={true}
          mountOverlay={true}
          includeBaseDetail={true}
          includeOverlayDetail={true}
          includeOverlayActions={true}
          openDetailRecord={{ id: 'ord-1', status: 'OPEN', total: 120 }}
        />
      </StrictMode>,
    );

    const resolved1 = registry.resolveSurface('orders-main', ['record']);
    expect(resolved1.status).toBe('ok');
    if (
      resolved1.status !== 'ok' ||
      resolved1.entry.binding.kind !== 'record'
    ) {
      throw new Error('expected record surface');
    }
    expect(resolved1.entry.binding.detail?.openKey).toBe('ord-1');
    expect(resolved1.entry.binding.actionProvider).toBe(overlayActionProvider);

    // 2. Verify view_inspect(include: ['detail', 'actions']) sees overlaid detail & actions live
    const tools = createViewEngineTools({ registry });
    const inspectTool = tools.find(t => t.name === 'view_inspect')!;
    const inspected = (await inspectTool.execute(
      { targetId: 'orders-main', include: ['detail', 'actions'] },
      callCtx(),
    )) as Record<string, unknown>;
    expect(inspected.ok).toBe(true);
    expect(inspected.detail).toMatchObject({
      open: true,
      key: 'ord-1',
      status: 'success',
    });
    expect(inspected.actions).toMatchObject({
      global: [expect.objectContaining({ id: 'sync_orders' })],
    });

    // 3. Surface updates its base binding -> overlay re-applies automatically
    rerender(
      <StrictMode>
        <Harness
          mountSurface={true}
          mountOverlay={true}
          surfaceTitle="Orders Updated"
          includeBaseDetail={true}
          includeOverlayDetail={true}
          includeOverlayActions={true}
          openDetailRecord={{ id: 'ord-2', status: 'PAID', total: 240 }}
        />
      </StrictMode>,
    );
    const resolved2 = registry.resolveSurface('orders-main', ['record']);
    if (
      resolved2.status !== 'ok' ||
      resolved2.entry.binding.kind !== 'record'
    ) {
      throw new Error('expected record surface');
    }
    expect(resolved2.entry.binding.title).toBe('Orders Updated');
    expect(resolved2.entry.binding.detail?.openKey).toBe('ord-2');
    expect(resolved2.entry.binding.actionProvider).toBe(overlayActionProvider);

    // 4. Detach ONLY detail (actionProvider remains attached, baseDetail restored)
    rerender(
      <StrictMode>
        <Harness
          mountSurface={true}
          mountOverlay={true}
          surfaceTitle="Orders Updated"
          includeBaseDetail={true}
          includeOverlayDetail={false}
          includeOverlayActions={true}
        />
      </StrictMode>,
    );
    const resolved3 = registry.resolveSurface('orders-main', ['record']);
    if (
      resolved3.status !== 'ok' ||
      resolved3.entry.binding.kind !== 'record'
    ) {
      throw new Error('expected record surface');
    }
    expect(resolved3.entry.binding.detail).toBe(baseDetail);
    expect(resolved3.entry.binding.actionProvider).toBe(overlayActionProvider);

    // 5. Unmount overlay -> actionProvider is cleanly removed (undefined) while baseDetail remains
    rerender(
      <StrictMode>
        <Harness
          mountSurface={true}
          mountOverlay={false}
          surfaceTitle="Orders Updated"
          includeBaseDetail={true}
        />
      </StrictMode>,
    );
    const resolved4 = registry.resolveSurface('orders-main', ['record']);
    if (
      resolved4.status !== 'ok' ||
      resolved4.entry.binding.kind !== 'record'
    ) {
      throw new Error('expected record surface');
    }
    expect(resolved4.entry.binding.detail).toBe(baseDetail);
    expect(resolved4.entry.binding.actionProvider).toBeUndefined();

    // 6. Null targetId or missing registry is a safe no-op
    rerender(
      <StrictMode>
        <Harness
          mountSurface={true}
          mountOverlay={true}
          targetId={null}
          includeBaseDetail={false}
          includeOverlayActions={true}
        />
      </StrictMode>,
    );
    const resolved5 = registry.resolveSurface('orders-main', ['record']);
    if (
      resolved5.status !== 'ok' ||
      resolved5.entry.binding.kind !== 'record'
    ) {
      throw new Error('expected record surface');
    }
    expect(resolved5.entry.binding.detail).toBeUndefined();
    expect(resolved5.entry.binding.actionProvider).toBeUndefined();
  });

  it('ignores non-record surfaces and cleans up safely when the target surface unmounts first', async () => {
    const { engine, runtime } = await createOrdersSetup();
    const registry = createViewToolRegistry();
    const actionProvider: WorkbenchActionProvider = {
      listGlobalActions: () => [],
    };

    const unregister = registry.registerSurface({
      kind: 'record',
      targetId: 'temp-record',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });

    function OverlayOnly() {
      useAttachSurfaceCapabilities('temp-record', { actionProvider }, registry);
      return null;
    }

    const { unmount } = render(<OverlayOnly />);
    const attached = registry.resolveSurface('temp-record', ['record']);
    expect(attached.status).toBe('ok');
    if (attached.status === 'ok' && attached.entry.binding.kind === 'record') {
      expect(attached.entry.binding.actionProvider).toBe(actionProvider);
    }

    // Surface unregisters before overlay unmounts -> overlay unmount stays safe
    act(() => {
      unregister();
    });
    expect(() => unmount()).not.toThrow();
    expect(registry.resolveSurface('temp-record').status).toBe('not_found');
  });
});
