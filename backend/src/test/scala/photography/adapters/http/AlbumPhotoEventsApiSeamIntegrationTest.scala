package photography.adapters.http

import cats.effect.{IO, Ref, Resource}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import fs2.Stream
import munit.CatsEffectSuite
import org.http4s.{MediaType, Request, ServerSentEvent, Status, Uri}
import org.typelevel.ci.CIString
import photography.domain.album.{AlbumId, ChapterId}
import photography.usecases.photo.AlbumPhotoEventPublisher
import photography.usecases.photo.AlbumPhotoEventPublisher.{Event, SubscribeResult}
import java.util.UUID

final class AlbumPhotoEventsApiSeamIntegrationTest extends CatsEffectSuite:
  private val album   = AlbumId(new UUID(0L, 1L))
  private val chapter = ChapterId(new UUID(0L, 2L))
  private val uri     = Uri.unsafeFromString(s"/api/albums/${album.value}/photo-events")

  test("should encode exact events, heartbeat and uncached unbuffered headers and release the stream on disconnect"):
    val refs         = Refs()
    val subscription = Resource.make(IO.unit)(_ => refs.subscriptionReleased.set(true))
    val albumEvents  = Stream.resource(subscription) >>
      (Stream.emits(Vector(Event.Subscribed, Event.InventoryChanged(chapter))) ++ Stream.never[IO])
    val publisher = buildPublisher(refs, SubscribeResult.Opened(albumEvents))

    TestControl.executeEmbed {
      for
        response             <- PublicRoutes(AlbumPhotoEventsApi.make(publisher)).orNotFound.run(Request[IO](uri = uri))
        streamedEvents       <- response.body.through(ServerSentEvent.decoder[IO]).take(3).compile.toVector
        subscriptionReleased <- refs.subscriptionReleased.get
        requested            <- refs.subscriptions.get
      yield
        assertEquals(response.status, Status.Ok)
        assertEquals(response.contentType.map(_.mediaType), MediaType.`text/event-stream`.some)
        assertEquals(response.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
        assertEquals(response.headers.get(CIString("X-Accel-Buffering")).map(_.head.value), "no".some)
        assertEquals(streamedEvents.flatMap(_.eventType), Vector("subscribed", "inventory-changed"))
        assertEquals(streamedEvents.flatMap(_.data), Vector("{}", s"""{"chapterId":"${chapter.value}"}"""))
        assert(streamedEvents.exists(_.comment.nonEmpty))
        assert(subscriptionReleased)
        assertEquals(requested, Vector(album))
    }

  test("should reject invalid albums and failed validation before opening a stream"):
    Vector(
      SubscribeResult.AlbumNotFound[IO]() -> Status.NotFound,
      SubscribeResult.Failed[IO]()        -> Status.InternalServerError
    ).traverse_ { case (result, expectedStatus) =>
      val refs = Refs()
      val app  = PublicRoutes(AlbumPhotoEventsApi.make(buildPublisher(refs, result))).orNotFound

      for
        response  <- app.run(Request[IO](uri = uri))
        body      <- response.as[String]
        malformed <- app.run(Request[IO](uri = Uri.unsafeFromString("/api/albums/not-an-id/photo-events")))
        requested <- refs.subscriptions.get
      yield
        assertEquals(response.status, expectedStatus)
        val expectedError = if expectedStatus === Status.NotFound then """{"code":"album_not_found"}""" else """{"code":"service_failure"}"""
        assertEquals(body, expectedError)
        assertEquals(malformed.status, Status.NotFound)
        assertEquals(requested, Vector(album))
    }

  final private case class Refs():
    val subscriptionReleased: Ref[IO, Boolean]  = Ref.unsafe(a = false)
    val subscriptions: Ref[IO, Vector[AlbumId]] = Ref.unsafe(Vector.empty)

  private def buildPublisher(refs: Refs, result: SubscribeResult[IO]) =
    new AlbumPhotoEventPublisher[IO]:
      override def subscribe(id: AlbumId): IO[SubscribeResult[IO]]                   = refs.subscriptions.update(_ :+ id).as(result)
      override def publishInventoryChange(id: AlbumId, chapter: ChapterId): IO[Unit] =
        new AssertionError("Unexpected invalidation").raiseError[IO, Unit]
