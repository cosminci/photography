import { createMemo, createSignal, onCleanup } from "solid-js";
import { AcknowledgedWriteError, requiresReadback } from "../model/Album";
import { describeFailure } from "../model/Presentation";

type Completion<T> = { readonly kind: "idle" } | { readonly kind: "unrecorded"; readonly original: T } | { readonly kind: "recorded" };
interface Ownership {
  readonly kind: "current" | "requires_review";
  readonly authority: number | undefined;
  readonly reviewedAuthority: number | undefined;
}

export function createContentSave<T, Saved = T>(operations: {
  save: (draft: T) => Promise<Saved | undefined>;
  read: (draft: T) => Promise<Saved>;
  matchesSaved: (left: Saved, right: T) => boolean;
  onSaved: (saved: Saved, draft: T) => void;
  onCompleted?: (original: T, saved: Saved) => void;
  rebase?: (saved: Saved, original: T) => T;
  maybeAuthority?: (() => number | undefined) | undefined;
}) {
  const [draft, setDraft] = createSignal<{ original: T; edited: T }>();
  const [pending, setPending] = createSignal(false);
  const [recovery, setRecovery] = createSignal<"acknowledged" | "uncertain">();
  const [error, setError] = createSignal<string>();
  const [active, setActive] = createSignal(true);
  let ownership: Ownership = { kind: "current", authority: undefined, reviewedAuthority: undefined };
  let completion: Completion<T> = { kind: "idle" };
  onCleanup(() => {
    setActive(false);
  });
  const unavailable = createMemo(() =>
    pending() ? "Saving content. Please wait." : recovery() !== undefined ? "Read saved content before continuing." : undefined,
  );

  function begin(original: T) {
    const authority = operations.maybeAuthority?.();
    completion = { kind: "unrecorded", original };
    ownership = { kind: "current", authority, reviewedAuthority: authority };
    setDraft({ original, edited: original });
    setError(undefined);
  }

  function changeDraft(edited: T) {
    const retained = draft();
    if (retained !== undefined) setDraft({ ...retained, edited });
  }

  function cancel() {
    if (unavailable() !== undefined) return;
    completion = { kind: "idle" };
    setDraft(undefined);
    setError(undefined);
  }

  function publishSavedContent(saved: Saved, edited: T) {
    setRecovery("acknowledged");
    try {
      if (completion.kind === "unrecorded" && (operations.maybeAuthority === undefined || ownership.authority === operations.maybeAuthority())) {
        operations.onCompleted?.(completion.original, saved);
        completion = { kind: "recorded" };
      }
      operations.onSaved(saved, edited);
    } catch (cause) {
      throw new AcknowledgedWriteError("The saved result could not be published. Read saved content again.", { cause });
    }
    setRecovery(undefined);
    setError(undefined);
    setDraft(undefined);
  }

  async function reconcile() {
    const retained = draft();
    if (!active() || retained === undefined || pending()) return;
    setPending(true);
    const maybeObservedAuthority = operations.maybeAuthority?.();
    try {
      const saved = await operations.read(retained.edited);
      if (!active()) return;
      if (operations.maybeAuthority !== undefined && maybeObservedAuthority !== operations.maybeAuthority()) {
        setError("Editing ownership changed while reading saved content. The draft is retained. Read saved content again.");
        return;
      }
      if (recovery() === "acknowledged" || operations.matchesSaved(saved, retained.edited)) publishSavedContent(saved, retained.edited);
      else {
        if (operations.rebase !== undefined) completion = { kind: "unrecorded", original: operations.rebase(saved, retained.original) };
        ownership = { ...ownership, reviewedAuthority: maybeObservedAuthority };
        setRecovery(undefined);
        setError("The draft is not saved. Review it before saving again.");
      }
    } catch (failure) {
      if (!active()) return;
      setError(`Saved content could not be read. The draft is retained. ${describeFailure(failure)}`);
    } finally {
      setPending(false);
    }
  }

  async function commit(reviewed = false) {
    const retained = draft();
    if (!active() || retained === undefined || pending()) return;
    if (operations.maybeAuthority !== undefined) {
      const maybeCurrentAuthority = operations.maybeAuthority();
      if (maybeCurrentAuthority === undefined) {
        requireOwnershipReview();
        setError("Editing ownership is unavailable. The draft is retained.");
        return;
      }
      if (maybeCurrentAuthority !== ownership.authority) requireOwnershipReview();
      if (ownership.kind === "requires_review") {
        if (!reviewed) {
          setError("Editing ownership changed. Read saved content and explicitly review the draft before saving.");
          return;
        }
        if (ownership.reviewedAuthority !== maybeCurrentAuthority) {
          setRecovery("uncertain");
          await reconcile();
          return;
        }
        ownership = { kind: "current", authority: maybeCurrentAuthority, reviewedAuthority: maybeCurrentAuthority };
      }
    }
    if (recovery() !== undefined) {
      await reconcile();
      return;
    }
    setPending(true);
    setError(undefined);
    try {
      const saved = await operations.save(retained.edited);
      if (!active()) return;
      if (saved !== undefined) publishSavedContent(saved, retained.edited);
      else setRecovery("acknowledged");
    } catch (failure) {
      if (!active()) return;
      if (failure instanceof AcknowledgedWriteError) setRecovery("acknowledged");
      else if (requiresReadback(failure)) {
        setRecovery("uncertain");
        setError("Save outcome is uncertain. Read saved content before trying again.");
      } else setError(describeFailure(failure));
    } finally {
      setPending(false);
    }
    if (recovery() === "acknowledged") await reconcile();
  }

  function requireOwnershipReview() {
    ownership = { ...ownership, kind: "requires_review" };
  }

  return { draft, pending, recovery, error, unavailable, begin, changeDraft, cancel, commit, reconcile };
}

export type ContentSave<T, Saved = T> = ReturnType<typeof createContentSave<T, Saved>>;
