import { AcknowledgedWriteError, AlbumRequestError, SpreadOccupiedError, type AlbumClient } from "../model/Album";
import { RejectedWriteError } from "../../../shared/HttpRequestError";
import { readAlbum, readFailureMessage, readPage, readSummary, readRecord, readText, readNumber } from "./Wire";
import { readChapter, readChapterIdentity, readCountry, readTemplates } from "./WorkspaceWire";
import { readArray } from "./Wire";
import { readPhoto, readPhotoInventory, readScheduling } from "./PhotoWire";
import { readPlacementSnapshot } from "./PlacementWire";
import { readCamera, readChapterGear, readGearCatalog, readLens } from "./GearWire";
import { BookExportBlocked } from "../model/BookExport";
import { readBookDownload, readExportIssues } from "./BookExportWire";
import { readHttpErrorJson } from "../../../shared/Json";
import type {
  CoverContext,
  CoverSnapshot,
  PlacementContext,
  PlacementEdit,
  PlacementSnapshot,
  SpreadContext,
  SpreadSnapshot,
} from "../model/Placement";

export function makeHttpAlbumClient(fetchResource: typeof fetch): AlbumClient {
  async function sendJsonRequest<T>(
    path: string,
    method: string,
    body: unknown,
    expectedStatus: number,
    decode: (value: unknown) => T,
    signal?: AbortSignal,
  ): Promise<T> {
    const headers: Record<string, string> = { Accept: "application/json" };
    const init: RequestInit = { method, headers };
    if (signal !== undefined) init.signal = signal;
    if (body !== undefined) {
      headers["Content-Type"] = "application/json";
      init.body = JSON.stringify(body);
    }
    const response = await fetchResource(path, init);
    if (!response.ok) {
      const failure = await readHttpErrorJson(response, signal);
      const fields = readRecord(failure);
      const code = typeof fields["code"] === "string" ? fields["code"] : undefined;
      if (response.status === 422 && code === "export_blocked") throw new BookExportBlocked(readExportIssues(fields["issues"]));
      if (response.status === 409 && code === "spread_occupied") {
        const placements = readNumber(fields["placements"]);
        if (!Number.isInteger(placements) || placements < 1) throw new Error("Invalid placement count");
        throw new SpreadOccupiedError(placements);
      }
      if (method !== "GET" && response.status < 500) throw new RejectedWriteError(response.status, readFailureMessage(failure), code);
      throw new AlbumRequestError(response.status, readFailureMessage(failure), code);
    }
    try {
      if (response.status !== expectedStatus) throw new Error("Unexpected album response status");
      const value: unknown = response.status === 204 ? undefined : await response.json();
      return decode(value);
    } catch (failure) {
      if (method !== "GET") throw new AcknowledgedWriteError("The write was acknowledged, but its saved response could not be read.");
      throw failure;
    }
  }

  async function sendWriteWithOutcome<T>(
    path: string,
    method: "DELETE" | "PATCH" | "POST" | "PUT",
    body: unknown,
    expectedStatus: number,
    decode: (value: unknown) => T,
  ): Promise<T> {
    try {
      return await sendJsonRequest(path, method, body, expectedStatus, decode);
    } catch (failure) {
      if (failure instanceof AlbumRequestError && failure.status === 500 && failure.code === "service_failure")
        throw new RejectedWriteError(failure.status, failure.detail, failure.code);
      throw failure;
    }
  }

  function readPlacements(id: string, context: CoverContext, signal?: AbortSignal): Promise<CoverSnapshot>;
  function readPlacements(id: string, context: SpreadContext, signal?: AbortSignal): Promise<SpreadSnapshot>;
  function readPlacements(id: string, context: PlacementContext, signal?: AbortSignal): Promise<PlacementSnapshot>;
  function readPlacements(id: string, context: PlacementContext, signal?: AbortSignal): Promise<PlacementSnapshot> {
    return sendJsonRequest(buildResourcePath(id, context), "GET", undefined, 200, (value) => readPlacementSnapshot(value, context), signal);
  }

  function editPlacements(id: string, context: CoverContext, edit: PlacementEdit): Promise<CoverSnapshot>;
  function editPlacements(id: string, context: SpreadContext, edit: PlacementEdit): Promise<SpreadSnapshot>;
  function editPlacements(id: string, context: PlacementContext, edit: PlacementEdit): Promise<PlacementSnapshot>;
  async function editPlacements(id: string, context: PlacementContext, edit: PlacementEdit): Promise<PlacementSnapshot> {
    if (edit.operation === "bleed") {
      if (context.kind !== "spread") throw new Error("Bleed selection belongs to interior spreads");
      return sendWriteWithOutcome(`${buildResourcePath(id, context)}/bleed`, "PUT", { enabled: edit.enabled }, 200, (value) =>
        readPlacementSnapshot(value, context),
      );
    }
    if (edit.operation === "spineOwner") {
      if (context.kind !== "cover") throw new Error("Spine ownership belongs to the cover");
      return sendWriteWithOutcome(`${buildResourcePath(id, context)}/spine-owner`, "PUT", { owner: edit.owner }, 200, (value) =>
        readPlacementSnapshot(value, context),
      );
    }
    const base = `${buildResourcePath(id, context)}/placements`;
    if (edit.operation === "place")
      return sendWriteWithOutcome(base, "POST", { slotId: edit.slotId, photoId: edit.photoId }, 200, (value) =>
        readPlacementSnapshot(value, context),
      );
    const path = `${base}/${encodeURIComponent(edit.placementId)}`;
    if (edit.operation === "captionCorner" && context.kind === "cover") throw new Error("Caption corners belong to interior placements");
    const body =
      edit.operation === "adjust"
        ? { transform: edit.transform }
        : edit.operation === "move"
          ? { slotId: edit.slotId }
          : edit.operation === "captionCorner"
            ? { captionCorner: edit.captionCorner }
            : undefined;
    return sendWriteWithOutcome(path, edit.operation === "remove" ? "DELETE" : "PATCH", body, 200, (value) => readPlacementSnapshot(value, context));
  }

  return {
    exportBook: (id) => sendJsonRequest(`/api/albums/${encodeURIComponent(id)}/indesign-export`, "GET", undefined, 200, readBookDownload),
    readPhoto: (id) => sendJsonRequest(`/api/photos/${encodeURIComponent(id)}`, "GET", undefined, 200, readPhoto),
    readGearCatalog: (signal) => sendJsonRequest("/api/gear", "GET", undefined, 200, readGearCatalog, signal),
    readChapterGear: ({ albumId, chapterId }, signal) =>
      sendJsonRequest(
        `/api/albums/${encodeURIComponent(albumId)}/chapters/${encodeURIComponent(chapterId)}/gear`,
        "GET",
        undefined,
        200,
        readChapterGear,
        signal,
      ),
    saveChapterGear: ({ albumId, chapterId, cameras }) =>
      sendWriteWithOutcome(
        `/api/albums/${encodeURIComponent(albumId)}/chapters/${encodeURIComponent(chapterId)}/gear`,
        "PUT",
        { cameras },
        204,
        () => undefined,
      ),
    createCamera: (details) => sendWriteWithOutcome("/api/cameras", "POST", details, 201, readCamera),
    updateCamera: (id, details) => sendWriteWithOutcome(`/api/cameras/${encodeURIComponent(id)}`, "PUT", details, 204, () => undefined),
    deleteCamera: (id) => sendWriteWithOutcome(`/api/cameras/${encodeURIComponent(id)}`, "DELETE", undefined, 204, () => undefined),
    createLens: (details) => sendWriteWithOutcome("/api/lenses", "POST", details, 201, readLens),
    updateLens: (id, details) => sendWriteWithOutcome(`/api/lenses/${encodeURIComponent(id)}`, "PUT", details, 204, () => undefined),
    deleteLens: (id) => sendWriteWithOutcome(`/api/lenses/${encodeURIComponent(id)}`, "DELETE", undefined, 204, () => undefined),
    readPlacements,
    editPlacements,
    readTemplates: (context) => {
      const paths = { photos_only: "photos-only", chapter_start: "chapter-start", album_start: "album-start" };
      return sendJsonRequest(`/api/templates/${paths[context]}`, "GET", undefined, 200, readTemplates);
    },
    addSpread: ({ albumId, chapterId, afterSpreadId }) =>
      sendWriteWithOutcome(
        `/api/albums/${encodeURIComponent(albumId)}/chapters/${encodeURIComponent(chapterId)}/spreads`,
        "POST",
        { afterSpreadId },
        201,
        (value) => readText(readRecord(value)["id"]),
      ),
    replaceChapterComposition: ({ albumId, chapterId, expectedSpreadIds, spreadIds }) =>
      sendWriteWithOutcome(
        `/api/albums/${encodeURIComponent(albumId)}/chapters/${encodeURIComponent(chapterId)}/composition`,
        "PUT",
        { expectedSpreadIds, spreadIds },
        204,
        () => undefined,
      ),
    changeSpreadTemplate: ({ albumId, spreadId, templateId, confirmPlacements }) =>
      sendWriteWithOutcome(
        `/api/albums/${encodeURIComponent(albumId)}/spreads/${encodeURIComponent(spreadId)}/template${confirmPlacements ? "?confirmPlacements=true" : ""}`,
        "PUT",
        { templateId },
        200,
        (value) => {
          const fields = readRecord(value);
          readText(fields["id"]);
          readText(fields["templateId"]);
        },
      ),
    deleteSpread: ({ albumId, spreadId, confirmPlacements }) =>
      sendWriteWithOutcome(
        `/api/albums/${encodeURIComponent(albumId)}/spreads/${encodeURIComponent(spreadId)}${confirmPlacements ? "?confirmPlacements=true" : ""}`,
        "DELETE",
        undefined,
        204,
        () => undefined,
      ),
    list: (page) => sendJsonRequest(`/api/albums?page=${String(page)}`, "GET", undefined, 200, readPage),
    create: (year) => sendJsonRequest("/api/albums", "POST", { year }, 201, readSummary),
    rename: (id, title) => sendWriteWithOutcome(`/api/albums/${encodeURIComponent(id)}`, "PATCH", { title }, 200, readSummary),
    open: (id, signal) => sendJsonRequest(`/api/albums/${encodeURIComponent(id)}`, "GET", undefined, 200, readAlbum, signal),
    saveSynopsis: (id, text) => sendWriteWithOutcome(`/api/albums/${encodeURIComponent(id)}/synopsis`, "PUT", { text }, 200, readAlbum),
    saveAuthors: (id, authors) => sendWriteWithOutcome(`/api/albums/${encodeURIComponent(id)}/authors`, "PUT", { authors }, 200, readAlbum),
    saveDescription: ({ albumId, chapterId, text }) =>
      sendWriteWithOutcome(
        `/api/albums/${encodeURIComponent(albumId)}/chapters/${encodeURIComponent(chapterId)}/description`,
        "PUT",
        { text },
        204,
        () => undefined,
      ),
    saveCaption: ({ chapterId, photoId, text }) =>
      sendWriteWithOutcome(
        `/api/chapters/${encodeURIComponent(chapterId)}/photos/${encodeURIComponent(photoId)}/caption`,
        "PUT",
        { text },
        204,
        () => undefined,
      ),
    readChapters: (id, signal) =>
      sendJsonRequest(
        `/api/albums/${encodeURIComponent(id)}/chapters`,
        "GET",
        undefined,
        200,
        (value) => readArray(readRecord(value)["chapters"]).map(readChapter),
        signal,
      ),
    readComposition: (id, signal) =>
      sendJsonRequest(
        `/api/albums/${encodeURIComponent(id)}/composition`,
        "GET",
        undefined,
        200,
        (value) =>
          readArray(readRecord(value)["spreads"]).map((spread) => {
            const fields = readRecord(spread);
            return { id: readText(fields["id"]), chapter: fields["chapter"] === null ? null : readText(fields["chapter"]) };
          }),
        signal,
      ),
    readCountries: (signal) =>
      sendJsonRequest("/api/countries", "GET", undefined, 200, (value) => readArray(readRecord(value)["countries"]).map(readCountry), signal),
    readPhotoSource: (signal) =>
      sendJsonRequest("/api/photo-source", "GET", undefined, 200, (value) => readText(readRecord(value)["photoRoot"]), signal),
    readChapterPhotos: (id, signal) =>
      sendJsonRequest(`/api/chapters/${encodeURIComponent(id)}/photos`, "GET", undefined, 200, readPhotoInventory, signal),
    refreshPhotos: (id) =>
      sendJsonRequest(`/api/chapters/${encodeURIComponent(id)}/photo-import`, "PUT", undefined, 202, (value) => {
        const scheduling = readScheduling(value);
        if (scheduling !== "queued" && scheduling !== "coalesced") throw new Error("Refresh was not scheduled");
        return scheduling;
      }),
    createChapter: (id, details) => sendWriteWithOutcome(`/api/albums/${encodeURIComponent(id)}/chapters`, "POST", details, 201, readChapterIdentity),
    updateChapter: ({ albumId, chapterId, details }) => {
      const common = { kind: details.kind, countries: details.countries, sourceFolder: details.sourceFolder };
      const body = details.kind === "home" ? common : { name: details.name, start: details.start, end: details.end, ...common };
      return sendWriteWithOutcome(
        `/api/albums/${encodeURIComponent(albumId)}/chapters/${encodeURIComponent(chapterId)}`,
        "PUT",
        body,
        200,
        (value) => {
          const saved = readChapterIdentity(value);
          if (saved.id !== chapterId) throw new Error("Unexpected saved chapter identity");
          return saved;
        },
      );
    },
  };
}

function buildResourcePath(id: string, context: PlacementContext): string {
  const target = context.kind === "cover" ? "cover" : `spreads/${encodeURIComponent(context.id)}`;
  return `/api/albums/${encodeURIComponent(id)}/${target}`;
}
