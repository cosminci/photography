package photography.adapters.filesystem

import cats.effect.{Async, Resource}
import cats.Eq
import cats.syntax.all.*
import com.drew.imaging.jpeg.{JpegMetadataReader, JpegProcessingException}
import com.drew.metadata.Metadata
import com.drew.metadata.exif.{ExifDirectoryBase, ExifIFD0Directory, ExifSubIFDDirectory}
import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.all.*
import org.typelevel.log4cats.Logger
import photography.adapters.ResourceRelease.preservePrimaryFailure
import photography.domain.album.*
import photography.ports.photo.PhotoStorage
import photography.ports.photo.PhotoStorage.*
import java.awt.image.BufferedImage
import java.io.{ByteArrayInputStream, IOException}
import java.nio.channels.{Channels, FileChannel}
import java.nio.file.{Files, NotDirectoryException, Path, StandardOpenOption}
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.{DateTimeFormatter, ResolverStyle}
import java.util.{HexFormat, Locale}
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import scala.jdk.CollectionConverters.*
import scala.util.Try

object FilePhotoStorage:
  def make[F[_]: Async: Logger]: PhotoStorage[F] = new LiveFilePhotoStorage

  final private[filesystem] case class UnsupportedOriginal(path: Path) extends IOException(s"Expected an original JPEG: $path")
  final private[filesystem] case class NonRegularOriginal(path: Path)  extends IOException(s"Expected a regular original: $path")

  final private class LiveFilePhotoStorage[F[_]: Async: Logger] extends PhotoStorage[F]:
    override def discoverOriginals(source: PhotoSource): F[DiscoveryResult] =
      Async[F].blocking(resolveSource(source)).flatMap(_.liftTo[F]).flatMap: root =>
        Resource.fromAutoCloseable(Async[F].blocking(Files.newDirectoryStream(root))).use: entries =>
          Async[F].blocking(enumerate(root, entries = entries.iterator().asScala.toVector))
      .handleErrorWith(error => Logger[F].error(error)(s"Photo discovery failed at $source").as(DiscoveryResult.Failed))

    override def readOriginal(location: OriginalPhotoLocation): F[ReadResult] =
      val read =
        for
          path     <- Async[F].blocking(resolveOriginal(location)).flatMap(_.liftTo[F])
          before   <- inspectOriginal(path)
          bytes    <- bufferOriginal(path)
          decoded  <- decodeOriginal(bytes = bytes).recover { case _: IOException | _: JpegProcessingException => ReadResult.Undecodable }
          middle   <- inspectOriginal(path)
          repeated <- bufferOriginal(path)
          after    <- inspectOriginal(path)
          stable   <- Async[F].blocking(before === middle && middle === after && bytes === repeated)
        yield if stable then decoded else ReadResult.Unstable
      read.handleErrorWith(error => Logger[F].error(error)(s"Photo read failed for ${location.filename} in ${location.source}").as(ReadResult.Failed))

    private given Eq[Object] = Eq.fromUniversalEquals

    private def enumerate(root: Path, entries: Vector[Path]) =
      val regular = entries.filter: entry =>
        val attributes = Files.readAttributes(entry, classOf[BasicFileAttributes])
        attributes.isRegularFile
      val originals = regular.filter(isJpeg).map: entry =>
        val filename = entry.getFileName.toString.refineUnsafe[PhotoFilenameConstraint]
        OriginalPhotoLocation(root.toString.refineUnsafe[PhotoSourceConstraint], filename)
      val ordered = originals.sortBy(original => ((original.filename: String).toLowerCase(Locale.ROOT), original.filename: String))
      DiscoveryResult.Complete(originals = ordered, unsupportedCount = (regular.size - originals.size).refineUnsafe[GreaterEqual[0]])

    private def resolveSource(source: PhotoSource) =
      val root        = Path.of(source)
      val isDirectory = Files.readAttributes(root, classOf[BasicFileAttributes]).isDirectory
      Either.cond(isDirectory, root, new NotDirectoryException(root.toString))

    private def resolveOriginal(location: OriginalPhotoLocation) =
      resolveSource(location.source).flatMap: root =>
        val path = root.resolve(location.filename)
        Either.cond(isJpeg(path), path, UnsupportedOriginal(path))

    private def inspectOriginal(path: Path) =
      Async[F].blocking {
        val attributes = Files.readAttributes(path, classOf[BasicFileAttributes])
        val rejection  = NonRegularOriginal(path)
        Either.cond(attributes.isRegularFile, (Option(attributes.fileKey()), attributes.size(), attributes.lastModifiedTime().toString), rejection)
      }.flatMap(_.liftTo[F])

    private def bufferOriginal(path: Path) =
      Resource.fromAutoCloseable(Async[F].blocking(FileChannel.open(path, StandardOpenOption.READ)))
        .use(channel => Async[F].blocking(Channels.newInputStream(channel).readAllBytes().toVector))

    private def isJpeg(path: Path) =
      val filename = path.getFileName.toString.toLowerCase(Locale.ROOT)
      filename.endsWith(".jpg") || filename.endsWith(".jpeg")

    private def decodeOriginal(bytes: Vector[Byte]) =
      if bytes.isEmpty then (ReadResult.Undecodable: ReadResult).pure[F]
      else
        Async[F].blocking(JpegMetadataReader.readMetadata(new ByteArrayInputStream(bytes.toArray))).flatMap: metadata =>
          readImage(bytes = bytes).flatMap: maybeImage =>
            Async[F].blocking:
              maybeImage.fold[ReadResult](ReadResult.Undecodable) { image =>
                val content    = PhotoContent(bytes = bytes.refineUnsafe[MinLength[1]])
                val hash       = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toArray)).refineUnsafe[Not[Blank]]
                val dimensions = readDimensions(metadata, width = image.getWidth, height = image.getHeight)
                ReadResult.Read(content, PhotoMetadata(hash, maybeCapturedLocal = readCaptureTime(metadata), dimensions = dimensions))
              }

    private def readImage(bytes: Vector[Byte]) =
      val inputResource = Resource.makeCase(Async[F].blocking(new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes.toArray)))):
        case (input, exit) => preservePrimaryFailure(Async[F].blocking(input.close()), exit)
      inputResource.use: input =>
        val acquireReader  = Async[F].blocking(ImageIO.getImageReaders(input).asScala.nextOption().flatMap(Option(_)))
        val readerResource = Resource.makeCase(acquireReader):
          case (maybeReader, exit) => maybeReader.traverse_(reader => preservePrimaryFailure(Async[F].blocking(reader.dispose()), exit))
        readerResource.use:
          case None         => none[BufferedImage].pure[F]
          case Some(reader) =>
            Async[F].blocking:
              val hasWarnings = new AtomicBoolean(false)
              reader.addIIOReadWarningListener((_, _) => hasWarnings.set(true))
              reader.setInput(input)
              val maybeImage = Option(reader.read(0))
              maybeImage.filter(_ => !hasWarnings.get())

    private def readDimensions(metadata: Metadata, width: Int, height: Int) =
      val maybeOrientation = Option(metadata.getFirstDirectoryOfType(classOf[ExifIFD0Directory]))
        .flatMap(directory => Option(directory.getInteger(ExifDirectoryBase.TAG_ORIENTATION))).map(_.intValue)
      val rotated    = maybeOrientation.exists(orientation => orientation >= 5 && orientation <= 8)
      val dimensions = if rotated then (height, width) else (width, height)
      dimensions match
        case (displayWidth, displayHeight) =>
          PhotoDimensions(width = displayWidth.refineUnsafe[Positive], height = displayHeight.refineUnsafe[Positive])

    private def readCaptureTime(metadata: Metadata) =
      Option(metadata.getFirstDirectoryOfType(classOf[ExifSubIFDDirectory])).flatMap: directory =>
        val formatter = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT)
        val maybeDate = Option(directory.getString(ExifDirectoryBase.TAG_DATETIME_ORIGINAL))
          .flatMap(value => Try(LocalDateTime.parse(value, formatter)).toOption).filter(_.getYear > 0)
        val maybeFraction = Option(directory.getString(ExifDirectoryBase.TAG_SUBSECOND_TIME_ORIGINAL)).filter(_.matches("[0-9]{1,9}"))
        maybeDate.map(date => maybeFraction.fold(date)(fraction => date.withNano(fraction.padTo(9, '0').toInt)))
