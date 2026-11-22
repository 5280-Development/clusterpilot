import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter } from "react-router";
import { SearchPage } from "./SearchPage";
import { useShell } from "@/stores/shell";
import { useTabs } from "@/stores/tabs";

const HITS = [
  { context: "minikube", kind: "deployments", kindName: "Deployment", namespace: "default", name: "web" },
  { context: "minikube", kind: "pods", kindName: "Pod", namespace: "default", name: "web-1" },
  { context: "minikube", kind: "pods", kindName: "Pod", namespace: "default", name: "web-2" },
];

function renderSearch(path = "/search?q=web") {
  const qc = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter initialEntries={[path]}>
        <SearchPage />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe("SearchPage", () => {
  beforeEach(() => {
    useShell.setState({ context: "minikube", namespace: null, globalFilter: "" });
    useTabs.setState({ tabs: [], activeId: null });
    vi.stubGlobal(
      "fetch",
      vi.fn((input: RequestInfo | URL) => {
        const url = input instanceof Request ? input.url : String(input);
        if (url.includes("/api/clusters/minikube/search"))
          return Promise.resolve(
            new Response(JSON.stringify(HITS), { status: 200 }),
          );
        return Promise.resolve(new Response("[]", { status: 200 }));
      }),
    );
  });

  afterEach(() => vi.unstubAllGlobals());

  it("renders hits grouped by kind", async () => {
    renderSearch();

    expect(await screen.findByText("Deployment")).toBeInTheDocument();
    expect(screen.getByText("Pod")).toBeInTheDocument();
    expect(screen.getByText("web")).toBeInTheDocument();
    expect(screen.getByText("web-1")).toBeInTheDocument();
    expect(screen.getByText("web-2")).toBeInTheDocument();
  });

  it("selecting a hit opens the kind tab", async () => {
    renderSearch();
    await screen.findByText("web-1");

    await userEvent.click(screen.getByText("web-1"));

    await waitFor(() =>
      expect(useTabs.getState().tabs).toContainEqual(
        expect.objectContaining({ kind: "pods", namespace: "default" }),
      ),
    );
  });
});
