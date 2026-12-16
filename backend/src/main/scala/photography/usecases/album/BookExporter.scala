package photography.usecases.album

import cats.effect.Async
import cats.syntax.all.*
import com.networknt.schema.ExecutionConfig
import com.networknt.schema.InputFormat
import com.networknt.schema.SchemaLocation
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import io.circe.Encoder
import io.circe.Json
import org.typelevel.log4cats.Logger
import photography.capabilities.Transaction
import photography.domain.album.*
import photography.domain.gear.GearCatalog
import photography.domain.gear.GearSelection
import photography.domain.layout.*
import photography.ports.album.AlbumCompositionRepository
import photography.ports.album.AlbumCompositionRepository.CompositionResult
import photography.ports.album.AlbumCompositionRepository.Located
import photography.ports.album.AlbumCompositionRepository.SpreadResult
import photography.ports.album.AlbumRepository
import photography.ports.chapter.ChapterRepository
import photography.ports.gear.GearRepository
import photography.ports.photo.PhotoRepository
import photography.syntax.EitherSyntax.*
import photography.usecases.cover.CoverManager

import scala.jdk.CollectionConverters.*

trait BookExporter[F[_]]:
  def exportBook(album: AlbumId): F[BookExporter.Result]

object BookExporter:
  def make[F[_]: Async: Logger, Db[_]](
      albums: AlbumRepository.MetadataReader[F] & AlbumRepository.ChapterReader[F],
      composition: AlbumCompositionRepository[Db] & AlbumCompositionRepository.MembershipReader[Db],
      chapters: ChapterRepository[Db],
      covers: CoverManager[F],
      photos: PhotoRepository[Db],
      gear: GearRepository[F]
  )(using Transaction[Db, F]): F[BookExporter[F]] = Async[F].blocking(new LiveBookExporter(albums, composition, chapters, covers, photos, gear))

  final private class LiveBookExporter[F[_]: Async: Logger, Db[_]](
      albums: AlbumRepository.MetadataReader[F] & AlbumRepository.ChapterReader[F],
      composition: AlbumCompositionRepository[Db] & AlbumCompositionRepository.MembershipReader[Db],
      chapters: ChapterRepository[Db],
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
      for
        metadata  <- readMetadata(id).eitherT
        album     <- assembleAlbum(metadata).map(_.asRight[Result]).eitherT
        cover     <- readCover(id).eitherT
        inventory <- album.chapters.traverse(chapter => readPhotos(chapter.id).eitherT)
        catalog   <- readCatalog.eitherT
      yield
        val references = (album.collectSpreads.toList.flatMap(_.placements.map(_.photo)) ++ cover.placements.map(_.photo)).toSet
        SavedBook(album, cover, inventory.flatten.filter(photo => references.contains(photo.id)), catalog)

    private def readMetadata(id: AlbumId) =
      albums.readMetadata(id).map:
        case AlbumRepository.MetadataResult.Found(saved) => saved.asRight[Result]
        case AlbumRepository.MetadataResult.NotFound     => Result.NotFound.asLeft[AlbumRepository.Metadata]
        case _: AlbumRepository.MetadataResult.Failed    => Result.Failed.asLeft[AlbumRepository.Metadata]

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

    private def assembleAlbum(metadata: AlbumRepository.Metadata) =
      for
        saved   <- readChapters(metadata.id)
        members <- readComposition(metadata.id)
        opening <- findAlbumOpening(members).liftTo[F]
        loaded  <- saved.traverse(chapter => assembleChapter(metadata.id, chapter, members))
      yield Album(metadata.id, metadata.year, metadata.title, metadata.synopsis, metadata.authors, metadata.createdAt, opening, loaded)

    private def readChapters(album: AlbumId) =
      albums.readChapters(album).flatMap:
        case AlbumRepository.ChaptersResult.Found(values) => values.pure[F]
        case _                                            => raiseUnavailable[Vector[AlbumRepository.ChapterMetadata]]("Album chapters unavailable")

    private def readComposition(album: AlbumId) =
      Transaction[Db, F].run(composition.readComposition(album)).flatMap:
        case CompositionResult.Found(values) => values.toList.traverse(member => readSpread(album, member.id))
        case _                               => raiseUnavailable[List[Located]]("Album composition unavailable")

    private def readSpread(album: AlbumId, spread: SpreadId) =
      Transaction[Db, F].run(composition.findSpread(album, spread)).flatMap:
        case SpreadResult.Found(value) => value.pure[F]
        case SpreadResult.NotFound     => raiseUnavailable[Located]("Missing saved spread")

    private def findAlbumOpening(members: List[Located]) = members match
      case Located.AlbumOpening(value) :: rest if !rest.exists {
            case _: Located.AlbumOpening => true
            case _                       => false
          } => value.asRight[Throwable]
      case _ => new IllegalStateException("Album must begin with its only opening").asLeft[Spread.AlbumStart]

    private def assembleChapter(album: AlbumId, metadata: AlbumRepository.ChapterMetadata, members: List[Located]) =
      val owned = members.collect:
        case Located.ChapterOpening(owner, value) if owner.value === metadata.id.value => value
        case Located.Photo(owner, value) if owner.value === metadata.id.value          => value
      for
        (opening, photos) <- findChapterSpreads(owned).liftTo[F]
        gear              <- readChapterGear(album, metadata.id)
      yield Chapter(metadata.id, metadata.destination, metadata.period, metadata.description, gear, metadata.sourceFolder, opening, photos)

    private def findChapterSpreads(members: List[Spread]) = members match
      case (opening: Spread.ChapterStart) :: rest =>
        val photos = rest.collect { case photo: Spread.PhotosOnly => photo }.toVector
        Either.cond(photos.size === rest.size, (opening, photos), new IllegalStateException("Invalid chapter composition"))
      case _ => new IllegalStateException("Chapter must begin with its opening").asLeft[(Spread.ChapterStart, Vector[Spread.PhotosOnly])]

    private def readChapterGear(album: AlbumId, chapter: ChapterId) =
      Transaction[Db, F].run(chapters.readGear(album, chapter)).flatMap:
        case ChapterRepository.GearReadResult.Found(value) => value.pure[F]
        case _                                             => raiseUnavailable[GearSelection]("Chapter gear unavailable")

    private def raiseUnavailable[A](message: String): F[A] =
      new IllegalStateException(message).raiseError[F, A]

    private def prepareExport(book: SavedBook) =
      val readinessResult = (checkInterior(book), checkCover(book)).mapN(checkContent(book) ++ _ ++ _)
      val encodeResult    = readinessResult.flatMap(issues => InDesignBookEncoder.encode(book, warnings = issues).tupleLeft(issues))
      encodeResult.leftMap(new IllegalStateException(_)).liftTo[F].flatMap: (issues, json) =>
        if issues.exists(_.severity === Severity.Blocking) then Result.Blocked(issues).pure[F]
        else validateArtifact(json, book.album.year)

    private def validateArtifact(json: Json, year: Int) =
      Async[F].blocking:
        val errors = schema.validate(json.noSpaces, InputFormat.JSON, context => context.setExecutionConfig(validationConfig)).asScala.toList
        errors.toNel.toLeft(json).leftMap: errors =>
          new IllegalStateException(s"Book export schema validation failed: ${errors.toList.mkString("; ")}")
      .flatMap(_.liftTo[F]).map(json => Result.Ready(json, filename = s"album-$year-indesign.json"))

    private def checkContent(book: SavedBook) =
      val synopsis = Option.when(book.album.synopsis.isBlank)(
        Issue(Code.EmptySynopsis, Severity.Blocking, Target.Album, "Album synopsis is empty.")
      ).toList.toVector
      val descriptions = book.album.chapters.filter(_.description.isBlank)
        .map { chapter =>
          Issue(Code.EmptyDescription, Severity.Blocking, Target.Chapter(chapter.id), s"${chapter.destination.name}: chapter description is empty.")
        }
      synopsis ++ descriptions

    private def checkInterior(book: SavedBook) =
      val spreads = Vector("Album opening" -> book.album.opening) ++ book.album.chapters.flatMap { chapter =>
        (chapter.opening +: chapter.spreads).map(spread => chapter.destination.name -> spread)
      }
      spreads.zipWithIndex.flatTraverse { case ((name, spread), spreadIndex) =>
        spread.photos.zipWithIndex.flatTraverse { case (slot, slotIndex) =>
          val target   = Target.Slot(spread.id, slot.id)
          val location = s"$name - spread ${spreadIndex + 1}, photo ${slotIndex + 1}"
          spread.placements.find(_.slot.value === slot.id.value) match
            case None            => Vector(Issue(Code.EmptyPhotoSlot, Severity.Blocking, target, s"$location: no photograph placed.")).asRight[String]
            case Some(placement) =>
              for
                box   <- slot.visibleBox
                photo <- book.photos.find(_.id.value === placement.photo.value).toRight(s"Photo ${placement.photo.value} unavailable")
              yield
                val frame = InteriorDimensions.photoFrame(box, slot.bleed)
                checkResolution(photo, placement.transform, frame.width, frame.height, target, location)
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
        val target = Target.CoverSlot(slot)
        book.cover.placements.find(_.slot.value === slot.value) match
          case None            => Vector(Issue(Code.EmptyPhotoSlot, Severity.Blocking, target, s"$location: no photograph placed.")).asRight[String]
          case Some(placement) =>
            book.photos.find(_.id.value === placement.photo.value).toRight(s"Photo ${placement.photo.value} unavailable").map { photo =>
              checkResolution(photo, placement.transform, frame.width, frame.height, target, location)
            }
      }

    private def checkResolution(photo: Photo, transform: PhotoTransform, width: Double, height: Double, target: Target, location: String) =
      val scale   = math.max(width / photo.metadata.dimensions.width, height / photo.metadata.dimensions.height) * transform.zoom
      val dpi     = 72.0 / scale
      val message = s"$location: ${photo.original.filename} is ${math.floor(dpi).toLong} DPI (recommended 300 DPI)."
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
