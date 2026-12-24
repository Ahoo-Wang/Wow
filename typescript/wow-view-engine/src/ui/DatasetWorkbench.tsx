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

import { cn } from 'cn';
import {
  ArrowLeftIcon,
  BookOpenIcon,
  DatabaseIcon,
  RefreshCwIcon,
} from 'lucide-react';
import { useEffect, useState } from 'react';
import { useEngine } from '../react/engineContext.js';
import { useSurfaceHost } from '../react/surfaceHost.js';
import type { DatasetsState } from '../react/useDatasets.js';
import { Button } from './components/button.js';
import {
  Empty,
  EmptyDescription,
  EmptyHeader,
  EmptyMedia,
  EmptyTitle,
} from './components/empty.js';
import { Spinner } from './components/spinner.js';
import { DataWorkbench, type DataWorkbenchProps } from './DataWorkbench.js';
import { DatasetPlaza } from './DatasetPlaza.js';
import { StartingWords, useViewMessages } from './kit/MessagesProvider.js';
import { StatusStrip } from './kit/StatusStrip.js';
import { ViewSurface } from './kit/ViewSurface.js';
import { DatasetFieldGuide } from './workbench/DatasetFieldGuide.js';
import {
  DatasetLeaveContext,
  useDatasetLeaveGate,
} from './workbench/datasetLeave.js';
import {
  DatasetReadAlerts,
  missingServices,
} from './workbench/DatasetReadAlerts.js';
import {
  DatasetSwitcher,
  datasetDefinitionOf,
} from './workbench/DatasetSwitcher.js';

/**
 * Initial surface shown by {@link DatasetWorkbench} when multiple datasets exist and none is explicitly selected.
 */
export type DatasetWorkbenchDefaultView = 'plaza' | 'dataset';

/**
 * A standalone dataset view's props: the datasets served, which one is
 * open, and what `DataWorkbench` takes for it.
 */
export interface DatasetWorkbenchProps extends Omit<
  DataWorkbenchProps,
  'definitionId'
> {
  /**
   * The datasets served, as `useDatasets` reads them: lists them, says while
   * they are read, why the last read failed and whose datasets it misses, and
   * offers `refresh`, so a dataset published since appears without a reload.
   */
  datasets: DatasetsState;
  /**
   * Which dataset is open, by its definition id, as `value` is on an input:
   * left out, the workbench owns selection itself; given (`null` for none),
   * a host's route is in charge.
   */
  datasetId?: string | null;
  /** Told which dataset the reader picked, so a host can write it into its route. */
  onDatasetChange?(id: string): void;
  /**
   * Initial view when multiple datasets are served and no `datasetId` is
   * active: `'plaza'` (default) opens the Data Plaza discovery grid first;
   * `'dataset'` opens straight into the first dataset's workbench.
   */
  defaultView?: DatasetWorkbenchDefaultView;
  /** Called when the reader clicks "Data Plaza" to leave the active dataset. */
  onBackToPlaza?(): void;
  /** `localStorage` key used for Data Plaza favorites persistence. */
  favoritesStorageKey?: string;
  /**
   * Optional human-readable display labels for dataset tags (topic pills, card
   * badges, and switcher groups), keyed by raw tag name.
   */
  tagLabels?: Readonly<Record<string, string>>;
  /**
   * Optional raw tag names hidden from Data Plaza topic pills, card badges, and
   * switcher groups (for example a catch-all routing tag like `'insights'`).
   */
  hiddenTags?: readonly string[];
  /** Classes of the root, for the host's layout. */
  className?: string;
}

/**
 * The standalone dataset view: pairs the Data Plaza discovery grid with a
 * compact searchable dataset switcher over `DataWorkbench`. When multiple
 * datasets are served and none is selected, opens on `<DatasetPlaza />`;
 * single-dataset hosts or URL-selected datasets open directly into analysis.
 */
export function DatasetWorkbench(input: DatasetWorkbenchProps) {
  const hostedEngine = useEngine(input.engine);
  useSyncDatasetsToSurfaceHost(input.datasets);
  return (
    <StartingWords engine={hostedEngine}>
      <DatasetWorkbenchSurface {...input} engine={hostedEngine} />
    </StartingWords>
  );
}

