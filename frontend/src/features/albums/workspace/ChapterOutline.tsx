import { For, Show, createEffect, createMemo, createSignal, on, onCleanup, onMount } from "solid-js";
import type { Chapter, Slot, Spread } from "../model/Workspace";
import { findSelection, findSpreadNavigation } from "./WorkspaceSelection";
import { spreadAspectRatio, spreadWidth, spreadHeight } from "./Canvas";
import type { Photo } from "../model/Photo";
import type { SpreadPlacement } from "../model/Placement";
import { SavedPhoto } from "./SavedPhoto";
import { computeVisibleBox } from "../model/Layout";

export function ChapterOutline(props: {
  albumId: string;
  chapters: readonly Pick<Chapter, "id" | "name">[];
  spreads: readonly Spread[];
  photos?: readonly Photo[];
  onRetry?: () => void;
  part: string | null;
  creationReason: string | undefined;
  unavailable: string | undefined;
  destructiveUnavailable?: string | undefined;
  onAdd: (chapterId: string, spreadId: string, opener: HTMLButtonElement) => void;
  onMove: (spreadId: string, direction: "earlier" | "later", opener: HTMLButtonElement) => void;
  onDelete: (spreadId: string, opener: HTMLButtonElement) => void;
  onSelect: (part: string | null) => void;
  onCreate: (opener: HTMLButtonElement) => void;
}) {
  const [mediaFailed, setMediaFailed] = createSignal(false);
  const [mediaRetry, setMediaRetry] = createSignal(0);
  const hasMissingPhotos = createMemo(
    () =>
      props.photos !== undefined &&
      props.spreads.some((spread) => spread.placements.some((placement) => props.photos?.some((photo) => photo.id === placement.photoId) !== true)),
  );
  const selection = createMemo(() => findSelection(props.spreads, props.part));
  const selectedSpread = createMemo(() => {
    const selected = selection();
    return selected.kind === "spread" ? selected.spread : undefined;
  });
  const navigation = createMemo(() => findSpreadNavigation(props.spreads, selection()));
  const spreadActionReasons = createMemo(() => explainSpreadActions(props.spreads, selectedSpread(), props.unavailable));
  const spreadPositionLabel = createMemo(() =>
    navigation().position === undefined ? "Choose a spread" : `Spread ${String(navigation().position)} / ${String(navigation().total)}`,
  );
  let spreadStripElement: HTMLElement;
  let isMounted = true;
  function revealSelectedSpread() {
    if (!isMounted) return;
    const selectedPageControl = spreadStripElement.querySelector('[aria-current="page"]');
    if (selectedPageControl === null) return;
    const bounds = selectedPageControl.getBoundingClientRect();
    spreadStripElement.scrollLeft +=
      bounds.left - spreadStripElement.getBoundingClientRect().left - (spreadStripElement.clientWidth - bounds.width) / 2;
  }
  createEffect(
    on(
      () => props.part,
      () => {
        queueMicrotask(revealSelectedSpread);
      },
    ),
  );
  onMount(() => {
    const observer = new ResizeObserver(revealSelectedSpread);
    observer.observe(spreadStripElement);
    onCleanup(() => {
      observer.disconnect();
    });
  });
  onCleanup(() => {
    isMounted = false;
  });

  return (
    <aside class="spread-navigator" aria-label="Spread navigator">
      <nav
        ref={(element) => {
          spreadStripElement = element;
        }}
        aria-label="Album organization"
        tabindex="0"
      >
        <a
          href={`/albums/${props.albumId}`}
          aria-label="Synopsis"
          title="Synopsis"
          aria-current={selectedSpread()?.kind === "album_start" ? "page" : undefined}
          onClick={(event) => {
            event.preventDefault();
            props.onSelect(null);
          }}
        >
          <Show when={props.spreads.find((spread) => spread.kind === "album_start")}>
            {(spread) => (
              <SpreadThumbnail
                slots={spread().slots}
                placements={spread().placements}
                photos={props.photos}
                retry={mediaRetry()}
                onMediaError={() => setMediaFailed(true)}
              />
            )}
          </Show>
        </a>
        <For each={props.chapters.map((chapter) => chapter.id)}>
          {(chapterId) => (
            <Show when={props.chapters.find((chapter) => chapter.id === chapterId)}>
              {(chapter) => (
                <div class="chapter-spread-group">
                  <For each={props.spreads.filter((spread) => spread.chapter === chapterId).map((spread) => spread.id)}>
                    {(spreadId, index) => (
                      <Show when={props.spreads.find((spread) => spread.id === spreadId)}>
                        {(spread) => {
                          const selectSpreadDestination = () => (spread().kind === "chapter_start" ? chapterId : spreadId);
                          const describeSpreadLink = () =>
                            spread().kind === "chapter_start" ? chapter().name : `${chapter().name} · Photo spread ${String(index())}`;
                          return (
                            <a
                              href={`?part=${selectSpreadDestination()}`}
                              aria-label={describeSpreadLink()}
                              title={describeSpreadLink()}
                              aria-current={selectedSpread()?.id === spreadId ? "page" : undefined}
                              onClick={(event) => {
                                event.preventDefault();
                                props.onSelect(selectSpreadDestination());
                              }}
                            >
                              <SpreadThumbnail
                                slots={spread().slots}
                                placements={spread().placements}
                                photos={props.photos}
                                retry={mediaRetry()}
                                onMediaError={() => setMediaFailed(true)}
                              />
                            </a>
                          );
                        }}
                      </Show>
                    )}
                  </For>
                </div>
              )}
            </Show>
          )}
        </For>
      </nav>
      <Show when={mediaFailed()}>
        <p role="alert" class="preview-feedback">
          Some navigator photographs could not be loaded.
          <button
            type="button"
            onClick={() => {
              setMediaFailed(false);
              setMediaRetry((value) => value + 1);
            }}
          >
            Retry navigator photographs
          </button>
        </p>
      </Show>
      <Show when={hasMissingPhotos()}>
        <p role="alert" class="preview-feedback">
          Saved navigator photo data is unavailable.
          <button type="button" onClick={() => props.onRetry?.()}>
            Reload navigator data
          </button>
        </p>
      </Show>
      <div class="spread-navigation-toolbar">
        <div role="group" aria-label="Spread navigation">
          <SpreadNavigationButton name="First spread" symbol="⇤" destination={navigation().first} onSelect={props.onSelect} />
          <SpreadNavigationButton name="Previous spread" symbol="‹" destination={navigation().previous} onSelect={props.onSelect} />
          <span id="workspace-spread-position" aria-live="polite">
            {spreadPositionLabel()}
          </span>
          <SpreadNavigationButton name="Next spread" symbol="›" destination={navigation().next} onSelect={props.onSelect} />
          <SpreadNavigationButton name="Last spread" symbol="⇥" destination={navigation().last} onSelect={props.onSelect} />
        </div>
        <div role="group" aria-label="Spread and chapter actions">
          <SpreadAction
            name="Add spread"
            icon="M4 5h16v14H4z M12 8v8 M8 12h8"
            reason={spreadActionReasons().add}
            onClick={(opener) => {
              const spread = selectedSpread();
              /* v8 ignore next */
              if (spread === undefined || spread.chapter === null) return;
              props.onAdd(spread.chapter, spread.id, opener);
            }}
          />
          <SpreadAction name="Add chapter" icon="M4 4h6l2 3h8v13H4z M12 10v7 M8.5 13.5h7" reason={props.creationReason} onClick={props.onCreate} />
        </div>
        <div role="group" aria-label="Selected photo spread actions">
          <SpreadAction
            name="Shift spread left"
            icon="m6 8-4 4 4 4 M2 12h20"
            reason={spreadActionReasons().earlier}
            onClick={(opener) => {
              const spread = selectedSpread();
              /* v8 ignore next */
              if (spread === undefined) return;
              props.onMove(spread.id, "earlier", opener);
            }}
          />
          <SpreadAction
            name="Shift spread right"
            icon="m18 8 4 4-4 4 M2 12h20"
            reason={spreadActionReasons().later}
            onClick={(opener) => {
              const spread = selectedSpread();
              /* v8 ignore next */
              if (spread === undefined) return;
              props.onMove(spread.id, "later", opener);
            }}
          />
          <Show when={selectedSpread()?.kind === "photos_only"}>
            <SpreadAction
              name="Delete spread"
              icon="M4 6h16 M9 6V3h6v3 M6 6l1 15h10l1-15 M10 10v7 M14 10v7"
              reason={props.destructiveUnavailable ?? spreadActionReasons().remove}
              onClick={(opener) => {
                const spread = selectedSpread();
                /* v8 ignore next */
                if (spread === undefined || spread.chapter === null) return;
                props.onDelete(spread.id, opener);
              }}
            />
          </Show>
        </div>
      </div>
      <Show when={props.spreads.length >= 65}>
        <>
          <p class="spread-action-feedback">This album has 65 interior spreads. No more spreads can be added.</p>
          <p class="spread-action-feedback">This album has 65 interior spreads. No more chapters can be added.</p>
        </>
      </Show>
      <Show when={props.creationReason}>
        {(reason) => (
          <p id="chapter-capacity" class="control-help">
            {reason()}
          </p>
        )}
      </Show>
    </aside>
  );
}

