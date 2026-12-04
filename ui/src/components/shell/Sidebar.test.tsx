import { fireEvent, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter, Route, Routes } from "react-router";
import { Sidebar } from "./Sidebar";
import { useShell } from "@/stores/shell";
import { useTabs } from "@/stores/tabs";
import { usePrefs } from "@/stores/prefs";

const KINDS = [
  { kind: "deployments", kindName: "Deployment", namespaced: true },
  { kind: "pods", kindName: "Pod", namespaced: true },
  { kind: "services", kindName: "Service", namespaced: true },
  { kind: "nodes", kindName: "Node", namespaced: false },
  { kind: "namespaces", kindName: "Namespace", namespaced: false },
];

function renderSidebar() {
  const qc = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter>
        <Sidebar />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe("Sidebar", () => {
  beforeEach(() => {
    localStorage.clear();
    useShell.setState({
      context: "minikube",
      namespace: null,
      globalFilter: "",
    });
    useTabs.setState({ tabs: [], activeId: null });
    usePrefs.setState({
      favorites: [],
      recents: [],
      collapsed: [],
      sidebarWidth: 224,
      sidebarCollapsed: false,
    });
    vi.stubGlobal(
      "fetch",
      vi.fn(() =>
        Promise.resolve(new Response(JSON.stringify(KINDS), { status: 200 })),
      ),
    );
  });

  afterEach(() => vi.unstubAllGlobals());

  it("renders kinds under group headers", async () => {
    renderSidebar();
    expect(await screen.findByText("Pod")).toBeInTheDocument();
    expect(screen.getByText("Workloads")).toBeInTheDocument();
    expect(screen.getByText("Network")).toBeInTheDocument();
    expect(screen.getByText("Cluster")).toBeInTheDocument();
  });

  it("typeahead narrows to matching kinds", async () => {
    renderSidebar();
    const input = await screen.findByPlaceholderText(/filter kinds/i);
    await userEvent.type(input, "po");

    expect(screen.queryByText("Pod")).toBeInTheDocument();
    expect(screen.queryByText("Service")).not.toBeInTheDocument();
    expect(screen.queryByText("Node")).not.toBeInTheDocument();
  });

  it("starring a kind moves it to favorites and persists", async () => {
    renderSidebar();
    await screen.findByText("Pod");
    await userEvent.click(
      screen.getByRole("button", { name: "favorite pods" }),
    );

    expect(usePrefs.getState().favorites).toContain("pods");
    expect(await screen.findByText("Favorites")).toBeInTheDocument();
  });

  it("clicking a kind opens a tab and records a recent", async () => {
    renderSidebar();
    await userEvent.click(await screen.findByText("Pod"));

    expect(useTabs.getState().tabs).toHaveLength(1);
    expect(useTabs.getState().tabs[0]?.kind).toBe("pods");
    expect(usePrefs.getState().recents).toContain("pods");
  });

  it("collapsing a group persists the collapsed state", async () => {
    renderSidebar();
    await userEvent.click(
      await screen.findByRole("button", { name: /workloads/i }),
    );

    expect(usePrefs.getState().collapsed).toContain("Workloads");
  });

  it("renders the Tools branch after the kind groups", async () => {
    renderSidebar();
    await screen.findByText("Pod");
    const tree = screen.getByRole("navigation", { name: "kinds" });
    const headers = [...tree.querySelectorAll("section")].map(
      (s) => s.querySelector("button")?.textContent,
    );
    expect(headers[headers.length - 1]).toBe("Tools");
  });

  it("kind rows are leaves — no expand chevrons, no per-kind table fetch", async () => {
    renderSidebar();
    await screen.findByText("Pod");
    expect(
      screen.queryByRole("button", { name: /^expand / }),
    ).not.toBeInTheDocument();
    // Resources live only in the right-hand panels — the tree never hits
    // the per-kind table endpoint.
    expect(
      vi
        .mocked(fetch)
        .mock.calls.every((c) => {
          const url = c[0] instanceof Request ? c[0].url : String(c[0]);
          return !url.includes("/table");
        }),
    ).toBe(true);
  });

  it("the Tools branch contains a Board entry", async () => {
    renderSidebar();
    await screen.findByText("Pod");
    expect(screen.getByRole("button", { name: /^board$/i })).toBeInTheDocument();
  });

  it("collapsing the Tools branch hides its items", async () => {
    renderSidebar();
    await screen.findByText("Pod");
    await userEvent.click(screen.getByRole("button", { name: /^tools$/i }));
    expect(usePrefs.getState().collapsed).toContain("Tools");
    expect(screen.queryByText("Helm")).not.toBeInTheDocument();
  });

  it("collapse button hides the tree; expand restores it", async () => {
    renderSidebar();
    await screen.findByText("Pod");
    await userEvent.click(
      screen.getByRole("button", { name: "collapse sidebar" }),
    );

    expect(screen.queryByText("Pod")).not.toBeInTheDocument();
    await userEvent.click(
      screen.getByRole("button", { name: "expand sidebar" }),
    );
    expect(await screen.findByText("Pod")).toBeInTheDocument();
  });

  it("dragging the resize handle adjusts and persists width", async () => {
    renderSidebar();
    await screen.findByText("Pod");
    const handle = screen.getByRole("separator", { name: "resize sidebar" });

    fireEvent.mouseDown(handle, { clientX: 224 });
    fireEvent.mouseMove(window, { clientX: 324 });
    fireEvent.mouseUp(window);

    expect(usePrefs.getState().sidebarWidth).toBe(324);
  });

  it("arrow keys on the resize handle adjust width", async () => {
    renderSidebar();
    const handle = screen.getByRole("separator", { name: "resize sidebar" });

    fireEvent.keyDown(handle, { key: "ArrowRight" });
    expect(usePrefs.getState().sidebarWidth).toBe(240);
    fireEvent.keyDown(handle, { key: "ArrowLeft" });
    expect(usePrefs.getState().sidebarWidth).toBe(224);
  });
});

describe("namespaces leaf", () => {
  beforeEach(() => {
    localStorage.clear();
    useShell.setState({ context: "minikube", namespace: null, globalFilter: "" });
    useTabs.setState({ tabs: [], activeId: null });
    usePrefs.setState({
      favorites: [],
      recents: [],
      collapsed: [],
      sidebarWidth: 224,
      sidebarCollapsed: false,
    });
    vi.stubGlobal(
      "fetch",
      vi.fn(() =>
        Promise.resolve(new Response(JSON.stringify(KINDS), { status: 200 })),
      ),
    );
  });

  afterEach(() => vi.unstubAllGlobals());

  it("opens the namespaces overview page, not a kind tab", async () => {
    const qc = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    });
    render(
      <QueryClientProvider client={qc}>
        <MemoryRouter initialEntries={["/"]}>
          <Routes>
            <Route path="/" element={<Sidebar />} />
            <Route path="/namespaces" element={<div>NS OVERVIEW</div>} />
          </Routes>
        </MemoryRouter>
      </QueryClientProvider>,
    );

    await userEvent.click(await screen.findByText("Namespace"));

    expect(await screen.findByText("NS OVERVIEW")).toBeInTheDocument();
    expect(useTabs.getState().tabs).toHaveLength(0);
  });

  it("no longer appears under Tools", async () => {
    renderSidebar();
    await screen.findByText("Pod");
    expect(screen.queryByText("Namespaces")).not.toBeInTheDocument();
  });
});

describe("collapse all", () => {
  beforeEach(() => {
    localStorage.clear();
    useShell.setState({ context: "minikube", namespace: null, globalFilter: "" });
    useTabs.setState({ tabs: [], activeId: null });
    usePrefs.setState({
      favorites: [],
      recents: [],
      collapsed: [],
      sidebarWidth: 224,
      sidebarCollapsed: false,
    });
    vi.stubGlobal(
      "fetch",
      vi.fn(() =>
        Promise.resolve(new Response(JSON.stringify(KINDS), { status: 200 })),
      ),
    );
  });

  afterEach(() => vi.unstubAllGlobals());

  it("folds every section", async () => {
    renderSidebar();
    await screen.findByText("Pod");

    await userEvent.click(
      screen.getByRole("button", { name: "collapse all" }),
    );

    expect(screen.queryByText("Pod")).not.toBeInTheDocument();
    const { collapsed } = usePrefs.getState();
    expect(collapsed).toContain("Workloads");
    expect(collapsed).toContain("Tools");
  });
});
