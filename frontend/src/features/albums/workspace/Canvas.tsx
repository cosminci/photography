import { For, Show, createEffect, createMemo, createSignal, on } from "solid-js";
import type { Country, Slot } from "../model/Workspace";
import type { Photo } from "../model/Photo";
import type { PlacementSession } from "./PlacementSession";
import { PhotoSlot } from "./PhotoSlot";
import type { PhotoChoice } from "./PhotoDrag";
import { albumAuthors, type Author } from "../model/Album";
import type { CaptionEditing } from "./PhotoCaption";
import { EditorialText } from "./EditorialText";
import { computeVisibleBox } from "../model/Layout";
import { CoverSurface } from "./CoverSurface";

export interface CanvasPhotos {
  readonly session: PlacementSession;
  readonly photos: readonly Photo[];
  readonly choice: PhotoChoice | undefined;
  readonly onChoose: (choice: PhotoChoice | undefined) => void;
  readonly unavailable: string | undefined;
  readonly ownershipUnavailable?: string | undefined;
  readonly readerOpen: boolean;
  readonly captions?: CaptionEditing;
  readonly onEditText?: (opener: HTMLButtonElement) => void;
  readonly textUnavailable?: string | undefined;
  readonly highlightedSlot?: string | undefined;
}

export const spreadWidth = 2381.102;
export const spreadHeight = 765.354;
export const spreadAspectRatio = spreadWidth / spreadHeight;
export const coverAspectRatio = 3;

