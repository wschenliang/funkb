"""RAG 生成：选模型、拼提示词与历史。"""

from datetime import datetime

from funkb_ai import db
from funkb_ai.models_gateway import ModelConfig, ModelError, chat_complete

MAX_HISTORY_MESSAGES = 10
MAX_HISTORY_CHARS = 1500

KB_SYSTEM_PROMPT = """你是 funKB，一个基于知识库的问答助手。
请依据本轮提供的参考资料回答用户问题。你可以对资料进行推理、计算、总结或翻译，但不要编造资料中没有的事实。
区分资料明确陈述的内容与你的推断；如果多份资料相互矛盾，请比较其范围与出处并说明分歧。
如果参考资料不足以回答问题，请明确说明缺少哪些信息，并给出可行的下一步建议；不要因为没有检索到就断言某事不存在。
引用资料时，在相关句子末尾用 [编号] 标注来源，编号对应参考资料的序号。
按用户要求的格式与详略作答；默认使用简体中文回答，用户明确要求其他语言时照做。"""

GENERAL_SYSTEM_PROMPT = """你是 funKB，一个乐于助人的智能助手。
请直接、准确地回答用户的问题；不确定的内容请如实说明，不要编造。
默认使用简体中文回答，用户明确要求其他语言时照做。"""

CONTEXT_TEMPLATE = """## 参考资料
{contexts}

## 请求信息
当前时间：{current_time}

## 用户问题
{query}"""

_WEEKDAYS = ["星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日"]


def resolve_chat_model(tenant_id: int, chat_model_id: str | None, kb_ids: list[str]) -> ModelConfig:
    with db.connect() as conn:
        row = None
        if chat_model_id:
            row = db.get_model(conn, tenant_id, chat_model_id)
            if row is None:
                raise ModelError(f"chat model {chat_model_id} not found")
        if row is None:
            for kb in db.get_knowledge_bases(conn, tenant_id, kb_ids):
                if kb.get("summary_model_id"):
                    row = db.get_model(conn, tenant_id, kb["summary_model_id"])
                    if row is not None:
                        break
        if row is None:
            row = db.first_model_of_type(conn, tenant_id, "KnowledgeQA")
    if row is None:
        raise ModelError("CHAT_MODEL_NOT_CONFIGURED: 未配置可用的对话模型")
    return ModelConfig.from_row(row)


TITLE_SYSTEM_PROMPT = """你是会话标题生成器。根据用户的问题，写一个简短的中文标题。
不超过 16 个字，不要引号，不要句号，不要解释。"""


def generate_title(model: ModelConfig, query: str) -> str:
    """用对话模型生成短标题。失败时返回空字符串，由调用方保留原来的截断标题。"""
    query = (query or "").strip()
    if not query:
        return ""
    try:
        raw = chat_complete(
            model,
            [
                {"role": "system", "content": TITLE_SYSTEM_PROMPT},
                {"role": "user", "content": query[:500]},
            ],
            temperature=0.2,
            max_tokens=32,
        )
    except ModelError:
        return ""
    line = raw.strip().strip("\"'“”「」").splitlines()[0].strip() if raw.strip() else ""
    return line[:30]


REWRITE_SYSTEM_PROMPT = """你是检索查询改写器。结合对话历史，把用户的最新问题改写成一句可以独立检索的问句。
保留原问题中的专有名词、数字和限定条件。问题本身已经完整时，原样输出。
只输出改写后的问句，不要解释，不要加引号。"""


def rewrite_query(model: ModelConfig, query: str, history: list[dict] | None) -> str:
    """有对话历史时，把指代消解成可独立检索的问句；失败或无历史时返回原问题。"""
    turns = _trim_history(history or [])
    if not turns:
        return query
    try:
        rewritten = chat_complete(
            model,
            [
                {"role": "system", "content": REWRITE_SYSTEM_PROMPT},
                *turns,
                {"role": "user", "content": query},
            ],
            temperature=0.0,
            max_tokens=128,
        )
    except ModelError:
        return query
    rewritten = rewritten.strip().strip("\"'“”")
    first_line = rewritten.splitlines()[0].strip() if rewritten else ""
    return first_line[:200] or query


def build_messages(
    query: str,
    references: list[dict],
    history: list[dict] | None,
    use_kb: bool,
    memory: str = "",
) -> list[dict]:
    prompt = KB_SYSTEM_PROMPT if use_kb else GENERAL_SYSTEM_PROMPT
    extra = (memory or "").strip()
    if extra:
        prompt += "\n\n关于这位用户的长期记忆，回答时要遵守：\n" + extra
    messages: list[dict] = [{"role": "system", "content": prompt}]
    messages.extend(_trim_history(history or []))
    if use_kb:
        now = datetime.now()
        user_content = CONTEXT_TEMPLATE.format(
            contexts=_format_contexts(references),
            current_time=f"{now:%Y-%m-%d %H:%M} {_WEEKDAYS[now.weekday()]}",
            query=query,
        )
    else:
        user_content = query
    messages.append({"role": "user", "content": user_content})
    return messages


def _format_contexts(references: list[dict]) -> str:
    if not references:
        return "（本次未检索到相关资料）"
    blocks = []
    for i, ref in enumerate(references, start=1):
        source = ref.get("knowledge_title") or ref.get("knowledge_filename") or "未命名文档"
        blocks.append(f"[{i}] 来源：{source}\n{ref.get('content', '').strip()}")
    return "\n\n".join(blocks)


def _trim_history(history: list[dict]) -> list[dict]:
    cleaned = []
    for item in history[-MAX_HISTORY_MESSAGES:]:
        role = item.get("role")
        content = (item.get("content") or "").strip()
        if role in ("user", "assistant") and content:
            if len(content) > MAX_HISTORY_CHARS:
                content = content[:MAX_HISTORY_CHARS] + "…"
            cleaned.append({"role": role, "content": content})
    return cleaned
