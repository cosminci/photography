package photography.usecases.album

import cats.data.{NonEmptyList, NonEmptyVector}
import cats.effect.IO
import cats.syntax.all.*
import io.circe.syntax.*
import io.circe.{DecodingFailure, Json}
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.capabilities.Transaction
import photography.domain.album.*
import photography.domain.gear.*
import photography.domain.layout.*
import photography.ports.gear.GearRepository
import photography.ports.photo.PhotoRepository
import photography.usecases.album.BookExporter.*
import photography.usecases.cover.CoverManager

import java.nio.file.Path
import java.time.{Instant, LocalDate}
import java.util.UUID

final class BookExporterComponentTest extends CatsEffectSuite:
  private given Logger[IO] = Slf4jLogger.getLogger[IO]
  private given Transaction[IO, IO] with
    override def run[A](program: IO[A]): IO[A]     = program
    override def resolve[A](program: IO[A]): IO[A] = fail("Export must not resolve writes")
  private val chapterId         = ChapterId(new UUID(0L, 2L))
  private val original          = OriginalPhotoLocation(source = "/photos/trip", filename = "one.jpg")
  private val metadata          = PhotoMetadata(hash = "original", maybeCapturedLocal = None, PhotoDimensions(width = 16000, height = 12000))
  private val thumbnailMetadata = ThumbnailMetadata.from(ThumbnailDimensions(60, 40), ThumbnailQuality.Standard, bytes = 1)
    .fold(message => fail(message), identity)
  private val thumbnail = Thumbnail(ThumbnailLocation(new UUID(0L, 3L)), "version", thumbnailMetadata)
  private val photos    = Vector(1, 2, 3, 4).map: index =>
    Photo(PhotoId(new UUID(1L, index.toLong)), chapterId, OriginalPhoto(original, metadata), thumbnail, maybeCaption = None)
  private val box       = SlotBox(x = 1.0, y = 1.0, width = 40.0, height = 90.0)
  private val transform = PhotoTransform(Shift(x = 0.0, y = 0.0), mirrored = false, zoom = 1.0)
  private val photoSlot = SpreadSlot.Photo(PhotoSpreadSlotId(new UUID(0L, 4L)), box, Set.empty[SpreadEdge])
  private val textSlot  = SpreadSlot.Text(TextSpreadSlotId(new UUID(0L, 5L)), box)
  private val placed    =
    SpreadPlacement(SpreadPlacementId(new UUID(0L, 6L)), photoSlot.id, PhotoId(new UUID(1L, 1L)), transform, CaptionCorner.BottomLeft)
  private val opening = Spread.AlbumStart(SpreadId(new UUID(0L, 7L)), SpreadTemplateId(new UUID(0L, 8L)), Vector(photoSlot), textSlot, Vector(placed))
  private val chapterSlot    = photoSlot.copy(id = PhotoSpreadSlotId(new UUID(0L, 9L)))
  private val chapterOpening = Spread.ChapterStart(
    SpreadId(new UUID(0L, 10L)),
    opening.template,
    Vector(chapterSlot),
    textSlot,
    Vector(placed.copy(id = SpreadPlacementId(new UUID(0L, 11L)), slot = chapterSlot.id, photo = PhotoId(new UUID(1L, 2L))))
  )
  private val country  = Country(CountryId(new UUID(0L, 12L)), "RO", "Romania", AbsoluteLocation(Path.of("/flags/ro.png")))
  private val camera   = Camera(CameraId(new UUID(3L, 1L)), "body", "Sony α6000", CameraKind.InterchangeableLens(LensMount.SonyE, SensorFormat.ApsC))
  private val phone    = Camera(CameraId(new UUID(3L, 2L)), "phone", "Samsung Galaxy S20 FE", CameraKind.FixedLens)
  private val lens     = Lens(LensId(new UUID(3L, 3L)), "lens", "Sigma 30mm f/2.8 DN Art", LensMount.SonyE, SensorFormat.ApsC)
  private val selected = Vector(
    CameraSelection(camera.id, CameraUse.Interchangeable(NonEmptyVector.one(lens.id))),
    CameraSelection(phone.id, CameraUse.FixedLens)
  )
  private val chapterMetadata = ChapterMetadata(
    chapterId,
    Destination("Hội An", NonEmptyList.one(country)),
    VisitPeriod(LocalDate.of(2025, 1, 1), days = 1L),
    "/photos/trip",
    "Retained Ș description"
  )
  private val chapter = Chapter(chapterMetadata, selected, chapterOpening, Vector.empty[Spread.PhotosOnly])
  private val album   = Album(
    AlbumId(new UUID(0L, 1L)),
    AlbumDetails(2025, "Retained Hội An", "Synopsis Ș", Author.all, Instant.EPOCH),
    opening,
    Vector(chapter)
  )
  private val cover = Cover(album.id, SpineOwner.Front, CoverSlot(CoverSlotId(new UUID(0L, 14L))), CoverSlot(CoverSlotId(new UUID(0L, 15L))))
  private val coverPlacements = Vector(
    CoverPlacement(CoverPlacementId(new UUID(0L, 16L)), cover.front.id, PhotoId(new UUID(1L, 3L)), transform),
    CoverPlacement(CoverPlacementId(new UUID(0L, 17L)), cover.back.id, PhotoId(new UUID(1L, 4L)), transform)
  )
  private val specification = CoverSpecification.from(pageLimit = 100, width = 10500, height = 3400, spine = 300)
    .fold(message => fail(message), identity)
  private val composition = CoverManager.Composition(cover, coverPlacements, CoverDimensions.forSpreads(2, NonEmptyVector.one(specification)))
  private val catalog     = GearCatalog(Vector(camera, phone), Vector(lens))

  test("should export exact saved text, placed photograph sources and permitted empty captions on every retry"):
    val unused    = Photo(PhotoId(new UUID(9L, 9L)), chapterId, OriginalPhoto(original, metadata), thumbnail, maybeCaption = None)
    val inventory = Map(chapterId -> PhotoRepository.ListResult.Listed(photos :+ unused))

    for
      exporter <- buildExporter(inventory = inventory)
      first    <- exporter.exportBook(album.id)
      second   <- exporter.exportBook(album.id)
    yield
      assertEquals(second, first)
      first match
        case Result.Ready(json, filename) =>
          val expectedSections = Set("formatVersion", "album", "sources", "interior", "chapters", "cover", "gear", "warnings")
          val chapterGear      = json.hcursor.downField("chapters").downN(0).downField("gear")
          val selectedLenses   = chapterGear.downN(0).get[Vector[String]]("lensIds")
          val fixedLenses      = chapterGear.downN(1).get[Vector[String]]("lensIds")
          val sourceIdsResult  = json.hcursor.get[Vector[Json]]("sources").flatMap(_.traverse(_.hcursor.get[String]("id")))

          assertEquals(filename, "album-2025-indesign.json")
          assertEquals(json.asObject.map(_.keys.toSet), expectedSections.some)
          assertEquals(json.hcursor.downField("album").get[String]("synopsis"), album.details.synopsis.asRight[DecodingFailure])
          assertEquals(json.hcursor.downField("album").get[String]("title"), (album.details.title: String).asRight[DecodingFailure])
          assertEquals(json.hcursor.downField("album").get[Vector[String]]("authors"), Vector("Cosmin", "Mara", "Iacob").asRight[DecodingFailure])
          assertEquals(sourceIdsResult, photos.map(_.id.value.toString).asRight[DecodingFailure])
          assertEquals(json.hcursor.downField("sources").downN(0).get[String]("source"), (original.source: String).asRight[DecodingFailure])
          assertEquals(json.hcursor.downField("sources").downN(0).get[String]("filename"), (original.filename: String).asRight[DecodingFailure])
          assertEquals(json.hcursor.downField("sources").downN(0).get[Option[String]]("caption"), none[String].asRight[DecodingFailure])
          assertEquals(json.hcursor.downField("chapters").downN(0).get[String]("description"), chapter.metadata.description.asRight[DecodingFailure])
          assertEquals(selectedLenses, Vector(lens.id.value.toString).asRight[DecodingFailure])
          assertEquals(fixedLenses, Vector.empty[String].asRight[DecodingFailure])
          assertEquals(json.hcursor.downField("gear").get[Vector[Json]]("cameras").map(_.size), 2.asRight[DecodingFailure])
          assertEquals(json.hcursor.downField("gear").get[Vector[Json]]("lenses").map(_.size), 1.asRight[DecodingFailure])
          assertEquals(json.hcursor.get[Vector[Json]]("warnings"), Vector.empty[Json].asRight[DecodingFailure])
        case other => fail(s"Expected validated artifact, got $other")

  test("should aggregate missing content across the entire book before publishing"):
    val blankChapter = chapter.copy(metadata = chapter.metadata.copy(description = "\n"))
    val blankOpening = opening.copy(placements = Vector.empty[SpreadPlacement])
    val blankAlbum   = album.copy(details = album.details.copy(synopsis = " "), opening = blankOpening, chapters = Vector(blankChapter))
    val exporter     = buildExporter(
      albumRead = SavedAlbumReader.Result.Found(blankAlbum).pure[IO],
      coverRead = CoverManager.ReadResult.Found(composition.copy(placements = Vector.empty[CoverPlacement]))
    )
    val openingSlot = Target.Slot(opening.id, photoSlot.id)
    val expected    = Vector(
      Issue(Code.EmptySynopsis, Severity.Blocking, Target.Album, "Album synopsis is empty."),
      Issue(Code.EmptyDescription, Severity.Blocking, Target.Chapter(chapterId), "Hội An: chapter description is empty."),
      Issue(Code.EmptyPhotoSlot, Severity.Blocking, openingSlot, "Album opening - spread 1, photo 1: no photograph placed."),
      Issue(Code.EmptyPhotoSlot, Severity.Blocking, Target.CoverSlot(cover.front.id), "Front cover: no photograph placed."),
      Issue(Code.EmptyPhotoSlot, Severity.Blocking, Target.CoverSlot(cover.back.id), "Back cover: no photograph placed.")
    )

    exporter.flatMap(_.exportBook(album.id)).map(result => assertEquals(result, Result.Blocked(expected)))

  test("should preserve saved chapter and spread order with their own text and gear"):
    val nextChapterId = ChapterId(new UUID(0L, 24L))
    val nextPhotos    = Vector(5, 6).map { index =>
      Photo(PhotoId(new UUID(1L, index.toLong)), nextChapterId, OriginalPhoto(original, metadata), thumbnail, maybeCaption = None)
    }
    val nextOpeningSlot = chapterSlot.copy(id = PhotoSpreadSlotId(new UUID(0L, 30L)))
    val nextOpening     = chapterOpening.copy(
      id = SpreadId(new UUID(0L, 25L)),
      photoSlots = Vector(nextOpeningSlot),
      placements = Vector(placed.copy(id = SpreadPlacementId(new UUID(0L, 32L)), slot = nextOpeningSlot.id, photo = PhotoId(new UUID(1L, 5L))))
    )
    val spreadSlot = photoSlot.copy(id = PhotoSpreadSlotId(new UUID(0L, 19L)))
    val spread     = Spread.PhotosOnly(
      SpreadId(new UUID(0L, 18L)),
      opening.template,
      NonEmptyList.one(spreadSlot),
      Vector(placed.copy(id = SpreadPlacementId(new UUID(0L, 20L)), slot = spreadSlot.id, photo = PhotoId(new UUID(1L, 6L))))
    )
    val nextMetadata = chapter.metadata.copy(
      id = nextChapterId,
      destination = chapter.metadata.destination.copy(name = "Coast"),
      description = "Coast description"
    )
    val nextChapter = chapter.copy(
      metadata = nextMetadata,
      gear = Vector(CameraSelection(phone.id, CameraUse.FixedLens)),
      opening = nextOpening,
      spreads = Vector(spread)
    )
    val exporter = buildExporter(
      albumRead = SavedAlbumReader.Result.Found(album.copy(chapters = Vector(nextChapter, chapter))).pure[IO],
      coverRead = CoverManager.ReadResult.Found(composition.copy(dimensions = CoverDimensions.forSpreads(4, NonEmptyVector.one(specification)))),
      inventory = Map(nextChapterId -> PhotoRepository.ListResult.Listed(nextPhotos), chapterId -> PhotoRepository.ListResult.Listed(photos))
    )
    val expectedSpreads = Vector(opening.id, nextOpening.id, spread.id, chapterOpening.id).map(_.value.toString)
    val expectedPhotos  = Vector(1L, 5L, 6L, 2L).map(index => new UUID(1L, index).toString)

    exporter.flatMap(_.exportBook(album.id)).map:
      case Result.Ready(json, _) =>
        val chapters           = json.hcursor.get[Vector[Json]]("chapters")
        val spreads            = json.hcursor.downField("interior").get[Vector[Json]]("spreads")
        val camerasResult      = chapters.flatMap(_.traverse(_.hcursor.downField("gear").downN(0).get[String]("cameraId")))
        val lensesResult       = chapters.flatMap(_.traverse(_.hcursor.downField("gear").downN(0).get[Vector[String]]("lensIds")))
        val descriptionsResult = chapters.flatMap(_.traverse(_.hcursor.get[String]("description")))
        val openingsResult     = chapters.flatMap(_.traverse(_.hcursor.get[String]("opening")))
        val kindsResult        = spreads.flatMap(_.traverse(_.hcursor.get[String]("kind")))
        val placedPhotosResult = spreads.flatMap(_.traverse(_.hcursor.downField("placements").downN(0).get[String]("photo")))

        assertEquals(chapters.flatMap(_.traverse(_.hcursor.get[String]("id"))), Vector(nextChapterId, chapterId).map(_.value.toString).asRight)
        assertEquals(chapters.flatMap(_.traverse(_.hcursor.get[String]("name"))), Vector("Coast", "Hội An").asRight[DecodingFailure])
        assertEquals(descriptionsResult, Vector("Coast description", "Retained Ș description").asRight[DecodingFailure])
        assertEquals(openingsResult, Vector(nextOpening.id, chapterOpening.id).map(_.value.toString).asRight[DecodingFailure])
        assertEquals(camerasResult, Vector(phone.id, camera.id).map(_.value.toString).asRight[DecodingFailure])
        assertEquals(lensesResult, Vector(Vector.empty[String], Vector(lens.id.value.toString)).asRight[DecodingFailure])
        assertEquals(spreads.flatMap(_.traverse(_.hcursor.get[String]("id"))), expectedSpreads.asRight[DecodingFailure])
        assertEquals(kindsResult, Vector("synopsis", "chapter_opening", "photos", "chapter_opening").asRight[DecodingFailure])
        assertEquals(placedPhotosResult, expectedPhotos.asRight[DecodingFailure])
        assertEquals(json.hcursor.downField("interior").get[Long]("pageCount"), 8L.asRight[DecodingFailure])
      case other => fail(s"Expected validated photo spread, got $other")

  test("should return explicit acquisition outcomes"):
    val cases = Vector(
      buildExporter(albumRead = SavedAlbumReader.Result.NotFound.pure[IO])                                              -> Result.NotFound,
      buildExporter(albumRead = SavedAlbumReader.Result.Failed.pure[IO])                                                -> Result.Failed,
      buildExporter(albumRead = new IllegalStateException("Album unavailable").raiseError[IO, SavedAlbumReader.Result]) -> Result.Failed,
      buildExporter(coverRead = CoverManager.ReadResult.CoverNotFound)                                                  -> Result.Failed,
      buildExporter(coverRead = CoverManager.ReadResult.Failed)                                                         -> Result.Failed,
      buildExporter(inventory = Map(chapterId -> PhotoRepository.ListResult.Failed))                                    -> Result.Failed,
      buildExporter(inventory = Map(chapterId -> PhotoRepository.ListResult.Listed(Vector.empty)))                      -> Result.Failed,
      buildExporter(catalogRead = GearRepository.CatalogReadResult.Failed)                                              -> Result.Failed
    )

    cases.traverse_ { case (exporter, expected) =>
      exporter.flatMap(_.exportBook(album.id)).map(result => assertEquals(result, expected))
    }

  test("should warn strictly below 300 effective DPI without blocking the complete book"):
    val sizes = Vector(
      (pixels = PhotoDimensions(width = 5400, height = 3400), warns = false),
      (pixels = PhotoDimensions(width = 5399, height = 3399), warns = true)
    )

    sizes.traverse_ { case (pixels, warns) =>
      val current  = metadata.copy(dimensions = pixels)
      val resized  = photos.map(photo => photo.copy(original = photo.original.copy(metadata = current)))
      val exporter = buildExporter(inventory = Map(chapterId -> PhotoRepository.ListResult.Listed(resized)))
      val expected = if warns then
        Vector(cover.front.id -> "Front cover", cover.back.id -> "Back cover").map { case (slot, side) =>
          buildWarning(Json.obj("kind" -> "cover".asJson, "slot" -> slot.value.asJson), s"$side: one.jpg is 299 DPI (recommended 300 DPI).")
        }
      else Vector.empty[Json]

      exporter.flatMap(_.exportBook(album.id)).map:
        case Result.Ready(json, _) => assertEquals(json.hcursor.get[Vector[Json]]("warnings"), expected.asRight[DecodingFailure])
        case other                 => fail(s"Expected printable artifact, got $other")
    }

  test("should locate resolution warnings by chapter, album spread, photo position and cover side even with duplicate filenames"):
    val secondSlot           = photoSlot.copy(id = PhotoSpreadSlotId(new UUID(0L, 21L)))
    val openingWithTwoPhotos = opening.copy(
      photoSlots = Vector(photoSlot, secondSlot),
      placements = Vector(placed, placed.copy(id = SpreadPlacementId(new UUID(0L, 22L)), slot = secondSlot.id))
    )
    val tiny = photos.map(photo => photo.copy(original = OriginalPhoto(original, metadata.copy(dimensions = PhotoDimensions(width = 1, height = 1)))))
    val interiorTargets = Vector(
      (spread = opening.id, slot = photoSlot.id, location = "Album opening - spread 1, photo 1"),
      (spread = opening.id, slot = secondSlot.id, location = "Album opening - spread 1, photo 2"),
      (spread = chapterOpening.id, slot = chapterSlot.id, location = "Hội An - spread 2, photo 1")
    ).map { case (spread, slot, location) =>
      Json.obj("kind" -> "slot".asJson, "spread" -> spread.value.asJson, "slot" -> slot.value.asJson) -> location
    }
    val coverTargets = Vector(cover.front.id -> "Front cover", cover.back.id -> "Back cover").map { case (slot, location) =>
      Json.obj("kind" -> "cover".asJson, "slot" -> slot.value.asJson) -> location
    }
    val expected = (interiorTargets ++ coverTargets).map { case (target, location) =>
      buildWarning(target, s"$location: one.jpg is 0 DPI (recommended 300 DPI).")
    }
    val exporter = buildExporter(
      albumRead = SavedAlbumReader.Result.Found(album.copy(opening = openingWithTwoPhotos)).pure[IO],
      inventory = Map(chapterId -> PhotoRepository.ListResult.Listed(tiny))
    )

    exporter.flatMap(_.exportBook(album.id)).map:
      case Result.Ready(json, _) => assertEquals(json.hcursor.get[Vector[Json]]("warnings"), expected.asRight[DecodingFailure])
      case other                 => fail(s"Expected actionable warnings, got $other")

  test("should retain authoritative frames, mirroring, every caption corner and either cover spine owner"):
    val projections = Vector(
      (corner = CaptionCorner.TopLeft, encodedCorner = "top_left", owner = SpineOwner.Front, encodedOwner = "front"),
      (corner = CaptionCorner.TopRight, encodedCorner = "top_right", owner = SpineOwner.Back, encodedOwner = "back"),
      (corner = CaptionCorner.BottomLeft, encodedCorner = "bottom_left", owner = SpineOwner.Front, encodedOwner = "front"),
      (corner = CaptionCorner.BottomRight, encodedCorner = "bottom_right", owner = SpineOwner.Back, encodedOwner = "back")
    )

    projections.traverse_ { case (corner, encodedCorner, owner, encodedOwner) =>
      val frame     = photoSlot.copy(box = SlotBox(x = 1.0, y = 1.0, width = 90.0, height = 90.0), bleed = SpreadEdge.values.toSet)
      val placement = placed.copy(captionCorner = corner, transform = PhotoTransform(Shift(x = 12.0, y = -8.0), mirrored = true, zoom = 1.5))
      val framed    = album.copy(opening = opening.copy(photoSlots = Vector(frame), placements = Vector(placement)))
      val exporter  = buildExporter(
        albumRead = SavedAlbumReader.Result.Found(framed).pure[IO],
        coverRead = CoverManager.ReadResult.Found(composition.copy(cover = cover.copy(spineOwner = owner)))
      )

      exporter.flatMap(_.exportBook(album.id)).map:
        case Result.Ready(json, _) =>
          val slot      = json.hcursor.downField("interior").downField("spreads").downN(0).downField("slots").downN(0)
          val projected = json.hcursor.downField("interior").downField("spreads").downN(0).downField("placements").downN(0)
          assertEquals(json.hcursor.downField("cover").get[String]("spineOwner"), encodedOwner.asRight[DecodingFailure])
          Vector("frame" -> Vector(-3.5, -3.5, 2388.102, 772.354), "captionFrame" -> Vector(23.81102, 7.65354, 2142.9918, 688.8186)).foreach {
            case (field, expected) =>
              val boundsResult = Vector("xPt", "yPt", "widthPt", "heightPt").traverse(slot.downField(field).get[Double](_))
              val matchResult  = boundsResult.map(_.zip(expected).forall((value, bound) => math.abs(value - bound) < 0.000001))
              assertEquals(matchResult, true.asRight[DecodingFailure])
          }
          assertEquals(projected.get[String]("captionCorner"), encodedCorner.asRight[DecodingFailure])
          assertEquals(projected.downField("transform").get[Boolean]("mirrored"), true.asRight[DecodingFailure])
          assertEquals(projected.downField("transform").get[Double]("xPt"), 12.0.asRight[DecodingFailure])
          assertEquals(projected.downField("transform").get[Double]("zoom"), 1.5.asRight[DecodingFailure])
        case other => fail(s"Expected validated print projection, got $other")
    }

  test("should fail instead of publishing a handoff with unconvertible geometry or dates outside the handoff format"):
    val extendedVisit = chapter.copy(metadata = chapter.metadata.copy(period = VisitPeriod(LocalDate.of(10000, 1, 1), days = 1L)))
    val invalidSlot   = photoSlot.copy(box = SlotBox(x = 0.0, y = 0.0, width = 0.001, height = 0.001))

    Vector(album.copy(opening = opening.copy(photoSlots = Vector(invalidSlot))), album.copy(chapters = Vector(extendedVisit))).traverse_ { invalid =>
      val exporter = buildExporter(albumRead = SavedAlbumReader.Result.Found(invalid).pure[IO])

      exporter.flatMap(_.exportBook(album.id)).map(result => assertEquals(result, Result.Failed))
    }

  private def buildWarning(target: Json, message: String) =
    Json.obj("code" -> "low_resolution".asJson, "severity" -> "warning".asJson, "target" -> target, "message" -> message.asJson)

  private def buildExporter(
      albumRead: IO[SavedAlbumReader.Result] = SavedAlbumReader.Result.Found(album).pure[IO],
      coverRead: CoverManager.ReadResult = CoverManager.ReadResult.Found(composition),
      inventory: Map[ChapterId, PhotoRepository.ListResult] = Map(chapterId -> PhotoRepository.ListResult.Listed(photos)),
      catalogRead: GearRepository.CatalogReadResult = GearRepository.CatalogReadResult.Found(catalog)
  )(using Transaction[IO, IO]) =
    def readAlbum[A](id: AlbumId)(response: IO[A]) =
      if id.value === album.id.value then response
      else new AssertionError(s"Unexpected export album $id").raiseError[IO, A]

    val albums = new SavedAlbumReader[IO]:
      override def read(id: AlbumId): IO[SavedAlbumReader.Result] = readAlbum(id)(albumRead)

    val covers = new CoverManager[IO]:
      override def read(id: AlbumId): IO[CoverManager.ReadResult]                                      = readAlbum(id)(coverRead.pure[IO])
      override def edit(id: AlbumId, request: CoverManager.Edit): IO[CoverManager.Result]              = fail("Read-only export")
      override def setSpineOwner(id: AlbumId, owner: SpineOwner): IO[CoverManager.SetSpineOwnerResult] = fail("Read-only export")

    val chapterPhotos = new PhotoRepository[IO]:
      override def listChapter(id: ChapterId): IO[PhotoRepository.ListResult] = inventory.get(id).fold(fail(s"Unexpected chapter $id"))(_.pure[IO])
      override def find(id: PhotoId): IO[PhotoRepository.FindResult]          = fail("Acquire chapter inventory")
      override def saveCaption(chapter: ChapterId, photo: PhotoId, text: String): IO[PhotoRepository.SaveCaptionResult] = fail("Read-only export")
      override def save(photo: Photo): IO[PhotoRepository.WriteResult]                                                  = fail("Read-only export")
      override def retire(intent: PhotoWriteIntent.Retirement): IO[PhotoRepository.WriteResult]                         = fail("Read-only export")
      override def recordWrite(intent: PhotoWriteIntent.Publication): IO[PhotoRepository.RecordWriteResult]             = fail("Read-only export")
      override def completeWrite(id: PhotoWriteIntentId): IO[PhotoRepository.CompleteWriteResult]                       = fail("Read-only export")
      override def listUnfinishedWrites: IO[PhotoRepository.ListUnfinishedWritesResult]                                 = fail("Read-only export")

    val gear = new GearRepository[IO]:
      override def readCatalog: IO[GearRepository.CatalogReadResult]                   = catalogRead.pure[IO]
      override def createCamera(camera: Camera): IO[GearRepository.CameraCreateResult] = fail("Read-only export")
      override def updateCamera(camera: Camera): IO[GearRepository.CameraUpdateResult] = fail("Read-only export")
      override def deleteCamera(id: CameraId): IO[GearRepository.CameraDeleteResult]   = fail("Read-only export")
      override def createLens(lens: Lens): IO[GearRepository.LensCreateResult]         = fail("Read-only export")
      override def updateLens(lens: Lens): IO[GearRepository.LensUpdateResult]         = fail("Read-only export")
      override def deleteLens(id: LensId): IO[GearRepository.LensDeleteResult]         = fail("Read-only export")
    BookExporter.make(albums, covers, chapterPhotos, gear)
