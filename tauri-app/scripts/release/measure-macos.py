#!/usr/bin/env python3
"""Measure macOS RunningCoach release artifacts without third-party dependencies."""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import platform
import plistlib
import re
import shutil
import signal
import stat
import subprocess
import sys
import tempfile
import time
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple


SCHEMA_VERSION = 1
MAX_DMG_BYTES = 8 * 1024**3
MAX_APP_BYTES = 8 * 1024**3
MAX_APP_ENTRIES = 200_000
MAX_COMMAND_SECONDS = 180
MAX_PATH_LENGTH = 4096
SCENARIOS = ("sign-in", "cached-dashboard")
REPORT_NAME = "measurement.json"
TRACE_NAME = "launch-trace.jsonl"
SAFE_MARKER = re.compile(r"^[A-Za-z0-9][A-Za-z0-9 ._:/&()'-]{0,127}$")
SAFE_COMMIT = re.compile(r"^[0-9a-fA-F]{7,40}$")
SAFE_BUNDLE_ID = re.compile(r"^[A-Za-z0-9.-]{1,255}$")
SAFE_EXECUTABLE = re.compile(r"^[A-Za-z0-9._+-]{1,255}$")
SYSTEM_TEMP_PREFIXES = (Path("/tmp"), Path("/private/tmp"), Path("/var/tmp"))


class MeasurementError(Exception):
    """A privacy-safe, actionable measurement failure."""


class SafeArgumentParser(argparse.ArgumentParser):
    def error(self, message: str) -> None:
        self.print_usage(sys.stderr)
        self.exit(2, "measure-macos: error: invalid command-line arguments\n")


def _parser() -> argparse.ArgumentParser:
    parser = SafeArgumentParser(
        description=(
            "Compare pinned Kotlin and Tauri macOS DMG/app evidence on Apple "
            "Silicon. Artifact evidence is hashed and measured; full mode also "
            "performs process-cold launches and accessibility-based startup timing."
        ),
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=(
            "Examples:\n"
            "  Artifact-only validation:\n"
            "    python3 tauri-app/scripts/release/measure-macos.py --artifact-only \\\n"
            "      --kotlin-dmg build/compose/binaries/main-release/dmg/RunningCoach.dmg \\\n"
            "      --output-dir measurement-output\n\n"
            "  Full matched-state comparison:\n"
            "    python3 tauri-app/scripts/release/measure-macos.py \\\n"
            "      --scenario sign-in --scenario cached-dashboard \\\n"
            "      --kotlin-dmg /safe/path/Kotlin.dmg --tauri-dmg /safe/path/Tauri.dmg \\\n"
            "      --kotlin-commit <40-hex-sha> --tauri-commit <40-hex-sha> \\\n"
            "      --signin-ax-marker 'Sign in' \\\n"
            "      --cached-dashboard-ax-marker 'Running distance by week' \\\n"
            "      --output-dir measurement-output\n\n"
            "The supplied evidence must already be prepared with synthetic data. "
            "Accessibility markers are exact, non-secret labels in the displayed "
            "window. The launch timestamp is recorded before /usr/bin/open launches "
            "the copied bundle, representing click-to-process-start. Output never "
            "records evidence paths, hostnames, usernames, serials, account IDs, "
            "credentials, or raw accessibility dumps."
        ),
    )
    evidence = parser.add_argument_group("artifact evidence")
    evidence.add_argument(
        "--kotlin-dmg",
        metavar="FILE.dmg",
        help="Pinned Kotlin Apple Silicon DMG; its contained app is copied and measured.",
    )
    evidence.add_argument(
        "--kotlin-app",
        metavar="DIRECTORY.app",
        help="Pinned Kotlin app bundle, when no DMG evidence is available.",
    )
    evidence.add_argument(
        "--tauri-dmg",
        metavar="FILE.dmg",
        help="Pinned Tauri Apple Silicon DMG; its contained app is copied and measured.",
    )
    evidence.add_argument(
        "--tauri-app",
        metavar="DIRECTORY.app",
        help="Pinned Tauri app bundle, when no DMG evidence is available.",
    )
    evidence.add_argument(
        "--kotlin-commit",
        metavar="HEX_SHA",
        help="Pinned Kotlin oracle commit (7-40 hexadecimal characters).",
    )
    evidence.add_argument(
        "--tauri-commit",
        metavar="HEX_SHA",
        help="Pinned Tauri measurement commit (7-40 hexadecimal characters).",
    )

    timing = parser.add_argument_group("launch measurement")
    timing.add_argument(
        "--scenario",
        action="append",
        choices=SCENARIOS,
        dest="scenario",
        help=(
            "Scenario to measure; repeat for both. If omitted, both sign-in and "
            "cached-dashboard are selected."
        ),
    )
    timing.add_argument(
        "--signin-ax-marker",
        metavar="EXACT_LABEL",
        help="Exact accessibility label marking the interactive Sign-in screen.",
    )
    timing.add_argument(
        "--cached-dashboard-ax-marker",
        "--dashboard-ax-marker",
        dest="cached_dashboard_ax_marker",
        metavar="EXACT_LABEL",
        help="Exact accessibility label marking the interactive cached Dashboard.",
    )
    timing.add_argument(
        "--runs",
        type=int,
        default=20,
        metavar="N",
        help="Process-cold launches per artifact and selected scenario (default: 20).",
    )
    timing.add_argument(
        "--launch-timeout-seconds",
        type=float,
        default=60.0,
        metavar="SECONDS",
        help="Maximum time waiting for one launch marker (default: 60).",
    )
    timing.add_argument(
        "--idle-wait-seconds",
        type=float,
        default=5.0,
        metavar="SECONDS",
        help="Delay after interaction before sampling idle RSS (default: 5).",
    )
    timing.add_argument(
        "--poll-interval-seconds",
        type=float,
        default=0.1,
        metavar="SECONDS",
        help="Accessibility polling interval (default: 0.1).",
    )
    parser.add_argument(
        "--artifact-only",
        action="store_true",
        help=(
            "Measure and hash artifacts only. Skip launch, accessibility and RSS "
            "measurement; markers and commit pins are optional and missing evidence "
            "is reported explicitly."
        ),
    )
    parser.add_argument(
        "--output-dir",
        default="artifacts/release-measurements",
        metavar="DIRECTORY",
        help=(
            "Directory for measurement.json and launch-trace.jsonl "
            "(default: artifacts/release-measurements)."
        ),
    )
    return parser


