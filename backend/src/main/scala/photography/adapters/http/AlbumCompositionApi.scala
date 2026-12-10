package photography.adapters.http

import photography.adapters.http.Routes.Route
import org.http4s.Request

import cats.effect.Async
import cats.syntax.all.*
import io.circe.Json
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.Http4sDsl
import photography.domain.album.AlbumId
import photography.ports.album.AlbumCompositionRepository

object AlbumCompositionApi:
  def make[F[_]: Async](membership: AlbumCompositionRepository.MembershipReader[F]): Routes[F] =
    new LiveAlbumCompositionApi(membership)

  final private class LiveAlbumCompositionApi[F[_]: Async](membership: AlbumCompositionRepository.MembershipReader[F]) extends Routes[F]
      with Http4sDsl[F]:
    override def routes: PartialFunction[Request[F], Route[F, ?]] = {
      case GET -> Root / "api" / "albums" / CanonicalId(id) / "composition" => Route.public(respondWithComposition(AlbumId(id)))
      case GET -> Root / "api" / "albums" / _ / "composition"               => Route.public(respondAlbumNotFound)
    }

    private def respondWithComposition(id: AlbumId) =
      membership.readComposition(id).flatMap:
        case AlbumCompositionRepository.CompositionResult.Found(members) => Ok(Json.obj("spreads" -> Json.arr(members.toList.map(encodeMember)*)))
        case AlbumCompositionRepository.CompositionResult.AlbumNotFound  => respondAlbumNotFound
        case _: AlbumCompositionRepository.CompositionResult.Failed      => InternalServerError(Map("code" -> "service_failure"))

    private def respondAlbumNotFound = NotFound(Map("code" -> "album_not_found"))

    private def encodeMember(member: AlbumCompositionRepository.Member) =
      Json.obj(
        "id"      -> Json.fromString(member.id.value.toString),
        "chapter" -> member.maybeChapter.fold(Json.Null)(id => Json.fromString(id.value.toString))
      )
