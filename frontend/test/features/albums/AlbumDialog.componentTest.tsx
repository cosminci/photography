import { cleanup, fireEvent, render, screen, waitFor } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { AlbumDialog } from "../../../src/features/albums/dialog/AlbumDialog";
import { AcknowledgedWriteError } from "../../../src/features/albums/model/Album";
import { RejectedWriteError } from "../../../src/shared/HttpRequestError";
import { buildAlbumClient } from "./AlbumClientStub";

describe("AlbumDialog", () => {
  const album = { id: "album", year: 2026, title: "Journey", createdAt: "2026-10-24T12:00:00Z" };
  const finishAnimation = vi.fn<() => Promise<void>>();
  const nativeMethods = Object.fromEntries(
    ["showModal", "close", "getAnimations"].map((name) => [name, Object.getOwnPropertyDescriptor(HTMLDialogElement.prototype, name)]),
  );

  beforeEach(() => {
    vi.spyOn(Date.prototype, "getFullYear").mockReturnValue(2026);
    finishAnimation.mockClear().mockResolvedValue(undefined);
    HTMLDialogElement.prototype.showModal = function () {
      this.setAttribute("open", "");
    };
    HTMLDialogElement.prototype.close = function () {
      this.removeAttribute("open");
    };
    Object.defineProperty(HTMLDialogElement.prototype, "getAnimations", { configurable: true, value: () => [{ finished: finishAnimation() }] });
  });
  afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
    for (const [name, descriptor] of Object.entries(nativeMethods)) {
      if (descriptor === undefined) Reflect.deleteProperty(HTMLDialogElement.prototype, name);
      else Object.defineProperty(HTMLDialogElement.prototype, name, descriptor);
    }
  });

  it("should start focused on the browser year", () => {
    const { input } = renderDialog({});

    expect(input).toHaveValue("2026");
    expect(input).toHaveFocus();
  });

  it("should retain an invalid year with feedback and not create", async () => {
    const create = vi.fn();
    const { user, input } = renderDialog({ create });

    await enterYear(user, input, "   {Enter}");

    expect(screen.getByRole("alert")).toHaveTextContent("Choose a year from 1900 to 2100.");
    expect(input).toHaveValue("   ");
    expect(create).not.toHaveBeenCalled();
  });

  it("should clear year feedback once the year changes", async () => {
    const { user, input } = renderDialog({});
    await enterYear(user, input, "   {Enter}");

    await enterYear(user, input, " 2040 ");

    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("should create the corrected year, publish and close", async () => {
    const create = vi.fn().mockResolvedValue({ ...album, year: 2040 });
    const { user, input, close, onSaved } = renderDialog({ create });
    await enterYear(user, input, "   {Enter}");

    await enterYear(user, input, " 2040 {Enter}");

    await waitFor(() => {
      expect(close).toHaveBeenCalledOnce();
    });
    expect(create).toHaveBeenCalledExactlyOnceWith(2040);
    expect(onSaved).toHaveBeenCalledOnce();
  });

  it("should retain a duplicate year with readable feedback", async () => {
    const { user, input, close } = renderDialog({ create: duplicateThen({ ...album, year: 2040 }) });

    await user.click(screen.getByRole("button", { name: "Create" }));

    expect(await screen.findByRole("alert")).toHaveTextContent("An album already exists for that year");
    expect(input).toHaveValue("2026");
    expect(close).not.toHaveBeenCalled();
  });

  it("should create a corrected year after a duplicate", async () => {
    const create = duplicateThen({ ...album, year: 2040 });
    const { user, input, close } = renderDialog({ create });
    await user.click(screen.getByRole("button", { name: "Create" }));
    await screen.findByRole("alert");

    await enterYear(user, input, "2040{Enter}");

    await waitFor(() => {
      expect(close).toHaveBeenCalledOnce();
    });
    expect(create.mock.calls).toEqual([[2026], [2040]]);
  });

  it("should protect a pending creation from dismissal", async () => {
    const { user } = renderPendingCreation();

    await user.click(screen.getByRole("button", { name: "Create" }));

    expect(screen.getByRole("button", { name: "Cancel" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Create" })).toHaveAccessibleDescription("Saving content. Please wait.");
  });

  it("should ignore another submission while creation is pending", async () => {
    const { user, create } = renderPendingCreation();
    await user.click(screen.getByRole("button", { name: "Create" }));

    fireEvent.submit(screen.getByRole("form", { name: "Album details" }));

    expect(create).toHaveBeenCalledOnce();
  });

  it("should ignore native cancellation while creation is pending", async () => {
    const { user, close } = renderPendingCreation();
    await user.click(screen.getByRole("button", { name: "Create" }));

    fireEvent(screen.getByRole("dialog"), new Event("cancel", { cancelable: true }));

    expect(close).not.toHaveBeenCalled();
  });

  it("should retain a year rejected after pending creation", async () => {
    const { user, reject, onSaved } = renderPendingCreation();
    await user.click(screen.getByRole("button", { name: "Create" }));

    reject(new RejectedWriteError(400, "An album already exists for that year"));

    expect(await screen.findByRole("alert")).toHaveTextContent("already exists");
    expect(onSaved).not.toHaveBeenCalled();
  });

  it("should retry a year rejected after pending creation", async () => {
    const { user, reject, create, close, onSaved } = renderPendingCreation();
    await user.click(screen.getByRole("button", { name: "Create" }));
    reject(new RejectedWriteError(400, "An album already exists for that year"));
    await screen.findByRole("alert");

    await user.click(screen.getByRole("button", { name: "Create" }));

    await waitFor(() => {
      expect(close).toHaveBeenCalledOnce();
    });
    expect(create.mock.calls).toEqual([[2026], [2026]]);
    expect(onSaved).toHaveBeenCalledOnce();
  });

  const unconfirmedCreations = [
    { outcome: "acknowledged", failure: new AcknowledgedWriteError("Unreadable saved response"), manualReads: 0 },
    { outcome: "uncertain", failure: new Error("Lost response"), manualReads: 1 },
  ];

  it.each(unconfirmedCreations)(
    "should explain a failed catalog read after an $outcome creation and block another write",
    async ({ failure, manualReads }) => {
      await reachFailedCatalogRead(failure, manualReads);

      await waitFor(() => expect(screen.getByRole("alert")).toHaveTextContent("Saved content could not be read"));
      expect(screen.getByRole("button", { name: "Create" })).toBeDisabled();
    },
  );

  it.each(unconfirmedCreations)(
    "should recover an $outcome creation with catalog reads and never repeat the write",
    async ({ failure, manualReads }) => {
      const { user, close, create, list } = await reachFailedCatalogRead(failure, manualReads);
      await waitFor(() => expect(screen.getByRole("alert")).toHaveTextContent("Saved content could not be read"));

      await user.click(screen.getByRole("button", { name: "Read saved album" }));

      await waitFor(() => {
        expect(close).toHaveBeenCalledOnce();
      });
      expect(create).toHaveBeenCalledExactlyOnceWith(2026);
      expect(list.mock.calls).toEqual([[1], [1]]);
    },
  );

  it("should search all saved catalog pages before allowing another creation", async () => {
    const create = vi.fn().mockRejectedValue(new Error("Lost response"));
    const list = vi
      .fn()
      .mockResolvedValueOnce({ albums: [], page: 1, totalPages: 2 })
      .mockResolvedValueOnce({ albums: [album], page: 2, totalPages: 2 });
    const { user, close } = renderDialog({ create, list }, vi.fn());
    await user.click(screen.getByRole("button", { name: "Create" }));

    await user.click(await screen.findByRole("button", { name: "Read saved album" }));

    await waitFor(() => {
      expect(close).toHaveBeenCalledOnce();
    });
    expect(list.mock.calls).toEqual([[1], [2]]);
    expect(create).toHaveBeenCalledOnce();
  });

  it("should retain an acknowledged creation when the saved album is missing", async () => {
    const { user, input } = renderMissingAcknowledged();

    await user.click(screen.getByRole("button", { name: "Create" }));

    await waitFor(() => {
      expect(screen.getByRole("alert")).toHaveTextContent("The saved album could not be found.");
    });
    expect(screen.getByRole("button", { name: "Create" })).toBeDisabled();
    expect(input).toBeDisabled();
  });

  it("should retry only catalog reads for a missing acknowledged album", async () => {
    const { user, close, create, list } = renderMissingAcknowledged();
    await user.click(screen.getByRole("button", { name: "Create" }));
    await waitFor(() => {
      expect(screen.getByRole("alert")).toHaveTextContent("The saved album could not be found.");
    });

    await user.click(screen.getByRole("button", { name: "Read saved album" }));

    await waitFor(() => {
      expect(close).toHaveBeenCalledOnce();
    });
    expect(create).toHaveBeenCalledOnce();
    expect(list.mock.calls).toEqual([[1], [1]]);
  });

  it("should not publish or close a disposed dialog after creation finishes", async () => {
    const { pending, finish } = createDeferred();
    const create = vi.fn().mockReturnValue(pending.then(() => album));
    const { user, view, close, onSaved } = renderDialog({ create });
    await user.click(screen.getByRole("button", { name: "Create" }));

    view.unmount();
    finish();
    await settle(pending);

    expect(create).toHaveBeenCalledOnce();
    expect(onSaved).not.toHaveBeenCalled();
    expect(close).not.toHaveBeenCalled();
  });

  it.each([
    {
      outcome: "saved",
      complete: (publication: ReturnType<typeof createDeferred>) => {
        publication.finish();
      },
    },
    {
      outcome: "failed",
      complete: (publication: ReturnType<typeof createDeferred>) => {
        publication.fail(new Error("Offline"));
      },
    },
  ])("should not close a disposed dialog after publication finishes as $outcome", async ({ complete }) => {
    const publication = createDeferred();
    const { pending } = publication;
    const { user, view, close, onSaved } = renderDialog({ create: vi.fn().mockResolvedValue(album) }, vi.fn().mockReturnValue(pending));
    await user.click(screen.getByRole("button", { name: "Create" }));
    await waitFor(() => {
      expect(onSaved).toHaveBeenCalledOnce();
    });

    view.unmount();
    complete(publication);
    await settle(pending);

    expect(close).not.toHaveBeenCalled();
  });

  it("should not close a disposed dialog after its closing animation finishes", async () => {
    const { pending, finish } = createDeferred();
    finishAnimation.mockReturnValueOnce(pending);
    const { user, view, close, onSaved } = renderDialog({ create: vi.fn().mockResolvedValue(album) });
    await user.click(screen.getByRole("button", { name: "Create" }));
    await waitFor(() => {
      expect(finishAnimation).toHaveBeenCalledOnce();
    });

    view.unmount();
    finish();
    await settle(pending);

    expect(onSaved).toHaveBeenCalledOnce();
    expect(close).not.toHaveBeenCalled();
  });

  it("should allow correcting an uncertain creation only after the saved catalog confirms its absence", async () => {
    const create = vi
      .fn()
      .mockRejectedValueOnce(new Error("Lost response"))
      .mockResolvedValueOnce({ ...album, year: 2040 });
    const list = vi.fn().mockResolvedValue({ albums: [], page: 1, totalPages: 0 });
    const { user, input, close } = renderDialog({ create, list }, vi.fn());
    await user.click(screen.getByRole("button", { name: "Create" }));
    await user.click(await screen.findByRole("button", { name: "Read saved album" }));
    await waitFor(() => expect(screen.getByRole("button", { name: "Create" })).toBeEnabled());

    await enterYear(user, input, "2040");
    await user.click(screen.getByRole("button", { name: "Create" }));

    await waitFor(() => {
      expect(close).toHaveBeenCalledOnce();
    });
    expect(create.mock.calls).toEqual([[2026], [2040]]);
    expect(list).toHaveBeenCalledExactlyOnceWith(1);
  });

  it("should retry catalog publication without creating the acknowledged album again", async () => {
    const create = vi.fn().mockResolvedValue(album);
    const onSaved = vi.fn().mockRejectedValueOnce(new Error("Offline")).mockResolvedValueOnce(undefined);
    const { user, close } = renderDialog({ create }, onSaved);
    await user.click(screen.getByRole("button", { name: "Create" }));
    await screen.findByRole("alert");

    await user.click(screen.getByRole("button", { name: "Refresh albums" }));

    await waitFor(() => {
      expect(close).toHaveBeenCalledOnce();
    });
    expect(create).toHaveBeenCalledOnce();
    expect(onSaved).toHaveBeenCalledTimes(2);
  });

  it("should announce closing while the closing animation runs", async () => {
    finishAnimation.mockReturnValueOnce(new Promise(() => undefined));
    const { user } = renderDialog({});

    await user.click(screen.getByRole("button", { name: "Close" }));

    expect(screen.getByRole("status")).toHaveTextContent("Closing album dialog.");
  });

  it.each(["Close", "Cancel"])("should finish %s dismissal without creating", async (dismissal) => {
    const create = vi.fn();
    const { user, close } = renderDialog({ create });

    await user.click(screen.getByRole("button", { name: dismissal }));

    await waitFor(() => {
      expect(close).toHaveBeenCalledOnce();
    });
    expect(create).not.toHaveBeenCalled();
  });

  it("should finish native dismissal even when animation cancellation rejects", async () => {
    finishAnimation.mockRejectedValueOnce(new DOMException("Animation cancelled", "AbortError"));
    const create = vi.fn();
    const { close } = renderDialog({ create });

    fireEvent(screen.getByRole("dialog"), new Event("cancel", { cancelable: true }));

    await waitFor(() => {
      expect(close).toHaveBeenCalledOnce();
    });
    expect(create).not.toHaveBeenCalled();
  });

  it("should restore focus once the dialog is disposed", () => {
    const { view, returnFocus } = renderDialog({});

    view.unmount();

    expect(returnFocus).toHaveBeenCalledOnce();
  });

  function renderDialog(client: Parameters<typeof buildAlbumClient>[0], onSaved = vi.fn().mockResolvedValue(undefined)) {
    const close = vi.fn();
    const returnFocus = vi.fn();
    const view = render(() => <AlbumDialog client={buildAlbumClient(client)} onSaved={onSaved} onClose={close} returnFocus={returnFocus} />);
    return { view, close, returnFocus, onSaved, input: screen.getByRole("textbox", { name: "Album year" }), user: userEvent.setup() };
  }

  async function enterYear(user: ReturnType<typeof userEvent.setup>, input: HTMLElement, year: string) {
    await user.clear(input);
    await user.type(input, year);
  }

  function duplicateThen(next: unknown) {
    return vi.fn().mockRejectedValueOnce(new RejectedWriteError(400, "An album already exists for that year")).mockResolvedValueOnce(next);
  }

  function renderPendingCreation() {
    let reject!: (error: Error) => void;
    const pending = new Promise<void>((_resolve, failure) => {
      reject = failure;
    });
    const create = vi.fn().mockReturnValueOnce(pending).mockResolvedValueOnce(album);
    const rendered = renderDialog({ create });
    return {
      ...rendered,
      create,
      reject: (error: Error) => {
        reject(error);
      },
    };
  }

  async function reachFailedCatalogRead(failure: Error, manualReads: number) {
    const create = vi.fn().mockRejectedValue(failure);
    const list = vi
      .fn()
      .mockRejectedValueOnce(new Error("Offline"))
      .mockResolvedValue({ albums: [album], page: 1, totalPages: 1 });
    const rendered = renderDialog({ create, list }, vi.fn());
    await rendered.user.click(screen.getByRole("button", { name: "Create" }));
    await screen.findByRole("button", { name: "Read saved album" });
    for (let read = 0; read < manualReads; read += 1) await rendered.user.click(screen.getByRole("button", { name: "Read saved album" }));
    return { ...rendered, create, list };
  }

  function renderMissingAcknowledged() {
    const create = vi.fn().mockRejectedValue(new AcknowledgedWriteError("Unreadable saved response"));
    const list = vi
      .fn()
      .mockResolvedValueOnce({ albums: [], page: 1, totalPages: 0 })
      .mockResolvedValueOnce({ albums: [album], page: 1, totalPages: 1 });
    return { ...renderDialog({ create, list }, vi.fn()), create, list };
  }

  function createDeferred() {
    let finish!: () => void;
    let fail!: (failure: Error) => void;
    const pending = new Promise<void>((resolve, reject) => {
      finish = resolve;
      fail = reject;
    });
    return {
      pending,
      finish: () => {
        finish();
      },
      fail: (failure: Error) => {
        fail(failure);
      },
    };
  }

  async function settle(pending: Promise<void>) {
    await pending.catch(() => undefined);
    await new Promise<void>((resolve) => setTimeout(resolve, 0));
  }
});
