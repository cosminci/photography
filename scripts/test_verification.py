import json
import os
import shutil
import subprocess
import tempfile
import tomllib
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ZERO = "0" * 40


class VerificationSeamIntegrationTest(unittest.TestCase):
    def test_should_block_release_when_tag_or_registry_check_fails(self) -> None:
        cases = (
            (0, 200, "public", 404, "Git tag v2026.11.29 already exists"),
            (128, 200, "public", 404, "Git tag lookup failed"),
            (1, 403, "public", 404, "Package lookup failed: HTTP 403"),
            (1, 200, "private", 404, "Set the existing"),
            (1, 200, "public", 200, "Version 2026.11.29 is already published"),
            (1, 200, "public", 503, "GHCR lookup failed: HTTP 503"),
        )
        for git_status, package_status, visibility, manifest_status, error in cases:
            with self.subTest(error=error):
                result = self.check_release(git_status, package_status, visibility, manifest_status)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(error, result.stderr)

    def test_should_allow_release_when_package_or_manifest_is_missing(self) -> None:
        for package_status, manifest_status in ((404, 503), (200, 404)):
            with self.subTest(package_status=package_status):
                result = self.check_release(1, package_status, "public", manifest_status)
                self.assertEqual(result.returncode, 0, result.stderr)

    def check_release(
        self, git_status: int, package_status: int, visibility: str, manifest_status: int
    ) -> subprocess.CompletedProcess[str]:
        with tempfile.TemporaryDirectory() as temporary:
            tools = Path(temporary)
            (tools / "git").write_text('#!/bin/bash\nexit "$TEST_GIT_STATUS"\n')
            (tools / "curl").write_text(
                """#!/bin/bash
set -eu
for argument; do url=$argument; done
case "$url" in
  https://api.github.com/*)
    printf '{"visibility":"%s"}' "$TEST_VISIBILITY" > "$3"
    printf '%s' "$TEST_PACKAGE_STATUS"
    ;;
  https://ghcr.io/token) printf '{"token":"fixture-registry-token"}' ;;
  https://ghcr.io/v2/*) printf '%s' "$TEST_MANIFEST_STATUS" ;;
  *) exit 99 ;;
esac
"""
            )
            for name in ("git", "curl"):
                (tools / name).chmod(0o700)
            environment = {
                **os.environ,
                "PATH": f"{tools}{os.pathsep}{os.environ['PATH']}",
                "GITHUB_TOKEN": "fixture-token",
                "GITHUB_ACTOR": "fixture-actor",
                "TEST_GIT_STATUS": str(git_status),
                "TEST_PACKAGE_STATUS": str(package_status),
                "TEST_VISIBILITY": visibility,
                "TEST_MANIFEST_STATUS": str(manifest_status),
            }
            return subprocess.run(
                ["bash", str(ROOT / "scripts/check_release"), "2026.11.29"],
                cwd=tools,
                env=environment,
                text=True,
                capture_output=True,
                check=False,
            )

    def test_should_ci_and_push_use_the_same_verification_entrypoint(self) -> None:
        workflow = (ROOT / ".github/workflows/build.yml").read_text()
        hook = (ROOT / ".githooks/pre-push").read_text()

        self.assertIn('bash scripts/verify "origin/${GITHUB_BASE_REF}"', workflow)
        self.assertIn("scripts/verify", hook)
        self.assertNotIn("dagger call verify", workflow)

    def test_should_pin_the_host_dagger_cli_to_the_module_engine_version(self) -> None:
        tools = tomllib.loads((ROOT / ".mise.toml").read_text())["tools"]
        module = json.loads((ROOT / "dagger.json").read_text())

        self.assertEqual(f"v{tools['dagger']}", module["engineVersion"])

    def test_should_run_every_shared_gate_for_documentation_only_changes(self) -> None:
        repository, environment, base = self.build_repository()
        (repository / "a document.md").write_text("One complete paragraph.\n")
        head = self.commit(repository)
        expected_commands = [
            "npm ci --prefix .dagger --no-audit --no-fund",
            "dagger develop",
            "npm --prefix .dagger run verify",
            f"dagger call verify --base={base}",
        ]

        result = self.push(repository, environment, (head, base))

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((repository / "commands").read_text().splitlines(), expected_commands)

    def test_should_block_each_failed_gate_without_running_later_gates(self) -> None:
        for failed_command in (
            "npm ci --prefix .dagger --no-audit --no-fund",
            "dagger develop",
            "npm --prefix .dagger run verify",
            "dagger call verify",
        ):
            with self.subTest(failed_command=failed_command):
                repository, environment, base = self.build_repository()
                environment["FAIL_COMMAND"] = failed_command
                head = self.commit(repository)

                result = self.push(repository, environment, (head, base))

                self.assertNotEqual(result.returncode, 0, result.stderr)
                commands = (repository / "commands").read_text().splitlines()
                self.assertTrue(commands[-1].startswith(failed_command), commands)

    def test_should_verify_with_a_restored_cache_without_exporting_it(self) -> None:
        repository, environment, base = self.build_repository()
        snapshot = repository / "snapshot"
        snapshot.mkdir()
        environment["ACTIONS_BUILD_CACHE"] = str(snapshot)
        environment["ACTIONS_BUILD_CACHE_RESTORE_ONLY"] = "true"
        environment["GITHUB_OUTPUT"] = str(repository / "outputs")

        result = subprocess.run(
            ["bash", "scripts/verify", "--all"],
            cwd=repository,
            env=environment,
            text=True,
            capture_output=True,
            check=False,
        )

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(
            (repository / "commands").read_text().splitlines()[-1],
            f"dagger call verify-cached --state={snapshot} --base={base} --all sync",
        )
        self.assertFalse((repository / "outputs").exists())

    def test_should_reject_wrapped_markdown_before_building(self) -> None:
        repository, environment, base = self.build_repository()
        (repository / "a document.md").write_text("A paragraph\ncontinued here.\n")
        head = self.commit(repository)

        result = self.push(repository, environment, (head, base))

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("prose continues physical line", result.stderr)
        self.assertFalse((repository / "commands").exists())

    def test_should_check_outgoing_main_against_the_remote_old_commit(self) -> None:
        repository, environment, base = self.build_repository()
        (repository / "root.txt").write_text("first change\n")
        first_head = self.commit(repository)
        (repository / "root.txt").write_text("second change\n")
        head = self.commit(repository)
        self.git(repository, "update-ref", "refs/remotes/origin/main", first_head)

        result = self.push(repository, environment, (head, base))

        self.assertEqual(result.returncode, 0, result.stderr)
        commands = (repository / "commands").read_text().splitlines()
        self.assertEqual(commands[-1], f"dagger call verify --base={base}")

    def test_should_use_the_target_remotes_main_for_a_feature_branch(self) -> None:
        repository, environment, _ = self.build_repository()
        personal_base = self.commit(repository)
        self.git(repository, "update-ref", "refs/remotes/personal/main", personal_base)
        head = self.commit(repository)

        result = self.push(repository, environment, (head, ZERO), "feature/test")

        self.assertEqual(result.returncode, 0, result.stderr)
        commands = (repository / "commands").read_text().splitlines()
        self.assertEqual(commands[-1], f"dagger call verify --base={personal_base}")

    def test_should_reject_a_revision_other_than_the_checked_out_head(self) -> None:
        repository, environment, base = self.build_repository()
        self.commit(repository)

        result = self.push(repository, environment, (base, base))

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("checked-out HEAD", result.stderr)
        self.assertFalse((repository / "commands").exists())

    def test_should_reject_uncommitted_source_changes(self) -> None:
        for source_state in ("tracked", "untracked"):
            with self.subTest(source_state=source_state):
                repository, environment, base = self.build_repository()
                head = self.commit(repository)
                path = ".githooks/pre-push" if source_state == "tracked" else "backend/untracked.scala"
                source_file = repository / path
                source_file.parent.mkdir(parents=True, exist_ok=True)
                source_file.write_text("uncommitted source\n")

                result = self.push(repository, environment, (head, base))

                self.assertNotEqual(result.returncode, 0)
                self.assertIn("uncommitted", result.stderr)
                self.assertFalse((repository / "commands").exists())

    def test_should_allow_deletion_without_building(self) -> None:
        repository, environment, base = self.build_repository()

        result = self.push(repository, environment, (ZERO, base))

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse((repository / "commands").exists())

    def test_should_allow_ignored_local_evidence_and_deleted_markdown(self) -> None:
        repository, environment, _ = self.build_repository()
        (repository / ".gitignore").write_text(".agent-work/\n")
        document = repository / "old document.md"
        document.write_text("A retired\nwrapped paragraph.\n")
        base = self.commit(repository)
        document.unlink()
        head = self.commit(repository)
        evidence = repository / ".agent-work/evidence.txt"
        evidence.parent.mkdir()
        evidence.write_text("Local verification evidence.\n")

        result = self.push(repository, environment, (head, base))

        self.assertEqual(result.returncode, 0, result.stderr)
        commands = (repository / "commands").read_text().splitlines()
        self.assertEqual(commands[-1], f"dagger call verify --base={base}")

    def test_should_verify_each_update_without_consuming_the_next_record(self) -> None:
        repository, environment, base = self.build_repository()
        (repository / ".gitignore").write_text("commands\n")
        tool = repository / "bin/dagger"
        tool.write_text(tool.read_text() + 'cat >/dev/null\n')
        head = self.commit(repository)
        update = f"refs/heads/main {head} refs/heads/main {base}\n"

        result = subprocess.run(
            ["bash", ".githooks/pre-push", "origin", "unused"],
            input=update + update,
            cwd=repository,
            env=environment,
            text=True,
            capture_output=True,
            check=False,
        )

        self.assertEqual(result.returncode, 0, result.stderr)
        commands = (repository / "commands").read_text().splitlines()
        self.assertEqual(commands.count(f"dagger call verify --base={base}"), 2)

    def test_should_fail_when_the_verification_base_is_missing_or_invalid(self) -> None:
        for arguments in ([], ["missing-ref"]):
            with self.subTest(arguments=arguments):
                repository, environment, _ = self.build_repository()

                result = subprocess.run(
                    ["bash", "scripts/verify", *arguments],
                    cwd=repository,
                    env=environment,
                    text=True,
                    capture_output=True,
                    check=False,
                )

                self.assertNotEqual(result.returncode, 0)
                self.assertTrue(result.stderr)
                self.assertFalse((repository / "commands").exists())

    def build_repository(self) -> tuple[Path, dict[str, str], str]:
        temporary_directory = tempfile.TemporaryDirectory()
        self.addCleanup(temporary_directory.cleanup)
        repository = Path(temporary_directory.name)
        for path in (
            ".githooks/pre-push",
            ".agents/skills/agentic-engineering/scripts/check_markdown_wrapping.py",
            "scripts/verify",
        ):
            target = repository / path
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(ROOT / path, target)
        self.git(repository, "init", "-b", "main")
        base = self.commit(repository)
        self.git(repository, "update-ref", "refs/remotes/origin/main", base)
        commands = repository / "bin"
        commands.mkdir()
        tool = (
            "#!/bin/sh\n"
            'command="$(basename "$0") $*"\n'
            'printf "%s\\n" "$command" >> "$COMMAND_LOG"\n'
            'case "$command" in "${FAIL_COMMAND:-never}"*) exit 17 ;; esac\n'
        )
        for name in ("npm", "dagger"):
            executable = commands / name
            executable.write_text(tool)
            executable.chmod(0o755)
        environment = {
            **os.environ,
            "PATH": f"{commands}:/usr/bin:/bin:/usr/local/bin",
            "COMMAND_LOG": str(repository / "commands"),
            "FAIL_COMMAND": "",
            "_EXPERIMENTAL_DAGGER_RUNNER_HOST": "tcp://verification.invalid",
        }
        return repository, environment, base

    def commit(self, repository: Path) -> str:
        self.git(repository, "add", ".")
        self.git(repository, "commit", "--allow-empty", "-m", "Verification scenario")
        return self.git(repository, "rev-parse", "HEAD").stdout.strip()

    def git(self, repository: Path, *arguments: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [
                "git",
                "-c", "commit.gpgsign=false",
                "-c", "core.hooksPath=/dev/null",
                "-c", "user.name=VerificationTest",
                "-c", "user.email=verification@example.invalid",
                *arguments,
            ],
            cwd=repository,
            text=True,
            capture_output=True,
            check=True,
        )

    def push(
        self, repository: Path, environment: dict[str, str], refs: tuple[str, str], branch: str = "main"
    ) -> subprocess.CompletedProcess[str]:
        head, base = refs
        remote = "origin" if branch == "main" else "personal"
        return subprocess.run(
            ["bash", ".githooks/pre-push", remote, "unused"],
            input=f"refs/heads/{branch} {head} refs/heads/{branch} {base}\n",
            cwd=repository,
            env=environment,
            text=True,
            capture_output=True,
            check=False,
        )
