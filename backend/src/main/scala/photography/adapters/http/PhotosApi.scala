package photography.adapters.http

import cats.effect.Async
import cats.syntax.all.*
import io.circe.Json
import org.http4s.Request
import org.http4s.Response
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.circe.jsonOf
import org.http4s.dsl.Http4sDsl
import photography.adapters.http.Routes.Route
import photography.domain.album.*
import photography.usecases.editing.EditingGuard.Protection
import photography.usecases.photo.ChapterPhotoImporter
import photography.usecases.photo.ChapterPhotoInventoryReader
import photography.usecases.photo.ChapterPhotoInventoryReader.Result as ChapterResult
import photography.usecases.photo.ChapterPhotoInventoryReader.Snapshot as ChapterPhotos
import photography.usecases.photo.PhotoManager
import photography.usecases.photo.PhotoManager.SaveCaptionResult
import photography.usecases.photo.PhotoWriteReconciler

trait PhotosApi[F[_]] extends Routes[F]

object PhotosApi:
  def make[F[_]: Async](inventory: ChapterPhotoInventoryReader[F], photos: PhotoManager[F]): PhotosApi[F] =
    new LivePhotosApi(inventory, photos)

  final private class LivePhotosApi[F[_]: Async](inventory: ChapterPhotoInventoryReader[F], photos: PhotoManager[F])
      extends PhotosApi[F] with Http4sDsl[F]:
    override def routes: PartialFunction[Request[F], Route[F, ?]] = {
      case GET -> Root / "api" / "photos" / CanonicalId(photo) =>
        Route.public(readPhoto(PhotoId(photo)))
      case GET -> Root / "api" / "photos" / _ =>
        Route.public(NotFound(body = Map("code" -> "photo_not_found")))
      case GET -> Root / "api" / "chapters" / CanonicalId(chapter) / "photos" =>
        Route.public(listChapter(ChapterId(chapter)))
      case request @ PUT -> Root / "api" / "chapters" / CanonicalId(chapter) / "photos" / CanonicalId(photo) / "caption" =>
        saveCaption(ChapterId(chapter), PhotoId(photo), request)
      case PUT -> Root / "api" / "chapters" / CanonicalId(_) / "photos" / _ / "caption" =>
        Route.public(NotFound(body = Map("code" -> "photo_not_found")))
      case request if hasInvalidChapter(request) =>
        Route.public(NotFound(body = Map("code" -> "chapter_not_found")))
    }

    private def hasInvalidChapter(request: Request[F]) = request.pathInfo.segments.toList match
      case api :: chapters :: chapter :: photos :: _ =>
        api.decoded() === "api" && chapters.decoded() === "chapters" && photos.decoded() === "photos" &&
        CanonicalId.unapply(chapter.decoded()).isEmpty
      case _ => false

    private def readPhoto(photo: PhotoId) =
      photos.read(photo).flatMap:
        case PhotoManager.ReadResult.Found(value) => Ok(encodePhoto(value))
        case PhotoManager.ReadResult.NotFound     => NotFound(body = Map("code" -> "photo_not_found"))
        case PhotoManager.ReadResult.Failed       => InternalServerError(body = Map("code" -> "service_failure"))

    private def listChapter(chapter: ChapterId) =
      inventory.read(chapter).flatMap:
        case ChapterResult.Found(snapshot) => Ok(encodePhotos(snapshot))
        case ChapterResult.ChapterNotFound => NotFound(body = Map("code" -> "chapter_not_found"))
        case ChapterResult.Failed          => InternalServerError(body = Map("code" -> "service_failure"))

    private def saveCaption(chapter: ChapterId, photo: PhotoId, request: Request[F]) =
      val decode = request.attemptAs[String](using jsonOf[F, String](using Async[F], JsonBody.text)).value
        .flatMap(_.fold(_ => BadRequest(Map("message" -> "Supply a text string")).map(_.asLeft[String]), _.asRight[Response[F]].pure[F]))
      Route(
        Routes.Access.Editor(Protection.OwnPhotoSpread(chapter, photo)),
        decode,
        (text: String) => photos.saveCaption(chapter, photo, text = text).flatMap(respondCaptionSave)
      )

    private def respondCaptionSave(result: SaveCaptionResult) = result match
      case SaveCaptionResult.Saved         => NoContent()
      case SaveCaptionResult.PhotoNotFound => NotFound(body = Map("code" -> "photo_not_found"))
      case SaveCaptionResult.Failed        => InternalServerError(body = Map("code" -> "service_failure"))
      case SaveCaptionResult.Uncertain     => InternalServerError(body = Map("code" -> "mutation_uncertain"))

    private def encodePhotos(snapshot: ChapterPhotos) =
      val inventory = snapshot.inventory
      Json.obj(
        "photos"         -> Json.arr(inventory.photos.map(encodePhoto)*),
        "placedPhotoIds" -> Json.arr(inventory.placed.toVector.sortBy(_.value.toString).map(photo => Json.fromString(photo.value.toString))*),
        "counts"         -> Json.obj("unplaced" -> Json.fromInt(inventory.unplacedCount), "total" -> Json.fromInt(inventory.total)),
        "processing"     -> encodeProcessing(snapshot)
      )

    private def encodePhoto(photo: Photo) =
      val thumbnail = photo.thumbnail
      val url       = s"/thumbnails/${thumbnail.location.value}/${thumbnail.version}.jpg"
      Json.obj(
        "id"            -> Json.fromString(photo.id.value.toString),
        "filename"      -> Json.fromString(photo.original.filename),
        "capturedLocal" -> photo.metadata.maybeCapturedLocal.fold(Json.Null)(value => Json.fromString(value.toString)),
        "width"         -> Json.fromInt(photo.metadata.dimensions.width),
        "height"        -> Json.fromInt(photo.metadata.dimensions.height),
        "caption"       -> photo.maybeCaption.fold(Json.Null)(Json.fromString),
        "thumbnail"     -> Json.obj(
          "url"    -> Json.fromString(url),
          "width"  -> Json.fromInt(thumbnail.dimensions.width),
          "height" -> Json.fromInt(thumbnail.dimensions.height)
        )
      )

    private def encodeProcessing(snapshot: ChapterPhotos) =
      val execution = snapshot.execution
      val state     = snapshot.processingState match
        case ChapterPhotoInventoryReader.ProcessingState.Idle      => "idle"
        case ChapterPhotoInventoryReader.ProcessingState.Queued    => "queued"
        case ChapterPhotoInventoryReader.ProcessingState.Running   => "running"
        case ChapterPhotoInventoryReader.ProcessingState.Completed => "completed"
        case ChapterPhotoInventoryReader.ProcessingState.Failed    => "failed"
      val issues = execution.status match
        case ChapterPhotoImporter.Status.Finished(result) => result.issues
        case _                                            => Vector.empty[PhotoManager.Issue]
      val scheduling = execution.status match
        case ChapterPhotoImporter.Status.LaunchFailed => Vector(encodeIssue(stage = "scheduling", code = "scheduling_failed", maybeFilename = None))
        case ChapterPhotoImporter.Status.Uncertain    => Vector(encodeIssue(stage = "persistence", code = "persistence_failed", maybeFilename = None))
        case _                                        => Vector.empty[Json]
      val failures = issues.map(encodeImportIssue) ++ execution.retirementIssues.map(encodeRetirementIssue) ++ scheduling
      Json.obj(
        "state"            -> Json.fromString(state),
        "unsupportedCount" -> Json.fromInt(snapshot.unsupportedCount),
        "skippedCount"     -> Json.fromInt(snapshot.skippedCount),
        "issues"           -> Json.arr(failures*)
      )

    private def encodeImportIssue(issue: PhotoManager.Issue) = issue match
      case PhotoManager.Issue.Discovery             => encodeIssue(stage = "discovery", code = "unreadable_source", maybeFilename = None)
      case PhotoManager.Issue.Read(filename)        => encodeIssue(stage = "read", code = "unreadable_source", maybeFilename = filename.some)
      case PhotoManager.Issue.Generation(filename)  => encodeIssue(stage = "generation", code = "encoding_failed", maybeFilename = filename.some)
      case PhotoManager.Issue.Undecodable(filename) => encodeIssue(stage = "read", code = "undecodable", maybeFilename = filename.some)
      case PhotoManager.Issue.Unstable(filename)    => encodeIssue(stage = "read", code = "unstable", maybeFilename = filename.some)
      case PhotoManager.Issue.Storage               => encodeIssue(stage = "storage", code = "storage_failed", maybeFilename = None)
      case PhotoManager.Issue.Finalization(cause)   => encodeRetirementIssue(cause)
      case _                                        => encodeIssue(stage = "persistence", code = "persistence_failed", maybeFilename = None)

    private def encodeRetirementIssue(issue: PhotoWriteReconciler.Issue) = issue match
      case _: PhotoWriteReconciler.Issue.Cleanup => encodeIssue(stage = "cleanup", code = "cleanup_failed", maybeFilename = None)
      case _                                     => encodeIssue(stage = "persistence", code = "persistence_failed", maybeFilename = None)

    private def encodeIssue(stage: String, code: String, maybeFilename: Option[PhotoFilename]) =
      Json.obj("stage" -> Json.fromString(stage), "code" -> Json.fromString(code), "filename" -> maybeFilename.fold(Json.Null)(Json.fromString))
