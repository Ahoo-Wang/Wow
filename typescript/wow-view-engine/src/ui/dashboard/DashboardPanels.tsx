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

import { useMemo, useState } from 'react';
import type { ReactNode } from 'react';
import Markdown from 'react-markdown';
import { ExternalLinkIcon, ImageOffIcon } from 'lucide-react';
import type { DashboardContentPanel } from '../../model/index.js';
import { isSafeContentUrl } from '../../dashboard/index.js';
import { useSay, useViewMessages } from '../kit/MessagesProvider.js';
import {
  Empty,
  EmptyDescription,
  EmptyHeader,
  EmptyMedia,
} from '../components/empty.js';
import { ItemContent, ItemDescription, ItemTitle } from '../components/item.js';
import type { PanelHeadingLevel } from './DashboardPanelCard.js';
import { RowItem } from '../kit/RowItem.js';
import { cn } from 'cn';
import { Truncated } from '../kit/Truncated.js';

export interface ContentPanelProps {
  panel: DashboardContentPanel;
  /**
   * The level of the heading that names the panel — a note's own headings
   * sit under it (`MarkdownPanel.headingLevel`). `3`, a workbench panel's,
   * by default.
   */
  headingLevel?: PanelHeadingLevel;
}

/**
 * The static panels: a note, a picture, a list of links.
 *
 * `validateDashboard` refuses anything but http, https, mailto and relative
 * paths, and the grid keeps a panel it refused off the screen. These
 * components check again anyway: they are exported on their own, so a host may
 * render one from a config nothing admitted, and a guard that only runs
 * somewhere else is not a guard. A URL that passes still says nothing about
 * the resource behind it, so markdown renders without raw HTML, an image that
 * fails to load shows a placeholder rather than a broken frame, and every link
 * opens with `rel="noopener noreferrer"`.
 */
export function ContentPanel({ panel, headingLevel }: ContentPanelProps) {
  switch (panel.kind) {
    case 'heading':
      return <HeadingPanel content={panel.content} />;
    case 'markdown':
      return (
        <MarkdownPanel content={panel.content} headingLevel={headingLevel} />
      );
    case 'image':
      return (
        <ImagePanel
          src={panel.src}
          alt={panel.alt}
          fit={panel.fit}
          href={panel.href}
          title={panel.title}
        />
      );
    default:
      return <LinksPanel items={panel.items} />;
  }
}

/**
 * Props of `HeadingPanel`.
 * @experimental
 */
export interface HeadingPanelProps {
  content: string;
  /**
   * The level of the heading the title is, for a host that uses it as a
   * section's title: a reader moving by headings finds it in the outline.
   * Without one it is a line of text, not a heading — the grid names a
   * heading card by its panel title instead, so it passes none.
   */
  headingLevel?: PanelHeadingLevel;
}

/**
 * A section's title across the board: one line of plain text, cut short
 * rather than wrapped, since a heading card is one row high. Plain text on
 * purpose — no markdown, no link — so a title is never anything else. On a
 * board the grid draws a heading card as its panel title alone
 * (`DashboardPanelCard`), at the level of every other panel title; this is
 * the same words for a host that renders a content panel by itself.
 * @experimental
 */
export function HeadingPanel({ content, headingLevel }: HeadingPanelProps) {
  const say = useSay();
  const Title: 'p' | `h${PanelHeadingLevel}` =
    headingLevel === undefined ? 'p' : `h${headingLevel}`;
  return (
    <Truncated
      as={Title}
      data-slot="panel-heading"
      className="fve:text-base fve:font-semibold"
      text={say(content)}
    />
  );
}

/**
 * Props of `MarkdownPanel`.
 * @experimental
 */
export interface MarkdownPanelProps {
  content: string;
  /**
   * The level of the heading that names the panel: the note's `#` is one
   * under it, its `##` two, never past `h6` (U-12). A note's `#` drawn as
   * an `h1` sat above the page's own title in the outline, and a reader
   * moving by headings took it for a new page. `3` by default.
   */
  headingLevel?: PanelHeadingLevel;
}

/**
 * Links and images written in the markdown, on the same terms as every other
 * content panel: an unsafe destination costs the link or picture and leaves
 * its words, a safe link opens in its own tab without handing the opener over,
 * and a safe image sends no referrer.
 *
 * Markdown is the one content panel whose URLs are not listed anywhere a
 * config could be checked against — they are inside the prose — so this is
 * where that promise is kept.
 */
