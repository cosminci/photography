package photography.adapters.http

import cats.data.NonEmptyList
import cats.data.NonEmptyVector
import cats.effect.IO
import cats.effect.Ref
import cats.syntax.all.*
import fs2.Stream
import io.circe.Json
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.http4s.HttpApp
import org.http4s.MediaType
import org.http4s.Method
import org.http4s.Request
import org.http4s.Status
import org.http4s.Uri
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.`Content-Type`
import photography.domain.album.AlbumId
import photography.domain.album.ChapterId
import photography.domain.album.PhotoId
import photography.domain.editing.*
import photography.domain.layout.*
import photography.usecases.cover.CoverManager
import photography.usecases.cover.CoverManager.Composition
import photography.usecases.editing.EditingGuard
import photography.usecases.spread.SpreadManager

import java.nio.charset.StandardCharsets
import java.util.UUID

class PhotoPlacementApiSeamIntegrationTest extends CatsEffectSuite:
  private val album         = AlbumId(new UUID(0L, 1L))
  private val cover         = Cover(album, SpineOwner.Back, CoverSlot(CoverSlotId(new UUID(0L, 2L))), CoverSlot(CoverSlotId(new UUID(0L, 3L))))
  private val transform     = PhotoTransform(Shift(x = 12.5, y = -7.25), mirrored = true, zoom = 3.0)
  private val placement     = CoverPlacement(CoverPlacementId(new UUID(0L, 4L)), cover.front.id, PhotoId(new UUID(0L, 5L)), transform)
  private val second        = placement.copy(id = CoverPlacementId(new UUID(0L, 8L)), slot = cover.back.id, photo = PhotoId(new UUID(0L, 9L)))
  private val specification = CoverSpecification.from(pageLimit = 30, width = 10000, height = 3000, spine = 200).fold(fail(_), identity)
  private val dimensions    = CoverDimensions.forSpreads(spreads = 0, NonEmptyVector.one(specification))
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

  private val editScenarios =
    val placeBody = Json.obj(
      "slotId"  -> Json.fromString(cover.front.id.value.toString),
      "photoId" -> Json.fromString(placement.photo.value.toString)
    )
    val moveBody      = Json.obj("slotId" -> Json.fromString(cover.back.id.value.toString))
    val placementPath = s"/placements/${placement.id.value}"
    val place         = EditScenario(
      request = PlacementRequest(method = Method.POST, suffix = "/placements", body = placeBody),
      coverEdit = CoverManager.Edit.Place(cover.front.id, placement.photo),
      spreadEdit = SpreadManager.Edit.Place(slot.id, placement.photo)
    )
    val remove = EditScenario(
      request = PlacementRequest(method = Method.DELETE, suffix = placementPath, body = Json.obj()),
      coverEdit = CoverManager.Edit.Remove(placement.id),
      spreadEdit = SpreadManager.Edit.Remove(SpreadPlacementId(placement.id.value))
    )
    val move = EditScenario(
      request = PlacementRequest(method = Method.PATCH, suffix = placementPath, body = moveBody),
      coverEdit = CoverManager.Edit.Move(placement.id, cover.back.id),
      spreadEdit = SpreadManager.Edit.Move(SpreadPlacementId(placement.id.value), PhotoSpreadSlotId(cover.back.id.value))
    )
    val adjust = EditScenario(
      request = PlacementRequest(method = Method.PATCH, suffix = placementPath, body = Json.obj("transform" -> transformJson)),
      coverEdit = CoverManager.Edit.Adjust(placement.id, transform),
      spreadEdit = SpreadManager.Edit.Adjust(SpreadPlacementId(placement.id.value), transform)
    )
    Vector(place, remove, move, adjust)

  test("should dispatch bleed and spine ownership and return acknowledged state"):
    val refs   = Refs()
    val routes = buildApi(
      refs,
      coverEdit = CoverManager.Result.Failed,
      bleedResult = SpreadManager.SetBleedResult.Saved(spread),
      spineResult = CoverManager.SetSpineOwnerResult.Saved(composition)
    )
    val requests = Vector(
      (s"$spreadPath/bleed", Json.obj("enabled" -> Json.True)),
      (s"$coverPath/spine-owner", Json.obj("owner" -> Json.fromString("back")))
    )
    val updateSettings = requests.traverse { case (path, body) =>
      send(routes, Request[IO](Method.PUT, Uri.unsafeFromString(path)).withEntity(body))
    }

    for
      responses    <- updateSettings
      bleedChanges <- refs.bleedChanges.get
      spineChanges <- refs.spineChanges.get
    yield
      val statuses = responses.map { case (status, _) => status }
      assertEquals(statuses, Vector(Status.Ok, Status.Ok))
      assertEquals(bleedChanges, Vector(SetBleed(album, spread.id, enabled = true)))
      assertEquals(spineChanges, Vector(SetSpineOwner(album, SpineOwner.Back)))

  test("should declare exact ownership for every edit route and leave saved composition reads public"):
    val routes  = buildApi(Refs(), coverEdit = CoverManager.Result.Failed)
    val changes = Vector(coverPath -> EditingTarget.Cover(album), spreadPath -> EditingTarget.Spread(spread.id)).flatMap:
      case (path, target) => editScenarios.map: scenario =>
          (Request[IO](scenario.request.method, Uri.unsafeFromString(path + scenario.request.suffix)), target)
    val settings = Vector(
      (Request[IO](Method.PUT, Uri.unsafeFromString(s"$coverPath/spine-owner")), EditingTarget.Cover(album)),
      (Request[IO](Method.PUT, Uri.unsafeFromString(s"$spreadPath/bleed")), EditingTarget.Spread(spread.id))
    )

    (changes ++ settings).foreach { case (request, target) =>
      assertEquals(routes.routes.lift(request).map(_.access), Routes.Access.Editor(EditingGuard.Protection.OwnSpread(target)).some)
    }
    Vector(coverPath, spreadPath).foreach: path =>
      assertEquals(routes.routes.lift(Request[IO](Method.GET, Uri.unsafeFromString(path))).map(_.access), Routes.Access.Public.some)

  test("should preserve explicit enabled and mixed saved edges and reject unusable frame geometry"):
    val cases = Vector(
      (Set(SpreadEdge.Top, SpreadEdge.Bottom, SpreadEdge.Left), "enabled", Set("top", "bottom", "left")),
      (SpreadEdge.values.toSet, "mixed", Set("top", "bottom", "left", "right"))
    )
    val reads = cases.traverse_ { case (directions, state, expectedDirections) =>
      val saved  = spread.copy(photoSlots = NonEmptyList.one(slot.copy(bleed = directions)))
      val routes = buildApi(Refs(), coverEdit = CoverManager.Result.Failed, spreadRead = SpreadManager.PlacementReadResult.Found(saved))
      send(routes, Request[IO](Method.GET, Uri.unsafeFromString(spreadPath))).map { case (status, body) =>
        val maybeSavedDirections = body.hcursor.downField("slots").downArray.get[Vector[String]]("bleed").toOption.map(_.toSet)

        assertEquals(status, Status.Ok)
        assertEquals(body.hcursor.get[String]("bleedState").toOption, state.some)
        assertEquals(maybeSavedDirections, expectedDirections.some)
      }
    }
    val invalid = spread.copy(photoSlots = NonEmptyList.one(slot.copy(box = SlotBox(x = 0.0, y = 0.0, width = 0.1, height = 100.0))))
    val routes  = buildApi(Refs(), coverEdit = CoverManager.Result.Failed, spreadRead = SpreadManager.PlacementReadResult.Found(invalid))

    reads >> send(routes, Request[IO](Method.GET, Uri.unsafeFromString(spreadPath))).map { case (status, body) =>
      assertEquals(status, Status.InternalServerError)
      assertEquals(body.hcursor.get[String]("code").toOption, "invalid_spread_geometry".some)
    }

  test("should deliver bleed and spine rejection outcomes without retrying commands"):
    val bleedCases = Vector(
      (SpreadManager.SetBleedResult.Rejected, Status.Conflict, "bleed_unavailable"),
      (SpreadManager.SetBleedResult.AlbumNotFound, Status.NotFound, "album_not_found"),
      (SpreadManager.SetBleedResult.SpreadNotFound, Status.NotFound, "spread_not_found"),
      (SpreadManager.SetBleedResult.Failed, Status.InternalServerError, "service_failure")
    )
    val spineCases = Vector(
      (CoverManager.SetSpineOwnerResult.CoverNotFound, Status.NotFound, "cover_not_found"),
      (CoverManager.SetSpineOwnerResult.Failed, Status.InternalServerError, "service_failure")
    )
    val bleed = bleedCases.traverse_ { case (result, status, code) =>
      val refs    = Refs()
      val routes  = buildApi(refs, coverEdit = CoverManager.Result.Failed, bleedResult = result)
      val request = Request[IO](Method.PUT, Uri.unsafeFromString(s"$spreadPath/bleed")).withEntity(Json.obj("enabled" -> Json.True))

      for
        (responseStatus, body) <- send(routes, request)
        bleedChanges           <- refs.bleedChanges.get
      yield
        assertEquals(responseStatus, status)
        assertEquals(body.hcursor.get[String]("code").toOption, code.some)
        assertEquals(bleedChanges, Vector(SetBleed(album, spread.id, enabled = true)))
    }
    val spine = spineCases.traverse_ { case (result, status, code) =>
      val refs    = Refs()
      val routes  = buildApi(refs, coverEdit = CoverManager.Result.Failed, spineResult = result)
      val request = Request[IO](Method.PUT, Uri.unsafeFromString(s"$coverPath/spine-owner"))
        .withEntity(Json.obj("owner" -> Json.fromString("front")))
      for
        response     <- send(routes, request)
        spineChanges <- refs.spineChanges.get
      yield
        assertEquals(response, (status, Json.obj("code" -> Json.fromString(code))))
        assertEquals(spineChanges, Vector(SetSpineOwner(album, SpineOwner.Front)))
    }
    bleed >> spine

  test("should reject malformed or ambiguous composition settings before application work"):
    val refs   = Refs()
    val routes = buildApi(refs, coverEdit = CoverManager.Result.Failed)
    val cases  = Vector(
      (s"$spreadPath/bleed", "{}"),
      (s"$spreadPath/bleed", """{"enabled":"yes"}"""),
      (s"$spreadPath/bleed", """{"enabled":true,"other":1}"""),
      (s"$coverPath/spine-owner", "{}"),
      (s"$coverPath/spine-owner", """{"owner":"unknown"}"""),
      (s"$coverPath/spine-owner", """{"owner":null}"""),
      (s"$coverPath/spine-owner", """{"owner":"front","other":1}""")
    )
    val rejectInvalidSettings = cases.traverse_ { case (path, body) =>
      val request = Request[IO](Method.PUT, Uri.unsafeFromString(path))
        .withBodyStream(Stream.emits(body.getBytes(StandardCharsets.UTF_8)).covary[IO])
        .withContentType(`Content-Type`(MediaType.application.json))
      send(routes, request).map { case (status, _) => assertEquals(status, Status.BadRequest) }
    }
    for
      _            <- rejectInvalidSettings
      bleedChanges <- refs.bleedChanges.get
      spineChanges <- refs.spineChanges.get
    yield
      assertEquals(bleedChanges, Vector.empty)
      assertEquals(spineChanges, Vector.empty)

  Vector(
    CornerScenario(CaptionCorner.TopLeft, encoded = "top_left"),
    CornerScenario(CaptionCorner.TopRight, encoded = "top_right"),
    CornerScenario(CaptionCorner.BottomLeft, encoded = "bottom_left"),
    CornerScenario(CaptionCorner.BottomRight, encoded = "bottom_right")
  ).foreach { scenario =>
    val target         = SpreadPlacementId(placement.id.value)
    val savedPlacement = SpreadPlacement(target, slot.id, placement.photo, transform, scenario.corner)
    val savedSpread    = spread.copy(placements = Vector(savedPlacement))
    val result         = SpreadManager.PlacementResult.Saved(savedSpread)
    test(s"should deliver ${result.productPrefix} ${scenario.corner} through only the interior placement owner"):
      val refs         = Refs()
      val routes       = buildApi(refs, coverEdit = CoverManager.Result.Failed, spreadResult = result)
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
        response    <- send(routes, request)
        spreadEdits <- refs.spreadEdits.get
        coverEdits  <- refs.coverEdits.get
      yield
        assertEquals(response, (Status.Ok, expectedBody))
        assertEquals(spreadEdits, Vector(EditSpread(album, spread.id, SpreadManager.Edit.SetCaptionCorner(target, scenario.corner))))
        assertEquals(coverEdits, Vector.empty)
  }

  private def missingPlacement = CornerResultScenario(
    SpreadManager.PlacementResult.Rejected(SpreadManager.Failure.PlacementNotFound),
    Status.Conflict,
    code = "placement_not_found"
  )
  Vector(
    CornerResultScenario(SpreadManager.PlacementResult.AlbumNotFound, Status.NotFound, code = "album_not_found"),
    CornerResultScenario(SpreadManager.PlacementResult.SpreadNotFound, Status.NotFound, code = "spread_not_found"),
    CornerResultScenario(SpreadManager.PlacementResult.Failed, Status.InternalServerError, code = "service_failure"),
    missingPlacement
  ).foreach { scenario =>
    test(s"should deliver corner ${scenario.result} without retry"):
      val refs    = Refs()
      val routes  = buildApi(refs, coverEdit = CoverManager.Result.Failed, spreadResult = scenario.result)
      val target  = SpreadPlacementId(placement.id.value)
      val request = Request[IO](Method.PATCH, Uri.unsafeFromString(s = s"$spreadPath/placements/${target.value}"))
        .withEntity(b = Json.obj("captionCorner" -> Json.fromString("top_left")))

      for
        response    <- send(routes, request)
        spreadEdits <- refs.spreadEdits.get
      yield
        assertEquals(response, (scenario.status, Json.obj("code" -> Json.fromString(scenario.code))))
        assertEquals(spreadEdits, Vector(EditSpread(album, spread.id, SpreadManager.Edit.SetCaptionCorner(target, CaptionCorner.TopLeft))))
  }

  test("should reject malformed or ambiguous corners and keep Cover without caption corners"):
    val refs                = Refs()
    val routes              = buildApi(refs, coverEdit = CoverManager.Result.Failed)
    val middleCaptionCorner = InvalidCorner(
      Json.obj("captionCorner" -> Json.fromString("middle")),
      message = "DecodingFailure at .captionCorner: Select one of the four caption corners"
    )
    val nullCaptionCorner = InvalidCorner(
      Json.obj("captionCorner" -> Json.Null),
      message = "DecodingFailure at .captionCorner: Got value 'null' with wrong type, expecting string"
    )
    val numericCaptionCorner = InvalidCorner(
      Json.obj("captionCorner" -> Json.fromInt(1)),
      message = "DecodingFailure at .captionCorner: Got value '1' with wrong type, expecting string"
    )
    val ambiguousCaptionEdit = InvalidCorner(
      Json.obj("captionCorner" -> Json.fromString("top_left"), "transform" -> transformJson),
      message = "DecodingFailure at : Supply either slotId, transform or captionCorner"
    )
    val ambiguousCornerMove = InvalidCorner(
      Json.obj("captionCorner" -> Json.fromString("top_left"), "slotId" -> Json.fromString(slot.id.value.toString)),
      message = "DecodingFailure at : Supply either slotId, transform or captionCorner"
    )
    val invalidBodies = Vector(middleCaptionCorner, nullCaptionCorner, numericCaptionCorner, ambiguousCaptionEdit, ambiguousCornerMove)
    val checkPayloads = invalidBodies.traverse_ { scenario =>
      val request = Request[IO](Method.PATCH, Uri.unsafeFromString(s = s"$spreadPath/placements/${placement.id.value}")).withEntity(b = scenario.body)
      val expected = (Status.BadRequest, Json.obj("message" -> Json.fromString(scenario.message)))
      send(routes, request).map(response => assertEquals(response, expected))
    }
    val coverRequest = Request[IO](Method.PATCH, Uri.unsafeFromString(s = s"$coverPath/placements/${placement.id.value}"))
      .withEntity(b = Json.obj("captionCorner" -> Json.fromString("top_left")))
    val expectedCoverResponse = (Status.BadRequest, Json.obj("message" -> Json.fromString("DecodingFailure at : Supply either slotId or transform")))

    for
      _             <- checkPayloads
      coverResponse <- send(routes, coverRequest)
      spreadEdits   <- refs.spreadEdits.get
      coverEdits    <- refs.coverEdits.get
    yield
      assertEquals(coverResponse, expectedCoverResponse)
      assertEquals(spreadEdits, Vector.empty)
      assertEquals(coverEdits, Vector.empty)

  test("should expose either cover spine, both side associations and empty compositions and dispatch every edit"):
    val cases = Vector(
      (SpineOwner.Back, "back", Vector(placement, second), Json.arr(expectedPlacement, expectedSecond)),
      (SpineOwner.Front, "front", Vector(placement, second), Json.arr(expectedPlacement, expectedSecond)),
      (SpineOwner.Front, "front", Vector.empty[CoverPlacement], Json.arr())
    )

    cases.traverse_ { case (owner, encodedOwner, placements, encodedPlacements) =>
      val frontWidth = owner match
        case SpineOwner.Front => 1224
        case SpineOwner.Back  => 1176
      val backWidth    = 2400 - frontWidth
      val saved        = Composition(cover.copy(spineOwner = owner), placements = placements, dimensions = dimensions)
      val expectedBody = Json.obj(
        "frontSlotId" -> Json.fromString(cover.front.id.value.toString),
        "backSlotId"  -> Json.fromString(cover.back.id.value.toString),
        "spineOwner"  -> Json.fromString(encodedOwner),
        "pageCount"   -> Json.fromInt(0),
        "placements"  -> encodedPlacements,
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
      val routes     = buildApi(Refs(), coverEdit = CoverManager.Result.Saved(saved), coverRead = CoverManager.ReadResult.Found(saved))
      val checkEdits = editScenarios.traverse_ { scenario =>
        val refs    = Refs()
        val editing = buildApi(refs, coverEdit = CoverManager.Result.Saved(saved))
        val request = Request[IO](scenario.request.method, Uri.unsafeFromString(s = coverPath + scenario.request.suffix))
          .withEntity(b = scenario.request.body)
        val expectedCalls = Vector(EditCover(album, scenario.coverEdit))

        for
          response   <- send(editing, request)
          coverEdits <- refs.coverEdits.get
        yield
          assertEquals(response, (Status.Ok, expectedBody))
          assertEquals(coverEdits, expectedCalls)
      }

      for
        read <- send(routes, Request[IO](Method.GET, Uri.unsafeFromString(coverPath)))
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
      val value   = SpreadPlacement(SpreadPlacementId(placement.id.value), slot.id, placement.photo, transform, corner)
      val encoded = expectedPlacement.deepMerge(Json.obj("captionCorner" -> Json.fromString(encodedCorner)))
      (Vector(value), Json.arr(encoded))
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
      val routes = buildApi(
        Refs(),
        coverEdit = CoverManager.Result.Failed,
        spreadResult = SpreadManager.PlacementResult.Saved(saved),
        spreadRead = SpreadManager.PlacementReadResult.Found(saved)
      )
      val checkEdits = editScenarios.traverse_ { scenario =>
        val refs    = Refs()
        val editing = buildApi(
          refs,
          coverEdit = CoverManager.Result.Failed,
          spreadResult = SpreadManager.PlacementResult.Saved(saved)
        )
        val request = Request[IO](scenario.request.method, Uri.unsafeFromString(s = spreadPath + scenario.request.suffix))
          .withEntity(b = scenario.request.body)
        val expectedCalls = Vector(EditSpread(album, spread.id, scenario.spreadEdit))

        for
          response    <- send(editing, request)
          spreadEdits <- refs.spreadEdits.get
        yield
          assertEquals(response, (Status.Ok, expectedBody))
          assertEquals(spreadEdits, expectedCalls)
      }

      for
        read <- send(routes, Request[IO](Method.GET, Uri.unsafeFromString(spreadPath)))
        _    <- checkEdits
      yield assertEquals(read, (Status.Ok, expectedBody))
    }

  test("should translate every application rejection and missing or failed read into exact recovery responses"):
    val coverEdits = Vector(
      (CoverManager.Result.CoverNotFound, Status.NotFound, "cover_not_found"),
      (CoverManager.Result.Failed, Status.InternalServerError, "service_failure"),
      (CoverManager.Result.Rejected(CoverManager.Failure.PhotoNotInCollection), Status.Conflict, "photo_not_in_collection"),
      (CoverManager.Result.Rejected(CoverManager.Failure.PhotoAlreadyUsed), Status.Conflict, "photo_already_used"),
      (CoverManager.Result.Rejected(CoverManager.Failure.SlotNotFound), Status.Conflict, "slot_not_found"),
      (CoverManager.Result.Rejected(CoverManager.Failure.PlacementNotFound), Status.Conflict, "placement_not_found"),
      (CoverManager.Result.Rejected(CoverManager.Failure.InvalidTransform), Status.Conflict, "invalid_transform")
    )
    val spreadEdits = Vector(
      (SpreadManager.PlacementResult.AlbumNotFound, Status.NotFound, "album_not_found"),
      (SpreadManager.PlacementResult.SpreadNotFound, Status.NotFound, "spread_not_found"),
      (SpreadManager.PlacementResult.Failed, Status.InternalServerError, "service_failure"),
      (SpreadManager.PlacementResult.Rejected(SpreadManager.Failure.PhotoNotInCollection), Status.Conflict, "photo_not_in_collection"),
      (SpreadManager.PlacementResult.Rejected(SpreadManager.Failure.PhotoAlreadyUsed), Status.Conflict, "photo_already_used"),
      (SpreadManager.PlacementResult.Rejected(SpreadManager.Failure.SlotNotFound), Status.Conflict, "slot_not_found"),
      (SpreadManager.PlacementResult.Rejected(SpreadManager.Failure.PlacementNotFound), Status.Conflict, "placement_not_found"),
      (SpreadManager.PlacementResult.Rejected(SpreadManager.Failure.InvalidTransform), Status.Conflict, "invalid_transform")
    )
    val spreadReads = Vector(
      (SpreadManager.PlacementReadResult.AlbumNotFound, Status.NotFound, "album_not_found"),
      (SpreadManager.PlacementReadResult.SpreadNotFound, Status.NotFound, "spread_not_found"),
      (SpreadManager.PlacementReadResult.Failed, Status.InternalServerError, "service_failure")
    )
    val coverReads = Vector(
      (CoverManager.ReadResult.CoverNotFound, Status.NotFound, "cover_not_found"),
      (CoverManager.ReadResult.Failed, Status.InternalServerError, "service_failure")
    )
    val coverFailures = coverEdits.traverse_ { case (result, status, code) =>
      val routes   = buildApi(Refs(), coverEdit = result)
      val expected = (status, Json.obj("code" -> Json.fromString(code)))
      send(routes, Request[IO](Method.DELETE, Uri.unsafeFromString(s"$coverPath/placements/${placement.id.value}"))).map { actual =>
        assertEquals(actual, expected)
      }
    }
    val spreadFailures = spreadEdits.traverse_ { case (result, status, code) =>
      val routes   = buildApi(Refs(), coverEdit = CoverManager.Result.Failed, spreadResult = result)
      val expected = (status, Json.obj("code" -> Json.fromString(code)))
      send(routes, Request[IO](Method.DELETE, Uri.unsafeFromString(s"$spreadPath/placements/${placement.id.value}"))).map { actual =>
        assertEquals(actual, expected)
      }
    }
    val missingSpreads = spreadReads.traverse_ { case (result, status, code) =>
      val routes   = buildApi(Refs(), coverEdit = CoverManager.Result.Failed, spreadRead = result)
      val expected = (status, Json.obj("code" -> Json.fromString(code)))
      send(routes, Request[IO](Method.GET, Uri.unsafeFromString(spreadPath))).map(actual => assertEquals(actual, expected))
    }
    val missingCovers = coverReads.traverse_ { case (result, status, code) =>
      val routes   = buildApi(Refs(), coverEdit = CoverManager.Result.Failed, coverRead = result)
      val expected = (status, Json.obj("code" -> Json.fromString(code)))
      send(routes, Request[IO](Method.GET, Uri.unsafeFromString(coverPath))).map(actual => assertEquals(actual, expected))
    }

    coverFailures >> spreadFailures >> missingSpreads >> missingCovers

  test("should read album and chapter opening geometry from the individual spread resource"):
    val box      = SlotBox(x = 0.0, y = 0.0, width = 50.0, height = 100.0)
    val text     = SpreadSlot.Text(TextSpreadSlotId(new UUID(0L, 11L)), box)
    val photo    = SpreadSlot.Photo(PhotoSpreadSlotId(new UUID(0L, 12L)), box, bleed = Set.empty[SpreadEdge])
    val id       = SpreadId(new UUID(0L, 6L))
    val template = SpreadTemplateId(new UUID(0L, 7L))
    val cases    = Vector(
      (Spread.AlbumStart(id, template, Vector.empty[SpreadSlot.Photo], text, Vector.empty[SpreadPlacement]): Spread, "album_start", Vector("text")),
      (Spread.ChapterStart(id, template, Vector(photo), text, Vector.empty[SpreadPlacement]): Spread, "chapter_start", Vector("photo", "text"))
    )
    cases.traverse_ { case (spread, kind, slots) =>
      val routes =
        buildApi(Refs(), coverEdit = CoverManager.Result.Failed, spreadRead = SpreadManager.PlacementReadResult.Found(spread))
      send(routes, Request[IO](Method.GET, Uri.unsafeFromString(spreadPath))).map { case (status, body) =>
        assertEquals(status, Status.Ok)
        assertEquals(body.hcursor.get[String]("kind").toOption, kind.some)
        assertEquals(body.hcursor.get[String]("templateId").toOption, template.value.toString.some)
        assertEquals(body.hcursor.get[Vector[Json]]("slots").toOption.map(_.flatMap(_.hcursor.get[String]("kind").toOption)), slots.some)
      }
    }

  test("should reject removed operation envelopes and ambiguous placement field replacements"):
    val routes = buildApi(Refs(), coverEdit = CoverManager.Result.Failed)
    Vector(coverPath, spreadPath).traverse_ { path =>
      val creation = Json.obj(
        "operation" -> Json.fromString("place"),
        "slotId"    -> Json.fromString(cover.front.id.value.toString),
        "photoId"   -> Json.fromString(placement.photo.value.toString)
      )
      val ambiguous = Json.obj("slotId" -> Json.fromString(cover.front.id.value.toString), "transform" -> transformJson)
      val patch     = Request[IO](Method.PATCH, Uri.unsafeFromString(s"$path/placements/${placement.id.value}")).withEntity(ambiguous)

      for
        (creationStatus, _) <- send(routes, Request[IO](Method.POST, Uri.unsafeFromString(s"$path/placements")).withEntity(creation))
        (patchStatus, _)    <- send(routes, patch)
      yield
        assertEquals(creationStatus, Status.BadRequest)
        assertEquals(patchStatus, Status.BadRequest)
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
    val routes        = buildApi(refs, coverEdit = CoverManager.Result.Failed)
    val app           = PublicRoutes(routes).orNotFound
    val malformedBody = Stream.emits("{invalid json".getBytes(StandardCharsets.UTF_8)).covary[IO]
    val malformed     = Request[IO](Method.POST, Uri.unsafeFromString(s"$coverPath/placements")).withBodyStream(malformedBody)
      .putHeaders(`Content-Type`(MediaType.application.json))
    val decodedFailures = Vector(coverPath, spreadPath).flatTraverse: path =>
      requests.traverse { request =>
        sendAuthenticated(app, Request[IO](request.method, Uri.unsafeFromString(s = path + request.suffix)).withEntity(b = request.body))
      }

    for
      failures    <- decodedFailures
      syntax      <- sendAuthenticated(app, malformed)
      spreadEdits <- refs.spreadEdits.get
      coverEdits  <- refs.coverEdits.get
    yield
      val responses = failures :+ syntax
      val feedback  = responses.map { case (status, body) => (status, hasFeedback(body)) }
      assertEquals(feedback, Vector.fill(responses.size)((Status.BadRequest, true)))
      assertEquals(spreadEdits, Vector.empty)
      assertEquals(coverEdits, Vector.empty)

  test("should exclude noncanonical path identities without calling application services"):
    val refs              = Refs()
    val invalidIdentities = Vector("0-0-0-0-1", "AAAAAAAA-AAAA-4AAA-AAAA-AAAAAAAAAAAA")
    val paths             = invalidIdentities.flatMap: id =>
      Vector(
        s"/api/albums/$id/cover/placements",
        s"/api/albums/$id/spreads/${new UUID(0L, 6L)}/placements",
        s"/api/albums/${album.value}/spreads/$id/placements"
      )
    val routes      = buildApi(refs, coverEdit = CoverManager.Result.Failed)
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
      statuses    <- requests.traverse(request => mount(routes).run(request).map(_.status))
      spreadEdits <- refs.spreadEdits.get
      coverEdits  <- refs.coverEdits.get
    yield
      assertEquals(statuses, Vector.fill(n = requests.size)(Status.NotFound))
      assertEquals(spreadEdits, Vector.empty)
      assertEquals(coverEdits, Vector.empty)

  test("should dispatch domain-valid zoom outside the editing range to the application's rejection owner"):
    val refs    = Refs()
    val outside = transform.copy(zoom = 6.0)
    val request = Json.obj(
      "transform" -> transformJson.mapObject(_.add("zoom", Json.fromInt(6)))
    )
    val expected = (Status.Conflict, Json.obj("code" -> Json.fromString("invalid_transform")))
    val routes   = buildApi(
      refs,
      coverEdit = CoverManager.Result.Rejected(CoverManager.Failure.InvalidTransform),
      spreadResult = SpreadManager.PlacementResult.Rejected(SpreadManager.Failure.InvalidTransform)
    )

    val coverRequest  = Request[IO](Method.PATCH, Uri.unsafeFromString(s"$coverPath/placements/${placement.id.value}")).withEntity(request)
    val spreadRequest = Request[IO](Method.PATCH, Uri.unsafeFromString(s"$spreadPath/placements/${placement.id.value}")).withEntity(request)

    for
      coverResponse  <- send(routes, coverRequest)
      spreadResponse <- send(routes, spreadRequest)
      coverEdits     <- refs.coverEdits.get
      spreadEdits    <- refs.spreadEdits.get
    yield
      assertEquals(coverResponse, expected)
      assertEquals(spreadResponse, expected)
      assertEquals(coverEdits, Vector(EditCover(album, CoverManager.Edit.Adjust(placement.id, outside))))
      val expectedSpreadCalls =
        Vector(EditSpread(album, spread.id, SpreadManager.Edit.Adjust(SpreadPlacementId(placement.id.value), outside)))
      assertEquals(spreadEdits, expectedSpreadCalls)

  final private case class CornerScenario(corner: CaptionCorner, encoded: String)
  final private case class PlacementRequest(method: Method, suffix: String, body: Json)
  final private case class EditScenario(request: PlacementRequest, coverEdit: CoverManager.Edit, spreadEdit: SpreadManager.Edit)
  final private case class InvalidCorner(body: Json, message: String)
  final private case class CornerResultScenario(result: SpreadManager.PlacementResult, status: Status, code: String)
  final private case class EditSpread(album: AlbumId, spread: SpreadId, edit: SpreadManager.Edit)
  final private case class EditCover(album: AlbumId, edit: CoverManager.Edit)
  final private case class SetBleed(album: AlbumId, spread: SpreadId, enabled: Boolean)
  final private case class SetSpineOwner(album: AlbumId, owner: SpineOwner)
  private def send(routes: Routes[IO], request: Request[IO]) =
    sendAuthenticated(mount(routes), request)

  private def sendAuthenticated(app: HttpApp[IO], request: Request[IO]) =
    val authenticated = request.putHeaders(
      "X-Editor-Session"    -> connection.session.value.toString,
      "X-Editor-Tab"        -> connection.tab.value.toString,
      "X-Editor-Generation" -> connection.generation.value.toString,
      "X-Editor-Grant"      -> grant.value.toString
    )
    for
      response <- app.run(authenticated)
      body     <- response.as[Json]
    yield (response.status, body)

  private def hasFeedback(body: Json) =
    body.asObject.exists(_.keys.toSet === Set("message")) && body.hcursor.get[String]("message").toOption.exists(_.nonEmpty)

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
    val spreadEdits: Ref[IO, Vector[EditSpread]]     = Ref.unsafe(Vector.empty)
    val coverEdits: Ref[IO, Vector[EditCover]]       = Ref.unsafe(Vector.empty)
    val bleedChanges: Ref[IO, Vector[SetBleed]]      = Ref.unsafe(Vector.empty)
    val spineChanges: Ref[IO, Vector[SetSpineOwner]] = Ref.unsafe(Vector.empty)

  private def buildApi(
      refs: Refs,
      coverEdit: CoverManager.Result,
      spreadResult: SpreadManager.PlacementResult = SpreadManager.PlacementResult.SpreadNotFound,
      coverRead: CoverManager.ReadResult = CoverManager.ReadResult.Found(composition),
      spreadRead: SpreadManager.PlacementReadResult = SpreadManager.PlacementReadResult.SpreadNotFound,
      bleedResult: SpreadManager.SetBleedResult = SpreadManager.SetBleedResult.Failed,
      spineResult: CoverManager.SetSpineOwnerResult = CoverManager.SetSpineOwnerResult.Failed
  ) =
    val covers = new CoverManager[IO]:
      override def setSpineOwner(album: AlbumId, owner: SpineOwner): IO[CoverManager.SetSpineOwnerResult] =
        refs.spineChanges.update(_ :+ SetSpineOwner(album, owner)).as(spineResult)
      override def read(id: AlbumId): IO[CoverManager.ReadResult] =
        (if id.value === album.value then coverRead else CoverManager.ReadResult.CoverNotFound).pure[IO]
      override def edit(id: AlbumId, request: CoverManager.Edit): IO[CoverManager.Result] =
        refs.coverEdits.update(_ :+ EditCover(id, request)).as(coverEdit)
    val spreads = new SpreadManager[IO]:
      override def setBleed(album: AlbumId, spread: SpreadId, enabled: Boolean): IO[SpreadManager.SetBleedResult] =
        refs.bleedChanges.update(_ :+ SetBleed(album, spread, enabled)).as(bleedResult)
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
          confirmPlacements: Boolean
      ): IO[SpreadManager.ChangeTemplateResult] =
        new AssertionError("Unexpected structural template change").raiseError[IO, SpreadManager.ChangeTemplateResult]
      override def delete(
          album: AlbumId,
          spread: SpreadId,
          confirmPlacements: Boolean
      ): IO[SpreadManager.DeleteResult] =
        new AssertionError("Unexpected structural delete").raiseError[IO, SpreadManager.DeleteResult]
      override def readPlacements(id: AlbumId, target: SpreadId): IO[SpreadManager.PlacementReadResult] =
        val response = if id.value === album.value && target.value === spread.id.value then spreadRead
        else SpreadManager.PlacementReadResult.SpreadNotFound
        response.pure[IO]
      override def editPlacements(
          id: AlbumId,
          spread: SpreadId,
          request: SpreadManager.Edit
      ): IO[SpreadManager.PlacementResult] =
        refs.spreadEdits.update(_ :+ EditSpread(id, spread, request)).as(spreadResult)
    PhotoPlacementApi.make(spreads, covers)
