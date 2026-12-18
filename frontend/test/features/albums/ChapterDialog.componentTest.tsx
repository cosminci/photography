import { cleanup, fireEvent, render, screen, waitFor, within } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { createSignal } from "solid-js";
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from "vitest";
import { ChapterDialog } from "../../../src/features/albums/workspace/ChapterDialog";
import type { ContentSave, createContentSave } from "../../../src/features/albums/workspace/ContentSave";
import type { ChapterDetails } from "../../../src/features/albums/model/Workspace";
import type { CameraSelection } from "../../../src/features/albums/model/Gear";
import { AlbumRequestError } from "../../../src/features/albums/model/Album";
import { buildAlbumClient } from "./AlbumClientStub";

const saveFactory = vi.hoisted(() => vi.fn());
vi.mock(import("../../../src/features/albums/workspace/ContentSave"), () => ({ createContentSave: saveFactory }));

type Props = Parameters<typeof ChapterDialog>[0];
interface GearDraft {
  chapterId: string;
  cameras: readonly CameraSelection[];
}
type MetadataOptions = Parameters<typeof createContentSave<ChapterDetails, string | undefined>>[0];
type GearOptions = Parameters<typeof createContentSave<GearDraft, readonly CameraSelection[]>>[0];

const details: ChapterDetails = {
  kind: "vacation",
  name: "Kyoto",
  countries: ["jp"],
  start: "2026-04-02",
  end: "2026-04-14",
  sourceFolder: "/photos/Kyoto",
};
const chapter = { ...details, id: "chapter", description: "" };
const japan = { id: "jp", name: "Japan", code: "JP" };
const romania = { id: "ro", name: "Romania", code: "RO" };
const countries = [japan, romania];
const camera = { id: "camera", code: "Camera", name: "Camera", kind: "fixed_lens" as const };
const selection = [{ cameraId: camera.id, lensIds: [] }];
const catalog = { cameras: [camera], lenses: [] };
const body = {
  id: "body",
  code: "body",
  name: "Body",
  kind: "interchangeable_lens" as const,
  mount: "sony_e" as const,
  sensorFormat: "aps_c" as const,
};
const lens = { id: "lens", code: "lens", name: "Lens", mount: "sony_e" as const, coverage: "aps_c" as const };
const lensCatalog = { cameras: [body], lenses: [lens] };
const receipt = { id: chapter.id, scheduling: "not-requested" as const };
const nativeShow = Object.getOwnPropertyDescriptor(HTMLDialogElement.prototype, "showModal");
const nativeClose = Object.getOwnPropertyDescriptor(HTMLDialogElement.prototype, "close");

