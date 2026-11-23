/**
 * Generic spec-path caller for verb actions — substitutes {ctx}/{kind}/{ns}/
 * {name} template vars and issues a same-origin JSON request. Used where the
 * registry holds paths at runtime (openapi-fetch needs literal types).
 */

export interface RawTarget {
  kind: string;
  namespace?: string;
  name: string;
}

export function expandPath(
  template: string,
  context: string,
  target: Partial<RawTarget>,
): string {
  return template
    .replaceAll("{ctx}", encodeURIComponent(context))
    .replaceAll("{context}", encodeURIComponent(context))
    .replaceAll("{kind}", encodeURIComponent(target.kind ?? ""))
    .replaceAll("{ns}", encodeURIComponent(target.namespace ?? "_all"))
    .replaceAll("{namespace}", encodeURIComponent(target.namespace ?? "_all"))
    .replaceAll("{name}", encodeURIComponent(target.name ?? ""));
}

export async function apiRequest(
  method: string,
  template: string,
  context: string,
  target: Partial<RawTarget> = {},
  body?: unknown,
): Promise<{ ok: boolean; status: number; data?: unknown; error?: string }> {
  const url = expandPath(template, context, target);
  const res = await fetch(`${globalThis.location?.origin ?? ""}${url}`, {
    method,
    credentials: "same-origin",
    headers: body !== undefined ? { "Content-Type": "application/json" } : {},
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  let data: unknown;
  try {
    data = text ? JSON.parse(text) : undefined;
  } catch {
    data = text;
  }
  if (res.ok) return { ok: true, status: res.status, data };
  const err =
    typeof data === "object" && data && "error" in data
      ? String((data as { error: unknown }).error)
      : text || `${res.status}`;
  return { ok: false, status: res.status, data, error: err };
}
