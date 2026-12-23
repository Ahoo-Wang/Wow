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

import * as React from 'react';
import { cn } from 'cn';
import { useReferenceLabels } from '../../react/useReferenceLabels.js';
import type { ReferenceLabelReader } from '../../runtime/referenceLabels.js';
import { TooltipProvider } from '../components/tooltip.js';
import { useCalendarYear } from './calendarClock.js';
import type { DisplayContext } from '../../runtime/reading/display.js';
import { CURRENT_YEAR } from './displayTime.js';
import {
  MessagesProvider,
  StartingWords,
  useInheritedLocale,
  useMergedMessages,
  useSay,
} from './MessagesProvider.js';
import type { ViewMessages } from './messages.js';
import { ViewExpandExit } from './ViewExpansion.js';
import {
  SurfaceBrandChartContext,
  SurfaceChangeColorsContext,
  SurfaceDensityContext,
  SurfaceFontContext,
  SurfaceHostTokensContext,
  SurfaceLanguageContext,
  SurfacePresetContext,
  SurfaceColorModeContext,
} from './surfaceContext.js';
import type { ViewDensity, ViewPreset } from './presets.js';
import {
  CHART_TOKENS,
  THEME_ATTRIBUTES,
  type FveToken,
} from '../theme/tokens.js';

/**
 * Light or dark: `light` or `dark` pins it, `system` follows the reader's
 * `prefers-color-scheme`, live — the mode a surface is asked for, and the
 * one a reader picks on `ViewHost` (`useColorMode`).
 */
export type ColorMode = 'system' | 'light' | 'dark';

/** Who paints the mode: the engine, starting from one of the three, or the host. */
export type HostColorMode = ColorMode | 'host';

/** Props of `ViewSurface`. */
export interface ViewSurfaceProps extends React.ComponentProps<'div'> {
  /**
   * Follows the host when left out — a `.dark` class on an ancestor, the
   * host's own switch; set it to pin an embedded view, or to
   * `system` to follow the reader's system on a page with no switch of its
   * own.
   */
  colorMode?: ColorMode;
  /**
   * A preset from `@ahoo-wang/wow-view-engine/themes.css` (or one of the
   * host's own, written the same way), pinned on this surface and on every
   * popup it opens. Left out, the surface takes the preset of its nearest
   * ancestor carrying `data-fve-preset` — `<html>`, as a rule — and its
   * popups do too, so a preset set on a part of the page reaches the popups
   * portalled out of it.
   */
  preset?: ViewPreset;
  /**
   * How dense this surface sits, pinned on it and on every popup it opens
   * (themes.md 2.4). Left out, the surface takes the `data-fve-density` of
   * its nearest ancestor with one — `<html>`, as a rule — or else the
   * density its preset recommends.
   */
  density?: ViewDensity;
  /**
   * The host's own values for this surface alone — any `--fve-*` of the
   * theme's contract (`FveToken`), as a host would set it on `:root` — written
   * on the surface's root and on every popup it opens (theme-architecture.md
   * 7, S2). A popup is portalled to `<body>`, out from under any wrapper the
   * host sets variables on, so a part of the page that should look different
   * says it here rather than on a wrapper. Like the host's `:root`, it beats
   * any preset, the one pinned here included.
   */
  tokens?: Partial<Record<FveToken, string>>;
  /**
   * Wording, merged over what is already in force — the defaults, or an outer
   * `MessagesProvider`; this is also where translation goes.
   */
  messages?: ViewMessages;
  /** The language dates and times show in; the runtime's when left out. */
  locale?: string;
  /**
   * The engine the views inside were opened from, whose starting words
   * (`ViewEngineOptions.text`) say a definition's key where `messages` —
   * and every provider's above — lack it. A `ViewHost`, a
   * workbench and an embed hand them down already; a host that draws
   * parts inside a surface of its own, with no Provider around it, passes
   * its engine here, or those keys show as keys (D2).
   */
  engine?: { startingWord(key: string): string | undefined };
  /**
   * The zone times show in. A workbench passes its engine's, the zone a
   * relative filter is evaluated in, so a row's time reads on the same clock
   * it was filtered by.
   */
  timeZone?: string;
  /**
   * The clock "now" is read from — the engine's `environment`, which a
   * workbench and an embed pass. A table cell leaves out the year of a time
   * in the current one, so a page whose clock is pinned reads the same every
   * day; the runtime's own clock when left out.
   */
  clock?: { now(): Date };
  /**
   * What reference ids read as (`ViewRuntime.labels`): the views
   * inside show a reference field's names from it and draw again as names
   * arrive. A workbench and an embed pass their runtime's; a host drawing
   * parts of its own passes its runtime's here, or ids show as ids. Left
   * out, a surface inside another reads the outer one's.
   */
  labels?: ReferenceLabelReader | null;
  /**
   * Synchronous remote options lookup, matching `DataWorkbench` /
   * `FilterPanel` (`optionsFor`). Table cells and text formatters resolve
   * `remote` fields (including ID arrays) through this lookup before falling
   * back to `labels` or raw IDs. Left out, a surface inside another reads the
   * outer one's.
   */
  optionsFor?: DisplayContext['optionsFor'];
}

