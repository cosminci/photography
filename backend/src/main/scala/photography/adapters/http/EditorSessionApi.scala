package photography.adapters.http

import cats.effect.{Async, Clock, Resource}
import cats.syntax.all.*
import fs2.Stream
import io.circe.{Decoder, Json}
import io.github.iltotore.iron.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.circe.jsonOf
import org.http4s.dsl.Http4sDsl
import org.http4s.{Request, Response, ServerSentEvent}
import photography.adapters.http.EditorCredentials.*
import photography.adapters.http.Routes.{Access, Route}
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
      case request @ GET -> Root / "api" / "editor-session"   => Route(Access.Public, decodeConnection(request), readSession)
      case request @ PATCH -> Root / "api" / "editor-session" =>
        Route(Access.Public, decodeBody(request, aliasChange), (connection, alias) => rename(connection, alias))
      case request @ DELETE -> Root / "api" / "editor-session" / "binding" => Route(Access.Public, decodeConnection(request), unbind)
      case request @ POST -> Root / "api" / "editor-session" / "heartbeat" => Route(Access.Public, decodeConnection(request), recordHeartbeat)
      case request @ GET -> Root / "api" / "editor-session" / "target"     => Route(Access.Public, decodeConnection(request), readTarget)
      case request @ PUT -> Root / "api" / "editor-session" / "target"     =>
        Route(Access.Public, decodeBody(request, selection), (connection, target) => select(connection, target))
      case request @ POST -> Root / "api" / "editor-session" / "target" =>
        Route(Access.Public, decodeGrant(request), (connection, grant) => renewTarget(connection, grant))
      case request @ DELETE -> Root / "api" / "editor-session" / "target" =>
        Route(Access.Public, decodeRelease(request), (connection, grant, revision) => release(connection, grant, revision))
    }

    private def readSession(connection: EditorConnection) =
      sessions.read(connection).flatMap {
        case ReadResult.Current(session) => Ok(encodeSession(session))
        case ReadResult.Rejected(reason) => Conflict(encodeCode(encodeFailure(reason)))
      }

    private def rename(connection: EditorConnection, alias: EditorAlias) =
      sessions.rename(connection, alias).flatMap {
        case RenameResult.Renamed(session) => Ok(encodeSession(session))
        case RenameResult.Rejected(reason) => Conflict(encodeCode(encodeFailure(reason)))
      }

    private def unbind(connection: EditorConnection) =
      sessions.unbind(connection).flatMap {
        case UnbindResult.Released         => Ok(Json.obj("released" -> Json.True))
        case UnbindResult.Rejected(reason) => Conflict(encodeCode(encodeFailure(reason)))
      }

    private def recordHeartbeat(connection: EditorConnection) =
      sessions.recordHeartbeat(connection).flatMap {
        case HeartbeatResult.Alive(session)   => Ok(encodeSession(session))
        case HeartbeatResult.Rejected(reason) => Conflict(encodeCode(encodeFailure(reason)))
      }

    private def readTarget(connection: EditorConnection) =
      sessions.readTarget(connection).flatMap {
        case ReadTargetResult.Current(revision, maybeLock) =>
          maybeLock.traverse(encodeGrant).flatMap { maybeGrant =>
            Ok(encodeRevision(revision).deepMerge(Json.obj("grant" -> maybeGrant.getOrElse(Json.Null))))
          }
        case ReadTargetResult.Rejected(reason) => Conflict(encodeCode(encodeFailure(reason)))
      }

    private def select(connection: EditorConnection, request: (TargetRevision, EditingTarget)) =
      val (revision, target) = request
      sessions.select(connection, revision, target).flatMap {
        case SelectResult.Owned(lock, current) =>
          encodeGrant(lock).flatMap(grant => Ok(encodeRevision(current).deepMerge(Json.obj("grant" -> grant))))
        case SelectResult.Blocked(owner, expiresAt, current) =>
          measureRemainingMillis(expiresAt).flatMap { millis =>
            val blocked = Json.obj(
              "code"            -> Json.fromString("target_locked"),
              "ownerId"         -> Json.fromString(owner.id.value.toString),
              "alias"           -> Json.fromString(owner.alias),
              "remainingMillis" -> Json.fromLong(millis)
            )
            Conflict(encodeRevision(current).deepMerge(blocked))
          }
        case SelectResult.Rejected(reason) => Conflict(encodeCode(encodeFailure(reason)))
      }

    private def renewTarget(connection: EditorConnection, grant: GrantId) =
      sessions.renewTarget(connection, grant).flatMap {
        case RenewTargetResult.Renewed(lock)    => encodeGrant(lock).flatMap(Ok(_))
        case RenewTargetResult.Rejected(reason) => Conflict(encodeCode(encodeFailure(reason)))
      }

    private def release(connection: EditorConnection, grant: GrantId, revision: TargetRevision) =
      sessions.release(connection, revision, grant).flatMap {
        case ReleaseResult.Released(current) => Ok(encodeRevision(current))
        case ReleaseResult.Rejected(reason)  => Conflict(encodeCode(encodeFailure(reason)))
      }

    private def register(request: Request[F]) =
      request.attemptAs[Editor](using jsonOf[F, Editor](using Async[F], registration)).value.flatMap {
        case Left(_)       => BadRequest(encodeCode("invalid_registration"))
        case Right(editor) =>
          parseOptionalId(request, "X-Editor-Session") match
            case Left(message)       => BadRequest(encodeCode(message))
            case Right(maybeSession) =>
              sessions.register(editor, maybeSession.map(SessionId(_))).flatMap {
                case RegisterResult.Ready(session)     => Ok(encodeSession(session))
                case RegisterResult.CredentialRequired => Conflict(encodeCode("credential_required"))
              }
      }

    private def decodeConnection(request: Request[F]) =
      readConnection(request).fold(rejectCredentials, _.asRight[Response[F]].pure[F])

    private def decodeBody[A](request: Request[F], decoder: Decoder[A]) =
      decodeConnection(request).flatMap(_.flatTraverse(connection => bodyOf(request, decoder).map(_.tupleLeft(connection))))

    private def decodeGrant(request: Request[F]) =
      readCredentials(request).fold(rejectCredentials, _.asRight[Response[F]].pure[F])

    private def decodeRelease(request: Request[F]) =
      decodeGrant(request).flatMap(_.flatTraverse((connection, grant) => bodyOf(request, releaseDecoder).map(_.map((connection, grant, _)))))

    private def readCredentials(request: Request[F]) =
      (readConnection(request), parseRequiredId(request, "X-Editor-Grant").map(GrantId(_))).tupled

    private def rejectCredentials[A](message: String) = BadRequest(encodeCode(message)).map(_.asLeft[A])

    private def bodyOf[A](request: Request[F], decoder: Decoder[A]) =
      request.attemptAs[A](using jsonOf[F, A](using Async[F], decoder)).leftSemiflatMap(_ => BadRequest(encodeCode("invalid_target_request"))).value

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
        case BindResult.Blocked(owner) =>
          val blocked = Json.obj("ownerId" -> Json.fromString(owner.id.value.toString), "alias" -> Json.fromString(owner.alias))
          Stream.emit(buildEvent("tab_blocked", blocked))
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
        (parseId(owner), alias.refineEither[EditorAliasConstraint]).mapN((id, label) => Editor(EditorId(id), label))
      }.validate(_.keys.exists(_.toSet === Set("editorId", "alias")), "Invalid registration")

    private def encodeSession(session: EditorSession) = Json.obj(
      "sessionId"        -> Json.fromString(session.id.value.toString),
      "ownerId"          -> Json.fromString(session.editor.id.value.toString),
      "alias"            -> Json.fromString(session.editor.alias),
      "leaseSeconds"     -> Json.fromLong((session.lease.expiresAt - session.lease.lastHeartbeat).toSeconds),
      "heartbeatSeconds" -> Json.fromLong(10L)
    )

    private def encodeCode(value: String) = Json.obj("code" -> Json.fromString(value))

    private def buildEvent(name: String, data: Json) = ServerSentEvent(data = data.noSpaces.some, eventType = name.some)
