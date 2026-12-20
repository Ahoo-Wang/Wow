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

import {
  existsSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { gzipSync } from 'node:zlib';
import { act, render, renderHook, screen } from '@testing-library/react';
import { build as viteBuild } from 'vite';
import { describe, expect, it, vi } from 'vitest';
import {
  ToolRegistryContext as ReactToolRegistryContext,
  ToolSurfaceScope as ReactToolSurfaceScope,
  useAttachSurfaceCapabilities as useReactAttachSurfaceCapabilities,
  useRecordDetailBridge as useReactRecordDetailBridge,
  useRegisterForm as useReactRegisterForm,
  useReportRecordDetail as useReactReportRecordDetail,
  useScopedToolRegistry as useReactScopedToolRegistry,
  useToolRegistry as useReactToolRegistry,
} from '../../src/react/index.js';
import {
  ToolRegistryContext,
  ToolSurfaceScope,
  computeStableFingerprint,
  createViewToolRegistry,
  isSensitiveFieldName,
  redactSensitiveValues,
  useAttachSurfaceCapabilities,
  useRecordDetailBridge,
  useRegisterForm,
  useReportRecordDetail,
  useScopedToolRegistry,
  useToolRegistry,
  type FormToolHandle,
  type RecordDetailReport,
  type RecordSurfaceBinding,
  type ReportRecordDetail,
  type ViewToolRegistry,
  type WorkbenchActionProvider,
} from '../../src/tool-registry/index.js';
import {
  computeStableFingerprint as computeToolsStableFingerprint,
  createViewToolRegistry as createToolsViewToolRegistry,
  isSensitiveFieldName as isToolsSensitiveFieldName,
  redactSensitiveValues as redactToolsSensitiveValues,
} from '../../src/tools/index.js';
import {
  isSensitiveFormField,
  redactRecordCells,
} from '../../src/tools/redact.js';

const PACKAGE_ROOT = resolve(import.meta.dirname, '../..');
const MAX_SHELL_ENTRY_GZIP_BYTES = 3 * 1024;
// 5,418 B with the whole rule a credential is withheld by (`sensitiveKey.ts`).
const MAX_FULL_ENTRY_GZIP_BYTES = 6 * 1024;
const FORBIDDEN_IN_ENTRY = [
  'createViewEngineTools',
  'ViewEngine',
  'catalog_discover',
  'field_lookup_values',
  'view_inspect',
  'view_query',
  'view_explore',
  'dashboard_control',
  'form_inspect',
  'form_prefill',
  'view_manage',
  'form_submit',
  'view_run_action',
] as const;

interface BuiltChunk {
  readonly type: 'chunk';
  readonly fileName: string;
  readonly isEntry: boolean;
  readonly code: string;
  readonly imports: readonly string[];
}

function collectStaticEntryClosure(chunks: readonly BuiltChunk[]): {
  readonly entryFiles: readonly string[];
  readonly staticCode: string;
  readonly lazyCode: string;
  readonly gzipBytes: number;
} {
  const byFile = new Map(chunks.map(chunk => [chunk.fileName, chunk]));
  const entry = chunks.find(chunk => chunk.isEntry);
  if (!entry) throw new Error('Expected Vite build to emit an entry chunk');

  const visited = new Set<string>();
  const queue = [entry.fileName];
  while (queue.length > 0) {
    const file = queue.shift()!;
    if (visited.has(file)) continue;
    visited.add(file);
    const chunk = byFile.get(file);
    if (!chunk) continue;
    for (const imported of chunk.imports) {
      if (byFile.has(imported) && !visited.has(imported)) queue.push(imported);
    }
  }

  const staticChunks = [...visited]
    .map(file => byFile.get(file))
    .filter((chunk): chunk is BuiltChunk => chunk !== undefined);
  const lazyChunks = chunks.filter(chunk => !visited.has(chunk.fileName));
  const staticCode = staticChunks.map(chunk => chunk.code).join('\n');
  const lazyCode = lazyChunks.map(chunk => chunk.code).join('\n');
  const gzipBytes = gzipSync(Buffer.from(staticCode, 'utf8'), {
    level: 9,
  }).length;

  return {
    entryFiles: [...visited],
    staticCode,
    lazyCode,
    gzipBytes,
  };
}

async function bundleAndVerifyConsumerApp(
  targets: {
    readonly registryModule: string;
    readonly reactModule: string;
    readonly toolsModule: string;
  },
  includeExtendedPrimitives = false,
): Promise<{
  readonly entryFiles: readonly string[];
  readonly staticCode: string;
  readonly lazyCode: string;
  readonly gzipBytes: number;
  readonly sharedContextAcrossLazyChunks: boolean;
  readonly sharedHookAcrossLazyChunks: boolean;
  readonly sharedFormHookAcrossLazyChunks: boolean;
  readonly sharedDetailBridgeAcrossLazyChunks: boolean;
  readonly sharedFactoryAcrossLazyChunks: boolean;
  readonly sharedSecurityAcrossLazyChunks: boolean;
}> {
  const scratch = mkdtempSync(join(PACKAGE_ROOT, '.tool-registry-bundle-'));
  try {
    const entryFile = join(scratch, 'shell.ts');
    const outDir = join(scratch, 'out');
    const imports = includeExtendedPrimitives
      ? [
          'createViewToolRegistry',
          'ToolRegistryContext',
          'useToolRegistry',
          'useRegisterForm',
          'useRecordDetailBridge',
          'useReportRecordDetail',
          'useAttachSurfaceCapabilities',
          'isSensitiveFieldName',
          'redactSensitiveValues',
          'computeStableFingerprint',
        ]
      : ['createViewToolRegistry', 'ToolRegistryContext', 'useToolRegistry'];
    writeFileSync(
      entryFile,
      [
        `import { ${imports.join(', ')} } from ${JSON.stringify(targets.registryModule)};`,
        `export function mountShell() {`,
        `  const registry = createViewToolRegistry();`,
        `  return { registry, ${imports.join(', ')} };`,
        `}`,
        `export async function loadLazyFeatures() {`,
        `  const [reactEntry, toolsEntry] = await Promise.all([`,
        `    import(${JSON.stringify(targets.reactModule)}),`,
        `    import(${JSON.stringify(targets.toolsModule)}),`,
        `  ]);`,
        `  return { reactEntry, toolsEntry };`,
        `}`,
        '',
      ].join('\n'),
    );

    const output = await viteBuild({
      configFile: false,
      logLevel: 'silent',
      resolve: {
        alias: { '@': join(PACKAGE_ROOT, 'src') },
      },
      build: {
        outDir,
        emptyOutDir: true,
        minify: true,
        target: 'esnext',
        lib: {
          entry: entryFile,
          formats: ['es'],
          fileName: () => 'shell.js',
        },
        rolldownOptions: {
          external: id =>
            !id.startsWith('.') &&
            !id.startsWith('/') &&
            !id.startsWith('@/') &&
            !id.startsWith('\0'),
        },
      },
    });

    const outputs = Array.isArray(output) ? output : [output];
    const chunks: BuiltChunk[] = outputs.flatMap(result =>
      'output' in result
        ? result.output.filter(item => item.type === 'chunk')
        : [],
    );
    const summary = collectStaticEntryClosure(chunks);

    const builtShell = await import(
      pathToFileURL(join(outDir, 'shell.js')).href
    );
    const shell = builtShell.mountShell();
    const lazy = await builtShell.loadLazyFeatures();

    return {
      ...summary,
      sharedContextAcrossLazyChunks: Object.is(
        shell.ToolRegistryContext,
        lazy.reactEntry.ToolRegistryContext,
      ),
      sharedHookAcrossLazyChunks: Object.is(
        shell.useToolRegistry,
        lazy.reactEntry.useToolRegistry,
      ),
      sharedFormHookAcrossLazyChunks: Object.is(
        shell.useRegisterForm,
        lazy.reactEntry.useRegisterForm,
      ),
      sharedDetailBridgeAcrossLazyChunks:
        Object.is(
          shell.useRecordDetailBridge,
          lazy.reactEntry.useRecordDetailBridge,
        ) &&
        Object.is(
          shell.useReportRecordDetail,
          lazy.reactEntry.useReportRecordDetail,
        ) &&
        Object.is(
          shell.useAttachSurfaceCapabilities,
          lazy.reactEntry.useAttachSurfaceCapabilities,
        ),
      sharedFactoryAcrossLazyChunks: Object.is(
        shell.createViewToolRegistry,
        lazy.toolsEntry.createViewToolRegistry,
      ),
      sharedSecurityAcrossLazyChunks:
        Object.is(
          shell.isSensitiveFieldName,
          lazy.toolsEntry.isSensitiveFieldName,
        ) &&
        Object.is(
          shell.redactSensitiveValues,
          lazy.toolsEntry.redactSensitiveValues,
        ) &&
        Object.is(
          shell.computeStableFingerprint,
          lazy.toolsEntry.computeStableFingerprint,
        ),
    };
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
}

describe('the names the registry withholds by', () => {
  it('are wow-client’s: the rule is the same file', () => {
    const rule = (path: string) =>
      readFileSync(resolve(PACKAGE_ROOT, path), 'utf8');
    expect(rule('src/tool-registry/sensitiveKey.ts')).toBe(
      rule('../wow-client/src/tools/sensitiveKey.ts'),
    );
  });

  it.each([
    'apiKeys',
    'privateKeys',
    'passphrases',
    'doorPasscodes',
    'passWord',
    'dbpassword',
    'clientsecrets',
    'accesstokens',
    'proxyauthorization',
    'confidentialNote',
    'connection.apiKeys',
  ])('withholds %s, as wow-client’s tools do', name => {
    expect(isSensitiveFieldName(name)).toBe(true);
    const key = name.slice(name.lastIndexOf('.') + 1);
    expect(redactSensitiveValues({ [key]: 'x' })).not.toEqual({ [key]: 'x' });
  });

  it('withholds a credential by the name beside it, in pairs and in JSON text, on records and forms alike', () => {
    const held = {
      headers: [{ name: 'Authorization', value: 'Bearer x' }],
      pairs: [
        ['password', 'x'],
        ['city', 'Rome'],
      ],
      raw: '{"password":"hunter2"}',
      share: [{ name: 'AUTHORIZATION', value: 12 }],
    };
    const shown = {
      headers: [{ name: 'Authorization', value: '[REDACTED]' }],
      pairs: [
        ['password', '[REDACTED]'],
        ['city', 'Rome'],
      ],
      raw: '[REDACTED]',
      share: [{ name: 'AUTHORIZATION', value: 12 }],
    };
    expect(redactSensitiveValues(held)).toEqual(shown);
    expect(redactRecordCells(held, new Map())).toEqual(shown);
  });

  it('holds back no form for a yes-or-no called confidential', () => {
    const field = (path: string, type: 'boolean' | 'string') =>
      isSensitiveFormField({ path, type });
    expect(field('isConfidential', 'boolean')).toBe(false);
    expect(field('password', 'string')).toBe(true);
  });

  it.each(['secretary', 'maxTokens', 'tokenCount', 'customerName'])(
    'shows %s',
    name => {
      expect(isSensitiveFieldName(name)).toBe(false);
    },
  );
});

describe('@ahoo-wang/wow-view-engine/tool-registry', () => {
  it('shares exact singleton references with /react and /tools for every runtime export', () => {
    expect(Object.is(ToolRegistryContext, ReactToolRegistryContext)).toBe(true);
    expect(Object.is(ToolSurfaceScope, ReactToolSurfaceScope)).toBe(true);
    expect(Object.is(useScopedToolRegistry, useReactScopedToolRegistry)).toBe(
      true,
    );
    expect(Object.is(useToolRegistry, useReactToolRegistry)).toBe(true);
    expect(Object.is(useRegisterForm, useReactRegisterForm)).toBe(true);
    expect(Object.is(useRecordDetailBridge, useReactRecordDetailBridge)).toBe(
      true,
    );
    expect(Object.is(useReportRecordDetail, useReactReportRecordDetail)).toBe(
      true,
    );
    expect(
      Object.is(
        useAttachSurfaceCapabilities,
        useReactAttachSurfaceCapabilities,
      ),
    ).toBe(true);
    expect(Object.is(createViewToolRegistry, createToolsViewToolRegistry)).toBe(
      true,
    );
    expect(Object.is(isSensitiveFieldName, isToolsSensitiveFieldName)).toBe(
      true,
    );
    expect(Object.is(redactSensitiveValues, redactToolsSensitiveValues)).toBe(
      true,
    );
    expect(
      Object.is(computeStableFingerprint, computeToolsStableFingerprint),
    ).toBe(true);
  });

  it('cascades a registry provided via /tool-registry into consumers calling useToolRegistry from /react', () => {
    const registry = createViewToolRegistry();
    const explicit = createViewToolRegistry();
    const seen: (ViewToolRegistry | null)[] = [];

    function LazyConsumer() {
      const inheritedFromReact = useReactToolRegistry();
      const inheritedFromRegistry = useToolRegistry();
      const overridden = useToolRegistry(explicit);
      seen.push(inheritedFromReact, inheritedFromRegistry, overridden);
      return (
        <div
          data-testid="consumer"
          data-matched={String(
            inheritedFromReact === registry &&
              inheritedFromRegistry === registry &&
              overridden === explicit,
          )}
        />
      );
    }

    function OutsideConsumer() {
      const none = useToolRegistry();
      return <div data-testid="outside" data-empty={String(none === null)} />;
    }

    render(
      <>
        <OutsideConsumer />
        <ToolRegistryContext.Provider value={registry}>
          <LazyConsumer />
        </ToolRegistryContext.Provider>
      </>,
    );

    expect(screen.getByTestId('outside').getAttribute('data-empty')).toBe(
      'true',
    );
    expect(screen.getByTestId('consumer').getAttribute('data-matched')).toBe(
      'true',
    );
    expect(seen[0]).toBe(registry);
    expect(seen[1]).toBe(registry);
    expect(seen[2]).toBe(explicit);
  });

  it('provides zero-dependency security and fingerprint primitives directly from /tool-registry', () => {
    expect(isSensitiveFieldName('connection.apiKey')).toBe(true);
    expect(isSensitiveFieldName('order.title')).toBe(false);

    expect(
      redactSensitiveValues(
        {
          title: 'Order #1',
          password: 'plain',
          nested: { customToken: 'tok', customField: 'secret-val' },
        },
        { sensitivePaths: ['nested.customField'], placeholder: '***' },
      ),
    ).toEqual({
      title: 'Order #1',
      password: '***',
      nested: { customToken: '***', customField: '***' },
    });

    const hashA = computeStableFingerprint({ b: 2, a: 1 });
    const hashB = computeStableFingerprint({ a: 1, b: 2 });
    expect(hashA).toMatch(/^[0-9a-f]{8}$/);
    expect(hashA).toBe(hashB);
  });

  it('registers forms and bridges record detail/capabilities directly via /tool-registry hooks', () => {
    const registry = createViewToolRegistry();
    const formHandle: FormToolHandle = {
      formId: 'create-order',
      isOpen: () => true,
      snapshot: () => ({
        formId: 'create-order',
        sessionId: 'sess-1',
        title: 'Create Order',
        mode: 'create',
        risk: 'safe',
        readOnly: false,
        submitting: false,
        dirty: false,
        dirtyFields: [],
        valid: true,
        submitBlockedReason: null,
        fields: [],
        values: {},
        fieldErrors: {},
        formErrors: [],
      }),
      validate: () => Promise.resolve([]),
      prefill: () => ({
        applied: [],
        skipped: [],
        rejected: [],
        valid: true,
        dirtyFields: [],
        fieldErrors: {},
        formErrors: [],
      }),
    };

    const actionProvider: WorkbenchActionProvider = {
      listGlobalActions: () => [],
    };
    const openSpy = vi.fn();
    const closeSpy = vi.fn();

    const unregisterSurface = registry.registerSurface({
      kind: 'record',
      targetId: 'orders-grid',
      surfaceRole: 'workbench',
      engine: {} as RecordSurfaceBinding['engine'],
      runtime: {} as RecordSurfaceBinding['runtime'],
    });

    function Drawer(props: {
      readonly snapshot: RecordDetailReport | null;
      readonly report: ReportRecordDetail;
    }) {
      useReportRecordDetail(props.snapshot, props.report);
      return null;
    }

    function FormAndDetailShell(props: {
      readonly snapshot: RecordDetailReport | null;
    }) {
      useRegisterForm(formHandle);
      const { bridge, report } = useRecordDetailBridge(openSpy, closeSpy);
      useAttachSurfaceCapabilities('orders-grid', {
        detail: bridge,
        actionProvider,
      });
      return <Drawer snapshot={props.snapshot} report={report} />;
    }

    const { rerender, unmount } = render(
      <ToolRegistryContext.Provider value={registry}>
        <FormAndDetailShell
          snapshot={{
            openKey: 'ord-42',
            status: 'success',
            record: { id: 'ord-42', status: 'PAID' },
          }}
        />
      </ToolRegistryContext.Provider>,
    );

    expect(registry.resolveForm('create-order').status).toBe('ok');
    const resolved = registry.resolveSurface('orders-grid', ['record']);
    expect(resolved.status).toBe('ok');
    if (resolved.status === 'ok' && resolved.entry.binding.kind === 'record') {
      const { detail } = resolved.entry.binding;
      expect(detail?.openKey).toBe('ord-42');
      expect(detail?.status).toBe('success');
      expect(resolved.entry.binding.actionProvider).toBe(actionProvider);
      act(() => {
        detail?.open('ord-99');
        detail?.close();
      });
    }
    expect(openSpy).toHaveBeenCalledWith('ord-99');
    expect(closeSpy).toHaveBeenCalledTimes(1);

    rerender(
      <ToolRegistryContext.Provider value={registry}>
        <FormAndDetailShell snapshot={null} />
      </ToolRegistryContext.Provider>,
    );
    const afterClose = registry.resolveSurface('orders-grid', ['record']);
    if (
      afterClose.status === 'ok' &&
      afterClose.entry.binding.kind === 'record'
    ) {
      expect(afterClose.entry.binding.detail?.openKey).toBeNull();
      expect(afterClose.entry.binding.detail?.status).toBe('idle');
    }

    unmount();
    expect(registry.resolveForm('create-order').status).toBe('not_found');
    const afterUnmount = registry.resolveSurface('orders-grid', ['record']);
    if (
      afterUnmount.status === 'ok' &&
      afterUnmount.entry.binding.kind === 'record'
    ) {
      expect(afterUnmount.entry.binding.detail).toBeUndefined();
      expect(afterUnmount.entry.binding.actionProvider).toBeUndefined();
    }
    unregisterSurface();

    // Verify useRegisterForm works with an explicit registry outside context.
    const { unmount: unmountHook } = renderHook(() =>
      useRegisterForm(formHandle, registry),
    );
    expect(registry.resolveForm('create-order').status).toBe('ok');
    unmountHook();
    expect(registry.resolveForm('create-order').status).toBe('not_found');
  });

  it(
    'keeps initial Vite consumer bundle <= 3 KB gzipped and code-splits ViewEngine and all 11 tool builders into lazy chunks',
    { timeout: 30_000 },
    async () => {
      const distRegistry = join(PACKAGE_ROOT, 'dist/tool-registry.js');
      const distReact = join(PACKAGE_ROOT, 'dist/react.js');
      const distTools = join(PACKAGE_ROOT, 'dist/tools.js');
      const useDist =
        existsSync(distRegistry) &&
        existsSync(distReact) &&
        existsSync(distTools);

      const targets = useDist
        ? {
            registryModule: distRegistry,
            reactModule: distReact,
            toolsModule: distTools,
          }
        : {
            registryModule: join(PACKAGE_ROOT, 'src/tool-registry/index.ts'),
            reactModule: join(PACKAGE_ROOT, 'src/react/index.ts'),
            toolsModule: join(PACKAGE_ROOT, 'src/tools/index.ts'),
          };

      const shellResult = await bundleAndVerifyConsumerApp(targets, false);
      expect(shellResult.gzipBytes).toBeLessThanOrEqual(
        MAX_SHELL_ENTRY_GZIP_BYTES,
      );
      expect(shellResult.sharedContextAcrossLazyChunks).toBe(true);
      expect(shellResult.sharedHookAcrossLazyChunks).toBe(true);
      expect(shellResult.sharedFactoryAcrossLazyChunks).toBe(true);
      for (const forbidden of FORBIDDEN_IN_ENTRY) {
        expect(shellResult.staticCode).not.toContain(forbidden);
      }

      const fullResult = await bundleAndVerifyConsumerApp(targets, true);
      expect(fullResult.gzipBytes).toBeLessThanOrEqual(
        MAX_FULL_ENTRY_GZIP_BYTES,
      );
      expect(fullResult.sharedContextAcrossLazyChunks).toBe(true);
      expect(fullResult.sharedHookAcrossLazyChunks).toBe(true);
      expect(fullResult.sharedFormHookAcrossLazyChunks).toBe(true);
      expect(fullResult.sharedDetailBridgeAcrossLazyChunks).toBe(true);
      expect(fullResult.sharedFactoryAcrossLazyChunks).toBe(true);
      expect(fullResult.sharedSecurityAcrossLazyChunks).toBe(true);
      for (const forbidden of FORBIDDEN_IN_ENTRY) {
        expect(fullResult.staticCode).not.toContain(forbidden);
      }
      expect(fullResult.lazyCode).toContain('createViewEngineTools');
      expect(fullResult.lazyCode).toContain('catalog_discover');
      expect(fullResult.lazyCode).toContain('view_inspect');
    },
  );

  it('preserves strict singleton identity across built dist/ entries when built', async () => {
    const distRegistry = join(PACKAGE_ROOT, 'dist/tool-registry.js');
    const distReact = join(PACKAGE_ROOT, 'dist/react.js');
    const distTools = join(PACKAGE_ROOT, 'dist/tools.js');
    if (
      !existsSync(distRegistry) ||
      !existsSync(distReact) ||
      !existsSync(distTools)
    ) {
      return;
    }

    const [registryMod, reactMod, toolsMod] = await Promise.all([
      import(pathToFileURL(distRegistry).href),
      import(pathToFileURL(distReact).href),
      import(pathToFileURL(distTools).href),
    ]);

    for (const key of [
      'ToolRegistryContext',
      'ToolSurfaceScope',
      'useScopedToolRegistry',
      'useToolRegistry',
      'useRegisterForm',
      'useRecordDetailBridge',
      'useReportRecordDetail',
      'useAttachSurfaceCapabilities',
    ] as const) {
      expect(Object.is(registryMod[key], reactMod[key])).toBe(true);
    }

    for (const key of [
      'createViewToolRegistry',
      'isSensitiveFieldName',
      'redactSensitiveValues',
      'computeStableFingerprint',
    ] as const) {
      expect(Object.is(registryMod[key], toolsMod[key])).toBe(true);
    }

    // Render using built dist/ exports: provider from /tool-registry, hook from /react.
    const distReg = registryMod.createViewToolRegistry();
    const DistProvider = registryMod.ToolRegistryContext.Provider;
    const distUseToolRegistry = reactMod.useToolRegistry;
    let observed: ViewToolRegistry | null = null;
    function BuiltChild() {
      observed = distUseToolRegistry();
      return null;
    }
    render(
      <DistProvider value={distReg}>
        <BuiltChild />
      </DistProvider>,
    );
    expect(observed).toBe(distReg);
  });
});
