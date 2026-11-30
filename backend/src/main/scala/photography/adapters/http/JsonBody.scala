package photography.adapters.http

import cats.effect.Concurrent
import cats.syntax.all.*
import io.circe.{Decoder, DecodingFailure}
import org.http4s.{InvalidMessageBodyFailure, Request}
import org.http4s.circe.CirceInstances

private[http] object JsonBody:
  private val text: Decoder[String] = Decoder.decodeString.prepare(_.downField("text"))

  def decodeText[F[_]: Concurrent](request: Request[F]): F[Either[String, String]] =
    decodeWithFixedError(request, text, message = "Supply a text string")

  def decodeWithFixedError[F[_]: Concurrent, A](request: Request[F], decoder: Decoder[A], message: String): F[Either[String, A]] =
    decode(request, decoder, malformed = message)(_ => message)

  def decode[F[_]: Concurrent, A](request: Request[F], decoder: Decoder[A], malformed: String)(
      explain: DecodingFailure => String
  ): F[Either[String, A]] =
    val json = CirceInstances.builder.withJsonDecodeError((_, failures) => InvalidMessageBodyFailure(explain(failures.head))).build
    request.attemptAs[A](using json.jsonOf[F, A](using Concurrent[F], decoder)).value.map: decodeResult =>
      decodeResult.leftMap:
        case InvalidMessageBodyFailure(details, _) => details
        case _                                     => malformed
