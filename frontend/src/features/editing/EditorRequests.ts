import { RejectedWriteError } from "../../shared/HttpRequestError";
import { InvalidHttpErrorResponse, readHttpErrorJson } from "../../shared/Json";
import type { EditorSession } from "./EditorSession";

export function makeEditorRequests(
  fetchResource: typeof fetch,
  session: Pick<EditorSession, "available" | "requireAuthorityHeaders" | "interrupt" | "requestsAbortSignal">,
): typeof fetch {
  return async (input, maybeInit) => {
    const lifetime = session.requestsAbortSignal();
    const signals = [lifetime];
    const maybeSignal = maybeInit?.signal;
    if (maybeSignal !== undefined && maybeSignal !== null) signals.push(maybeSignal);
    const signal = AbortSignal.any(signals);
    const method = maybeInit?.method ?? "GET";
    const headers = new Headers(maybeInit?.headers);
    if (method !== "GET" && method !== "HEAD") {
      if (!session.available()) throw new RejectedWriteError(409, undefined, "editor_unavailable");
      for (const [name, value] of Object.entries(session.requireAuthorityHeaders())) headers.set(name, value);
    }
    let response: Response;
    try {
      response = await fetchResource(input, { ...maybeInit, headers, signal });
    } catch (failure) {
      if (!signal.aborted) session.interrupt("The backend is unreachable. Editing is blocked and unsaved drafts are retained.");
      throw failure;
    }
    signal.throwIfAborted();
    if (response.status === 409) {
      const body = await readHttpErrorJson(response.clone(), signal);
      if (typeof body !== "object" || body === null || !("code" in body)) throw new InvalidHttpErrorResponse(response.status);
      if (["stale_session", "obsolete_connection", "stale_grant", "stale_transition", "target_locked"].includes(String(body.code)))
        session.interrupt("Editing ownership was rejected. Reconnect, read saved content and review retained drafts before saving again.");
    }
    return response;
  };
}
