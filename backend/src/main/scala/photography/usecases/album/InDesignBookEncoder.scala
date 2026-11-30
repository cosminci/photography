package photography.usecases.album

import cats.syntax.all.*
import io.circe.Json
import photography.domain.album.*
import photography.domain.gear.*
import photography.domain.layout.*
import photography.usecases.album.BookExport.{Code, Issue, SavedBook, Severity, Target}

private[album] object InDesignBookEncoder:
  def encode(book: SavedBook, warnings: Vector[Issue]): Either[String, Json] =
    book.album.collectSpreads.toList.traverse(encodeSpread).map: spreads =>
      val cameras = book.gear.cameras.map(camera => Json.obj("id" -> text(camera.id.value.toString), "name" -> text(camera.friendlyName)))
      val lenses  = book.gear.lenses.map(lens => Json.obj("id" -> text(lens.id.value.toString), "name" -> text(lens.friendlyName)))
      Json.obj(
        "formatVersion" -> Json.fromInt(1),
        "album"         -> Json.obj(
          "id"       -> text(book.album.id.value.toString),
          "title"    -> text(book.album.title),
          "year"     -> Json.fromInt(book.album.year),
          "synopsis" -> text(book.album.synopsis),
          "authors"  -> Json.fromValues(Author.values.toVector.filter(book.album.authors.contains).map(encodeAuthor))
        ),
        "sources"  -> Json.fromValues(book.photos.map(encodePhoto)),
        "interior" -> Json.obj(
          "widthPt"   -> number(InteriorDimensions.width),
          "heightPt"  -> number(InteriorDimensions.height),
          "pageCount" -> Json.fromLong(book.cover.dimensions.pageCount),
          "spreads"   -> Json.fromValues(spreads)
        ),
        "chapters" -> Json.fromValues(book.album.chapters.map(encodeChapter)),
        "cover"    -> encodeCover(book),
        "gear"     -> Json.obj(
          "cameras" -> Json.fromValues(cameras),
          "lenses"  -> Json.fromValues(lenses)
        ),
        "warnings" -> Json.fromValues(warnings.map(encodeIssue))
      )

  private def encodePhoto(photo: Photo) = Json.obj(
    "id"       -> text(photo.id.value.toString),
    "source"   -> text(photo.original.source),
    "filename" -> text(photo.original.filename),
    "hash"     -> text(photo.metadata.hash),
    "width"    -> Json.fromInt(photo.metadata.dimensions.width),
    "height"   -> Json.fromInt(photo.metadata.dimensions.height),
    "caption"  -> photo.maybeCaption.fold(Json.Null)(text)
  )

  private def encodeSpread(spread: Spread) =
    val (kind, maybeTextBox) = spread match
      case value: Spread.AlbumStart   => ("synopsis", value.textSlot.some)
      case value: Spread.ChapterStart => ("chapter_opening", value.textSlot.some)
      case _: Spread.PhotosOnly       => ("photos", none[SpreadSlot.Text])
    spread.photos.traverse { slot =>
      (slot.visibleBox, slot.contentBox).mapN { (visible, content) =>
        Json.obj(
          "id"           -> text(slot.id.value.toString),
          "frame"        -> encodeFrame(InteriorDimensions.photoFrame(visible, slot.bleed)),
          "captionFrame" -> encodeFrame(InteriorDimensions.contentFrame(content))
        )
      }
    }.map: slots =>
      val placements = spread.placements.map: placement =>
        Json.obj(
          "slot"          -> text(placement.slot.value.toString),
          "photo"         -> text(placement.photo.value.toString),
          "transform"     -> encodeTransform(placement.transform),
          "captionCorner" -> encodeCorner(placement.captionCorner)
        )
      Json.obj(
        "id"         -> text(spread.id.value.toString),
        "kind"       -> text(kind),
        "textFrame"  -> maybeTextBox.fold(Json.Null)(slot => encodeFrame(InteriorDimensions.contentFrame(slot.box))),
        "slots"      -> Json.fromValues(slots),
        "placements" -> Json.fromValues(placements)
      )

  private def encodeFrame(frame: PrintFrame) = Json.obj(
    "xPt"      -> number(frame.x),
    "yPt"      -> number(frame.y),
    "widthPt"  -> number(frame.width),
    "heightPt" -> number(frame.height)
  )

  private def encodeTransform(transform: PhotoTransform) = Json.obj(
    "xPt"      -> number(transform.shift.x),
    "yPt"      -> number(transform.shift.y),
    "zoom"     -> number(transform.zoom),
    "mirrored" -> Json.fromBoolean(transform.mirrored)
  )

  private def encodeChapter(chapter: Chapter) =
    val countries = chapter.destination.countries.toList.map: country =>
      Json.obj(
        "code" -> text(country.code),
        "name" -> text(country.name),
        "flag" -> text(country.flag.value.toString)
      )
    val gear = chapter.gear.map: selection =>
      val lenses = selection.use match
        case CameraUse.FixedLens               => Vector.empty[LensId]
        case CameraUse.Interchangeable(lenses) => lenses.toVector
      Json.obj(
        "cameraId" -> text(selection.camera.value.toString),
        "lensIds"  -> Json.fromValues(lenses.map(id => text(id.value.toString)))
      )
    Json.obj(
      "id"          -> text(chapter.id.value.toString),
      "name"        -> text(chapter.destination.name),
      "description" -> text(chapter.description),
      "opening"     -> text(chapter.opening.id.value.toString),
      "firstDay"    -> text(chapter.period.firstDay.toString),
      "days"        -> Json.fromLong(chapter.period.days),
      "countries"   -> Json.fromValues(countries),
      "gear"        -> Json.fromValues(gear)
    )

  private def encodeCover(book: SavedBook) =
    val composition = book.cover
    val dimensions  = composition.dimensions
    val front       = dimensions.frontFrame(composition.cover.spineOwner)
    val back        = dimensions.backFrame(composition.cover.spineOwner)
    val spineOwner  = composition.cover.spineOwner match
      case SpineOwner.Front => "front"
      case SpineOwner.Back  => "back"
    val placements = composition.placements.map: placement =>
      Json.obj(
        "slot"      -> text(placement.slot.value.toString),
        "photo"     -> text(placement.photo.value.toString),
        "transform" -> encodeTransform(placement.transform)
      )
    Json.obj(
      "widthPt"      -> number(dimensions.width),
      "heightPt"     -> number(dimensions.height),
      "spineStartPt" -> number(dimensions.spineStart),
      "spineWidthPt" -> number(dimensions.spineWidth),
      "spineOwner"   -> text(spineOwner),
      "frontSlot"    -> text(composition.cover.front.id.value.toString),
      "backSlot"     -> text(composition.cover.back.id.value.toString),
      "frontFrame"   -> encodeFrame(PrintFrame(front.x, y = 0.0, front.width, front.height)),
      "backFrame"    -> encodeFrame(PrintFrame(back.x, y = 0.0, back.width, back.height)),
      "placements"   -> Json.fromValues(placements)
    )

  def encodeIssue(issue: Issue): Json =
    val scope = issue.target match
      case Target.Album              => Json.obj("kind" -> text("album"))
      case Target.Chapter(chapter)   => Json.obj("kind" -> text("chapter"), "chapter" -> text(chapter.value.toString))
      case Target.Slot(spread, slot) =>
        Json.obj("kind" -> text("slot"), "spread" -> text(spread.value.toString), "slot" -> text(slot.value.toString))
      case Target.CoverSlot(slot) => Json.obj("kind" -> text("cover"), "slot" -> text(slot.value.toString))
      case Target.Photo(photo)    => Json.obj("kind" -> text("photo"), "photo" -> text(photo.value.toString))
    val severity = issue.severity match
      case Severity.Blocking => "blocking"
      case Severity.Warning  => "warning"
    val code = issue.code match
      case Code.EmptySynopsis    => "empty_synopsis"
      case Code.EmptyDescription => "empty_description"
      case Code.EmptyPhotoSlot   => "empty_photo_slot"
      case Code.LowResolution    => "low_resolution"
    Json.obj("code" -> text(code), "severity" -> text(severity), "target" -> scope, "message" -> text(issue.message))

  private def encodeAuthor(author: Author) = text:
    author match
      case Author.Cosmin => "Cosmin"
      case Author.Mara   => "Mara"
      case Author.Iacob  => "Iacob"

  private def encodeCorner(corner: CaptionCorner) = text {
    corner match
      case CaptionCorner.TopLeft     => "top_left"
      case CaptionCorner.TopRight    => "top_right"
      case CaptionCorner.BottomLeft  => "bottom_left"
      case CaptionCorner.BottomRight => "bottom_right"
  }

  private def text(value: String)   = Json.fromString(value)
  private def number(value: Double) = Json.fromBigDecimal(BigDecimal(value))