export function explainSpreadActions(
  spreads: readonly Pick<Spread, "id" | "kind" | "chapter">[],
  selected: Pick<Spread, "id" | "kind" | "chapter"> | undefined,
  unavailable: string | undefined,
) {
  const chapterPhotoSpreads = spreads.filter((spread) => spread.kind === "photos_only" && spread.chapter === selected?.chapter);
  const selectedSpreadIndex = chapterPhotoSpreads.findIndex((spread) => spread.id === selected?.id);
  const photoActionUnavailableReason = unavailable ?? (selected?.kind !== "photos_only" ? "Select a photo spread first." : undefined);
  return {
    add:
      unavailable ??
      (spreads.length >= 65
        ? "This album has 65 interior spreads. No more spreads can be added."
        : selected === undefined || selected.kind === "album_start"
          ? "Select a chapter opening or photo spread first."
          : undefined),
    earlier: photoActionUnavailableReason ?? (selectedSpreadIndex <= 0 ? "This is the first photo spread in its chapter." : undefined),
    later:
      photoActionUnavailableReason ??
      (selectedSpreadIndex >= chapterPhotoSpreads.length - 1 ? "This is the last photo spread in its chapter." : undefined),
    remove: photoActionUnavailableReason,
  };
}

function SpreadAction(props: { name: string; icon: string; reason: string | undefined; onClick: (opener: HTMLButtonElement) => void }) {
  const buildActionDescriptionId = () => `spread-${props.name.replaceAll(" ", "-")}`;
  return (
    <>
      <button
        type="button"
        aria-label={props.name}
        title={props.reason ?? props.name}
        disabled={props.reason !== undefined}
        aria-describedby={props.reason === undefined ? undefined : buildActionDescriptionId()}
        onClick={(event) => {
          props.onClick(event.currentTarget);
        }}
      >
        <svg
          class="workspace-action-icon"
          viewBox="0 0 24 24"
          width="18"
          height="18"
          fill="none"
          stroke="currentColor"
          stroke-width="1.5"
          stroke-linecap="round"
          stroke-linejoin="round"
          aria-hidden="true"
        >
          <path d={props.icon} />
        </svg>
      </button>
      <Show when={props.reason}>
        {(reason) => (
          <span id={buildActionDescriptionId()} class="visually-hidden">
            {reason()}
          </span>
        )}
      </Show>
    </>
  );
}

