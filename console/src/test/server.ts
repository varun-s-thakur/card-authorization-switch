import { http, HttpResponse } from "msw";
import { setupServer } from "msw/node";
import { advices, detail, issuers, transactions } from "./fixtures";

export const server = setupServer(
  http.get("*/api/transactions", () => HttpResponse.json({ items: Object.values(transactions), next: null })),
  http.get("*/api/transactions/:id", () => HttpResponse.json(detail)),
  http.get("*/api/saf", () => HttpResponse.json({ items: advices, next: null })),
  http.get("*/api/issuers", () => HttpResponse.json(issuers)),
);
