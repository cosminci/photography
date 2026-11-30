import { createContext, runInContext } from "node:vm";
import { runScripts } from "./Scripts";

export interface Guide {
  readonly orientation: "horizontal" | "vertical";
  readonly location: number;
}

export interface DocumentOptions {
  readonly valid: boolean;
  readonly label: string;
  readonly facingPages: boolean;
  readonly pageWidth: number;
  readonly pageHeight: number;
  readonly bleed: number;
  readonly pages: number;
  readonly guides: readonly Guide[];
  readonly populated: boolean;
  readonly colors: readonly string[];
}

export interface PreflightOptions {
  readonly timedOut: boolean;
  readonly results: unknown;
  readonly ruleAvailable: boolean;
  readonly processValid: boolean;
  readonly profileValid: boolean;
}

export interface InDesignOptions {
  readonly document: DocumentOptions | null;
  readonly book: string | null;
  readonly readable: boolean;
  readonly folders: readonly (string | null)[];
  readonly existing: readonly string[];
  readonly missingFonts: readonly string[];
  readonly inactiveFonts: readonly string[];
  readonly glyphWidth: number;
  readonly overset: readonly string[];
  readonly preflight: PreflightOptions;
}

export interface FolderDialog {
  readonly prompt: string;
  readonly folder: string;
}

class Collection<T> {
  readonly #entries: readonly T[];

  constructor(entries: readonly T[]) {
    this.#entries = entries;
  }

  get length(): number {
    return this.#entries.length;
  }

  item(index: number): T | undefined {
    return this.#entries[index];
  }

  lastItem(): T | undefined {
    return this.#entries.at(-1);
  }
}

export class FakeColor {
  constructor(
    readonly name: string,
    readonly colorValue: readonly number[],
  ) {}

  readonly #valid = true;

  get isValid(): boolean {
    return this.#valid;
  }
}

class FakeFont {
  readonly #available: boolean;
  readonly #installed: boolean;

  constructor(
    readonly name: string,
    { available, installed }: { readonly available: boolean; readonly installed: boolean },
  ) {
    this.#available = available;
    this.#installed = installed;
  }

  get isValid(): boolean {
    return this.#available;
  }

  get status(): string {
    return this.#installed ? "installed" : "notAvailable";
  }
}

class FakeImage {
  geometricBounds?: readonly number[];
  flip?: string;
}

export class FakeRectangle {
  readonly geometricBounds: readonly number[];
  readonly strokeWeight: number;
  fillColor?: FakeColor;
  label?: string;
  placed?: string;
  image?: FakeImage;
  opacity: number | undefined;
  arrangement?: string;
  fitting?: string[];

  constructor({ geometricBounds, strokeWeight }: { readonly geometricBounds: readonly number[]; readonly strokeWeight: number }) {
    this.geometricBounds = geometricBounds;
    this.strokeWeight = strokeWeight;
  }

  get images(): Collection<FakeImage | undefined> {
    return new Collection([this.image]);
  }

  get transparencySettings(): { readonly blendingSettings: { opacity: number | undefined } } {
    const read = (): number | undefined => this.opacity;
    const write = (value: number | undefined): void => {
      this.opacity = value;
    };
    return {
      blendingSettings: {
        get opacity() {
          return read();
        },
        set opacity(value: number | undefined) {
          write(value);
        },
      },
    };
  }

  place(file: { readonly fsName: string }): void {
    this.placed = file.fsName;
    this.image = new FakeImage();
  }

  fit(option: string): void {
    this.fitting = [...(this.fitting ?? []), option];
  }

  sendBackward(): void {
    this.arrangement = "backward";
  }

  sendToBack(): void {
    this.arrangement = "back";
  }
}

interface Line {
  readonly horizontalOffset: number;
  readonly endHorizontalOffset: number;
}

export class FakeParagraph {
  appliedFont?: FakeFont;
  pointSize?: number;
  fillColor?: FakeColor;
  justification?: string;
  tabs?: { alignment?: string; position?: number }[];
  readonly #frame: FakeTextFrame;
  readonly #index: number;

  constructor(frame: FakeTextFrame, index: number) {
    this.#frame = frame;
    this.#index = index;
  }

  get tabStops(): { readonly add: () => { alignment?: string; position?: number } } {
    return {
      add: () => {
        const tab = {};
        this.tabs = [...(this.tabs ?? []), tab];
        return tab;
      },
    };
  }

  get width(): number {
    const text = (this.#frame.contents ?? "").split("\r")[this.#index] ?? "";
    return text.length * (this.pointSize ?? 12) * this.#frame.glyphWidth;
  }

  get lines(): Collection<Line> {
    const [, left, , right] = this.#frame.geometricBounds as [number, number, number, number];
    const position = this.tabs?.[0]?.position;
    if (position !== undefined) return new Collection([{ horizontalOffset: left, endHorizontalOffset: left + Math.max(position, this.width) }]);
    const count = Math.max(1, Math.ceil(this.width / (right - left)));
    return new Collection(
      Array.from({ length: count }, (_, line) => ({
        horizontalOffset: left,
        endHorizontalOffset: left + (line < count - 1 ? right - left : this.width - (count - 1) * (right - left)),
      })),
    );
  }
}

export class FakeTextFrame {
  geometricBounds: readonly number[];
  label?: string;
  contents?: string;
  readonly textFramePreferences: Record<string, unknown> = {};
  readonly paragraphs: FakeParagraph[] = [];
  readonly #composition: { readonly glyphWidth: number; readonly overset: readonly string[] };

