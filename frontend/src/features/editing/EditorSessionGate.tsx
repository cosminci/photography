import { Show, createEffect, createSignal, createUniqueId, onCleanup, onMount, type JSX } from "solid-js";
import type { EditorSession } from "./EditorSession";

function SessionDialog(props: { title: string; children: JSX.Element }) {
  const heading = createUniqueId();
  let dialog: HTMLDialogElement;
  onMount(() => {
    dialog.showModal();
  });
  onCleanup(() => {
    dialog.close();
  });
  return (
    <dialog
      ref={(element) => {
        dialog = element;
      }}
      class="album-dialog session-dialog"
      aria-labelledby={heading}
      onCancel={(event) => {
        event.preventDefault();
      }}
    >
      <header class="dialog-heading">
        <h2 id={heading}>{props.title}</h2>
      </header>
      {props.children}
    </dialog>
  );
}

export function EditorSessionGate(props: {
  session: Pick<EditorSession, "opened" | "blocked" | "available" | "reconnect" | "expired" | "dismissExpiry">;
  children: JSX.Element;
}) {
  const [lingering, setLingering] = createSignal(false);
  createEffect(() => {
    setLingering(false);
    if (props.session.available() || props.session.blocked()) return;
    const timer = setTimeout(() => {
      setLingering(true);
    }, 2_000);
    onCleanup(() => {
      clearTimeout(timer);
    });
  });
  return (
    <>
      <Show
        when={props.session.opened()}
        fallback={
          <header class="topbar">
            <span class="brand">Album Layout Studio</span>
          </header>
        }
      >
        <div class="session-application" hidden={props.session.blocked()} inert={props.session.blocked()}>
          {props.children}
        </div>
      </Show>
      <div class="connection-status" role="status">
        <Show
          when={lingering()}
          fallback={
            <Show when={props.session.available() && props.session.expired()}>
              Your editing lease expired. Review retained drafts.
              <button
                type="button"
                class="secondary"
                onClick={() => {
                  props.session.dismissExpiry();
                }}
              >
                Dismiss
              </button>
            </Show>
          }
        >
          {props.session.opened() ? "Connection lost. Editing is paused." : "Connecting…"}
          <button
            type="button"
            class="secondary"
            onClick={() => {
              void props.session.reconnect();
            }}
          >
            Retry now
          </button>
        </Show>
      </div>
      <Show when={props.session.blocked()}>
        <SessionDialog title="Already open in another tab">
          <p role="status">Return to the other tab, or close it to continue here.</p>
          <div class="dialog-actions">
            <button
              type="button"
              aria-label="Reconnect browser"
              onClick={() => {
                void props.session.reconnect();
              }}
            >
              Reconnect
            </button>
          </div>
        </SessionDialog>
      </Show>
    </>
  );
}
