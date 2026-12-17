"""
Agent Card Generator — 动态生成 openJiuwen 兼容的 Agent Card JSON

数据来源:
- a2a_config.yaml → 身份、安全、端点配置
- MCP Server  → Skills/Tools 清单（动态扫描）
- 静态默认值  → capabilities, modes, transport

标准对齐:
- Agent Card 规范 (https://a2a-protocol.org)
- RFC 8615 Well-Known URI
- OpenAPI 3.x securitySchemes
- openJiuwen channels.a2a 配置段
"""
import os
import yaml
from pathlib import Path
from typing import Optional

from src.ontomind_agent.utils.logger import logger

# ── 默认配置路径 ──────────────────────────────────────────

DEFAULT_CONFIG_DIR = os.path.expanduser("~/.hermes")
DEFAULT_CONFIG_PATH = os.path.join(DEFAULT_CONFIG_DIR, "a2a_config.yaml")


# ── 配置加载 ──────────────────────────────────────────────

def load_a2a_config(config_path: str = None) -> dict:
    """加载 A2A 配置文件，带默认值填充"""
    path = config_path or DEFAULT_CONFIG_PATH
    config = {}

    if os.path.isfile(path):
        try:
            with open(path, "r", encoding="utf-8") as f:
                config = yaml.safe_load(f) or {}
        except Exception as e:
            logger.warning(f"[AgentCard] 加载配置失败: {path}, 错误: {e}")

    a2a = config.get("a2a", {})
    if not isinstance(a2a, dict):
        a2a = {}
        config["a2a"] = a2a
    server = a2a.get("server", {})
    if not isinstance(server, dict):
        server = {}
        a2a["server"] = server
    a2a.setdefault("clients", [])
    a2a.setdefault("policy", {})
    a2a["policy"].setdefault("maxConcurrency", 5)
    a2a["policy"].setdefault("heartbeatSec", 30)
    a2a["policy"].setdefault("taskTTL", 86400)

    # 填充默认值（A2A 复用 Agent 服务端口，无需 host/port）
    if not server.get("rpc_path"):
        server.setdefault("rpc_path", "/a2a")
    if not server.get("card_path"):
        server.setdefault("card_path", "/.well-known/agent-card.json")
    if not a2a.get("enabled"):
        a2a["enabled"] = False

    agent = server.get("agent", {})
    agent.setdefault("name", "OntoMind 本体智能体")
    agent.setdefault("version", "1.0.0")
    agent.setdefault("description", "提供本体知识查询、构建、推理验证能力，支持多智能体协同访问")
    agent.setdefault("url", "")  # 必填，管理员需配置实际对外地址
    agent.setdefault("documentationUrl", "")
    agent.setdefault("capabilities", {})
    agent["capabilities"].setdefault("streaming", True)
    agent["capabilities"].setdefault("pushNotifications", False)
    agent["capabilities"].setdefault("extendedAgentCard", False)
    agent.setdefault("defaultInputModes", ["text"])
    agent.setdefault("defaultOutputModes", ["text"])
    agent.setdefault("provider", {})
    agent["provider"].setdefault("organization", "OntoMind")
    agent["provider"].setdefault("url", "")
    agent["provider"].setdefault("contactEmail", "")
    agent["capabilities"].setdefault("streaming", True)
    agent["capabilities"].setdefault("pushNotifications", False)
    agent["capabilities"].setdefault("extendedAgentCard", False)
    agent.setdefault("defaultInputModes", ["text"])
    agent.setdefault("defaultOutputModes", ["text"])
    agent.setdefault("provider", {})
    agent["provider"].setdefault("organization", "OntoMind")

    server.setdefault("publishedInstanceBases", [])
    # 虚拟库：已发布数据库（数据源名称）与外部 MCP 服务名称；空=不限制（保持旧行为挂载全部）
    server.setdefault("publishedDatasources", [])
    server.setdefault("publishedMcpServers", [])

    security = server.get("security", {})
    security.setdefault("auth_method", "bearer")

    return config


