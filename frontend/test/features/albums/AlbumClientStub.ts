import { vi } from "vitest";
import type { AlbumClient } from "../../../src/features/albums/model/Album";

export function buildAlbumClient(overrides: Partial<AlbumClient> = {}): AlbumClient {
  const rejectUnexpectedCall = () => vi.fn().mockRejectedValue(new Error("Unexpected album client call"));
  return {
    exportBook: rejectUnexpectedCall(),
    readPhoto: rejectUnexpectedCall(),
    readGearCatalog: rejectUnexpectedCall(),
    readChapterGear: rejectUnexpectedCall(),
    saveChapterGear: rejectUnexpectedCall(),
    createCamera: rejectUnexpectedCall(),
    updateCamera: rejectUnexpectedCall(),
    deleteCamera: rejectUnexpectedCall(),
    createLens: rejectUnexpectedCall(),
    updateLens: rejectUnexpectedCall(),
    deleteLens: rejectUnexpectedCall(),
    readPlacements: rejectUnexpectedCall(),
    editPlacements: rejectUnexpectedCall(),
    list: rejectUnexpectedCall(),
    create: rejectUnexpectedCall(),
    rename: rejectUnexpectedCall(),
    open: rejectUnexpectedCall(),
    saveSynopsis: rejectUnexpectedCall(),
    saveAuthors: rejectUnexpectedCall(),
    saveDescription: rejectUnexpectedCall(),
    saveCaption: rejectUnexpectedCall(),
    readChapters: rejectUnexpectedCall(),
    readComposition: rejectUnexpectedCall(),
    readCountries: rejectUnexpectedCall(),
    readPhotoSource: rejectUnexpectedCall(),
    createChapter: rejectUnexpectedCall(),
    updateChapter: rejectUnexpectedCall(),
    readChapterPhotos: rejectUnexpectedCall(),
    refreshPhotos: rejectUnexpectedCall(),
    readTemplates: rejectUnexpectedCall(),
    addSpread: rejectUnexpectedCall(),
    replaceChapterComposition: rejectUnexpectedCall(),
    changeSpreadTemplate: rejectUnexpectedCall(),
    deleteSpread: rejectUnexpectedCall(),
    ...overrides,
  };
}
