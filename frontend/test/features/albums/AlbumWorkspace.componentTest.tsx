import { createSignal, getOwner, runWithOwner, type JSX, type Owner } from "solid-js";
import { cleanup, render, screen, waitFor, within } from "@solidjs/testing-library";
import { userEvent, type UserEvent } from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { dispatchNativeLinkClick } from "../../NativeLink";
import { AlbumWorkspace } from "../../../src/features/albums/workspace/AlbumWorkspace";
import { AlbumAuthors } from "../../../src/features/albums/workspace/AlbumAuthors";
import { ChapterDialog } from "../../../src/features/albums/workspace/ChapterDialog";
import { ChapterOutline } from "../../../src/features/albums/workspace/ChapterOutline";
import { CoverCanvas, SpreadCanvas } from "../../../src/features/albums/workspace/Canvas";
import { FullscreenReader } from "../../../src/features/albums/workspace/FullscreenReader";
import { PhotoPane } from "../../../src/features/albums/workspace/PhotoPane";
import { TextEditor } from "../../../src/features/albums/workspace/TextEditor";
import { BookExportControl } from "../../../src/features/albums/workspace/BookExportControl";
import { createBookHistory, type HistoryAction } from "../../../src/features/albums/workspace/BookHistory";
import { createPlacementSession } from "../../../src/features/albums/workspace/PlacementSession";
import { createCaptionEditing, type CaptionEditing } from "../../../src/features/albums/workspace/PhotoCaption";
import { createSpreadEditing } from "../../../src/features/albums/workspace/SpreadEditing";
import { createContentCompensation } from "../../../src/features/albums/workspace/ContentCompensation";
import { createChapterCompensation } from "../../../src/features/albums/workspace/ChapterCompensation";
import { createPlacementCompensation } from "../../../src/features/albums/workspace/PlacementCompensation";
import { AcknowledgedWriteError, AlbumRequestError, SpreadOccupiedError, type Album } from "../../../src/features/albums/model/Album";
import { RejectedWriteError } from "../../../src/shared/HttpRequestError";
import { snapshotSpread, type Chapter, type SpreadTemplate, type Workspace } from "../../../src/features/albums/model/Workspace";
import type { PlacementEdit, PlacementSnapshot } from "../../../src/features/albums/model/Placement";
import type { WorkspaceEditingSession } from "../../../src/features/editing/EditorSession";
import { editingSession } from "../editing/EditingSessionStub";
import { buildAlbumClient } from "./AlbumClientStub";
import { coverGeometries } from "./CoverGeometry";
import { buildBookHistory } from "./BookHistoryStub";
import { buildPlacementSession } from "./PlacementSessionStub";
import { buildContentSave } from "./ContentSaveStub";
import { useDialogs } from "./DialogStub";
import { RetainedCaption } from "../../../src/features/albums/workspace/RetainedCaption";
import type * as CanvasModule from "../../../src/features/albums/workspace/Canvas";
import type * as OutlineModule from "../../../src/features/albums/workspace/ChapterOutline";
import type * as ChapterCompensationModule from "../../../src/features/albums/workspace/ChapterCompensation";
import type * as PlacementCompensationModule from "../../../src/features/albums/workspace/PlacementCompensation";

vi.mock("../../../src/features/albums/workspace/AlbumAuthors", () => ({ AlbumAuthors: vi.fn(recordChildOwner) }));
vi.mock("../../../src/features/albums/workspace/ChapterDialog", () => ({ ChapterDialog: vi.fn(recordChildOwner) }));
vi.mock("../../../src/features/albums/workspace/TextEditor", () => ({ TextEditor: vi.fn(recordChildOwner) }));
vi.mock("../../../src/features/albums/workspace/BookExportControl", () => ({ BookExportControl: vi.fn(recordChildOwner) }));
vi.mock("../../../src/features/albums/workspace/RetainedCaption", () => ({ RetainedCaption: vi.fn(recordChildOwner) }));
vi.mock("../../../src/features/albums/workspace/PhotoPane", () => ({
  PhotoPane: vi.fn((props: Parameters<typeof PhotoPane>[0]) => {
    childOwners.set(props, getOwner());
    return <>{props.children}</>;
  }),
}));
vi.mock("../../../src/features/albums/workspace/FullscreenReader", () => ({
  FullscreenReader: vi.fn((props: Parameters<typeof FullscreenReader>[0]) => {
    childOwners.set(props, getOwner());
    return <>{props.children}</>;
  }),
}));
vi.mock("../../../src/features/albums/workspace/Canvas", async (original) => ({
  ...(await original<typeof CanvasModule>()),
  CoverCanvas: vi.fn(recordChildOwner),
  SpreadCanvas: vi.fn(recordChildOwner),
}));
vi.mock("../../../src/features/albums/workspace/ChapterOutline", async (original) => ({
  ...(await original<typeof OutlineModule>()),
  ChapterOutline: vi.fn(recordChildOwner),
}));
vi.mock("../../../src/features/albums/workspace/BookHistory", () => ({ createBookHistory: vi.fn() }));
vi.mock("../../../src/features/albums/workspace/PlacementSession", () => ({ createPlacementSession: vi.fn() }));
vi.mock("../../../src/features/albums/workspace/PhotoCaption", () => ({ createCaptionEditing: vi.fn() }));
vi.mock("../../../src/features/albums/workspace/SpreadEditing", () => ({ createSpreadEditing: vi.fn() }));
vi.mock("../../../src/features/albums/workspace/ContentCompensation", () => ({ createContentCompensation: vi.fn() }));
vi.mock("../../../src/features/albums/workspace/ChapterCompensation", async (original) => ({
  ...(await original<typeof ChapterCompensationModule>()),
  createChapterCompensation: vi.fn(),
}));
vi.mock("../../../src/features/albums/workspace/PlacementCompensation", async (original) => ({
  ...(await original<typeof PlacementCompensationModule>()),
  createPlacementCompensation: vi.fn(),
}));

const album: Album = {
  id: "album",
  year: 2026,
  title: "Saved album",
  createdAt: "2026-10-25T12:00:00Z",
  synopsis: "Saved synopsis",
  authors: ["Cosmin", "Mara"],
};
const savedAlbum: Album = { ...album, authors: ["Mara"], synopsis: "Acknowledged synopsis", title: "Acknowledged name" };
const chapter: Chapter = {
  id: "chapter",
  kind: "vacation",
  name: "Kyoto",
  countries: ["jp"],
  start: "2026-04-02",
  end: "2026-04-14",
  sourceFolder: "/photos/Kyoto",
  description: "Spring in Japan",
};
const chapterDetails = {
  kind: chapter.kind,
  name: chapter.name,
  countries: chapter.countries,
  start: chapter.start,
  end: chapter.end,
  sourceFolder: chapter.sourceFolder,
};
const chapterBefore = { details: chapterDetails, gear: [] };
const chapterAfter = { details: { ...chapterDetails, name: "Osaka" }, gear: [] };
const chapterReceipt = { id: chapter.id, scheduling: "queued" as const };
const textSlot = { id: "text", kind: "text" as const, x: 50, y: 4, width: 48, height: 92 };
const photoSlot = { id: "photo-slot", kind: "photo" as const, x: 2, y: 4, width: 23, height: 42 };
const templates: readonly SpreadTemplate[] = [
  { id: "layout", name: "Text layout", slots: [{ kind: "text", x: 50, y: 4, width: 48, height: 92 }] },
  { id: "new-layout", name: "Wide text", slots: [{ kind: "text", x: 2, y: 4, width: 96, height: 92 }] },
];
const opening = {
  id: "opening",
  chapter: null,
  kind: "album_start" as const,
  templateId: "layout",
  bleed: { state: "disabled" as const, available: true },
  slots: [textSlot],
  placements: [],
};
const chapterOpening = {
  ...opening,
  id: "chapter-opening",
  chapter: chapter.id,
  kind: "chapter_start" as const,
  slots: [textSlot, photoSlot],
};
const photoSpread = { ...chapterOpening, id: "photo-spread", kind: "photos_only" as const, slots: [photoSlot] };
const photo = {
  id: "photo",
  filename: "Saved.jpg",
  width: 1200,
  height: 800,
  capturedLocal: null,
  caption: "Saved caption",
  thumbnail: { url: "/thumbnails/saved.jpg", width: 600, height: 400 },
};
const workspace: Workspace = {
  year: 2026,
  photoRoot: "/photos",
  chapters: [chapter],
  spreads: [opening, chapterOpening, photoSpread],
  countries: [
    { id: "ro", name: "Romania", code: "RO" },
    { id: "jp", name: "Japan", code: "JP" },
  ],
  photoInventories: {
    chapter: {
      photos: [photo],
      placedPhotoIds: [],
      counts: { unplaced: 1, total: 1 },
      processing: { state: "idle", unsupportedCount: 0, skippedCount: 0, issues: [] },
    },
  },
};
const action: HistoryAction = {
  label: "Configured compensation",
  applyHistoryStep: vi.fn().mockResolvedValue({ kind: "saved" }),
  reconcile: vi.fn().mockResolvedValue({ kind: "saved" }),
};
const slotIssue = {
  code: "unavailable",
  severity: "blocking" as const,
  message: "Saved photo unavailable",
  target: { kind: "slot", spread: photoSpread.id, slot: photoSlot.id },
};
const accessLost = "Editing access changed. History cannot replay after access loss.";
const childOwners = new WeakMap<object, Owner | null>();
const blockedNavigation = [
  { part: null, search: "" },
  { part: chapter.id, search: "?part=chapter" },
];
const albumSaves = [
  {
    name: "authors",
    save: () => readLatestProps(AlbumAuthors).save(["Mara"]),
    acknowledged: ["Mara"],
    published: savedAlbum,
  },
  {
    name: "synopsis",
    save: async (refs: Refs) => {
      editText(refs);
      return readLatestProps(TextEditor).save("Requested synopsis");
    },
    acknowledged: savedAlbum.synopsis,
    published: savedAlbum,
  },
  {
    name: "name",
    save: async (_refs: Refs, user: UserEvent) => {
      await user.click(screen.getByRole("button", { name: "Edit album name" }));
      return readLatestProps(TextEditor).save("  Requested name  ");
    },
    acknowledged: savedAlbum.title,
    published: { ...album, title: savedAlbum.title },
  },
];
const spreadIntents = [
  {
    kind: "add",
    findFocusTarget: (opener: HTMLElement) => opener,
    destination: { kind: "part" as const, part: photoSpread.id },
    request: (refs: Refs) => {
      readLatestProps(ChapterOutline).onAdd(chapter.id, chapterOpening.id, refs.opener);
      return Promise.resolve(refs.opener);
    },
  },
  {
    kind: "move",
    findFocusTarget: (opener: HTMLElement) => opener,
    destination: { kind: "part" as const, part: photoSpread.id },
    request: (refs: Refs) => {
      readLatestProps(ChapterOutline).onMove(photoSpread.id, "earlier", refs.opener);
      return Promise.resolve(refs.opener);
    },
  },
  {
    kind: "delete",
    findFocusTarget: (opener: HTMLElement) => opener,
    destination: { kind: "index" as const, index: 2 },
    request: (refs: Refs) => {
      readLatestProps(ChapterOutline).onDelete(photoSpread.id, refs.opener);
      return Promise.resolve(refs.opener);
    },
  },
  {
    kind: "template",
    findFocusTarget: () => screen.getByRole("region", { name: "Album workspace" }),
    destination: { kind: "part" as const, part: photoSpread.id },
    request: async (_refs: Refs, user: UserEvent) => {
      const option = await screen.findByRole("button", { name: "Wide text" });
      await waitFor(() => {
        expect(option).toBeEnabled();
      });
      await user.click(option);
      return option;
    },
  },
];
const contentHistories = [
  {
    kind: "name",
    part: null,
    label: "Rename album",
    saved: album.title,
    countWrites: (refs: Refs) => vi.mocked(refs.client.rename).mock.calls,
    written: [[album.id, "After"]],
    complete: async (_refs: Refs, user: UserEvent) => {
      await user.click(screen.getByRole("button", { name: "Edit album name" }));
      requireProvided(readLatestProps(TextEditor).onCompleted)("Before", "After");
    },
  },
  {
    kind: "synopsis",
    part: null,
    label: "Edit synopsis",
    saved: album.synopsis,
    countWrites: (refs: Refs) => vi.mocked(refs.client.saveSynopsis).mock.calls,
    written: [[album.id, "After"]],
    complete: (refs: Refs) => {
      editText(refs);
      requireProvided(readLatestProps(TextEditor).onCompleted)("Before", "After");
      return Promise.resolve();
    },
  },
  {
    kind: "description",
    part: chapter.id,
    label: "Edit chapter description",
    saved: chapter.description,
    countWrites: (refs: Refs) => vi.mocked(refs.client.saveDescription).mock.calls,
    written: [[{ albumId: album.id, chapterId: chapter.id, text: "After" }]],
    complete: (refs: Refs) => {
      editText(refs);
      requireProvided(readLatestProps(TextEditor).onCompleted)("Before", "After");
      return Promise.resolve();
    },
  },
  ...[chapter.id, null, "cover"].map((part) => ({
    kind: "caption",
    part,
    label: "Edit caption",
    saved: photo.caption,
    countWrites: (refs: Refs) => vi.mocked(refs.client.saveCaption).mock.calls,
    written: [[{ chapterId: chapter.id, photoId: photo.id, text: "After" }]],
    complete: () => {
      requireProvided(readCaptionOperations().onCompleted)(photo.id, "Before", "After");
      return Promise.resolve();
    },
  })),
  {
    kind: "authors",
    part: null,
    label: "Change authors",
    saved: album.authors,
    countWrites: (refs: Refs) => vi.mocked(refs.client.saveAuthors).mock.calls,
    written: [[album.id, ["Mara"]]],
    complete: () => {
      requireProvided(readLatestProps(AlbumAuthors).onCompleted)(["Cosmin"], ["Mara"]);
      return Promise.resolve();
    },
  },
];

