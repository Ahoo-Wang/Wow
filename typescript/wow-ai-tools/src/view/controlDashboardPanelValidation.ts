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
  DASHBOARD_GRID_COLUMNS,
  MAX_HEADING_LENGTH,
  MAX_MARKDOWN_LENGTH,
  MAX_PANEL_LINKS,
} from '@ahoo-wang/wow-view-engine/spi';
import type {
  DashboardLink,
  DashboardPanel,
  OwnedView,
  PanelBinding,
  PanelLayout,
} from '@ahoo-wang/wow-view-engine';
import type { NewContentPanel, NewPanel } from '@ahoo-wang/wow-view-engine';
import {
  allowedUrlsText,
  clickUrlProblem,
  contentUrlProblem,
  markdownUrlProblem,
  type ContentUrlRule,
} from './contentUrls.js';
import { isRecordObject } from './text.js';

const IMAGE_FITS: ReadonlySet<string> = new Set(['contain', 'cover']);
const CONTENT_KEYS = ['content', 'src', 'alt', 'fit', 'href', 'items'] as const;
const ADD_PANEL_UPDATE_ONLY = ['layout', 'presentation', 'click'] as const;
const VIEW_ONLY_UPDATE_KEYS = ['presentation', 'click', 'instanceId'] as const;

/** Refuses update-only panelSpec members on `add_panel` before a panel is added. */
export function addPanelMemberError(
  spec: Readonly<Record<string, unknown>>,
): { readonly message: string; readonly hint: string } | null {
  const rejected = ADD_PANEL_UPDATE_ONLY.filter(key => spec[key] !== undefined);
  if (rejected.length === 0) return null;
  return {
    message: `action="add_panel" does not accept ${rejected.map(key => `panelSpec.${key}`).join(', ')}.`,
    hint: 'Add the panel first, then call dashboard_control(action: "update_panel", panelId: "<new panelId>", panelSpec: { ... }) with layout, presentation, or click.',
  };
}

/** Resolves and checks `tabId` / `panelSpec.tabId` for `add_panel`. */
export function resolveAddPanelTabId(
  argTabId: unknown,
  specTabId: unknown,
):
  | { readonly ok: true; readonly tabId: string | undefined }
  | { readonly ok: false; readonly message: string; readonly hint?: string } {
  const check = (value: unknown, label: string) =>
    value !== undefined && (typeof value !== 'string' || value.trim() === '')
      ? `${label} must be a non-empty string.`
      : null;
  const bad = check(argTabId, 'tabId') ?? check(specTabId, 'panelSpec.tabId');
  if (bad) return { ok: false, message: bad };
  if (
    typeof argTabId === 'string' &&
    typeof specTabId === 'string' &&
    argTabId !== specTabId
  ) {
    return {
      ok: false,
      message: `tabId ("${argTabId}") and panelSpec.tabId ("${specTabId}") must not differ.`,
      hint: 'Pass the target tab ID once (either tabId or panelSpec.tabId).',
    };
  }
  return {
    ok: true,
    tabId:
      typeof argTabId === 'string'
        ? argTabId
        : (specTabId as string | undefined),
  };
}

/** Refuses `owned` on any panel and view-only members on non-view panels in `update_panel`. */
export function updatePanelMemberError(
  existing: DashboardPanel,
  spec: Readonly<Record<string, unknown>>,
): { readonly message: string; readonly hint: string } | null {
  if (spec.owned !== undefined) {
    return {
      message: 'panelSpec.owned cannot be updated via update_panel.',
      hint: 'Edit the owned view directly, or remove and add a new panel.',
    };
  }
  if (existing.kind !== 'view') {
    const viewOnly = VIEW_ONLY_UPDATE_KEYS.filter(
      key => spec[key] !== undefined,
    );
    if (viewOnly.length > 0) {
      return {
        message: `View-only field(s) (${viewOnly.join(', ')}) cannot be updated on ${existing.kind} panel "${existing.id}".`,
        hint: 'presentation, click, and instanceId apply only to view panels.',
      };
    }
  }
  return null;
}

function urlRefused(
  where: string,
  url: string,
  reason: string,
  rule: ContentUrlRule,
): string {
  return `${where} "${url}" was refused: ${reason}. ${allowedUrlsText(rule)}`;
}

/**
 * Checks every URL a `panelSpec` writes — an image's `src` and `href`, each
 * link's `href`, a page click's `url`, and, for a panel of `kind`
 * `markdown`, each destination inside its `content` — against the tools'
 * URL rule (`contentUrls.ts`); the first one refused, with why, or `null`.
 */
