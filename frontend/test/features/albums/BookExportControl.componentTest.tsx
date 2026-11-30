import { fireEvent, render, screen, waitFor } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { Blob as DownloadBlob } from "node:buffer";
import { afterEach, describe, expect, it, vi } from "vitest";
import { BookExportControl } from "../../../src/features/albums/workspace/BookExportControl";
import { BookExportBlocked, type BookDownload } from "../../../src/features/albums/model/BookExport";
import { createSignal, untrack } from "solid-js";

describe("saved-book InDesign export", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it("should explain unavailable export without acquiring or saving content", () => {
    const exportBook = vi.fn();
    render(() => <BookExportControl album="book" year={2025} client={{ exportBook }} unavailable="Wait for the saved edit." />);

    expect(screen.getByRole("button", { name: "Export for InDesign" })).toBeDisabled();
    expect(screen.getByRole("button")).toHaveAccessibleDescription(/Wait for the saved edit/);
    expect(screen.getByRole("button")).toHaveAttribute("title", "Wait for the saved edit.");
    expect(exportBook).not.toHaveBeenCalled();
    expect(screen.queryByText("Exports saved content only; unsaved drafts stay in the editor.")).not.toBeInTheDocument();
  });

  it("should mark a pending export busy and ignore another activation", async () => {
    const user = userEvent.setup();
    const { exportBook } = createPendingExport();
    render(() => <BookExportControl album="book" year={2025} client={{ exportBook }} unavailable={undefined} />);

    await user.click(screen.getByRole("button"));
    await user.click(screen.getByRole("button"));

    expect(exportBook).toHaveBeenCalledOnce();
    expect(screen.getByRole("button")).toBeDisabled();
    expect(screen.getByRole("button")).toHaveAttribute("aria-busy", "true");
    expect(screen.queryByRole("img", { name: "Export in progress" })).not.toBeInTheDocument();
    expect(screen.getByText("Id")).toBeInTheDocument();
    expect(screen.getByRole("status")).toHaveTextContent("Validating saved book and preparing export.");
  });

  it("should download one JSON for interior and cover once export completes", async () => {
    const user = userEvent.setup();
    const { exportBook, finish } = createPendingExport();
    const { createObjectURL, revokeObjectURL, click } = stubDownload();
    render(() => <BookExportControl album="book" year={2025} client={{ exportBook }} unavailable={undefined} />);
    await user.click(screen.getByRole("button"));

    finish({ content: '{"formatVersion":1,"interior":{},"cover":{}}', warnings: [] });

    await waitFor(() => expect(screen.getByRole("button")).toBeEnabled());
    expect(screen.getByRole("button")).toHaveAttribute("aria-busy", "false");
    expect(screen.queryByRole("img", { name: "Export in progress" })).not.toBeInTheDocument();
    expect(screen.getByText("Id")).toBeInTheDocument();
    expect(exportBook).toHaveBeenCalledExactlyOnceWith("book");
    expect(createObjectURL).toHaveBeenCalledExactlyOnceWith(expect.any(Blob));
    expect(click).toHaveBeenCalledOnce();
    expect(click.mock.instances[0]).toHaveAttribute("download", "album-2025-indesign.json");
    expect(revokeObjectURL).toHaveBeenCalledExactlyOnceWith("blob:book");
    expect(screen.getByRole("status")).toHaveTextContent("same JSON for the interior and cover");
  });

  it("should leave focus in place when a pointer activation does not focus export", async () => {
    const { exportBook, finish } = createPendingExport();
    stubDownload();
    render(() => <BookExportControl album="book" year={2025} client={{ exportBook }} unavailable={undefined} />);
    fireEvent.click(screen.getByRole("button"));

    finish({ content: "{}", warnings: [] });

    await waitFor(() => expect(screen.getByRole("button")).toBeEnabled());
    expect(document.body).toHaveFocus();
  });

  it("should display scoped blocking issues and allow retry", async () => {
    const user = userEvent.setup();
    renderBlockedThenFailing();

    await user.click(screen.getByRole("button"));

    expect(await screen.findByText("Cannot export: Coast: chapter description is empty.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Export for InDesign" })).toBeEnabled();
  });

  it("should retry saved acquisition and replace blocking issues with the failure", async () => {
    const user = userEvent.setup();
    const exportBook = renderBlockedThenFailing();
    await user.click(screen.getByRole("button"));
    await screen.findByText("Cannot export: Coast: chapter description is empty.");

    await user.click(screen.getByRole("button", { name: "Export for InDesign" }));

    expect(await screen.findByText("The request could not be completed. Please try again.")).toBeInTheDocument();
    expect(exportBook).toHaveBeenNthCalledWith(1, "book");
    expect(exportBook).toHaveBeenNthCalledWith(2, "book");
    expect(screen.queryByText("Cannot export: Coast: chapter description is empty.")).not.toBeInTheDocument();
  });

  const printWarnings = [
    {
      code: "low_resolution",
      severity: "warning" as const,
      target: { kind: "slot", spread: "opening", slot: "portrait" },
      message: "Hội An - spread 12, photo 2: IMG_4321.jpg is 242 DPI (recommended 300 DPI).",
    },
    {
      code: "low_resolution",
      severity: "warning" as const,
      target: { kind: "slot", spread: "opening", slot: "other" },
      message: "Second photograph is 200 DPI.",
    },
  ];

  it("should move keyboard focus to the validation status", async () => {
    const user = userEvent.setup();
    const { button } = renderWithFeedbackMount();

    await user.click(button);

    expect(screen.getByRole("status")).toHaveFocus();
  });

  it("should report nonblocking print warnings in the feedback mount and await confirmation", async () => {
    const user = userEvent.setup();
    const { button, finish, createObjectURL, feedbackMount } = renderWithFeedbackMount();
    await user.click(button);

    finish({ content: "{}", warnings: printWarnings });

    expect(await screen.findAllByRole("link", { name: "Photo frame" })).toHaveLength(2);
    expect(feedbackMount()?.contains(screen.getByRole("status"))).toBe(true);
    expect(screen.getByRole("status")).toHaveTextContent("Low-resolution photos: Photo frame,");
    expect(screen.queryByText(/opening.*portrait/)).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Confirm export" })).toHaveFocus();
    expect(createObjectURL).not.toHaveBeenCalled();
  });

  it("should dismiss print warnings and restore focus to export", async () => {
    const user = userEvent.setup();
    const { button, finish } = renderWithFeedbackMount();
    await user.click(button);
    finish({ content: "{}", warnings: printWarnings });
    await screen.findAllByRole("link", { name: "Photo frame" });

    await user.click(screen.getByRole("button", { name: "Dismiss export warnings" }));

    expect(screen.queryByText(/Low-resolution photos:/)).not.toBeInTheDocument();
    expect(button).toHaveFocus();
  });

  it.each([
    {
      outcome: "success",
      settle: (finish: (download: BookDownload) => void) => {
        finish({ content: "{}", warnings: [] });
      },
    },
    {
      outcome: "failure",
      settle: (_finish: (download: BookDownload) => void, reject: (failure: Error) => void) => {
        reject(new Error("Late failure"));
      },
    },
  ])("should ignore late $outcome after leaving the album", async ({ settle }) => {
    const user = userEvent.setup();
    let finish!: (download: BookDownload) => void;
    let reject!: (failure: Error) => void;
    const exportBook = vi.fn().mockReturnValue(
      new Promise<BookDownload>((resolve, fail) => {
        finish = resolve;
        reject = fail;
      }),
    );
    const createObjectURL = vi.spyOn(URL, "createObjectURL");
    const { unmount } = render(() => <BookExportControl album="book" year={2025} client={{ exportBook }} unavailable={undefined} />);
    await user.click(screen.getByRole("button"));

    unmount();
    settle(finish, reject);
    await Promise.resolve();

    expect(createObjectURL).not.toHaveBeenCalled();
  });

  const lowResolution = [
    {
      code: "low_resolution",
      severity: "warning" as const,
      target: { kind: "slot", spread: "opening", slot: "portrait" },
      message: "one.jpg is 242 DPI (recommended 300 DPI).",
    },
  ];

  it("should require low-resolution confirmation before downloading", async () => {
    const { user, button, click, createObjectURL } = renderConfirmableExport();

    await user.click(button);

    expect(await screen.findByRole("button", { name: "Confirm export" })).toBeInTheDocument();
    expect(screen.queryByText("Continue with export?")).not.toBeInTheDocument();
    expect(screen.getByText("|")).toBeVisible();
    expect(click).not.toHaveBeenCalled();
    expect(createObjectURL).not.toHaveBeenCalled();
  });

  it("should revalidate once after confirmation and ignore another activation", async () => {
    const { user, button, exportBook } = renderConfirmableExport();
    await user.click(button);

    await user.click(await screen.findByRole("button", { name: "Confirm export" }));
    await user.click(button);

    expect(button).toBeDisabled();
    expect(screen.getByText("Id")).toBeInTheDocument();
    expect(exportBook).toHaveBeenCalledTimes(2);
  });

  it("should download only the fresh saved book after confirmation", async () => {
    const { click, createObjectURL } = await confirmFreshExport();

    const download = createObjectURL.mock.calls[0]?.[0] as Blob;

    expect({ clicks: click.mock.calls.length, text: await download.text(), type: download.type }).toEqual({
      clicks: 1,
      text: '{"saved":"fresh after reviewing photographs"}',
      type: "application/json",
    });
  });

  it("should revoke the downloaded book address after confirmation", async () => {
    const { revokeObjectURL } = await confirmFreshExport();

    const revoked = revokeObjectURL.mock.calls;

    expect(revoked).toEqual([["blob:fresh-book"]]);
  });

  it("should clear the confirmation and warnings after a confirmed export", async () => {
    const { onDismiss } = await confirmFreshExport();

    const remaining = [
      screen.queryByRole("button", { name: "Confirm export" }),
      screen.queryByText(/Low-resolution photos:/),
      screen.queryByRole("button", { name: "Dismiss export warnings" }),
      screen.queryByText(/Saved book exported/),
    ];

    expect({ remaining, dismissals: onDismiss.mock.calls.length }).toEqual({ remaining: [null, null, null, null], dismissals: 1 });
  });

  it("should return focus to export after a confirmed export", async () => {
    const { button } = await confirmFreshExport();

    const focused = document.activeElement;

    expect(focused).toBe(button);
  });

  it("should present composition notices as warnings", async () => {
    await renderWarningLink();

    expect(screen.getByText(/Warning:/)).toHaveTextContent("Warning: Check the saved composition.");
  });

  it.each(["Alt", "Control", "Meta", "Shift"])("should preserve a native %s-modified link click", async (key) => {
    const { user, navigate, link } = await renderWarningLink();

    await user.keyboard(`{${key}>}`);
    await user.click(link);
    await user.keyboard(`{/${key}}`);

    expect(navigate).not.toHaveBeenCalled();
  });

  it("should preserve a native auxiliary-button link click", async () => {
    const { navigate, link } = await renderWarningLink();

    fireEvent.click(link, { button: 1 });

    expect(navigate).not.toHaveBeenCalled();
  });

  it("should navigate a normal link activation", async () => {
    const { user, navigate, link } = await renderWarningLink();

    await user.click(link);

    expect(navigate).toHaveBeenCalledOnce();
  });

  function createPendingExport() {
    let finish!: (download: BookDownload) => void;
    const exportBook = vi.fn().mockReturnValue(
      new Promise<BookDownload>((resolve) => {
        finish = resolve;
      }),
    );
    return {
      exportBook,
      finish: (download: BookDownload) => {
        finish(download);
      },
    };
  }

  function stubDownload() {
    const createObjectURL = vi.fn().mockReturnValue("blob:book");
    const revokeObjectURL = vi.fn();
    class DownloadURL extends URL {
      static override createObjectURL = createObjectURL;
      static override revokeObjectURL = revokeObjectURL;
    }
    vi.stubGlobal("URL", DownloadURL);
    const click = vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => undefined);
    return { createObjectURL, revokeObjectURL, click };
  }

  function renderBlockedThenFailing() {
    const exportBook = vi
      .fn()
      .mockRejectedValueOnce(
        new BookExportBlocked([
          {
            code: "empty_description",
            severity: "blocking",
            target: { kind: "chapter", chapter: "coast" },
            message: "Coast: chapter description is empty.",
          },
        ]),
      )
      .mockRejectedValueOnce(new Error("Source unavailable"));
    render(() => <BookExportControl album="book" year={2025} client={{ exportBook }} unavailable={undefined} />);
    return exportBook;
  }

  function renderWithFeedbackMount() {
    const { exportBook, finish } = createPendingExport();
    const createObjectURL = vi.spyOn(URL, "createObjectURL").mockReturnValue("blob:book");
    vi.spyOn(URL, "revokeObjectURL").mockImplementation(() => undefined);
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => undefined);
    const [feedbackMount, setFeedbackMount] = createSignal<HTMLDivElement>();
    const buildIssueLink = vi.fn().mockReturnValue({ label: "Photo frame", href: "#", navigate: vi.fn() });
    render(() => (
      <>
        <div ref={setFeedbackMount} />
        <BookExportControl
          album="book"
          year={2025}
          client={{ exportBook }}
          unavailable={undefined}
          feedbackMount={feedbackMount()}
          buildIssueLink={buildIssueLink}
        />
      </>
    ));
    return { finish, createObjectURL, feedbackMount: () => untrack(feedbackMount), button: screen.getByRole("button") };
  }

  function renderConfirmableExport() {
    vi.stubGlobal("Blob", DownloadBlob);
    const onDismiss = vi.fn();
    let finish!: (download: BookDownload) => void;
    const exportBook = vi
      .fn()
      .mockResolvedValueOnce({ content: '{"saved":"before review"}', warnings: lowResolution })
      .mockReturnValueOnce(
        new Promise<BookDownload>((resolve) => {
          finish = resolve;
        }),
      );
    const createObjectURL = vi.spyOn(URL, "createObjectURL").mockReturnValue("blob:fresh-book");
    const revokeObjectURL = vi.spyOn(URL, "revokeObjectURL").mockImplementation(() => undefined);
    const click = vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => undefined);
    render(() => <BookExportControl album="book" year={2025} client={{ exportBook }} unavailable={undefined} onDismiss={onDismiss} />);
    return {
      exportBook,
      onDismiss,
      createObjectURL,
      revokeObjectURL,
      click,
      finish: (download: BookDownload) => {
        finish(download);
      },
      button: screen.getByRole("button", { name: "Export for InDesign" }),
      user: userEvent.setup(),
    };
  }

  async function confirmFreshExport() {
    const refs = renderConfirmableExport();
    await refs.user.click(refs.button);
    await refs.user.click(await screen.findByRole("button", { name: "Confirm export" }));
    refs.finish({ content: '{"saved":"fresh after reviewing photographs"}', warnings: lowResolution });
    await waitFor(() => {
      expect(refs.button).toBeEnabled();
    });
    return refs;
  }

  async function renderWarningLink() {
    const user = userEvent.setup();
    const navigate = vi.fn();
    const exportBook = vi
      .fn()
      .mockRejectedValue(
        new BookExportBlocked([
          { code: "composition_notice", severity: "warning", target: { kind: "album" }, message: "Check the saved composition." },
        ]),
      );
    render(() => (
      <BookExportControl
        album="book"
        year={2025}
        client={{ exportBook }}
        unavailable={undefined}
        buildIssueLink={() => ({ label: "Album", href: "#", navigate })}
      />
    ));
    await user.click(screen.getByRole("button", { name: "Export for InDesign" }));
    return { user, navigate, link: await screen.findByRole("link", { name: "Check the saved composition." }) };
  }
});
