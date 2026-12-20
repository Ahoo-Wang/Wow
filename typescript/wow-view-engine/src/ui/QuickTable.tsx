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

import type { ReactNode } from 'react';
import type { RecordViewConfig } from '../model/index.js';
import type { RecordRow } from '../record/index.js';
import { retryableOpen } from '../react/useOpenView.js';
import { Skeleton } from './components/skeleton.js';
import { ViewSurface } from './kit/ViewSurface.js';
import type { RecordDetailOptions } from './workbench/RecordParts.js';
import { Unopenable } from './workbench/Unopenable.js';
import { EmbeddedView } from './EmbeddedView.js';
import type { QuickDatasetProps } from './QuickAnalysis.js';
import { resolveEmbedColorMode } from './embed/options.js';
import { ScopeWaiting } from './embed/ScopeWaiting.js';
import {
  normalizeScopeFilter,
  unknownScopeFields,
} from './embed/scopeFilter.js';
import { useQuickDataset } from './embed/useQuickDataset.js';

/**
 * Props of {@link QuickTable}: full-featured L1 direct-embed dataset detail
 * table with zero `ViewStore` and zero `instanceId`.
 */
export interface QuickTableProps extends QuickDatasetProps {
  /** Optional custom record view config overriding the synthesized default detail view. */
  config?: RecordViewConfig;
  /** Shows the dataset's search box when the descriptor supports search (`true` by default). */
  withSearch?: boolean;
  /** Shows the CSV export button and row checkboxes (`true` by default). */
  withExport?: boolean;
  /** Enables the slide-over record detail drawer (`true` by default). */
  detail?: boolean | RecordDetailOptions;
  /** Optional custom per-row actions rendered in the table's action column. */
  rowActions?(row: RecordRow): ReactNode;
}

/**
 * Full-featured L1 direct-embed dataset table component:
 * requires only `fetcher` + `dataset` (zero `ViewStore`, zero `instanceId`),
 * resolves authoritative federated BFF `entry.path` via the fetcher-scoped
 * directory cache, synthesizes the default detail table folding technical
 * system columns, and keeps full sorting, paging, search, export, detail
 * drawer, row actions, and boundary UI states intact.
 */
export function QuickTable({
  fetcher,
  dataset,
  basePath,
  title,
  config,
  scopeFilter,
  interaction = 'interactive',
  openInWorkbench = false,
  withSearch = true,
  withExport = true,
  detail = true,
  rowActions,
  ...rest
}: QuickTableProps) {
  const quick = useQuickDataset({
    fetcher,
    dataset,
    basePath,
    kind: 'record',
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
        data-kind="record"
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
        data-kind="record"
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
      withSearch={withSearch}
      withExport={withExport}
      detail={detail}
      rowActions={rowActions}
    />
  );
}
