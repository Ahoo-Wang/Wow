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

import type {
  ToolConfirmationLine,
  ToolConfirmationPrompt,
  WowTool,
} from '@ahoo-wang/wow-client/dsl';
import type { FormMode, WorkbenchActionPlace } from './types.js';

/** Supported built-in localization locales for view-engine tools. */
export type ToolLocale = 'zh-CN' | 'en';

const CJK_CHAR_RE = /[\u4e00-\u9fff]/;

/** Built-in Simplified Chinese titles for all 11 `@ahoo-wang/wow-view-engine/tools` tools. */
export const ZH_CN_VIEW_ENGINE_TOOL_TITLES: Readonly<Record<string, string>> = {
  catalog_discover: '发现目录与结构',
  field_lookup_values: '查询字段候选项',
  view_inspect: '查看当前视图',
  view_query: '查询并配置视图',
  view_explore: '探索与导出视图',
  dashboard_control: '控制仪表盘',
  form_inspect: '查看当前表单',
  form_prefill: '预填表单草稿',
  view_manage: '管理视图与仪表盘',
  form_submit: '提交当前表单',
  view_run_action: '执行记录操作',
};

const ZH_CN_MANAGE_ACTIONS: Readonly<Record<string, string>> = {
  save: '保存',
  save_as: '另存为',
  rename: '改名',
  duplicate: '复制',
  change_audience: '修改可见范围',
  publish_as_system: '发布为系统视图',
  set_default: '设为默认',
  add_to_dashboard: '添加到仪表盘',
  save_owned_view: '保存面板视图',
  delete: '删除',
  resolve_conflict: '解决冲突',
};

const ZH_CN_AUDIENCES: Readonly<Record<string, string>> = {
  personal: '个人',
  shared: '共享',
};

const ZH_CN_FORM_MODES: Readonly<Record<FormMode, string>> = {
  create: '新建',
  edit: '编辑',
  action: '操作',
};

const ZH_CN_ACTION_PLACES: Readonly<Record<WorkbenchActionPlace, string>> = {
  global: '全局',
  bulk: '批量',
  row: '行内',
  detail: '详情',
};

/** Detects whether a `textWords` map contains Chinese wording (e.g. `zhCN`). */
export function hasChineseTextWords(
  words?: Readonly<Record<string, string | undefined>>,
): boolean {
  if (!words) return false;
  for (const value of Object.values(words)) {
    if (typeof value === 'string' && CJK_CHAR_RE.test(value)) {
      return true;
    }
  }
  return false;
}

/**
 * Resolves the effective tool locale.
 *
 * Explicit `locale` always wins; when omitted, derives `'zh-CN'` if
 * `textWords` (or fallback `hostTextWords`) contains Chinese wording, and
 * defaults to `'en'` otherwise.
 */
export function resolveViewEngineToolLocale(
  locale?: ToolLocale,
  textWords?: Readonly<Record<string, string | undefined>>,
  hostTextWords?: Readonly<Record<string, string | undefined>>,
): ToolLocale {
  if (locale !== undefined) return locale;
  const words = textWords ?? hostTextWords;
  return hasChineseTextWords(words) ? 'zh-CN' : 'en';
}

/** Resolves a tool's display title with custom override > built-in locale > default precedence. */
export function resolveViewEngineToolTitle(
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
    return ZH_CN_VIEW_ENGINE_TOOL_TITLES[toolName] ?? defaultTitle;
  }
  return defaultTitle;
}

/** Applies locale and per-tool custom title overrides to a view-engine tool list. */
export function localizeViewEngineTools(
  tools: readonly WowTool[],
  locale: ToolLocale,
  toolTitles?: Readonly<Partial<Record<string, string>>>,
): readonly WowTool[] {
  if (locale === 'en' && !toolTitles) return tools;
  return tools.map(tool => {
    const title = resolveViewEngineToolTitle(
      tool.name,
      tool.title,
      locale,
      toolTitles,
    );
    return title === tool.title ? tool : { ...tool, title };
  });
}

/** Builds the localized confirmation prompt for `view_manage`. */
export function buildManageViewConfirmationPrompt(
  locale: ToolLocale,
  input: {
    readonly action: string;
    readonly viewTitle?: string;
    readonly audience?: string;
    readonly dashboardId?: string;
    readonly danger: boolean;
  },
): ToolConfirmationPrompt {
  const isZh = locale === 'zh-CN';
  const viewValue = input.viewTitle ?? (isZh ? '视图' : 'View');
  const actionLabel = isZh
    ? (ZH_CN_MANAGE_ACTIONS[input.action] ?? input.action)
    : input.action;
  const lines: ToolConfirmationLine[] = [
    { label: isZh ? '操作' : 'Action', value: actionLabel },
    { label: isZh ? '视图' : 'View', value: viewValue },
  ];
  if (input.audience !== undefined) {
    lines.push({
      label: isZh ? '可见范围' : 'Audience',
      value: isZh
        ? (ZH_CN_AUDIENCES[input.audience] ?? input.audience)
        : input.audience,
    });
  }
  if (input.dashboardId) {
    lines.push({
      label: isZh ? '仪表盘' : 'Dashboard',
      value: input.dashboardId,
    });
  }

  return {
    title: isZh
      ? actionLabel !== ''
        ? `确认视图操作：${actionLabel}`
        : '确认视图操作'
      : `Confirm view ${input.action}`,
    lines,
    ...(isZh ? { allowLabel: '确认' } : {}),
    tone: input.danger ? 'danger' : 'default',
    risk: input.danger ? 'destructive' : 'confirm',
  };
}

