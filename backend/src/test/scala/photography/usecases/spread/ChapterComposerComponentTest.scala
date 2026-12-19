package photography.usecases.spread
import cats.data.NonEmptyList
import cats.effect.std.Queue
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.capabilities.{IdGenerator, Transaction}
import photography.domain.album.*
import photography.domain.layout.*
import photography.ports.album.AlbumCompositionRepository
import photography.ports.album.AlbumCompositionRepository.{Located, SpreadResult}
import photography.ports.spread.SpreadTemplateRepository.FindTemplateResult
import photography.ports.spread.{SpreadRepository, SpreadTemplateRepository}
import photography.usecases.spread.ChapterComposer.*

import java.util.UUID

final class ChapterComposerComponentTest extends CatsEffectSuite:
  private given logger: Logger[IO] = Slf4jLogger.getLogger[IO]

  test("should insert the default layout after the target spread and return its identity"):
    val album   = AlbumId(new UUID(0L, 1L))
    val chapter = ChapterId(new UUID(0L, 20L))
    val opening = SpreadId(new UUID(0L, 30L))
    val next    = SpreadId(new UUID(0L, 41L))
    val boxes   = NonEmptyList.of(SlotBox(x = 0.0, y = 0.0, width = 50.0, height = 100.0), SlotBox(x = 50.0, y = 0.0, width = 50.0, height = 100.0))
    val layout  = SpreadTemplate.PhotosOnly(defaultLayout, name = "4 x (L/L)", photoSlots = boxes)

    val targetSlot = SpreadSlot.Photo(PhotoSpreadSlotId(new UUID(0L, 4000L)), boxes.head, bleed = Set.empty[SpreadEdge])
    val target     =
      Spread.PhotosOnly(SpreadId(new UUID(0L, 40L)), defaultLayout, NonEmptyList.one(targetSlot), placements = Vector.empty[SpreadPlacement])
    val freshSlots = NonEmptyList.of(
      SpreadSlot.Photo(PhotoSpreadSlotId(new UUID(0L, 1001L)), boxes.head, bleed = Set.empty[SpreadEdge]),
      SpreadSlot.Photo(PhotoSpreadSlotId(new UUID(0L, 1002L)), boxes.last, bleed = Set.empty[SpreadEdge])
    )

    val inserted = Spread.PhotosOnly(SpreadId(new UUID(0L, 1000L)), defaultLayout, freshSlots, placements = Vector.empty[SpreadPlacement])
    val ids      = inserted.id.value +: freshSlots.toList.map(_.id.value)

    val refs        = Refs()
    val templates   = Map(defaultLayout -> FindTemplateResult.Found(layout))
    val spreads     = Map(target.id -> SpreadResult.Found(Located.Photo(chapter, target)).pure[IO])
    val orders      = Map(chapter -> List(opening, target.id, next).pure[IO])
    val composition = CompositionReplies(spreads, orders, interiorCounts = Map(album -> (InteriorSpreadCapacity.maximum - 1)))
    val build       = (generatedId: IO[UUID]) => buildComposer(refs, templates, composition)(using idsFrom(generatedId))

    for
      generatedId <- scripted(ids)
      composer    <- build(generatedId)
      result      <- composer.add(album, chapter, after = target.id)
      inserts     <- refs.inserts.get
      orders      <- refs.orders.get
    yield
      assertEquals(result, AddResult.Added(inserted.id))
      assertEquals(inserts, Vector((chapter = chapter, spread = inserted)))
      assertEquals(orders, Vector((chapter = chapter, order = NonEmptyList.of(opening, target.id, inserted.id, next))))

  test(s"should reject adding after the album opening or beyond ${InteriorSpreadCapacity.maximum} interior spreads without writing"):
    val refs = Refs()
    val full = savedComposition.copy(interiorCounts = Map(album -> InteriorSpreadCapacity.maximum))

    for
      opening  <- buildComposer(refs, defaultTemplate, savedComposition).flatMap(_.add(album, chapter, after = albumOpening.id))
      capacity <- buildComposer(refs, defaultTemplate, full).flatMap(_.add(album, chapter, after = chapterOpening.id))
      inserts  <- refs.inserts.get
      orders   <- refs.orders.get
    yield
      assertEquals(opening, AddResult.Rejected(Conflict.AddTarget))
      assertEquals(capacity, AddResult.Rejected(Conflict.AtCapacity))
      assertEquals(inserts, Vector.empty[(ChapterId, Spread.PhotosOnly)])
      assertEquals(orders, Vector.empty[(ChapterId, NonEmptyList[SpreadId])])

  test("should report unknown album, chapter, or foreign and unknown spread targets when adding"):
    val refs           = Refs()
    val unknownChapter = ChapterId(buildUuid(index = 999L))
    val unknownSpread  = SpreadId(buildUuid(index = 999L))
    val albumless      = CompositionReplies(Map(chapterOpening.id -> SpreadResult.AlbumNotFound.pure[IO]))
    val spreadless     = CompositionReplies(Map(unknownSpread -> SpreadResult.SpreadNotFound.pure[IO]))
    val chapterless    = CompositionReplies(savedSpreads, chapterOrders = Map(unknownChapter -> List.empty[SpreadId].pure[IO]))

    for
      missingAlbum   <- buildComposer(refs, defaultTemplate, albumless).flatMap(_.add(album, chapter, after = chapterOpening.id))
      missingChapter <- buildComposer(refs, defaultTemplate, chapterless).flatMap(_.add(album, unknownChapter, after = chapterOpening.id))
      missingSpread  <- buildComposer(refs, defaultTemplate, spreadless).flatMap(_.add(album, chapter, after = unknownSpread))
      foreignSpread  <- buildComposer(refs, defaultTemplate, savedComposition).flatMap(_.add(album, chapter, after = foreign.id))
    yield
      assertEquals(missingAlbum, AddResult.AlbumNotFound)
      assertEquals(missingChapter, AddResult.ChapterNotFound)
      assertEquals(missingSpread, AddResult.SpreadNotFound)
      assertEquals(foreignSpread, AddResult.SpreadNotFound)

  test("should fail adding when the default layout is unavailable or has the wrong context"):
    val refs          = Refs()
    val wrongKind     = FindTemplateResult.Found(SpreadTemplate.ChapterStart(chapterLayout, name = "Text", photoSlots = Vector(box), textSlot = box))
    val missingLayout = buildComposer(refs, templates = Map(defaultLayout -> FindTemplateResult.NotFound))
    val wrongLayout   = buildComposer(refs, templates = Map(defaultLayout -> wrongKind))

    for
      unavailable <- missingLayout.flatMap(_.add(album, chapter, after = chapterOpening.id))
      wrong       <- wrongLayout.flatMap(_.add(album, chapter, after = chapterOpening.id))
    yield
      assertEquals(unavailable, AddResult.Failed)
      assertEquals(wrong, AddResult.Failed)

  test("should delete an unoccupied photo spread and renumber the remaining chapter spreads"):
    val refs = Refs()

    for
      composer <- buildComposer(refs, composition = savedComposition)
      result   <- composer.delete(album, first.id, confirmPlacements = false)
      removed  <- refs.removals.get
      orders   <- refs.orders.get
    yield
      assertEquals(result, DeleteResult.Deleted)
      assertEquals(removed, Vector(first.id))
      assertEquals(orders, Vector((chapter, NonEmptyList.of(chapterOpening.id, second.id))))

  test("should warn with the placement count and delete nothing until an occupied delete is confirmed"):
    val refs                             = Refs()
    def deleteOccupied(confirm: Boolean) =
      buildComposer(refs, composition = CompositionReplies(Map(first.id -> found(firstOccupied)), chapterOrders = savedOrders))
        .flatMap(_.delete(album, first.id, confirmPlacements = confirm))

    for
      unconfirmed   <- deleteOccupied(confirm = false)
      removedBefore <- refs.removals.get
      confirmed     <- deleteOccupied(confirm = true)
      removed       <- refs.removals.get
    yield
      assertEquals(unconfirmed, DeleteResult.Occupied(2))
      assertEquals(removedBefore, Vector.empty[SpreadId])
      assertEquals(confirmed, DeleteResult.Deleted)
      assertEquals(removed, Vector(first.id))

  test("should reject deleting either opening and report unknown albums and spreads when deleting"):
    val refs          = Refs()
    val unknownSpread = SpreadId(buildUuid(index = 999L))
    val missingAlbum  = Map(first.id -> SpreadResult.AlbumNotFound.pure[IO])
    val spreads       = savedSpreads + (unknownSpread -> SpreadResult.SpreadNotFound.pure[IO])

    for
      composer             <- buildComposer(refs, composition = CompositionReplies(spreads))
      albumless            <- buildComposer(refs, composition = CompositionReplies(missingAlbum))
      chapterOpeningDelete <- composer.delete(album, chapterOpening.id, confirmPlacements = false)
      albumOpeningDelete   <- composer.delete(album, albumOpening.id, confirmPlacements = false)
      unknown              <- composer.delete(album, unknownSpread, confirmPlacements = false)
      absentAlbum          <- albumless.delete(album, first.id, confirmPlacements = false)
      removed              <- refs.removals.get
    yield
      assertEquals(chapterOpeningDelete, DeleteResult.RejectedOpening)
      assertEquals(albumOpeningDelete, DeleteResult.RejectedOpening)
      assertEquals(unknown, DeleteResult.SpreadNotFound)
      assertEquals(absentAlbum, DeleteResult.AlbumNotFound)
      assertEquals(removed, Vector.empty[SpreadId])

  test("should report album read and write failures as Failed"):
    val refs       = Refs()
    val failure    = new IllegalStateException("Spread store unavailable")
    val unreadable = buildComposer(refs, composition = CompositionReplies(Map(first.id -> failure.raiseError[IO, SpreadResult])))
    val unwritable = buildComposer(refs, composition = savedComposition, write = failure.raiseError[IO, Unit])

    for
      readFailed  <- unreadable.flatMap(_.delete(album, first.id, confirmPlacements = false))
      writeFailed <- unwritable.flatMap(_.delete(album, first.id, confirmPlacements = false))
      removed     <- refs.removals.get
    yield
      assertEquals(readFailed, DeleteResult.Failed)
      assertEquals(writeFailed, DeleteResult.Failed)
      assertEquals(removed, Vector(first.id))

  test("should replace the observed chapter order and reject stale intent without replaying it"):
    val refs     = Refs()
    val observed = NonEmptyList.of(chapterOpening.id, first.id, second.id)
    val proposed = NonEmptyList.of(chapterOpening.id, second.id, first.id)
    val orders   = Vector(observed.toList, proposed.toList)

    for
      orderRead <- scripted(orders)
      composer  <- buildComposer(refs, composition = CompositionReplies(chapterOrders = Map(chapter -> orderRead)))
      saved     <- composer.replaceChapterOrder(album, chapter, observed, proposed)
      stale     <- composer.replaceChapterOrder(album, chapter, observed, proposed)
      orders    <- refs.orders.get
    yield
      assertEquals(saved, ReplacementResult.Saved)
      assertEquals(stale, ReplacementResult.Stale)
      assertEquals(orders, Vector((chapter, proposed)))

  test("should preserve the opening and every observed spread exactly once before reading or writing"):
    val refs     = Refs()
    val observed = NonEmptyList.of(chapterOpening.id, first.id, second.id)
    val invalid  = Vector(
      NonEmptyList.of(first.id, chapterOpening.id, second.id),
      NonEmptyList.of(chapterOpening.id, first.id, first.id),
      NonEmptyList.of(chapterOpening.id, first.id),
      NonEmptyList.of(chapterOpening.id, first.id, foreign.id)
    )

    for
      composer <- buildComposer(refs)
      results  <- invalid.traverse(order => composer.replaceChapterOrder(album, chapter, observed, order))
      orders   <- refs.orders.get
    yield
      assertEquals(results, Vector.fill(invalid.size)(ReplacementResult.Invalid))
      assertEquals(orders, Vector.empty[(ChapterId, NonEmptyList[SpreadId])])

  test("should distinguish missing or unreadable composition from an unconfirmed order write"):
    val refs        = Refs()
    val observed    = NonEmptyList.of(chapterOpening.id, first.id, second.id)
    val proposed    = NonEmptyList.of(chapterOpening.id, second.id, first.id)
    val unavailable = new IllegalStateException("Database unavailable")
    val failedOrder = unavailable.raiseError[IO, List[SpreadId]]
    val observable  = CompositionReplies(chapterOrders = Map(chapter -> observed.toList.pure[IO]))
    val missing     = CompositionReplies(chapterOrders = Map(chapter -> List.empty[SpreadId].pure[IO]))

    for
      absent     <- buildComposer(refs, composition = missing).flatMap(_.replaceChapterOrder(album, chapter, observed, proposed))
      unreadable <- buildComposer(refs, composition = CompositionReplies(chapterOrders = Map(chapter -> failedOrder)))
      failed     <- unreadable.replaceChapterOrder(album, chapter, observed, proposed)
      before     <- refs.orders.get
      unwritable <- buildComposer(refs, composition = observable, write = unavailable.raiseError[IO, Unit])
      uncertain  <- unwritable.replaceChapterOrder(album, chapter, observed, proposed)
      after      <- refs.orders.get
    yield
      assertEquals(absent, ReplacementResult.NotFound)
      assertEquals(failed, ReplacementResult.Failed)
      assertEquals(before, Vector.empty[(ChapterId, NonEmptyList[SpreadId])])
      assertEquals(uncertain, ReplacementResult.Uncertain)
      assertEquals(after, Vector((chapter, proposed)))

  private lazy val defaultLayout = SpreadTemplateId(buildUuid(index = 113))
  private lazy val box           = SlotBox(x = 0.0, y = 0.0, width = 50.0, height = 100.0)
  private lazy val wideBox       = SlotBox(x = 50.0, y = 0.0, width = 50.0, height = 100.0)
  private lazy val chapterLayout = SpreadTemplateId(buildUuid(index = 5))
  private lazy val albumLayout   = SpreadTemplateId(buildUuid(index = 1))

  private lazy val defaultTemplate =
    Map(defaultLayout -> FindTemplateResult.Found(SpreadTemplate.PhotosOnly(defaultLayout, name = "4 x (L/L)", NonEmptyList.of(box, wideBox))))

  private lazy val album   = AlbumId(buildUuid(index = 1L))
  private lazy val chapter = ChapterId(buildUuid(index = 20L))

  private lazy val albumOpening = Spread.AlbumStart(
    SpreadId(buildUuid(index = 2L)),
    albumLayout,
    photoSlots = Vector.empty[SpreadSlot.Photo],
    textSlot = SpreadSlot.Text(TextSpreadSlotId(buildUuid(index = 3L)), wideBox),
    placements = Vector.empty[SpreadPlacement]
  )

  private lazy val chapterOpening = Spread.ChapterStart(
    SpreadId(buildUuid(index = 30L)),
    chapterLayout,
    photoSlots = Vector(buildPhotoSlot(index = 32L, box)),
    textSlot = SpreadSlot.Text(TextSpreadSlotId(buildUuid(index = 31L)), box),
    placements = Vector.empty[SpreadPlacement]
  )

  private lazy val first   = buildPhotoSpread(index = 40L, placements = Vector.empty[SpreadPlacement])
  private lazy val second  = buildPhotoSpread(index = 41L, placements = Vector.empty[SpreadPlacement])
  private lazy val foreign = buildPhotoSpread(index = 90L, placements = Vector.empty[SpreadPlacement])

  private lazy val firstOccupied           = first.copy(placements = firstOccupiedPlacements)
  private lazy val firstOccupiedPlacements = first.photoSlots.toList.toVector.zipWithIndex.map { case (slot, position) =>
    val transform = PhotoTransform(Shift(x = 3.0, y = 4.0), mirrored = true, zoom = 2.0)
    SpreadPlacement(SpreadPlacementId(buildUuid(70L + position)), slot.id, PhotoId(buildUuid(570L + position)), transform, CaptionCorner.TopRight)
  }

  private lazy val savedSpreads = Map[SpreadId, IO[SpreadResult]](
    albumOpening.id   -> SpreadResult.Found(Located.AlbumOpening(albumOpening)).pure[IO],
    chapterOpening.id -> SpreadResult.Found(Located.ChapterOpening(chapter, chapterOpening)).pure[IO],
    first.id          -> found(first),
    second.id         -> found(second),
    foreign.id        -> SpreadResult.Found(Located.Photo(ChapterId(buildUuid(index = 50L)), foreign)).pure[IO]
  )

  private lazy val savedOrders      = Map(chapter -> List(chapterOpening.id, first.id, second.id).pure[IO])
  private lazy val savedComposition = CompositionReplies(savedSpreads, savedOrders)

  private given IdGenerator[IO] = IdGenerator.make[IO]

  private def found(spread: Spread.PhotosOnly): IO[SpreadResult] = SpreadResult.Found(Located.Photo(chapter, spread)).pure[IO]

  private def buildPhotoSlot(index: Long, slotBox: SlotBox) =
    SpreadSlot.Photo(PhotoSpreadSlotId(buildUuid(index)), slotBox, bleed = Set.empty[SpreadEdge])

  private def buildPhotoSpread(index: Long, placements: Vector[SpreadPlacement]) =
    val slots = NonEmptyList.of(box, wideBox).zipWithIndex.map { case (slotBox, position) =>
      buildPhotoSlot(index = index * 100L + position.toLong, slotBox)
    }
    Spread.PhotosOnly(SpreadId(buildUuid(index)), defaultLayout, photoSlots = slots, placements = placements)

  private def scripted[A](replies: Seq[A]): IO[IO[A]] =
    Queue.unbounded[IO, A].flatTap(queue => replies.traverse_(queue.offer)).map: queue =>
      queue.tryTake.flatMap(_.liftTo[IO](new AssertionError("Unscripted reply")))

  private def idsFrom(next: IO[UUID]): IdGenerator[IO] = new IdGenerator[IO]:
    override def generateId: IO[UUID] = next

  private def buildUuid(index: Long) = new UUID(0L, index)

  final private case class Refs():
    val inserts: Ref[IO, Vector[(chapter: ChapterId, spread: Spread.PhotosOnly)]]    = Ref.unsafe(Vector.empty)
    val orders: Ref[IO, Vector[(chapter: ChapterId, order: NonEmptyList[SpreadId])]] = Ref.unsafe(Vector.empty)
    val removals: Ref[IO, Vector[SpreadId]]                                          = Ref.unsafe(Vector.empty)

  final private case class CompositionReplies(
      spreads: Map[SpreadId, IO[SpreadResult]] = Map.empty,
      chapterOrders: Map[ChapterId, IO[List[SpreadId]]] = Map.empty,
      interiorCounts: Map[AlbumId, Int] = Map.empty
  )

  private def buildComposer(
      refs: Refs,
      templates: Map[SpreadTemplateId, FindTemplateResult] = Map.empty,
      composition: CompositionReplies = CompositionReplies(),
      write: IO[Unit] = IO.unit
  )(using IdGenerator[IO]) =
    val layouts = new SpreadTemplateRepository.TemplateFinder[IO]:
      override def findTemplate(id: SpreadTemplateId): IO[FindTemplateResult] =
        templates.getOrElse(id, fail(s"Unexpected template $id")).pure[IO]

    val stored = new AlbumCompositionRepository[IO]:
      override def countInteriorSpreads(owner: AlbumId): IO[Int] =
        composition.interiorCounts.getOrElse(owner, fail(s"Unexpected count for $owner")).pure[IO]
      override def findChapterOrder(owner: AlbumId, id: ChapterId): IO[List[SpreadId]] =
        composition.chapterOrders.getOrElse(id, fail(s"Unexpected order for $id"))
      override def findSpread(owner: AlbumId, id: SpreadId): IO[SpreadResult] = composition.spreads.getOrElse(id, fail(s"Unexpected spread $id"))

    val writes = new SpreadRepository.ChapterCompositionWriter[IO]:
      override def insert(chapterId: ChapterId, spread: Spread.PhotosOnly): IO[Unit] =
        val request = (chapter = chapterId, spread = spread)
        refs.inserts.update(_ :+ request)
      override def reorder(chapterId: ChapterId, order: NonEmptyList[SpreadId]): IO[Unit] =
        val request = (chapter = chapterId, order = order)
        refs.orders.update(_ :+ request) >> write
      override def remove(spread: SpreadId): IO[Unit] = refs.removals.update(_ :+ spread) >> write

    given transaction: Transaction[IO, IO] with
      override def run[A](program: IO[A]): IO[A]     = program
      override def resolve[A](program: IO[A]): IO[A] = program

    ChapterComposer.make(layouts, stored, writes, defaultLayout).pure[IO]
