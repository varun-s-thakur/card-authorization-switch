import { useQuery } from "@tanstack/react-query";
import type { ReactNode } from "react";
import { Link, useLocation, useParams } from "react-router";
import { createApi, unwrap, type Schemas } from "../api/client";
import { formatClock } from "../format/time";
import styles from "../transactions/Transactions.module.css";
import { trailSteps } from "../transactions/trail";
import { CopyButton } from "../ui/CopyButton";
import { ErrorState, Loading } from "../ui/States";
import { adviceStatus, transactionStatus } from "../ui/status";
import { StatusBadge } from "../ui/StatusBadge";
import { Amount, Gap, Unknown, UtcTime } from "../ui/Values";
import { NotFound } from "./NotFound";
import { Screen } from "./Screen";

const READ_AGAIN_MS = 5_000;

export function TransactionDetail() {
  const { id = "" } = useParams();
  // At most 11 digits, as the API takes it (design 46): a card number has more.
  if (!/^[0-9]{1,11}$/.test(id)) {
    return <NotFound />;
  }
  return <Transaction id={Number(id)} />;
}

/** Whether the switch may still change it by itself. */
function isOpen(state: Schemas["TransactionState"]): boolean {
  return state === "FORWARDED" || state === "TIMED_OUT" || state === "REVERSING";
}

function Transaction({ id }: { id: number }) {
  const location = useLocation();
  const { data, error, dataUpdatedAt, refetch } = useQuery({
    queryKey: ["transaction", id],
    queryFn: ({ signal }) => unwrap(createApi().GET("/api/transactions/{id}", { params: { path: { id } }, signal })),
    // Not while the tab is hidden: TanStack Query stops the interval by itself.
    refetchInterval: (query) => {
      const state = query.state.data?.transaction.state;
      return state !== undefined && isOpen(state) ? READ_AGAIN_MS : false;
    },
  });

  return (
    <Screen title={`Transaction ${id}`}>
      <p>
        <Link to={searchFrom(location.state)}>‹ Transactions</Link>
      </p>
      {error !== null && <ErrorState error={error} onRetry={() => void refetch()} />}
      {data === undefined && error === null && <Loading what="the transaction" />}
      {data !== undefined && (
        <>
          {error !== null && <p>Shown as it was read at {formatClock(new Date(dataUpdatedAt))} UTC.</p>}
          <Facts detail={data} />
          {data.advice !== null && <Advice advice={data.advice} />}
          <Trail detail={data} />
        </>
      )}
    </Screen>
  );
}

// The state of a history entry can hold anything: only the address of a search is followed.
function searchFrom(state: unknown): string {
  const from = typeof state === "object" && state !== null && "from" in state ? state.from : undefined;
  return typeof from === "string" && from.startsWith("/transactions") ? from : "/transactions";
}

function Facts({ detail }: { detail: Schemas["TransactionDetail"] }) {
  const { transaction, fields } = detail;
  return (
    <dl className={styles.facts}>
      <Fact name="State">
        <StatusBadge status={transactionStatus(transaction.state)} />
      </Fact>
      <Fact name="Response code">{transaction.responseCode ?? <Unknown />}</Fact>
      <Fact name="Amount">
        <Amount minorUnits={transaction.amountMinor} currency={transaction.currency} />
      </Fact>
      <Fact name="Card">{transaction.panMasked}</Fact>
      <Fact name="Issuer">{transaction.issuerId ?? <Unknown />}</Fact>
      <Fact name="Received">
        <UtcTime time={transaction.receivedAt} />
      </Fact>
      <Fact name="Id">
        {transaction.id}
        <CopyButton text={String(transaction.id)} what="the id" />
      </Fact>
      <Fact name="RRN">
        {fields.rrn}
        <CopyButton text={fields.rrn} what="the RRN" />
      </Fact>
      <Fact name="STAN">{fields.stan}</Fact>
      <Fact name="Transmitted">
        <UtcTime time={fields.transmittedAt} />
      </Fact>
      <Fact name="Acquirer">{fields.acquirerId}</Fact>
      <Fact name="Terminal">{fields.terminalId}</Fact>
      <Fact name="Merchant">{fields.merchantId}</Fact>
      <Fact name="Processing code">{fields.processingCode}</Fact>
      <Fact name="Terminal’s date and time, as sent">
        {fields.localDate} {fields.localTime}
      </Fact>
      <Fact name="Authorization code">{fields.authCode ?? <Unknown />}</Fact>
      <Fact name="STAN to the issuer">{fields.issuerStan ?? <Unknown />}</Fact>
      <Fact name="Time to the issuer">
        <UtcTime time={fields.issuerTransmittedAt} />
      </Fact>
      <Fact name="Updated">
        <UtcTime time={fields.updatedAt} />
      </Fact>
    </dl>
  );
}

function Fact({ name, children }: { name: string; children: ReactNode }) {
  return (
    <div>
      <dt>{name}</dt>
      <dd>{children}</dd>
    </div>
  );
}

function Advice({ advice }: { advice: Schemas["Advice"] }) {
  return (
    <section aria-labelledby="advice">
      <h2 id="advice">Reversal advice</h2>
      <dl className={styles.facts}>
        <Fact name="Advice">
          <StatusBadge status={adviceStatus(advice.state)} />
        </Fact>
        <Fact name="Why">{advice.reason}</Fact>
        <Fact name="Attempts">{advice.attempts}</Fact>
        <Fact name="Refusals">{advice.refusals}</Fact>
        <Fact name="Next message">{advice.nextMti ?? <Unknown />}</Fact>
        <Fact name="Next attempt">
          <UtcTime time={advice.nextAttemptAt} />
        </Fact>
        <Fact name="Issuer’s code">{advice.responseCode ?? <Unknown />}</Fact>
      </dl>
    </section>
  );
}

function Trail({ detail }: { detail: Schemas["TransactionDetail"] }) {
  return (
    <section aria-labelledby="trail">
      <h2 id="trail">Trail</h2>
      <ol className={styles.trail} aria-labelledby="trail">
        {trailSteps(detail).map((step) => (
          <li key={step.key}>
            <UtcTime time={step.at} />
            <span>{step.previousAt !== null && <Gap from={step.previousAt} to={step.at} />}</span>
            <span>{step.text}</span>
          </li>
        ))}
      </ol>
      {detail.trailCut && <p>The trail is cut here: only its first {detail.trail.length} events are shown.</p>}
    </section>
  );
}
