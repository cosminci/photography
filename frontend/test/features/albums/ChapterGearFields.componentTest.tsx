import { render, screen, waitFor, within } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { createSignal, untrack } from "solid-js";
import { describe, expect, it, vi } from "vitest";
import { ChapterGearFields } from "../../../src/features/albums/workspace/ChapterGearFields";
import type { Camera, CameraSelection, GearCatalog, Lens } from "../../../src/features/albums/model/Gear";

const first: Camera = { id: "first", name: "First body", code: "first", kind: "interchangeable_lens", mount: "sony_e", sensorFormat: "aps_c" };
const second: Camera = { ...first, id: "second", name: "Second body", code: "second" };
const fixed: Camera = { id: "phone", name: "Phone", code: "phone", kind: "fixed_lens" };
const lens: Lens = { id: "lens", name: "Shared lens", code: "lens", mount: "sony_e", coverage: "full_frame" };
const catalog: GearCatalog = { cameras: [first, second, fixed], lenses: [lens] };

describe("chapter gear fields", () => {
  const allCameras = [
    { cameraId: first.id, lensIds: [] },
    { cameraId: second.id, lensIds: [] },
    { cameraId: fixed.id, lensIds: [] },
  ];
  const sharedLens = [
    { cameraId: first.id, lensIds: [lens.id] },
    { cameraId: second.id, lensIds: [lens.id] },
    { cameraId: fixed.id, lensIds: [] },
  ];

  it("should present catalog management as an icon-only command", () => {
    renderFields();

    expect(screen.getByRole("button", { name: "Manage catalog" })).toHaveAttribute("title", "Manage catalog");
    expect(screen.getByRole("button", { name: "Manage catalog" })).not.toHaveTextContent("Manage catalog");
  });

  it("should ignore the camera placeholder", async () => {
    const { user, selection } = renderFields();

    await user.selectOptions(screen.getByRole("combobox", { name: "Add camera" }), "");

    expect(selection()).toEqual([]);
  });

  it("should add a camera and focus its gear", async () => {
    const { user, selection } = renderFields();

    await user.selectOptions(screen.getByRole("combobox", { name: "Add camera" }), first.id);

    await waitFor(() => expect(screen.getByRole("group", { name: "First body gear" })).toHaveFocus());
    expect(selection()).toEqual([{ cameraId: first.id, lensIds: [] }]);
  });

  it("should hide the camera selector once every camera is chosen", async () => {
    const { user } = renderFields(allCameras.slice(0, 2));

    await user.selectOptions(screen.getByRole("combobox", { name: "Add camera" }), fixed.id);

    expect(screen.queryByRole("combobox", { name: "Add camera" })).not.toBeInTheDocument();
  });

  it("should ignore the lens placeholder", async () => {
    const { user, selection } = renderFields(allCameras);

    await user.selectOptions(screen.getByRole("combobox", { name: "Add lens for First body" }), "");

    expect(selection()).toEqual(allCameras);
  });

  it("should add an exhausted lens, focus its body and keep it available for other bodies", async () => {
    const { user } = renderFields(allCameras);

    await user.selectOptions(screen.getByRole("combobox", { name: "Add lens for First body" }), lens.id);

    await waitFor(() => expect(screen.getByRole("group", { name: "First body gear" })).toHaveFocus());
    expect(screen.queryByRole("combobox", { name: "Add lens for First body" })).not.toBeInTheDocument();
    expect(screen.getByRole("combobox", { name: "Add lens for Second body" })).toBeEnabled();
  });

  it("should share a compatible lens across bodies", async () => {
    const { user, selection } = renderFields([...sharedLens.slice(0, 1), ...allCameras.slice(1)]);

    await user.selectOptions(screen.getByRole("combobox", { name: "Add lens for Second body" }), lens.id);

    expect(selection()).toEqual(sharedLens);
  });

  it("should remove a lens from one body and focus its lens selector", async () => {
    const { user, selection } = renderFields(sharedLens);

    await user.click(within(screen.getByRole("group", { name: "First body gear" })).getByRole("button", { name: "Remove Shared lens from chapter" }));

    await waitFor(() => expect(screen.getByRole("combobox", { name: "Add lens for First body" })).toHaveFocus());
    expect(selection()[1]).toEqual({ cameraId: second.id, lensIds: [lens.id] });
  });

  it("should remove a camera and focus the camera selector", async () => {
    const { user, selection } = renderFields(sharedLens);

    await user.click(screen.getByRole("button", { name: "Remove Phone from chapter" }));

    await waitFor(() => expect(screen.getByRole("combobox", { name: "Add camera" })).toHaveFocus());
    expect(selection()).toEqual(sharedLens.slice(0, 2));
  });

  it("should open catalog management with its opener", async () => {
    const { user, openGearCatalog } = renderFields();
    const manage = screen.getByRole("button", { name: "Manage catalog" });

    await user.click(manage);

    expect(openGearCatalog).toHaveBeenCalledExactlyOnceWith(manage);
  });

  const otherLens = { ...lens, id: "other", name: "Other lens" };

  it("should retain focus on a lens selector while compatible choices remain", async () => {
    const { user } = renderChangingCatalog([{ cameraId: first.id, lensIds: [] }]);

    await user.selectOptions(screen.getByRole("combobox", { name: "Add lens for First body" }), lens.id);

    await waitFor(() => expect(screen.getByRole("combobox", { name: "Add lens for First body" })).toHaveFocus());
  });

  it("should explain an empty compatible catalog and an unavailable lens", () => {
    const { updateCatalog } = renderChangingCatalog([{ cameraId: first.id, lensIds: [lens.id] }]);

    updateCatalog({ cameras: [first], lenses: [] });

    expect(screen.getByText("No compatible lenses in the catalog.")).toBeInTheDocument();
    expect(screen.getByText("Lens no longer available")).toBeInTheDocument();
  });

  it("should remove an unavailable lens and focus its body", async () => {
    const { user, updateCatalog } = renderChangingCatalog([{ cameraId: first.id, lensIds: [lens.id] }]);
    updateCatalog({ cameras: [first], lenses: [] });

    await user.click(screen.getByRole("button", { name: "Remove lens from chapter" }));

    await waitFor(() => expect(screen.getByRole("group", { name: "First body gear" })).toHaveFocus());
  });

  it("should explain an unavailable camera", () => {
    const { updateCatalog } = renderChangingCatalog([{ cameraId: first.id, lensIds: [] }]);

    updateCatalog({ cameras: [], lenses: [] });

    expect(screen.getByRole("group", { name: "Unavailable camera gear" })).toHaveTextContent("Camera no longer available");
  });

  it("should remove an unavailable camera and focus catalog management", async () => {
    const { user, selection, updateCatalog } = renderChangingCatalog([{ cameraId: first.id, lensIds: [] }]);
    updateCatalog({ cameras: [], lenses: [] });

    await user.click(screen.getByRole("button", { name: "Remove camera from chapter" }));

    await waitFor(() => expect(screen.getByRole("button", { name: "Manage catalog" })).toHaveFocus());
    expect(selection()).toEqual([]);
  });

  it("should disable gear controls with the associated pending explanation", () => {
    render(() => (
      <>
        <ChapterGearFields
          catalog={catalog}
          selected={[{ cameraId: first.id, lensIds: [lens.id] }]}
          disabled={true}
          onChange={vi.fn()}
          onManage={vi.fn()}
        />
        <p id="chapter-feedback">Saving gear. Please wait.</p>
      </>
    ));

    expect(screen.getByRole("combobox", { name: "Add camera" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Manage catalog" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Remove Shared lens from chapter" })).toBeDisabled();
    expect(screen.getByRole("group", { name: "Gear" })).toHaveAccessibleDescription("Saving gear. Please wait.");
  });

  function renderFields(initial: readonly CameraSelection[] = []) {
    const [selection, change] = createSignal<readonly CameraSelection[]>(initial);
    const openGearCatalog = vi.fn();
    render(() => (
      <>
        <ChapterGearFields catalog={catalog} selected={selection()} disabled={false} onChange={change} onManage={openGearCatalog} />
        <p id="chapter-feedback">Choose compatible gear.</p>
      </>
    ));
    return { selection: () => untrack(selection), openGearCatalog, user: userEvent.setup() };
  }

  function renderChangingCatalog(initial: readonly CameraSelection[]) {
    const [selection, change] = createSignal<readonly CameraSelection[]>(initial);
    const [current, updateCatalog] = createSignal<GearCatalog>({ cameras: [first], lenses: [lens, otherLens] });
    render(() => <ChapterGearFields catalog={current()} selected={selection()} disabled={false} onChange={change} onManage={vi.fn()} />);
    return { selection: () => untrack(selection), updateCatalog, user: userEvent.setup() };
  }
});
