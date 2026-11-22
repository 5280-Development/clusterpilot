import { QueryClient } from "@tanstack/react-query";
import { applyWatchDelta } from "./watch-delta";
import type { components } from "@/api/schema";

type Row = components["schemas"]["Row"];
type TableModel = components["schemas"]["TableModel"];

const KEY = ["table", "minikube", "pods", undefined];

function seed(qc: QueryClient) {
  qc.setQueryData<TableModel>(KEY, {
    kind: "pods",
    columns: [{ key: "name", label: "Name", type: "text" }],
    rows: [{ name: "web-1", uid: "u1", cells: {} }],
  });
}

describe("applyWatchDelta", () => {
  it("patches ADDED rows into the cached list", () => {
    const qc = new QueryClient();
    seed(qc);

    applyWatchDelta(qc, {
      type: "ADDED",
      context: "minikube",
      kind: "pods",
      row: { name: "web-2", uid: "u2", cells: {} } as Row,
    });

    const model = qc.getQueryData<TableModel>(KEY);
    expect(model?.rows?.map((r) => r.name)).toEqual(["web-1", "web-2"]);
  });

  it("replaces rows on MODIFIED by uid", () => {
    const qc = new QueryClient();
    seed(qc);

    applyWatchDelta(qc, {
      type: "MODIFIED",
      context: "minikube",
      kind: "pods",
      row: { name: "web-1", uid: "u1", namespace: "x", cells: {} } as Row,
    });

    const model = qc.getQueryData<TableModel>(KEY);
    expect(model?.rows).toHaveLength(1);
    expect(model?.rows?.[0]?.namespace).toBe("x");
  });

  it("removes rows on DELETED", () => {
    const qc = new QueryClient();
    seed(qc);

    applyWatchDelta(qc, {
      type: "DELETED",
      context: "minikube",
      kind: "pods",
      row: { name: "web-1", uid: "u1", cells: {} } as Row,
    });

    expect(qc.getQueryData<TableModel>(KEY)?.rows).toHaveLength(0);
  });

  it("ignores deltas for other kinds", () => {
    const qc = new QueryClient();
    seed(qc);

    applyWatchDelta(qc, {
      type: "ADDED",
      context: "minikube",
      kind: "nodes",
      row: { name: "n1", uid: "u9", cells: {} } as Row,
    });

    expect(qc.getQueryData<TableModel>(KEY)?.rows).toHaveLength(1);
  });
});
