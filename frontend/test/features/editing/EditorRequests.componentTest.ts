import { describe, expect, it, vi } from "vitest";
import { makeEditorRequests } from "../../../src/features/editing/EditorRequests";
import type { EditorSession } from "../../../src/features/editing/EditorSession";
import { RejectedWriteError } from "../../../src/shared/HttpRequestError";

describe("browser mutation credentials", () => {
  const oldNetworkFailure = new Error("old network failed");
  const rejectOldNetwork = () => Promise.reject(oldNetworkFailure);
  const answerOwnershipRejection = () => Promise.resolve(new Response(JSON.stringify({ code: "obsolete_connection" }), { status: 409 }));
  const answerSuccess = () => Promise.resolve(new Response(JSON.stringify({ code: "obsolete_connection" }), { status: 200 }));

  it.each([
    { outcome: "network rejection", settle: rejectOldNetwork, rejection: oldNetworkFailure },
    { outcome: "ownership rejection", settle: answerOwnershipRejection, rejection: { name: "AbortError" } },
    { outcome: "success", settle: answerSuccess, rejection: { name: "AbortError" } },
  ])("should isolate a late old request's $outcome from replacement authority", async ({ settle, rejection }) => {
    let lifetime = new AbortController();
    let finish!: () => void;
    const pending = new Promise<void>((resolve) => {
      finish = resolve;
    });
    const session = { ...buildSession(), requestsAbortSignal: () => lifetime.signal };
    const fetchResource = vi.fn<typeof fetch>().mockImplementation(async () => {
      await pending;
      return settle();
    });
    const requesting = makeEditorRequests(fetchResource, session)("/api/albums", { method: "PUT" });
    lifetime.abort();
    lifetime = new AbortController();
    finish();
    await expect(requesting).rejects.toMatchObject(rejection);
    expect(session.interrupt).not.toHaveBeenCalled();
  });

  it("should reject an old conflict body completed after replacement authority", async () => {
    let lifetime = new AbortController();
    let body!: ReadableStreamDefaultController<Uint8Array>;
    const response = new Response(
      new ReadableStream<Uint8Array>({
        start: (controller) => {
          body = controller;
        },
      }),
      { status: 409 },
    );
    const cloneResponse = vi.spyOn(response, "clone");
    const session = { ...buildSession(), requestsAbortSignal: () => lifetime.signal };
    const request = makeEditorRequests(vi.fn<typeof fetch>().mockResolvedValue(response), session);

    const requesting = request("/api/albums", { method: "PUT" });
    await vi.waitFor(() => {
      expect(cloneResponse).toHaveBeenCalledOnce();
    });
    lifetime.abort();
    lifetime = new AbortController();
    body.enqueue(new TextEncoder().encode(JSON.stringify({ code: "obsolete_connection" })));
    body.close();

    await expect(requesting).rejects.toMatchObject({ name: "AbortError" });
    expect(session.interrupt).not.toHaveBeenCalled();
  });

  it("should cancel a hung request at the session lifetime boundary without claiming server rollback", async () => {
    const lifetime = new AbortController();
    const session = { ...buildSession(), requestsAbortSignal: () => lifetime.signal };
    const fetchResource = vi.fn<typeof fetch>().mockImplementation(
      (_input, init) =>
        new Promise((_resolve, reject) => {
          init?.signal?.addEventListener(
            "abort",
            () => {
              reject(new DOMException("Aborted pending request", "AbortError"));
            },
            { once: true },
          );
        }),
    );
    const requesting = makeEditorRequests(fetchResource, session)("/api/albums", { method: "PUT" });
    lifetime.abort();
    await expect(requesting).rejects.toThrow("Aborted pending request");
    expect(session.interrupt).not.toHaveBeenCalled();
    expect(fetchResource.mock.lastCall?.[1]?.signal?.aborted).toBe(true);
  });

  it.each(["POST", "PUT", "PATCH", "DELETE"])(
    "should attach current private ownership headers to %s without changing request content",
    async (method) => {
      const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(null, { status: 204 }));
      const session = buildSession();
      const headers = { "Content-Type": "application/json" };

      await makeEditorRequests(fetchResource, session)("/api/albums", { method, headers, body: "{}" });

      expect(fetchResource.mock.lastCall?.[0]).toBe("/api/albums");
      const init = fetchResource.mock.lastCall?.[1];
      expect(init?.method).toBe(method);
      expect(init?.body).toBe("{}");
      expect(Object.fromEntries(new Headers(init?.headers))).toEqual({
        "content-type": "application/json",
        "x-editor-session": "private",
        "x-editor-grant": "exact-grant",
      });
      expect(headers).toEqual({ "Content-Type": "application/json" });
    },
  );

  it.each([undefined, "GET", "HEAD"])("should keep %s viewing requests public", async (method) => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response("{}"));
    const init = method === undefined ? undefined : { method, signal: null };

    await makeEditorRequests(fetchResource, buildSession(false))("/api/albums", init);

    expect(Object.fromEntries(new Headers(fetchResource.mock.lastCall?.[1]?.headers))).toEqual({});
  });

  it("should reject an unsent write as never applied when the current tab connection is unavailable", async () => {
    const fetchResource = vi.fn<typeof fetch>();
    await expect(makeEditorRequests(fetchResource, buildSession(false))("/api/albums", { method: "POST" })).rejects.toStrictEqual(
      new RejectedWriteError(409, undefined, "editor_unavailable"),
    );
    expect(fetchResource).not.toHaveBeenCalled();
  });

  it.each([
    { code: "stale_session", interruptions: 1 },
    { code: "obsolete_connection", interruptions: 1 },
    { code: "stale_grant", interruptions: 1 },
    { code: "stale_transition", interruptions: 1 },
    { code: "target_locked", interruptions: 1 },
    { code: "composition_changed", interruptions: 0 },
  ])("should distinguish ownership rejection $code from ordinary content conflicts", async ({ code, interruptions }) => {
    const session = buildSession();
    const response = new Response(JSON.stringify({ code }), { status: 409 });
    const request = makeEditorRequests(vi.fn<typeof fetch>().mockResolvedValue(response), session);

    expect(await request("/api/albums", { method: "PUT" })).toBe(response);
    expect(await response.json()).toEqual({ code });
    expect(session.interrupt).toHaveBeenCalledTimes(interruptions);
  });

  it.each([null, "conflict", {}, []])("should report malformed conflict representation %s", async (body) => {
    const request = makeEditorRequests(vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify(body), { status: 409 })), buildSession());
    await expect(request("/api/albums", { method: "PUT" })).rejects.toThrow(/decoded/);
  });

  it("should report an unreadable conflict without treating it as ownership rejection", async () => {
    const session = buildSession();
    const response = new Response("Not JSON", { status: 409 });
    const request = makeEditorRequests(vi.fn<typeof fetch>().mockResolvedValue(response), session);

    await expect(request("/api/albums", { method: "PUT" })).rejects.toMatchObject({ name: "InvalidHttpErrorResponse", status: 409 });
    expect(session.interrupt).not.toHaveBeenCalled();
  });

  it.each([
    { cancelled: true, signal: AbortSignal.abort(), interruptions: 0 },
    { cancelled: false, signal: new AbortController().signal, interruptions: 1 },
  ])(
    "should preserve the transport failure and interrupt editing only for noncancelled requests, cancelled=$cancelled",
    async ({ signal, interruptions }) => {
      const failure = new Error("offline");
      const session = buildSession();
      const request = makeEditorRequests(vi.fn<typeof fetch>().mockRejectedValue(failure), session);

      await expect(request("/api/albums", { signal })).rejects.toBe(failure);
      expect(session.interrupt).toHaveBeenCalledTimes(interruptions);
    },
  );
});

function buildSession(available = true): Pick<EditorSession, "available" | "requireAuthorityHeaders" | "interrupt" | "requestsAbortSignal"> {
  const lifetime = new AbortController();
  return {
    available: () => available,
    requireAuthorityHeaders: () => ({ "X-Editor-Session": "private", "X-Editor-Grant": "exact-grant" }),
    interrupt: vi.fn(),
    requestsAbortSignal: () => lifetime.signal,
  };
}
