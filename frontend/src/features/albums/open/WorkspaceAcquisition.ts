import { AlbumRequestError, type Album, type AlbumClient } from "../model/Album";
import type { SpreadContext, SpreadSnapshot } from "../model/Placement";
import { composeSpread, type Spread, type SpreadMembership, type Workspace } from "../model/Workspace";

export type WorkspaceRead = Pick<AlbumClient, "readChapters" | "readComposition" | "readCountries" | "readPhotoSource" | "readChapterPhotos"> & {
  readonly readPlacements: (albumId: string, context: SpreadContext, signal: AbortSignal) => Promise<SpreadSnapshot>;
};

export class AcquisitionConflict extends Error {}

export async function readWorkspace(
  albumId: string,
  client: WorkspaceRead,
  readAlbum: () => Promise<Album>,
  signal: AbortSignal,
): Promise<{ album: Album; workspace: Workspace } | undefined> {
  async function readSpread(member: SpreadMembership): Promise<Spread> {
    const spread = await readExistingMember(client.readPlacements(albumId, { kind: "spread", id: member.id }, signal));
    if (spread.id !== member.id || (spread.layout.kind === "album_start") !== (member.chapter === null))
      throw new AcquisitionConflict("Spread identity mismatch");
    return composeSpread(spread, member.chapter);
  }

  const [album, chapters, members, countries, photoRoot] = await Promise.all([
    readAlbum(),
    client.readChapters(albumId, signal),
    client.readComposition(albumId, signal),
    client.readCountries(signal),
    client.readPhotoSource(signal),
  ]);
  if (signal.aborted) return undefined;
  if (album.id !== albumId) throw new Error("Unexpected album identity");

  const [spreads, inventories] = await Promise.all([
    Promise.all(members.map(readSpread)),
    Promise.all(chapters.map(async (chapter) => [chapter.id, await readExistingMember(client.readChapterPhotos(chapter.id, signal))] as const)),
  ]);
  return { album, workspace: { year: album.year, chapters, countries, photoRoot, spreads, photoInventories: Object.fromEntries(inventories) } };
}

async function readExistingMember<T>(read: Promise<T>): Promise<T> {
  try {
    return await read;
  } catch (failure) {
    if (failure instanceof AlbumRequestError && failure.status === 404)
      throw new AcquisitionConflict("Composition changed during resource acquisition");
    throw failure;
  }
}

export function requireCoherentWorkspace(snapshot: Workspace): void {
  const chapterIds = snapshot.chapters.map((chapter) => chapter.id);
  if (new Set(chapterIds).size !== chapterIds.length) throw new AcquisitionConflict("Duplicate chapter identities");
  const homeIndex = snapshot.chapters.findIndex((chapter) => chapter.kind === "home");
  if (homeIndex !== -1 && homeIndex !== chapterIds.length - 1) throw new AcquisitionConflict("Home must be the final chapter");
  if (new Set(snapshot.spreads.map((spread) => spread.id)).size !== snapshot.spreads.length)
    throw new AcquisitionConflict("Duplicate spread identities");

  let chapterIndex = -1;
  for (const [index, spread] of snapshot.spreads.entries()) {
    if (index === 0) {
      if (spread.kind !== "album_start") throw new AcquisitionConflict("Missing Synopsis opening");
    } else if (spread.kind === "chapter_start") {
      chapterIndex++;
      if (spread.chapter !== chapterIds[chapterIndex]) throw new AcquisitionConflict("Chapter composition changed during acquisition");
    } else if (spread.kind !== "photos_only" || spread.chapter !== chapterIds[chapterIndex]) {
      throw new AcquisitionConflict("Invalid chapter spread block");
    }
  }
  if (snapshot.spreads.length === 0 || chapterIndex + 1 !== chapterIds.length) throw new AcquisitionConflict("Incomplete chapter composition");
}
