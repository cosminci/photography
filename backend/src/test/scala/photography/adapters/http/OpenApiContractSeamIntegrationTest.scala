package photography.adapters.http

import cats.Monad
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import io.circe.Json
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.http4s.{Header, Headers, HttpApp, HttpRoutes, Method, Request, Response, Status, Uri}
import org.http4s.circe.CirceEntityCodec.*
import org.typelevel.ci.CIString
import org.typelevel.doobie.ConnectionIO
import org.typelevel.doobie.implicits.*
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import photography.adapters.filesystem.FileThumbnailStorage
import photography.adapters.sqlite.photo.SqlitePhotoRepository
import photography.app.config.SqliteConfig
import photography.app.runtime.{AppResourcesBuilder, Main, Programs, ProgramsBuilder}
import photography.capabilities.{Clock, IdGenerator}
import photography.domain.album.*
import photography.domain.editing.{EditingTarget, EditorConnection, EditorId, GrantId, SessionId, TabId, TargetRevision}
import photography.domain.layout.SpreadId
import photography.ports.album.AlbumCompositionRepository.OpeningResult
import photography.ports.photo.PhotoRepository.WriteResult
import photography.usecases.editing.EditorSessionManager.{BindResult, RegisterResult, SelectResult}
import photography.usecases.photo.ChapterPhotoInventory.{ProcessingState, Result as InventoryResult}

import java.nio.file.{Files, Path}
import java.util.UUID
import scala.concurrent.duration.*

