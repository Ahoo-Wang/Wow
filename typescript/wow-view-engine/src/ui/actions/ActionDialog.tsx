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

import { useId, useRef, useState, type KeyboardEvent } from 'react';
import { RotateCcwIcon } from 'lucide-react';
import type { FilterValue, RecordKey } from '../../model/index.js';
import type { EditorDescriptor } from '../../filter/index.js';
import { askedOver, type ActionFormField } from '../../runtime/actions.js';
import type { PendingAction, PendingFieldOptions } from '../../react/index.js';
import {
  AlertDialog,
  AlertDialogAction,
  AlertDialogCancel,
  AlertDialogDescription,
  AlertDialogFooter,
  AlertDialogHeader,
  AlertDialogTitle,
} from '../components/alert-dialog.js';
import {
  Alert,
  AlertAction,
  AlertDescription,
  AlertTitle,
} from '../components/alert.js';
import { Button } from '../components/button.js';
import { Skeleton } from '../components/skeleton.js';
import { LineAlert } from '../kit/alerts.js';
import {
  Field,
  FieldDescription,
  FieldGroup,
  FieldLabel,
} from '../components/field.js';
import { FilterValueEditor } from '../filter/FilterValueEditor.js';
import {
  useSayWith,
  useViewMessages,
  type MessageFormatters,
} from '../kit/MessagesProvider.js';
import { focusIn, focusableIn, type FinalFocus } from '../kit/focus.js';
import { AlertDialogContent } from '../kit/popups.js';
import { DestructiveAction } from '../kit/variants.js';
import { isComposingKey } from '../kit/composing.js';

interface ActionDialogProps {
  /** What is waiting on the reader; nothing is open while `null`. */
  pending: PendingAction | null;
  onInput(name: string, value: unknown): void;
  /** Re-runs `optionsFor` for a field whose dynamic options failed to load. */
  onRetryOptions?(name: string): void;
  onOnlyAble(): void;
  onConfirm(): void;
  onCancel(): void;
  /** Where the keyboard goes as it closes: the control that asked. */
  finalFocus?: FinalFocus;
}

/** How many refused records are named by key before the rest are counted. */
const KEYS_NAMED = 3;

/**
 * The question an action asks before it is sent, and its form.
 *
 * How many records it is for — or, for one, which: the reader confirms the
 * record they meant — and what it does beyond the obvious, in the host's
 * words (`confirm`) or, where the host said none, the engine's; the fields
 * the command needs, drawn by the condition editor's own value controls;
 * and over a selection, the records the engine already knows will not take
 * it, by reason with their keys — 「5 条里 3 条能重试」 — with one press to
 * pick only the ones that can, and the answer counting what will be sent
 * (「催发货 3 条」). Sent anyway, the refused are reported as not run and
 * left selected; nothing is lost.
 *
 * A modal that an outside press does not dismiss, the keyboard inside
 * until an answer. Only a dangerous question with nothing to fill is an
 * `alertdialog` — read out as urgent, which a loss is; a form, or a routine
 * question, is a `dialog`. The answer stays pressable while a required
 * field is blank: pressing it marks what is missing and takes the keyboard
 * there, rather than a grey button that says nothing of why. The words stay
 * while it animates closed, rather than blanking.
 */
