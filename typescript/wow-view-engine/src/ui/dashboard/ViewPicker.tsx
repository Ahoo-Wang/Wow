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

import { useEffect, useId, useState } from 'react';
import type { FinalFocus } from '../kit/focus.js';
import { SearchIcon } from 'lucide-react';
import { cn } from 'cn';
import { coversScope } from '../../dashboard/index.js';
import {
  audienceOf,
  isSystemScope,
  type Issue,
  type ViewInstanceSummary,
  type ViewScope,
} from '../../model/index.js';
import type { ViewEngine } from '../../runtime/index.js';
import { toIssue } from '../../runtime/failure/issues.js';
import { AlertTitle } from '../components/alert.js';
import { Badge } from '../components/badge.js';
import {
  Dialog,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from '../components/dialog.js';
import { Field, FieldGroup, FieldLabel } from '../components/field.js';
import {
  InputGroup,
  InputGroupAddon,
  InputGroupInput,
} from '../components/input-group.js';
import {
  ItemActions,
  ItemContent,
  ItemDescription,
  ItemMedia,
  ItemTitle,
} from '../components/item.js';
import {
  Select,
  SelectGroup,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from '../components/select.js';
import { Skeleton } from '../components/skeleton.js';
import { ToggleGroup, ToggleGroupItem } from '../components/toggle-group.js';
import { LineAlert } from '../kit/alerts.js';
import { KIND_ICON } from '../kit/kinds.js';
import { TEXT_UI } from '../kit/layout.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { DialogContent, SelectContent } from '../kit/popups.js';
import { RowItem } from '../kit/RowItem.js';
import { SystemMark } from '../kit/SystemMark.js';
import { Truncated } from '../kit/Truncated.js';

/** What the picker is for: a new panel, or another view for one panel. */
export type PickerIntent =
  | { mode: 'add' }
  | { mode: 'replace'; panelId: string; title: string }
  /** Where a press on a panel goes (D22 I, 「去另一个视图」). */
  | { mode: 'destination'; title: string }
  /** The board a press on a panel opens (D23 Q17, 「另一块仪表盘」). */
  | { mode: 'board'; title: string };

interface ViewPickerProps {
  engine: ViewEngine;
  /** What the last opening was for; kept while it closes. */
  intent: PickerIntent | null;
  open: boolean;
  onClose(): void;
  /** Where the keyboard goes once it closes — the menu that asked is gone. */
  finalFocus: FinalFocus;
  /** The saved views the board already shows, marked 「已在板上」. */
  onBoard: ReadonlySet<string>;
  /**
   * The board's scope: views narrower than it (`!coversScope`) are marked —
   * they may still go on (D22 B), and their panel says the same.
   */
  scope?: ViewScope;
  /** @deprecated Pass `scope` instead; kept so callers passing `shared` need not churn. */
  shared?: boolean;
  onPick(view: ViewInstanceSummary): void;
}

/**
 * Choosing a saved view for a board: every record and analysis view
 * of every data definition, grouped as the view switcher groups them — the
 * ones the definitions ship, the shared ones, the reader's own — each with
 * its kind's icon; searched by name, narrowed by kind and by data.
 *
 * A view already on the board can go on again: two panels over one view,
 * set to look different, is ordinary. It says so rather than being hidden.
 */
export function ViewPicker({
  engine,
  intent,
  open,
  onClose,
  finalFocus,
  onBoard,
  scope,
  shared = false,
  onPick,
}: ViewPickerProps) {
  const messages = useViewMessages();
  const boards = intent?.mode === 'board';
  const boardScope: ViewScope = scope ?? (shared ? 'shared' : 'personal');
  return (
    <Dialog open={open} onOpenChange={next => !next && onClose()}>
      <DialogContent
        data-slot="view-picker"
        className="fve:sm:max-w-xl"
        finalFocus={finalFocus}
      >
        <DialogHeader>
          <DialogTitle>
            {intent?.mode === 'replace'
              ? messages.label('label.picker.replace-heading', {
                  title: intent.title,
                })
              : intent?.mode === 'destination'
                ? messages.label('label.click.view-heading', {
                    panel: intent.title,
                  })
                : intent?.mode === 'board'
                  ? messages.label('label.click.board-heading', {
                      panel: intent.title,
                    })
                  : messages.label('label.picker.add-heading')}
          </DialogTitle>
          <DialogDescription>
            {messages.label(
              boards
                ? 'label.click.board-description'
                : 'label.picker.description',
            )}
          </DialogDescription>
        </DialogHeader>
        {/* Read afresh at every opening: a view saved a moment ago in
            another tab is one the author expects to find. */}
        {open && (
          <Catalogue
            engine={engine}
            boards={boards}
            onBoard={onBoard}
            scope={boardScope}
            onPick={view => {
              onPick(view);
              onClose();
            }}
          />
        )}
      </DialogContent>
    </Dialog>
  );
}

/** The three groups, in the switcher's order: the definitions', shared, mine. */
const GROUPS = ['system', 'shared', 'personal'] as const;
type Group = (typeof GROUPS)[number];

function groupOf(view: ViewInstanceSummary): Group {
  return isSystemScope(view.scope) ? 'system' : audienceOf(view.scope);
}

type KindFilter = 'all' | 'record' | 'analysis';

/**
 * Every data definition's record and analysis views, as the engine lists
 * them — or, for `boards`, every dashboard definition's boards.
 */
interface Listing {
  views: ViewInstanceSummary[];
  failed: Issue[];
  cut?: number;
  loading: boolean;
}

function ownedIssue(found: Issue, definitionId: string): Issue {
  return found.path.length > 0 ? found : { ...found, path: [definitionId] };
}

export function useCatalogue(engine: ViewEngine, boards = false): Listing {
  const [listing, setListing] = useState<Listing>({
    views: [],
    failed: [],
    loading: true,
  });
  useEffect(() => {
    let live = true;
    const data = [...engine.definitions.values()].filter(definition =>
      boards ? definition.kind === 'dashboard' : definition.kind === 'data',
    );
    const reading = new AbortController();
    void Promise.all(
      data.map(async definition => {
        try {
          const found = await engine.list(definition.id, {
            signal: reading.signal,
          });
          return {
            views: found.items.filter(
              item => (item.kind === 'dashboard') === boards,
            ),
            failed: found.failed
              ? [ownedIssue(found.failed, definition.id)]
              : [],
            cut: found.cut,
          };
        } catch (error) {
          if (reading.signal.aborted) throw error;
          return {
            views: [] as ViewInstanceSummary[],
            failed: [
              ownedIssue(toIssue(error, 'view.list.failed'), definition.id),
            ],
            cut: undefined as number | undefined,
          };
        }
      }),
    ).then(
      listings => {
        if (!live) return;
        const cuts = listings.flatMap(({ cut }) =>
          cut === undefined ? [] : [cut],
        );
        setListing({
          views: listings.flatMap(({ views }) => views),
          failed: listings.flatMap(({ failed }) => failed),
          ...(cuts.length > 0 ? { cut: Math.min(...cuts) } : {}),
          loading: false,
        });
      },
      // Closing the picker aborts these reads on purpose (`storedSummaries`
      // rethrows an abort); any other refusal while mounted surfaces as a
      // list failure (#7924).
      (error: unknown) => {
        if (!live) return;
        setListing({
          views: [],
          failed: [toIssue(error, 'view.list.failed')],
          loading: false,
        });
      },
    );
    return () => {
      live = false;
      reading.abort();
    };
  }, [engine, boards]);
  return listing;
}

function Catalogue({
  engine,
  boards,
  onBoard,
  scope,
  onPick,
}: Pick<ViewPickerProps, 'engine' | 'onBoard' | 'onPick'> & {
  scope: ViewScope;
  /** Boards rather than data views: one kind, so no kind to narrow by. */
  boards: boolean;
}) {
  const messages = useViewMessages();
  const ids = useId();
  const { views, failed, cut, loading } = useCatalogue(engine, boards);
  const [query, setQuery] = useState('');
  const [kind, setKind] = useState<KindFilter>('all');
  const [data, setData] = useState('');
  const definitions = [...engine.definitions.values()].filter(definition =>
    views.some(view => view.definitionId === definition.id),
  );
  const titleOf = (id: string) =>
    messages.say(engine.definitions.get(id)?.title ?? id);
  const wanted = query.trim().toLocaleLowerCase();
  const shown = views.filter(
    view =>
      (kind === 'all' || view.kind === kind) &&
      (data === '' || view.definitionId === data) &&
      (wanted === '' ||
        messages.say(view.title).toLocaleLowerCase().includes(wanted)),
  );
  const definitionItems = [
    { value: '', label: messages.label('label.picker.definition.all') },
    ...definitions.map(definition => ({
      value: definition.id,
      label: messages.say(definition.title),
    })),
  ];

  return (
    <div className="fve:flex fve:min-h-0 fve:flex-col fve:gap-3">
      <FieldGroup className="fve:gap-3">
        <InputGroup>
          <InputGroupAddon>
            <SearchIcon />
          </InputGroupAddon>
          <InputGroupInput
            data-slot="picker-search"
            type="search"
            value={query}
            placeholder={messages.label('label.picker.search')}
            aria-label={messages.label('label.picker.search')}
            onChange={event => setQuery(event.target.value)}
          />
        </InputGroup>
        <div className="fve:flex fve:flex-wrap fve:items-end fve:gap-3">
          {!boards && (
            <Field className="fve:w-auto">
              <FieldLabel id={`${ids}-kind`}>
                {messages.label('label.picker.kind')}
              </FieldLabel>
              <ToggleGroup
                value={[kind]}
                onValueChange={value => {
                  const next = KINDS.find(choice => choice === value[0]);
                  if (next) setKind(next);
                }}
                variant="outline"
                size="sm"
                spacing={0}
                aria-labelledby={`${ids}-kind`}
              >
                {KINDS.map(choice => (
                  <ToggleGroupItem
                    key={choice}
                    value={choice}
                    data-slot={`picker-kind-${choice}`}
                  >
                    {messages.label(`label.picker.kind.${choice}`)}
                  </ToggleGroupItem>
                ))}
              </ToggleGroup>
            </Field>
          )}
          {definitions.length > 1 && (
            <Field className="fve:w-auto fve:min-w-40">
              <FieldLabel id={`${ids}-data`}>
                {messages.label('label.picker.definition')}
              </FieldLabel>
              <Select
                items={definitionItems}
                value={data}
                onValueChange={value =>
                  setData(typeof value === 'string' ? value : '')
                }
              >
                <SelectTrigger size="sm" aria-labelledby={`${ids}-data`}>
                  <SelectValue />
                </SelectTrigger>
                <SelectContent>
                  <SelectGroup>
                    {definitionItems.map(item => (
                      <SelectItem key={item.value} value={item.value}>
                        {item.label}
                      </SelectItem>
                    ))}
                  </SelectGroup>
                </SelectContent>
              </Select>
            </Field>
          )}
        </div>
      </FieldGroup>

      <CatalogueFailures engine={engine} failed={failed} titleOf={titleOf} />

      <div
        data-slot="picker-list"
        className="fve:relative fve:-mx-1 fve:flex fve:max-h-[min(24rem,50vh)] fve:flex-col fve:gap-3 fve:overflow-y-auto fve:px-1"
      >
        {loading ? (
          <div
            role="status"
            aria-label={messages.label(
              boards
                ? 'label.click.board-list-loading'
                : 'label.picker.loading',
            )}
            className="fve:flex fve:flex-col fve:gap-2"
          >
            <Skeleton className="fve:h-10 fve:w-full" />
            <Skeleton className="fve:h-10 fve:w-full" />
            <Skeleton className="fve:h-10 fve:w-full" />
          </div>
        ) : shown.length === 0 ? (
          <p role="status" className={cn('fve:text-muted-foreground', TEXT_UI)}>
            {messages.label(
              views.length === 0
                ? boards
                  ? 'label.click.board-list-empty'
                  : 'label.picker.empty'
                : boards
                  ? 'label.click.board-list-none'
                  : 'label.picker.none',
            )}
          </p>
        ) : (
          GROUPS.map(group => {
            const items = shown.filter(view => groupOf(view) === group);
            if (items.length === 0) return null;
            const heading = `${ids}-${group}`;
            return (
              <section key={group} aria-labelledby={heading}>
                <h3
                  id={heading}
                  className={cn(
                    'fve:text-muted-foreground fve:px-2 fve:pb-1 fve:font-medium',
                    TEXT_UI,
                  )}
                >
                  {messages.label(`label.scope.group.${group}`)}
                </h3>
                <ul className="fve:flex fve:flex-col">
                  {items.map(view => (
                    <li key={view.id}>
                      <PickerRow
                        view={view}
                        data={titleOf(view.definitionId)}
                        onBoard={onBoard.has(view.id)}
                        narrow={!coversScope(scope, view.scope)}
                        personal={group === 'personal'}
                        onPick={() => onPick(view)}
                      />
                    </li>
                  ))}
                </ul>
              </section>
            );
          })
        )}
      </div>
      {cut !== undefined && (
        <p
          data-slot="picker-cut"
          className={cn('fve:text-muted-foreground fve:px-1', TEXT_UI)}
        >
          {messages.label('label.view.list-cut', { limit: cut })}
        </p>
      )}
    </div>
  );
}

const KINDS: readonly KindFilter[] = ['all', 'record', 'analysis'];

function CatalogueFailures({
  engine,
  failed,
  titleOf,
}: {
  engine: ViewEngine;
  failed: readonly Issue[];
  titleOf(id: string): string;
}) {
  const messages = useViewMessages();
  return failed.map((found, index) => {
    const owner = typeof found.path[0] === 'string' ? found.path[0] : undefined;
    const sentence = messages.issue(found);
    const text =
      owner && engine.definitions.has(owner)
        ? messages.label('label.panel.finding', {
            panel: titleOf(owner),
            finding: sentence,
          })
        : sentence;
    return (
      <LineAlert
        key={`${found.code}-${owner ?? index}`}
        tone="warning"
        frame="bare"
        data-slot="picker-failed"
      >
        <AlertTitle>{text}</AlertTitle>
      </LineAlert>
    );
  });
}

/**
 * One view to pick: its kind as the switcher draws it, its name, the data
 * it is of, and what is true of it here — already on the board, or narrower
 * than the board's scope (`!coversScope`).
 */
function PickerRow({
  view,
  data,
  onBoard,
  narrow,
  personal,
  onPick,
}: {
  view: ViewInstanceSummary;
  data: string;
  onBoard: boolean;
  narrow: boolean;
  personal: boolean;
  onPick(): void;
}) {
  const messages = useViewMessages();
  const Kind = KIND_ICON[view.kind];
  return (
    <RowItem
      density="dense"
      pressable
      data-slot="picker-view"
      data-view={view.id}
      render={<button type="button" onClick={onPick} />}
    >
      <ItemMedia>
        <Kind aria-hidden />
      </ItemMedia>
      <ItemContent className="fve:min-w-0">
        <ItemTitle className="fve:max-w-full">
          <Truncated text={messages.say(view.title)} />
          {isSystemScope(view.scope) && <SystemMark />}
        </ItemTitle>
        <ItemDescription>
          {messages.label(`label.kind.${view.kind}`)} · {data}
        </ItemDescription>
      </ItemContent>
      {(onBoard || narrow) && (
        <ItemActions>
          {onBoard && (
            <Badge variant="secondary" data-slot="picker-on-board">
              {messages.label('label.picker.on-board')}
            </Badge>
          )}
          {narrow && (
            <Badge
              variant="outline"
              data-slot="picker-private"
              className={
                personal
                  ? undefined
                  : 'fve:h-auto fve:max-w-48 fve:whitespace-normal'
              }
            >
              {messages.label(
                personal ? 'label.picker.private' : 'label.panel.out.private',
              )}
            </Badge>
          )}
        </ItemActions>
      )}
    </RowItem>
  );
}
