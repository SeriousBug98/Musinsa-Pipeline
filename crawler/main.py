import argparse
import logging
import logging.handlers
import sys
from datetime import datetime
from pathlib import Path

from apscheduler.schedulers.blocking import BlockingScheduler
from apscheduler.triggers.cron import CronTrigger

from collectors.brand_list_collector import collect_brand_list
from collectors.fan_collector import collect_fans
from collectors.product_collector import collect_new_products
from collectors.product_like_collector import collect_product_likes
from collectors.ranking_collector import collect_rankings
from collectors.snap_collector import collect_snap_mentions


LOG_DIR = Path(__file__).resolve().parent / "logs"
LOG_DIR.mkdir(exist_ok=True)

# --job 단발 실행용 (GitHub Actions cron). 예외를 삼키지 않아 실패 시 exit 1.
ONE_SHOT_JOBS = {
    "brand_list": collect_brand_list,
    "rankings": collect_rankings,
    "fans": collect_fans,
    "products": collect_new_products,
    "product_likes": collect_product_likes,
    "snaps": collect_snap_mentions,
}


def setup_logging() -> None:
    log_file = LOG_DIR / f"crawler-{datetime.now().strftime('%Y-%m-%d')}.log"
    handler = logging.handlers.TimedRotatingFileHandler(
        log_file, when="midnight", backupCount=30, encoding="utf-8"
    )
    formatter = logging.Formatter(
        "%(asctime)s [%(levelname)s] %(name)s - %(message)s"
    )
    handler.setFormatter(formatter)

    stream = logging.StreamHandler()
    stream.setFormatter(formatter)

    root = logging.getLogger()
    root.setLevel(logging.INFO)
    root.addHandler(handler)
    root.addHandler(stream)


def job_brand_list() -> None:
    try:
        collect_brand_list()
    except Exception:
        logging.exception("brand_list job failed")


def job_rankings() -> None:
    try:
        collect_rankings()
    except Exception:
        logging.exception("rankings job failed")


def job_fans() -> None:
    try:
        collect_fans()
    except Exception:
        logging.exception("fans job failed")


def job_products() -> None:
    try:
        collect_new_products()
    except Exception:
        logging.exception("products job failed")


def job_product_likes() -> None:
    try:
        collect_product_likes()
    except Exception:
        logging.exception("product_likes job failed")


def job_snaps() -> None:
    try:
        collect_snap_mentions()
    except Exception:
        logging.exception("snaps job failed")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--job", choices=ONE_SHOT_JOBS, help="지정 시 해당 작업만 1회 실행 후 종료")
    args = parser.parse_args()

    setup_logging()
    logger = logging.getLogger(__name__)

    if args.job:
        try:
            count = ONE_SHOT_JOBS[args.job]()
        except Exception:
            logger.exception("%s job failed", args.job)
            sys.exit(1)
        logger.info("%s job done: %s", args.job, count)
        return

    scheduler = BlockingScheduler(timezone="Asia/Seoul")

    scheduler.add_job(
        job_brand_list,
        trigger=CronTrigger(hour=3),
        id="brand_list",
        name="브랜드 목록 수집",
        max_instances=1,
    )
    # rankings: 2,8,14,20시 — products(0,6,12,18시)와 겹치지 않도록 오프셋
    scheduler.add_job(
        job_rankings,
        trigger=CronTrigger(hour="2,8,14,20"),
        id="rankings",
        name="브랜드 랭킹 수집",
        max_instances=1,
    )
    scheduler.add_job(
        job_fans,
        trigger=CronTrigger(hour=0),
        id="fans",
        name="브랜드 팬수 수집",
        max_instances=1,
    )
    scheduler.add_job(
        job_products,
        trigger=CronTrigger(hour="0,6,12,18"),
        id="products",
        name="신상품 품절 현황 수집",
        max_instances=1,
    )
    scheduler.add_job(
        job_product_likes,
        trigger=CronTrigger(hour=0, minute=22),
        id="product_likes",
        name="신상품 좋아요 수집",
        max_instances=1,
    )
    # DAILY 랭킹은 정오(12:00) 갱신 → 13시에 1회 수집
    scheduler.add_job(
        job_snaps,
        trigger=CronTrigger(hour=13),
        id="snaps",
        name="스냅 STREET 버즈 수집",
        max_instances=1,
    )

    logger.info("scheduler starting with %d jobs", len(scheduler.get_jobs()))
    try:
        scheduler.start()
    except (KeyboardInterrupt, SystemExit):
        logger.info("scheduler stopped")


if __name__ == "__main__":
    main()
