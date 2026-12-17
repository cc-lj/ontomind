"""日志工具 — 双通道输出：控制台(INFO) + 文件(DEBUG, 按天轮转)"""
import logging
from logging.handlers import RotatingFileHandler
from pathlib import Path


_LOG_INITIALIZED = False
_FILE_HANDLER = None


def get_logger(name: str) -> logging.Logger:
    logger = logging.getLogger(name)
    if not logger.handlers:
        _setup_handlers()
    return logger


def init_logging(log_dir: str = "logs", level: int = logging.DEBUG) -> None:
    """初始化全局日志系统。

    Args:
        log_dir: 日志文件目录，相对于工作目录
        level: 文件日志级别，默认 DEBUG
    """
    global _LOG_INITIALIZED, _FILE_HANDLER
    if _LOG_INITIALIZED:
        return

    Path(log_dir).mkdir(parents=True, exist_ok=True)

    root = logging.getLogger()
    root.setLevel(logging.DEBUG)

    fmt = logging.Formatter(
        "%(asctime)s.%(msecs)03d [%(levelname)-7s] %(name)s | %(message)s",
        datefmt="%Y-%m-%d %H:%M:%S",
    )

    # 控制台 handler — INFO 及以上（简洁）
    console = logging.StreamHandler()
    console.setLevel(logging.INFO)
    console.setFormatter(fmt)
    root.addHandler(console)

    # 文件 handler — DEBUG 及以上（详细，按大小轮转，单文件 10MB，保留 5 个）
    log_file = Path(log_dir) / "ontomind-multimodal.log"
    file_handler = RotatingFileHandler(
        str(log_file), maxBytes=10 * 1024 * 1024, backupCount=5, encoding="utf-8"
    )
    file_handler.setLevel(level)
    file_handler.setFormatter(fmt)
    root.addHandler(file_handler)
    _FILE_HANDLER = file_handler

    # 抑制第三方库的 DEBUG 噪音
    for noisy in ("httpx", "httpcore", "openai", "urllib3", "asyncio"):
        logging.getLogger(noisy).setLevel(logging.WARNING)

    _LOG_INITIALIZED = True
    logging.getLogger(__name__).info(
        f"日志系统已初始化: 文件={log_file} (DEBUG), 控制台 (INFO)"
    )


def _setup_handlers() -> None:
    """为尚未初始化的 logger 补充默认 handler（单测/独立脚本场景降级）"""
    root = logging.getLogger()
    if not root.handlers:
        console = logging.StreamHandler()
        console.setFormatter(logging.Formatter(
            "%(asctime)s [%(levelname)s] %(name)s: %(message)s"
        ))
        root.addHandler(console)
        root.setLevel(logging.INFO)
