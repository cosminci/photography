import { fireEvent, render, screen, waitFor } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import type { ComponentProps } from "solid-js";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "../../src/app/App";
import { AlbumDashboard } from "../../src/features/albums/dashboard/AlbumDashboard";
import { AlbumOpen } from "../../src/features/albums/open/AlbumOpen";
import type { AlbumPhotoEvents } from "../../src/features/albums/model/Photo";
import { editingSession } from "../features/editing/EditingSessionStub";
import { buildAlbumClient } from "../features/albums/AlbumClientStub";

vi.mock("../../src/features/albums/dashboard/AlbumDashboard", () => ({
  AlbumDashboard: vi.fn(() => (
    <>
      <h1>Album dashboard</h1>
      <a href="/albums/album">
        <span>Open album</span>
      </a>
      <a href="/albums/other" target="_blank">
        Open another tab
      </a>
      <a href="/albums/download" download="album.json">
        Download
      </a>
      <a href="https://example.com/albums/remote">External album</a>
      <a href="/settings">Settings</a>
      <a
        href="/albums/album"
        onClick={(event) => {
          event.preventDefault();
        }}
      >
        Canceled album
      </a>
    </>
  )),
}));
vi.mock("../../src/features/albums/open/AlbumOpen", () => ({
  AlbumOpen: vi.fn((props: ComponentProps<typeof AlbumOpen>) => <h1>Opened {props.id}</h1>),
}));

