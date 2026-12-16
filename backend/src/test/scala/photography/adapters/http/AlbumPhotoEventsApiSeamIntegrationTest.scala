package photography.adapters.http

import cats.effect.IO
import cats.effect.Ref
import cats.effect.Resource
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import fs2.Stream
import munit.CatsEffectSuite
import org.http4s.MediaType
import org.http4s.Request
import org.http4s.ServerSentEvent
import org.http4s.Status
import org.http4s.Uri
import org.typelevel.ci.CIString
import photography.domain.album.AlbumId
import photography.domain.album.ChapterId
import photography.usecases.photo.AlbumPhotoEventPublisher
import photography.usecases.photo.AlbumPhotoEventPublisher.Event
import photography.usecases.photo.AlbumPhotoEventPublisher.SubscribeResult

import java.util.UUID

final class AlbumPhotoEventsApiSeamIntegrationTest extends CatsEffectSuite:
  private val album   = AlbumId(new UUID(0L, 1L))
  private val chapter = ChapterId(new UUID(0L, 2L))
  private val uri     = Uri.unsafeFromString(s"/api/albums/${album.value}/photo-events")

  test("should encode exact events, heartbeat and uncached unbuffered headers and release the stream on disconnect"):
    TestControl.executeEmbed {
      Ref.of[IO, Boolean](false).flatMap { released =>
        val events = Stream.resource(Resource.make(IO.unit)(_ => released.set(true))) >>
          (Stream.emits(Vector(Event.Subscribed, Event.InventoryChanged(chapter))) ++ Stream.never[IO])
        val app = PublicRoutes(buildApi(SubscribeResult.Opened(events))).orNotFound

        for
          response             <- app.run(Request[IO](uri = uri))
          streamedEvents       <- response.body.through(ServerSentEvent.decoder[IO]).take(3).compile.toVector
          subscriptionReleased <- released.get
        yield
          assertEquals(response.status, Status.Ok)
          assertEquals(response.contentType.map(_.mediaType), MediaType.`text/event-stream`.some)
          assertEquals(response.headers.get(CIString("Cache-Control")).map(_.head.value), "no-store".some)
          assertEquals(response.headers.get(CIString("X-Accel-Buffering")).map(_.head.value), "no".some)
          assertEquals(streamedEvents.flatMap(_.eventType), Vector("subscribed", "inventory-changed"))
          assertEquals(streamedEvents.flatMap(_.data), Vector("{}", s"""{"chapterId":"${chapter.value}"}"""))
          assert(streamedEvents.exists(_.comment.nonEmpty))
          assert(subscriptionReleased)
      }
    }

  test("should reject invalid albums and failed validation before opening a stream"):
    Vector(
      SubscribeResult.AlbumNotFound[IO]() -> Status.NotFound,
      SubscribeResult.Failed[IO]()        -> Status.InternalServerError
    ).traverse_ { case (result, expectedStatus) =>
      val app = PublicRoutes(buildApi(result)).orNotFound

      for
        response  <- app.run(Request[IO](uri = uri))
        body      <- response.as[String]
        malformed <- app.run(Request[IO](uri = Uri.unsafeFromString("/api/albums/not-an-id/photo-events")))
      yield
        assertEquals(response.status, expectedStatus)
        val expectedError = if expectedStatus === Status.NotFound then """{"code":"album_not_found"}""" else """{"code":"service_failure"}"""
        assertEquals(body, expectedError)
        assertEquals(malformed.status, Status.NotFound)
    }

  private def buildApi(subscriptionResult: SubscribeResult[IO]) =
    val publisher = new AlbumPhotoEventPublisher[IO]:
      override def subscribe(id: AlbumId): IO[SubscribeResult[IO]] =
        (if id.value === album.value then subscriptionResult else SubscribeResult.AlbumNotFound[IO]()).pure[IO]
      override def publishInventoryChange(id: AlbumId, chapter: ChapterId): IO[Unit] =
        new AssertionError("Unexpected invalidation").raiseError[IO, Unit]

    AlbumPhotoEventsApi.make(publisher)
