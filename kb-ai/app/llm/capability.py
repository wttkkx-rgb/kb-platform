"""系统级能力探测 —— 启动日志与 `/health` 共用的**唯一**一处。

【为什么要单独一个函数，而不是在两处各写一行 `build_provider(settings, 凭据)`】
2026-10-17 接上真实现时踩到的：两处都传了 `LlmCredential()`（空凭据），
于是**系统级明明配了 `KB_AI_LLM_PROVIDER=openai`，`/health` 依旧报 `configured: false`**。
后果不是"看日志的人被误导"这么轻 —— 真机验收脚本正是靠这个字段决定断言哪一支，
它按"没模型"去跑，报出四条**假失败**，而真实链路是通的。

→ 通用教训：**能力探测必须走与真实请求同一条装配逻辑**，否则它探的不是生产路径。
把装配收成这一个函数，测试才有可能钉住它（`test_health_capability_*`）。
"""

from __future__ import annotations

from ..config import Settings
from .base import LlmProvider, build_provider
from .credentials import system_credential


def system_provider(settings: Settings) -> LlmProvider:
    """按系统级配置（`KB_AI_LLM_*`）装配 provider。

    注意它**只反映系统级**：请求头里带每用户凭据时，能不能生成要看那次请求自己的装配
    （`api/chat.py::get_llm_binding`）。所以 `configured=False` 不等于"这个服务答不了"
    —— 这一点写在 `/health` 的注释里，免得有人拿它当"功能开关"。
    """
    return build_provider(settings, system_credential(settings))
