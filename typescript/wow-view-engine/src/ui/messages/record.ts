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
  AggregationFunctions,
  AggregationMetricTypes,
} from '../../model/index.js';
import { fileWords } from '../../runtime/reading/words.js';
import { wireKey } from './wireKey.js';

/** The record view: its layouts, toolbar, paging, rows and summaries. */
export const recordMessages = {
  // Layout switches.
  'label.layout.table': 'Table',
  'label.layout.chart': 'Chart',
  'label.layout.cards': 'Cards',
  'label.layout.kanban': 'Kanban',

  // The card settings, behind the same button as the column settings once
  // the cards are showing. A card is a row folded out, and its four
  // questions are said in the order a card is read: what names it, what it
  // shows, its picture, how many stand in a row.
  'label.card.title': 'Card settings',
  'label.card.hint': 'Cards take their title, body and image from here.',
  'label.card.title-field': 'Title',
  'label.card.image-field': 'Image',
  'label.card.no-image': 'No image',
  'label.card.fields': 'Body',
  'label.card.per-row': 'Cards per row',
  'label.card.per-row-option': '{count} per row',

  // The kanban (D83): its settings are the card settings with the lanes on
  // top, behind the same button. A lane is named by its option and how many
  // records it holds — or, where that is not known, how many are shown.
  'label.kanban.title': 'Kanban settings',
  'label.kanban.hint':
    "Lanes come from a field's options; cards take their title, body and image from here.",
  'label.kanban.lane-field': 'Lanes by',
  'label.kanban.lanes': 'Lanes shown',
  'label.kanban.lanes-max': 'At most {max} lanes at a time.',
  'label.kanban.other': 'Other',
  'label.kanban.load-more': 'Load more',
  'label.kanban.load-more-rest': 'Load more ({count} left)',
  'label.kanban.empty-lane': 'No records',
  'label.kanban.lane': '{lane}, {count} records',
  'label.kanban.lane-loaded': '{lane}, {count} shown',
  'label.kanban.more': '{count}+',

  // The record toolbar. The bar itself has a name because it is one stop
  // with the arrows inside it: a reader that lands there is told what it
  // has landed in before it starts moving along it.
  'label.toolbar.title': 'Result toolbar',
  'label.toolbar.layout': 'Layout',
  'label.toolbar.columns': 'Columns',
  // The same button under the card layout: what a card shows is the
  // question the column settings answer for a row (D18 VI).
  'label.toolbar.card': 'Card settings',
  // And under the kanban, whose lanes it sets as well.
  'label.toolbar.kanban': 'Kanban settings',
  'label.toolbar.refresh': 'Refresh',
  // The two groups on the right of the toolbar, named so a screen reader
  // hears what a group is for rather than "group, group".
  'label.toolbar.arrange': 'Table settings',
  'label.toolbar.freshness': 'Freshness',
  'label.toolbar.selected': '{count} selected',
  'label.toolbar.selected-on-page': '{count} selected on this page',
  'label.toolbar.clear-selection': 'Clear selection',
  'label.toolbar.actions': 'Actions',

  // The pagination bar under the rows. `label.toolbar.page` is the
  // count-less form: a total the source never gave cannot be divided into
  // pages, so the page reached is said on its own.
  'label.toolbar.page': 'Page {index}',
  'label.toolbar.page-of': 'Page {index} of {pages}',
  'label.toolbar.previous': 'Previous page',
  'label.toolbar.next': 'Next page',

  // The bar itself, which is a landmark: it is the one group of controls
  // that moves a reader through a result, so it says what it is before it
  // says anything else.
  'label.pagination.nav': 'Pagination',
  // The count the bar opens with. A total comes from the query and a cursor
  // view has none, so the two are worded apart: with a total the bar says how
  // many there are, and without one it says only what it can see.
  'label.pagination.total': '{count} records in all',
  'label.pagination.total-one': '1 record in all',
  // A lower bound: the source counts only up to its budget (`BOUNDED`).
  'label.pagination.total-at-least': 'At least {count} records',
  'label.pagination.on-page': '{count} on this page',
  // The words before the size control and the sizes it offers. The unit
  // rides with the number, which is what a Chinese measure word needs —
  // `每页` + `20 条`, never `每页 20`.
  'label.pagination.page-size': 'Per page',
  'label.pagination.page-size-option': '{size} per page',
  // The box beside the page sentence, where the total is known (ruling Ⅷ).
  // It names what typing in it does rather than what it holds: the sentence
  // next to it already says which page the rows came from.
  'label.pagination.go-to': 'Go to page',
  // Said when the source's window (`RecordCapability.maxWindow`) stops the
  // pages short of the total: how far paging goes, and the way to the rest,
  // which is the conditions and not this bar.
  'label.pagination.window':
    'Only the first {count} records can be paged through; narrow the conditions to see the rest',

  // The record view itself.
  'label.record.empty': 'Nothing to show',
  'label.record.empty-hint': 'No record matches the current conditions.',
  // The one way out of an empty result, which of the two depending on
  // whether conditions are what emptied it.
  'label.record.empty-clear': 'Clear the conditions',
  'label.record.empty-add': 'Add a condition',
  'label.record.empty-restore': 'Back to the saved conditions',
  'label.record.empty-edit': 'Change the conditions',
  'label.record.empty-view': 'This view has no records right now.',
  'label.record.empty-none': 'There are no records yet.',
  // The source lists records only under a condition (Q3).
  'label.record.filter-required': 'Add a condition first',
  'label.record.filter-required-hint':
    'This data source does not list every record at once. Add a condition to narrow what it lists.',
  'label.record.select-all': 'Select the rows on this page',
  'label.record.select': 'Select {key}',
  // Said as every row checkbox's description, once per surface: the range
  // a Shift+press makes is otherwise invisible until it has been made.
  'label.record.select.hint':
    'Hold Shift to select or clear every record from the last one you picked to this one.',
  'label.record.detail': 'Record detail',
  'label.record.detail.hint':
    'Enter or Space opens the record; the arrow keys move between records.',
  'label.record.detail.loading': 'Reading the whole record…',
  'label.record.detail.missing':
    'This record is no longer there — it may have been deleted, or it is outside what you can see.',
  'label.record.detail.partial': 'Showing the fields the list had.',
  'label.record.detail.other-running':
    'Another command is running, not on this record. The actions here wait until it is done.',
  'label.record.detail.other': 'Other',
  'label.record.detail.element': 'Item {index}',
  'label.record.detail.retry': 'Try again',
  // A detail opened from a list inside another one: the way back to the
  // record underneath, named by its key.
  'label.record.detail.back': 'Back to {key}',
  // Stepping through the page without closing the panel (R2-97): each
  // button names where it goes, or why it goes nowhere at the page's end.
  'label.record.detail.previous': 'Previous record',
  'label.record.detail.next': 'Next record',
  'label.record.detail.first': 'The first record on this page',
  'label.record.detail.last': 'The last record on this page',
  'label.record.detail.position': '{index} of {total}',

  // A copyable cell's own button, and the two words a press can come back
  // with. The name carries the value because a table full of these buttons
  // is a table full of one name otherwise: what a reader needs to hear is
  // which document number this one would take away.
  'label.copy-of': 'Copy {value}',
  'label.copied': 'Copied',
  // Said rather than swallowed: when neither the Clipboard API nor the
  // `copy` command takes the value, a button that goes quiet reads as one
  // that worked. The value stays selectable text either way.
  'label.copy-failed': 'Could not copy — select the value and copy it',

  'label.summary.of': '{fn} of {field}',
  'label.value.yes': 'Yes',
  'label.value.no': 'No',
  // What an array of objects or an object holds, when the definition names
  // no element title to read it by: counted, never written out as JSON.
  // The catalogue has no plural rule, so the one is its own key.
  'label.value.items': '{count} items',
  'label.value.items-one': '1 item',
  'label.value.fields': '{count} fields',
  'label.value.fields-one': '1 field',
  // An aggregate of money whose records are in several currencies: no
  // amount, so it says what it is instead of a number.
  'label.value.mixed-currencies': fileWords.en['label.value.mixed-currencies'],
  // An element whose title field is empty: still an element, still counted.
  'label.value.untitled': 'Untitled',
  // How many elements a table cell leaves to its title and the card.
  'label.value.more': '+{count}',

  // Sorting from the headers. The name says what a click does rather than
  // what the column is called, because that is what the button is for; the
  // column's own label is inside the sentence, so what is heard still
  // contains what is seen. `label.sort.at` is appended to it while several
  // columns are sorted, which is the only time a position means anything.
  'label.sort.ascending': 'Sort by {field}, ascending',
  'label.sort.descending': 'Sort by {field}, descending',
  'label.sort.none': 'Stop sorting by {field}',
  // An analysis's third press: back to the order the presses began from.
  'label.sort.restore': 'Back to the order before sorting by {field}',
  // Said after the action while the header's column waits for Apply in
  // another direction than the arrow, which says what ran.
  'label.sort.waiting.asc': 'ascending waits for Apply',
  'label.sort.waiting.desc': 'descending waits for Apply',
  'label.sort.waiting.none': 'unsorted waits for Apply',
  'label.sort.at': 'sort {position} of {count}',
  // Said as the header button's description: the plain click sorts by this
  // column alone, and the way to add a column is otherwise invisible.
  'label.sort.additive': 'Hold Shift to add to the sort',
  // A reference read as names sorts by the stored id: the header's
  // mark, its reason, and the field as the sort editor lists it.
  'label.sort.by-id': 'by id',
  'label.sort.by-id-hint': 'Sorts by the stored id, not the name shown.',
  'label.sort.by-id-field': '{field} (by id)',

  // A summary's scope belongs on screen: `all` comes from its own query over
  // everything the conditions match, `page` only from the rows in front of
  // you, and the two are not interchangeable. `label.summary.total` is the
  // analysis table's totals row and stays its own wording.
  //
  // The scope is the other label's twin — "This page" against everything —
  // so it says rows, where `label.applied.all` says records: one names the
  // two halves of a footer, the other says what the conditions let through
  // (user ruling 2026-09-22, Ⅱ).
  'label.summary.total': 'Total',
  'label.summary.scope.page': 'This page',
  'label.summary.scope.total': 'All rows',
  'label.summary.fn.none': 'No summary',
  [wireKey('label.summary.fn', AggregationFunctions.SUM)]: 'Sum',
  [wireKey('label.summary.fn', AggregationFunctions.AVG)]: 'Average',
  [wireKey('label.summary.fn', AggregationFunctions.MIN)]: 'Min',
  [wireKey('label.summary.fn', AggregationFunctions.MAX)]: 'Max',
  [wireKey('label.summary.fn', AggregationMetricTypes.COUNT)]: 'Count',
  // The same two functions over a column of moments. A date has no smallest
  // and no largest: it has a first and a last, and «Min of Created» reads as
  // a number that column never held. One word per meaning, so the number
  // keeps Min and Max and the moment gets its own pair; which of the two a
  // column speaks is decided by how it reads its cells (`display.ts`).
  [wireKey('label.summary.fn.date', AggregationFunctions.MIN)]: 'Earliest',
  [wireKey('label.summary.fn.date', AggregationFunctions.MAX)]: 'Latest',
  // The analysis view's summaries are this same set, not a second one
  // (D20: one meaning per word). A record column offers the first five; an
  // analysis metric offers these as well, and both compose their header with
  // `label.summary.of`, so "Average of Amount" says one thing on either
  // screen. They live here because `label.summary.*` is one prefix family.
  [wireKey('label.summary.fn', AggregationFunctions.STDDEV)]:
    'Standard deviation',
  [wireKey('label.summary.fn', AggregationFunctions.VARIANCE)]: 'Variance',
  [wireKey('label.summary.fn', AggregationMetricTypes.DISTINCT_COUNT)]:
    'Distinct count',
  [wireKey('label.summary.fn', AggregationMetricTypes.PERCENTILE)]:
    'Percentile',
  // "Any one of them", and the stress is on *any*: the backend returns some
  // value from the group and does not promise the same one twice.
  //
  // Two wordings, because the two places have different room. A column header
  // composes this one through `label.summary.of` — «Any value of Amount» —
  // and a parenthesis there would be read on every row of the table; the
  // summary menu picks one choice out of six and is exactly where the caveat
  // belongs, so the item carries it and the card at rest spells it out
  // (`label.analysis.any-note`).
  // The value on a group's earliest and latest record (FIRST / LAST): an
  // opening and a closing value, as a period's are named.
  [wireKey('label.summary.fn', AggregationMetricTypes.FIRST)]: 'Opening value',
  [wireKey('label.summary.fn', AggregationMetricTypes.LAST)]: 'Closing value',
  [wireKey('label.summary.fn', AggregationMetricTypes.ANY)]: 'Any value',
  [`${wireKey('label.summary.fn', AggregationMetricTypes.ANY)}.item` as const]:
    'Any value (not stable)',
  'label.summary.unavailable': '—',
  // A summary row naming the summarised columns out of view (D51): the
  // first one's summary on the button and how many there are when more than
  // one; the rest of the button's name follows the words it shows.
  'label.summary.offscreen.more': '({count} in all)',
  'label.summary.offscreen.go': ', out of view. Scroll to {field}',
  'label.summary.offscreen.go-in-scope':
    ', {scope}, out of view. Scroll to {field}',

  // The column settings. The two areas a column cannot leave are named by
  // the same words as the pin states, because they are the same fact: a
  // column is in the left area precisely because it is held on the left.
  //
  // The three sentences below each belong to one row and are drawn on it —
  // which column is gone, which checkbox is refused, which controls wait for
  // the column to be shown — rather than collected into a paragraph at the
  // top, where a reader has to work out which of them is about the row in
  // front of them. What is left at the top is the one thing no row can say:
  // that this list *is* the table's column order.
  'label.columns.title': 'Column settings',
  'label.columns.hint': 'The table draws its columns in the order listed here.',
  // The header's width keys, written where they can be read: they were in
  // `aria-keyshortcuts` alone, which only a screen reader says.
  'label.columns.resize-keys':
    'On a column header, Alt+← and Alt+→ change its width (Shift for bigger steps); Alt+Enter fits it to its content.',
  // The width box on each row, and what it says while the column sizes
  // itself.
  'label.columns.width': 'Width of {field}, in pixels',
  'label.columns.width-auto': 'Auto',
  // Under a width box holding what is not a width.
  'label.columns.width-invalid':
    'Type a whole number of pixels, or leave it empty to fit the content.',
  'label.columns.filtered': 'Clear the search to reorder columns.',
  'label.columns.drag': 'Reorder {field}',
  'label.columns.moved': '{field} moved to position {index} of {total}',
  'label.columns.picked': '{field} picked up',
  'label.columns.cancelled': 'Move cancelled; {field} stayed where it was',
  'label.columns.show': 'Show {field}',
  'label.columns.primary-required':
    'The row key is always shown: it says which record a row is.',
  // Ordering is no longer on the list: a switched-off column keeps its
  // place in the table's order, so its handle works like any other row's.
  // What it has no place for is a pin (it is held nowhere) or a summary
  // (there is no cell under a column the table does not draw).
  'label.columns.hidden': 'Show this column before pinning or summarising it.',
  // Said on the row itself, next to a marked icon: naming a colour would
  // make the colour the index, which is the very thing a reader who cannot
  // tell these two greys apart has no access to.
  'label.columns.unknown':
    'This column is not in the data any more; switch it off to take it out.',
  // A summary left behind on a field that is not a column: the config is
  // refused over it, and this row is the only place it can be taken back.
  'label.columns.summary-unknown':
    'Only a summary refers to this field, which is not in the data any more; switch it off to take the summary out.',
  'label.columns.keep-summary': 'Keep the summary of {field}',
  'label.columns.summary': 'Summary under {field}',
  // The header's own edge, which is a control rather than a line: it is
  // named by the column it sizes, because that is the only thing about it a
  // reader who cannot see where the pointer is could use.
  'label.columns.resize': 'Resize {field}',
  // Said after each step of a column's width, from the keyboard or a drag:
  // the new width, since that is what the step changed.
  'label.columns.resized': '{field} is {width} px wide',
  'label.columns.resized-auto': '{field} fits its content',
  // The pin toggle's name — what it holds, not whether it is on, which is
  // `aria-pressed` now that there are two states rather than three (D19).
  'label.columns.pin': 'Pin {field}',
  // The three regions' headings: the two pin states for visible columns,
  // and `Not shown` for hidden/unplaced columns.
  'label.columns.pin.none': 'Not pinned',
  'label.columns.pin.left': 'Pinned left',
  'label.columns.not-shown': 'Not shown',
  // Said after the toggle's name while the cap has let this pin go (D17-4).
  'label.columns.pin-released': 'let go while the area is too narrow',
  // What the press did, said out loud after it: "pressed" names neither the
  // column nor the edge it is now held against. Both states are named — a
  // half-named set cannot be translated.
  'label.columns.pinned.none': '{field} is no longer pinned',
  'label.columns.pinned.left': '{field} is now pinned left',

  // The sort editor behind the toolbar's button. It says the direction in
  // one word, because it labels a row of a list rather than a button whose
  // whole job is one column; taking a field out of the sort is the header's
  // own `label.sort.none`, which already says exactly that.
  'label.sort.title': 'Sort',
  // The name of the toolbar's button once something is sorted, where its
  // words are the sort itself and nothing on it says what it is. It leads
  // with the visible text — the field and any `+{count}` after it, handed in
  // as `{field}` — so the name holds what the button shows (WCAG 2.5.3, D12).
  'label.sort.button': '{field}, sorted {direction}',
  'label.sort.hint': 'Rows are ordered by the first field, then by the next.',
  'label.sort.unsorted': 'These rows are in no particular order.',
  'label.sort.asc': 'Ascending',
  'label.sort.desc': 'Descending',
  'label.sort.more': '+{count}',
  'label.sort.direction': 'Direction of {field}',
  'label.sort.add': 'Sort by a field',
  'label.sort.full': 'These rows can be ordered by at most {max} fields.',
  // The same editor over an analysis's groups (`SortSettings`'s `of`): it
  // sits under its own 'Sort' title, so the button says the state, and it
  // orders by dimensions and metrics rather than by fields.
  'label.sort.groups.none': 'Not sorted',
  'label.sort.groups.hint':
    'Groups are ordered by the first, then by the next where they tie.',
  'label.sort.groups.unsorted': 'These groups are in no particular order.',
  'label.sort.groups.add': 'Sort by a dimension or metric',
  'label.sort.groups.full':
    'Groups can be ordered by at most {max} dimensions and metrics.',
  // Which field comes first is the whole of what this list says, so the
  // order is something to be taken hold of rather than something rebuilt by
  // removing an entry and adding it again at the end.
  'label.sort.drag': 'Reorder {field}',
  'label.sort.moved': '{field} moved to position {index} of {total}',
  'label.sort.picked': '{field} picked up',
  'label.sort.cancelled': 'Move cancelled; {field} stayed where it was',

  // Record kernel.
  'record.capability.missing':
    '{definition} does not offer a record view any more.',
  'record.card.invalid': 'The card settings could not be read.',
  'record.column.duplicate': 'The column {field} is listed twice.',
  'record.column.hidden-invalid':
    'The column {field} is switched off as {hidden}, which is not how a column is switched off.',
  'record.column.pin-invalid':
    'The column {field} is pinned as {pinned}, which is not how a column is pinned.',
  'record.column.width-invalid':
    'The column {field} is {width} wide, which is not a number of pixels.',
  'record.field.not-a-column':
    '{field} is a search or metadata handle, not something a row holds.',
  'record.field.unknown': 'The column {field} no longer exists.',
  'record.layout.unsupported': 'The {layout} layout is not available here.',
  'record.kanban.invalid': 'The kanban settings could not be read.',
  'record.kanban.missing': 'The kanban has no lane field yet.',
  'record.kanban.lane-sensitive':
    "{field} is sensitive, so its values are masked; a board laid out by it would show each record's value.",
  'record.kanban.lane-not-enum': '{field} has no options to lay lanes out by.',
  'record.kanban.too-many-lanes':
    'The kanban shows {count} lanes; it shows at most {max}. Fold some away.',
  'record.filter.required':
    'This data source lists records only under a condition: add one first.',
  'record.pageSize.not-positive': 'The page size must be a positive number.',
  'record.pageSize.too-large': 'The page size cannot exceed {max}.',
  'record.sort.direction-invalid':
    'The sort on {field} reads neither ascending nor descending.',
  'record.sort.duplicate': 'The sort already orders by {field}.',
  'record.sort.parallel-arrays':
    'The source cannot sort by {fields} together: keep one of them.',
  'record.sort.invalid': 'The sort settings could not be read.',
  'record.sort.not-sortable': '{field} cannot be sorted on.',
  'record.sort.reference-label':
    '{field} shows names but holds ids, so the server can only sort it by id. Denormalize the name into the read model (customerName, say) and sort by that field.',
  'record.sort.too-many': 'A cursor view sorts on at most {max} fields.',
  'record.summaries.invalid': 'The summary settings could not be read.',
  'record.summary.duplicate': 'The {fn} summary of {field} is listed twice.',
  'record.summary.unsupported': '{field} does not offer the {fn} summary.',
  'record.table.invalid': 'The table settings could not be read.',
} satisfies Record<string, string>;
