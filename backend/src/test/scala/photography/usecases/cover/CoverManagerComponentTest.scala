package photography.usecases.cover

import cats.effect.{IO, Ref}
import cats.data.NonEmptyVector
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.capabilities.{IdGenerator, Transaction}
import photography.capabilities.Transaction.{WritePlan, WriteResult}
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
  private val photo         = PhotoId(new UUID(0L, 4L))
  private val otherPhoto    = PhotoId(new UUID(0L, 5L))
  private val foreign       = PhotoId(new UUID(0L, 9L))
  private val fresh         = CoverPlacementId(new UUID(0L, 6L))
  private val otherId       = CoverPlacementId(new UUID(0L, 7L))
  private val initial       = PhotoTransform(Shift(x = 0.0, y = 0.0), mirrored = false, zoom = 1.0)
  private val adjusted      = PhotoTransform(Shift(x = 20.0, y = -10.0), mirrored = true, zoom = 4.0)
  private val first         = CoverPlacement(fresh, cover.front.id, photo, adjusted)
  private val second        = CoverPlacement(otherId, cover.back.id, otherPhoto, initial)
  private val specification =
    CoverSpecification.from(pageLimit = 30, width = 10000, height = 3000, spine = 200).fold(reason => fail(reason.description), identity)
  private val dimensions = CoverDimensions.fromSpecification(spreads = 0, specification)
  private val empty      = Composition(cover, placements = Vector.empty[CoverPlacement], dimensions = dimensions)

  test("should select cover dimensions from the current interior count and saved sizing catalog"):
    val small =
      CoverSpecification.from(pageLimit = 30, width = 10382, height = 3402, spine = 142).fold(reason => fail(reason.description), identity)
    val large =
      CoverSpecification.from(pageLimit = 130, width = 10557, height = 3402, spine = 366).fold(reason => fail(reason.description), identity)
    val catalog         = NonEmptyVector.of(large, small)
    val smallFrontOwned = (
      front = CoverPhotoFrame(x = 1228.8, width = 1262.88, height = 816.48),
      back = CoverPhotoFrame(x = 0.0, width = 1228.8, height = 816.48)
    )
    val smallBackOwned = (
      front = CoverPhotoFrame(x = 1262.88, width = 1228.8, height = 816.48),
      back = CoverPhotoFrame(x = 0.0, width = 1262.88, height = 816.48)
    )
    val largeFrontOwned = (
      front = CoverPhotoFrame(x = 1222.92, width = 1310.76, height = 816.48),
      back = CoverPhotoFrame(x = 0.0, width = 1222.92, height = 816.48)
    )
    val largeBackOwned = (
      front = CoverPhotoFrame(x = 1310.76, width = 1222.92, height = 816.48),
      back = CoverPhotoFrame(x = 0.0, width = 1310.76, height = 816.48)
    )
    val smallFrames = (frontOwned = smallFrontOwned, backOwned = smallBackOwned)
    val largeFrames = (frontOwned = largeFrontOwned, backOwned = largeBackOwned)
    val smallSize   = (specification = small, width = 2491.68, spineWidth = 34.08, spineStart = 1228.8, frames = smallFrames)
    val largeSize   = (specification = large, width = 2533.68, spineWidth = 87.84, spineStart = 1222.92, frames = largeFrames)
    val cases       = Vector(
      (count = 0: InteriorSpreadCount, size = smallSize, pageCount = 0L),
      (count = 15: InteriorSpreadCount, size = smallSize, pageCount = 30L),
      (count = 16: InteriorSpreadCount, size = largeSize, pageCount = 32L),
      (count = 65: InteriorSpreadCount, size = largeSize, pageCount = 130L),
      (count = 66: InteriorSpreadCount, size = largeSize, pageCount = 132L)
    )

    cases.traverse_ { row =>
      val refs       = Refs()
      val dimensions = CoverDimensions.fromSpecification(spreads = row.count, row.size.specification)
      val frames     = Vector(
        dimensions.frontFrame(SpineOwner.Front) -> row.size.frames.frontOwned.front,
        dimensions.backFrame(SpineOwner.Front)  -> row.size.frames.frontOwned.back,
        dimensions.frontFrame(SpineOwner.Back)  -> row.size.frames.backOwned.front,
        dimensions.backFrame(SpineOwner.Back)   -> row.size.frames.backOwned.back
      )

      for
        manager <- buildManager(refs, read = buildRead(empty, interiorSpreads = row.count, specifications = catalog))
        result  <- manager.read(cover.album)
      yield
        assertEquals(result, ReadResult.Found(empty.copy(dimensions = dimensions)))
        assertEquals(dimensions.pageCount, row.pageCount)
        assertEqualsDouble(dimensions.width, row.size.width, 0.000001)
        assertEqualsDouble(dimensions.height, 816.48, 0.000001)
        assertEqualsDouble(dimensions.spineWidth, row.size.spineWidth, 0.000001)
        assertEqualsDouble(dimensions.spineStart, row.size.spineStart, 0.000001)
        frames.foreach: (actual, expected) =>
          assertEqualsDouble(actual.x, expected.x, 0.000001)
          assertEqualsDouble(actual.width, expected.width, 0.000001)
          assertEqualsDouble(actual.height, expected.height, 0.000001)
    }

  final private case class InvalidSpecification(pageLimit: Int, width: Int, height: Int, spine: Int, rejection: CoverSpecification.Rejection)

  import CoverSpecification.Rejection

  Vector(
    InvalidSpecification(pageLimit = 0, width = 100, height = 50, spine = 10, Rejection.NonPositivePageLimit),
    InvalidSpecification(pageLimit = 30, width = 0, height = 50, spine = 10, Rejection.NonPositiveWidth),
    InvalidSpecification(pageLimit = 30, width = 100, height = 0, spine = 10, Rejection.NonPositiveHeight),
    InvalidSpecification(pageLimit = 30, width = 100, height = 50, spine = 0, Rejection.NonPositiveSpine),
    InvalidSpecification(pageLimit = 30, width = 100, height = 50, spine = 100, Rejection.SpineNotNarrowerThanArtwork)
  ).foreach: scenario =>
    test(s"should reject invalid persisted cover specification $scenario"):
      val specificationResult = CoverSpecification.from(scenario.pageLimit, scenario.width, scenario.height, scenario.spine)

      assertEquals(specificationResult, scenario.rejection.asLeft[CoverSpecification])

  test("should change either spine owner without changing either photograph or its framing"):
    val occupied = empty.copy(placements = Vector(first, second))
    val refs     = Refs()

    for
      manager <- buildManager(refs, read = buildRead(occupied))
      front   <- manager.setSpineOwner(cover.album, SpineOwner.Front)
      back    <- manager.setSpineOwner(cover.album, SpineOwner.Back)
      owners  <- refs.owners.get
    yield
      assertEquals(front, SetSpineOwnerResult.Saved(occupied.copy(cover = cover.copy(spineOwner = SpineOwner.Front))))
      assertEquals(back, SetSpineOwnerResult.Saved(occupied))
      assertEquals(owners, Vector((album = cover.album, owner = SpineOwner.Front), (album = cover.album, owner = SpineOwner.Back)))

  test("should initialize, replace, release and re-place photos without changing cover structure"):
    val placed   = empty.copy(placements = Vector(first.copy(transform = initial)))
    val replaced = empty.copy(placements = Vector(first.copy(photo = otherPhoto, transform = initial)))
    val refs     = Refs()

    for
      manager     <- buildManager(refs, read = buildReads(List(empty, placed, placed, replaced, empty)))
      saved       <- manager.edit(cover.album, Edit.Place(cover.front.id, photo))
      read        <- manager.read(cover.album)
      changed     <- manager.edit(cover.album, Edit.Place(cover.front.id, otherPhoto))
      removed     <- manager.edit(cover.album, Edit.Remove(fresh))
      freshResult <- manager.edit(cover.album, Edit.Place(cover.front.id, photo))
      writes      <- refs.replacements.get
      inspections <- refs.inspections.get
    yield
      assertEquals(saved, Result.Saved(placed))
      assertEquals(read, ReadResult.Found(placed))
      assertEquals(changed, Result.Saved(replaced))
      assertEquals(removed, Result.Saved(empty))
      assertEquals(freshResult, Result.Saved(placed))
      assertEquals(writes, Vector(placed, replaced, empty, placed).map(value => (album = cover.album, placements = value.placements)))
      assertEquals(inspections, Vector(photo, otherPhoto, photo).map(value => (album = cover.album, chapter = none[ChapterId], photo = value)))

  test("should retain transforms when moving or swapping and save completed adjustments"):
    val occupied = empty.copy(placements = Vector(first, second))
    val swapped  = occupied.copy(placements = Vector(first.copy(slot = cover.back.id), second.copy(slot = cover.front.id)))
    val changed  = swapped.copy(placements = Vector(first.copy(slot = cover.back.id), second.copy(slot = cover.front.id, transform = adjusted)))
    val released = changed.copy(placements = Vector(first.copy(slot = cover.back.id)))
    val refs     = Refs()

    for
      manager    <- buildManager(refs, read = buildReads(List(occupied, swapped, swapped, changed, released)))
      swap       <- manager.edit(cover.album, Edit.Move(fresh, cover.back.id))
      same       <- manager.edit(cover.album, Edit.Move(fresh, cover.back.id))
      adjustment <- manager.edit(cover.album, Edit.Adjust(otherId, adjusted))
      _          <- manager.edit(cover.album, Edit.Remove(otherId))
      move       <- manager.edit(cover.album, Edit.Move(fresh, cover.front.id))
      writes     <- refs.replacements.get
    yield
      assertEquals(swap, Result.Saved(swapped))
      assertEquals(same, swap)
      assertEquals(adjustment, Result.Saved(changed))
      assertEquals(move, Result.Saved(empty.copy(placements = Vector(first))))
      assertEquals(writes.map(_.placements), Vector(swapped.placements, swapped.placements, changed.placements, released.placements, Vector(first)))

  test("should reject stale slots, vanished sources and invalid zoom without changing saved state"):
    val occupied = empty.copy(placements = Vector(first))
    val stale    = CoverSlotId(new UUID(0L, 99L))
    val requests = Vector(
      Edit.Place(stale, otherPhoto)                -> PlacementRejection.SlotNotFound,
      Edit.Remove(otherId)                         -> PlacementRejection.PlacementNotFound,
      Edit.Move(otherId, cover.back.id)            -> PlacementRejection.PlacementNotFound,
      Edit.Move(fresh, stale)                      -> PlacementRejection.SlotNotFound,
      Edit.Adjust(otherId, initial)                -> PlacementRejection.PlacementNotFound,
      Edit.Adjust(fresh, initial.copy(zoom = 0.5)) -> PlacementRejection.InvalidTransform,
      Edit.Adjust(fresh, initial.copy(zoom = 6.0)) -> PlacementRejection.InvalidTransform
    )

    requests.traverse_ { case (request, failure) =>
      val refs = Refs()

      for
        manager <- buildManager(refs, read = buildRead(occupied))
        result  <- manager.edit(cover.album, request)
        writes  <- refs.replacements.get
      yield
        assertEquals(result, Result.Rejected(failure))
        assertEquals(writes, Vector.empty)
    }

  test("should reject wrong-owner, missing and already-used photos before persistence"):
    val responses = Vector(
      PhotoPlacementRepository.InspectResult.Found(inCollection = false, placed = false) -> PlacementRejection.PhotoNotInCollection,
      PhotoPlacementRepository.InspectResult.NotFound                                    -> PlacementRejection.PhotoNotInCollection,
      PhotoPlacementRepository.InspectResult.Found(inCollection = true, placed = true)   -> PlacementRejection.PhotoAlreadyUsed
    )
    responses.traverse_ { case (response, failure) =>
      val refs = Refs()

      for
        manager <- buildManager(refs, inspected = response.pure[IO])
        result  <- manager.edit(cover.album, Edit.Place(cover.front.id, foreign))
        calls   <- refs.inspections.get
        writes  <- refs.replacements.get
      yield
        assertEquals(result, Result.Rejected(failure))
        assertEquals(calls, Vector((album = cover.album, chapter = none[ChapterId], photo = foreign)))
        assertEquals(writes, Vector.empty)
    }

  test("should read and inspect before writing and preserve an already-used photo rejection"):
    val refs                = Refs()
    val inspectionResponses = List(
      PhotoPlacementRepository.InspectResult.Found(inCollection = true, placed = false),
      PhotoPlacementRepository.InspectResult.Found(inCollection = true, placed = true)
    )
    val responses = Ref.unsafe[IO, List[PhotoPlacementRepository.InspectResult]](inspectionResponses)
    val inspected = responses.getAndUpdate(_.drop(1)).flatMap(_.headOption.liftTo[IO](new AssertionError("Unexpected inspection")))

    for
      manager  <- buildManager(refs, inspected = inspected)
      outcomes <- Vector(cover.front.id, cover.back.id).traverse(slot => manager.edit(cover.album, Edit.Place(slot, photo)))
      writes   <- refs.replacements.get
      events   <- refs.events.get
    yield
      val saved       = outcomes.count { case Result.Saved(_) => true; case _ => false }
      val alreadyUsed = outcomes.count { case Result.Rejected(PlacementRejection.PhotoAlreadyUsed) => true; case _ => false }
      assertEquals(saved, 1)
      assertEquals(alreadyUsed, 1)
      assertEquals(writes.map(_.placements.map(_.photo)), Vector(Vector(photo)))
      assertEquals(events, Vector("read", "inspect", "replace", "read", "inspect"))

  test("should distinguish missing cover, check failures and uncertain writes without empty success"):
    val absent       = AlbumId(new UUID(0L, 99L))
    val refs         = Refs()
    val readFailure  = new IllegalStateException("read failed").raiseError[IO, CoverRepository.ReadResult]
    val writeFailure = new IllegalStateException("write failed")

    def buildWithInspectionFailure =
      buildManager(refs, inspected = new IllegalStateException("inspection failed").raiseError[IO, PhotoPlacementRepository.InspectResult])

    def buildWithWriteFailure =
      buildManager(
        refs,
        replaced = writeFailure.raiseError[IO, CoverRepository.ReplaceResult],
        ownerWrite = writeFailure.raiseError[IO, CoverRepository.SetSpineOwnerResult]
      )

    def buildWithMissingCover =
      buildManager(
        refs,
        replaced = CoverRepository.ReplaceResult.NotFound.pure[IO],
        ownerWrite = CoverRepository.SetSpineOwnerResult.NotFound.pure[IO]
      )

    for
      manager          <- buildManager(refs, read = CoverRepository.ReadResult.NotFound.pure[IO])
      absentManager    <- buildManager(refs, read = CoverRepository.ReadResult.NotFound.pure[IO])
      broken           <- buildManager(refs, read = readFailure)
      uninspectable    <- buildWithInspectionFailure
      unwritable       <- buildWithWriteFailure
      vanished         <- buildWithMissingCover
      absentRead       <- manager.read(absent)
      absentEdit       <- absentManager.edit(absent, Edit.Place(cover.front.id, photo))
      failedRead       <- broken.read(cover.album)
      failedEdit       <- broken.edit(cover.album, Edit.Place(cover.front.id, photo))
      failedInspection <- uninspectable.edit(cover.album, Edit.Place(cover.front.id, photo))
      uncertainEdit    <- unwritable.edit(cover.album, Edit.Place(cover.front.id, photo))
      vanishedWrite    <- vanished.edit(cover.album, Edit.Place(cover.front.id, photo))
      absentOwner      <- manager.setSpineOwner(absent, SpineOwner.Front)
      failedOwnerRead  <- broken.setSpineOwner(cover.album, SpineOwner.Front)
      uncertainOwner   <- unwritable.setSpineOwner(cover.album, SpineOwner.Front)
      vanishedOwner    <- vanished.setSpineOwner(cover.album, SpineOwner.Front)
    yield
      assertEquals(absentRead, ReadResult.CoverNotFound)
      assertEquals(absentEdit, Result.CoverNotFound)
      assertEquals(failedRead, ReadResult.Failed)
      assertEquals(failedEdit, Result.Failed)
      assertEquals(failedInspection, Result.Failed)
      assertEquals(uncertainEdit, Result.Uncertain)
      assertEquals(vanishedWrite, Result.CoverNotFound)
      assertEquals(absentOwner, SetSpineOwnerResult.CoverNotFound)
      assertEquals(failedOwnerRead, SetSpineOwnerResult.Failed)
      assertEquals(uncertainOwner, SetSpineOwnerResult.Uncertain)
      assertEquals(vanishedOwner, SetSpineOwnerResult.CoverNotFound)

  final private case class Refs():
    val events: Ref[IO, Vector[String]]                                                            = Ref.unsafe(Vector.empty)
    val reads: Ref[IO, Vector[AlbumId]]                                                            = Ref.unsafe(Vector.empty)
    val owners: Ref[IO, Vector[(album: AlbumId, owner: SpineOwner)]]                               = Ref.unsafe(Vector.empty)
    val replacements: Ref[IO, Vector[(album: AlbumId, placements: Vector[CoverPlacement])]]        = Ref.unsafe(Vector.empty)
    val inspections: Ref[IO, Vector[(album: AlbumId, chapter: Option[ChapterId], photo: PhotoId)]] = Ref.unsafe(Vector.empty)

  private def buildManager(
      refs: Refs,
      read: IO[CoverRepository.ReadResult] = buildRead(empty),
      inspected: IO[PhotoPlacementRepository.InspectResult] =
        PhotoPlacementRepository.InspectResult.Found(inCollection = true, placed = false).pure[IO],
      replaced: IO[CoverRepository.ReplaceResult] = CoverRepository.ReplaceResult.Replaced.pure[IO],
      ownerWrite: IO[CoverRepository.SetSpineOwnerResult] = CoverRepository.SetSpineOwnerResult.Updated.pure[IO]
  ) =
    val reading    = read
    val repository = new CoverRepository[IO]:
      override def setSpineOwner(album: AlbumId, owner: SpineOwner): IO[CoverRepository.SetSpineOwnerResult] =
        refs.owners.update(_.appended((album = album, owner = owner))) >> ownerWrite
      override def read(album: AlbumId): IO[CoverRepository.ReadResult] =
        refs.reads.update(_ :+ album) >> refs.events.update(_ :+ "read") >> IO.cede >> reading
      override def replace(album: AlbumId, placements: Vector[CoverPlacement]): IO[CoverRepository.ReplaceResult] =
        refs.replacements.update(_.appended((album = album, placements = placements))) >> refs.events.update(_ :+ "replace") >> replaced
    val photos = new PhotoPlacementRepository[IO]:
      override def findPlacedPhotos(chapter: ChapterId): IO[PhotoPlacementRepository.FindResult] =
        new AssertionError("Unexpected chapter inventory").raiseError[IO, PhotoPlacementRepository.FindResult]
      override def inspect(album: AlbumId, maybeChapter: Option[ChapterId], requested: PhotoId): IO[PhotoPlacementRepository.InspectResult] =
        refs.inspections.update(_.appended((album = album, chapter = maybeChapter, photo = requested))) >> refs.events.update(_ :+ "inspect") >>
          inspected
    given IdGenerator[IO] with
      override def generateId: IO[UUID] = fresh.value.pure[IO]
    given Transaction.Checked[IO, IO] with
      override def run[A](program: IO[A]): IO[A]                                       = program
      override def resolve[A](program: IO[A]): IO[A]                                   = program
      override def runCheckedWrite[A](check: IO[WritePlan[IO, A]]): IO[WriteResult[A]] =
        check.attempt.flatMap:
          case Left(cause)                     => WriteResult.Failed[A](cause).pure[IO]
          case Right(WritePlan.Skip(outcome))  => WriteResult.Completed(outcome).pure[IO]
          case Right(WritePlan.Proceed(write)) =>
            write.attempt.map(_.fold(WriteResult.Uncertain[A](_), WriteResult.Completed(_)))
    CoverManager.make[IO, IO](repository, photos).pure[IO]

  private def buildRead(
      composition: Composition,
      interiorSpreads: InteriorSpreadCount = 0,
      specifications: NonEmptyVector[CoverSpecification] = NonEmptyVector.one(specification)
  ) =
    CoverRepository.ReadResult.Found(CoverRepository.Stored(composition.cover, composition.placements, interiorSpreads, specifications)).pure[IO]

  private def buildReads(compositions: List[Composition]) =
    val responses = Ref.unsafe[IO, List[Composition]](compositions)
    responses.getAndUpdate(_.drop(1)).flatMap(_.headOption.liftTo[IO](new AssertionError("Unexpected cover read"))).flatMap(buildRead(_))
