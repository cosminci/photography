import { Show, createEffect, createMemo, createRoot, createSignal, createUniqueId, onCleanup, onMount, untrack } from "solid-js";
import { createContentSave, type ContentSave } from "./ContentSave";
import type { Photo } from "../model/Photo";
import type { CaptionCorner } from "../model/Placement";

export interface CaptionState {
  readonly photoId: string;
  readonly save: ContentSave<string>;
}

export function createCaptionEditing(operations: {
  save: (photoId: string, text: string) => Promise<void>;
  read: (photoId: string) => Promise<string>;
  onBlock: (photoId: string, reason: string | undefined) => void;
  maybeAuthority?: () => number | undefined;
  onCompleted?: (photoId: string, before: string, after: string) => void;
}) {
  const [sessions, setSessions] = createSignal<readonly CaptionState[]>([]);
  const [requestedFocus, setRequestedFocus] = createSignal<string>();
  const focus = {
    requested: requestedFocus,
    request: (photoId: string) => {
      setRequestedFocus(photoId);
    },
    clear: () => {
      setRequestedFocus(undefined);
    },
  };
  const retained = new Map<string, { save: ContentSave<string>; dispose: () => void }>();
  onCleanup(() => {
    for (const state of retained.values()) state.dispose();
  });
  function getPhotoSave(photoId: string) {
    const existing = retained.get(photoId);
    if (existing !== undefined) return existing.save;
    const state = createRoot((dispose) => {
      const photoSave = createContentSave<string>({
        maybeAuthority: operations.maybeAuthority,
        save: async (text) => {
          await operations.save(photoId, text);
          return undefined;
        },
        read: () => operations.read(photoId),
        matchesSaved: (left, right) => left === right,
        rebase: (saved) => saved,
        onSaved: () => undefined,
        onCompleted: (before, after) => operations.onCompleted?.(photoId, before, after),
      });
      createEffect(() => {
        operations.onBlock(
          photoId,
          photoSave.draft() === undefined ? undefined : (photoSave.unavailable() ?? "Finish the caption edit before leaving."),
        );
      });
      return { save: photoSave, dispose };
    });
    retained.set(photoId, state);
    setSessions((current) => [...current, { photoId, save: state.save }]);
    return state.save;
  }
  return { getPhotoSave, sessions, focus };
}
export type CaptionEditing = ReturnType<typeof createCaptionEditing>;

