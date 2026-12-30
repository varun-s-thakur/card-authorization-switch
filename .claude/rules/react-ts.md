---
paths:
  - "console/**/*.ts"
  - "console/**/*.tsx"
  - "console/**/*.css"
---

Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# React and TypeScript rules (`console/`, design 45 and 46)

Only what `tsc --strict`, ESLint and Prettier cannot catch.

## Data

- **Types come from `admin/openapi.yaml`** (`npm run api`), never written by hand. The generated file is committed, and CI fails if it is stale.
- **No `any`, no `as` on data from outside.** The stream's JSON is parsed in one place that checks its shape.
- **Null means "not known":** show a dash. Never `?? 0`, never the last value as if it were live.
- **Server data lives in TanStack Query or the stream's one store,** not in `useState`. Filters, tab and cursor live in the URL.
- **An enum from the API is switched over exhaustively** (`never` in the default). `TrailEvent.event` is open: an unknown one shows its name.
- **Money** is integer minor units until it is formatted; no arithmetic on decimals.
- **Time** is shown in UTC with the zone. An age counts from the answer's `at`. Tests set the clock.

## React

- **`useEffect` only to reach something outside React** (the stream, uPlot, `visibilitychange`), always with its cleanup. What can be
  worked out from props or state is worked out while rendering.
- **Bounded in the browser too:** a chart's points are in a buffer of fixed size, and there is one stream for the whole app.
- A list has a stable key from the data, never the index.
- No `dangerouslySetInnerHTML`. No text from the API goes into a URL without `encodeURIComponent` or the router's own functions.

## Card numbers

- The field for a card takes 4 digits and refuses more. Nothing typed is logged or kept in `localStorage`.
- Fakes and tests use masked numbers with a BIN that starts with `99`.

## Every screen

- Loading, empty and error state, each with a test. The error state has a button to try again.
- Colour never stands alone: an icon and a word too. Colours, spacing and type come from the tokens, not from literals in a component.
- A button is a `<button>`, a link an `<a>`, a table has `<th scope>`, an input a `<label>`. Focus is visible.
- A chart has a sentence with its present, lowest and highest value, as a canvas says nothing to a screen reader.

## Tests

- Vitest and Testing Library, by role and name (`getByRole`), not by class or test ID. MSW fakes the API at the network, never a mocked hook.
- An unhandled request fails the test (`onUnhandledFrame: "error"` in MSW 3), and so does an unexpected `console.error`.
- `axe-core` runs on each screen in each state. No fixed waits: `findBy...`, or fake timers.
- Open the screen in a real browser at 1280 and 768 px before the gate (row `ui`).

## Packages

- `npm ci` from the lockfile; exact versions in `package.json`. A new package needs a reason in design section 45.