useDialogs();
beforeEach(() => {
  vi.clearAllMocks();
  window.history.replaceState(null, "", "/albums/album");
});
afterEach(() => {
  cleanup();
  document.querySelectorAll("[data-workspace-test-opener]").forEach((element) => {
    element.remove();
  });
});

describe("AlbumWorkspace presentation", () => {
  it("should present the album title", async () => {
    const refs = buildRefs();

    await openWorkspace(refs);

    expect(screen.getByRole("heading", { name: album.title })).toBeInTheDocument();
  });

  it("should report readiness once without opening the album again", async () => {
    const refs = buildRefs();

    await openWorkspace(refs);

    expect(refs.onReady).toHaveBeenCalledOnce();
    expect(refs.client.open).not.toHaveBeenCalled();
  });

  it.each([
    { name: "photo inventories", read: () => readLatestProps(PhotoPane).inventories, readExpected: () => workspace.photoInventories },
    { name: "outline spreads", read: () => readLatestProps(ChapterOutline).spreads, readExpected: () => workspace.spreads },
    {
      name: "ordered synopsis countries",
      read: () => readLatestProps(SpreadCanvas).synopsisCountries,
      readExpected: () => [workspace.countries[1], workspace.countries[0]],
    },
    { name: "placement client", read: () => vi.mocked(createPlacementSession).mock.lastCall?.[0], readExpected: (refs: Refs) => refs.client },
    { name: "spread history", read: () => readSpreadOperations().history, readExpected: (refs: Refs) => refs.history },
    { name: "editable spreads", read: () => readSpreadOperations().spreads(), readExpected: () => workspace.spreads },
    { name: "initial loss revision", read: () => readSpreadOperations().lossRevision(), readExpected: () => 0 },
    { name: "placement availability", read: () => readPlacementAccess().available(), readExpected: () => true },
    { name: "placement authority", read: () => readPlacementAccess().authority(), readExpected: () => 1 },
  ])("should supply $name to collaborators", async ({ read, readExpected }) => {
    const refs = buildRefs();
    refs.setWorkspace({ ...workspace, chapters: [{ ...chapter, countries: ["jp", "ro"] }] });

    await openWorkspace(refs);

    expect(read()).toEqual(readExpected(refs));
  });

  it("should select the opening spread for placement", async () => {
    const refs = buildRefs();

    await openWorkspace(refs);

    expect(refs.placement.selectSpread).toHaveBeenCalledWith(album.id, snapshotSpread(opening));
  });

  it("should report placement access as unavailable while the target is blocked", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    refs.setTargetBlockReason("Another browser owns this spread");

    expect(readPlacementAccess().available()).toBe(false);
  });

  it("should explain text unavailability from the target block", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    refs.setTargetBlockReason("Another browser owns this spread");

    expect(readLatestProps(SpreadCanvas).editing?.textUnavailable).toBe("Another browser owns this spread");
  });

  it("should forward loss revisions to spread editing", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    refs.setLossRevision(1);

    expect(readSpreadOperations().lossRevision()).toBe(1);
  });

  it("should select the owning chapter when spread editing reports a removed spread", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    readSpreadOperations().onRemoved(chapter.id);

    expect(window.location.search).toBe("?part=chapter");
  });
});

describe("AlbumWorkspace navigation", () => {
  it("should select a chapter chosen in the outline", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    readLatestProps(ChapterOutline).onSelect(chapter.id);
    await flushTimers();

    expect(window.location.search).toBe("?part=chapter");
  });

  it("should present the selected chapter details", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    readLatestProps(ChapterOutline).onSelect(chapter.id);
    await flushTimers();

    expect(screen.getByRole("region", { name: "Spread details" })).toHaveTextContent(chapter.name);
  });

  it("should supply the saved chapters to the photo pane", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    readLatestProps(ChapterOutline).onSelect(chapter.id);
    await flushTimers();

    expect(readLatestProps(PhotoPane).chapters).toEqual([chapter]);
  });

  it("should load cover placements when the cover is chosen", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs);

    await user.click(screen.getByRole("button", { name: "Cover" }));
    await flushTimers();

    expect(refs.placement.load).toHaveBeenCalledWith(album.id, { kind: "cover" });
  });

  it("should present the cover with the album title", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs);

    await user.click(screen.getByRole("button", { name: "Cover" }));
    await flushTimers();

    expect(readLatestProps(CoverCanvas).title).toBe(album.title);
  });

  it("should save the spine owner chosen in the cover composition controls", async () => {
    const refs = buildRefs();
    refs.setSnapshot({
      kind: "cover",
      placements: [],
      frontSlotId: "front",
      backSlotId: "back",
      spineOwner: "front",
      pageCount: 30,
      geometry: coverGeometries.front,
    });
    const user = await openWorkspace(refs, "cover");

    await user.click(within(screen.getByRole("group", { name: "Spine/gutter owner" })).getByRole("button", { name: "Back" }));

    expect(refs.placement.edit.mock.calls).toEqual([[{ operation: "spineOwner", owner: "back" }]]);
  });

  it("should return to the remembered interior part when spreads are chosen after the cover", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs);
    readLatestProps(ChapterOutline).onSelect(chapter.id);
    await flushTimers();
    await user.click(screen.getByRole("button", { name: "Cover" }));
    await flushTimers();

    await user.click(screen.getByRole("button", { name: "Spreads" }));

    expect(window.location.search).toBe("?part=chapter");
  });

  it("should restore the part from browser history", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    window.history.replaceState(null, "", "/albums/album?part=photo-spread");
    window.dispatchEvent(new PopStateEvent("popstate"));
    await flushTimers();

    expect(readLatestProps(ChapterOutline).part).toBe(photoSpread.id);
  });

  it("should restore the cover from browser history", async () => {
    const refs = buildRefs();
    await openWorkspace(refs, chapter.id);

    window.history.replaceState(null, "", "/albums/album?part=cover");
    window.dispatchEvent(new PopStateEvent("popstate"));
    await flushTimers();

    expect(readLatestProps(CoverCanvas).title).toBe(album.title);
  });

  it.each([
    { start: photoSpread.id, step: -1 as const, search: "?part=chapter-opening" },
    { start: chapterOpening.id, step: 1 as const, search: "?part=photo-spread" },
  ])("should navigate the reader by $step from $start", async ({ start, step, search }) => {
    const refs = buildRefs();
    await openWorkspace(refs, start);

    readLatestProps(FullscreenReader).onNavigate(step);

    expect(window.location.search).toBe(search);
  });

  it.each([
    { key: "{ArrowRight}", start: null, search: "?part=chapter" },
    { key: "{ArrowLeft}", start: chapter.id, search: "" },
  ])("should navigate spreads with $key", async ({ key, start, search }) => {
    const refs = buildRefs();
    const user = await openWorkspace(refs, start);

    await user.keyboard(key);
    await flushTimers();

    expect(window.location.search).toBe(search);
  });

  it.each([
    { name: "Escape", act: (user: UserEvent) => user.keyboard("{Escape}") },
    { name: "a modified arrow", act: (user: UserEvent) => user.keyboard("{Control>}{ArrowRight}{/Control}") },
    {
      name: "an arrow already handled by its target",
      act: async (user: UserEvent, refs: Refs) => {
        refs.opener.addEventListener("keydown", (event) => {
          event.preventDefault();
        });
        refs.opener.focus();
        await user.keyboard("{ArrowRight}");
      },
    },
  ])("should ignore $name for spread navigation", async ({ act }) => {
    const refs = buildRefs();
    const user = await openWorkspace(refs);

    await act(user, refs);
    await flushTimers();

    expect(window.location.search).toBe("");
  });

  it.each([
    { name: "on the cover", start: "cover", arrange: () => undefined, search: "?part=cover" },
    {
      name: "while the workspace refreshes",
      start: null,
      arrange: (refs: Refs) => {
        refs.setWorkspaceLoading(true);
      },
      search: "",
    },
  ])("should ignore spread navigation arrows $name", async ({ start, arrange, search }) => {
    const refs = buildRefs();
    const user = await openWorkspace(refs, start);
    arrange(refs);

    await user.keyboard("{ArrowRight}");
    await flushTimers();

    expect(window.location.search).toBe(search);
  });

  it("should ignore arrows typed into native text entry", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs, chapter.id);
    render(() => <input aria-label="Native text entry" />);
    const acquisitions = refs.session.select.mock.calls.length;

    await user.click(screen.getByRole("textbox", { name: "Native text entry" }));
    await user.keyboard("{ArrowRight}");
    await flushTimers();

    expect({ search: window.location.search, acquisitions: refs.session.select.mock.calls.length }).toEqual({
      search: "?part=chapter",
      acquisitions,
    });
  });

  it("should leave a modified catalog link click to the browser", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    const prevented = dispatchNativeLinkClick(screen.getByRole("link", { name: "Back to album catalog" }), { ctrlKey: true });

    expect(prevented).toBe(false);
  });

  it("should ignore clicks that do not target an element or another catalog route", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs, chapter.id);
    const link = screen.getByRole("link", { name: "Back to album catalog" });
    const acquisitions = refs.session.select.mock.calls.length;

    document.dispatchEvent(new MouseEvent("click", { bubbles: true }));
    link.setAttribute("href", "#chapter");
    await user.click(link);
    await flushTimers();

    expect({ path: window.location.pathname, acquisitions: refs.session.select.mock.calls.length }).toEqual({
      path: "/albums/album",
      acquisitions,
    });
  });

  it("should ignore browser history for another workspace route", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    window.history.replaceState(null, "", "/albums/another");
    window.dispatchEvent(new PopStateEvent("popstate"));

    expect(window.location.pathname).toBe("/albums/another");
  });

  it("should leave for the catalog when no content is retained", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs);

    await user.click(screen.getByRole("link", { name: "Back to album catalog" }));
    await flushTimers();

    expect(window.location.pathname).toBe("/");
  });

  it("should clear an unavailable selection", async () => {
    const refs = buildRefs();

    await openWorkspace(refs, "absent");

    expect(refs.placement.clear).toHaveBeenCalled();
  });

  it("should explain that the reader needs an available part", async () => {
    const refs = buildRefs();

    await openWorkspace(refs, "absent");

    expect(readLatestProps(FullscreenReader).unavailable).toBe("Choose an available album part to enter reader mode.");
  });

  it("should go to the synopsis from an unavailable selection", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs, "absent");

    await user.click(screen.getByRole("button", { name: "Go to Synopsis" }));
    await flushTimers();

    expect(window.location.search).toBe("");
  });
});

describe("AlbumWorkspace departure while content is retained", () => {
  it.each(blockedNavigation)("should keep $search when the outline selects another part", async ({ part, search }) => {
    await openBlocked(part);

    readLatestProps(ChapterOutline).onSelect(chapter.id === part ? null : chapter.id);

    expect(window.location.search).toBe(search);
  });

  it.each(blockedNavigation)("should keep $search when arrows request another spread", async ({ part, search }) => {
    const { user } = await openBlocked(part);

    await user.keyboard("{ArrowRight}");

    expect(window.location.search).toBe(search);
  });

  it.each(blockedNavigation)("should restore $search when browser history leaves the workspace", async ({ part, search }) => {
    await openBlocked(part);

    window.history.replaceState(null, "", "/");
    window.dispatchEvent(new PopStateEvent("popstate"));

    expect({ path: window.location.pathname, search: window.location.search }).toEqual({ path: "/albums/album", search });
  });

  it.each(blockedNavigation)("should keep $search when the catalog link is chosen", async ({ part, search }) => {
    const { user } = await openBlocked(part);

    await user.click(screen.getByRole("link", { name: "Back to album catalog" }));

    expect({ path: window.location.pathname, search: window.location.search }).toEqual({ path: "/albums/album", search });
  });

  it("should prevent unloading", async () => {
    await openBlocked(null);
    const unloading = new Event("beforeunload", { cancelable: true });

    window.dispatchEvent(unloading);

    expect(unloading.defaultPrevented).toBe(true);
  });

  it("should block book export with the retained reason", async () => {
    await openBlocked(null);

    expect(readLatestProps(BookExportControl).unavailable).toBe("Finish authors");
  });

  it("should allow unloading after the block is released", async () => {
    await openBlocked(null);
    readLatestProps(AlbumAuthors).onBlock(undefined);
    const unloading = new Event("beforeunload", { cancelable: true });

    window.dispatchEvent(unloading);

    expect(unloading.defaultPrevented).toBe(false);
  });

  it("should allow outline selection after the block is released", async () => {
    await openBlocked(null);
    readLatestProps(AlbumAuthors).onBlock(undefined);

    readLatestProps(ChapterOutline).onSelect(chapter.id);

    expect(window.location.search).toBe("?part=chapter");
  });

  it("should keep the export issue target when a block prevents navigation", async () => {
    await openBlocked(null);
    const link = requireProvided(readLatestProps(BookExportControl).buildIssueLink?.(slotIssue));

    link.navigate();

    expect(window.location.search).toBe("");
  });

  async function openBlocked(part: string | null) {
    const refs = buildRefs();
    const user = await openWorkspace(refs, part);
    readLatestProps(AlbumAuthors).onBlock("Finish authors");
    return { refs, user };
  }
});