  constructor(
    { geometricBounds }: { readonly geometricBounds: readonly number[] },
    composition: { readonly glyphWidth: number; readonly overset: readonly string[] },
  ) {
    this.geometricBounds = geometricBounds;
    this.#composition = composition;
  }

  get glyphWidth(): number {
    return this.#composition.glyphWidth;
  }

  get overflows(): boolean {
    return this.#composition.overset.includes(this.label ?? "");
  }

  get parentStory(): {
    readonly paragraphs: { readonly item: (index: number) => FakeParagraph };
    readonly lines: { readonly lastItem: () => Line | undefined };
  } {
    return {
      paragraphs: { item: (index) => (this.paragraphs[index] ??= new FakeParagraph(this, index)) },
      lines: { lastItem: () => this.paragraphs.at(-1)?.lines.lastItem() },
    };
  }

  recompose(): void {
    if (this.textFramePreferences["autoSizingType"] !== "widthOnly") return;
    const [top, left, bottom, right] = this.geometricBounds as [number, number, number, number];
    const width = Math.max(...this.paragraphs.map((paragraph) => paragraph.width));
    this.geometricBounds =
      this.textFramePreferences["autoSizingReferencePoint"] === "topRightPoint"
        ? [top, right - width, bottom, right]
        : [top, left, bottom, left + width];
  }
}

export class FakePage {
  readonly items: (FakeRectangle | FakeTextFrame)[] = [];
  readonly #guides: readonly Guide[];
  readonly #populated: boolean;
  readonly #composition: { readonly glyphWidth: number; readonly overset: readonly string[] };

  constructor(guides: readonly Guide[], populated: boolean, composition: { readonly glyphWidth: number; readonly overset: readonly string[] }) {
    this.#guides = guides;
    this.#populated = populated;
    this.#composition = composition;
  }

