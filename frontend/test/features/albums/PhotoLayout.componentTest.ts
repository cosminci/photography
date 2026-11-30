import { describe, expect, it } from "vitest";
import { derivePhotoRows, derivePhotos, limitPhotoWidth } from "../../../src/features/albums/workspace/PhotoLayout";
import type { Photo, PhotoInventory } from "../../../src/features/albums/model/Photo";

describe("canonical photo selection and chronological whole-image rows", () => {
  const photo: Photo = {
    id: "photo",
    filename: "a.jpg",
    capturedLocal: "2026-01-01T10:00:00",
    width: 1200,
    height: 800,
    caption: null,
    thumbnail: { url: "/thumbnails/key/version.jpg", width: 600, height: 400 },
  };
  const inventory: PhotoInventory = {
    placedPhotoIds: [],
    photos: [photo],
    counts: { unplaced: 0, total: 1 },
    processing: { state: "idle", unsupportedCount: 0, skippedCount: 0, issues: [] },
  };

  it("should combine canonical collections using camera-local order, filename and chapter tie-breaks without deriving counts from photos", () => {
    const later = { ...photo, id: "later", capturedLocal: "2026-01-01T10:00:00.001" };
    const undated = { ...photo, id: "undated", capturedLocal: null };
    const uppercase = { ...photo, id: "upper", filename: "A.jpg", capturedLocal: "2026-01-01T10:00" };
    const collections = {
      z: { ...inventory, photos: [later, undated], counts: { unplaced: 1, total: 2 } },
      b: { ...inventory, photos: [photo, uppercase], counts: { unplaced: 1, total: 2 } },
      a: inventory,
    };
    const expectedOrder = [
      ["b", "upper"],
      ["a", "photo"],
      ["b", "photo"],
      ["z", "later"],
      ["z", "undated"],
    ];

    const combined = derivePhotos(["z", "b", "a"], collections);
    const chapter = derivePhotos(["z"], collections);

    expect(combined.photos.map((chapterPhoto) => [chapterPhoto.chapterId, chapterPhoto.photo.id])).toEqual(expectedOrder);
    expect(combined.counts).toEqual({ unplaced: 2, total: 5 });
    expect(chapter.photos.map((chapterPhoto) => chapterPhoto.photo.id)).toEqual(["later", "undated"]);
    expect(derivePhotos([], {})).toEqual({ photos: [], counts: { unplaced: 0, total: 0 } });
  });

  describe.each([200, 320, 320.5, 440.5])("rows at %ipx", (width) => {
    const dimensions: readonly (readonly [number, number])[] = [
      [600, 400],
      [400, 600],
      [400, 400],
      [600, 400],
      [400, 600],
    ];
    const photos = dimensions.map(([sourceWidth, sourceHeight], index) => ({
      chapterId: "chapter",
      photo: { ...photo, id: String(index), thumbnail: { ...photo.thumbnail, width: sourceWidth, height: sourceHeight } },
    }));

    it("should keep the photo order", () => {
      const layout = derivePhotoRows(photos, width);

      expect(listTiles(layout).map(({ photoTile }) => photoTile.photo.photo.id)).toEqual(photos.map((chapterPhoto) => chapterPhoto.photo.id));
    });

    it("should fill every row edge to edge with fixed gaps", () => {
      const layout = derivePhotoRows(photos, width);

      const extents = layout.rows.map((row) => {
        const last = row.photoTiles.at(-1);
        return {
          filled: row.photoTiles.reduce((sum, photoTile) => sum + photoTile.width, 0) + (row.photoTiles.length - 1) * 3,
          left: row.photoTiles[0]?.left,
          right: (last?.left ?? 0) + (last?.width ?? 0),
        };
      });

      expect(extents).toEqual(
        extents.map(() => ({ filled: expect.closeTo(width, 2) as unknown, left: 0, right: expect.closeTo(width, 2) as unknown })),
      );
    });

    it("should preserve every source aspect ratio without cropping", () => {
      const layout = derivePhotoRows(photos, width);

      const ratios = listTiles(layout).map(({ photoTile }) => photoTile.width / photoTile.height);

      expect(ratios).toEqual(
        listTiles(layout).map(
          ({ photoTile }) => expect.closeTo(photoTile.photo.photo.thumbnail.width / photoTile.photo.photo.thumbnail.height, 2) as unknown,
        ),
      );
    });

    it("should place every tile inside its row", () => {
      const layout = derivePhotoRows(photos, width);

      const outside = listTiles(layout).filter(
        ({ row, photoTile }) => photoTile.top < row.top || photoTile.top + photoTile.height > row.top + row.height + 0.000001,
      );

      expect(outside).toEqual([]);
    });

    it("should end the layout at the last row", () => {
      const layout = derivePhotoRows(photos, width);

      const lastRow = layout.rows.at(-1);

      expect(layout.height).toBeCloseTo((lastRow?.top ?? 0) + (lastRow?.height ?? 0));
    });

    it("should lay out no photos as an empty layout", () => {
      const layout = derivePhotoRows([], width);

      expect(layout).toEqual({ height: 0, rows: [] });
    });

    function listTiles(layout: ReturnType<typeof derivePhotoRows>) {
      return layout.rows.flatMap((row) => row.photoTiles.map((photoTile) => ({ row, photoTile })));
    }
  });

  it("should give mixed-row portraits modest emphasis and bound workspace-local pane width", () => {
    const photos = [
      { chapterId: "chapter", photo },
      { chapterId: "chapter", photo: { ...photo, thumbnail: { ...photo.thumbnail, width: 400, height: 600 } } },
    ];

    const rows = derivePhotoRows(photos, 300).rows;
    const heights = rows.flatMap((row) => row.photoTiles.map((photoTile) => photoTile.height));
    const boundedWidths = [limitPhotoWidth(100, 1000), limitPhotoWidth(440, 1000), limitPhotoWidth(900, 1000), limitPhotoWidth(320, 300)];

    expect(heights[1]).toBeCloseTo((heights[0] ?? 0) * (1.12 / 0.96));
    expect(boundedWidths).toEqual([200, 440, 628, 200]);
  });

  it("should filter authoritative used identities but retain canonical collection metadata", () => {
    const used = { ...inventory, placedPhotoIds: [photo.id] };

    const selected = derivePhotos(["chapter", "missing"], { chapter: used });

    expect(selected.photos).toEqual([]);
    expect(used.photos).toEqual([photo]);
  });
});
