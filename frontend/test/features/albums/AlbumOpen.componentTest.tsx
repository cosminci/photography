import { render, screen } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { createSignal, type ComponentProps } from "solid-js";
import { describe, expect, it, vi } from "vitest";
import { AlbumOpen } from "../../../src/features/albums/open/AlbumOpen";
import { createLiveWorkspace } from "../../../src/features/albums/open/LiveWorkspace";
import { AlbumWorkspace } from "../../../src/features/albums/workspace/AlbumWorkspace";
import { AlbumRequestError, type Album } from "../../../src/features/albums/model/Album";
import type { Workspace } from "../../../src/features/albums/model/Workspace";
import { editingSession } from "../editing/EditingSessionStub";
import { buildAlbumClient } from "./AlbumClientStub";

vi.mock("../../../src/features/albums/open/LiveWorkspace", () => ({ createLiveWorkspace: vi.fn() }));
vi.mock("../../../src/features/albums/workspace/AlbumWorkspace", () => ({
  AlbumWorkspace: vi.fn((props: ComponentProps<typeof AlbumWorkspace>) => <h1>{props.album.title}</h1>),
}));

describe("AlbumOpen", () => {
  const album: Album = { id: "album", year: 2026, title: "Journey", createdAt: "2026-10-24T12:00:00Z", synopsis: "", authors: [] };
  const workspace: Workspace = { year: 2026, chapters: [], countries: [], photoRoot: "/photos", spreads: [], photoInventories: {} };

  it("should show initial loading without partial metadata", () => {
    renderLoading();

    const heading = screen.queryByRole("heading", { name: album.title });

    expect({ loading: screen.getByRole("status", { name: "Loading album" }), heading }).toEqual({
      loading: expect.any(HTMLElement) as unknown,
      heading: null,
    });
  });

  it("should replace loading with the loaded workspace", () => {
    const { setLoaded } = renderLoading();

    setLoaded(workspace);

    expect({ heading: screen.getByRole("heading", { name: album.title }), loading: screen.queryByRole("status", { name: "Loading album" }) }).toEqual(
      {
        heading: expect.any(HTMLElement) as unknown,
        loading: null,
      },
    );
  });

  it("should forward the loaded workspace and callbacks", () => {
    const { setLoaded, live, onReady, client } = renderLoading();

    setLoaded(workspace);

    expect(vi.mocked(AlbumWorkspace).mock.lastCall?.[0]).toEqual({
      album,
      workspace,
      client,
      session: editingSession,
      historyLimit: 1,
      onReady: onReady,
      onRefresh: live.reload,
      onSaved: live.applyChapterSave,
      workspaceError: undefined,
      workspaceLoading: true,
      photoErrors: {},
      scheduling: {},
      liveStatus: "connecting",
      onPhotoRefresh: live.refresh,
      onInventoryRetry: live.retryChapter,
      onAlbumSaved: live.publishAlbum,
    });
  });

  it("should acquire the addressed album through the client and events", () => {
    const { client, events } = renderLoading();

    const acquisition = vi.mocked(createLiveWorkspace).mock.lastCall;

    expect({ id: acquisition?.[0](), sources: acquisition?.slice(1) }).toEqual({ id: album.id, sources: [client, events] });
  });

  it.each([
    { status: 404, message: "could not be found" },
    { status: 500, message: "could not be loaded" },
  ])("should present HTTP $status opening failure without album metadata", ({ status, message }) => {
    vi.mocked(createLiveWorkspace).mockReturnValue(buildLive({ loading: () => false, error: () => new AlbumRequestError(status, "Failed") }));
    const onReady = vi.fn();

    render(() => <AlbumOpen id={album.id} client={buildAlbumClient()} events={{ subscribe: vi.fn() }} session={editingSession} onReady={onReady} />);

    expect(screen.getByRole("alert")).toHaveTextContent(message);
    expect(screen.queryByRole("heading", { name: album.title })).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Back to album catalog" })).toHaveAttribute("href", "/");
    expect(onReady).toHaveBeenCalled();
  });

  it("should not offer retry for an album that cannot be found", () => {
    vi.mocked(createLiveWorkspace).mockReturnValue(buildLive({ loading: () => false, error: () => new AlbumRequestError(404, "Failed") }));

    render(() => <AlbumOpen id={album.id} client={buildAlbumClient()} events={{ subscribe: vi.fn() }} session={editingSession} onReady={vi.fn()} />);

    expect(screen.queryByRole("button", { name: "Retry album" })).not.toBeInTheDocument();
  });

  it("should reload a recoverable opening failure when the user retries", async () => {
    const user = userEvent.setup();
    const live = buildLive({ loading: () => false, error: () => new AlbumRequestError(500, "Failed") });
    vi.mocked(createLiveWorkspace).mockReturnValue(live);
    render(() => <AlbumOpen id={album.id} client={buildAlbumClient()} events={{ subscribe: vi.fn() }} session={editingSession} onReady={vi.fn()} />);

    await user.click(screen.getByRole("button", { name: "Retry album" }));

    expect(live.reload).toHaveBeenCalledOnce();
  });

  it("should report initial invalid live updates with a reopen link instead of loading", () => {
    vi.mocked(createLiveWorkspace).mockReturnValue(buildLive({ album: () => album, liveStatus: () => "invalid" }));
    const onReady = vi.fn();

    render(() => <AlbumOpen id={album.id} client={buildAlbumClient()} events={{ subscribe: vi.fn() }} session={editingSession} onReady={onReady} />);

    expect(onReady).toHaveBeenCalled();
    expect(screen.getByRole("alert")).toHaveTextContent("Live photo updates stopped.");
    expect(screen.getByRole("link", { name: "Reopen album" })).toHaveAttribute("href", window.location.href);
    expect(screen.queryByRole("status", { name: "Loading album" })).not.toBeInTheDocument();
  });

  it("should keep initial interrupted live updates quiet while loading", () => {
    vi.mocked(createLiveWorkspace).mockReturnValue(buildLive({ album: () => album, liveStatus: () => "interrupted" }));
    const onReady = vi.fn();

    render(() => <AlbumOpen id={album.id} client={buildAlbumClient()} events={{ subscribe: vi.fn() }} session={editingSession} onReady={onReady} />);

    expect(onReady).toHaveBeenCalled();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.getByRole("status", { name: "Loading album" })).toBeVisible();
  });

  it.each(["invalid", "interrupted"] as const)("should clear initial %s status once the workspace is live", (status) => {
    const [loaded, setLoaded] = createSignal<Workspace>();
    const [liveStatus, setLiveStatus] = createSignal<ReturnType<ReturnType<typeof createLiveWorkspace>["liveStatus"]>>(status);
    vi.mocked(createLiveWorkspace).mockReturnValue(buildLive({ workspace: loaded, album: () => album, liveStatus }));
    render(() => <AlbumOpen id={album.id} client={buildAlbumClient()} events={{ subscribe: vi.fn() }} session={editingSession} onReady={vi.fn()} />);

    setLiveStatus("live");
    setLoaded(workspace);

    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.getByRole("heading", { name: album.title })).toBeVisible();
  });

  function renderLoading() {
    const [loaded, setLoaded] = createSignal<Workspace>();
    const live = buildLive({ workspace: loaded, album: () => album });
    vi.mocked(createLiveWorkspace).mockReturnValue(live);
    const onReady = vi.fn();
    const client = buildAlbumClient();
    const events = { subscribe: vi.fn() };
    render(() => <AlbumOpen id={album.id} client={client} events={events} session={editingSession} historyLimit={1} onReady={onReady} />);
    return { setLoaded, live, onReady, client, events };
  }
});

function buildLive(overrides: Partial<ReturnType<typeof createLiveWorkspace>> = {}): ReturnType<typeof createLiveWorkspace> {
  return {
    album: () => undefined,
    workspace: () => undefined,
    loading: () => true,
    error: () => undefined,
    liveStatus: () => "connecting",
    inventoryErrors: () => ({}),
    scheduling: () => ({}),
    reload: vi.fn().mockResolvedValue(undefined),
    retryChapter: vi.fn(),
    refresh: vi.fn().mockResolvedValue(undefined),
    applyChapterSave: vi.fn().mockResolvedValue(undefined),
    publishAlbum: vi.fn(),
    ...overrides,
  };
}
