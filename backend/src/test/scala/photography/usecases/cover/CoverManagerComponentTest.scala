package photography.usecases.cover

import cats.effect.{IO, Ref}
import cats.effect.std.Queue
import cats.data.NonEmptyVector
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.capabilities.{IdGenerator, Transaction}
import photography.domain.album.{AlbumId, ChapterId, PhotoId, InteriorSpreadCount}
import photography.domain.layout.*
import photography.ports.cover.CoverRepository
import photography.ports.photo.PhotoPlacementRepository
import photography.usecases.cover.CoverManager.*
import java.util.UUID

class CoverManagerComponentTest extends CatsEffectSuite:
  private given Logger[IO] = Slf4jLogger.getLogger[IO]
  private val cover        = Cover(
    AlbumId(new UUID(0L, 1L)),
    SpineOwner.Back,
    CoverSlot(CoverSlotId(new UUID(0L, 2L))),
    CoverSlot(CoverSlotId(new UUID(0L, 3L)))
  )
  private val photo          = PhotoId(new UUID(0L, 4L))
  private val otherPhoto     = PhotoId(new UUID(0L, 5L))
  private val foreign        = PhotoId(new UUID(0L, 9L))
  private val fresh          = CoverPlacementId(new UUID(0L, 6L))
  private val otherId        = CoverPlacementId(new UUID(0L, 7L))
  private val initial        = PhotoTransform(Shift(x = 0.0, y = 0.0), mirrored = false, zoom = 1.0)
  private val adjusted       = PhotoTransform(Shift(x = 20.0, y = -10.0), mirrored = true, zoom = 4.0)
  private val first          = CoverPlacement(fresh, cover.front.id, photo, adjusted)
  private val second         = CoverPlacement(otherId, cover.back.id, otherPhoto, initial)
  private val specification  = CoverSpecification.from(pageLimit = 30, width = 10000, height = 3000, spine = 200).fold(fail(_), identity)
  private val specifications = NonEmptyVector.one(specification)
  private val dimensions     = CoverDimensions.forSpreads(spreads = 0, specifications)
  private val empty          = Composition(cover, placements = Vector.empty[CoverPlacement], dimensions = dimensions)
  private val storedCover    = CoverRepository.Stored(cover, placements = Vector.empty[CoverPlacement], interiorSpreads = 0, specifications)

  test("should select cover dimensions from the current interior count and saved sizing catalog"):
    val expanded = CoverSpecification.from(pageLimit = 36, width = 10100, height = 3000, spine = 250).fold(fail(_), identity)
    val catalog  = NonEmptyVector.of(expanded, specification)
    val cases    = Vector[InteriorSpreadCount](0, 15, 16, 65)

    cases.traverse_ { count =>
      val saved                 = CoverRepository.ReadResult.Found(storedCover.copy(interiorSpreads = count, specifications = catalog))
      val manager               = buildManager(Refs(), coverRead = saved)
      val expectedSpecification = if count <= 15 then specification else expanded
      val expected              = empty.copy(dimensions = CoverDimensions.forSpreads(count, NonEmptyVector.one(expectedSpecification)))

      manager.read(cover.album).map(result => assertEquals(result, ReadResult.Found(expected)))
    }

  test("should change either spine owner without changing either photograph or its framing"):
    val occupied = empty.copy(placements = Vector(first, second))
    val saved    = CoverRepository.ReadResult.Found(storedCover.copy(placements = occupied.placements))
    val refs     = Refs()
    val manager  = buildManager(refs, coverRead = saved)

    for
      front  <- manager.setSpineOwner(cover.album, SpineOwner.Front)
      back   <- manager.setSpineOwner(cover.album, SpineOwner.Back)
      owners <- refs.owners.get
    yield
      assertEquals(front, SetSpineOwnerResult.Saved(occupied.copy(cover = cover.copy(spineOwner = SpineOwner.Front))))
      assertEquals(back, SetSpineOwnerResult.Saved(occupied))
      assertEquals(owners, Vector((album = cover.album, owner = SpineOwner.Front), (album = cover.album, owner = SpineOwner.Back)))

  test("should initialize, replace, release and re-place photos without changing cover structure"):
    val placed      = empty.copy(placements = Vector(first.copy(transform = initial)))
    val replaced    = empty.copy(placements = Vector(first.copy(photo = otherPhoto, transform = initial)))
    val refs        = Refs()
    val savedCovers = List(empty, placed, placed, replaced, empty).map[CoverRepository.ReadResult]: current =>
      CoverRepository.ReadResult.Found(storedCover.copy(placements = current.placements))

    Queue.unbounded[IO, CoverRepository.ReadResult].flatMap: covers =>
      Queue.unbounded[IO, PhotoId].flatMap: inspectedPhotos =>
        val coverRead                   = covers.tryTake.flatMap(_.liftTo[IO](new AssertionError("Unarranged cover read")))
        def inspect(requested: PhotoId) =
          inspectedPhotos.tryTake.flatMap:
            case Some(expected) if requested.value === expected.value => availablePhoto.pure[IO]
            case _                                                    => rejectInspection(requested)
        val manager = buildManager(refs, coverRead = coverRead, inspections = Map(photo -> inspect(photo), otherPhoto -> inspect(otherPhoto)))

        for
          _            <- savedCovers.traverse_(covers.offer)
          _            <- List(photo, otherPhoto, photo).traverse_(inspectedPhotos.offer)
          saved        <- manager.edit(cover.album, Edit.Place(cover.front.id, photo))
          read         <- manager.read(cover.album)
          changed      <- manager.edit(cover.album, Edit.Place(cover.front.id, otherPhoto))
          removed      <- manager.edit(cover.album, Edit.Remove(fresh))
          freshResult  <- manager.edit(cover.album, Edit.Place(cover.front.id, photo))
          replacements <- refs.replacements.get
        yield
          assertEquals(saved, Result.Saved(placed))
          assertEquals(read, ReadResult.Found(placed))
          assertEquals(changed, Result.Saved(replaced))
          assertEquals(removed, Result.Saved(empty))
          assertEquals(freshResult, Result.Saved(placed))
          assertEquals(replacements, Vector(placed, replaced, empty, placed).map(value => (album = cover.album, placements = value.placements)))

  test("should retain transforms when moving or swapping and save completed adjustments"):
    val occupied    = empty.copy(placements = Vector(first, second))
    val swapped     = occupied.copy(placements = Vector(first.copy(slot = cover.back.id), second.copy(slot = cover.front.id)))
    val changed     = swapped.copy(placements = Vector(first.copy(slot = cover.back.id), second.copy(slot = cover.front.id, transform = adjusted)))
    val released    = changed.copy(placements = Vector(first.copy(slot = cover.back.id)))
    val refs        = Refs()
    val savedCovers = List(occupied, swapped, swapped, changed, released).map[CoverRepository.ReadResult]: current =>
      CoverRepository.ReadResult.Found(storedCover.copy(placements = current.placements))

    Queue.unbounded[IO, CoverRepository.ReadResult].flatMap: covers =>
      val coverRead = covers.tryTake.flatMap(_.liftTo[IO](new AssertionError("Unarranged cover read")))
      val manager   = buildManager(refs, coverRead = coverRead)

      for
        _            <- savedCovers.traverse_(covers.offer)
        swap         <- manager.edit(cover.album, Edit.Move(fresh, cover.back.id))
        same         <- manager.edit(cover.album, Edit.Move(fresh, cover.back.id))
        adjustment   <- manager.edit(cover.album, Edit.Adjust(otherId, adjusted))
        removal      <- manager.edit(cover.album, Edit.Remove(otherId))
        move         <- manager.edit(cover.album, Edit.Move(fresh, cover.front.id))
        replacements <- refs.replacements.get
      yield
        assertEquals(swap, Result.Saved(swapped))
        assertEquals(same, swap)
        assertEquals(adjustment, Result.Saved(changed))
        assertEquals(removal, Result.Saved(released))
        assertEquals(move, Result.Saved(empty.copy(placements = Vector(first))))
        val expected = Vector(swapped.placements, swapped.placements, changed.placements, released.placements, Vector(first))
        assertEquals(replacements, expected.map(placements => (album = cover.album, placements = placements)))

  test("should reject stale slots, vanished sources and invalid zoom without changing saved state"):
    val saved    = CoverRepository.ReadResult.Found(storedCover.copy(placements = Vector(first)))
    val stale    = CoverSlotId(new UUID(0L, 99L))
    val requests = Vector(
      Edit.Place(stale, photo)                     -> Failure.SlotNotFound,
      Edit.Remove(otherId)                         -> Failure.PlacementNotFound,
      Edit.Move(otherId, cover.back.id)            -> Failure.PlacementNotFound,
      Edit.Move(fresh, stale)                      -> Failure.SlotNotFound,
      Edit.Adjust(otherId, initial)                -> Failure.PlacementNotFound,
      Edit.Adjust(fresh, initial.copy(zoom = 0.5)) -> Failure.InvalidTransform,
      Edit.Adjust(fresh, initial.copy(zoom = 6.0)) -> Failure.InvalidTransform
    )

    requests.traverse_ { case (request, failure) =>
      val refs = Refs()

      for
        result       <- buildManager(refs, coverRead = saved).edit(cover.album, request)
        replacements <- refs.replacements.get
      yield
        assertEquals(result, Result.Rejected(failure))
        assertEquals(replacements, Vector.empty)
    }

  test("should reject wrong-owner, missing and already-used photos before persistence"):
    val responses = Vector(
      PhotoPlacementRepository.InspectResult.Found(inCollection = false, placed = false) -> Failure.PhotoNotInCollection,
      PhotoPlacementRepository.InspectResult.NotFound                                    -> Failure.PhotoNotInCollection,
      PhotoPlacementRepository.InspectResult.Found(inCollection = true, placed = true)   -> Failure.PhotoAlreadyUsed
    )
    responses.traverse_ { case (response, failure) =>
      val refs    = Refs()
      val manager = buildManager(refs, inspections = Map(foreign -> response))

      for
        result       <- manager.edit(cover.album, Edit.Place(cover.front.id, foreign))
        replacements <- refs.replacements.get
      yield
        assertEquals(result, Result.Rejected(failure))
        assertEquals(replacements, Vector.empty)
    }

  test("should preserve the first placement when the same photograph is already in use"):
    val refs               = Refs()
    val inspectionOutcomes = List(
      PhotoPlacementRepository.InspectResult.Found(inCollection = true, placed = false),
      PhotoPlacementRepository.InspectResult.Found(inCollection = true, placed = true)
    )

    Queue.unbounded[IO, PhotoPlacementRepository.InspectResult].flatMap: inspections =>
      val inspection = inspections.tryTake.flatMap(_.liftTo[IO](new AssertionError("Unarranged photo inspection")))
      val manager    = buildManager(refs, inspections = Map(photo -> inspection))

      for
        _            <- inspectionOutcomes.traverse_(inspections.offer)
        outcomes     <- Vector(cover.front.id, cover.back.id).traverse(slot => manager.edit(cover.album, Edit.Place(slot, photo)))
        replacements <- refs.replacements.get
      yield
        val placements = Vector(first.copy(transform = initial))
        assertEquals(outcomes, Vector(Result.Saved(empty.copy(placements = placements)), Result.Rejected(Failure.PhotoAlreadyUsed)))
        assertEquals(replacements, Vector((album = cover.album, placements = placements)))

  test("should distinguish missing cover and read, inspection or write failures without empty success"):
    val absent            = AlbumId(new UUID(0L, 99L))
    val refs              = Refs()
    val readFailure       = new IllegalStateException("read failed").raiseError[IO, CoverRepository.ReadResult]
    val writeFailure      = new IllegalStateException("write failed")
    val inspectionFailure = new IllegalStateException("inspection failed").raiseError[IO, PhotoPlacementRepository.InspectResult]
    val placePhoto        = Edit.Place(cover.front.id, photo)
    val missingCover      = buildManager(refs, coverRead = CoverRepository.ReadResult.NotFound)
    val failingReads      = buildManager(refs, coverRead = readFailure)
    val failingWrites     = buildManager(
      refs,
      replaced = writeFailure.raiseError[IO, CoverRepository.ReplaceResult],
      ownerWrite = writeFailure.raiseError[IO, CoverRepository.SetSpineOwnerResult]
    )
    val missingOnWrite = buildManager(
      refs,
      replaced = CoverRepository.ReplaceResult.NotFound,
      ownerWrite = CoverRepository.SetSpineOwnerResult.NotFound
    )

    for
      absentRead       <- missingCover.read(absent)
      absentEdit       <- missingCover.edit(absent, Edit.Place(cover.front.id, photo))
      failedRead       <- failingReads.read(cover.album)
      failedEdit       <- failingReads.edit(cover.album, Edit.Place(cover.front.id, photo))
      failedInspection <- buildManager(refs, inspections = Map(photo -> inspectionFailure)).edit(cover.album, placePhoto)
      failedWrite      <- failingWrites.edit(cover.album, Edit.Place(cover.front.id, photo))
      vanishedWrite    <- missingOnWrite.edit(cover.album, Edit.Place(cover.front.id, photo))
      absentOwner      <- missingCover.setSpineOwner(absent, SpineOwner.Front)
      failedOwnerRead  <- failingReads.setSpineOwner(cover.album, SpineOwner.Front)
      failedOwnerWrite <- failingWrites.setSpineOwner(cover.album, SpineOwner.Front)
      vanishedOwner    <- missingOnWrite.setSpineOwner(cover.album, SpineOwner.Front)
    yield
      assertEquals(absentRead, ReadResult.CoverNotFound)
      assertEquals(absentEdit, Result.CoverNotFound)
      assertEquals(failedRead, ReadResult.Failed)
      assertEquals(failedEdit, Result.Failed)
      assertEquals(failedInspection, Result.Failed)
      assertEquals(failedWrite, Result.Failed)
      assertEquals(vanishedWrite, Result.CoverNotFound)
      assertEquals(absentOwner, SetSpineOwnerResult.CoverNotFound)
      assertEquals(failedOwnerRead, SetSpineOwnerResult.Failed)
      assertEquals(failedOwnerWrite, SetSpineOwnerResult.Failed)
      assertEquals(vanishedOwner, SetSpineOwnerResult.CoverNotFound)

  final private case class Refs():
    val owners: Ref[IO, Vector[(album: AlbumId, owner: SpineOwner)]]                        = Ref.unsafe(Vector.empty)
    val replacements: Ref[IO, Vector[(album: AlbumId, placements: Vector[CoverPlacement])]] = Ref.unsafe(Vector.empty)

  private def availablePhoto = PhotoPlacementRepository.InspectResult.Found(inCollection = true, placed = false)

  private def rejectInspection(photo: PhotoId) =
    new AssertionError(s"Unexpected inspection for ${photo.value}").raiseError[IO, PhotoPlacementRepository.InspectResult]

  private def buildManager(
      refs: Refs,
      coverRead: CoverRepository.ReadResult | IO[CoverRepository.ReadResult] = CoverRepository.ReadResult.Found(storedCover),
      inspections: Map[PhotoId, PhotoPlacementRepository.InspectResult | IO[PhotoPlacementRepository.InspectResult]] = Map(photo -> availablePhoto),
      replaced: CoverRepository.ReplaceResult | IO[CoverRepository.ReplaceResult] = CoverRepository.ReplaceResult.Replaced,
      ownerWrite: CoverRepository.SetSpineOwnerResult | IO[CoverRepository.SetSpineOwnerResult] = CoverRepository.SetSpineOwnerResult.Updated
  ) =
    val repository = new CoverRepository[IO]:
      override def setSpineOwner(album: AlbumId, owner: SpineOwner): IO[CoverRepository.SetSpineOwnerResult] =
        refs.owners.update(_.appended((album = album, owner = owner))) >> {
          ownerWrite match
            case value: CoverRepository.SetSpineOwnerResult      => value.pure[IO]
            case effect: IO[CoverRepository.SetSpineOwnerResult] => effect
        }
      override def read(album: AlbumId): IO[CoverRepository.ReadResult] =
        coverRead match
          case value: CoverRepository.ReadResult      => value.pure[IO]
          case effect: IO[CoverRepository.ReadResult] => effect
      override def replace(album: AlbumId, placements: Vector[CoverPlacement]): IO[CoverRepository.ReplaceResult] =
        refs.replacements.update(_.appended((album = album, placements = placements))) >> {
          replaced match
            case value: CoverRepository.ReplaceResult      => value.pure[IO]
            case effect: IO[CoverRepository.ReplaceResult] => effect
        }
    val photos = new PhotoPlacementRepository[IO]:
      override def findPlacedPhotos(chapter: ChapterId): IO[PhotoPlacementRepository.FindResult] =
        new AssertionError("Unexpected chapter inventory").raiseError[IO, PhotoPlacementRepository.FindResult]
      override def inspect(album: AlbumId, maybeChapter: Option[ChapterId], requested: PhotoId): IO[PhotoPlacementRepository.InspectResult] =
        if album.value === cover.album.value && maybeChapter.isEmpty then
          inspections.getOrElse(requested, rejectInspection(requested)) match
            case value: PhotoPlacementRepository.InspectResult      => value.pure[IO]
            case effect: IO[PhotoPlacementRepository.InspectResult] => effect
        else rejectInspection(requested)
    given IdGenerator[IO] with
      override def generateId: IO[UUID] = fresh.value.pure[IO]
    given Transaction[IO, IO] with
      override def run[A](program: IO[A]): IO[A]     = program
      override def resolve[A](program: IO[A]): IO[A] = program
    CoverManager.make[IO, IO](repository, photos)
