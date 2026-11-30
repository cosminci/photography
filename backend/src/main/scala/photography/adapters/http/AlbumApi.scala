package photography.adapters.http

import cats.effect.Async
import cats.syntax.all.*
import io.circe.{Decoder, Encoder, Json}
import io.github.iltotore.iron.*
import org.http4s.{Query, QueryParamDecoder, QueryParameterValue, Request, Response}
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.Http4sDsl
import photography.domain.album.{Album, AlbumAuthors, AlbumId, AlbumTitle, AlbumYear, AlbumYearConstraint, Author}
import io.github.iltotore.iron.constraint.all.*
import photography.usecases.album.AlbumManager
import photography.usecases.album.AlbumManager.*
import photography.adapters.http.Routes.Route
import photography.usecases.editing.EditingAccess.Protection
import photography.ports.album.AlbumRepository

object AlbumApi:
  def make[F[_]: Async](albums: AlbumManager[F], metadata: AlbumRepository.MetadataRead[F]): Routes[F] =
    new LiveAlbumApi(albums, metadata)

  final private class LiveAlbumApi[F[_]: Async](albums: AlbumManager[F], metadata: AlbumRepository.MetadataRead[F])
      extends Routes[F] with Http4sDsl[F]:
    override def routes: PartialFunction[Request[F], Route[F, ?]] = {
      case request @ PUT -> Root / "api" / "albums" / CanonicalId(id) / "synopsis" => saveSynopsis(AlbumId(id), request)
      case request @ PUT -> Root / "api" / "albums" / CanonicalId(id) / "authors"  => saveAuthors(AlbumId(id), request)
      case PUT -> Root / "api" / "albums" / _ / "authors"                          =>
        Route.public(respondAlbumNotFound)
      case PUT -> Root / "api" / "albums" / _ / "synopsis" =>
        Route.public(respondAlbumNotFound)
      case request @ GET -> Root / "api" / "albums"                         => Route.public(list(request.uri.query))
      case request @ POST -> Root / "api" / "albums"                        => Route.public(create(request))
      case GET -> Root / "api" / "albums" / MetadataAlbumId(id)             => Route.public(readMetadata(id))
      case GET -> Root / "api" / "albums" / _                               => Route.public(respondAlbumNotFound)
      case request @ PATCH -> Root / "api" / "albums" / MetadataAlbumId(id) => Route.public(rename(id, request))
      case PATCH -> Root / "api" / "albums" / _                             => Route.public(respondAlbumNotFound)
    }

    private def readMetadata(id: AlbumId) =
      metadata.readMetadata(id).flatMap:
        case AlbumRepository.MetadataResult.Found(value) => Ok(value)
        case AlbumRepository.MetadataResult.NotFound     => respondAlbumNotFound
        case _: AlbumRepository.MetadataResult.Failed    => respondServiceFailure

    private def saveSynopsis(album: AlbumId, request: Request[F]) =
      val decode = JsonBody.decodeText(request)
        .flatMap(_.fold(message => BadRequest(Map("message" -> message)).map(_.asLeft[String]), _.asRight[Response[F]].pure[F]))
      Route(
        Routes.Access.Editor(Protection.OwnAlbumOpening(album)),
        decode,
        (text: String) => albums.saveSynopsis(album, text = text).flatMap(respondSynopsisSave)
      )

    private def saveAuthors(album: AlbumId, request: Request[F]) =
      val decode = JsonBody.decodeWithFixedError(request, authorsDecoder, message = invalidAuthors)
        .flatMap(_.fold(message => BadRequest(Map("message" -> message)).map(_.asLeft[AlbumAuthors]), _.asRight[Response[F]].pure[F]))
      Route(
        Routes.Access.Editor(Protection.ActiveTab),
        decode,
        (authors: AlbumAuthors) => albums.saveAuthors(album, authors).flatMap(respondAuthorsSave)
      )

    private def respondSynopsisSave(result: SaveSynopsisResult) = result match
      case SaveSynopsisResult.Saved(updated) => Ok(updated)
      case SaveSynopsisResult.NotFound       => respondAlbumNotFound
      case SaveSynopsisResult.Failed         => respondServiceFailure
      case SaveSynopsisResult.Uncertain      => respondUncertain

    private def respondAuthorsSave(result: SaveAuthorsResult) = result match
      case SaveAuthorsResult.Saved(updated) => Ok(updated)
      case SaveAuthorsResult.NotFound       => respondAlbumNotFound
      case SaveAuthorsResult.Failed         => respondServiceFailure
      case SaveAuthorsResult.Uncertain      => respondUncertain

    private val authorsDecoder = Decoder.decodeVector[Author].emap { authors =>
      Either.cond(authors.distinct.size === authors.size, authors.toSet, "Select each author only once")
        .flatMap(_.refineEither[MinLength[1]])
    }.prepare(_.downField(k = "authors"))

    private given Decoder[Author] = Decoder.decodeString.emap[Author] {
      case "Cosmin" => Author.Cosmin.asRight[String]
      case "Mara"   => Author.Mara.asRight[String]
      case "Iacob"  => Author.Iacob.asRight[String]
      case _        => "Select a supported author".asLeft[Author]
    }

    private given Encoder[Author] = Encoder.encodeString.contramap {
      case Author.Cosmin => "Cosmin"
      case Author.Mara   => "Mara"
      case Author.Iacob  => "Iacob"
    }

    private def list(query: Query) = query match
      case Page(page) =>
        albums.list(page = page).flatMap:
          case ListAlbumsResult.Listed(selected) => Ok(selected)
          case ListAlbumsResult.Failed           => respondServiceFailure
      case _ => BadRequest(Map("message" -> "Supply page once as a 32-bit integer"))

    private def create(request: Request[F]) =
      JsonBody.decodeWithFixedError(request, summon[Decoder[AlbumYear]], message = invalidYear).flatMap:
        case Left(message) => BadRequest(Map("message" -> message))
        case Right(year)   =>
          albums.create(year).flatMap:
            case CreateAlbumResult.Created(album)  => Created(album)
            case CreateAlbumResult.YearAlreadyUsed => BadRequest(Map("message" -> "An album already exists for that year"))
            case CreateAlbumResult.Failed          => respondServiceFailure

    private def rename(id: AlbumId, request: Request[F]) =
      JsonBody.decodeWithFixedError(request, summon[Decoder[AlbumTitle]], message = invalidTitle).flatMap:
        case Left(message) => BadRequest(Map("message" -> message))
        case Right(title)  =>
          albums.rename(id, title).flatMap:
            case RenameResult.Renamed(album) => Ok(encodeSummary(album))
            case RenameResult.NotFound       => respondAlbumNotFound
            case RenameResult.Failed         => respondServiceFailure
            case RenameResult.Uncertain      => respondUncertain

    private def respondAlbumNotFound  = NotFound(Map("code" -> "album_not_found"))
    private def respondServiceFailure = InternalServerError(Map("code" -> "service_failure"))
    private def respondUncertain      = InternalServerError(body = Map("code" -> "mutation_uncertain"))
    private val invalidAuthors        = "Select nonempty unique authors from Cosmin, Mara and Iacob"
    private val invalidTitle          = "Supply a non-blank album title"
    private val invalidYear           = "Choose a year from 1900 to 2100"

    private object Page:
      def unapply(query: Query): Option[Int] =
        query.pairs.collect { case ("page", maybePageValue) => maybePageValue } match
          case Vector()            => 1.some
          case Vector(Some(value)) => QueryParamDecoder[Int].decode(QueryParameterValue(value)).toOption
          case _                   => None

    private object MetadataAlbumId:
      def unapply(value: String): Option[AlbumId] =
        UUIDVar.unapply(value).filter(_.toString.equalsIgnoreCase(value)).map(AlbumId(_))

    private given Encoder[AlbumRepository.Metadata] = Encoder.forProduct6("id", "year", "title", "synopsis", "authors", "createdAt"): album =>
      (
        album.id.value.toString,
        album.year: Int,
        album.title: String,
        album.synopsis,
        Author.values.toVector.filter(album.authors.contains),
        album.createdAt.toString
      )

    private given Decoder[AlbumYear] = Decoder.decodeJsonNumber.emap(_.toInt.toRight("Expected an integer year"))
      .emap(_.refineEither[AlbumYearConstraint]).prepare(_.downField("year"))

    private given Decoder[AlbumTitle] = Decoder.decodeString.emap(_.trim.refineEither[Not[Empty] & Not[Blank]]).prepare(_.downField("title"))

    private given Encoder[Album] = Encoder.forProduct4("id", "year", "title", "createdAt"): album =>
      (album.id.value.toString, album.year: Int, album.title: String, album.createdAt.toString)

    private given Encoder[AlbumPage] = Encoder.forProduct5("albums", "page", "pageSize", "totalAlbums", "totalPages"): page =>
      (page.albums.map(encodeSummary), page.page, page.pageSize, page.totalAlbums, page.totalPages)

    private def encodeSummary(album: AlbumRepository.Metadata) =
      Json.obj(
        "id"        -> Json.fromString(album.id.value.toString),
        "year"      -> Json.fromInt(album.year),
        "title"     -> Json.fromString(album.title),
        "createdAt" -> Json.fromString(album.createdAt.toString)
      )
