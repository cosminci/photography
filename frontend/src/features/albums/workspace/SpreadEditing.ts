import { untrack } from "solid-js";
import { AlbumRequestError, type AlbumClient } from "../model/Album";
import { RejectedWriteError } from "../../../shared/HttpRequestError";
import { snapshotSpread, type Spread } from "../model/Workspace";
import type { PlacementSnapshot } from "../model/Placement";
import type { createBookHistory } from "./BookHistory";
import { createContentCompensation } from "./ContentCompensation";
import { isSameComposition } from "./PlacementCompensation";
import { createSpreadCompensation } from "./SpreadCompensation";
import { buildChapterReorder } from "./WorkspaceSelection";

export type SpreadCommand = { spreadId: string } & (
  | { kind: "add"; chapterId: string }
  | { kind: "move"; direction: "earlier" | "later" }
  | { kind: "template"; templateId: string }
  | { kind: "delete"; index: number }
);
export type SpreadDestination = { kind: "part"; part: string | null } | { kind: "index"; index: number };

export function createSpreadEditing(operations: {
  album: string;
  client: Pick<
    AlbumClient,
    | "addSpread"
    | "replaceChapterComposition"
    | "changeSpreadTemplate"
    | "deleteSpread"
    | "readComposition"
    | "readTemplates"
    | "readPlacements"
    | "editPlacements"
  >;
  history: ReturnType<typeof createBookHistory>;
  spreads: () => readonly Spread[];
  lossRevision: () => number;
  prepare: (id: string, requiresGrant: boolean) => Promise<string | undefined>;
  onRemoved: (destination: string) => void;
  recordComposition: (before: PlacementSnapshot, after: PlacementSnapshot, label: string) => void;
}) {
  const { album, client, history } = operations;
  const replacements = new Map<string, string>();
  const resolve = (id: string) => replacements.get(id) ?? id;
  const identities = {
    resolve,
    replace: (oldId: string, newId: string) => {
      const previous = resolve(oldId);
      for (const [id, current] of replacements) if (current === previous) replacements.set(id, newId);
      replacements.set(oldId, newId);
    },
  };
  let pending: (() => void) | undefined;
  let revision = operations.lossRevision();
  const readChapterOrder = (chapter: string | null) =>
    operations
      .spreads()
      .filter((spread) => spread.chapter === chapter)
      .map((spread) => spread.id);
  const isSameOrder = (left: readonly string[], right: readonly string[]) =>
    left.length === right.length && left.every((id, index) => id === right[index]);

  function recordExistence(spread: Spread & { chapter: string }, order: readonly string[], present: boolean) {
    history.record(
      createSpreadCompensation({
        album,
        client,
        chapter: spread.chapter,
        spread: snapshotSpread(spread),
        order,
        present,
        identities,
        prepare: operations.prepare,
        onRemoved: operations.onRemoved,
      }),
    );
  }
  function recordOrder(chapter: string, before: readonly string[], after: readonly string[], target: string) {
    let observed = after.map(resolve);
    history.record(
      createContentCompensation({
        label: "Reorder spread",
        before,
        after,
        matchesSaved: (left, right) => isSameOrder(left.map(resolve), right.map(resolve)),
        prepare: () => operations.prepare(resolve(target), false),
        read: async () => {
          const members = await client.readComposition(album, new AbortController().signal);
          observed = members.filter((member) => member.chapter === chapter).map((member) => member.id);
          return observed;
        },
        write: (order) =>
          client.replaceChapterComposition({ albumId: album, chapterId: chapter, expectedSpreadIds: observed, spreadIds: order.map(resolve) }),
      }),
    );
  }
  function reconcile() {
    untrack(() => {
      if (revision === operations.lossRevision()) pending?.();
      pending = undefined;
    });
  }
  async function saveSpreadCommand(
    command: SpreadCommand,
    {
      selection,
      confirmPlacements,
      visible,
    }: { readonly selection: string | null; readonly confirmPlacements: boolean; readonly visible: readonly Spread[] },
  ): Promise<SpreadDestination> {
    pending = undefined;
    revision = operations.lossRevision();
    const before = visible.find((spread) => spread.id === command.spreadId);
    if (before === undefined) throw new RejectedWriteError(404, "The spread is no longer available.");
    const order = visible.filter((spread) => spread.chapter === before.chapter).map((spread) => spread.id);
    if (command.kind === "add") {
      pending = () => {
        if (!isSameOrder(readChapterOrder(before.chapter), order))
          history.block(
            "A new spread appeared without a confirmed identity. Review the saved book; Undo cannot skip this edit or guess which spread to remove.",
          );
      };
      const freshId = await client.addSpread({ albumId: album, chapterId: command.chapterId, afterSpreadId: command.spreadId });
      pending = () => {
        const fresh = operations.spreads().find((spread) => spread.id === freshId);
        if (fresh?.kind !== "photos_only" || fresh.chapter !== command.chapterId)
          throw new AlbumRequestError(404, "The new spread was saved, but its composition could not be read.");
        recordExistence(fresh, readChapterOrder(command.chapterId), true);
      };
      return { kind: "part", part: freshId };
    }
    if (command.kind === "move") {
      const replacement = buildChapterReorder(operations.spreads(), command.spreadId, command.direction);
      const recordReorder = () => {
        recordOrder(replacement.chapter, replacement.expectedSpreadIds, replacement.spreadIds, command.spreadId);
      };
      pending = () => {
        const current = readChapterOrder(before.chapter);
        if (isSameOrder(current, replacement.spreadIds)) recordReorder();
        else if (!isSameOrder(current, replacement.expectedSpreadIds))
          history.block("The saved chapter order differs from both known reorder outcomes. Review the saved book.");
      };
      await client.replaceChapterComposition({
        albumId: album,
        chapterId: replacement.chapter,
        expectedSpreadIds: replacement.expectedSpreadIds,
        spreadIds: replacement.spreadIds,
      });
      pending = recordReorder;
    } else if (command.kind === "template") {
      const recordTemplateChange = (saved: Spread) => {
        operations.recordComposition(snapshotSpread(before), snapshotSpread(saved), "Change template");
      };
      pending = () => {
        const current = operations.spreads().find((spread) => spread.id === command.spreadId);
        if (current?.templateId === command.templateId) recordTemplateChange(current);
        else if (current === undefined || !isSameComposition(snapshotSpread(before), snapshotSpread(current)))
          history.block("The saved spread differs from both known template outcomes. Review the saved book.");
      };
      await client.changeSpreadTemplate({ albumId: album, spreadId: command.spreadId, templateId: command.templateId, confirmPlacements });
      pending = () => {
        const saved = operations.spreads().find((spread) => spread.id === command.spreadId);
        if (saved === undefined) throw new AlbumRequestError(404, "The saved template composition could not be read.");
        recordTemplateChange(saved);
      };
    } else {
      if (before.kind !== "photos_only") throw new RejectedWriteError(409, "An opening spread cannot be deleted here.");
      const recordRemoval = () => {
        recordExistence(before, order, false);
      };
      pending = () => {
        const current = readChapterOrder(before.chapter);
        if (
          isSameOrder(
            current,
            order.filter((id) => id !== before.id),
          )
        )
          recordRemoval();
        else if (!isSameOrder(current, order))
          history.block("The saved chapter membership differs from both known deletion outcomes. Review the saved book.");
      };
      await client.deleteSpread({ albumId: album, spreadId: command.spreadId, confirmPlacements });
      pending = recordRemoval;
      return { kind: "index", index: command.index };
    }
    return { kind: "part", part: selection };
  }
  return { saveSpreadCommand, reconcile, resolve };
}
