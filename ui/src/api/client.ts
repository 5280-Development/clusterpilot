import createClient from "openapi-fetch";
import type { paths } from "./schema";

export function createApi(fetchImpl?: typeof fetch) {
  return createClient<paths>({
    baseUrl: globalThis.location?.origin ?? "",
    credentials: "same-origin",
    fetch:
      fetchImpl ??
      (async (input: RequestInfo | URL, init?: RequestInit) => {
        const res = await globalThis.fetch(input, init);
        // Hosted mode: a 401 on any API call means the session is gone —
        // AuthGate listens for this event and redirects to SSO.
        if (res.status === 401)
          globalThis.dispatchEvent?.(new Event("clusterpilot:unauthorized"));
        return res;
      }),
  });
}

export const api = createApi();
