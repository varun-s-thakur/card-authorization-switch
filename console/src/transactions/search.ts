import type { Schemas, paths } from "../api/client";

// The search of the transactions screen as it stands in the address (docs/design.md section 45). Every value is checked
// against the same limits as admin/openapi.yaml before it is sent.

export const FILTERS = ["rrn", "stan", "panLast4", "state", "responseCode", "from", "to"] as const;
export type Filter = (typeof FILTERS)[number];
export type Draft = Record<Filter, string>;
export type Errors = Partial<Record<Filter | "cursor", string>>;
export type Query = NonNullable<paths["/api/transactions"]["get"]["parameters"]["query"]>;

// A record and not a list: the compiler asks for a state that is added to the API.
const STATE_SET: Record<Schemas["TransactionState"], true> = {
  REFUSED: true,
  FORWARDED: true,
  APPROVED: true,
  DECLINED: true,
  TIMED_OUT: true,
  REVERSING: true,
  REVERSED: true,
};
export const STATES = Object.keys(STATE_SET);

/** The codes of the switch (docs/design.md section 10). */
export const RESPONSE_CODES = ["00", "05", "12", "14", "30", "51", "61", "68", "91", "94", "96"];

function isState(value: string): value is Schemas["TransactionState"] {
  return Object.hasOwn(STATE_SET, value);
}

/** `2026-12-30 14:02[:31[.120]]`, always UTC, as RFC 3339; null if it is no such time. */
export function utcInput(text: string): string | null {
  const match = /^(\d{4}-\d{2}-\d{2})[ T](\d{2}:\d{2})(:\d{2}(\.\d{1,3})?)?( ?Z| UTC)?$/.exec(text);
  if (match === null) {
    return null;
  }
  const [, day = "", minute = "", second = ":00"] = match;
  const time = `${day}T${minute}${second}`;
  const date = new Date(`${time}Z`);
  // A 31st of February would move on into March.
  return !Number.isNaN(date.getTime()) && date.toISOString().startsWith(time.slice(0, 19)) ? `${time}Z` : null;
}

export function draftOf(params: URLSearchParams): Draft {
  const value = (filter: Filter) => params.get(filter) ?? "";
  return {
    rrn: value("rrn"),
    stan: value("stan"),
    panLast4: value("panLast4"),
    state: value("state"),
    responseCode: value("responseCode"),
    from: value("from"),
    to: value("to"),
  };
}

/** The query to send, or what is wrong. An empty field is no filter. */
export function check(draft: Draft, cursor: string | null): { query: Query; errors: Errors } {
  const query: Query = {};
  const errors: Errors = {};
  const { rrn, stan, panLast4, state, responseCode } = draft;

  if (rrn !== "") {
    if (/^[ -~]{12}$/.test(rrn)) query.rrn = rrn;
    else errors.rrn = "An RRN has 12 characters.";
  }
  if (stan !== "") {
    if (/^[0-9]{6}$/.test(stan)) query.stan = stan;
    else errors.stan = "A STAN has 6 digits.";
  }
  if (panLast4 !== "") {
    if (/^[0-9]{4}$/.test(panLast4)) query.panLast4 = panLast4;
    else errors.panLast4 = "Give the last 4 digits of the card.";
  }
  if (state !== "") {
    if (isState(state)) query.state = state;
    else errors.state = "No such state.";
  }
  if (responseCode !== "") {
    if (/^[0-9]{2}$/.test(responseCode)) query.responseCode = responseCode;
    else errors.responseCode = "A response code has 2 digits.";
  }
  for (const filter of ["from", "to"] as const) {
    if (draft[filter] === "") continue;
    const time = utcInput(draft[filter]);
    if (time === null) errors[filter] = "Give a UTC time as 2026-12-30 14:02 or 2026-12-30 14:02:31.";
    else query[filter] = time;
  }
  if (query.from !== undefined && query.to !== undefined && Date.parse(query.to) <= Date.parse(query.from)) {
    errors.to = "“To” must be after “From”.";
  }
  if (cursor !== null) {
    if (/^[A-Za-z0-9_-]{1,64}$/.test(cursor)) query.cursor = cursor;
    else errors.cursor = "This page does not exist. Go to the newest.";
  }
  return { query, errors };
}

/** The address of a search: only the filters that are set, and the cursor if there is one. */
export function searchOf(draft: Draft, cursor: string | null = null): string {
  const params = new URLSearchParams();
  for (const filter of FILTERS) {
    if (draft[filter] !== "") params.set(filter, draft[filter]);
  }
  if (cursor !== null) params.set("cursor", cursor);
  const text = params.toString();
  return text === "" ? "" : `?${text}`;
}