def save_a2a_config(config: dict, config_path: str = None):
    """持久化 A2A 配置（写本地 + 镜像 MinIO 兜底，容器重建后可恢复）"""
    path = config_path or DEFAULT_CONFIG_PATH
    os.makedirs(os.path.dirname(path), exist_ok=True)
    try:
        with open(path, "w", encoding="utf-8") as f:
            yaml.safe_dump(config, f, allow_unicode=True, default_flow_style=False)
        logger.info(f"[AgentCard] 配置已保存: {path}")
    except Exception as e:
        logger.error(f"[AgentCard] 保存配置失败: {path}, 错误: {e}")
        raise

    # 镜像到 MinIO 作为持久副本（仅默认路径；失败非致命，不影响主流程）
    if path == DEFAULT_CONFIG_PATH:
        try:
            from src.ontomind_agent.services import minio_client
            if minio_client.upload_a2a_config(path):
                logger.info("[AgentCard] A2A 配置已镜像到 MinIO")
        except Exception as e:
            logger.warning(f"[AgentCard] A2A 配置镜像 MinIO 失败（非致命）: {e}")


# ── Agent Card 构建 ───────────────────────────────────────

def _build_openapi_security_schemes(security_config: dict) -> dict:
    """将安全配置转换为 OpenAPI 3.x securitySchemes 格式

    Agent Card 中只声明方案类型，不包含凭据值。凭据通过带外渠道配置。
    """
    auth_method = security_config.get("auth_method", "bearer")

    schemes = {}
    if auth_method == "bearer":
        schemes["bearerToken"] = {
            "type": "http",
            "scheme": "bearer",
            "description": "Bearer Token 认证 — 在 Authorization header 中传递",
        }
        bearer_cfg = security_config.get("bearer", {})
        if bearer_cfg.get("token_endpoint"):
            schemes["bearerToken"]["tokenEndpoint"] = bearer_cfg["token_endpoint"]

    elif auth_method == "apiKey":
        schemes["apiKey"] = {
            "type": "apiKey",
            "in": "header",
            "name": "X-API-Key",
            "description": "API Key 认证 — 在 X-API-Key header 中传递",
        }

    elif auth_method == "oauth2":
        schemes["oauth2"] = {
            "type": "oauth2",
            "flows": {
                "clientCredentials": {
                    "tokenUrl": security_config.get("oauth2", {}).get("token_endpoint", "/a2a/auth/token"),
                    "scopes": {
                        "ontomind:read": "读取本体数据",
                        "ontomind:write": "写入本体数据",
                    },
                }
            },
        }

    return schemes


async def _get_mcp_tool_skills() -> list[dict]:
    """从 MCP Server 动态获取工具列表，转换为 A2A Skill 格式

    与 hermes._fetch_mcp_tools_from_server() 使用相同的 API 路径。
    """
    try:
        import httpx
        from src.ontomind_agent.config import get_settings

        config = get_settings()
        mcp_base_url = config.server_api_url.replace("/api/v1", "")

        async with httpx.AsyncClient(
            base_url=mcp_base_url,
            timeout=httpx.Timeout(15.0, connect=5.0),
        ) as http_client:
            response = await http_client.get("/mcp/tools/list")
            if response.status_code != 200:
                logger.warning(f"[AgentCard] MCP Server 返回 {response.status_code}")
                return []

            data = response.json()
            tools = data.get("tools", [])

            skills = []
            for tool in tools:
                name = tool.get("name", "")
                if not name:
                    continue
                skills.append({
                    "id": f"mcp-{name}",
                    "name": name,
                    "description": tool.get("description", f"MCP 工具: {name}"),
                    "tags": ["mcp", "ontology", "knowledge-graph"],
                    "inputModes": ["text"],
                    "outputModes": ["text"],
                    "security": {},
                })

            logger.info(f"[AgentCard] 从 MCP Server 获取了 {len(skills)} 个工具")
            return skills

    except Exception as e:
        logger.warning(f"[AgentCard] 无法从 MCP Server 获取工具列表: {e}")
        return []


def _get_disk_skills() -> list[dict]:
    """从磁盘 ~/.hermes/skills/ 扫描用户已发布的自定义技能

    直接复用 Hermes 的 _scan_hermes_skills_from_disk() 精确扫描逻辑，
    与"本体智能体-我的技能"页面展示的技能列表完全一致。
    """
    try:
        from src.ontomind_agent.routes.hermes import _scan_hermes_skills_from_disk
        hermes_skills = _scan_hermes_skills_from_disk()
    except Exception as e:
        logger.warning(f"[AgentCard] 磁盘技能扫描失败: {e}")
        return []

    skills = []
    for hs in hermes_skills:
        skills.append({
            "id": f"disk-{hs.name}",
            "name": hs.name,
            "description": hs.description or f"技能: {hs.name}",
            "tags": ["skill", hs.source or "custom"],
            "inputModes": ["text"],
            "outputModes": ["text"],
            "security": {},
        })

    logger.info(f"[AgentCard] 从磁盘扫描到 {len(skills)} 个用户技能")
    return skills


