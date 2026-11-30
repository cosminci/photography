export function buildNativeBook() {
  const frame = { xPt: 0, yPt: 0, widthPt: 100, heightPt: 100 };
  const transform = { xPt: 12, yPt: -8, zoom: 1.5, mirrored: true };
  return {
    formatVersion: 1,
    album: { id: "album", title: "Țară", year: 2025, synopsis: "Ș synopsis", authors: ["Cosmin", "Mara"] },
    sources: [{ id: "photo", source: "/NAS/coast", filename: "same.jpg", hash: "hash", width: 4000, height: 3000, caption: "Ș caption" }],
    interior: {
      widthPt: 2400,
      heightPt: 780,
      pageCount: 6,
      spreads: ["synopsis", "chapter_opening", "photos"].map((kind, index) => ({
        id: `spread-${String(index)}`,
        kind,
        textFrame: kind === "photos" ? null : { xPt: 100, yPt: 100, widthPt: 1000, heightPt: 565 },
        slots: kind === "photos" ? [{ id: "slot", frame, captionFrame: frame }] : [],
        placements: kind === "photos" ? [{ slot: "slot", photo: "photo", transform, captionCorner: "bottom_left" }] : [],
      })),
    },
    chapters: [
      {
        id: "chapter",
        name: "Țară",
        description: "Ș description",
        opening: "spread-1",
        firstDay: "2025-01-01",
        days: 1,
        countries: [{ code: "RO", name: "Romania", flag: "/flags/ro.png" }],
        gear: [],
      },
    ],
    cover: {
      widthPt: 2520,
      heightPt: 816,
      spineStartPt: 1224,
      spineWidthPt: 72,
      spineOwner: "front",
      frontSlot: "front",
      backSlot: "back",
      frontFrame: frame,
      backFrame: frame,
      placements: ["front", "back"].map((slot) => ({ slot, photo: "photo", transform })),
    },
    gear: { cameras: [], lenses: [] },
    warnings: [],
  };
}
