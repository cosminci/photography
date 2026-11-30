import { createRoot } from "solid-js";
import { afterEach, describe, expect, it, vi, type Mock } from "vitest";
import { HttpRequestError } from "../../../src/shared/HttpRequestError";
import {
  createEditorSession,
  EditorSessionError,
  EditorTransportError,
  isSameTarget,
  type EditorSessionTransport,
  type SessionEvent,
} from "../../../src/features/editing/EditorSession";

const identity = "00000000-0000-4000-8000-000000000001";
const sessionId = "00000000-0000-4000-8000-000000000002";
const tabId = "00000000-0000-4000-8000-000000000003";
const generation = "00000000-0000-4000-8000-000000000004";
const target = { kind: "spread", id: identity } as const;
const grant = { target, grantId: "00000000-0000-4000-8000-000000000005", remainingMillis: 30_000 };
const registered = { sessionId, ownerId: identity, alias: "Cosmin", leaseSeconds: 30, heartbeatSeconds: 10 };
const storageKey = "photography.editor";
const disposals: (() => void)[] = [];

afterEach(() => {
  for (const dispose of disposals.splice(0)) dispose();
  localStorage.clear();
  vi.useRealTimers();
});

const lateOutcomes = [
  { outcome: "accepted", complete: (pending: Promise<void>) => pending },
  {
    outcome: "rejected",
    complete: async (pending: Promise<void>) => {
      await pending;
      throw new Error("old operation rejected");
    },
  },
];