def _validate_control_free(value: str, label: str) -> None:
    if not value or len(value) > MAX_PATH_LENGTH:
        raise MeasurementError(f"{label} is missing or too long")
    if any(ord(char) < 32 or ord(char) == 127 for char in value):
        raise MeasurementError(f"{label} contains a control character")


def _evidence_path(raw: str, suffix: str, label: str) -> Path:
    _validate_control_free(raw, label)
    if "\x00" in raw or raw.startswith(("http://", "https://", "file://")):
        raise MeasurementError(f"{label} is not a local evidence path")
    candidate = Path(raw).expanduser()
    if any(part == ".." for part in candidate.parts):
        raise MeasurementError(f"{label} contains a parent traversal")
    if candidate.is_symlink():
        raise MeasurementError(f"{label} is unsafe")
    try:
        resolved = candidate.resolve(strict=True)
    except (OSError, RuntimeError):
        raise MeasurementError(f"{label} does not exist or cannot be resolved") from None
    if resolved == Path("/"):
        raise MeasurementError(f"{label} is unsafe")
    if resolved.suffix != suffix:
        raise MeasurementError(f"{label} has the wrong file type")
    if suffix == ".dmg":
        if not resolved.is_file():
            raise MeasurementError(f"{label} is not a regular DMG")
        if resolved.stat().st_size > MAX_DMG_BYTES:
            raise MeasurementError(f"{label} is too large")
    elif not resolved.is_dir():
        raise MeasurementError(f"{label} is not an app bundle directory")
    return resolved


def _safe_output_dir(raw: str) -> Path:
    _validate_control_free(raw, "output directory")
    candidate = Path(raw).expanduser()
    if any(part == ".." for part in candidate.parts):
        raise MeasurementError("output directory contains a parent traversal")
    if candidate.is_symlink():
        raise MeasurementError("output directory cannot be a symbolic link")
    resolved = candidate.resolve(strict=False)
    for prefix in SYSTEM_TEMP_PREFIXES:
        try:
            if resolved == prefix or prefix in resolved.parents:
                raise MeasurementError("output directory must not be a system temporary directory")
        except OSError:
            raise MeasurementError("output directory cannot be validated") from None
    return resolved


def _safe_work_root() -> Path:
    raw_candidate = Path.cwd() / ".measure-macos-work"
    if raw_candidate.is_symlink():
        raise MeasurementError("measurement work directory cannot be a symbolic link")
    candidate = raw_candidate.resolve(strict=False)
    for prefix in SYSTEM_TEMP_PREFIXES:
        if candidate == prefix or prefix in candidate.parents:
            raise MeasurementError("current directory cannot use the system temporary area")
    return candidate


def _validate_marker(value: Optional[str], label: str) -> Optional[str]:
    if value is None:
        return None
    if not SAFE_MARKER.fullmatch(value):
        raise MeasurementError(
            f"{label} must be 1-128 printable safe accessibility characters"
        )
    return value


def _selected_scenarios(args: argparse.Namespace) -> Tuple[str, ...]:
    requested = set(args.scenario or SCENARIOS)
    return tuple(scenario for scenario in SCENARIOS if scenario in requested)


def _commit(value: Optional[str], label: str) -> Dict[str, Any]:
    if value is None:
        return {"status": "missing", "source": None, "sha": None}
    if not SAFE_COMMIT.fullmatch(value):
        raise MeasurementError(f"{label} must be a 7-40 character hexadecimal SHA")
    return {"status": "present", "source": "caller", "sha": value.lower()}


def _run(
    command: Sequence[str],
    timeout: float,
    check: bool = True,
) -> subprocess.CompletedProcess[bytes]:
    try:
        result = subprocess.run(
            list(command),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            check=False,
            timeout=timeout,
        )
    except (OSError, subprocess.TimeoutExpired):
        raise MeasurementError("a required macOS tool could not complete safely") from None
    if check and result.returncode != 0:
        raise MeasurementError("a required macOS tool failed")
    return result


def _file_sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        while True:
            chunk = stream.read(1024 * 1024)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def _relative_inside(path: Path, root: Path) -> bool:
    try:
        path.relative_to(root)
        return True
    except ValueError:
        return False


