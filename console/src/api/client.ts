import createClient from "openapi-fetch";
import type { components, paths } from "./schema";

export type { paths };

export type Schemas = components["schemas"];
export type Problem = Schemas["Problem"];

// The admin gives a statement 5 s (docs/design.md section 46). Past this, nobody is going to answer.
const TIMEOUT_MS = 10_000;

/** The server answered and said no. */
export class ApiError extends Error {
  override readonly name = "ApiError";

  constructor(readonly problem: Problem) {
    super(problem.title);
  }
}

/** No answer at all: nothing listens, the network failed or it took too long. */
export class NoAnswerError extends Error {
  override readonly name = "NoAnswerError";

  constructor(cause: unknown) {
    super("No answer from the console's server.", { cause });
  }
}

export function createApi(baseUrl: string = window.location.origin, timeoutMs: number = TIMEOUT_MS) {
  return createClient<paths>({
    baseUrl,
    fetch: (request) => fetch(request, { signal: AbortSignal.any([request.signal, AbortSignal.timeout(timeoutMs)]) }),
  });
}

/** The data of a call of the client, or an `ApiError` or `NoAnswerError`. */
export async function unwrap<T>(call: Promise<{ data?: T; error?: unknown; response: Response }>): Promise<T> {
  let result;
  try {
    result = await call;
  } catch (error) {
    // `fetch` fails with a TypeError; our time limit with a TimeoutError. A caller's own abort stays what it is. The
    // name and not the class: a DOMException may come from another realm, where `instanceof` says no.
    if (error instanceof TypeError || (error as { name?: unknown } | null)?.name === "TimeoutError") {
      throw new NoAnswerError(error);
    }
    throw error;
  }
  const { data, error, response } = result;
  if (!response.ok || data === undefined) {
    throw new ApiError(isProblem(error) ? error : unnamedProblem(response));
  }
  return data;
}

function isProblem(body: unknown): body is Problem {
  return (
    typeof body === "object" &&
    body !== null &&
    "type" in body &&
    typeof body.type === "string" &&
    "title" in body &&
    typeof body.title === "string" &&
    "status" in body &&
    typeof body.status === "number" &&
    (!("detail" in body) || typeof body.detail === "string")
  );
}

// An answer that is not a Problem, such as one from a proxy on the way.
function unnamedProblem(response: Response): Problem {
  return { type: "about:blank", title: response.statusText || "Unexpected answer", status: response.status };
}
