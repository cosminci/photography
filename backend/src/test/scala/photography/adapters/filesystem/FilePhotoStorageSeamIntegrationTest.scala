package photography.adapters.filesystem

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import io.github.iltotore.iron.*
import io.github.iltotore.iron.autoRefine
import io.github.iltotore.iron.constraint.all.*
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import org.typelevel.log4cats.testing.TestingLogger
import photography.ImageIOTestHelpers
import photography.domain.album.*
import photography.ports.photo.PhotoStorage.*
import java.awt.image.BufferedImage
import java.io.{ByteArrayInputStream, ByteArrayOutputStream, DataInputStream}
import java.nio.{ByteBuffer, ByteOrder}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, NotDirectoryException, Path, StandardCopyOption}
import java.nio.file.attribute.{FileTime, PosixFilePermission}
import java.security.MessageDigest
import java.time.LocalDateTime
import java.util.{HexFormat, Iterator as JavaIterator, List as JavaList}
import java.util.concurrent.{CompletableFuture, CompletionException, CountDownLatch}
import javax.imageio.{ImageIO, ImageReadParam, ImageReader, ImageTypeSpecifier}
import javax.imageio.metadata.IIOMetadata
import javax.imageio.spi.{IIORegistry, ImageReaderSpi}
import scala.jdk.CollectionConverters.*

