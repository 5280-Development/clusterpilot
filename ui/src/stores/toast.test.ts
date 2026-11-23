import { useToasts } from "./toast";

describe("useToasts", () => {
  beforeEach(() => useToasts.setState({ toasts: [] }));

  it("push appends a toast with an id and returns it", () => {
    const id = useToasts.getState().push({ title: "Connected" });
    const { toasts } = useToasts.getState();
    expect(toasts).toHaveLength(1);
    expect(toasts[0]?.id).toBe(id);
    expect(toasts[0]?.title).toBe("Connected");
  });

  it("dismiss removes a toast by id", () => {
    const id = useToasts.getState().push({ title: "x" });
    useToasts.getState().dismiss(id);
    expect(useToasts.getState().toasts).toHaveLength(0);
  });

  it("error variant carries through", () => {
    useToasts.getState().push({ title: "failed", variant: "error" });
    expect(useToasts.getState().toasts[0]?.variant).toBe("error");
  });
});
