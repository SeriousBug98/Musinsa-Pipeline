"""brand_list_collector 의 yaml 목록 처리 단위 테스트 (DB·네트워크 불필요).

    .venv/bin/python -m pytest tests/unit/test_brand_list_flags.py -v
"""

from __future__ import annotations

import logging
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "crawler"))

from collectors.brand_list_collector import (  # noqa: E402
    EXCLUDED_BRANDS_PATH,
    TRACKED_BRANDS_PATH,
    _effective_excluded,
    _load_ids,
)


def test_load_ids_reads_key_and_strips(tmp_path):
    f = tmp_path / "x.yaml"
    f.write_text("excluded_brands:\n  - texx\n  - ' manul '\n  - ''\n", encoding="utf-8")
    assert _load_ids(f, "excluded_brands") == {"texx", "manul"}


def test_load_ids_empty_list_is_empty_set(tmp_path):
    f = tmp_path / "x.yaml"
    f.write_text("excluded_brands:\n", encoding="utf-8")
    assert _load_ids(f, "excluded_brands") == set()


def test_load_ids_missing_file_raises(tmp_path):
    with pytest.raises(FileNotFoundError):
        _load_ids(tmp_path / "nope.yaml", "excluded_brands")


def test_effective_excluded_tracked_wins_and_warns(caplog):
    with caplog.at_level(logging.WARNING):
        result = _effective_excluded({"aakam", "cord"}, {"aakam", "texx"})
    assert result == {"texx"}
    assert "aakam" in caplog.text


def test_effective_excluded_no_overlap_no_warning(caplog):
    with caplog.at_level(logging.WARNING):
        result = _effective_excluded({"aakam"}, {"texx"})
    assert result == {"texx"}
    assert caplog.text == ""


def test_real_config_files_parse():
    tracked = _load_ids(TRACKED_BRANDS_PATH, "tracked_brands")
    excluded = _load_ids(EXCLUDED_BRANDS_PATH, "excluded_brands")
    assert "aakam" in tracked
    assert excluded == {"texx", "doogiessupplyco", "unionbrotherhoods", "manul"}
