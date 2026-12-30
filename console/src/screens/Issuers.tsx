import { useIssuers } from "../api/useIssuers";
import { IssuerCard } from "../issuers/IssuerCard";
import styles from "../issuers/Issuers.module.css";
import { ReadError, useLastError } from "../ui/ReadError";
import { Empty, Loading } from "../ui/States";
import { Screen } from "./Screen";

export function Issuers() {
  const { data, error, dataUpdatedAt, refetch } = useIssuers();
  const failed = useLastError(error, data);
  return (
    <Screen title="Issuers">
      <p>Outage times come from samples 15 s apart: a start or an end can be shown up to half a minute late.</p>
      <ReadError error={failed} readAt={data === undefined ? 0 : dataUpdatedAt} onRetry={() => void refetch()} />
      {data === undefined && failed === null && <Loading what="the issuers" />}
      {data !== undefined &&
        (data.items.length === 0 ? (
          <Empty title="No issuers">
            <p>The database names none.</p>
          </Empty>
        ) : (
          <div className={styles.cards}>
            {data.items.map((issuer) => (
              <IssuerCard key={issuer.id} issuer={issuer} at={data.at} />
            ))}
          </div>
        ))}
    </Screen>
  );
}
