import io
import shutil
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest import mock

import copy_photo_metadata

IMAGE_TAGS = {"Make": "Fujifilm", "Model": "X-T5", "DateTimeOriginal": "2026:05:01 10:00:00"}
VIDEO_TAGS = {
    "Make": "Fujifilm",
    "Model": "X-T5",
    "ExposureTime": "1/250",
    "FNumber": "4.0",
    "ISO": "",
    "FocalLength": "23.0 mm",
    "LensModel": "",
    "DateTimeOriginal": "2026:05:01 10:00:00",
}


class FakeExifTool:
    def __init__(self, tags: dict[Path, dict[str, str]]) -> None:
        self.tags = tags
        self.broken_tag: str | None = None
        self.failure: tuple[int, str, str] | None = None

    def run(self, command: list[str], **_: object) -> subprocess.CompletedProcess[str]:
        if self.failure is not None:
            returncode, stdout, stderr = self.failure
            return subprocess.CompletedProcess(command, returncode, stdout, stderr)
        arguments = command[1:]
        if arguments[0] == "-s3":
            value = self.tags[Path(arguments[2])].get(arguments[1].removeprefix("-"), "")
            return subprocess.CompletedProcess(command, 0, f"{value}\n", "")
        source = self.tags[Path(arguments[1])]
        target_path = Path(arguments[-1])
        target = self.tags[target_path]
        if "-EXIF:all" in arguments:
            target.update({tag: source.get(tag, "") for tag in IMAGE_TAGS})
        for assignment in arguments[2:-2]:
            target_tag, _separator, source_tag = assignment.removeprefix("-").partition("<")
            if source_tag:
                target[target_tag] = source[source_tag]
        if self.broken_tag is not None:
            target[self.broken_tag] = "changed"
        target_path.write_bytes(b"rewritten")
        return subprocess.CompletedProcess(command, 0, "", "")