def _hash_app(root: Path) -> Tuple[int, str]:
    digest = hashlib.sha256(b"runningcoach-app-sha256-v1\0")
    entries = 0
    total_bytes = 0
    stack = [root]
    while stack:
        directory = stack.pop()
        try:
            children = sorted(os.scandir(directory), key=lambda entry: entry.name)
        except OSError:
            raise MeasurementError("the app bundle cannot be inspected safely") from None
        for entry in children:
            entries += 1
            if entries > MAX_APP_ENTRIES:
                raise MeasurementError("the app bundle contains too many entries")
            path = Path(entry.path)
            relative = os.fsencode(path.relative_to(root))
            try:
                info = entry.stat(follow_symlinks=False)
            except OSError:
                raise MeasurementError("an app bundle entry cannot be inspected") from None
            if stat.S_ISLNK(info.st_mode):
                target_raw = Path(os.readlink(path))
                if target_raw.is_absolute():
                    raise MeasurementError("the app bundle contains an absolute symlink")
                try:
                    resolved_target = (path.parent / target_raw).resolve(strict=True)
                except (OSError, RuntimeError):
                    raise MeasurementError("the app bundle contains a broken symlink") from None
                if not _relative_inside(resolved_target, root.resolve(strict=True)):
                    raise MeasurementError("the app bundle contains an escaping symlink")
                payload = os.fsencode(target_raw)
                total_bytes += info.st_size
                kind = b"L"
            elif stat.S_ISDIR(info.st_mode):
                digest.update(b"D\0" + len(relative).to_bytes(8, "big") + relative + b"\0")
                stack.append(path)
                continue
            elif stat.S_ISREG(info.st_mode):
                size = info.st_size
                total_bytes += size
                if total_bytes > MAX_APP_BYTES:
                    raise MeasurementError("the app bundle is too large")
                payload_path = path
                kind = b"F"
                payload = None
            else:
                raise MeasurementError("the app bundle contains a special filesystem entry")

            digest.update(
                kind
                + b"\0"
                + len(relative).to_bytes(8, "big")
                + relative
                + b"\0"
                + info.st_size.to_bytes(8, "big")
            )
            if payload is not None:
                digest.update(len(payload).to_bytes(8, "big"))
                digest.update(payload)
                continue
            file_digest = hashlib.sha256()
            try:
                with payload_path.open("rb") as stream:
                    while True:
                        chunk = stream.read(1024 * 1024)
                        if not chunk:
                            break
                        file_digest.update(chunk)
            except OSError:
                raise MeasurementError("an app bundle file cannot be read safely") from None
            digest.update(file_digest.digest())

    if total_bytes > MAX_APP_BYTES:
        raise MeasurementError("the app bundle is too large")
    return total_bytes, digest.hexdigest()


def _safe_mount_points(data: Dict[str, Any]) -> List[Path]:
    mount_points: List[Path] = []
    for entity in data.get("system-entities", []):
        raw = entity.get("mount-point") if isinstance(entity, dict) else None
        if not raw:
            continue
        _validate_control_free(str(raw), "DMG mount point")
        path = Path(str(raw))
        if not path.is_absolute() or path.parent == Path("/"):
            raise MeasurementError("the DMG mounted at an unsafe location")
        try:
            resolved = path.resolve(strict=True)
        except (OSError, RuntimeError):
            raise MeasurementError("the DMG mount point cannot be inspected") from None
        if not _relative_inside(resolved, Path("/Volumes")):
            raise MeasurementError("the DMG mounted outside the safe volume area")
        if resolved.is_symlink() or not resolved.is_dir():
            raise MeasurementError("the DMG mount point is unsafe")
        mount_points.append(resolved)
    if not mount_points:
        raise MeasurementError("the DMG did not expose a mount point")
    return mount_points


def _detach_mounts(mount_points: Iterable[Path]) -> None:
    for mount_point in reversed(list(mount_points)):
        try:
            result = _run(
                ["/usr/bin/hdiutil", "detach", str(mount_point), "-quiet"],
                timeout=30,
                check=False,
            )
        except MeasurementError:
            result = None
        if result is None or result.returncode != 0:
            forced = _run(
                ["/usr/bin/hdiutil", "detach", str(mount_point), "-force", "-quiet"],
                timeout=30,
                check=False,
            )
            if forced.returncode != 0:
                raise MeasurementError("the temporary DMG mount could not be removed safely")


def _find_single_app(mount_points: Iterable[Path]) -> Path:
    found: List[Path] = []
    for mount_point in mount_points:
        for root, dirs, files in os.walk(mount_point, followlinks=False):
            depth = len(Path(root).relative_to(mount_point).parts)
            if depth > 3:
                dirs[:] = []
                continue
            dirs[:] = sorted(name for name in dirs if not (Path(root) / name).is_symlink())
            for directory in dirs:
                if directory.endswith(".app"):
                    found.append(Path(root) / directory)
                    dirs[:] = [name for name in dirs if not name.endswith(".app")]
                    break
            if sum(1 for _ in Path(root).iterdir()) > MAX_APP_ENTRIES:
                raise MeasurementError("the DMG contains too many entries")
    unique = []
    for app in found:
        if app not in unique:
            unique.append(app)
    if len(unique) != 1:
        raise MeasurementError("the DMG must contain exactly one app bundle")
    return unique[0]


def _copy_from_dmg(dmg: Path, destination: Path) -> None:
    result = _run(
        [
            "/usr/bin/hdiutil",
            "attach",
            str(dmg),
            "-nobrowse",
            "-readonly",
            "-noverify",
            "-plist",
        ],
        timeout=MAX_COMMAND_SECONDS,
    )
    mount_points: List[Path] = []
    try:
        try:
            attachment = plistlib.loads(result.stdout)
        except (plistlib.InvalidFileException, ValueError, TypeError):
            raise MeasurementError("the DMG attachment metadata is invalid") from None
        mount_points = _safe_mount_points(attachment)
        source_app = _find_single_app(mount_points)
        destination.parent.mkdir(parents=True, exist_ok=True)
        _run(
            ["/usr/bin/ditto", str(source_app), str(destination)],
            timeout=MAX_COMMAND_SECONDS,
        )
    finally:
        if mount_points:
            _detach_mounts(mount_points)


def _copy_app(source: Path, destination: Path) -> None:
    destination.parent.mkdir(parents=True, exist_ok=True)
    _run(["/usr/bin/ditto", str(source), str(destination)], timeout=MAX_COMMAND_SECONDS)


