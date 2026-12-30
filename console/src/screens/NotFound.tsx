import { Link } from "react-router";
import { Empty } from "../ui/States";
import { Screen } from "./Screen";

export function NotFound() {
  return (
    <Screen title="Page not found">
      <Empty title="No screen has this address">
        <p>
          <Link to="/">Go to the overview</Link>
        </p>
      </Empty>
    </Screen>
  );
}