describe("AlbumWorkspace catalog departure", () => {
  it("should release the editing target before leaving", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs);
    refs.session.select.mockReturnValue(createDeferred<boolean>().promise);

    await user.click(screen.getByRole("link", { name: "Back to album catalog" }));

    expect({ path: window.location.pathname, release: refs.session.select.mock.lastCall }).toEqual({ path: "/albums/album", release: [null] });
  });

  it("should stay after disposal when the release completes", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs);
    const release = createDeferred<boolean>();
    refs.session.select.mockReturnValue(release.promise);
    await user.click(screen.getByRole("link", { name: "Back to album catalog" }));

    cleanup();
    release.resolve(true);
    await flushTimers();

    expect(window.location.pathname).toBe("/albums/album");
  });
});

describe("AlbumWorkspace chapter dialog", () => {
  it("should create a chapter requested from the outline", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    readLatestProps(ChapterOutline).onCreate(refs.opener);

    const saved = await readLatestProps(ChapterDialog).save(chapterDetails);

    expect({ saved, calls: vi.mocked(refs.client.createChapter).mock.calls }).toEqual({
      saved: chapterReceipt,
      calls: [[album.id, chapterDetails]],
    });
  });

  it("should update the selected chapter when its details are edited", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs, chapter.id);
    await user.click(screen.getByRole("button", { name: "Edit chapter details" }));

    const saved = await readLatestProps(ChapterDialog).save(chapterDetails);

    expect({ saved, calls: vi.mocked(refs.client.updateChapter).mock.calls }).toEqual({
      saved: chapterReceipt,
      calls: [[{ albumId: album.id, chapterId: chapter.id, details: chapterDetails }]],
    });
  });

  it.each([
    {
      name: "a new chapter",
      part: null,
      open: (refs: Refs) => {
        readLatestProps(ChapterOutline).onCreate(refs.opener);
        return Promise.resolve();
      },
      resource: undefined,
    },
    {
      name: "an existing chapter",
      part: chapter.id,
      open: (_refs: Refs, user: UserEvent) => user.click(screen.getByRole("button", { name: "Edit chapter details" })),
      resource: chapter.id,
    },
  ])("should scope dialog resources to $name", async ({ part, open, resource }) => {
    const refs = buildRefs();
    const user = await openWorkspace(refs, part);

    await open(refs, user);

    expect(readLatestProps(ChapterDialog).resources.maybeChapterId).toBe(resource);
  });

  it("should forward a saved chapter receipt", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    readLatestProps(ChapterOutline).onCreate(refs.opener);

    readLatestProps(ChapterDialog).onSaved(chapterReceipt);
    await flushTimers();

    expect(refs.onSaved).toHaveBeenCalledExactlyOnceWith(chapterReceipt);
  });

  it("should select a saved chapter", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    readLatestProps(ChapterOutline).onCreate(refs.opener);

    readLatestProps(ChapterDialog).onSaved(chapterReceipt);
    await flushTimers();

    expect(window.location.search).toBe("?part=chapter");
  });

  it("should return focus to the outline opener after saving a chapter", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    readLatestProps(ChapterOutline).onCreate(refs.opener);

    readLatestProps(ChapterDialog).onSaved(chapterReceipt);
    await flushTimers();

    expect(refs.opener).toHaveFocus();
  });

  it("should return focus to the details button after saving an existing chapter", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs, chapter.id);
    await user.click(screen.getByRole("button", { name: "Edit chapter details" }));

    readLatestProps(ChapterDialog).onSaved(chapterReceipt);
    await flushTimers();

    expect(screen.getByRole("button", { name: "Edit chapter details" })).toHaveFocus();
  });

  it("should focus the workspace after saving a chapter whose opener is gone", async () => {
    const refs = buildRefs();
    await openWorkspace(refs, chapter.id);
    readLatestProps(ChapterOutline).onCreate(refs.opener);
    refs.opener.remove();

    readLatestProps(ChapterDialog).onSaved(chapterReceipt);
    await flushTimers();

    expect(screen.getByRole("region", { name: "Album workspace" })).toHaveFocus();
  });

  it("should focus the workspace after reconciling a chapter whose opener is gone", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    readLatestProps(ChapterOutline).onCreate(refs.opener);
    refs.opener.remove();

    readLatestProps(ChapterDialog).onReconciled(chapter.id);
    await flushTimers();

    expect(screen.getByRole("region", { name: "Album workspace" })).toHaveFocus();
  });

  it("should focus the workspace when the dialog returns focus to a disabled opener", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    readLatestProps(ChapterOutline).onCreate(refs.opener);
    refs.opener.disabled = true;

    readLatestProps(ChapterDialog).returnFocus();
    await flushTimers();

    expect(screen.getByRole("region", { name: "Album workspace" })).toHaveFocus();
  });

  it("should return focus to the details button when the dialog closes", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs, chapter.id);
    await user.click(screen.getByRole("button", { name: "Edit chapter details" }));

    readLatestProps(ChapterDialog).returnFocus();
    readLatestProps(ChapterDialog).onClose();
    await flushTimers();

    expect(screen.getByRole("button", { name: "Edit chapter details" })).toHaveFocus();
  });

  it("should return focus to the details button after reconciling an existing chapter", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs, chapter.id);
    await user.click(screen.getByRole("button", { name: "Edit chapter details" }));

    readLatestProps(ChapterDialog).onReconciled(chapter.id);
    await flushTimers();

    expect(screen.getByRole("button", { name: "Edit chapter details" })).toHaveFocus();
  });

  it("should refresh without creating again when the dialog reconciles a chapter identity", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    readLatestProps(ChapterOutline).onCreate(refs.opener);

    readLatestProps(ChapterDialog).onReconciled(chapter.id);
    await flushTimers();

    expect({ refreshes: refs.onRefresh.mock.calls.length, creations: vi.mocked(refs.client.createChapter).mock.calls.length }).toEqual({
      refreshes: 1,
      creations: 0,
    });
  });

  it("should select a reconciled chapter", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    readLatestProps(ChapterOutline).onCreate(refs.opener);

    readLatestProps(ChapterDialog).onReconciled(chapter.id);
    await flushTimers();

    expect(window.location.search).toBe("?part=chapter");
  });

  it("should retry the workspace read after a reconciled refresh fails", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs);
    readLatestProps(ChapterOutline).onCreate(refs.opener);
    refs.setWorkspaceError(new Error("Saved acquisition failed"));
    readLatestProps(ChapterDialog).onReconciled(chapter.id);
    await flushTimers();

    await user.click(screen.getByRole("button", { name: "Retry workspace" }));
    await flushTimers();

    expect(refs.onRefresh).toHaveBeenCalledTimes(2);
  });

  it("should report a saved chapter whose workspace refresh fails", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    readLatestProps(ChapterOutline).onCreate(refs.opener);
    const acquisition = createDeferred<undefined>();
    refs.onSaved.mockReturnValueOnce(acquisition.promise);

    readLatestProps(ChapterDialog).onSaved(chapterReceipt);
    refs.setWorkspaceError(new Error("Saved workspace unavailable"));
    acquisition.resolve(undefined);
    await flushTimers();

    expect(screen.getByRole("alert")).toHaveTextContent("Chapter saved, but the workspace could not be refreshed.");
  });

  it("should retry acquisition without replaying a saved chapter", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs);
    readLatestProps(ChapterOutline).onCreate(refs.opener);
    const acquisition = createDeferred<undefined>();
    refs.onSaved.mockReturnValueOnce(acquisition.promise);
    readLatestProps(ChapterDialog).onSaved(chapterReceipt);
    refs.setWorkspaceError(new Error("Saved workspace unavailable"));
    acquisition.resolve(undefined);
    await flushTimers();

    await user.click(screen.getByRole("button", { name: "Retry workspace" }));
    refs.setWorkspaceError(undefined);
    await flushTimers();

    expect({
      receipts: refs.onSaved.mock.calls,
      refreshes: refs.onRefresh.mock.calls.length,
      creations: vi.mocked(refs.client.createChapter).mock.calls.length,
    }).toEqual({ receipts: [[chapterReceipt]], refreshes: 1, creations: 0 });
  });

  it("should block the photo pane with the dialog reason", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    readLatestProps(ChapterOutline).onCreate(refs.opener);

    requireProvided(readLatestProps(ChapterDialog).onBlock)("Finish chapter");

    expect(readLatestProps(PhotoPane).unavailable).toBe("Finish chapter");
  });

  it("should return focus to the outline opener when an unblocked dialog closes", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    readLatestProps(ChapterOutline).onCreate(refs.opener);
    requireProvided(readLatestProps(ChapterDialog).onBlock)("Finish chapter");

    requireProvided(readLatestProps(ChapterDialog).onBlock)(undefined);
    requireProvided(readLatestProps(ChapterDialog).returnFocus)();
    readLatestProps(ChapterDialog).onClose();
    await flushTimers();

    expect(refs.opener).toHaveFocus();
  });

  it("should grant the dialog the current authority", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs, chapter.id);

    await user.click(screen.getByRole("button", { name: "Edit chapter details" }));

    expect(readLatestProps(ChapterDialog).maybeAuthority?.()).toBe(0);
  });

  it("should withdraw the dialog authority when access is lost", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs, chapter.id);
    await user.click(screen.getByRole("button", { name: "Edit chapter details" }));

    refs.setAvailable(false);

    expect(readLatestProps(ChapterDialog).maybeAuthority?.()).toBeUndefined();
  });
});