def _missing_evidence() -> Dict[str, Any]:
    return {
        "status": "missing",
        "present": False,
        "reason": "not_supplied",
        "dmg": {
            "status": "missing",
            "compressed_bytes": None,
            "sha256": None,
        },
        "app": {
            "status": "missing",
            "source": None,
            "total_file_bytes": None,
            "sha256": None,
        },
        "bundle": {
            "bundle_id": {"status": "missing", "value": None},
            "executable": {"status": "missing", "value": None},
        },
    }


def _read_bundle_info(app: Path) -> Tuple[Optional[str], Optional[str]]:
    info_path = app / "Contents" / "Info.plist"
    if not info_path.is_file() or info_path.is_symlink():
        return None, None
    try:
        with info_path.open("rb") as stream:
            data = plistlib.load(stream)
    except (OSError, plistlib.InvalidFileException, ValueError, TypeError):
        raise MeasurementError("the app Info.plist cannot be read safely") from None
    bundle_id = data.get("CFBundleIdentifier")
    executable = data.get("CFBundleExecutable")
    if not isinstance(bundle_id, str) or not SAFE_BUNDLE_ID.fullmatch(bundle_id):
        bundle_id = None
    if not isinstance(executable, str) or not SAFE_EXECUTABLE.fullmatch(executable):
        executable = None
    return bundle_id, executable


def _prepare_artifact(
    label: str,
    dmg: Optional[Path],
    direct_app: Optional[Path],
    run_directory: Path,
) -> Tuple[Dict[str, Any], Optional[Path], Optional[str], Optional[str]]:
    if dmg is None and direct_app is None:
        return _missing_evidence(), None, None, None

    artifact = _missing_evidence()
    artifact["present"] = True
    artifact["status"] = "present"
    artifact["reason"] = None
    installed_app = run_directory / label / "installed" / "RunningCoach.app"
    if dmg is not None:
        size = dmg.stat().st_size
        artifact["dmg"] = {
            "status": "present",
            "compressed_bytes": size,
            "sha256": _file_sha256(dmg),
        }
        _copy_from_dmg(dmg, installed_app)
        source = "dmg-installed-copy"
    else:
        assert direct_app is not None
        _copy_app(direct_app, installed_app)
        source = "app-installed-copy"

    if not installed_app.is_dir():
        raise MeasurementError("the copied app bundle is missing")
    total_bytes, app_sha256 = _hash_app(installed_app)
    bundle_id, executable = _read_bundle_info(installed_app)
    artifact["app"] = {
        "status": "present",
        "source": source,
        "total_file_bytes": total_bytes,
        "sha256": app_sha256,
    }
    artifact["bundle"] = {
        "bundle_id": {
            "status": "present" if bundle_id is not None else "missing",
            "value": bundle_id,
        },
        "executable": {
            "status": "present" if executable is not None else "missing",
            "value": executable,
        },
    }
    return artifact, installed_app, executable, bundle_id


ACCESSIBILITY_PROBE = r"""
on run argv
    set processName to item 1 of argv
    set marker to item 2 of argv
    tell application "System Events"
        try
            set targetProcess to process processName
            if (count of windows of targetProcess) is 0 then return "false"
        on error
            return "false"
        end try
        repeat with targetWindow in windows of targetProcess
            try
                set descendants to entire contents of targetWindow
            on error
                set descendants to {}
            end try
            repeat with itemRef in descendants
                try
                    if name of itemRef is marker then return "true"
                end try
                try
                    if description of itemRef is marker then return "true"
                end try
                try
                    if title of itemRef is marker then return "true"
                end try
                try
                    if value of itemRef is marker then return "true"
                end try
            end repeat
        end repeat
    end tell
    return "false"
end run
"""


def _probe_accessibility(process_name: str, marker: str) -> bool:
    result = _run(
        ["/usr/bin/osascript", "-e", ACCESSIBILITY_PROBE, process_name, marker],
        timeout=5.0,
        check=False,
    )
    return result.returncode == 0 and result.stdout.strip() == b"true"


QUIT_BY_BUNDLE_ID = r"""
on run argv
    tell application id (item 1 of argv) to quit
end run
"""


def _exact_processes(executable: Path) -> List[Tuple[int, int]]:
    result = _run(
        ["/bin/ps", "-axo", "pid=,rss=,comm=", "-ww"],
        timeout=5.0,
        check=False,
    )
    if result.returncode != 0:
        raise MeasurementError("process discovery failed")
    exact_path = os.fsencode(executable)
    matches: List[Tuple[int, int]] = []
    for raw_line in result.stdout.splitlines():
        fields = raw_line.strip().split(None, 2)
        if len(fields) != 3 or fields[2] != exact_path:
            continue
        try:
            pid = int(fields[0])
            rss_kib = int(fields[1])
        except ValueError:
            continue
        if pid > 0 and rss_kib >= 0:
            matches.append((pid, rss_kib * 1024))
    return matches


def _wait_for_no_exact_processes(executable: Path, timeout: float) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            if not _exact_processes(executable):
                return True
        except MeasurementError:
            return False
        time.sleep(0.05)
    return False


def _quit_by_bundle_id(bundle_id: str) -> None:
    _run(
        ["/usr/bin/osascript", "-e", QUIT_BY_BUNDLE_ID, bundle_id],
        timeout=5.0,
        check=False,
    )


def _terminate_launch(
    bundle_id: str,
    executable: Path,
) -> Tuple[bool, Optional[str]]:
    _quit_by_bundle_id(bundle_id)
    if _wait_for_no_exact_processes(executable, 5.0):
        return True, None
    for signum, timeout in ((signal.SIGTERM, 2.0), (signal.SIGKILL, 2.0)):
        try:
            matches = _exact_processes(executable)
        except MeasurementError:
            return False, "process_cleanup_discovery_failed"
        if not matches:
            return True, None
        for pid, _ in matches:
            try:
                os.kill(pid, signum)
            except ProcessLookupError:
                continue
            except PermissionError:
                return False, "exact_pid_signal_failed"
        if _wait_for_no_exact_processes(executable, timeout):
            return True, None
    return False, "exact_pid_still_running"


