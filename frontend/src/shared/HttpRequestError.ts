export class HttpRequestError extends Error {
  constructor(
    readonly status: number,
    readonly detail?: string,
    readonly code?: string,
  ) {
    super(detail ?? `HTTP request failed (${String(status)})`);
  }
}

export class RejectedWriteError extends HttpRequestError {}
