import type { SpreadLayout } from "./Layout";

export interface PhotoTransform {
  readonly x: number;
  readonly y: number;
  readonly zoom: number;
  readonly mirrored: boolean;
}

interface PlacementFields {
  readonly id: string;
  readonly slotId: string;
  readonly photoId: string;
  readonly transform: PhotoTransform;
}

export interface SpreadPlacement extends PlacementFields {
  readonly kind: "spread";
  readonly captionCorner: "top_left" | "top_right" | "bottom_left" | "bottom_right";
}
export type CaptionCorner = SpreadPlacement["captionCorner"];
export const captionCorners: readonly CaptionCorner[] = ["top_left", "top_right", "bottom_left", "bottom_right"];
export interface CoverPlacement extends PlacementFields {
  readonly kind: "cover";
}
export type Placement = SpreadPlacement | CoverPlacement;
export interface SpreadContext {
  readonly kind: "spread";
  readonly id: string;
}
export interface CoverContext {
  readonly kind: "cover";
}
export type PlacementContext = SpreadContext | CoverContext;
export interface SpreadSnapshot {
  readonly kind: "spread";
  readonly id: string;
  readonly placements: readonly SpreadPlacement[];
  readonly layout: SpreadLayout;
}
export interface CoverSnapshot {
  readonly kind: "cover";
  readonly placements: readonly CoverPlacement[];
  readonly frontSlotId: string;
  readonly backSlotId: string;
  readonly spineOwner: "front" | "back";
  readonly pageCount: number;
  readonly geometry: CoverGeometry;
}
export interface CoverPhotoFrame {
  readonly x: number;
  readonly width: number;
  readonly height: number;
}
export interface CoverGeometry {
  readonly width: number;
  readonly height: number;
  readonly spineStart: number;
  readonly spineWidth: number;
  readonly front: CoverPhotoFrame;
  readonly back: CoverPhotoFrame;
}
export type PlacementSnapshot = SpreadSnapshot | CoverSnapshot;
export type PlacementEdit =
  | { readonly operation: "bleed"; readonly enabled: boolean }
  | { readonly operation: "spineOwner"; readonly owner: CoverSnapshot["spineOwner"] }
  | { readonly operation: "place"; readonly slotId: string; readonly photoId: string }
  | { readonly operation: "remove"; readonly placementId: string }
  | { readonly operation: "move"; readonly placementId: string; readonly slotId: string }
  | { readonly operation: "adjust"; readonly placementId: string; readonly transform: PhotoTransform }
  | { readonly operation: "captionCorner"; readonly placementId: string; readonly captionCorner: CaptionCorner };

export interface PlacementClient {
  readonly readPlacements: {
    (albumId: string, context: CoverContext, signal?: AbortSignal): Promise<CoverSnapshot>;
    (albumId: string, context: SpreadContext, signal?: AbortSignal): Promise<SpreadSnapshot>;
    (albumId: string, context: PlacementContext, signal?: AbortSignal): Promise<PlacementSnapshot>;
  };
  readonly editPlacements: {
    (albumId: string, context: CoverContext, edit: PlacementEdit): Promise<CoverSnapshot>;
    (albumId: string, context: SpreadContext, edit: PlacementEdit): Promise<SpreadSnapshot>;
    (albumId: string, context: PlacementContext, edit: PlacementEdit): Promise<PlacementSnapshot>;
  };
}
