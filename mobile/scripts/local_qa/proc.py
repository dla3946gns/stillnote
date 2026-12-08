"""Subprocess execution with timeouts, captured logs and Windows-friendly program lookup."""
from __future__ import annotations

import dataclasses
import os
import re
import shutil
import subprocess
import threading
import time
from pathlib import Path
from typing import Sequence


class ToolMissing(RuntimeError):
    pass


class CommandTimeout(RuntimeError):
    def __init__(self, command: Sequence[str], seconds: float, output: str = ''):
        super().__init__(f'Timed out after {seconds:.0f}s: {display(command)}')
        self.output = output


@dataclasses.dataclass
class Completed:
    command: list[str]
    returncode: int
    output: str
    duration_s: float

    @property
    def ok(self) -> bool:
        return self.returncode == 0


_SECRET = re.compile(
    r'(?i)\b(password|passwd|token|secret|api[-_]?key|artifact[-_]?key|pair(?:ing)?[-_]?code)\b(\s*[=:]\s*)(\S+)')


# Identifiers that must never reach a report or log: device serials, wireless ADB addresses, UDIDs, ...
_SENSITIVE: dict[str, str] = {}
_IPV4 = re.compile(r'(?<![\d.])(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?::\d{2,5})?(?![\d.])')
_WINDOWS_HOME = re.compile(r'(?i)\b([A-Z]:[\\/]+Users[\\/]+)[^\\/\s"\'<>|]+')
# IPv6 only when it contains '::' or has 8 groups, so clock times such as 10:00:00 are left alone.
_IPV6 = re.compile(r'(?<![\w:.])(?=[0-9A-Fa-f:]*::|(?:[0-9A-Fa-f]{1,4}:){7}[0-9A-Fa-f]{1,4})'
                   r'[0-9A-Fa-f:]{2,39}(?:%[\w.]+)?(?![\w:])')
_MAC = re.compile(r'(?<![\w:])(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}(?![\w:])')
_POSIX_HOME = re.compile(r'(?<![\w.])/(home|Users)/[^/\s"\'<>]+')


def register_sensitive(value: str | None, label: str) -> None:
    """Remember a run-specific identifier so redact() masks it everywhere."""
    if value and len(value) >= 4:
        _SENSITIVE[value] = f'<{label}>'


def clear_sensitive() -> None:
    _SENSITIVE.clear()


def redact(text: str) -> str:
    """Mask credentials, registered identifiers, IPv4 addresses and personal home paths."""
    for value in sorted(_SENSITIVE, key=len, reverse=True):
        text = text.replace(value, _SENSITIVE[value])
    text = _SECRET.sub(lambda m: m.group(1) + m.group(2) + '***', text)
    text = _MAC.sub('<mac>', text)
    text = _IPV6.sub('<ip>', text)
    text = _IPV4.sub('<ip>', text)
    text = _WINDOWS_HOME.sub(lambda m: m.group(1) + '<user>', text)
    return _POSIX_HOME.sub(lambda m: f'/{m.group(1)}/<user>', text)


TEXT_SUFFIXES = {'.txt', '.log', '.xml', '.json', '.md', '.html'}


def sanitize_tree(directory: Path) -> int:
    """Redact every text artifact in place (e.g. emulator/Appium logs written directly by child processes)."""
    changed = 0
    for path in directory.rglob('*'):
        if path.is_file() and path.suffix.lower() in TEXT_SUFFIXES:
            original = path.read_text(encoding='utf-8', errors='replace')
            cleaned = redact(original)
            if cleaned != original:
                path.write_text(cleaned, encoding='utf-8')
                changed += 1
    return changed


def display(command: Sequence[str]) -> str:
    return redact(' '.join(str(part) for part in command))


def which(name: str, extra_dirs: Sequence[Path] = ()) -> str | None:
    """Find an executable, also trying Windows suffixes in explicit SDK directories."""
    suffixes = ['', '.exe', '.bat', '.cmd'] if os.name == 'nt' else ['']
    for directory in extra_dirs:
        for suffix in suffixes:
            candidate = Path(directory) / (name + suffix)
            if candidate.is_file():
                return str(candidate)
    return shutil.which(name)


