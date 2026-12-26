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

import type { Locale } from "@ahoo-wang/wow-console-kit";
import { UNNAMED_CONTEXT } from "./topologyCommands.ts";

export interface TopologyWords {
  title: string;
  level1: string;
  level2: string;
  searchPlaceholder: string;
  filters: string;
  /** The Layers button's name while `{count}` of the layers shown by default are off. */
  filtersOff: string;
  /** Said in place of "none" where switched-off layers hide `{count}`. */
  hiddenByLayers: string;
  processorsLabel: string;
  protocolsLabel: string;
  detailLabel: string;
  protoEvent: string;
  protoDerive: string;
  protoCall: string;
  protoReceipt: string;
  protoSchedule: string;
  showSystemCmds: string;
  refresh: string;
  importManifest: string;
  clearImported: string;
  importedBadge: string;
  clearFocus: string;
  zoomReset: string;
  zoomFit: string;
  enterFullscreen: string;
  exitFullscreen: string;
  switchContext: string;
  filterContexts: string;
  moreItems: string;
  showLess: string;
  showAll: string;
  bannerL1: string;
  bannerL2: string;
  expandInside: string;
  published: string;
  aggregates: string;
  commands: string;
  events: string;
  processors: string;
  contexts: string;
  inboundTitle: string;
  inboundSub: string;
  outboundTitle: string;
  outboundSub: string;
  colCommands: string;
  colAggregates: string;
  colEvents: string;
  colProcessors: string;
  noInbound: string;
  noOutbound: string;
  jumpPeer: string;
  allEvents: string;
  syncCall: string;
  asyncDerive: string;
  eventStream: string;
  receiptCommitted: string;
  receiptRejected: string;
  selfSchedule: string;
  mountedTransform: string;
  internalOnly: string;
  creationReq: string;
  creationAllow: string;
  systemBadge: string;
  placeholderContext: string;
  /** The placeholder of commands whose context the Manifest does not name (class refs and `wow.*`), not called external. */
  unnamedContext: string;
  upstreamOnly: string;
  noSubscriptions: string;
  loading: string;
  emptyTitle: string;
  emptyHint: string;
  /** In place of the empty guidance after a read that failed. */
  unknownEstate: string;
  loadFailed: string;
  /** The read stopped at its bound: `{count}` contexts, the first by name (a topology's aggregate id). */
  cutNotice: string;
  /** What the inspector's counts and search hold when the read was cut. */
  ofFirst: string;
  removeFailed: string;
  removeUnknown: string;
  importFailed: string;
  importNoContexts: string;
  removeContext: string;
  removeConfirmTitle: string;
  removeConfirmBody: string;
  removeReasonLabel: string;
  removeReasonPlaceholder: string;
  confirmRemove: string;
  cancel: string;
  removing: string;
  viewParked: string;
  overviewKicker: string;
  overviewTitle: string;
  crossSummary: string;
  contractKicker: string;
  contractDetails: string;
  inventoryHeading: string;
  crossHeading: string;
  peerContractsHeading: string;
  producesHeading: string;
  producesUndeclared: string;
  producedByHeading: string;
  subscribedByHeading: string;
  noSubscribers: string;
  noOutgoingCommands: string;
  noMatches: string;
  /** Ends the search results when `{count}` matches are not among them. */
  moreMatches: string;
  detailsToggle: string;
  closeInspector: string;
  clearSearch: string;
  zoomIn: string;
  zoomOut: string;
  boundedContextKicker: string;
  aggregateKicker: string;
  commandKicker: string;
  eventKicker: string;
  handlerKicker: string;
  versionLabel: string;
  lastReadLabel: string;
  freshnessUnknown: string;
  freshnessFailed: string;
  freshnessNotListed: string;
  freshnessUnavailable: string;
  failingReadsBanner: string;
  readFailedShort: string;
  readUnknownShort: string;
  notListedShort: string;
  failureLabels: Readonly<Record<string, string>>;
  creationLabel: string;
  revisionLabel: string;
  httpRoutesHeading: string;
  transformsToHeading: string;
  queryModelsLabel: string;
  handlersHeading: string;
  inboundShort: string;
  outboundShort: string;
  yes: string;
  no: string;
  collapseAgg: string;
  expandAgg: string;
  collapseProc: string;
  expandProc: string;
  collapseAll: string;
  expandAll: string;
  legendSync: string;
  legendAsync: string;
  legendEvent: string;
  legendReceipt: string;
}

