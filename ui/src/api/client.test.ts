import { createApi } from "./client";

function mockFetch(body: unknown, status = 200) {
  return vi
    .fn<typeof fetch>()
    .mockResolvedValue(new Response(JSON.stringify(body), { status }));
}

describe("api client", () => {
  it("issues a typed GET against a documented path", async () => {
    const fetchMock = mockFetch({});
    const api = createApi(fetchMock);

    await api.GET("/api/me");

    const req = fetchMock.mock.calls[0]?.[0] as Request;
    expect(req.url).toMatch(/\/api\/me$/);
  });

  it("sends cookies for same-origin session auth", async () => {
    const fetchMock = mockFetch({});
    const api = createApi(fetchMock);

    await api.GET("/api/me");

    const req = fetchMock.mock.calls[0]?.[0] as Request;
    expect(req.credentials).toBe("same-origin");
  });

  it("surfaces the documented error payload on 4xx", async () => {
    const fetchMock = mockFetch({ message: "forbidden" }, 403);
    const api = createApi(fetchMock);

    const { data, error } = await api.GET("/api/me");

    expect(data).toBeUndefined();
    expect(error).toBeDefined();
  });
});
