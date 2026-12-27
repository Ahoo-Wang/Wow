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

/**
 * Definition admission.
 *
 * A definition is code, so these are read by whoever wrote the release rather
 * than by the person using the view — they name the declaration at fault.
 */
export const definitionMessages = {
  'definition.requires.invalid':
    'The features a definition requires must be a list of names.',
  'definition.requires.unsupported':
    'The definition requires features this version of the engine does not have: {features}.',
  'definition.field.search-fields-unknown':
    '{field} searches {missing}, which the definition does not declare.',
  'definition.search.reference-label':
    '{field} searches {references}, which hold ids read as names: the server matches the stored id, not the name shown. Denormalize the name into the read model (customerName, say) and search that field.',
  'definition.field.element-search-fields-required':
    '{field} searches inside an entry, so it has to name the entry fields it looks in.',
  'definition.field.search-mode-invalid':
    '{field} declares an unknown search mode: {value}.',
  'definition.analysis.date-part-not-temporal':
    '{field} offers grouping by weekday or hour, but holds no date or time.',
  'definition.analysis.date-part-unknown':
    '{field} declares an unknown calendar part: {value}.',
  'definition.analysis.default-limit-too-large':
    'The default row limit exceeds the maximum.',
  'definition.analysis.element-field-unknown':
    '{path} declares no field named {field}.',
  'definition.analysis.element-undeclared':
    'The analysis expands {path}, which is not a field holding elements.',
  'definition.analysis.elements-too-many':
    'The analysis declares more than {max} nested levels.',
  'definition.analysis.field-unknown':
    'The analysis capability names {field}, which the definition does not declare.',
  'definition.analysis.limit-invalid':
    'An analysis limit must be a positive whole number.',
  'definition.analysis.no-metric':
    'The analysis capability offers no metric to start from.',
  'definition.field.cell-invalid':
    '{field} declares an unknown cell renderer: {value}.',
  'definition.field.element-match-unsortable':
    '{field} holds an array of objects, which cannot be sorted.',
  'definition.field.element-title-unknown':
    '{field} titles its elements by {title}, which its elements do not declare.',
  'definition.field.element-title-not-a-value':
    '{field} titles its elements by {title}, which holds no value of its own to read.',
  'definition.field.editor-removed':
    '{field} declares an editor, which no longer exists; delete the member.',
  'definition.field.temporal-invalid':
    '{field} declares a time storage the engine cannot write: {value}.',
  'definition.field.numeric-invalid':
    '{field} declares a number format the engine cannot write: {value}.',
  'definition.field.temporal-misplaced':
    '{field} declares a time storage, but its type {kind} writes no time.',
  'definition.field.time-precision-invalid':
    '{field} declares an unknown time precision: {value}.',
  'definition.field.time-precision-misplaced':
    '{field} declares a time precision, but reads as {cell}, which has no time of day.',
  'definition.field.tone-invalid':
    '{field} declares an unknown option tone: {value}.',
  'definition.field.boolean-option':
    '{field} is a yes-or-no field; its options name only "true" and "false", not {value}.',
  'definition.field.duplicate': 'The field {field} is declared twice.',
  'definition.fieldGroup.duplicate': 'The group {group} is declared twice.',
  'definition.fieldGroup.field-duplicate':
    'The group {group} lists {field}, which is already listed under another group.',
  'definition.fieldGroup.field-unknown':
    'The group {group} lists {field}, which the definition does not declare.',
  'definition.fieldGroup.invalid': 'A field group needs an id and a label.',
  'definition.field.string-comparison-invalid':
    '{field} declares an unknown text comparison: {value}.',
  'definition.field.kind-unregistered':
    '{field} uses the unregistered type {kind}.',
  'definition.field.name-invalid': '{field} is not a usable field name.',
  'definition.id-duplicate': 'Two definitions share the id {id}.',
  'definition.id.separator': 'A definition id cannot contain {separator}.',
  'definition.record.layouts-empty': 'The record capability offers no layout.',
  'definition.record.kanban-lane-withheld':
    "Every field the kanban could be laid out by is sensitive ({fields}); a board would show each record's masked value, so no board can be laid out.",
  'definition.record.kanban-no-lane':
    'The kanban layout needs an enum field with options to lay lanes out by.',
  'definition.record.max-window-invalid':
    'The paging window must be a whole number of rows above zero, not {value}.',
  'definition.record.max-sort-fields-invalid':
    'The sort bound must be a whole number of fields, not {value}.',
  'definition.record.max-window-cursor':
    'A paging window bounds pages, and this source pages by cursor.',
  'definition.record.row-key-unknown':
    'The row key {field} is not a declared field.',
  'definition.record.row-field-unknown':
    'The row field {field} is not a declared field.',
  'definition.record.row-field-not-a-path':
    'The row field {field} is a search or metadata handle, not a value a row holds.',
  'definition.record.row-name-unknown':
    'The row name {field} is not a declared field.',
  'definition.record.row-name-not-a-path':
    'The row name {field} is a search or metadata handle, not a value a row holds.',
  'definition.record.row-key-unsortable':
    'The row key {field} must be sortable: every page is ordered by it last, so a row never shows on two pages.',
  'definition.view.id-duplicate': 'Two views share the id {id}.',
  'definition.view.id-separator': 'A view id cannot contain {separator}.',
  'definition.view.kind-mismatch':
    'A {kind} view does not belong to a {definition} definition.',
  'definition.view.analysis-open':
    'The analyses this view needs come from its source: its snapshot offers none, so it opens only where the source grants some.',
  'definition.view.owned-invalid':
    'The analysis panel {panel} holds is incomplete or set up wrong.',
  // What building a definition from its descriptor found (`defineView`).
  'definition.field.invalid':
    'Field {field} is not in the expected shape and was skipped.',
  'definition.field.undescribed':
    '{field} is not a path the source’s descriptor lists.',
  'definition.field.kind-unknown':
    'The descriptor does not say what kind of value {field} holds; give it a kind.',
  'definition.field.unlabelled':
    '{field} has no label of its own, so it is shown by its title, its description or its path.',
  'definition.field.deprecated':
    '{field} is deprecated by its source ({message}); say why it is kept.',
  'definition.field.not-elements':
    '{field} is not an array whose entries the source lists.',
  'definition.field.sort-wider': '{field} does not sort at its source.',
  'definition.field.operator-wider':
    '{field} does not take “{operator}” at its source.',
  'definition.field.summary-wider':
    '{field} cannot be summarised by {fn} at its source.',
  'definition.field.analysis-wider':
    '{field} does not offer {what} to analyses at its source.',
  'definition.option.undescribed':
    '{value} is not one of the values the source lists for {field}.',
  'definition.analysis.wider': 'The source does not offer {what} to analyses.',
  'definition.record.paging-wider': 'The source does not page by {paging}.',
  'definition.timeField.unknown':
    'The time field {field} is not a field of the definition.',
  'definition.timeField.not-time': 'The time field {field} is not a moment.',
  'definition.text.unknown': 'No words are given for the key {key}.',
  'definition.text.fallback':
    'The words in force give none for the key {key}; the engine’s starting words say it instead.',
  'definition.source.unregistered':
    'No source is registered for {source}: register this definition with its source.',
  'definition.descriptor.missing':
    'No descriptor was given for the source {source}, so its capabilities go unchecked.',
  'binding.definition.unknown':
    'A binding names {id}, which no resource registers: what it binds is lost.',
  'binding.action.primary-extra':
    'The binding of {id} marks several actions primary: {first} is drawn as the primary button, and {others} as ordinary actions.',
} satisfies Record<string, string>;