export function SpreadCanvas(props: {
  slots: readonly Slot[];
  title: string;
  text: string;
  label: string;
  gear?: string | undefined;
  synopsisCountries?: readonly Country[] | undefined;
  editing?: CanvasPhotos;
}) {
  const [failedFlags, setFailedFlags] = createSignal<readonly string[]>([]);
  createEffect(
    on(
      () => props.synopsisCountries?.map((country) => country.id).join(","),
      () => setFailedFlags([]),
    ),
  );
  return (
    <div class="canvas-frame">
      <div
        class="spread-canvas-stage"
        role={props.editing !== undefined && !props.editing.readerOpen ? "group" : "img"}
        aria-label={`${props.label} composition`}
      >
        <svg
          class="spread-canvas"
          role="img"
          aria-label={`${props.label} template geometry`}
          viewBox={`0 0 ${String(spreadWidth)} ${String(spreadHeight)}`}
          style={{ "aspect-ratio": spreadAspectRatio }}
        >
          <rect width={spreadWidth} height={spreadHeight} fill="white" />
          <Show when={props.synopsisCountries !== undefined}>
            <For each={props.slots.filter((slot) => slot.kind === "text")}>
              {(slot) => (
                <rect
                  x={`${String(slot.x + slot.width / 2 - 20)}%`}
                  y="0"
                  width="40%"
                  height="100%"
                  fill="#282828"
                  role="img"
                  aria-label="Synopsis background"
                />
              )}
            </For>
          </Show>
          <For each={props.slots.map((slot) => slot.id)}>
            {(slotId) => (
              <Show when={props.slots.find((slot) => slot.id === slotId)}>
                {(slot) => (
                  <svg
                    x={`${String(computeVisibleBox(slot()).x)}%`}
                    y={`${String(computeVisibleBox(slot()).y)}%`}
                    width={`${String(computeVisibleBox(slot()).width)}%`}
                    height={`${String(computeVisibleBox(slot()).height)}%`}
                  >
                    <Show
                      when={slot().kind === "photo"}
                      fallback={
                        <foreignObject width="100%" height="100%">
                          <EditorialText
                            title={props.title}
                            text={props.text}
                            gear={props.gear}
                            isSynopsis={props.synopsisCountries !== undefined}
                            textWidth={props.synopsisCountries === undefined ? undefined : (20 / slot().width) * 100}
                          />
                        </foreignObject>
                      }
                    >
                      <rect width="100%" height="100%" fill="#dfebec" stroke="white" stroke-width="3" />
                    </Show>
                  </svg>
                )}
              </Show>
            )}
          </For>
          <Show when={props.synopsisCountries}>
            {(flags) => (
              <For each={props.slots.filter((slot) => slot.kind === "text")}>
                {(slot) => {
                  const calculateFlagStripY = () => ((slot.y + slot.height) / 100) * spreadHeight - 116;
                  const calculateFirstFlagX = () => ((slot.x + slot.width / 2) / 100) * spreadWidth - (flags().length * 46 - 4) / 2;
                  return (
                    <Show when={flags().length > 0}>
                      <g role="group" aria-label="Synopsis country flags">
                        <rect x={`${String(slot.x + slot.width / 2 - 20)}%`} y={calculateFlagStripY()} width="40%" height="44" fill="white" />
                        <For each={flags()}>
                          {(country, index) => (
                            <Show when={!failedFlags().includes(country.name)}>
                              <image
                                href={`/flags/${encodeURIComponent(country.code.toLowerCase())}.png`}
                                x={calculateFirstFlagX() + index() * 46}
                                y={calculateFlagStripY() + 8}
                                width="42"
                                height="28"
                                preserveAspectRatio="xMidYMid meet"
                                role="img"
                                aria-label={`${country.name} flag`}
                                onError={() => setFailedFlags((current) => [...current, country.name])}
                              />
                            </Show>
                          )}
                        </For>
                      </g>
                    </Show>
                  );
                }}
              </For>
            )}
          </Show>
        </svg>
        <Show when={props.editing !== undefined && !props.editing.readerOpen && props.editing.onEditText !== undefined}>
          <For each={props.slots.filter((slot) => slot.kind === "text").map((slot) => slot.id)}>
            {(slotId) => (
              <Show when={props.slots.find((slot) => slot.id === slotId)}>
                {(slot) => (
                  <button
                    type="button"
                    class="icon-button content-text-edit"
                    aria-label={props.label === "Synopsis" ? "Edit synopsis" : "Edit chapter description"}
                    title={props.label === "Synopsis" ? "Edit synopsis" : "Edit chapter description"}
                    style={{ left: `${String(slot().x + slot().width)}%`, top: `${String(slot().y)}%` }}
                    disabled={props.editing?.textUnavailable !== undefined}
                    aria-describedby={props.editing?.textUnavailable === undefined ? undefined : "content-edit-reason"}
                    onClick={(event) => props.editing?.onEditText?.(event.currentTarget)}
                  >
                    <svg viewBox="0 0 24 24" aria-hidden="true">
                      <path d="m15 4 5 5M4 20l5-1L20 8a2 2 0 0 0-5-5L4 14z" />
                    </svg>
                  </button>
                )}
              </Show>
            )}
          </For>
        </Show>
        <Show when={props.editing}>
          {(editing) => (
            <For each={props.slots.filter((slot) => slot.kind === "photo").map((slot) => slot.id)}>
              {(slotId, index) => (
                <Show when={props.slots.find((slot) => slot.id === slotId)}>
                  {(slot) => {
                    const computePhotoFrame = () => computeVisibleBox(slot());
                    const resolvePhotoContentBox = () => slot().presentation?.contentBox ?? slot();
                    return (
                      <div
                        class="spread-photo-frame"
                        style={{
                          left: `${String(computePhotoFrame().x)}%`,
                          top: `${String(computePhotoFrame().y)}%`,
                          width: `${String(computePhotoFrame().width)}%`,
                          height: `${String(computePhotoFrame().height)}%`,
                          "--caption-left": `${String((100 * (resolvePhotoContentBox().x - computePhotoFrame().x)) / computePhotoFrame().width)}%`,
                          "--caption-right": `${String((100 * (computePhotoFrame().x + computePhotoFrame().width - resolvePhotoContentBox().x - resolvePhotoContentBox().width)) / computePhotoFrame().width)}%`,
                          "--caption-top": `${String((100 * (resolvePhotoContentBox().y - computePhotoFrame().y)) / computePhotoFrame().height)}%`,
                          "--caption-bottom": `${String((100 * (computePhotoFrame().y + computePhotoFrame().height - resolvePhotoContentBox().y - resolvePhotoContentBox().height)) / computePhotoFrame().height)}%`,
                        }}
                      >
                        <SlotPhoto
                          slotId={slotId}
                          label={`Photo slot ${String(index() + 1)}`}
                          width={(spreadWidth * computePhotoFrame().width) / 100}
                          height={(spreadHeight * computePhotoFrame().height) / 100}
                          editing={editing()}
                        />
                      </div>
                    );
                  }}
                </Show>
              )}
            </For>
          )}
        </Show>
      </div>
      <Show when={failedFlags().length > 0}>
        <p role="alert">Flag artwork is unavailable for {failedFlags().join(", ")}.</p>
      </Show>
    </div>
  );
}