/**
 * The boundary every view renders inside.
 *
 * The package's stylesheet hangs every token and every base rule off this
 * element, so importing `@ahoo-wang/wow-view-engine/styles.css` changes
 * nothing about the page around it, and an embedded view can pin its own
 * theme while the rest of the application follows the host.
 *
 * Surfaces do not nest: every workbench and `EmbeddedView` renders one root,
 * and a root inside a root is unsupported. CSS has no nearest-ancestor
 * selector, so the inner root's mode reaches only its own tokens — it
 * redeclares them on itself — while the `dark:` utilities still resolve
 * against the outer root, and an inner surface pinned to the opposite mode is
 * served light tokens under dark utilities (`test/styleBoundary.test.tsx`
 * pins the values).
 *
 * A host that wants this package's primitives in its *own* chrome therefore
 * does not wrap that chrome in a second surface: it puts the `fve-tokens`
 * class on it (D17-10). That boundary carries the tokens, the utilities and
 * the preflight, and nothing of a surface — no paint, no `data-theme`, no
 * pinned mode; it follows a `.dark` ancestor exactly as the surfaces do, and
 * hands every element a surface answers for back to that surface, so a view
 * pinned to the other mode inside it stays that mode throughout.
 */
/**
 * The values of the tokens a chart reads, as the surface's root holds them —
 * one string, equal for two readings of the same theme.
 *
 * The mode alone is not enough to say when to read a chart's colours again:
 * a host that swaps its `--fve-*` (a preset, a brand) changes the tokens and
 * leaves the mode where it was, and a chart that listened for the mode stayed
 * in the old colours while every other part of the view had moved (phase 5,
 * 5A). The library is handed concrete colours, not `var()`s, so the cascade
 * cannot reach it on its own; this is the one thing the context carries for
 * it, and it is a reading of the stylesheet, not a second theme.
 */
const SurfaceTokensContext = React.createContext<string | undefined>(undefined);

export function useSurfaceTokens(): string | undefined {
  return React.useContext(SurfaceTokensContext);
}

/**
 * The tokens `useSurfaceTokens` reads: the chart's own, and the two grounds
 * a chart stands on (a workbench's page, a panel's card), whose paint it
 * reads for the halo round a value label.
 */
const WATCHED_TOKENS = [...CHART_TOKENS, '--background', '--card'];

interface ResolvedTheme {
  mode: 'light' | 'dark';
  tokens: string;
  /** The `data-fve-preset` on the root or its nearest ancestor with one. */
  preset: string | undefined;
  /** The same for `data-fve-change-colors`. */
  changeColors: string | undefined;
  /** The same for `data-fve-density`. */
  density: string | undefined;
  /** The same for `data-fve-brand-chart` (`''` when it is there bare). */
  brandChart: string | undefined;
  /** The root's computed `font-family`; `undefined` where none resolves. */
  font: string | undefined;
}

/** An attribute's value on the element or its nearest ancestor with one. */
function inherited(element: Element, attribute: string): string | undefined {
  return (
    element.closest(`[${attribute}]`)?.getAttribute(attribute) ?? undefined
  );
}

/**
 * The mode the cascade gave this element, read back off it, and the tokens a
 * chart reads (`useSurfaceTokens`).
 *
 * The stylesheet stays the one source of truth: its dark token block sets
 * `color-scheme: dark` and its light one `color-scheme: light`, so the
 * computed value answers the question the selectors already decided — no
 * second implementation of `.dark`, `data-theme` and their precedence in
 * JavaScript. What decides it is an attribute on the element or on one of its
 * ancestors, so each of them is observed for a change to one of
 * `THEME_ATTRIBUTES` rather than the whole document subtree (a stylesheet
 * swapped with no attribute changing is invisible to this, and the design
 * says so); a change that
 * leaves both readings as they were renders nothing.
 */
