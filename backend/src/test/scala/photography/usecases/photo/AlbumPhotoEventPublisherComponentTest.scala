package photography.usecases.photo

import cats.effect.Deferred
import cats.effect.IO
import cats.effect.std.Queue
import cats.syntax.all.*
import fs2.Stream
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.capabilities.IdGenerator
import photography.domain.album.*
import photography.ports.album.AlbumRepository.Failure
import photography.ports.album.AlbumRepository.Metadata
import photography.ports.album.AlbumRepository.MetadataReader
import photography.ports.album.AlbumRepository.MetadataResult
import photography.usecases.photo.AlbumPhotoEventPublisher.Event
import photography.usecases.photo.AlbumPhotoEventPublisher.SubscribeResult

import java.time.Instant
import java.util.UUID

final class AlbumPhotoEventPublisherComponentTest extends CatsEffectSuite:
  private given Logger[IO] = Slf4jLogger.getLogger[IO]
  private val album        = AlbumId(new UUID(0L, 1L))
  private val chapter      = ChapterId(new UUID(0L, 2L))
  private val other        = ChapterId(new UUID(0L, 3L))
  private val saved        = Metadata(album, year = 2026, title = "Delivery", synopsis = "", Author.all, Instant.EPOCH)

  Vector(
    (metadata = MetadataResult.NotFound, expected = SubscribeResult.AlbumNotFound[IO]()),
    (metadata = MetadataResult.Failed(Failure.DatabaseFailure), expected = SubscribeResult.Failed[IO]())
  ).foreach { case (metadata, expected) =>
    test(s"should return $expected for $metadata before allocating a subscription"):
      for
        eventPublisher <- buildPublisher(metadata.pure[IO])
        subscribed     <- eventPublisher.subscribe(album)
      yield assertEquals(subscribed, expected)
  }

  test("should expose unexpected metadata acquisition failure before allocating a subscription"):
    buildPublisher(new IllegalStateException("lookup").raiseError[IO, MetadataResult]).flatMap(_.subscribe(album))
      .map(result => assertEquals(result, SubscribeResult.Failed[IO]()))

  test("should register before acknowledgement, coalesce chapter changes, isolate albums and release canceled subscribers"):
    for
      eventPublisher  <- buildPublisher(MetadataResult.Found(saved).pure[IO])
      stream          <- eventPublisher.subscribe(album)
      received        <- Queue.unbounded[IO, Event]
      acknowledged    <- Deferred[IO, Unit]
      release         <- Deferred[IO, Unit]
      worker          <- readEvents(stream).evalMap(event => received.offer(event) >> acknowledge(event, acknowledged, release)).compile.drain.start
      _               <- acknowledged.get
      _               <- (1 to 100).toVector.traverse_(_ => eventPublisher.publishInventoryChange(album, chapter))
      _               <- eventPublisher.publishInventoryChange(album, other)
      _               <- eventPublisher.publishInventoryChange(AlbumId(new UUID(0L, 9L)), ChapterId(new UUID(0L, 10L)))
      _               <- release.complete(())
      first           <- received.take
      pending         <- Vector.fill(2)(()).traverse(_ => received.take)
      _               <- worker.cancel
      _               <- eventPublisher.publishInventoryChange(album, chapter)
      maybeExtraEvent <- received.tryTake
    yield
      assertEquals(first, Event.Subscribed)
      assertEquals(pending.toSet, Set(Event.InventoryChanged(chapter), Event.InventoryChanged(other)))
      assertEquals(maybeExtraEvent, None)

  test("should keep a fast subscriber responsive while another is blocked and after it disconnects"):
    val ids = List(new UUID(0L, 100L), new UUID(0L, 101L))

    Queue.unbounded[IO, UUID].flatMap: subscriptionIds =>
      val generatedId = subscriptionIds.tryTake.flatMap(_.liftTo[IO](new AssertionError("Unarranged subscription ID")))

      for
        _               <- ids.traverse_(subscriptionIds.offer)
        eventPublisher  <- buildPublisher(MetadataResult.Found(saved).pure[IO], generatedId = generatedId)
        slow            <- eventPublisher.subscribe(album)
        fast            <- eventPublisher.subscribe(album)
        blocked         <- Deferred[IO, Unit]
        ready           <- Deferred[IO, Unit]
        received        <- Queue.unbounded[IO, Event]
        stalled         <- readEvents(slow).evalMap(_ => blocked.complete(()).void >> IO.never[Unit]).compile.drain.start
        worker          <- readEvents(fast).evalMap(event => received.offer(event) >> ready.complete(()).void).compile.drain.start
        _               <- blocked.get
        _               <- ready.get
        _               <- eventPublisher.publishInventoryChange(album, chapter)
        acknowledgement <- received.take
        first           <- received.take
        _               <- stalled.cancel
        _               <- eventPublisher.publishInventoryChange(album, other)
        second          <- received.take
        _               <- worker.cancel
      yield
        assertEquals(acknowledgement, Event.Subscribed)
        assertEquals(first, Event.InventoryChanged(chapter))
        assertEquals(second, Event.InventoryChanged(other))

  private def readEvents(result: SubscribeResult[IO]) = result match
    case SubscribeResult.Opened(events) => events
    case _                              => Stream.raiseError[IO](new AssertionError("Expected subscription"))

  private def acknowledge(event: Event, acknowledged: Deferred[IO, Unit], release: Deferred[IO, Unit]) = event match
    case Event.Subscribed => acknowledged.complete(()).void >> release.get
    case _                => IO.unit

  private def buildPublisher(
      metadata: IO[MetadataResult],
      generatedId: IO[UUID] = new UUID(0L, 100L).pure[IO]
  ) =
    given IdGenerator[IO] with
      override def generateId: IO[UUID] = generatedId
    val albums = new MetadataReader[IO]:
      override def readMetadata(id: AlbumId): IO[MetadataResult] = metadata
    AlbumPhotoEventPublisher.make(albums)
