package photography.adapters.http

import cats.effect.Async
import cats.syntax.all.*
import io.circe.Json
import org.http4s.{EntityEncoder, MediaType, Request, Response, Status}
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.Http4sDsl
import org.http4s.headers.`Content-Type`
import photography.adapters.http.Routes.Route
import photography.domain.album.AlbumId
import photography.usecases.album.BookExport

object BookExportApi:
  def make[F[_]: Async](exports: BookExport[F]): Routes[F] = new LiveBookExportApi(exports)

  final private class LiveBookExportApi[F[_]: Async](exports: BookExport[F]) extends Routes[F] with Http4sDsl[F]:
    override def routes: PartialFunction[Request[F], Route[F, ?]] = {
      case GET -> Root / "api" / "albums" / CanonicalId(id) / "indesign-export" => Route.public(exportBook(AlbumId(id)))
      case GET -> Root / "api" / "albums" / _ / "indesign-export"               =>
        Route.public(NotFound(Json.obj("code" -> Json.fromString("album_not_found"))))
    }

    private def exportBook(album: AlbumId): F[Response[F]] =
      exports.exportBook(album).flatMap {
        case BookExport.Result.Ready(artifact, filename) =>
          Response[F](Status.Ok).withEntity(artifact)(using EntityEncoder.stringEncoder[F])
            .putHeaders(`Content-Type`(MediaType.application.json), "Content-Disposition" -> s"""attachment; filename="$filename"""").pure[F]
        case BookExport.Result.Blocked(issues) =>
          val encodedIssues = Json.fromValues(issues.map(BookExportJson.encodeIssue))
          UnprocessableContent(Json.obj("code" -> Json.fromString("export_blocked"), "issues" -> encodedIssues))
        case BookExport.Result.NotFound => NotFound(Json.obj("code" -> Json.fromString("album_not_found")))
        case BookExport.Result.Failed   => InternalServerError(Json.obj("code" -> Json.fromString("service_failure")))
      }
