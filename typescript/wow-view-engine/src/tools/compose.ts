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

import type { WowTool } from '@ahoo-wang/wow-client/dsl';
import {
  createWowCatalogProvider,
  createWowClientTools,
  type CreateWowClientToolsOptions,
} from '@ahoo-wang/wow-client/tools';
import type { CreateViewEngineToolsOptions } from './types.js';

/**
 * Options configuring {@link composeWowTools}.
 *
 * @experimental
 */
export interface ComposeWowToolsOptions {
  /**
   * Options passed to {@link createViewEngineTools}. When `wowClient` is also
   * provided and `viewEngine.catalogProvider` is omitted, a shared
   * `WowCatalogProvider` built from `wowClient` is injected automatically.
   */
  readonly viewEngine?: CreateViewEngineToolsOptions;
  /**
   * Options passed to `createWowClientTools` from `@ahoo-wang/wow-client/tools`.
   * When `viewEngine` is also provided, `includeCatalogTool` is disabled on the
   * client toolset so `catalog_discover` is exposed once through view-engine
   * with the shared `WowCatalogProvider`.
   */
  readonly wowClient?: CreateWowClientToolsOptions;
  /**
   * Optional custom tools appended at lowest deduplication priority
   * (`viewEngine > wowClient > extraTools`).
   */
  readonly extraTools?: readonly WowTool[];
}

function dedupeToolsByName(tools: readonly WowTool[]): readonly WowTool[] {
  const seen = new Set<string>();
  const result: WowTool[] = [];
  for (const tool of tools) {
    if (seen.has(tool.name)) continue;
    seen.add(tool.name);
    result.push(tool);
  }
  return result;
}

/**
 * Internal composition helper accepting the view-engine tool factory so
 * `compose.ts` and `index.ts` stay free of circular imports.
 */
export function composeWowToolsWith(
  options: ComposeWowToolsOptions,
  buildViewEngineTools: (
    opts: CreateViewEngineToolsOptions,
  ) => readonly WowTool[],
): readonly WowTool[] {
  const hasViewEngine = options.viewEngine !== undefined;
  const hasWowClient = options.wowClient !== undefined;

  let viewEngineTools: readonly WowTool[] = [];
  if (hasViewEngine && options.viewEngine) {
    const viewEngineOpts =
      hasWowClient &&
      options.wowClient &&
      options.viewEngine.catalogProvider === undefined
        ? {
            ...options.viewEngine,
            catalogProvider: createWowCatalogProvider(options.wowClient),
          }
        : options.viewEngine;
    viewEngineTools = buildViewEngineTools(viewEngineOpts);
  }

  let wowClientTools: readonly WowTool[] = [];
  if (hasWowClient && options.wowClient) {
    const wowClientOpts = hasViewEngine
      ? { ...options.wowClient, includeCatalogTool: false }
      : options.wowClient;
    wowClientTools = createWowClientTools(wowClientOpts);
  }

  return dedupeToolsByName([
    ...viewEngineTools,
    ...wowClientTools,
    ...(options.extraTools ?? []),
  ]);
}
