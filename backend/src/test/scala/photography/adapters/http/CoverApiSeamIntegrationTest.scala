package photography.adapters.http

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import io.circe.Json
import io.circe.jawn.parse
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.typelevel.ci.CIString
import photography.domain.album.{AlbumId, PhotoId}
import photography.domain.editing.*
import photography.domain.layout.*
import photography.usecases.cover.CoverManager
import photography.usecases.cover.CoverManager.Composition
import photography.usecases.editing.EditingGuard

import java.util.UUID

final class CoverApiSeamIntegrationTest extends CatsEffectSuite:
  private val album = AlbumId(new UUID(0L, 1L))
  private val cover = Cover(
    album,
    SpineOwner.Back,
    CoverSlot(CoverSlotId(new UUID(0L, 2L))),
    CoverSlot(CoverSlotId(new UUID(0L, 3L)))
  )
  private val specification = CoverSpecification.from(pageLimit = 30, width = 10000, height = 3000, spine = 200).fold(fail(_), identity)
  private val dimensions    = CoverDimensions.from(specification, spreads = 0)
  private val transform     = PhotoTransform(Shift(x = 12.5, y = -7.25), mirrored = true, zoom = 3.0)
  private val placement     = CoverPlacement(CoverPlacementId(new UUID(0L, 4L)), cover.front.id, PhotoId(new UUID(0L, 5L)), transform)
  private val composition   = Composition(cover, placements = Vector(placement), dimensions = dimensions)
  private val path          = s"/api/albums/${album.value}/cover"
  private val connection    = EditorConnection(SessionId(new UUID(0L, 10L)), TabId(new UUID(0L, 11L)), ConnectionGeneration(new UUID(0L, 12L)))
  private val grant         = GrantId(new UUID(0L, 13L))
  private val credentials   = Headers(
    Header.Raw(CIString("X-Editor-Session"), connection.session.value.toString),
    Header.Raw(CIString("X-Editor-Tab"), connection.tab.value.toString),
    Header.Raw(CIString("X-Editor-Generation"), connection.generation.value.toString),
    Header.Raw(CIString("X-Editor-Grant"), grant.value.toString)
  )

  test("should expose cover geometry and acknowledge spine ownership"):
    val refs   = Refs()
    val routes = buildApi(refs)
    val read   = Request[IO](Method.GET, Uri.unsafeFromString(path))
    val update = Request[IO](Method.PUT, Uri.unsafeFromString(s"$path/spine-owner"), headers = credentials)
      .withEntity(Json.obj("owner" -> Json.fromString("front")))
    val backUpdate = Request[IO](Method.PUT, Uri.unsafeFromString(s"$path/spine-owner"), headers = credentials)
      .withEntity(Json.obj("owner" -> Json.fromString("back")))

    for
      readResponse   <- mount(routes).run(read)
      readBody       <- readResponse.as[Json]
      updateResponse <- mount(routes).run(update)
      updateBody     <- updateResponse.as[Json]
      backResponse   <- mount(routes).run(backUpdate)
      backBody       <- backResponse.as[Json]
      changes        <- refs.spineOwners.get
    yield
      assertEquals(readResponse.status, Status.Ok)
      assertEquals(readBody.hcursor.get[String]("spineOwner").toOption, "back".some)
      assertEquals(readBody.hcursor.get[Long]("pageCount").toOption, dimensions.pageCount.some)
      assertEquals(readBody.hcursor.downField("geometry").get[Json]("front").isRight, true)
      assertEquals(updateResponse.status, Status.Ok)
      assertEquals(updateBody.hcursor.get[String]("spineOwner").toOption, "front".some)
      assertEquals(backResponse.status, Status.Ok)
      assertEquals(backBody.hcursor.get[String]("spineOwner").toOption, "back".some)
      assertEquals(changes, Vector(SpineOwner.Front, SpineOwner.Back))
      val maybeExpectedAccess = Routes.Access.Editor(EditingGuard.Protection.OwnSpread(EditingTarget.Cover(album))).some
      assertEquals(routes.routes.lift(update).map(_.access), maybeExpectedAccess)

  test("should dispatch all placement edit forms"):
    val refs          = Refs()
    val routes        = buildApi(refs)
    val placementPath = s"$path/placements/${placement.id.value}"
    val placeBody = Json.obj("slotId" -> Json.fromString(cover.front.id.value.toString), "photoId" -> Json.fromString(placement.photo.value.toString))
    val moveBody  = Json.obj("slotId" -> Json.fromString(cover.back.id.value.toString))
    val adjustBody = Json.obj("transform" -> Json.obj(
      "x"        -> Json.fromDoubleOrNull(12.5),
      "y"        -> Json.fromDoubleOrNull(-7.25),
      "zoom"     -> Json.fromInt(3),
      "mirrored" -> Json.True
    ))
    val place    = Request[IO](Method.POST, Uri.unsafeFromString(s"$path/placements"), headers = credentials).withEntity(placeBody)
    val remove   = Request[IO](Method.DELETE, Uri.unsafeFromString(placementPath), headers = credentials)
    val move     = Request[IO](Method.PATCH, Uri.unsafeFromString(placementPath), headers = credentials).withEntity(moveBody)
    val adjust   = Request[IO](Method.PATCH, Uri.unsafeFromString(placementPath), headers = credentials).withEntity(adjustBody)
    val requests = Vector(place, remove, move, adjust)
    val expected = Vector(
      CoverManager.Edit.Place(cover.front.id, placement.photo),
      CoverManager.Edit.Remove(placement.id),
      CoverManager.Edit.Move(placement.id, cover.back.id),
      CoverManager.Edit.Adjust(placement.id, transform)
    )

    for
      responses <- requests.traverse(send(routes, _))
      edits     <- refs.edits.get
    yield
      assertEquals(responses.map { case (status, _) => status }, Vector.fill(requests.size)(Status.Ok))
      assertEquals(edits, expected.map(EditCall(album, _)))

  test("should map cover placement rejections and missing resources"):
    val outcomes = Vector(
      (CoverManager.Result.Rejected(CoverManager.Failure.PhotoNotInCollection), Status.Conflict, "photo_not_in_collection"),
      (CoverManager.Result.Rejected(CoverManager.Failure.PhotoAlreadyUsed), Status.Conflict, "photo_already_used"),
      (CoverManager.Result.Rejected(CoverManager.Failure.SlotNotFound), Status.Conflict, "slot_not_found"),
      (CoverManager.Result.Rejected(CoverManager.Failure.PlacementNotFound), Status.Conflict, "placement_not_found"),
      (CoverManager.Result.Rejected(CoverManager.Failure.InvalidTransform), Status.Conflict, "invalid_transform"),
      (CoverManager.Result.CoverNotFound, Status.NotFound, "cover_not_found"),
      (CoverManager.Result.Failed, Status.InternalServerError, "service_failure")
    )
    val request = Request[IO](Method.DELETE, Uri.unsafeFromString(s"$path/placements/${placement.id.value}"), headers = credentials)

    outcomes.traverse_ { case (result, expectedStatus, code) =>
      send(buildApi(Refs(), editResult = result), request).map { case (status, maybeBody) =>
        assertEquals(status, expectedStatus)
        assertEquals(maybeBody.flatMap(_.hcursor.get[String]("code").toOption), code.some)
      }
    }

  test("should map missing cover reads and spine-owner updates"):
    val readCases = Vector(
      (CoverManager.ReadResult.CoverNotFound, Status.NotFound, "cover_not_found"),
      (CoverManager.ReadResult.Failed, Status.InternalServerError, "service_failure")
    )
    val spineCases = Vector(
      (CoverManager.SetSpineOwnerResult.CoverNotFound, Status.NotFound, "cover_not_found"),
      (CoverManager.SetSpineOwnerResult.Failed, Status.InternalServerError, "service_failure")
    )
    val read = readCases.traverse_ { case (result, expectedStatus, code) =>
      val request = Request[IO](Method.GET, Uri.unsafeFromString(path))
      send(buildApi(Refs(), readResult = result), request).map { case (status, maybeBody) =>
        assertEquals(status, expectedStatus)
        assertEquals(maybeBody.flatMap(_.hcursor.get[String]("code").toOption), code.some)
      }
    }
    val spine = spineCases.traverse_ { case (result, expectedStatus, code) =>
      val request = Request[IO](Method.PUT, Uri.unsafeFromString(s"$path/spine-owner"), headers = credentials)
        .withEntity(Json.obj("owner" -> Json.fromString("front")))
      send(buildApi(Refs(), spineResult = result), request).map { case (status, maybeBody) =>
        assertEquals(status, expectedStatus)
        assertEquals(maybeBody.flatMap(_.hcursor.get[String]("code").toOption), code.some)
      }
    }

    read >> spine

  test("should reject malformed spine-owner and placement requests before calling the manager"):
    val refs              = Refs()
    val routes            = buildApi(refs)
    val unknownOwner      = Json.obj("owner" -> Json.fromString("unknown"))
    val extraOwner        = Json.obj("owner" -> Json.fromString("front"), "extra" -> Json.True)
    val invalidPlace      = Json.obj()
    val noncanonicalPlace = Json.obj(
      "slotId"  -> Json.fromString("invalid"),
      "photoId" -> Json.fromString(placement.photo.value.toString)
    )
    val cornerEdit               = Json.obj("captionCorner" -> Json.fromString("top_left"))
    val unknownOwnerRequest      = Request[IO](Method.PUT, Uri.unsafeFromString(s"$path/spine-owner"), headers = credentials).withEntity(unknownOwner)
    val extraOwnerRequest        = Request[IO](Method.PUT, Uri.unsafeFromString(s"$path/spine-owner"), headers = credentials).withEntity(extraOwner)
    val invalidPlaceRequest      = Request[IO](Method.POST, Uri.unsafeFromString(s"$path/placements"), headers = credentials).withEntity(invalidPlace)
    val noncanonicalPlaceRequest =
      Request[IO](Method.POST, Uri.unsafeFromString(s"$path/placements"), headers = credentials).withEntity(noncanonicalPlace)
    val cornerRequest =
      Request[IO](Method.PATCH, Uri.unsafeFromString(s"$path/placements/${placement.id.value}"), headers = credentials).withEntity(cornerEdit)
    val missingOwnerRequest = Request[IO](Method.PUT, Uri.unsafeFromString(s"$path/spine-owner"), headers = credentials).withEntity(Json.obj())
    val invalid = Vector(unknownOwnerRequest, extraOwnerRequest, missingOwnerRequest, invalidPlaceRequest, noncanonicalPlaceRequest, cornerRequest)
    val expectedMessages = Vector(
      "Select front or back",
      "Supply only owner",
      "Supply only owner",
      "Supply slotId and photoId",
      "IDs must be canonical UUIDs",
      "Supply either slotId or transform"
    )

    for
      responses <- invalid.traverse(send(routes, _))
      edits     <- refs.edits.get
      owners    <- refs.spineOwners.get
    yield
      val actualMessages = responses.map { case (_, maybeBody) => maybeBody.flatMap(_.hcursor.get[String]("message").toOption) }
      assertEquals(responses.map { case (status, _) => status }, Vector.fill(invalid.size)(Status.BadRequest))
      assertEquals(actualMessages, expectedMessages.map(_.some))
      assertEquals(edits, Vector.empty[EditCall])
      assertEquals(owners, Vector.empty[SpineOwner])

  final private case class Refs():
    val spineOwners: Ref[IO, Vector[SpineOwner]] = Ref.unsafe(Vector.empty)
    val edits: Ref[IO, Vector[EditCall]]         = Ref.unsafe(Vector.empty)

  final private case class EditCall(album: AlbumId, edit: CoverManager.Edit)

  private def buildApi(
      refs: Refs,
      readResult: CoverManager.ReadResult = CoverManager.ReadResult.Found(composition),
      editResult: CoverManager.Result = CoverManager.Result.Saved(composition),
      spineResult: CoverManager.SetSpineOwnerResult = CoverManager.SetSpineOwnerResult.Saved(composition)
  ) =
    val covers = new CoverManager[IO]:
      override def read(album: AlbumId): IO[CoverManager.ReadResult] =
        readResult.pure[IO]
      override def edit(album: AlbumId, request: CoverManager.Edit): IO[CoverManager.Result] =
        refs.edits.update(_ :+ EditCall(album, request)).as(editResult)
      override def setSpineOwner(album: AlbumId, owner: SpineOwner): IO[CoverManager.SetSpineOwnerResult] =
        val result = spineResult match
          case CoverManager.SetSpineOwnerResult.Saved(_) =>
            CoverManager.SetSpineOwnerResult.Saved(composition.copy(cover = cover.copy(spineOwner = owner)))
          case other => other
        refs.spineOwners.update(_ :+ owner).as(result)
    CoverApi.make(covers)

  private def send(routes: Routes[IO], request: Request[IO]) =
    mount(routes).run(request).flatMap: response =>
      response.bodyText.compile.string.map(text => response.status -> parse(text).toOption)

  private def mount(routes: Routes[IO]) =
    val guard = new EditingGuard[IO]:
      override def runAuthorized[A](
          editor: EditorConnection,
          protection: EditingGuard.Protection,
          maybeGrant: Option[GrantId]
      )(write: IO[A]): IO[EditingGuard.Result[A]] =
        write.map(EditingGuard.Result.Completed(_))
    Routes.make(guard)(routes).orNotFound
