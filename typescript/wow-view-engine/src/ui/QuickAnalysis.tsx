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

import type { WowClientOptions } from '@ahoo-wang/wow-client';
import type { AnalysisViewConfig } from '../model/index.js';
import { retryableOpen } from '../react/useOpenView.js';
import { Skeleton } from './components/skeleton.js';
import { ViewSurface } from './kit/ViewSurface.js';
import { Unopenable } from './workbench/Unopenable.js';
import { EmbeddedView, type EmbeddedViewProps } from './EmbeddedView.js';
import { resolveEmbedColorMode } from './embed/options.js';
import { ScopeWaiting } from './embed/ScopeWaiting.js';
import {
  normalizeScopeFilter,
  unknownScopeFields,
  type QuickScopeFilter,
} from './embed/scopeFilter.js';
import {
  useQuickDataset,
  type QuickDatasetTarget,
} from './embed/useQuickDataset.js';

/**
 * Shared dataset props for L1 direct-embed components (`<QuickAnalysis />`,
 * `<QuickTable />`).
 */
export interface QuickDatasetProps extends Omit<
  EmbeddedViewProps,
  | 'engine'
  | 'instanceId'
  | 'scopeFilter'
  | 'withSearch'
  | 'withExport'
  | 'rowActions'
  | 'detail'
> {
  /** Shared fetcher used to query `/wow/dataset` (cached per fetcher) and the dataset itself. */
  fetcher: NonNullable<WowClientOptions['fetcher']>;
  /** Dataset name (`'context.dataset'`) or explicit `DatasetEntry`. */
  dataset: QuickDatasetTarget;
  /** Optional gateway / BFF prefix prepended to `/wow/dataset`. */
  basePath?: string;
  /** Optional custom heading title overriding the dataset's title. */
  title?: string;
  /**
   * Locked outer filter ANDed onto every query: accepts a full `FilterTree`, a
   * single `FilterLeaf`, or a plain `{ field: value }` equality map.
   */
  scopeFilter?: QuickScopeFilter | null;
}

/**
 * Props of {@link QuickAnalysis}: full-featured L1 direct-embed dataset
 * analysis chart/table with zero `ViewStore` and zero `instanceId`.
 */
export interface QuickAnalysisProps extends QuickDatasetProps {
  /** Optional custom analysis config overriding the synthesized default overview view. */
  config?: AnalysisViewConfig;
}

/**
 * Full-featured L1 direct-embed dataset analysis component:
 * requires only `fetcher` + `dataset` (zero `ViewStore`, zero `instanceId`),
 * uses a fetcher-scoped `/wow/dataset` cache preserving federated BFF paths,
 * synthesizes the default trend overview, and preserves full interactive
 * charts, table switching, sorting, zoom, drill follow-ups, and boundary UI
 * states (`access` info strip, `403` neutral lock, `409` clock + retry).
 */
export function QuickAnalysis({
  fetcher,
  dataset,
  basePath,
  title,
  config,
  scopeFilter,
  interaction = 'interactive',
  openInWorkbench = false,
  ...rest
}: QuickAnalysisProps) {
  const quick = useQuickDataset({
    fetcher,
    dataset,
    basePath,
    kind: 'analysis',
    title,
    config,
  });
  const surfaceMode = resolveEmbedColorMode(rest.colorMode);
  const unknown = unknownScopeFields(scopeFilter);

  if (quick.status === 'loading' || (quick.engine && unknown.length > 0)) {
    return (
      <ViewSurface
        colorMode={surfaceMode}
        preset={rest.preset}
        density={rest.density}
        tokens={rest.tokens}
        messages={rest.messages}
        locale={rest.locale}
        className={rest.className}
        data-embed-size={rest.size ?? 'content'}
        data-kind="analysis"
      >
        {quick.engine && unknown.length > 0 ? (
          <ScopeWaiting engine={quick.engine} fields={unknown} />
        ) : (
          <div data-slot="embed-opening" aria-busy="true">
            <Skeleton aria-hidden="true" className="fve:h-24 fve:w-full" />
          </div>
        )}
      </ViewSurface>
    );
  }

  if (quick.status === 'error' || !quick.engine || !quick.instanceId) {
    return (
      <ViewSurface
        colorMode={surfaceMode}
        preset={rest.preset}
        density={rest.density}
        tokens={rest.tokens}
        messages={rest.messages}
        locale={rest.locale}
        className={rest.className}
        data-embed-size={rest.size ?? 'content'}
        data-kind="analysis"
      >
        {quick.error && (
          <Unopenable
            issue={quick.error}
            onRetry={retryableOpen(quick.error) ? quick.retry : undefined}
          />
        )}
      </ViewSurface>
    );
  }

  return (
    <EmbeddedView
      {...rest}
      scopeFilter={normalizeScopeFilter(scopeFilter)}
      engine={quick.engine}
      instanceId={quick.instanceId}
      interaction={interaction}
      openInWorkbench={openInWorkbench}
    />
  );
}
