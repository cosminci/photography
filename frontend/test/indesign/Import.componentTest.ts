import { describe, expect, it } from "vitest";
import { runImport, type DocumentOptions, type InDesignOptions } from "./InDesign";
import { buildNativeBook } from "./NativeBook";

describe("shipped InDesign import", () => {
  const paper = { name: "Paper", colorValue: [255, 255, 255] };
  const inkFree = { name: "Ink Free\tRegular" };
  const garamond = { name: "Garamond Premier Pro\tRegular" };
  const dragon = { name: "IDDragonXing\tRegular" };
  const untouchedView = { horizontalMeasurementUnits: "picas", verticalMeasurementUnits: "mm", rulerOrigin: "spread" };
  const bookDialog = "Select the complete album InDesign JSON";
  const photographsDialog = { prompt: "Original photographs\nSelect the local folder corresponding to:\n/NAS/coast", folder: "/NAS/coast" };
  const flagsDialog = { prompt: "Country flags\nSelect the local folder corresponding to:\n/", folder: "/" };
  const completion = "\nInspect the complete output before printing.";
  const nothingImported = "\nNo document content was imported.\nNothing has been saved.";
  const incompleteCopy = "\nThis copy is incomplete. Do not print it; retry in a fresh template.\nNothing has been saved.";

  it("should place the cover photographs and attribution in the active template and leave it unsaved", () => {
    const options = buildCoverImport({});

    const outcome = runImport("cover", options);

    expect(outcome).toEqual({
      alerts: [`Imported cover from album.json. Nothing has been saved.${completion}`],
      fileDialogs: [bookDialog],
      folderDialogs: [photographsDialog],
      bookClosed: true,
      label: "imported:album:cover",
      view: untouchedView,
      zeroPoint: [4, 5],
      redraw: true,
      recomposed: true,
      pages: [
        [
          {
            geometricBounds: [21, 1391, 771, 2391],
            strokeWeight: 0,
            label: "photo:photo",
            placed: "/Volumes/NAS/coast/same.jpg",
            image: { geometricBounds: [-174.5, 1129, 950.5, 2629], flip: "horizontal" },
          },
          {
            geometricBounds: [-9, -9, 91, 91],
            strokeWeight: 0,
            label: "photo:photo",
            placed: "/Volumes/NAS/coast/same.jpg",
            image: { geometricBounds: [-42, -71, 108, 129], flip: "horizontal" },
          },
          { geometricBounds: [26, 1287, 94, 1702], strokeWeight: 0, fillColor: { name: "coverTextBg", colorValue: [0, 0, 0] }, opacity: 45 },
          {
            geometricBounds: [30, 1358, 90, 1694],
            label: "cover attribution",
            contents: "Journey of the Shepherds\rby Cosmin & Mara\t2025",
            textFramePreferences: {},
            paragraphs: [
              { appliedFont: inkFree, pointSize: 30, fillColor: paper, justification: "left" },
              { appliedFont: inkFree, pointSize: 12, fillColor: paper, justification: "left", tabs: [{ alignment: "right", position: 180 }] },
            ],
          },
        ],
      ],
      removed: ["process", "profile"],
    });
  });

  it("should place interior photographs, captions, editorial text and each country flag once in code order", () => {
    const countries = [
      { code: "RO", name: "Romania", flag: "/flags/ro.png" },
      { code: "AT", name: "Austria", flag: "/flags/eu/at.png" },
      { code: "RO", name: "Romania", flag: "/flags/ro.png" },
      { code: "FR", name: "France", flag: "/fr.png" },
    ];
    const options = buildInteriorImport({
      book: JSON.stringify(buildInteriorBook(countries)),
      folders: ["/Volumes/NAS/coast", "/Local"],
      existing: ["/Volumes/NAS/coast/same.jpg", "/Local/flags/ro.png", "/Local/flags/eu/at.png", "/Local/fr.png"],
    });

    const outcome = runImport("interior", options);

    const flag = { strokeWeight: 0, image: {}, fitting: ["fillProportionally", "centerContent"] };
    const synopsisParagraph = { appliedFont: inkFree, pointSize: 12, fillColor: paper, justification: "center" };
    const chapterParagraph = { appliedFont: garamond, pointSize: 11, justification: "center" };
    expect(outcome).toEqual({
      alerts: [`Imported interior from album.json. Nothing has been saved.${completion}`],
      fileDialogs: [bookDialog],
      folderDialogs: [photographsDialog, flagsDialog],
      bookClosed: true,
      label: "imported:album:interior",
      view: untouchedView,
      zeroPoint: [4, 5],
      redraw: true,
      recomposed: true,
      pages: [
        [
          {
            geometricBounds: [-3.5, 120, 783.5, 1080],
            strokeWeight: 0,
            fillColor: { name: "synopsisCol", colorValue: [40, 40, 40] },
            arrangement: "back",
          },
          {
            geometricBounds: [120, 360, 545, 840],
            label: "text:spread-0",
            contents: "Synopsis\r\r\rS synopsis",
            textFramePreferences: { verticalJustification: "center" },
            paragraphs: [{ ...synopsisParagraph, pointSize: 30 }, synopsisParagraph, synopsisParagraph, synopsisParagraph],
          },
          { geometricBounds: [549, 120, 593, 1080], strokeWeight: 0, fillColor: paper },
          { ...flag, geometricBounds: [557, 533, 585, 575], placed: "/Local/flags/eu/at.png" },
          { ...flag, geometricBounds: [557, 579, 585, 621], placed: "/Local/fr.png" },
          { ...flag, geometricBounds: [557, 625, 585, 667], placed: "/Local/flags/ro.png" },
        ],
        [
          {
            geometricBounds: [120, 200, 645, 1000],
            label: "text:spread-1",
            contents: "Tara\r\rȘ description\r\r\rJanuary 2025",
            textFramePreferences: { verticalJustification: "center" },
            paragraphs: [
              { appliedFont: dragon, pointSize: 30, justification: "center" },
              chapterParagraph,
              chapterParagraph,
              chapterParagraph,
              chapterParagraph,
              chapterParagraph,
            ],
          },
        ],
        [
          {
            geometricBounds: [0, 0, 100, 100],
            strokeWeight: 0,
            label: "photo:photo",
            placed: "/Volumes/NAS/coast/same.jpg",
            image: { geometricBounds: [-33, -62, 117, 138], flip: "horizontal" },
          },
          {
            geometricBounds: [78, 0, 90, 18],
            label: "caption",
            contents: "Ș caption",
            textFramePreferences: { insetSpacing: [0, 4, 0, 4], autoSizingReferencePoint: "topLeftPoint", autoSizingType: "widthOnly" },
            paragraphs: [{ appliedFont: garamond, pointSize: 8, fillColor: paper }],
          },
          {
            geometricBounds: [76, 0, 87, 18],
            strokeWeight: 0,
            fillColor: { name: "captionBg", colorValue: [1, 2, 3] },
            opacity: 45,
            arrangement: "backward",
          },
        ],
      ],
      removed: ["process", "profile"],
    });
  });

  it("should ask only for the photograph folder when no chapter has countries", () => {
    const options = buildInteriorImport({ book: JSON.stringify(buildInteriorBook([])), folders: ["/Volumes/NAS/coast"] });

    const outcome = runImport("interior", options);

    expect({
      alerts: outcome.alerts,
      folderDialogs: outcome.folderDialogs,
      synopsis: outcome.pages[0]?.map((pageItem) => pageItem.geometricBounds),
    }).toEqual({
      alerts: [`Imported interior from album.json. Nothing has been saved.${completion}`],
      folderDialogs: [photographsDialog],
      synopsis: [
        [-3.5, 120, 783.5, 1080],
        [120, 360, 545, 840],
      ],
    });
  });

  it("should credit a single author without a conjunction", () => {
    const book = buildCoverBook();
    const options = buildCoverImport({ book: JSON.stringify({ ...book, album: { ...book.album, authors: ["Cosmin"] } }) });

    const outcome = runImport("cover", options);

    expect(outcome.pages[0]?.map((pageItem) => ("contents" in pageItem ? pageItem.contents : pageItem.label))).toEqual([
      "photo:photo",
      "photo:photo",
      undefined,
      "Journey of the Shepherds\rby Cosmin\t2025",
    ]);
  });

  it("should place an unmirrored photograph without a caption when its original has no caption", () => {
    const options = buildInteriorImport({
      book: JSON.stringify(buildInteriorBookWithPhoto({ captionCorner: "bottom_left", mirrored: false }, null)),
    });

    const outcome = runImport("interior", options);

    expect(outcome.pages[2]).toEqual([
      {
        geometricBounds: [0, 0, 100, 100],
        strokeWeight: 0,
        label: "photo:photo",
        placed: "/Volumes/NAS/coast/same.jpg",
        image: { geometricBounds: [-33, -38, 117, 162] },
      },
    ]);
  });

  it.each([
    { corner: "top_left", caption: [10, 0, 22, 18], background: [8, 0, 19, 18], reference: "topLeftPoint", justification: undefined },
    { corner: "top_right", caption: [10, 82, 22, 100], background: [8, 82, 19, 100], reference: "topRightPoint", justification: "right" },
    { corner: "bottom_left", caption: [78, 0, 90, 18], background: [76, 0, 87, 18], reference: "topLeftPoint", justification: undefined },
    { corner: "bottom_right", caption: [78, 82, 90, 100], background: [76, 82, 87, 100], reference: "topRightPoint", justification: "right" },
  ])("should anchor the caption to its saved $corner slot corner", ({ corner, caption, background, reference, justification }) => {
    const options = buildInteriorImport({ book: JSON.stringify(buildInteriorBookWithPhoto({ captionCorner: corner, mirrored: true }, "Ș caption")) });

    const outcome = runImport("interior", options);

    expect(outcome.pages[2]?.slice(1)).toEqual([
      {
        geometricBounds: caption,
        label: "caption",
        contents: "Ș caption",
        textFramePreferences: { insetSpacing: [0, 4, 0, 4], autoSizingReferencePoint: reference, autoSizingType: "widthOnly" },
        paragraphs: [{ appliedFont: garamond, pointSize: 8, fillColor: paper, justification }],
      },
      { geometricBounds: background, strokeWeight: 0, fillColor: { name: "captionBg", colorValue: [1, 2, 3] }, opacity: 45, arrangement: "backward" },
    ]);
  });

  it.each(["cover" as const, "interior" as const])("should require an open %s template before asking for files", (part) => {
    const options = buildCoverImport({ document: null });

    const outcome = runImport(part, options);

    expect({
      alerts: outcome.alerts,
      fileDialogs: outcome.fileDialogs,
      folderDialogs: outcome.folderDialogs,
      bookClosed: outcome.bookClosed,
    }).toEqual({
      alerts: [`Import failed: Open the empty Saal ${part} template first.${nothingImported}`],
      fileDialogs: [],
      folderDialogs: [],
      bookClosed: false,
    });
  });

  it.each([
    { outcome: "cancel", book: null, alerts: [], bookClosed: false },
    {
      outcome: "invalid book",
      book: "{}",
      alerts: [`Import failed: Invalid print book: unsupported formatVersion${nothingImported}`],
      bookClosed: true,
    },
  ])("should use and preserve the active document without asking for another template: $outcome", ({ book, alerts, bookClosed }) => {
    const options = buildCoverImport({ book });

    const outcome = runImport("cover", options);

    expect({
      alerts: outcome.alerts,
      fileDialogs: outcome.fileDialogs,
      folderDialogs: outcome.folderDialogs,
      bookClosed: outcome.bookClosed,
      label: outcome.label,
      view: outcome.view,
      zeroPoint: outcome.zeroPoint,
      redraw: outcome.redraw,
      pages: outcome.pages,
    }).toEqual({
      alerts,
      fileDialogs: [bookDialog],
      folderDialogs: [],
      bookClosed,
      label: "",
      view: untouchedView,
      zeroPoint: [4, 5],
      redraw: true,
      pages: [[]],
    });
  });

  it.each([
    {
      dialog: "photograph",
      part: "interior" as const,
      options: buildInteriorImport({ folders: [null] }),
      dialogs: [photographsDialog],
      pages: [[], [], []],
    },
    {
      dialog: "country flag",
      part: "interior" as const,
      options: buildInteriorImport({ folders: ["/Volumes/NAS/coast", null] }),
      dialogs: [photographsDialog, { prompt: "Country flags\nSelect the local folder corresponding to:\n/flags", folder: "/flags" }],
      pages: [[], [], []],
    },
    { dialog: "cover photograph", part: "cover" as const, options: buildCoverImport({ folders: [null] }), dialogs: [photographsDialog], pages: [[]] },
  ])("should leave the template untouched when the $dialog folder selection is cancelled", ({ part, options, dialogs, pages }) => {
    const outcome = runImport(part, options);

    expect({ alerts: outcome.alerts, folderDialogs: outcome.folderDialogs, label: outcome.label, pages: outcome.pages }).toEqual({
      alerts: [],
      folderDialogs: dialogs,
      label: "",
      pages,
    });
  });

  it.each([
    {
      failure: "an unreadable book file",
      part: "cover" as const,
      options: buildCoverImport({ readable: false }),
      message: "Cannot open JSON: /Books/album.json: permission denied",
      label: "",
    },
    {
      failure: "a missing local photograph",
      part: "cover" as const,
      options: buildCoverImport({ existing: [] }),
      message: "Missing local resource:\n/NAS/coast/same.jpg\nMapped to:\n/Volumes/NAS/coast/same.jpg",
      label: "",
    },
    {
      failure: "conflicting flag sources",
      part: "interior" as const,
      options: buildInteriorImport({
        book: JSON.stringify(
          buildInteriorBook([
            { code: "RO", name: "Romania", flag: "/flags/ro.png" },
            { code: "RO", name: "Romania", flag: "/flags/romania.png" },
          ]),
        ),
      }),
      message: "Conflicting flag source for RO",
      label: "",
    },
    {
      failure: "a missing cover font",
      part: "cover" as const,
      options: buildCoverImport({ missingFonts: ["Ink Free\tRegular"] }),
      message: "Install the required font before import: Ink Free\tRegular",
      label: "",
    },
    {
      failure: "an inactive interior font",
      part: "interior" as const,
      options: buildInteriorImport({ inactiveFonts: ["IDDragonXing\tRegular"] }),
      message: "Install the required font before import: IDDragonXing\tRegular",
      label: "",
    },
    {
      failure: "a previously imported document",
      part: "cover" as const,
      options: buildCoverImport({ document: { ...buildCoverDocument(), label: "imported:album:cover" } }),
      message: "This document already contains an attempted import. Retry in a fresh template copy.",
      label: "imported:album:cover",
    },
    {
      failure: "a facing-pages template",
      part: "cover" as const,
      options: buildCoverImport({ document: { ...buildCoverDocument(), facingPages: true } }),
      message: "Use the Saal template with one complete spread per InDesign page.",
      label: "",
    },
    {
      failure: "a populated template",
      part: "cover" as const,
      options: buildCoverImport({ document: { ...buildCoverDocument(), populated: true } }),
      message: "Use a fresh, empty Saal template, not an already populated document.",
      label: "",
    },
    ...[{ pageWidth: 2401 }, { pageHeight: 781 }, { pages: 2 }].map((geometry) => ({
      failure: `an interior template with ${JSON.stringify(geometry)}`,
      part: "interior" as const,
      options: buildInteriorImport({ document: { ...buildInteriorDocument(), ...geometry } }),
      message: "Interior template geometry or page count does not match this saved book.",
      label: "",
    })),
    ...[{ pages: 2 }, { pageWidth: 2510 }, { pageHeight: 790 }].map((geometry) => ({
      failure: `a cover template with ${JSON.stringify(geometry)}`,
      part: "cover" as const,
      options: buildCoverImport({ document: { ...buildCoverDocument(), ...geometry } }),
      message: "Cover template artwork dimensions do not match this saved book.",
      label: "",
    })),
    ...[
      [{ orientation: "vertical" as const, location: 1215 }],
      [{ orientation: "vertical" as const, location: 1287 }],
      [
        { orientation: "horizontal" as const, location: 1215 },
        { orientation: "horizontal" as const, location: 1287 },
      ],
    ].map((guides) => ({
      failure: `cover spine guides ${JSON.stringify(guides)}`,
      part: "cover" as const,
      options: buildCoverImport({ document: { ...buildCoverDocument(), guides } }),
      message: "Cover spine guides do not match the saved book's page-dependent spine.",
      label: "",
    })),
    ...[
      { xPt: -5, yPt: 0, widthPt: 100, heightPt: 100 },
      { xPt: 0, yPt: -5, widthPt: 100, heightPt: 100 },
      { xPt: 2305, yPt: 0, widthPt: 100, heightPt: 100 },
      { xPt: 0, yPt: 685, widthPt: 100, heightPt: 100 },
    ].map((frame) => ({
      failure: `a slot beyond the bleed at ${JSON.stringify(frame)}`,
      part: "interior" as const,
      options: buildInteriorImport({
        document: { ...buildInteriorDocument(), bleed: 3 },
        book: JSON.stringify(buildInteriorBookWithSlot(frame)),
        folders: ["/Volumes/NAS/coast"],
      }),
      message: "Insufficient template bleed for spread spread-2, slot slot",
      label: "",
    })),
    {
      failure: "a document closed during import",
      part: "interior" as const,
      options: buildInteriorImport({ document: { ...buildInteriorDocument(), valid: false }, overset: ["caption"] }),
      message: "Caption does not fit its saved slot: Ș caption",
      label: "incomplete:album:interior",
    },
  ])("should report $failure without claiming imported content", ({ part, options, message, label }) => {
    const outcome = runImport(part, options);

    expect({ alerts: outcome.alerts, label: outcome.label, view: outcome.view, zeroPoint: outcome.zeroPoint, redraw: outcome.redraw }).toEqual({
      alerts: [`Import failed: ${message}${nothingImported}`],
      label,
      view: untouchedView,
      zeroPoint: [4, 5],
      redraw: true,
    });
  });

  it.each([
    {
      failure: "the document holds an earlier incomplete attempt",
      part: "cover" as const,
      options: buildCoverImport({ document: { ...buildCoverDocument(), label: "incomplete:album:cover" } }),
      message: "This document already contains an attempted import. Retry in a fresh template copy.",
      placed: [0],
    },
    {
      failure: "a caption is overset",
      part: "interior" as const,
      options: buildInteriorImport({ overset: ["caption"] }),
      message: "Caption does not fit its saved slot: Ș caption",
      placed: [4, 1, 2],
    },
    {
      failure: "a left caption grows past its slot",
      part: "interior" as const,
      options: buildInteriorImport({
        book: JSON.stringify(
          buildInteriorBookWithPhoto({ captionCorner: "top_left", mirrored: true }, "A caption longer than the fifty points of this slot"),
        ),
      }),
      message: "Caption does not fit its saved slot: A caption longer than the fifty points of this slot",
      placed: [2, 1, 2],
    },
    {
      failure: "a right caption grows past its slot",
      part: "interior" as const,
      options: buildInteriorImport({
        book: JSON.stringify(
          buildInteriorBookWithPhoto({ captionCorner: "top_right", mirrored: true }, "A caption longer than the fifty points of this slot"),
        ),
      }),
      message: "Caption does not fit its saved slot: A caption longer than the fifty points of this slot",
      placed: [2, 1, 2],
    },
    {
      failure: "the synopsis is overset",
      part: "interior" as const,
      options: buildInteriorImport({ overset: ["text:spread-0"] }),
      message: "Overset synopsis text on spread spread-0",
      placed: [2, 0, 0],
    },
    {
      failure: "the chapter text is overset",
      part: "interior" as const,
      options: buildInteriorImport({ overset: ["text:spread-1"] }),
      message: "Overset chapter text on spread spread-1",
      placed: [4, 1, 0],
    },
    {
      failure: "the cover title wraps",
      part: "cover" as const,
      options: buildCoverImport({ glyphWidth: 0.5 }),
      message: "Cover title does not fit on one line. The document is incomplete; do not print it.",
      placed: [4],
    },
    {
      failure: "the cover attribution is overset",
      part: "cover" as const,
      options: buildCoverImport({ overset: ["cover attribution"] }),
      message: "Cover attribution/year does not fit. The document is incomplete; do not print it.",
      placed: [4],
    },
    {
      failure: "the attribution is wider than a short title",
      part: "cover" as const,
      options: buildCoverImport({ book: JSON.stringify(buildNativeBook()) }),
      message: "Cover attribution/year does not fit. The document is incomplete; do not print it.",
      placed: [4],
    },
    {
      failure: "the glyph preflight rule is unavailable",
      part: "cover" as const,
      options: buildCoverImport({ preflight: { timedOut: false, results: [], ruleAvailable: false, processValid: true, profileValid: true } }),
      message: "Unavailable preflight rule ADBE_MissingGlyph",
      placed: [4],
    },
  ])("should mark the copy incomplete when $failure", ({ part, options, message, placed }) => {
    const outcome = runImport(part, options);

    expect({
      alerts: outcome.alerts,
      label: outcome.label,
      view: outcome.view,
      zeroPoint: outcome.zeroPoint,
      redraw: outcome.redraw,
      placed: outcome.pages.map((page) => page.length),
    }).toEqual({
      alerts: [`Import failed: ${message}${incompleteCopy}`],
      label: `incomplete:album:${part}`,
      view: untouchedView,
      zeroPoint: [4, 5],
      redraw: true,
      placed,
    });
  });

  it.each([
    {
      result: "a timed-out preflight",
      preflight: { timedOut: true },
      warnings: "\nGlyph preflight timed out. Inspect the PDF for missing glyphs.",
      removed: ["process", "profile"],
    },
    {
      result: "absent preflight results",
      preflight: { results: null },
      warnings: "\nGlyph preflight results are unavailable. Inspect the PDF for missing glyphs.",
      removed: ["process", "profile"],
    },
    {
      result: "truncated preflight results",
      preflight: { results: [0, ""] },
      warnings: "\nGlyph preflight results are unavailable. Inspect the PDF for missing glyphs.",
      removed: ["process", "profile"],
    },
    {
      result: "empty preflight issues",
      preflight: { results: [0, "", null] },
      warnings: "\nGlyph preflight results are unavailable. Inspect the PDF for missing glyphs.",
      removed: ["process", "profile"],
    },
    {
      result: "missing glyphs",
      preflight: {
        results: [
          0,
          "",
          [
            [0, "Missing glyph ț", 3],
            [0, "Missing glyph ș", ""],
          ],
        ],
      },
      warnings: "\nInDesign found unsupported glyphs:\nPage 3: Missing glyph ț\nMissing glyph ș",
      removed: ["process", "profile"],
    },
    { result: "an already removed process", preflight: { processValid: false }, warnings: "", removed: ["profile"] },
    { result: "an already removed profile", preflight: { profileValid: false }, warnings: "", removed: ["process"] },
  ])("should report $result after a complete import", ({ preflight, warnings, removed }) => {
    const options = buildCoverImport({
      preflight: { timedOut: false, results: [0, "", []], ruleAvailable: true, processValid: true, profileValid: true, ...preflight },
    });

    const outcome = runImport("cover", options);

    expect({ alerts: outcome.alerts, label: outcome.label, removed: outcome.removed }).toEqual({
      alerts: [`Imported cover from album.json. Nothing has been saved.${warnings}${completion}`],
      label: "imported:album:cover",
      removed,
    });
  });

  function buildCoverDocument(): DocumentOptions {
    return {
      valid: true,
      label: "",
      facingPages: false,
      pageWidth: 2502,
      pageHeight: 798,
      bleed: 9,
      pages: 1,
      guides: [
        { orientation: "vertical", location: 1215 },
        { orientation: "vertical", location: 1287 },
      ],
      populated: false,
      colors: [],
    };
  }

  function buildInteriorDocument(): DocumentOptions {
    return { ...buildCoverDocument(), pageWidth: 2400, pageHeight: 780, pages: 3, guides: [], colors: ["captionBg"] };
  }

  function buildCoverBook() {
    const book = buildNativeBook();
    return {
      ...book,
      album: { ...book.album, title: "Journey of the Shepherds 2025" },
      cover: { ...book.cover, frontFrame: { xPt: 1400, yPt: 30, widthPt: 1000, heightPt: 750 } },
    };
  }

  function buildInteriorBook(countries: readonly { readonly code: string; readonly name: string; readonly flag: string }[]) {
    const book = buildNativeBook();
    return { ...book, chapters: book.chapters.map((chapter) => ({ ...chapter, countries })) };
  }

  function buildInteriorBookWithPhoto(placement: { readonly captionCorner: string; readonly mirrored: boolean }, caption: string | null) {
    const book = buildInteriorBook([]);
    return {
      ...book,
      sources: book.sources.map((source) => ({ ...source, caption })),
      interior: {
        ...book.interior,
        spreads: book.interior.spreads.map((spread) => ({
          ...spread,
          placements: spread.placements.map((placed) => ({
            ...placed,
            captionCorner: placement.captionCorner,
            transform: { ...placed.transform, mirrored: placement.mirrored },
          })),
        })),
      },
    };
  }

  function buildInteriorBookWithSlot(frame: { readonly xPt: number; readonly yPt: number; readonly widthPt: number; readonly heightPt: number }) {
    const book = buildInteriorBook([]);
    return {
      ...book,
      interior: {
        ...book.interior,
        spreads: book.interior.spreads.map((spread) => ({ ...spread, slots: spread.slots.map((slot) => ({ ...slot, frame })) })),
      },
    };
  }

  function buildCoverImport(overrides: Partial<InDesignOptions>): InDesignOptions {
    return {
      document: buildCoverDocument(),
      book: JSON.stringify(buildCoverBook()),
      readable: true,
      folders: ["/Volumes/NAS/coast"],
      existing: ["/Volumes/NAS/coast/same.jpg"],
      missingFonts: [],
      inactiveFonts: [],
      glyphWidth: 0.25,
      overset: [],
      preflight: { timedOut: false, results: [0, "", []], ruleAvailable: true, processValid: true, profileValid: true },
      ...overrides,
    };
  }

  function buildInteriorImport(overrides: Partial<InDesignOptions>): InDesignOptions {
    return buildCoverImport({
      document: buildInteriorDocument(),
      book: JSON.stringify(buildInteriorBook([{ code: "RO", name: "Romania", flag: "/flags/ro.png" }])),
      folders: ["/Volumes/NAS/coast", "/Local/flags"],
      existing: ["/Volumes/NAS/coast/same.jpg", "/Local/flags/ro.png"],
      ...overrides,
    });
  }
});
