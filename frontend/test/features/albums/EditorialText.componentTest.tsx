import { render, screen, waitFor, within } from "@solidjs/testing-library";
import { createSignal } from "solid-js";
import { describe, expect, it, onTestFinished, vi } from "vitest";
import { EditorialText } from "../../../src/features/albums/workspace/EditorialText";

describe("editorial text fitting", () => {
  it.each([
    { height: 60, scale: 1 },
    { height: 150, scale: 100 / 150 },
  ])("should fit $height-point content within the measured slot at scale $scale", async ({ height, scale }) => {
    const { box, resize } = measureContent(height);

    resize();

    await waitFor(() => {
      expect(Number(box.style.getPropertyValue("--editorial-scale"))).toBeCloseTo(scale, 4);
    });
  });

  it("should present revised text", async () => {
    const { box, change } = measureContent(60);

    change("Revised text");

    await waitFor(() => {
      expect(box).toHaveTextContent("Revised text");
    });
  });

  it("should present the chapter gear", () => {
    measureContent(60);

    const gear = screen.getByRole("group", { name: "Chapter gear" });

    expect(gear).toHaveTextContent("Body w/ Lens");
  });

  it("should disconnect resize measurement when unmounted", () => {
    const { view, disconnect } = measureContent(60);

    view.unmount();

    expect(disconnect).toHaveBeenCalledOnce();
  });

  it("should retain synopsis content when ResizeObserver is unavailable and no space is measured", async () => {
    vi.stubGlobal("ResizeObserver", undefined);
    onTestFinished(() => {
      vi.unstubAllGlobals();
    });

    render(() => <EditorialText title="Album" text="Saved synopsis" gear={undefined} isSynopsis={true} textWidth={80} />);

    expect(within(await screen.findByRole("group", { name: "Synopsis text" })).getByText("Saved synopsis")).toBeInTheDocument();
  });

  function restoreProperty(name: "clientHeight" | "scrollHeight") {
    const native = Object.getOwnPropertyDescriptor(HTMLElement.prototype, name);
    onTestFinished(() => {
      if (native === undefined) Reflect.deleteProperty(HTMLElement.prototype, name);
      else Object.defineProperty(HTMLElement.prototype, name, native);
    });
  }

  function measureContent(height: number) {
    let observed: Element | undefined;
    let resize!: () => void;
    const disconnect = vi.fn();
    vi.stubGlobal(
      "ResizeObserver",
      vi.fn().mockImplementation(function (notifyResize: () => void) {
        resize = notifyResize;
        return {
          observe: (element: Element) => {
            observed = element;
          },
          disconnect,
        };
      }),
    );
    onTestFinished(() => {
      vi.unstubAllGlobals();
    });
    restoreProperty("clientHeight");
    restoreProperty("scrollHeight");
    Object.defineProperty(HTMLElement.prototype, "clientHeight", {
      configurable: true,
      get() {
        return 100;
      },
    });
    Object.defineProperty(HTMLElement.prototype, "scrollHeight", {
      configurable: true,
      get() {
        const scale = observed instanceof HTMLElement ? Number(observed.style.getPropertyValue("--editorial-scale")) || 1 : 1;
        return height * scale;
      },
    });
    const [text, change] = createSignal("  山\n\n ");
    const view = render(() => <EditorialText title="Kyoto" text={text()} gear="Body w/ Lens" isSynopsis={false} textWidth={undefined} />);
    const box = screen.getByRole("group", { name: "Chapter text" });
    box.style.padding = "0px";
    return {
      box,
      change,
      view,
      disconnect,
      resize: () => {
        resize();
      },
    };
  }
});
