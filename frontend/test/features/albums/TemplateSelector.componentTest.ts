import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, render, screen } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { createSignal } from "solid-js";
import { TemplateSelector, categorizeTemplate } from "../../../src/features/albums/workspace/TemplateSelector";
import type { SpreadContext, SpreadTemplate } from "../../../src/features/albums/model/Workspace";
afterEach(cleanup);

describe("TemplateSelector", () => {
  const photo = { kind: "photo" as const, x: 2, y: 4, width: 10, height: 12 };
  const catalog: readonly SpreadTemplate[] = [
    { id: "one", name: "One photo", slots: [photo] },
    { id: "many", name: "Many photos", slots: Array.from({ length: 10 }, () => photo) },
  ];

  it("should acquire the context catalog once", async () => {
    const { load } = await renderCatalog();

    expect(load).toHaveBeenCalledExactlyOnceWith("photos_only");
  });

  it("should draw each template slot in its thumbnail", async () => {
    await renderCatalog();

    const slot = screen.getByRole("button", { name: "One photo" }).querySelector("svg > svg");
    expect({
      x: slot?.getAttribute("x"),
      y: slot?.getAttribute("y"),
      width: slot?.getAttribute("width"),
      height: slot?.getAttribute("height"),
    }).toEqual({ x: "2%", y: "4%", width: "10%", height: "12%" });
  });

  it("should forward the chosen template identity and opener", async () => {
    const user = userEvent.setup();
    const { onChange } = await renderCatalog();
    const first = screen.getByRole("button", { name: "One photo" });

    await user.click(first);

    expect(onChange).toHaveBeenCalledExactlyOnceWith("one", first);
    expect(first).toHaveAttribute("aria-pressed", "true");
  });

  it("should group templates with many photos under the largest count", async () => {
    const user = userEvent.setup();
    await renderCatalog();

    await user.click(screen.getByRole("button", { name: "10+" }));

    expect(screen.getByRole("button", { name: "Many photos" })).toHaveAttribute("aria-pressed", "false");
  });

  it("should disable templates with the unavailable reason", async () => {
    const user = userEvent.setup();
    const { setUnavailable } = await renderCatalog();
    await user.click(screen.getByRole("button", { name: "10+" }));

    setUnavailable("Read saved content");

    const many = screen.getByRole("button", { name: "Many photos" });
    expect(many).toBeDisabled();
    expect(many).toHaveAccessibleDescription("Read saved content");
  });

  it("should leave the current catalog usable when an obsolete acquisition fails", async () => {
    let fail!: (failure: Error) => void;
    const obsolete = new Promise<readonly SpreadTemplate[]>((_, reject) => {
      fail = reject;
    });
    const load = vi
      .fn()
      .mockReturnValueOnce(obsolete)
      .mockResolvedValue([{ id: "current", name: "Current", slots: [] }]);
    const [context, setContext] = createSignal<SpreadContext>("album_start");
    render(() =>
      TemplateSelector({
        get context() {
          return context();
        },
        appliedTemplateId: "current",
        load,
        unavailable: undefined,
        onChange: vi.fn(),
      }),
    );
    setContext("photos_only");
    await screen.findByRole("button", { name: "Current" });

    fail(new Error("Obsolete acquisition failed"));
    await Promise.resolve();

    expect(screen.getByRole("button", { name: "Current" })).toBeEnabled();
    expect(screen.queryByRole("button", { name: "Retry templates" })).not.toBeInTheDocument();
  });

  it("should retry a failed catalog", async () => {
    const user = userEvent.setup();
    const { load } = renderFailingCatalog();

    await user.click(await screen.findByRole("button", { name: "Retry templates" }));

    expect(screen.getByRole("region", { name: "Spread template selector" })).toHaveAttribute("aria-busy", "true");
    expect(load.mock.calls).toEqual([["album_start"], ["album_start"]]);
  });

  it("should ignore an obsolete reply after a context change", async () => {
    const user = userEvent.setup();
    const { load, setContext, resolveOld } = renderFailingCatalog();
    await user.click(await screen.findByRole("button", { name: "Retry templates" }));
    setContext("photos_only");
    await screen.findByRole("button", { name: "Current" });

    resolveOld([{ id: "old", name: "Obsolete", slots: [] }]);
    await Promise.resolve();

    expect(screen.queryByRole("button", { name: "Obsolete" })).not.toBeInTheDocument();
    expect(load.mock.calls).toEqual([["album_start"], ["album_start"], ["photos_only"]]);
  });

  it("should stop acquiring catalogs after disposal", async () => {
    const { load, setContext } = renderFailingCatalog();
    await screen.findByRole("button", { name: "Retry templates" });

    cleanup();
    setContext("chapter_start");

    expect(load).toHaveBeenCalledOnce();
  });

  it.each([
    { photos: 1, texts: 2, expected: 1 },
    { photos: 9, texts: 1, expected: 9 },
    { photos: 10, texts: 0, expected: 10 },
    { photos: 11, texts: 3, expected: 10 },
    { photos: 24, texts: 0, expected: 10 },
  ])("should categorize $photos photo slots and $texts text slots as $expected", ({ photos, texts, expected }) => {
    const slots = [
      ...Array.from({ length: photos }, () => ({ kind: "photo" as const, x: 0, y: 0, width: 10, height: 10 })),
      ...Array.from({ length: texts }, () => ({ kind: "text" as const, x: 0, y: 0, width: 10, height: 10 })),
    ];

    expect(categorizeTemplate({ slots })).toBe(expected);
  });

  async function renderCatalog() {
    const load = vi.fn().mockResolvedValue(catalog);
    const onChange = vi.fn();
    const [unavailable, setUnavailable] = createSignal<string>();
    render(() =>
      TemplateSelector({
        context: "photos_only",
        appliedTemplateId: "one",
        load,
        get unavailable() {
          return unavailable();
        },
        onChange,
      }),
    );
    await screen.findByRole("button", { name: "One photo" });
    return { load, onChange, setUnavailable };
  }

  function renderFailingCatalog() {
    let resolve!: (value: readonly SpreadTemplate[]) => void;
    const old = new Promise<readonly SpreadTemplate[]>((complete) => {
      resolve = complete;
    });
    const load = vi
      .fn()
      .mockRejectedValueOnce(new Error("Unavailable"))
      .mockReturnValueOnce(old)
      .mockResolvedValue([{ id: "current", name: "Current", slots: [] }]);
    const [context, setContext] = createSignal<SpreadContext>("album_start");
    render(() =>
      TemplateSelector({
        get context() {
          return context();
        },
        appliedTemplateId: "missing",
        load,
        unavailable: undefined,
        onChange: vi.fn(),
      }),
    );
    return { load, setContext, resolveOld: resolve };
  }
});
