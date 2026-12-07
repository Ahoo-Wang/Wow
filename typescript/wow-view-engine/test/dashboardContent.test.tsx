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

import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import {
  HeadingPanel,
  ImagePanel,
  LinksPanel,
  MarkdownPanel,
} from '../src/ui/index.js';
import { ContentPanel } from '../src/ui/dashboard/DashboardPanels.js';

afterEach(cleanup);

/**
 * A link's name with the note that it opens a tab of its own. The note is a
 * hidden span of its own, and jsdom's name computation drops the space a
 * browser keeps between it and the words before it, so the space is
 * optional here — what is held is that the note is part of the name.
 */
function newTab(name: string): RegExp {
  const words = name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  return new RegExp(`^${words} ?\\(opens in a new tab\\)$`);
}

/**
 * The panels that carry no query — a note, an image, a list of links. They
 * are their own file (`src/ui/dashboard/DashboardPanels.tsx`), exported on their own,
 * and tested on their own rather than through the grid.
 */
describe('content panels', () => {
  it('draws a heading as its one line of plain text', () => {
    const { container } = render(
      <ContentPanel
        panel={{
          id: 'h',
          kind: 'heading',
          content: '**Stock** <b>now</b>',
          layout: { x: 0, y: 0, w: 24, h: 1 },
        }}
      />,
    );

    const heading = container.querySelector('[data-slot="panel-heading"]');
    // Plain text: nothing in it is read as markdown or markup.
    expect(heading?.textContent).toBe('**Stock** <b>now</b>');
    expect(container.querySelector('b, strong')).toBeNull();
    // The grid names a heading card by its panel title, so the card's own
    // words are no second heading in the outline.
    expect(screen.queryByRole('heading')).toBeNull();
  });

  it('draws a heading panel as a heading of the level a host gives it', () => {
    render(<HeadingPanel content="South · this week" headingLevel={2} />);

    const heading = screen.getByRole('heading', {
      level: 2,
      name: 'South · this week',
    });
    expect(heading.dataset.slot).toBe('panel-heading');
  });

  /**
   * These components are exported on their own, so a host can render one from
   * a config that no `validateDashboard` ever saw. The scheme guard therefore
   * runs here too, and not only during admission.
   */
  it.each(['javascript:alert(1)', 'data:text/html,<script>', 'vbscript:x'])(
    'refuses to load an image from %s',
    src => {
      render(<ImagePanel src={src} alt="Chart" />);

      expect(screen.queryByRole('img')).toBeNull();
      expect(screen.getByText('Chart')).toBeTruthy();
    },
  );

  it('keeps an unsafe destination out of the document', () => {
    render(
      <LinksPanel items={[{ label: 'Payroll', href: 'vbscript:msgbox(1)' }]} />,
    );

    // The label stays — the reader still sees what was meant to be there.
    expect(screen.getByText('Payroll')).toBeTruthy();
    expect(screen.getByText('Payroll').closest('a')).toBeNull();
  });

  it('shows an image whose href is unsafe, without the link', () => {
    render(
      <ImagePanel src="/chart.png" alt="Chart" href="javascript:alert(1)" />,
    );

    expect(screen.getByRole('img')).toBeTruthy();
    expect(screen.getByRole('img').closest('a')).toBeNull();
  });

  it('renders markdown without raw HTML', () => {
    render(<MarkdownPanel content={'# Title\n\n<b>bold</b>'} />);

    expect(screen.getByRole('heading', { name: 'Title' })).toBeTruthy();
    // react-markdown is used without `rehype-raw`, so the tag stays text.
    expect(document.querySelector('b')).toBeNull();
  });

  /**
   * A note's headings sit under the panel's own (U-12): its `#` drawn as an
   * `h1` came before the page's title in the outline, and a reader moving
   * by headings took it for a new page. The look follows the depth the
   * author wrote, not the level the outline gives it.
   */
  it('puts a note’s headings under the panel’s title, never past h6', () => {
    const levels = () =>
      [...document.querySelectorAll<HTMLElement>('h1, h2, h3, h4, h5, h6')].map(
        heading =>
          `${heading.tagName.toLowerCase()}:${heading.dataset.depth}:${heading.textContent}`,
      );
    const { rerender } = render(
      <MarkdownPanel content={'# One\n\n## Two\n\n#### Four'} />,
    );
    // A workbench panel's title is an h3.
    expect(levels()).toEqual(['h4:1:One', 'h5:2:Two', 'h6:4:Four']);

    rerender(
      <ContentPanel
        headingLevel={2}
        panel={{
          id: 'a',
          kind: 'markdown',
          content: '# One\n\n## Two',
          layout: { x: 0, y: 0, w: 1, h: 1 },
        }}
      />,
    );
    // An embed's panels may sit at h2: the note follows them up.
    expect(levels()).toEqual(['h3:1:One', 'h4:2:Two']);
  });

  /**
   * The links in a markdown panel are the only ones a config never lists on
   * their own — they are inside the prose — so they are the ones worth
   * checking twice.
   */
  it('opens a markdown link in its own tab without the opener', () => {
    render(
      <MarkdownPanel content={'See [the report](https://example.com).'} />,
    );

    const link = screen.getByRole('link', { name: newTab('the report') });
    expect(link.getAttribute('target')).toBe('_blank');
    expect(link.getAttribute('rel')).toBe('noopener noreferrer');
  });

  /**
   * A protocol-relative destination is one react-markdown's own transform
   * lets through, so this case fails the moment our check stops running —
   * which a `javascript:` target would not, since that one never reaches us.
   */
  it('keeps the words of a markdown link that goes somewhere unsafe', () => {
    render(<MarkdownPanel content={'[click me](//evil.example/steal)'} />);

    expect(screen.queryByRole('link')).toBeNull();
    expect(screen.getByText('click me')).toBeTruthy();
  });

  it('keeps the hint the author wrote on a link', () => {
    render(
      <MarkdownPanel
        content={'See [the report](https://example.com "Quarterly numbers").'}
      />,
    );

    expect(
      screen
        .getByRole('link', { name: newTab('the report') })
        .getAttribute('title'),
    ).toBe('Quarterly numbers');
  });

  it('draws a safe markdown image lazily without referrer (#8349)', () => {
    render(
      <MarkdownPanel
        content={'![Quarterly chart](https://example.com/chart.png "Q4")'}
      />,
    );

    const img = screen.getByRole('img', { name: 'Quarterly chart' });
    expect(img.getAttribute('src')).toBe('https://example.com/chart.png');
    expect(img.getAttribute('title')).toBe('Q4');
    expect(img.getAttribute('loading')).toBe('lazy');
    expect(img.getAttribute('referrerpolicy')).toBe('no-referrer');
  });

  it('refuses an unsafe markdown image URL, keeping alt text or omitting it (#8349)', () => {
    const { rerender, container } = render(
      <MarkdownPanel
        content={'![Tracker](//evil.example/pixel.png "External")'}
      />,
    );

    expect(screen.queryByRole('img')).toBeNull();
    const fallback = screen.getByText('Tracker');
    expect(fallback.tagName.toLowerCase()).toBe('span');
    expect(fallback.getAttribute('title')).toBe('External');

    rerender(<MarkdownPanel content={'![](//evil.example/pixel.png)'} />);
    expect(screen.queryByRole('img')).toBeNull();
    expect(container.querySelector('span')).toBeNull();
  });

  it('shows a placeholder when an image fails to load', () => {
    render(<ImagePanel src="/missing.png" alt="Sales trend" />);

    fireEvent.error(screen.getByRole('img'));

    expect(screen.getByText('Sales trend')).toBeTruthy();
    expect(screen.queryByRole('img')).toBeNull();
  });

  it('falls back to a message when a failed image has no alt text', () => {
    render(<ImagePanel src="/missing.png" fit="cover" />);

    fireEvent.error(
      document.querySelector('[data-slot="image-panel"]') as HTMLImageElement,
    );

    expect(screen.getByText('This image could not be loaded')).toBeTruthy();
  });

  /**
   * That a picture did not arrive is true of one address (#7921). 「改内容…」
   * replaces the address in the same panel, so in the same instance: the
   * new address is tried, and the placeholder is said only for an address
   * that failed.
   */
  describe('an image panel whose address failed', () => {
    const picture = () =>
      document.querySelector<HTMLImageElement>('[data-slot="image-panel"]');
    const placeholder = () =>
      document.querySelector('[data-slot="image-panel-placeholder"]');

    it('tries a replaced address, and shows its picture', () => {
      const { rerender } = render(
        <ImagePanel src="https://example.com/missing.png" alt="Chart" />,
      );
      fireEvent.error(screen.getByRole('img', { name: 'Chart' }));
      expect(screen.queryByRole('img')).toBeNull();

      rerender(<ImagePanel src="https://example.com/found.png" alt="Chart" />);

      expect(
        screen.getByRole('img', { name: 'Chart' }).getAttribute('src'),
      ).toBe('https://example.com/found.png');
      expect(placeholder()).toBeNull();
    });

    it('says the placeholder again when the replaced address fails too', () => {
      const { rerender } = render(<ImagePanel src="/a.png" alt="Chart" />);
      fireEvent.error(screen.getByRole('img'));
      rerender(<ImagePanel src="/b.png" alt="Chart" />);
      fireEvent.error(screen.getByRole('img'));

      expect(placeholder()?.textContent).toBe('Chart');
      expect(picture()).toBeNull();
    });

    it('keeps the placeholder while the address stays, its words following the alt', () => {
      const { rerender } = render(<ImagePanel src="/a.png" alt="Chart" />);
      fireEvent.error(screen.getByRole('img'));

      rerender(
        <ImagePanel
          src="/a.png"
          alt="Sales"
          fit="cover"
          href="https://example.com"
          title="Sales trend"
        />,
      );

      expect(placeholder()?.textContent).toBe('Sales');
      expect(picture()).toBeNull();
    });

    it('tries an address again that failed before another one was shown', () => {
      const { rerender } = render(<ImagePanel src="/a.png" alt="Chart" />);
      fireEvent.error(screen.getByRole('img'));
      rerender(<ImagePanel src="/b.png" alt="Chart" />);
      rerender(<ImagePanel src="/a.png" alt="Chart" />);

      expect(picture()?.getAttribute('src')).toBe('/a.png');
      expect(placeholder()).toBeNull();
    });

    it('tries an address that follows an unsafe one', () => {
      const { rerender } = render(<ImagePanel src="/a.png" alt="Chart" />);
      fireEvent.error(screen.getByRole('img'));
      rerender(<ImagePanel src="javascript:alert(1)" alt="Chart" />);
      // An unsafe address is never loaded.
      expect(picture()).toBeNull();
      expect(placeholder()).not.toBeNull();

      rerender(<ImagePanel src="/b.png" alt="Chart" />);

      expect(picture()?.getAttribute('src')).toBe('/b.png');
    });

    it('does not let a late error of the old address fall on the new one', () => {
      const { rerender } = render(<ImagePanel src="/a.png" alt="Chart" />);
      const old = screen.getByRole('img');
      rerender(<ImagePanel src="/b.png" alt="Chart" />);

      fireEvent.error(old);

      expect(picture()?.getAttribute('src')).toBe('/b.png');
      expect(placeholder()).toBeNull();
    });
  });

  it('wraps a linked image in an anchor that cannot reach the opener', () => {
    render(<ImagePanel src="/a.png" href="https://example.com" alt="A" />);

    const link = screen.getByRole('link', { name: newTab('A') });
    expect(link.getAttribute('rel')).toBe('noopener noreferrer');
    expect(link.getAttribute('target')).toBe('_blank');
  });

  /**
   * A link's name is the text inside it, and a picture without `alt` has
   * none: the link used to be announced as a bare "link". It takes the
   * panel's title when there is one, and says what it does when not.
   */
  it('names a linked image that has no alt text of its own', () => {
    const { rerender } = render(
      <ImagePanel src="/a.png" href="https://example.com" title="Floor plan" />,
    );
    expect(
      screen.getByRole('link', { name: newTab('Floor plan') }),
    ).toBeTruthy();

    rerender(<ImagePanel src="/a.png" href="https://example.com" />);
    expect(
      screen.getByRole('link', {
        name: newTab('Open the linked page'),
      }),
    ).toBeTruthy();
  });

  it('says every link opens a tab of its own', () => {
    render(<LinksPanel items={[{ label: 'Runbook', href: '/runbook' }]} />);

    expect(screen.getByRole('link', { name: newTab('Runbook') })).toBeTruthy();
  });

  it('opens every link with noopener', () => {
    render(
      <LinksPanel
        items={[
          { label: 'Runbook', href: '/runbook', description: 'What to do' },
          { label: 'Mail ops', href: 'mailto:ops@example.com' },
        ]}
      />,
    );

    const links = screen.getAllByRole('link');
    expect(links).toHaveLength(2);
    for (const link of links)
      expect(link.getAttribute('rel')).toBe('noopener noreferrer');
    expect(screen.getByText('What to do')).toBeTruthy();
  });

  it('dispatches by panel kind', () => {
    const { rerender } = render(
      <ContentPanel
        panel={{
          id: 'a',
          kind: 'markdown',
          content: 'note',
          layout: { x: 0, y: 0, w: 1, h: 1 },
        }}
      />,
    );
    expect(screen.getByText('note')).toBeTruthy();

    rerender(
      <ContentPanel
        panel={{
          id: 'a',
          kind: 'image',
          src: '/a.png',
          layout: { x: 0, y: 0, w: 1, h: 1 },
        }}
      />,
    );
    expect(document.querySelector('[data-slot="image-panel"]')).toBeTruthy();

    rerender(
      <ContentPanel
        panel={{
          id: 'a',
          kind: 'links',
          items: [{ label: 'Docs', href: '/docs' }],
          layout: { x: 0, y: 0, w: 1, h: 1 },
        }}
      />,
    );
    expect(screen.getByRole('link', { name: newTab('Docs') })).toBeTruthy();
  });
});
