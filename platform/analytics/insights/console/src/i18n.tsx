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
  useCallback,
  useEffect,
  useMemo,
  useState,
  type ReactNode,
} from "react";
import type { ViewMessages } from "@ahoo-wang/wow-view-engine/ui/embed";
import {
  en as engineEn,
  zhCN as engineZhCN,
} from "@ahoo-wang/wow-view-engine/ui/workbench";
import {
  I18nContext,
  type I18nContextValue,
  type Locale,
  type PortalMessages,
} from "./i18nContext.ts";

const LOCALE_STORAGE_KEY = "wow-insights-locale";

const ZH_MESSAGES: PortalMessages = {
  brandTitle: "数据洞察",
  brandSubtitle: "Wow Insights",
  caller: {
    link: "调用者",
    nobody: "未登录",
    needed:
      "请先登录，或为本地运行指定调用者：门户背后的服务对匿名请求返回 401。",
    signedOut: {
      expired: "CoSec 访问令牌已过期，请重新登录。",
      refused: "CoSec 访问令牌被拒绝（401），请换一个登录。",
      "headers-refused":
        "门户背后的服务不从请求头读取调用者。请使用 CoSec 访问令牌登录。",
    },
    signInTitle: "使用 CoSec 登录",
    signedInAs: (user) => `已使用 CoSec 访问令牌登录：${user}。`,
    signOutToken: "退出登录",
    signInDescription:
      "粘贴 CoSec 签发的访问令牌。门户前的 CoSec 网关验证令牌，并转发它所指的调用者：租户、标识与角色。门户自身不需要角色，可见数据集与数据范围由上游服务决定。",
    token: "访问令牌",
    tokenRefused: "这不是 CoSec 访问令牌，或已过期。",
    signIn: "登录",
    callerTitle: "本地运行：调用者",
    callerDescription:
      "只有以开发模式运行的服务（dev profile）才从请求头读取调用者（代替 CoSec）：Wow-User 为用户，Wow-Tenant 为其租户，Wow-Roles 为其角色。",
    user: "用户",
    tenant: "租户",
    roles: "角色",
    rolesHint: "逗号分隔；门户自身不需要角色。",
    save: "使用此调用者",
    signOut: "清除",
  },
  nav: {
    plaza: "数据广场",
    explore: "分析探索",
    dashboards: "看板空间",
    embed: "嵌入中心",
  },
  role: {
    label: "预览视角",
    hint: "只切换界面预览与嵌入代码里出现的操作，不授予任何权限：能看到什么、能改什么，由服务按调用者决定。",
    viewer: "查看者",
    analyst: "分析师",
    admin: "管理员",
  },
  theme: {
    light: "浅色",
    dark: "深色",
    toggleLabel: "切换明暗外观",
  },
  error: {
    title: "页面发生错误",
    description: "此视图因意外错误中断。",
    retry: "重试",
    home: "返回数据广场",
  },
  plaza: {
    heading: "数据广场",
    subtitle: "按业务主题快速找到可分析的数据视图，查看指标口径并一键进入探索。",
    searchPlaceholder: "搜索数据名称、业务说明或主题标签…",
    allTopics: "全部主题",
    favoritesOnly: "只看收藏",
    refresh: "刷新目录",
    loading: "正在加载可用数据视图…",
    emptyTitle: "当前暂无可用数据视图",
    emptyBody: "请先在服务端配置业务数据源连接，刷新后即可在此发现并分析数据。",
    noMatchTitle: "没有匹配的数据视图",
    noMatchBody: "试试更换关键词、清空主题筛选或取消“只看收藏”。",
    errorTitle: "暂时无法获取数据目录",
    retry: "重新加载",
    exploreAction: "开始探索",
    embedAction: "嵌入代码",
    guideAction: "口径说明",
    favoriteAdd: "收藏数据视图",
    favoriteRemove: "取消收藏",
    metricsLabel: "推荐指标",
    scopedBadge: "按权限范围展示",
    maskedBadge: "含脱敏字段",
    guideTitle: "口径说明",
    guideClose: "关闭",
    guideEmptyFields: "打开分析探索后即可查看完整字段列表。",
    guideSensitiveNote: "该字段已做隐私保护",
    guideSummaryLabel: "业务说明",
    guideColumnsLabel: "主要字段",
    countSummary: (shown, total) => `共展示 ${shown} / ${total} 个数据视图`,
  },
  missingDatasets: "这里可能少了数据集：{services} 没有给出清单。",
  missingDatasetDetails: "部分数据集未能读取：{datasets}。",
  missingDatasetCatalogs: "有 {count} 个数据集目录未能读取，部分数据集可能未显示。",
  missingDatasetWordings:
    "未能读取自定义数据集文案，当前显示默认或此前读取的名称。",
  explore: {
    heading: "分析探索",
    subtitle: "自由筛选、切换图表与明细、下钻记录详情并保存常用分析视图。",
    backToPlaza: "返回数据广场",
  },
  dashboards: {
    heading: "看板空间",
    subtitle: "将多个业务视图编排在一屏内，支持跨图表联动筛选与团队共享。",
    storageShared: "团队共享已开启",
    storageLocal: "保存在当前浏览器",
    storageSession: "仅当前会话保存",
    storageLocalHint: "未连接团队视图服务，看板改动保存在本机浏览器中。",
  },
  embed: {
    heading: "嵌入中心",
    subtitle: "挑选任意数据视图，生成可复用的页面嵌入代码并实时预览交互效果。",
    datasetLabel: "选择数据视图",
    noDatasets: "请先确保数据广场中存在可用数据视图。",
    modeLabel: "嵌入方式",
    modes: {
      quickAnalysis: {
        label: "快速分析图",
        desc: "5 行代码在业务页面直接嵌入图表、筛选与明细切换",
      },
      quickTable: {
        label: "快速明细表",
        desc: "在详情页直接展示可筛选、可排序、可导出的业务明细",
      },
      viewHost: {
        label: "完整工作台",
        desc: "在应用页面托管多视图探索与已保存视图管理",
      },
      viewApp: {
        label: "应用一站式接入",
        desc: "在业务前端统一接入数据发现、团队视图与权限视角",
      },
    },
    heightLabel: "高度",
    interactionLabel: "交互模式",
    interactionFull: "完整交互（筛选、导出、切换）",
    interactionReadOnly: "简洁浏览",
    codeTitle: "嵌入代码",
    copyCode: "复制代码",
    copied: "已复制",
    previewTitle: "实时预览",
    previewSubtitle: "以下预览直接使用同一视图引擎渲染真实数据交互。",
    openInExplorer: "在分析探索中打开",
  },
};

