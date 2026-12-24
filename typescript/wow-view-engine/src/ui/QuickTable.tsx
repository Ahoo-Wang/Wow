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
import type { RecordDetailOptions } from './workbench/RecordParts.js';
import type { QuickDatasetProps } from './QuickAnalysis.js';
import { QuickDataset } from './QuickDataset.js';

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
  withSearch = true,
  withExport = true,
  detail = true,
  ...rest
}: QuickTableProps) {
  return (
    <QuickDataset
      {...rest}
      kind="record"
      withSearch={withSearch}
      withExport={withExport}
      detail={detail}
    />
  );
}
