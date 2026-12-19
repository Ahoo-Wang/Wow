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

import { visibleText } from './confirmationContent.js';
import type {
  ToolConfirmationLine,
  ToolConfirmationPrompt,
  WowTool,
} from '../dsl/toolContract.js';

/** Supported built-in localization locales for Wow tools. */
export type ToolLocale = 'zh-CN' | 'en';

/** Built-in Simplified Chinese titles for `@ahoo-wang/wow-client/tools`. */
export const ZH_CN_CLIENT_TOOL_TITLES: Readonly<Record<string, string>> = {
  catalog_discover: '发现服务目录',
  wow_query: '查询业务数据',
  wow_aggregate: '执行聚合分析',
  wow_command_execute: '执行业务命令',
  wow_service_route: '调用服务路由',
};

/** Resolves a tool's display title with custom override > built-in locale > default precedence. */
export function resolveClientToolTitle(
  toolName: string,
  defaultTitle: string,
  locale: ToolLocale,
  toolTitles?: Readonly<Partial<Record<string, string>>>,
): string {
  if (
    toolTitles &&
    Object.prototype.hasOwnProperty.call(toolTitles, toolName)
  ) {
    const custom = toolTitles[toolName];
    if (typeof custom === 'string') {
      const trimmed = custom.trim();
      if (trimmed !== '') return trimmed;
    }
  }
  if (locale === 'zh-CN') {
    return ZH_CN_CLIENT_TOOL_TITLES[toolName] ?? defaultTitle;
  }
  return defaultTitle;
}

/** Applies locale and per-tool custom title overrides to a client tool list. */
export function localizeClientTools(
  tools: readonly WowTool[],
  locale: ToolLocale,
  toolTitles?: Readonly<Partial<Record<string, string>>>,
): readonly WowTool[] {
  if (locale === 'en' && !toolTitles) return tools;
  return tools.map(tool => {
    const title = resolveClientToolTitle(
      tool.name,
      tool.title,
      locale,
      toolTitles,
    );
    return title === tool.title ? tool : { ...tool, title };
  });
}

/** Builds the localized error confirmation prompt when a command cannot be executed. */
export function buildCommandUnavailablePrompt(
  locale: ToolLocale,
  reason: string,
): ToolConfirmationPrompt {
  return {
    title: locale === 'zh-CN' ? '无法执行该命令' : 'Command cannot be executed',
    lines: [{ label: locale === 'zh-CN' ? '原因' : 'Reason', value: reason }],
    tone: 'danger',
    risk: 'destructive',
  };
}

/** The longest summary a prompt shows, as the tools' parameters declare it. */
const SUMMARY_MAX_LENGTH = 200;

/** The localized line of the summary the assistant wrote, labelled as its own. */
function summaryLine(
  isZh: boolean,
  summary: string | undefined,
): ToolConfirmationLine[] {
  return summary === undefined
    ? []
    : [
        {
          label: isZh
            ? '摘要（由助手撰写）'
            : 'Summary (written by the assistant)',
          value: visibleText(
            summary.length > SUMMARY_MAX_LENGTH
              ? `${summary.slice(0, SUMMARY_MAX_LENGTH)}…`
              : summary,
          ),
        },
      ];
}

/**
 * Builds the localized confirmation prompt for `wow_command_execute`: the
 * command, the aggregate it goes to, the endpoint and the whole body as they
 * are sent, and the assistant's summary last, labelled as its own.
 */
