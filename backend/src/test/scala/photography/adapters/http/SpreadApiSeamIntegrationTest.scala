package photography.adapters.http

import cats.data.NonEmptyList
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.typelevel.ci.CIString
import photography.domain.album.{AlbumId, ChapterId, PhotoId}
import photography.domain.editing.*
import photography.domain.layout.*
import photography.usecases.editing.EditingGuard
import photography.usecases.spread.ChapterComposer.{AddResult, ReplacementResult}
import photography.usecases.spread.{ChapterComposer, SpreadEditor}

import java.util.UUID

final class SpreadApiSeamIntegrationTest extends CatsEffectSuite:
  private val album      = AlbumId(new UUID(0L, 1L))
  private val spreadId   = SpreadId(new UUID(0L, 2L))
  private val templateId = SpreadTemplateId(new UUID(0L, 3L))
  private val slot       = SpreadSlot.Photo(
    PhotoSpreadSlotId(new UUID(0L, 4L)),
    SlotBox(x = 0.0, y = 0.0, width = 50.0, height = 100.0),
    bleed = Set(SpreadEdge.Left)
  )
  private val photo     = PhotoId(new UUID(0L, 5L))
  private val placement = SpreadPlacement(
    SpreadPlacementId(new UUID(0L, 6L)),
    slot.id,
    photo,
    PhotoTransform(Shift(1.0, 2.0), mirrored = false, zoom = 1.5),
    CaptionCorner.BottomRight
  )
  private val spread      = Spread.PhotosOnly(spreadId, templateId, NonEmptyList.one(slot), placements = Vector(placement))
  private val editable    = SpreadEditor.Editable(spread, bleedAvailable = true)
  private val path        = s"/api/albums/${album.value}/spreads/${spreadId.value}"
  private val connection  = EditorConnection(SessionId(new UUID(0L, 10L)), TabId(new UUID(0L, 11L)), ConnectionGeneration(new UUID(0L, 12L)))
  private val grant       = GrantId(new UUID(0L, 13L))
  private val credentials = Headers(
    Header.Raw(CIString("X-Editor-Session"), connection.session.value.toString),
    Header.Raw(CIString("X-Editor-Tab"), connection.tab.value.toString),
    Header.Raw(CIString("X-Editor-Generation"), connection.generation.value.toString),
    Header.Raw(CIString("X-Editor-Grant"), grant.value.toString)
  )

  test("should expose saved bleed as a boolean and acknowledge bleed updates"):
    val refs   = Refs()
    val routes = buildApi(refs)
    val read   = Request[IO](Method.GET, Uri.unsafeFromString(path))
    val update = Request[IO](Method.PUT, Uri.unsafeFromString(s"$path/bleed"), headers = credentials)
      .withEntity(Json.obj("enabled" -> Json.True))

    for
      readResponse   <- mount(routes).run(read)
      readBody       <- readResponse.as[Json]
      updateResponse <- mount(routes).run(update)
      updateBody     <- updateResponse.as[Json]
      changes        <- refs.bleedChanges.get
    yield
      assertEquals(readResponse.status, Status.Ok)
      assertEquals(updateResponse.status, Status.Ok)
      Vector(readBody, updateBody).foreach: body =>
        assertEquals(body.hcursor.get[Boolean]("bleedEnabled").toOption, true.some)
        assertEquals(body.hcursor.get[Boolean]("bleedAvailable").toOption, true.some)
        assert(body.hcursor.get[Json]("bleedState").isLeft)
        assertEquals(body.hcursor.downField("slots").downArray.get[Vector[String]]("bleed").toOption, Vector("left").some)
      assertEquals(changes, Vector(BleedChange(album, spreadId, enabled = true)))

  test("should change templates and delete spreads through their owning use cases"):
    val refs            = Refs()
    val routes          = buildApi(refs)
    val templatePath    = s"$path/template?confirmPlacements=false"
    val deletePath      = s"$path?confirmPlacements=true"
    val templateRequest =
      Request[IO](Method.PUT, Uri.unsafeFromString(templatePath), headers = credentials)
        .withEntity(Json.obj("templateId" -> Json.fromString(templateId.value.toString)))
    val deleteRequest    = Request[IO](Method.DELETE, Uri.unsafeFromString(deletePath), headers = credentials)
    val expectedTemplate = Json.obj(
      "id"         -> Json.fromString(spreadId.value.toString),
      "templateId" -> Json.fromString(templateId.value.toString)
    )

    for
      templateResponse <- mount(routes).run(templateRequest)
      templateBody     <- templateResponse.as[Json]
      deleteResponse   <- mount(routes).run(deleteRequest)
      changes          <- refs.templateChanges.get
      deletions        <- refs.deletions.get
    yield
      assertEquals(templateResponse.status, Status.Ok)
      assertEquals(templateBody, expectedTemplate)
      assertEquals(deleteResponse.status, Status.NoContent)
      assertEquals(changes, Vector(TemplateChange(album, spreadId, templateId, confirmPlacements = false)))
      assertEquals(deletions, Vector(Deletion(album, spreadId, confirmPlacements = true)))

  test("should dispatch place, remove, move, transform and caption-corner edits"):
    val refs          = Refs()
    val routes        = buildApi(refs)
    val placementPath = s"$path/placements/${placement.id.value}"
    val transformJson = Json.obj(
      "x"        -> Json.fromInt(1),
      "y"        -> Json.fromInt(2),
      "zoom"     -> Json.fromDoubleOrNull(1.5),
      "mirrored" -> Json.False
    )
    val placeBody    = Json.obj("slotId" -> Json.fromString(slot.id.value.toString), "photoId" -> Json.fromString(photo.value.toString))
    val moveBody     = Json.obj("slotId" -> Json.fromString(slot.id.value.toString))
    val adjustBody   = Json.obj("transform" -> transformJson)
    val cornerBody   = Json.obj("captionCorner" -> Json.fromString("top_left"))
    val otherCorners = Vector(
      "top_right"    -> CaptionCorner.TopRight,
      "bottom_left"  -> CaptionCorner.BottomLeft,
      "bottom_right" -> CaptionCorner.BottomRight
    )
    val place    = buildRequest(Method.POST, s"$path/placements", placeBody.some)
    val remove   = buildRequest(Method.DELETE, placementPath)
    val move     = buildRequest(Method.PATCH, placementPath, moveBody.some)
    val adjust   = buildRequest(Method.PATCH, placementPath, adjustBody.some)
    val corner   = buildRequest(Method.PATCH, placementPath, cornerBody.some)
    val requests = Vector(place, remove, move, adjust, corner) ++ otherCorners.map { case (name, _) =>
      buildRequest(Method.PATCH, placementPath, Json.obj("captionCorner" -> Json.fromString(name)).some)
    }
    val expected = Vector(
      SpreadEditor.Edit.Place(slot.id, photo),
      SpreadEditor.Edit.Remove(placement.id),
      SpreadEditor.Edit.Move(placement.id, slot.id),
      SpreadEditor.Edit.Adjust(placement.id, PhotoTransform(Shift(1.0, 2.0), mirrored = false, zoom = 1.5)),
      SpreadEditor.Edit.SetCaptionCorner(placement.id, CaptionCorner.TopLeft)
    ) ++ otherCorners.map { case (_, corner) => SpreadEditor.Edit.SetCaptionCorner(placement.id, corner) }

    for
      responses <- requests.traverse(send(routes, _))
      edits     <- refs.placementEdits.get
    yield
      assertEquals(responses.map { case (status, _) => status }, Vector.fill(requests.size)(Status.Ok))
      assertEquals(edits, expected.map(PlacementChange(album, spreadId, _)))

  test("should encode each spread context, saved bleed direction and caption corner"):
    val albumStart = Spread.AlbumStart(
      spreadId,
      templateId,
      Vector(slot),
      SpreadSlot.Text(TextSpreadSlotId(new UUID(0L, 7L)), slot.box),
      Vector(placement)
    )
    val chapterStart = Spread.ChapterStart(
      spreadId,
      templateId,
      Vector(slot),
      SpreadSlot.Text(TextSpreadSlotId(new UUID(0L, 8L)), slot.box),
      Vector(placement)
    )
    val contexts = Vector(
      albumStart   -> "album_start",
      chapterStart -> "chapter_start",
      spread       -> "photos_only"
    )
    val edges = Vector(
      SpreadEdge.Top    -> "top",
      SpreadEdge.Bottom -> "bottom",
      SpreadEdge.Left   -> "left",
      SpreadEdge.Right  -> "right"
    )
    val corners = Vector(
      CaptionCorner.TopLeft     -> "top_left",
      CaptionCorner.TopRight    -> "top_right",
      CaptionCorner.BottomLeft  -> "bottom_left",
      CaptionCorner.BottomRight -> "bottom_right"
    )
    val contextsAndKinds = contexts.traverse_ { case (saved, expectedKind) =>
      val result = SpreadEditor.Result.Current(SpreadEditor.Editable(saved, bleedAvailable = true))
      send(buildApi(Refs(), SpreadReplies(read = result)), Request[IO](Method.GET, Uri.unsafeFromString(path))).map { case (status, maybeBody) =>
        assertEquals(status, Status.Ok)
        assertEquals(maybeBody.flatMap(_.hcursor.get[String]("kind").toOption), expectedKind.some)
      }
    }
    val directions = edges.traverse_ { case (edge, expectedEdge) =>
      val savedSlot = slot.copy(bleed = Set(edge))
      val saved     = spread.copy(photoSlots = NonEmptyList.one(savedSlot))
      val result    = SpreadEditor.Result.Current(SpreadEditor.Editable(saved, bleedAvailable = true))
      send(buildApi(Refs(), SpreadReplies(read = result)), Request[IO](Method.GET, Uri.unsafeFromString(path))).map { case (_, maybeBody) =>
        val maybeSavedEdges = maybeBody.flatMap(_.hcursor.downField("slots").downArray.get[Vector[String]]("bleed").toOption)
        assertEquals(maybeSavedEdges, Vector(expectedEdge).some)
      }
    }
    val captionCorners = corners.traverse_ { case (corner, expectedCorner) =>
      val saved  = spread.copy(placements = Vector(placement.copy(captionCorner = corner)))
      val result = SpreadEditor.Result.Current(SpreadEditor.Editable(saved, bleedAvailable = true))
      send(buildApi(Refs(), SpreadReplies(read = result)), Request[IO](Method.GET, Uri.unsafeFromString(path))).map { case (_, maybeBody) =>
        val maybeSavedCorner = maybeBody.flatMap(_.hcursor.downField("placements").downArray.get[String]("captionCorner").toOption)
        assertEquals(maybeSavedCorner, expectedCorner.some)
      }
    }
    val clearBleed      = spread.copy(photoSlots = NonEmptyList.one(slot.copy(bleed = Set.empty[SpreadEdge])))
    val clearResult     = SpreadEditor.Result.Current(SpreadEditor.Editable(clearBleed, bleedAvailable = false))
    val invalidBox      = slot.copy(box = SlotBox(x = 0.0, y = 0.0, width = 0.1, height = 100.0))
    val invalidSpread   = spread.copy(photoSlots = NonEmptyList.one(invalidBox))
    val invalidResult   = SpreadEditor.Result.Current(SpreadEditor.Editable(invalidSpread, bleedAvailable = false))
    val cleared         = send(buildApi(Refs(), SpreadReplies(read = clearResult)), Request[IO](Method.GET, Uri.unsafeFromString(path)))
    val invalidGeometry = send(buildApi(Refs(), SpreadReplies(read = invalidResult)), Request[IO](Method.GET, Uri.unsafeFromString(path)))

    for
      _             <- contextsAndKinds
      _             <- directions
      _             <- captionCorners
      clearedResult <- cleared
      invalidResult <- invalidGeometry
    yield
      assertEquals(clearedResult._2.flatMap(_.hcursor.get[Boolean]("bleedEnabled").toOption), false.some)
      assertEquals(invalidResult._1, Status.InternalServerError)

  test("should map spread-edit results and rejections"):
    final case class Expected(result: SpreadEditor.Result, status: Status, body: Json)

    val occupiedBody         = Json.obj("code" -> Json.fromString("spread_occupied"), "placements" -> Json.fromInt(2))
    val contextMismatchBody  = Json.obj("message" -> Json.fromString("Choose a layout for this spread's context"))
    val unknownTemplateBody  = Json.obj("message" -> Json.fromString("Choose a layout from the catalog"))
    val bleedUnavailableBody =
      Json.obj("code" -> Json.fromString("bleed_unavailable"), "message" -> Json.fromString("This spread has no eligible outer photo slots."))
    val photoNotInCollectionBody = Json.obj("code" -> Json.fromString("photo_not_in_collection"))
    val photoAlreadyUsedBody     = Json.obj("code" -> Json.fromString("photo_already_used"))
    val slotNotFoundBody         = Json.obj("code" -> Json.fromString("slot_not_found"))
    val placementNotFoundBody    = Json.obj("code" -> Json.fromString("placement_not_found"))
    val invalidTransformBody     = Json.obj("code" -> Json.fromString("invalid_transform"))
    val albumNotFoundBody        = Json.obj("code" -> Json.fromString("album_not_found"))
    val spreadNotFoundBody       = Json.obj("code" -> Json.fromString("spread_not_found"))
    val serviceFailureBody       = Json.obj("code" -> Json.fromString("service_failure"))
    val cases                    = Vector(
      Expected(SpreadEditor.Result.Occupied(2), Status.Conflict, occupiedBody),
      Expected(SpreadEditor.Result.Rejected(SpreadEditor.Rejection.ContextMismatch), Status.BadRequest, contextMismatchBody),
      Expected(SpreadEditor.Result.Rejected(SpreadEditor.Rejection.UnknownTemplate), Status.BadRequest, unknownTemplateBody),
      Expected(SpreadEditor.Result.Rejected(SpreadEditor.Rejection.BleedUnavailable), Status.Conflict, bleedUnavailableBody),
      Expected(SpreadEditor.Result.Rejected(SpreadEditor.Rejection.PhotoNotInCollection), Status.Conflict, photoNotInCollectionBody),
      Expected(SpreadEditor.Result.Rejected(SpreadEditor.Rejection.PhotoAlreadyUsed), Status.Conflict, photoAlreadyUsedBody),
      Expected(SpreadEditor.Result.Rejected(SpreadEditor.Rejection.SlotNotFound), Status.Conflict, slotNotFoundBody),
      Expected(SpreadEditor.Result.Rejected(SpreadEditor.Rejection.PlacementNotFound), Status.Conflict, placementNotFoundBody),
      Expected(SpreadEditor.Result.Rejected(SpreadEditor.Rejection.InvalidTransform), Status.Conflict, invalidTransformBody),
      Expected(SpreadEditor.Result.AlbumNotFound, Status.NotFound, albumNotFoundBody),
      Expected(SpreadEditor.Result.SpreadNotFound, Status.NotFound, spreadNotFoundBody),
      Expected(SpreadEditor.Result.Failed, Status.InternalServerError, serviceFailureBody)
    )
    val placeBody = Json.obj("slotId" -> Json.fromString(slot.id.value.toString), "photoId" -> Json.fromString(photo.value.toString))
    val request   = buildRequest(Method.POST, s"$path/placements", placeBody.some)

    cases.traverse_ { case Expected(result, expectedStatus, expectedBody) =>
      send(buildApi(Refs(), SpreadReplies(edit = result)), request).map { response =>
        assertEquals(response, expectedStatus -> expectedBody.some)
      }
    }

  test("should map spread-read, bleed and deletion failures"):
    val readCases = Vector(
      (SpreadEditor.Result.AlbumNotFound, Status.NotFound, "album_not_found"),
      (SpreadEditor.Result.SpreadNotFound, Status.NotFound, "spread_not_found"),
      (SpreadEditor.Result.Failed, Status.InternalServerError, "service_failure")
    )
    val bleedCases = Vector(
      (SpreadEditor.Result.Rejected(SpreadEditor.Rejection.BleedUnavailable), Status.Conflict, "bleed_unavailable"),
      (SpreadEditor.Result.AlbumNotFound, Status.NotFound, "album_not_found"),
      (SpreadEditor.Result.SpreadNotFound, Status.NotFound, "spread_not_found"),
      (SpreadEditor.Result.Failed, Status.InternalServerError, "service_failure")
    )
    val occupiedDelete = Json.obj("code" -> Json.fromString("spread_occupied"), "placements" -> Json.fromInt(3))
    val deleteCases    = Vector(
      (ChapterComposer.DeleteResult.Occupied(3), Status.Conflict, occupiedDelete),
      (ChapterComposer.DeleteResult.RejectedOpening, Status.BadRequest, Json.obj("message" -> Json.fromString("Openings cannot be deleted"))),
      (ChapterComposer.DeleteResult.AlbumNotFound, Status.NotFound, Json.obj("code" -> Json.fromString("album_not_found"))),
      (ChapterComposer.DeleteResult.SpreadNotFound, Status.NotFound, Json.obj("code" -> Json.fromString("spread_not_found"))),
      (ChapterComposer.DeleteResult.Failed, Status.InternalServerError, Json.obj("code" -> Json.fromString("service_failure")))
    )
    val reads = readCases.traverse_ { case (result, expectedStatus, code) =>
      send(buildApi(Refs(), SpreadReplies(read = result)), Request[IO](Method.GET, Uri.unsafeFromString(path))).map { case (status, maybeBody) =>
        assertEquals(status, expectedStatus)
        assertEquals(maybeBody.flatMap(_.hcursor.get[String]("code").toOption), code.some)
      }
    }
    val bleed = bleedCases.traverse_ { case (result, expectedStatus, code) =>
      val request = buildRequest(Method.PUT, s"$path/bleed", Json.obj("enabled" -> Json.True).some)
      send(buildApi(Refs(), SpreadReplies(bleed = result)), request).map { case (status, maybeBody) =>
        assertEquals(status, expectedStatus)
        assertEquals(maybeBody.flatMap(_.hcursor.get[String]("code").toOption), code.some)
      }
    }
    val deletions = deleteCases.traverse_ { case (result, expectedStatus, expectedBody) =>
      val request          = Request[IO](Method.DELETE, Uri.unsafeFromString(path), headers = credentials)
      val expectedResponse = expectedStatus -> expectedBody.some
      send(buildApi(Refs(), SpreadReplies(delete = result)), request).map(actual => assertEquals(actual, expectedResponse))
    }

    reads >> bleed >> deletions

  test("should reject invalid confirmation and template requests before invoking use cases"):
    val refs         = Refs()
    val routes       = buildApi(refs)
    val templateBody = Json.obj("templateId" -> Json.fromString(templateId.value.toString))
    val badTemplate  = Json.obj("templateId" -> Json.fromString("bad-id"))
    val invalid      = Vector(
      buildRequest(Method.DELETE, s"$path?confirmPlacements=yes"),
      buildRequest(Method.PUT, s"$path/template?confirmPlacements=yes", templateBody.some),
      buildRequest(Method.PUT, s"$path/template", badTemplate.some)
    )

    for
      responses <- invalid.traverse(send(routes, _))
      changes   <- refs.templateChanges.get
      deletions <- refs.deletions.get
    yield
      assertEquals(responses.map { case (status, _) => status }, Vector.fill(invalid.size)(Status.BadRequest))
      assertEquals(changes, Vector.empty)
      assertEquals(deletions, Vector.empty)

  test("should reject invalid bleed and placement payloads before invoking the editor"):
    val refs          = Refs()
    val routes        = buildApi(refs)
    val placementPath = s"$path/placements/${placement.id.value}"
    val invalidPlace  = Json.obj()
    val noncanonical  = Json.obj("slotId" -> Json.fromString("invalid"), "photoId" -> Json.fromString(photo.value.toString))
    val ambiguous     = Json.obj("slotId" -> Json.fromString(slot.id.value.toString), "transform" -> Json.obj())
    val invalidCorner = Json.obj("captionCorner" -> Json.fromString("middle"))
    val invalidBleed  = Json.obj("enabled" -> Json.fromString("yes"))
    val requests      = Vector(
      buildRequest(Method.POST, s"$path/placements", invalidPlace.some),
      buildRequest(Method.POST, s"$path/placements", noncanonical.some),
      buildRequest(Method.PATCH, placementPath, ambiguous.some),
      buildRequest(Method.PATCH, placementPath, invalidCorner.some),
      buildRequest(Method.PUT, s"$path/bleed", Json.obj().some),
      buildRequest(Method.PUT, s"$path/bleed", invalidBleed.some),
      buildRequest(Method.PUT, s"$path/bleed", Json.obj("enabled" -> Json.True, "extra" -> Json.True).some)
    )
    val expectedMessages = Vector(
      "Supply slotId and photoId",
      "IDs must be canonical UUIDs",
      "Supply either slotId, transform or captionCorner",
      "Select one of the four caption corners",
      "Supply only enabled",
      "Got value '\"yes\"' with wrong type, expecting 'true' or 'false'",
      "Supply only enabled"
    )

    for
      responses <- requests.traverse(send(routes, _))
      edits     <- refs.placementEdits.get
      changes   <- refs.bleedChanges.get
    yield
      val actualMessages = responses.map { case (_, maybeBody) => maybeBody.flatMap(_.hcursor.get[String]("message").toOption) }
      assertEquals(responses.map { case (status, _) => status }, Vector.fill(requests.size)(Status.BadRequest))
      assertEquals(actualMessages, expectedMessages.map(_.some))
      assertEquals(edits, Vector.empty[PlacementChange])
      assertEquals(changes, Vector.empty[BleedChange])

  final private case class BleedChange(album: AlbumId, spread: SpreadId, enabled: Boolean)
  final private case class TemplateChange(album: AlbumId, spread: SpreadId, template: SpreadTemplateId, confirmPlacements: Boolean)
  final private case class Deletion(album: AlbumId, spread: SpreadId, confirmPlacements: Boolean)
  final private case class PlacementChange(album: AlbumId, spread: SpreadId, edit: SpreadEditor.Edit)
  final private case class Refs():
    val bleedChanges: Ref[IO, Vector[BleedChange]]       = Ref.unsafe(Vector.empty)
    val templateChanges: Ref[IO, Vector[TemplateChange]] = Ref.unsafe(Vector.empty)
    val deletions: Ref[IO, Vector[Deletion]]             = Ref.unsafe(Vector.empty)
    val placementEdits: Ref[IO, Vector[PlacementChange]] = Ref.unsafe(Vector.empty)

  final private case class SpreadReplies(
      read: SpreadEditor.Result = SpreadEditor.Result.Current(editable),
      edit: SpreadEditor.Result = SpreadEditor.Result.Current(editable),
      template: SpreadEditor.Result = SpreadEditor.Result.Current(editable),
      bleed: SpreadEditor.Result = SpreadEditor.Result.Current(editable),
      delete: ChapterComposer.DeleteResult = ChapterComposer.DeleteResult.Deleted
  )

  private def buildApi(refs: Refs, replies: SpreadReplies = SpreadReplies()) =
    val composer = new ChapterComposer[IO]:
      override def replaceChapterOrder(
          album: AlbumId,
          chapter: ChapterId,
          expected: NonEmptyList[SpreadId],
          order: NonEmptyList[SpreadId]
      ): IO[ReplacementResult] =
        new AssertionError("Unexpected chapter order replacement").raiseError[IO, ReplacementResult]
      override def add(album: AlbumId, chapter: ChapterId, after: SpreadId): IO[AddResult] =
        new AssertionError("Unexpected spread addition").raiseError[IO, AddResult]
      override def delete(album: AlbumId, spread: SpreadId, confirmPlacements: Boolean): IO[ChapterComposer.DeleteResult] =
        refs.deletions.update(_ :+ Deletion(album, spread, confirmPlacements)).as(replies.delete)
    val editor = new SpreadEditor[IO]:
      override def changeTemplate(album: AlbumId, spread: SpreadId, template: SpreadTemplateId, confirmPlacements: Boolean): IO[SpreadEditor.Result] =
        refs.templateChanges.update(_ :+ TemplateChange(album, spread, template, confirmPlacements)).as(replies.template)
      override def readPlacements(album: AlbumId, spread: SpreadId): IO[SpreadEditor.Result] =
        replies.read.pure[IO]
      override def editPlacements(album: AlbumId, spread: SpreadId, request: SpreadEditor.Edit): IO[SpreadEditor.Result] =
        refs.placementEdits.update(_ :+ PlacementChange(album, spread, request)).as(replies.edit)
      override def setBleed(album: AlbumId, spread: SpreadId, enabled: Boolean): IO[SpreadEditor.Result] =
        refs.bleedChanges.update(_ :+ BleedChange(album, spread, enabled)).as(replies.bleed)
    SpreadApi.make(composer, editor)

  private def send(routes: Routes[IO], request: Request[IO]) =
    mount(routes).run(request).flatMap: response =>
      response.bodyText.compile.string.map(text => response.status -> io.circe.jawn.parse(text).toOption)

  private def buildRequest(method: Method, path: String, maybeBody: Option[Json] = None) =
    val request = Request[IO](method, Uri.unsafeFromString(path), headers = credentials)
    maybeBody.fold(request)(request.withEntity(_))

  private def mount(routes: Routes[IO]) =
    val guard = new EditingGuard[IO]:
      override def runAuthorized[A](
          editor: EditorConnection,
          protection: EditingGuard.Protection,
          maybeGrant: Option[GrantId]
      )(write: IO[A]): IO[EditingGuard.Result[A]] =
        write.map(EditingGuard.Result.Completed(_))
    Routes.make(guard)(routes).orNotFound