/** Builds the localized error confirmation prompt when no open form is found for `form_submit`. */
export function buildFormUnavailableConfirmationPrompt(
  locale: ToolLocale,
  formId?: string,
): ToolConfirmationPrompt {
  const isZh = locale === 'zh-CN';
  return {
    title: isZh ? '提交表单' : 'Submit Form',
    lines: [
      {
        value: isZh
          ? formId
            ? `表单「${formId}」已关闭。`
            : '当前没有打开的表单。'
          : formId
            ? `Form "${formId}" is no longer open.`
            : 'No open form is currently available.',
      },
    ],
    tone: 'danger',
    risk: 'destructive',
  };
}

/** Returns localized metadata labels for `form_submit` confirmation summary lines. */
export function formConfirmationLabels(locale: ToolLocale): {
  readonly form: string;
  readonly command: string;
  readonly targetId: string;
} {
  return locale === 'zh-CN'
    ? { form: '表单', command: '命令', targetId: '目标 ID' }
    : { form: 'Form', command: 'Command', targetId: 'Target ID' };
}

/** Builds the localized confirmation prompt for `form_submit`. */
export function buildFormSubmitConfirmationPrompt(
  locale: ToolLocale,
  input: {
    readonly title: string;
    readonly mode: FormMode;
    readonly lines: readonly ToolConfirmationLine[];
    readonly customNote?: string;
    readonly destructive: boolean;
  },
): ToolConfirmationPrompt {
  const isZh = locale === 'zh-CN';
  const note =
    input.customNote ??
    (isZh
      ? `确认提交「${input.title}」（${ZH_CN_FORM_MODES[input.mode]}）。`
      : `Submit "${input.title}" (${input.mode}).`);

  return {
    title: isZh ? `提交表单：${input.title}` : `Submit ${input.title}`,
    lines: input.lines,
    note,
    tone: input.destructive ? 'danger' : 'default',
    risk: input.destructive ? 'destructive' : 'confirm',
    allowLabel: isZh ? '确认提交' : 'Submit',
  };
}

/** Builds the localized error confirmation prompt when `view_run_action` cannot execute. */
export function buildActionUnavailableConfirmationPrompt(
  locale: ToolLocale,
  reason: string,
): ToolConfirmationPrompt {
  return {
    title: locale === 'zh-CN' ? '执行操作' : 'Run Action',
    lines: [{ value: reason }],
    tone: 'danger',
    risk: 'destructive',
  };
}

/** Builds the localized confirmation prompt for `view_run_action`. */
export function buildViewActionConfirmationPrompt(
  locale: ToolLocale,
  input: {
    readonly label: string;
    readonly actionId: string;
    readonly definitionId: string;
    readonly place: WorkbenchActionPlace;
    readonly rowKeys: readonly (string | number)[];
    readonly moveToLane?: string;
    readonly hasForm: boolean;
    readonly tone: 'default' | 'danger';
  },
): ToolConfirmationPrompt {
  const isZh = locale === 'zh-CN';
  const lines: ToolConfirmationLine[] = [
    {
      label: isZh ? '操作' : 'Action',
      value: `${input.label} (${input.actionId})`,
    },
    { label: isZh ? '视图' : 'View', value: input.definitionId },
    {
      label: isZh ? '位置' : 'Placement',
      value: isZh ? ZH_CN_ACTION_PLACES[input.place] : input.place,
    },
  ];
  if (input.rowKeys.length > 0) {
    const preview = input.rowKeys
      .slice(0, 5)
      .map(key => String(key))
      .join(', ');
    lines.push({
      label: isZh ? '记录' : 'Rows',
      value: isZh
        ? input.rowKeys.length > 5
          ? `共 ${input.rowKeys.length} 条（${preview} 等）`
          : `${input.rowKeys.length} 条（${preview}）`
        : input.rowKeys.length > 5
          ? `${input.rowKeys.length} rows (${preview}, …)`
          : `${input.rowKeys.length} (${preview})`,
    });
  }
  if (input.moveToLane !== undefined) {
    lines.push({
      label: isZh ? '目标分栏' : 'Target Lane',
      value: input.moveToLane,
    });
  }
  if (input.hasForm) {
    lines.push({
      label: isZh ? '下一步' : 'Next Step',
      value: isZh
        ? '打开操作表单供填写，不会自动提交。'
        : 'Opens the action form for input; does not submit automatically.',
    });
  }
  return {
    title: isZh ? `执行操作：${input.label}` : `Run ${input.label}`,
    lines,
    note: isZh
      ? input.rowKeys.length > 0
        ? `对 ${input.rowKeys.length} 条记录执行「${input.label}」。`
        : `在「${input.definitionId}」上执行「${input.label}」。`
      : input.rowKeys.length > 0
        ? `Run "${input.label}" on ${input.rowKeys.length} record(s).`
        : `Run "${input.label}" on ${input.definitionId}.`,
    tone: input.tone,
    risk: input.tone === 'danger' ? 'destructive' : 'confirm',
    allowLabel: input.hasForm ? (isZh ? '打开表单' : 'Open Form') : input.label,
  };
}
