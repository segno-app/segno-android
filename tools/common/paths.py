"""Shared path helper for Python scripts and tools (mirror of scripts/lib/paths.sh).

SEGNO_WORK_ROOT is the folder containing segno-android (main repo), segno-android-wt (worktrees) and
segno-android-release (preview APKs). Default ~/Documents; set SEGNO_WORK_ROOT for another folder.

Import from scripts:  sys.path.insert(0, <repo>/tools/common); import paths
Every function reads the environment at call time, so tests can override it.
"""
import os
import pathlib
import subprocess



def work_root() -> pathlib.Path:
    return pathlib.Path((os.environ.get('SEGNO_WORK_ROOT') or str(pathlib.Path.home() / 'Documents')).rstrip('/') or '/')


def repo() -> pathlib.Path:
    """The main checkout (branch main)."""
    return work_root() / 'segno-android'


def worktrees() -> pathlib.Path:
    """The worktrees."""
    return work_root() / 'segno-android-wt'


def release_dir() -> pathlib.Path:
    return work_root() / 'segno-android-release'


def checkout(start=None) -> pathlib.Path:
    """The git checkout (worktree or main repo) containing `start` (default: this file)."""
    here = pathlib.Path(start or __file__).resolve()
    here = here if here.is_dir() else here.parent
    try:
        out = subprocess.run(['git', '-C', str(here), 'rev-parse', '--show-toplevel'],
                             capture_output=True, text=True, check=True).stdout.strip()
        return pathlib.Path(out)
    except (OSError, subprocess.CalledProcessError):
        return repo()


def as_dict() -> dict:
    return {'SEGNO_WORK_ROOT': work_root(), 'SEGNO_REPO': repo(), 'SEGNO_WT_ROOT': worktrees(),
            'SEGNO_RELEASE_DIR': release_dir(),
            'SEGNO_CHECKOUT': checkout()}


if __name__ == '__main__':  # print the resolved paths, change nothing
    for k, v in as_dict().items():
        print(f'{k}={v}')
