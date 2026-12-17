"""
OntoMind LLM 网关 - 封装 LiteLLM，提供统一的 LLM 调用接口
"""
import asyncio
import json
import re
from typing import Any, AsyncGenerator, Optional

from src.ontomind_agent.llm.compat import litellm
from tenacity import retry, retry_if_exception_type, stop_after_attempt, wait_exponential

from src.ontomind_agent.config import Settings
from src.ontomind_agent.llm.prompts import (
    NL_TO_SPARQL_PROMPT,
    ONTOLOGY_BLUEPRINT_PROMPT,
    VALIDATION_FIX_PROMPT,
)
from src.ontomind_agent.utils.logger import logger

# 推理模型（DeepSeek-R1 等）可能在 content 字段中输出 <think>...</think> 标签包裹的思考过程
_THINK_PATTERN = re.compile(r'<think[^>]*>[\s\S]*?</think\s*>', re.IGNORECASE)

# 常见的 LLM 思维链/推理开头关键词（中文）
_COT_START_MARKERS = [
    "理解目标", "分析输入文档", "分析输入", "分析需求", "分析业务",
    "执行阶段一", "执行阶段二", "执行阶段三",
    "完善输出", "最终润色", "格式微调",
    "详细构建", "数据核对", "最终审阅",
    "首先，", "接下来，", "根据分析",
    "让我", "我们来", "我需要",
    "好的，", "根据需求，", "根据您的要求",
    "我将按照", "我会按照", "下面我来",
    "好的，我将", "明白了，",
]

# 常见推理关键词（出现在前缀中时指示该前缀是推理过程）
_COT_KEYWORDS = ["理解", "分析", "执行阶段", "完善", "润色", "构建", "核对", "审阅",
                 "思考", "推理", "步骤", "阶段", "要求", "规范", "格式", "检查"]


def _strip_thinking(text: str) -> str:
    """移除 <think>...</think> 标签及其内容，只保留正文"""
    return _THINK_PATTERN.sub('', text)


def _strip_reasoning_prefix(text: str) -> str:
    """检测并移除 LLM 输出开头的纯文本推理/思考过程。

    用于防御未包裹在 <think> 标签中的推理输出。
    策略：如果文本开头有明显推理特征，且后面跟随 Markdown 结构标记，
    则裁剪掉推理前缀。
    """
    if not text:
        return text

    stripped = text.strip()
    if not stripped:
        return text

    # 如果文本已经以 Markdown 结构或 YAML frontmatter 开头，无需处理
    if re.match(r'^(#{1,6}\s|---)', stripped):
        return text

    # 查找第一个 Markdown 标题（# ~ ######）或 YAML frontmatter 分隔符（---）
    heading_match = re.search(r'^(#{1,6}\s\S|---)', stripped, re.MULTILINE)
    if not heading_match or heading_match.start() < 30:
        # 没有明显的 Markdown 结构，或前缀太短，不认为是推理
        return text

    prefix = stripped[:heading_match.start()].strip()

    # 检查前缀是否包含推理关键词
    has_cot = any(kw in prefix for kw in _COT_KEYWORDS)
    if not has_cot:
        # 再检查第一行是否以推理开头标记开头
        first_line = prefix.split('\n')[0].strip() if prefix else ''
        has_cot = any(first_line.startswith(m) for m in _COT_START_MARKERS)

    if has_cot:
        logger.info(f"_strip_reasoning_prefix: 检测到推理前缀 ({len(prefix)} 字符), "
                    f"裁剪到第一个 Markdown 结构 (位置 {heading_match.start()})")
        return stripped[heading_match.start():]

    return text


def _strip_all_reasoning(text: str) -> str:
    """综合移除所有形式的思维链：<think> XML 标签 + 纯文本推理前缀"""
    if not text:
        return text
    text = _strip_thinking(text).strip()
    text = _strip_reasoning_prefix(text)
    return text


