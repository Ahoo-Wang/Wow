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
import type { EmbeddedViewProps } from './EmbeddedView.js';
import { QuickDataset } from './QuickDataset.js';
import type { QuickScopeFilter } from './embed/scopeFilter.js';
import type { QuickDatasetTarget } from './embed/useQuickDataset.js';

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
export function QuickAnalysis({ ...props }: QuickAnalysisProps) {
  return <QuickDataset {...props} kind="analysis" />;
}
