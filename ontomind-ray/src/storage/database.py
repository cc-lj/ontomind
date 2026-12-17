"""
ontomind-ray 数据库层 — 仅管理 mdp_ray_job 表
"""
from datetime import datetime, timedelta
from typing import Optional
from loguru import logger
from sqlalchemy import Column, String, Integer, Text, Boolean, TIMESTAMP, UniqueConstraint, text
from sqlalchemy.engine import make_url
from sqlalchemy.orm import DeclarativeBase, validates
from sqlalchemy.ext.asyncio import AsyncSession, create_async_engine, async_sessionmaker
from src.config import settings

# 密码经 RAY_DB_PASSWORD 单独注入（避免 URL 内嵌特殊字符如 @ 破坏解析）；未设则回退 URL 内嵌密码
_url = make_url(settings.database_url)
if settings.db_password:
    _url = _url.set(password=settings.db_password)
engine = create_async_engine(_url, echo=False, pool_size=3)
async_session = async_sessionmaker(engine, class_=AsyncSession, expire_on_commit=False)

# 北京时间默认时间戳（postgres 默认时区是 UTC，直接用 now() 会存成 UTC，比北京时间晚 8 小时）
_CN_NOW = text("(now() at time zone 'Asia/Shanghai')")


def _trunc64(value):
    """截断到 varchar(64) 列长度，防客户端传入超长 ID 导致 PG 写库被拒。"""
    if value is None:
        return None
    if not isinstance(value, str):
        value = str(value)
    return value[:64] if len(value) > 64 else value


class Base(DeclarativeBase):
    pass


class MdpRayJob(Base):
    __tablename__ = "mdp_ray_job"
    id = Column(String(64), primary_key=True)
    tenant_id = Column(String(64), nullable=False)
    name = Column(String(300), nullable=False)
    job_type = Column(String(30), nullable=False, default="NOTEBOOK_SCHEDULE")
    notebook_id = Column(String(64))
    parameters_json = Column(Text)
    config_json = Column(Text)
    status = Column(String(20), default="pending")
    progress = Column(Integer, default=0)
    result_json = Column(Text)
    error_message = Column(Text)
    ray_job_id = Column(String(200))
    script_path = Column(String(500))
    schedule_cron = Column(String(100))
    schedule_enabled = Column(Boolean, default=False)
    started_at = Column(TIMESTAMP)
    completed_at = Column(TIMESTAMP)
    created_by = Column(String(100))
    created_at = Column(TIMESTAMP, server_default=_CN_NOW)
    updated_at = Column(TIMESTAMP, server_default=_CN_NOW)

    @validates("tenant_id", "notebook_id")
    def _truncate_short_ids(self, key, value):
        return _trunc64(value)


class MdpNotebook(Base):
    """Notebook 记录（与 ontomind-mcp 共享同一张表 mdp_notebook）"""
    __tablename__ = "mdp_notebook"
    id = Column(String(64), primary_key=True)
    tenant_id = Column(String(64), nullable=False)
    name = Column(String(300), nullable=False)
    description = Column(Text)
    jupyter_path = Column(String(500))
    default_datasource_id = Column(String(64))
    polaris_catalog_ref = Column(String(200))
    status = Column(String(20), default="draft")
    created_by = Column(String(100))
    created_at = Column(TIMESTAMP, server_default=_CN_NOW)
    updated_at = Column(TIMESTAMP, server_default=_CN_NOW)

    __table_args__ = (
        UniqueConstraint("created_by", "name", name="uq_mdp_notebook_created_by_name"),
    )

    @validates("tenant_id", "default_datasource_id")
    def _truncate_short_ids(self, key, value):
        return _trunc64(value)


class MdpSchemaMigration(Base):
    """一次性数据迁移记录表（幂等迁移用 marker 行去重）"""
    __tablename__ = "mdp_schema_migrations"
    id = Column(String(200), primary_key=True)
    applied_at = Column(TIMESTAMP)


# 一次性数据迁移：历史时间戳由 UTC 转北京时间（+8h），幂等（marker 行去重，仅执行一次）。
# 背景：旧代码依赖 postgres now()（默认 UTC）存时间，比北京时间晚 8 小时。
#
# 护栏：marker 只能证明「这个库执行过一次」，防不住「数据还在、marker 却丢了」
# （只拷数据表的局部恢复、换库导数据、手工清表）。这类库若再整表 +8h，北京时间会被
# 推成反向偏 8 小时的错误，且新 marker 一写就再也纠不回来。故执行前探测：
# UTC 存储下最新时间戳最大只能是「此刻 - 8h」（即使刚写入），所以最新值晚于
# 「此刻 - 8h + 时钟余量」的表，存的一定已经是北京时间 → 跳过并告警。
# 残余盲区：表若闲置超过「8h - 时钟余量」，已迁移与未迁移的数值区间重叠、无法区分，
# 仍按未迁移处理（沿用原行为）。故本地恢复后建议直接查 mdp_schema_migrations 确认。
_TZ_FIX_MIGRATION_ID = "fix_tz_utc_to_cn_ray_v1"