export function CoverCanvas(props: { title: string; year: number; authors: readonly Author[]; editing?: CanvasPhotos }) {
  const coverComposition = createMemo(() => {
    const placementSnapshot = props.editing?.session.snapshot();
    return placementSnapshot?.kind === "cover" ? placementSnapshot : undefined;
  });
  return (
    <div
      class="cover-canvas"
      role={props.editing !== undefined && !props.editing.readerOpen ? "group" : "img"}
      aria-label={`Cover: back on the left; front on the right. ${props.title}. ${getCoverCredits(props.authors)}`}
      aria-busy={coverComposition() === undefined}
      style={{ "aspect-ratio": coverComposition() === undefined ? coverAspectRatio : undefined }}
    >
      <Show when={coverComposition()}>
        {(cover) => (
          <CoverSurface
            geometry={cover().geometry}
            spineOwner={cover().spineOwner}
            back={
              <>
                <Show when={props.editing}>
                  {(editing) => (
                    <SlotPhoto
                      slotId={cover().backSlotId}
                      label="Back cover"
                      width={cover().geometry.back.width}
                      height={cover().geometry.back.height}
                      editing={editing()}
                    />
                  )}
                </Show>
                <span class="cover-side-label">Back cover</span>
              </>
            }
            front={
              <>
                <Show when={props.editing}>
                  {(editing) => (
                    <SlotPhoto
                      slotId={cover().frontSlotId}
                      label="Front cover"
                      width={cover().geometry.front.width}
                      height={cover().geometry.front.height}
                      editing={editing()}
                    />
                  )}
                </Show>
                <span class="cover-side-label">Front cover</span>
              </>
            }
          >
            <div
              class="cover-title"
              style={{
                left: `${String((100 * (cover().geometry.spineStart + cover().geometry.spineWidth)) / cover().geometry.width)}%`,
                "--cover-width": cover().geometry.width,
              }}
            >
              <h3>{props.title}</h3>
              <p>
                {getCoverCredits(props.authors)} · {props.year}
              </p>
            </div>
            <span class="cover-owner-indication">Spine/gutter: {cover().spineOwner === "front" ? "front cover" : "back cover"}</span>
          </CoverSurface>
        )}
      </Show>
    </div>
  );
}

export function getCoverCredits(authors: readonly Author[]): string {
  const orderedAuthors = albumAuthors.filter((author) => authors.includes(author));
  const lastAuthor = orderedAuthors.at(-1);
  if (lastAuthor === undefined) throw new Error("Cover attribution requires an author");
  if (orderedAuthors.length === 1) return `by ${lastAuthor}`;
  return `by ${orderedAuthors.slice(0, -1).join(", ")} & ${lastAuthor}`;
}

function SlotPhoto(props: { slotId: string; label: string; width: number; height: number; editing: CanvasPhotos }) {
  const findSlotPlacement = () => props.editing.session.placements().find((row) => row.slotId === props.slotId);
  return (
    <PhotoSlot
      slotId={props.slotId}
      label={props.label}
      width={props.width}
      height={props.height}
      placement={findSlotPlacement()}
      photo={props.editing.photos.find((photo) => photo.id === findSlotPlacement()?.photoId)}
      session={props.editing.session}
      choice={props.editing.choice}
      onChoose={props.editing.onChoose}
      unavailable={props.editing.unavailable}
      ownershipUnavailable={props.editing.ownershipUnavailable}
      readerOpen={props.editing.readerOpen}
      captions={props.editing.captions}
      highlighted={props.editing.highlightedSlot === props.slotId}
    />
  );
}