const EN_MESSAGES: PortalMessages = {
  brandTitle: "Wow Insights",
  brandSubtitle: "Data Consumption Portal",
  caller: {
    link: "Caller",
    nobody: "No caller",
    needed:
      "Sign in to see your datasets, or name a caller for a local run: the services behind this portal answer an anonymous request with 401.",
    signedOut: {
      expired: "Your CoSec access token has expired: sign in again.",
      refused: "Your CoSec access token was refused (401): sign in with another.",
      "headers-refused":
        "The services behind this portal read no caller from request headers. Sign in with a CoSec access token.",
    },
    signInTitle: "Sign in with CoSec",
    signedInAs: (user) => `Signed in as ${user} with a CoSec access token.`,
    signOutToken: "Sign out",
    signInDescription:
      "Paste an access token your CoSec issued. The CoSec gateway in front of the portal verifies it and forwards the caller it names: its tenant, its id and its roles. The portal needs no role of its own; each upstream service decides what you see.",
    token: "Access token",
    tokenRefused: "This is not a CoSec access token, or it has expired.",
    signIn: "Sign in",
    callerTitle: "Local run: who is calling",
    callerDescription:
      "Only a development run of the services (a dev profile) reads the caller from request headers, standing in for CoSec: Wow-User names the user, Wow-Tenant its tenant, Wow-Roles its roles.",
    user: "User",
    tenant: "Tenant",
    roles: "Roles",
    rolesHint: "Comma-separated; the portal needs none of its own.",
    save: "Use this caller",
    signOut: "Clear",
  },
  nav: {
    plaza: "Data Plaza",
    explore: "Analysis Explorer",
    dashboards: "Dashboard Space",
    embed: "Embed Center",
  },
  role: {
    label: "Preview Role",
    hint: "Only changes which controls the preview and the embed code offer. It grants no permission: the services decide by the caller what may be read and changed.",
    viewer: "Viewer",
    analyst: "Analyst",
    admin: "Admin",
  },
  theme: {
    light: "Light",
    dark: "Dark",
    toggleLabel: "Toggle color mode",
  },
  error: {
    title: "Something went wrong",
    description: "An unexpected error interrupted this view.",
    retry: "Try again",
    home: "Back to Data Plaza",
  },
  plaza: {
    heading: "Data Plaza",
    subtitle:
      "Browse ready-to-analyze business datasets by topic, review definitions, and jump straight into exploration.",
    searchPlaceholder: "Search datasets by title, summary, or topic…",
    allTopics: "All Topics",
    favoritesOnly: "Favorites",
    refresh: "Refresh",
    loading: "Loading available datasets…",
    emptyTitle: "No datasets available yet",
    emptyBody:
      "Connect one or more business data upstreams on the portal server, then refresh to discover datasets here.",
    noMatchTitle: "No matching datasets",
    noMatchBody:
      "Try a different search term, clear the topic filter, or show non-favorites.",
    errorTitle: "Unable to load dataset catalog",
    retry: "Retry",
    exploreAction: "Explore",
    embedAction: "Embed",
    guideAction: "Field Guide",
    favoriteAdd: "Add to favorites",
    favoriteRemove: "Remove from favorites",
    metricsLabel: "Recommended Metrics",
    scopedBadge: "Scoped to your access",
    maskedBadge: "Privacy protected",
    guideTitle: "Field Guide",
    guideClose: "Close",
    guideEmptyFields:
      "Open the dataset in Analysis Explorer to inspect all fields.",
    guideSensitiveNote: "Privacy protected field",
    guideSummaryLabel: "Overview",
    guideColumnsLabel: "Fields",
    countSummary: (shown, total) => `Showing ${shown} of ${total} datasets`,
  },
  missingDatasets: "Datasets may be missing here: {services} gave no listing.",
  missingDatasetDetails: "Some datasets could not be read: {datasets}.",
  missingDatasetCatalogs:
    "{count} dataset catalog(s) could not be listed; some datasets may be missing.",
  missingDatasetWordings:
    "Custom dataset wordings could not be read; showing default or earlier names.",
  explore: {
    heading: "Analysis Explorer",
    subtitle:
      "Filter, visualize, drill down into record details, and save reusable views.",
    backToPlaza: "Back to Data Plaza",
  },
  dashboards: {
    heading: "Dashboard Space",
    subtitle:
      "Combine multiple dataset views on one canvas with cross-filtering and team sharing.",
    storageShared: "Team Sharing Active",
    storageLocal: "Saved in This Browser",
    storageSession: "Session Only",
    storageLocalHint:
      "Team view service is not connected; dashboards are stored locally in your browser.",
  },
  embed: {
    heading: "Embed Center",
    subtitle:
      "Pick any dataset, copy a ready-to-use React embed snippet, and preview the live interactive widget.",
    datasetLabel: "Dataset",
    noDatasets: "Connect at least one dataset to generate embed snippets.",
    modeLabel: "Embed Mode",
    modes: {
      quickAnalysis: {
        label: "Quick Analysis",
        desc: "Drop full charts, filters, and table switching into any business page",
      },
      quickTable: {
        label: "Quick Table",
        desc: "Embed a filterable, sortable, exportable detail table in a detail view",
      },
      viewHost: {
        label: "Full Workbench",
        desc: "Host complete dataset exploration and saved views inside your app",
      },
      viewApp: {
        label: "One-Stop App Setup",
        desc: "Wire dataset discovery, tiered view storage, and role presets once",
      },
    },
    heightLabel: "Height",
    interactionLabel: "Interaction",
    interactionFull: "Full interactive (filter, export, switch)",
    interactionReadOnly: "Compact view",
    codeTitle: "Embed Snippet",
    copyCode: "Copy Code",
    copied: "Copied",
    previewTitle: "Live Preview",
    previewSubtitle:
      "Rendered directly with the same view engine against live data.",
    openInExplorer: "Open in Explorer",
  },
};

