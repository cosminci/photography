package photography.usecases.album

import cats.effect.Async
import cats.syntax.all.*
import com.networknt.schema.*
import io.circe.{Encoder, Json}
import org.typelevel.log4cats.Logger
import photography.capabilities.Transaction
import photography.domain.album.*
import photography.domain.gear.GearCatalog
import photography.domain.layout.*
import photography.ports.gear.GearRepository
import photography.ports.photo.PhotoRepository
import photography.syntax.EitherSyntax.*
import photography.usecases.cover.CoverManager

import scala.jdk.CollectionConverters.*

trait BookExporter[F[_]]:
  def exportBook(album: AlbumId): F[BookExporter.Result]

object BookExporter:
  def make[F[_]: Async: Logger, Db[_]](
      albums: SavedAlbumReader[F],
      covers: CoverManager[F],
      photos: PhotoRepository[Db],
      gear: GearRepository[F]
  )(using Transaction[Db, F]): F[BookExporter[F]] = Async[F].blocking(new LiveBookExporter(albums, covers, photos, gear))

  final private class LiveBookExporter[F[_]: Async: Logger, Db[_]](
      albums: SavedAlbumReader[F],
      covers: CoverManager[F],
      photos: PhotoRepository[Db],
      gear: GearRepository[F]
  )(using Transaction[Db, F]) extends BookExporter[F]:
    private val schema =
      val registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
      val loaded   = registry.getSchema(SchemaLocation.of("classpath:indesign-book.schema.json"))
      loaded.initializeValidators()
      loaded
    private val validationConfig = ExecutionConfig.builder().formatAssertionsEnabled(true).build()

    override def exportBook(album: AlbumId): F[Result] =
      readBook(album).value.flatMap {
        case Left(Result.Failed) =>
          Logger[F].error(s"Saved book acquisition failed for ${album.value}").as(Result.Failed)
        case Left(result) => result.pure[F]
        case Right(book)  => prepareExport(book)
      }.handleErrorWith(error => Logger[F].error(error)(s"Book export failed for ${album.value}").as(Result.Failed))

    private def readBook(id: AlbumId) =
      readAlbum(id).eitherT.flatMap: album =>
        val inventory = album.chapters.traverse(chapter => readPhotos(chapter.metadata.id).eitherT)
        (readCover(id).eitherT, inventory, readCatalog.eitherT).mapN: (cover, chapterPhotos, catalog) =>
          val references = (album.collectSpreads.toList.flatMap(_.placements.map(_.photo)) ++ cover.placements.map(_.photo)).toSet
          SavedBook(album, cover, chapterPhotos.flatten.filter(photo => references.contains(photo.id)), catalog)

    private def readAlbum(id: AlbumId) =
      albums.read(id).map:
        case SavedAlbumReader.Result.Found(saved) => saved.asRight[Result]
        case SavedAlbumReader.Result.NotFound     => Result.NotFound.asLeft[Album]
        case SavedAlbumReader.Result.Failed       => Result.Failed.asLeft[Album]

    private def readCover(id: AlbumId) =
      covers.read(id).map:
        case CoverManager.ReadResult.Found(value)                                   => value.asRight[Result]
        case CoverManager.ReadResult.CoverNotFound | CoverManager.ReadResult.Failed => Result.Failed.asLeft[CoverManager.Composition]

    private def readPhotos(chapter: ChapterId) =
      Transaction[Db, F].run(photos.listChapter(chapter)).map:
        case PhotoRepository.ListResult.Listed(values) => values.asRight[Result]
        case PhotoRepository.ListResult.Failed         => Result.Failed.asLeft[Vector[Photo]]

    private def readCatalog =
      gear.readCatalog.map:
        case GearRepository.CatalogReadResult.Found(value) => value.asRight[Result]
        case GearRepository.CatalogReadResult.Failed       => Result.Failed.asLeft[GearCatalog]

    private def prepareExport(book: SavedBook) =
      val readinessResult = (checkInterior(book), checkCover(book)).mapN(checkContent(book) ++ _ ++ _)
      val encodeResult    = readinessResult.flatMap(issues => InDesignBookEncoder.encode(book, warnings = issues).tupleLeft(issues))
      encodeResult.leftMap(new IllegalStateException(_)).liftTo[F].flatMap: (issues, json) =>
        if issues.exists(_.severity === Severity.Blocking) then Result.Blocked(issues).pure[F]
        else validateArtifact(json, book.album.details.year)

    private def validateArtifact(json: Json, year: Int) =
      Async[F].blocking:
        val errors = schema.validate(json.noSpaces, InputFormat.JSON, context => context.setExecutionConfig(validationConfig)).asScala.toList
        errors.toNel.toLeft(json).leftMap: errors =>
          new IllegalStateException(s"Book export schema validation failed: ${errors.toList.mkString("; ")}")
      .flatMap(_.liftTo[F]).map(json => Result.Ready(json, filename = s"album-$year-indesign.json"))

    private def checkContent(book: SavedBook) =
      val synopsis = Option.when(book.album.details.synopsis.isBlank)(
        Issue(Code.EmptySynopsis, Severity.Blocking, Target.Album, "Album synopsis is empty.")
      ).toList.toVector
      val descriptions = book.album.chapters.map(_.metadata).filter(_.description.isBlank)
        .map { chapter =>
          Issue(Code.EmptyDescription, Severity.Blocking, Target.Chapter(chapter.id), s"${chapter.destination.name}: chapter description is empty.")
        }
      synopsis ++ descriptions

    private def checkInterior(book: SavedBook) =
      val spreads = Vector("Album opening" -> book.album.opening) ++ book.album.chapters.flatMap { chapter =>
        (chapter.opening +: chapter.spreads).map(spread => chapter.metadata.destination.name -> spread)
      }
      spreads.zipWithIndex.flatTraverse { case ((name, spread), spreadIndex) =>
        spread.photos.zipWithIndex.flatTraverse { case (slot, slotIndex) =>
          val maybePlaced = spread.placements.find(_.slot.value === slot.id.value).map(placement => placement.photo -> placement.transform)
          val frameResult = slot.visibleBox.map(InteriorDimensions.photoFrame(_, slot.bleed))
          val location    = s"$name - spread ${spreadIndex + 1}, photo ${slotIndex + 1}"
          checkSlot(book, maybePlaced = maybePlaced, frameResult = frameResult, Target.Slot(spread.id, slot.id), location)
        }
      }

    private def checkCover(book: SavedBook) =
      val cover      = book.cover.cover
      val dimensions = book.cover.dimensions
      val frames     = Vector(
        (cover.front.id, dimensions.frontFrame(cover.spineOwner), "Front cover"),
        (cover.back.id, dimensions.backFrame(cover.spineOwner), "Back cover")
      )
      frames.flatTraverse { case (slot, frame, location) =>
        val maybePlaced = book.cover.placements.find(_.slot.value === slot.value).map(placement => placement.photo -> placement.transform)
        checkSlot(book, maybePlaced = maybePlaced, frameResult = frame.asRight[String], Target.CoverSlot(slot), location)
      }

    private def checkSlot(
        book: SavedBook,
        maybePlaced: Option[(PhotoId, PhotoTransform)],
        frameResult: Either[String, PrintFrame],
        target: Target,
        location: String
    ) =
      val emptySlot = Vector(Issue(Code.EmptyPhotoSlot, Severity.Blocking, target, s"$location: no photograph placed."))
      maybePlaced.fold(emptySlot.asRight[String]) { (placed, transform) =>
        for
          resolved <- frameResult
          photo    <- book.photos.find(_.id.value === placed.value).toRight(s"Photo ${placed.value} unavailable")
        yield checkResolution(photo, transform, resolved, target, location)
      }

    private def checkResolution(photo: Photo, transform: PhotoTransform, frame: PrintFrame, target: Target, location: String) =
      val original = photo.original
      val scale    = math.max(frame.width / original.metadata.dimensions.width, frame.height / original.metadata.dimensions.height) * transform.zoom
      val dpi      = 72.0 / scale
      val message  = s"$location: ${original.location.filename} is ${math.floor(dpi).toLong} DPI (recommended 300 DPI)."
      Option.when(dpi < 300.0)(Issue(Code.LowResolution, Severity.Warning, target, message)).toList.toVector

  final private[album] case class SavedBook(album: Album, cover: CoverManager.Composition, photos: Vector[Photo], gear: GearCatalog)

  enum Result:
    case Ready(json: Json, filename: String)
    case Blocked(issues: Vector[Issue])
    case NotFound, Failed

  enum Severity derives CanEqual:
    case Blocking, Warning

  object Severity:
    given cats.Eq[Severity] = cats.Eq.by(_.ordinal)

  enum Target:
    case Album
    case Chapter(chapter: ChapterId)
    case Slot(spread: SpreadId, slot: PhotoSpreadSlotId)
    case CoverSlot(slot: CoverSlotId)
    case Photo(photo: PhotoId)

  enum Code:
    case EmptySynopsis, EmptyDescription, EmptyPhotoSlot
    case LowResolution

  final case class Issue(code: Code, severity: Severity, target: Target, message: String)

  object Issue:
    given Encoder[Issue] = Encoder.instance(InDesignBookEncoder.encodeIssue)
