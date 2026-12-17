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

import { existsSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { gzipSync } from 'node:zlib';
import { render, screen } from '@testing-library/react';
import { build as viteBuild } from 'vite';
import { describe, expect, it } from 'vitest';
import {
  ToolRegistryContext as ReactToolRegistryContext,
  ToolSurfaceScope as ReactToolSurfaceScope,
  useScopedToolRegistry as useReactScopedToolRegistry,
  useToolRegistry as useReactToolRegistry,
} from '../../src/react/index.js';
import {
  ToolRegistryContext,
  ToolSurfaceScope,
  createViewToolRegistry,
  useScopedToolRegistry,
  useToolRegistry,
  type ViewToolRegistry,
} from '../../src/tool-registry/index.js';
import { createViewToolRegistry as createToolsViewToolRegistry } from '../../src/tools/index.js';

const PACKAGE_ROOT = resolve(import.meta.dirname, '../..');
const MAX_ENTRY_GZIP_BYTES = 3 * 1024;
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

async function bundleAndVerifyConsumerApp(targets: {
  readonly registryModule: string;
  readonly reactModule: string;
  readonly toolsModule: string;
}): Promise<{
  readonly entryFiles: readonly string[];
  readonly staticCode: string;
  readonly lazyCode: string;
  readonly gzipBytes: number;
  readonly sharedContextAcrossLazyChunks: boolean;
  readonly sharedHookAcrossLazyChunks: boolean;
  readonly sharedFactoryAcrossLazyChunks: boolean;
}> {
  const scratch = mkdtempSync(join(PACKAGE_ROOT, '.tool-registry-bundle-'));
  try {
    const entryFile = join(scratch, 'shell.ts');
    const outDir = join(scratch, 'out');
    writeFileSync(
      entryFile,
      [
        `import { createViewToolRegistry, ToolRegistryContext, useToolRegistry } from ${JSON.stringify(targets.registryModule)};`,
        `export function mountShell() {`,
        `  const registry = createViewToolRegistry();`,
        `  return { registry, createViewToolRegistry, ToolRegistryContext, useToolRegistry };`,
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
      sharedFactoryAcrossLazyChunks: Object.is(
        shell.createViewToolRegistry,
        lazy.toolsEntry.createViewToolRegistry,
      ),
    };
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
}

describe('@ahoo-wang/wow-view-engine/tool-registry', () => {
  it('shares the exact singleton ToolRegistryContext, ToolSurfaceScope, useScopedToolRegistry, useToolRegistry, and createViewToolRegistry references with /react and /tools', () => {
    expect(Object.is(ToolRegistryContext, ReactToolRegistryContext)).toBe(true);
    expect(Object.is(ToolSurfaceScope, ReactToolSurfaceScope)).toBe(true);
    expect(Object.is(useScopedToolRegistry, useReactScopedToolRegistry)).toBe(
      true,
    );
    expect(Object.is(useToolRegistry, useReactToolRegistry)).toBe(true);
    expect(Object.is(createViewToolRegistry, createToolsViewToolRegistry)).toBe(
      true,
    );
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

      const result = await bundleAndVerifyConsumerApp(
        useDist
          ? {
              registryModule: distRegistry,
              reactModule: distReact,
              toolsModule: distTools,
            }
          : {
              registryModule: join(PACKAGE_ROOT, 'src/tool-registry/index.ts'),
              reactModule: join(PACKAGE_ROOT, 'src/react/index.ts'),
              toolsModule: join(PACKAGE_ROOT, 'src/tools/index.ts'),
            },
      );

      expect(result.gzipBytes).toBeLessThanOrEqual(MAX_ENTRY_GZIP_BYTES);
      expect(result.sharedContextAcrossLazyChunks).toBe(true);
      expect(result.sharedHookAcrossLazyChunks).toBe(true);
      expect(result.sharedFactoryAcrossLazyChunks).toBe(true);
      for (const forbidden of FORBIDDEN_IN_ENTRY) {
        expect(result.staticCode).not.toContain(forbidden);
      }
      expect(result.lazyCode).toContain('createViewEngineTools');
      expect(result.lazyCode).toContain('catalog_discover');
      expect(result.lazyCode).toContain('view_inspect');
    },
  );

  it('preserves strict ToolRegistryContext and createViewToolRegistry identity across built dist/ entries when built', async () => {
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

    expect(
      Object.is(registryMod.ToolRegistryContext, reactMod.ToolRegistryContext),
    ).toBe(true);
    expect(
      Object.is(registryMod.useToolRegistry, reactMod.useToolRegistry),
    ).toBe(true);
    expect(
      Object.is(
        registryMod.createViewToolRegistry,
        toolsMod.createViewToolRegistry,
      ),
    ).toBe(true);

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