final class FilePhotoStorageSeamIntegrationTest extends CatsEffectSuite:
  private given Logger[IO]     = Slf4jLogger.getLogger[IO]
  private lazy val undatedJpeg = buildJpeg(maybeDate = None, orientation = 1, maybeFraction = None)
  private val imageIO          = ResourceTestLocalFixture("image-io", ImageIOTestHelpers.acquire)

  override def munitFixtures = List(imageIO)

  test("should enumerate only immediate regular JPEGs and count unsupported regular files"):
    buildDirectory.use: root =>
      val source   = buildSource(root)
      val names    = Vector("a.jpg", "B.JpEg", "note.txt", "nested")
      val expected = DiscoveryResult.Complete(
        originals = Vector(buildLocation(root, filename = "a.jpg"), buildLocation(root, filename = "B.JpEg")),
        unsupportedCount = 1
      )

      for
        empty <- FilePhotoStorage.make[IO].discoverOriginals(source)
        _     <- IO.blocking(Files.write(root.resolve("a.jpg"), undatedJpeg))
        _     <- IO.blocking(Files.write(root.resolve("B.JpEg"), undatedJpeg))
        _     <- IO.blocking(Files.writeString(root.resolve("note.txt"), "unsupported"))
        _     <- IO.blocking(Files.createDirectory(root.resolve("nested")))
        _     <- IO.blocking(Files.write(root.resolve("nested/hidden.jpg"), undatedJpeg))
        found <- FilePhotoStorage.make[IO].discoverOriginals(source)
        files <- IO.blocking(Files.list(root)).bracket(stream => IO.blocking(stream.count()))(stream => IO.blocking(stream.close()))
      yield
        assertEquals(empty, DiscoveryResult.Complete(originals = Vector.empty[OriginalPhotoLocation], unsupportedCount = 0))
        assertEquals(found, expected)
        assertEquals(files, names.size.toLong)

  test("should derive immutable content hash dimensions and camera-local dates from the same original without changing it"):
    buildDirectory.use: root =>
      val cases = Vector(
        (None, None),
        ("2024:02:29 23:59:58".some, LocalDateTime.of(2024, 2, 29, 23, 59, 58).some),
        ("2023:02:29 23:59:58".some, None),
        ("2024:13:01 00:00:00".some, None),
        ("0000:01:01 00:00:00".some, None),
        ("0000:00:00 00:00:00".some, None)
      )

      cases.traverse_ { case (maybeDate, maybeCaptured) =>
        val bytes    = buildJpeg(maybeDate = maybeDate, orientation = 1, maybeFraction = None)
        val path     = root.resolve("original.jpg")
        val content  = PhotoContent(bytes = bytes.toVector.refineUnsafe[MinLength[1]])
        val hash     = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).refineUnsafe[Not[Blank]]
        val metadata = PhotoMetadata(hash, maybeCapturedLocal = maybeCaptured, dimensions = PhotoDimensions(width = 3, height = 2))
        val expected = ReadResult.Read(content, metadata)

        for
          _      <- IO.blocking(Files.write(path, bytes))
          _      <- IO.blocking(Files.setLastModifiedTime(path, FileTime.fromMillis(123456000L)))
          before <- IO.blocking((Files.readAllBytes(path).toVector, Files.getLastModifiedTime(path)))
          read   <- FilePhotoStorage.make[IO].readOriginal(buildLocation(root, filename = "original.jpg"))
          after  <- IO.blocking((Files.readAllBytes(path).toVector, Files.getLastModifiedTime(path)))
          files  <- IO.blocking(Files.list(root)).bracket(stream => IO.blocking(stream.count()))(stream => IO.blocking(stream.close()))
        yield
          assertEquals(read, expected)
          assertEquals(after, before)
          assertEquals(files, 1L)
      }

  test("should distinguish stable malformed JPEGs from filesystem read and discovery failures"):
    buildDirectory.use: root =>
      val storage   = FilePhotoStorage.make[IO]
      val malformed = Vector(
        Array.emptyByteArray,
        Array(1.toByte, 2.toByte),
        undatedJpeg.take(100),
        undatedJpeg.dropRight(2)
      )
      val missing         = root.resolve("missing")
      val rejectMalformed = malformed.traverse_ { bytes =>
        IO.blocking(Files.write(root.resolve("bad.jpg"), bytes)) >>
          storage.readOriginal(buildLocation(root, filename = "bad.jpg")).map(result => assertEquals(result, ReadResult.Undecodable))
      }

      for
        discovery  <- captureFailure(FilePhotoStorage.make[IO].discoverOriginals(buildSource(missing)))
        absent     <- captureFailure(FilePhotoStorage.make[IO].readOriginal(buildLocation(root, filename = "missing.jpg")))
        _          <- IO.blocking(Files.createDirectory(root.resolve("folder.jpg")))
        directory  <- captureFailure(FilePhotoStorage.make[IO].readOriginal(buildLocation(root, filename = "folder.jpg")))
        notFolder  <- captureFailure(FilePhotoStorage.make[IO].discoverOriginals(buildSource(root.resolve("folder.jpg/missing"))))
        _          <- IO.blocking(Files.writeString(root.resolve("not-a-directory.txt"), "not a source"))
        fileSource <- captureFailure(FilePhotoStorage.make[IO].discoverOriginals(buildSource(root.resolve("not-a-directory.txt"))))
        wrongKind  <- captureFailure(FilePhotoStorage.make[IO].readOriginal(buildLocation(root, filename = "not-a-directory.txt")))
        _          <- IO.blocking(Files.write(root.resolve("invalid:name.jpg"), undatedJpeg))
        incomplete <- captureFailure(FilePhotoStorage.make[IO].discoverOriginals(buildSource(root)))
        _          <- rejectMalformed
      yield
        assert(discovery.getMessage.nonEmpty)
        assert(absent.getMessage.nonEmpty)
        assertEquals(directory, FilePhotoStorage.NonRegularOriginal(root.resolve("folder.jpg")))
        assert(notFolder.getMessage.nonEmpty)
        fileSource match
          case wrongDirectory: NotDirectoryException => assertEquals(wrongDirectory.getFile, root.resolve("not-a-directory.txt").toString)
          case cause                                 => fail(s"Expected a source path failure, obtained $cause")
        assertEquals(wrongKind, FilePhotoStorage.UnsupportedOriginal(root.resolve("not-a-directory.txt")))
        assert(incomplete.getMessage.nonEmpty)

  test("should preserve EXIF display dimensions and valid fractional local time without timezone conversion"):
    buildDirectory.use: root =>
      val cases = Vector(
        (orientation = 1, fraction = "123", dimensions = PhotoDimensions(width = 3, height = 2), nanos = 123000000),
        (orientation = 6, fraction = "123456789", dimensions = PhotoDimensions(width = 2, height = 3), nanos = 123456789),
        (orientation = 8, fraction = "invalid", dimensions = PhotoDimensions(width = 2, height = 3), nanos = 0)
      )

      cases.traverse_ { row =>
        val bytes    = buildJpeg(maybeDate = "2024:02:29 23:59:58".some, orientation = row.orientation, maybeFraction = row.fraction.some)
        val content  = PhotoContent(bytes = bytes.toVector.refineUnsafe[MinLength[1]])
        val hash     = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).refineUnsafe[Not[Blank]]
        val date     = LocalDateTime.of(2024, 2, 29, 23, 59, 58, row.nanos)
        val expected = ReadResult.Read(content, PhotoMetadata(hash, maybeCapturedLocal = date.some, dimensions = row.dimensions))

        for
          _      <- IO.blocking(Files.write(root.resolve("dated.jpg"), bytes))
          result <- FilePhotoStorage.make[IO].readOriginal(buildLocation(root, filename = "dated.jpg"))
        yield assertEquals(result, expected)
      }

  test("should retain explicit access failures when the filesystem denies directory or original reads"):
    buildDirectory.use: root =>
      val path                 = root.resolve("private.jpg")
      val storage              = FilePhotoStorage.make[IO]
      val noPermissions        = Set.empty[PosixFilePermission].asJava
      val directoryPermissions = Resource.make(IO.blocking(Files.getPosixFilePermissions(root))) { permissions =>
        IO.blocking(Files.setPosixFilePermissions(root, permissions)).void
      }
      val filePermissions = Resource.make(IO.blocking(Files.getPosixFilePermissions(path))) { permissions =>
        IO.blocking(Files.setPosixFilePermissions(path, permissions)).void
      }

      IO.blocking(Files.write(path, undatedJpeg)) >> filePermissions.use: _ =>
        directoryPermissions.use: _ =>
          for
            _         <- IO.blocking(Files.setPosixFilePermissions(path, noPermissions))
            readable  <- IO.blocking(Files.isReadable(path))
            original  <- storage.readOriginal(buildLocation(root, filename = "private.jpg"))
            _         <- IO.blocking(Files.setPosixFilePermissions(root, noPermissions))
            listable  <- IO.blocking(Files.isReadable(root))
            discovery <- storage.discoverOriginals(buildSource(root))
          yield
            val wasRead = original match
              case _: ReadResult.Read => true
              case _                  => false
            val wasComplete = discovery match
              case _: DiscoveryResult.Complete => true
              case DiscoveryResult.Failed      => false
            assertEquals(wasRead, readable)
            assertEquals(wasComplete, listable)

  test("should ignore other EXIF dates and reject non-JPEG content despite a JPEG filename"):
    buildDirectory.use: root =>
      val originalDate  = buildJpeg(maybeDate = "2024:02:29 23:59:58".some, orientation = 1, maybeFraction = None)
      val digitizedDate = originalDate.updated(52, 4.toByte)
      val content       = PhotoContent(bytes = digitizedDate.toVector.refineUnsafe[MinLength[1]])
      val hash          = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(digitizedDate)).refineUnsafe[Not[Blank]]
      val metadata      = PhotoMetadata(hash, maybeCapturedLocal = None, dimensions = PhotoDimensions(width = 3, height = 2))
      val expected      = ReadResult.Read(content, metadata)
      val png           = new ByteArrayOutputStream()
      assert(ImageIO.write(new BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB), "png", png), "PNG fixture needs an ImageIO writer")

      for
        _       <- IO.blocking(Files.write(root.resolve("digitized.jpg"), digitizedDate))
        read    <- FilePhotoStorage.make[IO].readOriginal(buildLocation(root, filename = "digitized.jpg"))
        _       <- IO.blocking(Files.write(root.resolve("not-jpeg.jpg"), png.toByteArray))
        notJpeg <- FilePhotoStorage.make[IO].readOriginal(buildLocation(root, filename = "not-jpeg.jpg"))
      yield
        assertEquals(read, expected)
        assertEquals(notJpeg, ReadResult.Undecodable)

  test("should reject observable in-place and replacement mutations and read settled originals on retry"):
    buildDirectory.use: root =>
      val cases = Vector("same-size-restored-time", "replacement", "size-change")

      cases.traverse_ { mutation =>
        val path        = root.resolve("changing.jpg")
        val original    = buildJpeg(maybeDate = "2024:02:29 23:59:58".some, orientation = 1, maybeFraction = None)
        val replacement = buildJpeg(maybeDate = "2024:02:28 23:59:58".some, orientation = 1, maybeFraction = None)
        val change      = mutation match
          case "replacement" =>
            IO.blocking(Files.write(root.resolve("replacement.jpg"), original)) >>
              IO.blocking(Files.move(root.resolve("replacement.jpg"), path, StandardCopyOption.REPLACE_EXISTING)).void
          case "size-change" => IO.blocking(Files.write(path, original ++ Array(0.toByte))).void
          case _             => IO.blocking(Files.write(path, replacement)).void
        val settled = mutation match
          case "replacement" => original
          case "size-change" => original ++ Array(0.toByte)
          case _             => replacement
        val day      = if mutation === "same-size-restored-time" then 28 else 29
        val captured = LocalDateTime.of(2024, 2, day, 23, 59, 58)
        val hash     = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(settled)).refineUnsafe[Not[Blank]]
        val content  = PhotoContent(bytes = settled.toVector.refineUnsafe[MinLength[1]])
        val metadata = PhotoMetadata(hash, maybeCapturedLocal = captured.some, dimensions = PhotoDimensions(width = 3, height = 2))
        val expected = ReadResult.Read(content, metadata)
        val read     = FilePhotoStorage.make[IO].readOriginal(buildLocation(root, filename = "changing.jpg"))

        for
          _      <- IO.blocking(Files.write(path, original))
          before <- IO.blocking(Files.getLastModifiedTime(path))
          result <- readDuringChange(read, change = change >> IO.blocking(Files.setLastModifiedTime(path, before)).void)
          retry  <- read
        yield
          assertEquals(result, ReadResult.Unstable, mutation)
          assertEquals(retry, expected)
      }

  test("should preserve decode failures when releasing the image reader also fails"):
    buildDirectory.use: root =>
      val reached     = new CountDownLatch(0)
      val resumeLatch = new CountDownLatch(0)
      val read        = FilePhotoStorage.make[IO].readOriginal(buildLocation(root, filename = "original.jpg"))

      IO.blocking(Files.write(root.resolve("original.jpg"), undatedJpeg)) >>
        buildPausedReader(reached, resumeLatch, readFails = true, releaseFails = true).use(_ => read)
          .map(actual => assertEquals(actual, ReadResult.Undecodable)) >>
        buildPausedReader(reached, resumeLatch, readFails = false, releaseFails = true)
          .use(_ => captureFailure(FilePhotoStorage.make[IO].readOriginal(buildLocation(root, filename = "original.jpg"))))
          .map(cause => assertEquals(cause.getClass.getName, "java.nio.BufferUnderflowException"))

  test("should reject a JPEG when its image provider cannot construct a reader"):
    buildDirectory.use: root =>
      val reached     = new CountDownLatch(0)
      val resumeLatch = new CountDownLatch(0)
      val read        = FilePhotoStorage.make[IO].readOriginal(buildLocation(root, filename = "original.jpg"))

      IO.blocking(Files.write(root.resolve("original.jpg"), undatedJpeg)) >>
        buildPausedReader(reached, resumeLatch, constructionFails = true).use(_ => read).map: actual =>
          assertEquals(actual, ReadResult.Undecodable)

  test("should retain a reader failure when its release reports the same exception"):
    buildDirectory.use: root =>
      val reached     = new CountDownLatch(0)
      val resumeLatch = new CountDownLatch(0)
      val failure     = new CompletionException(new IllegalStateException("shared reader and release failure"))
      val channel     = CompletableFuture.failedFuture[Unit](failure)
      val read        = captureFailure(FilePhotoStorage.make[IO].readOriginal(buildLocation(root, filename = "original.jpg")))

      IO.blocking(Files.write(root.resolve("original.jpg"), undatedJpeg)) >>
        buildPausedReader(reached, resumeLatch, maybeSharedFailure = channel.some).use(_ => read).map: actual =>
          assertEquals(actual, failure)
          assertEquals(failure.getSuppressed.toVector, Vector.empty[Throwable])

  private def captureFailure(access: Logger[IO] ?=> IO[DiscoveryResult | ReadResult]) =
    val logger = TestingLogger.impl[IO]()
    (access(using logger), logger.logged).mapN: (result, logged) =>
      (result, logged.flatMap(_.throwOpt)) match
        case (DiscoveryResult.Failed | ReadResult.Failed, Vector(cause)) => cause
        case other                                                       => fail(s"Expected one logged access failure, got $other")

  private def readDuringChange(read: IO[ReadResult], change: IO[Unit]) =
    val reached     = new CountDownLatch(1)
    val resumeLatch = new CountDownLatch(1)
    buildPausedReader(reached, resumeLatch).use: _ =>
      read.start.bracket { fiber =>
        IO.interruptible(reached.await()) >> change >> IO.blocking(resumeLatch.countDown()) >> fiber.joinWithNever
      }(fiber => IO.blocking(resumeLatch.countDown()) >> fiber.cancel)

  private def buildSource(root: Path) = root.toString.refineUnsafe[PhotoSourceConstraint]

  private def buildLocation(root: Path, filename: String) =
    OriginalPhotoLocation(buildSource(root), filename.refineUnsafe[PhotoFilenameConstraint])

  private def buildJpeg(maybeDate: Option[String], orientation: Int, maybeFraction: Option[String]) =
    val output = new ByteArrayOutputStream()
    assert(ImageIO.write(new BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB), "jpeg", output), "JPEG fixture needs an ImageIO writer")
    val bytes = output.toByteArray
    maybeDate.fold(bytes): date =>
      val exif     = ByteBuffer.allocate(104).order(ByteOrder.LITTLE_ENDIAN)
      val _        = exif.put("Exif\u0000\u0000".getBytes(StandardCharsets.US_ASCII))
      val _        = exif.putShort(0x4949.toShort).putShort(42.toShort).putInt(8)
      val _        = exif.putShort(2.toShort).putShort(0x0112.toShort).putShort(3.toShort).putInt(1).putShort(orientation.toShort).putShort(0.toShort)
      val _        = exif.putShort(0x8769.toShort).putShort(4.toShort).putInt(1).putInt(38).putInt(0)
      val _        = exif.putShort(2.toShort).putShort(0x9003.toShort).putShort(2.toShort).putInt(20).putInt(68)
      val _        = exif.putShort(0x9291.toShort).putShort(2.toShort).putInt(10).putInt(88).putInt(0)
      val _        = exif.put(date.getBytes(StandardCharsets.US_ASCII)).put(0.toByte)
      val fraction = maybeFraction.getOrElse("").padTo(9, '\u0000')
      val _        = exif.put(fraction.getBytes(StandardCharsets.US_ASCII)).put(0.toByte)
      val segment  = ByteBuffer.allocate(108).put(0xff.toByte).put(0xe1.toByte).putShort(106.toShort).put(exif.array()).array()
      bytes.take(2) ++ segment ++ bytes.drop(2)

  private def buildPausedReader(
      reached: CountDownLatch,
      resumeLatch: CountDownLatch,
      readFails: Boolean = false,
      releaseFails: Boolean = false,
      constructionFails: Boolean = false,
      maybeSharedFailure: Option[CompletableFuture[Unit]] = None
  ) =
    ImageIOTestHelpers.register(classOf[ImageReaderSpi]) {
      val registry  = IIORegistry.getDefaultInstance
      val delegates = registry.getServiceProviders(classOf[ImageReaderSpi], true).asScala.toVector
      val jpeg      = delegates.find(_.getFormatNames.exists(_.equalsIgnoreCase("jpeg"))).getOrElse(fail("JDK JPEG provider missing"))
      ImageIOTestHelpers.buildReaderSpi(classOf[PausedReader], description = "Synchronized real JPEG reader")(jpeg.canDecodeInput) { provider =>
        if constructionFails then
          val _ = new DataInputStream(new ByteArrayInputStream(Array.emptyByteArray)).readByte()
        val delegate = Option(jpeg.createReaderInstance()).getOrElse(fail("JDK JPEG reader missing"))
        new PausedReader(
          provider,
          delegate,
          reached,
          resumeLatch,
          readFails = readFails,
          releaseFails = releaseFails,
          maybeSharedFailure = maybeSharedFailure
        )
      }
    }

  final private class PausedReader(
      provider: ImageReaderSpi,
      delegate: ImageReader,
      reached: CountDownLatch,
      resumeLatch: CountDownLatch,
      readFails: Boolean,
      releaseFails: Boolean,
      maybeSharedFailure: Option[CompletableFuture[Unit]]
  ) extends ImageReader(provider):
    override def read(index: Int, parameters: ImageReadParam): BufferedImage =
      reached.countDown()
      resumeLatch.await()
      maybeSharedFailure.foreach(_.join())
      if readFails then
        val _ = new DataInputStream(new ByteArrayInputStream(Array.emptyByteArray)).readByte()
      delegate.setInput(getInput)
      delegate.read(index, parameters)
    override def getNumImages(allowSearch: Boolean): Int                     = 1
    override def getWidth(index: Int): Int                                   = 3
    override def getHeight(index: Int): Int                                  = 2
    override def getImageTypes(index: Int): JavaIterator[ImageTypeSpecifier] =
      JavaList.of(ImageTypeSpecifier.createFromBufferedImageType(BufferedImage.TYPE_INT_RGB)).iterator()
    override def getStreamMetadata(): IIOMetadata          = delegate.getStreamMetadata()
    override def getImageMetadata(index: Int): IIOMetadata = delegate.getImageMetadata(index)
    override def dispose(): Unit                           =
      delegate.dispose()
      maybeSharedFailure.foreach(_.join())
      if releaseFails then
        val _ = ByteBuffer.allocate(0).get()

  private def buildDirectory =
    Resource.make(IO.blocking(Files.createTempDirectory(Path.of("target"), "originals-").toAbsolutePath)): root =>
      Resource.fromAutoCloseable(IO.blocking(Files.walk(root))).use: paths =>
        paths.iterator().asScala.toVector.reverse.traverse_(path => IO.blocking(Files.deleteIfExists(path)).void)