final class OpenApiContractSeamIntegrationTest extends CatsEffectSuite:
  private given Logger[IO]           = Slf4jLogger.getLogger[IO]
  private given Logger[ConnectionIO] = Slf4jLogger.getLogger[ConnectionIO]
  private given Clock[IO]            = Clock.make[IO]
  private given IdGenerator[IO]      = IdGenerator.make[IO]

  test("should match registered operations and protected route credentials to OpenAPI"):
    buildFixture.use: fixture =>
      OpenApiContract.checkRouteRegistration(fixture.definitions, fixture.managers.editingAccess)

  test("should detect a malformed-path handler that would shadow a published route"):
    val shadowingHandler = new Routes[IO]:
      override def routes: PartialFunction[Request[IO], Routes.Route[IO, ?]]             = PartialFunction.empty
      override def rejectMalformedPath: PartialFunction[Request[IO], Routes.MissingPath] =
        case request if request.method === Method.GET && request.uri.path.renderString === "/api/albums" => Routes.MissingPath.Empty

    buildFixture.use: fixture =>
      OpenApiContract.checkRouteRegistration(shadowingHandler :: fixture.definitions, fixture.managers.editingAccess).attempt.map:
        registrationResult =>
          assert(registrationResult.left.exists(_.getMessage.contains("A malformed-path handler matches GET /api/albums")))

  test("should reject any production route pattern without a published operation"):
    buildFixture.use(fixture => OpenApiContract.checkRouteSourceInventory(fixture.definitions.size))

  test("should report readiness issues from the live export snapshot"):
    buildFixture.use: fixture =>
      val server = buildCheckedServer(fixture)

      for
        album    <- sendJson(server, Method.POST, "/api/albums", Json.obj("year" -> Json.fromInt(2026))).flatMap(readCreatedId)
        response <- server.run(Request[IO](uri = Uri.unsafeFromString(s"/api/albums/$album/indesign-export")))
        body     <- response.as[Json]
      yield
        assertEquals(response.status, Status.UnprocessableContent)
        assertEquals(body.hcursor.get[String]("code").toOption, "export_blocked".some)
        assertEquals(body.hcursor.downField("issues").downArray.get[String]("code").toOption, "empty_synopsis".some)

  test("should complete every protected workspace operation through live editing admission"):
    val createPhotoFolder = IO.blocking(Files.createTempDirectory("photography-contract-"))
    val photoFolder       = Resource.make(createPhotoFolder)(deleteFixture)
    (buildFixture, photoFolder).tupled.use: (fixture, folder) =>
      val server = buildCheckedServer(fixture)

      for
        chapter          <- createHomeChapter(server, folder)
        albumId          <- IO(UUID.fromString(chapter.album)).map(AlbumId(_))
        chapterId        <- IO(UUID.fromString(chapter.id)).map(ChapterId(_))
        editor           <- connectEditor(fixture.managers)
        _                <- awaitInitialPhotoImport(fixture.managers, chapterId).timeoutAndForget(5.seconds)
        photo            <- fixture.seedPhoto(chapterId)
        metadataRevision <- editMetadata(server, fixture.managers, editor, albumId, chapterId)
        spreadRevision   <- editInterior(server, fixture.managers, editor, albumId, chapterId, photo, metadataRevision)
        _                <- editCover(server, fixture.managers, editor, albumId, photo, spreadRevision.next)
      yield ()

  private def buildCheckedServer(fixture: ContractFixture): HttpApp[IO] =
    fixture.definitions.map(OpenApiContract.buildCheckedRoutes(_, fixture.managers.editingAccess))
      .foldLeft(HttpRoutes.empty[IO])(_ <+> _).orNotFound

  private def awaitInitialPhotoImport(managers: Programs[IO], chapter: ChapterId): IO[Unit] =
    val checkImport = managers.inventories.read(chapter).flatMap:
      case InventoryResult.Found(snapshot) =>
        snapshot.processingState match
          case ProcessingState.Completed                        => true.pure[IO]
          case ProcessingState.Queued | ProcessingState.Running => IO.sleep(10.millis).as(false)
          case ProcessingState.Idle | ProcessingState.Failed    =>
            new AssertionError("Expected the initial photo import to complete").raiseError[IO, Boolean]
      case InventoryResult.ChapterNotFound | InventoryResult.Failed =>
        new AssertionError("Could not read the initial photo import state").raiseError[IO, Boolean]
    Monad[IO].tailRecM(())(_ => checkImport.map(completed => Either.cond(completed, right = (), left = ())))

  private def editMetadata(server: HttpApp[IO], managers: Programs[IO], editor: EditorConnection, album: AlbumId, chapter: ChapterId) =
    val albumPath   = s"/api/albums/${album.value}"
    val chapterPath = s"$albumPath/chapters/${chapter.value}"
    val description = "Saved through live editing admission"
    val revision    = TargetRevision.initial
    val authors     = Json.obj("authors" -> Json.arr(Json.fromString("Mara")))
    val synopsis    = Json.obj("text" -> Json.fromString("Live synopsis"))
    val draft       = Json.obj("text" -> Json.fromString(description))
    for
      _              <- write(server, editor, maybeGrant = None, Method.PUT, s"$albumPath/authors", Status.Ok, authors.some)
      albumOpening   <- readOpening(managers, album, maybeChapter = None)
      synopsisGrant  <- acquireGrant(managers, editor, revision, EditingTarget.Spread(albumOpening))
      _              <- write(server, editor, synopsisGrant.some, Method.PUT, s"$albumPath/synopsis", Status.Ok, synopsis.some)
      chapterOpening <- readOpening(managers, album, chapter.some)
      openingGrant   <- acquireGrant(managers, editor, revision.next, EditingTarget.Spread(chapterOpening))
      _              <- write(server, editor, openingGrant.some, Method.PUT, s"$chapterPath/description", Status.NoContent, draft.some)
      chapters       <- readJson(server, s"$albumPath/chapters")
      saved          <- readChapterEvidence(chapters)
    yield
      assertEquals(saved, (description = description, kind = "home"))
      revision.next

  private def readChapterEvidence(chapters: Json) =
    val saved = chapters.hcursor.downField("chapters").downArray
    (saved.get[String]("description"), saved.get[String]("kind")).mapN((description, kind) => (description = description, kind = kind)).liftTo[IO]

  private def editInterior(
      server: HttpApp[IO],
      managers: Programs[IO],
      editor: EditorConnection,
      album: AlbumId,
      chapter: ChapterId,
      photo: PhotoId,
      revision: TargetRevision
  ) =
    val albumPath   = s"/api/albums/${album.value}"
    val chapterPath = s"$albumPath/chapters/${chapter.value}"
    for
      opening  <- readOpening(managers, album, chapter.some)
      spread   <- addSpread(server, editor, chapterPath, opening.value.toString)
      _        <- replaceOrder(server, editor, chapterPath, opening, spread)
      spreadId <- IO(UUID.fromString(spread)).map(SpreadId(_))
      grant    <- acquireGrant(managers, editor, revision.next, EditingTarget.Spread(spreadId))
      _        <- editSpread(server, editor, grant, s"$albumPath/spreads/$spread", chapter, photo)
    yield revision.next

  private def editSpread(
      server: HttpApp[IO],
      editor: EditorConnection,
      grant: GrantId,
      spreadPath: String,
      chapter: ChapterId,
      photo: PhotoId
  ) =
    val captionPath = s"/api/chapters/${chapter.value}/photos/${photo.value}/caption"
    val caption     = Json.obj("text" -> Json.fromString("Live caption"))
    val corner      = Json.obj("captionCorner" -> Json.fromString("bottom_right"))
    val settings    = Json.obj("enabled" -> Json.False)
    for
      templates <- readJson(server, "/api/templates/photos-only")
      template  <- templates.hcursor.downField("templates").downArray.get[String]("id").liftTo[IO]
      _         <- changeTemplate(server, editor, grant, spreadPath, template)
      updated   <- write(server, editor, grant.some, Method.PUT, s"$spreadPath/bleed", Status.Ok, settings.some).flatMap(_.as[Json])
      slot      <- updated.hcursor.downField("slots").downArray.get[String]("id").liftTo[IO]
      placement <- placePhoto(server, editor, grant, spreadPath, slot, photo)
      _         <- write(server, editor, grant.some, Method.PUT, captionPath, Status.NoContent, caption.some)
      _         <- write(server, editor, grant.some, Method.PATCH, s"$spreadPath/placements/$placement", Status.Ok, corner.some)
      _         <- removePlacement(server, editor, grant, spreadPath, placement)
      _         <- write(server, editor, grant.some, Method.DELETE, spreadPath, Status.NoContent, maybeBody = None)
    yield ()

  private def editCover(
      server: HttpApp[IO],
      managers: Programs[IO],
      editor: EditorConnection,
      album: AlbumId,
      photo: PhotoId,
      revision: TargetRevision
  ) =
    val coverPath = s"/api/albums/${album.value}/cover"
    val owner     = Json.obj("owner" -> Json.fromString("back"))
    for
      grant     <- acquireGrant(managers, editor, revision, EditingTarget.Cover(album))
      cover     <- write(server, editor, grant.some, Method.PUT, s"$coverPath/spine-owner", Status.Ok, owner.some).flatMap(_.as[Json])
      front     <- cover.hcursor.get[String]("frontSlotId").liftTo[IO]
      back      <- cover.hcursor.get[String]("backSlotId").liftTo[IO]
      placement <- placePhoto(server, editor, grant, coverPath, front, photo)
      _         <- moveCoverPlacement(server, editor, grant, s"$coverPath/placements/$placement", back)
      _         <- removePlacement(server, editor, grant, coverPath, placement)
    yield ()

  private def addSpread(server: HttpApp[IO], editor: EditorConnection, chapterPath: String, after: String) =
    val body = Json.obj("afterSpreadId" -> Json.fromString(after))
    write(server, editor, maybeGrant = None, Method.POST, s"$chapterPath/spreads", Status.Created, body.some).flatMap(readCreatedId)

  private def replaceOrder(server: HttpApp[IO], editor: EditorConnection, chapterPath: String, opening: SpreadId, spread: String) =
    val order = Json.arr(Json.fromString(opening.value.toString), Json.fromString(spread))
    val body  = Json.obj("expectedSpreadIds" -> order, "spreadIds" -> order)
    write(server, editor, maybeGrant = None, Method.PUT, s"$chapterPath/composition", Status.NoContent, body.some)

  private def changeTemplate(server: HttpApp[IO], editor: EditorConnection, grant: GrantId, spreadPath: String, template: String) =
    val body = Json.obj("templateId" -> Json.fromString(template))
    write(server, editor, grant.some, Method.PUT, s"$spreadPath/template", Status.Ok, body.some)

  private def moveCoverPlacement(server: HttpApp[IO], editor: EditorConnection, grant: GrantId, placementPath: String, slot: String) =
    val body = Json.obj("slotId" -> Json.fromString(slot))
    write(server, editor, grant.some, Method.PATCH, placementPath, Status.Ok, body.some)

  private def placePhoto(server: HttpApp[IO], editor: EditorConnection, grant: GrantId, path: String, slot: String, photo: PhotoId) =
    val body = Json.obj("slotId" -> Json.fromString(slot), "photoId" -> Json.fromString(photo.value.toString))
    write(server, editor, grant.some, Method.POST, s"$path/placements", Status.Ok, body.some).flatMap(_.as[Json])
      .flatMap(_.hcursor.downField("placements").downArray.get[String]("id").liftTo[IO])

  private def removePlacement(server: HttpApp[IO], editor: EditorConnection, grant: GrantId, path: String, placement: String) =
    write(server, editor, grant.some, Method.DELETE, s"$path/placements/$placement", Status.Ok, maybeBody = None)

  private def createHomeChapter(server: HttpApp[IO], folder: Path) =
    for
      album   <- sendJson(server, Method.POST, "/api/albums", Json.obj("year" -> Json.fromInt(2026))).flatMap(readCreatedId)
      catalog <- server.run(Request[IO](uri = Uri.unsafeFromString("/api/countries"))).flatMap(_.as[Json])
      country <- catalog.hcursor.downField("countries").downArray.get[String]("id").liftTo[IO]
      chapter <- sendJson(server, Method.POST, s"/api/albums/$album/chapters", buildHomeChapter(folder, country)).flatMap(readCreatedId)
    yield (album = album, id = chapter)

  private def write(
      server: HttpApp[IO],
      editor: EditorConnection,
      maybeGrant: Option[GrantId],
      method: Method,
      path: String,
      expected: Status,
      maybeBody: Option[Json]
  ) =
    val request = Request[IO](method, Uri.unsafeFromString(path))
    val command = maybeBody.fold(request)(request.withEntity(_))
    server.run(command.withHeaders(command.headers ++ buildAuthority(editor, maybeGrant))).timeoutAndForget(5.seconds).flatMap: response =>
      if response.status === expected then response.pure[IO]
      else
        response.as[String].flatMap: body =>
          new AssertionError(s"$method $path: expected $expected, got ${response.status}: $body").raiseError[IO, Response[IO]]

  private def buildFixture =
    val createDatabase = IO.blocking(Files.createTempFile("photography-contract-", ".sqlite"))
    val database       = Resource.make(createDatabase)(deleteFixture)
    for
      path      <- database
      resources <- AppResourcesBuilder.make(SqliteConfig(path, connectionAcquisitionThreads = 1, maxSessions = 1)).build[IO]
      _         <- Resource.eval(resources.flyway.migrate)
      managers  <- ProgramsBuilder.make(resources.sqlite, 25, SqlitePhotoRepository.make, buildThumbnailStorage, ThumbnailQuality.Standard).build
    yield
      val definitions = Main.buildRouteDefinitions(managers, buildThumbnailStorage, "/photos")
      val seedPhoto   = (chapter: ChapterId) =>
        buildPhoto(chapter).flatMap: photo =>
          SqlitePhotoRepository.make.save(photo).transact(resources.sqlite).map:
            case WriteResult.Applied => photo.id
            case WriteResult.Failed  => fail("Could not save photo fixture")
      ContractFixture(managers, definitions, seedPhoto)

  private def buildPhoto(chapter: ChapterId) =
    val id             = PhotoId(new UUID(0L, 3L))
    val original       = OriginalPhotoLocation(source = "/photos", filename = "contract.jpg")
    val metadata       = PhotoMetadata(hash = "fixture", maybeCapturedLocal = None, PhotoDimensions(width = 10, height = 20))
    val metadataResult = ThumbnailMetadata.from(ThumbnailDimensions(width = 5, height = 10), ThumbnailQuality.Standard, bytes = 1)
    metadataResult.leftMap(rejection => new IllegalArgumentException(rejection.diagnostic)).liftTo[IO].map: thumbnailMetadata =>
      val thumbnail = Thumbnail(
        ThumbnailLocation(new UUID(0L, 4L)),
        version = "0000000000000000000000000000000000000000000000000000000000000001",
        thumbnailMetadata
      )
      Photo(id, chapter, original, metadata, thumbnail, maybeCaption = None)

  final private case class ContractFixture(managers: Programs[IO], definitions: List[Routes[IO]], seedPhoto: ChapterId => IO[PhotoId])

  private def sendJson(server: HttpApp[IO], method: Method, path: String, body: Json) =
    server.run(Request[IO](method, Uri.unsafeFromString(path)).withEntity(body))

  private def readJson(server: HttpApp[IO], path: String) =
    server.run(Request[IO](uri = Uri.unsafeFromString(path))).flatMap(_.as[Json])

  private def readCreatedId(response: Response[IO]) =
    response.as[Json].flatMap: body =>
      assertEquals(response.status, Status.Created, body.noSpaces)
      body.hcursor.get[String]("id").liftTo[IO]

  private def buildHomeChapter(folder: Path, country: String) =
    Json.obj(
      "kind"         -> Json.fromString("home"),
      "countries"    -> Json.arr(Json.fromString(country)),
      "sourceFolder" -> Json.fromString(folder.toAbsolutePath.toString)
    )

  private def readOpening(managers: Programs[IO], album: AlbumId, maybeChapter: Option[ChapterId]) =
    managers.membership.readOpening(album, maybeChapter).map:
      case OpeningResult.Found(spread) => spread
      case missingOpening              => fail(s"Expected opening, got $missingOpening")

  private def connectEditor(managers: Programs[IO]) =
    val sessions = managers.editorSessions
    val editorId = EditorId(new UUID(0L, 1L))
    val tabId    = TabId(new UUID(0L, 2L))

    def registerEditor =
      sessions.register(editorId, "Contract editor", maybeSession = None).map:
        case RegisterResult.Ready(registered) => registered
        case rejectedRegistration             => fail(s"Expected editor session, got $rejectedRegistration")

    def bindEditor(session: SessionId) =
      sessions.bind(session, tabId).map:
        case BindResult.Active(connection) => connection
        case rejectedBinding               => fail(s"Expected active tab, got $rejectedBinding")

    registerEditor.flatMap(session => bindEditor(session.id))

  private def acquireGrant(managers: Programs[IO], editor: EditorConnection, revision: TargetRevision, target: EditingTarget) =
    managers.editorSessions.select(editor, revision, target).map:
      case owned: SelectResult.Owned => owned.lock.grant
      case rejectedSelection         => fail(s"Expected editor grant, got $rejectedSelection")

  private def buildAuthority(editor: EditorConnection, maybeGrant: Option[GrantId]) =
    val connection = Vector(
      Header.Raw(CIString("X-Editor-Session"), editor.session.value.toString),
      Header.Raw(CIString("X-Editor-Tab"), editor.tab.value.toString),
      Header.Raw(CIString("X-Editor-Generation"), editor.generation.value.toString)
    )
    Headers(connection ++ maybeGrant.map(grant => Header.Raw(CIString("X-Editor-Grant"), grant.value.toString)))

  private def deleteFixture(path: Path) = IO.blocking(Files.deleteIfExists(path)).void

  private def buildThumbnailStorage = FileThumbnailStorage.make[IO](Path.of("target").toAbsolutePath)
