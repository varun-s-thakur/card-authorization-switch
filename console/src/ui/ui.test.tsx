import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";
import { ApiError, NoAnswerError } from "../api/client";
import { transactions } from "../test/fixtures";
import { CopyButton } from "./CopyButton";
import { DataTable } from "./DataTable";
import { Empty, ErrorState, Loading } from "./States";
import { adviceStatus, issuerStatus, transactionStatus } from "./status";
import { StatusBadge } from "./StatusBadge";
import { Age, Amount, Gap, UtcTime } from "./Values";

describe("the states of a screen", () => {
  it("loading says what is loading", () => {
    render(<Loading what="transactions" />);
    expect(screen.getByRole("status").textContent).toBe("Loading transactions…");
  });

  it("empty says what is missing", () => {
    render(<Empty title="No transactions match" />);
    screen.getByText("No transactions match");
  });

  it("error shows the Problem and tries again", async () => {
    const retry = vi.fn();
    const error = new ApiError({
      type: "about:blank",
      title: "Service Unavailable",
      status: 503,
      detail: "Try again later.",
    });
    render(<ErrorState error={error} onRetry={retry} />);

    expect(screen.getByRole("alert").textContent).toContain("Service Unavailable (503)");
    screen.getByText("Try again later.");
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));
    expect(retry).toHaveBeenCalledTimes(1);
  });

  it.each([
    [new NoAnswerError(new TypeError()), "No answer from the console's server."],
    [new Error("SELECT secret"), "Something went wrong."],
  ])("error of %s shows no more than it should", (error, shown) => {
    render(<ErrorState error={error} onRetry={vi.fn()} />);
    expect(screen.getByRole("alert").textContent).toContain(shown);
    expect(screen.queryByText(/SELECT/)).toBeNull();
  });
});

describe("a status", () => {
  it.each([
    [issuerStatus("UP"), "● up"],
    [issuerStatus("DOWN"), "▲ down"],
    [issuerStatus("UNKNOWN"), "◆ unknown"],
    [adviceStatus("PENDING"), "◆ pending"],
    [adviceStatus("DONE"), "● done"],
    [adviceStatus("DEAD_LETTER"), "▲ dead letter"],
  ])("has an icon and a word: %o", (status, shown) => {
    const { container } = render(<StatusBadge status={status} />);
    expect(container.textContent).toBe(shown);
  });

  it("shows every state of a transaction by its name", () => {
    for (const { state } of Object.values(transactions)) {
      expect(transactionStatus(state).word).toBe(state);
    }
  });
});

describe("the copy button", () => {
  it("copies the text and says so", async () => {
    const user = userEvent.setup();
    render(<CopyButton text="switch requeue 5" what="the requeue command" />);

    await user.click(screen.getByRole("button", { name: "Copy the requeue command" }));

    await expect(navigator.clipboard.readText()).resolves.toBe("switch requeue 5");
    expect(screen.getByRole("status").textContent).toBe(" Copied");
  });

  it("says when it could not, and forgets it for another text", async () => {
    const user = userEvent.setup();
    vi.spyOn(navigator.clipboard, "writeText").mockRejectedValue(new Error("denied"));
    const { rerender } = render(<CopyButton text="one" what="it" />);

    await user.click(screen.getByRole("button", { name: "Copy it" }));
    expect(screen.getByRole("status").textContent).toBe(" Could not copy");

    rerender(<CopyButton text="two" what="it" />);
    expect(screen.getByRole("status").textContent).toBe("");
  });
});

describe("the table", () => {
  it("has a name, column headers and a row for each item", () => {
    render(
      <DataTable
        caption="Transactions"
        columns={[
          { header: "State", cell: (row) => row.state },
          { header: "Amount", cell: (row) => <Amount minorUnits={row.amountMinor} currency={row.currency} /> },
        ]}
        rows={Object.values(transactions)}
        rowKey={(row) => row.id}
      />,
    );

    screen.getByRole("table", { name: "Transactions" });
    expect(screen.getAllByRole("columnheader").map((header) => header.textContent)).toEqual(["State", "Amount"]);
    expect(screen.getAllByRole("row")).toHaveLength(1 + 7);
    expect(screen.getAllByRole("cell", { name: "25.00 EUR" })).toHaveLength(7);
  });
});

describe("a value", () => {
  it("is shown when it is known", () => {
    const { container } = render(
      <>
        <UtcTime time="2026-12-30T14:02:31Z" />|
        <Gap from="2026-12-30T14:01:07Z" to="2026-12-30T14:01:17Z" />|
        <Age since="2026-12-28T10:00:00Z" at="2026-12-30T14:00:00Z" />
      </>,
    );
    expect(container.textContent).toBe("2026-12-30 14:02:31.000 UTC|+10.0 s|2d 4h");
  });

  it("is a dash when it is not known, and never a 0", () => {
    render(
      <>
        <Amount minorUnits={null} currency="978" />
        <UtcTime time={null} />
        <UtcTime time="no time" />
        <Gap from={null} to="2026-12-30T14:00:00Z" />
        <Age since={null} at="2026-12-30T14:00:00Z" />
      </>,
    );
    expect(screen.getAllByText("not known")).toHaveLength(5);
    expect(screen.getAllByText("–")).toHaveLength(5);
  });
});
