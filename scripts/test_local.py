import contextlib
import hashlib
import os
import shutil
import signal
import socket
import sqlite3
import stat
import subprocess
import sys
import tarfile
import tempfile
import time
import unittest
import urllib.error
import urllib.request
from contextlib import closing
from pathlib import Path
from subprocess import CalledProcessError
from typing import IO, Any, cast
from unittest import mock

import local


class LocalStateComponentTest(unittest.TestCase):
    def test_should_state_directory_be_private_and_use_a_local_database(self) -> None:
        with tempfile.TemporaryDirectory() as temporary_directory:
            state = local.make_local_state(Path(temporary_directory))

            self.assertEqual(state.directory, Path(temporary_directory) / ".local")
            self.assertEqual(stat.S_IMODE(state.directory.stat().st_mode), 0o700)

    def test_should_instance_lock_reject_a_second_launcher_and_release_after_close(self) -> None:
        with tempfile.TemporaryDirectory() as temporary_directory:
            state = local.make_local_state(Path(temporary_directory))
            first_lock = local.acquire_instance_lock(state.lock)

            try:
                with self.assertRaises(local.AlreadyRunningError):
                    local.acquire_instance_lock(state.lock)
            finally:
                first_lock.close()

            second_lock = local.acquire_instance_lock(state.lock)
            second_lock.close()


