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

const createSaveSession = vi.hoisted(() => vi.fn());
vi.mock("../../../src/features/albums/workspace/ContentSave", () => ({ createContentSave: createSaveSession }));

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
const countries = [{ id: "jp", name: "Japan", code: "JP" }];
const camera = { id: "camera", code: "Camera", name: "Camera", kind: "fixed_lens" as const };
const selection = [{ cameraId: camera.id, lensIds: [] }];
const catalog = { cameras: [camera], lenses: [] };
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
  beforeEach(() => {
    createSaveSession.mockReset().mockImplementation(() => buildSaveState<unknown>().state);
  });
  afterEach(cleanup);
  afterAll(() => {
    if (nativeShow === undefined) Reflect.deleteProperty(HTMLDialogElement.prototype, "showModal");
    else Object.defineProperty(HTMLDialogElement.prototype, "showModal", nativeShow);
    if (nativeClose === undefined) Reflect.deleteProperty(HTMLDialogElement.prototype, "close");
    else Object.defineProperty(HTMLDialogElement.prototype, "close", nativeClose);
  });

  it("should offer saved countries and cameras when gear is ready", async () => {
    buildChapterDialogFixture();

    await waitUntilSaveEnabled();

    expect(screen.getByRole("button", { name: "Remove Japan" })).toBeEnabled();
    expect(screen.getByRole("combobox", { name: "Search countries" })).toBeEnabled();
    const addCamera = screen.getByRole("combobox", { name: "Add camera" });
    expect(addCamera).toBeEnabled();
    expect(within(addCamera).getByRole("option", { name: "Camera" })).toHaveProperty("selected", false);
  });

  it("should submit complete metadata before changed gear", async () => {
    const { user, metadata, gear } = await renderPendingMetadata();
    await chooseCamera(user, camera.id);

    await user.click(screen.getByRole("button", { name: "Save chapter" }));

    expect(metadata.state.begin).toHaveBeenCalledExactlyOnceWith(details);
    expect(metadata.state.commit).toHaveBeenCalledExactlyOnceWith(true);
    expect(gear.state.begin).toHaveBeenCalledExactlyOnceWith({ chapterId: chapter.id, cameras: selection });
    expect(gear.state.commit).not.toHaveBeenCalled();
  });

  it("should commit changed gear once metadata is confirmed", async () => {
    const { user, metadata, gear, pending } = await renderPendingMetadata();
    await chooseCamera(user, camera.id);
    await user.click(screen.getByRole("button", { name: "Save chapter" }));

    metadata.options().onSaved(chapter.id, details);
    pending.resolve(undefined);

    await waitFor(() => {
      expect(gear.state.commit).toHaveBeenCalledExactlyOnceWith(true);
    });
  });

  it("should save metadata and gear through their owners and publish the saved chapter", async () => {
    const { user, metadata, gear, pending, props, client } = await renderPendingMetadata();
    await chooseCamera(user, camera.id);
    await user.click(screen.getByRole("button", { name: "Save chapter" }));

    const savedId = await metadata.options().save(details);
    metadata.options().onCompleted?.(details, savedId);
    metadata.options().onSaved(savedId, details);
    pending.resolve(undefined);
    await waitFor(() => {
      expect(gear.state.commit).toHaveBeenCalledOnce();
    });
    await gear.options().save({ chapterId: chapter.id, cameras: selection });
    gear.options().onCompleted?.({ chapterId: chapter.id, cameras: selection }, selection);
    gear.options().onSaved(selection, { chapterId: chapter.id, cameras: selection });

    expect(props.save).toHaveBeenCalledExactlyOnceWith(details);
    expect(client.saveChapterGear).toHaveBeenCalledExactlyOnceWith({ albumId: "album", chapterId: chapter.id, cameras: selection });
    expect(props.onSaved).toHaveBeenCalledExactlyOnceWith(receipt);
    expect(props.onBookSaved).toHaveBeenLastCalledWith({ details, gear: [] }, { details, gear: selection });
  });

  it("should share the editor authority with both saves", async () => {
    const readTestAuthority = () => 7;

    const { metadata, gear } = await renderPendingMetadata({ maybeAuthority: readTestAuthority });

    expect(metadata.options().maybeAuthority).toBe(readTestAuthority);
    expect(gear.options().maybeAuthority).toBe(readTestAuthority);
  });

  it.each([
    { saved: selection, matches: true },
    { saved: [], matches: false },
  ])("should match saved gear $saved as $matches", async ({ saved, matches }) => {
    const { gear } = await renderPendingMetadata();

    const matched = gear.options().matchesSaved(saved, { chapterId: chapter.id, cameras: selection });

    expect(matched).toBe(matches);
  });

  it.each([
    { gearDraft: "unchanged", arrangeGear: () => Promise.resolve() },
    { gearDraft: "changed", arrangeGear: (user: ReturnType<typeof userEvent.setup>) => chooseCamera(user, camera.id) },
  ])("should not start remaining gear with the $gearDraft draft after the editor is disposed", async ({ arrangeGear }) => {
    const { user, metadata, gear, pending, props, client, view } = await renderPendingMetadata();
    await arrangeGear(user);
    await user.click(screen.getByRole("button", { name: "Save chapter" }));
    const savedId = await metadata.options().save(details);
    metadata.options().onSaved(savedId, details);

    view.unmount();
    pending.resolve(undefined);
    await pending.promise;
    await Promise.resolve();

    expect(props.save).toHaveBeenCalledExactlyOnceWith(details);
    expect(gear.state.commit).not.toHaveBeenCalled();
    expect(client.saveChapterGear).not.toHaveBeenCalled();
    expect(props.onSaved).not.toHaveBeenCalled();
  });

  it("should block the remaining gear phase when authority changes during metadata confirmation", async () => {
    const [authority, setAuthority] = createSignal(1);
    const { user, metadata, gear, pending, props } = await renderPendingMetadata({ maybeAuthority: authority });
    await user.click(screen.getByRole("button", { name: "Save chapter" }));
    metadata.options().onSaved(chapter.id, details);

    setAuthority(2);
    pending.resolve(undefined);

    expect(
      await screen.findByText(
        "Chapter details are saved; gear remains unresolved. Editing access changed. Review the retained chapter before saving its remaining gear.",
      ),
    ).toBeInTheDocument();
    expect(gear.state.commit).not.toHaveBeenCalled();
    expect(props.onSaved).not.toHaveBeenCalled();
  });

  it("should keep unresolved metadata read-only", async () => {
    await renderUnresolvedMetadata();

    expect(screen.getByRole("button", { name: "Cancel" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Save chapter" })).toBeDisabled();
  });

  it("should ignore native cancellation while metadata is unresolved", async () => {
    const { props } = await renderUnresolvedMetadata();

    dispatchNativeCancel();

    expect(props.onClose).not.toHaveBeenCalled();
  });

  it("should route unresolved metadata reconciliation to the metadata save", async () => {
    const { user, metadata, gear } = await renderUnresolvedMetadata();

    await user.click(screen.getByRole("button", { name: "Read saved chapter" }));

    expect(metadata.state.reconcile).toHaveBeenCalledOnce();
    expect(gear.state.reconcile).not.toHaveBeenCalled();
  });

  it("should route unresolved gear reconciliation to the gear save", async () => {
    const user = userEvent.setup();
    const { metadata, gear, props } = buildChapterDialogFixture();
    await waitUntilSaveEnabled();
    gear.setRecovery("acknowledged");
    gear.setUnavailable("Read saved content before continuing.");

    await user.click(screen.getByRole("button", { name: "Read saved chapter" }));

    expect(gear.state.reconcile).toHaveBeenCalledOnce();
    expect(metadata.state.reconcile).not.toHaveBeenCalled();
    expect(props.onSaved).not.toHaveBeenCalled();
  });

  const identities = [
    { kind: "existing", chapter, maybeChapterId: chapter.id, action: "Save chapter" },
    { kind: "created", chapter: undefined, maybeChapterId: undefined, action: "Add chapter" },
  ];

  it.each(identities)("should acquire the saved $kind chapter identity", async (identity) => {
    const { metadata } = await renderIdentity(identity);

    const savedId = await metadata.options().read(details);

    expect(savedId).toBe(chapter.id);
  });

  it.each([
    { saved: chapter.id, matches: true },
    { saved: undefined, matches: false },
  ])("should match the saved chapter identity $saved as $matches", async ({ saved, matches }) => {
    const { metadata } = await renderIdentity(requireDefined(identities[0]));

    const matched = metadata.options().matchesSaved(saved, details);

    expect(matched).toBe(matches);
  });

  it.each(identities)("should report a confirmed $kind chapter on close without repeating metadata writes", async (identity) => {
    const { user, metadata, props } = await renderIdentity(identity);
    metadata.options().onSaved(chapter.id, details);

    await user.click(within(screen.getByRole("form", { name: "Chapter details" })).getByRole("button", { name: "Close" }));

    expect(props.onReconciled).toHaveBeenCalledExactlyOnceWith(chapter.id);
    expect(props.save).not.toHaveBeenCalled();
  });

  it("should preserve an acknowledged identity and report its absence instead of guessing another chapter", async () => {
    const built = buildChapterDialogFixture({ client: { readChapters: vi.fn().mockResolvedValue([]) } });
    await waitUntilSaveEnabled();
    built.metadata.setRecovery("acknowledged");

    const read = built.metadata.options().read(details);

    await expect(read).rejects.toEqual(new AlbumRequestError(404, "The saved chapter could not be found."));
    expect(built.props.save).not.toHaveBeenCalled();
  });

  const observed = { ...chapter, name: "Saved by another editor" };

  it("should not confirm uncertain metadata that differs from the saved chapter", async () => {
    const { metadata } = await renderObservedChapter();

    const savedId = await metadata.options().read(details);

    expect(savedId).toBeUndefined();
  });

  it("should record a later correction against the observed saved details", async () => {
    const { metadata, props } = await renderObservedChapter();
    await metadata.options().read(details);

    metadata.options().onCompleted?.(details, chapter.id);

    expect(props.onBookSaved).toHaveBeenCalledExactlyOnceWith({ details: { ...details, name: observed.name }, gear: [] }, { details, gear: [] });
  });

  it("should confirm an acknowledged identity regardless of saved details", async () => {
    const { metadata, props } = await renderObservedChapter();
    metadata.setRecovery("acknowledged");

    const savedId = await metadata.options().read(details);

    expect(savedId).toBe(chapter.id);
    expect(props.save).not.toHaveBeenCalled();
  });

  const body = {
    id: "body",
    code: "body",
    name: "Body",
    kind: "interchangeable_lens" as const,
    mount: "sony_e" as const,
    sensorFormat: "aps_c" as const,
  };
  const lens = { id: "lens", code: "lens", name: "Lens", mount: "sony_e" as const, coverage: "aps_c" as const };

  it("should validate selected gear before metadata", async () => {
    const { user, metadata } = await renderInterchangeable();
    await chooseCamera(user, body.id);

    await user.click(screen.getByRole("button", { name: "Save chapter" }));

    expect(screen.getByRole("alert")).toHaveTextContent("Choose at least one lens");
    expect(metadata.state.commit).not.toHaveBeenCalled();
  });

  it("should explain a rejected gear phase after saved metadata", async () => {
    const { gear } = await rejectGearPhase();

    gear.setError("Gear rejected.");

    expect(screen.getByRole("alert")).toHaveTextContent("Chapter details are saved; gear remains unresolved. Gear rejected.");
  });

  it("should close a rejected gear phase without another metadata write", async () => {
    const { user, gear, props, metadata } = await rejectGearPhase();
    gear.setError("Gear rejected.");

    await user.click(within(screen.getByRole("form", { name: "Chapter details" })).getByRole("button", { name: "Close" }));

    expect(props.save).toHaveBeenCalledExactlyOnceWith(details);
    expect(props.onSaved).toHaveBeenCalledExactlyOnceWith(receipt);
    expect(metadata.state.commit).toHaveBeenCalledOnce();
  });

  it("should record an unchanged source as a book edit", async () => {
    const { metadata, props } = buildChapterDialogFixture();
    await waitUntilSaveEnabled();
    const edited = { ...details, name: "Osaka" };

    metadata.options().onCompleted?.(edited, chapter.id);

    expect(props.onBookSaved).toHaveBeenCalledExactlyOnceWith({ details, gear: [] }, { details: edited, gear: [] });
  });

  it("should record a changed source as a history boundary", async () => {
    const { metadata, gear, props } = buildChapterDialogFixture();
    await waitUntilSaveEnabled();

    metadata.options().onCompleted?.({ ...details, sourceFolder: "/photos/Osaka" }, chapter.id);
    gear.options().onCompleted?.({ chapterId: chapter.id, cameras: selection }, selection);

    expect(props.onHistoryBoundary).toHaveBeenCalledExactlyOnceWith();
    expect(props.onBookSaved).not.toHaveBeenCalled();
  });

  it("should refuse to save before saved gear loads", async () => {
    const { metadata } = await renderFailedGearAcquisition();

    fireEvent.submit(screen.getByRole("form", { name: "Chapter details" }));

    expect(screen.getByRole("alert")).toHaveTextContent("Load saved chapter gear before saving.");
    expect(metadata.state.commit).not.toHaveBeenCalled();
  });

  it("should retain the metadata draft while retrying gear acquisition", async () => {
    const { user } = await renderFailedGearAcquisition();

    await user.click(screen.getByRole("button", { name: "Retry gear" }));

    await waitUntilSaveEnabled();
    expect(screen.getByRole("textbox", { name: "Location / name" })).toHaveValue("Retained location");
  });

  it("should read the catalog when management opens", async () => {
    const { client } = await openCatalogManagement();

    expect(screen.getByRole("dialog", { name: "Gear catalog" })).toBeInTheDocument();
    expect(client.readGearCatalog).toHaveBeenCalledTimes(2);
  });

  it("should refresh gear choices with managed catalog changes", async () => {
    const readGearCatalog = vi.fn().mockResolvedValueOnce(catalog).mockResolvedValue({ cameras: [], lenses: [] });

    await openCatalogManagement({ readGearCatalog });

    await waitFor(() => {
      expect(screen.queryByRole("combobox", { name: "Add camera" })).not.toBeInTheDocument();
    });
  });

  it("should return focus to the catalog opener", async () => {
    const { user, opener } = await openCatalogManagement();

    await user.click(within(screen.getByRole("dialog", { name: "Gear catalog" })).getByRole("button", { name: "Close" }));

    expect(opener).toHaveFocus();
  });

  it("should close the chapter editor on Cancel", async () => {
    const user = userEvent.setup();
    const { props } = buildChapterDialogFixture();
    await waitUntilSaveEnabled();

    await user.click(screen.getByRole("button", { name: "Cancel" }));

    expect(props.onClose).toHaveBeenCalledOnce();
  });

  it("should not save while initial gear is loading", () => {
    const { metadata } = renderPendingGearAcquisition();

    fireEvent.submit(screen.getByRole("form", { name: "Chapter details" }));

    expect(metadata.state.commit).not.toHaveBeenCalled();
  });

  it("should abort pending initial gear acquisition on disposal", () => {
    const { view, signal } = renderPendingGearAcquisition();

    view.unmount();

    expect(signal.aborted).toBe(true);
  });

  it.each([
    {
      outcome: "resolve",
      settle: (pending: ReturnType<typeof createDeferred<typeof catalog>>) => {
        pending.resolve(catalog);
      },
    },
    {
      outcome: "reject",
      settle: (pending: ReturnType<typeof createDeferred<typeof catalog>>) => {
        pending.reject(new Error("Offline after closing"));
      },
    },
  ])("should ignore a late $outcome of initial gear acquisition", async ({ settle }) => {
    const { view, pending, props } = renderPendingGearAcquisition();
    view.unmount();

    settle(pending);
    await pending.promise.catch(() => undefined);

    expect(view.container).toBeEmptyDOMElement();
    expect(props.onSaved).not.toHaveBeenCalled();
  });

  it("should present saved dates as day and month", async () => {
    const { first, last } = await renderYearCrossing();

    expect(first).toHaveValue("31/12");
    expect(last).toHaveValue("01/01");
  });

  it("should accept a typed day and month", async () => {
    const { user, last } = await renderYearCrossing();

    await user.clear(last);
    await user.type(last, "02/01");

    expect(last).toHaveValue("02/01");
  });

  it.each([
    { calendar: "Choose first day from calendar", day: "First day", value: "2026-01-01", message: "Choose dates within 2025.", kept: "31/12" },
    { calendar: "Choose last day from calendar", day: "Last day", value: "2025-12-31", message: "Choose dates within 2026.", kept: "01/01" },
  ])("should reject $value outside the fixed year from $calendar", async ({ calendar, day, value, message, kept }) => {
    await renderYearCrossing();

    fireEvent.input(screen.getByLabelText(calendar), { target: { value } });

    expect(screen.getByRole("alert")).toHaveTextContent(message);
    expect(screen.getByRole("textbox", { name: day })).toHaveValue(kept);
  });

  it("should open the native calendar by click, Enter and Space only", async () => {
    const { user, firstCalendar } = await renderYearCrossing();
    const showCalendarPicker = vi.fn();
    Object.defineProperty(firstCalendar, "showPicker", { configurable: true, value: showCalendarPicker });

    await user.click(firstCalendar);
    await user.keyboard("{Enter}[Space]{ArrowDown}");

    expect(showCalendarPicker).toHaveBeenCalledTimes(3);
  });

  it("should leave calendars to the browser without a native picker", async () => {
    const { user, lastCalendar, last } = await renderYearCrossing();

    await user.click(lastCalendar);

    expect(last).toHaveValue("01/01");
  });

  it("should reject cleared calendar dates", async () => {
    const { user, first, last, firstCalendar, lastCalendar, metadata } = await renderYearCrossing();
    fireEvent.input(firstCalendar, { target: { value: "" } });
    fireEvent.input(lastCalendar, { target: { value: "" } });

    await user.click(screen.getByRole("button", { name: "Save chapter" }));

    expect(first).toHaveValue("");
    expect(last).toHaveValue("");
    expect(screen.getByRole("alert")).toHaveTextContent("Enter valid calendar dates.");
    expect(metadata.state.commit).not.toHaveBeenCalled();
  });

  it("should mirror a calendar choice into the day field", async () => {
    const { first, firstCalendar } = await renderYearCrossing();

    fireEvent.input(firstCalendar, { target: { value: "2025-12-29" } });

    expect(first).toHaveValue("29/12");
  });

  it("should submit typed and calendar dates within their saved years", async () => {
    const { user, first, last, lastCalendar, metadata } = await renderYearCrossing();
    await user.clear(first);
    await user.type(first, "30/12");
    fireEvent.input(lastCalendar, { target: { value: "2026-01-02" } });

    await user.click(screen.getByRole("button", { name: "Save chapter" }));

    expect(last).toHaveValue("02/01");
    expect(metadata.state.begin).toHaveBeenCalledExactlyOnceWith({ ...details, start: "2025-12-30", end: "2026-01-02" });
  });

  const home = { kind: "home" as const, countries: ["jp"], sourceFolder: "/photos/MyHome" };

  it("should require an explicit chapter type for a new chapter without reading chapter gear", async () => {
    const { user, client } = await renderCreation();

    await user.click(screen.getByRole("button", { name: "Add chapter" }));

    expect(screen.getByRole("alert")).toHaveTextContent("Choose a chapter type.");
    expect(client.readChapterGear).not.toHaveBeenCalled();
  });

  it("should apply creation country defaults to a new vacation", async () => {
    const { user, kind } = await renderCreation();

    await user.selectOptions(kind, "vacation");

    expect(screen.getByRole("button", { name: "Remove Romania" })).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: "Location / name" })).toBeInTheDocument();
  });

  it("should submit Home metadata without vacation fields", async () => {
    const { user, kind, metadata } = await renderCreation();
    await describeHome(user, kind);

    await user.click(screen.getByRole("button", { name: "Add chapter" }));

    expect(metadata.state.begin).toHaveBeenCalledExactlyOnceWith(home);
  });

  it("should change an existing metadata draft on resubmission", async () => {
    const { user, kind, metadata } = await renderCreation();
    await describeHome(user, kind);
    metadata.setDraft({ original: home, edited: home });

    await user.click(screen.getByRole("button", { name: "Add chapter" }));

    expect(metadata.state.changeDraft).toHaveBeenCalledExactlyOnceWith(home);
    expect(metadata.state.begin).not.toHaveBeenCalled();
  });

  it("should ignore submission while saving is unavailable", async () => {
    const { user, kind, metadata } = await renderCreation();
    await describeHome(user, kind);
    metadata.setUnavailable("Saving content. Please wait.");

    fireEvent.submit(screen.getByRole("form", { name: "Chapter details" }));

    expect(metadata.state.commit).not.toHaveBeenCalled();
  });

  const gearDraft = { chapterId: chapter.id, cameras: selection };

  it("should reacquire book metadata for a new access generation", async () => {
    const { gear, client } = await renderAuthorityChange();

    const saved = await gear.options().read(gearDraft);

    expect(saved).toEqual([]);
    expect(client.readChapters).toHaveBeenCalledTimes(1);
    expect(client.readChapterGear).toHaveBeenCalledWith({ albumId: "album", chapterId: chapter.id }, expect.any(AbortSignal));
  });

  it("should record gear against reacquired book metadata", async () => {
    const { gear, props } = await renderAuthorityChange();
    await gear.options().read(gearDraft);

    gear.options().onCompleted?.(gearDraft, selection);

    expect(props.onBookSaved).toHaveBeenLastCalledWith({ details, gear: [] }, { details, gear: selection });
  });

  it("should fence a superseded metadata read", async () => {
    const { gear, client, setAuthority } = await renderAuthorityChange();
    const metadata = createDeferred<readonly (typeof chapter)[]>();
    vi.mocked(client.readChapters).mockReturnValueOnce(metadata.promise);
    const read = gear.options().read(gearDraft);
    await waitFor(() => {
      expect(client.readChapters).toHaveBeenCalledTimes(1);
    });

    setAuthority(3);
    metadata.resolve([chapter]);

    expect(await read).toEqual([]);
  });

  it("should reject a gear read when the chapter no longer exists", async () => {
    const { gear, client } = await renderAuthorityChange();
    vi.mocked(client.readChapters).mockResolvedValue([]);

    const read = gear.options().read(gearDraft);

    await expect(read).rejects.toBeInstanceOf(AlbumRequestError);
  });

  it("should not reacquire metadata within one access generation", async () => {
    const { gear, client } = await renderAuthorityChange();
    await gear.options().read(gearDraft);

    const saved = await gear.options().read({ chapterId: chapter.id, cameras: [] });

    expect(saved).toEqual([]);
    expect(client.readChapters).toHaveBeenCalledTimes(1);
  });

  it("should resume remaining gear only after confirmed metadata readback", async () => {
    const { user, metadata, gear, readback } = await renderUncertainMetadataWithChangedGear();
    await user.click(screen.getByRole("button", { name: "Read saved chapter" }));

    metadata.options().onSaved(chapter.id, details);
    metadata.setRecovery(undefined);
    readback.resolve(undefined);

    await waitFor(() => {
      expect(gear.state.commit).toHaveBeenCalledWith(false);
    });
    expect(gear.state.begin).toHaveBeenCalledExactlyOnceWith({ chapterId: chapter.id, cameras: selection });
  });

  it("should route later gear reconciliation to the gear save", async () => {
    const { user, gear, props } = await resumeRemainingGear();
    gear.setRecovery("acknowledged");

    await user.click(screen.getByRole("button", { name: "Read saved chapter" }));

    expect(gear.state.reconcile).toHaveBeenCalledOnce();
    expect(props.save).not.toHaveBeenCalled();
  });

  it("should change the retained gear draft without another metadata write", async () => {
    const { user, gear, metadata } = await resumeRemainingGear();
    gear.setDraft({ original: { chapterId: chapter.id, cameras: [] }, edited: { chapterId: chapter.id, cameras: selection } });

    await user.click(screen.getByRole("button", { name: "Save gear" }));

    await waitFor(() => {
      expect(gear.state.changeDraft).toHaveBeenCalledWith({ chapterId: chapter.id, cameras: selection });
    });
    expect(metadata.state.commit).not.toHaveBeenCalled();
  });

  it("should finish as reconciled once gear matches the saved selection", async () => {
    const { user, gear, props } = await resumeRemainingGear();
    gear.setDraft({ original: { chapterId: chapter.id, cameras: [] }, edited: { chapterId: chapter.id, cameras: selection } });
    await user.click(screen.getByRole("button", { name: "Remove Camera from chapter" }));

    await user.click(screen.getByRole("button", { name: "Save gear" }));

    await waitFor(() => {
      expect(props.onReconciled).toHaveBeenCalledExactlyOnceWith(chapter.id);
    });
  });

  function chooseCamera(user: ReturnType<typeof userEvent.setup>, id: string) {
    return user.selectOptions(screen.getByRole("combobox", { name: "Add camera" }), id);
  }

  function dispatchNativeCancel() {
    fireEvent(screen.getByRole("dialog"), new Event("cancel", { cancelable: true }));
  }

  async function renderPendingMetadata(props: Partial<Props> = {}) {
    const pending = createDeferred<undefined>();
    const built = buildChapterDialogFixture({ props });
    built.metadata.state.commit.mockReturnValue(pending.promise);
    await waitUntilSaveEnabled();
    return { ...built, pending, user: userEvent.setup() };
  }

  async function renderUnresolvedMetadata() {
    const built = buildChapterDialogFixture();
    await waitUntilSaveEnabled();
    built.metadata.setRecovery("uncertain");
    built.metadata.setUnavailable("Read saved content before continuing.");
    return { ...built, user: userEvent.setup() };
  }

  async function renderIdentity(identity: (typeof identities)[number]) {
    const built = buildChapterDialogFixture({
      props: {
        chapter: identity.chapter,
        resources: {
          albumId: "album",
          maybeChapterId: identity.maybeChapterId,
          client: buildAlbumClient({
            readGearCatalog: vi.fn().mockResolvedValue(catalog),
            readChapterGear: vi.fn().mockResolvedValue([]),
            readChapters: vi.fn().mockResolvedValue([chapter]),
          }),
        },
      },
    });
    await waitUntilSaveEnabled(identity.action);
    return { ...built, user: userEvent.setup() };
  }

  async function renderObservedChapter() {
    const built = buildChapterDialogFixture({ client: { readChapters: vi.fn().mockResolvedValue([observed]) } });
    await waitUntilSaveEnabled();
    return built;
  }

  async function renderInterchangeable() {
    const built = buildChapterDialogFixture({ client: { readGearCatalog: vi.fn().mockResolvedValue({ cameras: [body], lenses: [lens] }) } });
    await waitUntilSaveEnabled();
    return { ...built, user: userEvent.setup() };
  }

  async function rejectGearPhase() {
    const built = await renderInterchangeable();
    await chooseCamera(built.user, body.id);
    await built.user.selectOptions(screen.getByRole("combobox", { name: "Add lens for Body" }), lens.id);
    await built.user.click(screen.getByRole("button", { name: "Save chapter" }));
    const savedId = await built.metadata.options().save(details);
    built.metadata.options().onSaved(savedId, details);
    return built;
  }

  async function renderFailedGearAcquisition() {
    const readGearCatalog = vi.fn().mockRejectedValueOnce(new Error("Catalog offline")).mockResolvedValue(catalog);
    const built = buildChapterDialogFixture({ client: { readGearCatalog } });
    await screen.findByRole("alert");
    const user = userEvent.setup();
    await user.clear(screen.getByRole("textbox", { name: "Location / name" }));
    await user.type(screen.getByRole("textbox", { name: "Location / name" }), "Retained location");
    return { ...built, user };
  }

  async function openCatalogManagement(client: Partial<Props["resources"]["client"]> = {}) {
    const built = buildChapterDialogFixture({ client });
    await waitUntilSaveEnabled();
    const user = userEvent.setup();
    const opener = screen.getByRole("button", { name: "Manage catalog" });
    await user.click(opener);
    return { ...built, user, opener };
  }

  function renderPendingGearAcquisition() {
    const pending = createDeferred<typeof catalog>();
    const readGearCatalog = vi.fn<Props["resources"]["client"]["readGearCatalog"]>().mockReturnValue(pending.promise);
    const built = buildChapterDialogFixture({ client: { readGearCatalog } });
    return { ...built, pending, signal: requireDefined(readGearCatalog.mock.lastCall?.[0]) };
  }

  async function renderYearCrossing() {
    const built = buildChapterDialogFixture({ props: { chapter: { ...chapter, start: "2025-12-31", end: "2026-01-01" } } });
    await waitUntilSaveEnabled();
    return {
      ...built,
      user: userEvent.setup(),
      first: screen.getByRole("textbox", { name: "First day" }),
      last: screen.getByRole("textbox", { name: "Last day" }),
      firstCalendar: screen.getByLabelText("Choose first day from calendar"),
      lastCalendar: screen.getByLabelText("Choose last day from calendar"),
    };
  }

  async function renderCreation() {
    const client = buildAlbumClient({ readGearCatalog: vi.fn().mockResolvedValue(catalog), readChapters: vi.fn().mockResolvedValue([]) });
    const built = buildChapterDialogFixture({
      props: {
        chapter: undefined,
        homeAvailable: true,
        countries: [...countries, { id: "ro", name: "Romania", code: "RO" }],
        resources: { client, albumId: "album", maybeChapterId: undefined },
      },
    });
    await waitUntilSaveEnabled("Add chapter");
    return { ...built, client, user: userEvent.setup(), kind: screen.getByRole("combobox", { name: "Chapter type" }) };
  }

  async function describeHome(user: ReturnType<typeof userEvent.setup>, kind: HTMLElement) {
    await user.selectOptions(kind, "vacation");
    await user.selectOptions(kind, "");
    await user.selectOptions(kind, "home");
    await user.click(screen.getByRole("button", { name: "Remove Romania" }));
    await user.click(screen.getByRole("combobox", { name: "Search countries" }));
    await user.click(screen.getByRole("option", { name: /Japan/ }));
    await user.clear(screen.getByRole("textbox", { name: "Photo folder" }));
    await user.type(screen.getByRole("textbox", { name: "Photo folder" }), "/photos/MyHome");
  }

  async function renderAuthorityChange() {
    const [authority, setAuthority] = createSignal(1);
    const built = buildChapterDialogFixture({ props: { maybeAuthority: authority } });
    await waitUntilSaveEnabled();
    setAuthority(2);
    return { ...built, setAuthority };
  }

  async function renderUncertainMetadataWithChangedGear() {
    const readback = createDeferred<undefined>();
    const built = buildChapterDialogFixture();
    await waitUntilSaveEnabled();
    const user = userEvent.setup();
    await chooseCamera(user, camera.id);
    built.metadata.setRecovery("uncertain");
    built.metadata.state.reconcile.mockReturnValue(readback.promise);
    return { ...built, readback, user };
  }

  async function resumeRemainingGear() {
    const built = await renderUncertainMetadataWithChangedGear();
    await built.user.click(screen.getByRole("button", { name: "Read saved chapter" }));
    built.metadata.options().onSaved(chapter.id, details);
    built.metadata.setRecovery(undefined);
    built.readback.resolve(undefined);
    await waitFor(() => {
      expect(built.gear.state.commit).toHaveBeenCalledOnce();
    });
    return built;
  }
});

