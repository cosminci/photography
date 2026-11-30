import type { Chapter, ChapterDetails, Country, SpreadContext, SpreadTemplate, SpreadMembership } from "./Workspace";
import type { ChapterSave, Photo, PhotoInventory } from "./Photo";
import type { PlacementClient } from "./Placement";
import type { GearClient } from "./Gear";
import type { BookExportClient } from "./BookExport";
import { HttpRequestError, RejectedWriteError } from "../../../shared/HttpRequestError";

export { HttpRequestError as AlbumRequestError };

export const minimumAlbumYear = 1900;
export const maximumAlbumYear = 2100;

export interface AlbumSummary {
  readonly id: string;
  readonly year: number;
  readonly title: string;
  readonly createdAt: string;
}

export interface Album extends AlbumSummary {
  readonly synopsis: string;
  readonly authors: readonly Author[];
}

export const albumAuthors = ["Cosmin", "Mara", "Iacob"] as const;
export type Author = (typeof albumAuthors)[number];

export interface AlbumPage {
  readonly albums: readonly AlbumSummary[];
  readonly page: number;
  readonly pageSize: number;
  readonly totalAlbums: number;
  readonly totalPages: number;
}

export interface AlbumClient extends PlacementClient, GearClient, BookExportClient {
  readonly readPhoto: (id: string) => Promise<Photo>;
  readonly list: (page: number) => Promise<AlbumPage>;
  readonly create: (year: number) => Promise<AlbumSummary>;
  readonly rename: (id: string, title: string) => Promise<AlbumSummary>;
  readonly open: (id: string, signal?: AbortSignal) => Promise<Album>;
  readonly saveSynopsis: (id: string, text: string) => Promise<Album>;
  readonly saveAuthors: (id: string, authors: readonly Author[]) => Promise<Album>;
  readonly saveDescription: (request: { readonly albumId: string; readonly chapterId: string; readonly text: string }) => Promise<void>;
  readonly saveCaption: (request: { readonly chapterId: string; readonly photoId: string; readonly text: string }) => Promise<void>;
  readonly readChapters: (id: string, signal: AbortSignal) => Promise<readonly Chapter[]>;
  readonly readComposition: (id: string, signal: AbortSignal) => Promise<readonly SpreadMembership[]>;
  readonly readCountries: (signal: AbortSignal) => Promise<readonly Country[]>;
  readonly readPhotoSource: (signal: AbortSignal) => Promise<string>;
  readonly readChapterPhotos: (id: string, signal: AbortSignal) => Promise<PhotoInventory>;
  readonly refreshPhotos: (id: string) => Promise<"queued" | "coalesced">;
  readonly createChapter: (id: string, details: ChapterDetails) => Promise<ChapterSave>;
  readonly updateChapter: (request: {
    readonly albumId: string;
    readonly chapterId: string;
    readonly details: ChapterDetails;
  }) => Promise<ChapterSave>;
  readonly readTemplates: (context: SpreadContext) => Promise<readonly SpreadTemplate[]>;
  readonly addSpread: (request: { readonly albumId: string; readonly chapterId: string; readonly afterSpreadId: string }) => Promise<string>;
  readonly replaceChapterComposition: (request: {
    readonly albumId: string;
    readonly chapterId: string;
    readonly expectedSpreadIds: readonly string[];
    readonly spreadIds: readonly string[];
  }) => Promise<void>;
  readonly changeSpreadTemplate: (request: {
    readonly albumId: string;
    readonly spreadId: string;
    readonly templateId: string;
    readonly confirmPlacements: boolean;
  }) => Promise<void>;
  readonly deleteSpread: (request: { readonly albumId: string; readonly spreadId: string; readonly confirmPlacements: boolean }) => Promise<void>;
}

export class SpreadOccupiedError extends RejectedWriteError {
  constructor(readonly placements: number) {
    super(409, `This spread contains ${String(placements)} placements.`, "spread_occupied");
  }
}

export class AcknowledgedWriteError extends Error {}

export function requiresReadback(failure: unknown): boolean {
  return !(failure instanceof RejectedWriteError);
}
