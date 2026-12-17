"""
PolarisAutoSyncService — 主动元数据发现与同步
支持：全量同步 + 增量变更检测 + 深度元数据采集 + 定时扫描 + 实时触发
"""
import asyncio
import json
import time
from src.services.time_utils import now_cn
from loguru import logger
from sqlalchemy import select
from sqlalchemy.dialects.postgresql import insert as upsert

from src.config import settings
from src.services.server_client import server_client
from src.services.polaris_client import polaris_client
from src.storage.database import async_session, MdpSyncLog


# 数据库系统 schema：这些 schema 下全是元数据/系统视图，不是数据资产，不应同步到 Polaris。
# （历史上 information_schema.FILES 曾泄漏进来，Polaris create_table 抛 500）
SYSTEM_SCHEMAS = {
    "information_schema", "performance_schema", "mysql", "sys",
    "pg_catalog", "pg_toast", "system", "temp",
    # StarRocks / OceanBase / Doris 系统库
    "oceanbase", "__recyclebin", "__internal_schema",
}


def _is_system_schema(schema_name: str) -> bool:
    """是否系统 schema（含 StarRocks 统计/审计库前缀）。"""
    s = (schema_name or "").lower()
    return s in SYSTEM_SCHEMAS or s.startswith("_statistics_") or s.startswith("starrocks_audit_db")
# Iceberg REST Catalog 在 namespace 一级保留的路径段：Polaris 对同名表抛
# invalid_path_key_for_passthrough_resolved_path（500），无法托管，需跳过。
# tables/views/files/properties 是标准 Iceberg REST 子资源，models 是 Polaris 扩展。
RESERVED_TABLE_NAMES = {"files", "tables", "views", "properties", "models"}