def _prepare_launch(bundle_id: str, executable: Path) -> Optional[str]:
    try:
        matches = _exact_processes(executable)
    except MeasurementError:
        return "process_readiness_unavailable"
    if not matches:
        return None
    clean, error = _terminate_launch(bundle_id, executable)
    return None if clean else error


def _launch_once(
    label: str,
    scenario: str,
    run_number: int,
    app: Path,
    process_name: str,
    bundle_id: str,
    marker: str,
    args: argparse.Namespace,
    trace_stream: Any,
) -> Dict[str, Any]:
    executable = (app / "Contents" / "MacOS" / process_name).resolve(strict=True)
    if not _relative_inside(executable, app.resolve(strict=True)):
        raise MeasurementError("the bundle executable escapes the app")
    if not executable.is_file() or not os.access(executable, os.X_OK):
        raise MeasurementError("the bundle executable is missing or not executable")

    discovered_pid: Optional[int] = None
    click_ns = time.time_ns()
    monotonic_start = time.monotonic()
    probes = 0
    marker_found = False
    failure: Optional[str] = None
    interactive_ms: Optional[float] = None
    rss: Optional[int] = None
    cleanup_error: Optional[str] = None
    try:
        readiness_error = _prepare_launch(bundle_id, executable)
        if readiness_error is not None:
            failure = readiness_error
        else:
            _run(
                ["/usr/bin/open", "-n", str(app)],
                timeout=15.0,
                check=True,
            )
        while time.monotonic() - monotonic_start < args.launch_timeout_seconds:
            if failure is not None:
                break
            try:
                matches = _exact_processes(executable)
            except MeasurementError:
                failure = "process_discovery_failed"
                break
            if len(matches) > 1:
                failure = "multiple_exact_processes"
                break
            if matches:
                discovered_pid = matches[0][0]
            probes += 1
            if discovered_pid is not None and _probe_accessibility(process_name, marker):
                interactive_ms = (time.monotonic() - monotonic_start) * 1000.0
                marker_found = True
                break
            time.sleep(args.poll_interval_seconds)
        if not marker_found and failure is None:
            failure = (
                "exact_process_not_found"
                if discovered_pid is None
                else "marker_timeout"
            )
        if marker_found:
            idle_deadline = time.monotonic() + args.idle_wait_seconds
            while time.monotonic() < idle_deadline:
                try:
                    matches = _exact_processes(executable)
                except MeasurementError:
                    failure = "process_discovery_failed_during_idle"
                    break
                if not any(pid == discovered_pid for pid, _ in matches):
                    failure = "process_exited_during_idle_sample"
                    break
                time.sleep(min(0.1, max(0.0, idle_deadline - time.monotonic())))
            if failure is None:
                try:
                    matches = _exact_processes(executable)
                except MeasurementError:
                    matches = []
                rss_matches = [
                    rss_bytes for pid, rss_bytes in matches if pid == discovered_pid
                ]
                if len(rss_matches) != 1:
                    failure = "idle_rss_unavailable"
                else:
                    rss = rss_matches[0]
    except (OSError, MeasurementError):
        failure = "launch_failed"
    finally:
        _, cleanup_error = _terminate_launch(bundle_id, executable)
        if cleanup_error is not None and failure is None:
            failure = "process_cleanup_failed"

    trace = {
        "schema_version": 1,
        "artifact": label,
        "scenario": scenario,
        "run": run_number,
        "click_unix_ns": click_ns,
        "observed_until_ms": round((time.monotonic() - monotonic_start) * 1000.0, 3),
        "accessibility_probe_count": probes,
        "process_discovered": discovered_pid is not None,
        "marker_found": marker_found,
        "click_to_interactive_ms": (
            round(interactive_ms, 3) if interactive_ms is not None else None
        ),
        "idle_rss_bytes": rss,
        "status": (
            "ok"
            if marker_found and rss is not None and cleanup_error is None
            else "failed"
        ),
        "failure": failure,
        "cleanup_status": "ok" if cleanup_error is None else "failed",
    }
    trace_stream.write(json.dumps(trace, sort_keys=True, allow_nan=False) + "\n")
    trace_stream.flush()
    return trace


def _nearest_rank(values: Sequence[float], percentile: float) -> Optional[float]:
    if not values:
        return None
    ordered = sorted(values)
    index = max(1, math.ceil(percentile * len(ordered)))
    return ordered[index - 1]


def _median(values: Sequence[float]) -> Optional[float]:
    if not values:
        return None
    ordered = sorted(values)
    middle = len(ordered) // 2
    if len(ordered) % 2:
        return ordered[middle]
    return (ordered[middle - 1] + ordered[middle]) / 2.0


def _summary(
    label: str,
    scenario: str,
    requested_runs: int,
    traces: Sequence[Dict[str, Any]],
) -> Dict[str, Any]:
    timings = [
        float(trace["click_to_interactive_ms"])
        for trace in traces
        if trace["click_to_interactive_ms"] is not None
    ]
    rss_values = [
        float(trace["idle_rss_bytes"])
        for trace in traces
        if trace["idle_rss_bytes"] is not None
    ]
    failures = sorted(
        {
            trace["failure"]
            for trace in traces
            if trace["failure"] is not None
        }
    )
    return {
        "artifact": label,
        "scenario": scenario,
        "status": "complete" if len(traces) == requested_runs and not failures else "incomplete",
        "requested_runs": requested_runs,
        "completed_runs": len(traces),
        "successful_runs": sum(
            1
            for trace in traces
            if trace["status"] == "ok"
            and trace["click_to_interactive_ms"] is not None
            and trace["idle_rss_bytes"] is not None
        ),
        "failure_reasons": failures,
        "click_to_interactive_ms": {
            "median": _median(timings),
            "p95_nearest_rank": _nearest_rank(timings, 0.95),
            "sample_count": len(timings),
        },
        "idle_rss_bytes": {
            "median": _median(rss_values),
            "p95_nearest_rank": _nearest_rank(rss_values, 0.95),
            "sample_count": len(rss_values),
        },
    }