class LocalRunnerComponentTest(unittest.TestCase):
    def setUp(self) -> None:
        seed = mock.patch.object(local, "seed_from_nas")
        self.seed = seed.start()
        self.addCleanup(seed.stop)

    def test_should_not_start_services_or_keep_a_partial_seed_when_restore_fails(self) -> None:
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            self.seed.side_effect = local.StartupError("No verified checkpoint")
            with (
                mock.patch.object(local, "check_prerequisites"),
                mock.patch.object(subprocess, "Popen") as start,
                self.assertRaisesRegex(local.StartupError, "No verified checkpoint"),
            ):
                local.run_local_backend(root, {})
            start.assert_not_called()
            state = local.make_local_state(root)
            self.assertEqual(list(state.directory.iterdir()), [state.lock])
            local.acquire_instance_lock(state.lock).close()

    def test_should_health_url_use_loopback_for_wildcard_bind_addresses(self) -> None:
        ipv4_url = local.build_health_url(host="0.0.0.0", port=8080)
        ipv6_url = local.build_health_url(host="::", port=8080)
        local_url = local.build_health_url(host="127.0.0.1", port=8080)

        self.assertEqual(ipv4_url, "http://127.0.0.1:8080/health")
        self.assertEqual(ipv6_url, "http://[::1]:8080/health")
        self.assertEqual(local_url, "http://127.0.0.1:8080/health")

    def test_should_preflight_check_required_tools_and_port_availability(self) -> None:
        with (
            mock.patch.object(shutil, "which", side_effect=["/usr/bin/java", "/usr/bin/sbt"]),
            mock.patch.object(local, "is_port_available", return_value=True),
        ):
            local.check_prerequisites(host="127.0.0.1", port=8080)

        with mock.patch.object(shutil, "which", return_value=None), self.assertRaises(local.PreflightError):
            local.check_prerequisites(host="127.0.0.1", port=8080)

        with (
            mock.patch.object(shutil, "which", side_effect=["/usr/bin/java", None]),
            self.assertRaises(local.PreflightError),
        ):
            local.check_prerequisites(host="127.0.0.1", port=8080)

        with (
            mock.patch.object(shutil, "which", return_value="/usr/bin/tool"),
            mock.patch.object(local, "is_port_available", return_value=False),
            self.assertRaises(local.PreflightError),
        ):
            local.check_prerequisites(host="127.0.0.1", port=8080)

    def test_should_readiness_wait_for_the_exact_health_response(self) -> None:
        process = mock.Mock()
        process.poll.return_value = None

        with (
            mock.patch.object(local, "is_backend_ready", side_effect=[False, True]),
            mock.patch.object(time, "sleep"),
        ):
            local.wait_for_readiness(process, url="http://127.0.0.1:8080/health")

        process.poll.assert_called()

    def test_should_page_check_require_successful_html(self) -> None:
        response = mock.MagicMock()
        response.__enter__.return_value = response
        response.status = 200
        response.headers.get_content_type.return_value = "text/html"

        with mock.patch.object(urllib.request, "urlopen", return_value=response):
            self.assertTrue(local.is_frontend_ready(url="http://127.0.0.1:5173"))

        response.status = 503
        with mock.patch.object(urllib.request, "urlopen", return_value=response):
            self.assertFalse(local.is_frontend_ready(url="http://127.0.0.1:5173"))

    def test_should_readiness_fail_if_process_exits_or_deadline_expires(self) -> None:
        exited_process = mock.Mock()
        exited_process.poll.return_value = 7

        with self.assertRaises(local.StartupError):
            local.wait_for_readiness(exited_process, url="http://127.0.0.1:8080/health")

        running_process = mock.Mock()
        running_process.poll.return_value = None
        with (
            mock.patch.object(time, "monotonic", side_effect=[0, 181]),
            mock.patch.object(local, "is_backend_ready", return_value=False),
            self.assertRaises(TimeoutError),
        ):
            local.wait_for_readiness(running_process, url="http://127.0.0.1:8080/health", timeout=180)

    def test_should_shutdown_terminate_the_process_group_and_escalate_if_needed(self) -> None:
        process = mock.Mock()
        process.pid = 42
        process.poll.return_value = None
        process.wait.return_value = 0

        with mock.patch.object(os, "killpg", side_effect=[None, ProcessLookupError]) as kill_process_group:
            local.stop_process_tree(process)

        self.assertEqual(kill_process_group.call_args_list, [mock.call(42, signal.SIGTERM), mock.call(42, 0)])

        stuck_process = mock.Mock()
        stuck_process.pid = 43
        stuck_process.poll.return_value = None
        with (
            mock.patch.object(os, "killpg") as kill_process_group,
            mock.patch.object(time, "monotonic", side_effect=[0, 11]),
        ):
            local.stop_process_tree(stuck_process)

        expected_signals = [mock.call(43, signal.SIGTERM), mock.call(43, 0), mock.call(43, signal.SIGKILL)]

        self.assertEqual(kill_process_group.call_args_list, expected_signals)

    def test_should_stop_surviving_descendants_even_after_the_group_leader_exits(self) -> None:
        child = (
            "import os, signal, time; signal.signal(signal.SIGTERM, signal.SIG_IGN); "
            "print(os.getpid(), flush=True); time.sleep(60)"
        )
        for leader_exited in (False, True):
            with self.subTest(leader_exited=leader_exited):
                leader = (
                    f"import subprocess, sys, time; subprocess.Popen([sys.executable, '-c', {child!r}]); "
                    + ("sys.exit(0)" if leader_exited else "time.sleep(60)")
                )
                process = subprocess.Popen(
                    [sys.executable, "-c", leader], start_new_session=True, stdout=subprocess.PIPE
                )
                try:
                    child_pid = int(cast("IO[bytes]", process.stdout).readline())
                    self.assertNotEqual(child_pid, process.pid)
                    if leader_exited:
                        process.wait(timeout=5)

                    with mock.patch.object(local, "PROCESS_SHUTDOWN_TIMEOUT_SECONDS", 0.2):
                        local.stop_process_tree(process)

                    output, _ = process.communicate(timeout=5)
                    self.assertEqual(output, b"")
                    self.assertIsNotNone(process.returncode)
                finally:
                    with contextlib.suppress(ProcessLookupError):
                        os.killpg(process.pid, signal.SIGKILL)
                    process.communicate(timeout=5)

    def test_should_launcher_pass_overrides_to_the_child_and_stop_it(self) -> None:
        for database_override in (None, "/isolated/album-year.sqlite"):
            with (
                self.subTest(database_override=database_override),
                tempfile.TemporaryDirectory() as temporary_directory,
            ):
                process = mock.Mock()
                process.pid = 44
                process.poll.return_value = None
                process.wait.return_value = 0
                environment = {"PHOTOGRAPHY_HOST": "0.0.0.0", "PHOTOGRAPHY_PORT": "8090"}
                if database_override is not None:
                    environment["PHOTOGRAPHY_SQLITE_PATH"] = database_override
                with (
                    mock.patch.object(local, "check_prerequisites") as check_prerequisites,
                    mock.patch.object(subprocess, "Popen", return_value=process) as start,
                    mock.patch.object(local, "wait_for_readiness") as ready,
                    mock.patch.object(local, "stop_process_tree") as stop,
                    mock.patch("builtins.print") as output,
                ):
                    result = local.run_local_backend(Path(temporary_directory), environment)

                state = local.make_local_state(Path(temporary_directory))
                next_lock = local.acquire_instance_lock(state.lock)
                next_lock.close()
                child_env = start.call_args.kwargs["env"]
                actual_database = Path(child_env["PHOTOGRAPHY_SQLITE_PATH"])

                self.assertEqual(result, 0)
                check_prerequisites.assert_called_once_with("0.0.0.0", 8090, None)
                self.assertEqual(start.call_args.args[0], ["sbt", "-batch", "run"])
                self.assertEqual(start.call_args.kwargs["cwd"], Path(temporary_directory) / "backend")
                self.assertTrue(start.call_args.kwargs["start_new_session"])
                self.assertEqual(start.call_args.kwargs["env"]["PHOTOGRAPHY_HOST"], "0.0.0.0")
                self.assertEqual(start.call_args.kwargs["env"]["PHOTOGRAPHY_PORT"], "8090")
                self.assertEqual(actual_database.name, "photography.db")
                self.assertEqual(actual_database.parent.parent, state.directory)
                self.assertEqual(Path(child_env["PHOTOGRAPHY_THUMBNAIL_ROOT"]), actual_database.parent / "thumbnails")
                self.assertFalse(actual_database.parent.exists())
                ready.assert_called_once_with(process, url="http://127.0.0.1:8090/health")
                stop.assert_called_once_with(process)
                output.assert_called_once_with("Photography backend ready at http://127.0.0.1:8090")

    def test_should_readiness_timeout_stop_the_child_and_release_the_lock(self) -> None:
        process = mock.Mock()
        process.pid = 46
        process.poll.return_value = None

        with tempfile.TemporaryDirectory() as temporary_directory:
            with (
                mock.patch.object(local, "check_prerequisites"),
                mock.patch.object(subprocess, "Popen", return_value=process),
                mock.patch.object(local, "wait_for_readiness", side_effect=TimeoutError("not ready")),
                mock.patch.object(local, "stop_process_tree") as stop,
                mock.patch("builtins.print"),
                self.assertRaises(TimeoutError),
            ):
                local.run_local_backend(Path(temporary_directory), environment={})

            stop.assert_called_once_with(process)
            state = local.make_local_state(Path(temporary_directory))
            next_lock = local.acquire_instance_lock(state.lock)
            next_lock.close()

    def test_should_preflight_failure_avoid_starting_the_backend(self) -> None:
        with (
            tempfile.TemporaryDirectory() as temporary_directory,
            mock.patch.object(local, "check_prerequisites", side_effect=local.PreflightError("port busy")),
            mock.patch.object(subprocess, "Popen") as start,
            self.assertRaises(local.PreflightError),
        ):
            local.run_local_backend(Path(temporary_directory), environment={})

        start.assert_not_called()

    def test_should_start_the_checked_out_frontend_alongside_the_backend(self) -> None:
        backend_process = mock.Mock()
        backend_process.pid = 47
        backend_process.poll.return_value = None
        frontend_process = mock.Mock()
        frontend_process.pid = 48
        frontend_process.poll.return_value = None

        for dependencies_present in (False, True):
            with (
                self.subTest(dependencies_present=dependencies_present),
                tempfile.TemporaryDirectory() as temporary_directory,
            ):
                frontend = Path(temporary_directory) / "frontend"
                frontend.mkdir()
                (frontend / "package.json").touch()
                if dependencies_present:
                    (frontend / "node_modules" / ".bin").mkdir(parents=True)
                    (frontend / "node_modules" / ".bin" / "vite").touch()
                environment = {"PHOTOGRAPHY_FRONTEND_PORT": "5174"}
                expected_preparation = [
                    mock.call(["npm", "ci"], cwd=frontend, env=mock.ANY, check=True),
                    mock.call(["npm", "run", "build"], cwd=frontend, env=mock.ANY, check=True),
                ]

                with (
                    mock.patch.object(local, "check_prerequisites") as check_prerequisites,
                    mock.patch.object(subprocess, "run") as preparation,
                    mock.patch.object(subprocess, "Popen", side_effect=[backend_process, frontend_process]) as start,
                    mock.patch.object(local, "wait_for_readiness") as ready,
                    mock.patch.object(local, "wait_for_services", return_value=0),
                    mock.patch.object(local, "stop_process_tree"),
                    mock.patch("builtins.print"),
                ):
                    result = local.run_local_backend(Path(temporary_directory), environment)

                self.assertEqual(result, 0)
                check_prerequisites.assert_called_once_with("127.0.0.1", 8080, 5174)
                self.assertEqual(preparation.call_args_list, expected_preparation)
                self.assertEqual(preparation.call_args.kwargs["env"]["PHOTOGRAPHY_FRONTEND_PORT"], "5174")
                self.assertEqual(start.call_count, 2)
                self.assertEqual(start.call_args_list[1].args[0][0:3], ["npm", "run", "dev"])
                self.assertEqual(start.call_args_list[1].kwargs["cwd"], frontend)
                vite_target = start.call_args_list[1].kwargs["env"]["VITE_API_TARGET"]
                self.assertEqual(vite_target, "http://127.0.0.1:8080")
                self.assertEqual(ready.call_count, 2)
                self.assertEqual(ready.call_args_list[1].kwargs["service_name"], "Frontend")

    def test_should_preparation_failure_stop_startup_and_release_the_lock(self) -> None:
        for command in (["npm", "ci"], ["npm", "run", "build"]):
            with self.subTest(command=command), tempfile.TemporaryDirectory() as temporary_directory:
                root = Path(temporary_directory)
                frontend = root / "frontend"
                frontend.mkdir()
                (frontend / "package.json").touch()
                failure = CalledProcessError(1, command)
                outcomes = [failure] if command == ["npm", "ci"] else [None, failure]

                with (
                    mock.patch.object(local, "check_prerequisites"),
                    mock.patch.object(subprocess, "run", side_effect=outcomes),
                    mock.patch.object(subprocess, "Popen") as start,
                    self.assertRaises(CalledProcessError) as raised,
                ):
                    local.run_local_backend(root, {})

                self.assertIs(raised.exception, failure)
                start.assert_not_called()
                next_lock = local.acquire_instance_lock(root / ".local" / "photography.lock")
                next_lock.close()

    def test_should_main_report_preparation_failure_without_starting_services(self) -> None:
        failure = CalledProcessError(1, ["npm", "ci"])

        with (
            mock.patch.object(local, "run_local_backend", side_effect=failure),
            mock.patch("builtins.print") as output,
        ):
            result = local.main()

        self.assertEqual(result, 1)
        output.assert_called_once_with(f"Error: {failure}", file=sys.stderr)

    def test_should_sigterm_stop_the_child_and_remove_the_seed(self) -> None:
        process = mock.Mock()
        process.wait.side_effect = lambda: signal.raise_signal(signal.SIGTERM)
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            run = local.run_local_backend
            with (
                mock.patch.object(local, "run_local_backend", side_effect=lambda _: run(root, {})),
                mock.patch.object(local, "check_prerequisites"),
                mock.patch.object(local, "wait_for_readiness"),
                mock.patch.object(subprocess, "Popen", return_value=process),
                mock.patch.object(local, "stop_process_tree") as stop,
                mock.patch("builtins.print"),
                self.assertRaises(SystemExit) as terminated,
            ):
                local.main()
            self.assertEqual(terminated.exception.code, 143)
            stop.assert_called_once_with(process)
            self.assertFalse(self.seed.call_args.args[0].exists())

    def test_should_interruption_stop_the_child_and_release_the_lock(self) -> None:
        process = mock.Mock()
        process.pid = 45
        process.poll.return_value = None
        process.wait.side_effect = KeyboardInterrupt()

        with tempfile.TemporaryDirectory() as temporary_directory:
            with (
                mock.patch.object(local, "check_prerequisites"),
                mock.patch.object(subprocess, "Popen", return_value=process),
                mock.patch.object(local, "wait_for_readiness"),
                mock.patch.object(local, "stop_process_tree") as stop,
                mock.patch("builtins.print"),
                self.assertRaises(KeyboardInterrupt),
            ):
                local.run_local_backend(Path(temporary_directory), environment={})

            stop.assert_called_once_with(process)
            state = local.make_local_state(Path(temporary_directory))
            next_lock = local.acquire_instance_lock(state.lock)
            next_lock.close()


