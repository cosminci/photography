package photography.ports.photo

import photography.domain.album.EncodedThumbnail
import photography.domain.album.PhotoContent
import photography.domain.album.ThumbnailQuality

trait PhotoThumbnailGenerator[F[_]]:
  def quality: ThumbnailQuality
  def generate(content: PhotoContent): F[PhotoThumbnailGenerator.GenerationResult]

object PhotoThumbnailGenerator:
  enum GenerationResult:
    case Generated(image: EncodedThumbnail)
    case Failed(cause: Throwable)