export function validatePanelSpecUrls(
  spec: Readonly<Record<string, unknown>>,
  rule: ContentUrlRule,
  kind: unknown,
): string | null {
  const single: [string, unknown][] = [
    ['panelSpec.src', spec.src],
    ['panelSpec.href', spec.href],
  ];
  if (Array.isArray(spec.items)) {
    spec.items.forEach((item, i) => {
      if (isRecordObject(item)) {
        single.push([`panelSpec.items[${i}].href`, item.href]);
      }
    });
  }
  for (const [where, url] of single) {
    if (typeof url !== 'string') continue;
    const reason = contentUrlProblem(url, rule);
    if (reason !== null) return urlRefused(where, url, reason, rule);
  }
  if (isRecordObject(spec.click) && typeof spec.click.url === 'string') {
    const reason = clickUrlProblem(spec.click.url, rule);
    if (reason !== null) {
      return urlRefused('panelSpec.click.url', spec.click.url, reason, rule);
    }
  }
  // A note over the length a panel holds is refused by its kind's check,
  // and never parsed here.
  // Only a markdown panel draws links from its `content`; a heading draws
  // it as text.
  if (
    kind === 'markdown' &&
    typeof spec.content === 'string' &&
    spec.content.length <= MAX_MARKDOWN_LENGTH
  ) {
    const bad = markdownUrlProblem(spec.content, rule);
    if (bad !== null && bad.url === '') {
      return `panelSpec.content was refused: ${bad.reason}.`;
    }
    if (bad !== null) {
      return urlRefused(
        'A link or image in panelSpec.content',
        bad.url,
        bad.reason,
        rule,
      );
    }
  }
  return null;
}

function invalid(message: string) {
  return { ok: false as const, message };
}

function invalidPatch(
  code: 'invalid_arguments' | 'unsupported',
  message: string,
) {
  return { ok: false as const, code, message };
}

function validateLinksItems(
  raw: unknown,
):
  | { readonly ok: true; readonly items: DashboardLink[] }
  | { readonly ok: false; readonly message: string } {
  if (!Array.isArray(raw)) {
    return invalid(
      'panelSpec.items must be an array of { label, href, description? }.',
    );
  }
  if (raw.length > MAX_PANEL_LINKS) {
    return invalid(
      `panelSpec.items exceeds the maximum of ${MAX_PANEL_LINKS} links.`,
    );
  }
  const items: DashboardLink[] = [];
  for (let i = 0; i < raw.length; i += 1) {
    const entry = raw[i];
    if (!isRecordObject(entry))
      return invalid(
        `panelSpec.items[${i}] must be an object with label and href.`,
      );
    if (typeof entry.label !== 'string' || entry.label.trim() === '')
      return invalid(`panelSpec.items[${i}].label must be a non-empty string.`);
    // Where it leads is checked by `validatePanelSpecUrls`, which every
    // caller runs first.
    if (typeof entry.href !== 'string' || entry.href.trim() === '')
      return invalid(`panelSpec.items[${i}].href must be a non-empty string.`);
    if (
      entry.description !== undefined &&
      typeof entry.description !== 'string'
    )
      return invalid(`panelSpec.items[${i}].description must be a string.`);
    items.push({
      label: entry.label,
      href: entry.href,
      ...(entry.description === undefined
        ? {}
        : { description: entry.description }),
    });
  }
  return { ok: true, items };
}

/** Validates and normalizes a `NewPanel` payload for `add_panel`. */
export function validateNewPanel(
  spec: Readonly<Record<string, unknown>>,
):
  | { readonly ok: true; readonly panel: NewPanel }
  | { readonly ok: false; readonly message: string } {
  const kind = spec.kind;
  if (typeof spec.title !== 'undefined' && typeof spec.title !== 'string') {
    return { ok: false, message: 'panelSpec.title must be a string.' };
  }
  const titlePart =
    typeof spec.title === 'string' && spec.title.trim() !== ''
      ? { title: spec.title }
      : {};

  if (kind === 'heading' || kind === 'markdown') {
    if (typeof spec.content !== 'string') {
      return {
        ok: false,
        message: `panelSpec for kind="${kind}" requires a string "content".`,
      };
    }
    const maxLen =
      kind === 'heading' ? MAX_HEADING_LENGTH : MAX_MARKDOWN_LENGTH;
    if (spec.content.length > maxLen) {
      return {
        ok: false,
        message: `panelSpec.content exceeds the maximum length of ${maxLen} characters for kind="${kind}".`,
      };
    }
    return { ok: true, panel: { kind, content: spec.content, ...titlePart } };
  }

  if (kind === 'image') {
    if (typeof spec.src !== 'string' || spec.src.trim() === '') {
      return {
        ok: false,
        message:
          'panelSpec for kind="image" requires a non-empty safe URL "src".',
      };
    }
    if (spec.alt !== undefined && typeof spec.alt !== 'string') {
      return { ok: false, message: 'panelSpec.alt must be a string.' };
    }
    if (
      spec.fit !== undefined &&
      (typeof spec.fit !== 'string' || !IMAGE_FITS.has(spec.fit))
    ) {
      return {
        ok: false,
        message: 'panelSpec.fit must be "contain" or "cover".',
      };
    }
    if (spec.href !== undefined && typeof spec.href !== 'string') {
      return { ok: false, message: 'panelSpec.href must be a string URL.' };
    }
    return {
      ok: true,
      panel: {
        kind: 'image',
        src: spec.src,
        ...(spec.alt === undefined ? {} : { alt: spec.alt }),
        ...(spec.fit === undefined
          ? {}
          : { fit: spec.fit as 'contain' | 'cover' }),
        ...(spec.href === undefined ? {} : { href: spec.href }),
        ...titlePart,
      },
    };
  }

  if (kind === 'links') {
    const validated = validateLinksItems(spec.items);
    if (!validated.ok) return validated;
    return {
      ok: true,
      panel: { kind: 'links', items: validated.items, ...titlePart },
    };
  }

  if (kind === 'view') {
    return validateNewViewPanel(spec, titlePart);
  }

  return {
    ok: false,
    message: `Unsupported panelSpec.kind "${typeof kind === 'string' ? kind : typeof kind}". Expected one of: view, heading, markdown, image, links.`,
  };
}

