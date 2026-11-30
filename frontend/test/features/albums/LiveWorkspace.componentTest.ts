import { createRoot, createSignal } from "solid-js";
import { waitFor } from "@solidjs/testing-library";
import { describe, expect, it, onTestFinished, vi } from "vitest";
import type { Mock } from "vitest";
import { createLiveWorkspace } from "../../../src/features/albums/open/LiveWorkspace";
import type { AlbumPhotoEvents, PhotoEvent, PhotoInventory } from "../../../src/features/albums/model/Photo";
import { snapshotSpread, type Workspace } from "../../../src/features/albums/model/Workspace";
import type { SpreadSnapshot } from "../../../src/features/albums/model/Placement";
import { AlbumRequestError, type AlbumClient } from "../../../src/features/albums/model/Album";

const inventory: PhotoInventory = {
  photos: [],
  placedPhotoIds: [],
  counts: { unplaced: 0, total: 0 },
  processing: { state: "idle", unsupportedCount: 0, skippedCount: 0, issues: [] },
};
const album = {
  id: "album",
  year: 2026,
  title: "Album",
  synopsis: "",
  createdAt: "2026-01-01T00:00:00Z",
  authors: ["Cosmin", "Mara", "Iacob"] as const,
};
const workspace: Workspace = {
  year: 2026,
  photoRoot: "/photos",
  countries: [],
  chapters: ["a", "b"].map((id) => ({
    id,
    kind: id === "b" ? "home" : "vacation",
    name: id,
    countries: [],
    start: "2026-01-01",
    end: "2026-12-31",
    sourceFolder: "/photos",
    description: "",
  })),
  spreads: [
    {
      id: "opening",
      chapter: null,
      kind: "album_start",
      bleed: { state: "disabled" as const, available: true },
      templateId: "layout",
      slots: [],
      placements: [],
    },
    {
      id: "a-opening",
      chapter: "a",
      kind: "chapter_start",
      bleed: { state: "disabled" as const, available: true },
      templateId: "layout",
      slots: [],
      placements: [],
    },
    {
      id: "b-opening",
      chapter: "b",
      kind: "chapter_start",
      bleed: { state: "disabled" as const, available: true },
      templateId: "layout",
      slots: [],
      placements: [],
    },
  ],
  photoInventories: { a: inventory, b: inventory },
};
type ResourceClient = Parameters<typeof createLiveWorkspace>[1];
type ResourceOverrides = Partial<{ [Key in keyof ResourceClient]: Mock<ResourceClient[Key]> }>;

type Client = ReturnType<typeof buildClient>;

