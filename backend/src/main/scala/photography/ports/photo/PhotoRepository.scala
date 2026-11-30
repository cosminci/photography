package photography.ports.photo

import photography.domain.album.*

trait PhotoRepository[Db[_]]:
  def find(photo: PhotoId): Db[PhotoRepository.FindResult]
  def saveCaption(chapter: ChapterId, photo: PhotoId, text: String): Db[PhotoRepository.SaveCaptionResult]
  def listChapter(chapter: ChapterId): Db[PhotoRepository.ListResult]
  def save(photo: Photo): Db[PhotoRepository.WriteResult]
  def remove(photo: PhotoId): Db[PhotoRepository.RemoveResult]
  def recordWrite(intent: PhotoWriteIntent): Db[PhotoRepository.RecordWriteResult]
  def completeWrite(id: PhotoWriteIntentId): Db[PhotoRepository.CompleteWriteResult]
  def listUnfinishedWrites: Db[PhotoRepository.ListUnfinishedWritesResult]

object PhotoRepository:
  enum FindResult:
    case Found(photo: Photo)
    case NotFound, Failed

  enum SaveCaptionResult:
    case Saved, PhotoNotFound, Failed, Uncertain

  enum ListResult:
    case Listed(photos: Vector[Photo])
    case Failed

  enum WriteResult:
    case Applied, Failed

  enum RemoveResult:
    case Removed, NotFound, Failed

  enum RecordWriteResult:
    case Recorded, Failed

  enum CompleteWriteResult:
    case Completed, AlreadyCompleted, Failed

  enum ListUnfinishedWritesResult:
    case Listed(intents: Vector[PhotoWriteIntent])
    case Failed
