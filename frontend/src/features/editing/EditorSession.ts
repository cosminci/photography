import { batch, createSignal, onCleanup, untrack } from "solid-js";
import { HttpRequestError } from "../../shared/HttpRequestError";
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
  | { readonly kind: "ownership_changed" };

export type TargetSelection = TargetState | { readonly revision: string; readonly alias: string; readonly remainingMillis: number };

export interface EditorSessionTransport {
  readonly register: (editorId: string, alias: string, maybeSessionId: string | undefined, maybeSignal?: AbortSignal) => Promise<RegisteredSession>;
  readonly subscribe: (sessionId: string, tabId: string, receive: (event: SessionEvent) => void, signal: AbortSignal) => Promise<void>;
  readonly sendHeartbeat: (connection: EditorConnection, maybeSignal?: AbortSignal) => Promise<RegisteredSession>;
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

export class EditorTransportError extends Error {
  constructor(readonly reason: "invalid_response" | "oversized_event" | "truncated_event" | "unknown_event" | "unbind_failed") {
    super(reason);
  }
}

interface RememberedEditor {
  readonly editorId: string;
  readonly alias: string;
  readonly sessionId?: string;
}

const storageKey = "photography.editor";

export function createEditorSession(
  transport: EditorSessionTransport,
  storage: Pick<Storage, "getItem" | "setItem">,
  createTabId: () => string,
  editorId: string,
  reloading: boolean,
) {
  const [opened, setOpened] = createSignal(false);
  const [blocked, setBlocked] = createSignal(false);
  const [connection, setConnection] = createSignal<EditorConnection>();
  const [alias, setAlias] = createSignal("");
  const [message, setMessage] = createSignal<string>();
  const [connecting, setConnecting] = createSignal(false);
  const [targetPending, setTargetPending] = createSignal(false);
  const [grant, setGrant] = createSignal<TargetGrant>();
  const [targetMessage, setTargetMessage] = createSignal<string | undefined>("Choose a spread to edit.");
  const [authority, setAuthority] = createSignal(0);
  const [lossRevision, setLossRevision] = createSignal(0);
  const [ownershipRevision, setOwnershipRevision] = createSignal(0);
  const [maybeOtherOwner, setOtherOwner] = createSignal<{ target: EditingTarget; alias: string }>();
  const reloadDeadline = Date.now() + 30_000;
  let maybeReloadRetry: ReturnType<typeof setTimeout> | undefined;
  let maybeRemembered: RememberedEditor | undefined;
  let tabId: string;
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

  function forgetAuthority(reason: string) {
    batch(() => {
      setLossRevision((current) => current + 1);
      requests.abort();
      requests = new AbortController();
      transition = Promise.resolve(true);
      maybeLastTarget = undefined;
      setTargetPending(false);
      setConnection(undefined);
      setGrant(undefined);
      setMessage(reason);
      setTargetMessage("Editing ownership is unconfirmed. Reconnect and review retained drafts before editing.");
      setAuthority((current) => current + 1);
      scheduleExpiry();
    });
  }

  function loseGrant(reason: string) {
    batch(() => {
      setLossRevision((current) => current + 1);
      requests.abort();
      requests = new AbortController();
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
    if (event.kind === "ownership_changed") {
      setOwnershipRevision((currentRevision) => currentRevision + 1);
      return;
    }
    if (event.kind === "tab_blocked") {
      interrupt(`This browser profile is already open in another tab (${event.alias}). Close that tab to continue here.`);
      if (reloading && Date.now() < reloadDeadline) {
        setConnecting(true);
      } else {
        setBlocked(true);
      }
      maybeReloadRetry = setTimeout(() => {
        void reconnect();
      }, 750);
      return;
    }
    if (event.kind === "session_lost") {
      interrupt("The backend session was lost. Reconnect to continue; unsaved drafts are retained.");
      return;
    }
    try {
      if (event.sessionId !== registered.sessionId || event.tabId !== tabId) throw new Error("Unexpected tab binding.");
      const currentConnection = { sessionId: event.sessionId, tabId: event.tabId, generation: event.generation };
      maybeBinding = currentConnection;
      const observedAt = Date.now();
      await transport.sendHeartbeat(currentConnection, signal);
      if (!active() || current !== attempt) return;
      const saved = await transport.readTarget(currentConnection, signal);
      if (!active() || current !== attempt) return;
      revision = saved.revision;
      sessionDeadline = observedAt + registered.leaseSeconds * 1000;
      if (Date.now() >= sessionDeadline) throw new Error("The session confirmation expired. Reconnect before editing.");
      setConnection(currentConnection);
      publishGrant(saved.grant, observedAt);
      setOpened(true);
      setBlocked(false);
      setMessage(undefined);
    } catch (failure) {
      if (active() && current === attempt) interrupt(describeSessionFailure(failure));
    } finally {
      if (current === attempt) setConnecting(false);
    }
  }

  async function reconnect() {
    if (!active()) return;
    const current = ++attempt;
    clearTimeout(maybeReloadRetry);
    maybeStream?.abort();
    maybeStream = new AbortController();
    const signal = maybeStream.signal;
    forgetAuthority("Connecting to the backend. Editing is unavailable.");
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
              interrupt("The tab connection closed. Reconnect before editing.");
            }
          },
          (failure: unknown) => {
            if (active() && current === attempt && !signal.aborted) {
              interrupt(describeSessionFailure(failure));
            }
          },
        );
    } catch (failure) {
      if (active() && current === attempt) {
        interrupt(describeSessionFailure(failure));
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
      if (active() && connection() === maybeConnection) interrupt(describeSessionFailure(failure));
      throw failure;
    }
  }

