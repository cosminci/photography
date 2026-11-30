import { cleanup, fireEvent, render, screen, waitFor } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { GearCatalogDialog } from "../../../src/features/albums/workspace/GearCatalogDialog";
import { AcknowledgedWriteError } from "../../../src/features/albums/model/Album";
import { RejectedWriteError } from "../../../src/shared/HttpRequestError";
import type { Camera, GearCatalog, GearClient, Lens } from "../../../src/features/albums/model/Gear";

const camera: Camera = {
  id: "camera",
  code: "original camera code",
  name: "Body",
  kind: "interchangeable_lens",
  mount: "sony_e",
  sensorFormat: "aps_c",
};
const fixed: Camera = { id: "fixed", code: "fixed code", name: "Phone", kind: "fixed_lens" };
const lens: Lens = { id: "lens", code: "original lens code", name: "Lens", mount: "sony_e", coverage: "full_frame" };
const catalog: GearCatalog = { cameras: [camera, fixed], lenses: [lens] };
const nativeShow = Object.getOwnPropertyDescriptor(HTMLDialogElement.prototype, "showModal");
const nativeClose = Object.getOwnPropertyDescriptor(HTMLDialogElement.prototype, "close");
beforeEach(() => {
  Object.defineProperty(HTMLDialogElement.prototype, "showModal", {
    configurable: true,
    value(this: HTMLDialogElement) {
      this.open = true;
    },
  });
  Object.defineProperty(HTMLDialogElement.prototype, "close", {
    configurable: true,
    value(this: HTMLDialogElement) {
      this.open = false;
    },
  });
});
afterEach(() => {
  cleanup();
  if (nativeShow === undefined) Reflect.deleteProperty(HTMLDialogElement.prototype, "showModal");
  else Object.defineProperty(HTMLDialogElement.prototype, "showModal", nativeShow);
  if (nativeClose === undefined) Reflect.deleteProperty(HTMLDialogElement.prototype, "close");
  else Object.defineProperty(HTMLDialogElement.prototype, "close", nativeClose);
});

