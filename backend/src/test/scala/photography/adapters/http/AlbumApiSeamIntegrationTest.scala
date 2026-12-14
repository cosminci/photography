package photography.adapters.http

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import io.circe.jawn.parse
import io.github.iltotore.iron.*
import munit.CatsEffectSuite
import org.http4s.{Header, Headers, MediaType, Method, Request, Status, Uri}
import org.typelevel.ci.CIString
import org.http4s.headers.`Content-Type`
import photography.domain.album.{Album, AlbumAuthors, AlbumId, AlbumTitle, AlbumYear, Author, Chapter}
import photography.domain.layout.*
import photography.domain.editing.*
import photography.usecases.editing.EditingGuard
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
    val templateId = SpreadTemplateId(new UUID(0L, 2L))
    val textSlot   = SpreadSlot.Text(TextSpreadSlotId(new UUID(0L, 4L)), SlotBox(x = 0.0, y = 0.0, width = 100.0, height = 100.0))
    Spread.AlbumStart(
      SpreadId(new UUID(0L, 3L)),
      templateId,
      photoSlots = Vector.empty[SpreadSlot.Photo],
      textSlot,
      placements = Vector.empty[SpreadPlacement]
    )
  private val album =
    val createdAt         = Instant.parse("2026-10-24T10:00:00.123Z")
    val title: AlbumTitle = "Journey of the Shepherds 2026"
    Album(id, year = 2026, title, synopsis = "A synopsis", authors = Author.all, createdAt, albumStart, chapters = Vector.empty[Chapter])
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
      val refs          = Refs()
      val routes        = buildApi(refs, synopsisResult = result)
      val authors       = Json.arr(Json.fromString("Cosmin"), Json.fromString("Mara"), Json.fromString("Iacob"))
      val updatedFields = Json.obj("synopsis" -> Json.fromString(text), "authors" -> authors)
      val expected      = parseJson(metadata).deepMerge(updatedFields)
      val requestBody   = Json.obj("text" -> Json.fromString(text)).noSpaces

      for
        response <- send(routes, Method.PUT, path = s"$albumPath/synopsis", body = requestBody)
        synopses <- refs.synopses.get
      yield
        assertEquals(response, ApiResponse(Status.Ok, maybeJsonMediaType, expected.some))
        assertEquals(synopses, Vector(Synopsis(id, text = text)))
  }

  Author.all.subsets().filter(_.nonEmpty).foreach { selection =>
    val selected              = Author.values.toVector.filter(selection.contains)
    val encodedAuthors        = Json.arr(selected.map(encodeAuthor)*)
    val authors: AlbumAuthors = selection.refineUnsafe
    val result                = SaveAuthorsResult.Saved(albumMetadata.copy(authors = authors))
    test(s"should deliver ${result.productPrefix} authors ${encodedAuthors.noSpaces} in canonical display order"):
      val refs        = Refs()
      val routes      = buildApi(refs, authorsResult = result)
      val requestBody = Json.obj("authors" -> Json.arr(selected.reverse.map(encodeAuthor)*))
      val expected    = parseJson(metadata).deepMerge(Json.obj("synopsis" -> Json.fromString(album.synopsis), "authors" -> encodedAuthors))

      for
        response <- send(routes, Method.PUT, path = s"$albumPath/authors", body = requestBody.noSpaces)
        writes   <- refs.authors.get
      yield
        assertEquals(response, ApiResponse(Status.Ok, maybeJsonMediaType, expected.some))
        assertEquals(writes, Vector(Authors(id, authors)))
  }

  Vector(
    SynopsisScenario(SaveSynopsisResult.NotFound, Status.NotFound, code = "album_not_found"),
    SynopsisScenario(SaveSynopsisResult.Failed, Status.InternalServerError, code = "service_failure"),
    SynopsisScenario(SaveSynopsisResult.Uncertain, Status.InternalServerError, code = "mutation_uncertain")
  ).foreach { scenario =>
    test(s"should deliver synopsis ${scenario.result} without retry"):
      val refs   = Refs()
      val routes = buildApi(refs, synopsisResult = scenario.result)

      for
        response <- send(routes, Method.PUT, path = s"$albumPath/synopsis", body = """{"text":"once"}""")
        synopses <- refs.synopses.get
      yield
        val expected = ApiResponse(scenario.status, maybeJsonMediaType, Json.obj("code" -> Json.fromString(scenario.code)).some)
        assertEquals(response, expected)
        assertEquals(synopses, Vector(Synopsis(id, text = "once")))
  }

  Vector(
    AuthorsScenario(SaveAuthorsResult.NotFound, Status.NotFound, code = "album_not_found"),
    AuthorsScenario(SaveAuthorsResult.Failed, Status.InternalServerError, code = "service_failure"),
    AuthorsScenario(SaveAuthorsResult.Uncertain, Status.InternalServerError, code = "mutation_uncertain")
  ).foreach { scenario =>
    test(s"should deliver authors ${scenario.result} without retry"):
      val refs                   = Refs()
      val selected: AlbumAuthors = Set(Author.Mara).refineUnsafe
      val routes                 = buildApi(refs, authorsResult = scenario.result)

      for
        response <- send(routes, Method.PUT, path = s"$albumPath/authors", body = """{"authors":["Mara"]}""")
        authors  <- refs.authors.get
      yield
        val expected = ApiResponse(scenario.status, maybeJsonMediaType, Json.obj("code" -> Json.fromString(scenario.code)).some)
        assertEquals(response, expected)
        assertEquals(authors, Vector(Authors(id, selected)))
  }

  test("should reject malformed content and noncanonical targets before any application call"):
    val refs             = Refs()
    val routes           = buildApi(refs)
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
      send(routes, Method.PUT, path = s"$albumPath/${scenario.resource}", body = scenario.body).map(response => assertEquals(response, expected))
    }
    val checkTargets = Vector("bad", "1-1-1-1-1", "00000000-0000-0000-0000-00000000000A").traverse_ { target =>
      Vector("synopsis", "authors").traverse_ { resource =>
        val expected = ApiResponse(Status.NotFound, maybeJsonMediaType, parseJson("""{"code":"album_not_found"}""").some)
        send(routes, Method.PUT, path = s"/api/albums/$target/$resource", body = "{}").map(response => assertEquals(response, expected))
      }
    }

    for
      _        <- checkPayloads
      _        <- checkTargets
      synopses <- refs.synopses.get
      authors  <- refs.authors.get
    yield
      assertEquals(synopses, Vector.empty)
      assertEquals(authors, Vector.empty)

  test("should read complete lightweight album metadata without invoking an aggregate operation"):
    val savedSynopsis                 = "Ș 日本語\nSecond line"
    val selectedAuthors: AlbumAuthors = Set(Author.Mara).refineUnsafe
    val savedMetadata                 = AlbumRepository.Metadata(album.id, album.year, album.title, savedSynopsis, selectedAuthors, album.createdAt)
    val routes                        = buildApi(Refs(), metadataResult = AlbumRepository.MetadataResult.Found(savedMetadata))
    val encodedSynopsis               = Json.fromString(value = savedSynopsis).noSpaces
    val expected                      = parseJson(
      s"""{"id":"${id.value}","year":2026,"title":"Journey of the Shepherds 2026",
         "synopsis":$encodedSynopsis,"authors":["Mara"],"createdAt":"2026-10-24T10:00:00.123Z"}"""
    )

    for
      response <- mount(routes).run(Request[IO](Method.GET, Uri.unsafeFromString(albumPath)))
      body     <- response.as[String]
    yield
      assertEquals(response.status, Status.Ok)
      assertEquals(parseJson(body), expected)
      assertEquals(response.headers.get[`Cache-Control`], `Cache-Control`(CacheDirective.`no-store`).some)

  test("should return not found for missing metadata and noncanonical identities"):
    val expected = ApiResponse(Status.NotFound, maybeJsonMediaType, parseJson("""{"code":"album_not_found"}""").some)

    for
      missingResponse <- send(buildApi(Refs(), metadataResult = AlbumRepository.MetadataResult.NotFound), Method.GET, albumPath, body = "")
      invalidResponse <- send(buildApi(Refs()), Method.GET, "/api/albums/1-1-1-1-1", body = "")
    yield
      assertEquals(missingResponse, expected)
      assertEquals(invalidResponse, expected)

  test("should expose metadata database failures rather than empty successful responses"):
    val routes = buildApi(Refs(), metadataResult = AlbumRepository.MetadataResult.Failed(AlbumRepository.Failure.DatabaseFailure))

    send(routes, Method.GET, albumPath, body = "").map: response =>
      assertEquals(response, ApiResponse(Status.InternalServerError, maybeJsonMediaType, parseJson("""{"code":"service_failure"}""").some))

  test("should list exact album metadata and forward default and explicit pages"):
    val pageResult   = AlbumPage(albums = Vector(albumMetadata), page = 2, pageSize = 6, totalAlbums = 7, totalPages = 2)
    val cases        = Vector("/api/albums" -> 1, "/api/albums?page=99" -> 99, "/api/albums?page=0" -> 0, "/api/albums?page=-1" -> -1)
    val expectedPage =
      parse(s"""{"albums":[$metadata],"page":2,"pageSize":6,"totalAlbums":7,"totalPages":2}""").fold(error => fail(error.message), identity)
    val expectedEmpty = parse("""{"albums":[],"page":1,"pageSize":6,"totalAlbums":0,"totalPages":0}""").fold(error => fail(error.message), identity)

    cases.traverse_ { case (path, requested) =>
      val routes =
        buildApi(Refs(), listResult = ListAlbumsResult.Listed(pageResult), expectedPageNumber = requested)
      send(routes, Method.GET, path = path, body = "").map { response =>
        assertEquals(response, ApiResponse(Status.Ok, maybeJsonMediaType, expectedPage.some))
      }
    } >> send(buildApi(Refs()), Method.GET, path = "/api/albums", body = "").map { response =>
      assertEquals(response, ApiResponse(Status.Ok, maybeJsonMediaType, expectedEmpty.some))
    }

  test("should reject malformed and repeated page parameters without calling the application"):
    val routes  = buildApi(Refs())
    val queries = Vector("page", "page=", "page=no", "page=1.5", "page=2147483648", "page=1&page=2", "page=1&page=no", "page=1&page")

    queries.traverse(query => send(routes, Method.GET, path = s"/api/albums?$query", body = "")).map { responses =>
      assertEquals(responses.map(_.status), Vector.fill(queries.size)(Status.BadRequest))
      assertEquals(responses.map(_.maybeContentType), Vector.fill(queries.size)(maybeJsonMediaType))
      assert(responses.forall(hasValidationFeedback))
    }

  test("should create with a required year and accept a trimmed free-form rename"):
    val refs                  = Refs()
    val routes                = buildApi(refs)
    val maybeExpectedMetadata = parse(metadata).fold(error => fail(error.message), identity).some

    for
      created <- send(routes, Method.POST, path = "/api/albums", body = """{"year":2026}""")
      renamed <- send(routes, Method.PATCH, path = albumPath, body = """{"title":"\tAsian capitals\n"}""")
      years   <- refs.creations.get
      titles  <- refs.renames.get
    yield
      assertEquals(created, ApiResponse(Status.Created, maybeJsonMediaType, maybeExpectedMetadata))
      assertEquals(renamed, ApiResponse(Status.Ok, maybeJsonMediaType, maybeExpectedMetadata))
      assertEquals(years, Vector[AlbumYear](2026))
      assertEquals(titles, Vector(Rename(id, title = "Asian capitals")))

  test("should return validation feedback for invalid title bodies without calling the application"):
    val refs         = Refs()
    val routes       = buildApi(refs)
    val malformed    = Vector("{}", "{", "[]")
    val invalidYears =
      Vector("""{"title":"Coast"}""", """{"year":null}""", """{"year":"2026"}""", """{"year":2026.5}""", """{"year":1899}""", """{"year":2101}""")
    val invalidTitles = Vector("""{"title":""}""", """{"title":" \t\n "}""", """{"title":null}""", """{"title":3}""")
    val requests      = (malformed ++ invalidYears).map(body => (Method.POST, "/api/albums", body)) ++
      (malformed ++ invalidTitles).map(body => (Method.PATCH, albumPath, body))

    for
      responses <- requests.traverse { case (method, path, body) => send(routes, method, path = path, body = body) }
      years     <- refs.creations.get
      titles    <- refs.renames.get
    yield
      assertEquals(responses.map(_.status), Vector.fill(requests.size)(Status.BadRequest))
      assertEquals(responses.map(_.maybeContentType), Vector.fill(requests.size)(maybeJsonMediaType))
      assert(responses.forall(hasValidationFeedback))
      assertEquals(years, Vector.empty)
      assertEquals(titles, Vector.empty)

  test("should expose no album deletion operation"):
    val routes = buildApi(Refs())

    mount(routes).run(Request[IO](Method.DELETE, Uri.unsafeFromString(albumPath))).map(deleted => assertEquals(deleted.status, Status.NotFound))

  test("should give malformed and unknown album IDs the same missing-resource response"):
    val refs   = Refs()
    val routes = buildApi(
      refs,
      renameResult = RenameResult.NotFound
    )
    val paths        = Vector(albumPath, "/api/albums/not-a-uuid", "/api/albums/1-1-1-1-1")
    val requests     = paths.map(Method.PATCH -> _)
    val expectedBody = parse("""{"code":"album_not_found"}""").fold(error => fail(error.message), identity)
    val expected     = Vector.fill(requests.size)(ApiResponse(Status.NotFound, maybeJsonMediaType, expectedBody.some))
    val responses    = requests.traverse { case (method, path) =>
      send(routes, method, path = path, body = """{"year":2026,"title":"Journey of the Shepherds 2026"}""")
    }

    for
      actual <- responses
      titles <- refs.renames.get
    yield
      assertEquals(actual, expected)
      assertEquals(titles, Vector(Rename(id, title = "Journey of the Shepherds 2026")))

  test("should translate every application's service failure to the same JSON error"):
    val routes = buildApi(
      Refs(),
      listResult = ListAlbumsResult.Failed,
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
      send(routes, method, path = path, body = """{"year":2026,"title":"Journey of the Shepherds 2026"}""")
    }
      .map(responses => assertEquals(responses, expected))

  test("should reject duplicate years and expose no year-edit operation"):
    val refs     = Refs()
    val routes   = buildApi(refs)
    val taken    = buildApi(Refs(), createAlbumResult = CreateAlbumResult.YearAlreadyUsed)
    val yearEdit = Request[IO](Method.PUT, Uri.unsafeFromString(s"$albumPath/year")).withEntity("""{"year":2027}""")

    for
      changed   <- mount(routes).run(yearEdit)
      duplicate <- send(taken, Method.POST, path = "/api/albums", body = """{"year":2026}""")
      years     <- refs.creations.get
      titles    <- refs.renames.get
    yield
      assertEquals(changed.status, Status.NotFound)
      assertEquals(duplicate.status, Status.BadRequest)
      assert(hasValidationFeedback(duplicate))
      assertEquals(years, Vector.empty)
      assertEquals(titles, Vector.empty)

  test("should bind synopsis writes to the requested album opening and author writes to the active tab"):
    val routes       = buildApi(Refs())
    val declarations = Vector(
      s"$albumPath/synopsis" -> EditingGuard.Protection.OwnAlbumOpening(id),
      s"$albumPath/authors"  -> EditingGuard.Protection.ActiveTab
    )

    declarations.foreach { case (path, protection) =>
      val maybeActualAccess   = routes.routes.lift(Request[IO](Method.PUT, Uri.unsafeFromString(path))).map(_.access)
      val maybeExpectedAccess = Routes.Access.Editor(protection).some
      assertEquals(maybeActualAccess, maybeExpectedAccess)
    }

  final private case class Synopsis(album: AlbumId, text: String)
  final private case class Authors(album: AlbumId, authors: AlbumAuthors)
  final private case class Rename(album: AlbumId, title: AlbumTitle)

  final private case class SynopsisScenario(result: SaveSynopsisResult, status: Status, code: String)
  final private case class AuthorsScenario(result: SaveAuthorsResult, status: Status, code: String)
  final private case class InvalidContent(resource: String, body: String, message: String)

  final private case class ApiResponse(status: Status, maybeContentType: Option[MediaType], maybeBody: Option[Json])

  private def send(routes: Routes[IO], method: Method, path: String, body: String) =
    val original = Request[IO](method, Uri.unsafeFromString(path)).withEntity(body).putHeaders(`Content-Type`(MediaType.application.json))
    val request  =
      if method === Method.PUT && path.endsWith("/authors") then original.withHeaders(original.headers ++ Headers(credentials))
      else if method === Method.PUT && path.endsWith("/synopsis") then
        original.withHeaders(original.headers ++ Headers(credentials)).putHeaders("X-Editor-Grant" -> grant.value.toString)
      else original

    for
      response <- mount(routes).run(request)
      body     <- response.as[String]
    yield
      val maybeBody = Option.when(body.nonEmpty)(parse(body).fold(error => fail(error.message), identity))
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
    Json.fromString(value = name)

  private def mount(routes: Routes[IO]) =
    val guard = new EditingGuard[IO]:
      override def runAuthorized[A](
          editor: EditorConnection,
          protection: EditingGuard.Protection,
          maybeGrant: Option[GrantId]
      )(write: IO[A]): IO[EditingGuard.Result[A]] =
        write.map(EditingGuard.Result.Completed(_))
    Routes.make(guard)(routes).orNotFound

  final private case class Refs():
    val creations: Ref[IO, Vector[AlbumYear]] = Ref.unsafe(Vector.empty)
    val renames: Ref[IO, Vector[Rename]]      = Ref.unsafe(Vector.empty)
    val synopses: Ref[IO, Vector[Synopsis]]   = Ref.unsafe(Vector.empty)
    val authors: Ref[IO, Vector[Authors]]     = Ref.unsafe(Vector.empty)

  private def emptyPage = AlbumPage(albums = Vector.empty[AlbumRepository.Metadata], page = 1, pageSize = 6, totalAlbums = 0, totalPages = 0)

  private def buildApi(
      refs: Refs,
      listResult: ListAlbumsResult = ListAlbumsResult.Listed(emptyPage),
      createAlbumResult: CreateAlbumResult = CreateAlbumResult.Created(album),
      renameResult: RenameResult = RenameResult.Renamed(albumMetadata),
      metadataResult: AlbumRepository.MetadataResult = AlbumRepository.MetadataResult.Found(albumMetadata),
      synopsisResult: SaveSynopsisResult | AssertionError = new AssertionError("Unexpected synopsis mutation"),
      authorsResult: SaveAuthorsResult | AssertionError = new AssertionError("Unexpected author mutation"),
      expectedPageNumber: Int = 1
  ) =
    val albums = new AlbumManager[IO]:
      override def saveSynopsis(id: AlbumId, text: String): IO[AlbumManager.SaveSynopsisResult] =
        refs.synopses.update(_ :+ Synopsis(id, text = text)) >> {
          synopsisResult match
            case value: SaveSynopsisResult => value.pure[IO]
            case error: AssertionError     => error.raiseError[IO, SaveSynopsisResult]
        }
      override def saveAuthors(id: AlbumId, authors: AlbumAuthors): IO[AlbumManager.SaveAuthorsResult] =
        refs.authors.update(_ :+ Authors(id, authors)) >> {
          authorsResult match
            case value: SaveAuthorsResult => value.pure[IO]
            case error: AssertionError    => error.raiseError[IO, SaveAuthorsResult]
        }
      override def list(page: Int): IO[ListAlbumsResult] =
        (if page === expectedPageNumber then listResult else ListAlbumsResult.Failed).pure[IO]
      override def create(year: AlbumYear): IO[CreateAlbumResult] =
        refs.creations.update(_ :+ year).as(createAlbumResult)
      override def rename(albumId: AlbumId, title: AlbumTitle): IO[RenameResult] =
        refs.renames.update(_ :+ Rename(albumId, title)).as(renameResult)
    val metadata = new AlbumRepository.MetadataReader[IO]:
      override def readMetadata(album: AlbumId): IO[AlbumRepository.MetadataResult] =
        if album.value === id.value then metadataResult.pure[IO]
        else new AssertionError(s"Unexpected metadata read for ${album.value}").raiseError[IO, AlbumRepository.MetadataResult]
    AlbumApi.make(albums, metadata)
