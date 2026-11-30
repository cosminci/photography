import { createRoot } from "solid-js";
import { describe, expect, it, vi, type Mock } from "vitest";
import { AcknowledgedWriteError, AlbumRequestError } from "../../../src/features/albums/model/Album";
import { RejectedWriteError } from "../../../src/shared/HttpRequestError";
import { createContentSave } from "../../../src/features/albums/workspace/ContentSave";

type Save = Mock<(draft: string) => Promise<string | undefined>>;
type Read = Mock<(draft: string) => Promise<string>>;
type Publish = Mock<(saved: string, draft: string) => void>;

describe("content save lifecycle", () => {
  it("should retain the draft for review when a new grant reveals newer saved content", async () => {
    const { session, save } = reviseAfterRegrant();

    await session.commit(true);

    expect({ draft: session.draft(), error: session.error(), saves: save.mock.calls }).toEqual({
      draft: { original: "A", edited: "C" },
      error: "The draft is not saved. Review it before saving again.",
      saves: [],
    });
  });

  it("should record the completed edit from the authoritative reviewed baseline", async () => {
    const { session, save, onCompleted } = reviseAfterRegrant();
    await session.commit(true);

    await session.commit(true);

    expect({ saves: save.mock.calls, completed: onCompleted.mock.calls }).toEqual({ saves: [["C"]], completed: [["B", "C"]] });
  });

  it("should require explicit review after access changes before acquiring or writing saved content", async () => {
    const { session, save, read, grant } = openSession({ owned: true });
    session.begin("Original");
    session.changeDraft("Draft");
    grant(2);

    await session.commit();

    expect(session.error()).toBe("Editing ownership changed. Read saved content and explicitly review the draft before saving.");
    expect(save).not.toHaveBeenCalled();
    expect(read).not.toHaveBeenCalled();
  });

  it("should publish independently acknowledged content under unchanged authority without unnecessary readback", async () => {
    const { session, save, read, onCompleted } = openSession({
      save: vi.fn<(draft: string) => Promise<string | undefined>>().mockResolvedValue("Acknowledged"),
      owned: true,
      tracked: true,
    });
    session.begin("Original");
    session.changeDraft("Draft");

    await session.commit();

    expect(save).toHaveBeenCalledExactlyOnceWith("Draft");
    expect(read).not.toHaveBeenCalled();
    expect(onCompleted).toHaveBeenCalledExactlyOnceWith("Original", "Acknowledged");
  });

  it("should publish one completed edit after acknowledgement even when local publication requires recovery", async () => {
    const { session, save, onCompleted } = openSession({
      save: vi.fn<(draft: string) => Promise<string | undefined>>().mockResolvedValue("Saved"),
      onSaved: createFailingPublication(1),
      tracked: true,
    });
    session.begin("Original");
    session.changeDraft("Saved");
    await session.commit();

    await session.reconcile();

    expect(onCompleted).toHaveBeenCalledExactlyOnceWith("Original", "Saved");
    expect(save).toHaveBeenCalledOnce();
    expect(session.draft()).toBeUndefined();
  });

  const obsoleteReadbacks = ["Draft", "Another editor's saved text"];

  it.each(obsoleteReadbacks)("should retain the draft when ownership changes while reading %s", async (saved) => {
    const { session, save, onSaved, reviewing } = interruptReview(saved);

    await reviewing;

    expect({ edited: session.draft()?.edited, error: session.error(), saves: save.mock.calls, published: onSaved.mock.calls }).toEqual({
      edited: "Draft",
      error: "Editing ownership changed while reading saved content. The draft is retained. Read saved content again.",
      saves: [],
      published: [],
    });
  });

  it.each(obsoleteReadbacks)("should read again instead of writing after an interrupted review of %s", async (saved) => {
    const { session, save, read, reviewing } = interruptReview(saved);
    await reviewing;

    await session.commit(true);

    expect({ reads: read.mock.calls.length, saves: save.mock.calls }).toEqual({ reads: 2, saves: [] });
  });

  it.each(obsoleteReadbacks)("should save after the repeated review of %s", async (saved) => {
    const { session, save, reviewing } = interruptReview(saved);
    await reviewing;
    await session.commit(true);

    await session.commit(true);

    expect(save).toHaveBeenCalledExactlyOnceWith("Draft");
  });

  it("should retain the draft while editing ownership is unavailable", async () => {
    const { session, save, read } = loseOwnership();

    await session.commit();

    expect({ error: session.error(), saves: save.mock.calls, reads: read.mock.calls }).toEqual({
      error: "Editing ownership is unavailable. The draft is retained.",
      saves: [],
      reads: [],
    });
  });

  it("should refuse an unreviewed write after ownership returns", async () => {
    const { session, save, read, grant } = loseOwnership();
    await session.commit();
    grant(2);

    await session.commit();

    expect({ saves: save.mock.calls, reads: read.mock.calls }).toEqual({ saves: [], reads: [] });
  });

  it("should retain the draft for review after reading content saved by another editor", async () => {
    const { session, save, read } = await reviewReturnedOwnership();

    await session.commit(true);

    expect({ reads: read.mock.calls.length, edited: session.draft()?.edited, error: session.error(), saves: save.mock.calls }).toEqual({
      reads: 1,
      edited: "Draft",
      error: "The draft is not saved. Review it before saving again.",
      saves: [],
    });
  });

  it("should refuse an unreviewed write after the review read", async () => {
    const { session, save } = await reviewReturnedOwnership();
    await session.commit(true);

    await session.commit();

    expect(save).not.toHaveBeenCalled();
  });

  it("should save the explicitly reviewed draft under new ownership", async () => {
    const { session, save, onSaved } = await reviewReturnedOwnership();
    await session.commit(true);
    await session.commit();

    await session.commit(true);

    expect({ saves: save.mock.calls, published: onSaved.mock.calls }).toEqual({ saves: [["Draft"]], published: [["Draft", "Draft"]] });
  });

  it.each([
    { operation: "write", act: (session: ReturnType<typeof openSession>["session"]) => session.commit() },
    { operation: "reconciliation", act: (session: ReturnType<typeof openSession>["session"]) => session.reconcile() },
  ])("should not start a $operation after its owning scope is disposed", async ({ act }) => {
    const { session, save, read, dispose } = openSession({ save: vi.fn(), read: vi.fn() });
    session.begin("Retained");
    dispose();

    await act(session);

    expect({ saves: save.mock.calls, reads: read.mock.calls, draft: session.draft() }).toEqual({
      saves: [],
      reads: [],
      draft: { original: "Retained", edited: "Retained" },
    });
  });

  const publicationFailures = [
    {
      phase: "acknowledged",
      save: () => vi.fn<(draft: string) => Promise<string | undefined>>().mockResolvedValue("Saved"),
      failures: 2,
      fail: async (session: ReturnType<typeof openSession>["session"]) => {
        await session.commit();
      },
    },
    {
      phase: "uncertain",
      save: () => vi.fn<(draft: string) => Promise<string | undefined>>().mockRejectedValue(new Error("offline")),
      failures: 1,
      fail: async (session: ReturnType<typeof openSession>["session"]) => {
        await session.commit();
        await session.reconcile();
      },
    },
  ];

  it.each(publicationFailures)("should retain $phase publication failures as acknowledged recovery", async ({ save, failures, fail }) => {
    const { session } = openSession({ save: save(), onSaved: createFailingPublication(failures) });
    session.begin("Saved");

    await fail(session);

    expect({ recovery: session.recovery(), draft: session.draft() }).toEqual({
      recovery: "acknowledged",
      draft: { original: "Saved", edited: "Saved" },
    });
  });

  it.each(publicationFailures)("should retry reads without replaying writes after $phase publication failures", async ({ save, failures, fail }) => {
    const opened = openSession({ save: save(), onSaved: createFailingPublication(failures) });
    opened.session.begin("Saved");
    await fail(opened.session);

    await opened.session.commit();

    expect({ saves: opened.save.mock.calls.length, draft: opened.session.draft(), published: opened.onSaved.mock.calls.at(-1) }).toEqual({
      saves: 1,
      draft: undefined,
      published: ["Saved", "Saved"],
    });
  });

  it("should ignore commit, reconciliation and draft changes without an active draft", async () => {
    const { session, save, read } = openSession({ save: vi.fn(), read: vi.fn() });

    await session.commit();
    await session.reconcile();
    session.changeDraft("No active draft");

    expect({ draft: session.draft(), saves: save.mock.calls, reads: read.mock.calls }).toEqual({ draft: undefined, saves: [], reads: [] });
  });

  it("should ignore duplicate commit, cancel and reconciliation while a write is pending", async () => {
    const { session, save } = startPendingWrite();

    await session.commit();
    await session.reconcile();
    session.cancel();

    expect({ draft: session.draft(), unavailable: session.unavailable(), saves: save.mock.calls }).toEqual({
      draft: { original: "Original", edited: "  山\n\n " },
      unavailable: "Saving content. Please wait.",
      saves: [["  山\n\n "]],
    });
  });

  it("should publish the pending write once it is acknowledged", async () => {
    const { session, read, onSaved, writing, committing } = startPendingWrite();

    writing.resolve("  山\n\n ");
    await committing;

    expect({ published: onSaved.mock.calls, draft: session.draft(), reads: read.mock.calls }).toEqual({
      published: [["  山\n\n ", "  山\n\n "]],
      draft: undefined,
      reads: [],
    });
  });

  const acknowledgements = [
    { response: "absent", save: () => vi.fn<(draft: string) => Promise<string | undefined>>().mockResolvedValue(undefined) },
    {
      response: "malformed",
      save: () => vi.fn<(draft: string) => Promise<string | undefined>>().mockRejectedValue(new AcknowledgedWriteError("Malformed saved response")),
    },
  ];

  it.each(acknowledgements)("should retain an acknowledged draft whose $response response cannot be read back", async ({ save }) => {
    const { session } = acknowledgeWithFailedRead(save());

    await session.commit();
    session.cancel();

    expect({ recovery: session.recovery(), draft: session.draft(), error: session.error(), unavailable: session.unavailable() }).toEqual({
      recovery: "acknowledged",
      draft: { original: "", edited: "" },
      error: expect.stringContaining("Saved content could not be read") as unknown,
      unavailable: "Read saved content before continuing.",
    });
  });

  it.each(acknowledgements)("should retry only reads after an acknowledgement with a $response response", async ({ save }) => {
    const opened = acknowledgeWithFailedRead(save());
    await opened.session.commit();

    await opened.session.commit();

    expect({
      saves: opened.save.mock.calls,
      reads: opened.read.mock.calls.length,
      published: opened.onSaved.mock.calls,
      draft: opened.session.draft(),
    }).toEqual({ saves: [[""]], reads: 2, published: [["", ""]], draft: undefined });
  });

  const uncertainWrites = [
    { failure: new Error("Connection lost"), saved: "Draft" },
    { failure: new AlbumRequestError(503, "Uncertain"), saved: "Original" },
    { failure: new AlbumRequestError(500, "Uncertain", "mutation_uncertain"), saved: "Draft" },
    { failure: new AlbumRequestError(500, "Unclassified", "service_failure"), saved: "Original" },
  ];

  it.each(uncertainWrites)("should require reconciliation after $failure", async ({ failure, saved }) => {
    const { session } = failUncertainly(failure, saved);

    await session.commit();

    expect({ recovery: session.recovery(), error: session.error() }).toEqual({
      recovery: "uncertain",
      error: "Save outcome is uncertain. Read saved content before trying again.",
    });
  });

  it.each(uncertainWrites.filter(({ saved }) => saved === "Draft"))(
    "should publish the confirmed draft read back after $failure without writing again",
    async ({ failure, saved }) => {
      const { session, save, read, onSaved } = failUncertainly(failure, saved);
      await session.commit();

      await session.commit();

      expect({ saves: save.mock.calls.length, reads: read.mock.calls.length, recovery: session.recovery(), published: onSaved.mock.calls }).toEqual({
        saves: 1,
        reads: 1,
        recovery: undefined,
        published: [["Draft", "Draft"]],
      });
    },
  );

  it.each(uncertainWrites.filter(({ saved }) => saved === "Original"))(
    "should retain the unconfirmed draft for review after reading back $failure",
    async ({ failure, saved }) => {
      const { session, save, read, onSaved } = failUncertainly(failure, saved);
      await session.commit();

      await session.commit();

      expect({
        saves: save.mock.calls.length,
        reads: read.mock.calls.length,
        recovery: session.recovery(),
        draft: session.draft(),
        error: session.error(),
        published: onSaved.mock.calls,
      }).toEqual({
        saves: 1,
        reads: 1,
        recovery: undefined,
        draft: { original: "Draft", edited: "Draft" },
        error: "The draft is not saved. Review it before saving again.",
        published: [],
      });
    },
  );

  it.each(uncertainWrites.filter(({ saved }) => saved === "Original"))(
    "should write the reviewed draft again after an unconfirmed readback of $failure",
    async ({ failure, saved }) => {
      const { session, save, onSaved } = failUncertainly(failure, saved);
      await session.commit();
      await session.commit();

      await session.commit();

      expect({ saves: save.mock.calls.length, published: onSaved.mock.calls }).toEqual({ saves: 2, published: [["Draft", "Draft"]] });
    },
  );

  const rejections = [new RejectedWriteError(400, "Rejected text"), new RejectedWriteError(500, "Service unavailable", "service_failure")];

  it.each(rejections)("should retain drafts after a definite rejection without reconciliation (%s)", async (failure) => {
    const { session, read } = openSession({
      save: vi.fn<(draft: string) => Promise<string | undefined>>().mockRejectedValue(failure),
      read: vi.fn(),
    });
    session.begin("Draft");

    await session.commit();

    expect({ error: session.error(), unavailable: session.unavailable(), draft: session.draft(), reads: read.mock.calls }).toEqual({
      error: failure.message,
      unavailable: undefined,
      draft: { original: "Draft", edited: "Draft" },
      reads: [],
    });
  });

  it.each(rejections)("should clear a rejected draft on cancel (%s)", async (failure) => {
    const { session } = openSession({ save: vi.fn<(draft: string) => Promise<string | undefined>>().mockRejectedValue(failure) });
    session.begin("Draft");
    await session.commit();

    session.cancel();

    expect({ draft: session.draft(), error: session.error() }).toEqual({ draft: undefined, error: undefined });
  });

  it.each(
    [
      {
        phase: "write",
        save: (pending: Promise<string>) => vi.fn<(draft: string) => Promise<string | undefined>>().mockReturnValue(pending),
        waitUntilStarted: () => Promise.resolve(),
      },
      {
        phase: "read",
        save: () => vi.fn<(draft: string) => Promise<string | undefined>>().mockResolvedValue(undefined),
        waitUntilStarted: (read: Read) => vi.waitUntil(() => read.mock.calls.length === 1),
      },
    ].flatMap((row) => [
      {
        ...row,
        outcome: "result",
        settle: (late: ReturnType<typeof createDeferred>) => {
          late.resolve("Draft");
        },
      },
      {
        ...row,
        outcome: "failure",
        settle: (late: ReturnType<typeof createDeferred>) => {
          late.fail(new Error("offline"));
        },
      },
    ]),
  )("should ignore a late $phase $outcome after disposal", async ({ save, waitUntilStarted, settle }) => {
    const late = createDeferred();
    const { session, read, onSaved, dispose } = openSession({
      save: save(late.promise),
      read: vi.fn<(draft: string) => Promise<string>>().mockReturnValue(late.promise),
    });
    session.begin("Draft");
    const committing = session.commit();
    await waitUntilStarted(read);

    dispose();
    settle(late);
    await committing;

    expect({ published: onSaved.mock.calls, draft: session.draft() }).toEqual({ published: [], draft: { original: "Draft", edited: "Draft" } });
  });

  function reviseAfterRegrant() {
    const opened = openSession({
      save: vi.fn<(draft: string) => Promise<string | undefined>>().mockResolvedValue("C"),
      read: vi.fn<(draft: string) => Promise<string>>().mockResolvedValue("B"),
      owned: true,
      tracked: true,
      rebase: (current) => current,
    });
    opened.session.begin("A");
    opened.session.changeDraft("C");
    opened.grant(2);
    return opened;
  }

  function interruptReview(saved: string) {
    const reading = createDeferred();
    const opened = openSession({
      read: vi.fn<(draft: string) => Promise<string>>().mockReturnValueOnce(reading.promise).mockResolvedValue("Another editor's saved text"),
      owned: true,
    });
    opened.session.begin("Original");
    opened.session.changeDraft("Draft");
    opened.grant(2);
    const reviewing = opened.session.commit(true);
    opened.grant(3);
    reading.resolve(saved);
    return { ...opened, reviewing };
  }

  function loseOwnership() {
    const opened = openSession({
      read: vi.fn<(draft: string) => Promise<string>>().mockResolvedValue("Another editor's saved text"),
      owned: true,
    });
    opened.session.begin("Original");
    opened.session.changeDraft("Draft");
    opened.grant(undefined);
    return opened;
  }

  async function reviewReturnedOwnership() {
    const opened = loseOwnership();
    await opened.session.commit();
    opened.grant(2);
    await opened.session.commit();
    return opened;
  }

  function startPendingWrite() {
    const writing = createDeferred();
    const opened = openSession({ save: vi.fn<(draft: string) => Promise<string | undefined>>().mockReturnValue(writing.promise), read: vi.fn() });
    opened.session.begin("Original");
    opened.session.changeDraft("  山\n\n ");
    return { ...opened, writing, committing: opened.session.commit() };
  }

  function acknowledgeWithFailedRead(save: Save) {
    const opened = openSession({
      save,
      read: vi.fn<(draft: string) => Promise<string>>().mockRejectedValueOnce(new Error("offline")).mockResolvedValueOnce(""),
    });
    opened.session.begin("");
    return opened;
  }

  function failUncertainly(failure: Error, saved: string) {
    const opened = openSession({
      save: vi.fn<(draft: string) => Promise<string | undefined>>().mockRejectedValueOnce(failure).mockResolvedValueOnce("Draft"),
      read: vi.fn<(draft: string) => Promise<string>>().mockResolvedValue(saved),
    });
    opened.session.begin("Draft");
    return opened;
  }
});

