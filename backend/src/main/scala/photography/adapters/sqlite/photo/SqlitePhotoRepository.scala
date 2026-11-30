package photography.adapters.sqlite.photo

import cats.Show
import cats.syntax.all.*
import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.all.*
import org.typelevel.doobie.{ConnectionIO, Fragment, Meta, Read}
import org.typelevel.doobie.free.connection
import org.typelevel.doobie.implicits.*
import org.typelevel.log4cats.Logger
import photography.adapters.sqlite.SqliteCodecs.given
import io.github.iltotore.iron.doobie.given
import photography.domain.album.*
import photography.ports.photo.PhotoRepository
import photography.ports.photo.PhotoRepository.*
import java.time.LocalDateTime
import java.time.format.{DateTimeFormatter, DateTimeParseException}
import java.util.{Locale, UUID}

object SqlitePhotoRepository:
  def make(using Logger[ConnectionIO]): PhotoRepository[ConnectionIO] = new LiveSqlitePhotoRepository

  final private class LiveSqlitePhotoRepository(using Logger[ConnectionIO]) extends PhotoRepository[ConnectionIO]:
    override def find(photo: PhotoId): ConnectionIO[FindResult] = (selectPhoto ++ fr"WHERE p.id = ${photo.value}").query[Photo].option
      .map(_.fold[FindResult](FindResult.NotFound)(FindResult.Found(_)))
      .handleErrorWith(error => Logger[ConnectionIO].error(error)(s"Photo ${photo.value} read failed").as(FindResult.Failed))

    override def saveCaption(chapter: ChapterId, photo: PhotoId, text: String): ConnectionIO[SaveCaptionResult] =
      writeCaption(chapter, photo, maybeCaption = Option.when(text.nonEmpty)(text)).flatMap:
        case Right(1)    => SaveCaptionResult.Saved.pure[ConnectionIO]
        case Right(_)    => SaveCaptionResult.PhotoNotFound.pure[ConnectionIO]
        case Left(cause) => Logger[ConnectionIO].error(cause)(s"Photo ${photo.value} caption write failed").as(SaveCaptionResult.Failed)

    override def listChapter(chapter: ChapterId): ConnectionIO[ListResult] = (selectPhoto ++ fr"WHERE p.chapter_id = ${chapter.value} ORDER BY p.id")
      .query[Photo].to[Vector].map[ListResult](photos => ListResult.Listed(photos = photos))
      .handleErrorWith(error => Logger[ConnectionIO].error(error)(s"Chapter ${chapter.value} photo list failed").as(ListResult.Failed))

    private def selectPhoto: Fragment =
      fr"""
        SELECT
          p.id,
          p.chapter_id,
          c.source_folder,
          p.source,
          p.source_hash,
          p.captured_local,
          p.width,
          p.height,
          p.thumbnail,
          p.thumbnail_version,
          p.thumbnail_width,
          p.thumbnail_height,
          p.thumbnail_quality,
          p.thumbnail_bytes,
          p.caption
        FROM photo p
        JOIN chapter c ON c.id = p.chapter_id
      """

    override def save(photo: Photo): ConnectionIO[WriteResult] =
      sql"""
        INSERT INTO photo (
          id,
          chapter_id,
          source,
          source_hash,
          captured_local,
          width,
          height,
          thumbnail,
          thumbnail_version,
          thumbnail_width,
          thumbnail_height,
          thumbnail_quality,
          thumbnail_bytes,
          caption
        )
        VALUES (
          ${photo.id.value},
          ${photo.chapter.value},
          ${photo.original.filename},
          ${photo.metadata.hash},
          ${photo.metadata.maybeCapturedLocal},
          ${photo.metadata.dimensions.width},
          ${photo.metadata.dimensions.height},
          ${photo.thumbnail.location.value},
          ${photo.thumbnail.version},
          ${photo.thumbnail.dimensions.width},
          ${photo.thumbnail.dimensions.height},
          ${photo.thumbnail.quality},
          ${photo.thumbnail.bytes},
          ${photo.maybeCaption}
        )
        ON CONFLICT (id) DO UPDATE SET
          source = excluded.source,
          source_hash = excluded.source_hash,
          captured_local = excluded.captured_local,
          width = excluded.width,
          height = excluded.height,
          thumbnail = excluded.thumbnail,
          thumbnail_version = excluded.thumbnail_version,
          thumbnail_width = excluded.thumbnail_width,
          thumbnail_height = excluded.thumbnail_height,
          thumbnail_quality = excluded.thumbnail_quality,
          thumbnail_bytes = excluded.thumbnail_bytes
        WHERE photo.chapter_id = excluded.chapter_id
      """.update.run.map:
        case 1 => WriteResult.Applied
        case _ => WriteResult.Failed

    override def remove(photo: PhotoId): ConnectionIO[RemoveResult] =
      val delete = sql"DELETE FROM photo WHERE id = ${photo.value}"
      val exists = sql"SELECT EXISTS(SELECT 1 FROM photo WHERE id = ${photo.value})"
      deleteExisting(delete, exists).map(removed => if removed then RemoveResult.Removed else RemoveResult.NotFound)

    override def recordWrite(intent: PhotoWriteIntent): ConnectionIO[RecordWriteResult] =
      val (kind, location, maybePrevious) = intent match
        case publication: PhotoWriteIntent.Publication => ("publication", publication.location.value, publication.maybePrevious.map(_.value))
        case retirement: PhotoWriteIntent.Retirement   => ("retirement", retirement.location.value, none[UUID])
      sql"""INSERT INTO photo_write_intent (id, chapter_id, photo_id, kind, location, previous)
        VALUES (${intent.id.value}, ${intent.chapter.value}, ${intent.photo.value}, $kind, $location, $maybePrevious)"""
        .update.run.ensure(new IllegalStateException("Photo write intent was not recorded"))(_ === 1).as(RecordWriteResult.Recorded)

    override def completeWrite(id: PhotoWriteIntentId): ConnectionIO[CompleteWriteResult] =
      val delete = sql"DELETE FROM photo_write_intent WHERE id = ${id.value}"
      val exists = sql"SELECT EXISTS(SELECT 1 FROM photo_write_intent WHERE id = ${id.value})"
      deleteExisting(delete, exists).map(removed => if removed then CompleteWriteResult.Completed else CompleteWriteResult.AlreadyCompleted)

    private def deleteExisting(delete: Fragment, exists: Fragment): ConnectionIO[Boolean] =
      val failure = new IllegalStateException("Delete did not remove the expected row")
      delete.update.run.flatMap: rows =>
        if rows > 0 then true.pure[ConnectionIO]
        else exists.query[Boolean].unique.ensure(failure)(!_).as(false)

    final private case class WriteIntentRow(id: UUID, chapter: UUID, photo: UUID, kind: String, location: UUID, maybePrevious: Option[UUID])

    override def listUnfinishedWrites: ConnectionIO[ListUnfinishedWritesResult] =
      sql"SELECT id, chapter_id, photo_id, kind, location, previous FROM photo_write_intent ORDER BY id"
        .query[WriteIntentRow].to[Vector].flatMap(rows => rows.traverse(decodeIntent).liftTo[ConnectionIO])
        .map(intents => ListUnfinishedWritesResult.Listed(intents = intents))

    private def writeCaption(chapter: ChapterId, photo: PhotoId, maybeCaption: Option[String]) =
      val update = sql"UPDATE photo SET caption = $maybeCaption WHERE chapter_id = ${chapter.value} AND id = ${photo.value}".update.run
        .flatMap(rows => checkCaptionWrite(chapter, photo, rows = rows))
      sql"SAVEPOINT photo_caption".update.run >> update.attempt.flatTap:
        case Left(cause) =>
          val rollback = sql"ROLLBACK TO photo_caption".update.run >> sql"RELEASE photo_caption".update.run.void
          rollback.handleErrorWith(error => connection.delay(cause.addSuppressed(error)) >> cause.raiseError[ConnectionIO, Unit])
        case Right(_) => sql"RELEASE photo_caption".update.run.void

    private def checkCaptionWrite(chapter: ChapterId, photo: PhotoId, rows: Int) =
      if rows === 1 then rows.pure[ConnectionIO]
      else
        sql"SELECT EXISTS(SELECT 1 FROM photo WHERE chapter_id = ${chapter.value} AND id = ${photo.value})".query[Boolean].unique
          .ensure(new IllegalStateException("Caption update did not change the existing photo"))(!_).as(0)

    private def decodeIntent(row: WriteIntentRow) =
      row.kind match
        case "publication" =>
          PhotoWriteIntent.Publication(
            PhotoWriteIntentId(row.id),
            ChapterId(row.chapter),
            PhotoId(row.photo),
            ThumbnailLocation(row.location),
            maybePrevious = row.maybePrevious.map(ThumbnailLocation(_))
          )
            .asRight[IllegalArgumentException]
        case "retirement" if row.maybePrevious.isEmpty =>
          PhotoWriteIntent.Retirement(PhotoWriteIntentId(row.id), ChapterId(row.chapter), PhotoId(row.photo), ThumbnailLocation(row.location))
            .asRight[IllegalArgumentException]
        case _ => new IllegalArgumentException("Invalid photo write evidence").asLeft[PhotoWriteIntent]

    private val captureFormat         = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSSSSS", Locale.ROOT)
    private given Meta[LocalDateTime] = Meta[String].tiemap { value =>
      Either.catchOnly[DateTimeParseException](LocalDateTime.parse(value, captureFormat)).leftMap(_.getMessage).flatMap: parsed =>
        Either.cond(captureFormat.format(parsed) === value, parsed, "Noncanonical capture time")
    }(captureFormat.format)
    private given Meta[ThumbnailQuality] = Meta[String].tiemap {
      case "low"      => ThumbnailQuality.Low.asRight[String]
      case "standard" => ThumbnailQuality.Standard.asRight[String]
      case "high"     => ThumbnailQuality.High.asRight[String]
      case _          => "Invalid thumbnail quality".asLeft[ThumbnailQuality]
    } {
      case ThumbnailQuality.Low      => "low"
      case ThumbnailQuality.Standard => "standard"
      case ThumbnailQuality.High     => "high"
    }
    private given Read[PhotoDimensions] = Read[(PixelCount, PixelCount)].map(PhotoDimensions.apply.tupled)
    private given Read[PhotoMetadata]   =
      Read[(String :| Not[Blank], Option[LocalDateTime], PhotoDimensions)].map(PhotoMetadata.apply.tupled)
    final private case class ThumbnailRow(
        location: UUID,
        version: String :| Not[Blank],
        width: Long,
        height: Long,
        quality: ThumbnailQuality,
        bytes: Long
    )
    private given Read[Thumbnail] =
      Read[ThumbnailRow].emap { row =>
        for
          checkedWidth  <- narrowThumbnailInt(row.width).flatMap(_.refineEither[ThumbnailPixelCountConstraint])
          checkedHeight <- narrowThumbnailInt(row.height).flatMap(_.refineEither[ThumbnailPixelCountConstraint])
          checkedSize   <- narrowThumbnailInt(row.bytes).flatMap(_.refineEither[ThumbnailByteCountConstraint])
          metadata      <- ThumbnailMetadata.from(ThumbnailDimensions(checkedWidth, checkedHeight), row.quality, checkedSize).leftMap(_.diagnostic)
        yield Thumbnail(ThumbnailLocation(row.location), version = row.version, metadata)
      }(using Show.fromToString)
    private def narrowThumbnailInt(raw: Long) =
      Either.cond(raw.isValidInt, raw.toInt, "Stored thumbnail value exceeds integer range")
    final private case class PhotoRow(
        id: UUID,
        chapter: UUID,
        source: PhotoSource,
        filename: PhotoFilename,
        metadata: PhotoMetadata,
        thumbnail: Thumbnail,
        maybeCaption: Option[String]
    )
    private given Read[Photo] =
      Read[PhotoRow].map: row =>
        Photo(PhotoId(row.id), ChapterId(row.chapter), OriginalPhotoLocation(row.source, row.filename), row.metadata, row.thumbnail, row.maybeCaption)
