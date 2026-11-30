import { For, Show, createEffect, createMemo, createUniqueId, onCleanup, untrack } from "solid-js";
import { albumAuthors, type Author } from "../model/Album";
import { createContentSave } from "./ContentSave";

export function AlbumAuthors(props: {
  authors: readonly Author[];
  save: (authors: readonly Author[]) => Promise<readonly Author[]>;
  read: () => Promise<readonly Author[]>;
  unavailable: string | undefined;
  onBlock: (reason: string | undefined) => void;
  onCompleted?: (before: readonly Author[], after: readonly Author[]) => void;
  maybeAuthority?: () => number | undefined;
}) {
  const feedback = createUniqueId();
  let group!: HTMLDivElement;
  let opener!: HTMLButtonElement;
  function restoreFocus() {
    queueMicrotask(() => {
      if (document.activeElement === document.body || group.contains(document.activeElement)) {
        if (opener.disabled) group.focus();
        else opener.focus();
      }
    });
  }
  const authorsSave = createContentSave({
    maybeAuthority: untrack(() => props.maybeAuthority),
    save: (authors: readonly Author[]) => props.save(authors),
    read: () => props.read(),
    matchesSaved: (left, right) => left.length === right.length && left.every((author) => right.includes(author)),
    rebase: (saved) => saved,
    onSaved: restoreFocus,
    onCompleted: (before, after) => props.onCompleted?.(before, after),
  });
  const reason = createMemo(() => authorsSave.unavailable() ?? props.unavailable);
  const selection = createMemo(() => authorsSave.draft()?.edited ?? props.authors);
  const finalAuthor = createMemo(() => (selection().length === 1 ? selection()[0] : undefined));
  const finalReasonId = createMemo(() => {
    const author = finalAuthor();
    return author === undefined ? undefined : `${feedback}-${author}`;
  });
  createEffect(() => {
    if (
      authorsSave.error() !== undefined &&
      !authorsSave.pending() &&
      (document.activeElement === document.body || group.contains(document.activeElement))
    )
      group.focus();
  });
  createEffect(() => {
    props.onBlock(authorsSave.draft() === undefined ? undefined : (authorsSave.unavailable() ?? "Resolve the author save before leaving."));
  });
  onCleanup(() => {
    props.onBlock(undefined);
  });
  return (
    <div
      ref={(element) => {
        group = element;
      }}
      class="album-author-selector"
      role="group"
      aria-label="Album authors"
      aria-busy={authorsSave.pending()}
      tabindex="-1"
      aria-describedby={authorsSave.error() !== undefined ? feedback : finalReasonId()}
    >
      <div class="workspace-mode workspace-authors">
        <For each={albumAuthors}>
          {(author) => {
            const isFinalAuthor = () => finalAuthor() === author;
            const selectionBlockReason = () => reason() ?? (isFinalAuthor() ? "Choose at least one author." : undefined);
            return (
              <button
                type="button"
                aria-label={author}
                aria-pressed={selection().includes(author)}
                disabled={selectionBlockReason() !== undefined}
                aria-describedby={selectionBlockReason() === undefined ? undefined : `${feedback}-${author}`}
                onClick={(event) => {
                  opener = event.currentTarget;
                  const selected = albumAuthors.filter((candidate) =>
                    candidate === author ? !selection().includes(candidate) : selection().includes(candidate),
                  );
                  authorsSave.begin(props.authors);
                  authorsSave.changeDraft(selected);
                  void authorsSave.commit();
                }}
              >
                {author}
                <Show when={selectionBlockReason()}>
                  {(message) => (
                    <span class="visually-hidden" id={`${feedback}-${author}`}>
                      {message()}
                    </span>
                  )}
                </Show>
              </button>
            );
          }}
        </For>
      </div>
      <Show when={authorsSave.error()}>
        {(message) => (
          <div role="alert" class="author-inline-feedback" id={feedback}>
            {message()}{" "}
            <button
              type="button"
              class="gear-manage-link"
              disabled={authorsSave.pending()}
              aria-describedby={feedback}
              onClick={() => {
                if (authorsSave.recovery() !== undefined) void authorsSave.reconcile();
                else void authorsSave.commit(true);
              }}
            >
              {authorsSave.recovery() === undefined ? "Retry authors" : "Read saved authors"}
            </button>
          </div>
        )}
      </Show>
    </div>
  );
}
