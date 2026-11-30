package photography.adapters.http

import cats.{Functor, Monad}
import cats.data.{Kleisli, OptionT}
import cats.syntax.all.*
import org.http4s.{Headers, HttpRoutes, Request, Response, Status}
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.server.middleware.StaticHeaders
import photography.adapters.http.EditorCredentials.*
import photography.usecases.editing.EditingAccess
import photography.usecases.editing.EditingAccess.Protection
import photography.domain.editing.GrantId

trait Routes[F[_]]:
  def routes: PartialFunction[Request[F], Routes.Route[F, ?]]
  def rejectMalformedPath: PartialFunction[Request[F], Routes.MissingPath] = PartialFunction.empty

object Routes:
  enum MissingPath:
    case Empty
    case JsonCode(code: String)

  enum Access:
    case Public
    case Editor(protection: Protection)

  final case class Route[F[_], A](access: Access, decode: F[Either[Response[F], A]], handle: A => F[Response[F]])

  object Route:
    def public[F[_]: Monad](response: => F[Response[F]]): Route[F, Unit] =
      Route(Access.Public, ().asRight[Response[F]].pure[F], _ => response)
    def write[F[_]: Monad](protection: Protection)(response: => F[Response[F]]): Route[F, Unit] =
      Route(Access.Editor(protection), ().asRight[Response[F]].pure[F], _ => response)

  def make[F[_]: Monad](access: EditingAccess[F])(definitions: Routes[F]): HttpRoutes[F] =
    def serve[A](request: Request[F], route: Route[F, A]): F[Response[F]] =
      def decodeAndHandle = route.decode.flatMap(_.fold(_.pure[F], route.handle))
      route.access match
        case Access.Public             => decodeAndHandle
        case Access.Editor(protection) =>
          val grantIdResult = protection match
            case Protection.ActiveTab                                                                      => none[GrantId].asRight[String]
            case _: Protection.OwnSpread | _: Protection.OwnAlbumOpening | _: Protection.OwnChapterOpening =>
              parseRequiredId(request, "X-Editor-Grant").map(value => GrantId(value).some)
            case _: Protection.ChangeSpreads | _: Protection.OwnPhotoSpread => parseOptionalId(request, "X-Editor-Grant").map(_.map(GrantId(_)))
          (readConnection(request), grantIdResult).tupled match
            case Left(message)                   => Response[F](Status.BadRequest).withEntity(Map("code" -> message)).pure[F]
            case Right((connection, maybeGrant)) =>
              route.decode.flatMap:
                case Left(response) => response.pure[F]
                case Right(value)   =>
                  access.run(connection, protection, maybeGrant)(value.pure[F].flatMap(route.handle)).map:
                    case EditingAccess.Result.Completed(response) => response
                    case EditingAccess.Result.Rejected(reason)    =>
                      Response[F](Status.Conflict).withEntity(Map("code" -> encodeFailure(reason)))
                    case EditingAccess.Result.AlbumNotFound() =>
                      Response[F](Status.NotFound).withEntity(Map("code" -> "album_not_found"))
                    case EditingAccess.Result.ChapterNotFound() =>
                      Response[F](Status.NotFound).withEntity(Map("code" -> "chapter_not_found"))
                    case EditingAccess.Result.PhotoNotFound() =>
                      Response[F](Status.NotFound).withEntity(Map("code" -> "photo_not_found"))
                    case EditingAccess.Result.Failed() =>
                      Response[F](Status.InternalServerError).withEntity(Map("code" -> "service_failure"))
                    case EditingAccess.Result.Blocked(owner, alias) =>
                      Response[F](Status.Conflict).withEntity {
                        Map[String, String](
                          "code"    -> "target_locked",
                          "ownerId" -> owner.value.toString,
                          "alias"   -> alias
                        )
                      }
    def rejectPath(missing: MissingPath): Response[F] =
      val notFound = Response[F](Status.NotFound)
      missing match
        case MissingPath.Empty          => notFound
        case MissingPath.JsonCode(code) => notFound.withEntity(Map("code" -> code))

    val routes: HttpRoutes[F] = Kleisli { request =>
      definitions.routes.lift(request) match
        case Some(route) => OptionT.liftF(serve(request, route))
        case None        => OptionT.fromOption[F](definitions.rejectMalformedPath.lift(request).map(rejectPath))
    }
    val uncached = preventCaching(routes)
    Kleisli(request => if request.pathInfo.segments.headOption.exists(_.decoded() === "api") then uncached(request) else routes(request))

  def preventCaching[F[_]: Functor](routes: HttpRoutes[F]): HttpRoutes[F] = StaticHeaders(Headers("Cache-Control" -> "no-store"))(routes)
