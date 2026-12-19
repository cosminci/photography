package photography.adapters.http

import cats.Monad
import cats.syntax.all.*
import fs2.Stream
import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.all.*
import org.http4s.*
import org.http4s.dsl.Http4sDsl
import org.http4s.headers.`If-None-Match`
import photography.adapters.http.Routes.Route
import photography.domain.album.ThumbnailLocation
import photography.ports.photo.ThumbnailStorage
import photography.ports.photo.ThumbnailStorage.ReadResult

trait ThumbnailApi[F[_]] extends Routes[F]

object ThumbnailApi:
  def make[F[_]: Monad](thumbnails: ThumbnailStorage[F]): ThumbnailApi[F] = new LiveThumbnailApi(thumbnails)

  final private class LiveThumbnailApi[F[_]: Monad](thumbnails: ThumbnailStorage[F]) extends ThumbnailApi[F] with Http4sDsl[F]:
    override def routes: PartialFunction[Request[F], Route[F, ?]] = {
      case request @ (GET | HEAD) -> Root / "thumbnails" / Location(location) / Version(version) => Route.public {
          thumbnails.read(location, version = version).flatMap:
            case ReadResult.Read(bytes) => serveImage(request, image = bytes.toArray, version)
            case ReadResult.NotFound    => NotFound()
            case ReadResult.Failed => InternalServerError("""{"code":"service_failure"}""").map(_.putHeaders("Content-Type" -> "application/json"))
        }
      case request if request.pathInfo.segments.headOption.exists(_.decoded() === "thumbnails") => Route.public(NotFound())
    }

    private def serveImage(request: Request[F], image: Array[Byte], version: String :| Not[Blank]) =
      val matches = request.headers.get[`If-None-Match`].exists(_.tags.forall(_.exists(_.tag === version)))
      val jpeg    = Ok(image).map(response => cache(response, version).putHeaders("Content-Type" -> "image/jpeg"))
      if matches then NotModified().map(cache(_, version))
      else if request.method === Method.HEAD then jpeg.map(_.copy(body = Stream.empty))
      else jpeg

    private def cache(response: Response[F], version: String :| Not[Blank]) =
      response.putHeaders("Cache-Control" -> "private, max-age=31536000, immutable", "ETag" -> EntityTag(version).renderString)

    private object Location:
      def unapply(value: String): Option[ThumbnailLocation] =
        CanonicalId.unapply(value).map(ThumbnailLocation(_))

    private object Version:
      def unapply(value: String): Option[String :| Not[Blank]] =
        Option.when(value.matches("[0-9a-f]{64}\\.jpg"))(value.stripSuffix(".jpg")).flatMap(_.refineEither[Not[Blank]].toOption)