function buildChapterDialogFixture(overrides: { props?: Partial<Props>; client?: Partial<Props["resources"]["client"]> } = {}) {
  const metadata = buildSaveState<ChapterDetails>();
  const gear = buildSaveState<GearDraft>();
  let metadataOptions: MetadataOptions | undefined;
  let gearOptions: GearOptions | undefined;
  createSaveSession.mockImplementationOnce((options: GearOptions) => {
    gearOptions = options;
    return gear.state;
  });
  createSaveSession.mockImplementationOnce((options: MetadataOptions) => {
    metadataOptions = options;
    return metadata.state;
  });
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
    metadata: { ...metadata, options: () => requireDefined(metadataOptions) },
    gear: { ...gear, options: () => requireDefined(gearOptions) },
  };
}

function buildSaveState<T>() {
  const [draft, setDraft] = createSignal<{ original: T; edited: T }>();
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
    changeDraft: vi.fn<(value: T) => void>(),
    cancel: vi.fn(),
    commit: vi.fn<(reviewed?: boolean) => Promise<void>>().mockResolvedValue(undefined),
    reconcile: vi.fn<() => Promise<void>>().mockResolvedValue(undefined),
  } satisfies ContentSave<T>;
  return { state, setDraft, setPending, setRecovery, setError, setUnavailable };
}

async function waitUntilSaveEnabled(name = "Save chapter") {
  await waitFor(() => expect(screen.getByRole("button", { name })).toBeEnabled());
}

function requireDefined<T>(value: T | undefined): T {
  if (value === undefined) throw new Error("Expected arranged chapter collaborator");
  return value;
}

function createDeferred<T>() {
  let resolve!: (value: T | PromiseLike<T>) => void;
  let reject!: (cause: Error) => void;
  const promise = new Promise<T>((complete, fail) => {
    resolve = complete;
    reject = fail;
  });
  return { promise, resolve, reject };
}
