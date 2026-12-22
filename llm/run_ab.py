#!/usr/bin/env python3
"""AgentTrace real-model A/B runner.

Reads the same corpus/tools.tsv and corpus/tasks.tsv as the Java simulator,
turns each description variant into an OpenAI-compatible tool schema, lets a
real tool-calling model execute the tasks, and reports the same core metrics
(success, tool-selection accuracy, argument accuracy, steps) plus actual API
token usage and latency.

The Java simulator stays the deterministic offline baseline. This runner is the
"does the finding survive a real model?" check. It deliberately uses Python's
standard library only, so it needs no extra packages.

Exit codes: 0 on success, 2 on configuration/API failure.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import statistics
import sys
import time
import urllib.error
import urllib.request
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Iterable, Mapping, Sequence

RUNNER_VERSION = "0.1"

SYSTEM_PROMPT = (
    "你是一个使用工具完成任务的中文助手。\n"
    "请根据用户任务选择工具并填写参数。一次只调用一个工具。\n"
    "工具返回结果后，判断任务是否已经完成；完成则用一句简短的话结束，不再调用工具。\n"
    "只调用完成任务所必需的工具，避免不必要的额外调用。\n"
    "不要重复已经成功的工具调用；如果任务还需要后续步骤，请继续调用后续工具。\n"
    "不要编造工具没有返回的信息。"
)

# Failure modes mirror the Java core.FailureMode enum.
FAILURE_NONE = "NONE"
FAILURE_UNAVAILABLE = "TOOL_UNAVAILABLE"
FAILURE_MISSELECTED = "TOOL_MISSELECTED"
FAILURE_ARG_MISSING = "ARGUMENT_MISSING"
FAILURE_ARG_INVALID = "ARGUMENT_INVALID"
FAILURE_LOOP = "LOOP"
FAILURE_EARLY_STOP = "EARLY_STOP"

FAILURE_LABELS = {
    FAILURE_NONE: "无",
    FAILURE_UNAVAILABLE: "工具不存在",
    FAILURE_MISSELECTED: "选错工具",
    FAILURE_ARG_MISSING: "缺少必填参数",
    FAILURE_ARG_INVALID: "参数非法",
    FAILURE_LOOP: "循环不收敛",
    FAILURE_EARLY_STOP: "提前结束",
}


class LlmError(RuntimeError):
    """Raised when the model API cannot produce a usable response."""


@dataclass(frozen=True)
class ParamSpec:
    name: str
    type: str = "string"
    required: bool = False
    default: str | None = None
    choices: tuple[str, ...] = ()


@dataclass(frozen=True)
class ToolSpec:
    name: str
    description: str
    params: tuple[ParamSpec, ...] = ()


@dataclass(frozen=True)
class TaskSpec:
    id: str
    goal: str
    intent_keywords: tuple[str, ...]
    target_tool: str
    expected_params: Mapping[str, str]
    follow_up_tool: str | None
    follow_up_params: Mapping[str, str]
    carry_param: str | None
    carry_value: str | None
    distractors: tuple[str, ...]
    category: str

    def is_multi_step(self) -> bool:
        return bool(self.follow_up_tool)

    def required_tool_sequence(self) -> list[str]:
        sequence = [self.target_tool]
        if self.follow_up_tool:
            sequence.append(self.follow_up_tool)
        return sequence

    def expected_params_for(self, tool_name: str | None) -> Mapping[str, str]:
        if tool_name is not None and tool_name == self.follow_up_tool:
            return self.follow_up_params
        return self.expected_params


# ---------------------------------------------------------------------------
# Corpus parsing (mirrors io/CorpusLoader.java)
# ---------------------------------------------------------------------------


def _data_lines(path: Path) -> Iterable[str]:
    for raw in path.read_text(encoding="utf-8-sig").splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        yield line


def parse_params(spec: str) -> tuple[ParamSpec, ...]:
    spec = spec.strip()
    if not spec or spec == "-":
        return ()
    params: list[ParamSpec] = []
    for item in spec.split(";"):
        item = item.strip()
        if not item:
            continue
        fields = item.split(":")
        name = fields[0].strip() if fields else ""
        if not name:
            continue
        param_type = fields[1].strip() if len(fields) > 1 and fields[1].strip() else "string"
        required = len(fields) > 2 and fields[2].strip() == "必填"
        default = None
        if len(fields) > 3 and fields[3].strip() not in ("", "-"):
            default = fields[3].strip()
        choices: tuple[str, ...] = ()
        if len(fields) > 4 and fields[4].strip() not in ("", "-"):
            choices = tuple(v.strip() for v in fields[4].split(",") if v.strip())
        params.append(ParamSpec(name, param_type, required, default, choices))
    return tuple(params)


def load_variants(path: Path) -> dict[str, list[ToolSpec]]:
    variants: dict[str, list[ToolSpec]] = {}
    for line in _data_lines(path):
        parts = [p.strip() for p in line.split("|")]
        if len(parts) < 4:
            continue
        variant = parts[0]
        if not variant:
            continue
        variants.setdefault(variant, []).append(
            ToolSpec(name=parts[1], description=parts[2], params=parse_params(parts[3]))
        )
    return variants


def _split_list(value: str) -> tuple[str, ...]:
    value = value.strip()
    if not value or value == "-":
        return ()
    return tuple(v.strip() for v in value.split(";") if v.strip())


def _parse_map(value: str) -> dict[str, str]:
    value = value.strip()
    if not value or value == "-":
        return {}
    result: dict[str, str] = {}
    for item in value.split(";"):
        eq = item.find("=")
        if eq > 0:
            result[item[:eq].strip()] = item[eq + 1 :].strip()
    return result


def _dash(value: str) -> str | None:
    value = value.strip()
    return None if not value or value == "-" else value


def load_tasks(path: Path) -> list[TaskSpec]:
    tasks: list[TaskSpec] = []
    for line in _data_lines(path):
        parts = [p.strip() for p in line.split("|")]
        if len(parts) < 11:
            continue
        tasks.append(
            TaskSpec(
                id=parts[0],
                goal=parts[1],
                intent_keywords=_split_list(parts[2]),
                target_tool=parts[3],
                expected_params=_parse_map(parts[4]),
                follow_up_tool=_dash(parts[5]),
                follow_up_params=_parse_map(parts[6]),
                carry_param=_dash(parts[7]),
                carry_value=_dash(parts[8]),
                distractors=_split_list(parts[9]),
                category=parts[10],
            )
        )
    return tasks


# ---------------------------------------------------------------------------
# OpenAI-compatible tool schema
# ---------------------------------------------------------------------------


def tool_schema(tool: ToolSpec) -> dict[str, Any]:
    """Build a function-calling schema from the TSV's parameter declarations.

    The declaration (types, required flags, defaults, allowed values) is part of
    the description variant being tested, so it is projected into the tool
    schema the model actually sees. Parameters are accepted in addition to the
    corpus' expected parameters; the simulator makes the same allowance.
    """
    properties: dict[str, Any] = {}
    required: list[str] = []
    type_map = {
        "string": "string",
        "integer": "integer",
        "number": "number",
        "boolean": "boolean",
    }
    for param in tool.params:
        prop: dict[str, Any] = {"type": type_map.get(param.type, "string")}
        if param.choices:
            prop["enum"] = list(param.choices)
        if param.default is not None:
            prop["description"] = f"默认值: {param.default}"
        properties[param.name] = prop
        if param.required:
            required.append(param.name)
    parameters: dict[str, Any] = {"type": "object", "properties": properties}
    if required:
        parameters["required"] = required
    return {
        "type": "function",
        "function": {
            "name": tool.name,
            "description": tool.description,
            "parameters": parameters,
        },
    }


# ---------------------------------------------------------------------------
# HTTP client
# ---------------------------------------------------------------------------


class ChatClient:
    model: str = "unknown"

    def chat(self, messages: list[dict[str, Any]], tools: list[dict[str, Any]]) -> dict[str, Any]:
        raise NotImplementedError


class OpenAiCompatibleClient(ChatClient):
    """Minimal chat-completions client with retry/backoff (stdlib only)."""

    def __init__(
        self,
        *,
        base_url: str,
        api_key: str,
        model: str,
        timeout: float = 90.0,
        retries: int = 4,
        proxy: str | None = None,
        temperature: float = 0.0,
        max_tokens: int = 512,
    ) -> None:
        if not api_key:
            raise LlmError("API key is empty")
        self.base_url = base_url.rstrip("/")
        self.endpoint = f"{self.base_url}/chat/completions"
        self.api_key = api_key
        self.model = model
        self.timeout = timeout
        self.retries = retries
        self.temperature = temperature
        self.max_tokens = max_tokens
        # Do not inherit a possibly stale Windows/registry proxy. Use an
        # explicit --proxy when one is needed.
        handlers: list[Any] = []
        if proxy:
            handlers.append(urllib.request.ProxyHandler({"http": proxy, "https": proxy}))
        else:
            handlers.append(urllib.request.ProxyHandler({}))
        self.opener = urllib.request.build_opener(*handlers)

    def chat(self, messages: list[dict[str, Any]], tools: list[dict[str, Any]]) -> dict[str, Any]:
        payload = {
            "model": self.model,
            "messages": messages,
            "tools": tools,
            "tool_choice": "auto",
            "temperature": self.temperature,
            "max_tokens": self.max_tokens,
        }
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers = {
            "Authorization": f"Bearer {self.api_key}",
            "Content-Type": "application/json",
            "Accept": "application/json",
            "User-Agent": f"agenttrace-llm/{RUNNER_VERSION}",
        }
        last_error: Exception | None = None
        for attempt in range(self.retries + 1):
            request = urllib.request.Request(
                self.endpoint, data=body, headers=headers, method="POST"
            )
            try:
                with self.opener.open(request, timeout=self.timeout) as response:
                    raw = response.read().decode("utf-8", errors="replace")
                try:
                    data = json.loads(raw)
                except json.JSONDecodeError as exc:
                    raise LlmError(f"API returned non-JSON body: {raw[:300]}") from exc
                if "choices" not in data:
                    raise LlmError(f"API response has no choices: {raw[:300]}")
                return data
            except urllib.error.HTTPError as exc:
                error_body = exc.read().decode("utf-8", errors="replace")[:500]
                last_error = LlmError(f"API HTTP {exc.code}: {error_body}")
                if exc.code not in (408, 409, 429) and not (500 <= exc.code < 600):
                    raise last_error from None
            except (urllib.error.URLError, TimeoutError, OSError) as exc:
                last_error = LlmError(f"API request failed: {exc}")
            if attempt < self.retries:
                delay = min(30.0, 2.0 ** attempt)
                print(
                    f"[retry] {last_error}；{delay:.0f}s 后重试 ({attempt + 1}/{self.retries})",
                    file=sys.stderr,
                )
                time.sleep(delay)
        raise last_error if last_error else LlmError("API request failed")


# ---------------------------------------------------------------------------
# Episode execution
# ---------------------------------------------------------------------------


def _parse_arguments(raw: Any) -> tuple[dict[str, Any], str | None]:
    if isinstance(raw, dict):
        return raw, None
    if raw is None or raw == "":
        return {}, None
    if not isinstance(raw, str):
        return {}, "arguments is not a JSON object"
    try:
        value = json.loads(raw)
    except json.JSONDecodeError as exc:
        return {}, str(exc)
    if not isinstance(value, dict):
        return {}, "arguments is not a JSON object"
    return value, None


def _argument_text(value: Any) -> str | None:
    """Stringify a model-provided argument for comparison with the corpus."""
    if value is None:
        return None
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, (int, float)):
        return str(value)
    if isinstance(value, str):
        return value.strip()
    return json.dumps(value, ensure_ascii=False)


# Natural-language fields where a model may reasonably add context ("重排权重"
# -> "重排权重 配置说明"). Identifier-like fields (docId, table, to, key,
# priority) must match exactly.
FREE_TEXT_PARAMS = {"query", "title", "subject"}
_CJK_RUN = re.compile(r"[\u4e00-\u9fff]+")
_ASCII_WORD = re.compile(r"[a-z0-9]+")


def _normalise_text(value: str) -> str:
    return " ".join(value.strip().lower().split())


def _keyword_tokens(value: str) -> set[str]:
    """Small, language-agnostic keyword set (CJK bigrams + ASCII words).

    A real model paraphrases free-text fields ("通知邮件" -> "系统通知"), so
    containment alone is too strict. Sharing a CJK bigram or an ASCII word is
    a simple, deterministic proxy for "same topic" that needs no extra model
    call. Identifiers are not compared with this rule.
    """
    text = _normalise_text(value)
    tokens: set[str] = set()
    for word in _ASCII_WORD.findall(text):
        if len(word) >= 2:
            tokens.add(word)
    for run in _CJK_RUN.findall(text):
        if len(run) == 1:
            tokens.add(run)
        else:
            tokens.update(run[index : index + 2] for index in range(len(run) - 1))
    return tokens


def _argument_matches(name: str, expected: str, provided: str | None) -> bool:
    """Compare one argument against the task's expected value.

    The Java simulator uses exact equality. A real model often expands or
    paraphrases a short corpus value, e.g. query "重排权重 配置说明" for the
    expected "重排权重", or subject "系统通知" for "通知邮件". For free-text
    fields we therefore accept a containment match or a shared keyword;
    identifiers stay exact. The rule is deliberately documented and identical
    across variants.
    """
    if provided is None:
        return False
    expected_n = _normalise_text(expected)
    provided_n = _normalise_text(provided)
    if name in FREE_TEXT_PARAMS:
        if not expected_n or not provided_n:
            return False
        if expected_n in provided_n or provided_n in expected_n:
            return True
        return bool(_keyword_tokens(expected_n) & _keyword_tokens(provided_n))
    return expected_n == provided_n


def _normalise_arguments(
    tool: ToolSpec | None,
    raw: Mapping[str, Any],
) -> tuple[dict[str, str], list[str]]:
    """Keep only declared parameters and apply declared defaults.

    Filtering out undeclared parameters is deliberate: it models the fact that
    a tool-calling API only exposes the parameters in its function schema. A
    variant that declares no parameters (A) cannot secretly pass a query.
    """
    if tool is None:
        return {}, sorted(raw.keys())
    declared = {p.name: p for p in tool.params}
    normalised: dict[str, str] = {}
    filtered: list[str] = []
    for name, value in raw.items():
        if name not in declared:
            filtered.append(name)
            continue
        text = _argument_text(value)
        if text is not None:
            normalised[name] = text
    for param in tool.params:
        if param.name not in normalised and param.default is not None:
            normalised[param.name] = param.default
    return normalised, filtered


def _observation(
    *,
    task: TaskSpec,
    tool_name: str,
    expected_index: int,
    ok: bool,
    failure: str,
) -> str:
    if not ok:
        return {
            FAILURE_UNAVAILABLE: "调用失败：没有可用的工具",
            FAILURE_MISSELECTED: "调用失败：该工具无法处理该请求",
            FAILURE_ARG_MISSING: "调用失败：缺少必填参数",
            FAILURE_ARG_INVALID: "调用失败：参数取值不符合要求",
            FAILURE_LOOP: "调用失败：结果与上次相同",
            FAILURE_EARLY_STOP: "调用失败：任务未完成",
        }.get(failure, "调用失败")
    observation = "工具执行成功"
    if (
        task.is_multi_step()
        and expected_index == 0
        and tool_name == task.target_tool
    ):
        # Give the model a plausible tool result that contains the value the
        # follow-up call needs. This is a stub tool; the point is to avoid both
        # an empty result ("success" with no content) and an artificial
        # "to=<email>" field from a search tool.
        if tool_name == "search_docs":
            if task.follow_up_tool == "read_doc" and task.carry_value:
                observation = f"检索成功，最相关文档 docId={task.carry_value}"
            else:
                subject = task.expected_params.get("query", "相关结果")
                observation = (
                    f"检索成功，返回 1 条结果：标题《{subject}》，"
                    f"内容摘要：{subject}相关的说明。"
                )
        elif tool_name == "query_db":
            if task.follow_up_tool == "send_email" and task.carry_value:
                observation = f"查询成功，users 表返回 email={task.carry_value}"
            else:
                observation = "查询成功，返回 1 行记录"
        elif tool_name == "get_config":
            if task.follow_up_tool == "create_ticket" and task.carry_value:
                observation = f"查询成功，配置项 {task.carry_value} 已返回"
            else:
                observation = "查询成功，配置项已返回"
        elif task.carry_param and task.carry_value:
            observation += f"，返回 {task.carry_param}={task.carry_value}"
    return observation


def run_episode(
    task: TaskSpec,
    tools: Sequence[ToolSpec],
    client: ChatClient,
    *,
    scheme: str,
    repeat: int,
    run_id: str,
    max_steps: int = 6,
    sleep_s: float = 0.0,
) -> dict[str, Any]:
    """Execute one task against one description variant."""
    tool_map = {tool.name: tool for tool in tools}
    chat_tools = [tool_schema(tool) for tool in tools]
    required = task.required_tool_sequence()

    messages: list[dict[str, Any]] = [
        {"role": "system", "content": SYSTEM_PROMPT},
        {"role": "user", "content": task.goal},
    ]
    expected_index = 0
    tool_call_count = 0
    steps: list[dict[str, Any]] = []
    usage_totals = {"prompt_tokens": 0, "completion_tokens": 0, "total_tokens": 0}
    latencies: list[float] = []
    previous_failure_sig: tuple[str, str] | None = None
    stop_reason = ""
    api_calls = 0

    while expected_index < len(required) and tool_call_count < max_steps:
        if sleep_s:
            time.sleep(sleep_s)
        started = time.perf_counter()
        response = client.chat(messages, chat_tools)
        latencies.append(time.perf_counter() - started)
        api_calls += 1
        usage = response.get("usage") or {}
        for key in usage_totals:
            try:
                usage_totals[key] += int(usage.get(key) or 0)
            except (TypeError, ValueError):
                pass
        choices = response.get("choices") or []
        if not choices:
            raise LlmError("API response contains no choices")
        message = choices[0].get("message") or {}
        assistant_text = message.get("content") or ""
        tool_calls = message.get("tool_calls") or []

        if not tool_calls:
            messages.append({"role": "assistant", "content": assistant_text})
            stop_reason = "no_tool_call"
            break

        messages.append(
            {
                "role": "assistant",
                "content": assistant_text,
                "tool_calls": tool_calls,
            }
        )

        stop_now = False
        for tool_call in tool_calls:
            function = tool_call.get("function") or {}
            name = function.get("name") or ""
            raw, parse_error = _parse_arguments(function.get("arguments") or "{}")
            tool = tool_map.get(name)
            arguments, filtered = _normalise_arguments(tool, raw)
            signature = (
                name,
                json.dumps(raw, ensure_ascii=False, sort_keys=True),
            )

            next_expected = required[expected_index] if expected_index < len(required) else None
            expected_for_name = task.expected_params_for(name)

            if parse_error:
                failure = FAILURE_ARG_INVALID
            elif tool is None:
                failure = FAILURE_UNAVAILABLE
            elif name != next_expected:
                if signature == previous_failure_sig:
                    failure = FAILURE_LOOP
                else:
                    failure = FAILURE_MISSELECTED
            else:
                wrong_or_missing = [
                    key
                    for key, value in expected_for_name.items()
                    if not _argument_matches(key, value, arguments.get(key))
                ]
                if not wrong_or_missing:
                    failure = FAILURE_NONE
                elif any(key not in arguments for key in wrong_or_missing):
                    failure = FAILURE_ARG_MISSING
                else:
                    failure = FAILURE_ARG_INVALID

            ok = failure == FAILURE_NONE
            observation = _observation(
                task=task,
                tool_name=name,
                expected_index=expected_index,
                ok=ok,
                failure=failure,
            )
            tool_selection_correct = name in required
            argument_correct = all(
                _argument_matches(key, value, arguments.get(key))
                for key, value in expected_for_name.items()
            )

            steps.append(
                {
                    "index": len(steps),
                    "tool_name": name,
                    "raw_arguments": raw,
                    "arguments": arguments,
                    "filtered_arguments": filtered,
                    "expected_arguments": dict(expected_for_name),
                    "tool_selection_correct": tool_selection_correct,
                    "argument_correct": argument_correct,
                    "ok": ok,
                    "failure_mode": failure,
                    "observation": observation,
                    "assistant_text": assistant_text,
                }
            )
            messages.append(
                {
                    "role": "tool",
                    "tool_call_id": tool_call.get("id") or f"call_{len(steps)}",
                    "content": observation,
                }
            )
            tool_call_count += 1
            if ok:
                expected_index += 1
                previous_failure_sig = None
            else:
                previous_failure_sig = signature
            if expected_index >= len(required) or tool_call_count >= max_steps:
                stop_now = True
                break
        if stop_now:
            break

    completed = expected_index >= len(required)
    if completed:
        stop_reason = "completed"
    elif not stop_reason:
        stop_reason = "max_steps"

    steps.append(
        {
            "index": len(steps),
            "tool_name": None,
            "raw_arguments": {},
            "arguments": {},
            "filtered_arguments": [],
            "expected_arguments": {},
            "tool_selection_correct": False,
            "argument_correct": False,
            "ok": completed,
            "failure_mode": FAILURE_NONE if completed else FAILURE_EARLY_STOP,
            "observation": "任务完成" if completed else "任务未完成即结束",
            "assistant_text": "",
        }
    )

    tool_steps = [step for step in steps if step["tool_name"] is not None]
    tool_selection_total = len(tool_steps)
    tool_selection_hits = sum(1 for step in tool_steps if step["tool_selection_correct"])
    argument_total = len(tool_steps)
    argument_hits = sum(1 for step in tool_steps if step["argument_correct"])
    first_failure = next(
        (step["failure_mode"] for step in steps if step["failure_mode"] != FAILURE_NONE),
        None,
    )

    return {
        "run_id": run_id,
        "model": client.model,
        "scheme": scheme,
        "task_id": task.id,
        "task_category": task.category,
        "repeat": repeat,
        "completed": completed,
        "one_shot": completed and all(step["ok"] for step in steps),
        "stop_reason": stop_reason,
        "expected_tools": required,
        "steps": steps,
        "tool_selection_hits": tool_selection_hits,
        "tool_selection_total": tool_selection_total,
        "argument_hits": argument_hits,
        "argument_total": argument_total,
        "first_failure_mode": first_failure,
        "token_usage": usage_totals,
        "api_calls": api_calls,
        "latency_seconds": round(sum(latencies), 3),
        "messages": messages,
    }


# ---------------------------------------------------------------------------
# Metrics and summaries
# ---------------------------------------------------------------------------


def _mean(values: Sequence[float]) -> float:
    return statistics.mean(values) if values else 0.0


def _stdev(values: Sequence[float]) -> float:
    return statistics.stdev(values) if len(values) > 1 else 0.0


def _episode_metrics(episodes: Sequence[Mapping[str, Any]]) -> dict[str, Any]:
    n = len(episodes)
    if n == 0:
        return {}
    tool_total = sum(e["tool_selection_total"] for e in episodes)
    argument_total = sum(e["argument_total"] for e in episodes)
    return {
        "episodes": n,
        "completion_rate": sum(1 for e in episodes if e["completed"]) / n,
        "one_shot_rate": sum(1 for e in episodes if e["one_shot"]) / n,
        "tool_selection_accuracy": (
            sum(e["tool_selection_hits"] for e in episodes) / tool_total
            if tool_total
            else 0.0
        ),
        "argument_accuracy": (
            sum(e["argument_hits"] for e in episodes) / argument_total
            if argument_total
            else 0.0
        ),
        "average_steps": sum(len(e["steps"]) for e in episodes) / n,
        "average_tokens": sum(e["token_usage"]["total_tokens"] for e in episodes) / n,
        "average_prompt_tokens": sum(e["token_usage"]["prompt_tokens"] for e in episodes) / n,
        "average_completion_tokens": sum(e["token_usage"]["completion_tokens"] for e in episodes) / n,
        "average_api_calls": sum(e["api_calls"] for e in episodes) / n,
        "average_latency_seconds": sum(e["latency_seconds"] for e in episodes) / n,
    }


def summarise(episodes: Sequence[Mapping[str, Any]], metadata: Mapping[str, Any]) -> dict[str, Any]:
    """Aggregate episodes into per-repeat and overall metrics."""
    schemes: list[str] = []
    for episode in episodes:
        if episode["scheme"] not in schemes:
            schemes.append(episode["scheme"])

    per_scheme: dict[str, Any] = {}
    for scheme in schemes:
        scheme_episodes = [e for e in episodes if e["scheme"] == scheme]
        repeats = sorted({int(e["repeat"]) for e in scheme_episodes})
        per_repeat = []
        for repeat in repeats:
            subset = [e for e in scheme_episodes if int(e["repeat"]) == repeat]
            metrics = _episode_metrics(subset)
            metrics["repeat"] = repeat
            per_repeat.append(metrics)

        def series(field: str) -> list[float]:
            return [float(m[field]) for m in per_repeat]

        overall = _episode_metrics(scheme_episodes)
        overall["repeats"] = len(repeats)
        overall["mean"] = {
            field: _mean(series(field))
            for field in (
                "completion_rate",
                "one_shot_rate",
                "tool_selection_accuracy",
                "argument_accuracy",
                "average_steps",
                "average_tokens",
                "average_latency_seconds",
            )
        }
        overall["stdev"] = {
            field: _stdev(series(field))
            for field in (
                "completion_rate",
                "one_shot_rate",
                "tool_selection_accuracy",
                "argument_accuracy",
                "average_steps",
                "average_tokens",
                "average_latency_seconds",
            )
        }
        first_failures: dict[str, int] = {}
        for episode in scheme_episodes:
            mode = episode.get("first_failure_mode") or FAILURE_NONE
            first_failures[mode] = first_failures.get(mode, 0) + 1
        overall["first_failure_modes"] = first_failures
        overall["per_repeat"] = per_repeat
        per_scheme[scheme] = overall

    return {"metadata": dict(metadata), "schemes": per_scheme}


def _fmt_pct(mean: float, stdev: float, repeats: int) -> str:
    text = f"{mean * 100:.1f}%"
    return text if repeats <= 1 else f"{text} ± {stdev * 100:.1f}"


def _fmt_num(mean: float, stdev: float, repeats: int, digits: int = 1) -> str:
    text = f"{mean:.{digits}f}"
    return text if repeats <= 1 else f"{text} ± {stdev:.{digits}f}"


def summary_markdown(summary: Mapping[str, Any]) -> str:
    meta = summary["metadata"]
    lines = [
        "# AgentTrace real-model A/B",
        "",
        f"- run: `{meta.get('run_id')}`",
        f"- model: `{meta.get('model')}`",
        f"- base: `{meta.get('api_base')}`",
        f"- date (UTC): {meta.get('created_at')}",
        f"- repeats: {meta.get('repeats')}, max steps: {meta.get('max_steps')}, "
        f"temperature: {meta.get('temperature')}",
        f"- tasks: {meta.get('task_ids')}",
        "",
        "| Variant | Completion | One-shot | Tool selection | Argument | Steps | Tokens | Latency (s) |",
        "|---|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for scheme, data in summary["schemes"].items():
        mean = data["mean"]
        sd = data["stdev"]
        repeats = data["repeats"]
        lines.append(
            "| {scheme} | {completion} | {oneshot} | {selection} | {argument} | "
            "{steps} | {tokens} | {latency} |".format(
                scheme=scheme,
                completion=_fmt_pct(mean["completion_rate"], sd["completion_rate"], repeats),
                oneshot=_fmt_pct(mean["one_shot_rate"], sd["one_shot_rate"], repeats),
                selection=_fmt_pct(
                    mean["tool_selection_accuracy"], sd["tool_selection_accuracy"], repeats
                ),
                argument=_fmt_pct(
                    mean["argument_accuracy"], sd["argument_accuracy"], repeats
                ),
                steps=_fmt_num(mean["average_steps"], sd["average_steps"], repeats, 2),
                tokens=_fmt_num(mean["average_tokens"], sd["average_tokens"], repeats, 0),
                latency=_fmt_num(
                    mean["average_latency_seconds"], sd["average_latency_seconds"], repeats, 2
                ),
            )
        )
    lines += [
        "",
        "Definitions:",
        "",
        "- Completion: all required tool calls were made with the expected arguments, "
        "after allowing recovery from earlier failed calls.",
        "- One-shot: completed without any failed tool call.",
        "- Tool selection: share of tool calls whose tool name is in the task's "
        "required sequence.",
        "- Argument: share of tool calls that carried every expected parameter "
        "for that tool.",
        "- Steps include tool-call steps and a final completion/stop step.",
        "- Tokens are actual API usage reported by the provider (system prompt, "
        "tool schemas and tool results included).",
        "- Each row is the mean ± sample standard deviation over repeats; "
        "with one repeat only the mean is shown.",
        "",
    ]
    # First-failure modes are useful and compact.
    for scheme, data in summary["schemes"].items():
        modes = data.get("first_failure_modes") or {}
        if modes:
            parts = [
                f"{mode_title(mode)} {count}"
                for mode, count in sorted(modes.items(), key=lambda kv: (-kv[1], kv[0]))
            ]
            lines.append(f"- {scheme} first-failure modes: " + ", ".join(parts))
    return "\n".join(lines) + "\n"


def mode_title(mode: str) -> str:
    return FAILURE_LABELS.get(mode, mode)


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def _select_tasks(tasks: Sequence[TaskSpec], spec: str | None) -> list[TaskSpec]:
    if not spec or spec.strip().lower() in ("all", "*"):
        return list(tasks)
    wanted = {item.strip() for item in spec.split(",") if item.strip()}
    selected = [task for task in tasks if task.id in wanted]
    missing = wanted - {task.id for task in selected}
    if missing:
        raise ValueError(f"unknown task ids: {', '.join(sorted(missing))}")
    return selected


def _read_key(args: argparse.Namespace) -> str:
    if args.key_file:
        path = Path(args.key_file)
        if not path.exists():
            raise LlmError(f"key file not found: {path}")
        key = path.read_text(encoding="utf-8-sig").strip()
        if not key:
            raise LlmError(f"key file is empty: {path}")
        return key
    for env_name in ("DEEPSEEK_API_KEY", "AGENTTRACE_API_KEY", "OPENAI_API_KEY"):
        key = (os.environ.get(env_name) or "").strip()
        if key:
            return key
    raise LlmError(
        "no API key: pass --key-file, or set DEEPSEEK_API_KEY / AGENTTRACE_API_KEY / OPENAI_API_KEY"
    )


def build_parser() -> argparse.ArgumentParser:
    root = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(
        description="Real-model A/B experiment for AgentTrace",
    )
    parser.add_argument("--tools", type=Path, default=root / "corpus" / "tools.tsv")
    parser.add_argument("--tasks", type=Path, default=root / "corpus" / "tasks.tsv")
    parser.add_argument(
        "--api-base",
        default=os.environ.get("AGENTTRACE_API_BASE", "https://api.deepseek.com"),
        help="OpenAI-compatible API base (default: DeepSeek)",
    )
    parser.add_argument(
        "--model",
        default=os.environ.get("AGENTTRACE_MODEL", "deepseek-flash"),
    )
    parser.add_argument("--key-file", help="file containing the API key (preferred)")
    parser.add_argument("--proxy", help="optional HTTP(S) proxy, e.g. http://127.0.0.1:7890")
    parser.add_argument("--schemes", help="comma-separated variants, e.g. A,B,C (default: all)")
    parser.add_argument("--task-ids", help="comma-separated task ids (default: all)")
    parser.add_argument("--repeats", type=int, default=1)
    parser.add_argument("--max-steps", type=int, default=6)
    parser.add_argument("--temperature", type=float, default=0.0)
    parser.add_argument("--max-tokens", type=int, default=512)
    parser.add_argument("--timeout", type=float, default=90.0)
    parser.add_argument("--retries", type=int, default=4)
    parser.add_argument("--sleep", type=float, default=0.0)
    parser.add_argument("--out-dir", type=Path, default=root / "llm" / "results")
    parser.add_argument("--run-id", default=None)
    parser.add_argument("--list-models", action="store_true")
    return parser


def list_models(api_base: str, api_key: str, timeout: float, proxy: str | None) -> int:
    handlers: list[Any] = []
    if proxy:
        handlers.append(urllib.request.ProxyHandler({"http": proxy, "https": proxy}))
    else:
        handlers.append(urllib.request.ProxyHandler({}))
    opener = urllib.request.build_opener(*handlers)
    request = urllib.request.Request(
        f"{api_base.rstrip('/')}/models",
        headers={
            "Authorization": f"Bearer {api_key}",
            "Accept": "application/json",
            "User-Agent": f"agenttrace-llm/{RUNNER_VERSION}",
        },
    )
    try:
        with opener.open(request, timeout=timeout) as response:
            data = json.loads(response.read().decode("utf-8", errors="replace"))
    except Exception as exc:  # noqa: BLE001 - CLI surface
        print(f"model listing failed: {exc}", file=sys.stderr)
        return 2
    for item in data.get("data", []):
        print(item.get("id", ""))
    return 0


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    if args.repeats < 1:
        parser.error("--repeats must be >= 1")
    if args.max_steps < 1:
        parser.error("--max-steps must be >= 1")

    try:
        api_key = _read_key(args)
        if args.list_models:
            return list_models(args.api_base, api_key, args.timeout, args.proxy)

        variants = load_variants(args.tools)
        all_tasks = load_tasks(args.tasks)
        tasks = _select_tasks(all_tasks, args.task_ids)
        scheme_names = list(variants)
        if args.schemes:
            wanted = [item.strip() for item in args.schemes.split(",") if item.strip()]
            unknown = [name for name in wanted if name not in variants]
            if unknown:
                raise LlmError(f"unknown variants: {', '.join(unknown)}")
            scheme_names = wanted
        if not scheme_names:
            raise LlmError("no description variants found")

        created_at = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        run_id = args.run_id or datetime.now().strftime("%Y%m%d-%H%M%S")
        args.out_dir.mkdir(parents=True, exist_ok=True)
        episodes_path = args.out_dir / f"{run_id}.jsonl"
        summary_path = args.out_dir / f"{run_id}.summary.json"
        markdown_path = args.out_dir / f"{run_id}.summary.md"

        if episodes_path.exists() and episodes_path.stat().st_size > 0:
            raise LlmError(f"output already exists, choose another --run-id: {episodes_path}")

        client = OpenAiCompatibleClient(
            base_url=args.api_base,
            api_key=api_key,
            model=args.model,
            timeout=args.timeout,
            retries=args.retries,
            proxy=args.proxy,
            temperature=args.temperature,
            max_tokens=args.max_tokens,
        )

        planned = len(scheme_names) * len(tasks) * args.repeats
        print(
            f"run={run_id} model={args.model} variants={scheme_names} "
            f"tasks={len(tasks)} repeats={args.repeats} episodes={planned}",
            file=sys.stderr,
        )

        episodes: list[dict[str, Any]] = []
        done = 0
        for scheme in scheme_names:
            tools = variants[scheme]
            for task in tasks:
                for repeat in range(1, args.repeats + 1):
                    episode = run_episode(
                        task,
                        tools,
                        client,
                        scheme=scheme,
                        repeat=repeat,
                        run_id=run_id,
                        max_steps=args.max_steps,
                        sleep_s=args.sleep,
                    )
                    episodes.append(episode)
                    done += 1
                    with episodes_path.open("a", encoding="utf-8") as handle:
                        handle.write(json.dumps(episode, ensure_ascii=False) + "\n")
                    print(
                        f"[{done}/{planned}] {scheme} {task.id} r{repeat}: "
                        f"{'completed' if episode['completed'] else 'failed'} "
                        f"steps={len(episode['steps'])} tokens={episode['token_usage']['total_tokens']}",
                        file=sys.stderr,
                    )

        metadata = {
            "run_id": run_id,
            "runner_version": RUNNER_VERSION,
            "model": args.model,
            "api_base": args.api_base,
            "created_at": created_at,
            "repeats": args.repeats,
            "max_steps": args.max_steps,
            "temperature": args.temperature,
            "max_tokens": args.max_tokens,
            "task_ids": [task.id for task in tasks],
            "system_prompt": SYSTEM_PROMPT,
        }
        summary = summarise(episodes, metadata)
        summary_path.write_text(
            json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8"
        )
        markdown = summary_markdown(summary)
        markdown_path.write_text(markdown, encoding="utf-8")
        print(markdown)
        print(f"episodes: {episodes_path}", file=sys.stderr)
        print(f"summary:  {summary_path}", file=sys.stderr)
        print(f"markdown: {markdown_path}", file=sys.stderr)
        return 0
    except LlmError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    except (OSError, ValueError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