  get guides(): Collection<Guide> {
    return new Collection(this.#guides);
  }

  get allPageItems(): readonly unknown[] {
    return this.#populated ? [{}, ...this.items] : this.items;
  }

  get rectangles(): { readonly add: (properties: { readonly geometricBounds: readonly number[]; readonly strokeWeight: number }) => FakeRectangle } {
    return {
      add: (properties) => {
        const rectangle = new FakeRectangle(properties);
        this.items.push(rectangle);
        return rectangle;
      },
    };
  }

  get textFrames(): { readonly add: (properties: { readonly geometricBounds: readonly number[] }) => FakeTextFrame } {
    return {
      add: (properties) => {
        const frame = new FakeTextFrame(properties, this.#composition);
        this.items.push(frame);
        return frame;
      },
    };
  }
}

export class FakeDocument {
  readonly id = 7;
  readonly labels = new Map<string, string>();
  readonly viewPreferences = { horizontalMeasurementUnits: "picas", verticalMeasurementUnits: "mm", rulerOrigin: "spread" };
  zeroPoint: readonly number[] = [4, 5];
  readonly documentPreferences: Record<string, number | boolean>;
  readonly pageList: readonly FakePage[];
  readonly colorList: FakeColor[];
  recomposed = false;
  readonly #valid: boolean;

  constructor(options: DocumentOptions, composition: { readonly glyphWidth: number; readonly overset: readonly string[] }) {
    this.#valid = options.valid;
    if (options.label !== "") this.labels.set("photography.bookImport", options.label);
    this.documentPreferences = {
      facingPages: options.facingPages,
      pageWidth: options.pageWidth,
      pageHeight: options.pageHeight,
      documentBleedTopOffset: options.bleed,
      documentBleedBottomOffset: options.bleed,
      documentBleedInsideOrLeftOffset: options.bleed,
      documentBleedOutsideOrRightOffset: options.bleed,
    };
    this.pageList = Array.from({ length: options.pages }, () => new FakePage(options.guides, options.populated, composition));
    this.colorList = options.colors.map((name) => new FakeColor(name, [1, 2, 3]));
  }

  get isValid(): boolean {
    return this.#valid;
  }

  get pages(): Collection<FakePage> {
    return new Collection(this.pageList);
  }

  get colors(): {
    readonly itemByName: (name: string) => FakeColor | { readonly isValid: false };
    readonly add: (properties: { readonly name: string; readonly colorValue: readonly number[] }) => FakeColor;
  } {
    return {
      itemByName: (name) => this.colorList.find((color) => color.name === name) ?? { isValid: false },
      add: ({ name, colorValue }) => {
        const color = new FakeColor(name, colorValue);
        this.colorList.push(color);
        return color;
      },
    };
  }

  get swatches(): { readonly itemByName: (name: string) => FakeColor } {
    return { itemByName: (name) => new FakeColor(name, [255, 255, 255]) };
  }

  extractLabel(key: string): string {
    return this.labels.get(key) ?? "";
  }

  insertLabel(key: string, value: string): void {
    this.labels.set(key, value);
  }

  recompose(): void {
    this.recomposed = true;
  }
}

export interface ImportOutcome {
  readonly alerts: readonly string[];
  readonly fileDialogs: readonly string[];
  readonly folderDialogs: readonly FolderDialog[];
  readonly bookClosed: boolean;
  readonly label: string;
  readonly view: Readonly<Record<string, string>> | null;
  readonly zeroPoint: readonly number[] | null;
  readonly redraw: boolean;
  readonly recomposed: boolean;
  readonly pages: readonly (readonly (FakeRectangle | FakeTextFrame)[])[];
  readonly removed: readonly string[];
}

export function runImport(part: "cover" | "interior", options: InDesignOptions): ImportOutcome {
  const alerts: string[] = [];
  const fileDialogs: string[] = [];
  const folderDialogs: FolderDialog[] = [];
  const removed: string[] = [];
  const folders = [...options.folders];
  const composition = { glyphWidth: options.glyphWidth, overset: options.overset };
  const document = options.document === null ? null : new FakeDocument(options.document, composition);
  let bookClosed = false;
  const book =
    options.book === null
      ? null
      : {
          name: "album.json",
          fsName: "/Books/album.json",
          error: "permission denied",
          encoding: "",
          open: () => options.readable,
          read: () => options.book,
          close: () => {
            bookClosed = true;
          },
        };
  class File {
    readonly exists: boolean;

    constructor(readonly fsName: string) {
      this.exists = options.existing.includes(fsName);
    }

    static openDialog(prompt: string): typeof book {
      fileDialogs.push(prompt);
      return book;
    }
  }
  class Folder {
    constructor(readonly fsName: string) {}

    static selectDialog(prompt: string, folder: Folder): { readonly fsName: string } | null {
      folderDialogs.push({ prompt, folder: folder.fsName });
      const selected = folders.shift() ?? null;
      return selected === null ? null : { fsName: selected };
    }
  }
  const app = {
    documents: { length: document === null ? 0 : 1 },
    activeDocument: document,
    scriptPreferences: { enableRedraw: true },
    fonts: {
      itemByName: (name: string) =>
        new FakeFont(name, { available: !options.missingFonts.includes(name), installed: !options.inactiveFonts.includes(name) }),
    },
    preflightProfiles: {
      add: () => ({
        get isValid() {
          return options.preflight.profileValid;
        },
        preflightRuleInstances: {
          add: (rule: string) => {
            if (!options.preflight.ruleAvailable) throw new Error(`Unavailable preflight rule ${rule}`);
          },
        },
        remove: () => removed.push("profile"),
      }),
    },
    preflightProcesses: {
      add: () => ({
        get isValid() {
          return options.preflight.processValid;
        },
        waitForProcess: () => options.preflight.timedOut,
        aggregatedResults: options.preflight.results,
        remove: () => removed.push("process"),
      }),
    },
  };
  const context = createContext({
    app,
    File,
    Folder,
    alert: (message: string) => alerts.push(message),
    MeasurementUnits: { POINTS: "points" },
    RulerOrigin: { PAGE_ORIGIN: "pageOrigin" },
    FontStatus: { INSTALLED: "installed" },
    HorizontalOrVertical: { VERTICAL: "vertical" },
    ColorModel: { PROCESS: "process" },
    ColorSpace: { RGB: "rgb" },
    Flip: { HORIZONTAL: "horizontal" },
    Justification: { LEFT_ALIGN: "left", RIGHT_ALIGN: "right", CENTER_ALIGN: "center" },
    AutoSizingReferenceEnum: { TOP_LEFT_POINT: "topLeftPoint", TOP_RIGHT_POINT: "topRightPoint" },
    AutoSizingTypeEnum: { WIDTH_ONLY: "widthOnly" },
    VerticalJustification: { CENTER_ALIGN: "center" },
    FitOptions: { FILL_PROPORTIONALLY: "fillProportionally", CENTER_CONTENT: "centerContent" },
    TabStopAlignment: { RIGHT_ALIGN: "right" },
    PreflightRuleFlag: { RETURN_AS_WARNING: "warning" },
  });
  runScripts(context, ["crop.js", "gear.js", "book.jsxinc", "import.jsxinc"]);

  runInContext(`PhotographyImport.main(${JSON.stringify(part)})`, context);

  return {
    alerts,
    fileDialogs,
    folderDialogs,
    bookClosed,
    label: document?.extractLabel("photography.bookImport") ?? "",
    view: document?.viewPreferences ?? null,
    zeroPoint: document?.zeroPoint ?? null,
    redraw: app.scriptPreferences.enableRedraw,
    recomposed: document?.recomposed ?? false,
    pages: document?.pageList.map((page) => page.items) ?? [],
    removed,
  };
}
