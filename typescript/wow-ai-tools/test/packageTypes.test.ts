// @vitest-environment node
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

import { fileURLToPath } from 'node:url';
import ts from 'typescript';
import { expect, it } from 'vitest';

it('preserves public wow-ai-tools types under NodeNext without skipping declaration checks', () => {
  const file = fileURLToPath(
    new URL('./__package_consumer__.mts', import.meta.url),
  );
  const source = `
    import {
      type CommandFormOpener,
      type ToolJsonObject,
      type WowCatalogProvider,
      type WowTool,
      runWowToolWithApproval,
      redactSensitiveValues,
    } from '@ahoo-wang/wow-ai-tools';
    import {
      createWowCatalogProvider,
      createWowClientTools,
      type WowServiceEndpoint,
    } from '@ahoo-wang/wow-ai-tools/client';
    import {
      createViewToolRegistry,
      ToolRegistryContext,
      ToolRegistryProvider,
      ToolSurfaceScope,
      useRegisterSurface,
      useToolRegistry,
    } from '@ahoo-wang/wow-ai-tools/registry';
    import {
      composeWowTools,
      createViewEngineTools,
    } from '@ahoo-wang/wow-ai-tools/view';

    const buildTools = (endpoint: WowServiceEndpoint, opener: CommandFormOpener): readonly WowTool[] => {
      const catalog: WowCatalogProvider = createWowCatalogProvider({ services: { main: endpoint } });
      const sample: ToolJsonObject = { ok: true };
      void [catalog, sample, runWowToolWithApproval, redactSensitiveValues];
      return createWowClientTools({
        services: { main: endpoint },
        commandPolicy: { enabled: true, allowedCommands: [], preferFormOpener: opener },
      });
    };
    const registry = createViewToolRegistry();
    const viewTools = createViewEngineTools({ registry });
    const scope = ToolSurfaceScope({ active: true });
    useRegisterSurface(null, registry);
    // @ts-expect-error a surface scope says whether it is active.
    const badScope = ToolSurfaceScope({});
    // @ts-expect-error a surface registers its binding, not a number.
    useRegisterSurface(42);
    // @ts-expect-error client tools take options, not a number.
    const badClient = createWowClientTools(42);
    // @ts-expect-error view engine tools take options, not a number.
    const badView = createViewEngineTools(42);
    void [buildTools, viewTools, composeWowTools, ToolRegistryContext, ToolRegistryProvider, useToolRegistry, scope, badScope, badClient, badView];
  `;
  const options: ts.CompilerOptions = {
    noEmit: true,
    strict: true,
    skipLibCheck: false,
    target: ts.ScriptTarget.ES2022,
    module: ts.ModuleKind.NodeNext,
    moduleResolution: ts.ModuleResolutionKind.NodeNext,
    types: [],
  };
  const host = ts.createCompilerHost(options);
  const read = host.readFile.bind(host);
  const exists = host.fileExists.bind(host);
  host.readFile = name => (name === file ? source : read(name));
  host.fileExists = name => name === file || exists(name);
  const program = ts.createProgram([file], options, host);
  expect(
    ts
      .getPreEmitDiagnostics(program)
      .map(diagnostic =>
        ts.flattenDiagnosticMessageText(diagnostic.messageText, '\n'),
      ),
  ).toEqual([]);
}, 20_000);