function useSyncDatasetsToSurfaceHost({
  datasets,
  missing,
}: DatasetsState): void {
  const surfaceHost = useSurfaceHost();
  useEffect(() => {
    if (!surfaceHost) return;
    const services = missingServices(missing);
    surfaceHost.setHostContext({
      listDatasets: () =>
        Promise.resolve({
          datasets: datasets.map(item => ({
            id: item.id,
            title: item.entry.title ?? item.id,
            ...(item.entry.tags ? { tags: item.entry.tags } : {}),
            ...(item.entry.description
              ? { description: item.entry.description }
              : {}),
          })),
          ...(services.length > 0 ? { missing: services } : {}),
        }),
    });
    return () => {
      surfaceHost.setHostContext({ listDatasets: undefined });
    };
  }, [surfaceHost, datasets, missing]);
}

function DatasetWorkbenchSurface({
  datasets: served,
  datasetId,
  onDatasetChange,
  defaultView = 'plaza',
  onBackToPlaza,
  favoritesStorageKey,
  tagLabels,
  hiddenTags,
  className,
  ...workbench
}: DatasetWorkbenchProps) {
  const { datasets, error, refresh } = served;
  const loading = served.status === 'loading';
  const messages = useViewMessages(workbench.messages, workbench.locale);
  const [own, setOwn] = useState<string | null>(null);
  const [inPlaza, setInPlaza] = useState<boolean>(false);
  const [dismissedId, setDismissedId] = useState<string | null>(null);
  const [prevDatasetId, setPrevDatasetId] = useState(datasetId);
  const [guideOpen, setGuideOpen] = useState(false);

  if (datasetId !== prevDatasetId) {
    setPrevDatasetId(datasetId);
    setDismissedId(null);
  }

  const controlled = datasetId !== undefined;
  const asked = controlled ? datasetId : own;
  const matched = asked ? datasets.find(({ id }) => id === asked) : undefined;
  const missingId = missingDatasetId(datasetId, loading, error, matched);
  const multi = datasets.length > 1;

  // Decide whether to render Data Plaza or open a dataset directly:
  // - Explicit valid datasetId opens that dataset (unless the user navigated back to Plaza).
  // - Single dataset opens directly without an extra Plaza step.
  // - Multiple datasets with no valid active dataset open Plaza when defaultView === 'plaza'.
  const showPlaza =
    multi &&
    ((defaultView === 'plaza' && !matched) ||
      (!controlled && inPlaza) ||
      (controlled && matched !== undefined && dismissedId === matched.id));

  const open = showPlaza ? null : (matched?.id ?? datasets[0]?.id ?? null);
  const activeDataset = open
    ? (datasets.find(item => item.id === open) ?? null)
    : null;

  const leaveGate = useDatasetLeaveGate();

  const commitPick = (id: string) => {
    if (!controlled) setOwn(id);
    setInPlaza(false);
    setDismissedId(null);
    setGuideOpen(false);
    onDatasetChange?.(id);
  };

  const pick = (id: string) => {
    if (showPlaza || id === open) {
      commitPick(id);
      return;
    }
    leaveGate.request(() => commitPick(id));
  };

  const backToPlaza = () => {
    leaveGate.request(() => {
      setGuideOpen(false);
      if (!controlled) {
        setOwn(null);
        setInPlaza(true);
      } else if (matched) {
        setDismissedId(matched.id);
      }
      onBackToPlaza?.();
    });
  };

  if (showPlaza) {
    return (
      <div
        data-slot="dataset-workbench"
        className={cn(
          'fve:flex fve:min-h-0 fve:flex-1 fve:flex-col',
          className,
        )}
      >
        <DatasetNotFound
          id={missingId}
          messages={messages}
          surface={workbench}
        />
        <DatasetPlaza
          datasets={served}
          engine={workbench.engine}
          onSelect={pick}
          favoritesStorageKey={favoritesStorageKey}
          tagLabels={tagLabels}
          hiddenTags={hiddenTags}
          colorMode={workbench.colorMode}
          preset={workbench.preset}
          density={workbench.density}
          tokens={workbench.tokens}
          messages={workbench.messages}
          locale={workbench.locale}
        />
      </div>
    );
  }

  return (
    <div
      data-slot="dataset-workbench"
      className={cn('fve:flex fve:min-h-0 fve:flex-1 fve:flex-col', className)}
    >
      <ViewSurface
        engine={workbench.engine}
        colorMode={workbench.colorMode}
        preset={workbench.preset}
        density={workbench.density}
        tokens={workbench.tokens}
        messages={workbench.messages}
        locale={workbench.locale}
        className="fve:shrink-0"
      >
        <div
          data-slot="dataset-workbench-bar"
          className="fve:flex fve:flex-wrap fve:items-center fve:justify-between fve:gap-2 fve:border-b fve:px-3 fve:py-1.5"
        >
          <div className="fve:flex fve:min-w-0 fve:items-center fve:gap-2">
            {multi && (
              <Button
                type="button"
                variant="ghost"
                size="sm"
                onClick={backToPlaza}
                data-slot="dataset-back-to-plaza"
              >
                <ArrowLeftIcon data-icon="inline-start" aria-hidden="true" />
                {messages.label('label.dataset.plaza.back')}
              </Button>
            )}
            <DatasetSwitcher
              datasets={datasets}
              value={open}
              engine={workbench.engine}
              loading={loading}
              tagLabels={tagLabels}
              hiddenTags={hiddenTags}
              onSelect={pick}
              onRefresh={refresh}
            />
            {loading && (
              <Spinner aria-label={messages.label('label.dataset.loading')} />
            )}
          </div>

          <div className="fve:flex fve:items-center fve:gap-1">
            {activeDataset && (
              <Button
                type="button"
                variant="ghost"
                size="sm"
                onClick={() => setGuideOpen(true)}
                data-slot="dataset-open-guide"
              >
                <BookOpenIcon data-icon="inline-start" aria-hidden="true" />
                {messages.label('label.dataset.plaza.guide')}
              </Button>
            )}
            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              aria-label={messages.label('label.dataset.refresh')}
              title={messages.label('label.dataset.refresh')}
              disabled={loading}
              onClick={refresh}
            >
              <RefreshCwIcon aria-hidden="true" />
            </Button>
          </div>
        </div>
        {/* Said above whatever was read before, which stays open. */}
        <DatasetReadAlerts
          served={served}
          messages={messages}
          className="fve:px-3 fve:pt-2"
        />
        <DatasetNotFound id={missingId} messages={messages} />
        <DatasetFieldGuide
          dataset={guideOpen ? activeDataset : null}
          definition={
            activeDataset
              ? datasetDefinitionOf(workbench.engine, activeDataset.id)
              : undefined
          }
          onOpenChange={setGuideOpen}
        />
      </ViewSurface>
      {open === null ? (
        // Nothing read yet is not "none served": the failure above says why.
        loading || error ? null : (
          <DatasetEmptySurface workbench={workbench} messages={messages} />
        )
      ) : (
        // Another dataset is another workbench: its views, its sidebar.
        <div className="fve:flex fve:min-h-0 fve:flex-1 fve:flex-col">
          <DatasetLeaveContext.Provider value={leaveGate.register}>
            <DataWorkbench key={open} {...workbench} definitionId={open} />
          </DatasetLeaveContext.Provider>
        </div>
      )}
    </div>
  );
}

