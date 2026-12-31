import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Link, Navigate, useLocation, useNavigate, useSearchParams } from "react-router";
import { createApi, unwrap, type Schemas } from "../api/client";
import { check, draftOf, searchOf, type Draft, type Query } from "../transactions/search";
import { SearchForm } from "../transactions/SearchForm";
import styles from "../transactions/Transactions.module.css";
import { DataTable, type Column } from "../ui/DataTable";
import { ReadError } from "../ui/ReadError";
import { Empty, Loading } from "../ui/States";
import { transactionStatus } from "../ui/status";
import { StatusBadge } from "../ui/StatusBadge";
import { Amount, Unknown, UtcTime } from "../ui/Values";
import { Screen } from "./Screen";

export function Transactions() {
  const [params] = useSearchParams();
  const location = useLocation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const applied = draftOf(params);
  const cursor = params.get("cursor");

  // A longer value could be a card number: it leaves the address, and the history of the browser, at once.
  // Every one of them: a second `panLast4` stays in the address although only the first is read.
  if (params.getAll("panLast4").some((value) => value.length > 4)) {
    return (
      <Navigate
        replace
        to={{ search: searchOf({ ...applied, panLast4: applied.panLast4.length > 4 ? "" : applied.panLast4 }, cursor) }}
      />
    );
  }

  // New rows arrive all the time, so asking again for the same page reads it again.
  const readAgain = () => void queryClient.invalidateQueries({ queryKey: ["transactions"] });

  function search(draft: Draft) {
    readAgain();
    void navigate({ search: searchOf(draft) });
  }

  const { query, errors } = check(applied, cursor);

  return (
    <Screen title="Transactions">
      <SearchForm applied={applied} onSearch={search} />
      {errors.cursor !== undefined && <p role="alert">{errors.cursor}</p>}
      {Object.keys(errors).length === 0 ? (
        <Results query={query} from={`${location.pathname}${location.search}`} />
      ) : (
        <Empty title="Not searched">
          <p>The address holds a value that cannot be searched for.</p>
        </Empty>
      )}
      <nav className={styles.pages} aria-label="Pages">
        <Link to={{ search: searchOf(applied) }} onClick={readAgain}>
          ‹ Newest
        </Link>
        <Older query={query} applied={applied} valid={Object.keys(errors).length === 0} />
      </nav>
    </Screen>
  );
}

function useTransactions(query: Query, enabled: boolean) {
  return useQuery({
    queryKey: ["transactions", query],
    queryFn: ({ signal }) => unwrap(createApi().GET("/api/transactions", { params: { query }, signal })),
    enabled,
  });
}

function Older({ query, applied, valid }: { query: Query; applied: Draft; valid: boolean }) {
  const { data } = useTransactions(query, valid);
  const next = valid ? (data?.next ?? null) : null;
  return next === null ? (
    <span className={styles.muted}>Older ›</span>
  ) : (
    <Link to={{ search: searchOf(applied, next) }}>Older ›</Link>
  );
}

function Results({ query, from }: { query: Query; from: string }) {
  const { data, error, dataUpdatedAt, refetch } = useTransactions(query, true);
  return (
    <>
      <ReadError error={error} readAt={data === undefined ? 0 : dataUpdatedAt} onRetry={() => void refetch()} />
      {data === undefined && error === null && <Loading what="transactions" />}
      {data !== undefined &&
        (data.items.length === 0 ? (
          <Empty title="No transactions found">
            <p>Nothing matches this search.</p>
          </Empty>
        ) : (
          <DataTable caption="Transactions, newest first" columns={columns(from)} rows={data.items} rowKey={id} />
        ))}
    </>
  );
}

const id = (row: Schemas["Transaction"]) => row.id;

function columns(from: string): Column<Schemas["Transaction"]>[] {
  return [
    {
      header: "Received",
      cell: (row) => (
        // The detail links back to this search.
        <Link to={`/transactions/${row.id}`} state={{ from }}>
          <UtcTime time={row.receivedAt} />
        </Link>
      ),
    },
    { header: "Card", cell: (row) => row.panMasked },
    { header: "Amount", cell: (row) => <Amount minorUnits={row.amountMinor} currency={row.currency} /> },
    { header: "Issuer", cell: (row) => row.issuerId ?? <Unknown /> },
    { header: "State", cell: (row) => <StatusBadge status={transactionStatus(row.state)} /> },
    { header: "Code", cell: (row) => row.responseCode ?? <Unknown /> },
  ];
}
