import { delay, http, HttpResponse } from "msw";
import { describe, expect, it, vi } from "vitest";
import { detail, transactions } from "../test/fixtures";
import { server } from "../test/server";
import { ApiError, createApi, NoAnswerError, unwrap } from "./client";
import { createQueryClient, shouldRetry } from "./queryClient";

const api = createApi();

function problem(status: number, title: string, extra: { detail?: string } = {}) {
  return HttpResponse.json(
    { type: "about:blank", title, status, ...extra },
    { status, headers: { "Content-Type": "application/problem+json" } },
  );
}

const list = () => unwrap(api.GET("/api/transactions"));
const one = () => unwrap(api.GET("/api/transactions/{id}", { params: { path: { id: 7 } } }));

/** A query as a screen makes it, with no wait between the tries. */
function query(queryFn: () => Promise<unknown>) {
  return createQueryClient(0).query({ queryKey: ["test"], queryFn });
}

describe("the API client", () => {
  it("gives the data of an answer", async () => {
    await expect(one()).resolves.toEqual(detail);
    await expect(list()).resolves.toEqual({ items: Object.values(transactions), next: null });
  });

  it("gives a 400 as its Problem, and does not ask again", async () => {
    const asked = vi.fn();
    server.use(
      http.get("*/api/transactions", () => {
        asked();
        return problem(400, "Bad Request", { detail: "The parameter stan is not valid." });
      }),
    );

    const error = await query(list).catch((thrown: unknown) => thrown);

    expect(error).toBeInstanceOf(ApiError);
    expect((error as ApiError).problem).toMatchObject({ status: 400, detail: "The parameter stan is not valid." });
    expect(asked).toHaveBeenCalledTimes(1);
  });

  it("asks again after a 503 and gives the answer", async () => {
    const asked = vi.fn();
    server.use(
      http.get("*/api/transactions/:id", () => {
        asked();
        return asked.mock.calls.length === 1 ? problem(503, "Service Unavailable") : HttpResponse.json(detail);
      }),
    );

    await expect(query(one)).resolves.toEqual(detail);
    expect(asked).toHaveBeenCalledTimes(2);
  });

  it("gives up after two more tries", async () => {
    const asked = vi.fn();
    server.use(
      http.get("*/api/transactions", () => {
        asked();
        return problem(503, "Service Unavailable");
      }),
    );

    await expect(query(list)).rejects.toBeInstanceOf(ApiError);
    expect(asked).toHaveBeenCalledTimes(3);
  });

  it("says that there was no answer, and asks again", async () => {
    const asked = vi.fn();
    server.use(
      http.get("*/api/transactions", () => {
        asked();
        return HttpResponse.error();
      }),
    );

    await expect(query(list)).rejects.toBeInstanceOf(NoAnswerError);
    expect(asked).toHaveBeenCalledTimes(3);
  });

  it("stops waiting after its time limit", async () => {
    server.use(
      http.get("*/api/transactions", async () => {
        await delay("infinite");
        return HttpResponse.json({});
      }),
    );
    const impatient = createApi(window.location.origin, 20);

    await expect(unwrap(impatient.GET("/api/transactions"))).rejects.toBeInstanceOf(NoAnswerError);
  });

  it("leaves the caller's own abort as it is", async () => {
    const controller = new AbortController();
    controller.abort();

    const error = await unwrap(api.GET("/api/transactions", { signal: controller.signal })).catch(
      (thrown: unknown) => thrown,
    );

    expect(error).not.toBeInstanceOf(NoAnswerError);
    expect((error as Error).name).toBe("AbortError");
  });

  it("makes a Problem of an answer that is none", async () => {
    server.use(http.get("*/api/transactions", () => new HttpResponse("<html>", { status: 502 })));

    const error = await list().catch((thrown: unknown) => thrown);

    expect((error as ApiError).problem).toMatchObject({ type: "about:blank", status: 502 });
  });

  it("never tries a 404 again", () => {
    expect(shouldRetry(0, new ApiError({ type: "about:blank", title: "Not Found", status: 404 }))).toBe(false);
    expect(shouldRetry(0, new Error("a bug"))).toBe(false);
  });
});
