import { batch, createSignal, onCleanup, untrack } from "solid-js";
import { suggestBrowserAlias } from "./BrowserIdentity";

export interface EditingTarget {
  readonly kind: "spread" | "cover";
  readonly id: string;
}

export interface EditorConnection {
  readonly sessionId: string;
  readonly tabId: string;
  readonly generation: string;
}

export interface TargetGrant {
  readonly target: EditingTarget;
  readonly grantId: string;
  readonly remainingMillis: number;
}

export interface TargetState {
  readonly revision: string;
  readonly grant: TargetGrant | null;
}

export interface RegisteredSession {
  readonly sessionId: string;
  readonly ownerId: string;
  readonly alias: string;
  readonly leaseSeconds: number;
  readonly heartbeatSeconds: number;
}

export type SessionEvent =
  | ({ readonly kind: "bound" } & EditorConnection)
  | { readonly kind: "tab_blocked"; readonly alias: string }
  | { readonly kind: "session_lost" }
  | { readonly kind: "ownership_changed" }
  | { readonly kind: "keepalive" };

export type TargetSelection = TargetState | { readonly revision: string; readonly alias: string; readonly remainingMillis: number };

export interface EditorSessionTransport {
  readonly register: (editorId: string, alias: string, maybeSessionId: string | undefined, maybeSignal?: AbortSignal) => Promise<RegisteredSession>;
  readonly subscribe: (sessionId: string, tabId: string, receive: (event: SessionEvent) => void, signal: AbortSignal) => Promise<void>;
  readonly heartbeat: (connection: EditorConnection, maybeSignal?: AbortSignal) => Promise<RegisteredSession>;
  readonly readTarget: (connection: EditorConnection, maybeSignal?: AbortSignal) => Promise<TargetState>;
  readonly select: (connection: EditorConnection, revision: string, target: EditingTarget) => Promise<TargetSelection>;
  readonly renew: (connection: EditorConnection, grantId: string) => Promise<TargetGrant>;
  readonly release: (connection: EditorConnection, revision: string, grantId: string) => Promise<{ readonly revision: string }>;
  readonly unbind: (connection: EditorConnection) => Promise<void>;
  readonly rename: (connection: EditorConnection, alias: string, signal: AbortSignal) => Promise<RegisteredSession>;
}

export class EditorSessionError extends Error {
  constructor(
    readonly code: string,
    message: string,
  ) {
    super(message);
  }
}

interface RememberedEditor {
  readonly editorId: string;
  readonly alias: string;
  readonly sessionId?: string;
}

const storageKey = "photography.editor";
const initialRetryMillis = 750;
const maxRetryMillis = 10_000;