def run(command: Sequence[str], *, timeout: float, cwd: Path | None = None, env: dict | None = None,
        log: Path | None = None, input_text: str | None = None, log_output: bool = True) -> Completed:
    """Run to completion. Raises CommandTimeout (after killing the process) and ToolMissing."""
    start = time.monotonic()
    merged = None if env is None else {**os.environ, **env}
    try:
        proc = subprocess.run([str(c) for c in command], cwd=cwd, env=merged, input=input_text,
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout,
                              text=True, encoding='utf-8', errors='replace')
    except FileNotFoundError as error:
        raise ToolMissing(f'Program not found: {command[0]}') from error
    except subprocess.TimeoutExpired as error:
        output = error.output if isinstance(error.output, str) else (error.output or b'').decode('utf-8', 'replace')
        if log:
            _write_log(log, command, (output if log_output else _withheld(output)) + f'\n[TIMEOUT after {timeout:.0f}s]')
        raise CommandTimeout(command, timeout, output) from error
    completed = Completed([str(c) for c in command], proc.returncode, proc.stdout or '',
                          round(time.monotonic() - start, 3))
    if log:
        body = completed.output if log_output else _withheld(completed.output)
        _write_log(log, command, body + f'\n[exit {completed.returncode}]')
    return completed


def run_private_binary(command: Sequence[str], *, timeout: float) -> bytes:
    """Capture sensitive binary stdout in memory only; never retain stderr or raw exceptions."""
    try:
        result = subprocess.run([str(c) for c in command], stdout=subprocess.PIPE,
                                stderr=subprocess.DEVNULL, timeout=timeout, check=False)
    except FileNotFoundError:
        raise ToolMissing('Binary capture command unavailable') from None
    except subprocess.TimeoutExpired:
        raise CommandTimeout(command, timeout) from None
    except OSError:
        raise RuntimeError('Binary capture command failed') from None
    if result.returncode != 0:
        raise RuntimeError('Binary capture command failed')
    return result.stdout


def _withheld(output: str) -> str:
    return f'[output withheld from log: {len(output)} chars; may contain other apps\' data]'



def _write_log(log: Path, command: Sequence[str], output: str) -> None:
    log.parent.mkdir(parents=True, exist_ok=True)
    with log.open('a', encoding='utf-8') as stream:
        stream.write(f'$ {display(command)}\n{redact(output)}\n')


_BACKGROUND = []


def _pump(stream, log: Path, gate, frozen, errors, log_output: bool) -> None:
    """Write redacted output; a frozen log is immutable even while its child is alive."""
    try:
        with log.open('a', encoding='utf-8') as out:
            if not log_output:
                with gate:
                    if not frozen.is_set():
                        out.write('[device child output withheld for privacy]\n')
                        out.flush()
            for line in stream:
                with gate:
                    if log_output and not frozen.is_set():
                        out.write(redact(line))
                        out.flush()
    except (OSError, ValueError) as error:
        errors.append(redact(str(error)))


def finalize_background_logs(output: Path, timeout: float = 10) -> list[str]:
    """Drain stopped children and freeze live ones before artifact hashes are computed."""
    problems = []
    for record in list(_BACKGROUND):
        process, log, pump, gate, frozen, errors = record
        if not log.resolve().is_relative_to(output.resolve()):
            continue
        if process.poll() is not None:
            pump.join(timeout)
            if pump.is_alive():
                problems.append(f'{log.name}: log thread did not finish')
        # Wait for any current write/flush, then prevent later writes.
        with gate:
            frozen.set()
        problems.extend(f'{log.name}: {error}' for error in errors)
        _BACKGROUND.remove(record)
    return problems


def start_background(command: Sequence[str], log: Path, env: dict | None = None,
                     *, log_output: bool = True) -> subprocess.Popen:
    """Start a long-running child (emulator, Appium). Its output never reaches the disk unredacted:
    it goes through a pipe and is masked line by line, so even a forced kill leaves no raw log."""
    log.parent.mkdir(parents=True, exist_ok=True)
    flags = getattr(subprocess, 'CREATE_NEW_PROCESS_GROUP', 0) if os.name == 'nt' else 0
    try:
        process = subprocess.Popen([str(c) for c in command], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                   stdin=subprocess.DEVNULL, text=True, encoding='utf-8', errors='replace',
                                   bufsize=1, env=None if env is None else {**os.environ, **env},
                                   creationflags=flags)
    except FileNotFoundError as error:
        raise ToolMissing(f'Program not found: {command[0]}') from error
    gate, frozen, errors = threading.Lock(), threading.Event(), []
    pump = threading.Thread(target=_pump, args=(process.stdout, log, gate, frozen, errors, log_output), daemon=True)
    pump.start()
    process.log_pump = pump  # type: ignore[attr-defined]
    _BACKGROUND.append((process, log, pump, gate, frozen, errors))
    return process
