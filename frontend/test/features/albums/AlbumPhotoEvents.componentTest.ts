import { describe, expect, it, vi } from "vitest";
import { makeAlbumPhotoEvents } from "../../../src/features/albums/api/AlbumPhotoEvents";

describe("AlbumPhotoEvents", () => {
  const chapterId = "6518a51c-bc7a-4015-b899-245c73a2103e";

  it("should open one encoded event source per subscription", () => {
    const { construct } = subscribeTwice();

    const urls = construct.mock.calls;

    expect(urls).toEqual([["/api/albums/album%2Fid/photo-events"], ["/api/albums/album%2Fid/photo-events"]]);
  });

  it("should adapt named events and interruptions only for their own subscription", () => {
    const { source, receive, otherReceive } = subscribeTwice();

    source.dispatchEvent(new MessageEvent("subscribed", { data: "{}" }));
    source.dispatchEvent(new MessageEvent("inventory-changed", { data: JSON.stringify({ chapterId }) }));
    source.dispatchEvent(new Event("error"));
    source.dispatchEvent(new MessageEvent("subscribed", { data: "{}" }));

    expect({ received: receive.mock.calls.flat(), otherReceived: otherReceive.mock.calls }).toEqual({
      received: [{ kind: "subscribed" }, { kind: "inventory-changed", chapterId }, { kind: "interrupted" }, { kind: "subscribed" }],
      otherReceived: [],
    });
  });

  it("should close only its own source and stop delivery when disposed", () => {
    const { source, otherSource, receive, dispose } = subscribeTwice();

    dispose();
    source.dispatchEvent(new MessageEvent("subscribed", { data: "{}" }));

    expect({ closed: source.close.mock.calls.length, otherClosed: otherSource.close.mock.calls.length, received: receive.mock.calls }).toEqual({
      closed: 1,
      otherClosed: 0,
      received: [],
    });
  });

  it.each([
    new Event("subscribed"),
    new MessageEvent("subscribed", { data: 42 }),
    new MessageEvent("subscribed", { data: "not json" }),
    new MessageEvent("subscribed", { data: "[]" }),
    new MessageEvent("subscribed", { data: '{"chapterId":"6518a51c-bc7a-4015-b899-245c73a2103e"}' }),
    new MessageEvent("inventory-changed", { data: "{}" }),
    new MessageEvent("inventory-changed", { data: '{"chapterId":4}' }),
    new MessageEvent("inventory-changed", { data: '{"chapterId":""}' }),
    new MessageEvent("inventory-changed", { data: '{"chapterId":"not-a-uuid"}' }),
    new MessageEvent("inventory-changed", { data: '{"chapterId":"6518a51c-bc7a-4015-b899-245c73a2103e","extra":true}' }),
  ])("should report malformed $type without fabricating a subscription or chapter change", (event) => {
    const source = Object.assign(new EventTarget(), { close: vi.fn() });
    const receive = vi.fn();
    makeAlbumPhotoEvents(() => source).subscribe("album", receive);

    source.dispatchEvent(event);

    expect(receive).toHaveBeenCalledExactlyOnceWith({ kind: "invalid" });
  });

  function subscribeTwice() {
    const source = Object.assign(new EventTarget(), { close: vi.fn() });
    const otherSource = Object.assign(new EventTarget(), { close: vi.fn() });
    const construct = vi.fn<(url: string) => EventTarget & { close: () => void }>().mockReturnValueOnce(source).mockReturnValueOnce(otherSource);
    const events = makeAlbumPhotoEvents(construct);
    const receive = vi.fn();
    const otherReceive = vi.fn();
    const dispose = events.subscribe("album/id", receive);
    events.subscribe("album/id", otherReceive);
    return { source, otherSource, construct, receive, otherReceive, dispose };
  }
});
