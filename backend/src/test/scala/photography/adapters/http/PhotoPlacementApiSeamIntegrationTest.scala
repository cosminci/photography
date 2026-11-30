package photography.adapters.http

import cats.effect.{IO, Ref}
import cats.data.NonEmptyList
import cats.syntax.all.*
import fs2.Stream
import io.circe.Json
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.http4s.{HttpRoutes, MediaType, Method, Request, Status, Uri}
import org.http4s.headers.`Content-Type`
import org.http4s.circe.CirceEntityCodec.*
import photography.domain.album.{AlbumId, ChapterId, PhotoId}
import photography.domain.editing.*
import photography.domain.layout.*
import photography.usecases.cover.CoverManager.Composition
import photography.usecases.cover.CoverManager
import photography.usecases.editing.EditingAccess
import photography.usecases.spread.SpreadManager
import java.util.UUID
import java.nio.charset.StandardCharsets

class PhotoPlacementApiSeamIntegrationTest extends CatsEffectSuite:
  private val album         = AlbumId(new UUID(0L, 1L))
  private val cover         = Cover(album, SpineOwner.Back, CoverSlot(CoverSlotId(new UUID(0L, 2L))), CoverSlot(CoverSlotId(new UUID(0L, 3L))))
  private val transform     = PhotoTransform(Shift(x = 12.5, y = -7.25), mirrored = true, zoom = 3.0)
  private val placement     = CoverPlacement(CoverPlacementId(new UUID(0L, 4L)), cover.front.id, PhotoId(new UUID(0L, 5L)), transform)
  private val second        = placement.copy(id = CoverPlacementId(new UUID(0L, 8L)), slot = cover.back.id, photo = PhotoId(new UUID(0L, 9L)))
  private val specification =
    CoverSpecification.from(pageLimit = 30, width = 10000, height = 3000, spine = 200).fold(reason => fail(reason.description), identity)
  private val dimensions    = CoverDimensions.fromSpecification(spreads = 0, specification)
  private val composition   = Composition(cover, placements = Vector(placement, second), dimensions = dimensions)
  private val coverPath     = s"/api/albums/${album.value}/cover"
  private val connection    = EditorConnection(SessionId(new UUID(0L, 20L)), TabId(new UUID(0L, 21L)), ConnectionGeneration(new UUID(0L, 22L)))
  private val grant         = GrantId(new UUID(0L, 23L))
  private val spreadPath    = s"/api/albums/${album.value}/spreads/${new UUID(0L, 6L)}"
  private val transformJson = Json.obj(
    "x"        -> Json.fromDoubleOrNull(12.5),
    "y"        -> Json.fromDoubleOrNull(-7.25),
    "zoom"     -> Json.fromInt(3),
    "mirrored" -> Json.True
  )
  private val expectedPlacement = Json.obj(
    "id"        -> Json.fromString(placement.id.value.toString),
    "slotId"    -> Json.fromString(cover.front.id.value.toString),
    "photoId"   -> Json.fromString(placement.photo.value.toString),
    "transform" -> transformJson
  )
  private val expectedSecond = Json.obj(
    "id"        -> Json.fromString(second.id.value.toString),
    "slotId"    -> Json.fromString(cover.back.id.value.toString),
    "photoId"   -> Json.fromString(second.photo.value.toString),
    "transform" -> transformJson
  )
  private val slot = SpreadSlot.Photo(
    PhotoSpreadSlotId(cover.front.id.value),
    SlotBox(x = 0.0, y = 0.0, width = 50.0, height = 100.0),
    bleed = Set.empty[SpreadEdge]
  )
  private val spread = Spread.PhotosOnly(
    SpreadId(new UUID(0L, 6L)),
    SpreadTemplateId(new UUID(0L, 7L)),
    photoSlots = NonEmptyList.one(slot),
    placements = Vector.empty[SpreadPlacement]
  )
  private val contentBox = Json.obj(
    "x"      -> Json.fromDoubleOrNull(700.0 / 2381.102),
    "y"      -> Json.fromDoubleOrNull(700.0 / 765.354),
    "width"  -> Json.fromDoubleOrNull(50.0 - 700.0 / 2381.102),
    "height" -> Json.fromDoubleOrNull((100.0 - 700.0 / 765.354) - 700.0 / 765.354)
  )
  private val expectedSlot = Json.obj(
    "id"         -> Json.fromString(slot.id.value.toString),
    "kind"       -> Json.fromString("photo"),
    "x"          -> Json.fromInt(0),
    "y"          -> Json.fromInt(0),
    "width"      -> Json.fromInt(50),
    "height"     -> Json.fromInt(100),
    "bleed"      -> Json.arr(),
    "contentBox" -> contentBox,
    "visibleBox" -> contentBox
  )

  private val placePhotoEdit =
    val body    = Json.obj("slotId" -> Json.fromString(cover.front.id.value.toString), "photoId" -> Json.fromString(placement.photo.value.toString))
    val request = PlacementRequest(method = Method.POST, suffix = "/placements", body)
    EditScenario(request, CoverManager.Edit.Place(cover.front.id, placement.photo), SpreadManager.Edit.Place(slot.id, placement.photo))
  private val removePhotoEdit = EditScenario(
    request = PlacementRequest(method = Method.DELETE, suffix = s"/placements/${placement.id.value}", body = Json.obj()),
    coverEdit = CoverManager.Edit.Remove(placement.id),
    spreadEdit = SpreadManager.Edit.Remove(SpreadPlacementId(placement.id.value))
  )
  private val movePhotoEdit =
    val request = PlacementRequest(
      method = Method.PATCH,
      suffix = s"/placements/${placement.id.value}",
      body = Json.obj("slotId" -> Json.fromString(cover.back.id.value.toString))
    )
    EditScenario(
      request,
      coverEdit = CoverManager.Edit.Move(placement.id, cover.back.id),
      spreadEdit = SpreadManager.Edit.Move(SpreadPlacementId(placement.id.value), PhotoSpreadSlotId(cover.back.id.value))
    )
  private val adjustPhotoEdit = EditScenario(
    request = PlacementRequest(method = Method.PATCH, suffix = s"/placements/${placement.id.value}", body = Json.obj("transform" -> transformJson)),
    coverEdit = CoverManager.Edit.Adjust(placement.id, transform),
    spreadEdit = SpreadManager.Edit.Adjust(SpreadPlacementId(placement.id.value), transform)
  )
  private val editScenarios = Vector(
    placePhotoEdit,
    removePhotoEdit,
    movePhotoEdit,
    adjustPhotoEdit
  )
  private val missingPlacementScenario = CornerResultScenario(
    SpreadManager.PlacementResult.Rejected(PlacementRejection.PlacementNotFound),
    Status.Conflict,
    code = "placement_not_found"
  )

  test("should dispatch bleed and spine ownership through their exact editing targets and return acknowledged state"):
    val refs = Refs()
    val api  = buildApi(
      refs,
      result = CoverManager.Result.Failed,
      bleedResult = SpreadManager.SetBleedResult.Saved(buildEditable(spread)),
      spineResult = CoverManager.SetSpineOwnerResult.Saved(composition)
    )
    val requests = Vector(
      (s"$spreadPath/bleed", Json.obj("enabled" -> Json.True)),
      (s"$coverPath/spine-owner", Json.obj("owner" -> Json.fromString("back")))
    )

    def requestPlacementResponses =
      requests.traverse { case (path, body) =>
        send(api, Request[IO](Method.PUT, Uri.unsafeFromString(path)).withEntity(body))
      }

    for
      responses  <- requestPlacementResponses
      calls      <- refs.calls.get
      admissions <- refs.admissions.get
    yield
      val statuses = responses.map { case (status, _) => status }
      assertEquals(statuses, Vector(Status.Ok, Status.Ok))
      assertEquals(calls, Vector(PlacementCall.SetBleed(album, spread.id, enabled = true), PlacementCall.SetSpineOwner(album, SpineOwner.Back)))
      val expectedAdmissions = Vector(
        (editor = connection, protection = EditingAccess.Protection.OwnSpread(EditingTarget.Spread(spread.id)), grant = grant.some),
        (editor = connection, protection = EditingAccess.Protection.OwnSpread(EditingTarget.Cover(album)), grant = grant.some)
      )
      assertEquals(admissions, expectedAdmissions)

  test("should declare exact ownership for every edit route and leave saved composition reads public"):
    val api     = buildApi(result = CoverManager.Result.Failed)
    val changes = Vector(coverPath -> EditingTarget.Cover(album), spreadPath -> EditingTarget.Spread(spread.id)).flatMap:
      case (path, target) => editScenarios.map: scenario =>
          (Request[IO](scenario.request.method, Uri.unsafeFromString(path + scenario.request.suffix)), target)
    val settings = Vector(
      (Request[IO](Method.PUT, Uri.unsafeFromString(s"$coverPath/spine-owner")), EditingTarget.Cover(album)),
      (Request[IO](Method.PUT, Uri.unsafeFromString(s"$spreadPath/bleed")), EditingTarget.Spread(spread.id))
    )

    (changes ++ settings).foreach { case (request, target) =>
      assertEquals(api.definition.routes.lift(request).map(_.access), Routes.Access.Editor(EditingAccess.Protection.OwnSpread(target)).some)
    }
    Vector(coverPath, spreadPath).foreach: path =>
      assertEquals(api.definition.routes.lift(Request[IO](Method.GET, Uri.unsafeFromString(path))).map(_.access), Routes.Access.Public.some)

  test("should encode the managed bleed decision with saved edges and reject unusable frame geometry"):
    val threeSides = Set(SpreadEdge.Top, SpreadEdge.Bottom, SpreadEdge.Left)
    val threeEdges = Set("top", "bottom", "left")
    val allSides   = SpreadEdge.values.toSet
    val allEdges   = Set("top", "bottom", "left", "right")
    val noSides    = Set.empty[SpreadEdge]
    val noEdges    = Set.empty[String]
    val cases      = Vector(
      (directions = threeSides, managed = SpreadManager.BleedState.Enabled, available = true, state = "enabled", expectedDirections = threeEdges),
      (directions = allSides, managed = SpreadManager.BleedState.Mixed, available = false, state = "mixed", expectedDirections = allEdges),
      (directions = noSides, managed = SpreadManager.BleedState.Disabled, available = false, state = "disabled", expectedDirections = noEdges)
    )
    val reads = cases.traverse_ { row =>
      val saved      = spread.copy(photoSlots = NonEmptyList.one(slot.copy(bleed = row.directions)))
      val spreadRead = SpreadManager.PlacementReadResult.Found(SpreadManager.EditableSpread(saved, row.managed, bleedAvailable = row.available))
      val api        = buildApi(result = CoverManager.Result.Failed, spreadRead = spreadRead)
      send(api, Request[IO](Method.GET, Uri.unsafeFromString(spreadPath))).map { case (status, body) =>
        val maybeSavedDirections = body.hcursor.downField("slots").downArray.get[Vector[String]]("bleed").toOption.map(_.toSet)

        assertEquals(status, Status.Ok)
        assertEquals(body.hcursor.get[String]("bleedState").toOption, row.state.some)
        assertEquals(body.hcursor.get[Boolean]("bleedAvailable").toOption, row.available.some)
        assertEquals(maybeSavedDirections, row.expectedDirections.some)
      }
    }
    val invalid = spread.copy(photoSlots = NonEmptyList.one(slot.copy(box = SlotBox(x = 0.0, y = 0.0, width = 0.1, height = 100.0))))
    val api     =
      buildApi(result = CoverManager.Result.Failed, spreadRead = SpreadManager.PlacementReadResult.Found(buildEditable(invalid)))

    reads >> send(api, Request[IO](Method.GET, Uri.unsafeFromString(spreadPath))).map { case (status, body) =>
      assertEquals(status, Status.InternalServerError)
      assertEquals(body.hcursor.get[String]("code").toOption, "invalid_spread_geometry".some)
    }

  test("should deliver bleed and spine rejection outcomes without retrying commands"):
    val bleedCases = Vector(
      (result = SpreadManager.SetBleedResult.Rejected, status = Status.Conflict, code = "bleed_unavailable"),
      (result = SpreadManager.SetBleedResult.AlbumNotFound, status = Status.NotFound, code = "album_not_found"),
      (result = SpreadManager.SetBleedResult.SpreadNotFound, status = Status.NotFound, code = "spread_not_found"),
      (result = SpreadManager.SetBleedResult.Failed, status = Status.InternalServerError, code = "service_failure"),
      (result = SpreadManager.SetBleedResult.Uncertain, status = Status.InternalServerError, code = "mutation_uncertain")
    )
    val spineCases = Vector(
      (result = CoverManager.SetSpineOwnerResult.CoverNotFound, status = Status.NotFound, code = "cover_not_found"),
      (result = CoverManager.SetSpineOwnerResult.Failed, status = Status.InternalServerError, code = "service_failure"),
      (result = CoverManager.SetSpineOwnerResult.Uncertain, status = Status.InternalServerError, code = "mutation_uncertain")
    )
    val bleed = bleedCases.traverse_ { row =>
      val refs = Refs()
      val api  = buildApi(refs, result = CoverManager.Result.Failed, bleedResult = row.result)
      for
        response <- send(api, Request[IO](Method.PUT, Uri.unsafeFromString(s"$spreadPath/bleed")).withEntity(Json.obj("enabled" -> Json.True)))
        calls    <- refs.calls.get
      yield
        val (responseStatus, responseBody) = response
        assertEquals(responseStatus, row.status)
        assertEquals(responseBody.hcursor.get[String]("code").toOption, row.code.some)
        assertEquals(calls, Vector(PlacementCall.SetBleed(album, spread.id, enabled = true)))
    }
    val spine = spineCases.traverse_ { row =>
      val refs                    = Refs()
      val api                     = buildApi(refs, result = CoverManager.Result.Failed, spineResult = row.result)
      def requestSpineOwnerUpdate =
        send(
          api,
          Request[IO](Method.PUT, Uri.unsafeFromString(s"$coverPath/spine-owner")).withEntity(Json.obj("owner" -> Json.fromString("front")))
        )

      for
        response <- requestSpineOwnerUpdate
        calls    <- refs.calls.get
      yield
        assertEquals(response, (row.status, Json.obj("code" -> Json.fromString(row.code))))
        assertEquals(calls, Vector(PlacementCall.SetSpineOwner(album, SpineOwner.Front)))
    }
    bleed >> spine

  test("should reject malformed or ambiguous composition settings before application work"):
    val refs  = Refs()
    val api   = buildApi(refs, result = CoverManager.Result.Failed)
    val cases = Vector(
      (s"$spreadPath/bleed", "{}"),
      (s"$spreadPath/bleed", """{"enabled":"yes"}"""),
      (s"$spreadPath/bleed", """{"enabled":true,"other":1}"""),
      (s"$coverPath/spine-owner", "{}"),
      (s"$coverPath/spine-owner", """{"owner":"unknown"}"""),
      (s"$coverPath/spine-owner", """{"owner":null}"""),
      (s"$coverPath/spine-owner", """{"owner":"front","other":1}""")
    )
    def checkInvalidPlacementBodies =
      cases.traverse_ { case (path, body) =>
        val request = Request[IO](Method.PUT, Uri.unsafeFromString(path))
          .withBodyStream(Stream.emits(body.getBytes(StandardCharsets.UTF_8)).covary[IO])
          .withContentType(`Content-Type`(MediaType.application.json))
        send(api, request)
          .map { case (status, _) => assertEquals(status, Status.BadRequest) }
      }

    for
      _     <- checkInvalidPlacementBodies
      calls <- refs.calls.get
    yield assertEquals(calls, Vector.empty[PlacementCall])

  Vector(
    CornerScenario(CaptionCorner.TopLeft, encoded = "top_left"),
    CornerScenario(CaptionCorner.TopRight, encoded = "top_right"),
    CornerScenario(CaptionCorner.BottomLeft, encoded = "bottom_left"),
    CornerScenario(CaptionCorner.BottomRight, encoded = "bottom_right")
  ).foreach { scenario =>
    val target         = SpreadPlacementId(placement.id.value)
    val savedPlacement = SpreadPlacement(target, slot.id, placement.photo, transform, scenario.corner)
    val savedSpread    = spread.copy(placements = Vector(savedPlacement))
    val result         = SpreadManager.PlacementResult.Saved(buildEditable(savedSpread))
    test(s"should deliver ${result.productPrefix} ${scenario.corner} through only the interior placement owner"):
      val refs         = Refs()
      val api          = buildApi(refs, result = CoverManager.Result.Failed, spreadResult = result)
      val expectedBody = Json.obj(
        "id"             -> Json.fromString(spread.id.value.toString),
        "kind"           -> Json.fromString("photos_only"),
        "templateId"     -> Json.fromString(spread.template.value.toString),
        "bleedState"     -> Json.fromString("disabled"),
        "bleedAvailable" -> Json.True,
        "slots"          -> Json.arr(expectedSlot),
        "placements"     -> Json.arr(expectedPlacement.deepMerge(Json.obj("captionCorner" -> Json.fromString(scenario.encoded))))
      )
      val request = Request[IO](Method.PATCH, Uri.unsafeFromString(s = s"$spreadPath/placements/${target.value}"))
        .withEntity(b = Json.obj("captionCorner" -> Json.fromString(scenario.encoded)))

      for
        response <- send(api, request)
        calls    <- refs.calls.get
      yield
        assertEquals(response, (Status.Ok, expectedBody))
        assertEquals(calls, Vector(PlacementCall.Edit(album, spread.id, SpreadManager.Edit.SetCaptionCorner(target, scenario.corner))))
  }

  Vector(
    CornerResultScenario(SpreadManager.PlacementResult.AlbumNotFound, Status.NotFound, code = "album_not_found"),
    CornerResultScenario(SpreadManager.PlacementResult.SpreadNotFound, Status.NotFound, code = "spread_not_found"),
    CornerResultScenario(SpreadManager.PlacementResult.Failed, Status.InternalServerError, code = "service_failure"),
    missingPlacementScenario
  ).foreach { scenario =>
    test(s"should deliver corner ${scenario.result} without retry or postwrite read"):
      val refs    = Refs()
      val api     = buildApi(refs, result = CoverManager.Result.Failed, spreadResult = scenario.result)
      val target  = SpreadPlacementId(placement.id.value)
      val request = Request[IO](Method.PATCH, Uri.unsafeFromString(s = s"$spreadPath/placements/${target.value}"))
        .withEntity(b = Json.obj("captionCorner" -> Json.fromString("top_left")))

      for
        response <- send(api, request)
        calls    <- refs.calls.get
      yield
        assertEquals(response, (scenario.status, Json.obj("code" -> Json.fromString(scenario.code))))
        assertEquals(calls, Vector(PlacementCall.Edit(album, spread.id, SpreadManager.Edit.SetCaptionCorner(target, CaptionCorner.TopLeft))))
  }

  test("should reject malformed or ambiguous corners and keep Cover without caption corners"):
    val refs          = Refs()
    val api           = buildApi(refs, result = CoverManager.Result.Failed)
    val unknownCorner = InvalidCorner(
      Json.obj("captionCorner" -> Json.fromString("middle")),
      message = "DecodingFailure at .captionCorner: Select one of the four caption corners"
    )
    val nullCorner = InvalidCorner(
      Json.obj("captionCorner" -> Json.Null),
      message = "DecodingFailure at .captionCorner: Got value 'null' with wrong type, expecting string"
    )
    val numericCorner = InvalidCorner(
      Json.obj("captionCorner" -> Json.fromInt(1)),
      message = "DecodingFailure at .captionCorner: Got value '1' with wrong type, expecting string"
    )
    val combinedCornerAndTransform = InvalidCorner(
      Json.obj("captionCorner" -> Json.fromString("top_left"), "transform" -> transformJson),
      message = "DecodingFailure at : Supply either slotId, transform or captionCorner"
    )
    val combinedCornerAndSlot = InvalidCorner(
      Json.obj("captionCorner" -> Json.fromString("top_left"), "slotId" -> Json.fromString(slot.id.value.toString)),
      message = "DecodingFailure at : Supply either slotId, transform or captionCorner"
    )
    val invalidBodies = Vector(
      unknownCorner,
      nullCorner,
      numericCorner,
      combinedCornerAndTransform,
      combinedCornerAndSlot
    )
    val checkPayloads = invalidBodies.traverse_ { scenario =>
      val request = Request[IO](Method.PATCH, Uri.unsafeFromString(s = s"$spreadPath/placements/${placement.id.value}")).withEntity(b = scenario.body)
      val expected = (Status.BadRequest, Json.obj("message" -> Json.fromString(scenario.message)))
      send(api, request).map(response => assertEquals(response, expected))
    }
    val coverRequest = Request[IO](Method.PATCH, Uri.unsafeFromString(s = s"$coverPath/placements/${placement.id.value}"))
      .withEntity(b = Json.obj("captionCorner" -> Json.fromString("top_left")))
    val expectedCoverResponse = (Status.BadRequest, Json.obj("message" -> Json.fromString("DecodingFailure at : Supply either slotId or transform")))

    for
      _             <- checkPayloads
      coverResponse <- send(api, coverRequest)
      calls         <- refs.calls.get
    yield
      assertEquals(coverResponse, expectedCoverResponse)
      assertEquals(calls, Vector.empty[PlacementCall])

  test("should expose either cover spine, both side associations and empty compositions and dispatch every edit"):
    val pair        = Vector(placement, second)
    val encodedPair = Json.arr(expectedPlacement, expectedSecond)
    val cases       = Vector(
      (owner = SpineOwner.Back, encodedOwner = "back", placements = pair, encodedPlacements = encodedPair),
      (owner = SpineOwner.Front, encodedOwner = "front", placements = pair, encodedPlacements = encodedPair),
      (owner = SpineOwner.Front, encodedOwner = "front", placements = Vector.empty[CoverPlacement], encodedPlacements = Json.arr())
    )

    cases.traverse_ { row =>
      val frontWidth = row.owner match
        case SpineOwner.Front => 1224
        case SpineOwner.Back  => 1176
      val backWidth    = 2400 - frontWidth
      val saved        = Composition(cover.copy(spineOwner = row.owner), placements = row.placements, dimensions = dimensions)
      val expectedBody = Json.obj(
        "frontSlotId" -> Json.fromString(cover.front.id.value.toString),
        "backSlotId"  -> Json.fromString(cover.back.id.value.toString),
        "spineOwner"  -> Json.fromString(row.encodedOwner),
        "pageCount"   -> Json.fromInt(0),
        "placements"  -> row.encodedPlacements,
        "geometry"    -> Json.obj(
          "width"      -> Json.fromInt(2400),
          "height"     -> Json.fromInt(720),
          "spineStart" -> Json.fromInt(1176),
          "spineWidth" -> Json.fromInt(48),
          "front"      -> Json.obj(
            "x"      -> Json.fromInt(backWidth),
            "width"  -> Json.fromInt(frontWidth),
            "height" -> Json.fromInt(720)
          ),
          "back" -> Json.obj(
            "x"      -> Json.fromInt(0),
            "width"  -> Json.fromInt(backWidth),
            "height" -> Json.fromInt(720)
          )
        )
      )
      val api        = buildApi(result = CoverManager.Result.Saved(saved), coverRead = CoverManager.ReadResult.Found(saved))
      val checkEdits = editScenarios.traverse_ { scenario =>
        val refs    = Refs()
        val editing = buildApi(refs, result = CoverManager.Result.Saved(saved))
        val request = Request[IO](scenario.request.method, Uri.unsafeFromString(s = coverPath + scenario.request.suffix))
          .withEntity(b = scenario.request.body)
        val expectedCalls = Vector(PlacementCall.EditCover(album, scenario.coverEdit))

        for
          response <- send(editing, request)
          calls    <- refs.calls.get
        yield
          assertEquals(response, (Status.Ok, expectedBody))
          assertEquals(calls, expectedCalls)
      }

      for
        read <- send(api, Request[IO](Method.GET, Uri.unsafeFromString(coverPath)))
        _    <- checkEdits
      yield assertEquals(read, (Status.Ok, expectedBody))
    }

  test("should expose every interior caption corner and empty composition and dispatch every edit"):
    val corners = Vector(
      CaptionCorner.TopLeft     -> "top_left",
      CaptionCorner.TopRight    -> "top_right",
      CaptionCorner.BottomLeft  -> "bottom_left",
      CaptionCorner.BottomRight -> "bottom_right"
    )
    val populated = corners.map { case (corner, encodedCorner) =>
      val cornerPlacement = SpreadPlacement(SpreadPlacementId(placement.id.value), slot.id, placement.photo, transform, corner)
      val encoded         = expectedPlacement.deepMerge(Json.obj("captionCorner" -> Json.fromString(encodedCorner)))
      (Vector(cornerPlacement), Json.arr(encoded))
    }
    val cases = populated :+ (Vector.empty[SpreadPlacement], Json.arr())

    cases.traverse_ { case (placements, encodedPlacements) =>
      val saved        = spread.copy(placements = placements)
      val expectedBody = Json.obj(
        "id"             -> Json.fromString(spread.id.value.toString),
        "kind"           -> Json.fromString("photos_only"),
        "templateId"     -> Json.fromString(spread.template.value.toString),
        "bleedState"     -> Json.fromString("disabled"),
        "bleedAvailable" -> Json.True,
        "slots"          -> Json.arr(expectedSlot),
        "placements"     -> encodedPlacements
      )
      val api = buildApi(
        result = CoverManager.Result.Failed,
        spreadResult = SpreadManager.PlacementResult.Saved(buildEditable(saved)),
        spreadRead = SpreadManager.PlacementReadResult.Found(buildEditable(saved))
      )
      val checkEdits = editScenarios.traverse_ { scenario =>
        val refs    = Refs()
        val editing = buildApi(
          refs,
          result = CoverManager.Result.Failed,
          spreadResult = SpreadManager.PlacementResult.Saved(buildEditable(saved))
        )
        val request = Request[IO](scenario.request.method, Uri.unsafeFromString(s = spreadPath + scenario.request.suffix))
          .withEntity(b = scenario.request.body)
        val expectedCalls = Vector(PlacementCall.Edit(album, spread.id, scenario.spreadEdit))

        for
          response <- send(editing, request)
          calls    <- refs.calls.get
        yield
          assertEquals(response, (Status.Ok, expectedBody))
          assertEquals(calls, expectedCalls)
      }

      for
        read <- send(api, Request[IO](Method.GET, Uri.unsafeFromString(spreadPath)))
        _    <- checkEdits
      yield assertEquals(read, (Status.Ok, expectedBody))
    }

  test("should translate every application rejection and missing or failed read into exact recovery responses"):
    val coverEdits = Vector(
      (result = CoverManager.Result.CoverNotFound, status = Status.NotFound, code = "cover_not_found"),
      (result = CoverManager.Result.Failed, status = Status.InternalServerError, code = "service_failure"),
      (result = CoverManager.Result.Uncertain, status = Status.InternalServerError, code = "mutation_uncertain"),
      (result = CoverManager.Result.Rejected(PlacementRejection.PhotoNotInCollection), status = Status.Conflict, code = "photo_not_in_collection"),
      (result = CoverManager.Result.Rejected(PlacementRejection.PhotoAlreadyUsed), status = Status.Conflict, code = "photo_already_used"),
      (result = CoverManager.Result.Rejected(PlacementRejection.SlotNotFound), status = Status.Conflict, code = "slot_not_found"),
      (result = CoverManager.Result.Rejected(PlacementRejection.PlacementNotFound), status = Status.Conflict, code = "placement_not_found"),
      (result = CoverManager.Result.Rejected(PlacementRejection.InvalidTransform), status = Status.Conflict, code = "invalid_transform")
    )
    val notInCollection = SpreadManager.PlacementResult.Rejected(PlacementRejection.PhotoNotInCollection)
    val spreadEdits     = Vector(
      (result = SpreadManager.PlacementResult.AlbumNotFound, status = Status.NotFound, code = "album_not_found"),
      (result = SpreadManager.PlacementResult.SpreadNotFound, status = Status.NotFound, code = "spread_not_found"),
      (result = SpreadManager.PlacementResult.Failed, status = Status.InternalServerError, code = "service_failure"),
      (result = SpreadManager.PlacementResult.Uncertain, status = Status.InternalServerError, code = "mutation_uncertain"),
      (result = notInCollection, status = Status.Conflict, code = "photo_not_in_collection"),
      (result = SpreadManager.PlacementResult.Rejected(PlacementRejection.PhotoAlreadyUsed), status = Status.Conflict, code = "photo_already_used"),
      (result = SpreadManager.PlacementResult.Rejected(PlacementRejection.SlotNotFound), status = Status.Conflict, code = "slot_not_found"),
      (result = SpreadManager.PlacementResult.Rejected(PlacementRejection.PlacementNotFound), status = Status.Conflict, code = "placement_not_found"),
      (result = SpreadManager.PlacementResult.Rejected(PlacementRejection.InvalidTransform), status = Status.Conflict, code = "invalid_transform")
    )
    val spreadReads = Vector(
      (result = SpreadManager.PlacementReadResult.AlbumNotFound, status = Status.NotFound, code = "album_not_found"),
      (result = SpreadManager.PlacementReadResult.SpreadNotFound, status = Status.NotFound, code = "spread_not_found"),
      (result = SpreadManager.PlacementReadResult.Failed, status = Status.InternalServerError, code = "service_failure")
    )
    val coverReads = Vector(
      (result = CoverManager.ReadResult.CoverNotFound, status = Status.NotFound, code = "cover_not_found"),
      (result = CoverManager.ReadResult.Failed, status = Status.InternalServerError, code = "service_failure")
    )
    val coverFailures = coverEdits.traverse_ { row =>
      val api      = buildApi(result = row.result)
      val expected = (row.status, Json.obj("code" -> Json.fromString(row.code)))
      send(api, Request[IO](Method.DELETE, Uri.unsafeFromString(s"$coverPath/placements/${placement.id.value}"))).map { actual =>
        assertEquals(actual, expected)
      }
    }
    val spreadFailures = spreadEdits.traverse_ { row =>
      val api      = buildApi(result = CoverManager.Result.Failed, spreadResult = row.result)
      val expected = (row.status, Json.obj("code" -> Json.fromString(row.code)))
      send(api, Request[IO](Method.DELETE, Uri.unsafeFromString(s"$spreadPath/placements/${placement.id.value}"))).map { actual =>
        assertEquals(actual, expected)
      }
    }
    val missingSpreads = spreadReads.traverse_ { row =>
      val api      = buildApi(result = CoverManager.Result.Failed, spreadRead = row.result)
      val expected = (row.status, Json.obj("code" -> Json.fromString(row.code)))
      send(api, Request[IO](Method.GET, Uri.unsafeFromString(spreadPath))).map(actual => assertEquals(actual, expected))
    }
    val missingCovers = coverReads.traverse_ { row =>
      val api      = buildApi(result = CoverManager.Result.Failed, coverRead = row.result)
      val expected = (row.status, Json.obj("code" -> Json.fromString(row.code)))
      send(api, Request[IO](Method.GET, Uri.unsafeFromString(coverPath))).map(actual => assertEquals(actual, expected))
    }

    coverFailures >> spreadFailures >> missingSpreads >> missingCovers

  test("should read album and chapter opening geometry from the individual spread resource"):
    val box                  = SlotBox(x = 0.0, y = 0.0, width = 50.0, height = 100.0)
    val text                 = SpreadSlot.Text(TextSpreadSlotId(new UUID(0L, 11L)), box)
    val photo                = SpreadSlot.Photo(PhotoSpreadSlotId(new UUID(0L, 12L)), box, bleed = Set.empty[SpreadEdge])
    val id                   = SpreadId(new UUID(0L, 6L))
    val template             = SpreadTemplateId(new UUID(0L, 7L))
    val albumStart: Spread   = Spread.AlbumStart(id, template, Vector.empty[SpreadSlot.Photo], text, Vector.empty[SpreadPlacement])
    val chapterStart: Spread = Spread.ChapterStart(id, template, Vector(photo), text, Vector.empty[SpreadPlacement])
    val cases                = Vector(
      (spread = albumStart, kind = "album_start", slots = Vector("text")),
      (spread = chapterStart, kind = "chapter_start", slots = Vector("photo", "text"))
    )
    cases.traverse_ { row =>
      val api = buildApi(
        result = CoverManager.Result.Failed,
        spreadRead = SpreadManager.PlacementReadResult.Found(buildEditable(row.spread))
      )
      send(api, Request[IO](Method.GET, Uri.unsafeFromString(spreadPath))).map { case (status, body) =>
        assertEquals(status, Status.Ok)
        assertEquals(body.hcursor.get[String]("kind").toOption, row.kind.some)
        assertEquals(body.hcursor.get[String]("templateId").toOption, template.value.toString.some)
        assertEquals(body.hcursor.get[Vector[Json]]("slots").toOption.map(_.flatMap(_.hcursor.get[String]("kind").toOption)), row.slots.some)
      }
    }

  test("should reject removed operation envelopes and ambiguous placement field replacements"):
    val api = buildApi(result = CoverManager.Result.Failed)
    Vector(coverPath, spreadPath).traverse_ { path =>
      val creation = Json.obj(
        "operation" -> Json.fromString("place"),
        "slotId"    -> Json.fromString(cover.front.id.value.toString),
        "photoId"   -> Json.fromString(placement.photo.value.toString)
      )
      val ambiguous = Json.obj("slotId" -> Json.fromString(cover.front.id.value.toString), "transform" -> transformJson)
      for
        old  <- send(api, Request[IO](Method.POST, Uri.unsafeFromString(s"$path/placements")).withEntity(creation))
        both <- send(api, Request[IO](Method.PATCH, Uri.unsafeFromString(s"$path/placements/${placement.id.value}")).withEntity(ambiguous))
      yield
        val (creationStatus, _)  = old
        val (ambiguousStatus, _) = both
        assertEquals(creationStatus, Status.BadRequest)
        assertEquals(ambiguousStatus, Status.BadRequest)
    }

  test("should reject malformed fields, noncanonical identities and invalid transform representations before application calls"):
    val refs              = Refs()
    val invalidIdentities = Vector("invalid", "0-0-0-0-1", "AAAAAAAA-AAAA-4AAA-AAAA-AAAAAAAAAAAA")
    val missingFields     = editScenarios.map(_.request).filterNot(_.method === Method.DELETE).flatMap { request =>
      request.body.asObject.toList.flatMap(_.keys).map(field => request.copy(body = request.body.mapObject(_.remove(field))))
    }
    val invalidFields = editScenarios.map(_.request).flatMap { request =>
      request.body.asObject.toList.flatMap(_.keys.filter(field => field.endsWith("Id"))).flatMap: field =>
        val values = invalidIdentities.map(Json.fromString) ++ Vector(Json.Null, Json.fromInt(1))
        values.map(value => request.copy(body = request.body.mapObject(_.add(field, value))))
    }
    val invalidTransforms = Vector(
      "x"        -> Json.fromString("invalid"),
      "y"        -> Json.fromString("invalid"),
      "x"        -> Json.fromBigDecimal(BigDecimal("1e400")),
      "y"        -> Json.fromBigDecimal(BigDecimal("-1e400")),
      "zoom"     -> Json.fromBigDecimal(BigDecimal("1e400")),
      "zoom"     -> Json.fromInt(0),
      "zoom"     -> Json.fromInt(-1),
      "mirrored" -> Json.fromInt(1)
    ).map { case (field, value) => transformJson.mapObject(_.add(field, value)) } ++
      Vector("x", "y", "zoom", "mirrored").map(field => transformJson.mapObject(_.remove(field)))
    val adjustments = invalidTransforms.map: value =>
      PlacementRequest(method = Method.PATCH, suffix = s"/placements/${placement.id.value}", body = Json.obj("transform" -> value))
    val requests =
      Vector(Json.Null, Json.arr(), Json.obj()).map(value => PlacementRequest(method = Method.POST, suffix = "/placements", body = value)) ++
        missingFields ++ invalidFields ++ adjustments
    val api           = buildApi(refs, result = CoverManager.Result.Failed)
    val malformedBody = Stream.emits("{invalid json".getBytes(StandardCharsets.UTF_8)).covary[IO]
    val malformed     = Request[IO](Method.POST, Uri.unsafeFromString(s"$coverPath/placements")).withBodyStream(malformedBody)
      .putHeaders(`Content-Type`(MediaType.application.json))
    val decodedFailures = Vector(coverPath, spreadPath).flatTraverse: path =>
      requests.traverse { request =>
        send(api, Request[IO](request.method, Uri.unsafeFromString(s = path + request.suffix)).withEntity(b = request.body))
      }

    for
      failures   <- decodedFailures
      syntax     <- send(api, malformed)
      calls      <- refs.calls.get
      admissions <- refs.admissions.get
    yield
      val responses = failures :+ syntax
      val feedback  = responses.map { case (status, body) => (status, hasFeedback(body)) }
      assertEquals(feedback, Vector.fill(responses.size)((Status.BadRequest, true)))
      assertEquals(calls, Vector.empty[PlacementCall])
      assertEquals(admissions, Vector.empty[Admission])

  test("should exclude noncanonical path identities without calling application services"):
    val refs              = Refs()
    val invalidIdentities = Vector("0-0-0-0-1", "AAAAAAAA-AAAA-4AAA-AAAA-AAAAAAAAAAAA")
    val paths             = invalidIdentities.flatMap: id =>
      Vector(
        s"/api/albums/$id/cover/placements",
        s"/api/albums/$id/spreads/${new UUID(0L, 6L)}/placements",
        s"/api/albums/${album.value}/spreads/$id/placements"
      )
    val api         = buildApi(refs, result = CoverManager.Result.Failed)
    val cornerPaths = invalidIdentities.flatMap { id =>
      Vector(
        s"/api/albums/$id/spreads/${spread.id.value}/placements/${placement.id.value}",
        s"/api/albums/${album.value}/spreads/$id/placements/${placement.id.value}",
        s"$spreadPath/placements/$id"
      )
    }
    val cornerRequests = cornerPaths.map { path =>
      Request[IO](Method.PATCH, Uri.unsafeFromString(s = path)).withEntity(b = Json.obj("captionCorner" -> Json.fromString("top_left")))
    }
    val requests = paths.flatMap(path => Vector(Method.GET, Method.POST).map(method => Request[IO](method, Uri.unsafeFromString(path)))) ++
      cornerRequests

    for
      statuses <- requests.traverse(request => api.http.orNotFound.run(request).map(_.status))
      calls    <- refs.calls.get
    yield
      assertEquals(statuses, Vector.fill(n = requests.size)(Status.NotFound))
      assertEquals(calls, Vector.empty[PlacementCall])

  test("should dispatch domain-valid zoom outside the editing range to the application's rejection owner"):
    val coverRefs  = Refs()
    val spreadRefs = Refs()
    val outside    = transform.copy(zoom = 6.0)
    val request    = Json.obj(
      "transform" -> transformJson.mapObject(_.add("zoom", Json.fromInt(6)))
    )
    val expected = (Status.Conflict, Json.obj("code" -> Json.fromString("invalid_transform")))
    val covers   = buildApi(
      coverRefs,
      result = CoverManager.Result.Rejected(PlacementRejection.InvalidTransform)
    )
    val spreads = buildApi(
      spreadRefs,
      result = CoverManager.Result.Failed,
      spreadResult = SpreadManager.PlacementResult.Rejected(PlacementRejection.InvalidTransform)
    )

    val coverRequest  = Request[IO](Method.PATCH, Uri.unsafeFromString(s"$coverPath/placements/${placement.id.value}")).withEntity(request)
    val spreadRequest = Request[IO](Method.PATCH, Uri.unsafeFromString(s"$spreadPath/placements/${placement.id.value}")).withEntity(request)

    for
      coverResponse  <- send(covers, coverRequest)
      spreadResponse <- send(spreads, spreadRequest)
      coverCalls     <- coverRefs.calls.get
      spreadCalls    <- spreadRefs.calls.get
    yield
      assertEquals(coverResponse, expected)
      assertEquals(spreadResponse, expected)
      assertEquals(coverCalls, Vector(PlacementCall.EditCover(album, CoverManager.Edit.Adjust(placement.id, outside))))
      val expectedSpreadCalls =
        Vector(PlacementCall.Edit(album, spread.id, SpreadManager.Edit.Adjust(SpreadPlacementId(placement.id.value), outside)))
      assertEquals(spreadCalls, expectedSpreadCalls)

  final private case class CornerScenario(corner: CaptionCorner, encoded: String)
  final private case class PlacementRequest(method: Method, suffix: String, body: Json)
  final private case class EditScenario(request: PlacementRequest, coverEdit: CoverManager.Edit, spreadEdit: SpreadManager.Edit)
  final private case class InvalidCorner(body: Json, message: String)
  final private case class CornerResultScenario(result: SpreadManager.PlacementResult, status: Status, code: String)
  private enum PlacementCall:
    case Read(album: AlbumId, spread: SpreadId)
    case Edit(album: AlbumId, spread: SpreadId, edit: SpreadManager.Edit)
    case ReadCover(album: AlbumId)
    case EditCover(album: AlbumId, edit: CoverManager.Edit)
    case SetBleed(album: AlbumId, spread: SpreadId, enabled: Boolean)
    case SetSpineOwner(album: AlbumId, owner: SpineOwner)
  private type Admission = (editor: EditorConnection, protection: EditingAccess.Protection, grant: Option[GrantId])
  final private case class Refs():
    val calls: Ref[IO, Vector[PlacementCall]]  = Ref.unsafe(a = Vector.empty[PlacementCall])
    val admissions: Ref[IO, Vector[Admission]] = Ref.unsafe(Vector.empty)
  final private case class Api(definition: Routes[IO], http: HttpRoutes[IO])

  private def buildEditable(value: Spread) =
    SpreadManager.EditableSpread(value, SpreadManager.BleedState.Disabled, bleedAvailable = true)

  private def buildApi(
      refs: Refs = Refs(),
      result: CoverManager.Result,
      spreadResult: SpreadManager.PlacementResult = SpreadManager.PlacementResult.SpreadNotFound,
      coverRead: CoverManager.ReadResult = CoverManager.ReadResult.Found(composition),
      spreadRead: SpreadManager.PlacementReadResult = SpreadManager.PlacementReadResult.SpreadNotFound,
      bleedResult: SpreadManager.SetBleedResult = SpreadManager.SetBleedResult.Failed,
      spineResult: CoverManager.SetSpineOwnerResult = CoverManager.SetSpineOwnerResult.Failed
  ) =
    val covers = new CoverManager[IO]:
      override def setSpineOwner(album: AlbumId, owner: SpineOwner): IO[CoverManager.SetSpineOwnerResult] =
        refs.calls.update(_ :+ PlacementCall.SetSpineOwner(album, owner)).as(spineResult)
      override def read(id: AlbumId): IO[CoverManager.ReadResult] =
        refs.calls.update(_ :+ PlacementCall.ReadCover(id)).as(coverRead)
      override def edit(id: AlbumId, request: CoverManager.Edit): IO[CoverManager.Result] =
        refs.calls.update(_ :+ PlacementCall.EditCover(id, request)).as(result)
    val spreads = new SpreadManager[IO]:
      override def setBleed(album: AlbumId, spread: SpreadId, enabled: Boolean): IO[SpreadManager.SetBleedResult] =
        refs.calls.update(_ :+ PlacementCall.SetBleed(album, spread, enabled)).as(bleedResult)
      override def replaceChapterOrder(
          album: AlbumId,
          chapter: ChapterId,
          expected: NonEmptyList[SpreadId],
          order: NonEmptyList[SpreadId]
      ): IO[SpreadManager.ReplacementResult] =
        new AssertionError("Unexpected chapter order replacement").raiseError[IO, SpreadManager.ReplacementResult]
      override def add(album: AlbumId, chapter: ChapterId, after: SpreadId): IO[SpreadManager.AddResult] =
        new AssertionError("Unexpected structural add").raiseError[IO, SpreadManager.AddResult]
      override def changeTemplate(
          album: AlbumId,
          spread: SpreadId,
          template: SpreadTemplateId,
          removal: SpreadManager.PlacementRemoval
      ): IO[SpreadManager.ChangeTemplateResult] =
        new AssertionError("Unexpected structural template change").raiseError[IO, SpreadManager.ChangeTemplateResult]
      override def delete(
          album: AlbumId,
          spread: SpreadId,
          removal: SpreadManager.PlacementRemoval
      ): IO[SpreadManager.DeleteResult] =
        new AssertionError("Unexpected structural delete").raiseError[IO, SpreadManager.DeleteResult]
      override def readPlacements(id: AlbumId, spread: SpreadId): IO[SpreadManager.PlacementReadResult] =
        refs.calls.update(_ :+ PlacementCall.Read(id, spread)).as(spreadRead)
      override def editPlacements(
          id: AlbumId,
          spread: SpreadId,
          request: SpreadManager.Edit
      ): IO[SpreadManager.PlacementResult] =
        refs.calls.update(_ :+ PlacementCall.Edit(id, spread, request)).as(spreadResult)
    val access = new EditingAccess[IO]:
      override def run[A](
          editor: EditorConnection,
          protection: EditingAccess.Protection,
          maybeGrant: Option[GrantId]
      )(write: IO[A]): IO[EditingAccess.Result[A]] =
        refs.admissions.update(_.appended((editor = editor, protection = protection, grant = maybeGrant))) >>
          write.map(EditingAccess.Result.Completed(_))
    val definitions = PhotoPlacementApi.make(spreads, covers)
    Api(definitions, OpenApiContract.buildCheckedRoutes(definitions, access))

  private def send(api: Api, request: Request[IO]) =
    def dispatchPlacementRequest =
      api.http.orNotFound.run {
        request.putHeaders(
          "X-Editor-Session"    -> connection.session.value.toString,
          "X-Editor-Tab"        -> connection.tab.value.toString,
          "X-Editor-Generation" -> connection.generation.value.toString,
          "X-Editor-Grant"      -> grant.value.toString
        )
      }

    for
      response <- dispatchPlacementRequest
      body     <- response.as[Json]
    yield (response.status, body)

  private def hasFeedback(body: Json) =
    body.asObject.exists(_.keys.toSet === Set("message")) && body.hcursor.get[String]("message").toOption.exists(_.nonEmpty)