class _ThinkFilter:
    """流式 <think> 标签过滤器，处理跨 chunk 的标签"""

    # <think 和 </think 标签的可能前缀，用于处理跨 chunk 拆分的情况
    _PARTIAL_OPEN_PREFIXES = tuple('<' + 'think'[:i] for i in range(0, 6))
    _PARTIAL_CLOSE_PREFIXES = ('<',) + tuple('</' + 'think'[:i] for i in range(0, 6))

    def __init__(self):
        self._buffer = ""
        self._in_think = False

    def feed(self, chunk: str) -> str:
        """输入一个 chunk，返回过滤后的干净内容"""
        self._buffer += chunk
        out = ""
        while self._buffer:
            if self._in_think:
                end_idx = self._buffer.find("</think>")
                if end_idx == -1:
                    # 检查 buffer 末尾是否是 </think> 的部分前缀
                    keep_from = len(self._buffer)
                    for prefix in self._PARTIAL_CLOSE_PREFIXES:
                        if self._buffer.endswith(prefix):
                            keep_from = len(self._buffer) - len(prefix)
                            break
                    self._buffer = self._buffer[keep_from:]
                    break
                else:
                    self._buffer = self._buffer[end_idx + len("</think>"):]
                    self._in_think = False
            else:
                start_idx = re.search(r'<think[^>]*>', self._buffer, re.IGNORECASE)
                if start_idx is None:
                    # 检查 buffer 末尾是否是 <think 的部分前缀
                    keep_from = len(self._buffer)
                    for prefix in self._PARTIAL_OPEN_PREFIXES:
                        if self._buffer.endswith(prefix):
                            keep_from = len(self._buffer) - len(prefix)
                            break
                    out += self._buffer[:keep_from]
                    self._buffer = self._buffer[keep_from:]
                    break
                else:
                    out += self._buffer[:start_idx.start()]
                    self._buffer = self._buffer[start_idx.end():]
                    self._in_think = True
        return out

    def flush(self) -> str:
        """流结束时输出残留内容。

        当处于 think 块内部（模型未正确关闭 </think> 标签）时，
        保守处理：去除开头的 <think...> 标签后保留剩余内容，
        防止因模型未正确关闭标签而导致全部输出丢失。
        """
        remaining = self._buffer
        if self._in_think:
            end_idx = remaining.find("</think>")
            if end_idx != -1:
                self._in_think = False
                remaining = remaining[end_idx + len("</think>"):]
            else:
                self._in_think = False
                m = re.match(r'<think[^>]*>', remaining, re.IGNORECASE)
                if m:
                    remaining = remaining[m.end():]
        if remaining and remaining[0] == '<':
            m = re.match(r'<think[^>]*>', remaining, re.IGNORECASE)
            if m:
                remaining = remaining[m.end():]
        self._buffer = ""
        return remaining


async def stream_with_heartbeat(
    async_gen: AsyncGenerator,
    heartbeat_msg: str = ": heartbeat\n\n",
    interval: int = 25
) -> AsyncGenerator:
    """
    包装一个异步生成器，在长时间无数据产出时定期插入心跳消息，
    防止 SSE 连接因空闲时间过长而被客户端或代理断开。

    使用 asyncio.wait 而非 asyncio.wait_for，确保超时时不会取消生成器任务。
    心跳消息使用 SSE 注释格式 (以 : 开头)，客户端将忽略它但保持连接活跃。

    Args:
        async_gen: 被包装的异步生成器（产出 LLM token 字符串）
        heartbeat_msg: 心跳消息字符串（默认 SSE 注释）
        interval: 心跳间隔（秒），默认 25 秒

    Yields:
        原生成器的产出，并在间歇时插入心跳消息
    """
    it = async_gen.__aiter__()
    # 启动第一个 __anext__ 任务，使用 ensure_future 以支持并发等待
    next_task = asyncio.ensure_future(it.__anext__())
    try:
        while True:
            done, _ = await asyncio.wait([next_task], timeout=interval)
            if done:
                try:
                    next_val = next_task.result()
                    yield next_val
                    # 启动下一个 __anext__ 任务
                    next_task = asyncio.ensure_future(it.__anext__())
                except StopAsyncIteration:
                    break
            else:
                # 超时，发送心跳但不取消生成器任务
                yield heartbeat_msg
    finally:
        # 清理：取消可能仍在等待的任务
        next_task.cancel()


