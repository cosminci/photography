import { createEffect, createSignal, on, onCleanup, type Accessor } from "solid-js";
import { AcknowledgedWriteError, type Album, type AlbumClient } from "../model/Album";
import type { AlbumPhotoEvents, ChapterSave, PhotoEvent, Scheduling } from "../model/Photo";
import type { Workspace } from "../model/Workspace";
import { AcquisitionConflict, readWorkspace, requireCoherentWorkspace, type WorkspaceRead } from "./WorkspaceAcquisition";

export function createLiveWorkspace(
  albumId: Accessor<string>,
  client: Pick<AlbumClient, "open" | "refreshPhotos"> & WorkspaceRead,
  events: AlbumPhotoEvents,
) {
  const [album, setAlbum] = createSignal<Album>();
  const [workspace, setWorkspace] = createSignal<Workspace>();
  const [loading, setLoading] = createSignal(true);
  const [error, setError] = createSignal<Error>();
  const [liveStatus, setLiveStatus] = createSignal<"connecting" | "catching-up" | "live" | "interrupted" | "invalid">("connecting");
  const [inventoryErrors, setInventoryErrors] = createSignal<Readonly<Record<string, string>>>({});
  const [scheduling, setScheduling] = createSignal<Readonly<Record<string, Scheduling | "pending">>>({});
  let metadataRevision = 0;
  let operations: {
    reload: () => Promise<void>;
    retryChapter: (id: string) => void;
    refresh: (ids: readonly string[]) => Promise<void>;
    applyChapterSave: (chapterSave: ChapterSave) => Promise<void>;
  };

  createEffect(
    on(albumId, (id) => {
      let active = true;
      let epoch = 0;
      let reading: Promise<void> | undefined;
      let rereadRequested = false;
      const invalidated = new Set<string>();
      const chapters = new Map<string, { running: boolean; dirty: boolean }>();
      const commands = new Map<string, Promise<void>>();
      const controller = new AbortController();
      let metadataRead: Promise<Album> | undefined;
      setAlbum(undefined);
      setWorkspace(undefined);
      setError(undefined);
      setLoading(true);
      setLiveStatus("connecting");
      setInventoryErrors({});
      setScheduling({});

      function settleReceipt(chapterId: string, receipt: Scheduling | "pending" | undefined) {
        if (receipt !== "queued" && receipt !== "coalesced") return;
        setScheduling((current) => (current[chapterId] === receipt ? { ...current, [chapterId]: "not-requested" } : current));
      }

      function readAlbum(): Promise<Album> {
        if (metadataRead !== undefined) return metadataRead;
        const revision = metadataRevision;
        metadataRead = client
          .open(id, controller.signal)
          .then((metadata) => {
            if (active && revision !== metadataRevision) throw new AcquisitionConflict("Album content changed during acquisition");
            if (active && workspace() === undefined) setAlbum(metadata);
            return metadata;
          })
          .finally(() => {
            metadataRead = undefined;
          });
        return metadataRead;
      }

      function reload(): Promise<void> {
        if (!active) return Promise.resolve();
        if (reading !== undefined) {
          rereadRequested = true;
          return reading;
        }
        const loadWorkspace = async () => {
          let failure: Error | undefined;
          let reconciliationAttempts = 0;
          setLoading(true);
          do {
            rereadRequested = false;
            epoch++;
            const receipts = scheduling();
            for (const chapter of chapters.values()) chapter.dirty = false;
            try {
              const revision = metadataRevision;
              const acquired = await readWorkspace(id, client, readAlbum, controller.signal);
              if (acquired === undefined) return;
              if (revision !== metadataRevision) throw new AcquisitionConflict("Album content changed during workspace acquisition");
              requireCoherentWorkspace(acquired.workspace);
              if (controller.signal.aborted) return;
              setAlbum(acquired.album);
              setWorkspace(acquired.workspace);
              setInventoryErrors({});
              failure = undefined;
              for (const [chapterId, receipt] of Object.entries(receipts)) settleReceipt(chapterId, receipt);
            } catch (cause) {
              failure = normalizeWorkspaceFailure(cause);
              if (cause instanceof AcquisitionConflict && reconciliationAttempts < 2) {
                reconciliationAttempts++;
                rereadRequested = true;
              }
            }
          } while (needsAnotherRead());
          reading = undefined;
          if (!active) return;
          setError(failure);
          setLoading(false);
          if (liveStatus() === "catching-up" && failure === undefined) setLiveStatus("live");
          if (failure !== undefined)
            for (const chapter of workspace()?.chapters ?? []) {
              const receipt = scheduling()[chapter.id];
              if (receipt === "queued" || receipt === "coalesced") invalidated.add(chapter.id);
            }
          const pending = [...invalidated];
          invalidated.clear();
          for (const chapter of pending) retryChapter(chapter);
        };
        reading = loadWorkspace();
        return reading;
      }

      function needsAnotherRead(): boolean {
        return active && rereadRequested;
      }

      function retryChapter(chapterId: string): void {
        if (!active) return;
        if (reading !== undefined) {
          invalidated.add(chapterId);
          return;
        }
        if (workspace()?.chapters.some((chapter) => chapter.id === chapterId) !== true) {
          void reload();
          return;
        }
        const state = chapters.get(chapterId) ?? { running: false, dirty: false };
        chapters.set(chapterId, state);
        if (state.running) {
          state.dirty = true;
          return;
        }
        const started = epoch;
        const receipt = scheduling()[chapterId];
        state.running = true;
        void client
          .readChapterPhotos(chapterId, controller.signal)
          .then((inventory) => {
            const snapshot = workspace();
            if (snapshot === undefined || !active || started !== epoch) return;
            setWorkspace({ ...snapshot, photoInventories: { ...snapshot.photoInventories, [chapterId]: inventory } });
            setInventoryErrors((current) => Object.fromEntries(Object.entries(current).filter(([key]) => key !== chapterId)));
          })
          .catch(() => {
            if (active && started === epoch)
              setInventoryErrors((current) => ({
                ...current,
                [chapterId]: "Photo inventory could not be loaded. Retained photos may be out of date.",
              }));
          })
          .finally(() => {
            state.running = false;
            if (active && started === epoch) settleReceipt(chapterId, receipt);
            if (active && state.dirty) {
              state.dirty = false;
              retryChapter(chapterId);
            }
          });
      }

      async function refresh(ids: readonly string[]): Promise<void> {
        if (!active) return;
        await Promise.all(
          ids.map((chapterId) => {
            const existing = commands.get(chapterId);
            if (existing !== undefined) return existing;
            setScheduling((current) => ({ ...current, [chapterId]: "pending" }));
            const command = client
              .refreshPhotos(chapterId)
              .then((chapterScheduling) => {
                if (!active) return;
                setScheduling((current) => ({ ...current, [chapterId]: chapterScheduling }));
                retryChapter(chapterId);
              })
              .catch(() => {
                if (active) setScheduling((current) => ({ ...current, [chapterId]: "failed" }));
              })
              .finally(() => {
                commands.delete(chapterId);
              });
            commands.set(chapterId, command);
            return command;
          }),
        );
      }

      function receive(event: PhotoEvent) {
        if (!active) return;
        if (event.kind === "inventory-changed") retryChapter(event.chapterId);
        else if (event.kind === "subscribed") {
          setLiveStatus("catching-up");
          void reload();
        } else setLiveStatus(event.kind);
      }

      operations = {
        reload,
        retryChapter,
        refresh,
        applyChapterSave: async (chapterSave) => {
          if (!active) return;
          setScheduling((current) => ({ ...current, [chapterSave.id]: chapterSave.scheduling }));
          await reload();
        },
      };
      let close: (() => void) | undefined;
      void readAlbum().catch((failure: unknown) => {
        if (active) {
          setError(normalizeWorkspaceFailure(failure));
          setLoading(false);
        }
      });
      try {
        close = events.subscribe(id, receive);
      } catch (failure) {
        setError(normalizeWorkspaceFailure(failure));
        setLoading(false);
        setLiveStatus("interrupted");
      }
      onCleanup(() => {
        active = false;
        controller.abort();
        close?.();
        invalidated.clear();
      });
    }),
  );
  return {
    album,
    workspace,
    loading,
    error,
    liveStatus,
    inventoryErrors,
    scheduling,
    reload: () => operations.reload(),
    retryChapter: (id: string) => {
      operations.retryChapter(id);
    },
    refresh: (ids: readonly string[]) => operations.refresh(ids),
    applyChapterSave: (chapterSave: ChapterSave) => operations.applyChapterSave(chapterSave),
    publishAlbum: (saved: Album) => {
      if (saved.id !== albumId()) throw new AcknowledgedWriteError("Unexpected saved album identity");
      metadataRevision++;
      setAlbum(saved);
    },
  };
}

function normalizeWorkspaceFailure(cause: unknown): Error {
  return cause instanceof Error ? cause : new Error("Saved workspace could not be loaded", { cause });
}