class PolarisAutoSyncService:
    """主动元数据发现引擎：自动扫描、采集、同步全平台数据资产"""

    def __init__(self):
        self._task: asyncio.Task | None = None
        self._stats = {"tables_added": 0, "tables_updated": 0, "tables_removed": 0,
                       "columns_added": 0, "columns_modified": 0}
        # 全量扫描节流：单飞锁 + 最小间隔，避免 notifyRefresh 通知风暴导致并发全量重扫
        self._sync_lock = asyncio.Lock()
        self._last_full_sync_at = 0.0

    # ========================================================================
    # 全量同步（启动时 + 定时触发 + 实时触发）
    # ========================================================================

    async def initial_sync(self):
        """启动时全量同步：主动扫描所有数据源，采集表结构+列元数据+统计信息"""
        logger.info("=== PolarisAutoSync: 开始全量元数据扫描 ===")
        self._stats = {"tables_added": 0, "tables_updated": 0, "tables_removed": 0,
                       "columns_added": 0, "columns_modified": 0}

        # 同步是后台任务，没有终端用户身份；以固定服务主体调 server REST，
        # 否则 IAM 的 checkRead 会把「内部服务未转发身份」判为匿名 → /datasources 403。
        async with server_client.service_identity():
            try:
                datasources = await server_client.get_datasources()
                logger.info(f"  发现 {len(datasources)} 个数据源")

                for ds in datasources:
                    ds_id = ds.get("id", "")
                    ds_name = ds.get("name", ds_id)
                    ds_type = ds.get("type", "JDBC")
                    ns = f"datasource_{ds_id}"

                    try:
                        await self._sync_datasource(ds_id, ds_name, ds_type, ns)
                    except Exception as e:
                        logger.warning(f"  数据源 [{ds_name}] 扫描异常(跳过): {e}")
                        continue

            except Exception as e:
                logger.warning(f"全量扫描异常: {e}")

            logger.info(f"=== 扫描完成: 表新增 {self._stats['tables_added']} "
                        f"更新 {self._stats['tables_updated']} "
                        f"清理 {self._stats['tables_removed']} ===")
            self._last_full_sync_at = time.monotonic()

    async def _sync_datasource(self, ds_id: str, ds_name: str, ds_type: str, ns: str):
        """同步单个数据源的所有表"""
        # 表数上限兜底：超大库（Oracle 8 万张表）扁平 namespace 下建表时，Polaris 路径重叠检查
        # 要列出同 namespace 全部同级实体 → 单次建表 O(N) 查询 + 全量同步 O(N²)，撑爆 PG 容器 OOM。
        # 超过上限直接跳过自动同步，浏览走 ontomind-server 直连兜底（server_client.get_datasource_tables）。
        cap = settings.polaris_max_tables_per_datasource
        if cap > 0:
            try:
                # 先拿轻量表摘要数表数（不含列定义），避免对超大库物化全量列
                summaries = await server_client.get_datasource_table_summaries(ds_id)
                table_count = len(summaries) if isinstance(summaries, list) else 0
            except Exception as e:
                logger.debug(f"  表数上限检查失败(回退全量表): {e}")
                table_count = -1
            if table_count > cap:
                logger.warning(
                    f"  数据源 [{ds_name}] 共 {table_count} 张表，超过上限 {cap}，"
                    f"跳过 Polaris 自动同步（避免扁平 namespace 建表重叠检查 O(N²) 撑爆 PG）；"
                    f"浏览该数据源走 ontomind-server 直连兜底。"
                )
                return

        tables = await server_client.get_datasource_tables(ds_id)
        # 摘要接口不可用时的兜底二次校验（正常情况下上面已拦）
        if cap > 0 and len(tables) > cap:
            logger.warning(
                f"  数据源 [{ds_name}] 共 {len(tables)} 张表，超过上限 {cap}，"
                f"跳过 Polaris 自动同步；浏览该数据源走 ontomind-server 直连兜底。"
            )
            return
        current_table_names = set()

        for table in tables:
            tname = table.get("tableName", table.get("name", ""))
            if not tname:
                continue
            # 防御：部分 JDBC 驱动返回 "public.table" 格式，剥离 schema 前缀
            schema_name = table.get("schema", "public")
            if "." in tname and not table.get("schema"):
                parts = tname.split(".", 1)
                schema_name, tname = parts[0], parts[1]
            elif "." in tname:
                # schema 已显式声明，tname 中的前缀是多余的，去掉
                tname = tname.split(".", 1)[1] if tname.startswith(schema_name + ".") else tname

            # 防御：跳过系统 schema 下的元数据视图（information_schema.FILES 等）与
            # Iceberg REST 保留表名，避免 Polaris create_table 抛 500 刷 ERROR 日志。
            if _is_system_schema(schema_name):
                logger.info(f"    跳过系统 schema 表: {schema_name}.{tname}")
                continue
            if tname.lower() in RESERVED_TABLE_NAMES:
                logger.warning(f"    跳过 Iceberg 保留表名: {schema_name}.{tname}（Polaris 无法托管）")
                continue

            # 跳过无 SELECT 权限的表：PG 系（GaussDB/openGauss/PG）元数据 world-readable，
            # 但数据查询受限，同步进 Polaris 只会产生后续实例化/查询失败的「僵尸表」。
            # readable 仅 PG 系探测返回 true/false，非 PG 系为 null（不跳过）。
            if table.get("readable") is False:
                logger.info(f"    跳过无 SELECT 权限表: {schema_name}.{tname}")
                continue

            current_table_names.add(tname)

            # 清理脏数据：如果 Polaris 中存在 "schema.table" 格式的旧记录，删掉
            stale_name = f"{schema_name}.{tname}"
            try:
                await polaris_client.drop_table(ns, stale_name)
            except Exception:
                pass

            try:
                columns = table.get("columns", [])
                enriched_columns = [{
                    "name": col.get("name", ""),
                    "type": col.get("type", "STRING"),
                    "comment": col.get("comment", col.get("remarks", "")),
                    "nullable": col.get("nullable", True),
                    "tags": _infer_column_tags(col)
                } for col in columns]

                is_new = not await self._was_synced("datasource", f"{ds_id}:{tname}")

                await polaris_client.create_table(ns, tname, enriched_columns, {
                    "source_type": ds_type, "source_name": ds_name,
                    "schema": schema_name,
                    "last_scanned": now_cn().isoformat(),
                    "column_count": str(len(enriched_columns)),
                    "fk_relations": json.dumps(table.get("foreignKeys", [])),
                })
                await self._log_sync("datasource", f"{ds_id}:{tname}", f"ontomind.{ns}.{tname}")
                if is_new: self._stats["tables_added"] += 1
                else: self._stats["tables_updated"] += 1
            except Exception as e:
                logger.warning(f"    表 [{tname}] 同步异常(跳过): {e}")
                continue

        removed = await self._cleanup_removed_tables(ns, current_table_names)
        self._stats["tables_removed"] += removed

    # ========================================================================
    # 增量同步 + 实时刷新
    # ========================================================================

    async def incremental_sync(self):
        """定时增量同步（每 N 分钟）"""
        await self._throttled_scan("定时增量扫描")

    async def refresh(self):
        """实时触发（ontomind-server 通知）"""
        await self._throttled_scan("收到资产变更通知")

    async def startup_sync(self):
        """启动时全量同步：走带锁的 _throttled_scan，避免与 refresh/incremental 并发重扫。

        此前 main.py 启动时直接调 initial_sync() 未持有 _sync_lock，ontomind-server 的
        catalog/refresh 通知风暴会让 _throttled_scan 抢到空闲锁再起一个全量扫描，导致
        两个扫描并发、每张表在 Polaris 侧 POST 两次（幂等但浪费一倍 + 刷日志）。
        """
        await self._throttled_scan("启动全量扫描")

    async def _throttled_scan(self, reason: str):
        """节流 + 单飞：合并高频触发，避免通知风暴导致并发全量重扫。

        - 距上次扫描不足 min_refresh_interval_seconds 直接跳过；
        - 已有扫描进行中则合并（拿到锁后二次确认，避免排队重复扫描）。
        """
        interval = settings.min_refresh_interval_seconds
        if time.monotonic() - self._last_full_sync_at < interval:
            logger.debug(f"PolarisAutoSync: 距上次扫描不足 {interval}s，跳过本次触发（{reason}）")
            return
        if self._sync_lock.locked():
            logger.debug(f"PolarisAutoSync: 已有扫描进行中，合并本次触发（{reason}）")
            return
        async with self._sync_lock:
            # 双检：拿到锁后再次确认是否仍需扫描（可能刚被并发请求扫过）
            if time.monotonic() - self._last_full_sync_at < interval:
                logger.debug(f"PolarisAutoSync: 锁内二次确认后跳过（{reason}）")
                return
            logger.info(f"PolarisAutoSync: {reason}，开始重新扫描")
            await self.initial_sync()

    # ========================================================================
    # 深度元数据采集
    # ========================================================================

    async def _fetch_row_count(self, ds_id: str, table_name: str, schema: str) -> int:
        """通过 ontomind-server 获取表的近似行数"""
        try:
            result = await server_client.get_table_preview(ds_id, table_name, limit=1, schema=schema)
            return 0  # ontomind-server data API doesn't return count, skip for now
        except Exception:
            return 0

    async def _was_synced(self, source_type: str, source_id: str) -> bool:
        """检查资产是否已同步过"""
        try:
            async with async_session() as session:
                result = await session.execute(
                    select(MdpSyncLog).where(
                        MdpSyncLog.source_type == source_type,
                        MdpSyncLog.source_id == source_id
                    )
                )
                return result.scalar_one_or_none() is not None
        except Exception:
            return False

    async def _cleanup_removed_tables(self, namespace: str, current_tables: set) -> int:
        """清理 Polaris 中已被删除的表"""
        removed = 0
        try:
            polaris_tables = await polaris_client.list_tables(namespace)
            for tbl in polaris_tables:
                tname = tbl.get("name", tbl) if isinstance(tbl, dict) else tbl
                if str(tname) not in current_tables and str(tname) not in ("name",):
                    try:
                        await polaris_client.drop_table(namespace, str(tname))
                        removed += 1
                        logger.info(f"  清理已删除表: {namespace}.{tname}")
                    except Exception:
                        pass
        except Exception:
            pass
        return removed

    # ========================================================================
    # 同步日志
    # ========================================================================

    async def _log_sync(self, source_type: str, source_id: str, polaris_ref: str):
        try:
            async with async_session() as session:
                stmt = upsert(MdpSyncLog).values(
                    source_type=source_type, source_id=source_id,
                    polaris_ref=polaris_ref, last_synced_at=now_cn()
                ).on_conflict_do_update(
                    constraint="mdp_polaris_sync_log_source_type_source_id_key",
                    set_={"polaris_ref": polaris_ref, "last_synced_at": now_cn()}
                )
                await session.execute(stmt)
                await session.commit()
        except Exception as e:
            logger.debug(f"Sync log write failed: {e}")

    async def start_periodic(self):
        async def _loop():
            while True:
                await asyncio.sleep(settings.sync_interval_minutes * 60)
                try:
                    await self.incremental_sync()
                except Exception as e:
                    logger.error(f"定时扫描异常: {e}")
        self._task = asyncio.create_task(_loop())


def _infer_column_tags(col: dict) -> list:
    """根据列名和注释自动推断标签（PII/金融/时间等）"""
    name = (col.get("name", "") + col.get("comment", "")).lower()
    tags = []
    pii_keywords = ["cert", "id_card", "身份证", "phone", "电话", "mobile", "手机",
                    "name", "姓名", "address", "地址", "email", "邮箱", "bank", "银行"]
    time_keywords = ["date", "time", "日期", "时间", "create", "update"]
    money_keywords = ["amount", "money", "金额", "price", "价格", "invest", "投资"]

    if any(kw in name for kw in pii_keywords):
        tags.append("PII")
    if any(kw in name for kw in time_keywords):
        tags.append("temporal")
    if any(kw in name for kw in money_keywords):
        tags.append("financial")
    return tags


sync_service = PolarisAutoSyncService()
