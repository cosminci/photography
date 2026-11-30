package photography.adapters.sqlite.chapter

import cats.data.{NonEmptyList, NonEmptyVector}
import cats.syntax.all.*
import io.github.iltotore.iron.*
import org.typelevel.doobie.{ConnectionIO, Fragment}
import org.typelevel.doobie.free.connection
import org.typelevel.doobie.implicits.*
import org.typelevel.log4cats.Logger
import photography.adapters.sqlite.SqliteCodecs.given
import photography.domain.album.*
import photography.domain.layout.*
import photography.domain.gear.*
import photography.ports.chapter.ChapterRepository
import photography.ports.chapter.ChapterRepository.*

import java.time.ZoneOffset
import java.util.UUID

object SqliteChapterRepository:
  def make(using Logger[ConnectionIO]): ChapterRepository[ConnectionIO] = new LiveSqliteChapterRepository

  final private class LiveSqliteChapterRepository(using Logger[ConnectionIO]) extends ChapterRepository[ConnectionIO]:
    override def readGear(album: AlbumId, chapter: ChapterId): ConnectionIO[GearReadResult] =
      chapterExists(album, chapter).flatMap:
        case false => GearReadResult.NotFound.pure[ConnectionIO]
        case true  => loadGear(chapter).map(selection => GearReadResult.Found(selection = selection))
      .handleErrorWith(error => Logger[ConnectionIO].error(error)("Chapter gear read failed").as(GearReadResult.Failed))

    override def readSelections: ConnectionIO[SelectionsReadResult] =
      sql"SELECT id FROM chapter ORDER BY rowid".query[UUID].to[Vector]
        .flatMap(_.traverse(id => loadGear(ChapterId(id)).map(selection => ChapterGearSelection(ChapterId(id), selection = selection))))
        .map(selections => SelectionsReadResult.Found(selections = selections))
        .handleErrorWith(error => Logger[ConnectionIO].error(error)("Saved chapter selections read failed").as(SelectionsReadResult.Failed))

    override def replaceGear(album: AlbumId, chapter: ChapterId, selection: GearSelection): ConnectionIO[GearWriteResult] =
      chapterExists(album, chapter).attempt.flatMap:
        case Right(false) => GearWriteResult.NotFound.pure[ConnectionIO]
        case Right(true)  =>
          replaceSelection(chapter, selection = selection).flatMap:
            case Right(_)    => GearWriteResult.Saved.pure[ConnectionIO]
            case Left(error) => Logger[ConnectionIO].error(error)("Chapter gear replacement failed").as(GearWriteResult.Failed)
        case Left(error) => Logger[ConnectionIO].error(error)("Chapter gear target acquisition failed").as(GearWriteResult.Failed)

    override def saveDescription(album: AlbumId, chapter: ChapterId, text: String): ConnectionIO[SaveDescriptionResult] =
      albumExists(album).attempt.flatMap:
        case Right(false) => SaveDescriptionResult.AlbumNotFound.pure[ConnectionIO]
        case Right(true)  =>
          writeDescription(album, chapter, text = text).flatMap:
            case Right(1)    => SaveDescriptionResult.Saved.pure[ConnectionIO]
            case Right(_)    => SaveDescriptionResult.ChapterNotFound.pure[ConnectionIO]
            case Left(cause) => Logger[ConnectionIO].error(cause)("Chapter description write failed").as(SaveDescriptionResult.Failed)
        case Left(cause) => Logger[ConnectionIO].error(cause)("Chapter description target acquisition failed").as(SaveDescriptionResult.Failed)

    override def findSource(chapter: ChapterId): ConnectionIO[SourceResult] =
      sql"SELECT album_id, source_folder FROM chapter WHERE id = ${chapter.value}".query[(UUID, String)].option.flatMap:
        case Some((album, source)) =>
          source.refineEither[PhotoSourceConstraint].leftMap(new IllegalArgumentException(_)).liftTo[ConnectionIO]
            .map(SourceResult.Found(AlbumId(album), _))
        case None => SourceResult.ChapterNotFound.pure[ConnectionIO]

    override def create(album: AlbumId, chapter: NewChapter, order: NonEmptyList[ChapterId]): ConnectionIO[CreateResult] =
      val opening            = chapter.opening
      val distinctSlotIds    = opening.photoSlots.forall(_.id.value =!= opening.textSlot.id.value)
      val isInitial          = opening.placements.isEmpty && opening.photoSlots.nonEmpty && distinctSlotIds
      val openingCheckResult = Either.cond(isInitial, right = (), new IllegalArgumentException("Expected an empty chapter opening with photo slots"))
      val write              =
        for
          _ <- openingCheckResult.liftTo[ConnectionIO]
          _ <- validateOpening(opening)
          _ <- insertChapter(album, chapter)
          _ <- insertCountries(chapter.id, countries = chapter.countries)
          _ <- insertOpening(chapter.id, opening)
          _ <- persistOrder(album, order = order)
        yield CreateResult.Saved: CreateResult
      albumExists(album).flatMap:
        case false => CreateResult.AlbumNotFound.pure[ConnectionIO]
        case true  =>
          countryReferencesExist(countries = chapter.countries).ifM(ifTrue = write, ifFalse = CreateResult.UnknownCountries.pure[ConnectionIO])

    override def update(command: Update): ConnectionIO[UpdateResult] =
      albumExists(command.album).flatMap:
        case false => UpdateResult.AlbumNotFound.pure[ConnectionIO]
        case true  =>
          chapterExists(command.album, command.chapter).flatMap:
            case false => UpdateResult.ChapterNotFound.pure[ConnectionIO]
            case true  =>
              val write =
                for
                  _ <- updateMetadata(command)
                  _ <- replaceCountries(command.chapter, countries = command.countries)
                  _ <- persistOrder(command.album, order = command.order)
                yield UpdateResult.Saved: UpdateResult
              countryReferencesExist(countries = command.countries).ifM(ifTrue = write, ifFalse = UpdateResult.UnknownCountries.pure[ConnectionIO])

    private def writeDescription(album: AlbumId, chapter: ChapterId, text: String) =
      val update = sql"UPDATE chapter SET description = $text WHERE id = ${chapter.value} AND album_id = ${album.value}".update.run
        .flatMap(rows => checkDescriptionWrite(album, chapter, rows = rows))
      withSavepoint("chapter_description")(update)

    private def withSavepoint[A](name: String)(write: ConnectionIO[A]) =
      Fragment.const(s"SAVEPOINT $name").update.run >> write.attempt.flatTap:
        case Left(cause) =>
          val rollback = Fragment.const(s"ROLLBACK TO $name").update.run >> Fragment.const(s"RELEASE $name").update.run.void
          rollback.handleErrorWith(error => connection.delay(cause.addSuppressed(error)) >> cause.raiseError[ConnectionIO, Unit])
        case Right(_) => Fragment.const(s"RELEASE $name").update.run.void

    private def chapterExists(album: AlbumId, chapter: ChapterId) =
      sql"SELECT EXISTS(SELECT 1 FROM chapter WHERE id = ${chapter.value} AND album_id = ${album.value})".query[Boolean].unique

    private def loadGear(chapter: ChapterId) =
      sql"SELECT camera_id, use_kind FROM chapter_camera WHERE chapter_id = ${chapter.value} ORDER BY rowid"
        .query[(UUID, String)].to[Vector].flatMap: cameras =>
          cameras.traverse { case (camera, kind) => loadCameraUse(chapter, camera = camera, kind = kind) }.flatMap { entries =>
            GearSelection.from(entries).leftMap(reason => new IllegalArgumentException(s"Invalid saved chapter gear: $reason")).liftTo[ConnectionIO]
          }

    private def loadCameraUse(chapter: ChapterId, camera: UUID, kind: String) =
      val lenses = sql"SELECT lens_id FROM chapter_camera_lens WHERE chapter_id = ${chapter.value} AND camera_id = $camera ORDER BY rowid"
      lenses.query[UUID].to[Vector].flatMap: ids =>
        val cameraUseResult = (kind, NonEmptyVector.fromVector(ids.map(LensId(_)))) match
          case ("fixed_lens", None)                       => CameraUse.FixedLens.asRight[Throwable]
          case ("interchangeable_lenses", Some(selected)) => CameraUse.Interchangeable(lenses = selected).asRight[Throwable]
          case _                                          => new IllegalArgumentException("Invalid saved chapter gear").asLeft[CameraUse]
        cameraUseResult.liftTo[ConnectionIO].map(CameraSelection(CameraId(camera), _))

    private def replaceSelection(chapter: ChapterId, selection: GearSelection) =
      val remove = sql"DELETE FROM chapter_camera WHERE chapter_id = ${chapter.value}".update.run
      withSavepoint("chapter_gear")(remove >> selection.entries.traverse_(entry => insertSelection(chapter, entry)))

    private def insertSelection(chapter: ChapterId, entry: CameraSelection) =
      val (kind, lenses) = entry.use match
        case CameraUse.FixedLens               => ("fixed_lens", Vector.empty[LensId])
        case CameraUse.Interchangeable(values) => ("interchangeable_lenses", values.toVector)
      val insert       = sql"INSERT INTO chapter_camera (chapter_id, camera_id, use_kind) VALUES (${chapter.value}, ${entry.camera.value}, $kind)"
      val insertLenses = lenses.traverse_ { lens =>
        val row = sql"""INSERT INTO chapter_camera_lens (chapter_id, camera_id, lens_id)
          VALUES (${chapter.value}, ${entry.camera.value}, ${lens.value})"""
        persistRow(row)
      }
      persistRow(insert) >> insertLenses

    private def checkDescriptionWrite(album: AlbumId, chapter: ChapterId, rows: Int) =
      if rows === 1 then rows.pure[ConnectionIO]
      else
        sql"SELECT EXISTS(SELECT 1 FROM chapter WHERE id = ${chapter.value} AND album_id = ${album.value})".query[Boolean].unique
          .ensure(new IllegalStateException("Description update did not change the existing chapter"))(!_).as(0)

    private def albumExists(album: AlbumId) =
      sql"SELECT EXISTS(SELECT 1 FROM album WHERE id = ${album.value})".query[Boolean].unique

    private def countryReferencesExist(countries: NonEmptyList[CountryId]) =
      countries.traverse(id => sql"SELECT EXISTS(SELECT 1 FROM country WHERE id = ${id.value})".query[Boolean].unique).map(_.forall(identity))

    private def validateOpening(opening: Spread.ChapterStart) =
      val select = sql"""SELECT s.kind, s.x, s.y, s.width, s.height FROM spread_template_slot s
        JOIN spread_template t ON t.id = s.template_id WHERE t.id = ${opening.template.value} AND t.kind = 'chapter_start'"""
      val supplied = (opening.photoSlots.map(slot => ("photo", slot.box)) :+ ("text", opening.textSlot.box)).map { case (kind, box) =>
        (kind, box.x: Double, box.y: Double, box.width: Double, box.height: Double)
      }
      select.query[(String, Double, Double, Double, Double)].to[Vector]
        .ensure(new IllegalArgumentException("Opening slots must represent their chapter template")) { expected =>
          expected.size === supplied.size && expected.toSet === supplied.toSet
        }.void

    private def insertCountries(chapter: ChapterId, countries: NonEmptyList[CountryId]) =
      countries.toList.zipWithIndex.traverse_ { case (country, position) =>
        val insert = sql"""INSERT INTO chapter_country (chapter_id, country_id, position)
          VALUES (${chapter.value}, ${country.value}, $position)"""
        persistRow(insert)
      }

    private def replaceCountries(chapter: ChapterId, countries: NonEmptyList[CountryId]) =
      sql"DELETE FROM chapter_country WHERE chapter_id = ${chapter.value}".update.run >> insertCountries(chapter, countries = countries)

    private def insertChapter(album: AlbumId, chapter: NewChapter) =
      val start  = chapter.period.firstDay.atStartOfDay(ZoneOffset.UTC).toInstant.toEpochMilli
      val end    = chapter.period.firstDay.plusDays(chapter.period.days).atStartOfDay(ZoneOffset.UTC).toInstant.toEpochMilli
      val kind   = encodeChapterKind(chapter.label)
      val insert = sql"""INSERT INTO chapter (id, album_id, kind, name, description, start_ms, end_ms, position, source_folder)
        VALUES (${chapter.id.value}, ${album.value}, $kind, ${chapter.label.displayName: String}, ${chapter.description},
                $start, $end, (SELECT coalesce(max(position), -1) + 1 FROM chapter WHERE album_id = ${album.value}),
                ${chapter.sourceFolder: String})"""
      persistRow(insert)

    private def updateMetadata(command: Update) =
      val start  = command.period.firstDay.atStartOfDay(ZoneOffset.UTC).toInstant.toEpochMilli
      val end    = command.period.firstDay.plusDays(command.period.days).atStartOfDay(ZoneOffset.UTC).toInstant.toEpochMilli
      val kind   = encodeChapterKind(command.label)
      val update = sql"""UPDATE chapter SET name = ${command.label.displayName: String}, start_ms = $start, end_ms = $end,
        source_folder = ${command.sourceFolder: String} WHERE id = ${command.chapter.value} AND album_id = ${command.album.value} AND kind = $kind"""
      persistRow(update)

    private def encodeChapterKind(label: ChapterLabel) = if label.isHome then "home" else "vacation"

    private def persistOrder(album: AlbumId, order: NonEmptyList[ChapterId]) =
      val supplied       = order.toList.map(_.value)
      val writePositions = supplied.zipWithIndex.traverse_ { case (id, position) =>
        val update = sql"UPDATE chapter SET position = $position WHERE album_id = ${album.value} AND id = $id"
        persistRow(update)
      }
      sql"SELECT id FROM chapter WHERE album_id = ${album.value}".query[UUID].to[List].flatMap: stored =>
        validateOrder(stored = stored, supplied = supplied).liftTo[ConnectionIO] >>
          sql"UPDATE chapter SET position = -position - 1 WHERE album_id = ${album.value}".update.run >> writePositions

    private def validateOrder(stored: List[UUID], supplied: List[UUID]) =
      val containsEveryChapter = stored.size === supplied.size && stored.toSet === supplied.toSet
      Either.cond(containsEveryChapter, right = (), new IllegalArgumentException("Order must contain every chapter exactly once"))

    private def insertOpening(chapter: ChapterId, opening: Spread.ChapterStart) =
      val insert = sql"""INSERT INTO spread (id, template_id, kind, chapter_id, position)
        VALUES (${opening.id.value}, ${opening.template.value}, 'chapter_start', ${chapter.value}, 0)"""
      val insertText = sql"""INSERT INTO spread_text_slot (id, spread_id, x, y, width, height)
        VALUES (${opening.textSlot.id.value}, ${opening.id.value}, ${opening.textSlot.box})"""
      persistRow(insert) >> opening.photoSlots.traverse_(slot => insertPhotoSlot(opening.id, slot)) >> persistRow(insertText)

    private def insertPhotoSlot(spread: SpreadId, slot: SpreadSlot.Photo) =
      val insert = sql"INSERT INTO spread_photo_slot (id, spread_id, x, y, width, height) VALUES (${slot.id.value}, ${spread.value}, ${slot.box})"
      val insertBleed = slot.bleed.toList.traverse_ { edge =>
        val insert = sql"INSERT INTO spread_photo_slot_bleed (slot_id, edge) VALUES (${slot.id.value}, $edge)"
        persistRow(insert)
      }
      persistRow(insert) >> insertBleed

    private def persistRow(statement: Fragment) =
      statement.update.run.ensure(new IllegalStateException("Expected one persisted row"))(_ === 1).void