# 匹配 JSON 起始位置的模式：{ 后跟可选空白和顶层 key
# 用于在 LLM 输出（含 CoT/美化格式）中定位真正的 JSON 开头
_JSON_START_PATTERN = re.compile(r'\{\s*"(?:name|description|classes|objectProperties|dataProperties|rules|ttlContent|individuals)"')


class LLMGateway:
    """LLM 统一网关"""

    def __init__(self, config: Settings):
        self.config = config
        # litellm 配置：允许自定义 base_url，不丢弃未知参数
        litellm.drop_params = False  # 改为 False，确保自定义参数不被丢弃
        litellm.set_verbose = True   # 开启详细日志便于调试
        self._model_map = {
            "deepseek": config.deepseek_model,
            "deepseek-reasoner": config.deepseek_reasoner_model,
            "qwen": config.qwen_model,
        }

    def _get_model(self, name: str) -> str:
        return self._model_map.get(name, name)

    def _get_api_key(self, model_name: str) -> str:
        if "qwen" in model_name.lower():
            return self.config.qwen_api_key
        return self.config.deepseek_api_key

    @retry(retry=retry_if_exception_type(Exception), stop=stop_after_attempt(3),
           wait=wait_exponential(multiplier=1, min=2, max=30),
           before_sleep=lambda rs: logger.warning(f"LLM 重试 ({rs.attempt_number}/3)"))
    async def chat(self, model: str = "deepseek", messages: Optional[list] = None,
                   prompt: Optional[str] = None, temperature: Optional[float] = None,
                   max_tokens: Optional[int] = None, api_key: Optional[str] = None,
                   api_base: Optional[str] = None, **kwargs) -> str:
        """通用 LLM 对话接口，temperature 和 max_tokens 优先由调用方从模型管理配置传入"""
        full_model = self._get_model(model)
        llm_api_key = api_key if api_key is not None else self._get_api_key(model)
        effective_temperature = temperature if temperature is not None else 0.7
        self._truncated = False
        if messages is None:
            messages = [{"role": "user", "content": prompt or ""}]
        try:
            call_kwargs = dict(model=full_model, messages=messages, temperature=effective_temperature,
                               api_key=llm_api_key, timeout=21600)
            if max_tokens is not None:
                call_kwargs["max_tokens"] = max_tokens
            if api_base:
                # litellm 新版本使用 base_url，旧版本使用 api_base，同时传递以确保兼容
                call_kwargs["api_base"] = api_base
                call_kwargs["base_url"] = api_base
                logger.info(f"LLM 调用配置: model={full_model}, api_base={api_base}")
            call_kwargs.update(kwargs)
            response = await litellm.acompletion(**call_kwargs)
            finish_reason = response.choices[0].finish_reason or ""
            text = response.choices[0].message.content or ""
            if finish_reason == "length":
                self._truncated = True
                logger.warning(f"LLM 输出被截断 (finish_reason=length), model={full_model}, output_len={len(text)}")
            self._last_finish_reason = finish_reason
            return _strip_all_reasoning(text)
        except Exception as e:
            logger.error(f"LLM 调用失败: model={full_model}, api_base={api_base}, error={e}")
            raise

    async def chat_stream(self, model: str = "deepseek", messages: Optional[list] = None,
                          prompt: Optional[str] = None, temperature: Optional[float] = None,
                          max_tokens: Optional[int] = None, api_key: Optional[str] = None,
                          api_base: Optional[str] = None, **kwargs):
        """流式 LLM 对话接口，temperature 和 max_tokens 优先由调用方从模型管理配置传入"""
        full_model = self._get_model(model)
        llm_api_key = api_key if api_key is not None else self._get_api_key(model)
        effective_temperature = temperature if temperature is not None else 0.7
        if messages is None:
            messages = [{"role": "user", "content": prompt or ""}]
        finish_reason = None
        self._truncated = False
        try:
            call_kwargs = dict(model=full_model, messages=messages, temperature=effective_temperature,
                               api_key=llm_api_key, stream=True, timeout=21600)
            if max_tokens is not None:
                call_kwargs["max_tokens"] = max_tokens
            if api_base:
                # litellm 新版本使用 base_url，旧版本使用 api_base，同时传递以确保兼容
                call_kwargs["api_base"] = api_base
                call_kwargs["base_url"] = api_base
                logger.info(f"LLM 流式调用配置: model={full_model}, api_base={api_base}, api_key_len={len(llm_api_key) if llm_api_key else 0}")
            else:
                logger.info(f"LLM 流式调用配置: model={full_model}, api_base=None (使用默认)")
            call_kwargs.update(kwargs)
            logger.info(f"litellm.acompletion 调用参数: model={full_model}, api_base={call_kwargs.get('api_base')}, base_url={call_kwargs.get('base_url')}")
            response = await litellm.acompletion(**call_kwargs)
            chunk_count = 0
            content_chunks = 0
            reasoning_chunks = 0
            filtered_chunks = 0
            first_chunk_logged = False
            think_filter = _ThinkFilter()
            async for chunk in response:
                chunk_count += 1
                if not chunk.choices:
                    continue
                delta = chunk.choices[0].delta
                finish_reason = chunk.choices[0].finish_reason or finish_reason
                if not first_chunk_logged:
                    first_chunk_logged = True
                    delta_dict = delta.model_dump() if hasattr(delta, 'model_dump') else str(delta)
                    logger.info(f"LLM 首个chunk delta结构: {delta_dict}, finish_reason={chunk.choices[0].finish_reason}")
                has_reasoning = hasattr(delta, 'reasoning_content') and delta.reasoning_content
                has_content = bool(delta.content)
                if has_reasoning:
                    reasoning_chunks += 1
                if has_content:
                    content_chunks += 1
                    clean = think_filter.feed(delta.content)
                    if clean:
                        yield clean
                    else:
                        filtered_chunks += 1
                elif has_reasoning:
                    # content 为空时回退到 reasoning_content（部分推理模型全部输出在此字段）
                    clean = think_filter.feed(delta.reasoning_content)
                    if clean:
                        yield clean
                    else:
                        filtered_chunks += 1
            # 流结束，输出残留的非思考内容
            remaining = think_filter.flush()
            if remaining:
                yield remaining
            logger.info(f"LLM 流式响应完成: total_chunks={chunk_count}, content_chunks={content_chunks}, "
                       f"reasoning_chunks={reasoning_chunks}, filtered_chunks={filtered_chunks}, finish_reason={finish_reason}")
        except Exception as e:
            import traceback
            logger.error(f"LLM 流式调用失败: model={full_model}, api_base={api_base}, error={e}")
            logger.error(f"LLM 流式调用失败堆栈: {traceback.format_exc()}")
            # 记录更多调试信息
            logger.error(f"请求参数: model={full_model}, api_key_len={len(llm_api_key) if llm_api_key else 0}, stream=True")
            if api_base:
                logger.error(f"自定义API地址: {api_base}")
            raise
        if finish_reason == "length":
            logger.warning(f"LLM 流式输出被截断(max_tokens={max_tokens}): model={full_model}")
            self._truncated = True
        self._last_finish_reason = finish_reason

    async def chat_json(self, model: str = "deepseek", messages: Optional[list] = None,
                        prompt: Optional[str] = None, temperature: Optional[float] = None) -> dict:
        """LLM 对话并自动解析 JSON，temperature 优先由调用方从模型管理配置传入"""
        text = await self.chat(model=model, messages=messages, prompt=prompt, temperature=temperature)
        return self._parse_json(text)

    def _parse_json(self, text: str) -> dict:
        """从响应中提取 JSON，兼容 markdown 包裹、尾部逗号、截断等常见 LLM 输出问题"""
        if not text:
            return {}

        def _strip_json_comments(s):
            """移除 JSON 中的 // 和 /* */ 注释（LLM 常见错误）"""
            # 移除 /* ... */ 块注释
            s = re.sub(r'/\*.*?\*/', '', s, flags=re.DOTALL)
            # 移除 // 行注释（不处理字符串内的 //）
            lines = s.split('\n')
            stripped = []
            for line in lines:
                # 简单处理：找到第一个不在字符串内的 //
                in_str = False
                esc = False
                comment_pos = -1
                for i, ch in enumerate(line):
                    if esc:
                        esc = False
                        continue
                    if ch == '\\\\' and in_str:
                        esc = True
                        continue
                    if ch == '\"' and not in_str:
                        in_str = True
                    elif ch == '\"' and in_str:
                        in_str = False
                    elif not in_str and ch == '/' and i + 1 < len(line) and line[i + 1] == '/':
                        comment_pos = i
                        break
                if comment_pos >= 0:
                    stripped.append(line[:comment_pos])
                else:
                    stripped.append(line)
            return '\n'.join(stripped)

        def _try_load(s):
            try:
                return json.loads(s)
            except (json.JSONDecodeError, ValueError):
                return None

        def _fix_trailing_commas(s):
            return re.sub(r',\s*([}\]])', r'\1', s)

        def _try_fix_truncated_json(s):
            """尝试修复被截断的 JSON：补全缺失的闭合括号、引号和字符串值"""
            fixed = s.rstrip()

            # 先统计未闭合的括号和引号，确定截断深度
            stack = []
            in_string = False
            escape = False
            for i, ch in enumerate(fixed):
                if escape:
                    escape = False
                    continue
                if ch == '\\' and in_string:
                    escape = True
                    continue
                if ch == '"' and not in_string:
                    in_string = True
                elif ch == '"' and in_string:
                    in_string = False
                elif not in_string:
                    if ch in ('{', '['):
                        stack.append(ch)
                    elif ch == '}' and stack and stack[-1] == '{':
                        stack.pop()
                    elif ch == ']' and stack and stack[-1] == '[':
                        stack.pop()

            # 如果截断发生在字符串内部（常见于 ttlContent 大字段），先闭合字符串
            if in_string:
                fixed += '"'
                in_string = False

            # 补全缺失的闭合括号（从内到外）
            while stack:
                ch = stack.pop()
                fixed += '}' if ch == '{' else ']'

            # 先尝试直接解析修复后的 JSON
            result = _try_load(fixed) or _try_load(_fix_trailing_commas(fixed))
            if result:
                return fixed

            # 如果直接修复失败，尝试更保守的回退策略：
            # 从末尾逐步移除不完整的键值对，但每次移除后都尝试解析
            conservative = s.rstrip()
            # 如果截断发生在字符串内部，先补上引号
            in_string_conv = False
            escape_conv = False
            for ch in conservative:
                if escape_conv:
                    escape_conv = False
                    continue
                if ch == '\\' and in_string_conv:
                    escape_conv = True
                    continue
                if ch == '"' and not in_string_conv:
                    in_string_conv = True
                elif ch == '"' and in_string_conv:
                    in_string_conv = False
            if in_string_conv:
                conservative += '"'

            for _ in range(5):  # 最多回退 5 层
                # 找到最后一个完整的键值对边界
                last_comma = conservative.rfind(',')
                last_brace_close = conservative.rfind('}')
                last_bracket_close = conservative.rfind(']')

                # 优先在逗号处截断（保留已完成的键值对）
                if last_comma > max(last_brace_close, last_bracket_close):
                    candidate = conservative[:last_comma + 1] + '}'
                elif last_brace_close > last_bracket_close:
                    # 如果最后是 }，说明可能已完整，仅需补外层的 }
                    candidate = conservative + '}'
                elif last_bracket_close > 0:
                    candidate = conservative + ']}'
                else:
                    break

                result = _try_load(candidate) or _try_load(_fix_trailing_commas(candidate))
                if result:
                    return candidate

                # 回退：移除末尾不完整的键值对
                conservative = conservative[:max(0, last_comma)]

            return fixed

        # 1. 直接解析（含注释剥离，LLM 常插入 // 注释）
        result = (_try_load(text) or _try_load(_fix_trailing_commas(text))
                  or _try_load(_strip_json_comments(text))
                  or _try_load(_fix_trailing_commas(_strip_json_comments(text))))
        if result:
            return result

        # 2. 尝试最后一个 markdown 代码块（贪婪匹配，避免内部嵌套 ``` 干扰）
        last_block = re.search(r"```(?:json|JSON)?\s*\n?([\s\S]*)\n?```$", text)
        if last_block:
            block_text = last_block.group(1).strip()
            result = (_try_load(block_text) or _try_load(_fix_trailing_commas(block_text))
                      or _try_load(_strip_json_comments(block_text)))
            if result:
                return result

        # 3. 尝试所有 markdown 代码块
        matches = re.findall(r"```(?:json|JSON)?\s*\n?(.*?)\n?```", text, re.DOTALL)
        for m in matches:
            block_text = m.strip()
            result = (_try_load(block_text) or _try_load(_fix_trailing_commas(block_text))
                      or _try_load(_strip_json_comments(block_text)))
            if result:
                return result

        # 4. 尝试 { } 区间（从最可能的 JSON 起始位置开始）
        # 使用正则匹配 {\s*"name" 等模式，兼容 LLM 输出美化 JSON（{\n  "name":）的情况
        # 逐个尝试候选起点（从后往前），避免嵌套对象内同名 key
        # （如 individuals[].dataProperties 里的 "name"/"description"）被误判为顶层 JSON 起点。
        candidates = [m.start() for m in _JSON_START_PATTERN.finditer(text)]
        fallback_start = text.find('{')
        if fallback_start >= 0:
            candidates.append(fallback_start)
        e = text.rfind("}")
        for json_start in reversed(candidates):
            if json_start >= 0 and e > json_start:
                section = text[json_start:e + 1]
                result = _try_load(section) or _try_load(_fix_trailing_commas(section))
                if result:
                    return result

        # 5. 尝试修复截断的 JSON（LLM max_tokens 用尽导致）
        # 复用 step 4 的候选起点逐个尝试（从后往前），避免嵌套对象内同名 key 被误判为顶层起点。
        for json_start in reversed(candidates):
            if json_start < 0:
                continue
            # 使用到文本末尾（可能没有闭合的 }）
            truncated_section = text[json_start:]
            fixed = _try_fix_truncated_json(truncated_section)
            if fixed != truncated_section:  # 有修复
                result = _try_load(fixed) or _try_load(_fix_trailing_commas(fixed))
                if result:
                    logger.info("成功修复截断的 JSON")
                    return result

        # 6. 最后尝试：去掉所有非JSON文本，只取 { 到最后一个 } 或文本末尾
        # 限制迭代次数，避免在大文本上花费过长时间
        MAX_STRATEGY6_ITERATIONS = 50
        all_braces = list(re.finditer(r'\{', text))
        if all_braces:
            iterations = 0
            for start_match in reversed(all_braces):
                iterations += 1
                if iterations > MAX_STRATEGY6_ITERATIONS:
                    break
                candidate = text[start_match.start():]
                end_pos = candidate.rfind('}')
                if end_pos > 0:
                    candidate = candidate[:end_pos + 1]
                result = _try_load(candidate) or _try_load(_fix_trailing_commas(candidate))
                if result and isinstance(result, dict) and len(result) >= 5:
                    return result
                # 尝试修复截断
                fixed = _try_fix_truncated_json(candidate)
                result = _try_load(fixed) or _try_load(_fix_trailing_commas(fixed))
                if result and isinstance(result, dict) and len(result) >= 5:
                    return result

        logger.warning(f"JSON 解析失败: {text[:200]}")
        return {}


    async def nl_to_sparql(self, question: str, ontology_schema: str) -> dict:
        """自然语言转 SPARQL"""
        prompt = NL_TO_SPARQL_PROMPT.format(question=question, ontology_schema=ontology_schema)
        result = await self.chat_json(model="qwen", prompt=prompt)
        logger.info(f"NL→SPARQL 转换完成")
        return result

    async def generate_ontology_blueprint(self, init_report: dict) -> dict:
        """生成本体蓝图"""
        prompt = ONTOLOGY_BLUEPRINT_PROMPT.format(init_report=json.dumps(init_report, ensure_ascii=False, indent=2))
        result = await self.chat_json(model="deepseek", prompt=prompt)
        logger.info(f"本体蓝图生成完成")
        return result

    async def validate_and_fix(self, ontology_data: dict, error_report: str) -> list:
        """验证并修复本体错误"""
        prompt = VALIDATION_FIX_PROMPT.format(
            ontology_data=json.dumps(ontology_data, ensure_ascii=False, indent=2),
            error_report=error_report)
        result = await self.chat_json(model="deepseek-reasoner", prompt=prompt)
        fixes = result if isinstance(result, list) else result.get("fixes", [])
        logger.info(f"修复建议生成完成: {len(fixes)} 条建议")
        return fixes
