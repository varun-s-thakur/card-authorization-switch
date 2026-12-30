import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Link, useSearchParams } from "react-router";
import { createApi, unwrap, type Schemas } from "../api/client";
import { READ_AGAIN_MS } from "../api/useIssuers";
import styles from "../saf/Saf.module.css";
import { Summary } from "../saf/Summary";
import { CopyButton } from "../ui/CopyButton";
import { DataTable, type Column } from "../ui/DataTable";
import { ReadError, useLastError } from "../ui/ReadError";
import { Empty, Loading } from "../ui/States";
import { Unknown, UtcTime } from "../ui/Values";
import { Screen } from "./Screen";

type Row = Schemas["AdviceRow"];
type State = Schemas["OpenAdviceState"];

export function Saf() {
  const [params] = useSearchParams();
  const queryClient = useQueryClient();
  const state: State = params.get("tab") === "dead" ? "DEAD_LETTER" : "PENDING";
  const tab = TABS[state];
  const cursor = params.get("cursor");
  // The same limits as admin/openapi.yaml.
  const valid = cursor === null || /^[A-Za-z0-9_-]{1,64}$/.test(cursor);

  return (
    <Screen title="Store-and-forward">
      <Summary />
      <nav className={styles.tabs} aria-label="Advices">
        {Object.values(TABS).map((each) => (
          <Link key={each.name} to={{ search: each.search }} aria-current={each === tab ? "page" : undefined}>
            {each.name}
          </Link>
        ))}
      </nav>
      <p>{tab.note}</p>
      {valid ? (
        <Advices key={`${state}|${cursor ?? ""}`} state={state} cursor={cursor} />
      ) : (
        <p role="alert">This page does not exist. Go to the oldest.</p>
      )}
      <nav className={styles.pages} aria-label="Pages">
        <Link to={{ search: tab.search }} onClick={() => void queryClient.invalidateQueries({ queryKey: ["advices"] })}>
          ‹ Oldest
        </Link>
        <Newer state={state} cursor={cursor} search={tab.search} valid={valid} />
      </nav>
    </Screen>
  );
}

function useAdvices(state: State, cursor: string | null, enabled: boolean) {
  const query = cursor === null ? { state } : { state, cursor };
  return useQuery({
    queryKey: ["advices", query],
    queryFn: ({ signal }) => unwrap(createApi().GET("/api/saf", { params: { query }, signal })),
    refetchInterval: READ_AGAIN_MS,
    enabled,
  });
}

// The list is oldest first (design 46), so the next page holds newer advices.
function Newer(props: { state: State; cursor: string | null; search: string; valid: boolean }) {
  const { data } = useAdvices(props.state, props.cursor, props.valid);
  const next = props.valid ? (data?.next ?? null) : null;
  if (next === null) {
    return <span className={styles.muted}>Newer ›</span>;
  }
  const params = new URLSearchParams(props.search);
  params.set("cursor", next);
  return <Link to={{ search: `?${params.toString()}` }}>Newer ›</Link>;
}

function Advices({ state, cursor }: { state: State; cursor: string | null }) {
  const { none, caption, columns } = TABS[state];
  const { data, error, dataUpdatedAt, refetch } = useAdvices(state, cursor, true);
  const failed = useLastError(error, data);
  return (
    <>
      <ReadError error={failed} readAt={data === undefined ? 0 : dataUpdatedAt} onRetry={() => void refetch()} />
      {data === undefined && failed === null && <Loading what="the advices" />}
      {data !== undefined &&
        (data.items.length === 0 ? (
          <Empty title={cursor === null ? none : "Nothing on this page any more"} />
        ) : (
          <DataTable caption={caption} columns={columns} rows={data.items} rowKey={(row) => row.transactionId} />
        ))}
    </>
  );
}

const TRANSACTION: Column<Row> = {
  header: "Transaction",
  cell: (row) => <Link to={`/transactions/${row.transactionId}`}>#{row.transactionId}</Link>,
};
const ISSUER: Column<Row> = { header: "Issuer", cell: (row) => row.issuerId };
const ATTEMPTS: Column<Row> = { header: "Attempts", cell: (row) => row.advice.attempts };
const REFUSALS: Column<Row> = { header: "Refusals", cell: (row) => row.advice.refusals };
const WHY: Column<Row> = { header: "Why", cell: (row) => row.advice.reason };

const PENDING_COLUMNS: readonly Column<Row>[] = [
  TRANSACTION,
  ISSUER,
  { header: "Next MTI", cell: (row) => row.advice.nextMti ?? <Unknown /> },
  ATTEMPTS,
  REFUSALS,
  { header: "Next attempt", cell: (row) => <UtcTime time={row.advice.nextAttemptAt} /> },
  WHY,
];

const DEAD_COLUMNS: readonly Column<Row>[] = [
  TRANSACTION,
  ISSUER,
  { header: "Last code", cell: (row) => row.advice.responseCode ?? <Unknown /> },
  ATTEMPTS,
  REFUSALS,
  WHY,
  {
    header: "Put back with",
    cell: (row) => {
      // Exactly the command of design section 37.
      const command = `switch requeue ${row.transactionId}`;
      return (
        <span className={styles.command}>
          <code>{command}</code>
          <CopyButton text={command} what={`the requeue command for transaction ${row.transactionId}`} />
        </span>
      );
    },
  },
];

type Tab = {
  search: string;
  name: string;
  note: string;
  none: string;
  caption: string;
  columns: readonly Column<Row>[];
};

const TABS: Record<State, Tab> = {
  PENDING: {
    search: "",
    name: "Pending",
    note: "A next attempt that has passed is due: the advice goes out once its issuer is up.",
    none: "No advice is waiting",
    caption: "Pending advices, oldest first",
    columns: PENDING_COLUMNS,
  },
  DEAD_LETTER: {
    search: "?tab=dead",
    name: "Dead letters",
    note: "A dead letter waits for a person. Once the issuer is repaired, run its command where the switch runs: the console does not run it.",
    none: "No dead letters",
    caption: "Dead letters, oldest first",
    columns: DEAD_COLUMNS,
  },
};
