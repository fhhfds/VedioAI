"""Validation entry for the vedioai-media package.

Run with the project environment:
    uv run --project src/algorithms --frozen python test/test_media_smoke.py
"""

import json
import shutil
import sys

import vedioai_media  # noqa: F401  # prove the editable package imports


def main() -> None:
    payload = {
        "python": sys.executable,
        "version": sys.version.split()[0],
        "ffmpeg_on_path": shutil.which("ffmpeg") is not None,
        "model_execution": "cloud-via-java",
    }
    print(json.dumps(payload, indent=2, ensure_ascii=False))


if __name__ == "__main__":
    main()