describe("live workspace application coordination", () => {
  it("should reject spread projections that disagree with saved chapter membership without publishing a partial workspace", async () => {
    const client = buildClient({ readComposition: vi.fn().mockResolvedValue([{ id: "opening", chapter: "a" }]) });
    const { live, receive } = openLive(client);

    receive({ kind: "subscribed" });
    await waitFor(() => {
      expect(live.error()).toEqual(new Error("Spread identity mismatch"));
    });

    expect(live.workspace()).toBeUndefined();
    expect(client.refreshPhotos).not.toHaveBeenCalled();
  });

  it("should expose failed initial metadata acquisition without reading chapters", async () => {
    const failure = new AlbumRequestError(500, "Album unavailable");
    const client = buildClient({ open: vi.fn().mockRejectedValueOnce(failure).mockResolvedValue(album) });

    const { live } = openLive(client);
    await waitFor(() => {
      expect(live.error()).toBe(failure);
    });

    expect(live.loading()).toBe(false);
    expect(live.workspace()).toBeUndefined();
    expect(client.readChapters).not.toHaveBeenCalled();
  });

  it("should retry failed initial metadata acquisition on subscription without starting photo imports", async () => {
    const failure = new AlbumRequestError(500, "Album unavailable");
    const client = buildClient({ open: vi.fn().mockRejectedValueOnce(failure).mockResolvedValue(album) });
    const { live, receive } = openLive(client);
    await vi.waitUntil(() => live.error() !== undefined);

    receive({ kind: "subscribed" });
    await waitFor(() => {
      expect(live.workspace()).toEqual(workspace);
    });

    expect(live.error()).toBeUndefined();
    expect(client.open).toHaveBeenCalledTimes(2);
    expect(client.refreshPhotos).not.toHaveBeenCalled();
  });

  const savedAlbum = { ...album, synopsis: "Acknowledged synopsis", authors: ["Mara"] as const };

  it.each([
    {
      stage: "metadata",
      hold: (client: Client, held: ReturnType<typeof holdReads>) => {
        client.open.mockReturnValueOnce(held.stale.promise).mockResolvedValue(savedAlbum);
      },
      countReads: (client: Client) => client.open.mock.calls.length,
    },
    {
      stage: "spread",
      hold: (client: Client, held: ReturnType<typeof holdReads>) => {
        client.open.mockResolvedValueOnce(album).mockResolvedValue(savedAlbum);
        client.readPlacements.mockReturnValueOnce(held.spread.promise);
      },
      countReads: (client: Client) => client.readPlacements.mock.calls.length,
    },
    {
      stage: "inventory",
      hold: (client: Client, held: ReturnType<typeof holdReads>) => {
        client.open.mockResolvedValueOnce(album).mockResolvedValue(savedAlbum);
        client.readChapterPhotos.mockReturnValueOnce(held.photos.promise);
      },
      countReads: (client: Client) => client.readChapterPhotos.mock.calls.length,
    },
  ])("should reject stale $stage acquisition after publishing complete acknowledged metadata", async ({ hold, countReads }) => {
    const { live, client } = await openPublished();
    const held = holdReads();
    hold(client, held);
    const before = countReads(client);
    const refreshing = live.reload();
    await vi.waitUntil(() => countReads(client) > before);

    live.publishAlbum(savedAlbum);
    held.stale.resolve(album);
    held.spread.resolve(readSavedSpread("opening"));
    held.photos.resolve(inventory);
    await refreshing;

    expect(live.album()).toEqual(savedAlbum);
    expect(live.error()).toBeUndefined();
    expect(client.open).toHaveBeenCalledTimes(3);
  });

  it("should reject publishing saved metadata for another album", async () => {
    const { live } = await openPublished();

    const publish = () => {
      live.publishAlbum({ ...savedAlbum, id: "wrong" });
    };

    expect(publish).toThrow("Unexpected saved album identity");
  });

  it("should abort acquisition after disposal without publishing late spread and inventory results", async () => {
    const photos = createPendingRead<PhotoInventory>();
    const client = buildClient({ readChapterPhotos: vi.fn().mockReturnValue(photos.promise) });
    const { live, receive, close, dispose } = openLive(client);
    receive({ kind: "subscribed" });
    await vi.waitUntil(() => client.readChapterPhotos.mock.calls.length === 2);

    dispose();
    photos.resolve(inventory);
    await settleTasks();

    expect(live.workspace()).toBeUndefined();
    expect(live.liveStatus()).toBe("catching-up");
    expect(client.readChapterPhotos.mock.calls[0]?.[1].aborted).toBe(true);
    expect(close).toHaveBeenCalledOnce();
  });

  it("should wait for subscription before reading chapters", () => {
    const { client } = holdIndependentResources();

    openLive(client);

    expect(client.readChapters).not.toHaveBeenCalled();
  });

  it("should wait for chapters before reading spreads", async () => {
    const { client } = acquireBeforeChapters();

    await Promise.resolve();

    expect(client.readPlacements).not.toHaveBeenCalled();
  });

  it("should not publish a workspace while an inventory read is pending", async () => {
    const { live, receive } = await acquireWithPendingInventory();

    receive({ kind: "inventory-changed", chapterId: "b" });

    expect(live.workspace()).toBeUndefined();
  });

  it("should publish a coherent workspace once independently timed resources arrive", async () => {
    const { live, receive, client, pending } = await acquireWithPendingInventory();
    receive({ kind: "inventory-changed", chapterId: "b" });

    pending.photos.resolve(inventory);
    await waitFor(() => {
      expect(live.liveStatus()).toBe("live");
    });

    expect(live.workspace()).toEqual(workspace);
    expect(client.open).toHaveBeenCalledOnce();
    expect(client.readPlacements).toHaveBeenCalledTimes(3);
    await waitFor(() => {
      expect(client.readChapterPhotos).toHaveBeenCalledTimes(3);
    });
  });

  it("should not publish the incomplete join of a chapter created between chapter and composition reads", async () => {
    const { live, receive, client } = readChapterCreatedDuringAcquisition();

    receive({ kind: "subscribed" });
    await waitFor(() => {
      expect(client.readChapters).toHaveBeenCalledTimes(2);
    });

    expect(live.workspace()).toBeUndefined();
    expect(live.liveStatus()).toBe("catching-up");
  });

  it("should reconcile a chapter created between chapter and composition reads", async () => {
    const { live, receive, client, freshChapters } = readChapterCreatedDuringAcquisition();
    receive({ kind: "subscribed" });
    await vi.waitUntil(() => client.readChapters.mock.calls.length === 2);

    freshChapters.resolve(workspace.chapters);
    await waitFor(() => {
      expect(live.workspace()).toEqual(workspace);
    });

    expect(live.liveStatus()).toBe("live");
    expect(client.refreshPhotos).not.toHaveBeenCalled();
  });

  it("should reconcile a spread deleted after membership acquisition without treating its album as missing", async () => {
    const members = workspace.spreads.map(({ id, chapter }) => ({ id, chapter }));
    const beforeDeletion = [...members.slice(0, 2), { id: "deleted-photo", chapter: "a" }, ...members.slice(2)];
    const client = buildClient({
      readComposition: vi.fn().mockResolvedValueOnce(beforeDeletion).mockResolvedValue(members),
      readPlacements: buildClient()
        .readPlacements.mockResolvedValueOnce(readSavedSpread("opening"))
        .mockResolvedValueOnce(readSavedSpread("a-opening"))
        .mockRejectedValueOnce(new AlbumRequestError(404, "Spread not found"))
        .mockResolvedValueOnce(readSavedSpread("b-opening")),
    });
    const { live, receive } = openLive(client);

    receive({ kind: "subscribed" });
    await waitFor(() => {
      expect(live.workspace()).toEqual(workspace);
    });

    expect(client.readComposition).toHaveBeenCalledTimes(2);
    expect(client.readPlacements).toHaveBeenNthCalledWith(3, album.id, { kind: "spread", id: "deleted-photo" }, expect.any(AbortSignal));
    expect(live.error()).toBeUndefined();
    expect(live.liveStatus()).toBe("live");
  });

  it("should reconcile a chapter deleted before its inventory read without publishing the obsolete chapter", async () => {
    const remainingChapters = workspace.chapters.filter((chapter) => chapter.id === "b");
    const remainingSpreads = workspace.spreads.filter((spread) => spread.chapter === null || spread.chapter === "b");
    const client = buildClient({
      readChapters: vi.fn().mockResolvedValueOnce(workspace.chapters).mockResolvedValue(remainingChapters),
      readComposition: vi
        .fn()
        .mockResolvedValueOnce(workspace.spreads.map(({ id, chapter }) => ({ id, chapter })))
        .mockResolvedValue(remainingSpreads.map(({ id, chapter }) => ({ id, chapter }))),
      readChapterPhotos: vi.fn().mockRejectedValueOnce(new AlbumRequestError(404, "Chapter not found")).mockResolvedValue(inventory),
    });
    const { live, receive } = openLive(client);

    receive({ kind: "subscribed" });
    await waitFor(() => {
      expect(live.workspace()?.chapters).toEqual(remainingChapters);
    });

    expect(live.workspace()?.spreads).toEqual(remainingSpreads);
    expect(live.workspace()?.photoInventories).toEqual({ b: inventory });
    expect(live.error()).toBeUndefined();
    expect(client.readChapters).toHaveBeenCalledTimes(2);
  });

  it("should expose a child service failure without retrying it as a structural race", async () => {
    const failure = new AlbumRequestError(500, "Spread service unavailable");
    const client = buildClient({ readPlacements: vi.fn().mockRejectedValue(failure) });
    const { live, receive } = openLive(client);

    receive({ kind: "subscribed" });
    await waitFor(() => {
      expect(live.error()).toBe(failure);
    });

    expect(live.workspace()).toBeUndefined();
    expect(client.readChapters).toHaveBeenCalledOnce();
  });

  it("should retain the last usable workspace when independently read chapter blocks remain incoherent after bounded reconciliation", async () => {
    const { live, receive, client } = await openPublished();
    client.readChapters.mockResolvedValue([...workspace.chapters].reverse());

    receive({ kind: "subscribed" });
    await waitFor(() => {
      expect(live.error()).toEqual(new Error("Home must be the final chapter"));
    });

    expect(client.readChapters).toHaveBeenCalledTimes(4);
    expect(live.workspace()).toEqual(workspace);
    expect(live.liveStatus()).toBe("catching-up");
    expect(live.loading()).toBe(false);
  });

  it("should acquire photo spreads inside their saved chapter block", async () => {
    const photos: Workspace["spreads"][number] = {
      id: "a-photo",
      chapter: "a",
      kind: "photos_only",
      templateId: "layout",
      slots: [],
      placements: [],
      bleed: { state: "disabled", available: true },
    };
    const saved = { ...workspace, spreads: [...workspace.spreads.slice(0, 2), photos, ...workspace.spreads.slice(2)] };
    const client = buildClient({
      readComposition: vi.fn().mockResolvedValue(saved.spreads.map(({ id, chapter }) => ({ id, chapter }))),
      readPlacements: buildRepeatingSpreads(saved.spreads.map(snapshotSpread)),
    });
    const { live, receive } = openLive(client);

    receive({ kind: "subscribed" });
    await waitFor(() => {
      expect(live.workspace()).toEqual(saved);
    });

    expect(live.error()).toBeUndefined();
  });

  const photoWithoutOpening: SpreadSnapshot = {
    kind: "spread",
    id: "photo",
    placements: [],
    layout: { kind: "photos_only", templateId: "layout", slots: [], bleed: { state: "disabled", available: true } },
  };
  const anotherOpening: SpreadSnapshot = { ...readSavedSpread("opening"), id: "another-opening" };
  const blockScenarios = [
    {
      name: "photo spread without its chapter opening",
      buildOverrides: (): ResourceOverrides => ({
        readComposition: vi.fn().mockResolvedValue([
          { id: "opening", chapter: null },
          { id: "photo", chapter: "a" },
        ]),
        readPlacements: buildRepeatingSpreads([readSavedSpread("opening"), photoWithoutOpening]),
      }),
      message: "Invalid chapter spread block",
      spreadReads: ["opening", "photo"],
    },
    {
      name: "photo spread in another chapter block",
      buildOverrides: (): ResourceOverrides => ({
        readComposition: vi.fn().mockResolvedValue([
          { id: "opening", chapter: null },
          { id: "a-opening", chapter: "a" },
          { id: "photo", chapter: "b" },
        ]),
        readPlacements: buildRepeatingSpreads([readSavedSpread("opening"), readSavedSpread("a-opening"), photoWithoutOpening]),
      }),
      message: "Invalid chapter spread block",
      spreadReads: ["opening", "a-opening", "photo"],
    },
    {
      name: "another album opening inside a chapter block",
      buildOverrides: (): ResourceOverrides => ({
        readComposition: vi.fn().mockResolvedValue([
          { id: "opening", chapter: null },
          { id: "another-opening", chapter: null },
        ]),
        readPlacements: buildRepeatingSpreads([readSavedSpread("opening"), anotherOpening]),
      }),
      message: "Invalid chapter spread block",
      spreadReads: ["opening", "another-opening"],
    },
  ];

  it.each([
    {
      name: "duplicate chapters",
      buildOverrides: (): ResourceOverrides => ({ readChapters: vi.fn().mockResolvedValue([...workspace.chapters, workspace.chapters[0]]) }),
      message: "Duplicate chapter identities",
    },
    {
      name: "duplicate spreads",
      buildOverrides: (): ResourceOverrides => ({
        readComposition: vi.fn().mockResolvedValue([
          { id: "opening", chapter: null },
          { id: "opening", chapter: null },
        ]),
      }),
      message: "Duplicate spread identities",
    },
    {
      name: "missing opening",
      buildOverrides: (): ResourceOverrides => ({ readComposition: vi.fn().mockResolvedValue([]) }),
      message: "Incomplete chapter composition",
    },
    {
      name: "missing chapter blocks",
      buildOverrides: (): ResourceOverrides => ({ readComposition: vi.fn().mockResolvedValue([{ id: "opening", chapter: null }]) }),
      message: "Incomplete chapter composition",
    },
    {
      name: "missing Synopsis",
      buildOverrides: (): ResourceOverrides => ({
        readComposition: vi.fn().mockResolvedValue([
          { id: "a-opening", chapter: "a" },
          { id: "b-opening", chapter: "b" },
        ]),
      }),
      message: "Missing Synopsis opening",
    },
    {
      name: "changed chapter order",
      buildOverrides: (): ResourceOverrides => ({
        readComposition: vi.fn().mockResolvedValue([
          { id: "opening", chapter: null },
          { id: "b-opening", chapter: "b" },
          { id: "a-opening", chapter: "a" },
        ]),
      }),
      message: "Chapter composition changed during acquisition",
    },
    {
      name: "foreign spread",
      buildOverrides: (): ResourceOverrides => ({ readPlacements: vi.fn().mockResolvedValue(readSavedSpread("a-opening")) }),
      message: "Spread identity mismatch",
    },
    {
      name: "changed spread ownership",
      buildOverrides: (): ResourceOverrides => ({ readComposition: vi.fn().mockResolvedValue([{ id: "opening", chapter: "a" }]) }),
      message: "Spread identity mismatch",
    },
    ...blockScenarios,
  ])("should reject $name without publishing a workspace", async ({ buildOverrides, message }) => {
    const client = buildClient(buildOverrides());
    const { live, receive } = openLive(client);

    receive({ kind: "subscribed" });
    await waitFor(() => {
      expect(live.error()).toEqual(new Error(message));
    });

    expect(live.workspace()).toBeUndefined();
    expect(client.readChapters).toHaveBeenCalledTimes(3);
  });

  it.each(blockScenarios)("should read spreads in saved order before rejecting $name", async ({ buildOverrides, spreadReads }) => {
    const client = buildClient(buildOverrides());
    const { live, receive } = openLive(client);

    receive({ kind: "subscribed" });
    await vi.waitUntil(() => live.error() !== undefined);

    expect(client.readPlacements.mock.calls.slice(0, spreadReads.length).map(([, context]) => context)).toEqual(
      spreadReads.map((id) => ({ kind: "spread", id })),
    );
  });

  it("should buffer invalidations during catch-up and serialize a trailing inventory read", async () => {
    const first = createPendingRead<PhotoInventory>();
    const second = createPendingRead<PhotoInventory>();
    const client = buildClient();
    const { live, receive } = openLive(client);
    receive({ kind: "subscribed" });
    receive({ kind: "inventory-changed", chapterId: "b" });
    await vi.waitUntil(() => client.readChapterPhotos.mock.calls.length === 3);
    client.readChapterPhotos.mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise);
    receive({ kind: "inventory-changed", chapterId: "b" });
    receive({ kind: "inventory-changed", chapterId: "b" });
    first.resolve({ ...inventory, processing: { ...inventory.processing, state: "running" } });
    await vi.waitUntil(() => client.readChapterPhotos.mock.calls.length === 5);

    second.resolve({ ...inventory, processing: { ...inventory.processing, state: "completed" } });
    await waitFor(() => {
      expect(live.workspace()?.photoInventories["b"]?.processing.state).toBe("completed");
    });

    expect(live.workspace()?.photoInventories["a"]).toEqual(inventory);
    expect(client.refreshPhotos).not.toHaveBeenCalled();
  });

  it.each(["interrupted", "invalid"] as const)("should report a %s subscription", async (status) => {
    const { live, receive } = await openPublished();

    receive({ kind: status });

    expect(live.liveStatus()).toBe(status);
  });

  it("should refresh mutable metadata on reconnect and ignore superseded inventory results", async () => {
    const old = createPendingRead<PhotoInventory>();
    const { live, receive, client } = await openPublished();
    client.readChapterPhotos.mockReturnValueOnce(old.promise);
    receive({ kind: "inventory-changed", chapterId: "a" });
    receive({ kind: "interrupted" });
    client.open.mockResolvedValue({ ...album, title: "Renamed", synopsis: "Saved synopsis" });

    receive({ kind: "subscribed" });
    await vi.waitUntil(() => live.album()?.title === "Renamed");
    old.resolve({ ...inventory, processing: { ...inventory.processing, state: "failed" } });
    await Promise.resolve();

    expect(live.album()?.synopsis).toBe("Saved synopsis");
    expect(live.workspace()?.photoInventories["a"]).toEqual(inventory);
    expect(live.liveStatus()).toBe("live");
    expect(client.open).toHaveBeenCalledTimes(2);
  });

  it("should retain photos and expose a failed chapter read", async () => {
    const { live, client } = await openPublished();
    client.readChapterPhotos.mockRejectedValueOnce(new Error("offline"));

    live.retryChapter("b");
    await waitFor(() => {
      expect(live.inventoryErrors()["b"]).toBeDefined();
    });

    expect(live.workspace()?.photoInventories["b"]).toEqual(inventory);
  });

  it("should clear a failed chapter read once an explicit read retry succeeds", async () => {
    const { live, client } = await openPublished();
    client.readChapterPhotos.mockRejectedValueOnce(new Error("offline"));
    live.retryChapter("b");
    await vi.waitUntil(() => live.inventoryErrors()["b"] !== undefined);

    live.retryChapter("b");
    await waitFor(() => {
      expect(live.inventoryErrors()["b"]).toBeUndefined();
    });

    expect(client.refreshPhotos).not.toHaveBeenCalled();
  });

  it("should close subscriptions, abort resource acquisition and ignore late results after album switching", async () => {
    const { live, change, client, listeners, closers, oldMetadata, oldChapters } = openSwitchingAlbums();

    change("other");
    await vi.waitUntil(() => listeners.length === 2);
    listeners[1]?.({ kind: "subscribed" });
    await vi.waitUntil(() => live.workspace()?.year === 2027);
    oldMetadata.resolve(album);
    oldChapters.resolve(workspace.chapters);
    listeners[0]?.({ kind: "inventory-changed", chapterId: "a" });
    await Promise.resolve();

    expect(live.album()?.id).toBe("other");
    expect(closers[0]).toHaveBeenCalledOnce();
    expect(client.readChapters.mock.calls[0]?.[1].aborted).toBe(true);
  });

  it("should close the switched album subscription on disposal", async () => {
    const { change, dispose, listeners, closers } = openSwitchingAlbums();
    change("other");
    await vi.waitUntil(() => listeners.length === 2);

    dispose();

    expect(closers[1]).toHaveBeenCalledOnce();
  });

  it("should preserve scheduling failure after save", async () => {
    const { live } = await openPublished();

    await live.applyChapterSave({ id: "a", scheduling: "failed" });

    expect(live.scheduling()["a"]).toBe("failed");
  });

  it("should keep one import pending while another chapter's import fails", async () => {
    const { live } = await requestImports();

    void live.refresh(["a", "b"]);
    await waitFor(() => {
      expect(live.scheduling()["b"]).toBe("failed");
    });

    expect(live.scheduling()["a"]).toBe("pending");
  });

  it("should coalesce duplicate scoped import requests", async () => {
    const { live, client, command } = await requestImports();

    const refreshes = Promise.all([live.refresh(["a", "b"]), live.refresh(["a"])]);
    command.resolve("queued");
    await refreshes;

    expect(client.refreshPhotos.mock.calls).toEqual([["a"], ["b"]]);
    expect(live.scheduling()).toEqual({ a: "queued", b: "failed" });
    expect(live.workspace()?.photoInventories["a"]?.processing.state).toBe("idle");
  });

  it("should expose a workspace reload failure while an import is queued", async () => {
    const { live, client } = await queueImport();
    const failure = new Error("Metadata unavailable");
    client.readChapters.mockRejectedValueOnce(failure);

    await live.reload();

    expect(live.error()).toBe(failure);
  });

  it("should keep a queued import when a superseded inventory read settles", async () => {
    const { live, client, superseded } = await failReloadWithQueuedImport();

    superseded.resolve(inventory);
    await vi.waitUntil(() => client.readChapterPhotos.mock.calls.length === 2);

    expect(live.scheduling()["a"]).toBe("queued");
  });

  it("should settle a queued import once the inventory read after it completes", async () => {
    const { live, client, superseded, refreshed } = await failReloadWithQueuedImport();
    superseded.resolve(inventory);
    await vi.waitUntil(() => client.readChapterPhotos.mock.calls.length === 2);

    refreshed.resolve(inventory);

    await waitFor(() => {
      expect(live.scheduling()["a"]).toBe("not-requested");
    });
  });

  it("should settle a coalesced import once its inventory read completes", async () => {
    const { live } = await openPublished();

    await live.refresh(["b"]);

    await waitFor(() => {
      expect(live.scheduling()["b"]).toBe("not-requested");
    });
  });

  it("should not clear a newer refresh request when an older inventory read settles", async () => {
    const { live, receive, client } = await openPublished();
    const olderRead = createPendingRead<PhotoInventory>();
    client.readChapterPhotos.mockReturnValueOnce(olderRead.promise);
    await live.refresh(["a"]);
    receive({ kind: "interrupted" });
    client.refreshPhotos.mockReturnValueOnce(createPendingRead<"queued" | "coalesced">().promise);
    void live.refresh(["a"]);

    olderRead.resolve({ ...inventory, processing: { ...inventory.processing, state: "running" } });
    await waitFor(() => {
      expect(live.workspace()?.photoInventories["a"]?.processing.state).toBe("running");
    });

    expect(live.scheduling()["a"]).toBe("pending");
  });

  it("should coalesce reloads, retain explicit resource failures and never start imports during recovery", async () => {
    const pending = createPendingRead<Workspace["chapters"]>();
    const failure = new Error("Chapter acquisition failed");
    const client = buildClient({
      readChapters: vi.fn().mockRejectedValueOnce(failure).mockReturnValueOnce(pending.promise).mockResolvedValue(workspace.chapters),
    });
    const { live, receive } = openLive(client);
    receive({ kind: "subscribed" });
    await vi.waitUntil(() => live.error() === failure);

    const retry = live.reload();
    const trailing = live.reload();
    pending.resolve(workspace.chapters);
    await Promise.all([retry, trailing]);

    expect(live.error()).toBeUndefined();
    expect(live.workspace()).toEqual(workspace);
    expect(client.readChapters).toHaveBeenCalledTimes(3);
    expect(client.refreshPhotos).not.toHaveBeenCalled();
  });

  it("should expose unreadable chapters after an unknown chapter signal", async () => {
    const { live } = await signalUnreadableChapter();

    await waitFor(() => {
      expect(live.error()).toEqual(new Error("Saved workspace could not be loaded"));
    });
  });

  it("should reacquire chapters on the next unknown chapter signal", async () => {
    const { live, receive, client } = await signalUnreadableChapter();
    await vi.waitUntil(() => live.error() !== undefined);

    receive({ kind: "inventory-changed", chapterId: "new" });
    await waitFor(() => {
      expect(live.error()).toBeUndefined();
    });

    expect(client.readChapters).toHaveBeenCalledTimes(3);
  });

  it("should leave disposed operations inert", async () => {
    const { live, client, dispose } = await openPublished();
    dispose();
    const readCount = client.readChapterPhotos.mock.calls.length;

    live.retryChapter("a");
    await live.reload();
    await live.refresh(["a"]);
    await live.applyChapterSave({ id: "a", scheduling: "failed" });

    expect(client.readChapters).toHaveBeenCalledOnce();
    expect(client.readChapterPhotos).toHaveBeenCalledTimes(readCount);
    expect(client.refreshPhotos).not.toHaveBeenCalled();
  });
  type LateResults = ReturnType<typeof holdLateResults>;
  type Live = ReturnType<typeof openLive>["live"];
  const lateFailure = new Error("Late failure");

  it.each([
    {
      operation: "chapters",
      start: (live: Live) => live.reload(),
      settle: (late: LateResults) => {
        late.chapters.reject(lateFailure);
      },
      scheduling: {},
    },
    {
      operation: "inventory",
      start: (live: Live) => {
        live.retryChapter("a");
        return Promise.resolve();
      },
      settle: (late: LateResults) => {
        late.photos.resolve(inventory);
      },
      scheduling: {},
    },
    {
      operation: "inventory-failure",
      start: (live: Live) => {
        live.retryChapter("a");
        return Promise.resolve();
      },
      settle: (late: LateResults) => {
        late.photos.reject(lateFailure);
      },
      scheduling: {},
    },
    {
      operation: "refresh",
      start: (live: Live) => live.refresh(["a"]),
      settle: (late: LateResults) => {
        late.command.resolve("queued");
      },
      scheduling: { a: "pending" },
    },
    {
      operation: "refresh-failure",
      start: (live: Live) => live.refresh(["a"]),
      settle: (late: LateResults) => {
        late.command.reject(lateFailure);
      },
      scheduling: { a: "pending" },
    },
  ])("should dispose without publishing a late $operation result", async ({ start, settle, scheduling }) => {
    const late = holdLateResults();
    const client = buildClient();
    const { live, receive, close, dispose } = openLive(client);
    receive({ kind: "subscribed" });
    await waitForPublication(live);
    client.readChapters.mockReturnValue(late.chapters.promise);
    client.readChapterPhotos.mockReturnValue(late.photos.promise);
    client.refreshPhotos.mockReturnValue(late.command.promise);
    const pending = start(live);

    dispose();
    settle(late);
    await pending;
    await settleTasks();

    expect(close).toHaveBeenCalledOnce();
    expect(live.error()).toBeUndefined();
    expect(live.scheduling()).toEqual(scheduling);
  });

  it("should dispose without publishing a late metadata failure", async () => {
    const metadata = createPendingRead<typeof album>();
    const { live, receive, close, dispose } = openLive(buildClient({ open: vi.fn().mockReturnValue(metadata.promise) }));
    receive({ kind: "subscribed" });

    dispose();
    metadata.reject(lateFailure);
    await settleTasks();

    expect(close).toHaveBeenCalledOnce();
    expect(live.error()).toBeUndefined();
  });

  it("should ignore old inventory reads while the next album has not subscribed", async () => {
    const photos = createPendingRead<PhotoInventory>();
    const receive = vi.fn<(event: PhotoEvent) => void>();
    const client = buildClient();
    const { live, change, dispose } = createRoot((release) => {
      const [id, changeAlbum] = createSignal(album.id);
      return { live: createLiveWorkspace(id, client, buildEvents(receive, vi.fn())), change: changeAlbum, dispose: release };
    });
    onTestFinished(() => {
      dispose();
    });
    receive({ kind: "subscribed" });
    await waitForPublication(live);
    client.readChapterPhotos.mockReturnValue(photos.promise);
    live.retryChapter("a");

    change("other");
    await vi.waitUntil(() => live.workspace() === undefined);
    photos.resolve(inventory);
    await settleTasks();

    expect(live.workspace()).toBeUndefined();
  });

  it("should expose subscription construction failure", () => {
    const failure = new Error("EventSource unavailable");
    const client = buildClient();

    const { live } = openLive(client, {
      subscribe: () => {
        throw failure;
      },
    });

    expect(live.error()).toBe(failure);
    expect(live.loading()).toBe(false);
    expect(live.liveStatus()).toBe("interrupted");
    expect(client.readChapters).not.toHaveBeenCalled();
  });

  it("should report initial metadata failure even when the client rejects with no reason", async () => {
    const client = buildClient({ open: vi.fn().mockRejectedValue(undefined) });

    const { live } = openLive(client);

    await waitFor(() => {
      expect(live.error()).toMatchObject({ message: "Saved workspace could not be loaded", cause: undefined });
    });
    expect(live.loading()).toBe(false);
  });

  it("should reject a foreign album identity", async () => {
    const { live, receive } = openLive(buildClient({ open: vi.fn().mockResolvedValue({ ...album, id: "foreign" }) }));

    receive({ kind: "subscribed" });
    await waitFor(() => {
      expect(live.error()).toEqual(new Error("Unexpected album identity"));
    });

    expect(live.workspace()).toBeUndefined();
  });

  function waitForPublication(live: Live) {
    return vi.waitUntil(() => live.workspace() !== undefined);
  }

  function holdReads() {
    return {
      stale: createPendingRead<typeof album>(),
      spread: createPendingRead<SpreadSnapshot>(),
      photos: createPendingRead<PhotoInventory>(),
    };
  }

  function holdIndependentResources() {
    const pending = {
      metadata: createPendingRead<typeof album>(),
      chapters: createPendingRead<Workspace["chapters"]>(),
      composition: createPendingRead<Awaited<ReturnType<AlbumClient["readComposition"]>>>(),
      photos: createPendingRead<PhotoInventory>(),
    };
    const client = buildClient({
      open: vi.fn().mockReturnValue(pending.metadata.promise),
      readChapters: vi.fn().mockReturnValue(pending.chapters.promise),
      readComposition: vi.fn().mockReturnValue(pending.composition.promise),
      readChapterPhotos: vi.fn().mockReturnValueOnce(pending.photos.promise).mockResolvedValue(inventory),
    });
    return { client, pending };
  }

  function acquireBeforeChapters() {
    const { client, pending } = holdIndependentResources();
    const opened = openLive(client);
    opened.receive({ kind: "subscribed" });
    pending.metadata.resolve(album);
    pending.composition.resolve(workspace.spreads.map(({ id, chapter }) => ({ id, chapter })));
    return { ...opened, client, pending };
  }

  async function acquireWithPendingInventory() {
    const acquiring = acquireBeforeChapters();
    acquiring.pending.chapters.resolve(workspace.chapters);
    await vi.waitUntil(() => acquiring.client.readChapterPhotos.mock.calls.length === 2);
    return acquiring;
  }

  function readChapterCreatedDuringAcquisition() {
    const freshChapters = createPendingRead<Workspace["chapters"]>();
    const client = buildClient({
      readChapters: vi.fn().mockResolvedValueOnce(workspace.chapters.slice(0, 1)).mockReturnValueOnce(freshChapters.promise),
    });
    return { ...openLive(client), client, freshChapters };
  }

  function openSwitchingAlbums() {
    const oldMetadata = createPendingRead<typeof album>();
    const oldChapters = createPendingRead<Workspace["chapters"]>();
    const listeners: ((event: PhotoEvent) => void)[] = [];
    const closers = [vi.fn(), vi.fn()];
    const events: AlbumPhotoEvents = {
      subscribe: (_id, listener) => {
        listeners.push(listener);
        return closers[listeners.length - 1] ?? vi.fn();
      },
    };
    const client = buildClient({
      open: vi
        .fn()
        .mockReturnValueOnce(oldMetadata.promise)
        .mockResolvedValue({ ...album, id: "other", year: 2027 }),
      readChapters: vi.fn().mockReturnValueOnce(oldChapters.promise).mockResolvedValue(workspace.chapters),
    });
    const { live, change, dispose } = createRoot((release) => {
      const [id, changeAlbum] = createSignal(album.id);
      return { live: createLiveWorkspace(id, client, events), change: changeAlbum, dispose: release };
    });
    onTestFinished(() => {
      dispose();
    });
    listeners[0]?.({ kind: "subscribed" });
    return { live, change, dispose, client, listeners, closers, oldMetadata, oldChapters };
  }

  async function requestImports() {
    const opened = await openPublished();
    const command = createPendingRead<"queued" | "coalesced">();
    const superseded = createPendingRead<PhotoInventory>();
    const refreshed = createPendingRead<PhotoInventory>();
    await opened.live.applyChapterSave({ id: "a", scheduling: "failed" });
    opened.client.refreshPhotos.mockReturnValueOnce(command.promise).mockRejectedValueOnce(new Error("Scheduling unavailable"));
    opened.client.readChapterPhotos.mockClear().mockReturnValueOnce(superseded.promise).mockReturnValueOnce(refreshed.promise);
    return { ...opened, command, superseded, refreshed };
  }

  async function queueImport() {
    const requested = await requestImports();
    const refreshes = Promise.all([requested.live.refresh(["a", "b"]), requested.live.refresh(["a"])]);
    await vi.waitUntil(() => requested.live.scheduling()["b"] === "failed");
    requested.command.resolve("queued");
    await refreshes;
    return requested;
  }

  async function failReloadWithQueuedImport() {
    const queued = await queueImport();
    queued.client.readChapters.mockRejectedValueOnce(new Error("Metadata unavailable"));
    await queued.live.reload();
    return queued;
  }

  async function signalUnreadableChapter() {
    const opened = await openPublished();
    opened.client.readChapters.mockRejectedValueOnce("Unreadable chapters");
    opened.receive({ kind: "inventory-changed", chapterId: "new" });
    return opened;
  }

  function holdLateResults() {
    return {
      metadata: createPendingRead<typeof album>(),
      chapters: createPendingRead<Workspace["chapters"]>(),
      photos: createPendingRead<PhotoInventory>(),
      command: createPendingRead<"queued" | "coalesced">(),
    };
  }
});

