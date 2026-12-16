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
  useEffect,
  useMemo,
  useState,
  useSyncExternalStore,
  type MouseEvent,
} from 'react';
import type { Meta, StoryObj } from '@storybook/react-vite';
import { useDatasets } from '@ahoo-wang/wow-view-engine/react';
import {
  DashboardWorkbench,
  DataWorkbench,
  DatasetWorkbench,
  ViewHost,
  bind,
  datasetBindings,
  useViewNavigation,
  zhCN,
} from '@ahoo-wang/wow-view-engine/ui';
import { Badge } from '@/ui/components/badge';
import { Button } from '@/ui/components/button';
import { AppShell } from '../shared/AppShell.js';
import { HOST_LANGUAGE } from './fixtures.js';
import { useMemoryRouter } from './integration/memoryRouter.js';
import {
  CROSS_DATASET_BOARD_ID,
  createDiscoverySession,
  createMultiCatalogSession,
  createWordingSession,
  type MultiCatalogSession,
} from './dataset/datasetRuntime.js';
import type { WireRequestLog } from './dataset/fakeDatasetFetch.js';
import { DATASET_IDS } from './dataset/sampleData.js';
import '@ahoo-wang/wow-view-engine/styles.css';
import sceneSource from './DatasetIntegration.stories.tsx?raw';
import { hostSource } from './hostSource.js';

/** Formats the latest HTTP wire call for the host activity strip. */
function formatWireCall(entry: WireRequestLog | undefined): string {
  if (!entry) return '等待首次目录发现…';
  const kind = entry.kind ? ` [${entry.kind}]` : '';
  return `${entry.method} ${entry.path}${kind} → ${entry.status}`;
}

/**
 * Story 1: `DatasetClient` → `datasetCatalogOf` → `DatasetResources` →
 * `useDatasets` → `DatasetWorkbench`, with zero hand-written `defineView`.
 */
function DiscoveryScene() {
  const [session] = useState(createDiscoverySession);
  useEffect(() => () => session.dispose(), [session]);
  const served = useDatasets(session.resources);
  const requests = useSyncExternalStore(
    session.server.subscribe,
    session.server.getRequests,
  );
  const [activeDataset, setActiveDataset] = useState<string | null>(null);
  const currentId = activeDataset ?? served.datasets[0]?.id ?? null;
  const pagingMode =
    currentId === DATASET_IDS.SHIPMENTS
      ? '游标分页（cursor）'
      : '页码分页（paged）';
  const latest = requests.at(-1);

  return (
    <div className="fve-tokens host:flex host:h-full host:min-h-0 host:min-w-0 host:flex-col">
      <section
        aria-label="数据集目录与链路状态"
        data-slot="dataset-wire-strip"
        className="host:border-border host:bg-card host:text-foreground host:flex host:flex-wrap host:items-center host:justify-between host:gap-2 host:border-b host:px-3 host:py-2 host:text-xs"
      >
        <div className="host:flex host:min-w-0 host:flex-wrap host:items-center host:gap-2">
          <Badge variant="secondary" data-slot="dataset-count">
            已自动发现 {served.datasets.length} 个数据集
          </Badge>
          {currentId && (
            <Badge variant="outline" data-slot="dataset-paging-mode">
              {pagingMode}
            </Badge>
          )}
          {currentId === DATASET_IDS.SALES && (
            <span
              data-slot="dataset-sensitivity-hint"
              className="host:text-muted-foreground"
            >
              敏感字段约束：手机号（DISPLAY，禁聚合）/
              采购成本秘钥（CONFIDENTIAL，禁筛选排序聚合）
            </span>
          )}
        </div>
        <div className="host:text-muted-foreground host:flex host:min-w-0 host:flex-wrap host:items-center host:gap-2">
          <span data-slot="dataset-wire-count">
            协议请求 {requests.length} 次
          </span>
          <code
            data-slot="dataset-wire-latest"
            className="host:text-foreground host:max-w-full host:truncate host:font-mono"
          >
            {formatWireCall(latest)}
          </code>
        </div>
      </section>
      <div className="host:flex host:min-h-0 host:min-w-0 host:flex-1 host:flex-col">
        <DatasetWorkbench
          engine={session.engine}
          datasets={served}
          datasetId={activeDataset}
          defaultView="dataset"
          onDatasetChange={setActiveDataset}
          {...HOST_LANGUAGE}
        />
      </div>
    </div>
  );
}

