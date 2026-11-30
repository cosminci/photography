import { beforeEach, describe, expect, it, vi } from "vitest";
import { createSpreadCompensation } from "../../../src/features/albums/workspace/SpreadCompensation";
import { createPlacementCompensation } from "../../../src/features/albums/workspace/PlacementCompensation";
import type * as PlacementCompensationModule from "../../../src/features/albums/workspace/PlacementCompensation";
import type { SpreadSnapshot } from "../../../src/features/albums/model/Placement";
import type { HistoryOutcome } from "../../../src/features/albums/workspace/BookHistory";
import { AlbumRequestError } from "../../../src/features/albums/model/Album";
import { RejectedWriteError } from "../../../src/shared/HttpRequestError";

vi.mock("../../../src/features/albums/workspace/PlacementCompensation", async (original) => ({
  ...(await original<typeof PlacementCompensationModule>()),
  createPlacementCompensation: vi.fn(),
}));

const spread: SpreadSnapshot = {
  kind: "spread",
  id: "deleted",
  placements: [],
  layout: { kind: "photos_only", templateId: "template", bleed: { state: "disabled", available: false }, slots: [] },
};
const openingMember = { id: "opening", chapter: "chapter" };
const nextMember = { id: "next", chapter: "chapter" };
const absent = [openingMember, nextMember];
const present = [openingMember, { id: "deleted", chapter: "chapter" }, nextMember];
const recreated = [openingMember, { id: "new", chapter: "chapter" }, nextMember];