export function buildCommandConfirmationPrompt(
  locale: ToolLocale,
  input: {
    readonly service: string;
    readonly command: string;
    /** The aggregate type `context.aggregate`, or the context of a context's command. */
    readonly target: string;
    readonly targetIsContext: boolean;
    readonly aggregateId?: string;
    readonly expectedVersion?: number;
    /** The method and URL path the command is sent to; absent for a form. */
    readonly endpoint?: string;
    readonly summary?: string;
    /** The body, whole; absent when none is sent. */
    readonly payload?: string;
    readonly waitName: string;
    readonly openForm: boolean;
    readonly destructive: boolean;
  },
): ToolConfirmationPrompt {
  const isZh = locale === 'zh-CN';
  const lines: ToolConfirmationLine[] = [
    { label: isZh ? '服务' : 'Service', value: input.service },
    { label: isZh ? '命令' : 'Command', value: input.command },
    input.targetIsContext
      ? { label: isZh ? '上下文' : 'Context', value: input.target }
      : { label: isZh ? '聚合' : 'Aggregate', value: input.target },
    ...(input.aggregateId === undefined
      ? []
      : [
          {
            label: isZh ? '聚合 ID' : 'Aggregate ID',
            value: visibleText(input.aggregateId),
          },
        ]),
    ...(input.expectedVersion === undefined
      ? []
      : [
          {
            label: isZh ? '期望版本' : 'Expected Version',
            value: String(input.expectedVersion),
          },
        ]),
    ...(input.endpoint === undefined
      ? []
      : [{ label: isZh ? '接口地址' : 'Endpoint', value: input.endpoint }]),
    ...(input.payload === undefined
      ? []
      : [{ label: isZh ? '参数内容' : 'Payload', value: input.payload }]),
  ];

  if (input.openForm) {
    return {
      title: isZh
        ? `打开命令表单：${input.command}`
        : `Open command form: ${input.command}`,
      lines: [...lines, ...summaryLine(isZh, input.summary)],
      note: isZh
        ? '仅打开并预填命令表单供您核对，不会直接提交执行。'
        : 'This only opens and prefills the command form for your review; it will not submit the command directly.',
      allowLabel: isZh ? '打开表单' : 'Open form',
      tone: 'default',
      risk: 'confirm',
    };
  }

  return {
    title: isZh
      ? `执行命令：${input.command}`
      : `Execute command: ${input.command}`,
    lines: [
      ...lines,
      { label: isZh ? '等待策略' : 'Wait', value: input.waitName },
      ...summaryLine(isZh, input.summary),
    ],
    allowLabel: isZh ? '确认执行' : 'Execute',
    tone: input.destructive ? 'danger' : 'default',
    risk: input.destructive ? 'destructive' : 'confirm',
  };
}

/** Builds the localized error confirmation prompt when a service route cannot be called. */
export function buildRouteUnavailablePrompt(
  locale: ToolLocale,
  reason: string,
): ToolConfirmationPrompt {
  return {
    title:
      locale === 'zh-CN'
        ? '无法调用该服务路由'
        : 'Service route cannot be called',
    lines: [{ label: locale === 'zh-CN' ? '原因' : 'Reason', value: reason }],
    tone: 'danger',
    risk: 'destructive',
  };
}

/**
 * Builds the localized confirmation prompt for `wow_service_route`: the
 * endpoint as it is sent (path variables filled, query string), the whole
 * body, and the assistant's summary last, labelled as its own.
 */
export function buildRouteConfirmationPrompt(
  locale: ToolLocale,
  input: {
    readonly service: string;
    readonly routeKey: string;
    readonly method: string;
    /** The URL path and query the route is called at. */
    readonly target: string;
    readonly summary?: string;
    /** The body, whole; absent when none is sent. */
    readonly body?: string;
  },
): ToolConfirmationPrompt {
  const isZh = locale === 'zh-CN';
  const lines: ToolConfirmationLine[] = [
    { label: isZh ? '服务' : 'Service', value: input.service },
    { label: isZh ? '路由' : 'Route', value: input.routeKey },
    {
      label: isZh ? '接口地址' : 'Endpoint',
      value: `${input.method} ${input.target}`,
    },
    ...(input.body === undefined
      ? []
      : [{ label: isZh ? '请求体' : 'Body', value: input.body }]),
    ...summaryLine(isZh, input.summary),
  ];

  return {
    title: isZh
      ? `调用服务路由：${input.routeKey}`
      : `Call service route: ${input.routeKey}`,
    lines,
    allowLabel: isZh ? '确认调用' : 'Call route',
    tone: input.method === 'DELETE' ? 'danger' : 'default',
    risk: input.method === 'DELETE' ? 'destructive' : 'confirm',
  };
}
