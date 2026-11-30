import { For, Show, createEffect, createMemo, createSignal, createUniqueId, onCleanup } from "solid-js";
import type { Photo } from "../model/Photo";
import { captionCorners, type Placement, type PlacementEdit, type PhotoTransform } from "../model/Placement";
import { PhotoCaption, type CaptionEditing } from "./PhotoCaption";
import { boundTransform, panTransform } from "./PlacementCrop";
import { SavedPhoto } from "./SavedPhoto";
import { photoDragFeedback, photoDragType, readPhotoChoice, startPhotoDrag, type PhotoChoice } from "./PhotoDrag";
import type { PlacementSession } from "./PlacementSession";
import "./placement.css";

const cornerIcons = {
  top_left: { label: "Top left", path: "M5 5h6v3H5z" },
  top_right: { label: "Top right", path: "M13 5h6v3h-6z" },
  bottom_left: { label: "Bottom left", path: "M5 16h6v3H5z" },
  bottom_right: { label: "Bottom right", path: "M13 16h6v3h-6z" },
};

export function PhotoSlot(props: {
  slotId: string;
  label: string;
  width: number;
  height: number;
  placement: Placement | undefined;
  photo: Photo | undefined;
  session: PlacementSession;
  choice: PhotoChoice | undefined;
  onChoose: (choice: PhotoChoice | undefined) => void;
  unavailable: string | undefined;
  ownershipUnavailable?: string | undefined;
  readerOpen: boolean;
  captions?: CaptionEditing | undefined;
  highlighted?: boolean | undefined;
}) {
  const reasonId = createUniqueId();
  const placementUnavailableReason = createMemo(() => props.unavailable ?? props.session.unavailable());
  const actionUnavailableReason = createMemo(() => placementUnavailableReason() ?? props.session.navigationReason());
  const [dragError, setDragError] = createSignal(false);
  const [mediaFailed, setMediaFailed] = createSignal(false);
  const [mediaRetry, setMediaRetry] = createSignal(0);
  const isMovingPlacement = createMemo(() => props.choice?.kind === "move" && props.choice.placementId === props.placement?.id);
  const captionPlacement = createMemo(() => {
    const placement = props.placement;
    const photo = props.photo;
    return placement?.kind === "spread" && photo !== undefined ? { placement, photo } : undefined;
  });
  const alternativeCorners = createMemo(() => {
    const placement = props.placement;
    return placement?.kind === "spread" ? captionCorners.filter((corner) => corner !== placement.captionCorner) : [];
  });
  let image: HTMLImageElement | undefined;
  let surface!: HTMLButtonElement;
  let frame!: HTMLDivElement;
  createEffect(() => {
    if (props.highlighted === true) frame.focus();
  });
  let pendingAdjustment: { timer: ReturnType<typeof setTimeout>; id: string; transform: PhotoTransform } | undefined;
  let pointerPan: { x: number; y: number; transform: PhotoTransform; original: PhotoTransform; id: string } | undefined;
  function completePendingAdjustment() {
    if (pendingAdjustment === undefined) return;
    clearTimeout(pendingAdjustment.timer);
    const { id, transform } = pendingAdjustment;
    pendingAdjustment = undefined;
    props.session.complete(id, transform);
  }
  onCleanup(() => {
    if (pendingAdjustment !== undefined) clearTimeout(pendingAdjustment.timer);
  });

  function adjustPhotoTransform(transform: PhotoTransform, { saveImmediately = false } = {}) {
    const photo = props.photo;
    const placement = props.placement;
    if (photo === undefined || placement === undefined) return;
    const boundedTransform = boundTransform(photo, props, transform);
    props.session.preview(placement.id, boundedTransform);
    if (saveImmediately) {
      if (pendingAdjustment !== undefined) clearTimeout(pendingAdjustment.timer);
      pendingAdjustment = undefined;
      props.session.complete(placement.id, boundedTransform);
    } else {
      if (pendingAdjustment !== undefined) clearTimeout(pendingAdjustment.timer);
      pendingAdjustment = { id: placement.id, transform: boundedTransform, timer: setTimeout(completePendingAdjustment, 250) };
    }
  }

  function placeChosenPhoto(choice: PhotoChoice | undefined) {
    if (choice === undefined || placementUnavailableReason() !== undefined) return;
    completePendingAdjustment();
    const command =
      choice.kind === "photo"
        ? { operation: "place" as const, photoId: choice.photoId, slotId: props.slotId }
        : { operation: "move" as const, placementId: choice.placementId, slotId: props.slotId };
    void applyEditAndRestoreFocus(command);
    props.onChoose(undefined);
  }

  async function applyEditAndRestoreFocus(command: PlacementEdit) {
    await props.session.edit(command);
    document.getElementById(`photo-slot-${props.slotId}`)?.focus();
  }

  function nudgeTransformByKey(event: KeyboardEvent) {
    const placement = props.placement;
    if (placement === undefined || event.altKey || event.ctrlKey || event.metaKey) return;
    const { transform } = placement;
    const transformsByKey: Record<string, PhotoTransform> = {
      ArrowLeft: panTransform(transform, { x: -12, y: 0 }),
      ArrowRight: panTransform(transform, { x: 12, y: 0 }),
      ArrowUp: panTransform(transform, { x: 0, y: -12 }),
      ArrowDown: panTransform(transform, { x: 0, y: 12 }),
      "+": { ...transform, zoom: Math.min(5, transform.zoom + 0.1) },
      "=": { ...transform, zoom: Math.min(5, transform.zoom + 0.1) },
      "-": { ...transform, zoom: Math.max(1, transform.zoom - 0.1) },
    };
    const nextTransform = transformsByKey[event.key];
    if (nextTransform === undefined) return;
    event.preventDefault();
    event.stopPropagation();
    adjustPhotoTransform(nextTransform);
  }

  return (
    <div
      ref={(element) => {
        frame = element;
      }}
      id={`photo-frame-${props.slotId}`}
      class="photo-slot"
      classList={{ "photo-slot-moving": isMovingPlacement(), "photo-slot-highlighted": props.highlighted === true }}
      role="group"
      aria-label={props.label}
      aria-current={props.highlighted === true ? "true" : undefined}
      tabIndex={props.highlighted === true ? -1 : undefined}
    >
      <button
        ref={(element) => {
          surface = element;
        }}
        type="button"
        id={`photo-slot-${props.slotId}`}
        class="photo-slot-surface"
        aria-hidden={props.readerOpen ? true : undefined}
        aria-label={`${props.label}${props.photo === undefined ? ": empty" : `: ${props.photo.filename}`}`}
        aria-describedby={props.readerOpen ? undefined : placementUnavailableReason() === undefined ? `${reasonId}-help` : reasonId}
        disabled={props.readerOpen || placementUnavailableReason() !== undefined}
        onClick={() => {
          placeChosenPhoto(props.choice);
        }}
        onDragOver={(event) => {
          if (placementUnavailableReason() === undefined && event.dataTransfer?.types.includes(photoDragType) === true) event.preventDefault();
        }}
        onDrop={(event) => {
          event.preventDefault();
          placeChosenPhoto(readPhotoChoice(event.dataTransfer?.getData(photoDragType) ?? ""));
        }}
        onWheel={(event) => {
          if (props.readerOpen || placementUnavailableReason() !== undefined || props.placement === undefined) return;
          event.preventDefault();
          const transform = props.placement.transform;
          adjustPhotoTransform({ ...transform, zoom: Math.max(1, Math.min(5, transform.zoom - event.deltaY * 0.002)) });
        }}
        onKeyDown={nudgeTransformByKey}
        onBlur={completePendingAdjustment}
        onPointerDown={(event) => {
          if (event.button !== 0 || props.placement === undefined || props.photo === undefined || props.choice !== undefined) return;
          completePendingAdjustment();
          pointerPan = {
            x: event.clientX,
            y: event.clientY,
            transform: boundTransform(props.photo, props, props.placement.transform),
            original: props.placement.transform,
            id: props.placement.id,
          };
          surface.setPointerCapture(event.pointerId);
        }}
        onPointerMove={(event) => {
          if (pointerPan === undefined || props.photo === undefined) return;
          const box = surface.getBoundingClientRect();
          const transform = boundTransform(
            props.photo,
            props,
            panTransform(pointerPan.transform, {
              x: ((event.clientX - pointerPan.x) * props.width) / box.width,
              y: ((event.clientY - pointerPan.y) * props.height) / box.height,
            }),
          );
          props.session.preview(pointerPan.id, transform);
        }}
        onPointerUp={() => {
          if (pointerPan === undefined || props.placement === undefined) return;
          props.session.complete(pointerPan.id, props.placement.transform);
          pointerPan = undefined;
        }}
        onPointerCancel={() => {
          if (pointerPan === undefined) return;
          props.session.restore(pointerPan.id, pointerPan.original);
          pointerPan = undefined;
        }}
      >
        <Show when={props.photo}>
          {(photo) => (
            <Show when={props.placement}>
              {(placement) => (
                <SavedPhoto
                  photo={photo()}
                  transform={placement().transform}
                  width={props.width}
                  height={props.height}
                  retry={mediaRetry()}
                  onImage={(element) => {
                    image = element;
                  }}
                  onError={() => setMediaFailed(true)}
                />
              )}
            </Show>
          )}
        </Show>
      </button>
      <Show when={mediaFailed()}>
        <div class="caption-feedback" role="alert">
          Photograph could not be loaded.
          <button
            type="button"
            onClick={() => {
              setMediaFailed(false);
              setMediaRetry((value) => value + 1);
            }}
          >
            Retry photograph
          </button>
        </div>
      </Show>
      <Show when={captionPlacement()}>
        {(content) => (
          <Show
            when={props.captions}
            fallback={
              <div class="photo-caption" data-corner={content().placement.captionCorner}>
                {content().photo.caption}
              </div>
            }
          >
            {(captions) => (
              <Show when={content().photo.id} keyed>
                <PhotoCaption
                  photo={content().photo}
                  corner={content().placement.captionCorner}
                  readerOpen={props.readerOpen}
                  unavailable={actionUnavailableReason()}
                  ownershipUnavailable={props.ownershipUnavailable}
                  editing={captions()}
                />
              </Show>
            )}
          </Show>
        )}
      </Show>
      <Show when={!props.readerOpen}>
        <span id={`${reasonId}-help`} class="control-help">
          Choose a collection photo, then activate a slot. Pan with arrows; zoom with + or −.
        </span>
        <Show when={placementUnavailableReason()}>
          {(message) => (
            <span id={reasonId} class="control-help">
              {message()}
            </span>
          )}
        </Show>
        <Show when={actionUnavailableReason()}>
          {(message) => (
            <span id={`${reasonId}-action`} class="control-help">
              {message()}
            </span>
          )}
        </Show>
        <Show when={props.placement}>
          {(placement) => (
            <div class="photo-slot-actions" role="group" aria-label={`Actions for ${props.label}`}>
              <button
                type="button"
                class="photo-slot-action"
                draggable={actionUnavailableReason() === undefined ? "true" : "false"}
                aria-label={`Move photo from ${props.label}`}
                aria-pressed={isMovingPlacement()}
                title="Drag to move or swap. Keyboard: activate, then choose a destination."
                disabled={actionUnavailableReason() !== undefined}
                aria-describedby={actionUnavailableReason() === undefined ? undefined : `${reasonId}-action`}
                onDragStart={(event) => {
                  setDragError(
                    !startPhotoDrag(
                      event,
                      { kind: "move", placementId: placement().id },
                      {
                        image,
                        frame: surface,
                        mirrored: placement().transform.mirrored,
                      },
                    ),
                  );
                }}
                onClick={(event) => {
                  if (event.detail === 0) {
                    setDragError(false);
                    props.onChoose({ kind: "move", placementId: placement().id });
                  }
                }}
              >
                <svg viewBox="0 0 24 24" aria-hidden="true">
                  <path d="M8 12V6a1.5 1.5 0 0 1 3 0v5-7a1.5 1.5 0 0 1 3 0v7-6a1.5 1.5 0 0 1 3 0v7-3a1.5 1.5 0 0 1 3 0v7c0 3-2 5-5 5h-3c-2 0-3-1-4-3l-3-5a1.5 1.5 0 0 1 2-2l1 1Z" />
                </svg>
              </button>
              <button
                type="button"
                class="photo-slot-action"
                aria-label={`Mirror photo in ${props.label}`}
                aria-pressed={placement().transform.mirrored}
                title="Mirror photo"
                disabled={placementUnavailableReason() !== undefined}
                aria-describedby={placementUnavailableReason() === undefined ? undefined : reasonId}
                onClick={() => {
                  adjustPhotoTransform({ ...placement().transform, mirrored: !placement().transform.mirrored }, { saveImmediately: true });
                }}
              >
                <svg viewBox="0 0 24 24" aria-hidden="true">
                  <path d="M12 3v18M9 6 3 18h6ZM15 6l6 12h-6Z" />
                </svg>
              </button>
              <button
                type="button"
                class="photo-slot-action"
                aria-label={`Remove photo from ${props.label}`}
                title="Remove photo"
                disabled={actionUnavailableReason() !== undefined}
                aria-describedby={actionUnavailableReason() === undefined ? undefined : `${reasonId}-action`}
                onClick={() => {
                  void applyEditAndRestoreFocus({ operation: "remove", placementId: placement().id });
                }}
              >
                <svg viewBox="0 0 24 24" aria-hidden="true">
                  <path d="m6 6 12 12M6 18 18 6" />
                </svg>
              </button>
              <Show when={placement().kind === "spread"}>
                <div class="photo-caption-actions" role="group" aria-label="Move caption">
                  <For each={alternativeCorners()}>
                    {(corner) => (
                      <button
                        type="button"
                        class="photo-slot-action"
                        aria-label={`Move caption to ${cornerIcons[corner].label.toLowerCase()}`}
                        title={cornerIcons[corner].label}
                        disabled={actionUnavailableReason() !== undefined}
                        aria-describedby={actionUnavailableReason() === undefined ? undefined : `${reasonId}-action`}
                        onClick={() => {
                          void applyEditAndRestoreFocus({ operation: "captionCorner", placementId: placement().id, captionCorner: corner });
                        }}
                      >
                        <svg viewBox="0 0 24 24" aria-hidden="true">
                          <rect x="3" y="3" width="18" height="18" rx="1" />
                          <path d={cornerIcons[corner].path} />
                        </svg>
                      </button>
                    )}
                  </For>
                </div>
              </Show>
            </div>
          )}
        </Show>
        <Show when={dragError()}>
          <span class="photo-drag-feedback" role="alert">
            {photoDragFeedback}
          </span>
        </Show>
      </Show>
    </div>
  );
}
