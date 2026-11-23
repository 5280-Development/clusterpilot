import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { MemoryRouter } from "react-router";
import { ResourceTable } from "./ResourceTable";
import { usePrefs } from "@/stores/prefs";
import type { components } from "@/api/schema";

type TableModel = components["schemas"]["TableModel"];

const PODS: TableModel = {
  context: "minikube",
  kind: "pods",
  columns: [
    { key: "name", label: "Name", type: "text", mandatory: true },
    { key: "ready", label: "Ready", type: "status" },
    { key: "age", label: "Age", type: "age" },
  ],
  rows: [
    {
      name: "web-1",
      namespace: "default",
      cells: {
        name: { display: "web-1" },
        ready: { display: "1/1", value: 1 },
        age: { display: "2d", value: 172800 },
      },
    },
    {
      name: "web-2",
      namespace: "default",
      cells: {
        name: { display: "web-2" },
        ready: { display: "0/1", value: 0 },
        age: { display: "1d", value: 86400 },
      },
    },
  ],
};

function renderTable(model: TableModel = PODS) {
  const qc = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter>
        <ResourceTable model={model} kind="pods" />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe("ResourceTable", () => {
  it("renders headers and cell values from table metadata", () => {
    renderTable();
    expect(screen.getByText("Name")).toBeInTheDocument();
    expect(screen.getByText("Ready")).toBeInTheDocument();
    expect(screen.getByText("Age")).toBeInTheDocument();
    expect(screen.getByText("web-1")).toBeInTheDocument();
    expect(screen.getByText("0/1")).toBeInTheDocument();
    expect(screen.getByText("2d")).toBeInTheDocument();
  });

  it("sorts rows when a header is clicked", async () => {
    renderTable();
    const body = () => within(screen.getByRole("table")).getAllByRole("row");

    // initial order: web-1, web-2
    expect(body()[1]).toHaveTextContent("web-1");

    await userEvent.click(screen.getByText("Name"));
    // asc: web-1 still first ("web-1" < "web-2")
    expect(body()[1]).toHaveTextContent("web-1");

    await userEvent.click(screen.getByText("Name"));
    // desc: web-2 first
    expect(body()[1]).toHaveTextContent("web-2");
  });

  it("numeric cells sort by value, not display string", async () => {
    renderTable();
    const rows = () => within(screen.getByRole("table")).getAllByRole("row");

    // numeric columns sort desc-first (TanStack auto-detect): 2d before 1d
    await userEvent.click(screen.getByText("Age"));
    expect(rows()[1]).toHaveTextContent("web-1");
    await userEvent.click(screen.getByText("Age"));
    // asc: sorts by numeric value 86400 < 172800, not display string
    expect(rows()[1]).toHaveTextContent("web-2");
  });

  it("filter input narrows visible rows", async () => {
    renderTable();
    await userEvent.type(
      screen.getByPlaceholderText(/filter/i),
      "web-2",
    );

    const rows = within(screen.getByRole("table")).getAllByRole("row");
    expect(rows).toHaveLength(2); // header + 1 row
    expect(rows[1]).toHaveTextContent("web-2");
  });

  it("columns menu hides a column and persists it in prefs", async () => {
    usePrefs.setState({ hiddenColumns: {} });
    renderTable();
    expect(screen.getByText("Ready")).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Columns" }));
    // the menu item label shares the header's text — pick it in the menu
    const items = await screen.findAllByText("Ready");
    await userEvent.click(items[items.length - 1]!);

    expect(screen.queryByText("0/1")).not.toBeInTheDocument();
    expect(usePrefs.getState().hiddenColumns["pods"]).toContain("ready");
  });
});