describe("AlbumWorkspace album content", () => {
  it.each(albumSaves)("should return the acknowledged $name", async ({ save, acknowledged }) => {
    const refs = buildRefs();
    acknowledgeAlbumSaves(refs);
    const user = await openWorkspace(refs);

    const saved = await save(refs, user);

    expect(saved).toEqual(acknowledged);
  });

  it.each(albumSaves)("should publish the acknowledged album after saving $name", async ({ save, published }) => {
    const refs = buildRefs();
    acknowledgeAlbumSaves(refs);
    const user = await openWorkspace(refs);

    await save(refs, user);

    expect(refs.onAlbumSaved.mock.calls).toEqual([[published]]);
  });

  it.each(albumSaves)("should not refresh the workspace after saving $name", async ({ save }) => {
    const refs = buildRefs();
    acknowledgeAlbumSaves(refs);
    const user = await openWorkspace(refs);

    await save(refs, user);

    expect(refs.onRefresh).not.toHaveBeenCalled();
  });

  it("should write the requested synopsis", async () => {
    const refs = buildRefs();
    acknowledgeAlbumSaves(refs);
    await openWorkspace(refs);
    editText(refs);

    await readLatestProps(TextEditor).save("Requested synopsis");

    expect(refs.client.saveSynopsis).toHaveBeenCalledExactlyOnceWith(album.id, "Requested synopsis");
  });

  it("should write the trimmed album name", async () => {
    const refs = buildRefs();
    acknowledgeAlbumSaves(refs);
    const user = await openWorkspace(refs);
    await user.click(screen.getByRole("button", { name: "Edit album name" }));

    await readLatestProps(TextEditor).save("  Requested name  ");

    expect(refs.client.rename).toHaveBeenCalledExactlyOnceWith(album.id, "Requested name");
  });

  it("should read the current album name", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs);
    await user.click(screen.getByRole("button", { name: "Edit album name" }));

    const name = await readLatestProps(TextEditor).read();

    expect(name).toBe(album.title);
  });

  it("should configure the album name editor", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs);

    await user.click(screen.getByRole("button", { name: "Edit album name" }));

    expect({ label: readLatestProps(TextEditor).label, empty: readLatestProps(TextEditor).validate?.("") }).toEqual({
      label: "Album name",
      empty: expect.any(String) as string,
    });
  });

  it("should classify a failed authors publication as acknowledged without another write", async () => {
    const refs = buildRefs();
    vi.mocked(refs.client.saveAuthors).mockResolvedValue(album);
    refs.onAlbumSaved.mockImplementation(() => {
      throw new Error("Publication failed");
    });
    await openWorkspace(refs);

    const saving = readLatestProps(AlbumAuthors).save(album.authors);

    await expect(saving).rejects.toBeInstanceOf(AcknowledgedWriteError);
    expect({ writes: vi.mocked(refs.client.saveAuthors).mock.calls.length, refreshes: refs.onRefresh.mock.calls.length }).toEqual({
      writes: 1,
      refreshes: 0,
    });
  });

  it("should classify a rename acknowledged for another album as acknowledged without another write", async () => {
    const refs = buildRefs();
    vi.mocked(refs.client.rename).mockResolvedValue({ ...album, id: "other", title: "Wrong identity" });
    refs.onAlbumSaved.mockImplementation(() => {
      throw new Error("Publication failed");
    });
    const user = await openWorkspace(refs);
    await user.click(screen.getByRole("button", { name: "Edit album name" }));

    const saving = readLatestProps(TextEditor).save("New name");

    await expect(saving).rejects.toBeInstanceOf(AcknowledgedWriteError);
    expect({ writes: vi.mocked(refs.client.rename).mock.calls.length, refreshes: refs.onRefresh.mock.calls.length }).toEqual({
      writes: 1,
      refreshes: 0,
    });
  });

  it("should save a chapter description without refreshing", async () => {
    const refs = buildRefs();
    await openWorkspace(refs, chapter.id);
    editText(refs);

    await readLatestProps(TextEditor).save("Requested description");

    expect({ writes: vi.mocked(refs.client.saveDescription).mock.calls, refreshes: refs.onRefresh.mock.calls.length }).toEqual({
      writes: [[{ albumId: album.id, chapterId: chapter.id, text: "Requested description" }]],
      refreshes: 0,
    });
  });

  it("should save a caption in its chapter without refreshing", async () => {
    const refs = buildRefs();
    await openWorkspace(refs, chapter.id);

    await readCaptionOperations().save(photo.id, "Requested caption");

    expect({ writes: vi.mocked(refs.client.saveCaption).mock.calls, refreshes: refs.onRefresh.mock.calls.length }).toEqual({
      writes: [[{ chapterId: chapter.id, photoId: photo.id, text: "Requested caption" }]],
      refreshes: 0,
    });
  });

  it("should read the saved chapter description", async () => {
    const refs = buildRefs();
    await openWorkspace(refs, chapter.id);
    editText(refs);

    const description = await readLatestProps(TextEditor).read();

    expect(description).toBe(chapter.description);
  });

  it("should read the saved caption", async () => {
    const refs = buildRefs();
    await openWorkspace(refs, chapter.id);

    const caption = await readCaptionOperations().read(photo.id);

    expect(caption).toBe(photo.caption);
  });

  it("should read an absent caption as empty text", async () => {
    const refs = buildRefs();
    refs.setWorkspace({
      ...workspace,
      photoInventories: { [chapter.id]: { ...requireProvided(workspace.photoInventories[chapter.id]), photos: [{ ...photo, caption: null }] } },
    });
    await openWorkspace(refs);

    const caption = await readCaptionOperations().read(photo.id);

    expect(caption).toBe("");
  });

  it("should reject a caption save for an unknown photo", async () => {
    const refs = buildRefs();
    await openWorkspace(refs, chapter.id);

    const saving = readCaptionOperations().save("absent", "Text");

    await expect(saving).rejects.toBeInstanceOf(AlbumRequestError);
  });

  it("should reject a caption read for an unknown photo", async () => {
    const refs = buildRefs();
    await openWorkspace(refs, chapter.id);

    const reading = readCaptionOperations().read("absent");

    await expect(reading).rejects.toThrow("The saved photo could not be found");
  });

  it("should reject a description read after its chapter is removed", async () => {
    const refs = buildRefs();
    await openWorkspace(refs, chapter.id);
    editText(refs);
    refs.setWorkspace({ ...workspace, chapters: [] });

    const reading = readLatestProps(TextEditor).read();

    await expect(reading).rejects.toThrow("The saved chapter could not be found");
  });

  it("should reject authors reads after saved acquisition fails", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    refs.setWorkspaceError(new Error("Acquisition failed"));

    const reading = readLatestProps(AlbumAuthors).read();

    await expect(reading).rejects.toThrow("Saved content acquisition failed");
  });

  it("should refresh the workspace for the photo program", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    await requireProvided(vi.mocked(createPlacementSession).mock.lastCall?.[1])();

    expect(refs.onRefresh).toHaveBeenCalledOnce();
  });

  it("should reject the photo program refresh after saved acquisition fails", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    refs.setWorkspaceError(new Error("Acquisition failed"));

    const refreshing = requireProvided(vi.mocked(createPlacementSession).mock.lastCall?.[1])();

    await expect(refreshing).rejects.toThrow("Workspace refresh failed");
  });

  it.each([
    { name: "authors", read: () => readLatestProps(AlbumAuthors).maybeAuthority?.(), part: null, available: true, authority: 0 },
    { name: "authors", read: () => readLatestProps(AlbumAuthors).maybeAuthority?.(), part: null, available: false, authority: undefined },
    { name: "captions", read: () => readCaptionOperations().maybeAuthority?.(), part: null, available: true, authority: 1 },
    { name: "captions", read: () => readCaptionOperations().maybeAuthority?.(), part: null, available: false, authority: undefined },
  ])("should grant $name authority $authority when access available=$available", async ({ read, part, available, authority }) => {
    const refs = buildRefs();
    await openWorkspace(refs, part);

    refs.setAvailable(available);

    expect(read()).toBe(authority);
  });
});

describe("AlbumWorkspace editing blocks", () => {
  it("should block authors with the name editor reason", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs);
    await user.click(screen.getByRole("button", { name: "Edit album name" }));

    readLatestProps(TextEditor).onBlock("Finish name");
    readLatestProps(AlbumAuthors).onBlock("Finish authors");

    expect(readLatestProps(AlbumAuthors).unavailable).toBe("Finish name");
  });

  it("should explain blocked history with the name editor reason", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs);
    await user.click(screen.getByRole("button", { name: "Edit album name" }));

    readLatestProps(TextEditor).onBlock("Finish name");

    expect(screen.getByRole("button", { name: "Undo" })).toHaveAccessibleDescription("Finish name");
  });

  it("should release authors when the name editor unblocks", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs);
    await user.click(screen.getByRole("button", { name: "Edit album name" }));
    readLatestProps(TextEditor).onBlock("Finish name");

    readLatestProps(TextEditor).onBlock(undefined);

    expect(readLatestProps(AlbumAuthors).unavailable).toBeUndefined();
  });

  it("should return focus to the album name button when its editor closes", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs);
    await user.click(screen.getByRole("button", { name: "Edit album name" }));

    readLatestProps(TextEditor).returnFocus();
    readLatestProps(TextEditor).onClose();
    await flushTimers();

    expect(screen.getByRole("button", { name: "Edit album name" })).toHaveFocus();
  });

  it("should block the photo pane with a caption reason", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    readCaptionOperations().onBlock(photo.id, "Finish caption");

    expect(readLatestProps(PhotoPane).unavailable).toBe("Finish caption");
  });

  it("should release the photo pane when a caption unblocks", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    readCaptionOperations().onBlock(photo.id, "Finish caption");

    readCaptionOperations().onBlock(photo.id, undefined);

    expect(readLatestProps(PhotoPane).unavailable).toBeUndefined();
  });

  it("should present a retained caption for an unplaced photo", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    const caption = buildContentSave<string>();
    caption.setDraft({ original: "Saved", edited: "Retained" });

    refs.setCaptionSessions([{ photoId: photo.id, save: caption.save }]);

    expect(readLatestProps(RetainedCaption).focus).toBe(refs.captions.focus);
  });

  it("should focus the workspace when a retained caption returns focus", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    const caption = buildContentSave<string>();
    caption.setDraft({ original: "Saved", edited: "Retained" });
    refs.setCaptionSessions([{ photoId: photo.id, save: caption.save }]);

    readLatestProps(RetainedCaption).returnFocus();

    expect(screen.getByRole("region", { name: "Album workspace" })).toHaveFocus();
  });

  it("should omit retained caption feedback for a photo that is still placed", async () => {
    const refs = buildRefs();
    await openWorkspace(refs, chapter.id);
    const caption = buildContentSave<string>();
    caption.setDraft({ original: "Saved", edited: "Retained" });
    refs.setPlacements([
      {
        kind: "spread",
        id: "placement",
        slotId: photoSlot.id,
        photoId: photo.id,
        captionCorner: "top_left",
        transform: { x: 0, y: 0, zoom: 1, mirrored: false },
      },
    ]);

    refs.setCaptionSessions([{ photoId: photo.id, save: caption.save }]);

    expect(RetainedCaption).not.toHaveBeenCalled();
  });

  it("should save the bleed chosen in the chapter composition controls", async () => {
    const refs = buildRefs();
    refs.setSnapshot(snapshotSpread(chapterOpening));
    const user = await openWorkspace(refs, chapter.id);

    await user.click(screen.getByRole("checkbox", { name: "Spread bleed" }));

    expect(refs.placement.edit.mock.calls).toEqual([[{ operation: "bleed", enabled: true }]]);
  });

  it("should save the bleed chosen in the album opening composition controls", async () => {
    const refs = buildRefs();
    refs.setSnapshot(snapshotSpread(opening));
    const user = await openWorkspace(refs);

    await user.click(screen.getByRole("checkbox", { name: "Spread bleed" }));

    expect(refs.placement.edit.mock.calls).toEqual([[{ operation: "bleed", enabled: true }]]);
  });

  it("should show the browser alias and rename it through the editing session", async () => {
    const refs = buildRefs();
    const rename = vi.spyOn(refs.session, "rename");
    const user = await openWorkspace(refs);
    await user.click(screen.getByRole("button", { name: "Edit your name" }));
    await user.clear(screen.getByRole("textbox", { name: "Your name" }));
    await user.type(screen.getByRole("textbox", { name: "Your name" }), "Mara");

    await user.click(screen.getByRole("button", { name: "Save name" }));

    expect({ renamed: rename.mock.calls, alias: screen.getByTitle("Browser alias: Cosmin").textContent }).toEqual({
      renamed: [["Mara"]],
      alias: "Cosmin",
    });
  });

  it("should refresh when the outline retries its thumbnails", async () => {
    const refs = buildRefs();
    await openWorkspace(refs, chapter.id);

    requireProvided(readLatestProps(ChapterOutline).onRetry)();

    expect(refs.onRefresh).toHaveBeenCalledOnce();
  });

  it("should explain workspace refreshes to the outline", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    refs.setWorkspaceLoading(true);

    expect(readLatestProps(ChapterOutline).unavailable).toBe("Refreshing saved workspace. Please wait.");
  });

  it("should block book export with the history message", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    refs.setHistoryMessage("Resolve history");
    refs.setHistoryUnavailable(true);

    expect(readLatestProps(BookExportControl).unavailable).toBe("Resolve history");
  });
});

describe("AlbumWorkspace content history", () => {
  it.each([
    {
      name: "description",
      part: chapter.id,
      complete: (refs: Refs) => {
        completeText(refs, "Before", "After");
      },
      label: "Edit chapter description",
    },
    {
      name: "authors",
      part: null,
      complete: () => {
        requireProvided(readLatestProps(AlbumAuthors).onCompleted)(["Cosmin"], ["Mara"]);
      },
      label: "Change authors",
    },
    {
      name: "caption",
      part: null,
      complete: () => {
        requireProvided(readCaptionOperations().onCompleted)(photo.id, "Before caption", "After caption");
      },
      label: "Edit caption",
    },
  ])("should record a changed $name as one labelled history action", async ({ part, complete, label }) => {
    const refs = buildRefs();
    await openWorkspace(refs, part);

    complete(refs);

    expect({
      records: refs.history.record.mock.calls,
      labels: vi.mocked(createContentCompensation).mock.calls.map(([operations]) => operations.label),
    }).toEqual({ records: [[action]], labels: [label] });
  });

  it.each([
    {
      name: "description",
      part: chapter.id,
      complete: (refs: Refs) => {
        completeText(refs, "Same", "Same");
      },
    },
    {
      name: "album name",
      part: null,
      complete: async (_refs: Refs, user: UserEvent) => {
        await user.click(screen.getByRole("button", { name: "Edit album name" }));
        requireProvided(readLatestProps(TextEditor).onCompleted)(album.title, album.title);
      },
    },
    {
      name: "reordering of authors",
      part: null,
      complete: () => {
        requireProvided(readLatestProps(AlbumAuthors).onCompleted)(["Cosmin", "Mara"], ["Mara", "Cosmin"]);
      },
    },
    {
      name: "caption",
      part: null,
      complete: () => {
        requireProvided(readCaptionOperations().onCompleted)(photo.id, "Same", "Same");
      },
    },
  ])("should not record an unchanged $name", async ({ part, complete }) => {
    const refs = buildRefs();
    const user = await openWorkspace(refs, part);

    await complete(refs, user);

    expect(refs.history.record).not.toHaveBeenCalled();
  });

  it("should start a new history after the dialog reports a boundary", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs, chapter.id);
    await user.click(screen.getByRole("button", { name: "Edit chapter details" }));

    requireProvided(readLatestProps(ChapterDialog).onHistoryBoundary)();

    expect(refs.history.reset).toHaveBeenLastCalledWith("The chapter or photo source was saved. A new Undo history has started.");
  });

  it("should clear history after editing access is lost", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    refs.setLossRevision(1);
    await flushTimers();

    expect(refs.history.reset).toHaveBeenLastCalledWith(
      "Editing access was lost. Undo history has been cleared; retained drafts still require review.",
    );
  });

  describe.each(contentHistories)("$kind history at $part", ({ part, label, saved, countWrites, written, complete }) => {
    it("should read the saved value after one refresh", async () => {
      const { refs, operations } = await completeContent();

      const value = await operations.read();

      expect({ value, refreshes: refs.onRefresh.mock.calls.length }).toEqual({ value: saved, refreshes: 1 });
    });

    it("should compare values against the saved state", async () => {
      const { operations } = await completeContent();

      const comparisons = [
        operations.matchesSaved(operations.before, operations.before),
        operations.matchesSaved(operations.before, operations.after),
      ];

      expect(comparisons).toEqual([true, false]);
    });

    it("should prepare access without a refusal", async () => {
      const { operations } = await completeContent();

      const refusal = await operations.prepare();

      expect(refusal).toBeUndefined();
    });

    it("should write the restored value", async () => {
      const { refs, operations } = await completeContent();

      await operations.write(operations.after);

      expect(countWrites(refs)).toEqual(written);
    });

    it("should record one labelled history action", async () => {
      const { refs, operations } = await completeContent();

      expect({ label: operations.label, records: refs.history.record.mock.calls }).toEqual({ label, records: [[action]] });
    });

    async function completeContent() {
      const refs = buildRefs();
      vi.mocked(refs.client.saveAuthors).mockResolvedValue(album);
      vi.mocked(refs.client.saveSynopsis).mockResolvedValue(album);
      vi.mocked(refs.client.rename).mockResolvedValue(album);
      const user = await openWorkspace(refs, part);
      await complete(refs, user);
      return { refs, operations: requireProvided(vi.mocked(createContentCompensation).mock.lastCall?.[0]) };
    }
  });
});

