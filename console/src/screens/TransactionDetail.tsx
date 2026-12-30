import { useParams } from "react-router";
import { Empty } from "../ui/States";
import { NotFound } from "./NotFound";
import { Screen } from "./Screen";

export function TransactionDetail() {
  const { id = "" } = useParams();
  // At most 11 digits, as the API takes it (design 46): a card number has more.
  if (!/^[0-9]{1,11}$/.test(id)) {
    return <NotFound />;
  }
  return (
    <Screen title={`Transaction ${id}`}>
      <Empty title="No trail shown">
        <p>This screen is not built yet.</p>
      </Empty>
    </Screen>
  );
}
