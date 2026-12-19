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
import photography.ports.photo.PhotoPlacementRepository
import photography.ports.photo.PhotoPlacementRepository.InspectResult
import photography.ports.spread.SpreadTemplateRepository.FindTemplateResult
import photography.ports.spread.{SpreadRepository, SpreadTemplateRepository}
import photography.usecases.spread.SpreadManager.*

import java.util.UUID

final class SpreadManagerComponentTest extends CatsEffectSuite:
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
    val inserted    = Spread.PhotosOnly(SpreadId(new UUID(0L, 1000L)), defaultLayout, freshSlots, placements = Vector.empty[SpreadPlacement])
    val ids         = inserted.id.value +: freshSlots.toList.map(_.id.value)
    val refs        = Refs()
    val templates   = Map(defaultLayout -> FindTemplateResult.Found(layout))
    val spreads     = Map(target.id -> SpreadResult.Found(Located.Photo(chapter, target)).pure[IO])
    val orders      = Map(chapter -> List(opening, target.id, next).pure[IO])
    val composition = CompositionReplies(spreads, orders, interiorCounts = Map(album -> 3))
    val build       = (generatedId: IO[UUID]) => buildManager(refs, templates, composition)(using idsFrom(generatedId))

    for
      generatedId <- scripted(ids)
      manager     <- build(generatedId)
      result      <- manager.add(album, chapter, after = target.id)
      inserts     <- refs.inserts.get
      orders      <- refs.orders.get
    yield
      assertEquals(result, AddResult.Added(inserted.id))
      assertEquals(inserts, Vector((chapter = chapter, spread = inserted)))
      assertEquals(orders, Vector((chapter = chapter, order = NonEmptyList.of(opening, target.id, inserted.id, next))))

  private lazy val defaultLayout  = SpreadTemplateId(buildUuid(index = 113))
  private lazy val box            = SlotBox(x = 0.0, y = 0.0, width = 50.0, height = 100.0)
  private lazy val wideBox        = SlotBox(x = 50.0, y = 0.0, width = 50.0, height = 100.0)
  private lazy val singleLayout   = SpreadTemplateId(buildUuid(index = 114))
  private lazy val chapterLayout  = SpreadTemplateId(buildUuid(index = 5))
  private lazy val altLayout      = SpreadTemplateId(buildUuid(index = 6))
  private lazy val albumLayout    = SpreadTemplateId(buildUuid(index = 1))
  private lazy val altAlbumLayout = SpreadTemplateId(buildUuid(index = 7))
  private lazy val catalog        = Vector[SpreadTemplate](
    SpreadTemplate.PhotosOnly(defaultLayout, name = "4 x (L/L)", photoSlots = NonEmptyList.of(box, wideBox)),
    SpreadTemplate.PhotosOnly(singleLayout, name = "L", photoSlots = NonEmptyList.one(box)),
    SpreadTemplate.ChapterStart(chapterLayout, name = "Text + 2 x P + (L/L)", photoSlots = Vector(box, wideBox), textSlot = box),
    SpreadTemplate.ChapterStart(altLayout, name = "Text", photoSlots = Vector(box), textSlot = wideBox),
    SpreadTemplate.AlbumStart(albumLayout, name = "2 x (L/L) + Text", photoSlots = Vector(box), textSlot = wideBox),
    SpreadTemplate.AlbumStart(altAlbumLayout, name = "Synopsis", photoSlots = Vector(box, wideBox), textSlot = box)
  ).map(template => template.id -> FindTemplateResult.Found(template)).toMap
  private lazy val album        = AlbumId(buildUuid(index = 1L))
  private lazy val chapter      = ChapterId(buildUuid(index = 20L))
  private lazy val otherChapter = ChapterId(buildUuid(index = 50L))
  private lazy val newId        = SpreadId(buildUuid(index = 1000L))
  private lazy val untouched    = PhotoTransform(Shift(x = 0.0, y = 0.0), mirrored = false, zoom = 1.0)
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
  private lazy val first     = buildPhotoSpread(index = 40L, placements = Vector.empty[SpreadPlacement])
  private lazy val second    = buildPhotoSpread(index = 41L, placements = Vector.empty[SpreadPlacement])
  private lazy val foreign   = buildPhotoSpread(index = 90L, placements = Vector.empty[SpreadPlacement])
  private lazy val occupants = Vector(
    buildPlacement(index = 70L, slot = PhotoSpreadSlotId(buildUuid(index = 4000L))),
    buildPlacement(index = 71L, slot = PhotoSpreadSlotId(buildUuid(index = 4001L)))
  )
  private lazy val firstOccupied = first.copy(placements = occupants)
  private lazy val savedSpreads  = Map[SpreadId, IO[SpreadResult]](
    albumOpening.id   -> SpreadResult.Found(Located.AlbumOpening(albumOpening)).pure[IO],
    chapterOpening.id -> SpreadResult.Found(Located.ChapterOpening(chapter, chapterOpening)).pure[IO],
    first.id          -> found(first),
    second.id         -> found(second),
    foreign.id        -> SpreadResult.Found(Located.Photo(otherChapter, foreign)).pure[IO]
  )
  private lazy val savedOrders      = Map(chapter -> List(chapterOpening.id, first.id, second.id).pure[IO])
  private lazy val savedComposition = CompositionReplies(savedSpreads, savedOrders)
  private lazy val unplaced         = InspectResult.Found(inCollection = true, placed = false).pure[IO]

  test("should reject adding after the album opening without changing the album"):
    val refs = Refs()

    for
      manager <- buildManager(refs, catalog, savedComposition)
      result  <- manager.add(album, chapter, after = albumOpening.id)
      inserts <- refs.inserts.get
      orders  <- refs.orders.get
    yield
      assertEquals(result, AddResult.Rejected(Conflict.AddTarget))
      assertEquals(inserts, Vector.empty[(ChapterId, Spread.PhotosOnly)])
      assertEquals(orders, Vector.empty[(ChapterId, NonEmptyList[SpreadId])])

  test(s"should enforce the ${InteriorSpreadCapacity.maximum} interior spread capacity"):
    val slots    = NonEmptyList.of(buildPhotoSlot(index = 1001L, box), buildPhotoSlot(index = 1002L, wideBox))
    val inserted = Spread.PhotosOnly(newId, defaultLayout, photoSlots = slots, placements = Vector.empty[SpreadPlacement])
    val ids      = inserted.id.value +: inserted.photoSlots.toList.map(_.id.value)
    val order    = NonEmptyList.of(chapterOpening.id, newId, first.id, second.id)
    val cases    = Vector(
      (count = 65, result = AddResult.Rejected(Conflict.AtCapacity), insert = none[Spread.PhotosOnly]),
      (count = 64, result = AddResult.Added(newId), insert = inserted.some)
    )
    cases.traverse_ { case (count, expected, maybeInserted) =>
      val refs        = Refs()
      val composition = savedComposition.copy(interiorCounts = Map(album -> count))

      for
        generatedId <- scripted(ids)
        manager     <- buildManager(refs, catalog, composition)(using idsFrom(generatedId))
        result      <- manager.add(album, chapter, after = chapterOpening.id)
        inserts     <- refs.inserts.get
        orders      <- refs.orders.get
      yield
        assertEquals(result, expected)
        assertEquals(inserts.toList, maybeInserted.toList.map(spread => (chapter = chapter, spread = spread)))
        assertEquals(orders.toList, maybeInserted.toList.map(_ => (chapter = chapter, order = order)))
    }

  test("should report unknown album, chapter, or foreign and unknown spread targets when adding"):
    val refs           = Refs()
    val unknownChapter = ChapterId(buildUuid(index = 999L))
    val unknownSpread  = SpreadId(buildUuid(index = 999L))
    val albumless      = CompositionReplies(Map(chapterOpening.id -> SpreadResult.AlbumNotFound.pure[IO]))
    val spreadless     = CompositionReplies(Map(unknownSpread -> SpreadResult.SpreadNotFound.pure[IO]))
    val chapterless    = CompositionReplies(savedSpreads, chapterOrders = Map(unknownChapter -> List.empty[SpreadId].pure[IO]))

    for
      missingAlbum   <- buildManager(refs, catalog, albumless).flatMap(_.add(album, chapter, after = chapterOpening.id))
      missingChapter <- buildManager(refs, catalog, chapterless).flatMap(_.add(album, unknownChapter, after = chapterOpening.id))
      missingSpread  <- buildManager(refs, catalog, spreadless).flatMap(_.add(album, chapter, after = unknownSpread))
      foreignSpread  <- buildManager(refs, catalog, savedComposition).flatMap(_.add(album, chapter, after = foreign.id))
    yield
      assertEquals(missingAlbum, AddResult.AlbumNotFound)
      assertEquals(missingChapter, AddResult.ChapterNotFound)
      assertEquals(missingSpread, AddResult.SpreadNotFound)
      assertEquals(foreignSpread, AddResult.SpreadNotFound)

  test("should fail adding when the default layout is unavailable or has the wrong context"):
    val refs          = Refs()
    val wrongKind     = FindTemplateResult.Found(SpreadTemplate.ChapterStart(chapterLayout, name = "Text", photoSlots = Vector(box), textSlot = box))
    val missingLayout = buildManager(refs, templates = Map(defaultLayout -> FindTemplateResult.NotFound))
    val wrongLayout   = buildManager(refs, templates = Map(defaultLayout -> wrongKind))

    for
      unavailable <- missingLayout.flatMap(_.add(album, chapter, after = chapterOpening.id))
      wrong       <- wrongLayout.flatMap(_.add(album, chapter, after = chapterOpening.id))
    yield
      assertEquals(unavailable, AddResult.Failed)
      assertEquals(wrong, AddResult.Failed)

  test("should change every caption corner without changing placement identity, photo, crop or transform"):
    CaptionCorner.values.toVector.traverse_ { corner =>
      val refs               = Refs()
      val selected           = firstOccupied.placements.headOption.getOrElse(fail("Expected occupied spread"))
      val expectedPlacements = firstOccupied.placements.map { value =>
        if value.id.value === selected.id.value then value.copy(captionCorner = corner) else value
      }
      val expected = firstOccupied.copy(placements = expectedPlacements)

      for
        manager      <- buildManager(refs, composition = CompositionReplies(Map(first.id -> found(firstOccupied))))
        result       <- manager.editPlacements(album, first.id, Edit.SetCaptionCorner(selected.id, corner))
        replacements <- refs.placementWrites.get
        layouts      <- refs.replacements.get
      yield
        assertEquals(result, PlacementResult.Saved(expected))
        assertEquals(replacements, Vector(first.id -> expected.placements))
        assertEquals(layouts, Vector.empty[Spread])
    }

  test("should change an unoccupied photo spread to a same-context layout with fresh slots"):
    val refs = Refs()

    for
      manager      <- buildManager(refs, catalog, CompositionReplies(savedSpreads))
      result       <- manager.changeTemplate(album, first.id, singleLayout, confirmPlacements = false)
      replacements <- refs.replacements.get
    yield
      assertEquals(result, ChangeTemplateResult.Changed(first.id, singleLayout))
      replacements match
        case Vector(replaced: Spread.PhotosOnly) =>
          assertEquals(replaced.template, singleLayout)
          assertEquals(replaced.photoSlots.map(_.box).toList, List(box))
          assertEquals(replaced.placements, Vector.empty[SpreadPlacement])
          assert(!replaced.photoSlots.toList.exists(slot => first.photoSlots.toList.exists(_.id.value === slot.id.value)))
        case other => fail(s"Expected one replaced photo spread, obtained $other")

  test("should warn with the placement count and change nothing until an occupied template change is confirmed"):
    val refs = Refs()

    for
      manager  <- buildManager(refs, catalog, CompositionReplies(Map(first.id -> found(firstOccupied))))
      result   <- manager.changeTemplate(album, first.id, singleLayout, confirmPlacements = false)
      replaced <- refs.replacements.get
    yield
      assertEquals(result, ChangeTemplateResult.Occupied(2))
      assertEquals(replaced, Vector.empty[Spread])

  test("should keep placements matched by photo-slot order, reset their transforms and release unmatched photos"):
    val refs = Refs()

    for
      manager  <- buildManager(refs, catalog, CompositionReplies(Map(first.id -> found(firstOccupied))))
      result   <- manager.changeTemplate(album, first.id, singleLayout, confirmPlacements = true)
      replaced <- refs.replacements.get
    yield
      assertEquals(result, ChangeTemplateResult.Changed(first.id, singleLayout))
      replaced match
        case Vector(replacement: Spread.PhotosOnly) =>
          val retained = replacement.placements.map(placed => (placed.id, placed.photo, placed.captionCorner, placed.transform))
          assertEquals(retained, Vector((SpreadPlacementId(buildUuid(70L)), PhotoId(buildUuid(570L)), CaptionCorner.TopRight, untouched)))
          assertEquals(replacement.placements.map(_.slot).toList, replacement.photoSlots.map(_.id).toList)
        case other => fail(s"Expected one replaced photo spread, obtained $other")

  test("should reject a template from another spread context without changing the spread"):
    Vector(
      first.id          -> chapterLayout,
      first.id          -> albumLayout,
      chapterOpening.id -> singleLayout,
      chapterOpening.id -> albumLayout,
      albumOpening.id   -> singleLayout,
      albumOpening.id   -> chapterLayout
    ).traverse_ { case (spread, template) =>
      val refs = Refs()

      for
        manager  <- buildManager(refs, catalog, CompositionReplies(savedSpreads))
        result   <- manager.changeTemplate(album, spread, template, confirmPlacements = false)
        replaced <- refs.replacements.get
      yield
        assertEquals(result, ChangeTemplateResult.Rejected(Conflict.ContextMismatch))
        assertEquals(replaced, Vector.empty[Spread])
    }

  test("should reject unknown templates and unknown spreads when changing templates"):
    val refs            = Refs()
    val unknown         = SpreadId(buildUuid(index = 999L))
    val missingTemplate = buildManager(refs, templates = Map(singleLayout -> FindTemplateResult.NotFound))
    val missingSpread   =
      buildManager(refs, catalog, CompositionReplies(Map(unknown -> SpreadResult.SpreadNotFound.pure[IO])))
    val missingAlbum =
      buildManager(refs, catalog, CompositionReplies(Map(first.id -> SpreadResult.AlbumNotFound.pure[IO])))

    for
      unknownTemplate <- missingTemplate.flatMap(_.changeTemplate(album, first.id, singleLayout, confirmPlacements = false))
      unknownSpread   <- missingSpread.flatMap(_.changeTemplate(album, unknown, singleLayout, confirmPlacements = false))
      absentAlbum     <- missingAlbum.flatMap(_.changeTemplate(album, first.id, singleLayout, confirmPlacements = false))
    yield
      assertEquals(unknownTemplate, ChangeTemplateResult.Rejected(Conflict.UnknownTemplate))
      assertEquals(unknownSpread, ChangeTemplateResult.SpreadNotFound)
      assertEquals(absentAlbum, ChangeTemplateResult.AlbumNotFound)

  Vector(
    (chapterOpening.id, altLayout, Vector(box), wideBox),
    (albumOpening.id, altAlbumLayout, Vector(box, wideBox), box)
  ).foreach { case (openingId, template, expectedPhotos, expectedText) =>
    test(s"should replace opening $openingId photo and text slots using template $template"):
      val refs = Refs()

      for
        manager  <- buildManager(refs, catalog, CompositionReplies(savedSpreads))
        result   <- manager.changeTemplate(album, openingId, template, confirmPlacements = false)
        replaced <- refs.replacements.get
      yield
        val actual = replaced.map:
          case opening: Spread.ChapterStart => (opening.id, opening.template, opening.photoSlots.map(_.box), opening.textSlot.box)
          case opening: Spread.AlbumStart   => (opening.id, opening.template, opening.photoSlots.map(_.box), opening.textSlot.box)
          case other                        => fail(s"Expected opening, obtained $other")
        val expected = Vector((openingId, template, expectedPhotos, expectedText))
        assertEquals(result, ChangeTemplateResult.Changed(openingId, template))
        assertEquals(actual, expected)
  }

  test("should report a failed template lookup as Failed without changing the spread"):
    val refs    = Refs()
    val failure = FindTemplateResult.Failed(SpreadTemplateRepository.Failure.DatabaseFailure)

    for
      manager  <- buildManager(refs, templates = Map(singleLayout -> failure))
      result   <- manager.changeTemplate(album, first.id, singleLayout, confirmPlacements = false)
      replaced <- refs.replacements.get
    yield
      assertEquals(result, ChangeTemplateResult.Failed)
      assertEquals(replaced, Vector.empty[Spread])

  test("should delete an unoccupied photo spread and renumber the remaining chapter spreads"):
    val refs = Refs()

    for
      manager <- buildManager(refs, composition = savedComposition)
      result  <- manager.delete(album, first.id, confirmPlacements = false)
      removed <- refs.removals.get
      orders  <- refs.orders.get
    yield
      assertEquals(result, DeleteResult.Deleted)
      assertEquals(removed, Vector(first.id))
      assertEquals(orders, Vector((chapter, NonEmptyList.of(chapterOpening.id, second.id))))

  test("should warn with the placement count and delete nothing until an occupied delete is confirmed"):
    val refs                             = Refs()
    def deleteOccupied(confirm: Boolean) =
      buildManager(refs, composition = CompositionReplies(Map(first.id -> found(firstOccupied)), chapterOrders = savedOrders))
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
      manager              <- buildManager(refs, composition = CompositionReplies(spreads))
      albumless            <- buildManager(refs, composition = CompositionReplies(missingAlbum))
      chapterOpeningDelete <- manager.delete(album, chapterOpening.id, confirmPlacements = false)
      albumOpeningDelete   <- manager.delete(album, albumOpening.id, confirmPlacements = false)
      unknown              <- manager.delete(album, unknownSpread, confirmPlacements = false)
      absentAlbum          <- albumless.delete(album, first.id, confirmPlacements = false)
      removed              <- refs.removals.get
    yield
      assertEquals(chapterOpeningDelete, DeleteResult.Rejected(Conflict.OpeningDelete))
      assertEquals(albumOpeningDelete, DeleteResult.Rejected(Conflict.OpeningDelete))
      assertEquals(unknown, DeleteResult.SpreadNotFound)
      assertEquals(absentAlbum, DeleteResult.AlbumNotFound)
      assertEquals(removed, Vector.empty[SpreadId])

  test("should report album read and write failures as Failed"):
    val refs       = Refs()
    val failure    = new IllegalStateException("Spread store unavailable")
    val unreadable = buildManager(refs, composition = CompositionReplies(Map(first.id -> failure.raiseError[IO, SpreadResult])))
    val unwritable = buildManager(refs, composition = savedComposition, write = failure.raiseError[IO, Unit])

    for
      readFailed  <- unreadable.flatMap(_.delete(album, first.id, confirmPlacements = false))
      writeFailed <- unwritable.flatMap(_.delete(album, first.id, confirmPlacements = false))
      removed     <- refs.removals.get
    yield
      assertEquals(readFailed, DeleteResult.Failed)
      assertEquals(writeFailed, DeleteResult.Failed)
      assertEquals(removed, Vector(first.id))

  test("should place, release and re-place photos with the initial transform in each interior context"):
    val photo    = PhotoId(buildUuid(index = 570L))
    val contexts = Vector[Located](
      Located.AlbumOpening(albumOpening.copy(photoSlots = Vector(first.photoSlots.head))),
      Located.ChapterOpening(chapter, chapterOpening),
      Located.Photo(chapter, first)
    )

    contexts.traverse_ { located =>
      val refs               = Refs()
      val target             = located.spread
      val slot               = target.photos.headOption.getOrElse(fail("Expected an editable photo slot")).id
      val expected           = SpreadPlacement(SpreadPlacementId(buildUuid(index = 1000L)), slot, photo, untouched, CaptionCorner.BottomRight)
      val populated          = replaceTestPlacements(located, placements = Vector(expected))
      val placementSnapshots = Vector(located, populated, populated, located).map(SpreadResult.Found(_))
      val maybeOwner         = located match
        case _: Located.AlbumOpening         => none[ChapterId]
        case opening: Located.ChapterOpening => opening.chapter.some
        case photoSpread: Located.Photo      => photoSpread.chapter.some
      val nextPlacement = expected.copy(id = SpreadPlacementId(buildUuid(index = 1001L)))
      val ids           = Vector(expected.id.value, nextPlacement.id.value)
      val inspections   = Map((maybeOwner, photo) -> unplaced)
      val build         = (spreadRead: IO[SpreadResult], generatedId: IO[UUID]) =>
        buildManager(refs, composition = CompositionReplies(Map(target.id -> spreadRead)), inspections = inspections)(using idsFrom(generatedId))

      for
        spreadRead  <- scripted(placementSnapshots)
        generatedId <- scripted(ids)
        manager     <- build(spreadRead, generatedId)
        placed      <- manager.editPlacements(album, target.id, Edit.Place(slot, photo))
        read        <- manager.readPlacements(album, target.id)
        removed     <- manager.editPlacements(album, target.id, Edit.Remove(expected.id))
        fresh       <- manager.editPlacements(album, target.id, Edit.Place(slot, photo))
        writes      <- refs.placementWrites.get
      yield
        assertEquals(placed, PlacementResult.Saved(populated.spread))
        assertEquals(read, PlacementReadResult.Found(populated.spread))
        assertEquals(removed, PlacementResult.Saved(target))
        assertEquals(fresh, PlacementResult.Saved(replaceTestPlacements(located, placements = Vector(nextPlacement)).spread))
        val expectedWrites = Vector(
          target.id -> Vector(expected),
          target.id -> Vector.empty[SpreadPlacement],
          target.id -> Vector(nextPlacement)
        )
        assertEquals(writes, expectedWrites)
    }

  test("should adjust, move, swap and replace while retaining slot geometry and photo transforms"):
    val refs        = Refs()
    val source      = firstOccupied.placements.headOption.getOrElse(fail("Expected source placement"))
    val destination = firstOccupied.placements.lastOption.getOrElse(fail("Expected destination placement"))
    val replacement = PhotoId(buildUuid(index = 572L))
    val adjusted    = source.transform.copy(mirrored = false, zoom = 5.0)
    val changed     = firstOccupied.placements.map(value => if value.id.value === source.id.value then value.copy(transform = adjusted) else value)
    val movedSource = source.copy(transform = adjusted, slot = destination.slot)
    val swapped     = Vector(movedSource, destination.copy(slot = source.slot))
    val incoming    = SpreadPlacement(SpreadPlacementId(buildUuid(index = 1000L)), source.slot, replacement, untouched, CaptionCorner.BottomRight)
    val snapshots   = Vector(
      firstOccupied,
      firstOccupied.copy(placements = changed),
      firstOccupied.copy(placements = swapped),
      firstOccupied.copy(placements = swapped),
      firstOccupied.copy(placements = Vector(movedSource, incoming)),
      firstOccupied.copy(placements = Vector(movedSource))
    )
    val readbacks   = snapshots.map(spread => SpreadResult.Found(Located.Photo(chapter, spread)))
    val inspections = Map((chapter.some, replacement) -> unplaced)
    val build       = (spreadRead: IO[SpreadResult]) =>
      buildManager(refs, composition = CompositionReplies(Map(first.id -> spreadRead)), inspections = inspections)(using
        idsFrom(incoming.id.value.pure[IO])
      )

    for
      spreadRead   <- scripted(readbacks)
      manager      <- build(spreadRead)
      saved        <- manager.editPlacements(album, first.id, Edit.Adjust(source.id, adjusted))
      moved        <- manager.editPlacements(album, first.id, Edit.Move(source.id, destination.slot))
      same         <- manager.editPlacements(album, first.id, Edit.Move(source.id, destination.slot))
      replaced     <- manager.editPlacements(album, first.id, Edit.Place(source.slot, replacement))
      removed      <- manager.editPlacements(album, first.id, Edit.Remove(incoming.id))
      movedToEmpty <- manager.editPlacements(album, first.id, Edit.Move(source.id, source.slot))
      writes       <- refs.placementWrites.get
    yield
      assertEquals(saved, PlacementResult.Saved(firstOccupied.copy(placements = changed)))
      assertEquals(moved, PlacementResult.Saved(firstOccupied.copy(placements = swapped)))
      assertEquals(same, moved)
      assertEquals(replaced, PlacementResult.Saved(firstOccupied.copy(placements = Vector(movedSource, incoming))))
      assertEquals(removed, PlacementResult.Saved(firstOccupied.copy(placements = Vector(movedSource))))
      assertEquals(movedToEmpty, PlacementResult.Saved(firstOccupied.copy(placements = Vector(source.copy(transform = adjusted)))))
      val expectedWrites = Vector(
        changed,
        swapped,
        swapped,
        Vector(movedSource, incoming),
        Vector(movedSource),
        Vector(source.copy(transform = adjusted))
      ).map(first.id -> _)
      assertEquals(writes, expectedWrites)

  test("should reject stale placement targets and invalid zoom without replacing a spread"):
    val source    = firstOccupied.placements.headOption.getOrElse(fail("Expected source placement"))
    val photo     = PhotoId(buildUuid(index = 572L))
    val stale     = SpreadPlacementId(buildUuid(index = 9999L))
    val staleSlot = PhotoSpreadSlotId(buildUuid(index = 9999L))
    val requests  = Vector(
      Edit.Place(staleSlot, photo)                        -> Failure.SlotNotFound,
      Edit.Remove(stale)                                  -> Failure.PlacementNotFound,
      Edit.SetCaptionCorner(stale, CaptionCorner.TopLeft) -> Failure.PlacementNotFound,
      Edit.Move(stale, source.slot)                       -> Failure.PlacementNotFound,
      Edit.Move(source.id, staleSlot)                     -> Failure.SlotNotFound,
      Edit.Adjust(stale, untouched)                       -> Failure.PlacementNotFound,
      Edit.Adjust(source.id, untouched.copy(zoom = 0.5))  -> Failure.InvalidTransform,
      Edit.Adjust(source.id, untouched.copy(zoom = 6.0))  -> Failure.InvalidTransform
    )

    requests.traverse_ { case (request, failure) =>
      val refs        = Refs()
      val composition = CompositionReplies(Map(first.id -> found(firstOccupied)))
      val inspections = Map((chapter.some, photo) -> unplaced)

      for
        manager <- buildManager(refs, composition = composition, inspections = inspections)
        result  <- manager.editPlacements(album, first.id, request)
        writes  <- refs.placementWrites.get
      yield
        assertEquals(result, PlacementResult.Rejected(failure))
        assertEquals(writes, Vector.empty[(SpreadId, Vector[SpreadPlacement])])
    }

  test("should persist only a collection photo that is not yet placed"):
    val refs         = Refs()
    val photo        = PhotoId(buildUuid(index = 570L))
    val foreignPhoto = PhotoId(buildUuid(index = 590L))
    val missing      = PhotoId(buildUuid(index = 9999L))
    val slot         = first.photoSlots.head.id
    val placementId  = SpreadPlacementId(buildUuid(index = 1000L))
    val expected     = first.copy(placements = Vector(SpreadPlacement(placementId, slot, photo, untouched, CaptionCorner.BottomRight)))
    val inspections  = Map(
      (chapter.some, foreignPhoto) -> InspectResult.Found(inCollection = false, placed = false).pure[IO],
      (chapter.some, missing)      -> InspectResult.NotFound.pure[IO]
    )
    val spreads          = Map(first.id -> found(first), second.id -> found(second))
    val photoInspections = Vector(InspectResult.Found(inCollection = true, placed = false), InspectResult.Found(inCollection = true, placed = true))
    val build            = (photoInspection: IO[InspectResult]) =>
      buildManager(
        refs,
        composition = CompositionReplies(spreads),
        inspections = inspections + ((chapter.some, photo) -> photoInspection)
      )(using
        idsFrom(placementId.value.pure[IO])
      )

    for
      photoInspection <- scripted(photoInspections)
      manager         <- build(photoInspection)
      outside         <- manager.editPlacements(album, first.id, Edit.Place(slot, foreignPhoto))
      absent          <- manager.editPlacements(album, first.id, Edit.Place(slot, missing))
      saved           <- manager.editPlacements(album, first.id, Edit.Place(slot, photo))
      reused          <- manager.editPlacements(album, second.id, Edit.Place(second.photoSlots.head.id, photo))
      placementWrites <- refs.placementWrites.get
    yield
      assertEquals(outside, PlacementResult.Rejected(Failure.PhotoNotInCollection))
      assertEquals(absent, PlacementResult.Rejected(Failure.PhotoNotInCollection))
      assertEquals(saved, PlacementResult.Saved(expected))
      assertEquals(reused, PlacementResult.Rejected(Failure.PhotoAlreadyUsed))
      assertEquals(placementWrites, Vector((spread = first.id, placements = expected.placements)))

  test("should distinguish missing placement targets and fail explicitly on reads, photo inspection and writes"):
    val refs        = Refs()
    val photo       = PhotoId(buildUuid(index = 570L))
    val request     = Edit.Place(first.photoSlots.head.id, photo)
    val absent      = SpreadId(buildUuid(index = 999L))
    val error       = new IllegalStateException("Placement unavailable")
    val inspections = Map((chapter.some, photo) -> unplaced)
    val uninspected = Map((chapter.some, photo) -> error.raiseError[IO, InspectResult])
    val stored      = CompositionReplies(savedSpreads)

    for
      manager          <- buildManager(refs, composition = CompositionReplies(Map(absent -> SpreadResult.SpreadNotFound.pure[IO])))
      missingAlbum     <- buildManager(refs, composition = CompositionReplies(Map(first.id -> SpreadResult.AlbumNotFound.pure[IO])))
      broken           <- buildManager(refs, composition = CompositionReplies(Map(first.id -> error.raiseError[IO, SpreadResult])))
      uninspectable    <- buildManager(refs, composition = stored, inspections = uninspected)
      unwritable       <- buildManager(refs, composition = stored, inspections = inspections, write = error.raiseError[IO, Unit])
      absentRead       <- manager.readPlacements(album, absent)
      absentWrite      <- manager.editPlacements(album, absent, request)
      noAlbumRead      <- missingAlbum.readPlacements(album, first.id)
      noAlbumWrite     <- missingAlbum.editPlacements(album, first.id, request)
      failedRead       <- broken.readPlacements(album, first.id)
      failedEdit       <- broken.editPlacements(album, first.id, request)
      failedInspection <- uninspectable.editPlacements(album, first.id, request)
      failedWrite      <- unwritable.editPlacements(album, first.id, request)
    yield
      assertEquals(absentRead, PlacementReadResult.SpreadNotFound)
      assertEquals(absentWrite, PlacementResult.SpreadNotFound)
      assertEquals(noAlbumRead, PlacementReadResult.AlbumNotFound)
      assertEquals(noAlbumWrite, PlacementResult.AlbumNotFound)
      assertEquals(failedRead, PlacementReadResult.Failed)
      assertEquals(failedEdit, PlacementResult.Failed)
      assertEquals(failedInspection, PlacementResult.Failed)
      assertEquals(failedWrite, PlacementResult.Failed)

  test("should replace the observed chapter order and reject stale intent without replaying it"):
    val refs     = Refs()
    val observed = NonEmptyList.of(chapterOpening.id, first.id, second.id)
    val proposed = NonEmptyList.of(chapterOpening.id, second.id, first.id)
    val orders   = Vector(observed.toList, proposed.toList)

    for
      orderRead <- scripted(orders)
      manager   <- buildManager(refs, composition = CompositionReplies(chapterOrders = Map(chapter -> orderRead)))
      saved     <- manager.replaceChapterOrder(album, chapter, observed, proposed)
      stale     <- manager.replaceChapterOrder(album, chapter, observed, proposed)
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
      manager <- buildManager(refs)
      results <- invalid.traverse(order => manager.replaceChapterOrder(album, chapter, observed, order))
      orders  <- refs.orders.get
    yield
      assertEquals(results, Vector.fill(invalid.size)(ReplacementResult.Invalid))
      assertEquals(orders, Vector.empty[(ChapterId, NonEmptyList[SpreadId])])

  test("should report missing scoped chapter composition without writing"):
    val refs     = Refs()
    val observed = NonEmptyList.of(chapterOpening.id, first.id, second.id)

    for
      manager <- buildManager(refs, composition = CompositionReplies(chapterOrders = Map(chapter -> List.empty[SpreadId].pure[IO])))
      result  <- manager.replaceChapterOrder(album, chapter, observed, observed)
      orders  <- refs.orders.get
    yield
      assertEquals(result, ReplacementResult.NotFound)
      assertEquals(orders, Vector.empty[(ChapterId, NonEmptyList[SpreadId])])

  test("should distinguish a failed pre-write read from an unconfirmed order write"):
    val refs        = Refs()
    val observed    = NonEmptyList.of(chapterOpening.id, first.id, second.id)
    val proposed    = NonEmptyList.of(chapterOpening.id, second.id, first.id)
    val unavailable = new IllegalStateException("Database unavailable")
    val failedOrder = unavailable.raiseError[IO, List[SpreadId]]
    val observable  = CompositionReplies(chapterOrders = Map(chapter -> observed.toList.pure[IO]))

    for
      unreadable <- buildManager(refs, composition = CompositionReplies(chapterOrders = Map(chapter -> failedOrder)))
      failed     <- unreadable.replaceChapterOrder(album, chapter, observed, proposed)
      before     <- refs.orders.get
      unwritable <- buildManager(refs, composition = observable, write = unavailable.raiseError[IO, Unit])
      uncertain  <- unwritable.replaceChapterOrder(album, chapter, observed, proposed)
      after      <- refs.orders.get
    yield
      assertEquals(failed, ReplacementResult.Failed)
      assertEquals(before, Vector.empty[(ChapterId, NonEmptyList[SpreadId])])
      assertEquals(uncertain, ReplacementResult.Uncertain)
      assertEquals(after, Vector((chapter, proposed)))

  test("should commit spread bleed atomically while retaining geometry and placements and reject empty eligibility"):
    val refs       = Refs()
    val bleedSlots = NonEmptyList.of(
      buildPhotoSlot(index = 4000L, box).copy(bleed = Set(SpreadEdge.Top, SpreadEdge.Bottom, SpreadEdge.Left)),
      buildPhotoSlot(index = 4001L, wideBox).copy(bleed = Set(SpreadEdge.Top, SpreadEdge.Bottom, SpreadEdge.Right))
    )
    val expected       = firstOccupied.copy(photoSlots = bleedSlots)
    val bleedReadbacks = Vector(
      SpreadResult.Found(Located.Photo(chapter, firstOccupied)),
      SpreadResult.Found(Located.Photo(chapter, expected)),
      SpreadResult.Found(Located.AlbumOpening(albumOpening)),
      SpreadResult.Found(Located.AlbumOpening(albumOpening))
    )

    for
      spreadRead   <- scripted(bleedReadbacks)
      manager      <- buildManager(refs, composition = CompositionReplies(Map(firstOccupied.id -> spreadRead, albumOpening.id -> spreadRead)))
      enabled      <- manager.setBleed(album, firstOccupied.id, enabled = true)
      disabled     <- manager.setBleed(album, firstOccupied.id, enabled = false)
      rejected     <- manager.setBleed(album, albumOpening.id, enabled = true)
      cleared      <- manager.setBleed(album, albumOpening.id, enabled = false)
      replacements <- refs.bleedWrites.get
      layouts      <- refs.replacements.get
    yield
      assertEquals(enabled, SetBleedResult.Saved(expected))
      assertEquals(disabled, SetBleedResult.Saved(firstOccupied))
      assertEquals(rejected, SetBleedResult.Rejected)
      assertEquals(cleared, SetBleedResult.Saved(albumOpening))
      val expectedReplacements = Vector(
        firstOccupied.id -> expected.photoSlots.toList.map(slot => slot.id -> slot.bleed).toMap,
        firstOccupied.id -> firstOccupied.photoSlots.toList.map(slot => slot.id -> slot.bleed).toMap,
        albumOpening.id  -> Map.empty[PhotoSpreadSlotId, Set[SpreadEdge]]
      )
      assertEquals(replacements, expectedReplacements)
      assertEquals(layouts, Vector.empty[Spread])

  private lazy val outerSlot  = buildPhotoSlot(index = 4100L, box)
  private lazy val outerBleed = Set(SpreadEdge.Top, SpreadEdge.Bottom, SpreadEdge.Left)

  private lazy val outerBled = outerSlot.copy(bleed = outerBleed)

  Vector[SpreadSlot.Photo => Located](
    slot => Located.AlbumOpening(albumOpening.copy(photoSlots = Vector(slot))),
    slot => Located.ChapterOpening(chapter, chapterOpening.copy(photoSlots = Vector(slot)))
  ).foreach { opening =>
    val saved   = opening(outerSlot)
    val enabled = opening(outerBled)

    test(s"should enable and clear outer photo bleed on the ${saved.productPrefix} spread"):
      val refs  = Refs()
      val reads = Vector(saved, enabled).map(SpreadResult.Found(_))

      for
        spreadRead <- scripted(reads)
        manager    <- buildManager(refs, composition = CompositionReplies(Map(saved.spread.id -> spreadRead)))
        on         <- manager.setBleed(album, saved.spread.id, enabled = true)
        off        <- manager.setBleed(album, saved.spread.id, enabled = false)
      yield
        assertEquals(on, SetBleedResult.Saved(enabled.spread))
        assertEquals(off, SetBleedResult.Saved(saved.spread))
  }

  test("should bleed outer stacks outward, keep inner slots ineligible and reject a spread with only inner slots"):
    val refs       = Refs()
    val upper      = buildPhotoSlot(index = 5001L, SlotBox(x = 0.0, y = 0.0, width = 20.0, height = 49.5))
    val lower      = buildPhotoSlot(index = 5002L, SlotBox(x = 0.0, y = 50.5, width = 30.0, height = 49.5))
    val inner      = buildPhotoSlot(index = 5003L, SlotBox(x = 31.0, y = 1.0, width = 20.0, height = 98.0))
    val rightUpper = buildPhotoSlot(index = 5004L, SlotBox(x = 80.0, y = 0.0, width = 20.0, height = 49.5))
    val rightLower = buildPhotoSlot(index = 5005L, SlotBox(x = 70.0, y = 50.5, width = 30.0, height = 49.5))
    val stacked    = first.copy(photoSlots = NonEmptyList.of(upper, lower, inner, rightUpper, rightLower))
    val innerOnly  = second.copy(photoSlots = NonEmptyList.one(inner))
    val bled       = NonEmptyList.of(
      upper.copy(bleed = Set(SpreadEdge.Left)),
      lower.copy(bleed = Set(SpreadEdge.Left)),
      inner,
      rightUpper.copy(bleed = Set(SpreadEdge.Right)),
      rightLower.copy(bleed = Set(SpreadEdge.Right))
    )
    val expected = stacked.copy(photoSlots = bled)

    for
      manager  <- buildManager(refs, composition = CompositionReplies(Map(stacked.id -> found(stacked), innerOnly.id -> found(innerOnly))))
      enabled  <- manager.setBleed(album, stacked.id, enabled = true)
      rejected <- manager.setBleed(album, innerOnly.id, enabled = true)
      writes   <- refs.bleedWrites.get
    yield
      assertEquals(enabled, SetBleedResult.Saved(expected))
      assertEquals(rejected, SetBleedResult.Rejected)
      assertEquals(writes, Vector((spread = stacked.id, edges = expected.photos.map(slot => slot.id -> slot.bleed).toMap)))

  Vector((side = SpreadEdge.Left, single = box, outer = wideBox), (side = SpreadEdge.Right, single = wideBox, outer = box)).foreach {
    case (side, single, outer) =>
      test(s"should bleed only the full-height $side photo opposite an outer stack"):
        val refs       = Refs()
        val singleSlot = buildPhotoSlot(index = 6001L, single)
        val upper      = buildPhotoSlot(index = 6002L, outer.copy(height = 49.5))
        val lower      = buildPhotoSlot(index = 6003L, outer.copy(y = 50.5, height = 49.5))
        val inner      = buildPhotoSlot(index = 6004L, SlotBox(x = 31.0, y = 1.0, width = 18.0, height = 98.0))
        val edges      = Set(SpreadEdge.Top, SpreadEdge.Bottom, side)
        val layout     = first.copy(photoSlots = NonEmptyList.of(singleSlot, upper, lower, inner))
        val saved      = first.copy(photoSlots = NonEmptyList.of(singleSlot.copy(bleed = edges), upper, lower, inner))
        val mixed  = first.copy(photoSlots = NonEmptyList.of(singleSlot.copy(bleed = edges), upper.copy(bleed = outer.eligibleBleed), lower, inner))
        val reads  = Vector(layout, saved, mixed).map(spread => SpreadResult.Found(Located.Photo(chapter, spread)))
        val states = Vector(Spread.BleedState.Disabled, Spread.BleedState.Enabled, Spread.BleedState.Mixed)

        for
          spreadRead <- scripted(reads)
          manager    <- buildManager(refs, composition = CompositionReplies(Map(first.id -> spreadRead)))
          enabled    <- manager.setBleed(album, first.id, enabled = true)
          cleared    <- manager.setBleed(album, first.id, enabled = false)
          replaced   <- manager.setBleed(album, first.id, enabled = true)
        yield
          assertEquals(enabled, SetBleedResult.Saved(saved))
          assertEquals(cleared, SetBleedResult.Saved(layout))
          assertEquals(replaced, SetBleedResult.Saved(saved))
          assertEquals(Vector(layout, saved, mixed).map(_.bleedState), states)
  }

  test("should replace partial saved bleed on enable and treat margin and full-bleed boxes alike"):
    val refs     = Refs()
    val margin   = box.contentBox.fold(message => fail(message), identity)
    val partial  = first.copy(photoSlots = NonEmptyList.of(first.photoSlots.head.copy(bleed = Set(SpreadEdge.Left)), first.photoSlots.last))
    val inset    = second.copy(photoSlots = NonEmptyList.of(second.photoSlots.head.copy(box = margin), second.photoSlots.last))
    val outward  = NonEmptyList.of(Set(SpreadEdge.Top, SpreadEdge.Bottom, SpreadEdge.Left), Set(SpreadEdge.Top, SpreadEdge.Bottom, SpreadEdge.Right))
    val expected =
      Vector(partial, inset).map(spread => spread.copy(photoSlots = spread.photoSlots.zipWith(outward)((slot, bleed) => slot.copy(bleed = bleed))))

    for
      manager     <- buildManager(refs, composition = CompositionReplies(Map(partial.id -> found(partial), inset.id -> found(inset))))
      fromPartial <- manager.setBleed(album, partial.id, enabled = true)
      fromInset   <- manager.setBleed(album, inset.id, enabled = true)
    yield assertEquals(Vector(fromPartial, fromInset), expected.map(SetBleedResult.Saved(_)))

  test("should expose missing and failed bleed writes without changing another spread"):
    val refs        = Refs()
    val unavailable = new IllegalStateException("Unavailable")

    for
      manager      <- buildManager(refs, composition = CompositionReplies(Map(newId -> SpreadResult.SpreadNotFound.pure[IO])))
      missingAlbum <- buildManager(refs, composition = CompositionReplies(Map(first.id -> SpreadResult.AlbumNotFound.pure[IO])))
      broken       <- buildManager(refs, composition = CompositionReplies(Map(first.id -> unavailable.raiseError[IO, SpreadResult])))
      unwritable   <- buildManager(refs, composition = CompositionReplies(savedSpreads), write = unavailable.raiseError[IO, Unit])
      absent       <- manager.setBleed(album, newId, enabled = true)
      noAlbum      <- missingAlbum.setBleed(album, first.id, enabled = true)
      failedRead   <- broken.setBleed(album, first.id, enabled = true)
      failedWrite  <- unwritable.setBleed(album, first.id, enabled = true)
    yield
      assertEquals(absent, SetBleedResult.SpreadNotFound)
      assertEquals(noAlbum, SetBleedResult.AlbumNotFound)
      assertEquals(failedRead, SetBleedResult.Failed)
      assertEquals(failedWrite, SetBleedResult.Failed)

  private given IdGenerator[IO] = IdGenerator.make[IO]

  private def found(spread: Spread.PhotosOnly): IO[SpreadResult] = SpreadResult.Found(Located.Photo(chapter, spread)).pure[IO]

  private def buildPhotoSlot(index: Long, slotBox: SlotBox) =
    SpreadSlot.Photo(PhotoSpreadSlotId(buildUuid(index)), slotBox, bleed = Set.empty[SpreadEdge])

  private def buildPhotoSpread(index: Long, placements: Vector[SpreadPlacement]) =
    val slots = NonEmptyList.of(box, wideBox).zipWithIndex.map { case (slotBox, position) =>
      buildPhotoSlot(index = index * 100L + position.toLong, slotBox)
    }
    Spread.PhotosOnly(SpreadId(buildUuid(index)), defaultLayout, photoSlots = slots, placements = placements)

  private def buildPlacement(index: Long, slot: PhotoSpreadSlotId) =
    SpreadPlacement(
      SpreadPlacementId(buildUuid(index)),
      slot,
      PhotoId(buildUuid(index + 500L)),
      PhotoTransform(Shift(x = 3.0, y = 4.0), mirrored = true, zoom = 2.0),
      CaptionCorner.TopRight
    )

  private def replaceTestPlacements(located: Located, placements: Vector[SpreadPlacement]) = located match
    case Located.AlbumOpening(value)          => Located.AlbumOpening(value.copy(placements = placements))
    case Located.ChapterOpening(owner, value) => Located.ChapterOpening(owner, value.copy(placements = placements))
    case Located.Photo(owner, value)          => Located.Photo(owner, value.copy(placements = placements))

  private def scripted[A](replies: Seq[A]): IO[IO[A]] =
    Queue.unbounded[
      IO,
      A
    ].flatTap(queue => replies.traverse_(queue.offer)).map(_.tryTake.flatMap(_.liftTo[IO](new AssertionError("Unscripted reply"))))

  private def idsFrom(next: IO[UUID]): IdGenerator[IO] = new IdGenerator[IO]:
    override def generateId: IO[UUID] = next

  private def buildUuid(index: Long) = new UUID(0L, index)

  final private case class Refs():
    val inserts: Ref[IO, Vector[(chapter: ChapterId, spread: Spread.PhotosOnly)]]                        = Ref.unsafe(Vector.empty)
    val replacements: Ref[IO, Vector[Spread]]                                                            = Ref.unsafe(Vector.empty)
    val orders: Ref[IO, Vector[(chapter: ChapterId, order: NonEmptyList[SpreadId])]]                     = Ref.unsafe(Vector.empty)
    val removals: Ref[IO, Vector[SpreadId]]                                                              = Ref.unsafe(Vector.empty)
    val placementWrites: Ref[IO, Vector[(spread: SpreadId, placements: Vector[SpreadPlacement])]]        = Ref.unsafe(Vector.empty)
    val bleedWrites: Ref[IO, Vector[(spread: SpreadId, edges: Map[PhotoSpreadSlotId, Set[SpreadEdge]])]] = Ref.unsafe(Vector.empty)

  final private case class CompositionReplies(
      spreads: Map[SpreadId, IO[SpreadResult]] = Map.empty,
      chapterOrders: Map[ChapterId, IO[List[SpreadId]]] = Map.empty,
      interiorCounts: Map[AlbumId, Int] = Map.empty
  )

  private def buildManager(
      refs: Refs,
      templates: Map[SpreadTemplateId, FindTemplateResult] = Map.empty,
      composition: CompositionReplies = CompositionReplies(),
      inspections: Map[(Option[ChapterId], PhotoId), IO[InspectResult]] = Map.empty,
      write: IO[Unit] = IO.unit
  )(using IdGenerator[IO]) =
    val layouts = new SpreadTemplateRepository[IO]:
      override def listAlbumStartTemplates: IO[SpreadTemplateRepository.ListAlbumStartTemplatesResult] =
        new AssertionError("Unexpected album templates").raiseError[IO, SpreadTemplateRepository.ListAlbumStartTemplatesResult]
      override def listChapterStartTemplates: IO[SpreadTemplateRepository.ListChapterStartTemplatesResult] =
        new AssertionError("Unexpected chapter templates").raiseError[IO, SpreadTemplateRepository.ListChapterStartTemplatesResult]
      override def listPhotosOnlyTemplates: IO[SpreadTemplateRepository.ListPhotosOnlyTemplatesResult] =
        new AssertionError("Unexpected photo templates").raiseError[IO, SpreadTemplateRepository.ListPhotosOnlyTemplatesResult]
      override def findTemplate(id: SpreadTemplateId): IO[FindTemplateResult] =
        templates.getOrElse(id, fail(s"Unexpected template $id")).pure[IO]
    val stored = new AlbumCompositionRepository[IO]:
      override def countInteriorSpreads(owner: AlbumId): IO[Int] =
        composition.interiorCounts.getOrElse(owner, fail(s"Unexpected count for $owner")).pure[IO]
      override def findChapterOrder(owner: AlbumId, id: ChapterId): IO[List[SpreadId]] =
        composition.chapterOrders.getOrElse(id, fail(s"Unexpected order for $id"))
      override def findSpread(owner: AlbumId, id: SpreadId): IO[SpreadResult] = composition.spreads.getOrElse(id, fail(s"Unexpected spread $id"))
    val writes = new SpreadRepository[IO]:
      override def insert(chapterId: ChapterId, spread: Spread.PhotosOnly): IO[Unit] =
        val request = (chapter = chapterId, spread = spread)
        refs.inserts.update(_ :+ request)
      override def replace(spread: Spread): IO[Unit] =
        refs.replacements.update(_ :+ spread)
      override def replacePlacements(spread: SpreadId, placements: Vector[SpreadPlacement]): IO[Unit] =
        val request = (spread = spread, placements = placements)
        refs.placementWrites.update(_ :+ request) >> write
      override def replaceBleed(spread: SpreadId, edges: Map[PhotoSpreadSlotId, Set[SpreadEdge]]): IO[Unit] =
        val request = (spread = spread, edges = edges)
        refs.bleedWrites.update(_ :+ request) >> write
      override def reorder(chapterId: ChapterId, order: NonEmptyList[SpreadId]): IO[Unit] =
        val request = (chapter = chapterId, order = order)
        refs.orders.update(_ :+ request) >> write
      override def remove(spread: SpreadId): IO[Unit] = refs.removals.update(_ :+ spread) >> write
    val placements = new PhotoPlacementRepository[IO]:
      override def findPlacedPhotos(id: ChapterId): IO[PhotoPlacementRepository.FindResult] =
        new AssertionError("Unexpected inventory").raiseError[IO, PhotoPlacementRepository.FindResult]
      override def inspect(owner: AlbumId, maybeChapter: Option[ChapterId], photo: PhotoId): IO[InspectResult] =
        inspections.getOrElse((maybeChapter, photo), fail(s"Unexpected inspection of $photo in $maybeChapter"))
    given transaction: Transaction[IO, IO] with
      override def run[A](program: IO[A]): IO[A]     = program
      override def resolve[A](program: IO[A]): IO[A] = program
    SpreadManager.make(layouts, stored, writes, placements, defaultLayout).pure[IO]