export const TOPOLOGY_WORDS: Record<Locale, TopologyWords> = {
  en: {
    title: "Topology",
    level1: "L1 · Context Map",
    level2: "L2 · Context Inside",
    searchPlaceholder: "Search contexts, aggregates, commands, events, sagas...",
    filters: "Layers",
    filtersOff: "Layers ({count} off)",
    hiddenByLayers: "{count} hidden by switched-off layers",
    processorsLabel: "Processors:",
    protocolsLabel: "Protocols:",
    detailLabel: "Detail:",
    protoEvent: "Events (Kafka)",
    protoDerive: "Async Cmds (derives)",
    protoCall: "Sync Calls (calls)",
    protoReceipt: "Receipts",
    protoSchedule: "Schedules",
    showSystemCmds: "Accepted system commands (wow.*)",
    refresh: "Refresh",
    importManifest: "Import Manifest",
    clearImported: "Exit local preview",
    importedBadge: "Local preview",
    clearFocus: "Clear focus",
    zoomReset: "Reset",
    zoomFit: "Fit",
    enterFullscreen: "Fullscreen",
    exitFullscreen: "Exit fullscreen",
    switchContext: "Switch context",
    filterContexts: "Filter contexts...",
    moreItems: "more",
    showLess: "Show less",
    showAll: "Show all",
    bannerL1:
      "L1 Context Map: shows what each context owns and how contexts collaborate. Click a card or edge to inspect; click 'Inspect Inside' for L2.",
    bannerL2:
      "L2 Context Inside: click any command, aggregate, event, handler, or peer group to trace its causal chain.",
    expandInside: "Inspect Inside →",
    published: "Published",
    aggregates: "Aggregates",
    commands: "Commands",
    events: "Events",
    processors: "Processors",
    contexts: "Contexts",
    inboundTitle: "Inbound Boundary",
    inboundSub: "Grouped by peer context",
    outboundTitle: "Outbound Boundary",
    outboundSub: "Grouped by peer context",
    colCommands: "Accepted Commands",
    colAggregates: "Aggregates",
    colEvents: "Produced Events",
    colProcessors: "Processors (SAGA / Projection / Reactor)",
    noInbound: "No cross-context inbound dependencies",
    noOutbound: "No cross-context outbound dependencies",
    jumpPeer: "Open context",
    allEvents: "All events",
    syncCall: "Sync",
    asyncDerive: "Async",
    eventStream: "Event",
    receiptCommitted: "Committed",
    receiptRejected: "Rejected",
    selfSchedule: "Schedules",
    mountedTransform: "Mounted",
    internalOnly: "Internal",
    creationReq: "Create",
    creationAllow: "AllowCreate",
    systemBadge: "System",
    placeholderContext: "External (not yet synced to Ops)",
    unnamedContext: "The Manifest does not name the context",
    upstreamOnly: "Upstream domain (no subscriptions)",
    noSubscriptions: "No subscriptions in this context",
    loading: "Loading static topology…",
    emptyTitle: "No bounded contexts loaded yet",
    emptyHint:
      "List each service context under wow.peers.<context> with contract: manifest and its internal port url on the ops service (and allow ops pods in each service's internal NetworkPolicy), or import local manifest.json files to preview.",
    loadFailed: "Could not load static topology",
    unknownEstate:
      "The last read failed, so which contexts there are is not known. Refresh to read again, or import local manifest.json files to preview.",
    cutNotice:
      "The map shows the first {count} active contexts by name: the estate holds more than one read takes, and the rest are not shown.",
    ofFirst: "Of the first {count} contexts by name",
    removeFailed: "Could not remove context from topology",
    removeUnknown: "Removal of {context}: outcome unknown",
    importFailed: "Could not import manifest",
    importNoContexts: "No bounded contexts found in the selected JSON file(s).",
    removeContext: "Remove from topology",
    removeConfirmTitle: "Remove context from topology?",
    removeConfirmBody:
      "Remove this context from ops's wow.peers list first; while it remains listed and answers its Manifest, it will reappear on the next read.",
    removeReasonLabel: "Reason (optional)",
    removeReasonPlaceholder: "e.g. Service decommissioned",
    confirmRemove: "Confirm remove",
    cancel: "Cancel",
    removing: "Removing…",
    viewParked: "View parked entries",
    overviewKicker: "Global Overview · L1",
    overviewTitle: "Static Topology",
    crossSummary: "Cross-Context Collaborations",
    contractKicker: "Cross-Context Contract",
    contractDetails: "Contract Details",
    inventoryHeading: "1. Context Inventory",
    crossHeading: "2. Cross-Context Links",
    peerContractsHeading: "Contracts with peer",
    producesHeading: "Produced Events (produces)",
    producesUndeclared: "Not statically declared",
    producedByHeading: "Produced By Commands",
    subscribedByHeading: "Subscribed By Processors",
    noSubscribers: "No known subscribers",
    noOutgoingCommands: "No outgoing commands (projection / side-effect)",
    noMatches: "No matches",
    moreMatches: "{count} more not shown",
    detailsToggle: "Details",
    closeInspector: "Close details",
    clearSearch: "Clear search",
    zoomIn: "Zoom in",
    zoomOut: "Zoom out",
    boundedContextKicker: "BOUNDED CONTEXT",
    aggregateKicker: "AGGREGATE",
    commandKicker: "COMMAND",
    eventKicker: "EVENT",
    handlerKicker: "HANDLER",
    versionLabel: "version",
    lastReadLabel: "last read",
    freshnessUnknown: "not yet read since this ops node started",
    freshnessFailed: "read failed",
    freshnessNotListed: "not listed in wow.peers",
    freshnessUnavailable: "freshness unavailable",
    failingReadsBanner: "Manifest read failed for: {contexts}",
    readFailedShort: "Read failed",
    readUnknownShort: "Unread",
    notListedShort: "Unlisted",
    failureLabels: {
      unreachable: "unreachable",
      refused: "refused",
      invalid: "invalid manifest",
      "not-served": "context not served",
      "not-recorded": "not recorded",
    },
    creationLabel: "creation",
    revisionLabel: "revision",
    httpRoutesHeading: "HTTP Routes",
    transformsToHeading: "Transforms To (transformsTo)",
    queryModelsLabel: "Query Models",
    handlersHeading: "Handlers",
    inboundShort: "in",
    outboundShort: "out",
    yes: "Yes",
    no: "No",
    collapseAgg: "Collapse aggregate",
    expandAgg: "Expand aggregate",
    collapseProc: "Collapse processor",
    expandProc: "Expand processor",
    collapseAll: "Collapse all",
    expandAll: "Expand all",
    legendSync: "Sync Call (HTTP)",
    legendAsync: "Async Command (Kafka)",
    legendEvent: "Event Stream",
    legendReceipt: "Command Receipt",
  },
  "zh-CN": {
    title: "拓扑",
    level1: "L1 · 上下文协作地图",
    level2: "L2 · 上下文内部拓扑",
    searchPlaceholder: "搜索上下文 / 聚合 / 命令 / 事件 / SAGA...",
    filters: "图层筛选",
    filtersOff: "图层筛选（已关闭 {count} 个）",
    hiddenByLayers: "{count} 项被已关闭的图层隐藏",
    processorsLabel: "处理器：",
    protocolsLabel: "协作协议：",
    detailLabel: "明细：",
    protoEvent: "事件流 (Kafka)",
    protoDerive: "异步命令 (derives)",
    protoCall: "同步调用 (calls)",
    protoReceipt: "回执",
    protoSchedule: "定时调度",
    showSystemCmds: "显示聚合接受的系统命令 (wow.*)",
    refresh: "刷新",
    importManifest: "导入 Manifest",
    clearImported: "退出本地预览",
    importedBadge: "本地预览",
    clearFocus: "清除高亮",
    zoomReset: "重置",
    zoomFit: "适配",
    enterFullscreen: "全屏",
    exitFullscreen: "退出全屏",
    switchContext: "切换上下文",
    filterContexts: "筛选上下文...",
    moreItems: "更多",
    showLess: "收起",
    showAll: "展开全部",
    bannerL1:
      "L1 上下文协作地图：一眼看清各上下文有什么、上下文间如何协作。点击连线或卡片查看契约，点击「展开内部」钻入 L2。",
    bannerL2:
      "L2 上下文内部拓扑：点击任意命令、聚合、事件、Handler 或对端上下文分组，高亮精确上下游因果链。",
    expandInside: "展开内部 →",
    published: "已发布流",
    aggregates: "聚合根",
    commands: "命令",
    events: "事件",
    processors: "处理器",
    contexts: "限界上下文",
    inboundTitle: "外部流入 (Inbound)",
    inboundSub: "按对端上下文分组",
    outboundTitle: "外部流出 (Outbound)",
    outboundSub: "按对端上下文分组",
    colCommands: "接受的命令",
    colAggregates: "聚合根",
    colEvents: "产生的事件",
    colProcessors: "处理器 (SAGA / Projection / Reactor)",
    noInbound: "无跨上下文流入",
    noOutbound: "无跨上下文流出",
    jumpPeer: "跳转到上下文",
    allEvents: "全部事件",
    syncCall: "同步",
    asyncDerive: "异步",
    eventStream: "事件流",
    receiptCommitted: "提交回执",
    receiptRejected: "拒绝回执",
    selfSchedule: "自调度",
    mountedTransform: "挂载转换",
    internalOnly: "内部",
    creationReq: "创建",
    creationAllow: "可创建",
    systemBadge: "系统",
    placeholderContext: "外部上下文（尚未同步到 Ops）",
    unnamedContext: "Manifest 未指明所属上下文",
    upstreamOnly: "纯上游领域（无订阅处理器）",
    noSubscriptions: "该上下文暂无订阅处理器",
    loading: "正在加载静态拓扑…",
    emptyTitle: "尚未读取到任何限界上下文",
    emptyHint:
      "在运维服务的 wow.peers.<context> 中列出要展示的上下文（设置 contract: manifest 与该服务内部端口 url，并在目标服务的内部 NetworkPolicy 中放行 ops Pod），或点击「导入 Manifest」本地预览。",
    loadFailed: "无法加载静态拓扑",
    unknownEstate:
      "最近一次读取失败，无法得知有哪些上下文。请刷新重新读取，或导入本地 manifest.json 预览。",
    cutNotice:
      "地图只显示按名称排序的前 {count} 个活跃上下文：上下文多于一次读取所能读到的数量，其余的未显示。",
    ofFirst: "仅含按名称排序的前 {count} 个上下文",
    removeFailed: "无法从拓扑中移除上下文",
    removeUnknown: "移除 {context}：结果未知",
    importFailed: "无法导入 Manifest",
    importNoContexts: "所选 JSON 文件中未找到限界上下文。",
    removeContext: "从拓扑中移除",
    removeConfirmTitle: "确认从拓扑中移除？",
    removeConfirmBody:
      "请先将其从运维服务的 wow.peers 列表中移除；只要仍在列表中且服务正常应答，下次读取 Manifest 时会重新出现。",
    removeReasonLabel: "原因（可选）",
    removeReasonPlaceholder: "例如：服务已下线",
    confirmRemove: "确认移除",
    cancel: "取消",
    removing: "正在移除…",
    viewParked: "查看停放条目",
    overviewKicker: "全局拓扑概览 · L1",
    overviewTitle: "静态拓扑",
    crossSummary: "跨上下文协作汇总",
    contractKicker: "跨上下文协作契约",
    contractDetails: "协作明细",
    inventoryHeading: "1. 上下文有什么",
    crossHeading: "2. 跨上下文协作",
    peerContractsHeading: "与该上下文的协作契约",
    producesHeading: "产生的事件 (produces)",
    producesUndeclared: "未静态声明产出事件",
    producedByHeading: "由哪些命令产生",
    subscribedByHeading: "被哪些处理器订阅",
    noSubscribers: "暂无已知订阅者",
    noOutgoingCommands: "无派生命令（读模型投影或外部副作用）",
    noMatches: "无匹配项",
    moreMatches: "另有 {count} 项未显示",
    detailsToggle: "详情",
    closeInspector: "关闭详情",
    clearSearch: "清空搜索",
    zoomIn: "放大",
    zoomOut: "缩小",
    boundedContextKicker: "限界上下文",
    aggregateKicker: "聚合根",
    commandKicker: "命令",
    eventKicker: "事件",
    handlerKicker: "处理器方法",
    versionLabel: "版本",
    lastReadLabel: "上次读取",
    freshnessUnknown: "本节点启动后尚未读取",
    freshnessFailed: "读取失败",
    freshnessNotListed: "已不在 wow.peers 列表",
    freshnessUnavailable: "新鲜度未知",
    failingReadsBanner: "以下上下文读取 Manifest 失败：{contexts}",
    readFailedShort: "读取失败",
    readUnknownShort: "未读",
    notListedShort: "未列出",
    failureLabels: {
      unreachable: "不可达",
      refused: "被拒绝",
      invalid: "清单无效",
      "not-served": "未声明上下文",
      "not-recorded": "记录失败",
    },
    creationLabel: "创建策略",
    revisionLabel: "版本",
    httpRoutesHeading: "HTTP 路由",
    transformsToHeading: "目标命令 (transformsTo)",
    queryModelsLabel: "查询模型",
    handlersHeading: "处理器方法",
    inboundShort: "流入",
    outboundShort: "流出",
    yes: "是",
    no: "否",
    collapseAgg: "折叠聚合根",
    expandAgg: "展开聚合根",
    collapseProc: "折叠处理器",
    expandProc: "展开处理器",
    collapseAll: "全部折叠",
    expandAll: "全部展开",
    legendSync: "同步调用 calls (HTTP)",
    legendAsync: "异步命令 derives (Kafka)",
    legendEvent: "事件流 published / log",
    legendReceipt: "命令回执 Committed / Rejected",
  },
};

/** What the placeholder card of `context` says: that it is not synced, or that the Manifest does not name it. */
export function placeholderWords(
  context: string,
  words: TopologyWords,
): string {
  return context === UNNAMED_CONTEXT
    ? words.unnamedContext
    : words.placeholderContext;
}
