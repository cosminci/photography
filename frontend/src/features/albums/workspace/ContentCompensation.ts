import { requiresReadback } from "../model/Album";
import { describeFailure } from "../model/Presentation";
import type { HistoryAction, HistoryDirection, HistoryOutcome } from "./BookHistory";

export function createContentCompensation<T>(operations: {
  label: string;
  before: T;
  after: T;
  read: () => Promise<T>;
  write: (value: T) => Promise<unknown>;
  matchesSaved: (left: T, right: T) => boolean;
  prepare: () => Promise<string | undefined>;
}): HistoryAction {
  const selectDesiredValue = (direction: HistoryDirection) => (direction === "undo" ? operations.before : operations.after);
  const selectExpectedValue = (direction: HistoryDirection) => (direction === "undo" ? operations.after : operations.before);

  async function applyHistoryStep(direction: HistoryDirection): Promise<HistoryOutcome> {
    const reason = await operations.prepare();
    if (reason !== undefined) return { kind: "blocked", message: reason };
    const saved = await operations.read();
    if (!operations.matchesSaved(saved, selectExpectedValue(direction)))
      return { kind: "conflict", message: "Saved content changed. This action cannot overwrite it." };
    const lostAccess = await operations.prepare();
    if (lostAccess !== undefined) return { kind: "blocked", message: lostAccess };
    try {
      await operations.write(selectDesiredValue(direction));
      return { kind: "saved" };
    } catch (failure) {
      return !requiresReadback(failure)
        ? { kind: "blocked", message: describeFailure(failure) }
        : { kind: "uncertain", message: "Compensation outcome is uncertain. Read saved content before continuing." };
    }
  }

  async function reconcile(direction: HistoryDirection): Promise<HistoryOutcome> {
    const saved = await operations.read();
    if (operations.matchesSaved(saved, selectDesiredValue(direction))) return { kind: "saved" };
    if (operations.matchesSaved(saved, selectExpectedValue(direction))) return { kind: "unchanged" };
    return { kind: "conflict", message: "Saved content differs from both known compensation outcomes." };
  }

  return { label: operations.label, applyHistoryStep, reconcile };
}