describe("ChapterDialog", () => {
  beforeAll(() => {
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
  beforeEach(async () => {
    const { createContentSave: createRealContentSave } = await vi.importActual<{ createContentSave: typeof createContentSave }>(
      "../../../src/features/albums/workspace/ContentSave",
    );
    saveFactory.mockReset().mockImplementation(createRealContentSave);
  });
  afterEach(cleanup);
  afterAll(() => {
    if (nativeShow === undefined) Reflect.deleteProperty(HTMLDialogElement.prototype, "showModal");
    else Object.defineProperty(HTMLDialogElement.prototype, "showModal", nativeShow);
    if (nativeClose === undefined) Reflect.deleteProperty(HTMLDialogElement.prototype, "close");
    else Object.defineProperty(HTMLDialogElement.prototype, "close", nativeClose);
  });

  it("should save country changes before saving selected gear", async () => {
    const user = userEvent.setup();
    const pending = deferred<typeof receipt>();
    const built = renderChapterDialog({
      realSaves: true,
      props: { save: vi.fn().mockReturnValue(pending.promise) },
      client: { readChapterGear: vi.fn().mockResolvedValueOnce([]).mockResolvedValue(selection) },
    });
    await ready();
    const edited = { ...details, countries: [romania.id] };

    await user.click(screen.getByRole("button", { name: "Remove Japan" }));
    await user.type(screen.getByRole("combobox", { name: "Search countries" }), "Romania{Enter}");
    await user.selectOptions(screen.getByRole("combobox", { name: "Add camera" }), screen.getByRole("option", { name: "Camera" }));
    await user.click(screen.getByRole("button", { name: "Save chapter" }));

    expect(screen.getByRole("button", { name: "Remove Romania" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Manage catalog" })).toBeDisabled();
    expect(built.props.save).toHaveBeenCalledExactlyOnceWith(edited);
    expect(built.client.saveChapterGear).not.toHaveBeenCalled();
    expect(built.props.onSaved).not.toHaveBeenCalled();

    pending.resolve(receipt);
    await waitFor(() => {
      expect(built.props.onSaved).toHaveBeenCalledExactlyOnceWith(receipt);
    });
    expect(built.client.saveChapterGear).toHaveBeenCalledExactlyOnceWith("album", chapter.id, selection);
    expect(built.props.onBookSaved).toHaveBeenLastCalledWith({ details, gear: [] }, { details: edited, gear: selection });
  });

  it.each([false, true])("should not start remaining gear after the editor is disposed with changedGear=%s", async (changedGear) => {
    const user = userEvent.setup();
    const pending = deferred<undefined>();
    const built = renderChapterDialog();
    built.metadata.state.commit.mockReturnValue(pending.promise);
    await ready();
    if (changedGear) await user.selectOptions(screen.getByRole("combobox", { name: "Add camera" }), screen.getByRole("option", { name: "Camera" }));
    await user.click(screen.getByRole("button", { name: "Save chapter" }));
    const savedId = await built.metadata.options().save(details);
    built.metadata.options().onSaved(savedId, details);

    built.view.unmount();
    pending.resolve(undefined);
    await pending.promise;
    await Promise.resolve();

    expect(built.props.save).toHaveBeenCalledExactlyOnceWith(details);
    expect(built.gear.state.commit).not.toHaveBeenCalled();
    expect(built.client.saveChapterGear).not.toHaveBeenCalled();
    expect(built.props.onSaved).not.toHaveBeenCalled();
  });

  it("should block the remaining gear phase when authority changes during metadata confirmation", async () => {
    const pending = deferred<undefined>();
    const [authority, setAuthority] = createSignal(1);
    const built = renderChapterDialog({ props: { maybeAuthority: authority } });
    built.metadata.state.commit.mockReturnValue(pending.promise);
    await ready();
    fireEvent.click(screen.getByRole("button", { name: "Save chapter" }));
    built.metadata.options().onSaved(chapter.id, details);

    setAuthority(2);
    pending.resolve(undefined);
    await screen.findByText(
      "Chapter details are saved; gear remains unresolved. Editing access changed. Review the retained chapter before saving its remaining gear.",
    );

    expect(built.gear.state.commit).not.toHaveBeenCalled();
    expect(built.props.onSaved).not.toHaveBeenCalled();
  });

  it("should keep unresolved metadata and gear read-only and route reconciliation to their respective save owners", async () => {
    const built = renderChapterDialog();
    await ready();
    built.metadata.setRecovery("uncertain");
    built.metadata.setUnavailable("Read saved content before continuing.");

    expect(screen.getByRole("button", { name: "Cancel" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Save chapter" })).toBeDisabled();
    fireEvent(screen.getByRole("dialog"), new Event("cancel", { cancelable: true }));
    expect(built.props.onClose).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("button", { name: "Read saved chapter" }));
    expect(built.metadata.state.reconcile).toHaveBeenCalledOnce();
    expect(built.gear.state.reconcile).not.toHaveBeenCalled();
    built.metadata.setRecovery(undefined);
    built.metadata.setUnavailable(undefined);
    built.gear.setRecovery("acknowledged");
    built.gear.setUnavailable("Read saved content before continuing.");
    fireEvent.click(screen.getByRole("button", { name: "Read saved chapter" }));
    expect(built.gear.state.reconcile).toHaveBeenCalledOnce();
    expect(built.props.onSaved).not.toHaveBeenCalled();
  });

  it.each(["existing", "created"] as const)("should acquire the saved $kind chapter identity without repeating metadata writes", async (kind) => {
    const built = renderChapterDialog({
      props: {
        chapter: kind === "created" ? undefined : chapter,
        resources: {
          albumId: "album",
          maybeChapterId: kind === "created" ? undefined : chapter.id,
          client: buildAlbumClient({
            readGearCatalog: vi.fn().mockResolvedValue(catalog),
            readChapterGear: vi.fn().mockResolvedValue([]),
            readChapters: vi.fn().mockResolvedValue([chapter]),
          }),
        },
      },
    });
    await ready(kind === "created" ? "Add chapter" : "Save chapter");
    const options = built.metadata.options();

    expect(await options.read(details)).toBe(chapter.id);
    expect(options.equal(chapter.id, details)).toBe(true);
    expect(options.equal(undefined, details)).toBe(false);
    options.onSaved(chapter.id, details);
    fireEvent.click(within(screen.getByRole("form", { name: "Chapter details" })).getByRole("button", { name: "Close" }));

    expect(built.props.onReconciled).toHaveBeenCalledExactlyOnceWith(chapter.id);
    expect(built.props.save).not.toHaveBeenCalled();
  });

  it("should preserve an acknowledged identity and report its absence instead of guessing another chapter", async () => {
    const built = renderChapterDialog({ client: { readChapters: vi.fn().mockResolvedValue([]) } });
    await ready();
    built.metadata.setRecovery("acknowledged");

    await expect(built.metadata.options().read(details)).rejects.toEqual(new AlbumRequestError(404, "The saved chapter could not be found."));
    expect(built.props.save).not.toHaveBeenCalled();
  });

  it("should compare uncertain metadata against the saved chapter and use its observed details when recording a later correction", async () => {
    const observed = { ...chapter, name: "Saved by another editor" };
    const built = renderChapterDialog({ client: { readChapters: vi.fn().mockResolvedValue([observed]) } });
    await ready();

    expect(await built.metadata.options().read(details)).toBeUndefined();
    built.metadata.options().onCompleted?.(details, chapter.id);

    expect(built.props.onBookSaved).toHaveBeenCalledExactlyOnceWith(
      { details: { ...details, name: observed.name }, gear: [] },
      { details, gear: [] },
    );
    built.metadata.setRecovery("acknowledged");
    expect(await built.metadata.options().read(details)).toBe(chapter.id);
    expect(built.props.save).not.toHaveBeenCalled();
  });

  it("should reject a camera without a lens before saving metadata", async () => {
    const user = userEvent.setup();
    const built = renderChapterDialog({ realSaves: true, client: { readGearCatalog: vi.fn().mockResolvedValue(lensCatalog) } });
    await ready();

    await user.selectOptions(screen.getByRole("combobox", { name: "Add camera" }), screen.getByRole("option", { name: "Body" }));
    await user.click(screen.getByRole("button", { name: "Save chapter" }));

    expect(screen.getByRole("alert")).toHaveTextContent("Choose at least one lens");
    expect(screen.getByRole("combobox", { name: "Add lens for Body" })).toBeEnabled();
    expect(built.props.save).not.toHaveBeenCalled();
    expect(built.client.saveChapterGear).not.toHaveBeenCalled();
  });

  it("should allow closing a rejected gear phase without another metadata write", async () => {
    const user = userEvent.setup();
    const built = renderChapterDialog({
      realSaves: true,
      client: {
        readGearCatalog: vi.fn().mockResolvedValue(lensCatalog),
        saveChapterGear: vi.fn().mockRejectedValue(new AlbumRequestError(409, "Gear rejected.")),
      },
    });
    await ready();
    await user.selectOptions(screen.getByRole("combobox", { name: "Add camera" }), screen.getByRole("option", { name: "Body" }));
    await user.selectOptions(screen.getByRole("combobox", { name: "Add lens for Body" }), screen.getByRole("option", { name: "Lens" }));

    await user.click(screen.getByRole("button", { name: "Save chapter" }));
    const alert = await screen.findByRole("alert");
    await user.click(within(screen.getByRole("form", { name: "Chapter details" })).getByRole("button", { name: "Close" }));

    expect(alert).toHaveTextContent("Chapter details are saved; gear remains unresolved. Gear rejected.");
    expect(built.client.saveChapterGear).toHaveBeenCalledExactlyOnceWith("album", chapter.id, [{ cameraId: body.id, lensIds: [lens.id] }]);
    expect(built.props.save).toHaveBeenCalledExactlyOnceWith(details);
    expect(built.props.onSaved).toHaveBeenCalledExactlyOnceWith(receipt);
  });

  it("should record an unchanged source as a book edit and a changed source as a history boundary", async () => {
    const built = renderChapterDialog();
    await ready();
    const edited = { ...details, name: "Osaka" };
    const relocated = { ...details, sourceFolder: "/photos/Osaka" };

    built.metadata.options().onCompleted?.(edited, chapter.id);
    expect(built.props.onBookSaved).toHaveBeenCalledExactlyOnceWith({ details, gear: [] }, { details: edited, gear: [] });
    built.metadata.options().onCompleted?.(relocated, chapter.id);
    built.gear.options().onCompleted?.({ chapterId: chapter.id, cameras: selection }, selection);
    expect(built.props.onHistoryBoundary).toHaveBeenCalledExactlyOnceWith();
    expect(built.props.onBookSaved).toHaveBeenCalledOnce();
  });

  it("should retain the metadata draft when retrying failed gear acquisition", async () => {
    const user = userEvent.setup();
    const gearCatalog = vi.fn().mockRejectedValueOnce(new Error("Catalog offline")).mockResolvedValue(catalog);
    const built = renderChapterDialog({ realSaves: true, client: { readGearCatalog: gearCatalog } });
    const error = await screen.findByRole("alert");
    const location = screen.getByRole("textbox", { name: "Location / name" });
    await user.clear(location);
    await user.type(location, "Retained location");

    expect(error).toHaveTextContent("The request could not be completed. Please try again.");
    expect(screen.getByRole("button", { name: "Save chapter" })).toBeDisabled();
    fireEvent.submit(screen.getByRole("form", { name: "Chapter details" }));
    expect(error).toHaveTextContent("Load saved chapter gear before saving.");
    expect(built.props.save).not.toHaveBeenCalled();

    await user.click(screen.getByRole("button", { name: "Retry gear" }));
    await ready();

    expect(location).toHaveValue("Retained location");
    expect(screen.getByRole("option", { name: "Camera" })).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("should refresh chapter gear choices from the catalog editor and return focus to its opener", async () => {
    const user = userEvent.setup();
    const renamed = { ...camera, name: "Travel camera" };
    const readGearCatalog = vi
      .fn()
      .mockResolvedValueOnce(catalog)
      .mockResolvedValueOnce(catalog)
      .mockResolvedValue({ cameras: [renamed], lenses: [] });
    const built = renderChapterDialog({ realSaves: true, client: { readGearCatalog, updateCamera: vi.fn().mockResolvedValue(undefined) } });
    await ready();
    const opener = screen.getByRole("button", { name: "Manage catalog" });

    await user.click(opener);
    const editor = within(screen.getByRole("dialog", { name: "Gear catalog" }));
    await user.click(await editor.findByRole("button", { name: "Edit Camera" }));
    const name = editor.getByRole("textbox", { name: "Name" });
    await user.clear(name);
    await user.type(name, renamed.name);
    await user.click(editor.getByRole("button", { name: "Save" }));
    await user.click(await editor.findByRole("button", { name: "Close" }));

    expect(built.client.updateCamera).toHaveBeenCalledExactlyOnceWith(camera.id, { kind: camera.kind, code: camera.code, name: renamed.name });
    expect(screen.queryByRole("dialog", { name: "Gear catalog" })).not.toBeInTheDocument();
    const choices = within(screen.getByRole("combobox", { name: "Add camera" }));
    expect(choices.getByRole("option", { name: renamed.name })).toBeInTheDocument();
    expect(choices.queryByRole("option", { name: camera.name })).not.toBeInTheDocument();
    expect(opener).toHaveFocus();
  });

  it("should close a canceled chapter edit without saving", async () => {
    const user = userEvent.setup();
    const built = renderChapterDialog({ realSaves: true });
    await ready();

    await user.click(screen.getByRole("button", { name: "Cancel" }));

    expect(built.props.onClose).toHaveBeenCalledOnce();
    expect(built.props.save).not.toHaveBeenCalled();
    expect(built.client.saveChapterGear).not.toHaveBeenCalled();
  });

  it.each(["resolve", "reject"] as const)("should abort pending initial gear acquisition and ignore its late $outcome", async (outcome) => {
    const pending = deferred<typeof catalog>();
    const gearCatalog = vi.fn<Props["resources"]["client"]["readGearCatalog"]>().mockReturnValue(pending.promise);
    const built = renderChapterDialog({ client: { readGearCatalog: gearCatalog } });
    const signal = required(gearCatalog.mock.lastCall?.[0]);

    fireEvent.submit(screen.getByRole("form", { name: "Chapter details" }));
    expect(built.metadata.state.commit).not.toHaveBeenCalled();
    built.view.unmount();
    expect(signal.aborted).toBe(true);
    if (outcome === "resolve") {
      pending.resolve(catalog);
      await pending.promise;
    } else {
      pending.reject(new Error("Offline after closing"));
      await expect(pending.promise).rejects.toThrow("Offline after closing");
    }
    expect(screen.queryByRole("group", { name: "Gear" })).not.toBeInTheDocument();
    expect(built.props.onSaved).not.toHaveBeenCalled();
  });

  it("should edit day/month through typing and native calendars without changing saved years", async () => {
    const picker = vi.fn();
    const saved = { ...chapter, start: "2025-12-31", end: "2026-01-01" };
    const built = renderChapterDialog({ props: { chapter: saved } });
    await ready();
    const first = screen.getByRole("textbox", { name: "First day" });
    const last = screen.getByRole("textbox", { name: "Last day" });
    const firstCalendar = screen.getByLabelText("Choose first day from calendar");
    const lastCalendar = screen.getByLabelText("Choose last day from calendar");
    Object.defineProperty(firstCalendar, "showPicker", { configurable: true, value: picker });

    expect(first).toHaveValue("31/12");
    expect(last).toHaveValue("01/01");
    fireEvent.input(last, { target: { value: "02/01" } });
    expect(last).toHaveValue("02/01");
    fireEvent.input(firstCalendar, { target: { value: "2026-01-01" } });
    expect(screen.getByRole("alert")).toHaveTextContent("Choose dates within 2025.");
    expect(first).toHaveValue("31/12");
    fireEvent.input(lastCalendar, { target: { value: "2025-12-31" } });
    expect(screen.getByRole("alert")).toHaveTextContent("Choose dates within 2026.");
    expect(last).toHaveValue("02/01");
    fireEvent.click(firstCalendar);
    fireEvent.keyDown(firstCalendar, { key: "Enter" });
    fireEvent.keyDown(firstCalendar, { key: " " });
    fireEvent.keyDown(firstCalendar, { key: "ArrowDown" });
    fireEvent.click(lastCalendar);
    fireEvent.input(firstCalendar, { target: { value: "" } });
    fireEvent.input(lastCalendar, { target: { value: "" } });
    fireEvent.submit(screen.getByRole("form", { name: "Chapter details" }));
    expect(first).toHaveValue("");
    expect(last).toHaveValue("");
    expect(screen.getByRole("alert")).toHaveTextContent("Enter valid calendar dates.");
    expect(built.metadata.state.commit).not.toHaveBeenCalled();
    fireEvent.input(firstCalendar, { target: { value: "2025-12-29" } });
    expect(first).toHaveValue("29/12");
    fireEvent.input(first, { target: { value: "30/12" } });
    fireEvent.input(lastCalendar, { target: { value: "2026-01-02" } });
    fireEvent.submit(screen.getByRole("form", { name: "Chapter details" }));

    expect(picker).toHaveBeenCalledTimes(3);
    expect(last).toHaveValue("02/01");
    expect(built.metadata.state.begin).toHaveBeenCalledExactlyOnceWith({ ...details, start: "2025-12-30", end: "2026-01-02" });
  });
  it("should acquire creation defaults, require an explicit type and submit Home metadata without vacation fields", async () => {
    const user = userEvent.setup();
    const client = buildAlbumClient({ readGearCatalog: vi.fn().mockResolvedValue(catalog), readChapters: vi.fn().mockResolvedValue([]) });
    const built = renderChapterDialog({
      props: {
        chapter: undefined,
        homeAvailable: true,
        resources: { client, albumId: "album", maybeChapterId: undefined },
      },
    });
    await ready("Add chapter");
    const addChapter = screen.getByRole("button", { name: "Add chapter" });
    await user.click(addChapter);
    expect(screen.getByRole("alert")).toHaveTextContent("Choose a chapter type.");
    const kind = screen.getByRole("combobox", { name: "Chapter type" });
    await user.selectOptions(kind, screen.getByRole("option", { name: "Vacation" }));
    expect(screen.getByRole("button", { name: "Remove Romania" })).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: "Location / name" })).toBeInTheDocument();
    await user.selectOptions(kind, screen.getByRole("option", { name: "Choose a type" }));
    await user.selectOptions(kind, screen.getByRole("option", { name: "Home" }));
    await user.click(screen.getByRole("button", { name: "Remove Romania" }));
    await user.click(screen.getByRole("option", { name: "Japan (JP)" }));
    const folder = screen.getByRole("textbox", { name: "Photo folder" });
    await user.clear(folder);
    await user.type(folder, "/photos/MyHome");
    const home = { kind: "home" as const, countries: ["jp"], sourceFolder: "/photos/MyHome" };

    await user.click(addChapter);
    expect(built.metadata.state.begin).toHaveBeenCalledExactlyOnceWith(home);
    built.metadata.setDraft({ original: home, value: home });
    await user.click(addChapter);
    expect(built.metadata.state.change).toHaveBeenCalledExactlyOnceWith(home);
    built.metadata.setUnavailable("Saving content. Please wait.");
    fireEvent.submit(screen.getByRole("form", { name: "Chapter details" }));
    expect(built.metadata.state.commit).toHaveBeenCalledTimes(2);
    expect(client.readChapterGear).not.toHaveBeenCalled();
  });

  it("should reacquire book metadata on a new access generation and fence a superseded read before rebasing gear", async () => {
    const [authority, setAuthority] = createSignal(1);
    const built = renderChapterDialog({ props: { maybeAuthority: authority } });
    await ready();
    const draft = { chapterId: chapter.id, cameras: selection };
    setAuthority(2);

    expect(await built.gear.options().read(draft)).toEqual([]);
    expect(built.gear.options().equal(selection, draft)).toBe(true);
    expect(built.gear.options().equal([], draft)).toBe(false);
    built.gear.options().onCompleted?.(draft, selection);
    expect(built.props.onBookSaved).toHaveBeenLastCalledWith({ details, gear: [] }, { details, gear: selection });
    const metadata = deferred<readonly (typeof chapter)[]>();
    vi.mocked(built.client.readChapters).mockReturnValueOnce(metadata.promise);
    setAuthority(3);
    const read = built.gear.options().read(draft);
    await waitFor(() => {
      expect(built.client.readChapters).toHaveBeenCalledTimes(2);
    });
    setAuthority(4);
    metadata.resolve([chapter]);
    expect(await read).toEqual([]);
    vi.mocked(built.client.readChapters).mockResolvedValue([]);
    await expect(built.gear.options().read(draft)).rejects.toBeInstanceOf(AlbumRequestError);
    vi.mocked(built.client.readChapters).mockResolvedValue([chapter]);
    expect(await built.gear.options().read(draft)).toEqual([]);
    const metadataReads = vi.mocked(built.client.readChapters).mock.calls.length;
    expect(await built.gear.options().read({ chapterId: chapter.id, cameras: [] })).toEqual([]);
    expect(built.client.readChapters).toHaveBeenCalledTimes(metadataReads);
    expect(built.client.readChapterGear).toHaveBeenCalledWith("album", chapter.id, expect.any(AbortSignal));
  });

  it("should resume remaining gear only after independently confirmed metadata readback and retain subsequent gear reconciliation", async () => {
    const user = userEvent.setup();
    const readback = deferred<undefined>();
    const built = renderChapterDialog();
    await ready();
    await user.selectOptions(screen.getByRole("combobox", { name: "Add camera" }), screen.getByRole("option", { name: "Camera" }));
    built.metadata.setRecovery("uncertain");
    built.metadata.state.reconcile.mockReturnValue(readback.promise);

    await user.click(screen.getByRole("button", { name: "Read saved chapter" }));
    built.metadata.options().onSaved(chapter.id, details);
    built.metadata.setRecovery(undefined);
    readback.resolve(undefined);
    await waitFor(() => {
      expect(built.gear.state.commit).toHaveBeenCalledWith(false);
    });

    expect(built.gear.state.begin).toHaveBeenCalledExactlyOnceWith({ chapterId: chapter.id, cameras: selection });
    built.gear.setRecovery("acknowledged");
    await user.click(screen.getByRole("button", { name: "Read saved chapter" }));
    expect(built.gear.state.reconcile).toHaveBeenCalledOnce();
    expect(built.props.save).not.toHaveBeenCalled();
    built.gear.setRecovery(undefined);
    built.gear.setDraft({ original: { chapterId: chapter.id, cameras: [] }, value: { chapterId: chapter.id, cameras: selection } });
    await user.click(screen.getByRole("button", { name: "Save gear" }));
    await waitFor(() => {
      expect(built.gear.state.change).toHaveBeenCalledWith({ chapterId: chapter.id, cameras: selection });
    });
    expect(built.metadata.state.commit).not.toHaveBeenCalled();
    await user.click(screen.getByRole("button", { name: "Remove Camera from chapter" }));
    await user.click(screen.getByRole("button", { name: "Save gear" }));
    await waitFor(() => {
      expect(built.props.onReconciled).toHaveBeenCalledExactlyOnceWith(chapter.id);
    });
  });
});

function renderChapterDialog(overrides: { props?: Partial<Props>; client?: Partial<Props["resources"]["client"]>; realSaves?: boolean } = {}) {
  const metadata = saveState<ChapterDetails>();
  const gear = saveState<GearDraft>();
  let metadataOptions: MetadataOptions | undefined;
  let gearOptions: GearOptions | undefined;
  if (overrides.realSaves !== true) {
    saveFactory.mockImplementationOnce((options: GearOptions) => {
      gearOptions = options;
      return gear.state;
    });
    saveFactory.mockImplementationOnce((options: MetadataOptions) => {
      metadataOptions = options;
      return metadata.state;
    });
  }
  const client = buildAlbumClient({
    readGearCatalog: vi.fn().mockResolvedValue(catalog),
    readChapterGear: vi.fn().mockResolvedValue([]),
    readChapters: vi.fn().mockResolvedValue([chapter]),
    saveChapterGear: vi.fn().mockResolvedValue(undefined),
    ...overrides.client,
  });
  const props = {
    chapter,
    countries,
    year: 2026,
    photoRoot: "/photos",
    homeAvailable: false,
    save: vi.fn().mockResolvedValue(receipt),
    onSaved: vi.fn(),
    onReconciled: vi.fn(),
    onClose: vi.fn(),
    returnFocus: vi.fn(),
    onBlock: vi.fn(),
    onBookSaved: vi.fn(),
    onHistoryBoundary: vi.fn(),
    resources: { albumId: "album", maybeChapterId: chapter.id, client },
    ...overrides.props,
  };
  const view = render(() => <ChapterDialog {...props} />);
  return {
    props,
    client: props.resources.client,
    view,
    metadata: { ...metadata, options: () => required(metadataOptions) },
    gear: { ...gear, options: () => required(gearOptions) },
  };
}

function saveState<T>() {
  const [draft, setDraft] = createSignal<{ original: T; value: T }>();
  const [pending, setPending] = createSignal(false);
  const [recovery, setRecovery] = createSignal<"acknowledged" | "uncertain">();
  const [error, setError] = createSignal<string>();
  const [unavailable, setUnavailable] = createSignal<ReturnType<ContentSave<T>["unavailable"]>>();
  const state = {
    draft,
    pending,
    recovery,
    error,
    unavailable,
    begin: vi.fn<(value: T) => void>(),
    change: vi.fn<(value: T) => void>(),
    cancel: vi.fn(),
    commit: vi.fn<(reviewed?: boolean) => Promise<void>>().mockResolvedValue(undefined),
    reconcile: vi.fn<() => Promise<void>>().mockResolvedValue(undefined),
  } satisfies ContentSave<T>;
  return { state, setDraft, setPending, setRecovery, setError, setUnavailable };
}

async function ready(name = "Save chapter") {
  await waitFor(() => {
    expect(screen.getByRole("button", { name })).toBeEnabled();
  });
}

function required<T>(value: T | undefined): T {
  if (value === undefined) throw new Error("Expected arranged chapter collaborator");
  return value;
}

function deferred<T>() {
  let resolve!: (value: T | PromiseLike<T>) => void;
  let reject!: (cause: Error) => void;
  const promise = new Promise<T>((complete, fail) => {
    resolve = complete;
    reject = fail;
  });
  return { promise, resolve, reject };
}