class NasSeedComponentTest(unittest.TestCase):
    def test_should_choose_the_newest_verified_app_archive_even_if_another_app_failed(self) -> None:
        run = subprocess.run
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            for name, stopped in (
                ("ab_20261124_060001", False),
                ("ab_20261123_060001-failed", True),
                ("ab_20261116_060001", True),
            ):
                backup = root / name
                backup.mkdir()
                (backup / "album-layout-studio.tar.gz").write_text(name)
                stop = "[album-layout-studio] Stopping album-layout-studio...  done!\n" if stopped else ""
                (backup / "backup.log").write_text(stop + "[album-layout-studio] Verification ended without issues\n")
            seed = root / "seed"
            seed.mkdir()

            def execute_remote(command: list[str], **kwargs: Any) -> subprocess.CompletedProcess[bytes]:
                self.assertEqual(command[-2], "backup-host")
                return run(["sh", "-c", command[-1]], **kwargs)

            with (
                mock.patch.object(subprocess, "run", side_effect=execute_remote),
                mock.patch.object(local, "restore_checkpoint") as restore,
            ):
                def verify_selection(archive: Path, destination: Path) -> None:
                    self.assertEqual(archive.read_text(), "ab_20261123_060001-failed")
                    self.assertEqual(destination, seed)

                restore.side_effect = verify_selection
                local.seed_from_nas(
                    seed, {"PHOTOGRAPHY_NAS_HOST": "backup-host", "PHOTOGRAPHY_NAS_BACKUPS": str(root)}
                )

            restore.assert_called_once()
            self.assertEqual(list(seed.iterdir()), [])

    def test_should_restore_the_database_and_thumbnails_from_the_same_checkpoint(self) -> None:
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            source = root / "source.sqlite"
            location = "00000000-0000-0000-0000-000000000001"
            with closing(sqlite3.connect(source)) as database, database:
                database.execute("CREATE TABLE album (name TEXT)")
                database.execute("INSERT INTO album VALUES ('From NAS')")
                database.execute("CREATE TABLE photo (thumbnail TEXT, thumbnail_version TEXT, thumbnail_bytes INTEGER)")
                version = hashlib.sha256(b"preview").hexdigest()
                database.execute("INSERT INTO photo VALUES (?, ?, ?)", (location, version, 7))
            thumbnail = root / "preview.jpg"
            thumbnail.write_bytes(b"preview")
            checkpoint = root / "checkpoint.tar.gz"
            with tarfile.open(checkpoint, "w:gz") as archive:
                archive.add(source, arcname="/mnt/user/appdata/photography/data/photography.db")
                archive.add(thumbnail, arcname=f"/mnt/user/appdata/photography/thumbnails/{location}.jpg")
            destination = root / "run"
            destination.mkdir()
            local.restore_checkpoint(checkpoint, destination)
            with closing(sqlite3.connect(destination / "photography.db")) as database, database:
                self.assertEqual(database.execute("SELECT name FROM album").fetchone(), ("From NAS",))
            self.assertEqual((destination / "thumbnails" / f"{location}.jpg").read_bytes(), b"preview")

            truncated = root / "truncated.tar.gz"
            truncated.write_bytes(checkpoint.read_bytes()[:-4])
            destination = root / "truncated"
            destination.mkdir()
            with self.assertRaises(EOFError):
                local.restore_checkpoint(truncated, destination)

            for case in ("missing", "mismatched"):
                with self.subTest(case=case):
                    with tarfile.open(checkpoint, "w:gz") as archive:
                        archive.add(source, arcname="mnt/user/appdata/photography/data/photography.db")
                        directory = tarfile.TarInfo("mnt/user/appdata/photography/thumbnails")
                        directory.type = tarfile.DIRTYPE
                        archive.addfile(directory)
                        if case == "mismatched":
                            thumbnail.write_bytes(b"invalid")
                            archive.add(thumbnail, arcname=f"mnt/user/appdata/photography/thumbnails/{location}.jpg")
                    destination = root / case
                    destination.mkdir()
                    error = FileNotFoundError if case == "missing" else local.StartupError
                    with self.assertRaises(error):
                        local.restore_checkpoint(checkpoint, destination)



