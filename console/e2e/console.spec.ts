import AxeBuilder from "@axe-core/playwright";
import { expect, test, type Locator, type Page } from "@playwright/test";
import { authorize, bringUp, typeOutage } from "./stack";

// The console against the running system: nothing is faked. The BINs are those of the two issuers in demo/routes.sql.
const BIN_A = "99000101";
const BIN_B = "99000201";

/** What the browser complains of: a script that fails, or something that the Content-Security-Policy refuses. */
let complaints: string[] = [];

test.beforeEach(async ({ page }) => {
  complaints = [];
  page.on("console", (message) => {
    if (message.type() === "error") {
      complaints.push(message.text());
    }
  });
  page.on("pageerror", (error) => complaints.push(error.message));
  await bringUp("issuer-b");
});

// Also after a failure, so that the stack is left as it was found.
test.afterEach(async () => {
  await bringUp("issuer-b");
});

test("a purchase is found and its trail is read", async ({ page }) => {
  await page.goto("/");
  await issuersAreUp(page);
  await noSeriousFinding(page);

  const purchase = await authorize(BIN_A);
  expect(purchase.code).toBe("00");

  await openByStan(page, purchase.stan);
  await expect(page.getByText(/^990001\*{6}[0-9]{4}$/)).toBeVisible();
  const trail = page.getByRole("list", { name: "Trail" });
  await expect(trail).toContainText("0100 received, forwarded to ISSUER_A");
  await expect(trail).toContainText("The issuer approved: decided 00");
  // No screen gets a card number: 16 digits that start as the test cards do.
  // Asked as yes or no, so that a failure does not print the page into the log of CI.
  expect(/99[0-9]{14}/.test(await page.content()), "a full card number on the page").toBe(false);
  await noSeriousFinding(page);

  expect(complaints).toEqual([]);
});

test("an outage of an issuer shows, and the reversal ends it", async ({ page }) => {
  await page.goto("/");
  await issuersAreUp(page);

  // The issuer now reads and decides every purchase, and answers nothing. It is down 15 to 25 s later, so the
  // purchase goes first: after that it would get 91 and there would be nothing to reverse.
  await typeOutage("issuer-b", "silent");
  const purchase = await authorize(BIN_B);
  expect(purchase.code).toBe("68");

  await expect(issuer(page, "ISSUER_B")).toContainText("▲ down since", { timeout: 60_000 });
  await expect(issuer(page, "ISSUER_B")).toContainText(/advices waiting [1-9]/);
  // Only that one.
  await expect(issuer(page, "ISSUER_A")).toContainText("● up");
  await noSeriousFinding(page);

  await openByStan(page, purchase.stan);
  const trail = page.getByRole("list", { name: "Trail" });
  await expect(trail).toContainText("No answer from the issuer in time (timeout): decided 68, reversal advice queued");
  const detail = new URL(page.url()).pathname;
  const id = detail.slice(detail.lastIndexOf("/") + 1);
  await noSeriousFinding(page);

  await open(page, "Store-and-forward");
  const advice = page.getByRole("link", { name: `#${id}`, exact: true });
  await expect(advice).toBeVisible();
  await noSeriousFinding(page);

  await open(page, "Issuers");
  const card = page.getByRole("article", { name: "ISSUER_B" });
  await expect(card).toContainText("▲ down");
  // The list comes from samples 15 s apart, and is read every 15 s at most.
  await expect(card).toContainText("→ now", { timeout: 60_000 });
  await noSeriousFinding(page);

  await typeOutage("issuer-b", "up");
  await page.goto(detail);
  // The page reads an open transaction again by itself. The pause between attempts of an advice has grown by now.
  await expect(trail).toContainText(": REVERSED", { timeout: 4 * 60_000 });
  await noSeriousFinding(page);

  await open(page, "Overview");
  await issuersAreUp(page);
  await open(page, "Store-and-forward");
  // The list was read: without that, a screen that failed would have no such link either.
  const list = page.getByRole("table", { name: "Pending advices, oldest first" });
  await expect(list.or(page.getByText("No advice is waiting"))).toBeVisible();
  await expect(advice).toHaveCount(0);

  expect(complaints).toEqual([]);
});

function issuer(page: Page, id: string): Locator {
  return page.getByRole("listitem").filter({ has: page.getByRole("heading", { name: id, exact: true }) });
}

/** On the Overview, with live figures: both issuers are up. */
async function issuersAreUp(page: Page) {
  await expect(page.getByRole("status", { name: "Live figures" })).toContainText("live");
  await expect(issuer(page, "ISSUER_A")).toContainText("● up", { timeout: 60_000 });
  await expect(issuer(page, "ISSUER_B")).toContainText("● up", { timeout: 60_000 });
}

async function open(page: Page, screen: string) {
  await page.getByRole("navigation", { name: "Screens" }).getByRole("link", { name: screen }).click();
}

/** Searches for the STAN and opens the one row that fits. */
async function openByStan(page: Page, stan: string) {
  await open(page, "Transactions");
  await page.getByLabel("STAN").fill(stan);
  await page.getByRole("button", { name: "Search" }).click();
  // The header and the one row.
  const rows = page.getByRole("table").getByRole("row");
  await expect(page).toHaveURL(/stan=/);
  await expect(rows).toHaveCount(2);
  await noSeriousFinding(page);
  await rows.nth(1).getByRole("link").click();
  await expect(page.getByRole("heading", { level: 1, name: /^Transaction [0-9]+$/ })).toBeVisible();
}

/** No serious or critical finding of axe, in the light and in the dark colours. */
async function noSeriousFinding(page: Page) {
  for (const colorScheme of ["light", "dark"] as const) {
    await page.emulateMedia({ colorScheme });
    const { violations } = await new AxeBuilder({ page }).analyze();
    const serious = violations
      .filter((violation) => violation.impact === "serious" || violation.impact === "critical")
      .map((violation) => ({ rule: violation.id, on: violation.nodes.map((node) => node.target) }));
    expect(serious, `${new URL(page.url()).pathname}, ${colorScheme}`).toEqual([]);
  }
}
