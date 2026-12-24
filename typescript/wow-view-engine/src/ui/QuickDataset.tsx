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
  listParam,
  type AnalysisViewConfig,
  type RecordViewConfig,
} from '../model/index.js';
import { retryableOpen } from '../react/useOpenView.js';
import { Skeleton } from './components/skeleton.js';
import { useViewMessages } from './kit/MessagesProvider.js';
import { StatusStrip } from './kit/StatusStrip.js';
import { ViewSurface } from './kit/ViewSurface.js';
import { Unopenable } from './workbench/Unopenable.js';
import {
  EmbeddedViewWithNotice,
  type EmbeddedViewProps,
} from './EmbeddedView.js';
import type { QuickDatasetProps } from './QuickAnalysis.js';
import { resolveEmbedColorMode } from './embed/options.js';
import { ScopeWaiting } from './embed/ScopeWaiting.js';
import {
  normalizeScopeFilter,
  unknownScopeFields,
} from './embed/scopeFilter.js';
import { useQuickDataset } from './embed/useQuickDataset.js';

type QuickDatasetBodyProps = QuickDatasetProps &
  Pick<
    EmbeddedViewProps,
    'withSearch' | 'withExport' | 'detail' | 'rowActions'
  > & {
    kind: 'record' | 'analysis';
    config?: RecordViewConfig | AnalysisViewConfig;
  };

/** Shared L1 direct-embed shell backing {@link QuickTable} and {@link QuickAnalysis}. */
export function QuickDataset({
  kind,
  fetcher,
  dataset,
  basePath,
  title,
  config,
  scopeFilter,
  interaction = 'interactive',
  openInWorkbench = false,
  ...rest
}: QuickDatasetBodyProps) {
  const quick = useQuickDataset({
    fetcher,
    dataset,
    basePath,
    kind,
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
        data-kind={kind}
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
        data-kind={kind}
      >
        {quick.missing.length > 0 && (
          <DatasetMissingNotice missing={quick.missing} />
        )}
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
    <EmbeddedViewWithNotice
      props={{
        ...rest,
        scopeFilter: normalizeScopeFilter(scopeFilter),
        engine: quick.engine,
        instanceId: quick.instanceId,
        interaction,
        openInWorkbench,
      }}
      notice={
        quick.missing.length > 0 ? (
          <DatasetMissingNotice missing={quick.missing} />
        ) : undefined
      }
    />
  );
}

/** Warning strip naming upstreams that gave no listing when this dataset opened (#10822). */
function DatasetMissingNotice({ missing }: { missing: readonly string[] }) {
  const messages = useViewMessages();
  return (
    <StatusStrip
      tone="warning"
      slot="dataset-missing-strip"
      title={messages.label('label.dataset.resolved-with-missing', {
        services: listParam(missing),
      })}
    />
  );
}
