package photography.usecases.album

import cats.syntax.all.*
import io.circe.Json
import photography.domain.album.*
import photography.domain.gear.*
import photography.domain.layout.*
import photography.usecases.album.BookExporter.Code
import photography.usecases.album.BookExporter.Issue
import photography.usecases.album.BookExporter.SavedBook
import photography.usecases.album.BookExporter.Severity
import photography.usecases.album.BookExporter.Target

private[album] object InDesignBookEncoder:
  def encode(book: SavedBook, warnings: Vector[Issue]): Either[String, Json] =
    book.album.collectSpreads.toList.traverse(encodeSpread).map: spreads =>
      val cameras = book.gear.cameras.map(camera => Json.obj("id" -> encodeText(camera.id.value.toString), "name" -> encodeText(camera.friendlyName)))
      val lenses  = book.gear.lenses.map(lens => Json.obj("id" -> encodeText(lens.id.value.toString), "name" -> encodeText(lens.friendlyName)))
      Json.obj(
        "formatVersion" -> Json.fromInt(1),
        "album"         -> Json.obj(
          "id"       -> encodeText(book.album.id.value.toString),
          "title"    -> encodeText(book.album.title),
          "year"     -> Json.fromInt(book.album.year),
          "synopsis" -> encodeText(book.album.synopsis),
          "authors"  -> Json.fromValues(Author.values.toVector.filter(book.album.authors.contains).map(encodeAuthor))
        ),
        "sources"  -> Json.fromValues(book.photos.map(encodePhoto)),
        "interior" -> Json.obj(
          "widthPt"   -> encodeNumber(InteriorDimensions.width),
          "heightPt"  -> encodeNumber(InteriorDimensions.height),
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
    "id"       -> encodeText(photo.id.value.toString),
    "source"   -> encodeText(photo.original.source),
    "filename" -> encodeText(photo.original.filename),
    "hash"     -> encodeText(photo.metadata.hash),
    "width"    -> Json.fromInt(photo.metadata.dimensions.width),
    "height"   -> Json.fromInt(photo.metadata.dimensions.height),
    "caption"  -> photo.maybeCaption.fold(Json.Null)(encodeText)
  )

  private def encodeSpread(spread: Spread) =
    val (kind, maybeTextBox) = spread match
      case value: Spread.AlbumStart   => ("synopsis", value.textSlot.some)
      case value: Spread.ChapterStart => ("chapter_opening", value.textSlot.some)
      case _: Spread.PhotosOnly       => ("photos", none[SpreadSlot.Text])
    spread.photos.traverse { slot =>
      (slot.visibleBox, slot.contentBox).mapN { (visible, content) =>
        Json.obj(
          "id"           -> encodeText(slot.id.value.toString),
          "frame"        -> encodeFrame(InteriorDimensions.photoFrame(visible, slot.bleed)),
          "captionFrame" -> encodeFrame(InteriorDimensions.contentFrame(content))
        )
      }
    }.map: slots =>
      val placements = spread.placements.map: placement =>
        Json.obj(
          "slot"          -> encodeText(placement.slot.value.toString),
          "photo"         -> encodeText(placement.photo.value.toString),
          "transform"     -> encodeTransform(placement.transform),
          "captionCorner" -> encodeCorner(placement.captionCorner)
        )
      Json.obj(
        "id"         -> encodeText(spread.id.value.toString),
        "kind"       -> encodeText(kind),
        "textFrame"  -> maybeTextBox.fold(Json.Null)(slot => encodeFrame(InteriorDimensions.contentFrame(slot.box))),
        "slots"      -> Json.fromValues(slots),
        "placements" -> Json.fromValues(placements)
      )

  private def encodeFrame(frame: PrintFrame) = Json.obj(
    "xPt"      -> encodeNumber(frame.x),
    "yPt"      -> encodeNumber(frame.y),
    "widthPt"  -> encodeNumber(frame.width),
    "heightPt" -> encodeNumber(frame.height)
  )

  private def encodeTransform(transform: PhotoTransform) = Json.obj(
    "xPt"      -> encodeNumber(transform.shift.x),
    "yPt"      -> encodeNumber(transform.shift.y),
    "zoom"     -> encodeNumber(transform.zoom),
    "mirrored" -> Json.fromBoolean(transform.mirrored)
  )

  private def encodeChapter(chapter: Chapter) =
    val countries = chapter.destination.countries.toList.map: country =>
      Json.obj(
        "code" -> encodeText(country.code),
        "name" -> encodeText(country.name),
        "flag" -> encodeText(country.flag.value.toString)
      )
    val gear = chapter.gear.map: selection =>
      val lenses = selection.use match
        case CameraUse.FixedLens               => Vector.empty[LensId]
        case CameraUse.Interchangeable(lenses) => lenses.toVector
      Json.obj(
        "cameraId" -> encodeText(selection.camera.value.toString),
        "lensIds"  -> Json.fromValues(lenses.map(id => encodeText(id.value.toString)))
      )
    Json.obj(
      "id"          -> encodeText(chapter.id.value.toString),
      "name"        -> encodeText(chapter.destination.name),
      "description" -> encodeText(chapter.description),
      "opening"     -> encodeText(chapter.opening.id.value.toString),
      "firstDay"    -> encodeText(chapter.period.firstDay.toString),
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
        "slot"      -> encodeText(placement.slot.value.toString),
        "photo"     -> encodeText(placement.photo.value.toString),
        "transform" -> encodeTransform(placement.transform)
      )
    Json.obj(
      "widthPt"      -> encodeNumber(dimensions.width),
      "heightPt"     -> encodeNumber(dimensions.height),
      "spineStartPt" -> encodeNumber(dimensions.spineStart),
      "spineWidthPt" -> encodeNumber(dimensions.spineWidth),
      "spineOwner"   -> encodeText(spineOwner),
      "frontSlot"    -> encodeText(composition.cover.front.id.value.toString),
      "backSlot"     -> encodeText(composition.cover.back.id.value.toString),
      "frontFrame"   -> encodeFrame(PrintFrame(front.x, y = 0.0, front.width, front.height)),
      "backFrame"    -> encodeFrame(PrintFrame(back.x, y = 0.0, back.width, back.height)),
      "placements"   -> Json.fromValues(placements)
    )

  def encodeIssue(issue: Issue): Json =
    val scope = issue.target match
      case Target.Album              => Json.obj("kind" -> encodeText("album"))
      case Target.Chapter(chapter)   => Json.obj("kind" -> encodeText("chapter"), "chapter" -> encodeText(chapter.value.toString))
      case Target.Slot(spread, slot) =>
        Json.obj("kind" -> encodeText("slot"), "spread" -> encodeText(spread.value.toString), "slot" -> encodeText(slot.value.toString))
      case Target.CoverSlot(slot) => Json.obj("kind" -> encodeText("cover"), "slot" -> encodeText(slot.value.toString))
      case Target.Photo(photo)    => Json.obj("kind" -> encodeText("photo"), "photo" -> encodeText(photo.value.toString))
    val severity = issue.severity match
      case Severity.Blocking => "blocking"
      case Severity.Warning  => "warning"
    val code = issue.code match
      case Code.EmptySynopsis    => "empty_synopsis"
      case Code.EmptyDescription => "empty_description"
      case Code.EmptyPhotoSlot   => "empty_photo_slot"
      case Code.LowResolution    => "low_resolution"
    Json.obj("code" -> encodeText(code), "severity" -> encodeText(severity), "target" -> scope, "message" -> encodeText(issue.message))

  private def encodeAuthor(author: Author) = encodeText:
    author match
      case Author.Cosmin => "Cosmin"
      case Author.Mara   => "Mara"
      case Author.Iacob  => "Iacob"

  private def encodeCorner(corner: CaptionCorner) = encodeText {
    corner match
      case CaptionCorner.TopLeft     => "top_left"
      case CaptionCorner.TopRight    => "top_right"
      case CaptionCorner.BottomLeft  => "bottom_left"
      case CaptionCorner.BottomRight => "bottom_right"
  }

  private def encodeText(value: String)   = Json.fromString(value)
  private def encodeNumber(value: Double) = Json.fromBigDecimal(BigDecimal(value))