function useResolvedTheme(
  rootRef: React.RefObject<HTMLDivElement | null>,
): ResolvedTheme | undefined {
  const [resolved, setResolved] = React.useState<ResolvedTheme>();
  React.useEffect(() => {
    const el = rootRef.current;
    if (!el) return;
    const read = () => {
      const style = getComputedStyle(el);
      const next: ResolvedTheme = {
        mode: style.colorScheme === 'dark' ? 'dark' : 'light',
        tokens: WATCHED_TOKENS.map(name =>
          style.getPropertyValue(name).trim(),
        ).join(';'),
        preset: inherited(el, 'data-fve-preset'),
        changeColors: inherited(el, 'data-fve-change-colors'),
        density: inherited(el, 'data-fve-density'),
        brandChart: inherited(el, 'data-fve-brand-chart'),
        font: style.fontFamily || undefined,
      };
      setResolved(previous =>
        previous?.mode === next.mode &&
        previous.tokens === next.tokens &&
        previous.preset === next.preset &&
        previous.changeColors === next.changeColors &&
        previous.density === next.density &&
        previous.brandChart === next.brandChart &&
        previous.font === next.font
          ? previous
          : next,
      );
    };
    read();
    const observers: MutationObserver[] = [];
    for (let node: Element | null = el; node; node = node.parentElement) {
      const observer = new MutationObserver(read);
      observer.observe(node, {
        attributes: true,
        attributeFilter: [...THEME_ATTRIBUTES],
      });
      observers.push(observer);
    }
    return () => {
      for (const observer of observers) observer.disconnect();
    };
  }, [rootRef]);
  return resolved;
}

const DARK_QUERY = '(prefers-color-scheme: dark)';

function darkMedia(): MediaQueryList | null {
  return typeof window !== 'undefined' &&
    typeof window.matchMedia === 'function'
    ? window.matchMedia(DARK_QUERY)
    : null;
}

function subscribeToSystem(change: () => void): () => void {
  const list = darkMedia();
  list?.addEventListener('change', change);
  return () => list?.removeEventListener('change', change);
}

function systemMode(): 'light' | 'dark' {
  return darkMedia()?.matches ? 'dark' : 'light';
}

/**
 * The mode `colorMode` pins the root to, `system` answered from the reader's
 * `prefers-color-scheme` and followed live.
 *
 * The answer is written as the same `data-theme` a pinned mode writes, so the
 * stylesheet keeps its one set of dark selectors — no second, media-wrapped
 * copy of the dark token block and the `dark:` variant to keep in step — and
 * the popups, the charts and the observer above see an ordinary pinned mode.
 * It is read during render (`useSyncExternalStore`), so the first paint is
 * already in the right mode. Where the platform cannot say (no `matchMedia`, a
 * server render) the answer is light, the stylesheet's own default.
 */
function usePinnedMode(
  colorMode: ColorMode | undefined,
): 'light' | 'dark' | undefined {
  const system = React.useSyncExternalStore(
    subscribeToSystem,
    systemMode,
    () => 'light' as const,
  );
  return colorMode === 'system' ? system : colorMode;
}

const SurfaceDisplayContext = React.createContext<DisplayContext>({});

/**
 * Module-private tag on the surface's `display` object carrying the
 * reference-label cache version: read by nothing outside, and kept on the
 * returned object so the React Compiler tracks `version` as a real dependency
 * and hands consumers a new context whenever a name arrives (#8207).
 */
const LABELS_VERSION = Symbol('labelsVersion');

/** The language and zone the nearest surface shows values in. */
export function useSurfaceDisplay(): DisplayContext {
  return React.useContext(SurfaceDisplayContext);
}

/**
 * The boundary a view draws inside: its theme, wording, language and time zone.
 */
export function ViewSurface({ engine, ...props }: ViewSurfaceProps) {
  return (
    <StartingWords engine={engine}>
      <Surface {...props} />
    </StartingWords>
  );
}