export function ActionDialog({
  pending,
  onInput,
  onRetryOptions,
  onOnlyAble,
  onConfirm,
  onCancel,
  finalFocus,
}: ActionDialogProps) {
  const messages = useViewMessages();
  const sayWith = useSayWith();
  const id = useId();
  const form = useRef<HTMLDivElement>(null);
  const [shown, setShown] = useState(pending);
  if (pending && pending !== shown) setShown(pending);
  // Which opening has had an answer pressed with a field still blank: from
  // then on, what is missing is marked so.
  const [tried, setTried] = useState<string | null>(null);
  const open = pending !== null;
  if (!open && tried !== null) setTried(null);
  if (!shown) return null;
  const { action, place, keys, confirm, refused, able, missing, invalid } =
    shown;
  const opening = `${action.id}\u0000${place}\u0000${keys.join('\u0000')}`;
  // A selection's question counts what will be sent: 「跳过 4 条？」 over a
  // selection where 3 can be read as 4 going, the body then saying 3.
  const sent = askedOver(place, keys, able);
  const count = sent.length;
  // What a record is called: its name where the definition gives rows one.
  const nameOf = (key: RecordKey) => shown.names?.get(key) ?? String(key);
  // One record is named, not counted: the one that will be sent.
  const record = count === 1 ? nameOf(sent[0]) : null;
  const values = {
    ...confirm?.values,
    count,
    ...(record === null ? {} : { record }),
    ...(shown.value === null ? {} : { value: shown.value }),
  };
  const named = sayWith(action.label, values);
  const title = confirm
    ? sayWith(confirm.title, values)
    : record !== null
      ? messages.label(
          place === 'bulk'
            ? 'label.action.confirm-record'
            : 'label.action.on-record',
          { action: named, record },
        )
      : messages.label('label.action.confirm', { action: named, count });
  const body = [
    confirm?.body ? sayWith(confirm.body, values) : '',
    // The host's question may count rather than name: the record is said.
    confirm && record !== null
      ? messages.label('label.action.record', { record })
      : '',
    place === 'bulk' ? messages.label('label.action.left') : '',
  ]
    .filter(Boolean)
    .join(' ');
  const bulk = place === 'bulk';
  const answered = sayWith(confirm?.action ?? action.label, values);
  // Over a selection the answer counts what will be sent.
  const answer =
    bulk && keys.length > 1
      ? messages.label('label.action.bulk', {
          action: answered,
          count: able.length,
        })
      : answered;
  const danger = (confirm?.tone ?? action.tone) === 'danger';
  // A form the source handed back is marked from the start: what it
  // refused is the first thing to read.
  const returned = shown.returned;
  const marked = tried === opening || returned !== undefined;
  const noneId = `${id}-none`;
  const Confirm = danger ? DestructiveAction : AlertDialogAction;
  const optionsPending = Object.values(shown.fieldOptions ?? {}).some(
    entry => entry.status === 'loading' || entry.status === 'error',
  );
  // What keeps the answer from being sent: the blank, then the refused,
  // each in the form's order.
  const blocked = Object.keys(action.form ?? {}).filter(
    name => missing.includes(name) || name in invalid,
  );
  // The first blank or refused field, by its name (a name is the host's,
  // so it is matched, never written into a selector).
  const firstBlocked = () =>
    [...(form.current?.querySelectorAll('[data-field]') ?? [])].find(
      field => field.getAttribute('data-field') === blocked[0],
    );
  const press = () => {
    if (optionsPending) return;
    if (blocked.length > 0) {
      setTried(opening);
      focusIn(firstBlocked());
      return;
    }
    onConfirm();
  };
  // Enter in a typed field answers, as it does in any form. A choice, or a
  // yes or no, is a select's button, whose own Enter opens its list; a word
  // still being composed is the input method's.
  const enter = (event: KeyboardEvent) => {
    if (event.key !== 'Enter' || isComposingKey(event)) return;
    if (!(event.target instanceof HTMLInputElement)) return;
    event.preventDefault();
    if (open && able.length > 0 && !optionsPending) press();
  };
  return (
    <AlertDialog
      open={open}
      onOpenChange={next => {
        if (!next) onCancel();
      }}
    >
      <AlertDialogContent
        data-slot="action-dialog"
        data-action={action.id}
        role={danger && !shown.form ? 'alertdialog' : 'dialog'}
        // Handed back, it opens on the first field the source refused.
        {...(returned && blocked.length > 0
          ? { initialFocus: () => focusableIn(firstBlocked()) ?? true }
          : {})}
        {...(finalFocus ? { finalFocus } : {})}
      >
        <AlertDialogHeader>
          <AlertDialogTitle>{title}</AlertDialogTitle>
          {body && <AlertDialogDescription>{body}</AlertDialogDescription>}
        </AlertDialogHeader>
        {/* Why the source refused what was typed, where it named no field
            of the form: above them all, said as it appears. */}
        {returned?.reason && (
          <Alert
            variant="destructive"
            data-slot="action-returned"
            data-tone="danger"
          >
            <AlertDescription>{messages.say(returned.reason)}</AlertDescription>
          </Alert>
        )}
        {shown.form && action.form && (
          <FieldGroup ref={form} data-slot="action-form" onKeyDown={enter}>
            {Object.entries(action.form).map(([name, field], index) => (
              <FormField
                key={name}
                id={`${id}-${index}`}
                name={name}
                field={field}
                resolvedOptions={shown.fieldOptions?.[name]}
                value={shown.input[name]}
                invalid={marked && blocked.includes(name)}
                problem={marked ? invalid[name] : undefined}
                onChange={value => onInput(name, value)}
                onRetryOptions={
                  onRetryOptions ? () => onRetryOptions(name) : undefined
                }
                messages={messages}
              />
            ))}
          </FieldGroup>
        )}
        {refused.length > 0 && (
          <RefusedRecords
            noneId={noneId}
            ableCount={able.length}
            totalCount={keys.length}
            actionName={named}
            refused={refused}
            nameOf={nameOf}
            messages={messages}
          />
        )}
        <AlertDialogFooter>
          <AlertDialogCancel>
            {messages.label('label.action.cancel')}
          </AlertDialogCancel>
          {bulk && refused.length > 0 && able.length > 0 && (
            <Button
              type="button"
              variant="outline"
              data-slot="action-only-able"
              onClick={onOnlyAble}
            >
              {messages.label('label.action.only-able', { count: able.length })}
            </Button>
          )}
          {/* Held off when nothing would be sent (said why above) or while
              dynamic field options are loading or failed to load. */}
          <Confirm
            className="fve:aria-disabled:opacity-50"
            disabled={!open || able.length === 0 || optionsPending}
            focusableWhenDisabled
            aria-describedby={able.length === 0 ? noneId : undefined}
            onClick={press}
          >
            {answer}
          </Confirm>
        </AlertDialogFooter>
      </AlertDialogContent>
    </AlertDialog>
  );
}