const MARKDOWN_COMPONENTS = {
  a({
    href,
    title,
    children,
  }: {
    href?: string;
    title?: string;
    children?: ReactNode;
  }) {
    // `title` is the author's own hint — the check is about where the link
    // goes, so it takes nothing else away from them.
    return href !== undefined && isSafeContentUrl(href) ? (
      <a href={href} title={title} target="_blank" rel="noopener noreferrer">
        {children}
        <NewTabNote />
      </a>
    ) : (
      <span title={title}>{children}</span>
    );
  },
  img({ src, alt, title }: { src?: string; alt?: string; title?: string }) {
    if (src === undefined || !isSafeContentUrl(src)) {
      return alt ? <span title={title}>{alt}</span> : null;
    }
    return (
      <img
        src={src}
        alt={alt ?? ''}
        title={title}
        loading="lazy"
        referrerPolicy="no-referrer"
      />
    );
  },
};

/**
 * What a reader is told before a link takes them out of the page: that it
 * opens a tab of its own. Every link a panel draws opens one, and a reader
 * who cannot see the tab strip would otherwise find the page they were on
 * gone behind another, with Back doing nothing. It is part of the link's
 * name — said, not drawn: the links panel already draws its outward arrow,
 * and a note or a picture has no room for a second glyph.
 */
function NewTabNote() {
  const messages = useViewMessages();
  // The space is inside the hidden span: a name is read as one string, and
  // without it the note runs into the last word of the link.
  return (
    <span className="fve:sr-only"> {messages.label('label.link.new-tab')}</span>
  );
}

/**
 * The type scale inside a markdown panel — what `react-markdown` renders has
 * no classes of its own, so someone has to say how a heading and a list look.
 *
 * `@tailwindcss/typography` is the obvious reuse and it is declined here, for
 * reasons rather than for taste:
 *
 * - **`prose` is an article column, this is a box the user sized.** The
 *   plugin clamps to `max-width: 65ch` and scales around a 16–20px body; even
 *   `prose-sm` gives `h1` about 30px, which is twice the panel's own title
 *   and taller than a short panel has to spare.
 * - **Its colours are a gray ramp, not this package's tokens.** Every
 *   `--tw-prose-*` default is a Tailwind gray, so making it obey
 *   `--foreground` / `--muted-foreground` / `--primary` means redefining
 *   sixteen variables in `styles.css` — more theme than the four rules below,
 *   and a second place where a colour is decided.
 * - **Most of it is for elements this panel does not draw.** Raw HTML is off,
 *   so there is no `figure`, no `lead`, no styled table coming.
 *
 * So the four rules stay explicit, and they are written down here rather than
 * inline: the class list is the decision, and `prose-sm` sat in it for months
 * doing nothing at all, because the plugin it belongs to was never installed.
 */
const MARKDOWN_PROSE =
  "fve:text-sm fve:[&_a]:underline fve:[&_[data-depth='1']]:text-base fve:[&_[data-depth='1']]:font-semibold " +
  "fve:[&_[data-depth='2']]:text-sm fve:[&_[data-depth='2']]:font-semibold fve:[&_ul]:list-disc fve:[&_ul]:pl-4";

type HeadingTag = 'h1' | 'h2' | 'h3' | 'h4' | 'h5' | 'h6';

/**
 * The note's headings under the panel's own: the author's `#` one level
 * under the panel title, drawn by the depth the author wrote
 * (`data-depth`), whatever level the outline gives it.
 */
function shiftedHeadings(under: number) {
  const heading = (depth: number) =>
    function ShiftedHeading({ children }: { children?: ReactNode }) {
      const Tag = `h${Math.min(6, under + depth)}` as HeadingTag;
      return <Tag data-depth={depth}>{children}</Tag>;
    };
  return {
    h1: heading(1),
    h2: heading(2),
    h3: heading(3),
    h4: heading(4),
    h5: heading(5),
    h6: heading(6),
  };
}

/**
 * Markdown with raw HTML left off, which is the whole point of using it.
 * @experimental
 */
export function MarkdownPanel({
  content,
  headingLevel = 3,
}: MarkdownPanelProps) {
  const say = useSay();
  const components = useMemo(
    () => ({ ...MARKDOWN_COMPONENTS, ...shiftedHeadings(headingLevel) }),
    [headingLevel],
  );
  return (
    <div
      data-slot="markdown-panel"
      className={cn(
        'fve:relative fve:flex fve:h-full fve:flex-col fve:gap-2 fve:overflow-auto',
        MARKDOWN_PROSE,
      )}
    >
      <Markdown components={components}>{say(content)}</Markdown>
    </div>
  );
}

/**
 * Props of `ImagePanel`.
 * @experimental
 */
export interface ImagePanelProps {
  src: string;
  alt?: string;
  fit?: 'contain' | 'cover';
  href?: string;
  /**
   * The panel's title, which names the link when the picture has no `alt`
   * of its own to name it with.
   */
  title?: string;
}

/**
 * A board's image panel: a picture, optionally a link.
 *
 * That the picture did not arrive is true of one address. A panel whose
 * address is replaced (「改内容…」, the same panel, so the same instance) is
 * the picture of another address, tried afresh: the address keys the part
 * that holds the failure, so the failure goes with the address it was for,
 * and an error the old load raises late lands on nothing.
 * @experimental
 */