function Surface({
  className,
  colorMode,
  preset,
  density,
  tokens,
  messages,
  locale,
  timeZone,
  clock,
  labels: own,
  optionsFor: ownOptionsFor,
  children,
  style,
  ref,
  lang,
  ...props
}: Omit<ViewSurfaceProps, 'engine'>) {
  const rootRef = React.useRef<HTMLDivElement>(null);
  const resolved = useResolvedTheme(rootRef);
  const pinned = usePinnedMode(colorMode);
  // A surface given no language shows values in the one a provider above
  // it set (`ViewHost`'s `locale`), as its wording follows it.
  const inherited = useInheritedLocale();
  const language = locale ?? inherited;
  // The definition's words as this surface's wording says them.
  const catalogue = useMergedMessages(messages, locale);
  const say = useSay(catalogue);
  // The language those words are in: the catalogue says which it is
  // (`label.language`), so a Chinese catalogue inside an English page is read
  // as Chinese (WCAG 3.1.2). A host that knows better — a translation that
  // did not set the key — passes `lang` itself, and that wins.
  const wordsIn = lang ?? catalogue['label.language'];
  // The names of reference ids, followed: a new context each time one
  // arrives, so every reading under the surface draws again.
  const outerDisplay = React.useContext(SurfaceDisplayContext);
  const labels = own ?? outerDisplay.labels;
  const optionsFor = ownOptionsFor ?? outerDisplay.optionsFor;
  const version = useReferenceLabels(labels);
  const year = useCalendarYear(clock, timeZone);
  const display = React.useMemo<DisplayContext>(
    () => ({
      locale: language,
      timeZone,
      say,
      clock,
      ...(labels ? { labels } : {}),
      ...(optionsFor ? { optionsFor } : {}),
      [LABELS_VERSION]: version,
      [CURRENT_YEAR]: year,
    }),
    [language, timeZone, say, clock, labels, optionsFor, version, year],
  );
  // The surface keeps its own handle on the root — the resolved theme is read
  // off it — and hands the caller the same element. A caller's ref cannot
  // simply arrive in `...props` and win: it would replace this one, and the
  // theme would stop following the cascade.
  //
  // It always returns a cleanup, which means React never calls it with null
  // and detaching is this function's own job. That is also how a caller's
  // cleanup survives: React 19 lets a callback ref return one — a host
  // installing a `ResizeObserver` on the root returns its disconnect — and a
  // merge that dropped the return value would leave that observer running
  // for the life of the page.
  const attach = React.useCallback(
    (node: HTMLDivElement | null) => {
      rootRef.current = node;
      const released = typeof ref === 'function' ? ref(node) : undefined;
      if (ref && typeof ref !== 'function') ref.current = node;
      return () => {
        rootRef.current = null;
        if (typeof released === 'function') released();
        else if (typeof ref === 'function') ref(null);
        else if (ref) ref.current = null;
      };
    },
    [ref],
  );
  return (
    <div
      data-slot="view-surface"
      lang={wordsIn}
      data-theme={pinned}
      data-fve-preset={preset}
      data-fve-density={density}
      className={cn(
        'fve-root fve:flex fve:min-h-0 fve:flex-col fve:gap-3',
        className,
      )}
      // The host's values under the caller's own style, so a caller that
      // sets the same variable in `style` still says the last word.
      style={tokens ? { ...tokens, ...style } : style}
      {...props}
      ref={attach}
    >
      <SurfaceLanguageContext.Provider value={wordsIn}>
        <SurfaceColorModeContext.Provider value={pinned ?? resolved?.mode}>
          <SurfacePresetContext.Provider value={preset ?? resolved?.preset}>
            <SurfaceChangeColorsContext.Provider value={resolved?.changeColors}>
              <SurfaceBrandChartContext.Provider value={resolved?.brandChart}>
                <SurfaceDensityContext.Provider
                  value={density ?? resolved?.density}
                >
                  <SurfaceTokensContext.Provider value={resolved?.tokens}>
                    <SurfaceFontContext.Provider value={resolved?.font}>
                      <SurfaceHostTokensContext.Provider value={tokens}>
                        <SurfaceDisplayContext.Provider value={display}>
                          <MessagesProvider messages={messages} locale={locale}>
                            <TooltipProvider>
                              {/* Hidden until `useViewExpansion` finds that this surface
                    fills the screen with its control left underneath it; see
                    `ViewExpandExit`. It is a direct child of the root because
                    the stylesheet places it as one of the root's flex items,
                    and it stays out of the page — and out of the a11y tree —
                    the rest of the time. */}
                              <ViewExpandExit />
                              {children}
                            </TooltipProvider>
                          </MessagesProvider>
                        </SurfaceDisplayContext.Provider>
                      </SurfaceHostTokensContext.Provider>
                    </SurfaceFontContext.Provider>
                  </SurfaceTokensContext.Provider>
                </SurfaceDensityContext.Provider>
              </SurfaceBrandChartContext.Provider>
            </SurfaceChangeColorsContext.Provider>
          </SurfacePresetContext.Provider>
        </SurfaceColorModeContext.Provider>
      </SurfaceLanguageContext.Provider>
    </div>
  );
}
