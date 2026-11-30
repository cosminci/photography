import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from "vitest";
import { cleanup, render, screen } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { CountryPicker, searchCountries } from "../../../src/features/albums/workspace/CountryPicker";

const nativeScroll = Object.getOwnPropertyDescriptor(Element.prototype, "scrollIntoView");
beforeAll(() => {
  Object.defineProperty(Element.prototype, "scrollIntoView", { configurable: true, value: vi.fn() });
});
afterAll(() => {
  if (nativeScroll === undefined) Reflect.deleteProperty(Element.prototype, "scrollIntoView");
  else Object.defineProperty(Element.prototype, "scrollIntoView", nativeScroll);
});
afterEach(cleanup);

describe("CountryPicker", () => {
  const countries = [
    { id: "ro", name: "Romania", code: "RO" },
    { id: "jp", name: "Japan", code: "JP" },
  ];

  it("should open the country list when the search gains focus", async () => {
    const { user, input } = renderPicker();

    await user.click(input);

    expect(screen.getByRole("listbox")).toBeInTheDocument();
    expect(input).toHaveAttribute("aria-expanded", "true");
  });

  it.each([
    { keys: "{ArrowDown}{Enter}", selected: "jp" },
    { keys: "{ArrowDown}{ArrowDown}{Enter}", selected: "ro" },
    { keys: "{ArrowUp}{Enter}", selected: "jp" },
    { keys: "{Escape}{ArrowDown}{Enter}", selected: "ro" },
  ])("should select $selected with $keys", async ({ keys, selected }) => {
    const { user, input, onChange } = renderPicker();
    await user.click(input);

    await user.keyboard(keys);

    expect(onChange).toHaveBeenCalledExactlyOnceWith([selected]);
  });

  it("should close the open country list with Escape", async () => {
    const { user, input } = renderPicker();
    await user.click(input);

    await user.keyboard("{Escape}");

    expect(screen.queryByRole("listbox")).not.toBeInTheDocument();
  });

  it("should ignore Escape and Enter while the country list is closed", async () => {
    const { user, input, onChange } = renderPicker();
    await user.click(input);
    await user.keyboard("{Escape}");

    await user.keyboard("{Escape}{Enter}");

    expect(screen.queryByRole("listbox")).not.toBeInTheDocument();
    expect(onChange).not.toHaveBeenCalled();
  });

  it("should select a pointed country while keeping search focus", async () => {
    const { user, input, onChange } = renderPicker();
    await user.click(input);

    await user.click(screen.getByRole("option", { name: /Japan/ }));

    expect(onChange).toHaveBeenCalledExactlyOnceWith(["jp"]);
    expect(input).toHaveFocus();
  });

  it("should remove a supplied selection without owning it and return focus to search", async () => {
    const { user, input, onChange } = renderPicker(["ro", "jp"]);

    await user.click(screen.getByRole("button", { name: "Remove Japan" }));

    expect(onChange).toHaveBeenCalledExactlyOnceWith(["ro"]);
    expect(input).toHaveFocus();
  });

  it("should keep the country list open when focus moves within the picker", async () => {
    const { user, input } = renderPicker(["jp"]);
    await user.click(input);

    await user.pointer({ keys: "[MouseLeft>]", target: screen.getByRole("button", { name: "Remove Japan" }) });

    expect(screen.getByRole("listbox")).toBeInTheDocument();
  });

  it("should close the country list when focus leaves the picker", async () => {
    const { user, input } = renderPicker();
    await user.click(input);

    await user.tab();

    expect(input).not.toHaveFocus();
    expect(screen.queryByRole("listbox")).not.toBeInTheDocument();
  });

  it("should explain no matches and ignore selection keys", async () => {
    const { user, input, onChange } = renderPicker();

    await user.type(input, "Atlantis{ArrowDown}{Enter}");
    await Promise.resolve();

    expect(screen.getByRole("status")).toHaveTextContent("No countries match");
    expect(onChange).not.toHaveBeenCalled();
  });

  const supplied = [
    { id: "ro", name: "Romania", code: "RO" },
    { id: "jp", name: "Japan", code: "JP" },
  ];

  it.each([
    { search: " jp ", matches: [supplied[1]] },
    { search: "ROM", matches: [supplied[0]] },
    { search: "", matches: supplied },
    { search: "Atlantis", matches: [] },
  ])("should search supplied countries by name or code for $search", ({ search, matches }) => {
    const found = searchCountries(supplied, search);

    expect(found).toEqual(matches);
  });

  function renderPicker(selected: readonly string[] = []) {
    const onChange = vi.fn();
    render(() => CountryPicker({ countries, selected, disabled: false, onChange }));
    return { onChange, input: screen.getByRole("combobox", { name: "Search countries" }), user: userEvent.setup() };
  }
});
