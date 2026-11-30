import { createSignal } from "solid-js";

export type HistoryDirection = "undo" | "redo";
export type HistoryOutcome =
  | { readonly kind: "saved" }
  | { readonly kind: "unchanged" }
  | { readonly kind: "blocked"; readonly message: string; readonly partial?: boolean }
  | { readonly kind: "conflict" | "uncertain"; readonly message: string };

export interface HistoryAction {
  readonly label: string;
  readonly applyHistoryStep: (direction: HistoryDirection) => Promise<HistoryOutcome>;
  readonly reconcile: (direction: HistoryDirection) => Promise<HistoryOutcome>;
}

export function createBookHistory(limit = 10) {
  const [undo, setUndo] = createSignal<readonly HistoryAction[]>([]);
  const [redo, setRedo] = createSignal<readonly HistoryAction[]>([]);
  const [pending, setPending] = createSignal(false);
  const [unresolved, setUnresolved] = createSignal<{ action: HistoryAction; direction: HistoryDirection }>();
  const [conflicted, setConflicted] = createSignal(false);
  const [interrupted, setInterrupted] = createSignal<HistoryDirection>();
  const [message, setMessage] = createSignal("");
  let generation = 0;
  const nextUndo = () => undo().at(-1);
  const nextRedo = () => redo().at(-1);
  const uncertain = () => unresolved() !== undefined;
  const unavailable = () => pending() || uncertain() || conflicted() || interrupted() !== undefined;

  function record(action: HistoryAction): boolean {
    if (unavailable()) return false;
    setUndo((current) => [...current, action].slice(-limit));
    setRedo([]);
    setMessage("");
    return true;
  }

  function reset(reason = "") {
    generation++;
    setUndo([]);
    setRedo([]);
    setUnresolved(undefined);
    setConflicted(false);
    setInterrupted(undefined);
    setPending(false);
    setMessage(reason);
  }
  function block(reason: string) {
    setConflicted(true);
    setMessage(reason);
  }

  function applyHistoryOutcome(action: HistoryAction, direction: HistoryDirection, outcome: HistoryOutcome) {
    if (outcome.kind === "saved") {
      if (direction === "undo") {
        setUndo((current) => current.slice(0, -1));
        setRedo((current) => [...current, action]);
      } else {
        setRedo((current) => current.slice(0, -1));
        setUndo((current) => [...current, action]);
      }
      setUnresolved(undefined);
      setInterrupted(undefined);
      setMessage("");
    } else if (outcome.kind === "unchanged") {
      setUnresolved(undefined);
      setMessage("The change was not saved. Review the saved book before retrying.");
    } else {
      setMessage(outcome.message);
      setUnresolved(outcome.kind === "uncertain" ? { action, direction } : undefined);
      setConflicted(outcome.kind === "conflict");
      if (outcome.kind === "uncertain" || (outcome.kind === "blocked" && outcome.partial === true)) setInterrupted(direction);
    }
  }

  async function traverse(direction: HistoryDirection) {
    const action = direction === "undo" ? nextUndo() : nextRedo();
    if (action === undefined || pending() || uncertain() || conflicted() || (interrupted() !== undefined && interrupted() !== direction)) return;
    const requestGeneration = generation;
    setPending(true);
    setMessage("");
    try {
      const outcome = await action.applyHistoryStep(direction);
      if (requestGeneration === generation) applyHistoryOutcome(action, direction, outcome);
    } catch {
      if (requestGeneration === generation) {
        setUnresolved({ action, direction });
        setInterrupted(direction);
        setMessage("Save outcome is uncertain. Read saved content before continuing.");
      }
    } finally {
      if (requestGeneration === generation) setPending(false);
    }
  }

  async function reconcile() {
    const retained = unresolved();
    if (retained === undefined || pending()) return;
    const requestGeneration = generation;
    setPending(true);
    try {
      const outcome = await retained.action.reconcile(retained.direction);
      if (requestGeneration === generation) applyHistoryOutcome(retained.action, retained.direction, outcome);
    } catch {
      if (requestGeneration === generation) setMessage("Saved content could not be read. History is retained; retry reads only.");
    } finally {
      if (requestGeneration === generation) setPending(false);
    }
  }

  return { nextUndo, nextRedo, pending, uncertain, conflicted, interrupted, unavailable, message, record, reset, block, traverse, reconcile };
}

export type BookHistory = ReturnType<typeof createBookHistory>;
