import { readFile } from "node:fs/promises";
import type { IncomingMessage } from "node:http";
import { resolve } from "node:path";
import { array, literal, object, parse, string, tuple } from "valibot";
import { expect, it, vi } from "vitest";
import { makeHttpAlbumClient } from "../../../src/features/albums/api/HttpAlbumClient";
import { RejectedWriteError } from "../../../src/shared/HttpRequestError";
import { makeEditorRequests } from "../../../src/features/editing/EditorRequests";
import { withLoopbackHttp } from "../../LoopbackHttp";

const albumId = "00000000-0000-0000-0000-000000000001";
const template = "/api/albums/{id}/synopsis";
const text = "A revised synopsis";
const authority = {
  "x-editor-session": "00000000-0000-0000-0000-000000000002",
  "x-editor-tab": "00000000-0000-0000-0000-000000000003",
  "x-editor-generation": "00000000-0000-0000-0000-000000000004",
  "x-editor-grant": "00000000-0000-0000-0000-000000000005",
};

it("should publish both content mutation failure outcomes", async () => {
  const contract = readContract();

  const { failureCodes } = await contract;

  expect(failureCodes).toEqual(["service_failure", "mutation_uncertain"]);
});

it("should preserve both published failure outcomes over HTTP", async () => {
  const saving = saveTwice();

  const { outcomes, interrupt } = await saving;

  expect({ outcomes, interrupted: interrupt.mock.calls.length }).toEqual({
    outcomes: [expect.any(RejectedWriteError), expect.objectContaining({ status: 500, code: "mutation_uncertain" })],
    interrupted: 0,
  });
});

it("should send each synopsis write with private authority and the published text field", async () => {
  const { textField } = await readContract();

  const { requests } = await saveTwice();

  expect(
    requests.map(({ request, body }) => ({ method: request.method, url: request.url, headers: request.headers, body: JSON.parse(body) as unknown })),
  ).toEqual(
    requests.map(() => ({
      method: "PUT",
      url: template.replace("{id}", albumId),
      headers: expect.objectContaining({ ...authority, accept: "application/json", "content-type": "application/json" }) as unknown,
      body: { [textField]: text },
    })),
  );
});

async function readContract() {
  const contractFile = resolve("../specs/http-api.openapi.json");
  const contract = parse(
    object({
      paths: object({
        [template]: object({
          put: object({
            requestBody: object({ $ref: literal("#/components/requestBodies/ContentText") }),
            responses: object({ "500": object({ $ref: literal("#/components/responses/ContentMutationFailure") }) }),
          }),
        }),
      }),
      components: object({
        responses: object({
          ContentMutationFailure: object({
            content: object({
              "application/json": object({ schema: object({ properties: object({ code: object({ enum: array(string()) }) }) }) }),
            }),
          }),
        }),
        requestBodies: object({
          ContentText: object({
            content: object({ "application/json": object({ schema: object({ required: tuple([literal("text")]) }) }) }),
          }),
        }),
      }),
    }),
    JSON.parse(await readFile(contractFile, "utf8")),
  );
  const failureCodes = contract.components.responses.ContentMutationFailure.content["application/json"].schema.properties.code.enum;
  const [textField] = contract.components.requestBodies.ContentText.content["application/json"].schema.required;
  return { failureCodes, textField };
}

async function saveTwice() {
  const { failureCodes } = await readContract();
  const requests: { request: IncomingMessage; body: string }[] = [];
  const interrupt = vi.fn();
  const outcomes: unknown[] = [];
  await withLoopbackHttp(
    (request, response) => {
      let body = "";
      request.setEncoding("utf8");
      request.on("data", (chunk: string) => {
        body += chunk;
      });
      request.on("end", () => {
        const code = failureCodes[requests.length];
        requests.push({ request, body });
        response.writeHead(500, { "Content-Type": "application/json" });
        response.end(JSON.stringify({ code }));
      });
    },
    async (fetchResource) => {
      const requestAsEditor = makeEditorRequests(fetchResource, {
        available: () => true,
        requireAuthorityHeaders: () => authority,
        requestsAbortSignal: () => AbortSignal.timeout(3_000),
        interrupt,
      });
      const client = makeHttpAlbumClient(requestAsEditor);
      outcomes.push(await client.saveSynopsis(albumId, text).catch((failure: unknown) => failure));
      outcomes.push(await client.saveSynopsis(albumId, text).catch((failure: unknown) => failure));
    },
  );
  return { requests, interrupt, outcomes };
}