/** Records that cannot take the action, grouped by refusal reason. */
function RefusedRecords({
  noneId,
  ableCount,
  totalCount,
  actionName,
  refused,
  nameOf,
  messages,
}: {
  noneId: string;
  ableCount: number;
  totalCount: number;
  actionName: string;
  refused: PendingAction['refused'];
  nameOf(key: RecordKey): string;
  messages: MessageFormatters;
}) {
  return (
    <div
      data-slot="action-refused"
      className="fve:flex fve:flex-col fve:gap-1 fve:text-sm fve:text-muted-foreground"
    >
      <p id={noneId}>
        {messages.label(
          ableCount === 0 ? 'label.action.none-able' : 'label.action.able',
          { able: ableCount, count: totalCount, action: actionName },
        )}
      </p>
      <p>{messages.label('label.action.refused')}</p>
      <ul className="fve:list-disc fve:pl-5">
        {refused.map(group => (
          <li key={group.reason}>
            <span>
              {messages.label('label.bulk.reason', {
                reason: messages.say(group.reason),
                count: group.keys.length,
              })}
            </span>{' '}
            <span className="fve:break-all">
              {keysOf(group.keys, messages, nameOf)}
            </span>
          </li>
        ))}
      </ul>
    </div>
  );
}

/** A few of the refused by name, and how many more. */
function keysOf(
  keys: readonly RecordKey[],
  messages: MessageFormatters,
  nameOf: (key: RecordKey) => string,
): string {
  const first = keys.slice(0, KEYS_NAMED).map(nameOf).join(', ');
  const more = keys.length - KEYS_NAMED;
  return more > 0
    ? messages.label('label.action.refused-keys-more', {
        keys: first,
        count: more,
      })
    : first;
}

/** The editor a form field is drawn with: the condition editor's own. */
function editorOf(field: ActionFormField): EditorDescriptor {
  if (field.options) return { input: 'select', options: [...field.options] };
  return { input: field.input ?? 'text' };
}