  function publishGrant(observed: TargetGrant | null, observedAt: number) {
    const maybeSaved = observed !== null && observedAt + observed.remainingMillis > Date.now() ? observed : null;
    const maybePrevious = grant()?.grantId;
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
    if (!active() || maybeConnection === undefined || Date.now() >= sessionDeadline) {
      forgetAuthority("The session is unconfirmed or expired. Reconnect before editing.");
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
    } catch (failure) {
      if (active() && maybeConnection === connection()) {
        interrupt(`Editing ownership is uncertain. ${describeSessionFailure(failure)} Reconnect and read ownership before trying again.`);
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
    maybeHeartbeatConnection = maybeConnection;
    const maybeSaved = grant();
    let renewingTarget = false;
    try {
      requireAuthorityHeaders();
      const observedAt = Date.now();
      const session = await transport.sendHeartbeat(maybeConnection);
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
    } catch (failure) {
      if (active() && maybeConnection === connection() && (!renewingTarget || maybeSaved?.grantId === grant()?.grantId))
        interrupt(describeSessionFailure(failure));
    } finally {
      if (maybeHeartbeatConnection === maybeConnection) maybeHeartbeatConnection = undefined;
    }
  }

  function interrupt(reason: string) {
    clearTimeout(maybeReloadRetry);
    attempt++;
    forgetAuthority(reason);
    maybeStream?.abort();
    setConnecting(false);
  }

  const interruptOnOffline = () => {
    interrupt("The backend is unreachable. Unsaved drafts are retained. Reconnect before editing.");
  };
  const releaseOnPageHide = () => {
    const maybeConnection = maybeBinding;
    maybeBinding = undefined;
    interrupt("The page connection was closed. Reconnect before editing; unsaved drafts are retained.");
    if (maybeConnection !== undefined)
      void transport.unbind(maybeConnection).catch((failure: unknown) => {
        if (active() && connection() === undefined) setMessage(describeSessionFailure(failure));
      });
  };
  const timer = window.setInterval(() => {
    void renewEditingLeases();
  }, 10_000);
  function scheduleExpiry() {
    clearTimeout(maybeExpiry);
    if (connection() === undefined) return;
    const deadline = grant() === undefined ? sessionDeadline : Math.min(sessionDeadline, targetDeadline);
    maybeExpiry = setTimeout(
      () => {
        if (Date.now() >= sessionDeadline) interrupt("The session expired without an accepted heartbeat. Reconnect before editing.");
        else loseGrant("Editing ownership expired.");
      },
      Math.max(0, deadline - Date.now()),
    );
  }
  window.addEventListener("offline", interruptOnOffline);
  window.addEventListener("pagehide", releaseOnPageHide);
  onCleanup(() => {
    releaseOnPageHide();
    requests.abort();
    setActive(false);
    attempt++;
    maybeStream?.abort();
    window.clearInterval(timer);
    clearTimeout(maybeExpiry);
    clearTimeout(maybeReloadRetry);
    window.removeEventListener("offline", interruptOnOffline);
    window.removeEventListener("pagehide", releaseOnPageHide);
  });
  try {
    tabId = createTabId();
    untrack(() => {
      void reconnect();
    });
  } catch (failure) {
    setMessage(describeSessionFailure(failure));
  }

  return {
    opened,
    blocked,
    available,
    alias,
    message,
    connecting,
    targetPending,
    authority,
    lossRevision,
    ownershipRevision,
    findTargetOwnerAlias: (target: EditingTarget) => {
      const maybeOwner = maybeOtherOwner();
      return maybeOwner !== undefined && isSameTarget(maybeOwner.target, target) ? maybeOwner.alias : undefined;
    },
    requireAuthorityHeaders,
    explainTargetBlock,
    rename,
    reconnect,
    select,
    interrupt,
    requestsAbortSignal: () => requests.signal,
  };
}

export type EditorSession = ReturnType<typeof createEditorSession>;
export type WorkspaceEditingSession = Pick<
  EditorSession,
  | "available"
  | "authority"
  | "lossRevision"
  | "explainTargetBlock"
  | "targetPending"
  | "select"
  | "reconnect"
  | "alias"
  | "findTargetOwnerAlias"
  | "ownershipRevision"
  | "rename"
>;

export function isSameTarget(left: EditingTarget, right: EditingTarget): boolean {
  return left.kind === right.kind && left.id === right.id;
}

export function describeSessionFailure(failure: unknown) {
  if (failure instanceof HttpRequestError && failure.code !== undefined) {
    return `Browser ownership could not be confirmed (${failure.code}).`;
  }
  if (failure instanceof EditorTransportError) {
    switch (failure.reason) {
      case "invalid_response":
        return "The browser tab connection could not be opened.";
      case "oversized_event":
        return "The tab connection sent an oversized event.";
      case "truncated_event":
        return "The tab connection ended during an event.";
      case "unknown_event":
        return "The browser tab connection sent an unknown event.";
      case "unbind_failed":
        return "The previous tab connection could not be released.";
    }
  }
  return failure instanceof Error ? failure.message : "The backend session could not be confirmed.";
}
