package photography.domain.layout

import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.numeric.Positive
import photography.domain.album.{InteriorSpreadCount, PixelCount}

final case class CoverSpecification private (pageLimit: Int :| Positive, width: PixelCount, height: PixelCount, spine: PixelCount)

object CoverSpecification:
  enum Rejection(val description: String):
    case NonPositivePageLimit        extends Rejection("Cover page limit must be positive")
    case NonPositiveWidth            extends Rejection("Cover width must be positive")
    case NonPositiveHeight           extends Rejection("Cover height must be positive")
    case NonPositiveSpine            extends Rejection("Cover spine width must be positive")
    case SpineNotNarrowerThanArtwork extends Rejection("Cover spine must be narrower than the artwork")

  def from(pageLimit: Int, width: Int, height: Int, spine: Int): Either[Rejection, CoverSpecification] =
    for
      positivePageLimit <- pageLimit.refineEither[Positive].left.map(_ => Rejection.NonPositivePageLimit)
      artworkWidth      <- width.refineEither[Positive].left.map(_ => Rejection.NonPositiveWidth)
      artworkHeight     <- height.refineEither[Positive].left.map(_ => Rejection.NonPositiveHeight)
      spineWidth        <- spine.refineEither[Positive].left.map(_ => Rejection.NonPositiveSpine)
      _                 <- Either.cond(spineWidth < artworkWidth, right = (), Rejection.SpineNotNarrowerThanArtwork)
    yield CoverSpecification(positivePageLimit, artworkWidth, artworkHeight, spineWidth)

final case class CoverPhotoFrame(x: Double, width: Double, height: Double)

final case class CoverDimensions private (pageCount: Long, width: Double, height: Double, spineStart: Double, spineWidth: Double):
  def frontFrame(owner: SpineOwner): CoverPhotoFrame =
    val start = owner match
      case SpineOwner.Front => spineStart
      case SpineOwner.Back  => spineStart + spineWidth
    CoverPhotoFrame(x = start, width = width - start, height = height)

  def backFrame(owner: SpineOwner): CoverPhotoFrame =
    val end = owner match
      case SpineOwner.Front => spineStart
      case SpineOwner.Back  => spineStart + spineWidth
    CoverPhotoFrame(x = 0.0, width = end, height = height)

object CoverDimensions:
  def fromSpecification(spreads: InteriorSpreadCount, specification: CoverSpecification): CoverDimensions =
    val width  = specification.width * 72.0 / 300.0
    val height = specification.height * 72.0 / 300.0
    val spine  = specification.spine * 72.0 / 300.0
    CoverDimensions(pageCount = 2L * spreads, width = width, height = height, spineStart = (width - spine) / 2, spineWidth = spine)