async def _get_instance_bases() -> list[dict]:
    """从 Java 后端获取已加载数据的实例化库列表

    仅返回状态为 'loaded' 的流水线任务对应的本体实例，
    与前端 DataBrowser 页面的过滤逻辑保持一致。
    """
    try:
        import httpx
        from src.ontomind_agent.config import get_settings

        config = get_settings()
        base_url = config.server_api_url  # e.g. http://ontomind-server:17387/api/v1

        async with httpx.AsyncClient(timeout=httpx.Timeout(15.0, connect=5.0)) as client:
            # 1. 获取所有 pipeline tasks，筛选 loaded 状态
            #    Java Result<Page> → {"code":200, "data":{"content":[...], "totalElements":N}}
            tasks_resp = await client.get(
                f"{base_url}/instantiation/pipeline/tasks",
                params={"size": 10000},
            )
            tasks_data = tasks_resp.json()
            tasks_page = tasks_data.get("data", tasks_data)  # 解包 Result
            tasks = tasks_page.get("content", []) if isinstance(tasks_page, dict) else []
            if not isinstance(tasks, list):
                tasks = []

            loaded_instance_ids = set()
            for t in tasks:
                if t.get("status") == "loaded" and t.get("instanceId"):
                    loaded_instance_ids.add(t["instanceId"])

            if not loaded_instance_ids:
                logger.info("[AgentCard] 没有已加载数据的实例化库")
                return []

            # 2. 获取实例详情
            #    Java Result<List<OntologyInstance>> → {"code":200, "data":[...]}
            instances_resp = await client.get(f"{base_url}/instances")
            instances_data = instances_resp.json()
            instances = instances_data.get("data", instances_data)  # 解包 Result
            if isinstance(instances, dict):
                instances = instances.get("content", [])
            if not isinstance(instances, list):
                instances = []

            # 3. 获取租户列表（映射 tenantId → name）
            #    Java Result<List<Tenant>> → {"code":200, "data":[...]}
            tenants_resp = await client.get(f"{base_url}/tenants")
            tenants_data = tenants_resp.json()
            tenants_list = tenants_data.get("data", tenants_data)  # 解包 Result
            if isinstance(tenants_list, dict):
                tenants_list = tenants_list.get("content", [])
            if not isinstance(tenants_list, list):
                tenants_list = []
            tenant_map = {t["id"]: t.get("name", t["id"]) for t in tenants_list if "id" in t}

            # 4. 组装结果
            bases = []
            for inst in instances:
                inst_id = inst.get("id", "")
                if inst_id not in loaded_instance_ids:
                    continue
                bases.append({
                    "id": inst_id,
                    "name": inst.get("name", inst_id),
                    "tenantId": inst.get("tenantId", ""),
                    "tenantName": tenant_map.get(inst.get("tenantId", ""), inst.get("tenantId", "")),
                    "graphUri": inst.get("graphUri", ""),
                    "ontologyId": inst.get("ontologyId", ""),
                    "description": inst.get("description", ""),
                })

            logger.info(f"[AgentCard] 发现 {len(bases)} 个已加载实例化库")
            return bases

    except Exception as e:
        logger.warning(f"[AgentCard] 获取实例化库列表失败: {e}")
        return []


