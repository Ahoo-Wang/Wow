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
  visibleText,
  type ToolConfirmationLine,
  type ToolConfirmationPrompt,
  type WowTool,
} from '@ahoo-wang/wow-client/dsl';
import type { ViewScope } from '../model/index.js';
import type { FormMode, WorkbenchActionPlace } from './types.js';

/** Supported built-in localization locales for view-engine tools. */
export type ToolLocale = 'zh-CN' | 'en';

const CJK_CHAR_RE = /[\u4e00-\u9fff]/;

/** Built-in Simplified Chinese titles for all 12 `@ahoo-wang/wow-view-engine/tools` tools. */
export const ZH_CN_VIEW_ENGINE_TOOL_TITLES: Readonly<Record<string, string>> = {
  catalog_discover: '发现目录与结构',
  field_lookup_values: '查询字段候选项',
  view_inspect: '查看当前视图',
  view_query: '查询并配置视图',
  view_explore: '探索视图',
  view_export: '导出视图数据',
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

/**
 * What a `view_manage` confirmation shows, each fact already written as the
 * user reads it (a view as its title and id); a fact left out has no line.
 */
export interface ManageViewPromptFacts {
  readonly action: string;
  /** The saved view the action acts on. */
  readonly view?: string;
  /** The audience that view has now. */
  readonly audience?: string;
  readonly definition?: string;
  readonly newTitle?: string;
  /** The audience the action gives a view. */
  readonly newAudience?: string;
  readonly dashboard?: string;
  /** The audience of that dashboard. */
  readonly dashboardAudience?: string;
  readonly panel?: string;
  /** What `set_default` makes the default view, or that it clears it. */
  readonly defaultView?: string;
  readonly pendingWrite?: string;
  /** What the store holds now, as a pending write's conflict reported it. */
  readonly stored?: string;
  readonly resolution?: string;
  readonly danger: boolean;
}

const MANAGE_LABELS = {
  en: {
    action: 'Action',
    view: 'View',
    audience: 'Audience',
    definition: 'Definition',
    newTitle: 'New title',
    newAudience: 'New audience',
    dashboard: 'Dashboard',
    dashboardAudience: 'Dashboard audience',
    panel: 'Panel',
    defaultView: 'Default view',
    pendingWrite: 'Pending write',
    stored: 'Stored now',
    resolution: 'Resolution',
  },
  'zh-CN': {
    action: '操作',
    view: '视图',
    audience: '可见范围',
    definition: '视图定义',
    newTitle: '新标题',
    newAudience: '新的可见范围',
    dashboard: '仪表盘',
    dashboardAudience: '仪表盘的可见范围',
    panel: '面板',
    defaultView: '默认视图',
    pendingWrite: '待定的写入',
    stored: '存储中的当前版本',
    resolution: '处理方式',
  },
} as const;

const ZH_CN_SCOPES: Readonly<Record<ViewScope, string>> = {
  personal: '个人',
  shared: '共享',
  system: '系统',
};

/** Words of the `view_manage` prompt that are not a fact's own text. */
export function manageViewWords(locale: ToolLocale): {
  readonly unsaved: string;
  readonly cleared: string;
  audience(scope: ViewScope): string;
} {
  const isZh = locale === 'zh-CN';
  return {
    unsaved: isZh ? '尚未保存' : 'not saved yet',
    cleared: isZh ? '无（清除默认视图）' : 'none (the default is cleared)',
    audience: scope => (isZh ? ZH_CN_SCOPES[scope] : scope),
  };
}

/**
 * Builds the localized confirmation prompt for `view_manage`: one line per
 * fact, every value with its hidden characters spelled out (`visibleText`).
 */
export function buildManageViewConfirmationPrompt(
  locale: ToolLocale,
  facts: ManageViewPromptFacts,
): ToolConfirmationPrompt {
  const isZh = locale === 'zh-CN';
  const labels = MANAGE_LABELS[isZh ? 'zh-CN' : 'en'];
  const actionLabel = isZh
    ? (ZH_CN_MANAGE_ACTIONS[facts.action] ?? facts.action)
    : facts.action;
  const lines: ToolConfirmationLine[] = [
    { label: labels.action, value: visibleText(actionLabel) },
  ];
  const keys = [
    'view',
    'audience',
    'definition',
    'newTitle',
    'newAudience',
    'dashboard',
    'dashboardAudience',
    'panel',
    'defaultView',
    'pendingWrite',
    'stored',
    'resolution',
  ] as const;
  for (const key of keys) {
    const value = facts[key];
    if (value !== undefined)
      lines.push({ label: labels[key], value: visibleText(value) });
  }
  return {
    title: isZh
      ? actionLabel !== ''
        ? `确认视图操作：${visibleText(actionLabel)}`
        : '确认视图操作'
      : `Confirm view ${visibleText(facts.action)}`,
    lines,
    ...(isZh ? { allowLabel: '确认' } : {}),
    tone: facts.danger ? 'danger' : 'default',
    risk: facts.danger ? 'destructive' : 'confirm',
  };
}

/** Builds the prompt of a `view_manage` call that cannot be carried out, saying why. */
export function buildManageViewUnavailablePrompt(
  locale: ToolLocale,
  reason: string,
): ToolConfirmationPrompt {
  return {
    title: locale === 'zh-CN' ? '视图操作无法执行' : 'View action unavailable',
    lines: [{ value: visibleText(reason) }],
    tone: 'danger',
    risk: 'destructive',
  };
}

/** Builds the localized error confirmation prompt when no open form is found for `form_submit`. */
export function buildFormUnavailableConfirmationPrompt(
  locale: ToolLocale,
  formId?: string,
  reason?: string,
): ToolConfirmationPrompt {
  const isZh = locale === 'zh-CN';
  const shownId = formId === undefined ? undefined : visibleText(formId);
  return {
    title: isZh ? '提交表单' : 'Submit Form',
    lines: [
      {
        value:
          reason !== undefined
            ? visibleText(reason)
            : isZh
              ? shownId
                ? `表单「${shownId}」已关闭。`
                : '当前没有打开的表单。'
              : shownId
                ? `Form "${shownId}" is no longer open.`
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
  readonly summary: string;
  /** Marks a sent value of a field the form does not show. */
  readonly hidden: string;
  /** Marks a sent value that is no field of the form. */
  readonly notAField: string;
  readonly targets: string;
  /** Stands for a secret value: sent, bound, never shown. */
  readonly secret: string;
  /** Names the parts of a value that are secret and not shown. */
  readonly secretParts: (paths: string) => string;
} {
  return locale === 'zh-CN'
    ? {
        form: '表单',
        command: '命令',
        targetId: '目标 ID',
        summary: '模型的说明',
        hidden: '（隐藏字段）',
        notAField: '（非表单字段）',
        targets: '目标记录',
        secret: '［敏感值，不显示］',
        secretParts: paths => `（敏感部分不显示：${paths}）`,
      }
    : {
        form: 'Form',
        command: 'Command',
        targetId: 'Target ID',
        summary: "Model's note",
        hidden: ' (hidden field)',
        notAField: ' (not a field of the form)',
        targets: 'Targets',
        secret: '[sensitive value, not shown]',
        secretParts: paths => ` (sensitive parts not shown: ${paths})`,
      };
}

/**
 * Builds the localized confirmation prompt for `form_submit`: its note is
 * always the built-in one, so a note the model wrote is only ever a
 * labelled line among those `lines` holds.
 */
export function buildFormSubmitConfirmationPrompt(
  locale: ToolLocale,
  input: {
    readonly title: string;
    readonly mode: FormMode;
    readonly lines: readonly ToolConfirmationLine[];
    readonly destructive: boolean;
  },
): ToolConfirmationPrompt {
  const isZh = locale === 'zh-CN';
  const title = visibleText(input.title);
  const note = isZh
    ? `确认提交「${title}」（${ZH_CN_FORM_MODES[input.mode]}），发送以上每一个值。`
    : `Submit "${title}" (${input.mode}) with every value listed above.`;

  return {
    title: isZh ? `提交表单：${title}` : `Submit ${title}`,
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
    /** A declared move's lane: its label and its option's value. */
    readonly lane?: { readonly value: string | number; readonly label: string };
    /** A choice action's option. */
    readonly choice?: {
      readonly fieldLabel: string;
      readonly value: string | number;
      readonly label: string;
    };
    /** The question the declared action asks before it runs. */
    readonly question?: { readonly title: string; readonly body?: string };
    readonly hasForm: boolean;
    readonly tone: 'default' | 'danger';
  },
): ToolConfirmationPrompt {
  const isZh = locale === 'zh-CN';
  const lines: ToolConfirmationLine[] = [
    {
      label: isZh ? '操作' : 'Action',
      value: `${visibleText(input.label)} (${visibleText(input.actionId)})`,
    },
    { label: isZh ? '视图' : 'View', value: visibleText(input.definitionId) },
    {
      label: isZh ? '位置' : 'Placement',
      value: isZh ? ZH_CN_ACTION_PLACES[input.place] : input.place,
    },
  ];
  if (input.rowKeys.length > 0) {
    // Every key, never a preview: the run is on each of them, and their
    // count is held to the policy's maxBulkCount.
    const keys = input.rowKeys.map(key => visibleText(String(key))).join(', ');
    lines.push({
      label: isZh ? '记录' : 'Rows',
      value: isZh
        ? `${input.rowKeys.length} 条（${keys}）`
        : `${input.rowKeys.length} (${keys})`,
    });
  }
  if (input.question !== undefined) {
    lines.push({
      label: isZh ? '操作的确认' : 'It asks',
      value:
        input.question.body === undefined
          ? visibleText(input.question.title)
          : `${visibleText(input.question.title)} ${visibleText(input.question.body)}`,
    });
  }
  if (input.choice !== undefined) {
    lines.push({
      label: visibleText(input.choice.fieldLabel),
      value: `${visibleText(input.choice.label)} (${visibleText(String(input.choice.value))})`,
    });
  }
  if (input.moveToLane !== undefined) {
    lines.push({
      label: isZh ? '目标分栏' : 'Target Lane',
      value:
        input.lane !== undefined
          ? `${visibleText(input.lane.label)} (${visibleText(String(input.lane.value))})`
          : visibleText(input.moveToLane),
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
  const label = visibleText(input.label);
  const view = visibleText(input.definitionId);
  return {
    title: isZh ? `执行操作：${label}` : `Run ${label}`,
    lines,
    note: isZh
      ? input.rowKeys.length > 0
        ? `对 ${input.rowKeys.length} 条记录执行「${label}」。`
        : `在「${view}」上执行「${label}」。`
      : input.rowKeys.length > 0
        ? `Run "${label}" on ${input.rowKeys.length} record(s).`
        : `Run "${label}" on ${view}.`,
    tone: input.tone,
    risk: input.tone === 'danger' ? 'destructive' : 'confirm',
    allowLabel: input.hasForm ? (isZh ? '打开表单' : 'Open Form') : label,
  };
}
