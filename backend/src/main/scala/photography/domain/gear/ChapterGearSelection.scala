package photography.domain.gear

import cats.data.NonEmptyVector
import cats.syntax.all.*
import photography.domain.album.ChapterId

enum CameraUse:
  case FixedLens
  case Interchangeable(lenses: NonEmptyVector[LensId])

final case class CameraSelection(camera: CameraId, use: CameraUse)

opaque type GearSelection = Vector[CameraSelection]

object GearSelection:
  val empty: GearSelection = Vector.empty

  def from(entries: Vector[CameraSelection]): Either[Failure, GearSelection] =
    val hasUniqueCameras = entries.map(_.camera).distinct.size === entries.size
    Either.cond(hasUniqueCameras, right = (), Failure.DuplicateCamera) >> entries.traverse_(checkUniqueLenses).as(entries)

  private def checkUniqueLenses(entry: CameraSelection) = entry.use match
    case CameraUse.Interchangeable(lenses) => Either.cond(lenses.toVector.distinct.size === lenses.length, right = (), Failure.DuplicateLens)
    case CameraUse.FixedLens               => ().asRight[Failure]

  extension (selection: GearSelection)
    def entries: Vector[CameraSelection] = selection

  enum Failure derives CanEqual:
    case DuplicateCamera, UnknownCamera, CameraKindMismatch, DuplicateLens, UnknownLens, IncompatibleLens

final case class GearCatalog(cameras: Vector[Camera], lenses: Vector[Lens])

final case class ChapterGearSelection(chapter: ChapterId, selection: GearSelection)
