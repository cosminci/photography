package photography.usecases.album

import cats.data.NonEmptyList
import cats.MonadThrow
import cats.syntax.all.*
import org.typelevel.log4cats.Logger
import photography.domain.album.*
import photography.domain.layout.*
import photography.domain.gear.{GearCatalog, GearSelection}
import photography.capabilities.Transaction
import photography.usecases.cover.CoverManager
import photography.ports.gear.GearRepository
import photography.ports.photo.PhotoRepository
import photography.ports.album.{AlbumRepository, AlbumCompositionRepository}
import photography.ports.album.AlbumCompositionRepository.{CompositionResult, Located, Member, SpreadResult}
import photography.ports.chapter.ChapterRepository
import photography.syntax.EitherSyntax.*

trait BookExport[F[_]]:
  def exportBook(album: AlbumId): F[BookExport.Result]

object BookExport:
  private val pointsPerInch  = 72.0
  private val recommendedDpi = 300

  private enum AcquisitionFailure:
    case AlbumNotFound
    case InvalidSnapshot(reason: String)

  import AcquisitionFailure.*

  private def rejectSnapshot[A](reason: String): Either[AcquisitionFailure, A] = (InvalidSnapshot(reason): AcquisitionFailure).asLeft[A]

  def make[F[_]: MonadThrow: Logger, Db[_]: MonadThrow](
      albums: AlbumRepository.MetadataRead[Db] & AlbumRepository.ChapterRead[Db],
      composition: AlbumCompositionRepository[Db] & AlbumCompositionRepository.MembershipRead[Db],
      chapters: ChapterRepository[Db],
      covers: CoverManager.CompositionRead[Db],
      photos: PhotoRepository[Db],
      gear: GearRepository.CatalogRead[Db],
      serialization: Serialization[F]
  )(using transaction: Transaction[Db, F]): BookExport[F] =
    val snapshot = new LiveSavedBookRead(albums, composition, chapters, covers, photos, gear)
    new LiveBookExport(id => transaction.run(snapshot.readBook(id).value), serialization)

  final private class LiveSavedBookRead[Db[_]: MonadThrow](
      albums: AlbumRepository.MetadataRead[Db] & AlbumRepository.ChapterRead[Db],
      composition: AlbumCompositionRepository[Db] & AlbumCompositionRepository.MembershipRead[Db],
      chapters: ChapterRepository[Db],
      covers: CoverManager.CompositionRead[Db],
      photos: PhotoRepository[Db],
      gear: GearRepository.CatalogRead[Db]
  ):
    def readBook(id: AlbumId) =
      for
        metadata  <- readMetadata(id).eitherT
        album     <- assembleAlbum(metadata)
        cover     <- readCover(id).eitherT
        inventory <- album.chapters.traverse(chapter => readPhotos(chapter.id).eitherT)
        catalog   <- readCatalog.eitherT
      yield
        val references = (album.collectSpreads.toList.flatMap(_.placements.map(_.photo)) ++ cover.placements.map(_.photo)).toSet
        SavedBook(album, cover, inventory.flatten.filter(photo => references.contains(photo.id)), catalog)

    private def readMetadata(id: AlbumId) =
      albums.readMetadata(id).map:
        case AlbumRepository.MetadataResult.Found(saved)   => saved.asRight[AcquisitionFailure]
        case AlbumRepository.MetadataResult.NotFound       => (AlbumNotFound: AcquisitionFailure).asLeft[AlbumRepository.Metadata]
        case AlbumRepository.MetadataResult.Failed(reason) => rejectSnapshot[AlbumRepository.Metadata](s"Album metadata unavailable: $reason")

    private def readCover(id: AlbumId) =
      covers.read(id).map:
        case CoverManager.ReadResult.Found(value)  => value.asRight[AcquisitionFailure]
        case CoverManager.ReadResult.CoverNotFound => rejectSnapshot[CoverManager.Composition]("Missing saved cover")
        case CoverManager.ReadResult.Failed        => rejectSnapshot[CoverManager.Composition]("Saved cover unavailable")

    private def readPhotos(chapter: ChapterId) =
      photos.listChapter(chapter).map:
        case PhotoRepository.ListResult.Listed(values) => values.asRight[AcquisitionFailure]
        case PhotoRepository.ListResult.Failed         => rejectSnapshot[Vector[Photo]]("Chapter photos unavailable")

    private def readCatalog =
      gear.readCatalog.map:
        case GearRepository.CatalogReadResult.Found(value) => value.asRight[AcquisitionFailure]
        case GearRepository.CatalogReadResult.Failed       => rejectSnapshot[GearCatalog]("Gear catalog unavailable")

    private def assembleAlbum(metadata: AlbumRepository.Metadata) =
      for
        saved              <- readChapters(metadata.id).eitherT
        (members, opening) <- readComposition(metadata.id).subflatMap(members => findAlbumOpening(members).tupleLeft(members))
        loaded             <- saved.traverse(chapter => assembleChapter(metadata.id, chapter, members).eitherT)
      yield Album(metadata.id, metadata.year, metadata.title, metadata.synopsis, metadata.authors, metadata.createdAt, opening, loaded)

    private def readChapters(album: AlbumId) =
      albums.readChapters(album).map:
        case AlbumRepository.ChaptersResult.Found(values) => values.asRight[AcquisitionFailure]
        case AlbumRepository.ChaptersResult.AlbumNotFound =>
          rejectSnapshot[Vector[AlbumRepository.ChapterMetadata]]("Missing album during chapter acquisition")
        case AlbumRepository.ChaptersResult.Failed(reason) =>
          rejectSnapshot[Vector[AlbumRepository.ChapterMetadata]](s"Album chapters unavailable: $reason")

    private def readComposition(album: AlbumId) =
      composition.readComposition(album).map {
        case CompositionResult.Found(values)  => values.asRight[AcquisitionFailure]
        case CompositionResult.AlbumNotFound  => rejectSnapshot[NonEmptyList[Member]]("Missing album during composition acquisition")
        case CompositionResult.Failed(reason) => rejectSnapshot[NonEmptyList[Member]](s"Album composition unavailable: $reason")
      }.eitherT.flatMap(values => values.toList.traverse(member => readSpread(album, member.id).eitherT))

    private def readSpread(album: AlbumId, spread: SpreadId) =
      composition.findSpread(album, spread).map:
        case SpreadResult.Found(value) => value.asRight[AcquisitionFailure]
        case SpreadResult.NotFound     => rejectSnapshot[Located](s"Missing saved spread ${spread.value}")

    private def findAlbumOpening(members: List[Located]) = members match
      case Located.AlbumOpening(value) :: rest if !rest.exists {
            case _: Located.AlbumOpening                      => true
            case _: Located.ChapterOpening | _: Located.Photo => false
          } => value.asRight[AcquisitionFailure]
      case _ => rejectSnapshot[Spread.AlbumStart]("Album must begin with its only opening")

    private def assembleChapter(album: AlbumId, metadata: AlbumRepository.ChapterMetadata, members: List[Located]) =
      val owned = members.collect:
        case Located.ChapterOpening(owner, value) if owner.value === metadata.id.value => value
        case Located.Photo(owner, value) if owner.value === metadata.id.value          => value
      findChapterSpreads(owned) match
        case Left(failure)            => failure.asLeft[Chapter].pure[Db]
        case Right((opening, photos)) =>
          def buildChapter(gear: GearSelection) =
            Chapter(metadata.id, metadata.destination, metadata.period, metadata.description, gear, metadata.sourceFolder, opening, photos)
          readChapterGear(album, metadata.id).map(_.map(buildChapter))

    private def findChapterSpreads(members: List[Spread]) = members match
      case (opening: Spread.ChapterStart) :: rest =>
        val photos = rest.collect { case photo: Spread.PhotosOnly => photo }.toVector
        Either.cond(photos.size === rest.size, (opening, photos), InvalidSnapshot("Invalid chapter composition"): AcquisitionFailure)
      case _ => rejectSnapshot[(Spread.ChapterStart, Vector[Spread.PhotosOnly])]("Chapter must begin with its opening")

    private def readChapterGear(album: AlbumId, chapter: ChapterId) =
      chapters.readGear(album, chapter).map:
        case ChapterRepository.GearReadResult.Found(value) => value.asRight[AcquisitionFailure]
        case ChapterRepository.GearReadResult.NotFound     => rejectSnapshot[GearSelection]("Missing saved chapter gear")
        case ChapterRepository.GearReadResult.Failed       => rejectSnapshot[GearSelection]("Saved chapter gear unavailable")

  final private class LiveBookExport[F[_]: MonadThrow: Logger](
      readSnapshot: AlbumId => F[Either[AcquisitionFailure, SavedBook]],
      serialization: Serialization[F]
  ) extends BookExport[F]:
    override def exportBook(album: AlbumId): F[Result] =
      readSnapshot(album).flatMap {
        case Left(AlbumNotFound)           => Result.NotFound.pure[F]
        case Left(InvalidSnapshot(reason)) =>
          Logger[F].error(s"Saved book acquisition failed for ${album.value}: $reason").as(Result.Failed)
        case Right(book) => validate(book)
      }.handleErrorWith(error => Logger[F].error(error)(s"Book export failed for ${album.value}").as(Result.Failed))

    private def validate(book: SavedBook) =
      val readinessResult = (checkInterior(book), checkCover(book)).mapN(checkContent(book) ++ _ ++ _)
      readinessResult.leftMap(new IllegalStateException(_)).liftTo[F].flatMap: issues =>
        serialization.encode(book, issues).flatMap: artifact =>
          if issues.exists(_.severity === Severity.Blocking) then Result.Blocked(issues).pure[F]
          else serialization.validate(artifact).as(Result.Ready(artifact, filename = s"album-${book.album.year}-indesign.json"))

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
                box   <- slot.computeVisibleBox.leftMap(_.description)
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
      val dpi     = pointsPerInch / scale
      val message = s"$location: ${photo.original.filename} is ${math.floor(dpi).toLong} DPI (recommended $recommendedDpi DPI)."
      Option.when(dpi < recommendedDpi)(Issue(Code.LowResolution, Severity.Warning, target, message)).toList.toVector

  final case class SavedBook(album: Album, cover: CoverManager.Composition, photos: Vector[Photo], gear: GearCatalog)

  trait Serialization[F[_]]:
    def encode(book: SavedBook, issues: Vector[Issue]): F[String]
    def validate(artifact: String): F[Unit]

  enum Result:
    case Ready(artifact: String, filename: String)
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
