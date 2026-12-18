package photography.ports.photo

import photography.domain.album.*

trait PhotoRepository[Db[_]] extends PhotoRepository.ChapterPhotos[Db]:
  def find(photo: PhotoId): Db[PhotoRepository.FindResult]
  def saveCaption(chapter: ChapterId, photo: PhotoId, text: String): Db[PhotoRepository.SaveCaptionResult]
  def save(photo: Photo): Db[PhotoRepository.WriteResult]
  def recordWrite(intent: PhotoWriteIntent.Publication): Db[PhotoRepository.RecordWriteResult]
  def completeWrite(id: PhotoWriteIntentId): Db[PhotoRepository.CompleteWriteResult]
  def listUnfinishedWrites: Db[PhotoRepository.ListUnfinishedWritesResult]

object PhotoRepository:
  trait ChapterPhotos[Db[_]]:
    def listChapter(chapter: ChapterId): Db[ListResult]
    def retire(intent: PhotoWriteIntent.Retirement): Db[WriteResult]

  enum FindResult:
    case Found(photo: Photo)
    case NotFound
    case Failed(cause: Throwable)

  enum SaveCaptionResult:
    case Saved, PhotoNotFound, Uncertain
    case Failed(cause: Throwable)

  enum ListResult:
    case Listed(photos: Vector[Photo])
    case Failed

  enum WriteResult:
    case Applied, Failed

  enum RecordWriteResult:
    case Recorded, Failed

  enum CompleteWriteResult:
    case Completed, Failed

  enum ListUnfinishedWritesResult:
    case Listed(intents: Vector[PhotoWriteIntent])
    case Failed
