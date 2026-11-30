import { check, looseObject, pipe, unknown } from "valibot";

export const jsonObject = pipe(
  unknown(),
  check((value) => !Array.isArray(value)),
  looseObject({}),
);

export class InvalidHttpErrorResponse extends Error {
  constructor(readonly status: number) {
    super(`The HTTP ${String(status)} error response could not be decoded.`);
    this.name = "InvalidHttpErrorResponse";
  }
}

export async function readHttpErrorJson(response: Response, signal?: AbortSignal): Promise<unknown> {
  const body = await response.text();
  signal?.throwIfAborted();
  try {
    return JSON.parse(body);
  } catch {
    throw new InvalidHttpErrorResponse(response.status);
  }
}