describe("browser editing session", () => {
  it("should reject a blank alias", async () => {
    const { session } = await connect();

    const renaming = session.rename(" ");

    await expect(renaming).rejects.toThrow("Enter a name");
  });

  it("should persist a renamed alias without replacing connection, grant or request lifetime", async () => {
    const { session, transport } = await connect();
    await session.select(target);
    const headers = session.requireAuthorityHeaders();
    const lifetime = session.requestsAbortSignal();

    await session.rename(" Mara ");

    expect(transport.rename).toHaveBeenCalledExactlyOnceWith({ sessionId, tabId, generation }, "Mara", lifetime);
    expect(session.alias()).toBe("Mara");
    expect(session.requireAuthorityHeaders()).toEqual(headers);
    expect(session.requestsAbortSignal()).toBe(lifetime);
    expect(JSON.parse(localStorage.getItem(storageKey) ?? "")).toEqual({ editorId: identity, alias: "Mara", sessionId });
  });

  it("should reject renaming while disconnected", async () => {
    const { session } = await connect();
    session.interrupt("offline");

    const renaming = session.rename("Cosmin");

    await expect(renaming).rejects.toThrow("Reconnect");
  });

  it.each([
    {
      loss: "disconnect",
      lose: (session: ReturnType<typeof buildSession>["session"]) => {
        session.interrupt("offline");
      },
    },
    { loss: "dispose", lose: disposeSessions },
  ])("should reject late alias acknowledgement after $loss", async ({ lose }) => {
    const { session, transport } = await connect();
    const acknowledgement = createDeferred<typeof registered>();
    vi.mocked(transport.rename).mockReturnValue(acknowledgement.promise);
    const renaming = session.rename("Mara");
    lose(session);

    acknowledgement.resolve({ ...registered, alias: "Mara" });

    await expect(renaming).rejects.toThrow("connection changed");
    expect(session.alias()).toBe("Cosmin");
  });

  it("should preserve the remembered alias and block application access on an unconfirmed name change", async () => {
    const { session, transport } = await connect();
    vi.mocked(transport.rename).mockRejectedValue(new Error("Backend unavailable"));

    const renaming = session.rename("Mara");

    await expect(renaming).rejects.toThrow("Backend unavailable");
    expect(session.available()).toBe(false);
    expect(session.alias()).toBe("Cosmin");
    expect(session.message()).toBe("Backend unavailable");
  });

  it("should retain an existing profile identity when renaming after identity-storage migration", async () => {
    rememberIdentity(generation);
    const { session, transport, emit } = buildSession({
      register: vi.fn().mockResolvedValue({ ...registered, ownerId: generation }),
      rename: vi.fn().mockResolvedValue({ ...registered, ownerId: generation, alias: "Mara" }),
    });
    await awaitSubscription(transport);
    emit({ kind: "bound", sessionId, tabId, generation });
    await awaitAvailable(session);

    await session.rename("Mara");

    expect(JSON.parse(localStorage.getItem(storageKey) ?? "")).toEqual({ editorId: generation, alias: "Mara", sessionId });
  });

  it("should not declare a duplicate tab while a reload binding is pending", async () => {
    const { session, emit } = await startReloadBinding();

    emit({ kind: "tab_blocked", alias: "Cosmin" });

    expect(session.blocked()).toBe(false);
    expect(session.connecting()).toBe(true);
  });

  it("should retry a reload binding after its tab is reported as blocked", async () => {
    const { transport, emit } = await startReloadBinding();
    emit({ kind: "tab_blocked", alias: "Cosmin" });

    await vi.advanceTimersByTimeAsync(750);

    expect(transport.subscribe).toHaveBeenCalledTimes(2);
  });

  it("should open the application once the retried reload binding is bound", async () => {
    const { session } = await rebindAfterReload();

    const available = session.available();

    expect(available).toBe(true);
  });

  it("should fence ownership events from an obsolete reload stream", async () => {
    const { session, oldReceive } = await rebindAfterReload();

    oldReceive({ kind: "ownership_changed" });

    expect(session.ownershipRevision()).toBe(0);
  });

  it("should count ownership events from the current reload stream", async () => {
    const { session, emit } = await rebindAfterReload();

    emit({ kind: "ownership_changed" });

    expect(session.ownershipRevision()).toBe(1);
  });

  const departWithPageHide = () => {
    window.dispatchEvent(new Event("pagehide"));
  };

  it.each([
    { state: "active", depart: departWithPageHide },
    {
      state: "interrupted",
      depart: (session: ReturnType<typeof buildSession>["session"]) => {
        session.interrupt("Stream closed before pagehide");
        departWithPageHide();
      },
    },
    { state: "disposed", depart: disposeSessions },
  ])("should release the exact $state binding without discarding remembered identity", async ({ depart }) => {
    const { session, transport } = await connect();

    depart(session);

    expect(session.available()).toBe(false);
    expect(transport.unbind).toHaveBeenCalledExactlyOnceWith({ sessionId, tabId, generation });
    expect(JSON.parse(localStorage.getItem(storageKey) ?? "")).toEqual({ editorId: identity, alias: "Cosmin", sessionId });
  });

  it("should release a tab binding even when departure precedes its confirmation", async () => {
    const confirmation = createDeferred<typeof registered>();
    const built = buildSession({ sendHeartbeat: vi.fn().mockReturnValue(confirmation.promise) });
    await awaitSubscription(built.transport);
    built.emit({ kind: "bound", sessionId, tabId, generation });

    departWithPageHide();
    confirmation.resolve(registered);

    expect(built.transport.unbind).toHaveBeenCalledExactlyOnceWith({ sessionId, tabId, generation });
    expect(built.session.available()).toBe(false);
  });

  it("should expose no contention before selecting a target", async () => {
    const { session } = await connect();

    const owner = session.findTargetOwnerAlias(target);

    expect(owner).toBeUndefined();
  });

  it("should expose contention only for its target", async () => {
    const { session, transport } = await connect();
    vi.mocked(transport.select).mockResolvedValueOnce({ revision: "1", alias: "Mara", remainingMillis: 20_000 });

    await session.select(target);

    expect(session.findTargetOwnerAlias(target)).toBe("Mara");
    expect(session.findTargetOwnerAlias({ kind: "cover", id: identity })).toBeUndefined();
  });

  it("should clear contention after acquisition", async () => {
    const { session } = await contendTarget();

    await session.select(target, true);

    expect(session.findTargetOwnerAlias(target)).toBeUndefined();
  });

  it.each([
    { state: "departed", leave: () => Promise.resolve(), message: "Departure rejected" },
    { state: "reconnected", leave: (built: ReturnType<typeof buildSession>) => rebind(built), message: undefined },
    {
      state: "disposed",
      leave: () => {
        disposeSessions();
        return Promise.resolve();
      },
      message: "The page connection was closed. Reconnect before editing; unsaved drafts are retained.",
    },
  ])("should report departure failure only while still $state", async ({ leave, message }) => {
    const built = await connect();
    const departure = createDeferred();
    vi.mocked(built.transport.unbind).mockReturnValue(departure.promise);
    departWithPageHide();
    await leave(built);

    departure.reject(new Error("Departure rejected"));
    await Promise.resolve();

    expect(built.session.message()).toBe(message);
  });

  interface EstablishmentMocks {
    register: Mock<EditorSessionTransport["register"]>;
    sendHeartbeat: Mock<EditorSessionTransport["sendHeartbeat"]>;
    readTarget: Mock<EditorSessionTransport["readTarget"]>;
  }
  type CompleteOld = () => Promise<void>;

  const hungStages = [
    {
      stage: "registration",
      hang: (mocks: EstablishmentMocks, completeOld: CompleteOld) => {
        mocks.register.mockImplementationOnce(async () => {
          await completeOld();
          return registered;
        });
      },
      start: () => Promise.resolve(),
      readSignal: (mocks: EstablishmentMocks) => mocks.register.mock.calls[0]?.[3],
      subscriptions: 1,
    },
    {
      stage: "binding heartbeat",
      hang: (mocks: EstablishmentMocks, completeOld: CompleteOld) => {
        mocks.sendHeartbeat.mockImplementationOnce(async () => {
          await completeOld();
          return registered;
        });
      },
      start: (built: ReturnType<typeof buildSession>, mocks: EstablishmentMocks) => bindUntil(built, mocks.sendHeartbeat),
      readSignal: (mocks: EstablishmentMocks) => mocks.sendHeartbeat.mock.calls[0]?.[1],
      subscriptions: 2,
    },
    {
      stage: "binding read",
      hang: (mocks: EstablishmentMocks, completeOld: CompleteOld) => {
        mocks.readTarget.mockImplementationOnce(async () => {
          await completeOld();
          return { revision: "0", grant: null };
        });
      },
      start: (built: ReturnType<typeof buildSession>, mocks: EstablishmentMocks) => bindUntil(built, mocks.readTarget),
      readSignal: (mocks: EstablishmentMocks) => mocks.readTarget.mock.calls[0]?.[1],
      subscriptions: 2,
    },
  ];

  it.each(hungStages)("should report connecting while $stage hangs", async ({ hang, start }) => {
    const { built, mocks } = hangEstablishment(hang, (pending) => pending);

    await start(built, mocks);

    expect(built.session.connecting()).toBe(true);
  });

  it.each(hungStages)("should abort hung $stage on reconnect", async ({ hang, start, readSignal }) => {
    const { built, mocks } = hangEstablishment(hang, (pending) => pending);
    await start(built, mocks);

    await built.session.reconnect();

    expect(readSignal(mocks)?.aborted).toBe(true);
  });

  it.each(hungStages.flatMap((stage) => lateOutcomes.map((late) => ({ ...stage, ...late }))))(
    "should isolate the late $outcome of superseded $stage",
    async ({ hang, start, subscriptions, complete }) => {
      const { built, mocks, old } = hangEstablishment(hang, complete);
      await start(built, mocks);
      await built.session.reconnect();
      await vi.waitUntil(() => vi.mocked(built.transport.subscribe).mock.calls.length === subscriptions);
      built.emit({ kind: "bound", sessionId, tabId, generation: identity });
      await awaitAvailable(built.session);

      old.resolve();
      await old.promise;
      await Promise.resolve();

      expect(built.session.requireAuthorityHeaders()["X-Editor-Generation"]).toBe(identity);
      expect(built.session.message()).toBeUndefined();
      expect(built.session.connecting()).toBe(false);
    },
  );

  it("should cancel the granted request lifetime on target-only expiry while the session stays available", async () => {
    const { session, revision } = await selectShortGrant();
    const granted = session.requestsAbortSignal();

    await vi.advanceTimersByTimeAsync(1000);

    expect(granted.aborted).toBe(true);
    expect(session.available()).toBe(true);
    expect(session.lossRevision()).toBe(revision + 1);
  });

  it("should open a live request lifetime after target-only expiry", async () => {
    const { session } = await expireShortGrant();

    const live = session.requestsAbortSignal();

    expect(live.aborted).toBe(false);
  });

  it("should cancel request lifetimes on session loss without confusing it with target expiry", async () => {
    const { session, revision } = await expireShortGrant();
    const live = session.requestsAbortSignal();

    session.interrupt("offline");

    expect(live.aborted).toBe(true);
    expect(session.requestsAbortSignal().aborted).toBe(false);
    expect(session.available()).toBe(false);
    expect(session.lossRevision()).toBe(revision + 2);
  });

  it("should reuse identification already remembered by another first-run tab", async () => {
    rememberIdentity();

    const { session, transport } = buildSession();
    await vi.waitFor(() => {
      expect(transport.register).toHaveBeenCalled();
    });

    expect(transport.register).toHaveBeenCalledExactlyOnceWith(identity, "Cosmin", sessionId, expect.any(AbortSignal));
    expect(session.alias()).toBe("Cosmin");
  });

  it("should reject a binding whose authoritative confirmation arrived after its lease elapsed", async () => {
    vi.useFakeTimers();
    rememberIdentity();
    const built = buildSession({
      readTarget: vi.fn().mockImplementation(() => {
        vi.setSystemTime(Date.now() + 30_001);
        return Promise.resolve({ revision: "0", grant: null });
      }),
    });
    await awaitSubscription(built.transport);

    built.emit({ kind: "bound", sessionId, tabId, generation });
    await vi.waitFor(() => {
      expect(built.session.connecting()).toBe(false);
    });

    expect(built.session.available()).toBe(false);
    expect(built.session.message()).toMatch(/confirmation expired/);
  });

  it.each(lateOutcomes)("should keep replacement heartbeats running beside a late $outcome old heartbeat", async ({ complete }) => {
    const { transport, old } = await replaceDuringHeartbeat(complete);

    old.resolve();
    await vi.advanceTimersByTimeAsync(10_000);

    expect(transport.sendHeartbeat).toHaveBeenCalledTimes(3);
  });

  it.each(lateOutcomes)("should keep the replacement connection after a late $outcome old heartbeat", async ({ complete }) => {
    const { session, old, current } = await replaceDuringHeartbeat(complete);
    old.resolve();
    await vi.advanceTimersByTimeAsync(10_000);

    current.resolve();
    await vi.advanceTimersByTimeAsync(0);

    expect(session.available()).toBe(true);
    expect(session.requireAuthorityHeaders()["X-Editor-Generation"]).toBe(identity);
  });

  it("should select on a recovered connection without waiting for an obsolete target read", async () => {
    const { session, transport } = await recoverDuringTargetRead();

    const selected = await session.select(target, true);

    expect(selected).toBe(true);
    expect(transport.select).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ generation: identity }), "0", target);
  });

  it("should reject obsolete selections once their target read completes", async () => {
    const { session, transport, read, obsolete } = await recoverDuringTargetRead();
    await session.select(target, true);

    read.resolve();
    const outcomes = await Promise.all(obsolete);

    expect(outcomes).toEqual([false, false, false]);
    expect(transport.select).toHaveBeenCalledOnce();
    expect(transport.release).not.toHaveBeenCalled();
    expect(session.explainTargetBlock(target)).toBeUndefined();
  });

  it("should ignore a rejected stream after its document is disposed", async () => {
    const stream = createDeferred();
    rememberIdentity();
    const built = buildSession({ subscribe: vi.fn().mockReturnValue(stream.promise) });
    await awaitSubscription(built.transport);
    disposeSessions();

    stream.reject(new Error("late stream failure"));
    await Promise.resolve();

    expect(built.session.available()).toBe(false);
    expect(() => built.session.requireAuthorityHeaders()).toThrow();
  });

  it.each([
    { destination: target, same: true },
    { destination: { kind: "spread" as const, id: tabId }, same: false },
    { destination: { kind: "cover" as const, id: identity }, same: false },
  ])("should compare target identity and kind for $destination", ({ destination, same }) => {
    const compared = isSameTarget(target, destination);

    expect(compared).toBe(same);
  });

  it.each([
    null,
    {},
    { editorId: 1, alias: "Mara" },
    { editorId: identity, alias: 1 },
    { editorId: identity, alias: " " },
    { editorId: identity, alias: "Mara", sessionId: 1 },
  ])("should expose invalid remembered identity %s without opening the application", (value) => {
    localStorage.setItem(storageKey, JSON.stringify(value));

    const { session, transport } = buildSession();

    expect(session.opened()).toBe(false);
    expect(session.message()).toMatch(/invalid/);
    expect(transport.register).not.toHaveBeenCalled();
  });

  it("should expose an identity storage read failure", () => {
    const storage = buildUnreliableStorage();

    const { session } = buildSession({}, { storage });

    expect(session.message()).toBe("storage unavailable");
  });

  it("should expose an identity storage write failure on retry", async () => {
    const { session } = buildSession({}, { storage: buildUnreliableStorage() });

    await session.reconnect();

    expect(session.message()).toBe("cannot remember identification");
  });

  it("should connect on a later retry once identity storage recovers", async () => {
    const { session } = buildSession({}, { storage: buildUnreliableStorage() });
    await session.reconnect();

    await session.reconnect();

    expect(session.alias()).toBe("Cosmin");
    expect(session.connecting()).toBe(true);
  });

  it("should expose an unavailable tab identity source", () => {
    const createTabId = () => {
      throw new Error("random source unavailable");
    };

    const { session } = buildSession({}, { createTabId });

    expect(session.message()).toBe("random source unavailable");
  });

  it.each([
    [new HttpRequestError(401, undefined, "credential_required"), "Browser ownership could not be confirmed (credential_required)."],
    [new HttpRequestError(503), "HTTP request failed (503)"],
    [new EditorTransportError("invalid_response"), "The browser tab connection could not be opened."],
    [new EditorTransportError("oversized_event"), "The tab connection sent an oversized event."],
    [new EditorTransportError("truncated_event"), "The tab connection ended during an event."],
    [new EditorTransportError("unknown_event"), "The browser tab connection sent an unknown event."],
    [new EditorTransportError("unbind_failed"), "The previous tab connection could not be released."],
    [new EditorSessionError("credential_required", "Credential required"), "Credential required"],
    ["network unavailable", "The backend session could not be confirmed."],
  ])("should present connection failure %s without inventing a session", async (failure, message) => {
    localStorage.setItem(storageKey, JSON.stringify({ editorId: identity, alias: "Cosmin" }));

    const { session, transport } = buildSession({ register: vi.fn().mockRejectedValue(failure) });
    await vi.waitFor(() => {
      expect(session.connecting()).toBe(false);
    });

    expect(session.opened()).toBe(false);
    expect(session.message()).toBe(message);
    expect(transport.subscribe).not.toHaveBeenCalled();
  });

  it("should register a playful alias without opening the application before binding", async () => {
    const { session, transport } = buildSession();

    await awaitSubscription(transport);

    expect(transport.register).toHaveBeenCalledWith(identity, "Nasty rabbit", undefined, expect.any(AbortSignal));
    expect(session.opened()).toBe(false);
  });

  it("should remember the registered identity and open the application once bound", async () => {
    const { session, transport, emit } = buildSession();
    await awaitSubscription(transport);

    emit({ kind: "bound", sessionId, tabId, generation });
    await vi.waitFor(() => {
      expect(session.opened()).toBe(true);
    });

    expect(JSON.parse(localStorage.getItem(storageKey) ?? "")).toEqual({ editorId: identity, alias: "Cosmin", sessionId });
    expect(session.requireAuthorityHeaders()).toEqual({
      "X-Editor-Session": sessionId,
      "X-Editor-Tab": tabId,
      "X-Editor-Generation": generation,
    });
  });

  it("should block the entire application in a second tab without discarding the remembered identity", async () => {
    const { session, emit } = await openSecondTab();

    emit({ kind: "tab_blocked", alias: "Cosmin" });

    expect(session.opened()).toBe(false);
    expect(session.available()).toBe(false);
    expect(session.message()).toMatch(/another tab/i);
    expect(() => session.requireAuthorityHeaders()).toThrow();
    expect(JSON.parse(localStorage.getItem(storageKey) ?? "")).toEqual({ editorId: identity, alias: "Cosmin", sessionId });
  });

  it("should retry binding a blocked second tab", async () => {
    const { transport, emit } = await openSecondTab();
    emit({ kind: "tab_blocked", alias: "Cosmin" });

    await vi.advanceTimersByTimeAsync(750);

    expect(transport.subscribe).toHaveBeenCalledTimes(2);
  });

  it("should keep retrying while the second tab stays blocked", async () => {
    const { session, transport, emit } = await openSecondTab();
    emit({ kind: "tab_blocked", alias: "Cosmin" });
    await vi.advanceTimersByTimeAsync(750);
    emit({ kind: "tab_blocked", alias: "Cosmin" });

    await vi.advanceTimersByTimeAsync(31_000);

    expect(transport.subscribe).toHaveBeenCalledTimes(3);
    expect(session.available()).toBe(false);
  });

  it("should open a formerly blocked second tab once it is bound", async () => {
    const { session, emit } = await keepSecondTabBlocked();

    emit({ kind: "bound", sessionId, tabId, generation });
    await vi.advanceTimersByTimeAsync(0);

    expect(session.available()).toBe(true);
    expect(session.blocked()).toBe(false);
  });

  it("should acquire one target", async () => {
    const { session, transport } = await connect();

    await session.select(target);

    expect(transport.select).toHaveBeenCalledWith(expect.anything(), "0", target);
    expect(session.explainTargetBlock(target)).toBeUndefined();
    expect(session.requireAuthorityHeaders()["X-Editor-Grant"]).toBe(grant.grantId);
  });

  it("should release a target for Reader and retain the independent session", async () => {
    const { session, transport } = await connect();
    const revision = session.lossRevision();
    await session.select(target);
    vi.mocked(transport.readTarget).mockResolvedValue({ revision: "1", grant });

    await session.select(null);

    expect(transport.release).toHaveBeenCalledWith(expect.anything(), "1", grant.grantId);
    expect(session.available()).toBe(true);
    expect(session.requireAuthorityHeaders()["X-Editor-Grant"]).toBeUndefined();
    expect(session.lossRevision()).toBe(revision);
  });

  it("should renew the session and target independently every ten seconds", async () => {
    vi.useFakeTimers();
    const { session, transport } = await connect();
    await session.select(target);
    vi.mocked(transport.sendHeartbeat).mockClear();

    await vi.advanceTimersByTimeAsync(10_000);

    expect(transport.sendHeartbeat).toHaveBeenCalledOnce();
    expect(transport.renew).toHaveBeenCalledWith(expect.anything(), grant.grantId);
  });

  it("should block immediately on session loss", async () => {
    const { session, emit } = await connect();
    await session.select(target);

    emit({ kind: "session_lost" });

    expect(session.available()).toBe(false);
    expect(session.opened()).toBe(true);
    expect(session.explainTargetBlock(target)).toMatch(/lost|unconfirmed/i);
    expect(() => session.requireAuthorityHeaders()).toThrow();
  });

  it("should show contention without granting the target", async () => {
    const { session } = await contendTarget();

    const block = session.explainTargetBlock(target);

    expect(block).toMatch(/Mara/);
    expect(session.requireAuthorityHeaders()["X-Editor-Grant"]).toBeUndefined();
  });

  it("should not repeat a contended selection without an explicit retry", async () => {
    const { session, transport } = await contendTarget();

    await session.select(target);

    expect(transport.select).toHaveBeenCalledOnce();
    expect(session.explainTargetBlock(target)).toMatch(/Mara/);
  });

  it("should suspend editing after a lost selection acknowledgement", async () => {
    const { session } = await contendWithLostSelectionAcknowledgement();

    const selected = await session.select(target, true);

    expect(selected).toBe(false);
    expect(session.available()).toBe(false);
    expect(session.message()).toMatch(/uncertain/);
  });

  it("should reconcile a lost selection acknowledgement without replaying it", async () => {
    const built = await contendWithLostSelectionAcknowledgement();
    await built.session.select(target, true);
    vi.mocked(built.transport.readTarget).mockResolvedValue({ revision: "2", grant });
    await rebind(built);

    await built.session.select(target, true);

    expect(built.session.explainTargetBlock(target)).toBeUndefined();
    expect(built.transport.select).toHaveBeenCalledTimes(2);
    expect(built.session.explainTargetBlock({ kind: "cover", id: identity })).toMatch(/view only/i);
  });

  it("should block an unconfirmed former grant without automatically reacquiring the same target", async () => {
    const { session } = await connect();
    await session.select(target);

    const selected = await session.select(target);

    expect(selected).toBe(false);
    expect(session.requireAuthorityHeaders()["X-Editor-Grant"]).toBeUndefined();
    expect(session.explainTargetBlock(target)).toMatch(/view only/i);
  });

  it("should request the same target automatically after reconnecting without its former grant", async () => {
    const built = await connect();
    await built.session.select(target);
    built.session.interrupt("Disconnected");
    await rebind(built);

    const selected = await built.session.select(target);

    expect(selected).toBe(true);
    expect(built.transport.select).toHaveBeenCalledTimes(2);
    expect(built.session.explainTargetBlock(target)).toBeUndefined();
  });

  it("should suspend editing after a lost release acknowledgement", async () => {
    const { session } = await loseReleaseAcknowledgement();

    const released = await session.select(null);

    expect(released).toBe(false);
    expect(session.available()).toBe(false);
    expect(session.message()).toMatch(/uncertain/);
  });

  it("should reconcile lost release acknowledgements using current ownership rather than repeat an obsolete release", async () => {
    const built = await loseReleaseAcknowledgement();
    await built.session.select(null);
    await rebind(built);

    const released = await built.session.select(null);

    expect(released).toBe(true);
    expect(built.transport.release).toHaveBeenCalledOnce();
    expect(built.session.available()).toBe(true);
  });

  it("should send session heartbeats without renewing an absent target", async () => {
    const { transport } = await hangHeartbeats();

    await vi.advanceTimersByTimeAsync(10_000);

    expect(transport.sendHeartbeat).toHaveBeenCalledOnce();
    expect(transport.renew).not.toHaveBeenCalled();
  });

  it("should not overlap a hung session heartbeat", async () => {
    const { transport } = await hangHeartbeats();
    await vi.advanceTimersByTimeAsync(10_000);

    await vi.advanceTimersByTimeAsync(10_000);

    expect(transport.sendHeartbeat).toHaveBeenCalledOnce();
  });

  it("should expire a hung heartbeat without extending authority", async () => {
    const { session } = await hangHeartbeats();
    await vi.advanceTimersByTimeAsync(20_000);

    await vi.advanceTimersByTimeAsync(10_000);

    expect(session.available()).toBe(false);
    expect(session.message()).toMatch(/expired/);
  });

  it("should preserve a still-live session when its independent target deadline expires", async () => {
    const { session } = await selectShortGrant();

    await vi.advanceTimersByTimeAsync(1000);

    expect(session.available()).toBe(true);
    expect(session.explainTargetBlock(target)).toMatch(/expired/);
    expect(session.requireAuthorityHeaders()["X-Editor-Grant"]).toBeUndefined();
  });

  it("should not reacquire an expired target automatically", async () => {
    const { session, transport } = await expireShortGrant();

    await session.select(target);

    expect(transport.select).toHaveBeenCalledOnce();
  });

  it("should reject elapsed session authority even before a throttled browser timer runs", async () => {
    vi.useFakeTimers();
    const { session } = await connect();
    await session.select(target);

    vi.setSystemTime(Date.now() + 30_001);

    expect(() => session.requireAuthorityHeaders()).toThrow(/reconnects/);
    expect(session.available()).toBe(false);
  });

  it("should reject elapsed target authority even before a throttled browser timer runs", async () => {
    const { session } = await selectShortGrant();

    vi.setSystemTime(Date.now() + 1001);

    expect(session.requireAuthorityHeaders()["X-Editor-Grant"]).toBeUndefined();
    expect(session.available()).toBe(true);
  });

  it("should read and resume a still-live grant after reload without acquiring a new grant", async () => {
    rememberIdentity();
    const { session, transport, emit } = buildSession({ readTarget: vi.fn().mockResolvedValue({ revision: "5", grant }) });
    await awaitSubscription(transport);
    emit({ kind: "bound", sessionId, tabId, generation });
    await awaitAvailable(session);

    await session.select(target);

    expect(transport.select).not.toHaveBeenCalled();
    expect(session.requireAuthorityHeaders()["X-Editor-Grant"]).toBe(grant.grantId);
  });

  it("should explain a target while its ownership read is pending", async () => {
    const { session } = await holdOwnershipRead();

    void session.select(target);
    await vi.waitUntil(() => session.targetPending());

    expect(session.explainTargetBlock(target)).toMatch(/confirming/i);
  });

  it("should fence a pending ownership read when the document disconnects", async () => {
    const { session, transport, read } = await holdOwnershipRead();
    const selecting = session.select(target);
    await vi.waitUntil(() => session.targetPending());

    session.interrupt("offline");
    read.resolve();
    const selected = await selecting;

    expect(selected).toBe(false);
    expect(transport.select).not.toHaveBeenCalled();
    expect(session.message()).toBe("offline");
  });

  it.each(lateOutcomes)("should ignore a late $outcome old-grant renewal after another target is acquired", async ({ complete }) => {
    vi.useFakeTimers();
    const { session, transport } = await connect();
    await session.select(target);
    const renewal = createDeferred();
    vi.mocked(transport.renew).mockImplementationOnce(async () => {
      await complete(renewal.promise);
      return grant;
    });
    await vi.advanceTimersByTimeAsync(10_000);
    const destination = { kind: "cover", id: identity } as const;
    vi.mocked(transport.select).mockResolvedValue({ revision: "2", grant: { ...grant, target: destination, grantId: generation } });
    vi.mocked(transport.readTarget).mockResolvedValue({ revision: "1", grant });
    await session.select(destination);

    renewal.resolve();
    await vi.advanceTimersByTimeAsync(0);

    expect(session.requireAuthorityHeaders()["X-Editor-Grant"]).toBe(generation);
    expect(session.available()).toBe(true);
  });

  it("should ignore terminal callbacks and late rejected mutations from a disposed stream", async () => {
    const { session, transport } = await connect();
    const mutation = createDeferred<never>();
    vi.mocked(transport.select).mockReturnValueOnce(mutation.promise);
    const selecting = session.select(target);
    await vi.waitUntil(() => vi.mocked(transport.select).mock.calls.length > 0);
    const receive = requireListener(vi.mocked(transport.subscribe).mock.calls[0]?.[2]);
    disposeSessions();

    receive({ kind: "session_lost" });
    mutation.reject(new Error("late rejection"));
    const selected = await selecting;

    expect(selected).toBe(false);
  });

  it("should not reconnect a disposed session", async () => {
    const { session, transport } = await connect();
    disposeSessions();

    await session.reconnect();

    expect(transport.subscribe).toHaveBeenCalledOnce();
  });

  it("should keep an active stream unavailable after its HTTP body closes", async () => {
    const { session, transport, stream } = await bindClosingStream();

    stream.resolve();
    await vi.waitFor(() => {
      expect(session.available()).toBe(false);
    });

    expect(session.message()).toMatch(/closed/);
    expect(transport.subscribe).toHaveBeenCalledOnce();
  });

  it("should abort a closed stream on page departure", async () => {
    const { session, transport, stream } = await bindClosingStream();
    stream.resolve();
    await vi.waitUntil(() => !session.available());

    departWithPageHide();

    expect(vi.mocked(transport.subscribe).mock.calls[0]?.[3].aborted).toBe(true);
  });

  it.each(["sendHeartbeat", "renew"] as const)(
    "should immediately suspend editing after rejected %s and not renew expired authority",
    async (operation) => {
      vi.useFakeTimers();
      const { session, transport } = await connect();
      await session.select(target);
      vi.mocked(transport[operation]).mockRejectedValue(new Error("authority rejected"));

      await vi.advanceTimersByTimeAsync(10_000);

      expect(session.available()).toBe(false);
      expect(session.message()).toBe("authority rejected");
    },
  );

  it("should suspend editing when the browser goes offline", async () => {
    const { session } = await connect();

    window.dispatchEvent(new Event("offline"));

    expect(session.available()).toBe(false);
  });

  it("should refuse target selection while offline", async () => {
    const { session } = await connect();
    window.dispatchEvent(new Event("offline"));

    const selected = await session.select(target);

    expect(selected).toBe(false);
  });

  it("should fence delayed events and requests from a replaced stream generation", async () => {
    const { session, transport } = await connect();
    const oldReceive = requireListener(vi.mocked(transport.subscribe).mock.calls[0]?.[2]);
    window.dispatchEvent(new Event("offline"));
    await session.reconnect();
    const receive = requireListener(vi.mocked(transport.subscribe).mock.calls[1]?.[2]);
    oldReceive({ kind: "session_lost" });
    receive({ kind: "bound", sessionId, tabId, generation: identity });
    await awaitAvailable(session);

    oldReceive({ kind: "bound", sessionId, tabId, generation });

    expect(session.requireAuthorityHeaders()["X-Editor-Generation"]).toBe(identity);
  });

  type Built = ReturnType<typeof buildSession>;
  const completeAfterPending = (pending: Promise<void>) => pending;
  const failAfterPending = (message: string) => async (pending: Promise<void>) => {
    await pending;
    throw new Error(message);
  };
  const noChange = { changing: Promise.resolve(false) };

  it.each([
    { phase: "registration", ...buildLateRegistration(completeAfterPending) },
    { phase: "registration failure", ...buildLateRegistration(failAfterPending("late registration failure")) },
    {
      phase: "binding",
      buildOverrides: () => ({}),
      arm: async (built: Built, pending: Promise<void>) => {
        await awaitSubscription(built.transport);
        vi.mocked(built.transport.sendHeartbeat).mockImplementationOnce(async () => {
          await pending;
          return registered;
        });
        built.emit({ kind: "bound", sessionId, tabId, generation });
        return noChange;
      },
    },
    { phase: "binding read", ...buildLateBindingRead(completeAfterPending) },
    { phase: "binding read failure", ...buildLateBindingRead(failAfterPending("late binding read failure")) },
    {
      phase: "selection",
      buildOverrides: () => ({}),
      arm: async (built: Built, pending: Promise<void>) => {
        await bindForChange(built);
        vi.mocked(built.transport.select).mockImplementationOnce(async () => {
          await pending;
          return { revision: "1", grant };
        });
        const changing = built.session.select(target);
        await vi.waitUntil(() => vi.mocked(built.transport.select).mock.calls.length > 0);
        return { changing };
      },
    },
    {
      phase: "release",
      buildOverrides: () => ({}),
      arm: async (built: Built, pending: Promise<void>) => {
        await bindForChange(built);
        vi.mocked(built.transport.readTarget).mockResolvedValue({ revision: "1", grant });
        vi.mocked(built.transport.release).mockImplementationOnce(async () => {
          await pending;
          return { revision: "2" };
        });
        const changing = built.session.select(null);
        await vi.waitUntil(() => vi.mocked(built.transport.release).mock.calls.length > 0);
        return { changing };
      },
    },
  ])("should ignore late $phase completion after its document is disposed", async ({ buildOverrides, arm }) => {
    const late = createDeferred();
    rememberIdentity();
    const built = buildSession(buildOverrides(late.promise));
    const { changing } = await arm(built, late.promise);

    disposeSessions();
    late.resolve();
    await changing;
    await Promise.resolve();
    const selected = await built.session.select(target);

    expect(selected).toBe(false);
  });

  it.each([
    {
      failure: "closed",
      buildOverrides: (): Partial<EditorSessionTransport> => ({ subscribe: vi.fn().mockResolvedValue(undefined) }),
      arm: () => undefined,
      message: /closed/,
    },
    {
      failure: "failed",
      buildOverrides: (): Partial<EditorSessionTransport> => ({ subscribe: vi.fn().mockRejectedValue(new Error("stream failed")) }),
      arm: () => undefined,
      message: /failed/,
    },
    {
      failure: "wrong binding",
      buildOverrides: () => ({}),
      arm: (built: Built) => {
        built.emit({ kind: "bound", sessionId: identity, tabId, generation });
      },
      message: /Unexpected/,
    },
    {
      failure: "binding read failure",
      buildOverrides: () => ({}),
      arm: (built: Built) => {
        vi.mocked(built.transport.readTarget).mockRejectedValue(new Error("read failed"));
        built.emit({ kind: "bound", sessionId, tabId, generation });
      },
      message: /failed/,
    },
  ])("should block editing when a tab stream is $failure", async ({ buildOverrides, arm, message }) => {
    rememberIdentity();
    const built = buildSession(buildOverrides());
    await awaitSubscription(built.transport);

    arm(built);
    await vi.waitFor(() => {
      expect(built.session.connecting()).toBe(false);
    });

    expect(built.session.available()).toBe(false);
    expect(built.session.opened()).toBe(false);
    expect(built.session.message()).toMatch(message);
  });

  async function startReloadBinding() {
    vi.useFakeTimers();
    rememberIdentity();
    const built = buildSession({}, { reloading: true });
    await vi.advanceTimersByTimeAsync(0);
    return { ...built, oldReceive: requireListener(vi.mocked(built.transport.subscribe).mock.calls[0]?.[2]) };
  }

  async function rebindAfterReload() {
    const built = await startReloadBinding();
    built.emit({ kind: "tab_blocked", alias: "Cosmin" });
    await vi.advanceTimersByTimeAsync(750);
    built.emit({ kind: "bound", sessionId, tabId, generation });
    await vi.advanceTimersByTimeAsync(0);
    return built;
  }

  async function contendTarget() {
    const built = await connect();
    vi.mocked(built.transport.select).mockResolvedValueOnce({ revision: "1", alias: "Mara", remainingMillis: 20_000 });
    await built.session.select(target);
    return built;
  }

  async function bindUntil(built: ReturnType<typeof buildSession>, started: Mock) {
    await vi.waitFor(() => {
      expect(built.transport.subscribe).toHaveBeenCalledOnce();
    });
    built.emit({ kind: "bound", sessionId, tabId, generation });
    await vi.waitUntil(() => started.mock.calls.length === 1);
  }

  function hangEstablishment(hang: (typeof hungStages)[number]["hang"], complete: (pending: Promise<void>) => Promise<void>) {
    const old = createDeferred();
    const mocks: EstablishmentMocks = {
      register: vi.fn<EditorSessionTransport["register"]>().mockResolvedValue(registered),
      sendHeartbeat: vi.fn<EditorSessionTransport["sendHeartbeat"]>().mockResolvedValue(registered),
      readTarget: vi.fn<EditorSessionTransport["readTarget"]>().mockResolvedValue({ revision: "0", grant: null }),
    };
    hang(mocks, () => complete(old.promise));
    rememberIdentity();
    return { built: buildSession(mocks), mocks, old };
  }

  async function selectShortGrant() {
    vi.useFakeTimers();
    const built = await connect();
    vi.mocked(built.transport.select).mockResolvedValue({ revision: "1", grant: { ...grant, remainingMillis: 1000 } });
    await built.session.select(target);
    return { ...built, revision: built.session.lossRevision() };
  }

  async function expireShortGrant() {
    const selected = await selectShortGrant();
    await vi.advanceTimersByTimeAsync(1000);
    return selected;
  }

  async function replaceDuringHeartbeat(complete: (pending: Promise<void>) => Promise<void>) {
    vi.useFakeTimers();
    const built = await connect();
    const old = createDeferred();
    const current = createDeferred();
    vi.mocked(built.transport.sendHeartbeat)
      .mockClear()
      .mockImplementationOnce(async () => {
        await complete(old.promise);
        return registered;
      });
    await vi.advanceTimersByTimeAsync(10_000);
    built.session.interrupt("offline");
    await rebind(built, identity);
    vi.mocked(built.transport.sendHeartbeat).mockImplementationOnce(async () => {
      await current.promise;
      return registered;
    });
    await vi.advanceTimersByTimeAsync(10_000);
    return { ...built, old, current };
  }

  async function recoverDuringTargetRead() {
    const built = await connect();
    const read = createDeferred();
    vi.mocked(built.transport.readTarget).mockImplementationOnce(async () => {
      await read.promise;
      return { revision: "0", grant: null };
    });
    const obsolete = [built.session.select(target), built.session.select({ kind: "cover", id: identity }), built.session.select(null)];
    await vi.waitUntil(() => built.session.targetPending());
    built.session.interrupt("offline");
    await rebind(built, identity);
    return { ...built, read, obsolete };
  }

  function buildUnreliableStorage() {
    return {
      getItem: vi
        .fn()
        .mockImplementationOnce(() => {
          throw new Error("storage unavailable");
        })
        .mockReturnValue(null),
      setItem: vi.fn().mockImplementationOnce(() => {
        throw new Error("cannot remember identification");
      }),
    };
  }

  async function openSecondTab() {
    vi.useFakeTimers();
    rememberIdentity();
    const built = buildSession();
    await awaitSubscription(built.transport);
    return built;
  }

  async function keepSecondTabBlocked() {
    const built = await openSecondTab();
    built.emit({ kind: "tab_blocked", alias: "Cosmin" });
    await vi.advanceTimersByTimeAsync(750);
    built.emit({ kind: "tab_blocked", alias: "Cosmin" });
    await vi.advanceTimersByTimeAsync(31_000);
    return built;
  }

  async function contendWithLostSelectionAcknowledgement() {
    const built = await contendTarget();
    vi.mocked(built.transport.select).mockRejectedValueOnce(new Error("lost acknowledgement"));
    return built;
  }

  async function loseReleaseAcknowledgement() {
    const built = await connect();
    await built.session.select(target);
    vi.mocked(built.transport.readTarget).mockResolvedValueOnce({ revision: "1", grant }).mockResolvedValue({ revision: "2", grant: null });
    vi.mocked(built.transport.release).mockRejectedValue(new Error("lost release acknowledgement"));
    return built;
  }

  async function hangHeartbeats() {
    vi.useFakeTimers();
    const built = await connect();
    vi.mocked(built.transport.sendHeartbeat)
      .mockClear()
      .mockImplementation(() => new Promise(() => undefined));
    return built;
  }

  async function holdOwnershipRead() {
    const built = await connect();
    const read = createDeferred();
    vi.mocked(built.transport.readTarget).mockImplementationOnce(async () => {
      await read.promise;
      return { revision: "0", grant: null };
    });
    return { ...built, read };
  }

  async function bindClosingStream() {
    const stream = createDeferred();
    rememberIdentity();
    const built = buildSession({ subscribe: vi.fn().mockReturnValue(stream.promise) });
    await awaitSubscription(built.transport);
    requireListener(vi.mocked(built.transport.subscribe).mock.calls[0]?.[2])({ kind: "bound", sessionId, tabId, generation });
    await awaitAvailable(built.session);
    return { ...built, stream };
  }

  function buildLateRegistration(complete: (pending: Promise<void>) => Promise<void>) {
    return {
      buildOverrides: (pending: Promise<void>): Partial<EditorSessionTransport> => ({
        register: vi.fn().mockImplementation(async () => {
          await complete(pending);
          return registered;
        }),
      }),
      arm: () => Promise.resolve(noChange),
    };
  }

  function buildLateBindingRead(complete: (pending: Promise<void>) => Promise<void>) {
    return {
      buildOverrides: () => ({}),
      arm: async (built: Built, pending: Promise<void>) => {
        await awaitSubscription(built.transport);
        vi.mocked(built.transport.readTarget).mockImplementationOnce(async () => {
          await complete(pending);
          return { revision: "0", grant: null };
        });
        built.emit({ kind: "bound", sessionId, tabId, generation });
        await vi.waitUntil(() => vi.mocked(built.transport.readTarget).mock.calls.length > 0);
        return noChange;
      },
    };
  }

  async function bindForChange(built: Built) {
    await awaitSubscription(built.transport);
    built.emit({ kind: "bound", sessionId, tabId, generation });
    await awaitAvailable(built.session);
  }
});