describe("AlbumWorkspace chapter history", () => {
  it("should not record an unchanged chapter save", async () => {
    const { refs, dialog } = await openChapterDialog();

    requireProvided(dialog.onBookSaved)(chapterBefore, chapterBefore);

    expect(refs.history.record).not.toHaveBeenCalled();
  });

  it("should record a changed chapter save as one history action", async () => {
    const { refs, dialog } = await openChapterDialog();

    requireProvided(dialog.onBookSaved)(chapterBefore, chapterAfter);

    expect(refs.history.record).toHaveBeenCalledExactlyOnceWith(action);
  });

  it("should group consecutive chapter saves into the latest saved state", async () => {
    const { refs, dialog } = await recordChapter();
    const latest = { ...chapterAfter, details: { ...chapterAfter.details, name: "Tokyo" } };

    requireProvided(dialog.onBookSaved)(chapterBefore, latest);

    expect({
      programs: vi.mocked(createChapterCompensation).mock.calls.length,
      after: vi.mocked(createChapterCompensation).mock.lastCall?.[0].after.details,
      records: refs.history.record.mock.calls.length,
    }).toEqual({ programs: 1, after: latest.details, records: 1 });
  });

  it("should start a new group after access changes", async () => {
    const { refs, dialog } = await recordChapter();

    refs.setLossRevision(1);
    requireProvided(dialog.onBookSaved)(chapterBefore, chapterAfter);

    expect(createChapterCompensation).toHaveBeenCalledTimes(2);
  });

  it("should read saved chapter details", async () => {
    const { operations } = await recordChapter();

    const details = await operations.readDetails();

    expect(details).toEqual(chapterDetails);
  });

  it("should read saved chapter gear", async () => {
    const { operations } = await recordChapter();

    const gear = await operations.readGear();

    expect(gear).toEqual([]);
  });

  it("should save chapter details", async () => {
    const { refs, operations } = await recordChapter();

    await operations.saveDetails(chapterAfter.details);

    expect(refs.client.updateChapter).toHaveBeenCalledExactlyOnceWith({ albumId: album.id, chapterId: chapter.id, details: chapterAfter.details });
  });

  it("should save chapter gear", async () => {
    const { refs, operations } = await recordChapter();

    await operations.saveGear([]);

    expect(refs.client.saveChapterGear).toHaveBeenCalledExactlyOnceWith({ albumId: album.id, chapterId: chapter.id, cameras: [] });
  });

  it("should prepare chapter access without a refusal", async () => {
    const { operations } = await recordChapter();

    const refusal = await operations.prepare();

    expect(refusal).toBeUndefined();
  });

  it("should reject details of a chapter that is no longer saved", async () => {
    const { refs, operations } = await recordChapter();
    vi.mocked(refs.client.readChapters).mockResolvedValue([]);

    const reading = operations.readDetails();

    await expect(reading).rejects.toBeInstanceOf(AlbumRequestError);
  });

  async function openChapterDialog() {
    const refs = buildRefs();
    const user = await openWorkspace(refs, chapter.id);
    await user.click(screen.getByRole("button", { name: "Edit chapter details" }));
    return { refs, dialog: readLatestProps(ChapterDialog) };
  }

  async function recordChapter() {
    const { refs, dialog } = await openChapterDialog();
    requireProvided(dialog.onBookSaved)(chapterBefore, chapterAfter);
    return { refs, dialog, operations: requireProvided(vi.mocked(createChapterCompensation).mock.lastCall?.[0]) };
  }
});

describe("AlbumWorkspace history traversal", () => {
  it.each([
    { direction: "undo", name: `Undo: ${action.label}` },
    { direction: "redo", name: `Redo: ${action.label}` },
  ])("should $direction through the history engine and refresh once", async ({ name, direction }) => {
    const refs = buildRefs();
    refs.history.nextUndo.mockReturnValue(action);
    refs.history.nextRedo.mockReturnValue(action);
    const user = await openWorkspace(refs);

    await user.click(screen.getByRole("button", { name }));
    await flushTimers();

    expect({ traversals: refs.history.traverse.mock.calls, refreshes: refs.onRefresh.mock.calls.length }).toEqual({
      traversals: [[direction]],
      refreshes: 1,
    });
  });

  it("should block history while a traversal is pending", async () => {
    const refs = buildRefs();
    refs.history.nextUndo.mockReturnValue(action);
    refs.history.traverse.mockReturnValueOnce(createDeferred<undefined>().promise);
    const user = await openWorkspace(refs);

    await user.click(screen.getByRole("button", { name: `Undo: ${action.label}` }));

    expect(screen.getByRole("button", { name: `Undo: ${action.label}` })).toHaveAccessibleDescription("Finishing the history action. Please wait.");
  });

  it("should reconcile an uncertain history action and refresh once", async () => {
    const refs = buildRefs();
    refs.history.uncertain.mockReturnValue(true);
    const user = await openWorkspace(refs);

    await user.click(screen.getByRole("button", { name: "Read saved history action" }));
    await flushTimers();

    expect({ reconciliations: refs.history.reconcile.mock.calls.length, refreshes: refs.onRefresh.mock.calls.length }).toEqual({
      reconciliations: 1,
      refreshes: 1,
    });
  });
});

describe("AlbumWorkspace history targets", () => {
  it("should refuse a persistently absent target after one refresh", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    const refusal = await readSpreadOperations().prepare("absent", false);

    expect({ refusal, refreshes: refs.onRefresh.mock.calls.length }).toEqual({ refusal: "The saved spread is no longer available.", refreshes: 1 });
  });

  it("should refuse a target whose read completes after access is lost", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    const acquisition = createDeferred<undefined>();
    refs.onRefresh.mockReturnValue(acquisition.promise);

    const preparing = readSpreadOperations().prepare("absent", false);
    refs.setAvailable(false);
    acquisition.resolve(undefined);

    expect({ refusal: await preparing, acquisitions: refs.session.select.mock.calls.filter(([target]) => target?.id === "absent") }).toEqual({
      refusal: accessLost,
      acquisitions: [],
    });
  });

  it("should refuse any target after access is lost", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    refs.setAvailable(false);

    const refusal = await readSpreadOperations().prepare(opening.id, false);

    expect(refusal).toBe(accessLost);
  });

  it("should refuse a target when access is lost while acquiring it", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    const acquisition = createDeferred<boolean>();
    refs.session.select.mockReturnValue(acquisition.promise);

    const preparing = readSpreadOperations().prepare(photoSpread.id, true);
    await flushTimers();
    refs.setAvailable(false);
    acquisition.resolve(true);

    expect({ refusal: await preparing, refreshes: refs.onRefresh.mock.calls.length }).toEqual({ refusal: accessLost, refreshes: 0 });
  });

  it("should confirm ownership of a previously absent target", async () => {
    const { refs } = await prepareAbsentTarget();

    expect(refs.session.select).toHaveBeenLastCalledWith({ kind: "spread", id: photoSpread.id }, true);
  });

  it.each([
    { available: true, refusal: undefined },
    { available: false, refusal: accessLost },
  ])("should resolve a previously absent target with $refusal when access available=$available", async ({ available, refusal }) => {
    const { refs, grant, preparing } = await prepareAbsentTarget();

    refs.setTargetBlockReason(undefined);
    refs.setAvailable(available);
    grant.resolve(true);

    expect({ refusal: await preparing, search: window.location.search }).toEqual({ refusal, search: "?part=photo-spread" });
  });

  async function prepareAbsentTarget() {
    const refs = buildRefs();
    refs.setWorkspace({ ...workspace, spreads: [opening, chapterOpening] });
    await openWorkspace(refs);
    const acquisition = createDeferred<undefined>();
    const grant = createDeferred<boolean>();
    refs.onRefresh.mockReturnValueOnce(acquisition.promise).mockResolvedValue(undefined);
    refs.session.select.mockResolvedValueOnce(true).mockReturnValueOnce(grant.promise);
    refs.setTargetBlockReason("Acquire saved spread ownership");
    const preparing = readSpreadOperations().prepare(photoSpread.id, true);
    refs.setWorkspace(workspace);
    acquisition.resolve(undefined);
    await flushTimers();
    return { refs, grant, preparing };
  }
});

describe.each(spreadIntents)("AlbumWorkspace $kind spread intent", ({ kind, destination, findFocusTarget, request }) => {
  it("should save the intent for the selected chapter", async () => {
    const { refs, opener } = await requestIntent();

    const [command, options] = requireProvided(refs.spreads.saveSpreadCommand.mock.lastCall);

    expect({ command, options }).toEqual({
      command: expect.objectContaining({ kind, opener }) as unknown,
      options: { selection: chapter.id, confirmPlacements: false, visible: workspace.spreads },
    });
  });

  it("should reconcile once after one refresh", async () => {
    const { refs } = await requestIntent();

    expect({ refreshes: refs.onRefresh.mock.calls.length, reconciliations: refs.spreads.reconcile.mock.calls.length }).toEqual({
      refreshes: 1,
      reconciliations: 1,
    });
  });

  it("should settle focus on the still-enabled opener or the workspace", async () => {
    const { opener } = await requestIntent();

    await flushTimers();

    expect(findFocusTarget(opener)).toHaveFocus();
  });

  async function requestIntent() {
    const refs = buildRefs();
    refs.spreads.saveSpreadCommand.mockResolvedValue(destination);
    const user = await openWorkspace(refs, chapter.id);
    const opener = await request(refs, user);
    await waitFor(() => {
      expect(refs.spreads.reconcile).toHaveBeenCalledOnce();
    });
    return { refs, opener };
  }
});

