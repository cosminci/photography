import { describe, expect, it } from "vitest";
import { computeVisibleBox } from "../../../src/features/albums/model/Layout";

describe("authoritative slot presentation", () => {
  const templateSlot = { kind: "photo" as const, x: 0.3, y: 1, width: 49.7, height: 98 };
  const contentBox = { x: 0.3, y: 1, width: 49.7, height: 98 };
  const frame = { x: 0, y: 0, width: 50, height: 100 };
  const presentation = { bleed: ["left", "top", "bottom"] as const, contentBox, visibleBox: frame };

  it.each([
    { slot: templateSlot, expected: templateSlot },
    { slot: { ...templateSlot, presentation }, expected: frame },
    { slot: { ...templateSlot, kind: "text" as const, presentation }, expected: { ...templateSlot, kind: "text", presentation } },
  ])("should select the supplied photo frame without changing stored geometry for $slot.kind", ({ slot, expected }) => {
    const before = structuredClone(slot);
    expect(computeVisibleBox(slot)).toEqual(expected);
    expect(slot).toEqual(before);
  });
});
