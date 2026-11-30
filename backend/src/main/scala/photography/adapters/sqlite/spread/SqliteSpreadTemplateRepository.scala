package photography.adapters.sqlite.spread

import cats.data.NonEmptyList
import cats.effect.Async
import cats.syntax.all.*
import org.typelevel.doobie.{ConnectionIO, Transactor}
import org.typelevel.doobie.implicits.*
import org.typelevel.log4cats.Logger
import photography.adapters.sqlite.SqliteCodecs.given
import io.github.iltotore.iron.doobie.given
import photography.domain.layout.*
import photography.ports.spread.SpreadTemplateRepository
import photography.ports.spread.SpreadTemplateRepository.*

import java.util.UUID

object SqliteSpreadTemplateRepository:
  def make[F[_]: Async: Logger](transactor: Transactor[F]): SpreadTemplateRepository[F] & DefaultRead[F] =
    new LiveSqliteSpreadTemplateRepository(transactor)

  final private class LiveSqliteSpreadTemplateRepository[F[_]: Async: Logger](transactor: Transactor[F])
      extends SpreadTemplateRepository[F] with DefaultRead[F]:
    final private case class OpeningTemplate(id: SpreadTemplateId, name: SpreadTemplateName, photos: Vector[SlotBox], text: SlotBox)

    override def readDefaultAlbumStart: F[DefaultResult[SpreadTemplate.AlbumStart]] =
      readDefault(kind = "album_start") { (id, name) =>
        loadSlots(id).map((photos, text) => SpreadTemplate.AlbumStart(SpreadTemplateId(id), name, photos, text))
      }

    override def readDefaultChapterStart: F[DefaultResult[SpreadTemplate.ChapterStart]] =
      readDefault(kind = "chapter_start") { (id, name) =>
        loadSlots(id).map((photos, text) => SpreadTemplate.ChapterStart(SpreadTemplateId(id), name, photos, text))
      }

    override def readDefaultPhotosOnly: F[DefaultResult[SpreadTemplate.PhotosOnly]] =
      readDefault(kind = "photos_only")(loadPhotoTemplate)

    private def readDefault[A](kind: String)(load: (UUID, SpreadTemplateName) => ConnectionIO[A]): F[DefaultResult[A]] =
      sql"SELECT id, name FROM spread_template WHERE kind = $kind AND is_default = 1".query[(UUID, SpreadTemplateName)].unique
        .flatMap((id, name) => load(id, name)).transact(transactor).attempt.flatMap:
          case Right(template) => (DefaultResult.Found(template): DefaultResult[A]).pure[F]
          case Left(error)     => Logger[F].error(error)(s"Could not read the default $kind template").as(DefaultResult.Failed)

    override def listAlbumStartTemplates: F[ListAlbumStartTemplatesResult] =
      loadOpenings(kind = "album_start").transact(transactor).attempt.flatMap:
        case Right(rows) =>
          val templates = rows.map(row => SpreadTemplate.AlbumStart(row.id, row.name, row.photos, row.text))
          ListAlbumStartTemplatesResult.Listed(templates).pure[F]
        case Left(error) =>
          Logger[F].error(error)("Could not list album opening templates").as(ListAlbumStartTemplatesResult.Failed(Failure.DatabaseFailure))

    override def listChapterStartTemplates: F[ListChapterStartTemplatesResult] =
      loadOpenings(kind = "chapter_start").transact(transactor).attempt.flatMap:
        case Right(rows) =>
          val templates = rows.map(row => SpreadTemplate.ChapterStart(row.id, row.name, row.photos, row.text))
          ListChapterStartTemplatesResult.Listed(templates).pure[F]
        case Left(error) =>
          Logger[F].error(error)("Could not list chapter opening templates").as(ListChapterStartTemplatesResult.Failed(Failure.DatabaseFailure))

    override def listPhotosOnlyTemplates: F[SpreadTemplateRepository.ListPhotosOnlyTemplatesResult] =
      loadPhotoLayouts.transact(transactor).attempt.flatMap:
        case Right(templates) => ListPhotosOnlyTemplatesResult.Listed(templates).pure[F]
        case Left(error)      =>
          Logger[F].error(error)("Could not list photo spread templates").as(ListPhotosOnlyTemplatesResult.Failed(Failure.DatabaseFailure))

    override def findTemplate(id: SpreadTemplateId): F[SpreadTemplateRepository.FindTemplateResult] =
      loadTemplate(id.value).transact(transactor).attempt.flatMap:
        case Right(Some(template)) => FindTemplateResult.Found(template).pure[F]
        case Right(None)           => FindTemplateResult.NotFound.pure[F]
        case Left(error)           => Logger[F].error(error)("Could not find spread template").as(FindTemplateResult.Failed(Failure.DatabaseFailure))

    private def loadPhotoLayouts =
      val select           = sql"SELECT id, name FROM spread_template WHERE kind = 'photos_only' ORDER BY id"
      val missingTemplates = new IllegalArgumentException("No photos_only templates")
      for
        rows      <- select.query[(UUID, SpreadTemplateName)].to[List]
        templates <- rows.traverse { case (id, name) => loadPhotoTemplate(id, name) }
        nonEmpty  <- NonEmptyList.fromList(templates).toRight(missingTemplates).liftTo[ConnectionIO]
      yield nonEmpty

    private def loadPhotoTemplate(id: UUID, name: SpreadTemplateName) =
      loadPhotoSlots(id).map(photos => SpreadTemplate.PhotosOnly(SpreadTemplateId(id), name, photoSlots = photos))

    private def loadTemplate(id: UUID) =
      sql"SELECT kind, name FROM spread_template WHERE id = $id".query[(String, SpreadTemplateName)].option.flatMap:
        case None                        => none[SpreadTemplate].pure[ConnectionIO]
        case Some(("photos_only", name)) =>
          loadPhotoSlots(id).map(photos => (SpreadTemplate.PhotosOnly(SpreadTemplateId(id), name, photoSlots = photos): SpreadTemplate).some)
        case Some(("album_start", name)) =>
          loadSlots(id).map { case (photos, text) =>
            (SpreadTemplate.AlbumStart(SpreadTemplateId(id), name, photoSlots = photos, text): SpreadTemplate).some
          }
        case Some(("chapter_start", name)) =>
          loadSlots(id).map { case (photos, text) =>
            (SpreadTemplate.ChapterStart(SpreadTemplateId(id), name, photoSlots = photos, text): SpreadTemplate).some
          }
        case Some((kind, _)) => new IllegalArgumentException(s"Unknown spread template kind $kind").raiseError[ConnectionIO, Option[SpreadTemplate]]

    private def loadPhotoSlots(id: UUID) =
      val select = sql"SELECT kind, x, y, width, height FROM spread_template_slot WHERE template_id = $id ORDER BY id"
      select.query[(String, SlotBox)].to[List].flatMap: rows =>
        val photos   = rows.collect { case ("photo", box) => box }
        val complete = photos.nonEmpty && photos.size === rows.size
        NonEmptyList.fromList(photos).filter(_ => complete)
          .toRight(new IllegalArgumentException(s"Invalid photo slots for template $id")).liftTo[ConnectionIO]

    private def loadOpenings(kind: String) =
      val select = sql"SELECT id, name FROM spread_template WHERE kind = $kind ORDER BY id"
      for
        rows      <- select.query[(UUID, SpreadTemplateName)].to[List]
        templates <- rows.traverse { case (id, name) => loadOpening(id, name) }
        nonEmpty  <- NonEmptyList.fromList(templates).toRight(new IllegalArgumentException(s"No $kind templates")).liftTo[ConnectionIO]
      yield nonEmpty

    private def loadOpening(id: UUID, name: SpreadTemplateName): ConnectionIO[OpeningTemplate] =
      loadSlots(id).map { case (photos, text) => OpeningTemplate(SpreadTemplateId(id), name, photos, text) }

    private def loadSlots(id: UUID) =
      val select = sql"SELECT kind, x, y, width, height FROM spread_template_slot WHERE template_id = $id ORDER BY id"
      select.query[(String, SlotBox)].to[List].flatMap: rows =>
        val photos = rows.collect { case ("photo", box) => box }.toVector
        val texts  = rows.collect { case ("text", box) => box }
        texts match
          case text :: Nil if photos.nonEmpty && photos.size + 1 === rows.size => (photos, text).pure[ConnectionIO]
          case _ => new IllegalArgumentException(s"Invalid opening slots for template $id").raiseError[ConnectionIO, (Vector[SlotBox], SlotBox)]