export function getChapterCapacityReason(count: number): string | undefined {
  return count >= 65 ? "This album has 65 interior spreads. No more chapters can be added." : undefined;
}

function SpreadNavigationButton(props: {
  name: string;
  symbol: string;
  destination: string | null | undefined;
  onSelect: (part: string | null) => void;
}) {
  return (
    <button
      type="button"
      aria-label={props.name}
      title={props.name}
      disabled={props.destination === undefined}
      aria-describedby={props.destination === undefined ? "workspace-spread-position" : undefined}
      onClick={() => {
        /* v8 ignore next */
        if (props.destination !== undefined) props.onSelect(props.destination);
      }}
    >
      {props.symbol}
    </button>
  );
}

export function SpreadThumbnail(props: {
  slots: readonly (Omit<Slot, "id"> & { readonly id?: string })[];
  placements?: readonly SpreadPlacement[];
  photos?: readonly Photo[] | undefined;
  retry?: number;
  onMediaError?: () => void;
}) {
  return (
    <svg
      aria-hidden="true"
      class="spread-thumbnail"
      viewBox={`0 0 100 ${String(100 / spreadAspectRatio)}`}
      style={{ "aspect-ratio": spreadAspectRatio }}
    >
      <rect width="100%" height="100%" fill="white" />
      <For each={props.slots}>
        {(slot) => (
          <svg
            x={`${String(computeVisibleBox(slot).x)}%`}
            y={`${String(computeVisibleBox(slot).y)}%`}
            width={`${String(computeVisibleBox(slot).width)}%`}
            height={`${String(computeVisibleBox(slot).height)}%`}
          >
            <rect width="100%" height="100%" fill={slot.kind === "text" ? "#bed9d9" : "#dfebec"} />
            <Show when={props.placements?.find((row) => row.slotId === slot.id)}>
              {(placement) => (
                <Show when={props.photos?.find((photo) => photo.id === placement().photoId)}>
                  {(photo) => (
                    <foreignObject width="100%" height="100%">
                      <div class="saved-photo-frame">
                        <SavedPhoto
                          photo={photo()}
                          transform={placement().transform}
                          width={(spreadWidth * computeVisibleBox(slot).width) / 100}
                          height={(spreadHeight * computeVisibleBox(slot).height) / 100}
                          retry={props.retry}
                          onError={() => props.onMediaError?.()}
                        />
                      </div>
                    </foreignObject>
                  )}
                </Show>
              )}
            </Show>
          </svg>
        )}
      </For>
      <path d={`M50 0V${String(100 / spreadAspectRatio)}`} stroke="#9eb5bb" stroke-width=".35" />
    </svg>
  );
}
