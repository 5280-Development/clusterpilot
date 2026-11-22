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

describe("tab-driven routing", () => {
  beforeEach(() => {
    useTabs.setState({ tabs: [], activeId: null });
    useShell.setState({ context: "minikube", namespace: null, globalFilter: "" });
    vi.stubGlobal(
      "fetch",
      vi.fn(() =>
        Promise.resolve(new Response(JSON.stringify([]), { status: 200 })),
      ),
    );
  });

  afterEach(() => vi.unstubAllGlobals());

  it("deep link /k/:kind opens a tab and renders the list pane", async () => {
    renderAt("/k/pods");

    expect(await screen.findByText(/pods list/i)).toBeInTheDocument();
    expect(useTabs.getState().tabs[0]?.kind).toBe("pods");
    expect(useTabs.getState().activeId).toBe("pods");
  });

  it("deep link with ns query scopes the tab", async () => {
    renderAt("/k/pods?ns=kube-system");

    await screen.findByText(/pods list/i);
    expect(useTabs.getState().tabs[0]?.namespace).toBe("kube-system");
  });
});