CHECKPOINT = "mnt/user/appdata/photography"
LOCATION = "00000000-0000-0000-0000-000000000001"


class CheckpointValidationComponentTest(unittest.TestCase):
    def setUp(self) -> None:
        temporary_directory = tempfile.TemporaryDirectory()
        self.addCleanup(temporary_directory.cleanup)
        self.root = Path(temporary_directory.name)

    def database(self, location: str) -> Path:
        path = self.root / f"{location}.sqlite"
        with closing(sqlite3.connect(path)) as database, database:
            database.execute("CREATE TABLE album (name TEXT)")
            database.execute("CREATE TABLE photo (thumbnail TEXT, thumbnail_version TEXT, thumbnail_bytes INTEGER)")
            version = hashlib.sha256(b"preview").hexdigest()
            database.execute("INSERT INTO photo VALUES (?, ?, ?)", (location, version, 7))
        return path

    def restore(self, entries: list[tuple[str, Path | None]]) -> None:
        checkpoint = self.root / "checkpoint.tar.gz"
        with tarfile.open(checkpoint, "w:gz") as archive:
            for name, source in entries:
                if source is None:
                    directory = tarfile.TarInfo(name)
                    directory.type = tarfile.DIRTYPE
                    archive.addfile(directory)
                else:
                    archive.add(source, arcname=name)
        destination = self.root / "run"
        shutil.rmtree(destination, ignore_errors=True)
        destination.mkdir()
        local.restore_checkpoint(checkpoint, destination)

    def thumbnail(self) -> Path:
        path = self.root / "preview.jpg"
        path.write_bytes(b"preview")
        return path

    def test_should_ignore_entries_outside_the_service_data(self) -> None:
        self.restore(
            [
                ("unrelated/file", self.thumbnail()),
                (f"{CHECKPOINT}/data/notes.txt", self.thumbnail()),
                (f"{CHECKPOINT}/data/photography.db", self.database(LOCATION)),
                (f"{CHECKPOINT}/thumbnails/{LOCATION}.jpg", self.thumbnail()),
            ]
        )

        self.assertEqual(sorted(path.name for path in (self.root / "run").iterdir()), ["photography.db", "thumbnails"])

    def test_should_reject_unsafe_duplicate_or_incomplete_checkpoints(self) -> None:
        database = self.database(LOCATION)
        thumbnail = self.thumbnail()
        cases: tuple[tuple[list[tuple[str, Path | None]], str], ...] = (
            ([(f"{CHECKPOINT}/thumbnails/nested/{LOCATION}.jpg", thumbnail)], "Unexpected NAS thumbnail path"),
            (
                [(f"{CHECKPOINT}/data/photography.db", database), (f"{CHECKPOINT}/data/photography.db", database)],
                "Invalid or duplicate",
            ),
            ([(f"{CHECKPOINT}/thumbnails", None)], "does not contain both"),
            ([(f"{CHECKPOINT}/data/photography.db", database)], "does not contain both"),
            (
                [
                    (f"{CHECKPOINT}/data/photography.db", self.database("not-a-uuid")),
                    (f"{CHECKPOINT}/thumbnails", None),
                ],
                "Invalid thumbnail location",
            ),
        )
        for entries, message in cases:
            with self.subTest(message=message), self.assertRaisesRegex(local.StartupError, message):
                self.restore(entries)

    def test_should_reject_a_database_that_fails_integrity_checks(self) -> None:
        connection = mock.Mock()
        connection.execute.return_value.fetchall.return_value = [("*** in database main ***",)]
        entries = [(f"{CHECKPOINT}/data/photography.db", self.database(LOCATION)), (f"{CHECKPOINT}/thumbnails", None)]

        with (
            mock.patch.object(sqlite3, "connect", return_value=connection),
            self.assertRaisesRegex(local.StartupError, "integrity"),
        ):
            self.restore(entries)

    def test_should_seed_fail_when_no_checkpoint_is_found_or_the_transfer_fails(self) -> None:
        cases: tuple[tuple[object, type[Exception], str], ...] = (
            (None, local.StartupError, "No verified"),
            (CalledProcessError(255, "ssh"), local.StartupError, "Could not restore NAS checkpoint"),
        )
        for outcome, error, message in cases:
            with (
                self.subTest(message=message),
                mock.patch.object(subprocess, "run", side_effect=[outcome]),
                self.assertRaisesRegex(error, message),
            ):
                local.seed_from_nas(self.root, {})
            self.assertFalse((self.root / "checkpoint.tar.gz").exists())


