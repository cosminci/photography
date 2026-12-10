package photography.adapters.http

import cats.syntax.all.*

import cats.effect.IO
import org.http4s.HttpRoutes
import photography.domain.editing.{EditorConnection, GrantId}
import photography.usecases.editing.EditingGuard

object PublicRoutes:
  def apply(definitions: Routes[IO]): HttpRoutes[IO] =
    val forbidden = new EditingGuard[IO]:
      override def runAuthorized[A](
          connection: EditorConnection,
          protection: EditingGuard.Protection,
          maybeGrant: Option[GrantId]
      )(write: IO[A]): IO[EditingGuard.Result[A]] =
        new AssertionError("Unexpected editor-protected route").raiseError[IO, EditingGuard.Result[A]]
    Routes.make(forbidden)(definitions)