/**
 * Story 2: Two-layer governance — host code `DatasetCatalog.overrides`
 * layered beneath a tenant `DatasetWordingStore`, editable live inside
 * **管理视图 → 措辞** (`DatasetWordingForm`) when `editDatasetWording` is on.
 */
function WordingScene() {
  const [session] = useState(() => createWordingSession());
  useEffect(() => () => session.dispose(), [session]);
  const served = useDatasets(session.resources);
  const storedWordings = useSyncExternalStore(
    session.wordingStore.subscribe,
    session.wordingStore.snapshot,
  );
  const [activeDataset, setActiveDataset] = useState<string | null>(null);
  const currentId =
    activeDataset ?? served.datasets[0]?.id ?? DATASET_IDS.SALES;
  const stored = storedWordings.get(currentId);
  const revision = stored?.revision ?? '0';

  return (
    <div className="fve-tokens host:flex host:h-full host:min-h-0 host:min-w-0 host:flex-col">
      <section
        aria-label="两层措辞与治理状态"
        data-slot="dataset-wording-strip"
        className="host:border-border host:bg-card host:text-foreground host:flex host:flex-wrap host:items-center host:justify-between host:gap-2 host:border-b host:px-3 host:py-2 host:text-xs"
      >
        <div className="host:flex host:min-w-0 host:flex-wrap host:items-center host:gap-2">
          <Badge variant="secondary">
            层 1 · 宿主 overrides（隐藏 tenant_id）
          </Badge>
          <Badge variant="outline" data-slot="wording-revision">
            层 2 · 租户措辞存储 v{revision}
          </Badge>
        </div>
        <p className="host:text-muted-foreground host:m-0">
          打开左侧「管理视图」→
          切到「措辞」页签，在线修改标题、记录称呼与字段名称／顺序／显隐。
        </p>
      </section>
      <div className="host:flex host:min-h-0 host:min-w-0 host:flex-1 host:flex-col">
        <DatasetWorkbench
          engine={session.engine}
          datasets={served}
          datasetId={activeDataset}
          defaultView="dataset"
          onDatasetChange={setActiveDataset}
          defaultSidebarOpen
          {...HOST_LANGUAGE}
        />
      </div>
    </div>
  );
}

/** Where a dataset's workbench lives in the multi-catalog host's router. */
function datasetRoute(datasetId: string, view: string | null): string {
  const params = new URLSearchParams({ dataset: datasetId });
  if (view !== null) params.set('view', view);
  return `/rows?${params}`;
}

/** Where the cross-dataset dashboard lives in the host's router. */
function boardRoute(view: string | null): string {
  return view === null ? '/boards' : `/boards?${new URLSearchParams({ view })}`;
}

/**
 * Host navigation bar & workspace switcher for Story 3: renders links from
 * `useViewNavigation()`, surfaces cross-catalog duplicate notices, and lets
 * the user toggle `marketing.campaigns` on/off with live `refresh()`.
 */
function CrossDatasetShell({
  session,
  go,
  pathname,
  search,
  refreshDatasets,
  loading,
}: {
  session: MultiCatalogSession;
  go(path: string): void;
  pathname: string;
  search: string;
  refreshDatasets(): void;
  loading: boolean;
}) {
  const places = useViewNavigation();
  const duplicates = useSyncExternalStore(
    session.subscribe,
    session.getDuplicates,
  );
  const campaignsEnabled = useSyncExternalStore(
    session.subscribe,
    session.isDynamicCampaignsEnabled,
  );
  const requests = useSyncExternalStore(session.subscribe, session.getRequests);
  const params = new URLSearchParams(search);
  const activeDataset = params.get('dataset');
  const activeBoard = pathname === '/boards';

  const follow = (path: string) => (event: MouseEvent) => {
    event.preventDefault();
    go(path);
  };

  const toggleCampaigns = () => {
    const next = !campaignsEnabled;
    session.setDynamicCampaignsEnabled(next);
    if (!next && activeDataset === DATASET_IDS.CAMPAIGNS) {
      go(boardRoute(session.boardInstanceId));
    }
    refreshDatasets();
  };

  return (
    <div className="fve-tokens host:flex host:h-full host:min-h-0 host:min-w-0 host:flex-col">
      <div
        data-slot="multi-catalog-bar"
        className="host:border-border host:bg-card host:text-foreground host:flex host:flex-wrap host:items-center host:justify-between host:gap-2 host:border-b host:px-3 host:py-2 host:text-xs"
      >
        <nav
          aria-label="跨数据集导航"
          className="host:flex host:min-w-0 host:flex-wrap host:items-center host:gap-1"
        >
          {places.map(place => (
            <a
              key={place.id}
              href={place.path}
              aria-current={place.current ? 'page' : undefined}
              onClick={follow(place.path)}
              className={
                place.current
                  ? 'host:border-border host:bg-background host:text-foreground host:rounded-md host:border host:px-2.5 host:py-1 host:font-semibold host:no-underline'
                  : 'host:text-muted-foreground host:rounded-md host:px-2.5 host:py-1 host:no-underline'
              }
            >
              {place.title}
            </a>
          ))}
        </nav>

        <div className="host:flex host:min-w-0 host:flex-wrap host:items-center host:gap-2">
          {duplicates.length > 0 && (
            <Badge variant="outline" data-slot="duplicate-notice">
              重复跳过：
              {duplicates.map(item => item.id).join('、')}（目录 0 优先）
            </Badge>
          )}
          <span
            data-slot="multi-catalog-wire-count"
            className="host:text-muted-foreground"
          >
            跨目录请求 {requests.length} 次
          </span>
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={loading}
            onClick={toggleCampaigns}
          >
            {campaignsEnabled
              ? '下线 marketing.campaigns 并刷新'
              : '上线 marketing.campaigns 并刷新'}
          </Button>
        </div>
      </div>

      <div className="host:flex host:min-h-0 host:min-w-0 host:flex-1 host:flex-col">
        {activeBoard || !activeDataset ? (
          <DashboardWorkbench definitionId={CROSS_DATASET_BOARD_ID} />
        ) : (
          <DataWorkbench key={activeDataset} definitionId={activeDataset} />
        )}
      </div>
    </div>
  );
}