class PreflightComponentTest(unittest.TestCase):
    def test_should_port_check_reject_bound_ports_and_unresolvable_hosts(self) -> None:
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            listener.listen()
            port = listener.getsockname()[1]

            self.assertFalse(local.is_port_available("127.0.0.1", port))
        self.assertTrue(local.is_port_available("127.0.0.1", port))
        self.assertFalse(local.is_port_available("host.invalid", port))

    def test_should_frontend_preflight_require_npm_and_a_distinct_free_port(self) -> None:
        cases = ((None, 5173, "'npm'"), ("/usr/bin/npm", 8080, "Frontend port 8080"))
        for npm, frontend_port, message in cases:
            with (
                self.subTest(message=message),
                mock.patch.object(shutil, "which", side_effect=["/usr/bin/java", "/usr/bin/sbt", npm]),
                mock.patch.object(local, "is_port_available", return_value=True),
                self.assertRaisesRegex(local.PreflightError, message),
            ):
                local.check_prerequisites("127.0.0.1", 8080, frontend_port)

        with (
            mock.patch.object(shutil, "which", return_value="/usr/bin/tool"),
            mock.patch.object(local, "is_port_available", return_value=True) as available,
        ):
            local.check_prerequisites("127.0.0.1", 8080, 5173)
        self.assertEqual(available.call_args_list, [mock.call("127.0.0.1", 8080), mock.call("127.0.0.1", 5173)])

    def test_should_port_settings_accept_defaults_and_reject_invalid_values(self) -> None:
        self.assertEqual(local.parse_port({}, "PHOTOGRAPHY_PORT", 8080), 8080)
        self.assertEqual(local.parse_port({"PHOTOGRAPHY_PORT": "65535"}, "PHOTOGRAPHY_PORT", 8080), 65535)
        for value in ("http", "0", "65536"):
            with (
                self.subTest(value=value),
                self.assertRaisesRegex(local.PreflightError, "PHOTOGRAPHY_PORT must be an integer in 1..65535"),
            ):
                local.parse_port({"PHOTOGRAPHY_PORT": value}, "PHOTOGRAPHY_PORT", 8080)


