"""product_like_collector 단위 테스트 (DB·네트워크 불필요).

    .venv/bin/python -m pytest tests/unit/test_product_likes.py -v
"""

from __future__ import annotations

import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "crawler"))

from collectors import product_like_collector as plc  # noqa: E402


class FakeResponse:
    def __init__(self, items):
        self._items = items

    def raise_for_status(self):
        pass

    def json(self):
        return {"data": {"contents": {"items": self._items}}}


class FakeHttp:
    """요청마다 받은 id 를 기록하고, fail_calls 에 있는 순번의 요청은 실패시킨다."""

    def __init__(self, fail_calls=()):
        self.calls = []
        self.fail_calls = set(fail_calls)

    def post(self, url, json, timeout):
        self.calls.append((url, json))
        if len(self.calls) in self.fail_calls:
            raise RuntimeError("boom")
        return FakeResponse(
            [{"likeType": "GOODS", "relationId": i, "count": int(i) * 10} for i in json["relationIds"]]
        )


@pytest.fixture(autouse=True)
def no_sleep(monkeypatch):
    monkeypatch.setattr(plc, "polite_sleep", lambda: None)


def test_fetch_all_splits_into_batches_of_200():
    http = FakeHttp()
    ids = [str(i) for i in range(450)]

    likes = plc._fetch_all(http, ids)

    assert [len(body["relationIds"]) for _, body in http.calls] == [200, 200, 50]
    assert {url for url, _ in http.calls} == {plc.LIKE_URL}
    assert len(likes) == 450
    assert likes["7"] == 70


def test_fetch_all_keeps_other_batches_when_one_fails():
    likes = plc._fetch_all(FakeHttp(fail_calls=[2]), [str(i) for i in range(450)])

    assert len(likes) == 250
    assert "0" in likes and "200" not in likes and "449" in likes


def test_fetch_all_raises_when_nothing_received():
    with pytest.raises(RuntimeError, match="no like counts"):
        plc._fetch_all(FakeHttp(fail_calls=[1, 2, 3]), [str(i) for i in range(450)])
