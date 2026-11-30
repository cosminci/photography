import "../../../../../scripts/indesign/gear.js";

const mountLabels = {
  sony_e: { id: "sony_e", name: "Sony E" },
  nikon_z: { id: "nikon_z", name: "Nikon Z" },
} as const;
const formatLabels = {
  aps_c: { id: "aps_c", name: "APS-C" },
  full_frame: { id: "full_frame", name: "Full frame" },
} as const;
export type GearMount = keyof typeof mountLabels;
export type SensorFormat = keyof typeof formatLabels;
export const gearMounts: readonly (typeof mountLabels)[GearMount][] = Object.values(mountLabels);
export const sensorFormats: readonly (typeof formatLabels)[SensorFormat][] = Object.values(formatLabels);
export type CameraDetails = { readonly code: string; readonly name: string } & (
  { readonly kind: "fixed_lens" } | { readonly kind: "interchangeable_lens"; readonly mount: GearMount; readonly sensorFormat: SensorFormat }
);
export type Camera = CameraDetails & { readonly id: string };
export interface LensDetails {
  readonly code: string;
  readonly name: string;
  readonly mount: GearMount;
  readonly coverage: SensorFormat;
}
export type Lens = LensDetails & { readonly id: string };
export interface GearCatalog {
  readonly cameras: readonly Camera[];
  readonly lenses: readonly Lens[];
}
export interface CameraSelection {
  readonly cameraId: string;
  readonly lensIds: readonly string[];
}
export interface GearClient {
  readonly readGearCatalog: (signal?: AbortSignal) => Promise<GearCatalog>;
  readonly readChapterGear: (
    request: { readonly albumId: string; readonly chapterId: string },
    signal?: AbortSignal,
  ) => Promise<readonly CameraSelection[]>;
  readonly saveChapterGear: (request: {
    readonly albumId: string;
    readonly chapterId: string;
    readonly cameras: readonly CameraSelection[];
  }) => Promise<void>;
  readonly createCamera: (details: CameraDetails) => Promise<Camera>;
  readonly updateCamera: (id: string, details: CameraDetails) => Promise<void>;
  readonly deleteCamera: (id: string) => Promise<void>;
  readonly createLens: (details: LensDetails) => Promise<Lens>;
  readonly updateLens: (id: string, details: LensDetails) => Promise<void>;
  readonly deleteLens: (id: string) => Promise<void>;
}

export function isLensCompatible(camera: Camera, lens: Lens): boolean {
  return camera.kind === "interchangeable_lens" && camera.mount === lens.mount && (camera.sensorFormat === "aps_c" || lens.coverage === "full_frame");
}

export function describeCompatibility(mount: GearMount, format: SensorFormat): string {
  return `${mountLabels[mount].name} · ${formatLabels[format].name}`;
}

export function validateGear(selected: readonly CameraSelection[], catalog: GearCatalog): string | undefined {
  if (new Set(selected.map((row) => row.cameraId)).size !== selected.length) return "Choose each camera once.";
  for (const row of selected) {
    const camera = catalog.cameras.find((candidateCamera) => candidateCamera.id === row.cameraId);
    if (camera === undefined) return "A selected camera is no longer available.";
    if (new Set(row.lensIds).size !== row.lensIds.length) return "Choose each lens once per camera.";
    if (camera.kind === "fixed_lens") {
      if (row.lensIds.length !== 0) return "Fixed-lens cameras cannot have selected lenses.";
    } else {
      if (row.lensIds.length === 0) return "Choose at least one lens for each interchangeable-lens camera.";
      for (const id of row.lensIds) {
        const lens = catalog.lenses.find((candidateLens) => candidateLens.id === id);
        if (lens === undefined || !isLensCompatible(camera, lens)) return "Choose compatible lenses for each camera.";
      }
    }
  }
  return undefined;
}

export function isSameGear(left: readonly CameraSelection[], right: readonly CameraSelection[]): boolean {
  return (
    left.length === right.length &&
    left.every((row, index) => {
      const rightSelection = right[index];
      return (
        row.cameraId === rightSelection?.cameraId &&
        row.lensIds.length === rightSelection.lensIds.length &&
        row.lensIds.every((id, lensIndex) => id === rightSelection.lensIds[lensIndex])
      );
    })
  );
}

export function describeGear(selection: readonly CameraSelection[], catalog: GearCatalog): string {
  return PhotographyGear.describeGear(selection, catalog);
}

export function describeLenses(names: readonly string[]): string {
  return PhotographyGear.describeLenses(names);
}