class ServiceLifecycleComponentTest(unittest.TestCase):
    def response(self, status: int, content_type: str, body: bytes) -> mock.MagicMock:
        response = mock.MagicMock()
        response.__enter__.return_value = response
        response.status = status
        response.headers.get_content_type.return_value = content_type
        response.read.return_value = body
        return response

    def test_should_backend_be_ready_only_for_the_exact_health_response(self) -> None:
        cases = (
            (self.response(200, "application/json", b'{"status": "ok"}'), True),
            (self.response(200, "application/json", b'{"status": "starting"}'), False),
            (self.response(200, "text/plain", b'{"status": "ok"}'), False),
            (self.response(200, "application/json", b"not json"), False),
            (urllib.error.URLError("refused"), False),
        )
        for outcome, ready in cases:
            with self.subTest(outcome=outcome), mock.patch.object(urllib.request, "urlopen", side_effect=[outcome]):
                self.assertEqual(local.is_backend_ready("http://127.0.0.1:8080/health"), ready)

    def test_should_frontend_not_be_ready_when_unreachable(self) -> None:
        with mock.patch.object(urllib.request, "urlopen", side_effect=ConnectionRefusedError()):
            self.assertFalse(local.is_frontend_ready("http://127.0.0.1:5173"))

    def test_should_shutdown_reap_a_process_group_that_already_exited(self) -> None:
        process = mock.Mock()
        process.pid = 49

        with mock.patch.object(os, "killpg", side_effect=ProcessLookupError) as kill_process_group:
            local.stop_process_tree(process)

        kill_process_group.assert_called_once_with(49, signal.SIGTERM)
        process.wait.assert_called_once_with()

    def test_should_service_wait_return_backend_status_and_fail_when_frontend_exits(self) -> None:
        backend = mock.Mock()
        frontend = mock.Mock()
        backend.poll.side_effect = [None, 3]
        frontend.poll.return_value = None
        with mock.patch.object(time, "sleep") as sleep:
            self.assertEqual(local.wait_for_services(backend, frontend), 3)
        sleep.assert_called_once_with(1)

        backend.poll.side_effect = None
        backend.poll.return_value = None
        frontend.poll.return_value = 2
        with self.assertRaisesRegex(local.StartupError, "Frontend exited with status 2"):
            local.wait_for_services(backend, frontend)

    def test_should_main_report_interruption_as_status_130(self) -> None:
        with mock.patch.object(local, "run_local_backend", side_effect=KeyboardInterrupt):
            self.assertEqual(local.main(), 130)


if __name__ == "__main__":
    unittest.main()
