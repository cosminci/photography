import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, render, screen, within } from "@solidjs/testing-library";
import userEvent from "@testing-library/user-event";
import { createSignal } from "solid-js";
import { TemplateSelector, categorizeTemplate } from "../../../src/features/albums/workspace/TemplateSelector";
import type { SpreadContext, SpreadTemplate } from "../../../src/features/albums/model/Workspace";

afterEach(cleanup);

describe("TemplateSelector", () => {
  it("should let a user switch photo counts and choose a different template by keyboard", async () => {
    const user = userEvent.setup();
    const photo = { kind: "photo" as const, x: 0, y: 0, width: 10, height: 10 };
    const catalog: readonly SpreadTemplate[] = [
      { id: "one", name: "One photo", slots: [photo] },
      { id: "many", name: "Many photos", slots: Array.from({ length: 10 }, () => photo) },
    ];
    const load = vi.fn().mockResolvedValue(catalog);
    const onChange = vi.fn();
    render(() => TemplateSelector({ context: "photos_only", appliedTemplateId: "one", load, unavailable: undefined, onChange }));
    const templates = within(screen.getByRole("group", { name: "Templates" }));
    await templates.findByRole("button", { name: "One photo", pressed: true });
    const counts = within(screen.getByRole("group", { name: "Photo slot count" }));

    await user.click(counts.getByRole("button", { name: "10+", pressed: false }));
    const many = templates.getByRole("button", { name: "Many photos", pressed: false });
    await user.tab();
    await user.keyboard("{Enter}");

    expect(counts.getByRole("button", { name: "10+", pressed: true })).toBeInTheDocument();
    expect(templates.queryByRole("button", { name: "One photo" })).not.toBeInTheDocument();
    expect(many).toHaveFocus();
    expect(onChange).toHaveBeenCalledExactlyOnceWith("many", many);
    expect(load).toHaveBeenCalledExactlyOnceWith("photos_only");
  });

  it("should explain why a template cannot be selected and block activation", async () => {
    const user = userEvent.setup();
    const load = vi.fn().mockResolvedValue([{ id: "one", name: "One photo", slots: [] }]);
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
    const template = await screen.findByRole("button", { name: "One photo" });

    setUnavailable("Read saved content");
    await user.click(template);

    expect(template).toBeDisabled();
    expect(template).toHaveAccessibleDescription("Read saved content");
    expect(onChange).not.toHaveBeenCalled();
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
  it("should retry failed catalogs and ignore obsolete replies after a context change or disposal", async () => {
    const user = userEvent.setup();
    let resolve!: (value: readonly SpreadTemplate[]) => void;
    const old = new Promise<readonly SpreadTemplate[]>((complete) => {
      resolve = complete;
    });
    const catalog = [{ id: "current", name: "Current", slots: [] }];
    const load = vi.fn().mockRejectedValueOnce(new Error("Unavailable")).mockReturnValueOnce(old).mockResolvedValue(catalog);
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
    const alert = await screen.findByRole("alert");
    await user.click(within(alert).getByRole("button", { name: "Retry templates" }));
    expect(screen.getByRole("region", { name: "Spread template selector" })).toHaveAttribute("aria-busy", "true");
    setContext("photos_only");
    await screen.findByRole("button", { name: "Current" });

    resolve([{ id: "old", name: "Obsolete", slots: [] }]);
    await Promise.resolve();
    expect(screen.queryByRole("button", { name: "Obsolete" })).not.toBeInTheDocument();
    expect(load.mock.calls).toEqual([["album_start"], ["album_start"], ["photos_only"]]);
    cleanup();
    setContext("chapter_start");
    expect(load).toHaveBeenCalledTimes(3);
  });

  it.each([
    [1, 2, 1],
    [9, 1, 9],
    [10, 0, 10],
    [11, 3, 10],
    [24, 0, 10],
  ])("should categorize %i photo slots and %i text slots as %i", (photos, texts, expected) => {
    const slots = [
      ...Array.from({ length: photos }, () => ({ kind: "photo" as const, x: 0, y: 0, width: 10, height: 10 })),
      ...Array.from({ length: texts }, () => ({ kind: "text" as const, x: 0, y: 0, width: 10, height: 10 })),
    ];

    expect(categorizeTemplate({ slots })).toBe(expected);
  });
});
