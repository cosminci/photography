import { render, screen } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { createComponent, createSignal } from "solid-js";
import { describe, expect, it, vi } from "vitest";
import { ChapterMetadata } from "../../../src/features/albums/workspace/ChapterMetadata";

describe("ChapterMetadata", () => {
  const chapter = { name: "Kyoto", kind: "vacation" as const, countries: ["jp"], start: "2025-12-31", end: "2026-01-01" };
  const position = { chapter: { position: 2, total: 3 }, album: { position: 4, total: 6 } };
  const countries = [{ id: "jp", name: "Japan" }];

  it("should present both positions and chapter details in the metadata block", () => {
    render(() => createComponent(ChapterMetadata, { chapter, position, countries, unavailable: undefined, onEdit: vi.fn() }));

    expect(screen.getByRole("region", { name: "Spread details" })).toHaveTextContent(
      "Chapter spread2 / 3Album spread4 / 6LocationKyotoCountryJapanPeriod31/12 - 01/01",
    );
    expect(screen.getByRole("button", { name: "Edit chapter details" })).toBeEnabled();
  });

  it("should open chapter editing from the edit command", async () => {
    const user = userEvent.setup();
    const onEdit = vi.fn();
    render(() => createComponent(ChapterMetadata, { chapter, position, countries, unavailable: undefined, onEdit }));
    const edit = screen.getByRole("button", { name: "Edit chapter details" });

    await user.click(edit);

    expect(onEdit).toHaveBeenCalledExactlyOnceWith(edit);
  });

  it("should disable editing with the unavailable reason", () => {
    const [unavailable, setUnavailable] = createSignal<string>();
    render(() =>
      createComponent(ChapterMetadata, {
        chapter,
        position,
        countries,
        get unavailable() {
          return unavailable();
        },
        onEdit: vi.fn(),
      }),
    );

    setUnavailable("Read saved chapter");

    const edit = screen.getByRole("button", { name: "Edit chapter details" });
    expect(edit).toBeDisabled();
    expect(edit).toHaveAccessibleDescription("Read saved chapter");
  });
});
