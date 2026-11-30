package photography.adapters.imageio

import cats.effect.{Async, Resource}
import cats.syntax.all.*
import com.drew.imaging.jpeg.{JpegMetadataReader, JpegProcessingException}
import com.drew.metadata.exif.{ExifDirectoryBase, ExifIFD0Directory}
import io.github.iltotore.iron.*
import com.twelvemonkeys.image.{ImageUtil, ResampleOp}
import org.typelevel.log4cats.Logger
import photography.adapters.ResourceRelease.preservePrimaryFailure
import photography.domain.album.*
import photography.ports.photo.PhotoThumbnailGenerator
import photography.ports.photo.PhotoThumbnailGenerator.GenerationResult
import java.awt.image.BufferedImage
import java.io.{ByteArrayInputStream, ByteArrayOutputStream, IOException}
import java.util.List as JavaList
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.{IIOException, IIOImage, ImageIO, ImageTypeSpecifier, ImageWriteParam}
import javax.imageio.stream.{MemoryCacheImageInputStream, MemoryCacheImageOutputStream}
import scala.jdk.CollectionConverters.*

object ImageIoPhotoThumbnailGenerator:
  def make[F[_]: Async: Logger](quality: ThumbnailQuality): PhotoThumbnailGenerator[F] = new LiveImageIoPhotoThumbnailGenerator(quality)

  final private class LiveImageIoPhotoThumbnailGenerator[F[_]: Async: Logger](override val quality: ThumbnailQuality)
      extends PhotoThumbnailGenerator[F]:
    override def generate(content: PhotoContent): F[GenerationResult] =
      renderThumbnail(content).map:
        case Some(image) => GenerationResult.Generated(image)
        case None        => GenerationResult.ExceedsPreset
      .recoverWith:
        case error if isExpectedFailure(error) =>
          Logger[F].error(error)("JPEG thumbnail generation failed").as(GenerationResult.Failed)

    private def renderThumbnail(content: PhotoContent) =
      for
        bytes          <- Async[F].blocking(content.bytes.toArray)
        orientation    <- Async[F].blocking(readOrientation(bytes = bytes))
        decoded        <- decodeImage(bytes = bytes)
        maybeThumbnail <- fitThumbnail(decoded, orientation = orientation, longestEdge = quality.longestEdge)
      yield maybeThumbnail

    private def fitThumbnail(original: BufferedImage, orientation: Int, longestEdge: Int) =
      Async[F].tailRecM(longestEdge): edge =>
        Async[F].blocking(transformImage(original, orientation = orientation, longestEdge = edge)).flatMap: image =>
          encodeAtQuality(image).map:
            case None if edge > 1 => math.max(1, edge * 4 / 5).asLeft[Option[EncodedThumbnail]]
            case maybeThumbnail   => maybeThumbnail.asRight[Int]

    private def encodeAtQuality(image: BufferedImage) =
      Async[F].tailRecM(85): compression =>
        encodeImage(image, compression = compression).map:
          case None if compression > 65 => (compression - 5).asLeft[Option[EncodedThumbnail]]
          case maybeThumbnail           => maybeThumbnail.asRight[Int]

    private def readOrientation(bytes: Array[Byte]) =
      val metadata = JpegMetadataReader.readMetadata(new ByteArrayInputStream(bytes))
      Option(metadata.getFirstDirectoryOfType(classOf[ExifIFD0Directory]))
        .flatMap(directory => Option(directory.getInteger(ExifDirectoryBase.TAG_ORIENTATION)))
        .fold(1)(_.intValue)

    private def decodeImage(bytes: Array[Byte]) =
      val input = Resource.makeCase(Async[F].blocking(new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes)))):
        case (stream, exit) => preservePrimaryFailure(Async[F].blocking(stream.close()), exit)
      input.use: stream =>
        val acquireReader = Async[F].blocking {
          ImageIO.getImageReaders(stream).asScala.nextOption().flatMap(Option(_)).toRight(new IIOException("JPEG decoder unavailable"))
        }.flatMap(_.liftTo[F])
        Resource.makeCase(acquireReader) { case (reader, exit) => preservePrimaryFailure(Async[F].blocking(reader.dispose()), exit) }.use: reader =>
          Async[F].blocking {
            val warnings = new AtomicBoolean(false)
            reader.addIIOReadWarningListener((_, _) => warnings.set(true))
            reader.setInput(stream)
            Option(reader.read(0)).filter(_ => !warnings.get()).toRight(new IIOException("Invalid JPEG image"))
          }.flatMap(_.liftTo[F])

    private def transformImage(image: BufferedImage, orientation: Int, longestEdge: Int) =
      orientImage(resizeImage(image, longestEdge = longestEdge), orientation = orientation)

    private def resizeImage(image: BufferedImage, longestEdge: Int) =
      val scale  = math.min(1.0, longestEdge.toDouble / math.max(image.getWidth, image.getHeight))
      val width  = math.max(1, math.round(image.getWidth * scale).toInt)
      val height = math.max(1, math.round(image.getHeight * scale).toInt)
      val output = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
      new ResampleOp(width, height, ResampleOp.FILTER_LANCZOS).filter(image, output)

    private def orientImage(image: BufferedImage, orientation: Int) =
      orientation match
        case 2 => ImageUtil.createFlipped(image, ImageUtil.FLIP_VERTICAL)
        case 3 => ImageUtil.createRotated(image, ImageUtil.ROTATE_180)
        case 4 => ImageUtil.createFlipped(image, ImageUtil.FLIP_HORIZONTAL)
        case 5 => ImageUtil.createFlipped(ImageUtil.createRotated(image, ImageUtil.ROTATE_90_CW), ImageUtil.FLIP_VERTICAL)
        case 6 => ImageUtil.createRotated(image, ImageUtil.ROTATE_90_CW)
        case 7 => ImageUtil.createFlipped(ImageUtil.createRotated(image, ImageUtil.ROTATE_90_CCW), ImageUtil.FLIP_VERTICAL)
        case 8 => ImageUtil.createRotated(image, ImageUtil.ROTATE_90_CCW)
        case _ => image

    private def encodeImage(image: BufferedImage, compression: Int) =
      Async[F].blocking(new ByteArrayOutputStream()).flatMap: bytes =>
        val output = Resource.makeCase(Async[F].blocking(new MemoryCacheImageOutputStream(bytes))):
          case (stream, exit) => preservePrimaryFailure(Async[F].blocking(stream.close()), exit)
        output.use(stream => writeJpeg(image, stream, compression = compression)) >>
          Async[F].blocking {
            val dimensions = ThumbnailDimensions(
              width = image.getWidth.refineUnsafe[ThumbnailPixelCountConstraint],
              height = image.getHeight.refineUnsafe[ThumbnailPixelCountConstraint]
            )
            validateThumbnail(bytes = bytes.toByteArray.toVector, dimensions)
          }.flatMap(_.leftMap(rejection => new IllegalArgumentException(rejection.diagnostic)).liftTo[F])

    private def writeJpeg(image: BufferedImage, output: MemoryCacheImageOutputStream, compression: Int) =
      val acquireWriter = Async[F].blocking {
        ImageIO.getImageWritersByFormatName("jpeg").asScala.nextOption().flatMap(Option(_)).toRight(new IIOException("JPEG encoder unavailable"))
      }.flatMap(_.liftTo[F])
      Resource.makeCase(acquireWriter) { case (writer, exit) => preservePrimaryFailure(Async[F].blocking(writer.dispose()), exit) }.use: writer =>
        Async[F].blocking:
          val parameters = writer.getDefaultWriteParam
          parameters.setCompressionMode(ImageWriteParam.MODE_EXPLICIT)
          parameters.setCompressionQuality(compression / 100.0f)
          writer.setOutput(output)
          val metadata = writer.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(image), parameters)
          val encoded  = new IIOImage(image, JavaList.of[BufferedImage](), metadata)
          writer.write(writer.getDefaultStreamMetadata(parameters), encoded, parameters)

    private def validateThumbnail(bytes: Vector[Byte], dimensions: ThumbnailDimensions) =
      Option.when(bytes.sizeIs <= quality.maximumBytes)(bytes).traverse(EncodedThumbnail.from(_, dimensions, quality))

    private def isExpectedFailure(error: Throwable) =
      isImageFailure(error) && error.getSuppressed.forall(isImageFailure)

    private def isImageFailure(error: Throwable) =
      error match
        case _: IOException | _: JpegProcessingException => true
        case _                                           => false
