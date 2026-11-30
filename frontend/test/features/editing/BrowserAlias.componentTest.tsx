import { fireEvent, render, screen, waitFor } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { createSignal } from "solid-js";
import { describe, expect, it, vi } from "vitest";
import { BrowserAlias } from "../../../src/features/editing/BrowserAlias";
import { HttpRequestError } from "../../../src/shared/HttpRequestError";

describe("browser name control", () => {
  const explanation = "Browser alias for concurrent editing. Others see this name while you edit a spread. This is not a login.";

  it("should explain the browser alias without opening the name editor", async () => {
    const { user, aboutButton } = renderAlias();

    await user.click(aboutButton);

    expect(aboutButton).toHaveAccessibleDescription(explanation);
    expect(screen.queryByRole("textbox")).not.toBeInTheDocument();
  });

  it("should keep the explanation open for other keys", async () => {
    const { user, aboutButton } = renderAlias();
    await user.click(aboutButton);

    await user.keyboard("{Shift}");

    expect(aboutButton).toHaveAccessibleDescription(explanation);
  });

  it("should close the explanation with Escape and keep focus", async () => {
    const { user, aboutButton } = renderAlias();
    await user.click(aboutButton);

    await user.keyboard("{Escape}");

    expect(aboutButton).toHaveFocus();
    expect(screen.queryByText(/Browser alias for concurrent editing/)).not.toBeInTheDocument();
  });

  it("should edit the current name inline", async () => {
    const { user, pencil } = renderAlias();

    await user.click(pencil);

    expect(screen.getByRole("textbox", { name: "Your name" })).toHaveFocus();
    expect(screen.getByRole("textbox", { name: "Your name" })).toHaveValue("Grumpy raccoon");
  });

  it("should reject a blank name without renaming", async () => {
    const { user, pencil, rename } = renderAlias();
    await user.click(pencil);

    await user.clear(screen.getByRole("textbox", { name: "Your name" }));
    await user.type(screen.getByRole("textbox", { name: "Your name" }), "  {Enter}");

    expect(screen.getByRole("alert")).toHaveTextContent("Enter a name.");
    expect(rename).not.toHaveBeenCalled();
  });

  it("should keep a pending name editor open on Escape", async () => {
    const { user, pencil } = renderAlias();
    await submitMara(user, pencil);

    fireEvent.keyDown(screen.getByRole("textbox", { name: "Your name" }), { key: "Escape" });

    expect(screen.getByRole("textbox", { name: "Your name" })).toBeDisabled();
  });

  it("should persist an accepted trimmed name and restore pencil focus", async () => {
    const { user, pencil, rename, finish } = renderAlias();
    await submitMara(user, pencil);

    finish();

    await waitFor(() => {
      expect(screen.getByText("Mara")).toBeVisible();
    });
    expect(rename).toHaveBeenCalledExactlyOnceWith("Mara");
    expect(pencil).toHaveFocus();
  });

  it("should discard a draft with Escape and restore pencil focus", async () => {
    const { user, pencil } = renderAlias();
    await user.click(pencil);

    await user.type(screen.getByRole("textbox"), "Discard me{Escape}");

    expect(pencil).toHaveFocus();
    expect(screen.getByText("Grumpy raccoon")).toBeVisible();
  });

  it("should cancel the name editor and restore pencil focus", async () => {
    const { user, pencil } = renderAlias();
    await user.click(pencil);

    await user.click(screen.getByRole("button", { name: "Cancel name change" }));

    expect(pencil).toHaveFocus();
  });

  it.each([
    [new Error("Backend unavailable"), "Backend unavailable"],
    [new HttpRequestError(409, undefined, "stale_session"), "Browser ownership could not be confirmed (stale_session)."],
    ["unknown", "Could not save your name."],
  ])("should preserve the name draft and explain failure %s", async (failure, message) => {
    const rename = vi.fn().mockRejectedValue(failure);
    const user = userEvent.setup();
    render(() => <BrowserAlias session={{ alias: () => "Nasty rabbit", rename }} />);
    await user.click(screen.getByRole("button", { name: "Edit your name" }));
    await user.clear(screen.getByRole("textbox"));

    await user.type(screen.getByRole("textbox"), "Mara{Enter}");

    await screen.findByRole("alert");
    expect(screen.getByRole("textbox")).toHaveValue("Mara");
    expect(screen.getByRole("textbox")).toHaveAccessibleDescription(message);
    expect(screen.getByRole("button", { name: "Save name" })).toBeEnabled();
  });

  function renderAlias() {
    const [alias, setAlias] = createSignal("Grumpy raccoon");
    let finish!: () => void;
    const rename = vi.fn<(value: string) => Promise<void>>().mockImplementationOnce(async () => {
      await new Promise<void>((resolve) => {
        finish = resolve;
      });
      setAlias("Mara");
    });
    render(() => <BrowserAlias session={{ alias, rename }} />);
    return {
      rename,
      finish: () => {
        finish();
      },
      pencil: screen.getByRole("button", { name: "Edit your name" }),
      aboutButton: screen.getByRole("button", { name: "About browser alias" }),
      user: userEvent.setup(),
    };
  }

  async function submitMara(user: ReturnType<typeof userEvent.setup>, pencil: HTMLElement) {
    await user.click(pencil);
    await user.clear(screen.getByRole("textbox", { name: "Your name" }));
    await user.type(screen.getByRole("textbox", { name: "Your name" }), " Mara {Enter}");
  }
});
