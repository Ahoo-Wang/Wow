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

import { QueryErrorCodes } from '../../model/index.js';
import { wireKey } from './wireKey.js';

/** A view itself: which kind it is, the list it sits in, and the commands. */
export const viewMessages = {
  // Which kind of view a row names: one data definition holds record and
  // analysis views together, so the list says which is which.
  'label.kind.record': 'Record view',
  'label.kind.analysis': 'Analysis view',
  'label.kind.dashboard': 'Dashboard',
  'label.view.list': 'Views',
  'label.view.list-failed': 'The list could not be loaded.',
  // The engine reads at most so many (`RuntimeLimits.maxListedViews`).
  'label.view.list-cut':
    'Only the first {limit} views are listed; a link to another still opens it.',
  // Freshness of saved/system views reported by the view store (`Wow-Freshness`).
  'label.view.list-freshness.behind':
    'Saved views are behind recent changes and may not show the latest list.',
  'label.view.list-freshness.rebuilding':
    'Saved views are rebuilding; some views may be missing or out of date until it finishes.',
  'label.view.list-freshness.unknown':
    'Freshness of saved views could not be confirmed; the list may not be up to date.',
  'label.view.open-freshness.behind':
    'This saved view was loaded from data behind recent changes and may not reflect the latest edits.',
  'label.view.open-freshness.rebuilding':
    'Saved views are rebuilding; this view definition may be out of date until it finishes.',
  'label.view.open-freshness.unknown':
    'Freshness of this saved view could not be confirmed; it may not reflect the latest edits.',
  'label.view.none-hint': 'Make one to start looking at the data.',
  // The command and the name it opens under: one is a verb on a button, the
  // other a title in a heading, and the two catalogues word them apart. The
  // title says the view has no name yet rather than repeating the button —
  // it is what the title bar, the first save's dialog and the list all read,
  // and "New view" there said the command, not the thing (user ruling
  // 2026-09-22, Ⅱ).
  'label.view.new': 'New view',
  'label.view.new-title': 'Untitled view',
  'label.view.unopenable': 'This view could not be opened',
  'label.view.open-default': 'Open the default view',
  'label.view.open-retry': 'Try again',
  'label.view.needs-fixing': 'This view needs fixing before it runs',
  // Said while the pills that carry the findings are folded away.
  'label.view.conditions-to-fix':
    'Fix its conditions before this view runs ({count})',
  'label.view.show-conditions': 'Show conditions',
  // What the source no longer offers (capabilities.md Q2): said once, with
  // the one press that takes it out.
  'label.view.unavailable':
    'This view uses what its data source no longer offers, and waits until it is removed',
  'label.view.remove-unavailable': 'Remove unavailable conditions',
  // Several of them collapse to one line, so the line has to say how many.
  'label.view.warnings-count': '{count} things worth noting',
  'label.view.warnings-count-one': '1 thing worth noting',
  'label.view.none': 'No view yet',
  // The line under the title bar of a view opened from another (D20): the
  // way back, which names where this one came from — `{title}` is the
  // origin's name, said once. The conditions the follow-up added are the
  // applied bar's to show, not this line's.
  'label.origin.back': 'Back to {title}',
  'label.origin.region': 'Opened from another view',
  'label.origin.board-region': 'Opened from a dashboard',
  // The follow-up menu on one group of an analysis result (D20 追问): the
  // records behind it, the same question by another dimension, or the
  // question asked of the group alone.
  'label.drill.menu': 'This group',
  'label.drill.records': 'See these records',
  'label.drill.gap.nested-elements':
    'Expanded more than one level deep: a condition on the records matches the first level only.',
  'label.drill.split': 'Split this group by…',
  'label.drill.focus': 'Only this group',
  // The same menu over a stretch of a time axis (D33 Q52): brushed along the
  // chart, or two rows of the table picked with Shift. `{filter}` is a
  // dashboard's date filter the stretch can be set into; `{group}` the
  // stretch as the menu heads it.
  'label.drill.menu-span': 'This period',
  'label.drill.split-span': 'Split this period by…',
  'label.drill.focus-span': 'Only this period',
  'label.drill.set-filter': 'Set “{filter}” to this period',
  'label.drill.spanned': 'Selected {group}. Follow-up menu open.',
  'label.drill.span-hint':
    'Hold Shift and pick a second row to follow up on the period between the two.',
  'label.drill.tap-again': 'Tap again to follow up',
  'label.drill.press-hint': 'Click to follow up',
  'label.drill.press-brush-hint': 'Click to follow up · drag to select a span',
  // A view opened from a group, named by what it is: `{subject}` is the
  // records' name (the definition's) or the view it narrows, `{group}` the
  // group pressed as the menu heads it.
  'label.drill.titled': '{subject} · {group}',

  // Runtime and commands.
  'runtime.kind.not-declared': '{definition} does not offer a {kind} view.',
  'runtime.source.unresolved': 'No source is registered for {source}.',
  'runtime.options.unresolved':
    'No candidate source is configured for {source}.',
  // Said to whoever reads the screen, not to whoever wrote the source: what
  // did not happen, in their words, then the source's own reason. 「The
  // source answered」 read as a transcript of a machine, and a failure
  // worded for its reader is one they know what to do about — the line
  // ends in Try again.
  'runtime.query.failed': 'Could not load the data: {reason}',
  // The request never reached the service (fetch's own TypeError): the
  // browser's words — 「Failed to fetch」 — are English in every language
  // and say nothing a reader can act on, so the sentence says what they
  // mean, as a view that could not be opened does. The browser's words stay
  // in `{reason}` for the host.
  'runtime.query.unreachable':
    'Could not load the data: the server could not be reached.',
  // The page's own condition, which only the page can change: not asked.
  'runtime.scope.refused':
    'Nothing was loaded: this page narrows the view by {fields}, which the view cannot take.',
  // The source refused the reader rather than the query (HTTP 403, Wow's
  // `…forbidden` codes): a permission, which asking again does not change,
  // so it is said as one and offers no retry.
  // Who grants it is the host's to say (override this key); the engine
  // can at least say that someone does (Storybook review P2).
  'runtime.query.forbidden':
    'You do not have permission to view this data. Ask an administrator for access.',
  // The dataset is initializing or undergoing maintenance (HTTP 409): neutral
  // temporary state that offers a Retry button.
  'runtime.dataset.unavailable':
    'This dataset is currently updating or initializing. Please try again in a moment.',
  // A query a Wow service rejected names the rule it broke
  // (`runtime.query.failed.<code>`, D40): each worded for the reader, the
  // service's own words where they say what the rule alone cannot. A rule
  // a newer service adds falls back along the dots to the line above.
  [wireKey('runtime.query.failed', QueryErrorCodes.INVALID_JSON)]:
    'The service could not read the query this view sent: {reason}',
  [wireKey('runtime.query.failed', QueryErrorCodes.BODY_NOT_OBJECT)]:
    'The service could not read the query this view sent: {reason}',
  [wireKey('runtime.query.failed', QueryErrorCodes.EMPTY_BODY)]:
    'The service received an empty query: {reason}',
  [wireKey('runtime.query.failed', QueryErrorCodes.UNKNOWN_PROPERTY)]:
    'The service does not understand part of this query; it may be older than this view engine: {reason}',
  [wireKey('runtime.query.failed', QueryErrorCodes.DUPLICATE_PROPERTY)]:
    'The query this view sent gives a property twice: {reason}',
  [wireKey('runtime.query.failed', QueryErrorCodes.UNKNOWN_TYPE)]:
    'The service does not know an operator or metric this view uses; it may be older than this view engine: {reason}',
  [wireKey('runtime.query.failed', QueryErrorCodes.UNKNOWN_VALUE)]:
    'The service does not know a value this view sent: {reason}',
  [wireKey('runtime.query.failed', QueryErrorCodes.INVALID_VALUE)]:
    'A value in this query is missing or of the wrong kind: {reason}',
  [wireKey('runtime.query.failed', QueryErrorCodes.INVALID_REQUEST)]:
    'The service refused the query: {reason}',
  [wireKey('runtime.query.failed', QueryErrorCodes.UNKNOWN_FIELD)]:
    'The service does not know the field {field}. The view may be ahead of the data; remove the condition, column or group on it.',
  [wireKey('runtime.query.failed', QueryErrorCodes.UNSUPPORTED_CAPABILITY)]:
    '{field} cannot be used this way on this data: {reason}',
  [wireKey('runtime.query.failed', QueryErrorCodes.ELEMENT_SCOPE_REQUIRED)]:
    "{field} can only be filtered inside its list, with a condition on the list's elements.",
  [wireKey('runtime.query.failed', QueryErrorCodes.VALUE_MISMATCH)]:
    'A value is not one {field} can hold.',
  [wireKey('runtime.query.failed', QueryErrorCodes.NOT_COLLECTION)]:
    '{field} is not a list, so it cannot be checked for being empty.',
  [wireKey('runtime.query.failed', QueryErrorCodes.NOT_SINGLE_STRING)]:
    '{field} is not a single text value, so it cannot be checked for being empty.',
  [wireKey('runtime.query.failed', QueryErrorCodes.MODEL_SEARCH_UNSUPPORTED)]:
    'This data does not support search.',
  [wireKey('runtime.query.failed', QueryErrorCodes.CURSOR_NOT_ALLOWED)]:
    '{field} cannot be used to page through this data.',
  [wireKey('runtime.query.failed', QueryErrorCodes.PROTECTED_AGGREGATION)]:
    '{field} is protected and cannot be summarised.',
  [wireKey('runtime.query.failed', QueryErrorCodes.PROTECTED_COMPARISON)]:
    '{field} is protected and cannot be used to filter, sort or search.',
  [wireKey(
    'runtime.query.failed',
    QueryErrorCodes.MISSING_KEY_REQUIRES_STRING,
  )]:
    'Only a single text field can group its missing values; {field} is not one.',
  [wireKey('runtime.query.failed', QueryErrorCodes.ANY_REQUIRES_SINGLE_VALUE)]:
    '“Any value” needs a field that holds a single value.',
  [wireKey('runtime.query.failed', QueryErrorCodes.INCOMPLETE_PROJECTION)]:
    'The service cannot return whole records here; choose the columns to show.',
  [wireKey('runtime.query.failed', QueryErrorCodes.METRIC_FILTER_SEARCH)]:
    "A metric's own condition cannot use search.",
  [wireKey(
    'runtime.query.failed',
    QueryErrorCodes.METRIC_FILTER_ELEMENT_MATCH,
  )]: "A metric's own condition cannot match list elements.",
  [wireKey('runtime.query.failed', QueryErrorCodes.METRIC_FILTER_ARRAY_FIELD)]:
    "A metric's own condition cannot use the list field {field}.",
  [wireKey('runtime.query.failed', QueryErrorCodes.CURSOR_SORT_DUPLICATE)]:
    'The sort names {field} twice; keep it once.',
  [wireKey('runtime.query.failed', QueryErrorCodes.CURSOR_SORT_TOO_MANY)]:
    'The sort has too many fields to page through this data; remove some.',
  [wireKey('runtime.query.failed', QueryErrorCodes.NOT_PROJECTABLE)]:
    '{field} cannot be shown as a column of this data.',
  [wireKey(
    'runtime.query.failed',
    QueryErrorCodes.TEMPORAL_REPRESENTATION_REQUIRED,
  )]:
    '{field} is not stored as a known date or time, so a relative time cannot be asked of it.',
  [wireKey('runtime.query.failed', QueryErrorCodes.PARALLEL_ARRAY_SORT)]:
    '{field} and another list field in the sort cannot be sorted by together; keep one of them.',
  [wireKey('runtime.query.failed', QueryErrorCodes.ARRAY_EQUALITY)]:
    '{field} cannot be compared with a whole list here; match its items instead.',
  [wireKey(
    'runtime.query.failed',
    QueryErrorCodes.FIRST_LAST_REQUIRES_SINGLE_VALUE,
  )]:
    '“Opening value” and “Closing value” need a field that holds a single value; {field} may hold several.',
  [wireKey(
    'runtime.query.failed',
    QueryErrorCodes.FIRST_LAST_REQUIRES_ORDER_BY,
  )]:
    '“Opening value” and “Closing value” of {field} need a field to order by here: this data has no event time in that place.',
  [wireKey('runtime.query.failed', QueryErrorCodes.INVALID_CURSOR)]:
    'This page can no longer be continued; start again from the first page.',
  [wireKey('runtime.query.failed', QueryErrorCodes.STREAM_NOT_RESUMABLE)]:
    'This data cannot be read to its end in this order; sort it another way or read fewer records.',
  [wireKey('runtime.query.failed', QueryErrorCodes.SIZE_OUT_OF_RANGE)]:
    'The service limits how many rows one request may read: {reason}',
  [wireKey('runtime.query.failed', QueryErrorCodes.FILTER_TOO_LARGE)]:
    'The conditions are more than the service accepts in one query: {reason}',
  [wireKey(
    'runtime.query.failed',
    QueryErrorCodes.EXPENSIVE_OPERATOR_DISABLED,
  )]: 'The service does not allow this costly query here: {reason}',
  [wireKey('runtime.query.failed', QueryErrorCodes.COUNT_REQUIRES_FILTER)]:
    'Add a condition first: the service will not count every record.',
  [wireKey('runtime.query.failed', QueryErrorCodes.RESIDUAL_GROUPS_EXCEEDED)]:
    'This summary has too many groups for the service to filter or sort by a metric; narrow the data first.',
  [wireKey('runtime.query.failed', QueryErrorCodes.TOO_MANY_GROUPS)]:
    'This summary has more groups than it may show; set both a sort and a limit to show the first of them, or raise its limit.',
  [wireKey('runtime.query.failed', QueryErrorCodes.REPLAY_TOO_LONG)]:
    'That state is too many changes away to rebuild: {reason}',
  [wireKey(
    'runtime.query.failed',
    QueryErrorCodes.TEMPORAL_AGGREGATION_UNSUPPORTED,
  )]:
    '{field} does not store its time as a date or a timestamp, so it cannot be grouped or measured by time.',
  [wireKey('runtime.query.failed', QueryErrorCodes.SORT_TOO_MANY)]:
    'The sort has too many fields; remove some.',
  [wireKey('runtime.query.failed', QueryErrorCodes.SORT_FIELD_DUPLICATE)]:
    '{field} is sorted by twice; keep it once.',
  [wireKey('runtime.query.failed', QueryErrorCodes.IDENTITY_UNDEFINED)]:
    'This data defines no record identity, so it cannot be paged through or picked by id.',
  [wireKey('runtime.query.failed', QueryErrorCodes.STORAGE_UNSUPPORTED)]:
    "The service's storage cannot run this: {reason}",
  [wireKey('runtime.query.failed', QueryErrorCodes.PREVIOUS_UNSHIFTABLE)]:
    "Comparing with the previous period shifts {field}'s time range back, but the filter conditions it in a way that cannot shift; keep its conditions in the outermost AND, or drop the date range or the comparison.",
  'record.detail.failed': 'The whole record could not be read: {reason}',
  'runtime.query.queue-full':
    'Too many queries at once; try again in a moment.',
  // What the source's guard would refuse, said before anything is sent.
  'runtime.query.too-many-nodes':
    'These conditions make a query of {count} parts; the source takes at most {max}. Remove some conditions.',
  'runtime.query.too-many-nodes-one':
    'These conditions make a query of 1 part; the source takes at most {max}. Remove some conditions.',
  'runtime.query.too-many-values':
    'One condition lists {count} values; the source takes at most {max} in one condition.',
  'runtime.query.too-many-values-one':
    'One condition lists 1 value; the source takes at most {max} in one condition.',
  // The summary row survived its own query failing, at a narrower scope than
  // it was asked for. The row says which scope it is; this says why.
  'runtime.summary.page-only':
    'The totals query failed, so the summary adds up only the rows on this page.',
  // How fresh the source reported the numbers to be (`Wow-Freshness`).
  'runtime.freshness.behind':
    'This data is behind recent changes and may not show the latest updates.',
  'runtime.freshness.rebuilding':
    'This data is rebuilding; results may be incomplete or out of date until it finishes.',
  'runtime.freshness.unknown':
    'Freshness of this data could not be confirmed; results may not be up to date.',
  // The same for a kanban's lanes (D83): the cards stay, the counts go.
  'runtime.kanban.counts-unavailable':
    'The lane counts could not be fetched, so each lane shows only the cards loaded.',
  'runtime.kanban.lanes-folded':
    '{count} lanes are folded away, and their records are not shown.',
  'runtime.kanban.lanes-folded-one':
    '1 lane is folded away, and its records are not shown.',
  'view.abandon.failed': 'That write could not be set aside.',
  'view.change.notify-failed':
    'A listener on view changes failed: {reason}. The list may be a revision behind.',
  'view.config.invalid': 'Fix what this view reports before saving it.',
  'view.create.forbidden': 'You may not create views here.',
  'view.definition.invalid':
    'The {id} definition has {issues} problem(s) and cannot be opened.',
  'view.definition.not-found': 'No definition named {id} is served here now.',
  // A dataset not listed while the listing misses services: not "not found".
  'view.definition.unlisted':
    'No dataset named {id} is listed, but {services} gave no listing: it may be one of theirs.',
  // 设为共享／设为个人 (D18 item 10): a move that did not land, one refused
  // before sending, a store that has no such move, and a store that refused
  // it — with its reason, which names the shared boards showing the view.
  'view.changeAudience.failed': 'Who this view is for could not be changed.',
  // 放进仪表盘 (R2-98): a save of the board, refused before it is sent.
  'view.addToDashboard.failed': 'It could not be added to the dashboard.',
  'view.addToDashboard.not-board': 'That is not a dashboard.',
  'view.addToDashboard.unsaved':
    'The dashboard is open here with changes not yet saved: save or revert them first.',
  'view.addToDashboard.full': 'The dashboard already holds {max} panels.',
  'view.changeAudience.forbidden':
    'You may not change who this view is for; save a copy of your own instead.',
  'view.changeAudience.unsupported':
    'This view store cannot move a view between personal and shared.',
  'view.changeAudience.invalid':
    'Who this view is for could not be changed: {reason}',
  // The same refusal when the store names the shared boards that show the
  // view (`ViewStoreError.boards`), by their titles, said here (D2).
  'view.changeAudience.invalid.shared-boards':
    'This view stays shared: shared dashboards show it ({boards}).',
  'view.changeAudience.invalid.shared-boards-one':
    'This view stays shared: a shared dashboard shows it ({boards}).',
  'view.delete.failed': 'This view could not be deleted.',
  // One per action the permission guard refuses (`view.<action>.forbidden`,
  // `runtime/permissions.ts`). They used to have no entry at all, so the
  // code itself reached the screen; each says which command was refused and
  // what is left to do about it, since the store's answer is not the user's
  // to change (B1).
  'view.delete.forbidden':
    'You may not delete this view; ask whoever owns it to remove it.',
  'view.list.failed': 'The list of views could not be loaded.',
  'view.list.reserved-id':
    'The stored view {id} uses a reserved id and was skipped.',
  'view.open.failed': 'This view could not be opened.',
  'view.open.not-found': 'No view named {id}.',
  'view.open.wrong-kind':
    'This view is of another kind ({kind}), so this page cannot show it.',
  'view.open.other-definition':
    'This view belongs to another page, so this page cannot show it.',
  'view.preferences.default-forbidden': 'You may not set the default view.',
  'view.preferences.failed': 'Your view preferences could not be saved.',
  // Loading them is the other half, and a different sentence: the list is
  // still here, in the order the server gave it.
  'view.preferences.load-failed':
    'Your view preferences could not be loaded; the views are in the server’s order.',
  'view.preferences.reorder-forbidden': 'You may not reorder views.',
  'view.rename.failed': 'This view could not be renamed.',
  'view.rename.forbidden':
    'You may not rename this view; save a copy of your own instead.',
  'view.resolve.failed': 'That conflict could not be resolved.',
  'view.retry.failed': 'That write could not be retried.',
  'view.runtime.not-owned': 'This view is not open here any more.',
  'view.save-as.failed': 'This view could not be saved as a copy.',
  'view.publish.failed': 'This view could not be published as a system view.',
  'view.publish.forbidden':
    'You may not publish system views; ask an administrator.',
  'view.save.failed': 'This view could not be saved.',
  'view.save.not-applied': 'The changes did not run, so nothing was saved.',
  'view.save.forbidden':
    'You may not save changes to this view; save a copy of your own instead.',
  'view.system.read-only': 'A built-in view cannot be changed ({action}).',
  'view.title.empty': 'A view needs a title.',
  'view.title.too-long': 'A view’s title can be at most {max} characters.',
  'view.config.too-large':
    'This view is too large to save: {size} KB, where the store keeps at most {max} KB.',
  'view.field.deprecated':
    'This view uses {field}, which its data source deprecates.',
  'view.field.deprecated-because':
    'This view uses {field}, which its data source deprecates: {reason}',
  'view.write.conflict-unreadable':
    'Someone else saved first, and their version could not be read.',
  'view.write.not-a-conflict': 'That write is {kind}, not a conflict.',
  'view.write.not-pending': 'That write is already settled.',
  'view.write.caller-changed':
    'Who is signed in changed before this was sent, so nothing was written.',
  'view.write.in-flight':
    'This view is already being saved; wait for that to finish.',
  'view.write.unknown-pending':
    'The last {action} has not been confirmed yet. Retry it or abandon it before writing again.',
  'view.write.conflict-pending':
    'Someone else saved this view after your last {action}. Answer that first, then try again.',
  'view.write.rejected-pending':
    'Your last {action} was refused. Dismiss it first, then try again.',
  'view.write.conflict': 'Someone else saved this view first.',
  'view.write.forbidden': 'You may not write to this view.',
  'view.write.invalid': 'The server refused this write: {reason}',
  'view.write.not-found': 'This view no longer exists.',
  'view.write.unavailable': 'The server could not be reached.',
  // The server answered, with an error of its own (a 5xx, a timeout it
  // reported): not the network, so the reader is not sent to check theirs.
  'view.write.unavailable.server':
    'The server could not handle this write: {reason}',
  // A server with no view store at all (one released before it).
  'view.write.unsupported': 'This server has no view store.',
  // The browser's own storage would not keep the write (a local store's
  // quota, or storage turned off): the title of the retry-or-abandon line in
  // place of 「The result never came back」, which told the reader nothing
  // they could act on. It names no kind: a board, a view and a preference
  // are kept alike.
  'view.write.storage':
    'This browser could not keep the change: its storage is full or turned off.',
  // A record the source refused to this reader (HTTP 401/403) — a link to
  // one outside what they may see. Trying again changes nothing, so the
  // sentence says whose call it is rather than what failed.
  'record.detail.forbidden': 'You do not have permission to read this record.',

  // `/react` composes `<command>.<outcome>`; these say more than the command
  // alone, and anything not named here falls back along the dots.
  'view.open.failed.not-found': 'This view no longer exists.',
  'view.open.failed.forbidden':
    'You do not have access to this view. Ask an administrator to grant it.',
  'view.open.failed.unavailable':
    'This view could not be loaded: the server could not be reached.',
  'view.list.failed.unavailable':
    'The list of views could not be loaded: the server could not be reached.',
  'view.open.failed.unavailable.server':
    'This view could not be loaded: the server could not handle it ({reason}).',
  'view.list.failed.unavailable.server':
    'The list of views could not be loaded: the server could not handle it ({reason}).',
  'view.open.failed.unsupported':
    'This view could not be loaded: this server has no view store.',
  'view.list.failed.unsupported':
    'The list of views could not be loaded: this server has no view store.',
} satisfies Record<string, string>;
