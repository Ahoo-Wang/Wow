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
  readdirSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { gzipSync } from 'node:zlib';
import { cleanup, render } from '@testing-library/react';
import { createElement } from 'react';
import ts from 'typescript';
import { build as viteBuild } from 'vite';
import { afterEach, describe, expect, it } from 'vitest';

const PACKAGE_ROOT = resolve(import.meta.dirname, '../..');
const VIEW_ENGINE_ROOT = resolve(PACKAGE_ROOT, '../wow-view-engine');
const REGISTRY_SRC_DIR = join(PACKAGE_ROOT, 'src/registry');
const LIGHTWEIGHT_SURFACE_HOST_ENTRY =
  '@ahoo-wang/wow-view-engine/react/surface-host';

afterEach(cleanup);

function runtimeImportsOf(file: string): string[] {
  const source = ts.createSourceFile(
    file,
    readFileSync(file, 'utf8'),
    ts.ScriptTarget.Latest,
    true,
  );
  const found: string[] = [];
  for (const stmt of source.statements) {
    if (
      ts.isImportDeclaration(stmt) &&
      ts.isStringLiteral(stmt.moduleSpecifier)
    ) {
      if (stmt.importClause?.isTypeOnly) continue;
      if (
        stmt.importClause?.namedBindings &&
        ts.isNamedImports(stmt.importClause.namedBindings) &&
        stmt.importClause.namedBindings.elements.every(el => el.isTypeOnly)
      ) {
        continue;
      }
      found.push(stmt.moduleSpecifier.text);
    } else if (
      ts.isExportDeclaration(stmt) &&
      stmt.moduleSpecifier &&
      ts.isStringLiteral(stmt.moduleSpecifier)
    ) {
      if (stmt.isTypeOnly) continue;
      if (
        stmt.exportClause &&
        ts.isNamedExports(stmt.exportClause) &&
        stmt.exportClause.elements.every(el => el.isTypeOnly)
      ) {
        continue;
      }
      found.push(stmt.moduleSpecifier.text);
    }
  }
  return found;
}

function distStaticClosure(entryFile: string): string[] {
  const visited = new Set<string>();
  const queue = [resolve(entryFile)];
  while (queue.length > 0) {
    const file = queue.shift()!;
    if (visited.has(file)) continue;
    visited.add(file);
    const code = readFileSync(file, 'utf8');
    for (const { fileName } of ts.preProcessFile(code, true, true)
      .importedFiles) {
      if (fileName.startsWith('.')) {
        queue.push(resolve(file, '..', fileName));
      }
    }
  }
  return [...visited];
}

function externalImportsOfClosure(entryFile: string): string[] {
  const specs = new Set<string>();
  for (const file of distStaticClosure(entryFile)) {
    const code = readFileSync(file, 'utf8');
    for (const { fileName } of ts.preProcessFile(code, true, true)
      .importedFiles) {
      if (fileName.startsWith('.') || fileName.startsWith('/')) continue;
      specs.add(fileName);
    }
  }
  return [...specs].sort();
}