function validateNewViewPanel(
  spec: Readonly<Record<string, unknown>>,
  titlePart: { title?: string },
):
  | { readonly ok: true; readonly panel: NewPanel }
  | { readonly ok: false; readonly message: string } {
  const hasInstanceId =
    typeof spec.instanceId === 'string' && spec.instanceId.trim() !== '';
  const hasOwned = spec.owned !== undefined;
  if (hasInstanceId && hasOwned) {
    return {
      ok: false,
      message:
        'panelSpec for kind="view" must specify either "instanceId" or "owned", not both.',
    };
  }
  if (!hasInstanceId && !hasOwned) {
    return {
      ok: false,
      message:
        'panelSpec for kind="view" requires either a non-empty "instanceId" or an "owned" { definitionId, config } view.',
    };
  }
  let bindingsPart: { bindings: PanelBinding[] } | Record<string, never> = {};
  if (spec.bindings !== undefined) {
    if (!Array.isArray(spec.bindings)) {
      return { ok: false, message: 'panelSpec.bindings must be an array.' };
    }
    const bindings: PanelBinding[] = [];
    for (const entry of spec.bindings) {
      if (
        !isRecordObject(entry) ||
        typeof entry.dashboardField !== 'string' ||
        typeof entry.panelField !== 'string'
      ) {
        return {
          ok: false,
          message:
            'Each panelSpec.bindings entry must have string dashboardField and panelField.',
        };
      }
      bindings.push({
        dashboardField: entry.dashboardField,
        panelField: entry.panelField,
      });
    }
    bindingsPart = { bindings };
  }
  if (hasInstanceId) {
    return {
      ok: true,
      panel: {
        kind: 'view',
        instanceId: spec.instanceId as string,
        ...titlePart,
        ...bindingsPart,
      },
    };
  }
  if (
    !isRecordObject(spec.owned) ||
    typeof spec.owned.definitionId !== 'string' ||
    spec.owned.definitionId.trim() === '' ||
    !isRecordObject(spec.owned.config)
  ) {
    return {
      ok: false,
      message:
        'panelSpec.owned must be an object with non-empty string "definitionId" and object "config".',
    };
  }
  return {
    ok: true,
    panel: {
      kind: 'view',
      owned: spec.owned as unknown as OwnedView,
      ...titlePart,
      ...bindingsPart,
    },
  };
}

/** Validates grid geometry `{ x, y, w, h, fixedHeight? }` for `update_panel`. */
export function validateLayout(
  raw: unknown,
):
  | { readonly ok: true; readonly layout: PanelLayout }
  | { readonly ok: false; readonly message: string } {
  if (!isRecordObject(raw)) {
    return {
      ok: false,
      message:
        'panelSpec.layout must be an object with integer { x, y, w, h }.',
    };
  }
  const { x, y, w, h, fixedHeight } = raw;
  if (
    typeof x !== 'number' ||
    typeof y !== 'number' ||
    typeof w !== 'number' ||
    typeof h !== 'number' ||
    !Number.isInteger(x) ||
    !Number.isInteger(y) ||
    !Number.isInteger(w) ||
    !Number.isInteger(h) ||
    x < 0 ||
    y < 0 ||
    w < 1 ||
    h < 1 ||
    x + w > DASHBOARD_GRID_COLUMNS
  ) {
    return {
      ok: false,
      message: `panelSpec.layout requires integer x >= 0, y >= 0, w >= 1, h >= 1 with x + w <= ${DASHBOARD_GRID_COLUMNS}.`,
    };
  }
  if (fixedHeight !== undefined && typeof fixedHeight !== 'boolean') {
    return {
      ok: false,
      message: 'panelSpec.layout.fixedHeight must be a boolean.',
    };
  }
  return {
    ok: true,
    layout: {
      x,
      y,
      w,
      h,
      ...(fixedHeight === undefined ? {} : { fixedHeight }),
    },
  };
}

