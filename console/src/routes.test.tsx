import { act, render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import axe from "axe-core";
import { createMemoryRouter } from "react-router";
import { RouterProvider } from "react-router/dom";
import { describe, expect, it, vi } from "vitest";
import { routes } from "./routes";
import { RouteError } from "./screens/RouteError";

function open(path: string) {
  document.documentElement.lang = "en";
  return render(<RouterProvider router={createMemoryRouter(routes, { initialEntries: [path] })} />);
}

const SCREENS = [
  ["/", "Overview", "No live figures"],
  ["/transactions", "Transactions", "No transactions listed"],
  ["/transactions/7", "Transaction 7", "No trail shown"],
  ["/saf", "Store-and-forward", "No advices listed"],
  ["/issuers", "Issuers", "No issuers listed"],
  ["/nowhere", "Page not found", "No screen has this address"],
] as const;

describe("the screens", () => {
  it.each(SCREENS)("%s shows its title and empty state", async (path, title, empty) => {
    open(path);
    await screen.findByRole("heading", { level: 1, name: title });
    expect(document.title).toBe(`${title} – Card switch`);
    screen.getByText(empty);
  });

  // jsdom does not lay out, so it cannot judge colours: tokens.test.ts and the real browser do.
  it.each(SCREENS)("%s passes axe", async (path, title) => {
    open(path);
    await screen.findByRole("heading", { level: 1, name: title });
    const { violations } = await axe.run(document, { rules: { "color-contrast": { enabled: false } } });
    expect(violations).toEqual([]);
  });

  // Twelve digits or more could be a card number, which must not end up in the heading or the tab's title.
  it.each(["abc", "1".repeat(12), "7x"])("shows no transaction for the id %s", async (id) => {
    open(`/transactions/${id}`);
    await screen.findByRole("heading", { level: 1, name: "Page not found" });
    expect(document.title).not.toContain(id);
  });

  it("shows an error with a way to try again when a screen fails to render", async () => {
    // React and the router both report the error; here it is the point of the test.
    vi.spyOn(console, "error").mockImplementation(() => undefined);
    vi.spyOn(console, "warn").mockImplementation(() => undefined);
    function Broken(): never {
      throw new Error("a bug");
    }
    const router = createMemoryRouter([{ path: "/", element: <Broken />, errorElement: <RouteError /> }]);

    render(<RouterProvider router={router} />);

    expect((await screen.findByRole("alert")).textContent).toContain("Something went wrong.");
    screen.getByRole("button", { name: "Try again" });
    vi.mocked(console.error).mockClear();
  });

  it("can be reached one from another, and the current one is marked", async () => {
    open("/");
    const navigation = screen.getByRole("navigation", { name: "Screens" });

    await userEvent.click(within(navigation).getByRole("link", { name: "Issuers" }));

    await screen.findByRole("heading", { level: 1, name: "Issuers" });
    expect(within(navigation).getByRole("link", { name: "Issuers" }).getAttribute("aria-current")).toBe("page");
    expect(within(navigation).getByRole("link", { name: "Overview" }).getAttribute("aria-current")).toBeNull();
  });
});

describe("the layout", () => {
  it("lets the keyboard skip past the navigation to the content", async () => {
    const user = userEvent.setup();
    open("/");

    await user.tab();
    expect(document.activeElement).toBe(screen.getByRole("link", { name: "Skip to content" }));
    await user.keyboard("{Enter}");

    expect(document.activeElement).toBe(screen.getByRole("main"));
  });

  it("shows the UTC time and moves it on", () => {
    vi.useFakeTimers({ now: new Date("2026-12-30T23:59:59Z") });
    open("/");
    screen.getByText("23:59:59");

    act(() => {
      vi.advanceTimersByTime(1000);
    });

    screen.getByText("00:00:00");
  });
});