describe("AlbumWorkspace spread commands", () => {
  it("should ask for confirmation before deleting an occupied spread", async () => {
    const { confirmation } = await requestOccupiedDelete(2);

    expect(confirmation).toHaveTextContent("This spread contains 2 placements.");
  });

  it("should block history while confirming", async () => {
    await requestOccupiedDelete(2);

    expect(screen.getByRole("button", { name: "Undo" })).toHaveAccessibleDescription("Finish the spread confirmation.");
  });

  it("should repeat a confirmed command", async () => {
    const { refs, user, confirmation } = await requestOccupiedDelete(2);

    await user.click(within(confirmation).getByRole("button", { name: "Confirm" }));
    await flushTimers();

    expect(refs.spreads.saveSpreadCommand.mock.lastCall?.[1].confirmPlacements).toBe(true);
  });

  it("should not reconcile a confirmed command when its refresh fails", async () => {
    const { refs, user, confirmation } = await requestOccupiedDelete(2);
    refs.setWorkspaceError(new Error("Read failed"));

    await user.click(within(confirmation).getByRole("button", { name: "Confirm" }));
    await flushTimers();

    expect({ refreshes: refs.onRefresh.mock.calls.length, reconciliations: refs.spreads.reconcile.mock.calls.length }).toEqual({
      refreshes: 1,
      reconciliations: 0,
    });
  });

  it("should reconcile a confirmed command after retrying its refresh without saving again", async () => {
    const { refs, user, confirmation } = await requestOccupiedDelete(2);
    refs.setWorkspaceError(new Error("Read failed"));
    await user.click(within(confirmation).getByRole("button", { name: "Confirm" }));
    await flushTimers();
    const acquisition = createDeferred<undefined>();
    refs.onRefresh.mockReturnValue(acquisition.promise);

    await user.click(screen.getByRole("button", { name: "Retry workspace" }));
    refs.setWorkspaceError(undefined);
    acquisition.resolve(undefined);
    await waitFor(() => {
      expect(refs.spreads.reconcile).toHaveBeenCalledOnce();
    });

    expect(refs.spreads.saveSpreadCommand).toHaveBeenCalledTimes(2);
  });

  it("should return focus to the opener when the confirmation is cancelled", async () => {
    const { refs, user, confirmation } = await requestOccupiedDelete(3);

    await user.click(within(confirmation).getByRole("button", { name: "Cancel" }));
    await flushTimers();

    expect(refs.opener).toHaveFocus();
  });

  it("should not save a template that is already applied", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs, chapter.id);
    const option = await screen.findByRole("button", { name: "Text layout" });
    await waitFor(() => {
      expect(option).toBeEnabled();
    });

    await user.click(option);

    expect(refs.spreads.saveSpreadCommand).not.toHaveBeenCalled();
  });

  it.each([
    { failure: new RejectedWriteError(400, "Invalid action"), retry: "Retry spread action", writes: 2 },
    { failure: new RejectedWriteError(409, "Changed composition"), retry: "Reload saved workspace", writes: 1 },
    { failure: new AlbumRequestError(500, "Unknown outcome"), retry: "Reload saved workspace", writes: 1 },
    { failure: new Error("Lost acknowledgement"), retry: "Reload saved workspace", writes: 1 },
  ])("should recover with $retry and $writes writes", async ({ failure, retry, writes }) => {
    const refs = buildRefs();
    refs.spreads.saveSpreadCommand.mockRejectedValueOnce(failure).mockResolvedValue({ kind: "part", part: chapter.id });
    const user = await openWorkspace(refs, chapter.id);
    readLatestProps(ChapterOutline).onAdd(chapter.id, chapterOpening.id, refs.opener);
    const button = await screen.findByRole("button", { name: retry });

    await user.click(button);
    await flushTimers();

    expect({
      writes: refs.spreads.saveSpreadCommand.mock.calls.length,
      refreshes: refs.onRefresh.mock.calls.length,
      reconciliations: refs.spreads.reconcile.mock.calls.length,
    }).toEqual({ writes, refreshes: 1, reconciliations: 1 });
  });

  it("should keep an uncertain outcome when the saved reload fails", async () => {
    const refs = buildRefs();
    refs.spreads.saveSpreadCommand.mockRejectedValue(new Error("Lost acknowledgement"));
    const user = await openWorkspace(refs, chapter.id);
    readLatestProps(ChapterOutline).onAdd(chapter.id, chapterOpening.id, refs.opener);
    const reloadWorkspaceButton = await screen.findByRole("button", { name: "Reload saved workspace" });
    const acquisition = createDeferred<undefined>();
    refs.onRefresh.mockReturnValue(acquisition.promise);

    await user.click(reloadWorkspaceButton);
    refs.setWorkspaceError(new Error("Read failed"));
    acquisition.resolve(undefined);
    await flushTimers();

    expect({
      message: screen.queryByText("Spread outcome is uncertain. Reload saved workspace before choosing the action again.") !== null,
      writes: refs.spreads.saveSpreadCommand.mock.calls.length,
      reconciliations: refs.spreads.reconcile.mock.calls.length,
    }).toEqual({ message: true, writes: 1, reconciliations: 0 });
  });

  it("should report a failed reconciliation", async () => {
    await failReconciliation();

    expect(screen.getByRole("alert")).toHaveTextContent("The request could not be completed. Please try again.");
  });

  it("should focus the workspace after a failed reconciliation", async () => {
    await failReconciliation();

    expect(screen.getByRole("region", { name: "Album workspace" })).toHaveFocus();
  });

  it("should retry only acquisition and reconciliation after a failed reconciliation", async () => {
    const { refs, user, retryButton } = await failReconciliation();
    refs.opener.remove();

    await user.click(retryButton);
    await flushTimers();

    expect({
      writes: refs.spreads.saveSpreadCommand.mock.calls.length,
      reconciliations: refs.spreads.reconcile.mock.calls.length,
      refreshes: refs.onRefresh.mock.calls.length,
      focused: document.activeElement === screen.getByRole("region", { name: "Album workspace" }),
    }).toEqual({ writes: 1, reconciliations: 2, refreshes: 2, focused: true });
  });

  it("should not refresh after disposal when a pending command completes", async () => {
    const refs = buildRefs();
    const pending = createDeferred<{ kind: "part"; part: string }>();
    refs.spreads.saveSpreadCommand.mockReturnValue(pending.promise);
    await openWorkspace(refs, chapter.id);

    readLatestProps(ChapterOutline).onAdd(chapter.id, chapterOpening.id, refs.opener);
    cleanup();
    pending.resolve({ kind: "part", part: photoSpread.id });
    await flushTimers();

    expect(refs.onRefresh).not.toHaveBeenCalled();
  });

  it("should not reconcile after disposal during saved acquisition", async () => {
    const refs = buildRefs();
    await openWorkspace(refs, chapter.id);
    const acquisition = createDeferred<undefined>();
    refs.onRefresh.mockReturnValue(acquisition.promise);

    readLatestProps(ChapterOutline).onAdd(chapter.id, chapterOpening.id, refs.opener);
    await waitFor(() => {
      expect(refs.onRefresh).toHaveBeenCalledOnce();
    });
    cleanup();
    acquisition.resolve(undefined);
    await flushTimers();

    expect(refs.spreads.reconcile).not.toHaveBeenCalled();
  });

  it("should ignore a rejected command after disposal", async () => {
    const refs = buildRefs();
    await openWorkspace(refs, chapter.id);
    refs.spreads.saveSpreadCommand.mockRejectedValue(new Error("Late failed acknowledgement"));

    readLatestProps(ChapterOutline).onAdd(chapter.id, chapterOpening.id, refs.opener);
    cleanup();
    await flushTimers();

    expect({ refreshes: refs.onRefresh.mock.calls.length, reconciliations: refs.spreads.reconcile.mock.calls.length }).toEqual({
      refreshes: 0,
      reconciliations: 0,
    });
  });

  async function requestOccupiedDelete(placements: number) {
    const refs = buildRefs();
    refs.spreads.saveSpreadCommand
      .mockRejectedValueOnce(new SpreadOccupiedError(placements))
      .mockResolvedValue({ kind: "part", part: photoSpread.id });
    const user = await openWorkspace(refs, chapter.id);
    readLatestProps(ChapterOutline).onDelete(photoSpread.id, refs.opener);
    const confirmation = await screen.findByRole("alertdialog", { name: "Delete occupied spread?" });
    return { refs, user, confirmation };
  }

  async function failReconciliation() {
    const refs = buildRefs();
    refs.spreads.reconcile.mockImplementationOnce(() => {
      throw new Error("Saved aliases unavailable");
    });
    const user = await openWorkspace(refs, chapter.id);
    readLatestProps(ChapterOutline).onAdd(chapter.id, chapterOpening.id, refs.opener);
    const retryButton = await screen.findByRole("button", { name: "Retry workspace" });
    return { refs, user, retryButton };
  }
});

describe("AlbumWorkspace photos", () => {
  it("should refresh photos for the chapter scope", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    readLatestProps(PhotoPane).onRefresh();

    expect(refs.onPhotoRefresh).toHaveBeenCalledExactlyOnceWith([chapter.id]);
  });

  it("should forward inventory retries", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    requireProvided(readLatestProps(PhotoPane).onRetryInventory)(chapter.id);

    expect(refs.onInventoryRetry).toHaveBeenCalledExactlyOnceWith(chapter.id);
  });

  it.each([
    {
      name: "a photo",
      choose: () => {
        requireProvided(readLatestProps(PhotoPane).onChoosePhoto)(photo.id);
      },
      status: "Photo selected",
    },
    {
      name: "a move",
      choose: () => {
        requireProvided(readLatestProps(SpreadCanvas).editing).onChoose({ kind: "move", placementId: "placed" });
      },
      status: "Move selected. Choose a destination slot to move or swap.",
    },
  ])("should announce $name choice", async ({ choose, status }) => {
    const refs = buildRefs();
    await openWorkspace(refs);

    choose();

    expect(screen.getByRole("status")).toHaveTextContent(status);
  });

  it("should cancel a photo choice", async () => {
    const refs = buildRefs();
    const user = await openWorkspace(refs);
    requireProvided(readLatestProps(PhotoPane).onChoosePhoto)(photo.id);

    await user.click(screen.getByRole("button", { name: "Cancel photo choice" }));

    expect(screen.queryByRole("button", { name: "Cancel photo choice" })).not.toBeInTheDocument();
  });

  it.each([
    { name: "Retry photos", operation: "retry" as const },
    { name: "Apply retained photo adjustments", operation: "applyRetained" as const },
    { name: "Discard retained photo adjustments", operation: "discardRetained" as const },
  ])("should delegate $name to the placement session", async ({ name, operation }) => {
    const refs = buildRefs();
    refs.setPhotoError("Read failed");
    refs.setRetained(true);
    const user = await openWorkspace(refs);

    await user.click(screen.getByRole("button", { name }));

    expect(refs.placement[operation]).toHaveBeenCalledOnce();
  });

  it.each([
    { name: "Discard retained photo adjustments", state: "saving", arrange: (refs: Refs) => refs.setPhotoSaving(true) },
    { name: "Retry photos", state: "saving", arrange: (refs: Refs) => refs.setPhotoSaving(true) },
    { name: "Retry photos", state: "loading", arrange: (refs: Refs) => refs.setPhotoLoading(true) },
  ])("should disable $name while photos are $state", async ({ name, arrange }) => {
    const refs = buildRefs();
    refs.setPhotoError("Read failed");
    refs.setRetained(true);
    await openWorkspace(refs);

    arrange(refs);

    expect(screen.getByRole("button", { name })).toBeDisabled();
  });

  it("should reconcile a matching acknowledged snapshot", async () => {
    const refs = buildRefs();
    const saved = snapshotSpread(chapterOpening);
    refs.setSnapshot(saved);

    await openWorkspace(refs, chapter.id);

    expect({ reconciled: refs.placement.reconcile.mock.calls, spread: readLatestProps(ChapterOutline).spreads[1] }).toEqual({
      reconciled: [[saved]],
      spread: chapterOpening,
    });
  });

  it("should ignore a snapshot for another selected identity", async () => {
    const refs = buildRefs();
    refs.setSnapshot(snapshotSpread(chapterOpening));
    await openWorkspace(refs, chapter.id);

    refs.setSnapshot(snapshotSpread(photoSpread));

    expect({ slots: readLatestProps(SpreadCanvas).slots, reconciliations: refs.placement.reconcile.mock.calls.length }).toEqual({
      slots: chapterOpening.slots,
      reconciliations: 1,
    });
  });

  it("should defer the cover read while photo acquisition is pending", async () => {
    const refs = buildRefs();
    refs.setPhotoLoading(true);

    await openWorkspace(refs, "cover");

    expect(refs.placement.load).not.toHaveBeenCalled();
  });

  it("should read the cover once photo acquisition is ready", async () => {
    const refs = buildRefs();
    refs.setPhotoLoading(true);
    await openWorkspace(refs, "cover");

    refs.setPhotoLoading(false);
    refs.setWorkspace({ ...workspace, spreads: [...workspace.spreads] });
    await flushTimers();

    expect(refs.placement.load).toHaveBeenCalledExactlyOnceWith(album.id, { kind: "cover" });
  });
});

describe("AlbumWorkspace placement history", () => {
  const before = snapshotSpread(photoSpread);
  const after = {
    ...before,
    placements: [
      {
        kind: "spread" as const,
        id: "placement",
        photoId: photo.id,
        slotId: photoSlot.id,
        captionCorner: "bottom_right" as const,
        transform: { x: 0, y: 0, zoom: 1, mirrored: false },
      },
    ],
  };
  const command: PlacementEdit = { operation: "place", photoId: photo.id, slotId: photoSlot.id };

  it("should not record an unchanged placement", async () => {
    const refs = await completePlacement(before);

    expect(refs.history.record).not.toHaveBeenCalled();
  });

  it("should record a changed placement as one history action", async () => {
    const refs = await completePlacement(after);

    expect(refs.history.record).toHaveBeenCalledExactlyOnceWith(action);
  });

  it("should project the placement with its resolved spread identity", async () => {
    const refs = await completePlacement(after);
    const operations = requireProvided(vi.mocked(createPlacementCompensation).mock.lastCall?.[0]);

    const projection = { context: operations.context(), label: operations.label, before: operations.before, after: operations.after };

    expect({ projection, client: operations.client, resolved: refs.spreads.resolve.mock.calls }).toEqual({
      projection: { context: { kind: "spread", id: "resolved" }, label: "Place photo", before, after },
      client: refs.client,
      resolved: [[photoSpread.id]],
    });
  });

  it("should authorize the placement once its resolved spread is saved", async () => {
    const refs = await completePlacement(after);
    const operations = requireProvided(vi.mocked(createPlacementCompensation).mock.lastCall?.[0]);
    refs.setWorkspace({ ...workspace, spreads: [opening, chapterOpening, { ...photoSpread, id: "resolved" }] });

    const refusal = await operations.authorize();

    expect(refusal).toBeUndefined();
  });

  describe("on the cover", () => {
    const cover = {
      kind: "cover" as const,
      placements: [],
      frontSlotId: "front",
      backSlotId: "back",
      spineOwner: "front" as const,
      pageCount: 30,
      geometry: coverGeometries.front,
    };

    it("should present the reader with the acknowledged cover geometry", async () => {
      await completeCover();

      expect(readLatestProps(FullscreenReader).aspectRatio).toBe(cover.geometry.width / cover.geometry.height);
    });

    it("should project cover history as an independent target", async () => {
      const operations = await completeCover();

      expect({ context: operations.context(), label: operations.label }).toEqual({ context: { kind: "cover" }, label: "Change spine owner" });
    });

    it("should authorize cover history", async () => {
      const operations = await completeCover();

      const refusal = await operations.authorize();

      expect({ refusal, search: window.location.search }).toEqual({ refusal: undefined, search: "?part=cover" });
    });

    async function completeCover() {
      const refs = buildRefs();
      refs.setSnapshot(cover);
      await openWorkspace(refs, "cover");
      requireProvided(vi.mocked(createPlacementSession).mock.lastCall?.[3])(
        cover,
        { ...cover, spineOwner: "back" },
        { operation: "spineOwner", owner: "back" },
      );
      return requireProvided(vi.mocked(createPlacementCompensation).mock.lastCall?.[0]);
    }
  });

  async function completePlacement(saved: PlacementSnapshot) {
    const refs = buildRefs();
    await openWorkspace(refs, photoSpread.id);
    refs.spreads.resolve.mockReturnValue("resolved");
    requireProvided(vi.mocked(createPlacementSession).mock.lastCall?.[3])(before, saved, command);
    return refs;
  }
});

