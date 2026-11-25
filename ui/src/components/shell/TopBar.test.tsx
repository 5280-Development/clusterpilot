import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter } from "react-router";
import { TopBar } from "./TopBar";
import { useShell } from "@/stores/shell";

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve(new Response(JSON.stringify(body), { status }));
}

function renderTopBar() {
  const qc = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter>
        <TopBar />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

const CLUSTERS = [
  { id: "1", context: "minikube", status: "CONNECTED", protection: "OPEN" },
  { id: "2", context: "prod", status: "DISCONNECTED", protection: "READ_ONLY" },
];

const CONTEXTS = [
  { name: "minikube", clusterServer: "https://127.0.0.1:6443", currentContext: true },
  { name: "prod", clusterServer: "https://prod:6443", currentContext: false },
];

const NS_TABLE = {
  rows: [{ name: "default" }, { name: "kube-system" }],
};

describe("TopBar", () => {
  beforeEach(() => {
    useShell.setState({ context: null, namespace: null, globalFilter: "" });
    vi.stubGlobal(
      "fetch",
      vi.fn((input: RequestInfo | URL) => {
        const url = input instanceof Request ? input.url : String(input);
        if (url.includes("/api/clusters/minikube/connect"))
          return jsonResponse({ ok: true });
        if (url.includes("/kinds/namespaces/table"))
          return jsonResponse(NS_TABLE);
        if (url.includes("/health"))
          return jsonResponse({
            context: "minikube",
            sections: [
              {
                category: "failing-pods",
                items: [
                  { kind: "pods", name: "web-1", severity: "critical" },
                  { kind: "pods", name: "web-2", severity: "warning" },
                ],
              },
            ],
          });
        if (url.endsWith("/api/contexts")) return jsonResponse(CONTEXTS);
        if (url.endsWith("/api/clusters")) return jsonResponse(CLUSTERS);
        return jsonResponse({}, 404);
      }),
    );
  });

  afterEach(() => vi.unstubAllGlobals());

  it("lists contexts and activates one on select", async () => {
    const fetchMock = vi.mocked(fetch);
    renderTopBar();

    await userEvent.click(
      await screen.findByRole("button", { name: /context/i }),
    );
    await userEvent.click(await screen.findByText("minikube"));

    await waitFor(() =>
      expect(
        fetchMock.mock.calls.some(([u]) =>
          (u instanceof Request ? u.url : String(u)).includes(
            "/api/clusters/minikube/connect",
          ),
        ),
      ).toBe(true),
    );
    expect(useShell.getState().context).toBe("minikube");
  });

  it("scopes list calls to the selected namespace", async () => {
    useShell.setState({ context: "minikube" });
    renderTopBar();

    await userEvent.click(
      await screen.findByRole("button", { name: /all namespaces/i }),
    );
    await userEvent.click(await screen.findByText("kube-system"));

    expect(useShell.getState().namespace).toBe("kube-system");

    await userEvent.click(
      screen.getByRole("button", { name: /kube-system/i }),
    );
    await userEvent.click(await screen.findByText("All namespaces"));
    expect(useShell.getState().namespace).toBeNull();
  });

  it("submits the global filter to the search route", async () => {
    renderTopBar();
    const input = await screen.findByPlaceholderText(/search/i);
    await userEvent.type(input, "deploy{Enter}");

    expect(useShell.getState().globalFilter).toBe("deploy");
  });

  it("shows a health badge with the finding count", async () => {
    useShell.setState({ context: "minikube" });
    renderTopBar();

    const btn = await screen.findByRole("button", { name: "cluster health" });
    await waitFor(() => expect(btn).toHaveTextContent("2"));
    expect(btn).toHaveAttribute("title", "1 critical, 1 warning");
  });

  it("auto-reconnects a persisted context that isn't connected", async () => {
    // A reload restores shell context from clusterpilot:shell while the server's
    // cluster list is still empty — the picker must reconnect it.
    useShell.setState({ context: "prod" });
    const fetchMock = vi.mocked(fetch);
    renderTopBar();

    await waitFor(() =>
      expect(
        fetchMock.mock.calls.some(([u]) =>
          (u instanceof Request ? u.url : String(u)).includes(
            "/api/clusters/prod/connect",
          ),
        ),
      ).toBe(true),
    );
  });
});
