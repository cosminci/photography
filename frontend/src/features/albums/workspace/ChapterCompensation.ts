import { isSameGear, type CameraSelection } from "../model/Gear";
import type { ChapterDetails } from "../model/Workspace";
import { isSameChapterDetails } from "./ChapterDetails";
import type { HistoryAction, HistoryDirection, HistoryOutcome } from "./BookHistory";
import { createContentCompensation } from "./ContentCompensation";

export interface ChapterBookState {
  details: ChapterDetails;
  gear: readonly CameraSelection[];
}

export function isSameChapterBook(left: ChapterBookState, right: ChapterBookState) {
  return isSameChapterDetails(left.details, right.details) && isSameGear(left.gear, right.gear);
}

export function createChapterCompensation(operations: {
  before: ChapterBookState;
  after: ChapterBookState;
  prepare: () => Promise<string | undefined>;
  readDetails: () => Promise<ChapterDetails>;
  readGear: () => Promise<readonly CameraSelection[]>;
  saveDetails: (details: ChapterDetails) => Promise<unknown>;
  saveGear: (gear: readonly CameraSelection[]) => Promise<unknown>;
}): HistoryAction {
  let actions: readonly HistoryAction[] | undefined;
  let index = 0;
  let direction: HistoryDirection | undefined;
  function buildCompensationActions() {
    actions ??= [
      ...(isSameChapterDetails(operations.before.details, operations.after.details)
        ? []
        : [
            createContentCompensation({
              label: "Edit chapter details",
              before: operations.before.details,
              after: operations.after.details,
              prepare: operations.prepare,
              matchesSaved: isSameChapterDetails,
              read: operations.readDetails,
              write: operations.saveDetails,
            }),
          ]),
      ...(isSameGear(operations.before.gear, operations.after.gear)
        ? []
        : [
            createContentCompensation({
              label: "Edit chapter gear",
              before: operations.before.gear,
              after: operations.after.gear,
              prepare: operations.prepare,
              matchesSaved: isSameGear,
              read: operations.readGear,
              write: operations.saveGear,
            }),
          ]),
    ];
    return actions;
  }
  function finish(outcome: HistoryOutcome): HistoryOutcome {
    if (outcome.kind === "saved") index++;
    if (index >= buildCompensationActions().length) {
      direction = undefined;
      index = 0;
      return { kind: "saved" };
    }
    return outcome.kind === "blocked" && index > 0 ? { ...outcome, partial: true } : outcome;
  }
  return {
    label: "Edit chapter details and gear",
    applyHistoryStep: async (requested) => {
      if (direction !== undefined && requested !== direction)
        return { kind: "blocked", partial: true, message: "Finish the interrupted chapter change before reversing direction." };
      direction = requested;
      for (const action of buildCompensationActions().slice(index)) {
        const outcome = await action.applyHistoryStep(requested);
        const groupOutcome = finish(outcome);
        if (outcome.kind !== "saved" || index === 0) return groupOutcome;
      }
      return finish({ kind: "saved" });
    },
    reconcile: async (requested) => {
      const action = buildCompensationActions()[index];
      if (action === undefined) return { kind: "saved" };
      const outcome = await action.reconcile(requested);
      const groupOutcome = finish(outcome);
      return outcome.kind === "saved" && direction !== undefined ? { kind: "unchanged" } : groupOutcome;
    },
  };
}
