package photography.adapters.http

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import io.circe.jawn.parse
import io.github.iltotore.iron.*
import munit.CatsEffectSuite
import org.http4s.{Header, Headers, HttpApp, MediaType, Method, Request, Status, Uri}
import org.typelevel.ci.CIString
import org.http4s.headers.`Content-Type`
import photography.domain.album.{Album, AlbumAuthors, AlbumId, AlbumTitle, AlbumYear, Author, Chapter}
import photography.domain.layout.*
import photography.domain.editing.*
import photography.usecases.editing.EditingAccess
import photography.usecases.album.AlbumManager
import photography.usecases.album.AlbumManager.*
import photography.ports.album.AlbumRepository
import org.http4s.headers.`Cache-Control`
import org.http4s.CacheDirective

import java.time.Instant
import java.util.UUID

final class AlbumApiSeamIntegrationTest extends CatsEffectSuite:
  private val id         = AlbumId(new UUID(0L, 1L))
  private val albumStart =
    val templateId      = SpreadTemplateId(new UUID(0L, 2L))
    val textSlot        = SpreadSlot.Text(TextSpreadSlotId(new UUID(0L, 4L)), SlotBox(x = 0.0, y = 0.0, width = 100.0, height = 100.0))
    val emptyPhotoSlots = Vector.empty[SpreadSlot.Photo]
    val emptyPlacements = Vector.empty[SpreadPlacement]
    Spread.AlbumStart(SpreadId(new UUID(0L, 3L)), templateId, photoSlots = emptyPhotoSlots, textSlot, placements = emptyPlacements)
  private val album =
    val createdAt         = Instant.parse("2026-10-24T10:00:00.123Z")
    val emptyChapters     = Vector.empty[Chapter]
    val title: AlbumTitle = "Journey of the Shepherds 2026"
    Album(id, year = 2026, title, synopsis = "A synopsis", authors = Author.all, createdAt, albumStart, chapters = emptyChapters)
  private val albumMetadata = AlbumRepository.Metadata(album.id, album.year, album.title, album.synopsis, album.authors, album.createdAt)
  private val metadata      = s"""{"id":"${id.value}","year":2026,"title":"Journey of the Shepherds 2026","createdAt":"2026-10-24T10:00:00.123Z"}"""
  private val albumPath     = s"/api/albums/${id.value}"
  private val maybeJsonMediaType = MediaType.application.json.some
  private val connection         = EditorConnection(SessionId(new UUID(0L, 10L)), TabId(new UUID(0L, 11L)), ConnectionGeneration(new UUID(0L, 12L)))
  private val credentials        = Vector(
    Header.Raw(CIString("X-Editor-Session"), connection.session.value.toString),
    Header.Raw(CIString("X-Editor-Tab"), connection.tab.value.toString),
    Header.Raw(CIString("X-Editor-Generation"), connection.generation.value.toString)
  )
  private val grant = GrantId(new UUID(0L, 13L))

  Vector("Cluj — 山\nSecond line", "", " \t\n ").foreach { text =>
    val savedAlbum = albumMetadata.copy(synopsis = text)
    val result     = SaveSynopsisResult.Saved(savedAlbum)
    test(s"should deliver ${result.productPrefix} synopsis with exact text ${Json.fromString(text).noSpaces}"):
      val refs           = Refs()
      val server         = buildAlbumApi(refs, synopsisResult = result.pure[IO])
      val encodedAuthors = Json.arr(Json.fromString("Cosmin"), Json.fromString("Mara"), Json.fromString("Iacob"))
      val updatedFields  = Json.obj("synopsis" -> Json.fromString(text), "authors" -> encodedAuthors)
      val expected       = parseJson(metadata).deepMerge(updatedFields)
      val requestBody    = Json.obj("text" -> Json.fromString(text)).noSpaces

      for
        _            <- OpenApiContract.checkRequestBody("/api/albums/{id}/synopsis", Method.PUT, parseJson(requestBody))
        response     <- send(server, Method.PUT, path = s"$albumPath/synopsis", body = requestBody)
        contentCalls <- refs.contentCalls.get
        otherCalls   <- refs.calls.get
        admissions   <- refs.admissions.get
      yield
        assertEquals(response, ApiResponse(Status.Ok, maybeJsonMediaType, expected.some))
        assertEquals(contentCalls, Vector(ContentCall.Synopsis(id, text = text)))
        assertEquals(otherCalls, Vector.empty[String])
        assertEquals(admissions, Vector((connection, EditingAccess.Protection.OwnAlbumOpening(id), grant.some)))
  }

  Author.all.subsets().filter(_.nonEmpty).foreach { selection =>
    val selected              = Author.values.toVector.filter(selection.contains)
    val encodedAuthors        = Json.arr(selected.map(encodeAuthor)*)
    val authors: AlbumAuthors = selection.refineUnsafe
    val result                = SaveAuthorsResult.Saved(albumMetadata.copy(authors = authors))
    test(s"should deliver ${result.productPrefix} authors ${encodedAuthors.noSpaces} in canonical display order"):
      val refs        = Refs()
      val server      = buildAlbumApi(refs, authorsResult = result.pure[IO])
      val requestBody = Json.obj("authors" -> Json.arr(selected.reverse.map(encodeAuthor)*))
      val expected    = parseJson(metadata).deepMerge(Json.obj("synopsis" -> Json.fromString(album.synopsis), "authors" -> encodedAuthors))

      for
        _            <- OpenApiContract.checkRequestBody("/api/albums/{id}/authors", Method.PUT, requestBody)
        response     <- send(server, Method.PUT, path = s"$albumPath/authors", body = requestBody.noSpaces)
        contentCalls <- refs.contentCalls.get
        otherCalls   <- refs.calls.get
        admissions   <- refs.admissions.get
      yield
        assertEquals(response, ApiResponse(Status.Ok, maybeJsonMediaType, expected.some))
        assertEquals(contentCalls, Vector(ContentCall.Authors(id, authors)))
        assertEquals(otherCalls, Vector.empty[String])
        assertEquals(admissions, Vector((connection, EditingAccess.Protection.ActiveTab, none[GrantId])))
  }

  Vector(
    SynopsisScenario(SaveSynopsisResult.NotFound, Status.NotFound, code = "album_not_found"),
    SynopsisScenario(SaveSynopsisResult.Failed, Status.InternalServerError, code = "service_failure"),
    SynopsisScenario(SaveSynopsisResult.Uncertain, Status.InternalServerError, code = "mutation_uncertain")
  ).foreach { scenario =>
    test(s"should deliver synopsis ${scenario.result} without retry or postwrite read"):
      val refs   = Refs()
      val server = buildAlbumApi(refs, synopsisResult = scenario.result.pure[IO])

      for
        response     <- send(server, Method.PUT, path = s"$albumPath/synopsis", body = """{"text":"once"}""")
        contentCalls <- refs.contentCalls.get
        otherCalls   <- refs.calls.get
      yield
        val expected = ApiResponse(scenario.status, maybeJsonMediaType, Json.obj("code" -> Json.fromString(scenario.code)).some)
        assertEquals(response, expected)
        assertEquals(contentCalls, Vector(ContentCall.Synopsis(id, text = "once")))
        assertEquals(otherCalls, Vector.empty[String])
  }

  Vector(
    AuthorsScenario(SaveAuthorsResult.NotFound, Status.NotFound, code = "album_not_found"),
    AuthorsScenario(SaveAuthorsResult.Failed, Status.InternalServerError, code = "service_failure"),
    AuthorsScenario(SaveAuthorsResult.Uncertain, Status.InternalServerError, code = "mutation_uncertain")
  ).foreach { scenario =>
    test(s"should deliver authors ${scenario.result} without retry or postwrite read"):
      val refs                   = Refs()
      val selected: AlbumAuthors = Set(Author.Mara).refineUnsafe
      val server                 = buildAlbumApi(refs, authorsResult = scenario.result.pure[IO])

      for
        response     <- send(server, Method.PUT, path = s"$albumPath/authors", body = """{"authors":["Mara"]}""")
        contentCalls <- refs.contentCalls.get
        otherCalls   <- refs.calls.get
      yield
        val expected = ApiResponse(scenario.status, maybeJsonMediaType, Json.obj("code" -> Json.fromString(scenario.code)).some)
        assertEquals(response, expected)
        assertEquals(contentCalls, Vector(ContentCall.Authors(id, selected)))
        assertEquals(otherCalls, Vector.empty[String])
  }

  test("should reject malformed content and noncanonical targets before any application call"):
    val refs             = Refs()
    val server           = buildAlbumApi(refs)
    val malformedText    = Vector("{", "[]", "null", "{}", """{"text":null}""", """{"text":1}""", """{"text":[]}""")
    val malformedAuthors = Vector(
      "{",
      "[]",
      "null",
      "{}",
      """{"authors":null}""",
      """{"authors":1}""",
      """{"authors":[]}""",
      """{"authors":["Mara","Mara"]}""",
      """{"authors":["Unknown"]}""",
      """{"authors":[null]}"""
    )
    val invalidRequests = malformedText.map(value => InvalidContent(resource = "synopsis", body = value, message = "Supply a text string")) ++
      malformedAuthors.map { value =>
        InvalidContent(
          resource = "authors",
          body = value,
          message = "Select nonempty unique authors from Cosmin, Mara and Iacob"
        )
      }
    val checkPayloads = invalidRequests.traverse_ { scenario =>
      val expected = ApiResponse(Status.BadRequest, maybeJsonMediaType, Json.obj("message" -> Json.fromString(scenario.message)).some)
      send(server, Method.PUT, path = s"$albumPath/${scenario.resource}", body = scenario.body).map(response => assertEquals(response, expected))
    }
    val checkTargets = Vector("bad", "1-1-1-1-1", "00000000-0000-0000-0000-00000000000A").traverse_ { target =>
      Vector("synopsis", "authors").traverse_ { resource =>
        val expected = ApiResponse(Status.NotFound, maybeJsonMediaType, parseJson("""{"code":"album_not_found"}""").some)
        send(server, Method.PUT, path = s"/api/albums/$target/$resource", body = "{}").map(response => assertEquals(response, expected))
      }
    }

    for
      _            <- checkPayloads
      _            <- checkTargets
      contentCalls <- refs.contentCalls.get
      otherCalls   <- refs.calls.get
    yield
      assertEquals(contentCalls, Vector.empty[ContentCall])
      assertEquals(otherCalls, Vector.empty[String])

  test("should read complete lightweight album metadata without invoking an aggregate operation"):
    val refs                          = Refs()
    val savedSynopsis                 = "Ș 日本語\nSecond line"
    val selectedAuthors: AlbumAuthors = Set(Author.Mara).refineUnsafe
    val savedMetadata                 = AlbumRepository.Metadata(album.id, album.year, album.title, savedSynopsis, selectedAuthors, album.createdAt)
    val server                        = buildAlbumApi(refs, metadataResult = AlbumRepository.MetadataResult.Found(savedMetadata))
    val encodedSynopsis               = Json.fromString(value = savedSynopsis).noSpaces
    val expected                      = parseJson(
      s"""{"id":"${id.value}","year":2026,"title":"Journey of the Shepherds 2026",
         "synopsis":$encodedSynopsis,"authors":["Mara"],"createdAt":"2026-10-24T10:00:00.123Z"}"""
    )

    for
      response <- server.app.run(Request[IO](Method.GET, Uri.unsafeFromString(albumPath)))
      _        <- OpenApiContract.checkFiniteResponse("/api/albums/{id}", Method.GET, response)
      body     <- response.as[String]
      calls    <- refs.calls.get
    yield
      assertEquals(response.status, Status.Ok)
      assertEquals(parseJson(body), expected)
      assertEquals(response.headers.get[`Cache-Control`], `Cache-Control`(CacheDirective.`no-store`).some)
      assertEquals(calls, Vector(s"metadata:${id.value}"))

  test("should preserve missing metadata and reject noncanonical identities before reading"):
    val refs   = Refs()
    val server = buildAlbumApi(refs, metadataResult = AlbumRepository.MetadataResult.NotFound)

    for
      missing <- send(server, Method.GET, albumPath, body = "")
      invalid <- send(server, Method.GET, "/api/albums/1-1-1-1-1", body = "")
      calls   <- refs.calls.get
    yield
      val expected = ApiResponse(Status.NotFound, maybeJsonMediaType, parseJson("""{"code":"album_not_found"}""").some)
      assertEquals(missing, expected)
      assertEquals(invalid, expected)
      assertEquals(calls, Vector(s"metadata:${id.value}"))

  test("should use a canonical album identity for uppercase metadata paths"):
    val refs          = Refs()
    val uppercasePath = "/api/albums/00000000-0000-0000-0000-00000000000A"
    val albumId       = AlbumId(new UUID(0L, 10L))
    val savedMetadata = albumMetadata.copy(id = albumId)
    val server        =
      buildAlbumApi(refs, metadataResult = AlbumRepository.MetadataResult.Found(savedMetadata), renameResult = RenameResult.Renamed(savedMetadata))

    for
      readResponse   <- send(server, Method.GET, uppercasePath, body = "")
      renameResponse <- send(server, Method.PATCH, uppercasePath, body = """{"title":"Updated album"}""")
      calls          <- refs.calls.get
    yield
      assertEquals(readResponse.status, Status.Ok)
      assertEquals(renameResponse.status, Status.Ok)
      assertEquals(calls, Vector(s"metadata:${albumId.value}", s"rename:${albumId.value}:Updated album"))

  test("should expose metadata database failures rather than empty successful responses"):
    val server = buildAlbumApi(Refs(), metadataResult = AlbumRepository.MetadataResult.Failed(AlbumRepository.Failure.DatabaseFailure))

    send(server, Method.GET, albumPath, body = "").map: response =>
      assertEquals(response, ApiResponse(Status.InternalServerError, maybeJsonMediaType, parseJson("""{"code":"service_failure"}""").some))

  test("should list exact album metadata and forward default and explicit pages"):
    val refs         = Refs()
    val page         = AlbumPage(albums = Vector(albumMetadata), page = 2, pageSize = 6, totalAlbums = 7, totalPages = 2)
    val server       = buildAlbumApi(refs, listAlbumsResult = ListAlbumsResult.Listed(page))
    val paths        = Vector("/api/albums", "/api/albums?page=99", "/api/albums?page=0", "/api/albums?page=-1")
    val emptyServer  = buildAlbumApi(Refs())
    val expectedPage =
      parse(s"""{"albums":[$metadata],"page":2,"pageSize":6,"totalAlbums":7,"totalPages":2}""").fold(error => fail(error.message), identity)
    val expectedEmpty = parse("""{"albums":[],"page":1,"pageSize":6,"totalAlbums":0,"totalPages":0}""").fold(error => fail(error.message), identity)
    val expectedResponses = Vector.fill(paths.size)(ApiResponse(Status.Ok, maybeJsonMediaType, expectedPage.some))

    for
      responses <- paths.traverse(path => send(server, Method.GET, path = path, body = ""))
      empty     <- send(emptyServer, Method.GET, path = "/api/albums", body = "")
      calls     <- refs.calls.get
    yield
      assertEquals(responses, expectedResponses)
      assertEquals(empty, ApiResponse(Status.Ok, maybeJsonMediaType, expectedEmpty.some))
      assertEquals(calls, Vector("list:1", "list:99", "list:0", "list:-1"))

  test("should reject malformed and repeated page parameters without calling the application"):
    val refs    = Refs()
    val server  = buildAlbumApi(refs)
    val queries = Vector("page", "page=", "page=no", "page=1.5", "page=2147483648", "page=1&page=2", "page=1&page=no", "page=1&page")

    for
      responses <- queries.traverse(query => send(server, Method.GET, path = s"/api/albums?$query", body = ""))
      calls     <- refs.calls.get
    yield
      assertEquals(responses.map(_.status), Vector.fill(queries.size)(Status.BadRequest))
      assertEquals(responses.map(_.maybeContentType), Vector.fill(queries.size)(maybeJsonMediaType))
      assert(responses.forall(hasValidationFeedback))
      assertEquals(calls, Vector.empty)

  test("should create with a required year and accept a trimmed free-form rename"):
    val refs                  = Refs()
    val server                = buildAlbumApi(refs)
    val maybeExpectedMetadata = parse(metadata).fold(error => fail(error.message), identity).some
    val createBody            = """{"year":2026}"""
    val renameBody            = """{"title":"\tAsian capitals\n"}"""

    for
      _       <- OpenApiContract.checkRequestBody("/api/albums", Method.POST, parseJson(createBody))
      created <- send(server, Method.POST, path = "/api/albums", body = createBody)
      _       <- OpenApiContract.checkRequestBody("/api/albums/{id}", Method.PATCH, parseJson(renameBody))
      renamed <- send(server, Method.PATCH, path = albumPath, body = renameBody)
      calls   <- refs.calls.get
    yield
      assertEquals(created, ApiResponse(Status.Created, maybeJsonMediaType, maybeExpectedMetadata))
      assertEquals(renamed, ApiResponse(Status.Ok, maybeJsonMediaType, maybeExpectedMetadata))
      assertEquals(calls, Vector("create:2026", s"rename:${id.value}:Asian capitals"))

  test("should return validation feedback for invalid title bodies without calling the application"):
    val refs         = Refs()
    val server       = buildAlbumApi(refs)
    val malformed    = Vector("{}", "{", "[]")
    val invalidYears =
      Vector("""{"title":"Coast"}""", """{"year":null}""", """{"year":"2026"}""", """{"year":2026.5}""", """{"year":1899}""", """{"year":2101}""")
    val invalidTitles = Vector("""{"title":""}""", """{"title":" \t\n "}""", """{"title":null}""", """{"title":3}""")
    val requests      = (malformed ++ invalidYears).map(body => (method = Method.POST, path = "/api/albums", body = body)) ++
      (malformed ++ invalidTitles).map(body => (method = Method.PATCH, path = albumPath, body = body))

    for
      responses <- requests.traverse(request => send(server, request.method, path = request.path, body = request.body))
      calls     <- refs.calls.get
    yield
      assertEquals(responses.map(_.status), Vector.fill(requests.size)(Status.BadRequest))
      assertEquals(responses.map(_.maybeContentType), Vector.fill(requests.size)(maybeJsonMediaType))
      assert(responses.forall(hasValidationFeedback))
      assertEquals(calls, Vector.empty)

  test("should expose no album deletion operation"):
    val refs   = Refs()
    val server = buildAlbumApi(refs)

    for
      deleted <- server.app.run(Request[IO](Method.DELETE, Uri.unsafeFromString(albumPath)))
      calls   <- refs.calls.get
    yield
      assertEquals(deleted.status, Status.NotFound)
      assertEquals(calls, Vector.empty[String])

  test("should give malformed and unknown album IDs the same missing-resource response"):
    val refs   = Refs()
    val server = buildAlbumApi(
      refs,
      renameResult = RenameResult.NotFound
    )
    val paths        = Vector(albumPath, "/api/albums/not-a-uuid", "/api/albums/1-1-1-1-1")
    val requests     = paths.map(Method.PATCH -> _)
    val expectedBody = parse("""{"code":"album_not_found"}""").fold(error => fail(error.message), identity)
    val expected     = Vector.fill(requests.size)(ApiResponse(Status.NotFound, maybeJsonMediaType, expectedBody.some))
    val responses    = requests.traverse { case (method, path) =>
      send(server, method, path = path, body = """{"year":2026,"title":"Journey of the Shepherds 2026"}""")
    }

    for
      actual <- responses
      calls  <- refs.calls.get
    yield
      assertEquals(actual, expected)
      assertEquals(calls, Vector(s"rename:${id.value}:Journey of the Shepherds 2026"))

  test("should translate every application's service failure to the same JSON error"):
    val server = buildAlbumApi(
      Refs(),
      listAlbumsResult = ListAlbumsResult.Failed,
      createAlbumResult = CreateAlbumResult.Failed,
      renameResult = RenameResult.Failed
    )
    val operations = Vector(
      Method.GET   -> "/api/albums",
      Method.POST  -> "/api/albums",
      Method.PATCH -> albumPath
    )
    val expectedBody = parse("""{"code":"service_failure"}""").fold(error => fail(error.message), identity)
    val expected     = Vector.fill(operations.size)(ApiResponse(Status.InternalServerError, maybeJsonMediaType, expectedBody.some))

    operations.traverse { case (method, path) =>
      send(server, method, path = path, body = """{"year":2026,"title":"Journey of the Shepherds 2026"}""")
    }
      .map(responses => assertEquals(responses, expected))

  test("should distinguish uncertain rename acknowledgement from a failed write"):
    val server       = buildAlbumApi(Refs(), renameResult = RenameResult.Uncertain)
    val expectedBody = Json.obj("code" -> Json.fromString("mutation_uncertain"))

    send(server, Method.PATCH, path = albumPath, body = """{"title":"Updated album"}""").map { response =>
      assertEquals(response, ApiResponse(Status.InternalServerError, maybeJsonMediaType, expectedBody.some))
    }

  test("should reject duplicate years and expose no year-edit operation"):
    val refs     = Refs()
    val server   = buildAlbumApi(refs)
    val taken    = buildAlbumApi(Refs(), createAlbumResult = CreateAlbumResult.YearAlreadyUsed)
    val yearEdit = Request[IO](Method.PUT, Uri.unsafeFromString(s"$albumPath/year")).withEntity("""{"year":2027}""")

    for
      changed   <- server.app.run(yearEdit)
      duplicate <- send(taken, Method.POST, path = "/api/albums", body = """{"year":2026}""")
      calls     <- refs.calls.get
    yield
      assertEquals(changed.status, Status.NotFound)
      assertEquals(duplicate.status, Status.BadRequest)
      assert(hasValidationFeedback(duplicate))
      assertEquals(calls, Vector.empty)

  test("should bind synopsis writes to the requested album opening and author writes to the active tab"):
    val server       = buildAlbumApi(Refs())
    val declarations = Vector(
      s"$albumPath/synopsis" -> EditingAccess.Protection.OwnAlbumOpening(id),
      s"$albumPath/authors"  -> EditingAccess.Protection.ActiveTab
    )

    declarations.foreach { case (path, protection) =>
      val maybeActualAccess   = server.definition.routes.lift(Request[IO](Method.PUT, Uri.unsafeFromString(path))).map(_.access)
      val maybeExpectedAccess = Routes.Access.Editor(protection).some
      assertEquals(maybeActualAccess, maybeExpectedAccess)
    }

  final private case class Refs():
    val calls: Ref[IO, Vector[String]]             = Ref.unsafe(Vector.empty)
    val contentCalls: Ref[IO, Vector[ContentCall]] = Ref.unsafe(a = Vector.empty[ContentCall])
    val admissions: Ref[IO, Vector[(editor: EditorConnection, protection: EditingAccess.Protection, grant: Option[GrantId])]] =
      Ref.unsafe(Vector.empty)

  private enum ContentCall:
    case Synopsis(album: AlbumId, text: String)
    case Authors(album: AlbumId, authors: AlbumAuthors)

  final private case class SynopsisScenario(result: SaveSynopsisResult, status: Status, code: String)
  final private case class AuthorsScenario(result: SaveAuthorsResult, status: Status, code: String)
  final private case class InvalidContent(resource: String, body: String, message: String)

  final private case class ApiResponse(status: Status, maybeContentType: Option[MediaType], maybeBody: Option[Json])
  final private case class Api(definition: Routes[IO], app: HttpApp[IO])

  private def buildAlbumApi(
      refs: Refs,
      listAlbumsResult: ListAlbumsResult =
        ListAlbumsResult.Listed(AlbumPage(albums = Vector.empty[AlbumRepository.Metadata], page = 1, pageSize = 6, totalAlbums = 0, totalPages = 0)),
      createAlbumResult: CreateAlbumResult = CreateAlbumResult.Created(album),
      renameResult: RenameResult = RenameResult.Renamed(albumMetadata),
      metadataResult: AlbumRepository.MetadataResult = AlbumRepository.MetadataResult.Found(albumMetadata),
      synopsisResult: IO[SaveSynopsisResult] = new AssertionError("Unexpected synopsis mutation").raiseError[IO, SaveSynopsisResult],
      authorsResult: IO[SaveAuthorsResult] = new AssertionError("Unexpected author mutation").raiseError[IO, SaveAuthorsResult]
  ) =
    val albums = new AlbumManager[IO]:
      override def saveSynopsis(id: AlbumId, text: String): IO[AlbumManager.SaveSynopsisResult] =
        refs.contentCalls.update(_ :+ ContentCall.Synopsis(id, text = text)) >> synopsisResult
      override def saveAuthors(id: AlbumId, authors: AlbumAuthors): IO[AlbumManager.SaveAuthorsResult] =
        refs.contentCalls.update(_ :+ ContentCall.Authors(id, authors)) >> authorsResult
      override def list(page: Int): IO[ListAlbumsResult]          = refs.calls.update(_ :+ s"list:$page").as(listAlbumsResult)
      override def create(year: AlbumYear): IO[CreateAlbumResult] =
        refs.calls.update(_ :+ s"create:$year").as(createAlbumResult)
      override def rename(albumId: AlbumId, title: AlbumTitle): IO[RenameResult] =
        refs.calls.update(_ :+ s"rename:${albumId.value}:$title").as(renameResult)
    val metadata = new AlbumRepository.MetadataRead[IO]:
      override def readMetadata(album: AlbumId): IO[AlbumRepository.MetadataResult] =
        refs.calls.update(_ :+ s"metadata:${album.value}").as(metadataResult)
    val access = new EditingAccess[IO]:
      override def run[A](
          editor: EditorConnection,
          protection: EditingAccess.Protection,
          maybeGrant: Option[GrantId]
      )(write: IO[A]): IO[EditingAccess.Result[A]] =
        refs.admissions.update(_ :+ (editor, protection, maybeGrant)) >> write.map(EditingAccess.Result.Completed(_))
    val definitions = AlbumApi.make(albums, metadata)
    Api(definitions, OpenApiContract.buildCheckedRoutes(definitions, access).orNotFound)

  private def send(server: Api, method: Method, path: String, body: String) =
    val original = Request[IO](method, Uri.unsafeFromString(path)).withEntity(body).putHeaders(`Content-Type`(MediaType.application.json))
    val request  =
      if method === Method.PUT && path.endsWith("/authors") then original.withHeaders(original.headers ++ Headers(credentials))
      else if method === Method.PUT && path.endsWith("/synopsis") then
        original.withHeaders(original.headers ++ Headers(credentials)).putHeaders("X-Editor-Grant" -> grant.value.toString)
      else original

    for
      response     <- server.app.run(request)
      responseText <- response.as[String]
    yield
      val maybeBody = Option.when(responseText.nonEmpty)(parseJson(responseText))
      ApiResponse(response.status, response.contentType.map(_.mediaType), maybeBody)

  private def hasValidationFeedback(response: ApiResponse) =
    response.maybeBody.exists: body =>
      body.asObject.exists(_.keys.toSet === Set("message")) && body.hcursor.get[String]("message").toOption.exists(_.nonEmpty)

  private def parseJson(value: String)     = parse(value).fold(error => fail(error.message), identity)
  private def encodeAuthor(author: Author) =
    val name = author match
      case Author.Cosmin => "Cosmin"
      case Author.Mara   => "Mara"
      case Author.Iacob  => "Iacob"
    Json.fromString(name)
