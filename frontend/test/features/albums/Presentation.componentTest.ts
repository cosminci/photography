import { describe, expect, it } from "vitest";
import { AlbumRequestError, type AlbumPage } from "../../../src/features/albums/model/Album";
import { describeFailure, isMissingAlbum, getPaginationFeedback, validateTitle, validateYear } from "../../../src/features/albums/model/Presentation";

describe("album presentation rules", () => {
  it.each([
    ["", "Enter an album title."],
    [" \t\n", "Enter an album title."],
    ["Asian capitals", undefined],
    ["  Asian capitals  ", undefined],
  ])("should validate a free-form album title %j", (value, expected) => {
    expect(validateTitle(value)).toBe(expected);
  });
  it.each([
    ["", "Choose a year from 1900 to 2100."],
    ["   ", "Choose a year from 1900 to 2100."],
    ["2026.5", "Choose a year from 1900 to 2100."],
    ["2e3", "Choose a year from 1900 to 2100."],
    ["1899", "Choose a year from 1900 to 2100."],
    ["2101", "Choose a year from 1900 to 2100."],
    ["1900", undefined],
    ["2100", undefined],
    [" 2026 ", undefined],
  ])("should validate album year %j", (value, expected) => {
    expect(validateYear(value)).toBe(expected);
  });

  it.each([
    [new Error("Internal details"), false, "The request could not be completed. Please try again."],
    [new AlbumRequestError(404, "Missing album"), true, "Missing album"],
    [new AlbumRequestError(400, "Use a title"), false, "Use a title"],
    [new AlbumRequestError(500, undefined, "service_failure"), false, "The request could not be completed. Please try again."],
  ])("should classify visible request failures", (error, missing, message) => {
    expect(isMissingAlbum(error)).toBe(missing);
    expect(describeFailure(error)).toBe(message);
  });

  it.each([
    ["editor_unavailable", "Reconnect this browser before saving. Your draft is retained."],
    ["spread_not_found", "This spread could not be found. Reload the workspace and try again."],
    ["composition_changed", "This chapter's composition changed. Reload saved workspace before choosing the action again."],
    ["catalog_conflict", "This catalog entry conflicts with an existing entry."],
    ["invalidates_selection", "This change would invalidate saved chapter gear."],
    ["camera_used", "This camera is used by a chapter and cannot be deleted."],
    ["lens_used", "This lens is used by a chapter and cannot be deleted."],
  ])("should give actionable feedback for %s", (code, message) => {
    expect(describeFailure(new AlbumRequestError(409, undefined, code))).toBe(message);
  });

  it.each([
    [1, 3, true, "Albums are loading.", "Albums are loading."],
    [1, 3, false, "Already on the first page.", undefined],
    [2, 3, false, undefined, undefined],
    [3, 3, false, undefined, "Already on the last page."],
    [1, 0, false, "Already on the first page.", "Already on the last page."],
  ])("should explain pagination availability for page %i of %i", (current, total, loading, previous, next) => {
    const page: AlbumPage = { albums: [], page: current, pageSize: 6, totalAlbums: 0, totalPages: total };

    expect(getPaginationFeedback(page, loading)).toEqual({ previous, next });
  });
});