class CopyPhotoMetadataComponentTest(unittest.TestCase):
    def setUp(self) -> None:
        temporary_directory = tempfile.TemporaryDirectory()
        self.addCleanup(temporary_directory.cleanup)
        self.root = Path(temporary_directory.name)
        self.source = self.root / "photo.JPG"
        self.source.write_bytes(b"photo")
        self.exiftool = FakeExifTool({})
        which = mock.patch.object(shutil, "which", return_value="/usr/bin/exiftool")
        run = mock.patch.object(subprocess, "run", side_effect=self.exiftool.run)
        which.start()
        self.exiftool_run = run.start()
        self.addCleanup(mock.patch.stopall)

    def target(self, name: str, tags: dict[str, str]) -> Path:
        path = self.root / name
        path.write_bytes(b"original")
        self.exiftool.tags[path] = dict(tags)
        return path

    def main(self, *arguments: Path) -> tuple[int, str, str]:
        stdout, stderr = io.StringIO(), io.StringIO()
        with (
            mock.patch.object(sys, "argv", ["copy_photo_metadata.py", *map(str, arguments)]),
            redirect_stdout(stdout),
            redirect_stderr(stderr),
        ):
            status = copy_photo_metadata.main()
        return status, stdout.getvalue(), stderr.getvalue()

    def test_should_copy_capture_metadata_to_an_image_and_keep_its_pixels_and_software(self) -> None:
        self.exiftool.tags[self.source] = {**IMAGE_TAGS, "Software": "Camera"}
        target = self.target("stack.tif", {"ImageWidth": "6000", "ImageHeight": "4000", "Software": "Stacker"})

        status, stdout, stderr = self.main(self.source, target)

        self.assertEqual((status, stderr), (0, ""))
        self.assertIn("Copied metadata", stdout)
        expected = {**IMAGE_TAGS, "ImageWidth": "6000", "ImageHeight": "4000", "Software": "Stacker"}
        self.assertEqual(self.exiftool.tags[target], expected)

    def test_should_copy_present_capture_tags_to_a_video_with_the_preferred_capture_date(self) -> None:
        preserved = {"QuickTime:CreateDate": "2026:05:02 08:00:00", "Duration": "12 s"}
        for create_date in ("", "2026:05:01 09:59:58"):
            with self.subTest(create_date=create_date):
                self.exiftool.tags[self.source] = {**VIDEO_TAGS, "XMP-xmp:CreateDate": create_date}
                target = self.target("clip.mov", preserved)

                status, _, stderr = self.main(self.source, target)

                expected_date = create_date or VIDEO_TAGS["DateTimeOriginal"]
                self.assertEqual((status, stderr), (0, ""))
                self.assertEqual(self.exiftool.tags[target]["UserData:DateTimeOriginal"], expected_date)
                self.assertEqual(self.exiftool.tags[target]["XMP-exif:DateTimeOriginal"], expected_date)
                self.assertEqual(self.exiftool.tags[target]["XMP-exif:FocalLength"], "23.0 mm")
                self.assertNotIn("XMP-exifEX:LensModel", self.exiftool.tags[target])
                self.assertEqual({tag: self.exiftool.tags[target][tag] for tag in preserved}, preserved)

    def test_should_restore_the_target_when_verification_fails(self) -> None:
        image = {"ImageWidth": "1", "ImageHeight": "1", "Software": "Stacker"}
        video = {"QuickTime:CreateDate": "2026:05:02 08:00:00", "Duration": "12 s"}
        cases = (
            ("stack.jpg", image, "Make", "verification failed for Make"),
            ("stack.jpg", image, "Software", "Target Software unexpectedly changed"),
            ("clip.mp4", video, "UserData:Model", "verification failed for UserData:Model"),
            ("clip.mp4", video, "Duration", "Video Duration unexpectedly changed"),
        )
        self.exiftool.tags[self.source] = {**VIDEO_TAGS, "XMP-xmp:CreateDate": ""}
        for name, tags, broken_tag, message in cases:
            with self.subTest(message=message):
                target = self.target(name, tags)
                self.exiftool.broken_tag = broken_tag

                status, _, stderr = self.main(self.source, target)

                self.assertEqual(status, 1)
                self.assertIn(message, stderr)
                self.assertEqual(target.read_bytes(), b"original")

    def test_should_reject_invalid_paths_before_running_exiftool(self) -> None:
        target = self.target("clip.m4v", {})
        unsupported_source = self.root / "photo.gif"
        unsupported_source.write_bytes(b"photo")
        unsupported_target = self.target("clip.avi", {})
        cases = (
            (self.root / "missing.jpg", target, "Source photo does not exist"),
            (self.source, self.root / "missing.mov", "Target file does not exist"),
            (self.source, self.source, "must be different files"),
            (unsupported_source, target, "Unsupported source photo type: .gif"),
            (self.source, unsupported_target, "Unsupported target type: .avi"),
        )
        for source, candidate, message in cases:
            with self.subTest(message=message):
                status, _, stderr = self.main(source, candidate)

                self.assertEqual(status, 1)
                self.assertIn(message, stderr)
        self.exiftool_run.assert_not_called()

    def test_should_fail_without_changes_when_exiftool_is_missing_or_reports_a_problem(self) -> None:
        target = self.target("stack.jpeg", {})
        cases = (
            (None, None, "ExifTool was not found on PATH"),
            ("/usr/bin/exiftool", (0, "", "Warning: minor issue"), "Warning: minor issue"),
            ("/usr/bin/exiftool", (1, "File format error", ""), "File format error"),
            ("/usr/bin/exiftool", (2, "", ""), "ExifTool exited with status 2"),
        )
        for executable, failure, message in cases:
            with self.subTest(message=message), mock.patch.object(shutil, "which", return_value=executable):
                self.exiftool.failure = failure

                status, _, stderr = self.main(self.source, target)

                self.assertEqual(status, 1)
                self.assertIn(message, stderr)
                self.assertEqual(target.read_bytes(), b"original")


if __name__ == "__main__":
    unittest.main()