describe("gear catalog editor", () => {
  it("should abort the owned acquisition and ignore its failure after disposal", async () => {
    const { pending, fail } = createDeferredCatalog();
    const client = buildClient({ readGearCatalog: vi.fn().mockReturnValue(pending) });
    const { view, onChanged } = renderCatalog(client);

    view.unmount();
    fail(new Error("Offline after closing"));

    await expect(pending).rejects.toThrow("Offline after closing");
    expect(vi.mocked(client.readGearCatalog).mock.calls[0]?.[0]?.aborted).toBe(true);
    expect(onChanged).not.toHaveBeenCalled();
  });

  it("should ignore a late acquisition after disposal", async () => {
    const { pending, complete } = createDeferredCatalog();
    const { view, onChanged } = renderCatalog(buildClient({ readGearCatalog: vi.fn().mockReturnValue(pending) }));

    view.unmount();
    complete(catalog);
    await pending;

    expect(onChanged).not.toHaveBeenCalled();
  });

  const created: Camera = { id: "created", code: "New phone", name: "New phone", kind: "fixed_lens" };

  it("should reconcile an uncertain create by code before permitting a retry", async () => {
    const { user } = await renderUncertainCreate();

    await user.click(screen.getByRole("button", { name: "Reload saved gear" }));

    await waitFor(() => expect(screen.getByRole("button", { name: "Save" })).toBeEnabled());
    expect(screen.getByRole("textbox", { name: "Name" })).toHaveValue(created.name);
  });

  it("should retry a create the saved catalog does not contain", async () => {
    const { user, client } = await renderUncertainCreate();
    await user.click(screen.getByRole("button", { name: "Reload saved gear" }));
    await waitFor(() => expect(screen.getByRole("button", { name: "Save" })).toBeEnabled());

    await user.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByRole("button", { name: "Edit New phone" })).toBeInTheDocument();
    expect(client.createCamera).toHaveBeenCalledTimes(2);
  });

  it("should ignore resubmission while a save is pending", async () => {
    const { client } = await renderPendingConfirmation();

    fireEvent.submit(screen.getByRole("form", { name: "Camera details" }));

    expect(client.createCamera).toHaveBeenCalledOnce();
  });

  it("should ignore native cancellation while a save is pending", async () => {
    const { close } = await renderPendingConfirmation();

    dispatchNativeCancel();

    expect(screen.getByRole("form", { name: "Camera details" })).toBeInTheDocument();
    expect(close).not.toHaveBeenCalled();
  });

  it("should ignore a late acknowledged read after disposal", async () => {
    const { view, onChanged, pending, complete } = await renderPendingConfirmation();

    view.unmount();
    complete({ ...catalog, cameras: [...catalog.cameras, created] });
    await pending;

    expect(onChanged).toHaveBeenCalledOnce();
  });

  const createdName = "  山  ";
  const creations = [
    {
      kind: "camera",
      method: "createCamera",
      incomplete: [["Camera type", "interchangeable_lens"]],
      complete: [
        ["Camera type", "interchangeable_lens"],
        ["Mount", "sony_e"],
        ["Sensor format", "aps_c"],
      ],
      details: { code: createdName, name: createdName, kind: "interchangeable_lens", mount: "sony_e", sensorFormat: "aps_c" },
      saved: { ...catalog, cameras: [{ ...camera, name: createdName, code: createdName }, fixed] },
    },
    {
      kind: "lens",
      method: "createLens",
      incomplete: [],
      complete: [
        ["Mount", "sony_e"],
        ["Lens coverage", "full_frame"],
      ],
      details: { code: createdName, name: createdName, mount: "sony_e", coverage: "full_frame" },
      saved: { ...catalog, lenses: [{ ...lens, name: createdName, code: createdName }] },
    },
  ] as const;

  it.each(creations)("should focus the name for a new $kind", async ({ kind, saved }) => {
    const { user } = renderCreation(saved);

    await user.click(await screen.findByRole("button", { name: `Add ${kind}` }));

    await waitFor(() => expect(screen.getByRole("textbox", { name: "Name" })).toHaveFocus());
  });

  it.each(creations)("should require a name for a new $kind", async ({ kind, saved }) => {
    const { user } = renderCreation(saved);
    await user.click(await screen.findByRole("button", { name: `Add ${kind}` }));

    await user.click(screen.getByRole("button", { name: "Save" }));

    expect(screen.getByRole("alert")).toHaveTextContent("Enter a name.");
  });

  it.each(creations)("should require explicit compatibility for a new $kind", async ({ kind, saved, incomplete }) => {
    const { user } = renderCreation(saved);
    await user.click(await screen.findByRole("button", { name: `Add ${kind}` }));
    await enterName(user, createdName);
    await choose(user, incomplete);

    await user.click(screen.getByRole("button", { name: "Save" }));

    expect(screen.getByRole("alert")).toHaveTextContent("Choose a mount and sensor format or lens coverage.");
  });

  it.each(creations)("should create a $kind with the entered name as code", async ({ kind, saved, complete, method, details }) => {
    const { user, client, onChanged } = renderCreation(saved);
    await user.click(await screen.findByRole("button", { name: `Add ${kind}` }));
    await enterName(user, createdName);
    await choose(user, complete);

    await user.click(screen.getByRole("button", { name: "Save" }));

    expect(await screen.findByRole("button", { name: "Edit 山" })).toBeInTheDocument();
    expect(client[method]).toHaveBeenCalledExactlyOnceWith(details);
    expect(onChanged).toHaveBeenLastCalledWith(saved);
  });

  it("should close an idle catalog", async () => {
    const { user, close } = renderCatalog(buildClient());

    await user.click(await screen.findByRole("button", { name: "Close" }));

    expect(close).toHaveBeenCalledOnce();
  });

  it("should return focus on disposal", () => {
    const { view, returnFocus } = renderCatalog(buildClient());

    view.unmount();

    expect(returnFocus).toHaveBeenCalledOnce();
  });

  const records = [
    { kind: "camera", record: camera, entries: "cameras", update: "updateCamera", remove: "deleteCamera" },
    { kind: "fixed", record: fixed, entries: "cameras", update: "updateCamera", remove: "deleteCamera" },
    { kind: "lens", record: lens, entries: "lenses", update: "updateLens", remove: "deleteLens" },
  ] as const;

  it.each(records)("should update a $kind preserving its existing code", async ({ record, entries, update }) => {
    const renamed = { ...record, name: "Renamed" };
    const saved = { ...catalog, [entries]: [renamed] };
    const client = buildClient({ readGearCatalog: vi.fn().mockResolvedValueOnce(catalog).mockResolvedValue(saved) });
    const { user } = renderCatalog(client);
    await editRecord(user, record);
    await enterName(user, renamed.name);

    await user.click(screen.getByRole("button", { name: "Save" }));

    await waitFor(() => expect(screen.getByRole("button", { name: "Edit Renamed" })).toBeEnabled());
    const { id, ...details } = renamed;
    expect(client[update]).toHaveBeenCalledExactlyOnceWith(id, details);
  });

  it.each(records)("should ask to confirm deleting a $kind", async ({ record }) => {
    const { user } = renderCatalog(buildClient());
    await editRecord(user, record);

    await user.click(screen.getByRole("button", { name: "Delete" }));

    expect(screen.getByText(new RegExp(`Delete ${record.name}`))).toBeInTheDocument();
  });

  it.each(records)("should delete only that $kind", async ({ record, remove }) => {
    const client = buildClient({ readGearCatalog: vi.fn().mockResolvedValueOnce(catalog).mockResolvedValue({ cameras: [], lenses: [] }) });
    const { user } = renderCatalog(client);
    await editRecord(user, record);
    await user.click(screen.getByRole("button", { name: "Delete" }));

    await user.click(screen.getByRole("button", { name: "Delete permanently" }));

    await waitFor(() => expect(screen.getByRole("button", { name: "Add camera" })).toBeEnabled());
    expect(client[remove]).toHaveBeenCalledExactlyOnceWith(record.id);
    expect(client.readGearCatalog).toHaveBeenCalledTimes(2);
  });

  it("should retain a rejected update draft and permit retry", async () => {
    await renderFailedUpdate(new RejectedWriteError(409, "Used catalog entry"));

    await screen.findByRole("alert");

    expect(screen.getByRole("textbox", { name: "Name" })).toHaveValue("Changed");
    expect(screen.getByRole("button", { name: "Save" })).toBeEnabled();
  });

  it("should discard a rejected update without replay", async () => {
    const { user, client } = await renderFailedUpdate(new RejectedWriteError(409, "Used catalog entry"));
    await screen.findByRole("alert");

    await user.click(screen.getByRole("button", { name: "Cancel" }));

    expect(await screen.findByRole("button", { name: "Edit Phone" })).toBeInTheDocument();
    expect(client.updateCamera).toHaveBeenCalledOnce();
  });

  it("should retain an uncertain update draft and block saving", async () => {
    await renderFailedUpdate(new Error("offline"));

    await screen.findByRole("alert");

    expect(screen.getByRole("textbox", { name: "Name" })).toHaveValue("Changed");
    expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
  });

  it("should keep an uncertain update draft on native cancellation", async () => {
    await renderFailedUpdate(new Error("offline"));
    await screen.findByRole("alert");

    dispatchNativeCancel();

    expect(screen.getByRole("textbox", { name: "Name" })).toHaveValue("Changed");
  });

  it("should reconcile an uncertain update without replay", async () => {
    const { user, client } = await renderFailedUpdate(new Error("offline"));
    await screen.findByRole("alert");

    await user.click(screen.getByRole("button", { name: "Reload saved gear" }));

    expect(await screen.findByRole("button", { name: "Edit Changed" })).toBeInTheDocument();
    expect(client.updateCamera).toHaveBeenCalledOnce();
  });

  it("should confirm an acknowledged update without replay", async () => {
    const { client } = await renderFailedUpdate(new AcknowledgedWriteError("Malformed created response"));

    expect(await screen.findByRole("button", { name: "Edit Changed" })).toBeInTheDocument();
    expect(client.updateCamera).toHaveBeenCalledOnce();
  });

  it("should report an acknowledged create missing from the reloaded catalog", async () => {
    const { user } = await renderAcknowledgedCreateWithFailedRefresh();

    await user.click(screen.getByRole("button", { name: "Reload saved gear" }));

    await waitFor(() => expect(screen.getByRole("alert")).toHaveTextContent("The saved catalog entry could not be found"));
    expect(screen.getByRole("button", { name: "Cancel" })).toBeDisabled();
  });

  it("should retry only reads until an acknowledged create appears", async () => {
    const { user, client } = await renderAcknowledgedCreateWithFailedRefresh();
    await user.click(screen.getByRole("button", { name: "Reload saved gear" }));
    await waitFor(() => expect(screen.getByRole("alert")).toHaveTextContent("The saved catalog entry could not be found"));

    await user.click(screen.getByRole("button", { name: "Reload saved gear" }));

    expect(await screen.findByRole("button", { name: "Edit Phone" })).toBeInTheDocument();
    expect(client.createCamera).toHaveBeenCalledOnce();
    expect(client.readGearCatalog).toHaveBeenCalledTimes(4);
  });

  it("should distinguish failed acquisition from an empty catalog", async () => {
    renderFailedAcquisition();

    await screen.findByRole("alert");

    expect(screen.queryByRole("region", { name: "Camera catalog" })).not.toBeInTheDocument();
  });

  it("should reload saved gear after failed acquisition", async () => {
    const { user } = renderFailedAcquisition();
    await screen.findByRole("alert");

    await user.click(screen.getByRole("button", { name: "Reload saved gear" }));

    expect(await screen.findByRole("region", { name: "Camera catalog" })).toBeInTheDocument();
  });

  it("should leave an editor on native cancellation", async () => {
    const { user, close } = renderCatalog(buildClient());
    await user.click(await screen.findByRole("button", { name: "Add lens" }));

    dispatchNativeCancel();

    expect(await screen.findByRole("button", { name: "Add lens" })).toBeInTheDocument();
    expect(close).not.toHaveBeenCalled();
  });

  it("should close an idle catalog on native cancellation", async () => {
    const { close } = renderCatalog(buildClient());
    await screen.findByRole("button", { name: "Add lens" });

    dispatchNativeCancel();

    expect(close).toHaveBeenCalledOnce();
  });

  function renderCatalog(client: GearClient) {
    const onChanged = vi.fn();
    const close = vi.fn();
    const returnFocus = vi.fn();
    const view = render(() => <GearCatalogDialog client={client} onChanged={onChanged} onClose={close} returnFocus={returnFocus} />);
    return { view, onChanged, close, returnFocus, user: userEvent.setup() };
  }

  async function enterName(user: ReturnType<typeof userEvent.setup>, name: string) {
    await user.clear(screen.getByRole("textbox", { name: "Name" }));
    await user.type(screen.getByRole("textbox", { name: "Name" }), name);
  }

  function dispatchNativeCancel() {
    fireEvent(screen.getByRole("dialog"), new Event("cancel", { cancelable: true }));
  }

  function createDeferredCatalog() {
    let complete!: (value: GearCatalog) => void;
    let fail!: (error: Error) => void;
    const pending = new Promise<GearCatalog>((resolve, reject) => {
      complete = resolve;
      fail = reject;
    });
    return {
      pending,
      complete: (value: GearCatalog) => {
        complete(value);
      },
      fail: (error: Error) => {
        fail(error);
      },
    };
  }

  async function renderUncertainCreate() {
    const client = buildClient({
      createCamera: vi.fn().mockRejectedValueOnce(new Error("offline")).mockResolvedValue(created),
      readGearCatalog: vi
        .fn()
        .mockResolvedValueOnce(catalog)
        .mockResolvedValueOnce(catalog)
        .mockResolvedValue({ ...catalog, cameras: [...catalog.cameras, created] }),
    });
    const rendered = renderCatalog(client);
    await rendered.user.click(await screen.findByRole("button", { name: "Add camera" }));
    await enterName(rendered.user, created.name);
    await rendered.user.click(screen.getByRole("button", { name: "Save" }));
    await screen.findByRole("alert");
    return { ...rendered, client };
  }

  async function renderPendingConfirmation() {
    const { pending, complete } = createDeferredCatalog();
    const client = buildClient({
      createCamera: vi.fn().mockResolvedValue(created),
      readGearCatalog: vi.fn().mockResolvedValueOnce(catalog).mockReturnValue(pending),
    });
    const rendered = renderCatalog(client);
    await rendered.user.click(await screen.findByRole("button", { name: "Add camera" }));
    await enterName(rendered.user, created.name);
    await rendered.user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => {
      expect(client.readGearCatalog).toHaveBeenCalledTimes(2);
    });
    return { ...rendered, client, pending, complete };
  }

  function renderCreation(saved: GearCatalog) {
    const client = buildClient({
      readGearCatalog: vi.fn().mockResolvedValueOnce(catalog).mockResolvedValue(saved),
      createCamera: vi.fn().mockResolvedValue(saved.cameras[0]),
      createLens: vi.fn().mockResolvedValue(saved.lenses[0]),
    });
    return { ...renderCatalog(client), client };
  }

  async function choose(user: ReturnType<typeof userEvent.setup>, selections: readonly (readonly [string, string])[]) {
    for (const [name, value] of selections) await user.selectOptions(screen.getByRole("combobox", { name }), value);
  }

  async function editRecord(user: ReturnType<typeof userEvent.setup>, record: Camera | Lens) {
    await user.click(await screen.findByRole("button", { name: `Edit ${record.name}` }));
    await waitFor(() => expect(screen.getByRole("textbox", { name: "Name" })).toBeEnabled());
  }

  async function renderFailedUpdate(failure: Error) {
    const client = buildClient({
      updateCamera: vi.fn().mockRejectedValueOnce(failure).mockResolvedValue(undefined),
      readGearCatalog: vi
        .fn()
        .mockResolvedValueOnce(catalog)
        .mockResolvedValue({ ...catalog, cameras: [{ ...fixed, name: "Changed" }] }),
    });
    const rendered = renderCatalog(client);
    await rendered.user.click(await screen.findByRole("button", { name: "Edit Phone" }));
    await enterName(rendered.user, "Changed");
    await rendered.user.click(screen.getByRole("button", { name: "Save" }));
    return { ...rendered, client };
  }

  async function renderAcknowledgedCreateWithFailedRefresh() {
    const client = buildClient({
      createCamera: vi.fn().mockResolvedValue(fixed),
      readGearCatalog: vi
        .fn()
        .mockResolvedValueOnce(catalog)
        .mockRejectedValueOnce(new Error("offline"))
        .mockResolvedValueOnce({ cameras: [], lenses: [] })
        .mockResolvedValue(catalog),
    });
    const rendered = renderCatalog(client);
    await rendered.user.click(await screen.findByRole("button", { name: "Add camera" }));
    await enterName(rendered.user, fixed.name);
    await rendered.user.click(screen.getByRole("button", { name: "Save" }));
    await screen.findByRole("alert");
    return { ...rendered, client };
  }

  function renderFailedAcquisition() {
    return renderCatalog(
      buildClient({
        readGearCatalog: vi.fn().mockRejectedValueOnce(new Error("offline")).mockResolvedValue({ cameras: [], lenses: [] }),
      }),
    );
  }
});

function buildClient(overrides: Partial<GearClient> = {}): GearClient {
  return {
    readGearCatalog: vi.fn().mockResolvedValue(catalog),
    readChapterGear: vi.fn(),
    saveChapterGear: vi.fn(),
    createCamera: vi.fn(),
    updateCamera: vi.fn().mockResolvedValue(undefined),
    deleteCamera: vi.fn().mockResolvedValue(undefined),
    createLens: vi.fn(),
    updateLens: vi.fn().mockResolvedValue(undefined),
    deleteLens: vi.fn().mockResolvedValue(undefined),
    ...overrides,
  };
}
