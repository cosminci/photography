import { AlbumRequestError, maximumAlbumYear, minimumAlbumYear, type AlbumPage } from "./Album";

export function validateTitle(value: string): string | undefined {
  return value.trim() === "" ? "Enter an album title." : undefined;
}

export function validateYear(value: string): string | undefined {
  const year = Number(value);
  return /^[0-9]{4}$/.test(value.trim()) && year >= minimumAlbumYear && year <= maximumAlbumYear
    ? undefined
    : `Choose a year from ${minimumAlbumYear.toString()} to ${maximumAlbumYear.toString()}.`;
}

export function describeFailure(error: unknown): string {
  const fallback = "The request could not be completed. Please try again.";
  if (!(error instanceof AlbumRequestError)) return fallback;
  switch (error.code) {
    case "editor_unavailable":
      return "Reconnect this browser before saving. Your draft is retained.";
    case "spread_not_found":
      return "This spread could not be found. Reload the workspace and try again.";
    case "composition_changed":
      return "This chapter's composition changed. Reload saved workspace before choosing the action again.";
    case "catalog_conflict":
      return "This catalog entry conflicts with an existing entry.";
    case "invalidates_selection":
      return "This change would invalidate saved chapter gear.";
    case "camera_used":
      return "This camera is used by a chapter and cannot be deleted.";
    case "lens_used":
      return "This lens is used by a chapter and cannot be deleted.";
    default:
      return error.detail ?? fallback;
  }
}

export function isMissingAlbum(error: unknown): boolean {
  return error instanceof AlbumRequestError && error.status === 404;
}

export function getPaginationFeedback(page: AlbumPage, loading: boolean) {
  return {
    previous: loading ? "Albums are loading." : page.page <= 1 ? "Already on the first page." : undefined,
    next: loading ? "Albums are loading." : page.page >= page.totalPages ? "Already on the last page." : undefined,
  };
}