def _host_metadata() -> Dict[str, Any]:
    model = None
    memory = None
    try:
        model_result = _run(["/usr/sbin/sysctl", "-n", "hw.model"], 5.0)
        candidate = model_result.stdout.decode("ascii", errors="ignore").strip()
        if re.fullmatch(r"[A-Za-z0-9,._-]{1,64}", candidate):
            model = candidate
    except MeasurementError:
        pass
    try:
        memory_result = _run(["/usr/sbin/sysctl", "-n", "hw.memsize"], 5.0)
        candidate_memory = int(memory_result.stdout.strip().decode("ascii"))
        if candidate_memory > 0:
            memory = candidate_memory
    except (MeasurementError, ValueError, UnicodeDecodeError):
        pass
    return {
        "system": "macOS",
        "os_version": platform.mac_ver()[0] or "unknown",
        "architecture": platform.machine(),
        "apple_silicon": platform.machine() == "arm64",
        "model": model,
        "logical_cpu_count": os.cpu_count(),
        "physical_memory_bytes": memory,
        "privacy": "hostname_username_serial_account_ids_omitted",
    }


def _tool_metadata() -> Dict[str, Any]:
    return {
        "python": {"version": platform.python_version(), "implementation": platform.python_implementation()},
        "hdiutil": {"available": Path("/usr/bin/hdiutil").is_file()},
        "ditto": {"available": Path("/usr/bin/ditto").is_file()},
        "osascript": {"available": Path("/usr/bin/osascript").is_file()},
        "ps": {"available": Path("/bin/ps").is_file()},
    }


def _ratio(numerator: Optional[float], denominator: Optional[float]) -> Optional[float]:
    if numerator is None or denominator is None or denominator <= 0:
        return None
    return round(numerator / denominator, 6)


def _comparison(artifacts: Dict[str, Dict[str, Any]], scenarios: Dict[str, Any]) -> Dict[str, Any]:
    kotlin = artifacts["kotlin"]
    tauri = artifacts["tauri"]
    comparisons: Dict[str, Any] = {
        "compressed_dmg": {
            "tauri_to_kotlin_ratio": _ratio(
                tauri["dmg"]["compressed_bytes"], kotlin["dmg"]["compressed_bytes"]
            ),
            "tauri_at_or_below_half": (
                tauri["dmg"]["compressed_bytes"] * 2 <= kotlin["dmg"]["compressed_bytes"]
                if tauri["dmg"]["compressed_bytes"] is not None
                and kotlin["dmg"]["compressed_bytes"] is not None
                else None
            ),
        },
        "installed_app": {
            "tauri_to_kotlin_ratio": _ratio(
                tauri["app"]["total_file_bytes"], kotlin["app"]["total_file_bytes"]
            ),
            "tauri_at_or_below_half": (
                tauri["app"]["total_file_bytes"] * 2 <= kotlin["app"]["total_file_bytes"]
                if tauri["app"]["total_file_bytes"] is not None
                and kotlin["app"]["total_file_bytes"] is not None
                else None
            ),
        },
        "scenarios": {},
    }
    for scenario in scenarios:
        k = scenarios[scenario]["kotlin"]
        t = scenarios[scenario]["tauri"]
        k_p95 = k.get("click_to_interactive_ms", {}).get("p95_nearest_rank")
        t_p95 = t.get("click_to_interactive_ms", {}).get("p95_nearest_rank")
        comparisons["scenarios"][scenario] = {
            "p95_tauri_to_kotlin_ratio": _ratio(t_p95, k_p95),
            "tauri_p95_no_worse_than_kotlin": (
                t_p95 <= k_p95 if t_p95 is not None and k_p95 is not None else None
            ),
            "tauri_p95_at_least_30_percent_faster": (
                t_p95 <= 0.7 * k_p95 if t_p95 is not None and k_p95 is not None else None
            ),
        }
    return comparisons


def _skipped_scenario(label: str, scenario: str, reason: str) -> Dict[str, Any]:
    return {
        "artifact": label,
        "scenario": scenario,
        "status": "skipped",
        "reason": reason,
        "requested_runs": 0,
        "completed_runs": 0,
        "successful_runs": 0,
        "failure_reasons": [],
        "click_to_interactive_ms": {
            "median": None,
            "p95_nearest_rank": None,
            "sample_count": 0,
        },
        "idle_rss_bytes": {
            "median": None,
            "p95_nearest_rank": None,
            "sample_count": 0,
        },
    }


