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
  type DashboardLink,
  type DashboardPanel,
  type OwnedView,
  type PanelBinding,
  type PanelLayout,
} from '../model/index.js';
import type { NewContentPanel, NewPanel } from '../dashboard/index.js';
import { isRecordObject } from './text.js';

const MARKDOWN_LINK_RE = /\]\(\s*(?:<([^>]+)>|([^)\s]+))/g;
const MARKDOWN_REF_DEF_RE = /^\s*\[[^\]]+\]:\s*(?:<([^>]+)>|(\S+))/gm;
const MARKDOWN_AUTOLINK_RE = /<([a-zA-Z][a-zA-Z0-9+.-]*:[^>]+)>/g;
const HTML_URL_ATTR_RE =
  /\b(?:href|src)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))/gi;

const IMAGE_FITS: ReadonlySet<string> = new Set(['contain', 'cover']);
const CONTENT_KEYS = ['content', 'src', 'alt', 'fit', 'href', 'items'] as const;

/**
 * Validates that a dashboard content-panel URL uses only `http:`, `https:`,
 * a relative path, or a hash fragment — rejecting `javascript:`, `vbscript:`,
 * `data:text/html`, `data:image/svg+xml`, and all other non-HTTP schemes.
 */
export function isSafePanelUrl(raw: string): boolean {
  // Strip ASCII control characters & trim whitespace so obfuscations like
  // "java\tscript:..." or " javascript:..." cannot bypass scheme checks.
  // eslint-disable-next-line no-control-regex
  const cleaned = raw.replace(/[\u0000-\u001f\u007f]/g, '').trim();
  if (cleaned === '') return false;
  if (cleaned.startsWith('#')) return true;
  if (/^[/\\]{2}/.test(cleaned) || cleaned.startsWith('\\')) return false;
  if (
    cleaned.startsWith('/') ||
    cleaned.startsWith('./') ||
    cleaned.startsWith('../')
  ) {
    return true;
  }
  const schemeMatch = /^([a-zA-Z][a-zA-Z0-9+.-]*):/.exec(cleaned);
  if (schemeMatch) {
    const scheme = schemeMatch[1].toLowerCase();
    return scheme === 'http' || scheme === 'https';
  }
  // Reject colon before first path/query/hash delimiter (malformed scheme).
  const firstDelimiter = cleaned.search(/[/?#]/);
  const head =
    firstDelimiter === -1 ? cleaned : cleaned.slice(0, firstDelimiter);
  return !head.includes(':');
}

function findUnsafeMarkdownUrl(content: string): string | null {
  for (const regex of [
    MARKDOWN_LINK_RE,
    MARKDOWN_REF_DEF_RE,
    MARKDOWN_AUTOLINK_RE,
    HTML_URL_ATTR_RE,
  ]) {
    regex.lastIndex = 0;
    let match: RegExpExecArray | null;
    while ((match = regex.exec(content)) !== null) {
      const candidate = match[1] ?? match[2] ?? match[3] ?? '';
      if (!isSafePanelUrl(candidate)) {
        return candidate;
      }
    }
  }
  return null;
}

/** Validates all URL-bearing fields inside a dashboard `panelSpec`. */
export function validatePanelSpecUrls(
  spec: Readonly<Record<string, unknown>>,
): string | null {
  if (typeof spec.src === 'string' && !isSafePanelUrl(spec.src)) {
    return `Unsafe panel image src URL rejected: "${spec.src}". Only http:, https:, relative, or hash URLs are allowed.`;
  }
  if (typeof spec.href === 'string' && !isSafePanelUrl(spec.href)) {
    return `Unsafe panel href URL rejected: "${spec.href}". Only http:, https:, relative, or hash URLs are allowed.`;
  }
  if (Array.isArray(spec.items)) {
    for (const item of spec.items) {
      if (
        isRecordObject(item) &&
        typeof item.href === 'string' &&
        !isSafePanelUrl(item.href)
      ) {
        return `Unsafe link panel item href URL rejected: "${item.href}". Only http:, https:, relative, or hash URLs are allowed.`;
      }
    }
  }
  if (
    isRecordObject(spec.click) &&
    typeof spec.click.url === 'string' &&
    !isSafePanelUrl(spec.click.url)
  ) {
    return `Unsafe panel click url rejected: "${spec.click.url}". Only http:, https:, relative, or hash URLs are allowed.`;
  }
  if (typeof spec.content === 'string') {
    const bad = findUnsafeMarkdownUrl(spec.content);
    if (bad !== null) {
      return `Unsafe URL in markdown content rejected: "${bad}". Only http:, https:, relative, or hash URLs are allowed.`;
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
    if (typeof entry.href !== 'string' || !isSafePanelUrl(entry.href))
      return invalid(
        `panelSpec.items[${i}].href must be a safe non-empty URL string.`,
      );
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