/**
 * One field of the form: its label pointing at its control, the control
 * required where the field is, and 「必填」 the control's description —
 * marked invalid only once an answer was pressed without it. A value the
 * field's `check` refuses is marked the same way, its reason the
 * description in place of 「必填」.
 */
function FormField({
  id,
  name,
  field,
  resolvedOptions,
  value,
  invalid,
  problem,
  onChange,
  onRetryOptions,
  messages,
}: {
  id: string;
  name: string;
  field: ActionFormField;
  resolvedOptions?: PendingFieldOptions;
  value: unknown;
  invalid: boolean;
  /** Why the field's `check` refuses its value, once marked. */
  problem: string | undefined;
  onChange(value: FilterValue): void;
  onRetryOptions?(): void;
  messages: MessageFormatters;
}) {
  const label = messages.say(field.label);
  const required = field.required !== false;
  const hint = `${id}-hint`;
  const described = required || problem !== undefined;

  if (resolvedOptions?.status === 'loading') {
    return (
      <Field data-field={name} data-loading="">
        <FieldLabel>{label}</FieldLabel>
        <div
          data-slot="action-field-loading"
          role="status"
          aria-busy="true"
          className="fve:flex fve:items-center fve:gap-2"
        >
          <Skeleton className="fve:h-8 fve:flex-1" />
          <span className="fve:sr-only">
            {messages.label('label.action.options.loading')}
          </span>
        </div>
      </Field>
    );
  }

  if (resolvedOptions?.status === 'error') {
    return (
      <Field data-field={name} data-invalid="">
        <FieldLabel>{label}</FieldLabel>
        <LineAlert tone="error" data-slot="action-field-error">
          <AlertTitle>
            {resolvedOptions.reason
              ? messages.say(resolvedOptions.reason)
              : messages.label('label.action.options.failed')}
          </AlertTitle>
          {onRetryOptions && (
            <AlertAction>
              <Button
                type="button"
                variant="outline"
                size="xs"
                data-slot="action-field-retry"
                onClick={onRetryOptions}
              >
                <RotateCcwIcon data-icon="inline-start" />
                {messages.label('label.action.options.retry')}
              </Button>
            </AlertAction>
          )}
        </LineAlert>
      </Field>
    );
  }

  if (resolvedOptions?.status === 'ready') {
    if (resolvedOptions.options.length === 0) {
      return (
        <Field data-field={name} data-invalid={invalid || undefined}>
          <FieldLabel>{label}</FieldLabel>
          <p
            data-slot="action-field-empty"
            role="status"
            className="fve:text-sm fve:text-muted-foreground"
          >
            {messages.label('label.action.options.empty')}
          </p>
        </Field>
      );
    }
    const dynamicOptions = [...resolvedOptions.options];
    return (
      <Field data-field={name} data-invalid={invalid || undefined}>
        <FieldLabel htmlFor={id}>{label}</FieldLabel>
        <FilterValueEditor
          editor={{ input: 'select', options: dynamicOptions }}
          kind="enum"
          label={field.label}
          value={(value ?? null) as FilterValue}
          invalid={invalid}
          control={{
            id,
            required,
            ...(described ? { describedBy: hint } : {}),
          }}
          options={dynamicOptions}
          onChange={onChange}
        />
        {described && (
          <FieldDescription id={hint}>
            {problem !== undefined
              ? messages.say(problem)
              : messages.label('label.action.required')}
          </FieldDescription>
        )}
      </Field>
    );
  }

  return (
    <Field data-field={name} data-invalid={invalid || undefined}>
      <FieldLabel htmlFor={id}>{label}</FieldLabel>
      <FilterValueEditor
        editor={editorOf(field)}
        kind={field.options ? 'enum' : (field.input ?? 'string')}
        label={field.label}
        value={(value ?? null) as FilterValue}
        invalid={invalid}
        control={{
          id,
          required,
          ...(described ? { describedBy: hint } : {}),
        }}
        {...(field.options ? { options: [...field.options] } : {})}
        onChange={onChange}
      />
      {described && (
        <FieldDescription id={hint}>
          {problem !== undefined
            ? messages.say(problem)
            : messages.label('label.action.required')}
        </FieldDescription>
      )}
    </Field>
  );
}
