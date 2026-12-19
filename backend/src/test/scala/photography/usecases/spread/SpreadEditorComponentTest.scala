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
import photography.usecases.spread.SpreadEditor.*

import java.util.UUID

final class SpreadEditorComponentTest extends CatsEffectSuite:
  private given logger: Logger[IO] = Slf4jLogger.getLogger[IO]

  test("should warn with the placement count, then keep placements matched by slot order with reset transforms once confirmed"):
    val refs = Refs()

    for
      editor      <- buildEditor(refs, catalog, Map(first.id -> found(firstOccupied)))
      unconfirmed <- editor.changeTemplate(album, first.id, singleLayout, confirmPlacements = false)
      result      <- editor.changeTemplate(album, first.id, singleLayout, confirmPlacements = true)
      replaced    <- refs.replacements.get
    yield
      assertEquals(unconfirmed, Result.Occupied(2))
      replaced match
        case Vector(replacement: Spread.PhotosOnly) =>
          assertEquals(result, Result.Current(Editable(replacement, bleedAvailable = true)))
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
        editor   <- buildEditor(refs, catalog, savedSpreads)
        result   <- editor.changeTemplate(album, spread, template, confirmPlacements = false)
        replaced <- refs.replacements.get
      yield
        assertEquals(result, Result.Rejected(Rejection.ContextMismatch))
        assertEquals(replaced, Vector.empty[Spread])
    }

  test("should reject unknown templates and fail on template lookup failures without changing the spread"):
    val refs          = Refs()
    val missingLayout = buildEditor(refs, templates = Map(singleLayout -> FindTemplateResult.NotFound))
    val brokenCatalog =
      buildEditor(refs, templates = Map(singleLayout -> FindTemplateResult.Failed(SpreadTemplateRepository.Failure.DatabaseFailure)))

    for
      unknown  <- missingLayout.flatMap(_.changeTemplate(album, first.id, singleLayout, confirmPlacements = false))
      failed   <- brokenCatalog.flatMap(_.changeTemplate(album, first.id, singleLayout, confirmPlacements = false))
      replaced <- refs.replacements.get
    yield
      assertEquals(unknown, Result.Rejected(Rejection.UnknownTemplate))
      assertEquals(failed, Result.Failed)
      assertEquals(replaced, Vector.empty[Spread])

  Vector(
    (first.id, singleLayout, Vector(box), none[SlotBox]),
    (chapterOpening.id, altLayout, Vector(box), wideBox.some),
    (albumOpening.id, altAlbumLayout, Vector(box, wideBox), box.some)
  ).foreach { case (spread, template, expectedPhotos, maybeText) =>
    test(s"should replace spread $spread with fresh slots from same-context template $template"):
      val refs = Refs()

      for
        editor   <- buildEditor(refs, catalog, savedSpreads)
        result   <- editor.changeTemplate(album, spread, template, confirmPlacements = false)
        replaced <- refs.replacements.get
      yield
        val actual = replaced.map:
          case opening: Spread.ChapterStart => (opening.id, opening.template, opening.photos.map(_.box), opening.textSlot.box.some)
          case opening: Spread.AlbumStart   => (opening.id, opening.template, opening.photos.map(_.box), opening.textSlot.box.some)
          case photos: Spread.PhotosOnly    => (photos.id, photos.template, photos.photos.map(_.box), none[SlotBox])
        val fresh = replaced.flatMap(_.photos.map(_.id))
        assertEquals(actual, Vector((spread, template, expectedPhotos, maybeText)))
        assertEquals(replaced.map(value => Result.Current(Editable(value, bleedAvailable = true))), Vector(result))
        assert(!fresh.exists(id => (first.photos ++ chapterOpening.photos).exists(_.id.value === id.value)))
  }

  test("should place, release and re-place photos with the initial transform, inspecting album openings outside any chapter"):
    val refs         = Refs()
    val photo        = PhotoId(buildUuid(index = 570L))
    val openingPhoto = PhotoId(buildUuid(index = 571L))
    val slot         = first.photoSlots.head.id
    val chapterSlot  = chapterOpening.photos.headOption.getOrElse(fail("Expected chapter opening slot")).id

    val place = (index: Long, target: PhotoSpreadSlotId, placed: PhotoId) =>
      SpreadPlacement(SpreadPlacementId(buildUuid(index)), target, placed, untouched, CaptionCorner.BottomRight)
    val initial     = place(1000L, slot, photo)
    val replaced    = place(1001L, slot, photo)
    val opening     = place(1002L, slot, openingPhoto)
    val chapterOnly = place(1003L, chapterSlot, photo)

    val placed      = first.copy(placements = Vector(initial))
    val albumStart  = albumOpening.copy(photoSlots = Vector(first.photoSlots.head))
    val reads       = Vector(first, placed, placed, first).map(spread => SpreadResult.Found(Located.Photo(chapter, spread)))
    val inspections = Map((chapter.some, photo) -> unplaced, (none[ChapterId], openingPhoto) -> unplaced)
    val build       = (photoRead: IO[SpreadResult], generatedId: IO[UUID]) =>
      val openings = Map[SpreadId, IO[SpreadResult]](
        albumStart.id     -> SpreadResult.Found(Located.AlbumOpening(albumStart)).pure[IO],
        chapterOpening.id -> SpreadResult.Found(Located.ChapterOpening(chapter, chapterOpening)).pure[IO]
      )
      buildEditor(refs, spreads = openings + (first.id -> photoRead), inspections = inspections)(using idsFrom(generatedId))

    for
      photoRead     <- scripted(reads)
      generatedId   <- scripted(Vector(initial, replaced, opening, chapterOnly).map(_.id.value))
      editor        <- build(photoRead, generatedId)
      added         <- editor.editPlacements(album, first.id, Edit.Place(slot, photo))
      read          <- editor.readPlacements(album, first.id)
      removed       <- editor.editPlacements(album, first.id, Edit.Remove(initial.id))
      readded       <- editor.editPlacements(album, first.id, Edit.Place(slot, photo))
      albumOpened   <- editor.editPlacements(album, albumStart.id, Edit.Place(slot, openingPhoto))
      chapterOpened <- editor.editPlacements(album, chapterOpening.id, Edit.Place(chapterSlot, photo))
      writes        <- refs.placementWrites.get
    yield
      assertEquals(added, Result.Current(Editable(placed, bleedAvailable = true)))
      assertEquals(read, added)
      assertEquals(removed, Result.Current(Editable(first, bleedAvailable = true)))
      assertEquals(readded, Result.Current(Editable(first.copy(placements = Vector(replaced)), bleedAvailable = true)))
      assertEquals(albumOpened, Result.Current(Editable(albumStart.copy(placements = Vector(opening)), bleedAvailable = true)))
      assertEquals(chapterOpened, Result.Current(Editable(chapterOpening.copy(placements = Vector(chapterOnly)), bleedAvailable = true)))

      val expectedWrites = Vector(
        first.id          -> Vector(initial),
        first.id          -> Vector.empty[SpreadPlacement],
        first.id          -> Vector(replaced),
        albumStart.id     -> Vector(opening),
        chapterOpening.id -> Vector(chapterOnly)
      )
      assertEquals(writes, expectedWrites)

  test("should adjust, move, swap, replace and recaption while retaining slot geometry, identity and photo transforms"):
    val refs        = Refs()
    val source      = firstOccupied.placements.headOption.getOrElse(fail("Expected source placement"))
    val destination = firstOccupied.placements.lastOption.getOrElse(fail("Expected destination placement"))
    val replacement = PhotoId(buildUuid(index = 572L))

    val adjusted    = source.transform.copy(mirrored = false, zoom = 5.0)
    val changed     = firstOccupied.placements.map(value => if value.id.value === source.id.value then value.copy(transform = adjusted) else value)
    val movedSource = source.copy(transform = adjusted, slot = destination.slot)
    val swapped     = Vector(movedSource, destination.copy(slot = source.slot))
    val settled     = source.copy(transform = adjusted)

    val incoming = SpreadPlacement(SpreadPlacementId(buildUuid(index = 1000L)), source.slot, replacement, untouched, CaptionCorner.BottomRight)
    val expectedMovedToEmpty =
      Result.Current(Editable(firstOccupied.copy(placements = Vector(settled)), bleedAvailable = true))
    val expectedRecaptioned =
      Result.Current(Editable(firstOccupied.copy(placements = Vector(settled.copy(captionCorner = CaptionCorner.TopLeft))), bleedAvailable = true))
    val snapshots = Vector(
      firstOccupied,
      firstOccupied.copy(placements = changed),
      firstOccupied.copy(placements = swapped),
      firstOccupied.copy(placements = swapped),
      firstOccupied.copy(placements = Vector(movedSource, incoming)),
      firstOccupied.copy(placements = Vector(movedSource)),
      firstOccupied.copy(placements = Vector(settled))
    )

    val readbacks   = snapshots.map(spread => SpreadResult.Found(Located.Photo(chapter, spread)))
    val inspections = Map((chapter.some, replacement) -> unplaced)
    val build       = (spreadRead: IO[SpreadResult]) =>
      buildEditor(refs, spreads = Map(first.id -> spreadRead), inspections = inspections)(using
        idsFrom(incoming.id.value.pure[IO])
      )

    for
      spreadRead   <- scripted(readbacks)
      editor       <- build(spreadRead)
      saved        <- editor.editPlacements(album, first.id, Edit.Adjust(source.id, adjusted))
      moved        <- editor.editPlacements(album, first.id, Edit.Move(source.id, destination.slot))
      same         <- editor.editPlacements(album, first.id, Edit.Move(source.id, destination.slot))
      replaced     <- editor.editPlacements(album, first.id, Edit.Place(source.slot, replacement))
      removed      <- editor.editPlacements(album, first.id, Edit.Remove(incoming.id))
      movedToEmpty <- editor.editPlacements(album, first.id, Edit.Move(source.id, source.slot))
      recaptioned  <- editor.editPlacements(album, first.id, Edit.SetCaptionCorner(source.id, CaptionCorner.TopLeft))
      writes       <- refs.placementWrites.get
    yield
      assertEquals(saved, Result.Current(Editable(firstOccupied.copy(placements = changed), bleedAvailable = true)))
      assertEquals(moved, Result.Current(Editable(firstOccupied.copy(placements = swapped), bleedAvailable = true)))
      assertEquals(same, moved)
      assertEquals(replaced, Result.Current(Editable(firstOccupied.copy(placements = Vector(movedSource, incoming)), bleedAvailable = true)))
      assertEquals(removed, Result.Current(Editable(firstOccupied.copy(placements = Vector(movedSource)), bleedAvailable = true)))
      assertEquals(movedToEmpty, expectedMovedToEmpty)
      assertEquals(recaptioned, expectedRecaptioned)

      val expectedWrites = Vector(
        changed,
        swapped,
        swapped,
        Vector(movedSource, incoming),
        Vector(movedSource),
        Vector(settled),
        Vector(settled.copy(captionCorner = CaptionCorner.TopLeft))
      ).map(first.id -> _)
      assertEquals(writes, expectedWrites)

  test("should reject stale placement targets and invalid zoom without replacing a spread"):
    val source    = firstOccupied.placements.headOption.getOrElse(fail("Expected source placement"))
    val photo     = PhotoId(buildUuid(index = 572L))
    val stale     = SpreadPlacementId(buildUuid(index = 9999L))
    val staleSlot = PhotoSpreadSlotId(buildUuid(index = 9999L))
    val requests  = Vector(
      Edit.Place(staleSlot, photo)                        -> Rejection.SlotNotFound,
      Edit.Remove(stale)                                  -> Rejection.PlacementNotFound,
      Edit.SetCaptionCorner(stale, CaptionCorner.TopLeft) -> Rejection.PlacementNotFound,
      Edit.Move(stale, source.slot)                       -> Rejection.PlacementNotFound,
      Edit.Move(source.id, staleSlot)                     -> Rejection.SlotNotFound,
      Edit.Adjust(stale, untouched)                       -> Rejection.PlacementNotFound,
      Edit.Adjust(source.id, untouched.copy(zoom = 0.5))  -> Rejection.InvalidTransform,
      Edit.Adjust(source.id, untouched.copy(zoom = 6.0))  -> Rejection.InvalidTransform
    )

    requests.traverse_ { case (request, failure) =>
      val refs        = Refs()
      val spreads     = Map(first.id -> found(firstOccupied))
      val inspections = Map((chapter.some, photo) -> unplaced)

      for
        editor <- buildEditor(refs, spreads = spreads, inspections = inspections)
        result <- editor.editPlacements(album, first.id, request)
        writes <- refs.placementWrites.get
      yield
        assertEquals(result, Result.Rejected(failure))
        assertEquals(writes, Vector.empty[(SpreadId, Vector[SpreadPlacement])])
    }

  test("should persist only a collection photo that is not yet placed and fail when the photo cannot be inspected"):
    val refs         = Refs()
    val photo        = PhotoId(buildUuid(index = 570L))
    val foreignPhoto = PhotoId(buildUuid(index = 590L))
    val missing      = PhotoId(buildUuid(index = 9999L))
    val broken       = PhotoId(buildUuid(index = 9998L))

    val slot        = first.photoSlots.head.id
    val placementId = SpreadPlacementId(buildUuid(index = 1000L))
    val expected    = first.copy(placements = Vector(SpreadPlacement(placementId, slot, photo, untouched, CaptionCorner.BottomRight)))

    val inspections = Map(
      (chapter.some, foreignPhoto) -> InspectResult.Found(inCollection = false, placed = false).pure[IO],
      (chapter.some, missing)      -> InspectResult.NotFound.pure[IO],
      (chapter.some, broken)       -> new IllegalStateException("Inspection unavailable").raiseError[IO, InspectResult]
    )
    val spreads          = Map(first.id -> found(first), second.id -> found(second))
    val photoInspections = Vector(InspectResult.Found(inCollection = true, placed = false), InspectResult.Found(inCollection = true, placed = true))
    val build            = (photoInspection: IO[InspectResult]) =>
      buildEditor(
        refs,
        spreads = spreads,
        inspections = inspections + ((chapter.some, photo) -> photoInspection)
      )(using
        idsFrom(placementId.value.pure[IO])
      )

    for
      photoInspection <- scripted(photoInspections)
      editor          <- build(photoInspection)
      outside         <- editor.editPlacements(album, first.id, Edit.Place(slot, foreignPhoto))
      absent          <- editor.editPlacements(album, first.id, Edit.Place(slot, missing))
      uninspected     <- editor.editPlacements(album, first.id, Edit.Place(slot, broken))
      saved           <- editor.editPlacements(album, first.id, Edit.Place(slot, photo))
      reused          <- editor.editPlacements(album, second.id, Edit.Place(second.photoSlots.head.id, photo))
      placementWrites <- refs.placementWrites.get
    yield
      assertEquals(outside, Result.Rejected(Rejection.PhotoNotInCollection))
      assertEquals(absent, Result.Rejected(Rejection.PhotoNotInCollection))
      assertEquals(uninspected, Result.Failed)
      assertEquals(saved, Result.Current(Editable(expected, bleedAvailable = true)))
      assertEquals(reused, Result.Rejected(Rejection.PhotoAlreadyUsed))
      assertEquals(placementWrites, Vector((spread = first.id, placements = expected.placements)))

  test("should report missing albums and spreads and fail on unreadable or unwritable spreads for every operation"):
    val photo   = PhotoId(buildUuid(index = 570L))
    val error   = new IllegalStateException("Spread store unavailable")
    val lookups = Vector(
      SpreadResult.AlbumNotFound.pure[IO]  -> Result.AlbumNotFound,
      SpreadResult.SpreadNotFound.pure[IO] -> Result.SpreadNotFound,
      error.raiseError[IO, SpreadResult]   -> Result.Failed
    )

    val operations = Vector[(SpreadEditor[IO] => IO[Result], Result)](
      (_.changeTemplate(album, first.id, singleLayout, confirmPlacements = false), Result.Failed),
      (_.readPlacements(album, first.id), Result.Current(Editable(first, bleedAvailable = true))),
      (_.editPlacements(album, first.id, Edit.Place(first.photoSlots.head.id, photo)), Result.Failed),
      (_.setBleed(album, first.id, enabled = true), Result.Failed)
    )

    operations.traverse_ { case (operate, unwritable) =>
      val refs        = Refs()
      val inspections = Map((chapter.some, photo) -> unplaced)

      for
        missing <- lookups.traverse((lookup, _) => buildEditor(refs, catalog, Map(first.id -> lookup)).flatMap(operate))
        written <- buildEditor(refs, catalog, savedSpreads, inspections, write = error.raiseError[IO, Unit]).flatMap(operate)
      yield
        assertEquals(missing, lookups.map { case (_, expected) => expected })
        assertEquals(written, unwritable)
    }

  test("should commit outer bleed atomically on every spread kind, retain geometry and placements and always allow clearing"):
    val refs       = Refs()
    val outerBleed = Set(SpreadEdge.Top, SpreadEdge.Bottom, SpreadEdge.Left)
    val bleedSlots = NonEmptyList.of(
      buildPhotoSlot(index = 4000L, box).copy(bleed = outerBleed),
      buildPhotoSlot(index = 4001L, wideBox).copy(bleed = Set(SpreadEdge.Top, SpreadEdge.Bottom, SpreadEdge.Right))
    )

    val expected          = firstOccupied.copy(photoSlots = bleedSlots)
    val outerSlot         = buildPhotoSlot(index = 4100L, box)
    val albumStart        = albumOpening.copy(id = SpreadId(buildUuid(index = 4101L)), photoSlots = Vector(outerSlot))
    val chapterStart      = chapterOpening.copy(photoSlots = Vector(outerSlot))
    val expectedAlbumBled =
      Result.Current(Editable(albumStart.copy(photoSlots = Vector(outerSlot.copy(bleed = outerBleed))), bleedAvailable = true))
    val expectedChapterBled =
      Result.Current(Editable(chapterStart.copy(photoSlots = Vector(outerSlot.copy(bleed = outerBleed))), bleedAvailable = true))

    val reads    = Vector(firstOccupied, expected).map(spread => SpreadResult.Found(Located.Photo(chapter, spread)))
    val openings = Map[SpreadId, IO[SpreadResult]](
      albumStart.id   -> SpreadResult.Found(Located.AlbumOpening(albumStart)).pure[IO],
      chapterStart.id -> SpreadResult.Found(Located.ChapterOpening(chapter, chapterStart)).pure[IO],
      albumOpening.id -> SpreadResult.Found(Located.AlbumOpening(albumOpening)).pure[IO]
    )

    for
      photoRead   <- scripted(reads)
      editor      <- buildEditor(refs, spreads = openings + (first.id -> photoRead))
      enabled     <- editor.setBleed(album, first.id, enabled = true)
      disabled    <- editor.setBleed(album, first.id, enabled = false)
      albumBled   <- editor.setBleed(album, albumStart.id, enabled = true)
      chapterBled <- editor.setBleed(album, chapterStart.id, enabled = true)
      cleared     <- editor.setBleed(album, albumOpening.id, enabled = false)
      writes      <- refs.bleedWrites.get
      layouts     <- refs.replacements.get
    yield
      assertEquals(enabled, Result.Current(Editable(expected, bleedAvailable = true)))
      assertEquals(disabled, Result.Current(Editable(firstOccupied, bleedAvailable = true)))
      assertEquals(albumBled, expectedAlbumBled)
      assertEquals(chapterBled, expectedChapterBled)
      assertEquals(cleared, Result.Current(Editable(albumOpening, bleedAvailable = false)))

      val expectedWrites = Vector(
        first.id        -> expected.photos.map(slot => slot.id -> slot.bleed).toMap,
        first.id        -> firstOccupied.photos.map(slot => slot.id -> slot.bleed).toMap,
        albumStart.id   -> Map(outerSlot.id -> outerBleed),
        chapterStart.id -> Map(outerSlot.id -> outerBleed),
        albumOpening.id -> Map.empty[PhotoSpreadSlotId, Set[SpreadEdge]]
      )
      assertEquals(writes, expectedWrites)
      assertEquals(layouts, Vector.empty[Spread])

  test("should bleed outer stacks outward, keep inner slots ineligible and reject a spread with only inner slots"):
    val refs       = Refs()
    val upper      = buildPhotoSlot(index = 5001L, SlotBox(x = 0.0, y = 0.0, width = 20.0, height = 49.5))
    val lower      = buildPhotoSlot(index = 5002L, SlotBox(x = 0.0, y = 50.5, width = 30.0, height = 49.5))
    val inner      = buildPhotoSlot(index = 5003L, SlotBox(x = 31.0, y = 1.0, width = 20.0, height = 98.0))
    val rightUpper = buildPhotoSlot(index = 5004L, SlotBox(x = 80.0, y = 0.0, width = 20.0, height = 49.5))
    val rightLower = buildPhotoSlot(index = 5005L, SlotBox(x = 70.0, y = 50.5, width = 30.0, height = 49.5))

    val stacked   = first.copy(photoSlots = NonEmptyList.of(upper, lower, inner, rightUpper, rightLower))
    val innerOnly = second.copy(photoSlots = NonEmptyList.one(inner))

    val bled = NonEmptyList.of(
      upper.copy(bleed = Set(SpreadEdge.Left)),
      lower.copy(bleed = Set(SpreadEdge.Left)),
      inner,
      rightUpper.copy(bleed = Set(SpreadEdge.Right)),
      rightLower.copy(bleed = Set(SpreadEdge.Right))
    )
    val expected = stacked.copy(photoSlots = bled)

    for
      editor   <- buildEditor(refs, spreads = Map(stacked.id -> found(stacked), innerOnly.id -> found(innerOnly)))
      enabled  <- editor.setBleed(album, stacked.id, enabled = true)
      rejected <- editor.setBleed(album, innerOnly.id, enabled = true)
      read     <- editor.readPlacements(album, innerOnly.id)
      writes   <- refs.bleedWrites.get
    yield
      assertEquals(enabled, Result.Current(Editable(expected, bleedAvailable = true)))
      assertEquals(rejected, Result.Rejected(Rejection.BleedUnavailable))
      assertEquals(read, Result.Current(Editable(innerOnly, bleedAvailable = false)))
      assertEquals(writes, Vector((spread = stacked.id, edges = expected.photos.map(slot => slot.id -> slot.bleed).toMap)))

  Vector((side = SpreadEdge.Left, single = box, outer = wideBox), (side = SpreadEdge.Right, single = wideBox, outer = box)).foreach {
    case (side, single, outer) =>
      test(s"should bleed only the full-height $side photo opposite an outer stack"):
        val refs       = Refs()
        val singleSlot = buildPhotoSlot(index = 6001L, single)
        val upper      = buildPhotoSlot(index = 6002L, outer.copy(height = 49.5))
        val lower      = buildPhotoSlot(index = 6003L, outer.copy(y = 50.5, height = 49.5))
        val inner      = buildPhotoSlot(index = 6004L, SlotBox(x = 31.0, y = 1.0, width = 18.0, height = 98.0))

        val edges   = Set(SpreadEdge.Top, SpreadEdge.Bottom, side)
        val layout  = first.copy(photoSlots = NonEmptyList.of(singleSlot, upper, lower, inner))
        val saved   = first.copy(photoSlots = NonEmptyList.of(singleSlot.copy(bleed = edges), upper, lower, inner))
        val partial = first.copy(photoSlots = NonEmptyList.of(singleSlot.copy(bleed = edges), upper.copy(bleed = outer.eligibleBleed), lower, inner))

        val reads = Vector(layout, saved, partial).map(spread => SpreadResult.Found(Located.Photo(chapter, spread)))

        for
          spreadRead <- scripted(reads)
          editor     <- buildEditor(refs, spreads = Map(first.id -> spreadRead))
          enabled    <- editor.setBleed(album, first.id, enabled = true)
          cleared    <- editor.setBleed(album, first.id, enabled = false)
          replaced   <- editor.setBleed(album, first.id, enabled = true)
        yield
          assertEquals(enabled, Result.Current(Editable(saved, bleedAvailable = true)))
          assertEquals(cleared, Result.Current(Editable(layout, bleedAvailable = true)))
          assertEquals(replaced, Result.Current(Editable(saved, bleedAvailable = true)))
  }

  test("should bleed a margin box like the full-bleed box it fits"):
    val refs    = Refs()
    val margin  = box.contentBox.fold(message => fail(message), identity)
    val inset   = first.copy(photoSlots = NonEmptyList.of(first.photoSlots.head.copy(box = margin), first.photoSlots.last))
    val outward = NonEmptyList.of(Set(SpreadEdge.Top, SpreadEdge.Bottom, SpreadEdge.Left), Set(SpreadEdge.Top, SpreadEdge.Bottom, SpreadEdge.Right))

    val expected = inset.copy(photoSlots = inset.photoSlots.zipWith(outward)((slot, bleed) => slot.copy(bleed = bleed)))

    for
      editor  <- buildEditor(refs, spreads = Map(inset.id -> found(inset)))
      enabled <- editor.setBleed(album, inset.id, enabled = true)
    yield assertEquals(enabled, Result.Current(Editable(expected, bleedAvailable = true)))

  private lazy val defaultLayout  = SpreadTemplateId(buildUuid(index = 113))
  private lazy val box            = SlotBox(x = 0.0, y = 0.0, width = 50.0, height = 100.0)
  private lazy val wideBox        = SlotBox(x = 50.0, y = 0.0, width = 50.0, height = 100.0)
  private lazy val singleLayout   = SpreadTemplateId(buildUuid(index = 114))
  private lazy val chapterLayout  = SpreadTemplateId(buildUuid(index = 5))
  private lazy val altLayout      = SpreadTemplateId(buildUuid(index = 6))
  private lazy val albumLayout    = SpreadTemplateId(buildUuid(index = 1))
  private lazy val altAlbumLayout = SpreadTemplateId(buildUuid(index = 7))

  private lazy val catalog = Vector[SpreadTemplate](
    SpreadTemplate.PhotosOnly(defaultLayout, name = "4 x (L/L)", photoSlots = NonEmptyList.of(box, wideBox)),
    SpreadTemplate.PhotosOnly(singleLayout, name = "L", photoSlots = NonEmptyList.one(box)),
    SpreadTemplate.ChapterStart(chapterLayout, name = "Text + 2 x P + (L/L)", photoSlots = Vector(box, wideBox), textSlot = box),
    SpreadTemplate.ChapterStart(altLayout, name = "Text", photoSlots = Vector(box), textSlot = wideBox),
    SpreadTemplate.AlbumStart(albumLayout, name = "2 x (L/L) + Text", photoSlots = Vector(box), textSlot = wideBox),
    SpreadTemplate.AlbumStart(altAlbumLayout, name = "Synopsis", photoSlots = Vector(box, wideBox), textSlot = box)
  ).map(template => template.id -> FindTemplateResult.Found(template)).toMap

  private lazy val album     = AlbumId(buildUuid(index = 1L))
  private lazy val chapter   = ChapterId(buildUuid(index = 20L))
  private lazy val untouched = PhotoTransform(Shift(x = 0.0, y = 0.0), mirrored = false, zoom = 1.0)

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

  private lazy val first  = buildPhotoSpread(index = 40L, placements = Vector.empty[SpreadPlacement])
  private lazy val second = buildPhotoSpread(index = 41L, placements = Vector.empty[SpreadPlacement])

  private lazy val firstOccupied           = first.copy(placements = firstOccupiedPlacements)
  private lazy val firstOccupiedPlacements = first.photoSlots.toList.toVector.zipWithIndex.map { case (slot, position) =>
    val transform = PhotoTransform(Shift(x = 3.0, y = 4.0), mirrored = true, zoom = 2.0)
    SpreadPlacement(SpreadPlacementId(buildUuid(70L + position)), slot.id, PhotoId(buildUuid(570L + position)), transform, CaptionCorner.TopRight)
  }

  private lazy val savedSpreads = Map[SpreadId, IO[SpreadResult]](
    albumOpening.id   -> SpreadResult.Found(Located.AlbumOpening(albumOpening)).pure[IO],
    chapterOpening.id -> SpreadResult.Found(Located.ChapterOpening(chapter, chapterOpening)).pure[IO],
    first.id          -> found(first),
    second.id         -> found(second)
  )

  private lazy val unplaced = InspectResult.Found(inCollection = true, placed = false).pure[IO]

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
    val replacements: Ref[IO, Vector[Spread]]                                                            = Ref.unsafe(Vector.empty)
    val placementWrites: Ref[IO, Vector[(spread: SpreadId, placements: Vector[SpreadPlacement])]]        = Ref.unsafe(Vector.empty)
    val bleedWrites: Ref[IO, Vector[(spread: SpreadId, edges: Map[PhotoSpreadSlotId, Set[SpreadEdge]])]] = Ref.unsafe(Vector.empty)

  private def buildEditor(
      refs: Refs,
      templates: Map[SpreadTemplateId, FindTemplateResult] = Map.empty,
      spreads: Map[SpreadId, IO[SpreadResult]] = Map.empty,
      inspections: Map[(Option[ChapterId], PhotoId), IO[InspectResult]] = Map.empty,
      write: IO[Unit] = IO.unit
  )(using IdGenerator[IO]) =
    val layouts = new SpreadTemplateRepository.TemplateFinder[IO]:
      override def findTemplate(id: SpreadTemplateId): IO[FindTemplateResult] =
        templates.getOrElse(id, fail(s"Unexpected template $id")).pure[IO]

    val stored = new AlbumCompositionRepository.SpreadReader[IO]:
      override def findSpread(owner: AlbumId, id: SpreadId): IO[SpreadResult] = IO.defer(spreads.getOrElse(id, fail(s"Unexpected spread $id")))

    val writes = new SpreadRepository.SpreadEditWriter[IO]:
      override def replace(spread: Spread): IO[Unit] =
        refs.replacements.update(_ :+ spread) >> write
      override def replacePlacements(spread: SpreadId, placements: Vector[SpreadPlacement]): IO[Unit] =
        val request = (spread = spread, placements = placements)
        refs.placementWrites.update(_ :+ request) >> write
      override def replaceBleed(spread: SpreadId, edges: Map[PhotoSpreadSlotId, Set[SpreadEdge]]): IO[Unit] =
        val request = (spread = spread, edges = edges)
        refs.bleedWrites.update(_ :+ request) >> write

    val placements = new PhotoPlacementRepository.PlacementInspector[IO]:
      override def inspect(owner: AlbumId, maybeChapter: Option[ChapterId], photo: PhotoId): IO[InspectResult] =
        inspections.getOrElse((maybeChapter, photo), fail(s"Unexpected inspection of $photo in $maybeChapter"))

    given transaction: Transaction[IO, IO] with
      override def run[A](program: IO[A]): IO[A]     = program
      override def resolve[A](program: IO[A]): IO[A] = program

    SpreadEditor.make(layouts, stored, writes, placements).pure[IO]
