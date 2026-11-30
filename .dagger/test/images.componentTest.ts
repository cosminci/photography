import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { requireImagePin, parseImagePins } from "../src/images";

const DIGEST = "sha256:" + "a".repeat(64);

describe("image pins", () => {
  it("should pin every pipeline image by tag and digest", () => {
    const pins = parseImagePins(
      readFileSync(new URL("../images/Dockerfile", import.meta.url), "utf8"),
    );

    expect([...pins.keys()]).toEqual([
      "jdk",
      "node",
      "python",
      "alpine",
      "git",
      "shellcheck",
      "actionlint",
    ]);
    for (const image of pins.values()) {
      expect(image).toMatch(/^[a-z0-9./-]+:[\w.-]+@sha256:[0-9a-f]{64}$/);
    }
  });

  it.each([
    "FROM node:24-slim AS node",
    `FROM node@${DIGEST} AS node`,
    `FROM node:24-slim@${DIGEST}`,
    "RUN true",
  ])("should reject a mutable or malformed pin: %s", (line) => {
    expect(() => parseImagePins(line)).toThrow("image pin must be");
  });

  it("should reject a duplicate pin name", () => {
    const pin = `FROM node:24-slim@${DIGEST} AS node`;

    expect(() => parseImagePins(`${pin}\n${pin}\n`)).toThrow("duplicate image pin: node");
  });

  it("should fail when a requested pin is missing", () => {
    const pins = parseImagePins(`\nFROM node:24-slim@${DIGEST} AS node\n`);

    expect(requireImagePin(pins, "node")).toBe(`node:24-slim@${DIGEST}`);
    expect(() => requireImagePin(pins, "python")).toThrow("missing image pin: python");
  });
});