describe("SpreadCompensation", () => {
  beforeEach(() => {
    vi.mocked(createPlacementCompensation).mockReset();
    vi.mocked(createPlacementCompensation).mockReturnValue({
      label: "Restore placements",
      applyHistoryStep: vi.fn().mockResolvedValue({ kind: "saved" }),
      reconcile: vi.fn().mockResolvedValue({ kind: "saved" }),
    });
  });

  it("should reject history without a chapter predecessor", () => {
    const built = buildSpreadCompensationFixture();

    expect(() => createSpreadCompensation({ ...built.operations, order: ["deleted"] })).toThrow("must follow a chapter opening");
  });

  it("should reject changed membership before granting access or writing", async () => {
    const built = buildSpreadCompensationFixture();
    built.client.readComposition.mockResolvedValue([...absent].reverse());

    const outcome = await built.action.applyHistoryStep("undo");

    expect(outcome).toEqual({ kind: "conflict", message: "The chapter order changed. This action cannot overwrite it." });
    expect(built.operations.prepare).not.toHaveBeenCalled();
    expect(built.client.addSpread).not.toHaveBeenCalled();
    expect(built.client.deleteSpread).not.toHaveBeenCalled();
  });

  it("should stop creation when its predecessor is unavailable", async () => {
    const built = buildSpreadCompensationFixture();
    built.operations.prepare.mockResolvedValueOnce("Reconnect first.");

    const outcome = await built.action.applyHistoryStep("undo");

    expect({ outcome, created: built.client.addSpread.mock.calls }).toEqual({
      outcome: { kind: "blocked", message: "Reconnect first." },
      created: [],
    });
  });

  it("should retain a created identity when its grant is blocked", async () => {
    const built = blockCreatedGrant();

    const outcome = await built.action.applyHistoryStep("undo");

    expect({ outcome, created: built.client.addSpread.mock.calls }).toEqual({
      outcome: { kind: "blocked", message: "View only.", partial: true },
      created: [[{ albumId: "album", chapterId: "chapter", afterSpreadId: "opening" }]],
    });
  });

  it("should finish restoring the retained identity without another creation", async () => {
    const built = blockCreatedGrant();
    await built.action.applyHistoryStep("undo");
    built.client.readComposition.mockResolvedValue(recreated);

    const outcome = await built.action.applyHistoryStep("undo");

    expect({ outcome, created: built.client.addSpread.mock.calls, prepared: built.operations.prepare.mock.lastCall }).toEqual({
      outcome: { kind: "saved" },
      created: [[{ albumId: "album", chapterId: "chapter", afterSpreadId: "opening" }]],
      prepared: ["new", true],
    });
  });

  const uncreated = "Spread creation was not confirmed. Read saved membership before continuing.";
  const creationFailures = [
    { failure: new RejectedWriteError(422, "No capacity."), expected: { kind: "blocked", message: "No capacity." } },
    { failure: new AlbumRequestError(500, "Write unavailable."), expected: { kind: "uncertain", message: uncreated } },
    { failure: new Error("Lost response"), expected: { kind: "uncertain", message: uncreated } },
  ];

  it.each(creationFailures)("should report a $expected.kind creation", async ({ failure, expected }) => {
    const built = buildSpreadCompensationFixture();
    built.client.addSpread.mockRejectedValue(failure);

    const outcome = await built.action.applyHistoryStep("undo");

    expect(outcome).toEqual(expected);
  });

  it.each(creationFailures.filter(({ expected }) => expected.kind === "uncertain"))(
    "should refuse to replay an unconfirmed creation after $failure",
    async ({ failure }) => {
      const built = buildSpreadCompensationFixture();
      built.client.addSpread.mockRejectedValue(failure);
      await built.action.applyHistoryStep("undo");

      const outcome = await built.action.applyHistoryStep("undo");

      expect({ outcome, created: built.client.addSpread.mock.calls.length }).toEqual({
        outcome: { kind: "uncertain", message: "Read saved membership before retrying spread creation." },
        created: 1,
      });
    },
  );

  it.each(creationFailures)("should recover a $expected.kind creation by reading membership", async ({ failure }) => {
    const built = buildSpreadCompensationFixture();
    built.client.addSpread.mockRejectedValue(failure);
    await built.action.applyHistoryStep("undo");

    const outcome = await built.action.reconcile("undo");

    expect({ outcome, created: built.client.addSpread.mock.calls.length }).toEqual({ outcome: { kind: "unchanged" }, created: 1 });
  });

  it("should refuse to overwrite an externally edited recreation before creating placement compensation", async () => {
    const built = buildSpreadCompensationFixture();
    built.client.readPlacements.mockResolvedValue({
      ...spread,
      placements: [
        {
          kind: "spread",
          id: "external",
          slotId: "slot",
          photoId: "external",
          transform: { x: 0, y: 0, zoom: 1, mirrored: false },
          captionCorner: "top_left",
        },
      ],
    });

    const outcome = await built.action.applyHistoryStep("undo");

    expect(outcome).toEqual({ kind: "conflict", message: "The recreated spread was edited before restoration could finish." });
    expect(createPlacementCompensation).not.toHaveBeenCalled();
  });

  const blockedRestoration = {
    outcome: { kind: "blocked", message: "Photo unavailable." },
    expected: { kind: "blocked", message: "Photo unavailable.", partial: true },
  } satisfies { outcome: HistoryOutcome; expected: HistoryOutcome };
  const restorations = [
    blockedRestoration,
    { outcome: { kind: "uncertain", message: "Read saved placements." }, expected: { kind: "uncertain", message: "Read saved placements." } },
    { outcome: { kind: "saved" }, expected: { kind: "saved" } },
  ] satisfies readonly { outcome: HistoryOutcome; expected: HistoryOutcome }[];

  it.each(restorations)("should delegate restoration and retain its $outcome.kind outcome", async ({ outcome, expected }) => {
    const built = delegateRestoration(outcome);

    const restored = await built.action.applyHistoryStep("undo");

    expect({ restored, delegated: built.applyHistoryStep.mock.calls, created: built.client.addSpread.mock.calls.length }).toEqual({
      restored: expected,
      delegated: [["undo"]],
      created: 1,
    });
  });

  it("should retry a partially blocked restoration without another creation", async () => {
    const built = delegateRestoration(blockedRestoration.outcome);
    await built.action.applyHistoryStep("undo");
    built.client.readComposition.mockResolvedValue(recreated);

    const restored = await built.action.applyHistoryStep("undo");

    expect({ restored, delegated: built.applyHistoryStep.mock.calls, created: built.client.addSpread.mock.calls.length }).toEqual({
      restored: blockedRestoration.expected,
      delegated: [["undo"], ["undo"]],
      created: 1,
    });
  });

  it.each(restorations)("should reconcile a $outcome.kind restoration through placement compensation", async ({ outcome }) => {
    const built = delegateRestoration(outcome);
    await built.action.applyHistoryStep("undo");
    built.client.readComposition.mockResolvedValue(recreated);

    const reconciled = await built.action.reconcile("undo");

    expect({ reconciled, delegated: built.reconcile.mock.calls, created: built.client.addSpread.mock.calls.length }).toEqual({
      reconciled: { kind: "saved" },
      delegated: [["undo"]],
      created: 1,
    });
  });

  it("should build placement compensation for the recreated spread", async () => {
    const built = delegateRestoration({ kind: "saved" });

    await built.action.applyHistoryStep("undo");

    const request = vi.mocked(createPlacementCompensation).mock.lastCall?.[0];
    expect(request).toMatchObject({
      album: "album",
      label: "Recreate spread",
      before: spread,
      after: { ...spread, id: "new" },
      client: built.client,
    });
    expect(request?.context()).toEqual({ kind: "spread", id: "new" });
  });

  it("should authorize placement compensation against the recreated identity", async () => {
    const built = delegateRestoration({ kind: "saved" });
    await built.action.applyHistoryStep("undo");
    const request = vi.mocked(createPlacementCompensation).mock.lastCall?.[0];

    await request?.authorize();

    expect(built.operations.prepare).toHaveBeenLastCalledWith("new", true);
  });

  it("should refuse deletion before reading when access is unavailable", async () => {
    const built = buildSpreadCompensationFixture(true);
    built.operations.prepare.mockResolvedValueOnce("View only.");

    const outcome = await built.action.applyHistoryStep("undo");

    expect({ outcome, read: built.client.readPlacements.mock.calls }).toEqual({ outcome: { kind: "blocked", message: "View only." }, read: [] });
  });

  it("should recheck access after the saved composition read", async () => {
    const built = buildSpreadCompensationFixture(true);
    built.operations.prepare.mockResolvedValueOnce(undefined).mockResolvedValueOnce("Expired while reading.");

    const outcome = await built.action.applyHistoryStep("undo");

    expect({ outcome, deleted: built.client.deleteSpread.mock.calls }).toEqual({
      outcome: { kind: "blocked", message: "Expired while reading." },
      deleted: [],
    });
  });

  it("should refuse to delete changed contents", async () => {
    const built = buildSpreadCompensationFixture(true);
    built.client.readPlacements.mockResolvedValue({ ...spread, layout: { ...spread.layout, templateId: "external" } });

    const outcome = await built.action.applyHistoryStep("undo");

    expect({ outcome, deleted: built.client.deleteSpread.mock.calls }).toEqual({
      outcome: { kind: "conflict", message: "The spread changed. Compensation cannot delete it." },
      deleted: [],
    });
  });

  it.each([
    { failure: new RejectedWriteError(409, "View only."), expected: { kind: "blocked", message: "View only." } },
    {
      failure: new Error("Lost response"),
      expected: { kind: "uncertain", message: "Spread removal was not confirmed. Read saved membership before continuing." },
    },
  ])("should report a $expected.kind deletion", async ({ failure, expected }) => {
    const built = buildSpreadCompensationFixture(true);
    built.client.deleteSpread.mockRejectedValue(failure);

    const outcome = await built.action.applyHistoryStep("undo");

    expect(outcome).toEqual(expected);
  });

  it.each([
    { failure: new RejectedWriteError(409, "View only."), membership: present, reconciled: "unchanged", removed: [] },
    { failure: new Error("Lost response"), membership: present, reconciled: "unchanged", removed: [] },
    { failure: new Error("Lost response"), membership: absent, reconciled: "saved", removed: [["opening"]] },
  ])(
    "should reconcile a failed deletion as $reconciled from membership without replaying it",
    async ({ failure, membership, reconciled, removed }) => {
      const built = buildSpreadCompensationFixture(true);
      built.client.deleteSpread.mockRejectedValue(failure);
      await built.action.applyHistoryStep("undo");
      built.client.readComposition.mockResolvedValue(membership);

      const outcome = await built.action.reconcile("undo");

      expect({ outcome, deleted: built.client.deleteSpread.mock.calls, removed: built.operations.onRemoved.mock.calls }).toEqual({
        outcome: { kind: reconciled },
        deleted: [[{ albumId: "album", spreadId: "deleted", confirmPlacements: true }]],
        removed,
      });
    },
  );

  it.each([
    { saved: "a completed restoration", membership: recreated, placements: { ...spread, id: "new" }, expected: { kind: "saved" } },
    {
      saved: "an externally changed restoration",
      membership: recreated,
      placements: { ...spread, id: "new", layout: { ...spread.layout, templateId: "external" } },
      expected: { kind: "unchanged" },
    },
    { saved: "an absent restoration", membership: absent, placements: { ...spread, id: "new" }, expected: { kind: "unchanged" } },
    {
      saved: "changed chapter membership",
      membership: [{ id: "external", chapter: "chapter" }],
      placements: { ...spread, id: "new" },
      expected: { kind: "conflict", message: "The saved chapter membership changed." },
    },
  ])("should reconcile $saved without creating a spread", async ({ membership, placements, expected }) => {
    const built = buildSpreadCompensationFixture();
    built.client.readComposition.mockResolvedValue(membership);
    built.client.readPlacements.mockResolvedValue(placements);

    const outcome = await built.action.reconcile("undo");

    expect({ outcome, created: built.client.addSpread.mock.calls }).toEqual({ outcome: expected, created: [] });
  });

  it("should recreate under its returned identity", async () => {
    const built = buildSpreadCompensationFixture();

    const outcome = await built.action.applyHistoryStep("undo");

    expect({ outcome, created: built.client.addSpread.mock.calls, replaced: built.operations.identities.replace.mock.calls }).toEqual({
      outcome: { kind: "saved" },
      created: [[{ albumId: "album", chapterId: "chapter", afterSpreadId: "opening" }]],
      replaced: [["deleted", "new"]],
    });
  });

  it("should use the returned identity when redoing removal", async () => {
    const built = buildSpreadCompensationFixture();
    await built.action.applyHistoryStep("undo");
    built.client.readComposition.mockResolvedValue(recreated);

    const outcome = await built.action.applyHistoryStep("redo");

    expect({ outcome, deleted: built.client.deleteSpread.mock.calls, removed: built.operations.onRemoved.mock.calls }).toEqual({
      outcome: { kind: "saved" },
      deleted: [[{ albumId: "album", spreadId: "new", confirmPlacements: true }]],
      removed: [["opening"]],
    });
  });

  it("should refuse an ambiguous unacknowledged creation without issuing another write", async () => {
    const built = buildSpreadCompensationFixture();
    built.client.addSpread.mockRejectedValue(new Error("Lost identity"));
    await built.action.applyHistoryStep("undo");
    built.client.readComposition.mockResolvedValue([...absent, { id: "unconfirmed", chapter: "chapter" }]);

    const outcome = await built.action.reconcile("undo");

    expect({ outcome, created: built.client.addSpread.mock.calls.length }).toEqual({
      outcome: {
        kind: "conflict",
        message: "A spread appeared without a confirmed identity. Review the saved book; creation will not be replayed.",
      },
      created: 1,
    });
  });

  function blockCreatedGrant() {
    const built = buildSpreadCompensationFixture();
    built.operations.prepare.mockResolvedValueOnce(undefined).mockResolvedValueOnce("View only.");
    return built;
  }

  function delegateRestoration(outcome: HistoryOutcome) {
    const applyHistoryStep = vi.fn().mockResolvedValue(outcome);
    const reconcile = vi.fn().mockResolvedValue({ kind: "saved" });
    vi.mocked(createPlacementCompensation).mockReturnValue({ label: "Restore placements", applyHistoryStep, reconcile });
    return { ...buildSpreadCompensationFixture(), applyHistoryStep, reconcile };
  }
});

function buildSpreadCompensationFixture(included = false) {
  const aliases = new Map([["deleted", included ? "deleted" : "new"]]);
  const client = {
    addSpread: vi.fn().mockResolvedValue("new"),
    deleteSpread: vi.fn().mockResolvedValue(undefined),
    readPlacements: vi.fn().mockResolvedValue({ ...spread, id: included ? "deleted" : "new" }),
    editPlacements: vi.fn(),
    readTemplates: vi.fn(),
    changeSpreadTemplate: vi.fn(),
    readComposition: vi.fn().mockResolvedValue(included ? present : absent),
  };
  const operations = {
    album: "album",
    chapter: "chapter",
    spread,
    order: ["opening", "deleted", "next"],
    present: included,
    identities: { resolve: (id: string) => aliases.get(id) ?? id, replace: vi.fn() },
    prepare: vi.fn().mockResolvedValue(undefined),
    onRemoved: vi.fn(),
    client,
  };
  return { action: createSpreadCompensation(operations), operations, client };
}