function buildSession(
  overrides: Partial<EditorSessionTransport> = {},
  {
    storage = localStorage,
    createTabId = () => tabId,
    reloading = false,
  }: { readonly storage?: Pick<Storage, "getItem" | "setItem">; readonly createTabId?: () => string; readonly reloading?: boolean } = {},
) {
  let receive: (event: SessionEvent) => void = () => {
    throw new Error("Session stream was not started");
  };
  const transport: EditorSessionTransport = {
    register: vi.fn().mockResolvedValue(registered),
    subscribe: vi.fn<EditorSessionTransport["subscribe"]>((_session, _tab, listener, signal) => {
      receive = listener;
      return new Promise<void>((resolve) => {
        signal.addEventListener(
          "abort",
          () => {
            resolve();
          },
          { once: true },
        );
      });
    }),
    sendHeartbeat: vi.fn().mockResolvedValue(registered),
    readTarget: vi.fn().mockResolvedValue({ revision: "0", grant: null }),
    select: vi.fn().mockResolvedValue({ revision: "1", grant }),
    renew: vi.fn().mockResolvedValue(grant),
    release: vi.fn().mockResolvedValue({ revision: "2" }),
    unbind: vi.fn().mockResolvedValue(undefined),
    rename: vi.fn().mockResolvedValue({ ...registered, alias: "Mara" }),
    ...overrides,
  };
  const session = createRoot((dispose) => {
    disposals.push(dispose);
    return createEditorSession(transport, storage, createTabId, identity, reloading);
  });
  return {
    session,
    transport,
    emit: (event: SessionEvent) => {
      receive(event);
    },
  };
}