# (表名, 最新时间探测列, 迁移 SQL)
_TZ_FIX_MIGRATION_TABLES = [
    (
        "mdp_ray_job",
        "greatest(created_at, updated_at, started_at, completed_at)",
        "UPDATE mdp_ray_job SET created_at = created_at + interval '8 hours', "
        "updated_at = updated_at + interval '8 hours', "
        "started_at = started_at + interval '8 hours', "
        "completed_at = completed_at + interval '8 hours'",
    ),
]

# 判定余量：应用容器与 DB 的时钟可能有偏差，留 2h 缓冲，宁可少判「已是北京时间」
_TZ_FIX_SKEW = timedelta(hours=2)

_TZ_FIX_MARKER_SQL = (
    "INSERT INTO mdp_schema_migrations (id, applied_at) "
    "VALUES (:id, (now() at time zone 'Asia/Shanghai'))"
)


async def _detect_already_cn(conn, table: str, probe: str) -> Optional[datetime]:
    """探测表内最新时间戳是否已是北京时间，是则返回该值，否则返回 None。

    UTC 存储时最新值必然 ≤ 此刻 - 8h，故「最新值 > 此刻 - 8h + 时钟余量」只可能是
    北京时间（即迁移其实已经生效、只是 marker 丢了）。空表返回 None（迁移无副作用）。
    """
    row = (
        await conn.execute(
            text(
                f"SELECT max({probe}) AS latest, "
                "(now() at time zone 'Asia/Shanghai') AS now_cn "
                f"FROM {table}"
            )
        )
    ).first()
    if row is None or row[0] is None:
        return None
    latest, now_cn = row
    return latest if latest > now_cn - timedelta(hours=8) + _TZ_FIX_SKEW else None


async def init_db():
    async with engine.begin() as conn:
        await conn.run_sync(Base.metadata.create_all)
        # 增量迁移：为已有的 mdp_ray_job 表补齐 script_path 列
        await conn.execute(
            text("ALTER TABLE mdp_ray_job ADD COLUMN IF NOT EXISTS script_path VARCHAR(500)")
        )
        # 增量迁移：为 mdp_notebook 的 (created_by, name) 建立唯一约束（先去重再约束）
        await conn.execute(text(
            """
            WITH dup AS (
                SELECT id,
                       ROW_NUMBER() OVER (PARTITION BY created_by, name ORDER BY created_at) AS rn
                FROM mdp_notebook
            )
            UPDATE mdp_notebook nb
            SET name = nb.name || '__' || dup.rn
            FROM dup
            WHERE nb.id = dup.id AND dup.rn > 1
            """
        ))
        await conn.execute(text(
            """
            DO $$
            BEGIN
                IF NOT EXISTS (
                    SELECT 1 FROM pg_constraint WHERE conname = 'uq_mdp_notebook_created_by_name'
                ) THEN
                    ALTER TABLE mdp_notebook
                        ADD CONSTRAINT uq_mdp_notebook_created_by_name UNIQUE (created_by, name);
                END IF;
            END $$;
            """
        ))
        # 一次性数据迁移：历史时间戳 UTC → 北京时间（+8h），幂等 + 防重复偏移护栏
        done = await conn.execute(
            text("SELECT 1 FROM mdp_schema_migrations WHERE id = :id"),
            {"id": _TZ_FIX_MIGRATION_ID},
        )
        if done.scalar() is None:
            for table, probe, sql in _TZ_FIX_MIGRATION_TABLES:
                latest = await _detect_already_cn(conn, table, probe)
                if latest is not None:
                    logger.warning(
                        f"[时区迁移] {table} 最新时间戳 {latest} 已是北京时间，但缺少迁移标记，"
                        "疑为 marker 丢失（局部恢复/换库导数据）→ 跳过本次 +8h，避免重复偏移；"
                        "若确认该表存的其实是 UTC，请手工执行迁移 SQL 后重启"
                    )
                    continue
                await conn.execute(text(sql))
                logger.info(f"[时区迁移] {table} 时间戳已 +8h（UTC → 北京时间）")
            await conn.execute(text(_TZ_FIX_MARKER_SQL), {"id": _TZ_FIX_MIGRATION_ID})