function openLive(client: Client, events?: AlbumPhotoEvents) {
  const receive = vi.fn<(event: PhotoEvent) => void>();
  const close = vi.fn();
  const { live, dispose } = createRoot((release) => ({
    live: createLiveWorkspace(() => album.id, client, events ?? buildEvents(receive, close)),
    dispose: release,
  }));
  onTestFinished(() => {
    dispose();
  });
  return { live, receive, close, dispose };
}

async function openPublished(client: Client = buildClient()) {
  const opened = openLive(client);
  opened.receive({ kind: "subscribed" });
  await vi.waitUntil(() => opened.live.workspace() !== undefined);
  return { ...opened, client };
}

function settleTasks() {
  return new Promise((resolve) => setTimeout(resolve, 0));
}

function buildClient(overrides: ResourceOverrides = {}) {
  return {
    open: vi.fn<ResourceClient["open"]>().mockResolvedValue(album),
    readChapters: vi.fn<ResourceClient["readChapters"]>().mockResolvedValue(workspace.chapters),
    readComposition: vi.fn<ResourceClient["readComposition"]>().mockResolvedValue(workspace.spreads.map(({ id, chapter }) => ({ id, chapter }))),
    readPlacements: vi.fn<ResourceClient["readPlacements"]>().mockImplementation((_album, context) => Promise.resolve(readSavedSpread(context.id))),
    readCountries: vi.fn<ResourceClient["readCountries"]>().mockResolvedValue(workspace.countries),
    readPhotoSource: vi.fn<ResourceClient["readPhotoSource"]>().mockResolvedValue(workspace.photoRoot),
    readChapterPhotos: vi.fn<ResourceClient["readChapterPhotos"]>().mockResolvedValue(inventory),
    refreshPhotos: vi.fn<ResourceClient["refreshPhotos"]>().mockResolvedValue("coalesced"),
    ...overrides,
  };
}

function readSavedSpread(id: string): SpreadSnapshot {
  const spread = workspace.spreads.find((candidate) => candidate.id === id);
  if (spread === undefined) throw new Error("Unknown spread");
  return snapshotSpread(spread);
}

function buildRepeatingSpreads(snapshots: readonly SpreadSnapshot[]) {
  let next = 0;
  return vi.fn<ResourceClient["readPlacements"]>().mockImplementation(() => {
    const saved = snapshots[next++ % snapshots.length];
    if (saved === undefined) throw new Error("Expected an arranged spread response");
    return Promise.resolve(saved);
  });
}

function buildEvents(receive: ReturnType<typeof vi.fn<(event: PhotoEvent) => void>>, close: () => void): AlbumPhotoEvents {
  return {
    subscribe: (_id, listener) => {
      receive.mockImplementation(listener);
      return close;
    },
  };
}

function createPendingRead<T>() {
  let resolve!: (value: T) => void;
  let reject!: (error: Error) => void;
  const promise = new Promise<T>((finish, fail) => {
    resolve = finish;
    reject = fail;
  });
  return { promise, resolve, reject };
}