describe("App", () => {
  const client = buildAlbumClient();
  const events: AlbumPhotoEvents = { subscribe: vi.fn() };

  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("should retain the catalog until the opened album is ready, then focus the workspace", async () => {
    const user = userEvent.setup();
    const select = vi.fn().mockResolvedValue(true);
    render(() => <App client={client} events={events} session={{ ...editingSession, select }} />);

    await user.click(screen.getByText("Open album"));

    expect(window.location.pathname).toBe("/albums/album");
    expect(screen.getByRole("main")).toHaveAttribute("aria-busy", "true");
    expect(screen.getByRole("heading", { name: "Album dashboard" })).toBeVisible();
    expect(screen.getByRole("heading", { name: "Opened album", hidden: true })).not.toBeVisible();
    expect(select).toHaveBeenCalledWith(null);

    vi.mocked(AlbumOpen).mock.lastCall?.[0].onReady?.();

    expect(screen.queryByRole("heading", { name: "Album dashboard" })).not.toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Opened album" })).toBeVisible();
    expect(screen.getByRole("main")).toHaveAttribute("aria-busy", "false");
    await waitFor(() => {
      expect(screen.getByRole("main")).toHaveFocus();
    });
  });

  it("should forward the addressed album, collaborators and history limit without exercising editing", async () => {
    const user = userEvent.setup();
    window.history.replaceState(null, "", "/albums/album/");
    const select = vi.fn().mockResolvedValue(true);
    const session = { ...editingSession, select };
    render(() => <App client={client} events={events} session={session} historyLimit={1} />);
    await user.tab();

    vi.mocked(AlbumOpen).mock.lastCall?.[0].onReady?.();
    await Promise.resolve();

    expect(screen.getByRole("heading", { name: "Opened album" })).toBeVisible();
    expect(screen.queryByRole("heading", { name: "Album dashboard" })).not.toBeInTheDocument();
    expect(vi.mocked(AlbumOpen).mock.lastCall?.[0]).toMatchObject({
      client,
      events,
      session,
      id: "album",
      historyLimit: 1,
    });
    expect(typeof vi.mocked(AlbumOpen).mock.lastCall?.[0].onReady).toBe("function");
    expect(select).not.toHaveBeenCalled();
    expect(screen.getByRole("main")).toHaveAttribute("aria-busy", "false");
    expect(screen.getByRole("link", { name: "Album Layout Studio" })).toHaveFocus();
  });

  it("should follow browser history without replacing the document and release editing on catalog return", async () => {
    const user = userEvent.setup();
    const select = vi.fn().mockResolvedValue(true);
    render(() => <App client={client} events={events} session={{ ...editingSession, select }} />);
    const main = screen.getByRole("main");
    await user.click(screen.getByRole("link", { name: "Open album" }));
    expect(main).toHaveAttribute("aria-busy", "true");
    select.mockClear();

    window.history.back();

    await waitFor(() => {
      expect(main).toHaveAttribute("aria-busy", "false");
    });
    expect(window.location.pathname).toBe("/");
    expect(screen.getByRole("heading", { name: "Album dashboard" })).toBeVisible();
    expect(screen.queryByText("Opened album")).not.toBeInTheDocument();
    expect(select).toHaveBeenCalledExactlyOnceWith(null);
    expect(vi.mocked(AlbumDashboard).mock.lastCall?.[0]).toEqual({ client });

    window.history.forward();

    expect(await screen.findByRole("heading", { name: "Opened album" })).toBeVisible();
    expect(window.location.pathname).toBe("/albums/album");
    expect(screen.getByRole("main")).toBe(main);
    expect(main).toHaveAttribute("aria-busy", "false");
    expect(main).not.toHaveFocus();
    expect(select).toHaveBeenCalledOnce();
  });

  it("should show the catalog for an unmatched path without selecting a session that is unavailable", () => {
    window.history.replaceState(null, "", "/albums/album/settings");
    const select = vi.fn();

    render(() => <App client={client} events={events} session={{ ...editingSession, available: () => false, select }} />);

    expect(screen.getByRole("heading", { name: "Album dashboard" })).toBeVisible();
    expect(screen.queryByRole("heading", { name: "Opened album" })).not.toBeInTheDocument();
    expect(select).not.toHaveBeenCalled();
  });

  it("should navigate to the catalog root without opening an album", async () => {
    const user = userEvent.setup();
    window.history.replaceState(null, "", "/settings");
    render(() => <App client={client} events={events} session={editingSession} />);
    const main = screen.getByRole("main");

    await user.click(screen.getByRole("link", { name: "Album Layout Studio" }));

    expect(window.location.pathname).toBe("/");
    expect(main).toHaveAttribute("aria-busy", "false");
    expect(screen.getByRole("heading", { name: "Album dashboard" })).toBeVisible();
  });

  it("should leave the catalog unchanged when the click has no link or has already been canceled", async () => {
    const user = userEvent.setup();
    render(() => <App client={client} events={events} session={editingSession} />);

    await user.click(screen.getByRole("heading", { name: "Album dashboard" }));
    await user.click(screen.getByRole("link", { name: "Canceled album" }));

    expect(window.location.pathname).toBe("/");
    expect(screen.getByRole("main")).toHaveAttribute("aria-busy", "false");
    expect(screen.getByRole("heading", { name: "Album dashboard" })).toBeVisible();
  });

  it("should leave a document-level click uncanceled", () => {
    render(() => <App client={client} events={events} session={editingSession} />);

    const allowed = fireEvent.click(document);

    expect(allowed).toBe(true);
    expect(window.location.pathname).toBe("/");
    expect(screen.getByRole("heading", { name: "Album dashboard" })).toBeVisible();
  });

  it.each([
    { name: "Open album", modifier: "Control" },
    { name: "Open album", modifier: "Meta" },
    { name: "Open album", modifier: "Shift" },
    { name: "Open album", modifier: "Alt" },
    { name: "Open another tab" },
    { name: "Download" },
    { name: "External album" },
    { name: "Settings" },
  ])("should leave native navigation alone for $name with modifier $modifier", async ({ name, modifier }) => {
    const user = userEvent.setup();
    render(() => <App client={client} events={events} session={editingSession} />);
    const link = screen.getByRole("link", { name });
    if (modifier !== undefined) await user.keyboard(`{${modifier}>}`);

    await expectNativeClick(link, () => user.click(link));

    expect(window.location.pathname).toBe("/");
    expect(screen.getByRole("main")).toHaveAttribute("aria-busy", "false");
  });

  it("should ignore a click event carrying a non-primary button", async () => {
    render(() => <App client={client} events={events} session={editingSession} />);
    const link = screen.getByRole("link", { name: "Open album" });

    await expectNativeClick(link, () => fireEvent.click(link, { button: 1 }));

    expect(window.location.pathname).toBe("/");
    expect(screen.getByRole("main")).toHaveAttribute("aria-busy", "false");
  });

  it("should leave the catalog link to the browser on an album route", async () => {
    const user = userEvent.setup();
    window.history.replaceState(null, "", "/albums/album");
    render(() => <App client={client} events={events} session={editingSession} />);
    const link = screen.getByRole("link", { name: "Album Layout Studio" });

    await expectNativeClick(link, () => user.click(link));

    expect(window.location.pathname).toBe("/albums/album");
    expect(screen.getByRole("main")).toHaveAttribute("aria-busy", "false");
  });
});

async function expectNativeClick(link: HTMLElement, activate: () => unknown) {
  const observed = vi.fn<(prevented: boolean) => void>();
  const stopNativeNavigation = (event: MouseEvent) => {
    if (!event.composedPath().includes(link)) return;
    observed(event.defaultPrevented);
    if (!event.defaultPrevented) event.preventDefault();
  };
  // Observe after App's document listener; jsdom cannot follow native links.
  window.addEventListener("click", stopNativeNavigation);
  try {
    await activate();
  } finally {
    window.removeEventListener("click", stopNativeNavigation);
  }
  expect(observed).toHaveBeenCalledExactlyOnceWith(false);
}