function detectDefaultLocale(): Locale {
  try {
    const stored = window.localStorage.getItem(LOCALE_STORAGE_KEY);
    if (stored === "zh-CN" || stored === "en") return stored;
  } catch {
    // Ignore storage read failures.
  }
  const lang =
    typeof navigator !== "undefined" ? navigator.language.toLowerCase() : "zh";
  return lang.startsWith("zh") ? "zh-CN" : "en";
}

export function I18nProvider({
  initialLocale,
  children,
}: {
  readonly initialLocale?: Locale;
  readonly children: ReactNode;
}) {
  const [locale, setLocaleState] = useState<Locale>(
    () => initialLocale ?? detectDefaultLocale(),
  );

  useEffect(() => {
    document.documentElement.lang = locale;
  }, [locale]);

  const setLocale = useCallback((next: Locale) => {
    setLocaleState(next);
    try {
      window.localStorage.setItem(LOCALE_STORAGE_KEY, next);
    } catch {
      // Ignore storage write failures.
    }
  }, []);

  const toggleLocale = useCallback(() => {
    setLocale(locale === "zh-CN" ? "en" : "zh-CN");
  }, [locale, setLocale]);

  const value = useMemo<I18nContextValue>(() => {
    const isZh = locale === "zh-CN";
    const baseEngine = isZh ? engineZhCN : engineEn;
    const engineMessages: ViewMessages = {
      ...baseEngine,
      "insights.boards.title": isZh ? "看板空间" : "Dashboards",
      "insights.boards.defaultTitle": isZh ? "团队经营看板" : "Team Overview Board",
    };
    return {
      locale,
      messages: isZh ? ZH_MESSAGES : EN_MESSAGES,
      engineMessages,
      setLocale,
      toggleLocale,
    };
  }, [locale, setLocale, toggleLocale]);

  return <I18nContext.Provider value={value}>{children}</I18nContext.Provider>;
}
