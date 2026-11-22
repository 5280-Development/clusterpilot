import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ActionDialog } from "./ActionDialog";
import { KvEditor } from "./KvEditor";

function qc() {
  return new QueryClient({ defaultOptions: { queries: { retry: false } } });
}

function capture() {
  const calls: { url: string; method: string; body: string }[] = [];
  vi.stubGlobal(
    "fetch",
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const req = input instanceof Request ? input : new Request(input, init);
      calls.push({
        url: req.url,
        method: req.method,
        body: await req.clone().text().catch(() => ""),
      });
      return new Response("{}", { status: 200 });
    }),
  );
  return calls;
}

describe("ActionDialog", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("submits the scale endpoint with a validated numeric body", async () => {
    const calls = capture();
    render(
      <QueryClientProvider client={qc()}>
        <ActionDialog
          context="minikube"
          target={{ kind: "deployments", namespace: "default", name: "web" }}
          verb={{
            id: "scale",
            label: "Scale",
            method: "POST",
            path: "/api/clusters/{ctx}/kinds/{kind}/{ns}/{name}/scale",
            fields: [
              { key: "replicas", label: "Replicas", type: "number", required: true },
            ],
          }}
        />
      </QueryClientProvider>,
    );

    // invalid (empty) submit is blocked
    await userEvent.click(screen.getByRole("button", { name: /apply/i }));
    expect(calls).toHaveLength(0);

    await userEvent.type(
      screen.getByRole("spinbutton", { name: /replicas/i }),
      "3",
    );
    await userEvent.click(screen.getByRole("button", { name: /apply/i }));

    await waitFor(() => expect(calls).toHaveLength(1));
    expect(calls[0]?.url).toContain(
      "/api/clusters/minikube/kinds/deployments/default/web/scale",
    );
    expect(calls[0]?.method).toBe("POST");
    expect(calls[0]?.body).toContain('"replicas":3');
  });

  it("drain dialog emits documented options", async () => {
    const calls = capture();
    render(
      <QueryClientProvider client={qc()}>
        <ActionDialog
          context="minikube"
          target={{ kind: "nodes", name: "node-1" }}
          verb={{
            id: "drain",
            label: "Drain",
            danger: true,
            method: "POST",
            path: "/api/clusters/{ctx}/nodes/{name}/drain",
            fields: [
              { key: "gracePeriodSeconds", label: "Grace period (s)", type: "number" },
              { key: "ignoreDaemonSets", label: "Ignore DaemonSets", type: "checkbox" },
              { key: "force", label: "Force", type: "checkbox" },
            ],
          }}
        />
      </QueryClientProvider>,
    );

    await userEvent.click(
      screen.getByRole("checkbox", { name: /ignore daemonsets/i }),
    );
    await userEvent.click(screen.getByRole("button", { name: /apply/i }));

    await waitFor(() => expect(calls).toHaveLength(1));
    expect(calls[0]?.url).toContain("/api/clusters/minikube/nodes/node-1/drain");
    const body = JSON.parse(calls[0]?.body ?? "{}") as Record<string, unknown>;
    expect(body.ignoreDaemonSets).toBe(true);
  });
});

describe("KvEditor", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("labels patch includes null for removed keys", async () => {
    const calls = capture();
    render(
      <QueryClientProvider client={qc()}>
        <KvEditor
          context="minikube"
          target={{ kind: "pods", namespace: "default", name: "web-1" }}
          field="labels"
          initial={{ app: "web", stale: "gone" }}
        />
      </QueryClientProvider>,
    );

    // remove the "stale" row
    await userEvent.click(
      screen.getByRole("button", { name: /remove row 1/i }),
    );
    await userEvent.click(screen.getByRole("button", { name: /apply/i }));

    await waitFor(() => expect(calls).toHaveLength(1));
    expect(calls[0]?.url).toContain("/labels");
    const body = JSON.parse(calls[0]?.body ?? "{}") as {
      labels: Record<string, unknown>;
    };
    expect(body.labels.app).toBe("web");
    expect(body.labels.stale).toBeNull();
  });
});
