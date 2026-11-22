import createClient from "openapi-fetch";
import type { paths } from "./schema";

export function createApi(fetchImpl?: typeof fetch) {
  return createClient<paths>({
    baseUrl: globalThis.location?.origin ?? "",
    credentials: "same-origin",
    fetch: fetchImpl,
  });
}

export const api = createApi();