describe('@ahoo-wang/wow-ai-tools/registry bundle isolation (#11538)', () => {
  it('keeps src/registry free of runtime imports from @ahoo-wang/wow-view-engine/react', () => {
    const files = readdirSync(REGISTRY_SRC_DIR)
      .filter(name => /\.tsx?$/.test(name))
      .map(name => join(REGISTRY_SRC_DIR, name));

    const violations = files.flatMap(file =>
      runtimeImportsOf(file)
        .filter(
          spec =>
            spec.startsWith('@ahoo-wang/wow-view-engine') &&
            spec !== LIGHTWEIGHT_SURFACE_HOST_ENTRY,
        )
        .map(spec => `${file} -> ${spec}`),
    );
    expect(violations).toEqual([]);
  });

  it('keeps built dist/registry.es.js free of @ahoo-wang/wow-view-engine/react imports', () => {
    const distRegistry = join(PACKAGE_ROOT, 'dist/registry.es.js');
    expect(existsSync(distRegistry)).toBe(true);

    const externals = externalImportsOfClosure(distRegistry);
    expect(externals).not.toContain('@ahoo-wang/wow-view-engine/react');
    expect(externals).not.toContain('@ahoo-wang/wow-view-engine');
    expect(externals).toEqual(['react', LIGHTWEIGHT_SURFACE_HOST_ENTRY].sort());
  });

  it(
    'bundles ToolRegistryProvider, ToolSurfaceScope, and useRegisterSurface without pulling the view engine runtime even beside a lazy /react route',
    { timeout: 30_000 },
    async () => {
      const distRegistry = join(PACKAGE_ROOT, 'dist/registry.es.js');
      expect(existsSync(distRegistry)).toBe(true);

      const scratch = mkdtempSync(join(PACKAGE_ROOT, '.registry-isolation-'));
      try {
        const entryFile = join(scratch, 'app.ts');
        const outDir = join(scratch, 'out');
        writeFileSync(
          entryFile,
          [
            `import {`,
            `  createViewToolRegistry,`,
            `  ToolRegistryProvider,`,
            `  ToolSurfaceScope,`,
            `  useRegisterSurface,`,
            `  useToolRegistry,`,
            `} from ${JSON.stringify(distRegistry)};`,
            `export {`,
            `  createViewToolRegistry,`,
            `  ToolRegistryProvider,`,
            `  ToolSurfaceScope,`,
            `  useRegisterSurface,`,
            `  useToolRegistry,`,
            `};`,
            `export function loadLazyViewRoute() {`,
            `  return import('@ahoo-wang/wow-view-engine/react');`,
            `}`,
            '',
          ].join('\n'),
        );

        const output = await viteBuild({
          configFile: false,
          logLevel: 'silent',
          build: {
            outDir,
            emptyOutDir: true,
            minify: true,
            target: 'esnext',
            lib: {
              entry: entryFile,
              formats: ['es'],
              fileName: () => 'app.js',
            },
            rolldownOptions: {
              // Keep only react external so any @ahoo-wang/wow-view-engine/* import
              // is actually bundled, matching a real host application build.
              external: id => id === 'react' || id.startsWith('react/'),
            },
          },
        });

        const outputs = Array.isArray(output) ? output : [output];
        const chunks = outputs.flatMap(result =>
          'output' in result
            ? result.output.filter(item => item.type === 'chunk')
            : [],
        );
        const byFile = new Map(chunks.map(chunk => [chunk.fileName, chunk]));
        const entryChunk = chunks.find(chunk => chunk.isEntry);
        expect(entryChunk).toBeDefined();

        // Walk only static imports from the initial entry chunk (excluding lazy dynamic chunks).
        const visited = new Set<string>();
        const queue = [entryChunk!.fileName];
        while (queue.length > 0) {
          const file = queue.shift()!;
          if (visited.has(file)) continue;
          visited.add(file);
          const chunk = byFile.get(file);
          if (!chunk) continue;
          for (const imported of chunk.imports) {
            if (byFile.has(imported) && !visited.has(imported)) {
              queue.push(imported);
            }
          }
        }

        const staticChunks = [...visited]
          .map(file => byFile.get(file))
          .filter(
            (chunk): chunk is (typeof chunks)[number] => chunk !== undefined,
          );
        const lazyChunks = chunks.filter(chunk => !visited.has(chunk.fileName));
        const staticCode = staticChunks.map(chunk => chunk.code).join('\n');
        const gzipBytes = gzipSync(Buffer.from(staticCode, 'utf8'), {
          level: 9,
        }).length;

        expect(gzipBytes).toBeLessThanOrEqual(12 * 1024);

        const normalizePath = (value: string) => value.replace(/\\/g, '/');
        const viewEngineDistDir = normalizePath(join(VIEW_ENGINE_ROOT, 'dist'));
        const allowedSurfaceHost = normalizePath(
          join(VIEW_ENGINE_ROOT, 'dist/react/surface-host.js'),
        );

        const staticViewEngineModules = staticChunks
          .flatMap(chunk => chunk.moduleIds.map(normalizePath))
          .filter(id => id.startsWith(`${viewEngineDistDir}/`));
        expect(staticViewEngineModules).toEqual([allowedSurfaceHost]);

        // Confirm the lazy route actually splits @ahoo-wang/wow-view-engine/react into lazy chunks.
        const lazyViewEngineModules = lazyChunks
          .flatMap(chunk => chunk.moduleIds.map(normalizePath))
          .filter(id => id.startsWith(`${viewEngineDistDir}/`));
        expect(
          lazyViewEngineModules.some(id => id.endsWith('/dist/react.js')),
        ).toBe(true);
      } finally {
        rmSync(scratch, { recursive: true, force: true });
      }
    },
  );

  it(
    'shares identical ViewSurfaceHostContext and InactiveSurfaceScopeContext across built /registry, /react/surface-host, and /react entries',
    { timeout: 30_000 },
    async () => {
      const distRegistry = join(PACKAGE_ROOT, 'dist/registry.es.js');
      const distViewReact = join(VIEW_ENGINE_ROOT, 'dist/react.js');
      const distSurfaceHost = join(
        VIEW_ENGINE_ROOT,
        'dist/react/surface-host.js',
      );

      expect(existsSync(distRegistry)).toBe(true);
      expect(existsSync(distViewReact)).toBe(true);
      expect(existsSync(distSurfaceHost)).toBe(true);

      const [registryMod, viewReactMod, surfaceHostMod] = await Promise.all([
        import(pathToFileURL(distRegistry).href),
        import(pathToFileURL(distViewReact).href),
        import(pathToFileURL(distSurfaceHost).href),
      ]);

      for (const key of [
        'ViewSurfaceHostContext',
        'SurfaceScope',
        'useSurfaceHost',
        'useRegisterMountedSurface',
        'useRegisterMountedActionController',
      ] as const) {
        expect(Object.is(viewReactMod[key], surfaceHostMod[key])).toBe(true);
      }

      const registry = registryMod.createViewToolRegistry();
      const explicitHost = registryMod.createViewToolRegistry();
      const observedInherited: unknown[] = [];
      const observedExplicit: unknown[] = [];

      function ViewEngineReactConsumer() {
        observedInherited.push(viewReactMod.useSurfaceHost());
        observedExplicit.push(viewReactMod.useSurfaceHost(explicitHost));
        return null;
      }

      const { rerender } = render(
        createElement(
          registryMod.ToolRegistryProvider,
          { registry },
          createElement(
            registryMod.ToolSurfaceScope,
            { active: true },
            createElement(ViewEngineReactConsumer),
          ),
        ),
      );
      expect(observedInherited[observedInherited.length - 1]).toBe(registry);
      expect(observedExplicit[observedExplicit.length - 1]).toBe(explicitHost);

      rerender(
        createElement(
          registryMod.ToolRegistryProvider,
          { registry },
          createElement(
            registryMod.ToolSurfaceScope,
            { active: false },
            createElement(ViewEngineReactConsumer),
          ),
        ),
      );
      expect(observedInherited[observedInherited.length - 1]).toBeNull();
      // Verifies the internal InactiveSurfaceScopeContext is also shared (not duplicated):
      // even an explicit host passed to useSurfaceHost(own) must resolve to null when inactive.
      expect(observedExplicit[observedExplicit.length - 1]).toBeNull();
    },
  );
});