/**
 * Story 3: Two independent Wow dataset catalogs (`commerce` & `finance`)
 * driving one `ViewEngine`, a cross-dataset `DashboardWorkbench`, and
 * `datasetBindings` + `useViewNavigation()` drill-down into any dataset.
 */
function CrossDatasetScene() {
  const [session] = useState(createMultiCatalogSession);
  useEffect(() => () => session.dispose(), [session]);
  const served = useDatasets(session.resources);
  const router = useMemoryRouter(boardRoute(session.boardInstanceId));
  const bindings = useMemo(
    () => [
      bind(session.boardDefinitionId, { route: boardRoute }),
      ...datasetBindings(served.datasets, {
        route: (dataset, view) => datasetRoute(dataset.id, view),
      }),
    ],
    [session.boardDefinitionId, served.datasets],
  );

  return (
    <ViewHost
      engine={session.engine}
      router={router}
      locale="zh-CN"
      messages={zhCN}
      bindings={bindings}
      colorMode="host"
    >
      <CrossDatasetShell
        session={session}
        go={router.go}
        pathname={router.location.pathname}
        search={router.location.search}
        refreshDatasets={served.refresh}
        loading={served.status === 'loading'}
      />
    </ViewHost>
  );
}

/**
 * Story 4: Standalone `DatasetWorkbench` Data Plaza + searchable Switcher under
 * `<ViewHost locale="zh-CN">` (without passing `messages={zhCN}`), verifying
 * 100% Chinese localization, zero developer IDs, and non-overlapping popover layout.
 */
function PlazaWorkbenchScene() {
  const [session] = useState(() => createDiscoverySession());
  useEffect(() => () => session.dispose(), [session]);
  const served = useDatasets(session.resources);
  return (
    <ViewHost engine={session.engine} locale="zh-CN">
      <div className="host:flex host:h-full host:min-h-0 host:min-w-0 host:flex-col">
        <DatasetWorkbench datasets={served} />
      </div>
    </ViewHost>
  );
}

/**
 * Story 5: `<ViewHost height="auto" locale="zh-CN">` wrapping `<DatasetWorkbench />`
 * inside a flex-column page container (matching admin consoles), verifying the
 * table keeps a generous readable height instead of collapsing to ~4 rows.
 */
function AutoHeightWorkbenchScene() {
  const [session] = useState(() => createDiscoverySession());
  useEffect(() => () => session.dispose(), [session]);
  const served = useDatasets(session.resources);
  return (
    <div className="host:flex host:min-h-0 host:flex-1 host:flex-col">
      <ViewHost engine={session.engine} height="auto" locale="zh-CN">
        <DatasetWorkbench datasets={served} defaultView="dataset" />
      </ViewHost>
    </div>
  );
}

type Scene =
  'discovery' | 'wording' | 'cross-dataset' | 'plaza' | 'auto-height';

