import { useId, useState, type SubmitEvent } from "react";
import { check, FILTERS, RESPONSE_CODES, STATES, type Draft, type Errors, type Filter } from "./search";
import styles from "./Transactions.module.css";

type Props = {
  /** What the address holds. */
  applied: Draft;
  onSearch: (draft: Draft) => void;
};

export function SearchForm({ applied, onSearch }: Props) {
  const [edit, setEdit] = useState({ applied, draft: applied, errors: check(applied, null).errors, tooLong: false });
  // Another address, by Back or a link, puts its values into the fields.
  if (FILTERS.some((filter) => edit.applied[filter] !== applied[filter])) {
    setEdit({ applied, draft: applied, errors: check(applied, null).errors, tooLong: false });
  }
  const { draft, errors, tooLong } = edit;

  function change(filter: Filter, value: string) {
    // The card field never holds more than 4 digits, so that no card number can reach the address.
    // Deleting is always possible, also of letters that came with the address.
    if (filter === "panLast4" && value.length >= draft.panLast4.length && !/^[0-9]{0,4}$/.test(value)) {
      setEdit({ ...edit, tooLong: true });
      return;
    }
    setEdit({ ...edit, draft: { ...draft, [filter]: value }, tooLong: filter === "panLast4" ? false : tooLong });
  }

  function submit(event: SubmitEvent) {
    event.preventDefault();
    const found = check(draft, null).errors;
    setEdit({ ...edit, errors: found, tooLong: false });
    if (Object.keys(found).length === 0) {
      onSearch(draft);
    }
  }

  const field = (filter: Filter) => ({
    filter,
    value: draft[filter],
    errors,
    onChange: (value: string) => {
      change(filter, value);
    },
  });

  return (
    <form className={styles.form} onSubmit={submit} noValidate aria-label="Search">
      <TextField {...field("rrn")} label="RRN" />
      <TextField {...field("stan")} label="STAN" numeric />
      <TextField
        {...field("panLast4")}
        label="Card, last 4"
        numeric
        note={tooLong ? "Only the last 4 digits." : undefined}
      />
      <SelectField {...field("state")} label="State" options={STATES} />
      <SelectField {...field("responseCode")} label="Response code" options={RESPONSE_CODES} />
      <TextField {...field("from")} label="From (UTC)" placeholder="YYYY-MM-DD HH:MM" />
      <TextField {...field("to")} label="To (UTC)" placeholder="YYYY-MM-DD HH:MM" />
      <button type="submit">Search</button>
    </form>
  );
}

type FieldProps = {
  filter: Filter;
  label: string;
  value: string;
  errors: Errors;
  onChange: (value: string) => void;
};

function TextField({
  filter,
  label,
  value,
  errors,
  onChange,
  numeric = false,
  placeholder,
  note,
}: FieldProps & { numeric?: boolean; placeholder?: string; note?: string | undefined }) {
  const id = useId();
  const message = note ?? errors[filter];
  return (
    <div className={styles.field}>
      <label htmlFor={id}>{label}</label>
      <input
        id={id}
        name={filter}
        value={value}
        inputMode={numeric ? "numeric" : "text"}
        autoComplete="off"
        spellCheck={false}
        placeholder={placeholder}
        aria-invalid={errors[filter] !== undefined}
        aria-describedby={message === undefined ? undefined : `${id}-message`}
        onChange={(event) => {
          onChange(event.target.value);
        }}
      />
      <Message id={`${id}-message`} text={message} />
    </div>
  );
}

function SelectField({ filter, label, value, errors, onChange, options }: FieldProps & { options: string[] }) {
  const id = useId();
  const message = errors[filter];
  // A value from the address that is not in the list is shown as it is, not swapped for another.
  const all = value === "" || options.includes(value) ? options : [...options, value];
  return (
    <div className={styles.field}>
      <label htmlFor={id}>{label}</label>
      <select
        id={id}
        name={filter}
        value={value}
        aria-invalid={message !== undefined}
        aria-describedby={message === undefined ? undefined : `${id}-message`}
        onChange={(event) => {
          onChange(event.target.value);
        }}
      >
        <option value="">Any</option>
        {all.map((option) => (
          <option key={option} value={option}>
            {option}
          </option>
        ))}
      </select>
      <Message id={`${id}-message`} text={message} />
    </div>
  );
}

function Message({ id, text }: { id: string; text: string | undefined }) {
  // An alert, so that a screen reader says it when Search is pressed: the focus is elsewhere then.
  return text === undefined ? null : (
    <span id={id} className={styles.problem} role="alert">
      <span aria-hidden="true">▲ </span>
      {text}
    </span>
  );
}
