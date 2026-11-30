import { pipe, safeParse, strictObject, string, uuid } from "valibot";
import type { AlbumPhotoEvents, PhotoEvent } from "../model/Photo";

const subscriptionPayload = strictObject({});
const inventoryChangePayload = strictObject({ chapterId: pipe(string(), uuid()) });

export function makeAlbumPhotoEvents(openEventSource: (url: string) => EventTarget & Pick<EventSource, "close">): AlbumPhotoEvents {
  return {
    subscribe(albumId, receive) {
      const source = openEventSource(`/api/albums/${encodeURIComponent(albumId)}/photo-events`);
      const decodeSubscription: EventListener = (event) => {
        receive(decodeNotification(event, "subscribed"));
      };
      const decodeInventoryChange: EventListener = (event) => {
        receive(decodeNotification(event, "inventory-changed"));
      };
      const reportInterruption = () => {
        receive({ kind: "interrupted" });
      };
      source.addEventListener("subscribed", decodeSubscription);
      source.addEventListener("inventory-changed", decodeInventoryChange);
      source.addEventListener("error", reportInterruption);
      return () => {
        source.removeEventListener("subscribed", decodeSubscription);
        source.removeEventListener("inventory-changed", decodeInventoryChange);
        source.removeEventListener("error", reportInterruption);
        source.close();
      };
    },
  };
}

function decodeNotification(event: Event, kind: "subscribed" | "inventory-changed"): PhotoEvent {
  if (!(event instanceof MessageEvent) || typeof event.data !== "string") return { kind: "invalid" };
  let payload: unknown;
  try {
    payload = JSON.parse(event.data);
  } catch {
    return { kind: "invalid" };
  }
  if (Array.isArray(payload)) return { kind: "invalid" };
  if (kind === "subscribed") return safeParse(subscriptionPayload, payload).success ? { kind } : { kind: "invalid" };
  const inventoryChangeResult = safeParse(inventoryChangePayload, payload);
  return inventoryChangeResult.success ? { kind, chapterId: inventoryChangeResult.output.chapterId } : { kind: "invalid" };
}
