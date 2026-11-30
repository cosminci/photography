import { vi } from "vitest";
import type { AlbumClient } from "../../../src/features/albums/model/Album";

export function buildAlbumClient(overrides: Partial<AlbumClient> = {}): AlbumClient {
  const unexpected = () => vi.fn().mockRejectedValue(new Error("Unexpected album client call"));
  return {
    exportBook: unexpected(),
    readPhoto: unexpected(),
    readGearCatalog: unexpected(),
    readChapterGear: unexpected(),
    saveChapterGear: unexpected(),
    createCamera: unexpected(),
    updateCamera: unexpected(),
    deleteCamera: unexpected(),
    createLens: unexpected(),
    updateLens: unexpected(),
    deleteLens: unexpected(),
    readPlacements: unexpected(),
    editPlacements: unexpected(),
    list: unexpected(),
    create: unexpected(),
    rename: unexpected(),
    open: unexpected(),
    saveSynopsis: unexpected(),
    saveAuthors: unexpected(),
    saveDescription: unexpected(),
    saveCaption: unexpected(),
    readChapters: unexpected(),
    readComposition: unexpected(),
    readCountries: unexpected(),
    readPhotoSource: unexpected(),
    createChapter: unexpected(),
    updateChapter: unexpected(),
    readChapterPhotos: unexpected(),
    refreshPhotos: unexpected(),
    readTemplates: unexpected(),
    addSpread: unexpected(),
    replaceChapterComposition: unexpected(),
    changeSpreadTemplate: unexpected(),
    deleteSpread: unexpected(),
    ...overrides,
  };
}