function openSession({
  save = vi.fn<(draft: string) => Promise<string | undefined>>().mockResolvedValue("Draft"),
  read = vi.fn<(draft: string) => Promise<string>>().mockResolvedValue("Saved"),
  onSaved = vi.fn<(saved: string, draft: string) => void>(),
  owned = false,
  tracked = false,
  rebase,
}: {
  save?: Save;
  read?: Read;
  onSaved?: Publish;
  owned?: boolean;
  tracked?: boolean;
  rebase?: (saved: string, original: string) => string;
} = {}) {
  let authority: number | undefined = 1;
  const onCompleted = vi.fn<(original: string, saved: string) => void>();
  const { session, dispose } = createRoot((release) => ({
    session: createContentSave<string>({
      save,
      read,
      onSaved,
      matchesSaved: (left, right) => left === right,
      ...(tracked ? { onCompleted } : {}),
      ...(rebase === undefined ? {} : { rebase }),
      maybeAuthority: owned ? () => authority : undefined,
    }),
    dispose: release,
  }));
  return {
    session,
    save,
    read,
    onSaved,
    onCompleted,
    dispose,
    grant: (next: number | undefined) => {
      authority = next;
    },
  };
}

function createFailingPublication(failures: number) {
  const onSaved = vi.fn<(saved: string, draft: string) => void>();
  for (let index = 0; index < failures; index++)
    onSaved.mockImplementationOnce(() => {
      throw new Error("Publication failed");
    });
  return onSaved;
}

function createDeferred() {
  let resolve!: (value: string) => void;
  let fail!: (failure: Error) => void;
  const promise = new Promise<string>((resolvePromise, rejectPromise) => {
    resolve = resolvePromise;
    fail = rejectPromise;
  });
  return { promise, resolve, fail };
}