function missingDatasetId(
  datasetId: string | null | undefined,
  loading: boolean,
  error: unknown,
  matched: unknown,
): string | null {
  return datasetId && !loading && !error && !matched ? datasetId : null;
}

function DatasetNotFound({
  id,
  messages,
  surface,
}: {
  id: string | null;
  messages: ReturnType<typeof useViewMessages>;
  surface?: Omit<DataWorkbenchProps, 'definitionId'>;
}) {
  if (!id) return null;
  const strip = (
    <div className="fve:px-3 fve:pt-2">
      <StatusStrip
        tone="warning"
        slot="dataset-not-found"
        title={messages.label('view.definition.not-found', { id })}
      />
    </div>
  );
  return surface ? (
    <ViewSurface
      engine={surface.engine}
      colorMode={surface.colorMode}
      preset={surface.preset}
      density={surface.density}
      tokens={surface.tokens}
      messages={surface.messages}
      locale={surface.locale}
      className="fve:shrink-0"
    >
      {strip}
    </ViewSurface>
  ) : (
    strip
  );
}

function DatasetEmptySurface({
  workbench,
  messages,
}: {
  workbench: Omit<DataWorkbenchProps, 'definitionId'>;
  messages: ReturnType<typeof useViewMessages>;
}) {
  return (
    <ViewSurface
      engine={workbench.engine}
      colorMode={workbench.colorMode}
      preset={workbench.preset}
      messages={workbench.messages}
      locale={workbench.locale}
    >
      <Empty data-slot="dataset-empty">
        <EmptyHeader>
          <EmptyMedia variant="icon">
            <DatabaseIcon aria-hidden="true" />
          </EmptyMedia>
          <EmptyTitle>{messages.label('label.dataset.none')}</EmptyTitle>
          <EmptyDescription>
            {messages.label('label.dataset.none-hint')}
          </EmptyDescription>
        </EmptyHeader>
      </Empty>
    </ViewSurface>
  );
}
