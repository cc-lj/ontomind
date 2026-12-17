"""时间工具 — 统一使用北京时间（与 Spring 后端 time-zone: Asia/Shanghai 对齐）。

背景：此前 Python 服务用 datetime.utcnow() 存 UTC 时间，而前端直接原样渲染、
不做时区转换，导致 notebook / 作业的「创建时间」比北京时间晚 8 小时。
这里统一返回 naive 的北京时间，和 Spring 存 naive 本地时间的约定保持一致。
"""
from datetime import datetime, timezone, timedelta

CN_TZ = timezone(timedelta(hours=8))


def now_cn() -> datetime:
    """返回当前北京时间（naive，不带 tz 信息）。"""
    return datetime.now(CN_TZ).replace(tzinfo=None)
