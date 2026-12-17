"""统一北京时间时间戳工具（与 ontomind-mcp / ontomind-ray 的 src/services/time_utils.py 对齐）。

平台约定：时间戳一律存/显示 naive 北京时间（Asia/Shanghai, UTC+8）。
Python 容器默认时区是 UTC，datetime.now() 返回 UTC 时间，比北京时间晚 8 小时，
故统一用 now_cn() 生成北京时间。
"""
from datetime import datetime, timezone, timedelta

CN_TZ = timezone(timedelta(hours=8))


def now_cn() -> datetime:
    """返回当前北京时间（naive，无 tzinfo）。"""
    return datetime.now(CN_TZ).replace(tzinfo=None)


def fromtimestamp_cn(ts: float) -> datetime:
    """把 POSIX 时间戳（epoch 秒）转成 naive 北京时间。

    等价于 datetime.fromtimestamp(ts) 但显式指定北京时间，
    不依赖容器时区（容器可能没装 tzdata / 未设 TZ）。
    """
    return datetime.fromtimestamp(ts, CN_TZ).replace(tzinfo=None)