def _scenario_report(
    artifacts: Dict[str, Dict[str, Any]],
    installed_apps: Dict[str, Optional[Path]],
    executables: Dict[str, Optional[str]],
    bundle_ids: Dict[str, Optional[str]],
    markers: Dict[str, Optional[str]],
    selected_scenarios: Sequence[str],
    args: argparse.Namespace,
    trace_stream: Any,
) -> Dict[str, Any]:
    report: Dict[str, Any] = {}
    for scenario in selected_scenarios:
        marker = markers[scenario]
        report[scenario] = {}
        for label in ("kotlin", "tauri"):
            if not artifacts[label]["present"]:
                report[scenario][label] = _skipped_scenario(
                    label, scenario, "artifact_evidence_missing"
                )
                continue
            if marker is None:
                report[scenario][label] = _skipped_scenario(
                    label, scenario, "accessibility_marker_missing"
                )
                continue
            app = installed_apps[label]
            executable = executables[label]
            if app is None or executable is None:
                report[scenario][label] = _skipped_scenario(
                    label, scenario, "bundle_executable_missing"
                )
                continue
            if bundle_ids[label] is None:
                report[scenario][label] = _skipped_scenario(
                    label, scenario, "bundle_identifier_missing"
                )
                continue

        traces = {"kotlin": [], "tauri": []}
        available_labels = [
            label
            for label in ("kotlin", "tauri")
            if report[scenario].get(label) is None
        ]
        for run_number in range(1, args.runs + 1):
            for label in list(available_labels):
                app = installed_apps[label]
                executable = executables[label]
                bundle_id = bundle_ids[label]
                assert app is not None and executable is not None and bundle_id is not None
                trace = _launch_once(
                    label,
                    scenario,
                    run_number,
                    app,
                    executable,
                    bundle_id,
                    marker,
                    args,
                    trace_stream,
                )
                traces[label].append(trace)
                if trace["cleanup_status"] != "ok":
                    available_labels.remove(label)
                    if not available_labels:
                        break
            if not available_labels:
                break
        for label in ("kotlin", "tauri"):
            if label in report[scenario]:
                continue
            report[scenario][label] = _summary(
                label, scenario, args.runs, traces[label]
            )
    return report


def _missing_evidence_fields(
    artifacts: Dict[str, Dict[str, Any]],
    markers: Dict[str, Optional[str]],
    commits: Dict[str, Dict[str, Any]],
    selected_scenarios: Sequence[str],
    artifact_only: bool,
) -> List[str]:
    missing: List[str] = []
    for label in ("kotlin", "tauri"):
        artifact = artifacts[label]
        if not artifact["present"]:
            missing.append(f"{label}.evidence")
        if artifact["dmg"]["status"] == "missing":
            missing.append(f"{label}.dmg")
        if artifact["app"]["status"] == "missing":
            missing.append(f"{label}.app")
        for key in ("bundle_id", "executable"):
            if artifact["bundle"][key]["status"] == "missing":
                missing.append(f"{label}.info_plist.{key}")
        if commits[label]["status"] == "missing":
            missing.append(f"{label}.pinned_commit")
    if not artifact_only:
        for scenario in selected_scenarios:
            if markers[scenario] is None:
                missing.append(f"{scenario}.accessibility_marker")
    return missing


def _validate_environment(args: argparse.Namespace) -> None:
    if sys.platform != "darwin":
        raise MeasurementError("this measurement harness requires macOS")
    if platform.machine() != "arm64":
        raise MeasurementError("this measurement harness requires Apple Silicon arm64")
    if not 1 <= args.runs <= 100:
        raise MeasurementError("--runs must be between 1 and 100")
    if not 1.0 <= args.launch_timeout_seconds <= 300.0:
        raise MeasurementError("--launch-timeout-seconds must be between 1 and 300")
    if not 0.0 <= args.idle_wait_seconds <= 30.0:
        raise MeasurementError("--idle-wait-seconds must be between 0 and 30")
    if not 0.01 <= args.poll_interval_seconds <= 2.0:
        raise MeasurementError("--poll-interval-seconds must be between 0.01 and 2")
    if not args.artifact_only:
        required_tools = (
            Path("/usr/bin/hdiutil"),
            Path("/usr/bin/ditto"),
            Path("/usr/bin/osascript"),
            Path("/bin/ps"),
        )
        if any(not tool.is_file() for tool in required_tools):
            raise MeasurementError("a required macOS system tool is unavailable")
        if args.kotlin_dmg is None and args.kotlin_app is None:
            raise MeasurementError("full mode requires Kotlin evidence")
        if args.tauri_dmg is None and args.tauri_app is None:
            raise MeasurementError("full mode requires Tauri evidence")
        if args.kotlin_commit is None or args.tauri_commit is None:
            raise MeasurementError("full mode requires both pinned commit SHAs")
        marker_by_scenario = {
            "sign-in": args.signin_ax_marker,
            "cached-dashboard": args.cached_dashboard_ax_marker,
        }
        for scenario in _selected_scenarios(args):
            if marker_by_scenario[scenario] is None:
                raise MeasurementError(
                    f"full mode requires the {scenario} accessibility marker"
                )


def _write_report(report: Dict[str, Any], output_dir: Path) -> None:
    encoded = json.dumps(report, indent=2, sort_keys=True, allow_nan=False) + "\n"
    forbidden = (
        str(Path("/") / "Users") + os.sep,
        str(Path("/") / "private" / "tmp") + os.sep,
        str(Path("/") / "var" / "tmp") + os.sep,
        "\r",
    )
    if any(token in encoded for token in forbidden):
        raise MeasurementError("the report failed its privacy path check")
    destination = output_dir / REPORT_NAME
    temporary = output_dir / (REPORT_NAME + ".partial")
    try:
        temporary.write_text(encoded, encoding="utf-8")
        os.replace(temporary, destination)
    except OSError:
        raise MeasurementError("the measurement report could not be written") from None


