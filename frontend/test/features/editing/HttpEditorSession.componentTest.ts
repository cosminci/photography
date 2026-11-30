import { describe, expect, it, vi } from "vitest";
import { makeHttpEditorSession } from "../../../src/features/editing/HttpEditorSession";

const sessionId = "00000000-0000-4000-8000-000000000001";
const tabId = "00000000-0000-4000-8000-000000000002";
const generation = "00000000-0000-4000-8000-000000000003";
const connection = { sessionId, tabId, generation };
const target = { kind: "cover", id: sessionId } as const;
const grant = { target, grantId: tabId, remainingMillis: 30_000 };
type EditorTransport = ReturnType<typeof makeHttpEditorSession>;

describe("editor session HTTP translation", () => {
  it("should preserve the HTTP status when the server sends an empty error response", async () => {
    const response = new Response(null, { status: 503 });
    const transport = makeHttpEditorSession(vi.fn<typeof fetch>().mockResolvedValue(response));

    await expect(transport.readTarget(connection)).rejects.toMatchObject({ name: "InvalidHttpErrorResponse", status: 503 });
  });

  const lifetime = new AbortController();
  const registered = { sessionId, ownerId: tabId, alias: "Mara", leaseSeconds: 30, heartbeatSeconds: 10 };
  const json = { Accept: "application/json", "Content-Type": "application/json" };
  const credentials = { "X-Editor-Session": sessionId, "X-Editor-Tab": tabId, "X-Editor-Generation": generation };

  it.each([
    {
      operation: "register a new session",
      url: expect.any(String) as unknown,
      body: JSON.stringify(registered),
      invoke: (transport: EditorTransport) => transport.register(tabId, "Mara", undefined, lifetime.signal),
      result: registered,
      request: expect.objectContaining({ signal: lifetime.signal, headers: json }) as unknown,
    },
    {
      operation: "rename the session",
      url: "/api/editor-session",
      body: JSON.stringify(registered),
      invoke: (transport: EditorTransport) => transport.rename(connection, "Mara", lifetime.signal),
      result: registered,
      request: expect.objectContaining({
        method: "PATCH",
        body: '{"alias":"Mara"}',
        signal: lifetime.signal,
        headers: { ...json, ...credentials },
      }) as unknown,
    },
    {
      operation: "resume a session",
      url: expect.any(String) as unknown,
      body: JSON.stringify(registered),
      invoke: (transport: EditorTransport) => transport.register(tabId, "Mara", sessionId),
      result: registered,
      request: expect.objectContaining({ headers: { ...json, "X-Editor-Session": sessionId } }) as unknown,
    },
    {
      operation: "send a heartbeat",
      url: expect.any(String) as unknown,
      body: JSON.stringify(registered),
      invoke: (transport: EditorTransport) => transport.sendHeartbeat(connection, lifetime.signal),
      result: registered,
      request: expect.objectContaining({ signal: lifetime.signal }) as unknown,
    },
    {
      operation: "read the target",
      url: expect.any(String) as unknown,
      body: JSON.stringify({ revision: "0", grant: null }),
      invoke: (transport: EditorTransport) => transport.readTarget(connection, lifetime.signal),
      result: { revision: "0", grant: null },
      request: expect.objectContaining({ signal: lifetime.signal }) as unknown,
    },
    {
      operation: "renew a grant",
      url: expect.any(String) as unknown,
      body: JSON.stringify(grant),
      invoke: (transport: EditorTransport) => transport.renew(connection, grant.grantId),
      result: grant,
      request: expect.objectContaining({ headers: expect.objectContaining({ "X-Editor-Grant": grant.grantId }) as unknown }) as unknown,
    },
    {
      operation: "release a grant",
      url: "/api/editor-session/target",
      body: JSON.stringify({ revision: "2" }),
      invoke: (transport: EditorTransport) => transport.release(connection, "1", grant.grantId),
      result: { revision: "2" },
      request: expect.objectContaining({ method: "DELETE", body: '{"revision":"1"}' }) as unknown,
    },
    {
      operation: "unbind the tab",
      url: "/api/editor-session/binding",
      body: '{"released":true}',
      invoke: (transport: EditorTransport) => transport.unbind(connection),
      result: undefined,
      request: { method: "DELETE", headers: credentials, keepalive: true },
    },
  ])("should $operation through its HTTP contract", async ({ body, invoke, result, url, request }) => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(body));

    const value = await invoke(makeHttpEditorSession(fetchResource));

    expect({ value, request: fetchResource.mock.lastCall }).toEqual({ value: result, request: [url, request] });
  });

  it("should reject a refused unbind", async () => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response('{"code":"obsolete_connection"}', { status: 409 }));

    const unbinding = makeHttpEditorSession(fetchResource).unbind(connection);

    await expect(unbinding).rejects.toMatchObject({ reason: "unbind_failed" });
  });

  it("should preserve a contended owner's display alias and the advanced revision without treating contention as ownership", async () => {
    const value = { code: "target_locked", revision: "2", alias: "Cosmin", remainingMillis: 10_000 };
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify(value), { status: 409 }));

    expect(await makeHttpEditorSession(fetchResource).select(connection, "1", target)).toEqual({
      revision: "2",
      alias: "Cosmin",
      remainingMillis: 10_000,
    });
  });

  it.each([
    { response: null, operation: "heartbeat", invoke: (transport: EditorTransport) => transport.sendHeartbeat(connection) },
    { response: [], operation: "heartbeat", invoke: (transport: EditorTransport) => transport.sendHeartbeat(connection) },
    {
      response: { sessionId, ownerId: tabId, alias: "Mara", leaseSeconds: 31, heartbeatSeconds: 10 },
      operation: "heartbeat",
      invoke: (transport: EditorTransport) => transport.sendHeartbeat(connection),
    },
    {
      response: { sessionId: "invalid", ownerId: tabId, alias: "Mara", leaseSeconds: 30, heartbeatSeconds: 10 },
      operation: "heartbeat",
      invoke: (transport: EditorTransport) => transport.sendHeartbeat(connection),
    },
    {
      response: { sessionId, ownerId: tabId, alias: " ", leaseSeconds: 30, heartbeatSeconds: 10 },
      operation: "heartbeat",
      invoke: (transport: EditorTransport) => transport.sendHeartbeat(connection),
    },
    { response: { revision: "01", grant: null }, operation: "target", invoke: (transport: EditorTransport) => transport.readTarget(connection) },
    {
      response: { revision: "1", grant: { ...grant, target: { kind: "album", id: sessionId } } },
      operation: "target",
      invoke: (transport: EditorTransport) => transport.readTarget(connection),
    },
    {
      response: { revision: "1", grant: { ...grant, remainingMillis: -1 } },
      operation: "target",
      invoke: (transport: EditorTransport) => transport.readTarget(connection),
    },
    {
      response: { revision: "1", grant: { ...grant, remainingMillis: 30_001 } },
      operation: "target",
      invoke: (transport: EditorTransport) => transport.readTarget(connection),
    },
    {
      response: { revision: "1", grant: { ...grant, remainingMillis: "30" } },
      operation: "target",
      invoke: (transport: EditorTransport) => transport.readTarget(connection),
    },
    {
      response: { revision: "1", grant: { ...grant, remainingMillis: 1.5 } },
      operation: "target",
      invoke: (transport: EditorTransport) => transport.readTarget(connection),
    },
    { response: { revision: null, grant: null }, operation: "target", invoke: (transport: EditorTransport) => transport.readTarget(connection) },
  ])("should reject invalid $operation representation $response", async ({ response, invoke }) => {
    const transport = makeHttpEditorSession(vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify(response))));

    const reading = invoke(transport);

    await expect(reading).rejects.toThrow();
  });

  it("should expose explicit backend rejection instead of manufacturing a session", async () => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response('{"code":"credential_required"}', { status: 409 }));

    const registering = makeHttpEditorSession(fetchResource).register(tabId, "Cosmin", undefined);

    await expect(registering).rejects.toMatchObject({ code: "credential_required" });
  });

  it("should send private credentials only in headers and preserve canonical target revisions", async () => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify({ revision: "10000000000000000", grant })));

    const selected = await makeHttpEditorSession(fetchResource).select(connection, "9999999999999999", target);

    expect({ selected, request: fetchResource.mock.lastCall }).toEqual({
      selected: { revision: "10000000000000000", grant },
      request: [
        "/api/editor-session/target",
        expect.objectContaining({
          method: "PUT",
          headers: { ...json, ...credentials },
          body: JSON.stringify({ revision: "9999999999999999", target }),
        }),
      ],
    });
  });

  it("should decode fragmented UTF-8 SSE and ignore comments", async () => {
    const { receive } = listenToFragmentedStream();

    await vi.waitFor(() => {
      expect(receive.mock.calls).toEqual([[{ kind: "tab_blocked", alias: "Măriuca" }]]);
    });
  });

  it("should subscribe with tab credentials and the lifetime signal", () => {
    const { fetchResource, controller } = listenToFragmentedStream();

    const request = fetchResource.mock.lastCall;

    expect(request).toEqual([
      "/api/editor-session/events",
      expect.objectContaining({
        headers: { Accept: "text/event-stream", "X-Editor-Session": sessionId, "X-Editor-Tab": tabId },
        signal: controller.signal,
      }),
    ]);
  });

  it("should release its reader on abort", async () => {
    const { cancelStream, receive, controller, listening } = listenToFragmentedStream();
    await vi.waitFor(() => {
      expect(receive).toHaveBeenCalled();
    });

    controller.abort();
    await listening;

    expect(cancelStream).toHaveBeenCalledOnce();
  });

  it("should reject unknown event data rather than enabling access", async () => {
    const { subscribe } = buildUnknownEventSubscriber();

    const outcome = subscribe();

    await expect(outcome).rejects.toMatchObject({ reason: "unknown_event" });
  });

  it("should deliver a binding and known events before unknown event data", async () => {
    const { receive, subscribe } = buildUnknownEventSubscriber();

    await subscribe().catch(() => undefined);

    expect(receive.mock.calls).toEqual([[{ kind: "bound", ...connection }], [{ kind: "ownership_changed" }]]);
  });

  it.each([
    { buildResponse: () => new Response("failed", { status: 503 }), failure: { reason: "invalid_response" } },
    { buildResponse: () => new Response("not a stream"), failure: { reason: "invalid_response" } },
    { buildResponse: () => new Response(null, { headers: { "Content-Type": "text/event-stream" } }), failure: { reason: "invalid_response" } },
    {
      buildResponse: () => new Response('event: bound\ndata: {"sessionId":"invalid"}\n\n', { headers: { "Content-Type": "text/event-stream" } }),
      failure: { name: "ValiError" },
    },
    {
      buildResponse: () => new Response("event: bound\ndata: {", { headers: { "Content-Type": "text/event-stream" } }),
      failure: { reason: "truncated_event" },
    },
    {
      buildResponse: () => new Response("x".repeat(65_537), { headers: { "Content-Type": "text/event-stream" } }),
      failure: { reason: "oversized_event" },
    },
    {
      buildResponse: () =>
        new Response(`event: ownership_changed\ndata: {"padding":"${"x".repeat(65_537)}"}\n\n`, { headers: { "Content-Type": "text/event-stream" } }),
      failure: { reason: "oversized_event" },
    },
    {
      buildResponse: () => new Response(new Uint8Array([0xc3]), { headers: { "Content-Type": "text/event-stream" } }),
      failure: { name: "TypeError" },
    },
  ])("should reject unavailable, truncated or invalid tab streams %#", async ({ buildResponse, failure }) => {
    const receive = vi.fn();
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(buildResponse());

    const subscription = makeHttpEditorSession(fetchResource).subscribe(sessionId, tabId, receive, new AbortController().signal);

    await expect(subscription).rejects.toMatchObject(failure);
    expect(receive).not.toHaveBeenCalled();
  });

  it.each(["\n", "\r", "\r\n"])("should honor the final event field with %j framing across byte boundaries", async (separator) => {
    const bytes = new TextEncoder().encode(`event: unknown${separator}event: ownership_changed${separator}data: {}${separator}${separator}`);
    const receive = vi.fn();
    const stream = new ReadableStream({
      start(controller) {
        for (const byte of bytes) controller.enqueue(new Uint8Array([byte]));
        controller.close();
      },
    });
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(stream, { headers: { "Content-Type": "text/event-stream" } }));

    await makeHttpEditorSession(fetchResource).subscribe(sessionId, tabId, receive, new AbortController().signal);

    expect(receive).toHaveBeenCalledExactlyOnceWith({ kind: "ownership_changed" });
  });

  it("should accept session loss, ignore comments and stop delivery when a listener aborts", async () => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(
      new Response(': heartbeat\n\nevent: session_lost\ndata: {"code":"stale_session"}\n\nevent: bound\ndata: {}\n\n', {
        headers: { "Content-Type": "text/event-stream" },
      }),
    );
    const controller = new AbortController();
    const receive = vi.fn(() => {
      controller.abort();
    });

    await makeHttpEditorSession(fetchResource).subscribe(sessionId, tabId, receive, controller.signal);

    expect(receive).toHaveBeenCalledExactlyOnceWith({ kind: "session_lost" });
  });

  it("should finish a complete stream without claiming that closure grants editing", async () => {
    const receive = vi.fn();
    const fetchResource = vi
      .fn<typeof fetch>()
      .mockResolvedValue(new Response(": heartbeat\n\n", { headers: { "Content-Type": "text/event-stream" } }));

    await makeHttpEditorSession(fetchResource).subscribe(sessionId, tabId, receive, new AbortController().signal);

    expect(receive).not.toHaveBeenCalled();
  });

  it("should release an already cancelled stream without delivering buffered events", async () => {
    const receive = vi.fn();
    const controller = new AbortController();
    controller.abort();
    const fetchResource = vi
      .fn<typeof fetch>()
      .mockResolvedValue(new Response("event: session_lost\ndata: {}\n\n", { headers: { "Content-Type": "text/event-stream" } }));

    await makeHttpEditorSession(fetchResource).subscribe(sessionId, tabId, receive, controller.signal);

    expect(receive).not.toHaveBeenCalled();
  });

  function listenToFragmentedStream() {
    const encoder = new TextEncoder();
    const streamBytes = encoder.encode(`: heartbeat\r\n\r\nevent: tab_blocked\r\ndata: {"alias":"Măriuca","ownerId":"${sessionId}"}\r\n\r\n`);
    const cancelStream = vi.fn();
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(
      new Response(
        new ReadableStream({
          start(controller) {
            for (const byte of streamBytes) controller.enqueue(new Uint8Array([byte]));
          },
          cancel: cancelStream,
        }),
        { headers: { "Content-Type": "text/event-stream" } },
      ),
    );
    const receive = vi.fn();
    const controller = new AbortController();
    const listening = makeHttpEditorSession(fetchResource).subscribe(sessionId, tabId, receive, controller.signal);
    return { fetchResource, cancelStream, receive, controller, listening };
  }

  function buildUnknownEventSubscriber() {
    const eventStream = `event: bound\ndata: ${JSON.stringify(connection)}\n\nevent: ownership_changed\ndata: {}\n\nevent: unknown\ndata: {}\n\n`;
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(eventStream, { headers: { "Content-Type": "text/event-stream" } }));
    const receive = vi.fn();
    return { receive, subscribe: () => makeHttpEditorSession(fetchResource).subscribe(sessionId, tabId, receive, new AbortController().signal) };
  }
});