describe("AlbumWorkspace export issues", () => {
  it.each([{ kind: "slot", target: slotIssue.target, href: "/albums/album?part=photo-spread#photo-frame-photo-slot", label: "Spread 3 Slot 1" }])(
    "should link a $kind issue to its target",
    async ({ target, href, label }) => {
      const refs = buildRefs();
      await openWorkspace(refs);

      const link = requireProvided(readLatestProps(BookExportControl).buildIssueLink?.({ ...slotIssue, target }));

      expect({ href: link.href, label: link.label }).toEqual({ href, label });
    },
  );

  it.each([
    { kind: "slot", target: slotIssue.target, start: null, search: "?part=photo-spread" },
    { kind: "chapter", target: { kind: "chapter", chapter: chapter.id }, start: null, search: "?part=chapter" },
    { kind: "cover", target: { kind: "cover", slot: "front" }, start: null, search: "?part=cover" },
    { kind: "album", target: { kind: "album" }, start: chapter.id, search: "" },
  ])("should navigate to a $kind issue", async ({ target, start, search }) => {
    const refs = buildRefs();
    await openWorkspace(refs, start);
    const link = requireProvided(readLatestProps(BookExportControl).buildIssueLink?.({ ...slotIssue, target }));

    link.navigate();
    await flushTimers();

    expect(window.location.search).toBe(search);
  });

  it("should highlight the slot of a navigated issue", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    const link = requireProvided(readLatestProps(BookExportControl).buildIssueLink?.(slotIssue));

    link.navigate();
    await flushTimers();

    expect(readLatestProps(SpreadCanvas).editing?.highlightedSlot).toBe(photoSlot.id);
  });

  it("should clear the highlighted slot when export feedback is dismissed", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    requireProvided(readLatestProps(BookExportControl).buildIssueLink?.(slotIssue)).navigate();
    await flushTimers();

    requireProvided(readLatestProps(BookExportControl).onDismiss)();

    expect(readLatestProps(SpreadCanvas).editing?.highlightedSlot).toBeUndefined();
  });

  it("should not link an issue for an unknown photo", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    const link = readLatestProps(BookExportControl).buildIssueLink?.({ ...slotIssue, target: { kind: "photo", photo: "absent" } });

    expect(link).toBeUndefined();
  });
});

describe("AlbumWorkspace chapter gear", () => {
  it("should offer to reread gear after a failed read", async () => {
    const refs = buildRefs();
    vi.mocked(refs.client.readGearCatalog).mockRejectedValueOnce(new Error("Gear unavailable")).mockResolvedValue({ cameras: [], lenses: [] });
    renderWorkspace(refs, chapter.id);
    const user = userEvent.setup();

    await user.click(await screen.findByRole("button", { name: "Read chapter gear" }));
    await flushTimers();

    expect({
      retry: screen.queryByRole("button", { name: "Read chapter gear" }),
      reads: vi.mocked(refs.client.readChapterGear).mock.calls,
    }).toEqual({
      retry: null,
      reads: [[{ albumId: album.id, chapterId: chapter.id }], [{ albumId: album.id, chapterId: chapter.id }]],
    });
  });

  it("should reread the gear catalog after reconnecting", async () => {
    const refs = buildRefs();
    await openWorkspace(refs, chapter.id);

    refs.setLiveStatus("interrupted");
    refs.setLiveStatus("live");
    await flushTimers();

    expect(refs.client.readGearCatalog).toHaveBeenCalledTimes(2);
  });

  it("should block the reader for invalid saved gear", async () => {
    const refs = buildRefs();
    vi.mocked(refs.client.readChapterGear).mockResolvedValue([{ cameraId: "missing", lensIds: [] }]);

    renderWorkspace(refs, chapter.id);
    await screen.findByRole("button", { name: "Read chapter gear" });

    expect(readLatestProps(FullscreenReader).unavailable).toBe("A selected camera is no longer available.");
  });

  it("should explain the reader block while gear is being read", async () => {
    await rereadInvalidGear();

    expect(readLatestProps(FullscreenReader).unavailable).toBe("Loading saved chapter gear.");
  });

  it("should ignore a failed gear read for a chapter that is no longer selected", async () => {
    const { fail } = await rereadInvalidGear();

    readLatestProps(ChapterOutline).onSelect(null);
    fail(new Error("Obsolete gear read failed"));
    await flushTimers();

    expect({
      retry: screen.queryByRole("button", { name: "Read chapter gear" }),
      reader: readLatestProps(FullscreenReader).unavailable,
    }).toEqual({ retry: null, reader: undefined });
  });

  async function rereadInvalidGear() {
    const refs = buildRefs();
    vi.mocked(refs.client.readChapterGear).mockResolvedValue([{ cameraId: "missing", lensIds: [] }]);
    renderWorkspace(refs, chapter.id);
    const user = userEvent.setup();
    const retryButton = await screen.findByRole("button", { name: "Read chapter gear" });
    let fail!: (failure: Error) => void;
    const failing = new Promise<never>((_, reject) => {
      fail = reject;
    });
    vi.mocked(refs.client.readGearCatalog).mockReturnValueOnce(failing);
    await user.click(retryButton);
    return { refs, fail };
  }
});

describe("AlbumWorkspace editing ownership", () => {
  it("should acquire the opening spread without confirmation", async () => {
    const refs = buildRefs();
    refs.setTargetBlockReason("Read only");

    await openWorkspace(refs);

    expect(refs.session.select).toHaveBeenLastCalledWith({ kind: "spread", id: opening.id }, false);
  });

  it("should hide spread editing while read-only", async () => {
    const refs = buildRefs();
    refs.setTargetBlockReason("Read only");

    await openWorkspace(refs);

    expect(screen.queryByRole("button", { name: "Edit spread" })).not.toBeInTheDocument();
  });

  it("should release the editing target in the reader", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);

    requireProvided(readLatestProps(FullscreenReader).onActive)(true);
    await flushTimers();

    expect(refs.session.select).toHaveBeenLastCalledWith(null, false);
  });

  it("should not acquire an announced target while the reader remains open", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    requireProvided(readLatestProps(FullscreenReader).onActive)(true);
    await flushTimers();
    const acquisitions = refs.session.select.mock.calls.length;
    refs.setOwnerAlias("Another browser");

    refs.setOwnershipRevision(1);
    await flushTimers();

    expect(refs.session.select).toHaveBeenCalledTimes(acquisitions);
  });

  it.each([
    { name: "disconnected", available: false, block: undefined, ownership: { maybeAuthority: undefined, recoveryLabel: "Reconnect browser" } },
    { name: "blocked", available: true, block: "Acquire editing ownership", ownership: { maybeAuthority: undefined, recoveryLabel: undefined } },
  ])("should describe $name text ownership", async ({ available, block, ownership }) => {
    const refs = buildRefs();
    await openWorkspace(refs);
    editText(refs);

    refs.setAvailable(available);
    refs.setTargetBlockReason(block);

    expect(readLatestProps(TextEditor).ownership).toMatchObject(ownership);
  });

  it("should reconnect and refresh when disconnected text recovers", async () => {
    const refs = buildRefs();
    await openWorkspace(refs);
    editText(refs);
    refs.setAvailable(false);

    await requireProvided(readLatestProps(TextEditor).ownership.recover)();
    refs.setAvailable(true);
    await flushTimers();

    expect({ reconnects: refs.session.reconnect.mock.calls.length, refreshed: refs.onRefresh.mock.calls.length > 0 }).toEqual({
      reconnects: 1,
      refreshed: true,
    });
  });

  it("should refresh once after a superseded acquisition completes", async () => {
    const refs = buildRefs();
    const selection = createDeferred<boolean>();
    refs.session.select.mockReturnValueOnce(selection.promise).mockResolvedValue(true);
    renderWorkspace(refs);

    refs.setAuthority(2);
    selection.resolve(true);
    await flushTimers();

    expect(refs.onRefresh).toHaveBeenCalledOnce();
  });

  it("should confirm ownership again after another owner is announced", async () => {
    const refs = await announceOtherOwner();

    expect(refs.session.select).toHaveBeenLastCalledWith({ kind: "spread", id: opening.id }, true);
  });

  it("should not present the other owner alias", async () => {
    await announceOtherOwner();

    expect(screen.queryByText("Other browser")).not.toBeInTheDocument();
  });

  it("should defer confirmation while the target is pending", async () => {
    const refs = await announceOtherOwner();
    const acquisitions = refs.session.select.mock.calls.length;

    refs.setTargetPending(true);
    refs.setOwnershipRevision(2);
    await flushTimers();

    expect(refs.session.select).toHaveBeenCalledTimes(acquisitions);
  });

  it("should confirm once the pending target resolves", async () => {
    const refs = await announceOtherOwner();
    const acquisitions = refs.session.select.mock.calls.length;
    refs.setTargetPending(true);
    refs.setOwnershipRevision(2);
    await flushTimers();

    refs.setTargetPending(false);
    await flushTimers();

    expect(refs.session.select).toHaveBeenCalledTimes(acquisitions + 1);
  });

  it("should explain the newer acquisition while it is pending", async () => {
    await supersedeConfirmedRefresh();

    expect(readLatestProps(SpreadCanvas).editing?.unavailable).toBe("Reading saved content and confirming editing ownership.");
  });

  it("should keep the newer acquisition result after an older refresh completes", async () => {
    const { acquisition } = await supersedeConfirmedRefresh();

    acquisition.resolve(true);
    await flushTimers();

    expect(readLatestProps(SpreadCanvas).editing?.unavailable).toBe("Other browser");
  });

  async function announceOtherOwner() {
    const refs = buildRefs();
    await openWorkspace(refs);
    refs.setOwnerAlias("Other browser");
    refs.setTargetBlockReason("Owned by another browser");
    refs.setOwnershipRevision(1);
    await flushTimers();
    return refs;
  }

  async function supersedeConfirmedRefresh() {
    const refs = buildRefs();
    refs.setTargetBlockReason("Other browser");
    await openWorkspace(refs);
    const refresh = createDeferred<undefined>();
    const acquisition = createDeferred<boolean>();
    refs.onRefresh.mockReturnValueOnce(refresh.promise);
    refs.setOwnerAlias("Other browser");
    refs.setOwnershipRevision(1);
    await waitFor(() => {
      expect(refs.onRefresh).toHaveBeenCalledOnce();
    });
    refs.setAvailable(false);
    refs.session.select.mockReturnValueOnce(acquisition.promise);
    refs.setAvailable(true);
    refresh.resolve(undefined);
    await flushTimers();
    return { acquisition };
  }
});

describe("AlbumWorkspace acquisition in progress", () => {
  const chooseCover = (user: UserEvent) => user.click(screen.getByRole("button", { name: "Cover" }));
  const chooseSpreads = (user: UserEvent) => user.click(screen.getByRole("button", { name: "Spreads" }));

  const pendingChoices = [
    { name: "cover", choose: chooseCover, prepare: undefined, read: () => readLatestProps(CoverCanvas).editing?.readerOpen },
    { name: "spreads", choose: chooseSpreads, prepare: chooseCover, read: () => readLatestProps(SpreadCanvas).editing?.readerOpen },
  ];

  it.each(pendingChoices)("should keep the $name read-only while acquiring ownership", async ({ choose, prepare, read }) => {
    await chooseWithPendingGrant(choose, prepare);

    expect({ readerOpen: read(), edit: screen.queryByRole("button", { name: "Edit spread" }) }).toEqual({ readerOpen: true, edit: null });
  });

  it.each(pendingChoices)("should make the $name editable once ownership is granted", async ({ choose, prepare, read }) => {
    const { grant } = await chooseWithPendingGrant(choose, prepare);

    grant.resolve(true);
    await flushTimers();

    expect(read()).toBe(false);
  });

  it("should explain the cover target once ownership is granted", async () => {
    const { refs, grant } = await chooseWithPendingGrant(chooseCover);

    grant.resolve(true);
    await flushTimers();

    expect(refs.session.explainTargetBlock).toHaveBeenLastCalledWith({ kind: "cover", id: album.id });
  });

  it("should keep the album name read-only while acquiring ownership", async () => {
    const { user } = await chooseWithPendingGrant(chooseSpreads, chooseCover);
    const albumPencil = screen.getByRole("button", { name: "Edit album name" });

    await user.click(albumPencil);

    expect({ disabled: albumPencil.hasAttribute("disabled"), editors: vi.mocked(TextEditor).mock.calls.length }).toEqual({
      disabled: true,
      editors: 0,
    });
    expect(albumPencil).toHaveAccessibleDescription("Read only.");
  });

  it("should enable the album name once ownership is granted", async () => {
    const { grant } = await chooseWithPendingGrant(chooseSpreads, chooseCover);

    grant.resolve(true);
    await flushTimers();

    expect(screen.getByRole("button", { name: "Edit album name" })).toBeEnabled();
  });

  it("should keep chapter details read-only while acquiring ownership", async () => {
    await selectChapterWithPendingGrant();

    expect(screen.getByRole("button", { name: "Edit chapter details" })).toHaveAccessibleDescription(
      "Reading saved content and confirming editing ownership.",
    );
  });

  it("should enable chapter details once ownership is granted", async () => {
    const grant = await selectChapterWithPendingGrant();

    grant.resolve(true);
    await flushTimers();

    expect(screen.getByRole("button", { name: "Edit chapter details" })).toBeEnabled();
  });

  async function chooseWithPendingGrant(choose: (user: UserEvent) => Promise<void>, prepare?: (user: UserEvent) => Promise<void>) {
    const refs = buildRefs();
    const user = await openWorkspace(refs);
    await prepare?.(user);
    await flushTimers();
    const grant = createDeferred<boolean>();
    refs.session.select.mockReturnValueOnce(grant.promise);
    await choose(user);
    return { refs, user, grant };
  }

  async function selectChapterWithPendingGrant() {
    const refs = buildRefs();
    await openWorkspace(refs);
    const grant = createDeferred<boolean>();
    refs.session.select.mockReturnValueOnce(grant.promise);
    readLatestProps(ChapterOutline).onSelect(chapter.id);
    await flushTimers();
    return grant;
  }
});