async function connect() {
  localStorage.setItem(storageKey, JSON.stringify({ editorId: identity, alias: "Cosmin", sessionId }));
  const built = buildSession();
  await vi.waitFor(() => {
    expect(built.transport.subscribe).toHaveBeenCalled();
  });
  built.emit({ kind: "bound", sessionId, tabId, generation });
  await vi.waitFor(() => {
    expect(built.session.available()).toBe(true);
  });
  return built;
}

function rememberIdentity(editorId = identity) {
  localStorage.setItem(storageKey, JSON.stringify({ editorId, alias: "Cosmin", sessionId }));
}

function disposeSessions() {
  for (const dispose of disposals.splice(0)) dispose();
}

function createDeferred<T = void>() {
  let resolve!: (value: T) => void;
  let reject!: (failure: Error) => void;
  const promise = new Promise<T>((finish, fail) => {
    resolve = finish;
    reject = fail;
  });
  return { promise, resolve, reject };
}

function requireListener(listener: ((event: SessionEvent) => void) | undefined) {
  if (listener === undefined) throw new Error("Missing subscription");
  return listener;
}

async function awaitSubscription(transport: EditorSessionTransport) {
  await vi.waitFor(() => {
    expect(transport.subscribe).toHaveBeenCalled();
  });
}

async function awaitAvailable(session: ReturnType<typeof buildSession>["session"]) {
  await vi.waitFor(() => {
    expect(session.available()).toBe(true);
  });
}

async function rebind(built: ReturnType<typeof buildSession>, nextGeneration = generation) {
  await built.session.reconnect();
  built.emit({ kind: "bound", sessionId, tabId, generation: nextGeneration });
  await awaitAvailable(built.session);
}
