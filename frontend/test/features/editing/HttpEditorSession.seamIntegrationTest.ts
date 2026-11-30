import { readFile } from "node:fs/promises";
import type { IncomingMessage } from "node:http";
import { resolve } from "node:path";
import { object, parse, string } from "valibot";
import { expect, it } from "vitest";
import { makeHttpEditorSession } from "../../../src/features/editing/HttpEditorSession";
import type { SessionEvent } from "../../../src/features/editing/EditorSession";
import { withLoopbackHttp } from "../../LoopbackHttp";

it("should bind over HTTP using the published event stream and send credentials only in headers", async () => {
  const contractFile = resolve("../specs/http-api.openapi.json");
  const eventPath = "/api/editor-session/events";
  const contract = parse(
    object({
      paths: object({
        [eventPath]: object({
          get: object({
            responses: object({
              "200": object({
                content: object({ "text/event-stream": object({ example: string() }) }),
                headers: object({
                  "Cache-Control": object({ schema: object({ const: string() }) }),
                  "X-Accel-Buffering": object({ schema: object({ const: string() }) }),
                }),
              }),
            }),
          }),
        }),
      }),
    }),
    JSON.parse(await readFile(contractFile, "utf8")),
  );
  const bindingResponse = contract.paths[eventPath].get.responses["200"];
  const eventStream = bindingResponse.content["text/event-stream"].example;
  const sessionId = "00000000-0000-0000-0000-000000000001";
  const tabId = "00000000-0000-0000-0000-000000000002";
  const generation = "00000000-0000-0000-0000-000000000003";
  const requests: IncomingMessage[] = [];
  const events: SessionEvent[] = [];

  await withLoopbackHttp(
    (request, response) => {
      requests.push(request);
      response.writeHead(200, {
        "Content-Type": "text/event-stream",
        "Cache-Control": bindingResponse.headers["Cache-Control"].schema.const,
        "X-Accel-Buffering": bindingResponse.headers["X-Accel-Buffering"].schema.const,
      });
      response.end(eventStream);
    },
    (fetchResource) => makeHttpEditorSession(fetchResource).subscribe(sessionId, tabId, (event) => events.push(event), AbortSignal.timeout(3_000)),
  );

  expect(events).toEqual([{ kind: "bound", sessionId, tabId, generation }]);
  expect(requests).toHaveLength(1);
  expect(requests[0]).toMatchObject({
    method: "GET",
    url: eventPath,
    headers: { accept: "text/event-stream", "x-editor-session": sessionId, "x-editor-tab": tabId },
  });
});
