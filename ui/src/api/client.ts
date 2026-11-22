import createClient from "openapi-fetch";
import type { paths } from "./schema";

export function createApi(fetchImpl?: typeof fetch) {
  return createClient<paths>({
    baseUrl: globalThis.location?.origin ?? "",
    credentials: "same-origin",
    fetch:
      fetchImpl ??
      ((input: RequestInfo | URL, init?: RequestInit) =>
        globalThis.fetch(input, init)),
  });
}

export const api = createApi();