export function createEditorSession(
  transport: EditorSessionTransport,
  storage: Pick<Storage, "getItem" | "setItem">,
  identity: () => string,
  editorId: string,
  reloading: boolean,
) {
  const [opened, setOpened] = createSignal(false);
  const [blocked, setBlocked] = createSignal(false);
  const [connection, setConnection] = createSignal<EditorConnection>();
  const [alias, setAlias] = createSignal("");
  const [connecting, setConnecting] = createSignal(false);
  const [targetPending, setTargetPending] = createSignal(false);
  const [grant, setGrant] = createSignal<TargetGrant>();
  const [targetMessage, setTargetMessage] = createSignal<string | undefined>("Choose a spread to edit.");
  const [authority, setAuthority] = createSignal(0);
  const [lossRevision, setLossRevision] = createSignal(0);
  const [ownershipRevision, setOwnershipRevision] = createSignal(0);
  const [maybeOtherOwner, setOtherOwner] = createSignal<{ target: EditingTarget; alias: string }>();
  const [expired, setExpired] = createSignal(false);
  const reloadDeadline = Date.now() + 30_000;
  let maybeRetry: ReturnType<typeof setTimeout> | undefined;
  let retryMillis = initialRetryMillis;
  let maybeConfirmedSession: string | undefined;
  let maybeHeldGrant: string | undefined;
  let renewalMillis = 0;
  let nextRenewal = 0;
  let maybeRemembered: RememberedEditor | undefined;
  const tabId = identity();
  let revision = "0";
  let sessionDeadline = 0;
  let targetDeadline = 0;
  const [active, setActive] = createSignal(true);
  let attempt = 0;
  let maybeStream: AbortController | undefined;
  let maybeBinding: EditorConnection | undefined;
  let maybeHeartbeatConnection: EditorConnection | undefined;
  let transition = Promise.resolve(true);
  let maybeLastTarget: EditingTarget | null | undefined;
  let maybeExpiry: ReturnType<typeof setTimeout> | undefined;
  let requests = new AbortController();

  function forgetAuthority() {
    batch(() => {
      setLossRevision((current) => current + 1);
      requests.abort();
      requests = new AbortController();
      transition = Promise.resolve(true);
      maybeLastTarget = undefined;
      setTargetPending(false);
      setConnection(undefined);
      setGrant(undefined);
      setTargetMessage("Editing ownership is unconfirmed. Review retained drafts after reconnecting.");
      setAuthority((current) => current + 1);
      scheduleExpiry();
    });
  }

  function loseGrant(reason: string) {
    batch(() => {
      setLossRevision((current) => current + 1);
      requests.abort();
      requests = new AbortController();
      maybeHeldGrant = undefined;
      setGrant(undefined);
      setTargetMessage(reason);
      setAuthority((current) => current + 1);
      scheduleExpiry();
    });
  }

  function remember(editor: RememberedEditor) {
    storage.setItem(storageKey, JSON.stringify(editor));
    maybeRemembered = editor;
    setAlias(editor.alias);
  }

  function restore() {
    const maybeStored = storage.getItem(storageKey);
    if (maybeStored === null) return;
    const value: unknown = JSON.parse(maybeStored);
    if (
      typeof value !== "object" ||
      value === null ||
      !("editorId" in value) ||
      typeof value.editorId !== "string" ||
      !("alias" in value) ||
      typeof value.alias !== "string" ||
      value.alias.trim() === "" ||
      ("sessionId" in value && typeof value.sessionId !== "string")
    )
      throw new Error("Stored browser identification is invalid.");
    maybeRemembered = {
      editorId: value.editorId,
      alias: value.alias,
      ...("sessionId" in value && typeof value.sessionId === "string" ? { sessionId: value.sessionId } : {}),
    };
    setAlias(maybeRemembered.alias);
  }

  async function bind(event: SessionEvent, current: number, registered: RegisteredSession, signal: AbortSignal) {
    if (!active() || current !== attempt) return;
    if (event.kind === "keepalive") {
      renewOnSchedule();
      return;
    }
    if (event.kind === "ownership_changed") {
      setOwnershipRevision((currentRevision) => currentRevision + 1);
      return;
    }
    if (event.kind === "tab_blocked") {
      suspend();
      if (reloading && Date.now() < reloadDeadline) {
        setConnecting(true);
      } else {
        setBlocked(true);
      }
      scheduleReconnect(initialRetryMillis);
      return;
    }
    if (event.kind === "session_lost") {
      interrupt();
      return;
    }
    try {
      if (event.sessionId !== registered.sessionId || event.tabId !== tabId) throw new Error("Unexpected tab binding.");
      const currentConnection = { sessionId: event.sessionId, tabId: event.tabId, generation: event.generation };
      maybeBinding = currentConnection;
      const observedAt = Date.now();
      await transport.heartbeat(currentConnection, signal);
      if (!active() || current !== attempt) return;
      const saved = await transport.readTarget(currentConnection, signal);
      if (!active() || current !== attempt) return;
      revision = saved.revision;
      sessionDeadline = observedAt + registered.leaseSeconds * 1000;
      if (Date.now() >= sessionDeadline) throw new Error("The session confirmation expired. Reconnect before editing.");
      retryMillis = initialRetryMillis;
      renewalMillis = registered.heartbeatSeconds * 1000;
      nextRenewal = observedAt + renewalMillis;
      const maybePreviousSession = maybeConfirmedSession;
      const maybePreviousGrant = maybeHeldGrant;
      maybeConfirmedSession = currentConnection.sessionId;
      setConnection(currentConnection);
      publishGrant(saved.grant, observedAt);
      const sessionLapsed = maybePreviousSession !== undefined && maybePreviousSession !== currentConnection.sessionId;
      if (sessionLapsed || (maybePreviousGrant !== undefined && maybeHeldGrant !== maybePreviousGrant)) setExpired(true);
      setOpened(true);
      setBlocked(false);
    } catch {
      if (active() && current === attempt) interrupt();
    } finally {
      if (current === attempt) setConnecting(false);
    }
  }

  async function reconnect() {
    if (!active()) return;
    const current = ++attempt;
    clearTimeout(maybeRetry);
    maybeStream?.abort();
    maybeStream = new AbortController();
    const signal = maybeStream.signal;
    forgetAuthority();
    setConnecting(true);
    try {
      restore();
      const remembered = maybeRemembered ?? { editorId, alias: suggestBrowserAlias(editorId) };
      if (maybeRemembered === undefined) remember(remembered);
      const registered = await transport.register(remembered.editorId, remembered.alias, remembered.sessionId, signal);
      if (!active() || current !== attempt) return;
      remember({ editorId: remembered.editorId, alias: registered.alias, sessionId: registered.sessionId });
      void transport
        .subscribe(
          registered.sessionId,
          tabId,
          (event) => {
            untrack(() => {
              void bind(event, current, registered, signal);
            });
          },
          signal,
        )
        .then(
          () => {
            if (active() && current === attempt && !signal.aborted && (connection() !== undefined || connecting())) {
              interrupt();
            }
          },
          () => {
            if (active() && current === attempt && !signal.aborted) {
              interrupt();
            }
          },
        );
    } catch {
      if (active() && current === attempt) {
        interrupt();
      }
    }
  }

  async function rename(label: string) {
    const maybeConnection = connection();
    if (label.trim() === "") throw new Error("Enter a name.");
    if (maybeConnection === undefined) throw new Error("Reconnect before changing your name.");
    try {
      const renamed = await transport.rename(maybeConnection, label.trim(), requests.signal);
      if (!active() || connection() !== maybeConnection) throw new Error("The connection changed. Try again.");
      remember({ editorId: renamed.ownerId, alias: renamed.alias, sessionId: renamed.sessionId });
    } catch (failure) {
      if (active() && connection() === maybeConnection) interrupt();
      throw failure;
    }
  }

  function publishGrant(observed: TargetGrant | null, observedAt: number) {
    const maybeSaved = observed !== null && observedAt + observed.remainingMillis > Date.now() ? observed : null;
    const maybePrevious = grant()?.grantId;
    maybeHeldGrant = maybeSaved?.grantId;
    setGrant(maybeSaved ?? undefined);
    if (maybeSaved !== null) setOtherOwner(undefined);
    targetDeadline = maybeSaved === null ? 0 : observedAt + maybeSaved.remainingMillis;
    setTargetMessage(maybeSaved === null ? "View only." : undefined);
    if (maybePrevious !== maybeSaved?.grantId) setAuthority((current) => current + 1);
    scheduleExpiry();
  }

  function available() {
    return active() && connection() !== undefined;
  }

  function requireAuthorityHeaders(): Record<string, string> {
    const maybeConnection = connection();
    if (!active() || maybeConnection === undefined) {
      throw new EditorSessionError("stale_session", "Editing is unavailable until the browser reconnects.");
    }
    if (Date.now() >= sessionDeadline) {
      interrupt();
      throw new EditorSessionError("stale_session", "Editing is unavailable until the browser reconnects.");
    }
    const maybeSaved = grant();
    if (maybeSaved !== undefined && Date.now() >= targetDeadline) loseGrant("Editing ownership expired.");
    const maybeOwned = grant();
    return {
      "X-Editor-Session": maybeConnection.sessionId,
      "X-Editor-Tab": maybeConnection.tabId,
      "X-Editor-Generation": maybeConnection.generation,
      ...(maybeOwned === undefined ? {} : { "X-Editor-Grant": maybeOwned.grantId }),
    };
  }

  function explainTargetBlock(target: EditingTarget) {
    if (!available()) return targetMessage();
    if (targetPending()) return "Confirming editing ownership. Please wait.";
    const maybeSaved = grant();
    if (maybeSaved !== undefined && isSameTarget(maybeSaved.target, target)) return undefined;
    return targetMessage() ?? "This spread is view only.";
  }

  async function changeTarget(target: EditingTarget | null, explicit: boolean) {
    const maybeConnection = connection();
    if (!active() || maybeConnection === undefined) return false;
    setTargetPending(true);
    const maybeOwner = maybeOtherOwner();
    if (target === null || (maybeOwner !== undefined && !isSameTarget(maybeOwner.target, target))) setOtherOwner(undefined);
    const maybePreviousTarget = maybeLastTarget;
    maybeLastTarget = target;
    try {
      const observedAt = Date.now();
      const state = await transport.readTarget(maybeConnection);
      if (!active() || maybeConnection !== connection()) return false;
      revision = state.revision;
      const maybePreviousMessage = targetMessage();
      publishGrant(state.grant, observedAt);
      if (target === null) {
        if (state.grant !== null) {
          const released = await transport.release(maybeConnection, revision, state.grant.grantId);
          if (!active() || maybeConnection !== connection()) return false;
          revision = released.revision;
        }
        publishGrant(null, observedAt);
      } else if (state.grant === null || !isSameTarget(state.grant.target, target)) {
        if (!explicit && maybePreviousTarget !== undefined && maybePreviousTarget !== null && isSameTarget(maybePreviousTarget, target)) {
          setTargetMessage(maybePreviousMessage ?? "View only.");
          return false;
        }
        const selectedAt = Date.now();
        const selected = await transport.select(maybeConnection, revision, target);
        if (!active() || maybeConnection !== connection()) return false;
        revision = selected.revision;
        if ("grant" in selected) publishGrant(selected.grant, selectedAt);
        else {
          publishGrant(null, selectedAt);
          setOtherOwner({ target, alias: selected.alias });
          setTargetMessage(`View only. ${selected.alias} is editing this spread. Retry when they leave or their lease expires.`);
        }
      }
      return true;
    } catch {
      if (active() && maybeConnection === connection()) {
        interrupt();
      }
      return false;
    } finally {
      if (active() && maybeConnection === connection()) setTargetPending(false);
    }
  }

  function select(target: EditingTarget | null, explicit = false) {
    const maybeObservedConnection = connection();
    transition = transition.then(() => (maybeObservedConnection === connection() ? changeTarget(target, explicit) : false));
    return transition;
  }

  async function renewEditingLeases() {
    const maybeConnection = connection();
    if (maybeConnection === undefined || maybeConnection === maybeHeartbeatConnection || targetPending()) return;
    nextRenewal = Date.now() + renewalMillis;
    maybeHeartbeatConnection = maybeConnection;
    const maybeSaved = grant();
    let renewingTarget = false;
    try {
      requireAuthorityHeaders();
      const observedAt = Date.now();
      const session = await transport.heartbeat(maybeConnection);
      if (!active() || maybeConnection !== connection()) return;
      sessionDeadline = observedAt + session.leaseSeconds * 1000;
      scheduleExpiry();
      if (maybeSaved !== undefined) {
        renewingTarget = true;
        const renewed = await transport.renew(maybeConnection, maybeSaved.grantId);
        if (active() && maybeConnection === connection() && maybeSaved.grantId === grant()?.grantId) {
          targetDeadline = observedAt + renewed.remainingMillis;
          scheduleExpiry();
        }
      }
    } catch {
      if (active() && maybeConnection === connection() && (!renewingTarget || maybeSaved?.grantId === grant()?.grantId)) interrupt();
    } finally {
      if (maybeHeartbeatConnection === maybeConnection) maybeHeartbeatConnection = undefined;
    }
  }

  function suspend() {
    clearTimeout(maybeRetry);
    attempt++;
    forgetAuthority();
    maybeStream?.abort();
    setConnecting(false);
  }

  function scheduleReconnect(delay: number) {
    maybeRetry = setTimeout(() => {
      void reconnect();
    }, delay);
  }

  function interrupt() {
    suspend();
    scheduleReconnect(retryMillis);
    retryMillis = Math.min(retryMillis * 2, maxRetryMillis);
  }

  const offline = () => {
    interrupt();
  };
  const pagehide = () => {
    const maybeConnection = maybeBinding;
    maybeBinding = undefined;
    suspend();
    if (maybeConnection !== undefined) void transport.unbind(maybeConnection).catch(() => undefined);
  };
  const resume = () => {
    if (document.visibilityState === "hidden" || connection() !== undefined || connecting()) return;
    retryMillis = initialRetryMillis;
    void reconnect();
  };
  function renewOnSchedule() {
    if (Date.now() >= nextRenewal) void renewEditingLeases();
  }
  function scheduleExpiry() {
    clearTimeout(maybeExpiry);
    if (connection() === undefined) return;
    const deadline = grant() === undefined ? sessionDeadline : Math.min(sessionDeadline, targetDeadline);
    maybeExpiry = setTimeout(
      () => {
        if (Date.now() >= sessionDeadline) interrupt();
        else loseGrant("Editing ownership expired.");
      },
      Math.max(0, deadline - Date.now()),
    );
  }
  window.addEventListener("offline", offline);
  window.addEventListener("online", resume);
  window.addEventListener("pagehide", pagehide);
  window.addEventListener("pageshow", resume);
  document.addEventListener("visibilitychange", resume);
  onCleanup(() => {
    pagehide();
    requests.abort();
    setActive(false);
    attempt++;
    maybeStream?.abort();
    clearTimeout(maybeExpiry);
    window.removeEventListener("offline", offline);
    window.removeEventListener("online", resume);
    window.removeEventListener("pagehide", pagehide);
    window.removeEventListener("pageshow", resume);
    document.removeEventListener("visibilitychange", resume);
  });
  untrack(() => {
    void reconnect();
  });

  return {
    opened,
    blocked,
    available,
    alias,
    connecting,
    expired,
    dismissExpiry: () => {
      setExpired(false);
    },
    targetPending,
    authority,
    lossRevision,
    ownershipRevision,
    owner: (target: EditingTarget) => {
      const maybeOwner = maybeOtherOwner();
      return maybeOwner !== undefined && isSameTarget(maybeOwner.target, target) ? maybeOwner.alias : undefined;
    },
    headers: requireAuthorityHeaders,
    targetReason: explainTargetBlock,
    rename,
    reconnect,
    select,
    interrupt,
    requestSignal: () => requests.signal,
  };
}

export type EditorSession = ReturnType<typeof createEditorSession>;
export type WorkspaceEditingSession = Pick<
  EditorSession,
  | "available"
  | "authority"
  | "lossRevision"
  | "targetReason"
  | "targetPending"
  | "select"
  | "reconnect"
  | "alias"
  | "owner"
  | "ownershipRevision"
  | "rename"
>;

export function isSameTarget(left: EditingTarget, right: EditingTarget): boolean {
  return left.kind === right.kind && left.id === right.id;
}
