package photography.adapters.http

import cats.effect.Async
import cats.effect.Clock
import cats.effect.Resource
import cats.syntax.all.*
import fs2.Stream
import io.circe.Decoder
import io.circe.Json
import io.github.iltotore.iron.*
import org.http4s.Request
import org.http4s.Response
import org.http4s.ServerSentEvent
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.circe.jsonOf
import org.http4s.dsl.Http4sDsl
import photography.adapters.http.EditorCredentials.*
import photography.adapters.http.Routes.Route
import photography.domain.album.AlbumId
import photography.domain.editing.*
import photography.domain.layout.SpreadId
import photography.usecases.editing.EditorSessionManager
import photography.usecases.editing.EditorSessionManager.*

import scala.concurrent.duration.*

object EditorSessionApi:
  def make[F[_]: Async](sessions: EditorSessionManager[F]): Routes[F] = new LiveEditorSessionApi(sessions)

  final private class LiveEditorSessionApi[F[_]: Async](sessions: EditorSessionManager[F]) extends Routes[F] with Http4sDsl[F]:
    override def routes: PartialFunction[Request[F], Route[F, ?]] = {
      case request @ POST -> Root / "api" / "editor-session" => Route.public {
          register(request)
        }
      case request @ GET -> Root / "api" / "editor-session" / "events" => Route.public {
          (parseRequiredId(request, "X-Editor-Session"), parseRequiredId(request, "X-Editor-Tab")).tupled match
            case Left(message)         => BadRequest(encodeCode(message))
            case Right((session, tab)) =>
              Ok(bind(SessionId(session), TabId(tab))).map(_.putHeaders("X-Accel-Buffering" -> "no"))
        }
      case request @ GET -> Root / "api" / "editor-session" => Route.public {
          withConnection(request) { connection =>
            sessions.read(connection).flatMap {
              case ReadResult.Current(session) => Ok(encodeSession(session))
              case ReadResult.Rejected(reason) => Conflict(encodeCode(encodeFailure(reason)))
            }
          }
        }
      case request @ PATCH -> Root / "api" / "editor-session" => Route.public {
          withConnection(request) { connection =>
            withBody(request, aliasChange) { alias =>
              sessions.rename(connection, alias).flatMap {
                case RenameResult.Renamed(session) => Ok(encodeSession(session))
                case RenameResult.Rejected(reason) => Conflict(encodeCode(encodeFailure(reason)))
              }
            }
          }
        }
      case request @ DELETE -> Root / "api" / "editor-session" / "binding" => Route.public {
          withConnection(request) { connection =>
            sessions.unbind(connection).flatMap {
              case UnbindResult.Released         => Ok(Json.obj("released" -> Json.True))
              case UnbindResult.Rejected(reason) => Conflict(encodeCode(encodeFailure(reason)))
            }
          }
        }
      case request @ POST -> Root / "api" / "editor-session" / "heartbeat" => Route.public {
          withConnection(request) { connection =>
            sessions.recordHeartbeat(connection).flatMap {
              case HeartbeatResult.Alive(session)   => Ok(encodeSession(session))
              case HeartbeatResult.Rejected(reason) => Conflict(encodeCode(encodeFailure(reason)))
            }
          }
        }
      case request @ GET -> Root / "api" / "editor-session" / "target" => Route.public {
          withConnection(request) { connection =>
            sessions.readTarget(connection).flatMap {
              case ReadTargetResult.Current(revision, maybeLock) =>
                maybeLock.traverse(encodeGrant).flatMap { maybeGrant =>
                  Ok(encodeRevision(revision).deepMerge(Json.obj("grant" -> maybeGrant.getOrElse(Json.Null))))
                }
              case ReadTargetResult.Rejected(reason) => Conflict(encodeCode(encodeFailure(reason)))
            }
          }
        }
      case request @ PUT -> Root / "api" / "editor-session" / "target" => Route.public {
          withConnection(request) { connection =>
            withBody(request, selection) { case (revision, target) =>
              sessions.select(connection, revision, target).flatMap {
                case SelectResult.Owned(lock, current) =>
                  encodeGrant(lock).flatMap(grant => Ok(encodeRevision(current).deepMerge(Json.obj("grant" -> grant))))
                case SelectResult.Blocked(owner, alias, expiresAt, current) =>
                  measureRemainingMillis(expiresAt).flatMap { millis =>
                    val blocked = Json.obj(
                      "code"            -> Json.fromString("target_locked"),
                      "ownerId"         -> Json.fromString(owner.value.toString),
                      "alias"           -> Json.fromString(alias),
                      "remainingMillis" -> Json.fromLong(millis)
                    )
                    Conflict(encodeRevision(current).deepMerge(blocked))
                  }
                case SelectResult.Rejected(reason) => Conflict(encodeCode(encodeFailure(reason)))
              }
            }
          }
        }
      case request @ POST -> Root / "api" / "editor-session" / "target" => Route.public {
          withConnection(request) { connection =>
            withGrant(request) { grant =>
              sessions.renewTarget(connection, grant).flatMap {
                case RenewTargetResult.Renewed(lock)    => encodeGrant(lock).flatMap(Ok(_))
                case RenewTargetResult.Rejected(reason) => Conflict(encodeCode(encodeFailure(reason)))
              }
            }
          }
        }
      case request @ DELETE -> Root / "api" / "editor-session" / "target" => Route.public {
          withConnection(request) { connection =>
            withGrant(request) { grant =>
              withBody(request, releaseDecoder) { revision =>
                sessions.release(connection, revision, grant).flatMap {
                  case ReleaseResult.Released(current) => Ok(encodeRevision(current))
                  case ReleaseResult.Rejected(reason)  => Conflict(encodeCode(encodeFailure(reason)))
                }
              }
            }
          }
        }
    }

    private def register(request: Request[F]) =
      request.attemptAs[(EditorId, EditorAlias)](using jsonOf[F, (EditorId, EditorAlias)](using Async[F], registration)).value.flatMap {
        case Left(_)               => BadRequest(encodeCode("invalid_registration"))
        case Right((owner, alias)) =>
          parseOptionalId(request, "X-Editor-Session") match
            case Left(message)       => BadRequest(encodeCode(message))
            case Right(maybeSession) =>
              sessions.register(owner, alias, maybeSession.map(SessionId(_))).flatMap {
                case RegisterResult.Ready(session)     => Ok(encodeSession(session))
                case RegisterResult.CredentialRequired => Conflict(encodeCode("credential_required"))
              }
      }

    private def withConnection(request: Request[F])(run: EditorConnection => F[Response[F]]) =
      readConnection(request).fold(message => BadRequest(encodeCode(message)), run)

    private def withGrant(request: Request[F])(run: GrantId => F[Response[F]]) =
      parseRequiredId(request, "X-Editor-Grant").fold(message => BadRequest(encodeCode(message)), id => run(GrantId(id)))

    private def withBody[A](request: Request[F], decoder: Decoder[A])(run: A => F[Response[F]]) =
      request.attemptAs[A](using jsonOf[F, A](using Async[F], decoder)).value.flatMap {
        case Left(_)     => BadRequest(encodeCode("invalid_target_request"))
        case Right(body) => run(body)
      }

    private val revision = Decoder.decodeString.emap { value =>
      Either.catchOnly[NumberFormatException](BigInt(value)).toOption.flatMap(TargetRevision.from)
        .filter(_.value.toString === value).toRight("Invalid target revision")
    }

    private val target = Decoder.forProduct2("kind", "id")((kind: String, id: String) => (kind, id)).emap { case (kind, id) =>
      parseId(id).flatMap { parsed =>
        kind match
          case "spread" => EditingTarget.Spread(SpreadId(parsed)).asRight[String]
          case "cover"  => EditingTarget.Cover(AlbumId(parsed)).asRight[String]
          case _        => "Invalid target kind".asLeft[EditingTarget]
      }
    }.validate(_.keys.exists(_.toSet === Set("kind", "id")), "Invalid target")

    private val selection =
      Decoder.forProduct2("revision", "target")((current: TargetRevision, destination: EditingTarget) => (current, destination))(using
        revision,
        target
      )
        .validate(_.keys.exists(_.toSet === Set("revision", "target")), "Invalid selection")

    private val releaseDecoder = Decoder.forProduct1("revision")((current: TargetRevision) => current)(using revision)
      .validate(_.keys.exists(_.toSet === Set("revision")), "Invalid release")

    private def encodeRevision(current: TargetRevision) = Json.obj("revision" -> Json.fromString(current.value.toString))

    private def encodeGrant(lock: EditingLock) =
      val (kind, id) = lock.target match
        case EditingTarget.Spread(spread) => ("spread", spread.value)
        case EditingTarget.Cover(album)   => ("cover", album.value)
      measureRemainingMillis(lock.expiresAt).map { millis =>
        Json.obj(
          "target"          -> Json.obj("kind" -> Json.fromString(kind), "id" -> Json.fromString(id.toString)),
          "grantId"         -> Json.fromString(lock.grant.value.toString),
          "remainingMillis" -> Json.fromLong(millis)
        )
      }

    private def measureRemainingMillis(expiresAt: FiniteDuration) =
      Clock[F].monotonic.map(now => (expiresAt - now).toMillis.max(0L))

    private def bind(session: SessionId, tab: TabId) =
      val binding = Resource.make(sessions.bind(session, tab)) {
        case BindResult.Active(connection) => sessions.unbind(connection).void
        case _                             => Async[F].unit
      }
      Stream.resource(binding).flatMap {
        case BindResult.Active(connection) =>
          val data = Json.obj(
            "sessionId"  -> Json.fromString(connection.session.value.toString),
            "tabId"      -> Json.fromString(connection.tab.value.toString),
            "generation" -> Json.fromString(connection.generation.value.toString)
          )
          Stream.emit(buildEvent("bound", data)) ++ monitor(connection)
        case BindResult.Blocked(owner, alias) =>
          Stream.emit(buildEvent("tab_blocked", Json.obj("ownerId" -> Json.fromString(owner.value.toString), "alias" -> Json.fromString(alias))))
        case BindResult.StaleSession => Stream.emit(buildEvent("session_lost", encodeCode("stale_session")))
      }

    private def monitor(connection: EditorConnection) =
      val updates = sessions.subscribeToOwnershipChanges(connection).map {
        case OwnershipChangeResult.Changed          => (buildEvent("ownership_changed", Json.obj()), false)
        case OwnershipChangeResult.Rejected(reason) => (buildEvent("session_lost", encodeCode(encodeFailure(reason))), true)
      }
      val heartbeat = Stream.awakeEvery[F](1.second).as((ServerSentEvent(comment = "heartbeat".some), false))
      updates.merge(heartbeat).takeThrough { case (_, lost) => !lost }.map { case (notification, _) => notification }

    private val aliasChange = Decoder.forProduct1("alias")((alias: String) => alias)
      .emap(_.refineEither[EditorAliasConstraint]).validate(_.keys.exists(_.toSet === Set("alias")), "Invalid alias")

    private val registration = Decoder.forProduct2("editorId", "alias")((owner: String, alias: String) => (owner, alias))
      .emap { case (owner, alias) =>
        (parseId(owner), alias.refineEither[EditorAliasConstraint]).mapN((id, label) => (EditorId(id), label))
      }.validate(_.keys.exists(_.toSet === Set("editorId", "alias")), "Invalid registration")

    private def encodeSession(session: EditorSession) = Json.obj(
      "sessionId"        -> Json.fromString(session.id.value.toString),
      "ownerId"          -> Json.fromString(session.owner.value.toString),
      "alias"            -> Json.fromString(session.alias),
      "leaseSeconds"     -> Json.fromLong((session.expiresAt - session.lastHeartbeat).toSeconds),
      "heartbeatSeconds" -> Json.fromLong(10L)
    )

    private def encodeCode(value: String) = Json.obj("code" -> Json.fromString(value))

    private def buildEvent(name: String, data: Json) = ServerSentEvent(data = data.noSpaces.some, eventType = name.some)
