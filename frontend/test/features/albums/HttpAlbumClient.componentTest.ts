import { coverGeometries } from "./CoverGeometry";
import { describe, expect, it, vi } from "vitest";
import { makeHttpAlbumClient } from "../../../src/features/albums/api/HttpAlbumClient";
import { AcknowledgedWriteError, AlbumRequestError, SpreadOccupiedError } from "../../../src/features/albums/model/Album";
import { RejectedWriteError } from "../../../src/shared/HttpRequestError";
import type { PlacementEdit } from "../../../src/features/albums/model/Placement";
import type { Spread } from "../../../src/features/albums/model/Workspace";
import { buildChapterReorder } from "../../../src/features/albums/workspace/WorkspaceSelection";
import { BookExportBlocked } from "../../../src/features/albums/model/BookExport";

describe("same-origin album HTTP client", () => {
  const photo = {
    id: "photo/id",
    filename: "山.jpg",
    capturedLocal: "2026-02-28T12:30",
    width: 4000,
    height: 3000,
    caption: null,
    thumbnail: { url: "/photo.jpg", width: 400, height: 300 },
  };
  const savedInventory = {
    photos: [photo],
    placedPhotoIds: [photo.id],
    counts: { unplaced: 0, total: 1 },
    processing: { state: "completed", unsupportedCount: 0, skippedCount: 0, issues: [] },
  };
  const box = { x: 1, y: 1, width: 98, height: 98 };
  const photoSlot = {
    id: "slot",
    kind: "photo",
    x: 0,
    y: 0,
    width: 100,
    height: 100,
    bleed: ["left", "top"],
    contentBox: box,
    visibleBox: { ...box, x: 0, width: 99 },
  };
  const savedPlacement = {
    id: "placement",
    slotId: "slot",
    photoId: photo.id,
    captionCorner: "top_left",
    transform: { x: 10, y: -20, zoom: 2, mirrored: true },
  };
  const savedSpreadWire = {
    id: "spread",
    kind: "photos_only",
    templateId: "template",
    bleedState: "mixed",
    bleedAvailable: true,
    slots: [photoSlot],
    placements: [savedPlacement],
  };
  const { bleed, contentBox, visibleBox, ...photoSlotGeometry } = photoSlot;
  const savedSpread = {
    kind: "spread",
    id: savedSpreadWire.id,
    placements: [{ ...savedPlacement, kind: "spread" }],
    layout: {
      kind: savedSpreadWire.kind,
      templateId: savedSpreadWire.templateId,
      slots: [{ ...photoSlotGeometry, presentation: { bleed, contentBox, visibleBox } }],
      bleed: { state: "mixed", available: true },
    },
  };
  const cover = {
    frontSlotId: "slot",
    backSlotId: "back",
    spineOwner: "back",
    pageCount: 30,
    geometry: coverGeometries.back,
    placements: [savedPlacement],
  };
  const savedCover = {
    ...cover,
    kind: "cover",
    placements: [{ id: savedPlacement.id, slotId: savedPlacement.slotId, photoId: photo.id, transform: savedPlacement.transform, kind: "cover" }],
  };
  const emptyCover = {
    frontSlotId: "front",
    backSlotId: "back",
    pageCount: 30,
    geometry: coverGeometries.front,
    spineOwner: "front",
    placements: [],
  };
  const emptySpread = {
    id: "spread",
    kind: "photos_only",
    templateId: "layout",
    bleedState: "disabled",
    bleedAvailable: false,
    slots: [],
    placements: [],
  };
  const fixedCamera = { id: "camera", code: "code", name: "Camera", kind: "fixed_lens" };
  const catalogLens = { id: "lens", code: "lens", name: "Lens", mount: "sony_e", coverage: "aps_c" };
  const editableCamera = {
    code: "  Camera code  ",
    name: "山 body",
    kind: "interchangeable_lens" as const,
    mount: "sony_e" as const,
    sensorFormat: "aps_c" as const,
  };
  const editableLens = { code: "Original lens code", name: "山 lens", mount: "nikon_z" as const, coverage: "full_frame" as const };
  const sharedCamera = { id: "camera", code: "Camera code", name: "Saved camera", kind: "fixed_lens" };
  const gearSelection = [{ cameraId: sharedCamera.id, lensIds: [] }];
  const editorialAlbum = {
    id: "album/id",
    title: "Saved title",
    year: 2026,
    createdAt: "2026-01-01T00:00:00Z",
    synopsis: "  山\n\n ",
    authors: ["Cosmin", "Iacob"],
  };
  const albumSummary = {
    id: "00000000-0000-0000-0000-000000000001",
    year: 2026,
    title: "Journey of the Shepherds 2026",
    createdAt: "2026-10-24T12:00:00Z",
  };
  const albumPage = { albums: [albumSummary], page: 1, pageSize: 9, totalAlbums: 1, totalPages: 1 };
  const openedAlbum = { ...albumSummary, synopsis: "", authors: ["Cosmin", "Mara", "Iacob"] };
  const savedChapter = {
    id: "chapter",
    kind: "home",
    name: "Home",
    countries: ["ro"],
    start: "2026-01-01",
    end: "2026-12-31",
    sourceFolder: "/photos/Home",
    description: "",
  };
  const savedComposition = [
    { id: "opening", chapter: null },
    { id: "spread", chapter: "chapter" },
  ];
  const savedCountry = { id: "ro", name: "Romania", code: "RO" };
  const failedInventory = {
    photos: [],
    placedPhotoIds: [],
    counts: { unplaced: 0, total: 0 },
    processing: { state: "failed", unsupportedCount: 2, skippedCount: 1, issues: [{ stage: "cleanup", code: "cleanup_failed", filename: null }] },
  };
  const vacationDetails = {
    kind: "vacation" as const,
    name: "Kyoto",
    countries: ["jp"],
    start: "2025-12-31",
    end: "2026-01-01",
    sourceFolder: "/photos/Kyoto",
  };
  const homeDetails = { kind: "home" as const, countries: ["ro"], sourceFolder: "/photos/Home" };
  const photoTemplate = { id: "layout", name: "P", slots: [{ kind: "photo", x: 0, y: 0, width: 100, height: 100 }] };
  const printBlockers = [
    {
      code: "empty_description",
      severity: "blocking",
      target: { kind: "chapter", chapter: "coast" },
      message: "Coast: chapter description is empty.",
    },
  ] as const;
  const signal = new AbortController().signal;
  const readHeaders = { Accept: "application/json" };
  const writeHeaders = { Accept: "application/json", "Content-Type": "application/json" };
  const acknowledgedWithoutReadback = new AcknowledgedWriteError("The write was acknowledged, but its saved response could not be read.");
  const malformedObject = { name: "ValiError", message: "Invalid input: Received Object" };
  const malformedArray = { name: "ValiError", message: "Invalid input: Received Array" };
  const duplicatePlacement = { name: "Error", message: "Duplicate placement" };
  const transform = { x: 0, y: 0, zoom: 1, mirrored: false };
  type Client = ReturnType<typeof makeHttpAlbumClient>;

  it("should preserve the HTTP status when a proxy sends an HTML error page", async () => {
    const response = new Response("<h1>Bad gateway</h1>", { status: 502, headers: { "Content-Type": "text/html" } });
    const client = makeHttpAlbumClient(vi.fn<typeof fetch>().mockResolvedValue(response));

    await expect(client.readPhoto("photo")).rejects.toMatchObject({ name: "InvalidHttpErrorResponse", status: 502 });
  });

  it.each([
    {
      projection: "photo",
      response: photo,
      read: (client: Client) => client.readPhoto(photo.id),
      saved: photo,
      request: ["/api/photos/photo%2Fid", { method: "GET", headers: readHeaders }],
    },
    {
      projection: "chapter inventory",
      response: savedInventory,
      read: (client: Client) => client.readChapterPhotos("chapter", signal),
      saved: savedInventory,
      request: ["/api/chapters/chapter/photos", { method: "GET", headers: readHeaders, signal }],
    },
    {
      projection: "spread placements",
      response: savedSpreadWire,
      read: (client: Client) => client.readPlacements("album", { kind: "spread", id: savedSpreadWire.id }),
      saved: savedSpread,
      request: ["/api/albums/album/spreads/spread", { method: "GET", headers: readHeaders }],
    },
    {
      projection: "cover placements",
      response: cover,
      read: (client: Client) => client.readPlacements("album", { kind: "cover" }),
      saved: savedCover,
      request: ["/api/albums/album/cover", { method: "GET", headers: readHeaders }],
    },
  ])(
    "should translate the complete saved $projection without recomputing geometry, text or photo availability",
    async ({ response, read, saved, request }) => {
      const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify(response)));

      const value = await read(makeHttpAlbumClient(fetchResource));

      expect({ value, requests: fetchResource.mock.calls }).toEqual({ value: saved, requests: [request] });
    },
  );

  it.each([
    {
      reason: "unknown spread kind",
      reader: "readSpreadPlacements",
      body: { ...savedSpreadWire, kind: "unknown" },
      failure: { name: "ValiError", message: 'Invalid type: Expected ("album_start" | "chapter_start" | "photos_only") but received "unknown"' },
    },
    {
      reason: "unknown chapter kind",
      reader: "readChapters",
      body: {
        chapters: [
          {
            id: "chapter",
            kind: "unknown",
            name: "Kyoto",
            countries: ["jp"],
            start: "2026-04-02",
            end: "2026-04-14",
            sourceFolder: "/photos/Kyoto",
            description: "",
          },
        ],
      },
      failure: { name: "ValiError", message: 'Invalid type: Expected ("vacation" | "home") but received "unknown"' },
    },
    {
      reason: "mismatched spread identity",
      reader: "readSpreadPlacements",
      body: { ...savedSpreadWire, id: "foreign" },
      failure: { name: "Error", message: "Unexpected spread identity" },
    },
    {
      reason: "duplicate placement identity",
      reader: "readSpreadPlacements",
      body: { ...savedSpreadWire, placements: [savedPlacement, savedPlacement] },
      failure: duplicatePlacement,
    },
    {
      reason: "duplicate placement slot",
      reader: "readSpreadPlacements",
      body: { ...savedSpreadWire, placements: [savedPlacement, { ...savedPlacement, id: "other" }] },
      failure: duplicatePlacement,
    },
    {
      reason: "duplicate placed photo",
      reader: "readSpreadPlacements",
      body: {
        ...savedSpreadWire,
        slots: [photoSlot, { ...photoSlot, id: "other" }],
        placements: [savedPlacement, { ...savedPlacement, id: "other", slotId: "other" }],
      },
      failure: duplicatePlacement,
    },
    {
      reason: "missing photo slot",
      reader: "readSpreadPlacements",
      body: { ...savedSpreadWire, placements: [{ ...savedPlacement, slotId: "foreign" }] },
      failure: malformedObject,
    },
    {
      reason: "duplicate slot identity",
      reader: "readSpreadPlacements",
      body: { ...savedSpreadWire, slots: [photoSlot, photoSlot] },
      failure: malformedObject,
    },
    {
      reason: "duplicate bleed direction",
      reader: "readSpreadPlacements",
      body: { ...savedSpreadWire, slots: [{ ...photoSlot, bleed: ["left", "left"] }] },
      failure: malformedArray,
    },
    { reason: "overlapping cover faces", reader: "readCoverPlacements", body: { ...cover, backSlotId: "slot" }, failure: malformedObject },
    {
      reason: "foreign cover placement",
      reader: "readCoverPlacements",
      body: { ...cover, placements: [{ ...savedPlacement, slotId: "foreign" }] },
      failure: malformedObject,
    },
    {
      reason: "spine outside cover",
      reader: "readCoverPlacements",
      body: { ...cover, geometry: { ...cover.geometry, spineWidth: cover.geometry.width } },
      failure: malformedObject,
    },
    {
      reason: "incorrect photo total",
      reader: "readChapterPhotos",
      body: { ...savedInventory, counts: { total: 2, unplaced: 0 } },
      failure: malformedObject,
    },
    {
      reason: "unplaced exceeds total",
      reader: "readChapterPhotos",
      body: { ...savedInventory, counts: { total: 1, unplaced: 2 } },
      failure: malformedObject,
    },
    {
      reason: "duplicate inventory photo",
      reader: "readChapterPhotos",
      body: { ...savedInventory, photos: [photo, photo], counts: { total: 2, unplaced: 1 } },
      failure: malformedObject,
    },
    {
      reason: "duplicate placed identity",
      reader: "readChapterPhotos",
      body: { ...savedInventory, placedPhotoIds: [photo.id, photo.id] },
      failure: malformedObject,
    },
    {
      reason: "foreign placed identity",
      reader: "readChapterPhotos",
      body: { ...savedInventory, placedPhotoIds: ["foreign"] },
      failure: malformedObject,
    },
    {
      reason: "inconsistent availability",
      reader: "readChapterPhotos",
      body: { ...savedInventory, counts: { total: 1, unplaced: 1 } },
      failure: malformedObject,
    },
    {
      reason: "invalid camera-local day",
      reader: "readChapterPhotos",
      body: { ...savedInventory, photos: [{ ...photo, capturedLocal: "2026-02-30T12:30" }] },
      failure: { name: "ValiError", message: 'Invalid input: Received "2026-02-30T12:30"' },
    },
    {
      reason: "duplicate camera",
      reader: "readGearCatalog",
      body: { cameras: [fixedCamera, fixedCamera], lenses: [] },
      failure: malformedObject,
    },
    { reason: "duplicate lens", reader: "readGearCatalog", body: { cameras: [], lenses: [catalogLens, catalogLens] }, failure: malformedObject },
    {
      reason: "fixed camera with mount",
      reader: "readGearCatalog",
      body: { cameras: [{ ...fixedCamera, mount: null }], lenses: [] },
      failure: malformedObject,
    },
    {
      reason: "fixed camera with sensor",
      reader: "readGearCatalog",
      body: { cameras: [{ ...fixedCamera, sensorFormat: null }], lenses: [] },
      failure: malformedObject,
    },
    {
      reason: "duplicate selected lens",
      reader: "readChapterGear",
      body: { cameras: [{ cameraId: "camera", lensIds: ["lens", "lens"] }] },
      failure: malformedArray,
    },
    {
      reason: "duplicate selected camera",
      reader: "readChapterGear",
      body: {
        cameras: [
          { cameraId: "camera", lensIds: [] },
          { cameraId: "camera", lensIds: [] },
        ],
      },
      failure: malformedArray,
    },
  ] as const)("should reject $reason without publishing an incoherent saved view", async ({ reader, body, failure }) => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify(body)));
    const client = makeHttpAlbumClient(fetchResource);
    const reads = {
      readChapters: () => client.readChapters("album", signal),
      readSpreadPlacements: () => client.readPlacements("album", { kind: "spread", id: "spread" }),
      readCoverPlacements: () => client.readPlacements("album", { kind: "cover" }),
      readGearCatalog: () => client.readGearCatalog(),
      readChapterGear: () => client.readChapterGear({ albumId: "album", chapterId: "chapter" }),
      readChapterPhotos: () => client.readChapterPhotos("chapter", signal),
    };

    await expect(reads[reader]()).rejects.toMatchObject(failure);
    expect(fetchResource).toHaveBeenCalledOnce();
  });

  it.each([{ scheduling: "completed" }, { scheduling: "failed" }, {}])(
    "should retain acknowledged uncertainty for a malformed import receipt %j",
    async (body) => {
      const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify(body), { status: 202 }));

      await expect(makeHttpAlbumClient(fetchResource).refreshPhotos("chapter")).rejects.toStrictEqual(acknowledgedWithoutReadback);

      expect(fetchResource).toHaveBeenCalledOnce();
    },
  );

  it("should reject invalid author selections even after a write was acknowledged", async () => {
    const album = { id: "album", year: 2026, title: "Title", synopsis: "", createdAt: "now", authors: ["Mara", "Mara"] };
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify(album)));

    await expect(makeHttpAlbumClient(fetchResource).saveAuthors("album", ["Mara"])).rejects.toStrictEqual(acknowledgedWithoutReadback);
    expect(fetchResource).toHaveBeenCalledOnce();
  });

  it.each([
    {
      command: "bleed",
      composition: "cover",
      context: { kind: "cover" as const },
      edit: { operation: "bleed", enabled: true } satisfies PlacementEdit,
      failure: new Error("Bleed selection belongs to interior spreads"),
    },
    {
      command: "caption corners",
      composition: "cover",
      context: { kind: "cover" as const },
      edit: { operation: "captionCorner", placementId: "placement", captionCorner: "top_left" } satisfies PlacementEdit,
      failure: new Error("Caption corners belong to interior placements"),
    },
    {
      command: "spine ownership",
      composition: "spread",
      context: { kind: "spread" as const, id: "spread" },
      edit: { operation: "spineOwner", owner: "back" } satisfies PlacementEdit,
      failure: new Error("Spine ownership belongs to the cover"),
    },
  ])("should reject $command on the $composition before issuing a write", async ({ context, edit, failure }) => {
    const fetchResource = vi.fn<typeof fetch>();

    const editing = makeHttpAlbumClient(fetchResource).editPlacements("album", context, edit);

    await expect(editing).rejects.toStrictEqual(failure);
    expect(fetchResource).not.toHaveBeenCalled();
  });

  it.each([
    {
      composition: "spread bleed",
      response: savedSpreadWire,
      context: { kind: "spread" as const, id: "spread" },
      edit: { operation: "bleed", enabled: true } satisfies PlacementEdit,
      request: ["/api/albums/album/spreads/spread/bleed", "PUT", '{"enabled":true}'],
    },
    {
      composition: "cover spine ownership",
      response: cover,
      context: { kind: "cover" as const },
      edit: { operation: "spineOwner", owner: "back" } satisfies PlacementEdit,
      request: ["/api/albums/album/cover/spine-owner", "PUT", '{"owner":"back"}'],
    },
  ])("should save $composition through its composition resource", async ({ response, context, edit, request }) => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify(response)));

    await makeHttpAlbumClient(fetchResource).editPlacements("album", context, edit);

    expect(fetchResource.mock.calls.map(([url, init]) => [url, init?.method, init?.body])).toEqual([request]);
  });

  it("should download the complete saved book with one public read and no editing credentials", async () => {
    const book = { formatVersion: 1, album: { title: "Țară" }, interior: {}, cover: {}, sources: [], chapters: [], gear: {}, warnings: [] };
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify(book)));

    expect(JSON.parse((await makeHttpAlbumClient(fetchResource).exportBook("album/id")).content)).toEqual(book);
    expect(fetchResource.mock.calls).toEqual([["/api/albums/album%2Fid/indesign-export", { method: "GET", headers: readHeaders }]]);
  });

  it("should retain all print blockers", async () => {
    const fetchResource = vi
      .fn<typeof fetch>()
      .mockResolvedValue(new Response(JSON.stringify({ code: "export_blocked", issues: printBlockers }), { status: 422 }));

    await expect(makeHttpAlbumClient(fetchResource).exportBook("book")).rejects.toEqual(new BookExportBlocked(printBlockers));
    expect(fetchResource).toHaveBeenCalledOnce();
  });

  it("should acquire saved state again when the reader retries a blocked export", async () => {
    const fetchResource = vi
      .fn<typeof fetch>()
      .mockResolvedValueOnce(new Response(JSON.stringify({ code: "export_blocked", issues: printBlockers }), { status: 422 }))
      .mockResolvedValueOnce(new Response(JSON.stringify({ code: "album_not_found" }), { status: 404 }));
    const client = makeHttpAlbumClient(fetchResource);
    await client.exportBook("book").catch(() => undefined);

    const retry = client.exportBook("book");

    await expect(retry).rejects.toStrictEqual(new AlbumRequestError(404, undefined, "album_not_found"));
    expect(fetchResource).toHaveBeenCalledTimes(2);
  });

  it.each([
    { output: "not JSON", failure: { name: "SyntaxError", message: `Unexpected token 'o', "not JSON" is not valid JSON` } },
    { output: '{"formatVersion":2}', failure: { name: "ValiError", message: "Invalid type: Expected 1 but received 2" } },
    { output: '{"formatVersion":1,"album":null}', failure: { name: "ValiError", message: "Invalid type: Expected Object but received null" } },
  ])("should reject malformed print output $output without treating its read as an acknowledged mutation", async ({ output, failure }) => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(output));

    await expect(makeHttpAlbumClient(fetchResource).exportBook("book")).rejects.toMatchObject(failure);
    expect(fetchResource).toHaveBeenCalledOnce();
  });

  it.each([
    { operation: "create", returnedId: "", status: 201, write: (client: Client) => client.createChapter("album", homeDetails) },
    {
      operation: "update",
      returnedId: "",
      status: 200,
      write: (client: Client) => client.updateChapter({ albumId: "album", chapterId: "chapter", details: homeDetails }),
    },
    {
      operation: "update",
      returnedId: "another-chapter",
      status: 200,
      write: (client: Client) => client.updateChapter({ albumId: "album", chapterId: "chapter", details: homeDetails }),
    },
  ])(
    "should retain acknowledgement for $operation returning identity '$returnedId' without another request",
    async ({ returnedId, status, write }) => {
      const fetchResource = vi
        .fn<typeof fetch>()
        .mockResolvedValue(new Response(JSON.stringify({ id: returnedId, scheduling: "not-requested" }), { status }));

      await expect(write(makeHttpAlbumClient(fetchResource))).rejects.toStrictEqual(acknowledgedWithoutReadback);
      expect(fetchResource).toHaveBeenCalledOnce();
    },
  );

  it.each([{ code: "catalog_conflict" }, { code: "invalidates_selection" }, { code: "camera_used" }, { code: "lens_used" }])(
    "should preserve catalog rejection $code without retrying its mutation",
    async ({ code }) => {
      const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify({ code }), { status: 409 }));
      const client = makeHttpAlbumClient(fetchResource);

      await expect(client.deleteCamera("camera")).rejects.toStrictEqual(new RejectedWriteError(409, undefined, code));
      expect(fetchResource).toHaveBeenCalledOnce();
    },
  );

  it.each([
    {
      operation: "create a camera",
      buildResponse: () => new Response(JSON.stringify({ id: "camera/id", ...editableCamera }), { status: 201 }),
      invoke: (client: Client) => client.createCamera(editableCamera),
      result: { id: "camera/id", ...editableCamera },
      request: ["/api/cameras", "POST", JSON.stringify(editableCamera)],
    },
    {
      operation: "update a camera",
      buildResponse: () => new Response(null, { status: 204 }),
      invoke: (client: Client) => client.updateCamera("camera/id", editableCamera),
      result: undefined,
      request: ["/api/cameras/camera%2Fid", "PUT", JSON.stringify(editableCamera)],
    },
    {
      operation: "delete a camera",
      buildResponse: () => new Response(null, { status: 204 }),
      invoke: (client: Client) => client.deleteCamera("camera/id"),
      result: undefined,
      request: ["/api/cameras/camera%2Fid", "DELETE", undefined],
    },
    {
      operation: "create a lens",
      buildResponse: () => new Response(JSON.stringify({ id: "lens/id", ...editableLens }), { status: 201 }),
      invoke: (client: Client) => client.createLens(editableLens),
      result: { id: "lens/id", ...editableLens },
      request: ["/api/lenses", "POST", JSON.stringify(editableLens)],
    },
    {
      operation: "update a lens",
      buildResponse: () => new Response(null, { status: 204 }),
      invoke: (client: Client) => client.updateLens("lens/id", editableLens),
      result: undefined,
      request: ["/api/lenses/lens%2Fid", "PUT", JSON.stringify(editableLens)],
    },
    {
      operation: "delete a lens",
      buildResponse: () => new Response(null, { status: 204 }),
      invoke: (client: Client) => client.deleteLens("lens/id"),
      result: undefined,
      request: ["/api/lenses/lens%2Fid", "DELETE", undefined],
    },
    {
      operation: "read the shared gear catalog",
      buildResponse: () => new Response(JSON.stringify({ cameras: [sharedCamera], lenses: [] })),
      invoke: (client: Client) => client.readGearCatalog(),
      result: { cameras: [sharedCamera], lenses: [] },
      request: ["/api/gear", "GET", undefined],
    },
    {
      operation: "read scoped chapter gear",
      buildResponse: () => new Response(JSON.stringify({ cameras: gearSelection })),
      invoke: (client: Client) => client.readChapterGear({ albumId: "album/id", chapterId: "chapter/id" }),
      result: gearSelection,
      request: ["/api/albums/album%2Fid/chapters/chapter%2Fid/gear", "GET", undefined],
    },
    {
      operation: "replace scoped chapter gear",
      buildResponse: () => new Response(null, { status: 204 }),
      invoke: (client: Client) => client.saveChapterGear({ albumId: "album/id", chapterId: "chapter/id", cameras: gearSelection }),
      result: undefined,
      request: ["/api/albums/album%2Fid/chapters/chapter%2Fid/gear", "PUT", JSON.stringify({ cameras: gearSelection })],
    },
    {
      operation: "save the synopsis",
      buildResponse: () => new Response(JSON.stringify(editorialAlbum)),
      invoke: (client: Client) => client.saveSynopsis(editorialAlbum.id, editorialAlbum.synopsis),
      result: editorialAlbum,
      request: ["/api/albums/album%2Fid/synopsis", "PUT", JSON.stringify({ text: editorialAlbum.synopsis })],
    },
    {
      operation: "save the authors",
      buildResponse: () => new Response(JSON.stringify(editorialAlbum)),
      invoke: (client: Client) => client.saveAuthors(editorialAlbum.id, ["Cosmin", "Iacob"]),
      result: editorialAlbum,
      request: ["/api/albums/album%2Fid/authors", "PUT", '{"authors":["Cosmin","Iacob"]}'],
    },
    {
      operation: "save a chapter description",
      buildResponse: () => new Response(null, { status: 204 }),
      invoke: (client: Client) => client.saveDescription({ albumId: editorialAlbum.id, chapterId: "chapter/id", text: "" }),
      result: undefined,
      request: ["/api/albums/album%2Fid/chapters/chapter%2Fid/description", "PUT", '{"text":""}'],
    },
    {
      operation: "save a caption",
      buildResponse: () => new Response(null, { status: 204 }),
      invoke: (client: Client) => client.saveCaption({ chapterId: "chapter/id", photoId: "photo/id", text: "  山\n\n " }),
      result: undefined,
      request: ["/api/chapters/chapter%2Fid/photos/photo%2Fid/caption", "PUT", JSON.stringify({ text: "  山\n\n " })],
    },
    {
      operation: "read the photos-only template catalog",
      buildResponse: () => new Response(JSON.stringify({ templates: [photoTemplate] })),
      invoke: (client: Client) => client.readTemplates("photos_only"),
      result: [photoTemplate],
      request: ["/api/templates/photos-only", "GET", undefined],
    },
    {
      operation: "add a spread after the chapter opening",
      buildResponse: () => new Response('{"id":"new"}', { status: 201 }),
      invoke: (client: Client) => client.addSpread({ albumId: "album/id", chapterId: "chapter/id", afterSpreadId: "opening" }),
      result: "new",
      request: ["/api/albums/album%2Fid/chapters/chapter%2Fid/spreads", "POST", '{"afterSpreadId":"opening"}'],
    },
    {
      operation: "replace the chapter composition",
      buildResponse: () => new Response(null, { status: 204 }),
      invoke: (client: Client) =>
        client.replaceChapterComposition({
          albumId: "album/id",
          chapterId: "chapter",
          expectedSpreadIds: ["opening", "before", "new"],
          spreadIds: ["opening", "new", "before"],
        }),
      result: undefined,
      request: [
        "/api/albums/album%2Fid/chapters/chapter/composition",
        "PUT",
        '{"expectedSpreadIds":["opening","before","new"],"spreadIds":["opening","new","before"]}',
      ],
    },
    {
      operation: "change an occupied spread template after explicit confirmation",
      buildResponse: () => new Response('{"id":"new","templateId":"layout"}'),
      invoke: (client: Client) =>
        client.changeSpreadTemplate({ albumId: "album/id", spreadId: "new", templateId: "layout", confirmPlacements: true }),
      result: undefined,
      request: ["/api/albums/album%2Fid/spreads/new/template?confirmPlacements=true", "PUT", '{"templateId":"layout"}'],
    },
    {
      operation: "delete an occupied spread after explicit confirmation",
      buildResponse: () => new Response(null, { status: 204 }),
      invoke: (client: Client) => client.deleteSpread({ albumId: "album/id", spreadId: "new", confirmPlacements: true }),
      result: undefined,
      request: ["/api/albums/album%2Fid/spreads/new?confirmPlacements=true", "DELETE", undefined],
    },
    {
      operation: "list the first album page",
      buildResponse: () => new Response(JSON.stringify(albumPage)),
      invoke: (client: Client) => client.list(1),
      result: albumPage,
      request: ["/api/albums?page=1", "GET", undefined],
    },
    {
      operation: "create an album for an immutable year",
      buildResponse: () => new Response(JSON.stringify(albumSummary), { status: 201 }),
      invoke: (client: Client) => client.create(albumSummary.year),
      result: albumSummary,
      request: ["/api/albums", "POST", '{"year":2026}'],
    },
    {
      operation: "open an album",
      buildResponse: () => new Response(JSON.stringify(openedAlbum)),
      invoke: (client: Client) => client.open(albumSummary.id),
      result: openedAlbum,
      request: [`/api/albums/${albumSummary.id}`, "GET", undefined],
    },
    {
      operation: "rename an album with a free-form title",
      buildResponse: () => new Response(JSON.stringify({ ...albumSummary, title: "Asian capitals" })),
      invoke: (client: Client) => client.rename(albumSummary.id, "Asian capitals"),
      result: { ...albumSummary, title: "Asian capitals" },
      request: [`/api/albums/${albumSummary.id}`, "PATCH", '{"title":"Asian capitals"}'],
    },
    {
      operation: "read the photo source root",
      buildResponse: () => new Response('{"photoRoot":"/nas/photos"}'),
      invoke: (client: Client) => client.readPhotoSource(signal),
      result: "/nas/photos",
      request: ["/api/photo-source", "GET", undefined],
    },
    {
      operation: "create a vacation chapter with every vacation input",
      buildResponse: () => new Response(JSON.stringify({ id: "vacation", scheduling: "failed" }), { status: 201 }),
      invoke: (client: Client) => client.createChapter("album/id", vacationDetails),
      result: { id: "vacation", scheduling: "failed" },
      request: ["/api/albums/album%2Fid/chapters", "POST", JSON.stringify(vacationDetails)],
    },
    {
      operation: "update a vacation chapter with every vacation input",
      buildResponse: () => new Response(JSON.stringify({ id: "chapter/id", scheduling: "not-requested" })),
      invoke: (client: Client) => client.updateChapter({ albumId: "album/id", chapterId: "chapter/id", details: vacationDetails }),
      result: { id: "chapter/id", scheduling: "not-requested" },
      request: [
        "/api/albums/album%2Fid/chapters/chapter%2Fid",
        "PUT",
        JSON.stringify({
          name: vacationDetails.name,
          start: vacationDetails.start,
          end: vacationDetails.end,
          kind: "vacation",
          countries: vacationDetails.countries,
          sourceFolder: vacationDetails.sourceFolder,
        }),
      ],
    },
    {
      operation: "create a home chapter with only home inputs",
      buildResponse: () => new Response(JSON.stringify({ id: "home", scheduling: "queued" }), { status: 201 }),
      invoke: (client: Client) => client.createChapter("album/id", homeDetails),
      result: { id: "home", scheduling: "queued" },
      request: ["/api/albums/album%2Fid/chapters", "POST", JSON.stringify(homeDetails)],
    },
    {
      operation: "update a home chapter with only home inputs",
      buildResponse: () => new Response(JSON.stringify({ id: "home", scheduling: "coalesced" })),
      invoke: (client: Client) => client.updateChapter({ albumId: "album/id", chapterId: "home", details: homeDetails }),
      result: { id: "home", scheduling: "coalesced" },
      request: ["/api/albums/album%2Fid/chapters/home", "PUT", JSON.stringify(homeDetails)],
    },
    {
      operation: "read a failed chapter inventory",
      buildResponse: () => new Response(JSON.stringify(failedInventory)),
      invoke: (client: Client) => client.readChapterPhotos("chapter/id", signal),
      result: failedInventory,
      request: ["/api/chapters/chapter%2Fid/photos", "GET", undefined],
    },
    {
      operation: "queue Refresh without a request body",
      buildResponse: () => new Response('{"scheduling":"queued"}', { status: 202 }),
      invoke: (client: Client) => client.refreshPhotos("chapter/id"),
      result: "queued",
      request: ["/api/chapters/chapter%2Fid/photo-import", "PUT", undefined],
    },
    {
      operation: "coalesce Refresh without a request body",
      buildResponse: () => new Response('{"scheduling":"coalesced"}', { status: 202 }),
      invoke: (client: Client) => client.refreshPhotos("chapter/id"),
      result: "coalesced",
      request: ["/api/chapters/chapter%2Fid/photo-import", "PUT", undefined],
    },
  ])("should $operation with its exact request and complete acknowledgement", async ({ buildResponse, invoke, result, request }) => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(buildResponse());

    const value = await invoke(makeHttpAlbumClient(fetchResource));

    expect({ value, requests: fetchResource.mock.calls.map(([url, init]) => [url, init?.method, init?.body]) }).toEqual({
      value: result,
      requests: [request],
    });
  });

  it.each([
    {
      request: "album creation with a body",
      buildResponse: () => new Response(JSON.stringify(albumSummary), { status: 201 }),
      invoke: (client: Client) => client.create(albumSummary.year),
      init: { method: "POST", headers: writeHeaders, body: '{"year":2026}' },
    },
    {
      request: "Refresh without a body",
      buildResponse: () => new Response('{"scheduling":"queued"}', { status: 202 }),
      invoke: (client: Client) => client.refreshPhotos("chapter/id"),
      init: { method: "PUT", headers: readHeaders },
    },
  ])("should declare a JSON content type only for $request", async ({ buildResponse, invoke, init }) => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(buildResponse());

    await invoke(makeHttpAlbumClient(fetchResource));

    expect(fetchResource.mock.calls.map(([, sent]) => sent)).toEqual([init]);
  });

  it("should expose the occupied placement count until explicit confirmation", async () => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response('{"code":"spread_occupied","placements":7}', { status: 409 }));

    const change = makeHttpAlbumClient(fetchResource).changeSpreadTemplate({
      albumId: "album/id",
      spreadId: "new",
      templateId: "layout",
      confirmPlacements: false,
    });

    await expect(change).rejects.toStrictEqual(new SpreadOccupiedError(7));
    expect(fetchResource.mock.calls.map(([url]) => url)).toEqual(["/api/albums/album%2Fid/spreads/new/template"]);
  });

  it.each(["not JSON", '{"id":"album"}'])("should distinguish acknowledged malformed saved metadata %s from an uncertain write", async (body) => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(body, { status: 200 }));
    const client = makeHttpAlbumClient(fetchResource);

    await expect(client.saveSynopsis("album", "Draft")).rejects.toStrictEqual(acknowledgedWithoutReadback);
    expect(fetchResource).toHaveBeenCalledOnce();
  });

  it.each(["top_left", "top_right", "bottom_left", "bottom_right"] as const)(
    "should save %s independently and publish the complete saved spread",
    async (captionCorner) => {
      const savedTransform = { x: 3, y: 4, zoom: 2, mirrored: true };
      const slot = { id: "slot", kind: "photo", x: 0, y: 0, width: 100, height: 100 };
      const presentation = { bleed: [], contentBox: { x: 1, y: 1, width: 98, height: 98 }, visibleBox: { x: 1, y: 1, width: 98, height: 98 } };
      const placement = { id: "placement", slotId: slot.id, photoId: "photo", captionCorner, transform: savedTransform };
      const wire = {
        id: "spread/id",
        kind: "photos_only",
        templateId: "template",
        bleedState: "disabled",
        bleedAvailable: true,
        slots: [{ ...slot, ...presentation }],
        placements: [placement],
      };
      const saved = {
        kind: "spread",
        id: wire.id,
        layout: { kind: wire.kind, templateId: wire.templateId, bleed: { state: "disabled", available: true }, slots: [{ ...slot, presentation }] },
        placements: [{ kind: "spread", ...placement }],
      };
      const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify(wire)));
      const client = makeHttpAlbumClient(fetchResource);

      const savedPlacementSnapshot = await client.editPlacements(
        "album/id",
        { kind: "spread", id: wire.id },
        { operation: "captionCorner", placementId: placement.id, captionCorner },
      );

      expect({ savedPlacementSnapshot, requests: fetchResource.mock.calls }).toEqual({
        savedPlacementSnapshot: saved,
        requests: [
          [
            "/api/albums/album%2Fid/spreads/spread%2Fid/placements/placement",
            {
              method: "PATCH",
              headers: writeHeaders,
              body: JSON.stringify({ captionCorner }),
            },
          ],
        ],
      });
    },
  );

  it.each([
    {
      resource: "chapters",
      response: { chapters: [savedChapter] },
      read: (client: Client) => client.readChapters("album", signal),
      saved: [savedChapter],
    },
    {
      resource: "composition",
      response: { spreads: savedComposition },
      read: (client: Client) => client.readComposition("album", signal),
      saved: savedComposition,
    },
    {
      resource: "spread",
      response: { ...emptySpread, kind: "chapter_start" },
      read: (client: Client) => client.readPlacements("album", { kind: "spread", id: "spread" }, signal),
      saved: {
        id: emptySpread.id,
        kind: "spread",
        layout: { kind: "chapter_start", templateId: emptySpread.templateId, bleed: { state: "disabled", available: false }, slots: [] },
        placements: [],
      },
    },
    {
      resource: "countries",
      response: { countries: [savedCountry] },
      read: (client: Client) => client.readCountries(signal),
      saved: [savedCountry],
    },
  ])("should decode populated $resource with the caller's cancellation", async ({ response, read, saved }) => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify(response)));

    const value = await read(makeHttpAlbumClient(fetchResource));

    expect({ value, signals: fetchResource.mock.calls.map(([, init]) => init?.signal) }).toEqual({ value: saved, signals: [signal] });
  });

  it.each(
    [
      { composition: "cover", context: { kind: "cover" as const }, response: emptyCover, resource: "/api/albums/album/cover/placements" },
      {
        composition: "spread",
        context: { kind: "spread" as const, id: "spread" },
        response: emptySpread,
        resource: "/api/albums/album/spreads/spread/placements",
      },
    ].flatMap((composition) =>
      [
        {
          operation: "place",
          edit: { operation: "place", slotId: "slot", photoId: "photo" } satisfies PlacementEdit,
          path: "",
          method: "POST",
          body: '{"slotId":"slot","photoId":"photo"}',
        },
        {
          operation: "adjust",
          edit: { operation: "adjust", placementId: "p", transform } satisfies PlacementEdit,
          path: "/p",
          method: "PATCH",
          body: JSON.stringify({ transform }),
        },
        {
          operation: "move",
          edit: { operation: "move", placementId: "p", slotId: "other" } satisfies PlacementEdit,
          path: "/p",
          method: "PATCH",
          body: '{"slotId":"other"}',
        },
        {
          operation: "remove",
          edit: { operation: "remove", placementId: "p" } satisfies PlacementEdit,
          path: "/p",
          method: "DELETE",
          body: undefined,
        },
      ].map((edit) => ({ ...composition, ...edit })),
    ),
  )(
    "should $operation a $composition placement through its individual resource without an operation envelope",
    async ({ context, response, resource, edit, path, method, body }) => {
      const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify(response)));

      await makeHttpAlbumClient(fetchResource).editPlacements("album", context, edit);

      expect(fetchResource.mock.calls.map(([url, init]) => [url, init?.method, init?.body])).toEqual([[`${resource}${path}`, method, body]]);
    },
  );

  it.each([
    { reason: "the spread is not displayed", spreads: [], target: "missing", direction: "earlier" as const, failure: "This spread cannot be moved" },
    {
      reason: "the spread opens the album",
      spreads: [buildAlbumOpening("opening")],
      target: "opening",
      direction: "later" as const,
      failure: "This spread cannot be moved",
    },
    {
      reason: "the spread opens its chapter",
      spreads: [buildPhotoSpread("opening"), buildPhotoSpread("first")],
      target: "opening",
      direction: "later" as const,
      failure: "No neighboring photo spread",
    },
    {
      reason: "the earlier neighbor opens the chapter",
      spreads: [buildPhotoSpread("opening"), buildPhotoSpread("first")],
      target: "first",
      direction: "earlier" as const,
      failure: "No neighboring photo spread",
    },
    {
      reason: "no later chapter spread exists",
      spreads: [buildPhotoSpread("opening"), buildPhotoSpread("first")],
      target: "first",
      direction: "later" as const,
      failure: "No neighboring photo spread",
    },
  ])("should reject moving $target $direction when $reason", ({ spreads, target, direction, failure }) => {
    expect(() => buildChapterReorder(spreads, target, direction)).toThrow(new Error(failure));
  });

  it("should replace complete chapter membership when moving later while retaining unrelated chapter members", async () => {
    const displayed = ["opening", "first", "second"].map(buildPhotoSpread);
    const replacement = buildChapterReorder(displayed, "first", "later");
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValueOnce(new Response(null, { status: 204 }));

    await makeHttpAlbumClient(fetchResource).replaceChapterComposition({
      albumId: "album",
      chapterId: replacement.chapter,
      expectedSpreadIds: replacement.expectedSpreadIds,
      spreadIds: replacement.spreadIds,
    });

    expect(fetchResource.mock.calls.map(([, init]) => init?.body)).toEqual([
      '{"expectedSpreadIds":["opening","first","second"],"spreadIds":["opening","second","first"]}',
    ]);
  });

  it("should expose a changed observed composition without reacquiring or replaying a resource replacement", async () => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response('{"code":"composition_changed"}', { status: 409 }));

    const replacement = makeHttpAlbumClient(fetchResource).replaceChapterComposition({
      albumId: "album",
      chapterId: "chapter",
      expectedSpreadIds: ["opening", "first", "second"],
      spreadIds: ["opening", "second", "first"],
    });

    await expect(replacement).rejects.toStrictEqual(new RejectedWriteError(409, undefined, "composition_changed"));
    expect(fetchResource).toHaveBeenCalledOnce();
  });

  it.each([
    { catalog: "no slots", slots: [] },
    { catalog: "only text slots", slots: [{ kind: "text", x: 0, y: 0, width: 100, height: 100 }] },
  ])("should reject a template catalog with $catalog", async ({ slots }) => {
    const fetchResource = vi
      .fn<typeof fetch>()
      .mockResolvedValue(new Response(JSON.stringify({ templates: [{ id: "invalid", name: "Invalid", slots }] })));

    await expect(makeHttpAlbumClient(fetchResource).readTemplates("album_start")).rejects.toMatchObject(malformedArray);
  });

  it.each([{ placements: 0 }, { placements: 1.5 }])(
    "should reject an occupied spread count of $placements at the HTTP boundary",
    async ({ placements }) => {
      const fetchResource = vi
        .fn<typeof fetch>()
        .mockResolvedValue(new Response(JSON.stringify({ code: "spread_occupied", placements }), { status: 409 }));

      const deletion = makeHttpAlbumClient(fetchResource).deleteSpread({ albumId: "album", spreadId: "spread", confirmPlacements: false });

      await expect(deletion).rejects.toStrictEqual(new Error("Invalid placement count"));
      expect(fetchResource.mock.calls.map(([url]) => url)).toEqual(["/api/albums/album/spreads/spread"]);
    },
  );

  it.each([
    { status: 400, failure: "a blank title", body: { message: "Title is blank" }, error: new AlbumRequestError(400, "Title is blank") },
    { status: 404, failure: "a missing album", body: { code: "album_not_found" }, error: new AlbumRequestError(404, undefined, "album_not_found") },
    {
      status: 404,
      failure: "a missing spread",
      body: { code: "spread_not_found" },
      error: new AlbumRequestError(404, undefined, "spread_not_found"),
    },
    { status: 500, failure: "a service failure", body: { code: "service_failure" }, error: new AlbumRequestError(500, undefined, "service_failure") },
  ])("should preserve HTTP $status for $failure without exposing success", async ({ status, body, error }) => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify(body), { status }));

    await expect(makeHttpAlbumClient(fetchResource).open("missing")).rejects.toStrictEqual(error);
  });

  it.each([
    { code: "mutation_uncertain", failure: new AlbumRequestError(500, undefined, "mutation_uncertain") },
    { code: "service_failure", failure: new RejectedWriteError(500, undefined, "service_failure") },
  ])("should preserve the rename outcome code $code", async ({ code, failure }) => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify({ code }), { status: 500 }));

    await expect(makeHttpAlbumClient(fetchResource).rename("album", "Revised title")).rejects.toStrictEqual(failure);
  });

  it.each<{ status: number; code: string | undefined; outcome: string; failure: AlbumRequestError }>([
    { status: 422, code: "invalid_spread", outcome: "rejected", failure: new RejectedWriteError(422, undefined, "invalid_spread") },
    { status: 500, code: "service_failure", outcome: "rejected", failure: new RejectedWriteError(500, undefined, "service_failure") },
    { status: 500, code: "mutation_uncertain", outcome: "uncertain", failure: new AlbumRequestError(500, undefined, "mutation_uncertain") },
    { status: 502, code: undefined, outcome: "uncertain", failure: new AlbumRequestError(502) },
  ])("should classify a spread write failure with status $status and code $code as $outcome", async ({ status, code, failure }) => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response(JSON.stringify({ code }), { status }));

    const addition = makeHttpAlbumClient(fetchResource).addSpread({ albumId: "album", chapterId: "chapter", afterSpreadId: "spread" });

    await expect(addition).rejects.toStrictEqual(failure);
  });

  it("should not assume a failed album creation left no changes", async () => {
    const response = new Response('{"code":"service_failure"}', { status: 500 });
    const client = makeHttpAlbumClient(vi.fn<typeof fetch>().mockResolvedValue(response));

    await expect(client.create(2026)).rejects.toStrictEqual(new AlbumRequestError(500, undefined, "service_failure"));
  });

  it.each([
    {
      failure: "a network failure",
      respond: () => Promise.reject(new Error("Connection unavailable")),
      error: { name: "Error", message: "Connection unavailable" },
    },
    {
      failure: "invalid JSON",
      respond: () => Promise.resolve(new Response("<html>not an API</html>")),
      error: { name: "SyntaxError", message: `Unexpected token '<', "<html>not "... is not valid JSON` },
    },
    {
      failure: "an invalid success shape",
      respond: () => Promise.resolve(new Response(JSON.stringify({ albums: [] }))),
      error: { name: "ValiError", message: 'Invalid key: Expected "page" but received undefined' },
    },
  ])("should reject $failure while listing albums", async ({ respond, error }) => {
    const client = makeHttpAlbumClient(vi.fn<typeof fetch>().mockImplementation(respond));

    await expect(client.list(1)).rejects.toMatchObject(error);
  });

  it.each([
    { response: "an unexpected status", status: 200 },
    { response: "unreadable JSON", status: 201 },
  ])("should retain acknowledged creation when its successful response has $response", async ({ status }) => {
    const fetchResource = vi.fn<typeof fetch>().mockResolvedValue(new Response("unreadable", { status }));
    const client = makeHttpAlbumClient(fetchResource);

    await expect(client.create(2026)).rejects.toStrictEqual(acknowledgedWithoutReadback);
    expect(fetchResource).toHaveBeenCalledOnce();
  });

  function buildAlbumOpening(id: string): Spread {
    return {
      id,
      bleed: { state: "disabled", available: false },
      kind: "album_start",
      chapter: null,
      templateId: "layout",
      slots: [],
      placements: [],
    };
  }

  function buildPhotoSpread(id: string): Spread {
    return { id, bleed: { state: "disabled", available: false }, kind: "photos_only", chapter: "c", templateId: "layout", slots: [], placements: [] };
  }
});
