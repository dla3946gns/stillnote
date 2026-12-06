"""Subprocess execution with timeouts, captured logs and Windows-friendly program lookup."""
from __future__ import annotations

import dataclasses
import os
import re
import shutil
import subprocess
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


def redact(text: str) -> str:
    """Mask obvious credentials before anything is written to a report or log file."""
    return _SECRET.sub(lambda m: m.group(1) + m.group(2) + '***', text)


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
        log: Path | None = None, input_text: str | None = None) -> Completed:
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
            _write_log(log, command, output + f'\n[TIMEOUT after {timeout:.0f}s]')
        raise CommandTimeout(command, timeout, output) from error
    completed = Completed([str(c) for c in command], proc.returncode, proc.stdout or '',
                          round(time.monotonic() - start, 3))
    if log:
        _write_log(log, command, completed.output + f'\n[exit {completed.returncode}]')
    return completed


def _write_log(log: Path, command: Sequence[str], output: str) -> None:
    log.parent.mkdir(parents=True, exist_ok=True)
    with log.open('a', encoding='utf-8') as stream:
        stream.write(f'$ {display(command)}\n{redact(output)}\n')


def start_background(command: Sequence[str], log: Path, env: dict | None = None) -> subprocess.Popen:
    log.parent.mkdir(parents=True, exist_ok=True)
    stream = log.open('a', encoding='utf-8')
    flags = getattr(subprocess, 'CREATE_NEW_PROCESS_GROUP', 0) if os.name == 'nt' else 0
    try:
        return subprocess.Popen([str(c) for c in command], stdout=stream, stderr=subprocess.STDOUT,
                                env=None if env is None else {**os.environ, **env}, creationflags=flags)
    except FileNotFoundError as error:
        stream.close()
        raise ToolMissing(f'Program not found: {command[0]}') from error