/** Builds a whitelisted content-only patch for `runtime.editPanelContent`. */
export function buildContentPatch(
  existing: DashboardPanel,
  spec: Readonly<Record<string, unknown>>,
):
  | {
      readonly ok: true;
      readonly patch: Partial<NewContentPanel>;
      readonly hasContentChange: boolean;
    }
  | {
      readonly ok: false;
      readonly code: 'invalid_arguments' | 'unsupported';
      readonly message: string;
    } {
  const presentKeys = CONTENT_KEYS.filter(key => spec[key] !== undefined);
  if (presentKeys.length === 0) {
    return { ok: true, patch: {}, hasContentChange: false };
  }
  if (existing.kind === 'view') {
    return {
      ok: false,
      code: 'unsupported',
      message: `Content field(s) (${presentKeys.join(', ')}) cannot be updated on view panel "${existing.id}".`,
    };
  }

  if (existing.kind === 'heading' || existing.kind === 'markdown') {
    const unsupported = presentKeys.filter(key => key !== 'content');
    if (unsupported.length > 0) {
      return {
        ok: false,
        code: 'invalid_arguments',
        message: `Panel "${existing.id}" (kind="${existing.kind}") only supports updating "content", not: ${unsupported.join(', ')}.`,
      };
    }
    if (typeof spec.content !== 'string') {
      return {
        ok: false,
        code: 'invalid_arguments',
        message: 'panelSpec.content must be a string.',
      };
    }
    const maxLen =
      existing.kind === 'heading' ? MAX_HEADING_LENGTH : MAX_MARKDOWN_LENGTH;
    if (spec.content.length > maxLen) {
      return {
        ok: false,
        code: 'invalid_arguments',
        message: `panelSpec.content exceeds the maximum length of ${maxLen} characters for kind="${existing.kind}".`,
      };
    }
    return {
      ok: true,
      patch: { content: spec.content },
      hasContentChange: true,
    };
  }

  if (existing.kind === 'image') {
    const allowed = new Set<string>(['src', 'alt', 'fit', 'href']);
    const unsupported = presentKeys.filter(key => !allowed.has(key));
    if (unsupported.length > 0) {
      return {
        ok: false,
        code: 'invalid_arguments',
        message: `Image panel "${existing.id}" does not support content field(s): ${unsupported.join(', ')}.`,
      };
    }
    const patch: Record<string, unknown> = {};
    if (spec.src !== undefined) {
      if (typeof spec.src !== 'string' || spec.src.trim() === '') {
        return {
          ok: false,
          code: 'invalid_arguments',
          message: 'panelSpec.src must be a non-empty safe URL string.',
        };
      }
      patch.src = spec.src;
    }
    if (spec.alt !== undefined) {
      if (spec.alt !== null && typeof spec.alt !== 'string') {
        return {
          ok: false,
          code: 'invalid_arguments',
          message: 'panelSpec.alt must be a string or null.',
        };
      }
      patch.alt = spec.alt === null ? undefined : spec.alt;
    }
    if (spec.fit !== undefined) {
      if (
        spec.fit !== null &&
        (typeof spec.fit !== 'string' || !IMAGE_FITS.has(spec.fit))
      ) {
        return {
          ok: false,
          code: 'invalid_arguments',
          message: 'panelSpec.fit must be "contain", "cover", or null.',
        };
      }
      patch.fit = spec.fit === null ? undefined : spec.fit;
    }
    if (spec.href !== undefined) {
      if (spec.href !== null && typeof spec.href !== 'string') {
        return {
          ok: false,
          code: 'invalid_arguments',
          message: 'panelSpec.href must be a safe URL string or null.',
        };
      }
      patch.href = spec.href === null ? undefined : spec.href;
    }
    return {
      ok: true,
      patch: patch as Partial<NewContentPanel>,
      hasContentChange: true,
    };
  }

  const unsupported = presentKeys.filter(key => key !== 'items');
  if (unsupported.length > 0) {
    return invalidPatch(
      'invalid_arguments',
      `Links panel "${existing.id}" only supports updating "items", not: ${unsupported.join(', ')}.`,
    );
  }
  const validated = validateLinksItems(spec.items);
  if (!validated.ok)
    return invalidPatch('invalid_arguments', validated.message);
  return {
    ok: true,
    patch: { items: validated.items },
    hasContentChange: true,
  };
}
