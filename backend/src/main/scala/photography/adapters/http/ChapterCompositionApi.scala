package photography.adapters.http

import cats.data.NonEmptyList
import cats.effect.Async
import cats.syntax.all.*
import io.circe.Decoder
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.Http4sDsl
import org.http4s.{Request, Response}
import photography.adapters.http.Routes.Route
import photography.domain.album.{AlbumId, ChapterId}
import photography.domain.layout.SpreadId
import photography.usecases.editing.EditingGuard.Protection
import photography.usecases.spread.ChapterComposer
import photography.usecases.spread.ChapterComposer.{AddResult, Conflict as AddConflict, ReplacementResult}

object ChapterCompositionApi:
  def make[F[_]: Async](composer: ChapterComposer[F]): Routes[F] = new LiveChapterCompositionApi(composer)

  final private class LiveChapterCompositionApi[F[_]: Async](composer: ChapterComposer[F]) extends Routes[F] with Http4sDsl[F]:
    override def routes: PartialFunction[Request[F], Route[F, ?]] = {
      case request @ PUT -> Root / "api" / "albums" / CanonicalId(album) / "chapters" / CanonicalId(chapter) / "composition" =>
        buildReplacementRoute(AlbumId(album), ChapterId(chapter), request)
      case request @ POST -> Root / "api" / "albums" / CanonicalId(album) / "chapters" / CanonicalId(chapter) / "spreads" =>
        buildAddRoute(AlbumId(album), ChapterId(chapter), request)
    }

    private def buildReplacementRoute(album: AlbumId, chapter: ChapterId, request: Request[F]) =
      val replacementHandler = (order: Order) =>
        composer.replaceChapterOrder(album, chapter, order.expected, order.proposed).flatMap:
          case ReplacementResult.Saved     => NoContent()
          case ReplacementResult.Invalid   => BadRequest(Map("message" -> "Retain the opening and every spread exactly once"))
          case ReplacementResult.NotFound  => NotFound(Map("code" -> "chapter_not_found"))
          case ReplacementResult.Stale     => Conflict(Map("code" -> "composition_changed"))
          case ReplacementResult.Failed    => InternalServerError(Map("code" -> "service_failure"))
          case ReplacementResult.Uncertain => InternalServerError(Map("code" -> "write_uncertain"))
      Route(Routes.Access.Editor(Protection.ActiveTab), decode(request, Decoder[Order], malformed = "Supply a valid composition"), replacementHandler)

    private def buildAddRoute(album: AlbumId, chapter: ChapterId, request: Request[F]) =
      val addHandler = (after: SpreadId) =>
        composer.add(album, chapter, after).flatMap:
          case AddResult.Added(id)                        => Created(Map("id" -> id.value.toString))
          case AddResult.Rejected(AddConflict.AddTarget)  => BadRequest(Map("message" -> "Add a spread after a chapter opening or photo spread"))
          case AddResult.Rejected(AddConflict.AtCapacity) => BadRequest(Map("message" -> "An album can contain at most 65 interior spreads"))
          case AddResult.AlbumNotFound                    => NotFound(Map("code" -> "album_not_found"))
          case AddResult.ChapterNotFound                  => NotFound(Map("code" -> "chapter_not_found"))
          case AddResult.SpreadNotFound                   => NotFound(Map("code" -> "spread_not_found"))
          case AddResult.Failed                           => InternalServerError(Map("code" -> "service_failure"))
      Route(Routes.Access.Editor(Protection.ActiveTab), decode(request, afterDecoder, malformed = "Supply a valid JSON spread request"), addHandler)

    private def decode[A](request: Request[F], decoder: Decoder[A], malformed: String) =
      JsonBody.decode(request, decoder, malformed = malformed)(_.message)
        .flatMap(_.fold(message => BadRequest(Map("message" -> message)).map(_.asLeft[A]), _.asRight[Response[F]].pure[F]))

    private val afterDecoder = Decoder.decodeString
      .emap(value => CanonicalId.unapply(value).map(SpreadId(_)).toRight("Spread IDs must be canonical UUIDs"))
      .prepare(_.downField("afterSpreadId"))

    private given Decoder[SpreadId] =
      Decoder.decodeString.emap(value => CanonicalId.unapply(value).map(SpreadId(_)).toRight("Use canonical spread IDs"))
    private given Decoder[NonEmptyList[SpreadId]] =
      Decoder.decodeList[SpreadId].emap(values => NonEmptyList.fromList(values).toRight("Supply an opening and spread order"))
    private given Decoder[Order] = Decoder.forProduct2("expectedSpreadIds", "spreadIds")(Order.apply)

  final private case class Order(expected: NonEmptyList[SpreadId], proposed: NonEmptyList[SpreadId])
