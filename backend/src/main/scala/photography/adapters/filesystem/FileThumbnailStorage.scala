package photography.adapters.filesystem

import cats.effect.{Async, Resource}
import cats.syntax.all.*
import fs2.io.file.{Files as StreamFiles, Path as StreamPath}
import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.all.*
import org.typelevel.log4cats.Logger
import photography.domain.album.*
import photography.ports.photo.ThumbnailStorage
import photography.ports.photo.ThumbnailStorage.*
import java.nio.channels.FileChannel
import java.nio.file.{FileAlreadyExistsException, Files, NoSuchFileException, Path, StandardCopyOption, StandardOpenOption}
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat

object FileThumbnailStorage:
  def make[F[_]: Async: Logger](root: Path): ThumbnailStorage[F] = new LiveFileThumbnailStorage(root)

  final private class LiveFileThumbnailStorage[F[_]: Async: Logger](root: Path) extends ThumbnailStorage[F]:
    override def storeThumbnail(location: ThumbnailLocation, image: EncodedThumbnail): F[StoreResult] =
      val partial = root.resolve(s"${location.value}.tmp")
      val target  = root.resolve(s"${location.value}.jpg")
      val write   =
        for
          bytes  <- Async[F].blocking(image.bytes.toArray)
          _      <- checkRoot().liftTo[F]
          _      <- Async[F].blocking(Files.createDirectories(root))
          exists <- Async[F].blocking(Files.exists(target))
          _      <- Async[F].raiseWhen(exists)(new FileAlreadyExistsException(target.toString))
          _      <- Async[F].blocking(Files.write(partial, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))
          _      <- flushToDisk(partial, StandardOpenOption.WRITE)
          _      <- Async[F].blocking(Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE))
          _      <- flushToDisk(root, StandardOpenOption.READ)
          digest <- Async[F].blocking(computeVersion(bytes))
        yield digest
      write.map: version =>
        StoreResult.Stored(Thumbnail(location, version = version, image.metadata))
      .handleErrorWith(error => Logger[F].error(error)(s"Thumbnail ${location.value} storage failed").as(StoreResult.Failed))

    override def readThumbnail(location: ThumbnailLocation, version: String :| Not[Blank]): F[ReadResult] =
      val oversizedLength = valueOf[ThumbnailByteLimit].toLong + 1L
      val read            = checkRoot().liftTo[F] >> resolveThumbnail(location).flatMap:
        case None       => ReadResult.NotFound.pure[F]
        case Some(path) =>
          StreamFiles.forAsync[F].readAll(StreamPath.fromNioPath(path)).take(oversizedLength).compile.toVector.flatMap: bytes =>
            val sizeCheckResult = bytes.refineEither[ThumbnailBytesConstraint].leftMap(new IllegalStateException(_))
            sizeCheckResult.liftTo[F].flatMap: content =>
              Async[F].blocking(computeVersion(content.toArray)).map: actualVersion =>
                if (actualVersion: String) === (version: String) then ReadResult.Read(content) else ReadResult.NotFound
      read.recoverWith:
        case _: NoSuchFileException => ReadResult.NotFound.pure[F]
        case error                  => Logger[F].error(error)("Managed thumbnail read failed").as(ReadResult.Failed)

    override def removeThumbnail(location: ThumbnailLocation): F[RemoveResult] =
      val remove =
        for
          _      <- checkRoot().liftTo[F]
          _      <- Async[F].blocking(Files.deleteIfExists(root.resolve(s"${location.value}.jpg")))
          _      <- Async[F].blocking(Files.deleteIfExists(root.resolve(s"${location.value}.tmp")))
          exists <- Async[F].blocking(Files.exists(root))
          _      <- if exists then flushToDisk(root, StandardOpenOption.READ) else ().pure[F]
        yield RemoveResult.Removed
      remove.handleErrorWith(error => Logger[F].error(error)(s"Thumbnail ${location.value} removal failed").as(RemoveResult.Failed))

    private def flushToDisk(path: Path, access: StandardOpenOption) =
      Resource.fromAutoCloseable(Async[F].blocking(FileChannel.open(path, access)))
        .use(channel => Async[F].blocking(channel.force(true)))

    private def resolveThumbnail(location: ThumbnailLocation) =
      Async[F].blocking:
        val directory = root.toRealPath()
        val file      = directory.resolve(s"${location.value}.jpg").toRealPath()
        val contained = file.startsWith(directory) && Files.readAttributes(file, classOf[BasicFileAttributes]).isRegularFile
        Option.when(contained)(file)

    private def computeVersion(bytes: Array[Byte]) =
      HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).refineUnsafe[Not[Blank]]

    private def checkRoot() =
      val valid = root.isAbsolute && root.normalize().toString === root.toString
      Either.cond(valid, right = (), new IllegalArgumentException("Expected an absolute normalized thumbnail root"))