def _safe_remove_work(run_directory: Path, work_root: Path) -> None:
    if not run_directory.exists():
        return
    if run_directory.parent != work_root or run_directory == work_root:
        raise MeasurementError("refusing unsafe work-directory cleanup")
    shutil.rmtree(run_directory)
    try:
        work_root.rmdir()
    except OSError:
        pass


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = _parser()
    args = parser.parse_args(argv)
    try:
        selected_scenarios = _selected_scenarios(args)
        if (args.kotlin_dmg and args.kotlin_app) or (args.tauri_dmg and args.tauri_app):
            raise MeasurementError("supply either DMG or app evidence per artifact, not both")
        _validate_environment(args)
        signin_marker = _validate_marker(args.signin_ax_marker, "Sign-in marker")
        dashboard_marker = _validate_marker(
            args.cached_dashboard_ax_marker, "cached Dashboard marker"
        )
        markers = {
            "sign-in": signin_marker,
            "cached-dashboard": dashboard_marker,
        }
        commits = {
            "kotlin": _commit(args.kotlin_commit, "Kotlin commit"),
            "tauri": _commit(args.tauri_commit, "Tauri commit"),
        }
        paths = {
            "kotlin": {
                "dmg": (
                    _evidence_path(args.kotlin_dmg, ".dmg", "Kotlin DMG")
                    if args.kotlin_dmg
                    else None
                ),
                "app": (
                    _evidence_path(args.kotlin_app, ".app", "Kotlin app")
                    if args.kotlin_app
                    else None
                ),
            },
            "tauri": {
                "dmg": (
                    _evidence_path(args.tauri_dmg, ".dmg", "Tauri DMG")
                    if args.tauri_dmg
                    else None
                ),
                "app": (
                    _evidence_path(args.tauri_app, ".app", "Tauri app")
                    if args.tauri_app
                    else None
                ),
            },
        }
        output_dir = _safe_output_dir(args.output_dir)
        try:
            output_dir.mkdir(parents=True, exist_ok=True)
        except OSError:
            raise MeasurementError("the output directory cannot be created") from None

        work_root = _safe_work_root()
        try:
            work_root.mkdir(parents=True, exist_ok=True)
            run_directory = Path(
                tempfile.mkdtemp(prefix="run-", dir=str(work_root))
            ).resolve(strict=True)
        except OSError:
            raise MeasurementError("the temporary measurement directory cannot be created") from None

        trace_path = output_dir / TRACE_NAME
        try:
            trace_stream = trace_path.open("w", encoding="utf-8")
        except OSError:
            _safe_remove_work(run_directory, work_root)
            raise MeasurementError("the launch trace cannot be written") from None

        artifacts: Dict[str, Dict[str, Any]] = {}
        installed_apps: Dict[str, Optional[Path]] = {}
        executables: Dict[str, Optional[str]] = {}
        bundle_ids: Dict[str, Optional[str]] = {}
        scenarios: Dict[str, Any]
        try:
            with trace_stream:
                for label in ("kotlin", "tauri"):
                    artifact, app, executable, bundle_id = _prepare_artifact(
                        label,
                        paths[label]["dmg"],
                        paths[label]["app"],
                        run_directory,
                    )
                    artifacts[label] = artifact
                    installed_apps[label] = app
                    executables[label] = executable
                    bundle_ids[label] = bundle_id
                if args.artifact_only:
                    scenarios = {
                        scenario: {
                            label: _skipped_scenario(
                                label, scenario, "artifact_only_mode"
                            )
                            for label in ("kotlin", "tauri")
                        }
                        for scenario in selected_scenarios
                    }
                else:
                    scenarios = _scenario_report(
                        artifacts,
                        installed_apps,
                        executables,
                        bundle_ids,
                        markers,
                        selected_scenarios,
                        args,
                        trace_stream,
                    )
        finally:
            _safe_remove_work(run_directory, work_root)

        missing = _missing_evidence_fields(
            artifacts,
            markers,
            commits,
            selected_scenarios,
            args.artifact_only,
        )
        successful_scenarios = [
            scenarios[scenario][label]["status"]
            for scenario in selected_scenarios
            for label in ("kotlin", "tauri")
        ]
        status = (
            "artifact_only"
            if args.artifact_only
            else (
                "complete"
                if all(scenario_status == "complete" for scenario_status in successful_scenarios)
                else "incomplete"
            )
        )
        report = {
            "schema_version": SCHEMA_VERSION,
            "status": status,
            "generated_at_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "mode": "artifact_only" if args.artifact_only else "full",
            "methodology": {
                "runs_per_artifact_scenario_default": 20,
                "requested_runs": args.runs if not args.artifact_only else 0,
                "selected_scenarios": list(selected_scenarios),
                "process_cold_definition": "fresh copied bundle process per run; prior launch process terminated",
                "click_to_interactive_definition": "launch invocation to caller-supplied accessibility marker",
                "idle_rss_sample": "process resident set size after configured idle delay",
                "dmg_size": "compressed DMG regular-file bytes",
                "app_size": "sum of regular file and symlink-content bytes in copied app",
                "app_sha256": "canonical relative-path, entry-type, and content digest",
                "p95": "nearest-rank p95",
                "privacy": "absolute evidence paths, raw AX trees, and identifying host/user data omitted",
            },
            "host": _host_metadata(),
            "tools": _tool_metadata(),
            "commits": commits,
            "artifacts": artifacts,
            "scenarios": scenarios,
            "comparisons": _comparison(artifacts, scenarios),
            "missing_evidence_fields": missing,
            "trace": {
                "format": "json-lines",
                "file": TRACE_NAME,
                "raw_ax_dump_saved": False,
                "records_per_successful_launch": 1,
            },
        }
        _write_report(report, output_dir)
        if not args.artifact_only and status == "incomplete":
            print(
                "measure-macos: measurement incomplete; report and launch trace were saved.",
                file=sys.stderr,
            )
            return 2
        print(f"measure-macos: wrote {REPORT_NAME} and {TRACE_NAME}.")
        return 0
    except MeasurementError as error:
        print(f"measure-macos: error: {error}", file=sys.stderr)
        return 2
    except (OSError, RuntimeError, ValueError, TypeError):
        print("measure-macos: error: unexpected measurement failure", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