export function ImagePanel({ src, ...rest }: ImagePanelProps) {
  return <AddressedImage key={src} src={src} {...rest} />;
}

/** The picture of one address, and whether it arrived (`ImagePanel`). */
function AddressedImage({
  src,
  alt: givenAlt,
  fit = 'contain',
  href,
  title: givenTitle,
}: ImagePanelProps) {
  const [failed, setFailed] = useState(false);
  const messages = useViewMessages();
  // The author's words, keys said.
  const alt = givenAlt === undefined ? undefined : messages.say(givenAlt);
  const title = givenTitle === undefined ? undefined : messages.say(givenTitle);

  // The same shape every other panel says nothing with: a picture that did
  // not arrive is an empty state, and `Empty` is what this package draws one
  // with (`DashboardGrid` already does, twice). There is no title beside the
  // description, because the `alt` the author wrote is the only wording there
  // is, and repeating "This image could not be loaded" above it would say the
  // failure twice.
  if (failed || !isSafeContentUrl(src))
    return (
      <Empty data-slot="image-panel-placeholder" className="fve:h-full fve:p-4">
        <EmptyHeader>
          <EmptyMedia variant="icon">
            <ImageOffIcon />
          </EmptyMedia>
          <EmptyDescription>
            {alt ?? messages.label('label.image.failed')}
          </EmptyDescription>
        </EmptyHeader>
      </Empty>
    );

  const image = (
    <img
      data-slot="image-panel"
      src={src}
      alt={alt ?? ''}
      loading="lazy"
      referrerPolicy="no-referrer"
      onError={() => setFailed(true)}
      className={cn(
        'fve:h-full fve:w-full',
        fit === 'cover' ? 'fve:object-cover' : 'fve:object-contain',
      )}
    />
  );

  // An unsafe destination costs the link, not the picture.
  if (!href || !isSafeContentUrl(href)) return image;
  // A link's name is the text inside it, and a picture with no `alt` has
  // none: the link was announced as a bare "link". Without the author's
  // words for the picture, it is named by the panel's title, and failing
  // that by what it does.
  return (
    <a
      href={href}
      target="_blank"
      rel="noopener noreferrer"
      className="fve:h-full"
      data-slot="image-panel-link"
    >
      {image}
      {!alt && (
        <span className="fve:sr-only">
          {title ?? messages.label('label.image.link')}
        </span>
      )}
      <NewTabNote />
    </a>
  );
}

/**
 * Props of `LinksPanel`.
 * @experimental
 */
export interface LinksPanelProps {
  items: readonly { label: string; href: string; description?: string }[];
}

/**
 * A list of links, one `Item` per line.
 *
 * A label with a sentence under it is exactly what `Item` draws, so the two
 * hand-written lines — an `<a>` with its own hover rules and a `<p>` under
 * it — are `ItemTitle` and `ItemDescription` now.
 *
 * **The anchor stays around the label, not around the row.** Making the
 * whole `Item` the link is the registry's own shape (`[a]:hover:bg-muted`),
 * and it would grow the target from the words to the line — but a link's
 * accessible name is the text inside it, so the author's sentence would be
 * read out as part of the link's name on every one of them. A bigger target
 * is not worth a name that recites its own description.
 *
 * The `<ul>` stays around the rows as well: `ItemGroup` says `role="list"`
 * over `div`s, and a list of links is a real list.
 * @experimental
 */
export function LinksPanel({ items }: LinksPanelProps) {
  const say = useSay();
  return (
    <ul
      data-slot="links-panel"
      className="fve:relative fve:flex fve:flex-col fve:overflow-auto"
    >
      {items.map(item => (
        <li key={`${item.href}:${item.label}`}>
          <RowItem size="sm" className="fve:px-2 fve:py-1.5">
            <ItemContent className="fve:min-w-0">
              <ItemTitle className="fve:max-w-full">
                {isSafeContentUrl(item.href) ? (
                  <a
                    href={item.href}
                    target="_blank"
                    rel="noopener noreferrer"
                    className="fve:flex fve:min-w-0 fve:items-center fve:gap-1 fve:underline-offset-4 fve:hover:underline"
                  >
                    <Truncated text={say(item.label)} />
                    <ExternalLinkIcon className="fve:size-3" aria-hidden />
                    <NewTabNote />
                  </a>
                ) : (
                  // A destination this package refuses costs the link, not
                  // the words: what is left is a line of quiet text.
                  <Truncated
                    text={say(item.label)}
                    className="fve:text-muted-foreground"
                  />
                )}
              </ItemTitle>
              {item.description && (
                <ItemDescription>{say(item.description)}</ItemDescription>
              )}
            </ItemContent>
          </RowItem>
        </li>
      ))}
    </ul>
  );
}
