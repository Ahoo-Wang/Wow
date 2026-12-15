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

import { useEffect, useMemo, useState } from 'react';
import type { DatasetEntry } from '@ahoo-wang/wow-client';
import { ephemeralViewStore } from '@ahoo-wang/wow-view-engine';
import {
  DataWorkbench,
  ViewHost,
  createWowViewApp,
} from '@ahoo-wang/wow-view-engine/ui';
import { Badge } from '@/ui/components/badge';
import { Button } from '@/ui/components/button';
import {
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
} from '@/ui/components/card';
import { Input } from '@/ui/components/input';
import { HOST_LANGUAGE } from '../fixtures.js';
import { FakeInsightsServer } from './fakeInsightsServer.js';
import { RETAIL_DATASET_IDS, type RetailDatasetSeed } from './retailData.js';

const ALL_TOPIC = '全部主题';

/**
 * Scenario 1: 数据广场（发现与挑选宽表）
 *
 * Retail operations users browse published datasets by business topic, search
 * by keyword, inspect plain-language metric glossaries and update freshness,
 * star favorites, and launch directly into exploration.
 */
export function DataPlazaScene() {
  const [server] = useState(() => new FakeInsightsServer());
  const [app, setApp] = useState<ReturnType<typeof createWowViewApp> | null>(
    null,
  );
  const [entries, setEntries] = useState<readonly DatasetEntry[]>([]);
  const [selectedTopic, setSelectedTopic] = useState<string>(ALL_TOPIC);
  const [keyword, setKeyword] = useState('');
  const [onlyFavorites, setOnlyFavorites] = useState(false);
  const [favorites, setFavorites] = useState<readonly string[]>([
    RETAIL_DATASET_IDS.SALES_PANORAMA,
  ]);
  const [activeDatasetId, setActiveDatasetId] = useState<string | null>(null);

  useEffect(() => {
    let cancelled = false;
    const nextApp = createWowViewApp({
      fetcher: server.fetcher,
      datasets: true,
      store: ephemeralViewStore(),
      onIssue: () => {},
    });
    void (async () => {
      const [{ datasets }] = await Promise.all([
        server.datasetClient.list(),
        nextApp.ready(),
      ]);
      if (!cancelled) {
        setEntries(datasets);
        setApp(nextApp);
      }
    })();
    return () => {
      cancelled = true;
      nextApp.dispose();
    };
  }, [server]);

  const ready = app !== null;

  const topics = useMemo(() => {
    const seen = new Set<string>();
    for (const entry of entries) {
      for (const tag of entry.tags ?? []) seen.add(tag);
    }
    return [ALL_TOPIC, ...seen];
  }, [entries]);

  const visibleEntries = useMemo(() => {
    const query = keyword.trim().toLowerCase();
    return entries.filter(entry => {
      if (onlyFavorites && !favorites.includes(entry.name)) return false;
      if (
        selectedTopic !== ALL_TOPIC &&
        !(entry.tags ?? []).includes(selectedTopic)
      ) {
        return false;
      }
      if (!query) return true;
      const seed = server.getSeed(entry.name);
      const haystack = [
        entry.title ?? '',
        entry.description ?? '',
        ...(entry.tags ?? []),
        ...(seed?.metricGlossary ?? []),
      ]
        .join(' ')
        .toLowerCase();
      return haystack.includes(query);
    });
  }, [entries, favorites, keyword, onlyFavorites, selectedTopic, server]);

  const toggleFavorite = (id: string) => {
    setFavorites(prev =>
      prev.includes(id) ? prev.filter(item => item !== id) : [...prev, id],
    );
  };

  if (activeDatasetId && ready) {
    const activeSeed = server.getSeed(activeDatasetId);
    return (
      <div className="fve-tokens host:flex host:h-full host:min-h-0 host:min-w-0 host:flex-col">
        <div className="host:border-border host:bg-card host:flex host:flex-wrap host:items-center host:justify-between host:gap-2 host:border-b host:px-4 host:py-2.5">
          <div className="host:flex host:items-center host:gap-2">
            <Button
              variant="outline"
              size="sm"
              onClick={() => setActiveDatasetId(null)}
            >
              返回数据广场
            </Button>
            <span className="host:text-sm host:font-medium">
              {activeSeed?.title ?? activeDatasetId}
            </span>
            {activeSeed && (
              <Badge variant="secondary">{activeSeed.updatedLabel}</Badge>
            )}
          </div>
          {activeSeed && (
            <span className="host:text-muted-foreground host:text-xs">
              {activeSeed.scopeSummary}
            </span>
          )}
        </div>
        <div className="host:flex host:min-h-0 host:min-w-0 host:flex-1 host:flex-col">
          <ViewHost
            app={app}
            height="fill"
            rolePreset="analyst"
            {...HOST_LANGUAGE}
          >
            <DataWorkbench definitionId={activeDatasetId} {...HOST_LANGUAGE} />
          </ViewHost>
        </div>
      </div>
    );
  }

  return (
    <div
      data-slot="retail-data-plaza"
      className="fve-tokens host:bg-background host:text-foreground host:flex host:h-full host:min-h-0 host:flex-col host:gap-4 host:overflow-auto host:p-5"
    >
      <div className="host:flex host:flex-wrap host:items-end host:justify-between host:gap-3">
        <div>
          <h1 className="host:text-lg host:font-semibold">数据广场</h1>
          <p className="host:text-muted-foreground host:mt-1 host:text-xs">
            按业务主题挑选零售宽表，查看通俗指标口径与数据更新状态，一键开始探索分析
          </p>
        </div>
        <div className="host:flex host:items-center host:gap-2">
          <Input
            aria-label="搜索宽表"
            placeholder="搜索宽表名称、业务说明或指标口径"
            value={keyword}
            onChange={event => setKeyword(event.target.value)}
            className="host:w-64"
          />
          <Button
            variant={onlyFavorites ? 'default' : 'outline'}
            size="sm"
            aria-pressed={onlyFavorites}
            onClick={() => setOnlyFavorites(prev => !prev)}
          >
            仅看收藏（{favorites.length}）
          </Button>
        </div>
      </div>

      <div
        role="group"
        aria-label="业务主题筛选"
        className="host:flex host:flex-wrap host:items-center host:gap-2"
      >
        {topics.map(topic => (
          <Button
            key={topic}
            variant={selectedTopic === topic ? 'default' : 'outline'}
            size="sm"
            aria-pressed={selectedTopic === topic}
            onClick={() => setSelectedTopic(topic)}
          >
            {topic}
          </Button>
        ))}
      </div>

      {visibleEntries.length === 0 ? (
        <div
          data-slot="plaza-empty"
          className="host:border-border host:text-muted-foreground host:rounded-lg host:border host:border-dashed host:p-8 host:text-center host:text-sm"
        >
          没有找到匹配的宽表，请调整主题筛选或搜索关键词
        </div>
      ) : (
        <div className="host:grid host:grid-cols-1 host:gap-4 host:md:grid-cols-2">
          {visibleEntries.map(entry => {
            const seed: RetailDatasetSeed | undefined = server.getSeed(
              entry.name,
            );
            const starred = favorites.includes(entry.name);
            return (
              <Card key={entry.name} data-dataset-card={entry.name}>
                <CardHeader className="host:pb-2">
                  <div className="host:flex host:items-start host:justify-between host:gap-2">
                    <div>
                      <CardTitle className="host:text-base">
                        {entry.title}
                      </CardTitle>
                      <CardDescription className="host:mt-1 host:text-xs">
                        {entry.description}
                      </CardDescription>
                    </div>
                    <Button
                      variant={starred ? 'secondary' : 'ghost'}
                      size="sm"
                      aria-label={
                        starred
                          ? `已收藏 ${entry.title}（点击取消）`
                          : `收藏 ${entry.title}`
                      }
                      onClick={() => toggleFavorite(entry.name)}
                    >
                      {starred ? '已收藏' : '收藏'}
                    </Button>
                  </div>
                </CardHeader>
                <CardContent className="host:flex host:flex-col host:gap-3">
                  <div className="host:flex host:flex-wrap host:items-center host:gap-1.5">
                    {(entry.tags ?? []).map(tag => (
                      <Badge key={tag} variant="outline">
                        {tag}
                      </Badge>
                    ))}
                    {seed && (
                      <Badge variant="secondary">{seed.updatedLabel}</Badge>
                    )}
                    {entry.version && (
                      <span className="host:text-muted-foreground host:text-xs">
                        口径版本 {entry.version}
                      </span>
                    )}
                  </div>
                  {seed && (
                    <div className="host:bg-muted/40 host:rounded-md host:p-2.5 host:text-xs">
                      <div className="host:text-muted-foreground host:mb-1">
                        {seed.scopeSummary}
                      </div>
                      <ul className="host:space-y-0.5">
                        {seed.metricGlossary.map(line => (
                          <li key={line}>• {line}</li>
                        ))}
                      </ul>
                    </div>
                  )}
                  <div className="host:flex host:justify-end">
                    <Button
                      size="sm"
                      disabled={!ready}
                      onClick={() => setActiveDatasetId(entry.name)}
                    >
                      进入探索
                    </Button>
                  </div>
                </CardContent>
              </Card>
            );
          })}
        </div>
      )}
    </div>
  );
}
