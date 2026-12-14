package photography.adapters.http

import cats.data.{NonEmptyList, NonEmptyVector}
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import io.circe.jawn.parse
import io.github.iltotore.iron.*
import munit.CatsEffectSuite
import org.http4s.{MediaType, Method, Request, Status, Uri}
import org.http4s.headers.`Content-Type`
import photography.domain.album.*
import photography.domain.layout.*
import photography.usecases.chapter.ChapterMetadataManager
import photography.domain.gear.*
import photography.usecases.chapter.ChapterGearManager
import photography.usecases.chapter.ChapterGearManager.{GearReadResult, GearReplaceResult}
import org.typelevel.ci.CIString
import photography.usecases.chapter.ChapterMetadataManager.{CreateResult, Period, UpdateResult}
import photography.usecases.photo.ChapterPhotoImporter.Scheduling
import photography.ports.album.AlbumRepository
import photography.domain.editing.*
import photography.usecases.editing.EditingGuard

import java.nio.file.Path
import java.time.{Instant, LocalDate}
import java.util.UUID

final class ChapterApiSeamIntegrationTest extends CatsEffectSuite:
  private val country  = Country(CountryId(new UUID(0L, 8L)), code = "RO", name = "Romania", AbsoluteLocation(Path.of("/flags/ro.svg")))
  private val box      = SlotBox(x = 10.0, y = 20.0, width = 30.0, height = 40.0)
  private val text     = SpreadSlot.Text(TextSpreadSlotId(new UUID(0L, 6L)), box)
  private val photo    = SpreadSlot.Photo(PhotoSpreadSlotId(new UUID(0L, 7L)), box, bleed = Set.empty)
  private val template = SpreadTemplateId(new UUID(0L, 4L))
  private val chapter  =
    val destination = Destination(name = "Coast", countries = NonEmptyList.one(country))
    val opening     =
      Spread.ChapterStart(SpreadId(new UUID(0L, 3L)), template, photoSlots = Vector(photo), text, placements = Vector.empty[SpreadPlacement])
    val photos =
      Spread.PhotosOnly(SpreadId(new UUID(0L, 5L)), template, photoSlots = NonEmptyList.one(photo), placements = Vector.empty[SpreadPlacement])
    Chapter(
      ChapterId(new UUID(0L, 2L)),
      destination,
      VisitPeriod(LocalDate.of(2024, 2, 29), days = 2),
      description = "Sea air",
      gear = Vector.empty[CameraSelection],
      sourceFolder = "/photos/coast",
      opening,
      spreads = Vector(photos)
    )
  private val album =
    val opening = Spread.AlbumStart(
      SpreadId(new UUID(0L, 11L)),
      template,
      photoSlots = Vector.empty[SpreadSlot.Photo],
      text,
      placements = Vector.empty[SpreadPlacement]
    )
    Album(
      AlbumId(new UUID(0L, 1L)),
      year = 2024,
      title = "Our year",
      synopsis = "",
      authors = Author.all,
      Instant.EPOCH,
      opening,
      chapters = Vector(chapter)
    )

  private val albumPath   = s"/api/albums/${album.id.value}"
  private val chapterPath = s"$albumPath/chapters/${chapter.id.value}"
  private val connection  = EditorConnection(SessionId(new UUID(0L, 20L)), TabId(new UUID(0L, 21L)), ConnectionGeneration(new UUID(0L, 22L)))
  private val grant       = GrantId(new UUID(0L, 23L))
  private val vacation    =
    s"""{"kind":"vacation","name":"  Coast  ","countries":["${country.id.value}"],"start":"2024-02-29","end":"2024-03-01","sourceFolder":"/photos/coast"}"""
  private val home = s"""{"kind":"home","countries":["${country.id.value}"],"sourceFolder":"/photos/Home"}"""

  private val fixed     = CameraId(value = new UUID(0L, 3L))
  private val body      = CameraId(value = new UUID(0L, 4L))
  private val second    = CameraId(value = new UUID(0L, 5L))
  private val lens      = LensId(value = new UUID(0L, 6L))
  private val other     = LensId(value = new UUID(0L, 7L))
  private val gearPath  = s"/api/albums/${album.id.value}/chapters/${chapter.id.value}/gear"
  private val selection = Vector(
    CameraSelection(fixed, CameraUse.FixedLens),
    CameraSelection(body, CameraUse.Interchangeable(lenses = NonEmptyVector.of(other, lens))),
    CameraSelection(second, CameraUse.Interchangeable(lenses = NonEmptyVector.one(lens)))
  )
  private val selectedJson =
    s"""{"cameras":[{"cameraId":"${fixed.value}","lensIds":[]},""" +
      s"""{"cameraId":"${body.value}","lensIds":["${other.value}","${lens.value}"]},""" +
      s"""{"cameraId":"${second.value}","lensIds":["${lens.value}"]}]}"""

  Vector("Sea — 山\nAnother line", "", " \t\n ").foreach { text =>
    val result = ChapterMetadataManager.SaveDescriptionResult.Saved
    test(s"should deliver description $result with exact text ${Json.fromString(text).noSpaces}"):
      val refs        = Refs()
      val routes      = buildApi(refs, descriptionResult = result)
      val requestBody = Json.obj("text" -> Json.fromString(text)).noSpaces

      for
        response     <- sendRaw(routes, Method.PUT, path = s"$chapterPath/description", body = requestBody)
        descriptions <- refs.descriptions.get
      yield
        assertEquals(response, (Status.NoContent, "", None, "no-store".some))
        assertEquals(descriptions, Vector(DescriptionCall(album.id, chapter.id, text = text)))
  }

  Vector(
    DescriptionScenario(ChapterMetadataManager.SaveDescriptionResult.AlbumNotFound, Status.NotFound, code = "album_not_found"),
    DescriptionScenario(ChapterMetadataManager.SaveDescriptionResult.ChapterNotFound, Status.NotFound, code = "chapter_not_found"),
    DescriptionScenario(ChapterMetadataManager.SaveDescriptionResult.Failed, Status.InternalServerError, code = "service_failure"),
    DescriptionScenario(ChapterMetadataManager.SaveDescriptionResult.Uncertain, Status.InternalServerError, code = "mutation_uncertain")
  ).foreach { scenario =>
    test(s"should deliver description ${scenario.result} with exact independently scoped inputs"):
      val refs       = Refs()
      val otherAlbum = AlbumId(value = new UUID(0L, 99L))
      val routes     = buildApi(refs, descriptionResult = scenario.result)
      val path       = s"/api/albums/${otherAlbum.value}/chapters/${chapter.id.value}/description"

      for
        response     <- sendRaw(routes, Method.PUT, path = path, body = """{"text":"once"}""")
        descriptions <- refs.descriptions.get
      yield
        val expectedResponse =
          (scenario.status, Json.obj("code" -> Json.fromString(scenario.code)).noSpaces, MediaType.application.json.some, "no-store".some)
        assertEquals(response, expectedResponse)
        assertEquals(descriptions, Vector(DescriptionCall(otherAlbum, chapter.id, text = "once")))
  }

  test("should reject malformed description payloads and identities without metadata import or gear work"):
    val refs          = Refs()
    val routes        = buildApi(refs)
    val malformed     = Vector("{", "[]", "null", "{}", """{"text":null}""", """{"text":1}""", """{"text":[]}""")
    val checkPayloads = malformed.traverse_ { body =>
      val expected = (Status.BadRequest, """{"message":"Supply a text string"}""", MediaType.application.json.some, "no-store".some)
      sendRaw(routes, Method.PUT, path = s"$chapterPath/description", body = body).map(response => assertEquals(response, expected))
    }
    val checkTargets = Vector("bad", "1-1-1-1-1", "00000000-0000-0000-0000-00000000000A").traverse_ { id =>
      val albumTarget   = s"/api/albums/$id/chapters/${chapter.id.value}/description"
      val chapterTarget = s"$albumPath/chapters/$id/description"
      for
        badAlbum   <- sendRaw(routes, Method.PUT, path = albumTarget, body = "{}")
        badChapter <- sendRaw(routes, Method.PUT, path = chapterTarget, body = "{}")
      yield
        assertEquals(badAlbum, encodeErrorResponse(Status.NotFound, code = "album_not_found"))
        assertEquals(badChapter, encodeErrorResponse(Status.NotFound, code = "chapter_not_found"))
    }

    for
      _            <- checkPayloads
      _            <- checkTargets
      descriptions <- refs.descriptions.get
      creations    <- refs.creations.get
      updates      <- refs.updates.get
      refreshes    <- refs.refreshes.get
      replacements <- refs.replacements.get
    yield
      assertEquals(descriptions, Vector.empty[DescriptionCall])
      assertEquals(creations, Vector.empty)
      assertEquals(updates, Vector.empty)
      assertEquals(refreshes, Vector.empty)
      assertEquals(replacements, Vector.empty)

  test("should read ordered chapter metadata with its exact inclusive period and source"):
    val description        = "Ș 日本語\nSecond line"
    val savedMetadata      = AlbumRepository.ChapterMetadata(chapter.id, chapter.destination, chapter.period, chapter.sourceFolder, description)
    val routes             = buildApi(Refs(), metadataResult = AlbumRepository.ChaptersResult.Found(Vector(savedMetadata)))
    val encodedDescription = Json.fromString(value = description).noSpaces
    val expected           = parseJson(
      s"""{"chapters":[{"id":"${chapter.id.value}","kind":"vacation","name":"Coast","countries":["${country.id.value}"],
         "start":"2024-02-29","end":"2024-03-01","sourceFolder":"/photos/coast","description":$encodedDescription}]}"""
    )

    send(routes, Method.GET, s"$albumPath/chapters").map(response => assertEquals(response, ApiResponse(Status.Ok, expected)))

  test("should distinguish missing chapter collections from failed acquisition"):
    val failure      = AlbumRepository.ChaptersResult.Failed(AlbumRepository.Failure.DatabaseFailure)
    val routes       = buildApi(Refs(), metadataResult = failure)
    val chaptersPath = s"$albumPath/chapters"
    val missingAlbum = AlbumRepository.ChaptersResult.AlbumNotFound

    for
      missingResponse <- send(buildApi(Refs(), metadataResult = missingAlbum), Method.GET, chaptersPath)
      failureResponse <- send(routes, Method.GET, chaptersPath)
      invalidResponse <- send(routes, Method.GET, "/api/albums/bad/chapters")
    yield
      assertEquals(missingResponse, ApiResponse(Status.NotFound, parseJson("""{"code":"album_not_found"}""")))
      assertEquals(invalidResponse, missingResponse)
      assertEquals(failureResponse, ApiResponse(Status.InternalServerError, parseJson("""{"code":"service_failure"}""")))

  test("should decode vacation and Home creation and type-specific updates into minimal manager inputs"):
    val refs             = Refs()
    val routes           = buildApi(refs)
    val createdId        = parseJson(s"""{"id":"${chapter.id.value}","scheduling":"queued"}""")
    val updatedId        = parseJson(s"""{"id":"${chapter.id.value}","scheduling":"not-requested"}""")
    val expectedVacation = CreateCall(album.id, name = "Coast", NonEmptyList.one(country.id), Period.Dates(chapter.period), folder = "/photos/coast")
    val expectedHome     = CreateCall(album.id, name = "Home", NonEmptyList.one(country.id), Period.AlbumYear, folder = "/photos/Home")

    for
      createdVacation <- send(routes, Method.POST, s"$albumPath/chapters", vacation)
      createdHome     <- send(routes, Method.POST, s"$albumPath/chapters", home)
      updatedVacation <- send(routes, Method.PUT, chapterPath, vacation)
      updatedHome     <- send(routes, Method.PUT, chapterPath, home)
      creations       <- refs.creations.get
      updates         <- refs.updates.get
    yield
      assertEquals(createdVacation, ApiResponse(Status.Created, createdId))
      assertEquals(createdHome, ApiResponse(Status.Created, createdId))
      assertEquals(updatedVacation, ApiResponse(Status.Ok, updatedId))
      assertEquals(updatedHome, ApiResponse(Status.Ok, updatedId))
      assertEquals(creations, Vector(expectedVacation, expectedHome))
      assertEquals(updates, Vector(UpdateCall(chapter.id, expectedVacation), UpdateCall(chapter.id, expectedHome)))

  test("should preserve inclusive same-day and cross-year vacation periods"):
    val periods = Vector(("2024-02-29", "2024-02-29", 1L), ("2023-12-31", "2024-01-02", 3L))

    periods.traverse_ { case (start, end, days) =>
      val refs     = Refs()
      val body     = vacation.replace("2024-02-29", start).replace("2024-03-01", end)
      val period   = VisitPeriod(LocalDate.parse(start), days = days.refineUnsafe)
      val expected = CreateCall(album.id, name = "Coast", NonEmptyList.one(country.id), Period.Dates(period), folder = "/photos/coast")

      for
        response  <- send(buildApi(refs), Method.POST, s"$albumPath/chapters", body)
        creations <- refs.creations.get
      yield
        assertEquals(response.status, Status.Created)
        assertEquals(creations, Vector(expected))
    }

  test("should reject malformed chapter fields and dates with readable JSON before mutation"):
    val invalidBodies = Vector(
      "{",
      "[]",
      "{}",
      vacation.replace("\"vacation\"", "\"trip\""),
      vacation.replace("  Coast  ", "  "),
      vacation.replace("  Coast  ", "Home"),
      vacation.replace("2024-02-29", "2023-02-29"),
      vacation.replace("2024-03-01", "2024-02-28"),
      vacation.replace("2024-02-29", "2024-2-29"),
      vacation.replace("2024-02-29", "2024-02-29T00:00:00Z"),
      vacation.replace(s""""${country.id.value}"""", "\"not-a-uuid\""),
      vacation.replace(s""""${country.id.value}"""", "\"1-1-1-1-1\""),
      vacation.replace(s"""["${country.id.value}"]""", "[]"),
      vacation.replace(s"""["${country.id.value}"]""", s"""["${country.id.value}","${country.id.value}"]"""),
      vacation.replace("/photos/coast", "photos/coast"),
      vacation.replace("/photos/coast", "/photos/../coast"),
      vacation.replace("\"sourceFolder\":\"/photos/coast\"", "\"sourceFolder\":null"),
      vacation.replace("\"name\":\"  Coast  \",", ""),
      home.replace("\"countries\"", "\"missingCountries\"")
    )
    val refs   = Refs()
    val routes = buildApi(refs)

    for
      responses     <- invalidBodies.traverse(body => send(routes, Method.POST, s"$albumPath/chapters", body))
      invalidUpdate <- send(routes, Method.PUT, chapterPath, "{}")
      creations     <- refs.creations.get
      updates       <- refs.updates.get
    yield
      assert((responses :+ invalidUpdate).forall(response => response.status === Status.BadRequest && hasFeedback(response.body)))
      assertEquals(creations, Vector.empty)
      assertEquals(updates, Vector.empty)

  test("should map missing and malformed ownership targets to the exact resource errors"):
    val refs         = Refs()
    val routes       = buildApi(refs)
    val albumError   = parseJson("""{"code":"album_not_found"}""")
    val chapterError = parseJson("""{"code":"chapter_not_found"}""")

    for
      missingAlbumResponse   <- send(buildApi(refs, updateResult = UpdateResult.AlbumNotFound), Method.PUT, chapterPath, vacation)
      foreignChapterResponse <- send(buildApi(refs, updateResult = UpdateResult.ChapterNotFound), Method.PUT, chapterPath, vacation)
      malformedCreate        <- send(routes, Method.POST, "/api/albums/bad/chapters", vacation)
      malformedUpdate        <- send(routes, Method.PUT, "/api/albums/bad/chapters/bad", vacation)
      malformedChapter       <- send(routes, Method.PUT, s"$albumPath/chapters/bad", vacation)
      creations              <- refs.creations.get
      updates                <- refs.updates.get
    yield
      val albumResponses = Vector(missingAlbumResponse, malformedCreate, malformedUpdate)
      assertEquals(albumResponses, Vector.fill(3)(ApiResponse(Status.NotFound, albumError)))
      assertEquals(Vector(foreignChapterResponse, malformedChapter), Vector.fill(2)(ApiResponse(Status.NotFound, chapterError)))
      val expected = UpdateCall(
        chapter.id,
        CreateCall(album.id, name = "Coast", NonEmptyList.one(country.id), Period.Dates(chapter.period), folder = "/photos/coast")
      )
      assertEquals(creations, Vector.empty)
      assertEquals(updates, Vector(expected, expected))

  test("should translate every manager rejection and failure without inventing persistence behavior"):
    val conflicts = ChapterConflict.values.toVector
    val refs      = Refs()

    conflicts.traverse_ { conflict =>
      val routes = buildApi(refs, createResult = CreateResult.Rejected(conflict), updateResult = UpdateResult.Rejected(conflict))

      for
        created <- send(routes, Method.POST, s"$albumPath/chapters", vacation)
        updated <- send(routes, Method.PUT, chapterPath, vacation)
      yield
        assertEquals(Vector(created.status, updated.status), Vector.fill(2)(Status.BadRequest))
        assert(hasFeedback(created.body) && hasFeedback(updated.body))
    } *> Vector(
      (CreateResult.AlbumNotFound, UpdateResult.AlbumNotFound, Status.NotFound, "album_not_found"),
      (CreateResult.Failed, UpdateResult.Failed, Status.InternalServerError, "service_failure")
    ).traverse_ { case (createResult, updateResult, status, code) =>
      val routes   = buildApi(refs, createResult = createResult, updateResult = updateResult)
      val expected = ApiResponse(status, Json.obj("code" -> Json.fromString(code)))

      for
        created <- send(routes, Method.POST, s"$albumPath/chapters", vacation)
        updated <- send(routes, Method.PUT, chapterPath, vacation)
      yield
        assertEquals(created, expected)
        assertEquals(updated, expected)
    }

  test("should preserve chapter disappearance and pre-update service failures"):
    val refs         = Refs()
    val routes       = buildApi(refs, updateResult = UpdateResult.Failed)
    val disappeared  = buildApi(refs, updateResult = UpdateResult.ChapterNotFound)
    val serviceError = ApiResponse(Status.InternalServerError, parseJson("""{"code":"service_failure"}"""))

    for
      update  <- send(routes, Method.PUT, chapterPath, vacation)
      missing <- send(disappeared, Method.PUT, chapterPath, vacation)
    yield
      assertEquals(update, serviceError)
      assertEquals(missing, ApiResponse(Status.NotFound, parseJson("""{"code":"chapter_not_found"}""")))

  test("should adapt Refresh with explicit missing and failure outcomes"):
    val scenarios = Vector(
      (ChapterMetadataManager.RefreshResult.Scheduled(Scheduling.Queued), Status.Accepted),
      (ChapterMetadataManager.RefreshResult.Scheduled(Scheduling.Coalesced), Status.Accepted),
      (ChapterMetadataManager.RefreshResult.ChapterNotFound, Status.NotFound),
      (ChapterMetadataManager.RefreshResult.Failed, Status.InternalServerError),
      (ChapterMetadataManager.RefreshResult.Scheduled(Scheduling.Failed), Status.InternalServerError),
      (ChapterMetadataManager.RefreshResult.Scheduled(Scheduling.NotRequested), Status.InternalServerError)
    )

    scenarios.traverse_ { case (refresh, postStatus) =>
      val refs   = Refs()
      val routes = buildApi(refs, refreshResult = refresh)

      for
        scheduled <- send(routes, Method.PUT, s"/api/chapters/${chapter.id.value}/photo-import")
        malformed <- send(routes, Method.PUT, "/api/chapters/bad/photo-import")
        refreshes <- refs.refreshes.get
      yield
        assertEquals(scheduled.status, postStatus)
        assertEquals(malformed, ApiResponse(Status.NotFound, parseJson("""{"code":"chapter_not_found"}""")))
        assertEquals(refreshes, Vector(chapter.id))
    }

  test("should preserve saved scheduling outcomes"):
    Scheduling.values.toVector.traverse_ { scheduling =>
      val routes =
        buildApi(Refs(), createResult = CreateResult.Created(chapter.id, scheduling), updateResult = UpdateResult.Updated(scheduling))
      val expected = scheduling match
        case Scheduling.Queued       => "queued"
        case Scheduling.Coalesced    => "coalesced"
        case Scheduling.NotRequested => "not-requested"
        case Scheduling.Failed       => "failed"

      for
        created <- send(routes, Method.POST, s"$albumPath/chapters", vacation)
        updated <- send(routes, Method.PUT, chapterPath, vacation)
      yield
        assertEquals((created.status, updated.status), (Status.Created, Status.Ok))
        assertEquals(created.body.hcursor.get[String]("scheduling"), expected.asRight)
        assertEquals(updated.body.hcursor.get[String]("scheduling"), expected.asRight)
    }

  test("should read and replace ordered shared selections with typed fixed and interchangeable cardinality and explicit empty success"):
    val savedSelections = Vector(
      SavedSelection(selection = selection, body = selectedJson),
      SavedSelection(selection = Vector.empty[CameraSelection], body = """{"cameras":[]}""")
    )

    savedSelections.traverse_ { case SavedSelection(values, json) =>
      val refs   = Refs()
      val routes =
        buildApi(
          refs,
          gearRead = GearReadResult.Found(selection = values),
          gearReplaceResult = GearReplaceResult.Saved
        )

      for
        read         <- sendRaw(routes, Method.GET, path = gearPath, body = "")
        saved        <- sendRaw(routes, Method.PUT, path = gearPath, body = json)
        replacements <- refs.replacements.get
      yield
        assertEquals(read, (Status.Ok, json, MediaType.application.json.some, "no-store".some))
        assertEquals(saved, (Status.NoContent, "", None, "no-store".some))
        assertEquals(replacements, expected = Vector(ReplaceGear(album.id, chapter.id, selection = values)))
    }

  Vector(
    ReadScenario(result = GearReadResult.NotFound, status = Status.NotFound, code = "chapter_not_found"),
    ReadScenario(result = GearReadResult.Failed, status = Status.InternalServerError, code = "service_failure")
  ).foreach { case ReadScenario(result, status, code) =>
    test(s"should translate chapter gear read $result"):
      val routes = buildApi(Refs(), gearRead = result)

      sendRaw(routes, Method.GET, path = gearPath, body = "").map(response => assertEquals(response, encodeErrorResponse(status, code = code)))
  }
  Vector(
    ReplacementScenario(result = GearReplaceResult.Saved, status = Status.NoContent, code = ""),
    ReplacementScenario(result = GearReplaceResult.NotFound, status = Status.NotFound, code = "chapter_not_found"),
    ReplacementScenario(result = GearReplaceResult.Failed, status = Status.InternalServerError, code = "service_failure"),
    ReplacementScenario(result = GearReplaceResult.Uncertain, status = Status.InternalServerError, code = "mutation_uncertain")
  ).foreach { case ReplacementScenario(result, status, code) =>
    test(s"should translate chapter gear replacement $result"):
      val refs     = Refs()
      val routes   = buildApi(refs, gearReplaceResult = result)
      val expected = if status === Status.NoContent then (status, "", None, "no-store".some) else encodeErrorResponse(status, code = code)

      for
        response     <- sendRaw(routes, Method.PUT, path = gearPath, body = selectedJson)
        replacements <- refs.replacements.get
      yield
        assertEquals(response, expected)
        assertEquals(replacements, expected = Vector(ReplaceGear(album.id, chapter.id, selection = selection)))
  }
  GearCatalog.Failure.values.foreach { reason =>
    test(s"should translate chapter gear rejection $reason"):
      val refs         = Refs()
      val routes       = buildApi(refs, gearReplaceResult = GearReplaceResult.Rejected(reason))
      val expectedBody = Json.obj("message" -> Json.fromString(value = gearRejectionMessage(reason))).noSpaces
      val expected     = (Status.BadRequest, expectedBody, MediaType.application.json.some, "no-store".some)

      for
        response     <- sendRaw(routes, Method.PUT, path = gearPath, body = selectedJson)
        replacements <- refs.replacements.get
      yield
        assertEquals(response, expected)
        assertEquals(replacements, expected = Vector(ReplaceGear(album.id, chapter.id, selection = selection)))
  }

  test("should reject malformed selection fields or identities before application calls while leaving duplicates to the application"):
    val malformedIds  = Vector("bad", "1-1-1-1-1", "00000000-0000-0000-0000-00000000000A")
    val invalidLenses = malformedIds.map: id =>
      InvalidSelection(
        body = s"""{"cameras":[{"cameraId":"${body.value}","lensIds":["$id"]}]}""",
        message = "DecodingFailure at .cameras[0].lensIds[0]: Gear IDs must be canonical UUIDs"
      )
    val missingLensIds = InvalidSelection(
      body = s"""{"cameras":[{"cameraId":"${fixed.value}"}]}""",
      message = "DecodingFailure at .cameras[0].lensIds: Missing required field"
    )
    val nullLensIds = InvalidSelection(
      body = s"""{"cameras":[{"cameraId":"${fixed.value}","lensIds":null}]}""",
      message = "DecodingFailure at .cameras[0].lensIds: Got value 'null' with wrong type, expecting array"
    )
    val nonArrayLensIds = InvalidSelection(
      body = s"""{"cameras":[{"cameraId":"${fixed.value}","lensIds":"bad"}]}""",
      message = """DecodingFailure at .cameras[0].lensIds: Got value '"bad"' with wrong type, expecting array"""
    )
    val numericCameraId = InvalidSelection(
      body = """{"cameras":[{"cameraId":1,"lensIds":[]}]}""",
      message = "DecodingFailure at .cameras[0].cameraId: Got value '1' with wrong type, expecting string"
    )
    val shortCameraId = InvalidSelection(
      body = """{"cameras":[{"cameraId":"1-1-1-1-1","lensIds":[]}]}""",
      message = "DecodingFailure at .cameras[0].cameraId: Gear IDs must be canonical UUIDs"
    )
    val uppercaseCameraId = InvalidSelection(
      body = """{"cameras":[{"cameraId":"00000000-0000-0000-0000-00000000000A","lensIds":[]}]}""",
      message = "DecodingFailure at .cameras[0].cameraId: Gear IDs must be canonical UUIDs"
    )
    val nullLensId = InvalidSelection(
      body = s"""{"cameras":[{"cameraId":"${body.value}","lensIds":[null]}]}""",
      message = "DecodingFailure at .cameras[0].lensIds[0]: Got value 'null' with wrong type, expecting string"
    )
    val malformedLensId = InvalidSelection(
      body = s"""{"cameras":[{"cameraId":"${body.value}","lensIds":["bad"]}]}""",
      message = "DecodingFailure at .cameras[0].lensIds[0]: Gear IDs must be canonical UUIDs"
    )
    val malformed = invalidLenses ++ Vector(
      InvalidSelection(body = "{", message = "Supply a valid JSON gear selection"),
      InvalidSelection(body = "[]", message = "DecodingFailure at .cameras: Missing required field"),
      InvalidSelection(body = "null", message = "DecodingFailure at .cameras: Missing required field"),
      InvalidSelection(body = "{}", message = "DecodingFailure at .cameras: Missing required field"),
      InvalidSelection(body = """{"cameras":null}""", message = "DecodingFailure at .cameras: Got value 'null' with wrong type, expecting array"),
      InvalidSelection(body = """{"cameras":{}}""", message = "DecodingFailure at .cameras: Got value '{}' with wrong type, expecting array"),
      InvalidSelection(body = """{"cameras":[null]}""", message = "DecodingFailure at .cameras[0].cameraId: Missing required field"),
      missingLensIds,
      nullLensIds,
      nonArrayLensIds,
      numericCameraId,
      shortCameraId,
      uppercaseCameraId,
      nullLensId,
      malformedLensId
    )
    val refs          = Refs()
    val routes        = buildApi(refs, gearReplaceResult = GearReplaceResult.Saved)
    val duplicate     = Vector.fill(n = 2)(CameraSelection(body, CameraUse.Interchangeable(lenses = NonEmptyVector.of(lens, lens))))
    val duplicateJson =
      s"""{"cameras":[{"cameraId":"${body.value}","lensIds":["${lens.value}","${lens.value}"]},""" +
        s"""{"cameraId":"${body.value}","lensIds":["${lens.value}","${lens.value}"]}]}"""

    val checkMalformed = malformed.traverse_ { case InvalidSelection(body, message) =>
      val expected =
        (Status.BadRequest, Json.obj("message" -> Json.fromString(value = message)).noSpaces, MediaType.application.json.some, "no-store".some)

      sendRaw(routes, Method.PUT, path = gearPath, body = body).map(response => assertEquals(response, expected, clue = body))
    }

    for
      _         <- checkMalformed
      before    <- refs.replacements.get
      forwarded <- sendRaw(routes, Method.PUT, path = gearPath, body = duplicateJson)
      after     <- refs.replacements.get
    yield
      assertEquals(before, expected = Vector.empty[ReplaceGear])
      assertEquals(forwarded, (Status.NoContent, "", None, "no-store".some))
      assertEquals(after, expected = Vector(ReplaceGear(album.id, chapter.id, selection = duplicate)))

  test("should forward independent album and chapter scopes and reject malformed route identities"):
    val refs       = Refs()
    val otherAlbum = AlbumId(value = new UUID(0L, 9L))

    val routes = buildApi(
      refs,
      gearRead = GearReadResult.NotFound,
      gearReplaceResult = GearReplaceResult.NotFound,
      expectedGearAlbum = otherAlbum
    )
    val otherPath    = s"/api/albums/${otherAlbum.value}/chapters/${chapter.id.value}/gear"
    val malformedIds = Vector("bad", "1-1-1-1-1", "00000000-0000-0000-0000-00000000000A")

    val checkOtherScope = Vector(Method.GET, Method.PUT).traverse_ { method =>
      sendRaw(routes, method, path = otherPath, body = selectedJson).map { response =>
        assertEquals(response, encodeErrorResponse(Status.NotFound, code = "chapter_not_found"))
      }
    }
    val checkMalformedScopes = malformedIds.traverse_ { id =>
      Vector(Method.GET, Method.PUT).traverse_ { method =>
        val chapterPath = s"/api/albums/${album.id.value}/chapters/$id/gear"
        val albumPath   = s"/api/albums/$id/chapters/${chapter.id.value}/gear"

        for
          badChapter <- sendRaw(routes, method, path = chapterPath, body = "{}")
          badAlbum   <- sendRaw(routes, method, path = albumPath, body = "{}")
        yield
          assertEquals(badChapter, encodeErrorResponse(Status.NotFound, code = "chapter_not_found"))
          assertEquals(badAlbum, encodeErrorResponse(Status.NotFound, code = "album_not_found"))
      }
    }

    for
      _            <- checkOtherScope
      _            <- checkMalformedScopes
      replacements <- refs.replacements.get
    yield assertEquals(replacements, Vector(ReplaceGear(otherAlbum, chapter.id, selection = selection)))

  test("should bind description writes to their chapter opening and retain public metadata and gear routes"):
    val routes                 = buildApi(Refs())
    val maybeDescriptionAccess = routes.routes.lift(Request[IO](Method.PUT, Uri.unsafeFromString(s"$chapterPath/description"))).map(_.access)

    assertEquals(maybeDescriptionAccess, Routes.Access.Editor(EditingGuard.Protection.OwnChapterOpening(album.id, chapter.id)).some)
    Vector(chapterPath, gearPath).foreach: path =>
      assertEquals(routes.routes.lift(Request[IO](Method.PUT, Uri.unsafeFromString(path))).map(_.access), Routes.Access.Public.some)

  final private case class ReplaceGear(album: AlbumId, chapter: ChapterId, selection: GearSelection)
  final private case class CreateCall(album: AlbumId, name: DestinationName, countries: NonEmptyList[CountryId], period: Period, folder: PhotoSource)
  final private case class UpdateCall(chapter: ChapterId, metadata: CreateCall)

  final private case class InvalidSelection(body: String, message: String)
  final private case class SavedSelection(selection: GearSelection, body: String)
  final private case class ReadScenario(result: GearReadResult, status: Status, code: String)
  final private case class ReplacementScenario(result: GearReplaceResult, status: Status, code: String)
  final private case class DescriptionCall(album: AlbumId, chapter: ChapterId, text: String)
  final private case class DescriptionScenario(result: ChapterMetadataManager.SaveDescriptionResult, status: Status, code: String)

  private def send(routes: Routes[IO], method: Method, path: String, body: String = "") =
    sendRaw(routes, method, path = path, body = body).map { case (status, content, _, _) =>
      ApiResponse(status, parseJson(content))
    }

  private def sendRaw(routes: Routes[IO], method: Method, path: String, body: String) =
    val request = Request[IO](method, Uri.unsafeFromString(s = path)).withEntity(b = body).putHeaders(
      `Content-Type`(MediaType.application.json),
      "X-Editor-Session"    -> connection.session.value.toString,
      "X-Editor-Tab"        -> connection.tab.value.toString,
      "X-Editor-Generation" -> connection.generation.value.toString,
      "X-Editor-Grant"      -> grant.value.toString
    )

    for
      response <- mount(routes).run(request)
      text     <- response.as[String]
    yield (
      response.status,
      text,
      response.contentType.map(_.mediaType),
      response.headers.get(CIString(value = "Cache-Control")).map(_.head.value)
    )

  private def encodeErrorResponse(status: Status, code: String) =
    (status, Json.obj("code" -> Json.fromString(value = code)).noSpaces, MediaType.application.json.some, "no-store".some)

  private def gearRejectionMessage(reason: GearCatalog.Failure) = reason match
    case GearCatalog.Failure.DuplicateCamera    => "Select each camera only once"
    case GearCatalog.Failure.UnknownCamera      => "Select a camera from the current catalog"
    case GearCatalog.Failure.CameraKindMismatch => "Select lenses only for interchangeable cameras"
    case GearCatalog.Failure.DuplicateLens      => "Select each lens only once per camera"
    case GearCatalog.Failure.UnknownLens        => "Select a lens from the current catalog"
    case GearCatalog.Failure.IncompatibleLens   => "Select lenses with a compatible mount and coverage"

  private def parseJson(value: String) = parse(value).fold(error => fail(error.message), identity)
  private def hasFeedback(body: Json)  =
    body.asObject.exists(_.keys.toSet === Set("message")) && body.hcursor.get[String]("message").toOption.exists(_.nonEmpty)

  private def mount(routes: Routes[IO]) =
    val guard = new EditingGuard[IO]:
      override def runAuthorized[A](editor: EditorConnection, protection: EditingGuard.Protection, maybeGrant: Option[GrantId])(write: IO[A]) =
        write.map(EditingGuard.Result.Completed(_))
    Routes.make(guard)(routes).orNotFound

  final private case class Refs():
    val creations: Ref[IO, Vector[CreateCall]]         = Ref.unsafe(Vector.empty)
    val updates: Ref[IO, Vector[UpdateCall]]           = Ref.unsafe(Vector.empty)
    val refreshes: Ref[IO, Vector[ChapterId]]          = Ref.unsafe(Vector.empty)
    val replacements: Ref[IO, Vector[ReplaceGear]]     = Ref.unsafe(Vector.empty)
    val descriptions: Ref[IO, Vector[DescriptionCall]] = Ref.unsafe(a = Vector.empty[DescriptionCall])

  final private case class ApiResponse(status: Status, body: Json)

  private def chapterMetadata =
    AlbumRepository.ChapterMetadata(chapter.id, chapter.destination, chapter.period, chapter.sourceFolder, chapter.description)

  private def rejectUnexpectedGearRead = new AssertionError("Unexpected gear read").raiseError[IO, GearReadResult]

  private def buildApi(
      refs: Refs,
      createResult: CreateResult = CreateResult.Created(chapter.id, Scheduling.Queued),
      updateResult: UpdateResult = UpdateResult.Updated(Scheduling.NotRequested),
      refreshResult: ChapterMetadataManager.RefreshResult = ChapterMetadataManager.RefreshResult.Failed,
      metadataResult: AlbumRepository.ChaptersResult = AlbumRepository.ChaptersResult.Found(Vector(chapterMetadata)),
      gearRead: GearReadResult | AssertionError = new AssertionError("Unexpected gear read"),
      gearReplaceResult: GearReplaceResult | AssertionError = new AssertionError("Unexpected gear replacement"),
      descriptionResult: ChapterMetadataManager.SaveDescriptionResult | AssertionError = new AssertionError("Unexpected description mutation"),
      expectedGearAlbum: AlbumId = album.id
  ) =
    val chapters = new ChapterMetadataManager[IO]:
      override def saveDescription(album: AlbumId, chapter: ChapterId, text: String): IO[ChapterMetadataManager.SaveDescriptionResult] =
        refs.descriptions.update(_ :+ DescriptionCall(album, chapter, text = text)) >> {
          descriptionResult match
            case value: ChapterMetadataManager.SaveDescriptionResult => value.pure[IO]
            case error: AssertionError                               => error.raiseError[IO, ChapterMetadataManager.SaveDescriptionResult]
        }
      override def refresh(chapter: ChapterId): IO[ChapterMetadataManager.RefreshResult] =
        refs.refreshes.update(_ :+ chapter).as(refreshResult)
      override def create(id: AlbumId, name: DestinationName, countries: NonEmptyList[CountryId], period: Period, folder: PhotoSource) =
        refs.creations.update(_ :+ CreateCall(id, name, countries, period, folder)).as(createResult)
      override def update(
          id: AlbumId,
          target: ChapterId,
          name: DestinationName,
          countries: NonEmptyList[CountryId],
          period: Period,
          folder: PhotoSource
      ) =
        refs.updates.update(_ :+ UpdateCall(target, CreateCall(id, name, countries, period, folder))).as(updateResult)
    val metadata = new AlbumRepository.ChapterReader[IO]:
      override def readChapters(id: AlbumId): IO[AlbumRepository.ChaptersResult] =
        (if id.value === album.id.value then metadataResult else AlbumRepository.ChaptersResult.AlbumNotFound).pure[IO]
    val gear = new ChapterGearManager[IO]:
      override def readGear(owner: AlbumId, id: ChapterId): IO[GearReadResult] =
        if owner.value === expectedGearAlbum.value && id.value === chapter.id.value then
          gearRead match
            case value: GearReadResult => value.pure[IO]
            case error: AssertionError => error.raiseError[IO, GearReadResult]
        else rejectUnexpectedGearRead
      override def replaceGear(album: AlbumId, chapter: ChapterId, selection: GearSelection): IO[GearReplaceResult] =
        refs.replacements.update(_ :+ ReplaceGear(album, chapter, selection = selection)) >> {
          gearReplaceResult match
            case value: GearReplaceResult => value.pure[IO]
            case error: AssertionError    => error.raiseError[IO, GearReplaceResult]
        }
    ChapterApi.make(chapters, metadata, gear)