describe("AlbumWorkspace replacement locks", () => {
  it("should request a replacement lock for a blocking text draft", async () => {
    const { refs } = await blockTextDraft();

    expect(refs.session.select).toHaveBeenLastCalledWith({ kind: "spread", id: opening.id }, true);
  });

  it("should keep the spread read-only while the replacement is pending", async () => {
    await blockTextDraft();

    expect({
      readerOpen: readLatestProps(SpreadCanvas).editing?.readerOpen,
      edit: screen.queryByRole("button", { name: "Edit spread" }),
      authority: readLatestProps(TextEditor).ownership.maybeAuthority,
    }).toEqual({ readerOpen: true, edit: null, authority: undefined });
  });

  it("should restore text authority without saving the draft once the replacement is granted", async () => {
    const { refs, replacement } = await blockTextDraft();

    refs.setTargetBlockReason(undefined);
    replacement.resolve(true);
    await flushTimers();

    expect({
      readerOpen: readLatestProps(SpreadCanvas).editing?.readerOpen,
      authority: readLatestProps(TextEditor).ownership.maybeAuthority,
      saves: vi.mocked(refs.client.saveSynopsis).mock.calls.length,
    }).toEqual({ readerOpen: false, authority: refs.session.authority(), saves: 0 });
  });

  it("should wait for photo saving before requesting a replacement lock", async () => {
    const { refs } = await retainPhotos();

    expect(refs.session.select).toHaveBeenCalledOnce();
  });

  it("should request a replacement lock once photo saving ends", async () => {
    const { refs } = await requestPhotoReplacement();

    expect(refs.session.select).toHaveBeenLastCalledWith({ kind: "spread", id: opening.id }, true);
  });

  it("should keep retained adjustments unapplied while the replacement is pending", async () => {
    await requestPhotoReplacement();

    expect(screen.getByRole("button", { name: "Apply retained photo adjustments" })).toBeDisabled();
  });

  it("should allow retrying photos while the replacement is pending", async () => {
    const { refs, user } = await requestPhotoReplacement();

    await user.click(screen.getByRole("button", { name: "Retry photos" }));

    expect(refs.placement.retry).toHaveBeenCalledOnce();
  });

  it("should not apply retained adjustments when the replacement is granted", async () => {
    const { refs, replacement } = await requestPhotoReplacement();

    refs.setTargetBlockReason(undefined);
    replacement.resolve(true);
    await flushTimers();

    expect(refs.placement.applyRetained).not.toHaveBeenCalled();
  });

  it("should apply retained adjustments chosen after the replacement is granted", async () => {
    const { refs, user, replacement } = await requestPhotoReplacement();
    refs.setTargetBlockReason(undefined);
    replacement.resolve(true);
    await flushTimers();

    await user.click(screen.getByRole("button", { name: "Apply retained photo adjustments" }));

    expect(refs.placement.applyRetained).toHaveBeenCalledOnce();
  });

  async function blockTextDraft() {
    const refs = buildRefs();
    await openWorkspace(refs);
    editText(refs);
    readLatestProps(TextEditor).onBlock("Finish the content edit before leaving.");
    const replacement = createDeferred<boolean>();
    refs.session.select.mockReturnValueOnce(replacement.promise);
    refs.setTargetBlockReason("Editing ownership expired.");
    refs.setLossRevision(1);
    return { refs, replacement };
  }

  async function retainPhotos() {
    const refs = buildRefs();
    const user = await openWorkspace(refs);
    refs.setPhotoError("Review retained adjustments.");
    refs.setRetained(true);
    refs.setNavigationReason("Unsaved photo adjustments. Finish or retry before leaving.");
    refs.setPhotoSaving(true);
    refs.setTargetBlockReason("Editing ownership expired.");
    refs.setLossRevision(1);
    return { refs, user };
  }

  async function requestPhotoReplacement() {
    const { refs, user } = await retainPhotos();
    const replacement = createDeferred<boolean>();
    refs.session.select.mockReturnValueOnce(replacement.promise);
    refs.setPhotoSaving(false);
    return { refs, user, replacement };
  }
});

type Refs = ReturnType<typeof buildRefs>;

async function openWorkspace(refs: Refs, part: string | null = null): Promise<UserEvent> {
  renderWorkspace(refs, part);
  await flushTimers();
  return userEvent.setup();
}

function editText(refs: Refs): void {
  requireProvided(readLatestProps(SpreadCanvas).editing?.onEditText)(refs.opener);
}

function completeText(refs: Refs, before: string, after: string): void {
  editText(refs);
  requireProvided(readLatestProps(TextEditor).onCompleted)(before, after);
}

function acknowledgeAlbumSaves(refs: Refs): void {
  vi.mocked(refs.client.saveAuthors).mockResolvedValue(savedAlbum);
  vi.mocked(refs.client.saveSynopsis).mockResolvedValue(savedAlbum);
  vi.mocked(refs.client.rename).mockResolvedValue(savedAlbum);
}

function readCaptionOperations() {
  return requireProvided(vi.mocked(createCaptionEditing).mock.lastCall?.[0]);
}

function readSpreadOperations() {
  return requireProvided(vi.mocked(createSpreadEditing).mock.lastCall?.[0]);
}

function readPlacementAccess() {
  return requireProvided(vi.mocked(createPlacementSession).mock.lastCall?.[2]);
}

function readLatestProps<P extends object>(component: (props: P) => JSX.Element): P {
  const call = vi.mocked(component).mock.lastCall;
  if (call === undefined) throw new Error("The collaborator was not presented");
  return requireProvided(runWithOwner(requireProvided(childOwners.get(call[0])), () => ({ ...call[0] })));
}

function recordChildOwner(props: object): null {
  childOwners.set(props, getOwner());
  return null;
}

function requireProvided<T>(value: T | undefined): T {
  if (value === undefined) throw new Error("The required collaborator operation was not supplied");
  return value;
}

function createDeferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((complete) => {
    resolve = complete;
  });
  return { promise, resolve };
}

async function flushTimers() {
  await new Promise((resolve) => {
    setTimeout(resolve, 0);
  });
}
function buildRefs() {
  const [metadata, setMetadata] = createSignal(album);
  const [savedWorkspace, setWorkspace] = createSignal(workspace);
  const [workspaceError, setWorkspaceError] = createSignal<Error>();
  const [available, setAvailable] = createSignal(true);
  const [lossRevision, setLossRevision] = createSignal(0);
  const [targetBlockReason, setTargetBlockReason] = createSignal<string>();
  const [liveStatus, setLiveStatus] = createSignal<"live" | "interrupted">("live");
  const [workspaceLoading, setWorkspaceLoading] = createSignal(false);
  const [authority, setAuthority] = createSignal(1);
  const [maybeOwnerAlias, setOwnerAlias] = createSignal<string>();
  const [ownershipRevision, setOwnershipRevision] = createSignal(0);
  const [targetPending, setTargetPending] = createSignal(false);
  const [captionSessions, setCaptionSessions] = createSignal<ReturnType<CaptionEditing["sessions"]>>([]);
  const opener = document.createElement("button");
  opener.dataset["workspaceTestOpener"] = "true";
  document.body.append(opener);
  const session = {
    ...editingSession,
    available,
    lossRevision,
    explainTargetBlock: targetBlockReason,
    authority,
    findTargetOwnerAlias: maybeOwnerAlias,
    ownershipRevision,
    targetPending,
    select: vi.fn<WorkspaceEditingSession["select"]>().mockResolvedValue(true),
    reconnect: vi.fn<WorkspaceEditingSession["reconnect"]>().mockResolvedValue(undefined),
  } satisfies WorkspaceEditingSession;
  vi.spyOn(session, "explainTargetBlock");
  const client = buildAlbumClient({
    readGearCatalog: vi.fn().mockResolvedValue({ cameras: [], lenses: [] }),
    readChapterGear: vi.fn().mockResolvedValue([]),
    saveChapterGear: vi.fn().mockResolvedValue(undefined),
    saveDescription: vi.fn().mockResolvedValue(undefined),
    saveCaption: vi.fn().mockResolvedValue(undefined),
    createChapter: vi.fn().mockResolvedValue({ id: chapter.id, scheduling: "queued" }),
    updateChapter: vi.fn().mockResolvedValue({ id: chapter.id, scheduling: "queued" }),
    readChapters: vi.fn().mockResolvedValue(workspace.chapters),
    readTemplates: vi.fn().mockResolvedValue(templates),
  });
  const historyRefs = buildBookHistory();
  const history = historyRefs.history;
  const placementRefs = buildPlacementSession();
  const placement = placementRefs.session;
  const captions = {
    getPhotoSave: vi.fn<CaptionEditing["getPhotoSave"]>().mockImplementation(() => {
      throw new Error("Unexpected child caption acquisition");
    }),
    sessions: captionSessions,
    focus: { requested: vi.fn<CaptionEditing["focus"]["requested"]>().mockReturnValue(undefined), request: vi.fn(), clear: vi.fn() },
  };
  const spreads = {
    resolve: vi.fn<(id: string) => string>().mockReturnValue(photoSpread.id),
    saveSpreadCommand: vi.fn<ReturnType<typeof createSpreadEditing>["saveSpreadCommand"]>().mockResolvedValue({ kind: "part", part: chapter.id }),
    reconcile: vi.fn<ReturnType<typeof createSpreadEditing>["reconcile"]>(),
  };
  vi.mocked(createBookHistory).mockReturnValue(history);
  vi.mocked(createPlacementSession).mockReturnValue(placement);
  vi.mocked(createCaptionEditing).mockReturnValue(captions);
  vi.mocked(createSpreadEditing).mockReturnValue(spreads);
  vi.mocked(createContentCompensation).mockReturnValue(action);
  vi.mocked(createChapterCompensation).mockReturnValue(action);
  vi.mocked(createPlacementCompensation).mockReturnValue(action);
  return {
    metadata,
    setMetadata,
    savedWorkspace,
    setWorkspace,
    workspaceError,
    setWorkspaceError,
    session,
    setAvailable,
    setLossRevision,
    setTargetBlockReason,
    liveStatus,
    setLiveStatus,
    placement,
    setSnapshot: placementRefs.setSnapshot,
    setPhotoError: placementRefs.setError,
    setRetained: placementRefs.setRetained,
    setNavigationReason: placementRefs.setNavigationReason,
    setPhotoLoading: placementRefs.setLoading,
    setPhotoSaving: placementRefs.setSaving,
    setPlacements: placementRefs.setPlacements,
    setWorkspaceLoading,
    workspaceLoading,
    setAuthority,
    setOwnerAlias,
    setOwnershipRevision,
    setTargetPending,
    setCaptionSessions,
    setHistoryUnavailable: historyRefs.setUnavailable,
    setHistoryMessage: historyRefs.setMessage,
    history,
    captions,
    spreads,
    client,
    opener,
    onRefresh: vi.fn<() => Promise<void>>().mockResolvedValue(undefined),
    onSaved: vi.fn<Parameters<typeof AlbumWorkspace>[0]["onSaved"]>().mockResolvedValue(undefined),
    onAlbumSaved: vi.fn<(metadata: Album) => void>(),
    onReady: vi.fn(),
    onPhotoRefresh: vi.fn().mockResolvedValue(undefined),
    onInventoryRetry: vi.fn(),
  };
}

function renderWorkspace(refs: ReturnType<typeof buildRefs>, part: string | null = null): void {
  window.history.replaceState(null, "", `/albums/album${part === null ? "" : `?part=${part}`}`);
  render(() => (
    <AlbumWorkspace
      album={refs.metadata()}
      workspace={refs.savedWorkspace()}
      session={refs.session}
      client={refs.client}
      workspaceError={refs.workspaceError()}
      workspaceLoading={refs.workspaceLoading()}
      photoErrors={{}}
      scheduling={{}}
      liveStatus={refs.liveStatus()}
      onRefresh={refs.onRefresh}
      onSaved={refs.onSaved}
      onPhotoRefresh={refs.onPhotoRefresh}
      onInventoryRetry={refs.onInventoryRetry}
      onAlbumSaved={refs.onAlbumSaved}
      onReady={refs.onReady}
    />
  ));
}