async def build_agent_card(config: dict = None, for_preview: bool = False) -> dict:
    """构建 Agent Card JSON

    for_preview=True: 管理预览，返回全部 Skill
    for_preview=False: 对外发布，只返回 publishedSkills 白名单中的 Skill
    """
    if config is None:
        config = load_a2a_config()

    a2a = config.get("a2a", {})
    server = a2a.get("server", {})
    agent = server.get("agent", {})
    security = server.get("security", {})

    # 构建 Agent URL（必填，不会 fallback 到 host:port）
    public_url = agent.get("url", "").rstrip("/")
    if not public_url:
        public_url = ""  # 留空，管理员必须配置

    # 构建 Skills
    skills = [
        {
            "id": "hermes-agent",
            "name": "OntoMind 本体智能体",
            "description": agent.get("description", ""),
            "tags": ["ontology", "nlp", "agent", "knowledge-graph"],
            "examples": [
                "查询客户风险评级为高的实体",
                "分析供应链中供应商的依赖关系",
                "获取本体的完整 Schema 结构",
            ],
            "inputModes": agent.get("defaultInputModes", ["text"]),
            "outputModes": agent.get("defaultOutputModes", ["text"]),
            "security": {},
        },
    ]

    # 加入 MCP 工具
    mcp_skills = await _get_mcp_tool_skills()
    disk_skills = _get_disk_skills()

    # 三源合并 + 去重：内置 → MCP → 磁盘
    seen_ids = {"hermes-agent"}
    for s in mcp_skills:
        sid = s.get("id", "")
        if sid not in seen_ids:
            seen_ids.add(sid)
            skills.append(s)
    for s in disk_skills:
        sid = s.get("id", "")
        if sid not in seen_ids:
            seen_ids.add(sid)
            skills.append(s)

    logger.info(f"[AgentCard] Skills 合并: 内置1 + MCP{len(mcp_skills)} + 磁盘{len(disk_skills)} → 去重后{len(skills)}")

    # 管理员已选发布的 Skill 白名单（仅对外发布时生效，预览模式返回全部）
    if not for_preview:
        published = server.get("publishedSkills", [])
        if not published:
            # 未配置时默认发布内置 + MCP 工具
            published = [s["id"] for s in skills if s["id"] == "hermes-agent" or s["id"].startswith("mcp-")]
        published_set = set(published)
        skills = [s for s in skills if s["id"] in published_set]

    logger.info(f"[AgentCard] Skills: 可用 {len(mcp_skills) + 1} 个, 已发布 {len(skills)} 个")

    # ── 实例化库 ──────────────────────────────────────────
    all_instance_bases = await _get_instance_bases()

    if not for_preview:
        published_bases = server.get("publishedInstanceBases", [])
        if published_bases:
            published_bases_set = set(published_bases)
            all_instance_bases = [b for b in all_instance_bases if b["id"] in published_bases_set]
        # 未配置时默认发布所有（数据是 OntoMind 的核心价值）

    logger.info(f"[AgentCard] InstanceBases: 已加载 {len(all_instance_bases)} 个")

    # 组装 Card
    card = {
        "name": agent.get("name", ""),
        "description": agent.get("description", ""),
        "url": public_url,
        "version": agent.get("version", "1.0.0"),
        "protocolVersion": server.get("protocol_version", "1.0.0"),
        "provider": {
            "organization": agent.get("provider", {}).get("organization", "OntoMind"),
            "url": agent.get("provider", {}).get("url", public_url),
        },
        "capabilities": {
            "streaming": agent.get("capabilities", {}).get("streaming", True),
            "pushNotifications": agent.get("capabilities", {}).get("pushNotifications", False),
            "extendedAgentCard": agent.get("capabilities", {}).get("extendedAgentCard", False),
        },
        "defaultInputModes": agent.get("defaultInputModes", ["text"]),
        "defaultOutputModes": agent.get("defaultOutputModes", ["text"]),
        "skills": skills,
        "instanceBases": all_instance_bases,
        "securitySchemes": _build_openapi_security_schemes(security),
    }

    # 可选字段
    doc_url = agent.get("documentationUrl")
    if doc_url:
        card["documentationUrl"] = doc_url
    contact = agent.get("provider", {}).get("contactEmail")
    if contact:
        card["provider"]["contactEmail"] = contact

    # JWS 签名（如果开启）
    if server.get("signCard"):
        card = _sign_jws(card)

    return card


def _sign_jws(card: dict) -> dict:
    """对 Agent Card 做 JWS 签名（占位）"""
    # TODO: 实现 JWS (JSON Web Signature) 签名
    logger.warning("[AgentCard] JWS 签名暂未实现，返回未签名 Card")
    return card


# ── 客户端接入: 解析远程 Agent Card ──────────────────────

async def fetch_remote_agent_card(card_url: str, timeout: int = 10) -> Optional[dict]:
    """从远程 URL 拉取并解析 Agent Card"""
    try:
        import httpx
        async with httpx.AsyncClient(timeout=timeout) as client:
            resp = await client.get(card_url)
            resp.raise_for_status()
            card = resp.json()
            logger.info(f"[AgentCard] 远程 Card 获取成功: {card_url}")
            return card
    except Exception as e:
        logger.error(f"[AgentCard] 远程 Card 获取失败: {card_url}, 错误: {e}")
        return None


def parse_card_skills(card: dict) -> list[dict]:
    """从 Card JSON 提取 Skills 列表"""
    return card.get("skills", [])


def parse_card_security(card: dict) -> dict:
    """从 Card JSON 提取安全方案"""
    return card.get("securitySchemes", {})
