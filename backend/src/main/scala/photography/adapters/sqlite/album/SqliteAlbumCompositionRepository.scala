package photography.adapters.sqlite.album

import cats.MonadThrow
import cats.arrow.FunctionK
import cats.data.NonEmptyList
import cats.effect.Async
import cats.syntax.all.*
import io.github.iltotore.iron.doobie.given
import org.typelevel.doobie.ConnectionIO
import org.typelevel.doobie.Fragment
import org.typelevel.doobie.Transactor
import org.typelevel.doobie.implicits.*
import org.typelevel.log4cats.Logger
import photography.adapters.sqlite.SqliteAlbumQueries
import photography.adapters.sqlite.SqliteCodecs.given
import photography.domain.album.*
import photography.domain.layout.*
import photography.ports.album.AlbumCompositionRepository
import photography.ports.album.AlbumCompositionRepository.CompositionResult
import photography.ports.album.AlbumCompositionRepository.Failure
import photography.ports.album.AlbumCompositionRepository.Located
import photography.ports.album.AlbumCompositionRepository.Member
import photography.ports.album.AlbumCompositionRepository.OpeningResult
import photography.ports.album.AlbumCompositionRepository.SpreadResult

import java.util.UUID

object SqliteAlbumCompositionRepository:
  def make(using Logger[ConnectionIO]): AlbumCompositionRepository[ConnectionIO] & AlbumCompositionRepository.MembershipReader[ConnectionIO] =
    new LiveSqliteAlbumCompositionRepository(FunctionK.id[ConnectionIO])

  def makeMembershipReader[F[_]: Async: Logger](transactor: Transactor[F]): AlbumCompositionRepository.MembershipReader[F] =
    val resolve = new FunctionK[ConnectionIO, F]:
      override def apply[A](query: ConnectionIO[A]): F[A] =
        query.transact(transactor)
    new LiveSqliteAlbumCompositionRepository(resolve)

  final private class LiveSqliteAlbumCompositionRepository[F[_]: MonadThrow: Logger](resolve: FunctionK[ConnectionIO, F])
      extends AlbumCompositionRepository[F] with AlbumCompositionRepository.MembershipReader[F]:
    override def readComposition(album: AlbumId): F[CompositionResult] =
      val read = hasSavedAlbum(album).flatMap:
        case false => (CompositionResult.AlbumNotFound: CompositionResult).pure[ConnectionIO]
        case true  => loadMembership(album).map[CompositionResult](CompositionResult.Found(_))
      resolve(read).handleErrorWith: error =>
        Logger[F].error(error)("SQLite composition read failed").as(CompositionResult.Failed(Failure.Unavailable))

    override def readOpening(album: AlbumId, maybeChapter: Option[ChapterId]): F[OpeningResult] =
      val read = hasSavedAlbum(album).flatMap:
        case false => OpeningResult.AlbumNotFound.pure[ConnectionIO]
        case true  => maybeChapter match
            case None          => loadOpeningMember(album).map(member => OpeningResult.Found(member.id))
            case Some(chapter) =>
              sql"""SELECT s.id FROM chapter c LEFT JOIN spread s ON s.chapter_id = c.id AND s.kind = 'chapter_start' AND s.position = 0
                WHERE c.id = ${chapter.value} AND c.album_id = ${album.value}""".query[Option[UUID]].option.flatMap:
                case None           => OpeningResult.ChapterNotFound.pure[ConnectionIO]
                case Some(Some(id)) => OpeningResult.Found(SpreadId(id)).pure[ConnectionIO]
                case Some(None)     => new IllegalArgumentException("Missing chapter opening").raiseError[ConnectionIO, OpeningResult]
      resolve(read).handleErrorWith(error => Logger[F].error(error)("SQLite opening read failed").as(OpeningResult.Failed(Failure.Unavailable)))

    private def loadMembership(album: AlbumId) =
      for
        opening  <- loadOpeningMember(album)
        chapters <- sql"SELECT id FROM chapter WHERE album_id = ${album.value} ORDER BY position".query[UUID].to[Vector]
        members  <- chapters.traverse(id => loadChapterMembers(album, ChapterId(id)))
      yield NonEmptyList(opening, tail = members.flatten.toList)

    private def loadOpeningMember(album: AlbumId) =
      sql"SELECT id, kind, position FROM spread WHERE album_id = ${album.value}".query[(UUID, String, Int)].to[List].flatMap:
        case (id, "album_start", 0) :: Nil => Member(SpreadId(id), maybeChapter = None).pure[ConnectionIO]
        case _                             => new IllegalArgumentException("Album must have exactly one opening").raiseError[ConnectionIO, Member]

    private def loadChapterMembers(album: AlbumId, chapter: ChapterId) =
      loadChapterOrder(album, chapter).flatMap:
        // $COVERAGE-OFF$
        case Nil => new IllegalArgumentException("Missing chapter composition").raiseError[ConnectionIO, Vector[Member]]
        // $COVERAGE-ON$
        case order => order.toVector.map(id => Member(id, maybeChapter = chapter.some)).pure[ConnectionIO]

    override def hasAlbum(album: AlbumId): F[Boolean] = resolve(hasSavedAlbum(album))

    private def hasSavedAlbum(album: AlbumId) =
      sql"SELECT EXISTS(SELECT 1 FROM album WHERE id = ${album.value})".query[Boolean].unique

    override def countInteriorSpreads(album: AlbumId): F[Int] =
      resolve(SqliteAlbumQueries.selectInteriorSpreadCount(album).query[Int].unique)

    override def findSpread(album: AlbumId, spread: SpreadId): F[SpreadResult] =
      val scope =
        sql"s.id = ${spread.value} AND (s.album_id = ${album.value} OR s.chapter_id IN (SELECT id FROM chapter WHERE album_id = ${album.value}))"
      resolve(loadRows(scope).flatMap(_.traverse(locateSpread)).map(_.headOption.fold[SpreadResult](SpreadResult.NotFound)(SpreadResult.Found(_))))

    override def findChapterOrder(album: AlbumId, chapter: ChapterId): F[List[SpreadId]] =
      resolve(loadChapterOrder(album, chapter))

    private def loadChapterOrder(album: AlbumId, chapter: ChapterId) =
      val select = sql"""SELECT s.id, s.kind, s.position FROM chapter c LEFT JOIN spread s ON c.id = s.chapter_id
                        WHERE c.album_id = ${album.value} AND c.id = ${chapter.value} ORDER BY s.position"""
      select.query[(Option[UUID], Option[String], Option[Int])].to[List].flatMap(rows => decodeOrder(rows = rows).liftTo[ConnectionIO])

    private def decodeOrder(rows: List[(Option[UUID], Option[String], Option[Int])]) = rows match
      case Nil                                                       => List.empty[SpreadId].asRight[IllegalArgumentException]
      case (Some(opening), Some("chapter_start"), Some(0)) :: photos =>
        photos.zipWithIndex.traverse:
          case ((Some(id), Some("photos_only"), Some(position)), index) if position === index + 1 => SpreadId(id).asRight[IllegalArgumentException]
          case _ => new IllegalArgumentException("Invalid chapter order").asLeft[SpreadId]
        .map(ids => SpreadId(opening) :: ids)
      case _ => new IllegalArgumentException("Chapter must begin with its opening").asLeft[List[SpreadId]]

    private def locateSpread(row: SpreadRow) =
      val missingChapter = new IllegalArgumentException("Missing chapter")
      loadSpread(row).flatMap:
        case value: Spread.AlbumStart   => (Located.AlbumOpening(value): Located).pure[ConnectionIO]
        case value: Spread.ChapterStart =>
          row.maybeChapter.toRight(missingChapter).liftTo[ConnectionIO].map(id => Located.ChapterOpening(ChapterId(id), value): Located)
        case value: Spread.PhotosOnly =>
          row.maybeChapter.toRight(missingChapter).liftTo[ConnectionIO].map(id => Located.Photo(ChapterId(id), value): Located)

    private def loadRows(owner: Fragment) =
      val select =
        sql"""SELECT s.id, s.template_id, s.kind, s.album_id, s.chapter_id, s.position, t.kind
                      FROM spread s
                      LEFT JOIN spread_template t ON t.id = s.template_id
                      WHERE """ ++ owner ++ sql"ORDER BY s.position"
      select.query[(UUID, UUID, String, Option[UUID], Option[UUID], Int, Option[String])].to[List]

    private def loadSpread(row: SpreadRow) =
      val id             = row.id
      val template       = row.template
      val selectExpected = sql"SELECT kind, x, y, width, height FROM spread_template_slot WHERE template_id = $template ORDER BY id"
      val selectStored   = sql"""SELECT id, 'photo', x, y, width, height FROM spread_photo_slot WHERE spread_id = $id
                            UNION ALL SELECT id, 'text', x, y, width, height FROM spread_text_slot WHERE spread_id = $id"""
      for
        expectedSlots <- selectExpected.query[(String, SlotBox)].to[List]
        storedSlots   <- selectStored.query[(UUID, String, SlotBox)].to[List]
        ordered       <- orderSlots(expected = expectedSlots, stored = storedSlots).leftMap(new IllegalArgumentException(_)).liftTo[ConnectionIO]
        slots         <- ordered.traverse(loadSlot)
        placements    <- loadPlacements(id)
        spread        <- decodeSpread(row, slots = slots.toVector, placements = placements).leftMap(IllegalArgumentException(_)).liftTo[ConnectionIO]
      yield spread

    private def orderSlots(expected: List[(String, SlotBox)], stored: List[SlotRow]) =
      val duplicateIdentities = "Duplicate spread slot identities"
      val slotMatchResult     = expected.traverse { case (kind, box) =>
        stored.find { slot =>
          val storedBox = slot.box
          kind === slot.kind && (box.x: Double, box.y: Double, box.width: Double, box.height: Double) ===
            (storedBox.x: Double, storedBox.y: Double, storedBox.width: Double, storedBox.height: Double)
        }.toRight("Missing required spread slot")
      }
      for
        _     <- Either.cond(expected.nonEmpty && expected.size === stored.size, right = (), "Wrong spread slot count")
        _     <- Either.cond(stored.map(_.id).distinct.size === stored.size, right = (), duplicateIdentities)
        slots <- slotMatchResult
      yield slots

    private def loadSlot(row: SlotRow) =
      val id  = row.id
      val box = row.box
      row.kind match
        case "photo" =>
          sql"SELECT edge FROM spread_photo_slot_bleed WHERE slot_id = $id".query[SpreadEdge].to[List]
            .map(edges => SpreadSlot.Photo(PhotoSpreadSlotId(id), box, bleed = edges.toSet): SpreadSlot)
        case "text" => (SpreadSlot.Text(TextSpreadSlotId(id), box): SpreadSlot).pure[ConnectionIO]
        // $COVERAGE-OFF$
        case other => new IllegalArgumentException(s"Unknown slot kind $other").raiseError[ConnectionIO, SpreadSlot]
        // $COVERAGE-ON$

    private def decodeSpread(row: SpreadRow, slots: Vector[SpreadSlot], placements: Vector[SpreadPlacement]) =
      val (id, template, kind, maybeAlbum, maybeChapter, position, maybeTemplateKind) = row

      val photos     = slots.collect { case photo: SpreadSlot.Photo => photo }
      val texts      = slots.collect { case text: SpreadSlot.Text => text }
      val spreadId   = SpreadId(id)
      val templateId = SpreadTemplateId(template)
      (kind, maybeTemplateKind, maybeAlbum, maybeChapter, texts) match
        case ("album_start", Some("album_start"), Some(_), None, Vector(text)) if position === 0 =>
          (Spread.AlbumStart(spreadId, templateId, photoSlots = photos, textSlot = text, placements = placements): Spread).asRight[String]
        case ("chapter_start", Some("chapter_start"), None, Some(_), Vector(text)) if position === 0 =>
          (Spread.ChapterStart(spreadId, templateId, photoSlots = photos, textSlot = text, placements = placements): Spread).asRight[String]
        case ("photos_only", Some("photos_only"), None, Some(_), Vector()) if position > 0 =>
          NonEmptyList.fromList(photos.toList).toRight("Photo spread must have photo slots")
            .map(nonEmpty => Spread.PhotosOnly(spreadId, templateId, photoSlots = nonEmpty, placements = placements): Spread)
        case _ => s"Invalid spread shape for $id".asLeft[Spread]

    private def loadPlacements(spreadId: UUID) =
      sql"""SELECT p.id, p.spread_photo_slot_id, p.photo_id, p.shift_x, p.shift_y, p.mirrored, p.zoom, p.caption_corner
          FROM placement p JOIN spread_photo_slot s ON s.id = p.spread_photo_slot_id
          WHERE s.spread_id = $spreadId ORDER BY p.id""".query[PlacementRow].to[Vector].map:
        _.map { case (id, slot, photo, x, y, mirrored, zoom, corner) =>
          val transform = PhotoTransform(Shift(x = x, y = y), mirrored = mirrored, zoom = zoom)
          SpreadPlacement(SpreadPlacementId(id), PhotoSpreadSlotId(slot), PhotoId(photo), transform, corner)
        }

  private type SpreadRow = (
      id: UUID,
      template: UUID,
      kind: String,
      maybeAlbum: Option[UUID],
      maybeChapter: Option[UUID],
      position: Int,
      maybeTemplateKind: Option[String]
  )
  private type SlotRow      = (id: UUID, kind: String, box: SlotBox)
  private type PlacementRow = (UUID, UUID, UUID, InDesignPoints, InDesignPoints, Boolean, Zoom, CaptionCorner)
