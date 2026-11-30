import { render, screen } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { expect, it, vi } from "vitest";
import { BrowserIdentityGate } from "../../../src/features/editing/BrowserIdentityGate";

it("should show progress while identifying the browser", () => {
  renderGate();

  const status = screen.getByRole("status");

  expect(status).toHaveTextContent("Opening browser identification");
});

it("should keep the editor closed when browser identification fails", async () => {
  renderGate();

  const alert = await screen.findByRole("alert");

  expect({ alert: alert.textContent, editor: screen.queryByText("Identified as known") }).toEqual({
    alert: expect.stringContaining("Cannot read identity") as unknown,
    editor: null,
  });
});

it("should open the editor once identification succeeds after retry", async () => {
  const user = userEvent.setup();
  const readIdentity = renderGate();
  const retryButton = await screen.findByRole("button", { name: "Retry browser identification" });

  await user.click(retryButton);

  expect({
    editor: await screen.findByText("Identified as known"),
    alert: screen.queryByRole("alert"),
    reads: readIdentity.mock.calls.length,
  }).toEqual({ editor: expect.any(HTMLElement) as unknown, alert: null, reads: 2 });
});

function renderGate() {
  const readIdentity = vi.fn<() => Promise<string>>().mockRejectedValueOnce(new Error("Cannot read identity")).mockResolvedValueOnce("known");
  render(() => <BrowserIdentityGate readIdentity={readIdentity}>{(identity) => <p>Identified as {identity}</p>}</BrowserIdentityGate>);
  return readIdentity;
}
