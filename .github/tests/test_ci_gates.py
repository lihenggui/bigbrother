# Copyright (C) 2026 Mercury Li
#
# This program is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License version 3 as
# published by the Free Software Foundation.
#
# This program is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
# GNU General Public License for more details.
#
# You should have received a copy of the GNU General Public License
# along with this program. If not, see <https://www.gnu.org/licenses/>.

import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile

try:
    import yaml
except ModuleNotFoundError:
    raise SystemExit("The CI gate tests require PyYAML. Install python3-yaml or PyYAML for python3.") from None


ROOT = Path(__file__).resolve().parents[2]
WORKFLOWS = {"ci": "CI result", "device": "Device result", "kernels": "Kernels result"}


def read_workflow(name):
    path = ROOT / ".github" / "workflows" / f"{name}.yml"
    return yaml.load(path.read_text(encoding="utf-8"), Loader=yaml.BaseLoader)


class CiGateTests(unittest.TestCase):
    def test_pull_requests_and_merge_groups_report_stable_results(self):
        for name, result_name in WORKFLOWS.items():
            with self.subTest(workflow=name):
                workflow = read_workflow(name)
                for event in ("pull_request", "merge_group"):
                    self.assertIn(event, workflow["on"])
                    self.assertFalse(workflow["on"][event])

                jobs = workflow["jobs"]
                result = jobs["result"]
                self.assertEqual(result["name"], result_name)
                self.assertEqual(result["if"], "always()")
                self.assertEqual(set(result["needs"]), jobs.keys() - {"result"})
                self.assertEqual(
                    result["steps"][0]["if"],
                    "contains(needs.*.result, 'failure') || contains(needs.*.result, 'cancelled')",
                )
                self.assertEqual(result["steps"][0]["run"], "exit 1")

                build = jobs["selftest" if name == "kernels" else "build"]
                self.assertEqual(build["needs"], "changes")
                self.assertEqual(build["if"], "needs.changes.outputs.run == 'true'")
                if name == "device":
                    self.assertEqual(jobs["check"]["needs"], ["changes", "build"])
                    self.assertEqual(
                        jobs["check"]["strategy"]["matrix"]["part"],
                        "${{ fromJson(needs.changes.outputs.parts) }}",
                    )

    def test_changed_file_steps_use_the_existing_path_rules(self):
        cases = (
            (("README.md", "bbd/AGENTS.md", "android/app/AGENTS.md", "docs/diagram.png"), (), False),
            (("bbd/src/lib.rs",), ("ci", "device", "kernels"), True),
            (("testdata/permissions/matrix.tsv",), ("ci", "device"), True),
            (("android/helper/src/main/kotlin/Example.kt",), ("ci", "device"), True),
            (("bbd/src/tracer/decode.rs", "bb-ebpf/src/binder.rs"), ("ci", "device", "kernels"), False),
            (("bbd/src/binder/arguments.rs", "bb-common/src/lib.rs"), ("ci", "device", "kernels"), True),
            (("bb-ebpf/src/gate.rs",), ("ci", "device", "kernels"), True),
            (("bbd/src/btf.rs",), ("ci", "device", "kernels"), True),
            (("bbd/src/syscalls.rs",), ("ci", "device", "kernels"), True),
            (("bbd/src/store/sandbox.rs",), ("ci", "device", "kernels"), True),
            (("scripts/check-canary.sh", "scripts/check-sandbox.sh"), ("ci", "device"), False),
            (("scripts/hook-tools.sh", "scripts/patch-ramdisk.sh"), ("ci", "device"), False),
            (("scripts/check-permissions.sh",), ("ci", "device"), True),
            (("scripts/check-new.sh",), ("ci", "device"), True),
            (("android/app/build.gradle.kts",), ("ci", "device"), False),
            (("android/app/src/main/kotlin/Example.kt",), ("ci", "device"), False),
            (("android/core/model/build.gradle.kts",), ("ci",), False),
            ((".github/tests/test_ci_gates.py", "deny.toml"), ("ci",), False),
            ((".github/actions/setup/action.yml",), ("ci", "device", "kernels"), True),
            ((".github/workflows/kernels.yml",), ("ci", "kernels"), False),
        )
        with tempfile.TemporaryDirectory() as directory:
            repo = Path(directory)
            output = repo / "output"

            def git(*args):
                return subprocess.check_output(
                    [
                        "git", "-c", "user.name=CI test", "-c", "user.email=ci@example.com",
                        "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null", *args,
                    ],
                    cwd=repo,
                    text=True,
                ).strip()

            git("init", "--quiet", "--initial-branch=main")
            git("commit", "--quiet", "--allow-empty", "-m", "Base")
            fork_point = git("rev-parse", "HEAD")

            # A stale pull request should only match its own changes.
            (repo / "bbd").mkdir()
            (repo / "bbd" / "upstream.rs").touch()
            git("add", "bbd")
            git("commit", "--quiet", "-m", "Advance main")
            base = git("rev-parse", "HEAD")

            for paths, selected, device_permissions in cases:
                git("switch", "--quiet", "--detach", fork_point)
                for name in paths:
                    path = repo / name
                    path.parent.mkdir(parents=True, exist_ok=True)
                    path.touch()
                git("add", "--", *paths)
                git("commit", "--quiet", "-m", "Change files")
                head = git("rev-parse", "HEAD")
                git("switch", "--quiet", "--detach", base)
                git("merge", "--quiet", "--no-ff", "--no-edit", head)
                merge_group = git("rev-parse", "HEAD")

                for workflow_name in WORKFLOWS:
                    with self.subTest(paths=paths, workflow=workflow_name):
                        jobs = read_workflow(workflow_name)["jobs"]
                        self.assertIn("changes", jobs)
                        step = next(step for step in jobs["changes"]["steps"] if step.get("id") == "paths")
                        expected_match = workflow_name in selected
                        for diff_range, expected_run, expected_perms in (
                            (f"{base}...{head}", expected_match, device_permissions),
                            (f"{base}..{merge_group}", expected_match, device_permissions),
                            ("", True, True),
                        ):
                            output.unlink(missing_ok=True)
                            subprocess.run(
                                ["bash", "-euo", "pipefail", "-c", step["run"]],
                                cwd=repo,
                                check=True,
                                env={**os.environ, "GITHUB_OUTPUT": str(output), "DIFF_RANGE": diff_range},
                            )
                            parsed = dict(
                                line.split("=", 1)
                                for line in output.read_text(encoding="utf-8").splitlines()
                            )
                            self.assertEqual(parsed["run"], str(expected_run).lower())
                            if workflow_name == "device":
                                expected_parts = (
                                    '["checks","hook","permissions-1","permissions-2"]'
                                    if expected_perms
                                    else '["checks","hook"]'
                                )
                                expected_legs = "16" if expected_perms else "8"
                                self.assertEqual(parsed["parts"], expected_parts)
                                self.assertEqual(parsed["expected_legs"], expected_legs)

    def test_device_result_checks_individual_matrix_conclusions(self):
        jobs = read_workflow("device")["jobs"]
        apis = jobs["check"]["strategy"]["matrix"]["api"]
        job_name = jobs["check"]["name"]
        steps = jobs["result"]["steps"]
        self.assertEqual(len(steps), 2)
        verify_matrix = steps[1]
        self.assertEqual(verify_matrix["if"], "needs.check.result == 'success'")
        self.assertEqual(verify_matrix["env"]["EXPECTED_LEGS"], "${{ needs.changes.outputs.expected_legs }}")

        for parts in (["checks", "hook", "permissions-1", "permissions-2"], ["checks", "hook"]):
            legs = [
                {
                    "name": job_name.replace("${{ matrix.api }}", api).replace("${{ matrix.part }}", part),
                    "status": "completed",
                    "conclusion": "success",
                    "run_attempt": 1,
                }
                for api in apis
                for part in parts
            ]
            expected_legs = len(legs)
            last = legs[-1]
            skipped = {**last, "conclusion": "skipped"}
            failed = {**last, "conclusion": "failure"}
            cancelled = {**last, "conclusion": "cancelled"}
            running = {**last, "status": "in_progress", "conclusion": None}
            rerun_success = {**last, "run_attempt": 2}
            rerun_cancelled = {**cancelled, "run_attempt": 2}
            unrelated_job = {**failed, "name": "Build"}

            def pages(*last_legs):
                # A partial rerun can be on a different page from the original jobs.
                return [{"jobs": list(last_legs[1:]) + [unrelated_job]}, {"jobs": legs[:-1] + list(last_legs[:1])}]

            for case, responses, succeeds in (
                ("all passed", [pages(last)], True),
                ("one skipped", [pages(skipped)], True),
                ("one failed", [pages(failed)], False),
                ("one cancelled", [pages(cancelled)], False),
                ("one missing", [pages()] * 60, False),
                ("eventually listed", [pages(), pages(last)], True),
                ("a failed request", ["FAIL", pages(last)], True),
                ("successful rerun", [pages(failed, rerun_success)], True),
                ("cancelled rerun", [pages(last, rerun_cancelled)], False),
                ("eventually completed", [pages(running), pages(last)], True),
                ("still running", [pages(running)] * 60, False),
            ):
                with self.subTest(expected_legs=expected_legs, case=case):
                    self.assert_device_result(verify_matrix["run"], responses, succeeds, expected_legs)

    def assert_device_result(self, script, responses, succeeds, expected_legs):
        mocks = """
gh() {
    local response
    IFS= read -r response || return 1
    [[ "$response" != FAIL ]] || return 1
    printf '%s\\n' "$response"
}
sleep() { printf 'Retrying the jobs API\\n' >&2; }
"""
        result = subprocess.run(
            ["bash", "-euo", "pipefail", "-c", mocks + script],
            env={
                **os.environ,
                "GITHUB_REPOSITORY": "example/repo",
                "GITHUB_RUN_ID": "1",
                "EXPECTED_LEGS": str(expected_legs),
            },
            input="".join((pages if isinstance(pages, str) else json.dumps(pages)) + "\n" for pages in responses),
            text=True,
            capture_output=True,
        )
        self.assertEqual(result.returncode, 0 if succeeds else 1, result.stderr)
        self.assertEqual(result.stderr.splitlines(), ["Retrying the jobs API"] * (len(responses) - 1))


class LsposedReleaseTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.env = {
            **os.environ, "TAG": "v0.6.3", "GH_TOKEN": "fixture",
            "GITHUB_REPOSITORY": "lihenggui/bigbrother", "GITHUB_OUTPUT": str(self.root / "output"),
        }
        self.steps = read_workflow("lsposed")["jobs"]["sync"]["steps"]
        apk = self.root / "big_brother-v0.6.3.apk"
        with zipfile.ZipFile(apk, "w") as archive:
            archive.writestr("module.prop", "version=v0.6.3\nversionCode=17\n")
        self.asset = {"name": apk.name, "digest": "sha256:" + hashlib.sha256(apk.read_bytes()).hexdigest()}

    def test_sync_follows_publication_and_only_its_upload_step_receives_the_token(self):
        caller = read_workflow("release")["jobs"]["lsposed"]
        self.assertEqual(caller["needs"], "release")
        self.assertEqual(caller["secrets"], {"LSPOSED_RELEASE_TOKEN": "${{ secrets.LSPOSED_RELEASE_TOKEN }}"})
        self.assertEqual(caller["uses"], "./.github/workflows/lsposed.yml")
        self.assertEqual(caller["with"]["tag"], "${{ github.ref_name }}")
        sync = read_workflow("lsposed")
        self.assertEqual(set(sync["on"]), {"workflow_call", "workflow_dispatch"})
        self.assertEqual(sync["permissions"], {"contents": "read", "attestations": "read"})
        self.assertEqual(self.steps[0]["env"]["GH_TOKEN"], "${{ github.token }}")
        self.assertEqual(self.steps[1]["env"]["GH_TOKEN"], "${{ secrets.LSPOSED_RELEASE_TOKEN }}")
        self.assertEqual(self.steps[1]["env"]["DEST"], "Xposed-Modules-Repo/li.mercury.bigbrother")

    def run_step(self, step, mock, **env):
        return subprocess.run(
            ["bash", "-euo", "pipefail", "-c", mock + self.steps[step]["run"]],
            cwd=self.root, env={**self.env, **env}, capture_output=True, text=True,
        )

    def test_only_attested_stable_releases_supply_the_embedded_version_code(self):
        mock = """
gh() {
    case "$1" in
        api) echo "$SOURCE" ;;
        release) [[ "$2" == download && "$3" == "$TAG" ]] ;;
        attestation) [[ "$2" == verify && "$*" == *"release.yml@refs/tags/$TAG" && "$VERIFIED" == yes ]] ;;
        *) return 1 ;;
    esac
}
"""
        for changes, verified, success in (
            ({}, "yes", True), ({"prerelease": True}, "yes", False), ({"draft": True}, "yes", False),
            ({"immutable": False}, "yes", False), ({"tag_name": "v0.6.4"}, "yes", False), ({}, "no", False),
        ):
            with self.subTest(changes=changes, verified=verified):
                source = {"tag_name": "v0.6.3", "immutable": True, "body": "Changes", **changes}
                result = self.run_step(0, mock, TAG=source["tag_name"], SOURCE=json.dumps(source), VERIFIED=verified)
                self.assertEqual(result.returncode == 0, success, result.stderr)
        self.assertEqual((self.root / "output").read_text(), "code=17\n")
        self.assertIn("Changes", (self.root / "notes.md").read_text())

    def test_sync_resumes_drafts_without_overwriting_releases_or_rolling_back(self):
        mock = """
gh() {
    case "$*" in
        "api repos/$DEST") echo '{"permissions":{"push":true}}' ;;
        "api --paginate repos/$DEST/releases?per_page=100") echo "$RELEASES" ;;
        "api --method POST repos/$DEST/releases -f tag_name=17-0.6.3 -f name=0.6.3 -f body=notes -F draft=true")
            echo create >> writes
            echo "$DRAFT" ;;
        "release upload 17-0.6.3 $apk --repo $DEST") echo upload >> writes ;;
        "api repos/$DEST/releases/42") echo "$UPLOADED" ;;
        "api --method PATCH repos/$DEST/releases/42 -F draft=false -f make_latest=true --silent")
            echo publish >> writes ;;
        "release download 17-0.6.3 --repo $DEST --pattern $apk --dir published")
            mkdir -p published
            cp "$apk" "published/$apk" ;;
        *) echo "Unexpected gh command: $*" >&2; exit 1 ;;
    esac
}
"""
        (self.root / "notes.md").write_text("notes\n")
        draft = {"id": 42, "tag_name": "17-0.6.3", "name": "0.6.3", "body": "notes", "draft": True, "assets": []}
        uploaded = {**draft, "assets": [self.asset]}
        published = {**uploaded, "draft": False}
        for releases, writes, success in (
            ([], ["create", "upload", "publish"], True),
            ([draft], ["upload", "publish"], True),
            ([uploaded], ["publish"], True),
            ([published], [], True),
            ([{**published, "tag_name": "18-0.6.4"}], [], False),
            ([{**published, "tag_name": "17-0.6.2"}], [], False),
            ([{**published, "tag_name": "16-0.6.2"}], ["create", "upload", "publish"], True),
            ([{**draft, "body": "unrelated"}], [], False),
            ([{**published, "assets": [{**self.asset, "digest": "different"}]}], [], False),
            ([{**uploaded, "assets": [{**self.asset, "digest": "different"}]}], [], False),
        ):
            with self.subTest(releases=releases):
                log = self.root / "writes"
                log.write_text("")
                result = self.run_step(
                    1, mock, DEST=self.steps[1]["env"]["DEST"], CODE="17",
                    RELEASES=json.dumps(releases), DRAFT=json.dumps(draft), UPLOADED=json.dumps(uploaded),
                )
                self.assertEqual(log.read_text().splitlines(), writes, result.stderr)
                self.assertEqual(result.returncode == 0, success, result.stderr)


if __name__ == "__main__":
    unittest.main()