function DatasetIntegrationDemo({ scene }: { scene: Scene }) {
  if (scene === 'wording') return <WordingScene />;
  if (scene === 'cross-dataset') return <CrossDatasetScene />;
  if (scene === 'plaza') return <PlazaWorkbenchScene />;
  if (scene === 'auto-height') return <AutoHeightWorkbenchScene />;
  return <DiscoveryScene />;
}

const FIXTURE =
  'Wow 10 数据集路由（内存 Fetcher）· ordering.sales / fulfillment.shipments / finance.settlements';

const description = `**能力 · 视图引擎 × 数据集集成**

Wow 10 的数据集（Dataset）与视图引擎零适配直连：\`DatasetClient\` 读目录（\`GET /wow/dataset\`）与能力描述（\`GET /wow/dataset/{context}/{dataset}/query\`，带 \`ETag\` / \`304\`），\`datasetCatalogOf\` 把它接进 \`DatasetResources\`，引擎在运行时用 \`defineDataset\` 自动派生视图定义，无需手写 \`defineView\`。

- **数据源**：${FIXTURE}。所有查询均经 \`DatasetClient\` 走真实的 Wow 10 HTTP 路由形状，不改全局 \`fetch\`。
- **自动发现与数据集工作台**：零 \`defineView\` 自动发现三张数据集；\`ordering.sales\` 展示页码分页与敏感字段收窄（\`DISPLAY\` 禁聚合、\`CONFIDENTIAL\` 禁筛选／排序／聚合），\`fulfillment.shipments\` 自动切到游标分页（\`CURSOR\`）。
- **两层措辞与字段治理**：叠加宿主代码层 \`DatasetCatalog.overrides\`（隐藏内部 \`tenant_id\`、预设中文字段与汇总）与租户持久化层 \`DatasetWordingStore\`，开启 \`editDatasetWording: true\` 后在「管理视图 → 措辞」在线修改并实时生效。
- **多目录与跨数据集仪表盘**：两个独立目录（\`commerce\` 与 \`finance\`）共享同一 \`ViewEngine\`，展示跨目录重复检测（\`duplicates\`，目录 0 优先）、动态上下线 \`marketing.campaigns\` 并刷新、仪表盘面板在数据集异步注册后经 \`retryReferences\` 自动唤醒，以及经 \`datasetBindings\` + \`useViewNavigation\` 从看板下钻到数据集工作台并返回。`;

/** What 「Show code」 shows on this page (`hostSource.ts`). */
const HOST_CODE = hostSource(['DatasetIntegration.stories.tsx', sceneSource]);

const meta = {
  title: 'View Engine/能力/数据集集成',
  component: DatasetIntegrationDemo,
  parameters: {
    layout: 'fullscreen',
    docs: {
      description: { component: description },
      source: { code: HOST_CODE, language: 'tsx' },
    },
  },
  decorators: [
    Story => (
      <AppShell service={{ fixture: FIXTURE }}>
        <Story />
      </AppShell>
    ),
  ],
  args: { scene: 'discovery' },
  argTypes: { scene: { table: { disable: true } } },
} satisfies Meta<typeof DatasetIntegrationDemo>;

export default meta;

type Story = StoryObj<typeof meta>;

/**
 * 零 `defineView` 自动发现：`DatasetClient` → `datasetCatalogOf` →
 * `DatasetResources` → `useDatasets` → `DatasetWorkbench`。
 */
export const DatasetDiscovery: Story = {
  name: '自动发现与数据集工作台',
  args: { scene: 'discovery' },
};

/**
 * 两层治理：宿主 `overrides` + 租户 `DatasetWordingStore` +
 * 「管理视图 → 措辞」在线编辑。
 */
export const WordingAndOverrides: Story = {
  name: '两层措辞与字段治理',
  args: { scene: 'wording' },
};

/**
 * 多目录联邦（含重复检测与动态上下线）+ 跨数据集仪表盘 +
 * `datasetBindings` / `useViewNavigation` 双向导航。
 */
export const CrossDatasetDashboard: Story = {
  name: '多目录与跨数据集仪表盘',
  args: { scene: 'cross-dataset' },
};

/**
 * 独立工作台数据广场与可搜索切换器：仅设 `locale="zh-CN"` 即自动全中文、零技术 ID。
 */
export const DatasetPlazaWorkbench: Story = {
  name: '数据广场与工作台切换器',
  args: { scene: 'plaza' },
};

/**
 * `ViewHost height="auto"` 下的工作台布局：表格保持充足可读高度，不塌陷为 4 行。
 */
export const AutoHeightDatasetWorkbench: Story = {
  name: '自适应高度数据集工作台',
  args: { scene: 'auto-height' },
};
