import { createRoot } from "solid-js";
import { afterEach, describe, expect, it, vi } from "vitest";
import {
  createEditorSession,
  EditorSessionError,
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

function buildSession(
  overrides: Partial<EditorSessionTransport> = {},
  storage: Pick<Storage, "getItem" | "setItem"> = localStorage,
  identityFactory: () => string = () => tabId,
  reloading = false,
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
    heartbeat: vi.fn().mockResolvedValue(registered),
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
    return createEditorSession(transport, storage, identityFactory, identity, reloading);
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

describe("browser editing session", () => {
  it("should persist a renamed alias without replacing connection, grant or request lifetime", async () => {
    const { session, transport } = await connect();
    await session.select(target);
    const headers = session.headers();
    const lifetime = session.requestSignal();
    await expect(session.rename(" ")).rejects.toThrow("Enter a name");
    await session.rename(" Mara ");
    expect(transport.rename).toHaveBeenCalledExactlyOnceWith({ sessionId, tabId, generation }, "Mara", lifetime);
    expect(session.alias()).toBe("Mara");
    expect(session.headers()).toEqual(headers);
    expect(session.requestSignal()).toBe(lifetime);
    expect(JSON.parse(localStorage.getItem(storageKey) ?? "")).toEqual({ editorId: identity, alias: "Mara", sessionId });
    session.interrupt();
    await expect(session.rename("Cosmin")).rejects.toThrow("Reconnect");
  });

  it.each(["disconnect", "dispose"] as const)("should reject late alias acknowledgement after %s", async (loss) => {
    const { session, transport } = await connect();
    let finish!: (value: typeof registered) => void;
    vi.mocked(transport.rename).mockReturnValue(
      new Promise((resolve) => {
        finish = resolve;
      }),
    );
    const renaming = session.rename("Mara");
    if (loss === "disconnect") session.interrupt();
    else for (const dispose of disposals.splice(0)) dispose();
    finish({ ...registered, alias: "Mara" });
    await expect(renaming).rejects.toThrow("connection changed");
    expect(session.alias()).toBe("Cosmin");
  });

  it("should preserve the remembered alias and block application access on an unconfirmed name change", async () => {
    const { session, transport } = await connect();
    vi.mocked(transport.rename).mockRejectedValue(new Error("Backend unavailable"));
    await expect(session.rename("Mara")).rejects.toThrow("Backend unavailable");
    expect(session.available()).toBe(false);
    expect(session.alias()).toBe("Cosmin");
  });

  it("should retain an existing profile identity when renaming after identity-storage migration", async () => {
    localStorage.setItem(storageKey, JSON.stringify({ editorId: generation, alias: "Cosmin", sessionId }));
    const { session, transport, emit } = buildSession({
      register: vi.fn().mockResolvedValue({ ...registered, ownerId: generation }),
      rename: vi.fn().mockResolvedValue({ ...registered, ownerId: generation, alias: "Mara" }),
    });
    await vi.waitFor(() => {
      expect(transport.subscribe).toHaveBeenCalled();
    });
    emit({ kind: "bound", sessionId, tabId, generation });
    await vi.waitFor(() => {
      expect(session.available()).toBe(true);
    });

    await session.rename("Mara");

    expect(JSON.parse(localStorage.getItem(storageKey) ?? "")).toEqual({ editorId: generation, alias: "Mara", sessionId });
  });
  it("should retry a reload binding without declaring a duplicate and fence obsolete ownership events", async () => {
    vi.useFakeTimers();
    localStorage.setItem(storageKey, JSON.stringify({ editorId: identity, alias: "Cosmin", sessionId }));
    const built = buildSession({}, localStorage, () => tabId, true);
    await vi.advanceTimersByTimeAsync(0);
    const oldReceive = vi.mocked(built.transport.subscribe).mock.calls[0]?.[2];
    built.emit({ kind: "tab_blocked", alias: "Cosmin" });
    expect(built.session.blocked()).toBe(false);
    expect(built.session.connecting()).toBe(true);

    await vi.advanceTimersByTimeAsync(750);
    expect(built.transport.subscribe).toHaveBeenCalledTimes(2);
    built.emit({ kind: "bound", sessionId, tabId, generation });
    await vi.advanceTimersByTimeAsync(0);
    expect(built.session.available()).toBe(true);
    oldReceive?.({ kind: "ownership_changed" });
    expect(built.session.ownershipRevision()).toBe(0);
    built.emit({ kind: "ownership_changed" });
    expect(built.session.ownershipRevision()).toBe(1);
  });

  it.each(["active", "interrupted", "disposed"] as const)(
    "should release the exact %s binding without discarding remembered identity or reporting a failed release",
    async (state) => {
      const { session, transport } = await connect();
      vi.mocked(transport.unbind).mockRejectedValue(new Error("Departure rejected"));
      if (state === "interrupted") session.interrupt();
      if (state === "disposed") for (const dispose of disposals.splice(0)) dispose();
      else window.dispatchEvent(new Event("pagehide"));
      expect(session.available()).toBe(false);
      expect(transport.unbind).toHaveBeenCalledExactlyOnceWith({ sessionId, tabId, generation });
      expect(JSON.parse(localStorage.getItem(storageKey) ?? "")).toEqual({ editorId: identity, alias: "Cosmin", sessionId });
    },
  );

  it("should release a tab binding even when departure precedes its confirmation", async () => {
    let finish!: (value: typeof registered) => void;
    const transport = {
      heartbeat: vi.fn().mockReturnValue(
        new Promise((resolve) => {
          finish = resolve;
        }),
      ),
    };
    const built = buildSession(transport);
    await vi.waitFor(() => {
      expect(built.transport.subscribe).toHaveBeenCalled();
    });
    built.emit({ kind: "bound", sessionId, tabId, generation });

    window.dispatchEvent(new Event("pagehide"));
    finish(registered);

    expect(built.transport.unbind).toHaveBeenCalledExactlyOnceWith({ sessionId, tabId, generation });
    expect(built.session.available()).toBe(false);
  });

  it("should expose contention only for its target and clear it after acquisition", async () => {
    const { session, transport } = await connect();
    expect(session.owner(target)).toBeUndefined();
    vi.mocked(transport.select).mockResolvedValueOnce({ revision: "1", alias: "Mara", remainingMillis: 20_000 });
    await session.select(target);
    expect(session.owner(target)).toBe("Mara");
    expect(session.owner({ kind: "cover", id: identity })).toBeUndefined();
    await session.select(target, true);
    expect(session.owner(target)).toBeUndefined();
  });

  it.each([
    { stage: "registration", outcome: "success" },
    { stage: "registration", outcome: "failure" },
    { stage: "binding heartbeat", outcome: "success" },
    { stage: "binding heartbeat", outcome: "failure" },
    { stage: "binding read", outcome: "success" },
    { stage: "binding read", outcome: "failure" },
  ])("should supersede hung $stage and isolate its late $outcome", async ({ stage, outcome }) => {
    let finish!: () => void;
    const pending = new Promise<void>((resolve) => {
      finish = resolve;
    });
    const register = vi.fn<EditorSessionTransport["register"]>().mockResolvedValue(registered);
    const heartbeat = vi.fn<EditorSessionTransport["heartbeat"]>().mockResolvedValue(registered);
    const readTarget = vi.fn<EditorSessionTransport["readTarget"]>().mockResolvedValue({ revision: "0", grant: null });
    const completeOld = async () => {
      await pending;
      if (outcome === "failure") throw new Error("Old establishment failed");
    };
    if (stage === "registration")
      register.mockImplementationOnce(async () => {
        await completeOld();
        return registered;
      });
    if (stage === "binding heartbeat")
      heartbeat.mockImplementationOnce(async () => {
        await completeOld();
        return registered;
      });
    if (stage === "binding read")
      readTarget.mockImplementationOnce(async () => {
        await completeOld();
        return { revision: "0", grant: null };
      });
    localStorage.setItem(storageKey, JSON.stringify({ editorId: identity, alias: "Cosmin", sessionId }));
    const built = buildSession({ register, heartbeat, readTarget });
    if (stage !== "registration") {
      await vi.waitFor(() => {
        expect(built.transport.subscribe).toHaveBeenCalledOnce();
      });
      built.emit({ kind: "bound", sessionId, tabId, generation });
      await vi.waitFor(() => {
        expect(stage === "binding read" ? readTarget : heartbeat).toHaveBeenCalledOnce();
      });
    }

    expect(built.session.connecting()).toBe(true);
    const maybeOldSignal =
      stage === "registration"
        ? register.mock.calls[0]?.[3]
        : stage === "binding read"
          ? readTarget.mock.calls[0]?.[1]
          : heartbeat.mock.calls[0]?.[1];
    await built.session.reconnect();
    expect(maybeOldSignal?.aborted).toBe(true);
    await vi.waitFor(() => {
      expect(built.transport.subscribe).toHaveBeenCalledTimes(stage === "registration" ? 1 : 2);
    });
    built.emit({ kind: "bound", sessionId, tabId, generation: identity });
    await vi.waitFor(() => {
      expect(built.session.available()).toBe(true);
    });
    finish();
    await pending;
    await Promise.resolve();

    expect(built.session.headers()["X-Editor-Generation"]).toBe(identity);
    expect(built.session.connecting()).toBe(false);
  });

  it("should cancel request lifetimes on target-only expiry and session loss without confusing the two leases", async () => {
    vi.useFakeTimers();
    const { session, transport } = await connect();
    vi.mocked(transport.select).mockResolvedValue({ revision: "1", grant: { ...grant, remainingMillis: 1000 } });
    await session.select(target);
    const revision = session.lossRevision();
    const granted = session.requestSignal();
    await vi.advanceTimersByTimeAsync(1000);
    expect(granted.aborted).toBe(true);
    expect(session.available()).toBe(true);
    expect(session.lossRevision()).toBe(revision + 1);
    const live = session.requestSignal();
    expect(live.aborted).toBe(false);
    session.interrupt();
    expect(live.aborted).toBe(true);
    expect(session.requestSignal().aborted).toBe(false);
    expect(session.available()).toBe(false);
    expect(session.lossRevision()).toBe(revision + 2);
  });

  it("should reuse identification already remembered by another first-run tab", async () => {
    localStorage.setItem(storageKey, JSON.stringify({ editorId: identity, alias: "Cosmin", sessionId }));
    const { session, transport } = buildSession();
    await vi.waitFor(() => {
      expect(transport.register).toHaveBeenCalled();
    });

    expect(transport.register).toHaveBeenCalledExactlyOnceWith(identity, "Cosmin", sessionId, expect.any(AbortSignal));
    expect(session.alias()).toBe("Cosmin");
  });

  it("should reject a binding whose authoritative confirmation arrived after its lease elapsed", async () => {
    vi.useFakeTimers();
    localStorage.setItem(storageKey, JSON.stringify({ editorId: identity, alias: "Cosmin", sessionId }));
    const built = buildSession({
      readTarget: vi.fn().mockImplementation(() => {
        vi.setSystemTime(Date.now() + 30_001);
        return Promise.resolve({ revision: "0", grant: null });
      }),
    });
    await vi.waitFor(() => {
      expect(built.transport.subscribe).toHaveBeenCalled();
    });
    built.emit({ kind: "bound", sessionId, tabId, generation });
    await vi.waitFor(() => {
      expect(built.session.connecting()).toBe(false);
    });
    expect(built.session.available()).toBe(false);
  });

  it.each(["accepted", "rejected"] as const)(
    "should keep replacement heartbeat progress independent of a late %s old connection",
    async (outcome) => {
      vi.useFakeTimers();
      const { session, transport, emit } = await connect();
      let finishOld!: () => void;
      const old = new Promise<void>((resolve) => {
        finishOld = resolve;
      });
      vi.mocked(transport.heartbeat)
        .mockClear()
        .mockImplementationOnce(async () => {
          await old;
          if (outcome === "rejected") throw new Error("old connection rejected");
          return registered;
        });
      await vi.advanceTimersByTimeAsync(10_000);
      emit({ kind: "keepalive" });
      session.interrupt();
      await session.reconnect();
      emit({ kind: "bound", sessionId, tabId, generation: identity });
      await vi.waitFor(() => {
        expect(session.available()).toBe(true);
      });
      let finishCurrent!: () => void;
      const current = new Promise<void>((resolve) => {
        finishCurrent = resolve;
      });
      vi.mocked(transport.heartbeat).mockImplementationOnce(async () => {
        await current;
        return registered;
      });
      await vi.advanceTimersByTimeAsync(10_000);
      emit({ kind: "keepalive" });
      finishOld();
      await vi.advanceTimersByTimeAsync(10_000);
      emit({ kind: "keepalive" });
      await vi.advanceTimersByTimeAsync(0);
      expect(transport.heartbeat).toHaveBeenCalledTimes(3);
      finishCurrent();
      await vi.advanceTimersByTimeAsync(0);
      expect(session.available()).toBe(true);
      expect(session.headers()["X-Editor-Generation"]).toBe(identity);
    },
  );

  it("should recover a new connection without waiting for an obsolete target read", async () => {
    const { session, transport, emit } = await connect();
    let finish!: () => void;
    const pending = new Promise<void>((resolve) => {
      finish = resolve;
    });
    vi.mocked(transport.readTarget).mockImplementationOnce(async () => {
      await pending;
      return { revision: "0", grant: null };
    });
    const oldSelection = session.select(target);
    const obsoleteDestination = session.select({ kind: "cover", id: identity });
    const obsoleteRelease = session.select(null);
    await vi.waitFor(() => {
      expect(session.targetPending()).toBe(true);
    });
    session.interrupt();
    await session.reconnect();
    emit({ kind: "bound", sessionId, tabId, generation: identity });
    await vi.waitFor(() => {
      expect(session.available()).toBe(true);
    });
    expect(await session.select(target, true)).toBe(true);
    finish();
    expect(await oldSelection).toBe(false);
    expect(await obsoleteDestination).toBe(false);
    expect(await obsoleteRelease).toBe(false);
    expect(transport.select).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ generation: identity }), "0", target);
    expect(transport.release).not.toHaveBeenCalled();
    expect(session.targetReason(target)).toBeUndefined();
  });

  it("should ignore a rejected stream after its document is disposed", async () => {
    let reject!: (failure: Error) => void;
    const pending = new Promise<void>((_resolve, fail) => {
      reject = fail;
    });
    localStorage.setItem(storageKey, JSON.stringify({ editorId: identity, alias: "Cosmin", sessionId }));
    const built = buildSession({ subscribe: vi.fn().mockReturnValue(pending) });
    await vi.waitFor(() => {
      expect(built.transport.subscribe).toHaveBeenCalled();
    });
    const dispose = disposals.pop();
    if (dispose === undefined) throw new Error("Missing scope");
    dispose();
    reject(new Error("late stream failure"));
    await Promise.resolve();
    expect(built.session.available()).toBe(false);
    expect(() => built.session.headers()).toThrow();
  });

  it.each([
    { destination: target, same: true },
    { destination: { kind: "spread" as const, id: tabId }, same: false },
    { destination: { kind: "cover" as const, id: identity }, same: false },
  ])("should compare target identity and kind for $destination", ({ destination, same }) => {
    expect(isSameTarget(target, destination)).toBe(same);
  });

  it.each([
    null,
    {},
    { editorId: 1, alias: "Mara" },
    { editorId: identity, alias: 1 },
    { editorId: identity, alias: " " },
    { editorId: identity, alias: "Mara", sessionId: 1 },
  ])("should reject invalid remembered identity %s without opening the application", (value) => {
    localStorage.setItem(storageKey, JSON.stringify(value));
    const { session, transport } = buildSession();
    expect(session.opened()).toBe(false);
    expect(transport.register).not.toHaveBeenCalled();
  });

  it("should refuse to start without a tab identity and permit retries after storage failures", async () => {
    const storage = {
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
    const { session } = buildSession({}, storage);
    expect(session.connecting()).toBe(false);
    await session.reconnect();
    expect(storage.setItem).toHaveBeenCalledOnce();
    expect(session.connecting()).toBe(false);
    await session.reconnect();
    expect(session.alias()).toBe("Cosmin");
    expect(session.connecting()).toBe(true);
    expect(() =>
      buildSession({}, localStorage, () => {
        throw new Error("random source unavailable");
      }),
    ).toThrow("random source unavailable");
  });

  it.each([new EditorSessionError("credential_required", "Credential required"), "network unavailable"])(
    "should retain registration failure %s without inventing a session",
    async (failure) => {
      localStorage.setItem(storageKey, JSON.stringify({ editorId: identity, alias: "Cosmin" }));
      const { session, transport } = buildSession({ register: vi.fn().mockRejectedValue(failure) });
      await vi.waitFor(() => {
        expect(session.connecting()).toBe(false);
      });
      expect(session.opened()).toBe(false);
      expect(transport.subscribe).not.toHaveBeenCalled();
    },
  );

  it("should automatically remember a playful alias and bind before opening the application", async () => {
    const { session, transport, emit } = buildSession();

    expect(session.opened()).toBe(false);
    await vi.waitFor(() => {
      expect(transport.subscribe).toHaveBeenCalled();
    });
    expect(transport.register).toHaveBeenCalledWith(identity, "Nasty rabbit", undefined, expect.any(AbortSignal));
    expect(session.opened()).toBe(false);
    emit({ kind: "bound", sessionId, tabId, generation });

    await vi.waitFor(() => {
      expect(session.opened()).toBe(true);
    });
    expect(JSON.parse(localStorage.getItem(storageKey) ?? "")).toEqual({ editorId: identity, alias: "Cosmin", sessionId });
    expect(session.headers()).toEqual({
      "X-Editor-Session": sessionId,
      "X-Editor-Tab": tabId,
      "X-Editor-Generation": generation,
    });
  });

  it("should block the entire application in a second tab without discarding the remembered identity", async () => {
    vi.useFakeTimers();
    localStorage.setItem(storageKey, JSON.stringify({ editorId: identity, alias: "Cosmin", sessionId }));
    const { session, transport, emit } = buildSession();
    await vi.waitFor(() => {
      expect(transport.subscribe).toHaveBeenCalled();
    });

    emit({ kind: "tab_blocked", alias: "Cosmin" });

    expect(session.opened()).toBe(false);
    expect(session.available()).toBe(false);
    expect(() => session.headers()).toThrow();
    expect(JSON.parse(localStorage.getItem(storageKey) ?? "")).toEqual({ editorId: identity, alias: "Cosmin", sessionId });

    await vi.advanceTimersByTimeAsync(750);
    expect(transport.subscribe).toHaveBeenCalledTimes(2);
    emit({ kind: "tab_blocked", alias: "Cosmin" });
    await vi.advanceTimersByTimeAsync(31_000);
    expect(transport.subscribe).toHaveBeenCalledTimes(3);
    expect(session.available()).toBe(false);
    emit({ kind: "bound", sessionId, tabId, generation });
    await vi.advanceTimersByTimeAsync(0);
    expect(session.available()).toBe(true);
    expect(session.blocked()).toBe(false);
  });

  it("should acquire one target, release it for Reader and retain the independent session", async () => {
    const { session, transport } = await connect();
    const revision = session.lossRevision();

    await session.select(target);

    expect(transport.select).toHaveBeenCalledWith(expect.anything(), "0", target);
    expect(session.targetReason(target)).toBeUndefined();
    expect(session.headers()["X-Editor-Grant"]).toBe(grant.grantId);
    vi.mocked(transport.readTarget).mockResolvedValue({ revision: "1", grant });
    await session.select(null);
    expect(transport.release).toHaveBeenCalledWith(expect.anything(), "1", grant.grantId);
    expect(session.available()).toBe(true);
    expect(session.headers()["X-Editor-Grant"]).toBeUndefined();
    expect(session.lossRevision()).toBe(revision);
  });

  it("should renew the session and target on the first stream keepalive after ten seconds and block immediately on connection loss", async () => {
    vi.useFakeTimers();
    const { session, transport, emit } = await connect();
    await session.select(target);
    vi.mocked(transport.heartbeat).mockClear();
    let finishRead!: () => void;
    const reading = new Promise<void>((resolve) => {
      finishRead = resolve;
    });
    vi.mocked(transport.readTarget).mockImplementationOnce(async () => {
      await reading;
      return { revision: "1", grant };
    });
    const confirming = session.select(target);

    await vi.advanceTimersByTimeAsync(10_000);
    emit({ kind: "keepalive" });
    await vi.advanceTimersByTimeAsync(0);
    expect(transport.heartbeat).not.toHaveBeenCalled();
    finishRead();
    await confirming;
    emit({ kind: "keepalive" });
    emit({ kind: "keepalive" });
    await vi.advanceTimersByTimeAsync(0);
    expect(transport.heartbeat).toHaveBeenCalledOnce();
    expect(transport.renew).toHaveBeenCalledWith(expect.anything(), grant.grantId);
    emit({ kind: "session_lost" });

    expect(session.available()).toBe(false);
    expect(session.opened()).toBe(true);
    expect(session.targetReason(target)).toMatch(/lost|unconfirmed/i);
    expect(() => session.headers()).toThrow();
  });

  it("should show contention, retry explicitly and reconcile a lost selection acknowledgement without replaying it", async () => {
    const { session, transport, emit } = await connect();
    vi.mocked(transport.select).mockResolvedValueOnce({ revision: "1", alias: "Mara", remainingMillis: 20_000 });
    await session.select(target);
    expect(session.targetReason(target)).toMatch(/Mara/);
    expect(session.headers()["X-Editor-Grant"]).toBeUndefined();
    await session.select(target);
    expect(transport.select).toHaveBeenCalledOnce();
    expect(session.targetReason(target)).toMatch(/Mara/);
    vi.mocked(transport.select).mockRejectedValueOnce(new Error("lost acknowledgement"));
    expect(await session.select(target, true)).toBe(false);
    expect(session.available()).toBe(false);
    vi.mocked(transport.readTarget).mockResolvedValue({ revision: "2", grant });
    await session.reconnect();
    emit({ kind: "bound", sessionId, tabId, generation });
    await vi.waitFor(() => {
      expect(session.available()).toBe(true);
    });
    await session.select(target, true);
    expect(session.targetReason(target)).toBeUndefined();
    expect(transport.select).toHaveBeenCalledTimes(2);
    expect(session.targetReason({ kind: "cover", id: identity })).toMatch(/view only/i);
  });

  it("should block an unconfirmed former grant without automatically reacquiring the same target", async () => {
    const { session } = await connect();
    await session.select(target);

    expect(await session.select(target)).toBe(false);
    expect(session.headers()["X-Editor-Grant"]).toBeUndefined();
    expect(session.targetReason(target)).toMatch(/view only/i);
  });

  it("should request the same target automatically after reconnecting without its former grant", async () => {
    const { session, emit, transport } = await connect();
    await session.select(target);
    session.interrupt();
    await session.reconnect();
    emit({ kind: "bound", sessionId, tabId, generation });
    await vi.waitFor(() => {
      expect(session.available()).toBe(true);
    });

    expect(await session.select(target)).toBe(true);
    expect(transport.select).toHaveBeenCalledTimes(2);
    expect(session.targetReason(target)).toBeUndefined();
  });

  it("should reconcile lost release acknowledgements using current ownership rather than repeat an obsolete release", async () => {
    const { session, transport, emit } = await connect();
    await session.select(target);
    vi.mocked(transport.readTarget).mockResolvedValueOnce({ revision: "1", grant }).mockResolvedValue({ revision: "2", grant: null });
    vi.mocked(transport.release).mockRejectedValue(new Error("lost release acknowledgement"));

    expect(await session.select(null)).toBe(false);
    expect(session.available()).toBe(false);
    await session.reconnect();
    emit({ kind: "bound", sessionId, tabId, generation });
    await vi.waitFor(() => {
      expect(session.available()).toBe(true);
    });
    expect(await session.select(null)).toBe(true);
    expect(transport.release).toHaveBeenCalledOnce();
    expect(session.available()).toBe(true);
  });

  it("should keep session heartbeat independent when no target is held and expire a hung heartbeat without extending authority", async () => {
    vi.useFakeTimers();
    const { session, transport, emit } = await connect();
    vi.mocked(transport.heartbeat)
      .mockClear()
      .mockImplementation(() => new Promise(() => undefined));
    await vi.advanceTimersByTimeAsync(10_000);
    emit({ kind: "keepalive" });
    await vi.advanceTimersByTimeAsync(0);
    expect(transport.heartbeat).toHaveBeenCalledOnce();
    await vi.advanceTimersByTimeAsync(10_000);
    emit({ kind: "keepalive" });
    await vi.advanceTimersByTimeAsync(0);
    expect(transport.heartbeat).toHaveBeenCalledOnce();
    expect(transport.renew).not.toHaveBeenCalled();
    await vi.advanceTimersByTimeAsync(10_000);
    expect(session.available()).toBe(false);
  });

  it("should preserve a still-live session when its independent target deadline expires", async () => {
    vi.useFakeTimers();
    const { session, transport } = await connect();
    vi.mocked(transport.select).mockResolvedValue({ revision: "1", grant: { ...grant, remainingMillis: 1000 } });
    await session.select(target);
    await vi.advanceTimersByTimeAsync(1000);
    expect(session.available()).toBe(true);
    expect(session.targetReason(target)).toMatch(/expired/);
    expect(session.headers()["X-Editor-Grant"]).toBeUndefined();
    await session.select(target);
    expect(transport.select).toHaveBeenCalledOnce();
  });

  it.each(["session", "target"] as const)("should reject elapsed %s authority even before a throttled browser timer runs", async (lease) => {
    vi.useFakeTimers();
    const { session, transport } = await connect();
    if (lease === "target") vi.mocked(transport.select).mockResolvedValue({ revision: "1", grant: { ...grant, remainingMillis: 1000 } });
    await session.select(target);
    if (lease === "session") {
      vi.setSystemTime(Date.now() + 30_001);
      expect(() => session.headers()).toThrow(/reconnects/);
      expect(session.available()).toBe(false);
    } else {
      vi.setSystemTime(Date.now() + 1001);
      expect(session.headers()["X-Editor-Grant"]).toBeUndefined();
      expect(session.available()).toBe(true);
    }
  });

  it("should read and resume a still-live grant after reload without acquiring a new grant", async () => {
    localStorage.setItem(storageKey, JSON.stringify({ editorId: identity, alias: "Cosmin", sessionId }));
    const { session, transport, emit } = buildSession({ readTarget: vi.fn().mockResolvedValue({ revision: "5", grant }) });
    await vi.waitFor(() => {
      expect(transport.subscribe).toHaveBeenCalled();
    });
    emit({ kind: "bound", sessionId, tabId, generation });
    await vi.waitFor(() => {
      expect(session.available()).toBe(true);
    });

    await session.select(target);
    expect(transport.select).not.toHaveBeenCalled();
    expect(session.headers()["X-Editor-Grant"]).toBe(grant.grantId);
  });

  it("should fence a pending ownership read when the document disconnects and keep retries serialized", async () => {
    const { session, transport } = await connect();
    let finish!: () => void;
    const pending = new Promise<void>((resolve) => {
      finish = resolve;
    });
    vi.mocked(transport.readTarget).mockImplementationOnce(async () => {
      await pending;
      return { revision: "0", grant: null };
    });
    const selecting = session.select(target);
    await vi.waitFor(() => {
      expect(session.targetPending()).toBe(true);
    });
    expect(session.targetReason(target)).toMatch(/confirming/i);
    session.interrupt();
    finish();

    expect(await selecting).toBe(false);
    expect(transport.select).not.toHaveBeenCalled();
  });

  it.each(["accepted", "rejected"] as const)("should ignore a late %s old-grant renewal after another target is acquired", async (outcome) => {
    vi.useFakeTimers();
    const { session, transport, emit } = await connect();
    await session.select(target);
    let finish!: () => void;
    const pending = new Promise<void>((resolve) => {
      finish = resolve;
    });
    vi.mocked(transport.renew).mockImplementationOnce(async () => {
      await pending;
      if (outcome === "rejected") throw new Error("old grant rejected");
      return grant;
    });
    await vi.advanceTimersByTimeAsync(10_000);
    emit({ kind: "keepalive" });
    await vi.advanceTimersByTimeAsync(0);
    const destination = { kind: "cover", id: identity } as const;
    const replacement = { ...grant, target: destination, grantId: generation };
    vi.mocked(transport.select).mockResolvedValue({ revision: "2", grant: replacement });
    vi.mocked(transport.readTarget).mockResolvedValue({ revision: "1", grant });
    await session.select(destination);
    finish();
    await vi.advanceTimersByTimeAsync(0);
    expect(session.headers()["X-Editor-Grant"]).toBe(generation);
    expect(session.available()).toBe(true);
  });

  it("should ignore terminal callbacks and late rejected mutations from a disposed stream", async () => {
    const { session, transport } = await connect();
    let reject!: (failure: Error) => void;
    const pending = new Promise<never>((_resolve, fail) => {
      reject = fail;
    });
    vi.mocked(transport.select).mockReturnValueOnce(pending);
    const selecting = session.select(target);
    await vi.waitFor(() => {
      expect(transport.select).toHaveBeenCalled();
    });
    const receive = vi.mocked(transport.subscribe).mock.calls[0]?.[2];
    if (receive === undefined) throw new Error("Missing subscription");
    const dispose = disposals.pop();
    if (dispose === undefined) throw new Error("Missing scope");
    dispose();
    receive({ kind: "session_lost" });
    reject(new Error("late rejection"));
    expect(await selecting).toBe(false);
    await session.reconnect();
    expect(transport.subscribe).toHaveBeenCalledOnce();
  });

  it("should recover the same grant automatically after its HTTP body closes and pause recovery while the page is away", async () => {
    vi.useFakeTimers();
    let finish!: () => void;
    const pending = new Promise<void>((resolve) => {
      finish = resolve;
    });
    localStorage.setItem(storageKey, JSON.stringify({ editorId: identity, alias: "Cosmin", sessionId }));
    const subscribe = vi
      .fn<EditorSessionTransport["subscribe"]>()
      .mockReturnValueOnce(pending)
      .mockReturnValue(new Promise(() => undefined));
    const { session, transport } = buildSession({ subscribe });
    await vi.advanceTimersByTimeAsync(0);
    subscribe.mock.calls[0]?.[2]({ kind: "bound", sessionId, tabId, generation });
    await vi.advanceTimersByTimeAsync(0);
    await session.select(target);
    vi.mocked(transport.register).mockRejectedValueOnce(new TypeError("Error in input stream"));

    finish();
    await vi.advanceTimersByTimeAsync(0);
    expect(session.available()).toBe(false);
    await vi.advanceTimersByTimeAsync(750);
    expect(transport.register).toHaveBeenCalledTimes(2);
    await vi.advanceTimersByTimeAsync(1500);
    expect(transport.register).toHaveBeenCalledTimes(3);
    vi.mocked(transport.readTarget).mockResolvedValue({ revision: "1", grant });
    subscribe.mock.calls[1]?.[2]({ kind: "bound", sessionId, tabId, generation: identity });
    await vi.advanceTimersByTimeAsync(0);
    expect(session.available()).toBe(true);
    expect(session.expired()).toBe(false);
    expect(session.headers()["X-Editor-Grant"]).toBe(grant.grantId);
    document.dispatchEvent(new Event("visibilitychange"));
    expect(transport.register).toHaveBeenCalledTimes(3);

    window.dispatchEvent(new Event("pagehide"));
    expect(subscribe.mock.calls[1]?.[3].aborted).toBe(true);
    const visibility = vi.spyOn(document, "visibilityState", "get").mockReturnValue("hidden");
    document.dispatchEvent(new Event("visibilitychange"));
    visibility.mockRestore();
    await vi.advanceTimersByTimeAsync(30_000);
    expect(transport.register).toHaveBeenCalledTimes(3);
    window.dispatchEvent(new Event("pageshow"));
    await vi.advanceTimersByTimeAsync(0);
    expect(transport.register).toHaveBeenCalledTimes(4);
  });

  it.each(["heartbeat", "renew"] as const)(
    "should immediately suspend editing after rejected %s and not renew expired authority",
    async (operation) => {
      vi.useFakeTimers();
      const { session, transport, emit } = await connect();
      await session.select(target);
      vi.mocked(transport[operation]).mockRejectedValue(new Error("authority rejected"));
      await vi.advanceTimersByTimeAsync(10_000);
      emit({ kind: "keepalive" });
      await vi.advanceTimersByTimeAsync(0);
      expect(session.available()).toBe(false);
    },
  );

  it("should suspend on offline, reconnect when back online, report a lapsed grant and fence the replaced stream generation", async () => {
    const { session, transport } = await connect();
    await session.select(target);
    const oldReceive = vi.mocked(transport.subscribe).mock.calls[0]?.[2];
    if (oldReceive === undefined) throw new Error("Missing first subscription");
    window.dispatchEvent(new Event("offline"));
    expect(session.available()).toBe(false);
    expect(await session.select(target)).toBe(false);
    vi.mocked(transport.readTarget).mockResolvedValue({ revision: "1", grant: { ...grant, remainingMillis: 0 } });
    window.dispatchEvent(new Event("online"));
    await vi.waitFor(() => {
      expect(transport.subscribe).toHaveBeenCalledTimes(2);
    });
    const receive = vi.mocked(transport.subscribe).mock.calls[1]?.[2];
    if (receive === undefined) throw new Error("Missing replacement subscription");
    oldReceive({ kind: "session_lost" });
    receive({ kind: "bound", sessionId, tabId, generation: identity });
    await vi.waitFor(() => {
      expect(session.available()).toBe(true);
    });
    oldReceive({ kind: "bound", sessionId, tabId, generation });
    expect(session.headers()["X-Editor-Generation"]).toBe(identity);
    expect(session.expired()).toBe(true);
    session.dismissExpiry();
    expect(session.expired()).toBe(false);
  });

  it.each(["registration", "registration failure", "binding", "binding read", "binding read failure", "selection", "release"] as const)(
    "should ignore late %s completion after its document is disposed",
    async (phase) => {
      let finish!: () => void;
      const pending = new Promise<void>((resolve) => {
        finish = resolve;
      });
      localStorage.setItem(storageKey, JSON.stringify({ editorId: identity, alias: "Cosmin", sessionId }));
      const built = buildSession(
        phase.startsWith("registration")
          ? {
              register: vi.fn().mockImplementation(async () => {
                await pending;
                if (phase === "registration failure") throw new Error("late registration failure");
                return registered;
              }),
            }
          : {},
      );
      if (!phase.startsWith("registration")) {
        await vi.waitFor(() => {
          expect(built.transport.subscribe).toHaveBeenCalled();
        });
        if (phase === "binding")
          vi.mocked(built.transport.heartbeat).mockImplementationOnce(async () => {
            await pending;
            return registered;
          });
        if (phase.startsWith("binding read"))
          vi.mocked(built.transport.readTarget).mockImplementationOnce(async () => {
            await pending;
            if (phase === "binding read failure") throw new Error("late binding read failure");
            return { revision: "0", grant: null };
          });
        built.emit({ kind: "bound", sessionId, tabId, generation });
        if (phase.startsWith("binding read"))
          await vi.waitFor(() => {
            expect(built.transport.readTarget).toHaveBeenCalled();
          });
        if (!phase.startsWith("binding"))
          await vi.waitFor(() => {
            expect(built.session.available()).toBe(true);
          });
      }
      if (phase === "selection")
        vi.mocked(built.transport.select).mockImplementationOnce(async () => {
          await pending;
          return { revision: "1", grant };
        });
      if (phase === "release") {
        vi.mocked(built.transport.readTarget).mockResolvedValue({ revision: "1", grant });
        vi.mocked(built.transport.release).mockImplementationOnce(async () => {
          await pending;
          return { revision: "2" };
        });
      }
      let changing: Promise<boolean> | undefined;
      if (phase === "selection" || phase === "release") {
        changing = built.session.select(phase === "selection" ? target : null);
        await vi.waitFor(() => {
          expect(phase === "selection" ? built.transport.select : built.transport.release).toHaveBeenCalled();
        });
      }
      const dispose = disposals.pop();
      if (dispose === undefined) throw new Error("Missing owned scope");
      dispose();
      finish();
      await changing;
      await Promise.resolve();
      expect(await built.session.select(target)).toBe(false);
    },
  );

  it.each(["closed", "failed", "wrong binding", "binding read failure"] as const)("should block editing when a tab stream is %s", async (failure) => {
    localStorage.setItem(storageKey, JSON.stringify({ editorId: identity, alias: "Cosmin", sessionId }));
    const subscribe =
      failure === "closed"
        ? vi.fn().mockResolvedValue(undefined)
        : failure === "failed"
          ? vi.fn().mockRejectedValue(new Error("stream failed"))
          : undefined;
    const built = buildSession(subscribe === undefined ? {} : { subscribe });
    await vi.waitFor(() => {
      expect(built.transport.subscribe).toHaveBeenCalled();
    });
    if (failure === "wrong binding") built.emit({ kind: "bound", sessionId: identity, tabId, generation });
    if (failure === "binding read failure") {
      vi.mocked(built.transport.readTarget).mockRejectedValue(new Error("read failed"));
      built.emit({ kind: "bound", sessionId, tabId, generation });
    }
    await vi.waitFor(() => {
      expect(built.session.connecting()).toBe(false);
    });
    expect(built.session.available()).toBe(false);
    expect(built.session.opened()).toBe(false);
  });
});
