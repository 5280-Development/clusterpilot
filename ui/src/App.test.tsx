import { render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { AppRoutes } from "./App";
import { useTabs } from "@/stores/tabs";
import { useShell } from "@/stores/shell";

function renderAt(path: string) {
  const qc = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter initialEntries={[path]}>
        <AppRoutes />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

const PODS_TABLE = {
  kind: "pods",
  columns: [{ key: "name", label: "Name", type: "text", mandatory: true }],
  rows: [
    { name: "web-1", namespace: "default", cells: { name: { display: "web-1" } } },
  ],
};

describe("tab-driven routing", () => {
  beforeEach(() => {
    useTabs.setState({ tabs: [], activeId: null });
    useShell.setState({ context: "minikube", namespace: null, globalFilter: "" });
    vi.stubGlobal(
      "fetch",
      vi.fn((input: RequestInfo | URL) => {
        const url = input instanceof Request ? input.url : String(input);
        if (url.includes("/kinds/pods/table"))
          return Promise.resolve(
            new Response(JSON.stringify(PODS_TABLE), { status: 200 }),
          );
        return Promise.resolve(
          new Response(JSON.stringify([]), { status: 200 }),
        );
      }),
    );
  });

  afterEach(() => vi.unstubAllGlobals());

  it("deep link /k/:kind opens a tab and renders the list pane", async () => {
    renderAt("/k/pods");

    expect(await screen.findByText("web-1")).toBeInTheDocument();
    expect(useTabs.getState().tabs[0]?.kind).toBe("pods");
    expect(useTabs.getState().activeId).toBe("pods");
  });

  it("deep link with ns query scopes the tab", async () => {
    renderAt("/k/pods?ns=kube-system");

    await screen.findByText("web-1");
    expect(useTabs.getState().tabs[0]?.namespace).toBe("kube-system");
  });

  it("deep link /board renders the health board", async () => {
    renderAt("/board");
    expect(await screen.findByText("Health board")).toBeInTheDocument();
  });

  it("/ lands on the health board when a cluster is connected", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn((input: RequestInfo | URL) => {
        const url = input instanceof Request ? input.url : String(input);
        const body = url.endsWith("/api/clusters")
          ? [{ context: "minikube", status: "CONNECTED" }]
          : [];
        return Promise.resolve(
          new Response(JSON.stringify(body), { status: 200 }),
        );
      }),
    );
    renderAt("/");
    expect(await screen.findByText("Health board")).toBeInTheDocument();
  });

  it("/ lands on the connect page when nothing is connected", async () => {
    renderAt("/");
    expect(
      await screen.findByText(/connect to a cluster/i),
    ).toBeInTheDocument();
  });
});