export function PhotoCaption(props: {
  photo: Pick<Photo, "id" | "filename" | "caption">;
  corner: CaptionCorner;
  readerOpen: boolean;
  unavailable: string | undefined;
  ownershipUnavailable?: string | undefined;
  editing: CaptionEditing;
}) {
  const feedback = createUniqueId();
  const photoId = untrack(() => props.photo.id);
  const captionEditing = untrack(() => props.editing);
  const selection = window.getSelection();
  let captionElement!: HTMLDivElement;
  let composing = false;
  let departureRequested = false;
  const captionSave = captionEditing.getPhotoSave(photoId);
  const text = createMemo(() => props.photo.caption ?? "");
  const editing = createMemo(() => captionSave.draft() !== undefined);
  const editable = createMemo(() => !props.readerOpen);
  const reason = createMemo(
    () =>
      props.ownershipUnavailable ??
      captionSave.unavailable() ??
      (editable() && selection === null ? "Caption editing is not supported by this browser." : editing() ? undefined : props.unavailable),
  );
  createEffect(() => {
    if (!editing()) captionElement.textContent = text() === "" && editable() ? "Add caption" : text();
  });
  onMount(() => {
    const retained = captionSave.draft();
    if (retained !== undefined) renderDraft(retained.edited);
    window.addEventListener("pointermove", commitWhenPointerLeaves);
  });
  createEffect(() => {
    if (captionEditing.focus.requested() === photoId) {
      captionElement.focus();
      captionEditing.focus.clear();
    }
  });
  onCleanup(() => {
    window.removeEventListener("pointermove", commitWhenPointerLeaves);
    if (editing() && document.activeElement === captionElement) captionEditing.focus.request(photoId);
  });
  function readText() {
    if (selection === null) return undefined;
    const ranges = Array.from({ length: selection.rangeCount }, (_, index) => selection.getRangeAt(index).cloneRange());
    try {
      selection.selectAllChildren(captionElement);
      return selection.toString();
    } finally {
      selection.removeAllRanges();
      for (const range of ranges) selection.addRange(range);
    }
  }
  function readInput() {
    const value = readText();
    if (value !== undefined) captionSave.changeDraft(value);
  }
  function renderDraft(value: string) {
    captionElement.textContent = value === "" || value.endsWith("\n") ? `${value}\n` : value;
  }
  function commitWhenPointerLeaves(event: PointerEvent) {
    if (!editable() || !editing()) return;
    const box = captionElement.getBoundingClientRect();
    if (event.clientX < box.left || event.clientX > box.right || event.clientY < box.top || event.clientY > box.bottom) commit();
  }

  function begin() {
    if (selection === null || !editable() || editing() || reason() !== undefined) return;
    captionSave.begin(text());
    composing = false;
    departureRequested = false;
    renderDraft(text());
    captionElement.focus();
    selection.selectAllChildren(captionElement);
    selection.collapseToEnd();
  }

  function commit() {
    const draft = captionSave.draft();
    if (draft === undefined || captionSave.error() !== undefined || reason() !== undefined) return;
    if (composing) {
      departureRequested = true;
      return;
    }
    if (draft.edited === draft.original) captionSave.cancel();
    else void captionSave.commit();
  }

  return (
    <>
      <div
        ref={(element) => {
          captionElement = element;
        }}
        class="photo-caption"
        classList={{ "photo-caption-empty": text() === "" && !editing() }}
        data-corner={props.corner}
        role={editing() ? "textbox" : editable() ? "button" : undefined}
        aria-label={
          editing()
            ? `Caption for ${props.photo.filename}`
            : editable()
              ? `${text() === "" ? "Add" : "Edit"} caption for ${props.photo.filename}`
              : undefined
        }
        aria-multiline={editing() ? true : undefined}
        aria-disabled={editable() && reason() !== undefined ? true : undefined}
        aria-describedby={reason() === undefined && captionSave.error() === undefined ? undefined : feedback}
        tabindex={editable() ? 0 : undefined}
        contentEditable={editable() && editing() && reason() === undefined ? "plaintext-only" : false}
        onClick={begin}
        onInput={() => {
          if (!composing) readInput();
        }}
        onCompositionStart={() => {
          composing = true;
        }}
        onCompositionEnd={() => {
          composing = false;
          readInput();
          if (departureRequested) {
            departureRequested = false;
            commit();
          }
        }}
        onBlur={commit}
        onKeyDown={(event) => {
          if (editing()) {
            event.stopPropagation();
            if (event.key === "Escape") {
              event.preventDefault();
              if (captionSave.unavailable() === undefined) {
                composing = false;
                departureRequested = false;
                captionSave.cancel();
              }
            }
          } else if (event.key === "Enter" || event.key === " ") {
            event.preventDefault();
            begin();
          }
        }}
      />
      <Show when={reason() !== undefined || captionSave.error() !== undefined}>
        <div id={feedback} class={captionSave.error() === undefined ? "control-help" : "caption-feedback"}>
          <Show when={reason()}>{(message) => <span role="status">{message()}</span>}</Show>
          <Show when={captionSave.error()}>{(message) => <span role="alert">{message()}</span>}</Show>
          <Show when={captionSave.error()}>
            <button
              type="button"
              disabled={captionSave.pending()}
              aria-describedby={feedback}
              onClick={() => {
                captionElement.focus();
                void captionSave.commit(true);
              }}
            >
              {captionSave.recovery() === undefined ? "Retry caption" : "Read saved caption"}
            </button>
          </Show>
        </div>
      </Show>
    </>
  );
}
