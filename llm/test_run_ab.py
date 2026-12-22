import json
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from llm.run_ab import (
    ChatClient,
    OpenAiCompatibleClient,
    _argument_matches,
    load_tasks,
    load_variants,
    run_episode,
    summarise,
    tool_schema,
)

ROOT = Path(__file__).resolve().parent.parent


class FakeClient(ChatClient):
    model = "fake-model"

    def __init__(self, responses):
        self.responses = list(responses)
        self.requests = []

    def chat(self, messages, tools):
        self.requests.append((messages, tools))
        if not self.responses:
            raise AssertionError("FakeClient ran out of responses")
        return self.responses.pop(0)


def assistant_message(name=None, arguments=None, content=""):
    message = {"role": "assistant", "content": content}
    if name is not None:
        message["tool_calls"] = [
            {
                "id": "call_test",
                "type": "function",
                "function": {
                    "name": name,
                    "arguments": json.dumps(arguments or {}, ensure_ascii=False),
                },
            }
        ]
    return message


def api_response(message, total_tokens=100):
    return {
        "choices": [{"index": 0, "message": message, "finish_reason": "stop"}],
        "usage": {
            "prompt_tokens": max(0, total_tokens - 20),
            "completion_tokens": min(20, total_tokens),
            "total_tokens": total_tokens,
        },
    }


def task_by_id(tasks, task_id):
    return next(task for task in tasks if task.id == task_id)


class CorpusTests(unittest.TestCase):
    def test_load_variants_and_tasks(self):
        variants = load_variants(ROOT / "corpus" / "tools.tsv")
        self.assertEqual(list(variants), ["A", "B", "C"])
        self.assertEqual(len(variants["B"]), 6)

        b_search = next(tool for tool in variants["B"] if tool.name == "search_docs")
        b_params = {param.name: param for param in b_search.params}
        self.assertTrue(b_params["query"].required)
        self.assertFalse(b_params["topK"].required)
        self.assertEqual(b_params["topK"].default, "5")

        c_search = next(tool for tool in variants["C"] if tool.name == "search_docs")
        c_params = {param.name: param for param in c_search.params}
        self.assertTrue(c_params["topK"].required)
        self.assertIsNone(c_params["topK"].default)

        tasks = load_tasks(ROOT / "corpus" / "tasks.tsv")
        self.assertEqual(len(tasks), 12)
        t07 = task_by_id(tasks, "t07")
        self.assertTrue(t07.is_multi_step())
        self.assertEqual(t07.required_tool_sequence(), ["search_docs", "read_doc"])
        self.assertEqual(t07.carry_param, "docId")
        self.assertEqual(t07.carry_value, "doc-9")

    def test_tool_schema_projects_declarations(self):
        variants = load_variants(ROOT / "corpus" / "tools.tsv")
        b_search = next(tool for tool in variants["B"] if tool.name == "search_docs")
        schema = tool_schema(b_search)["function"]["parameters"]
        self.assertEqual(schema["required"], ["query"])
        self.assertEqual(schema["properties"]["topK"]["type"], "integer")

        c_search = next(tool for tool in variants["C"] if tool.name == "search_docs")
        schema = tool_schema(c_search)["function"]["parameters"]
        self.assertEqual(set(schema["required"]), {"query", "topK"})
        self.assertEqual(schema["properties"]["topK"]["type"], "string")

        a_search = next(tool for tool in variants["A"] if tool.name == "search_docs")
        schema = tool_schema(a_search)["function"]["parameters"]
        self.assertEqual(schema["properties"], {})


class EpisodeTests(unittest.TestCase):
    def setUp(self):
        self.tasks = load_tasks(ROOT / "corpus" / "tasks.tsv")
        self.variants = load_variants(ROOT / "corpus" / "tools.tsv")

    def test_single_step_success(self):
        task = task_by_id(self.tasks, "t01")
        client = FakeClient(
            [api_response(assistant_message("search_docs", {"query": "重排权重"}), 120)]
        )
        episode = run_episode(
            task,
            self.variants["B"],
            client,
            scheme="B",
            repeat=1,
            run_id="test",
        )
        self.assertTrue(episode["completed"])
        self.assertTrue(episode["one_shot"])
        self.assertEqual(len(episode["steps"]), 2)  # one tool step + final step
        self.assertEqual(episode["tool_selection_hits"], 1)
        self.assertEqual(episode["argument_hits"], 1)
        self.assertEqual(episode["token_usage"]["total_tokens"], 120)
        self.assertEqual(episode["stop_reason"], "completed")

    def test_multistep_carries_observation(self):
        task = task_by_id(self.tasks, "t07")
        client = FakeClient(
            [
                api_response(assistant_message("search_docs", {"query": "部署说明"}), 100),
                api_response(assistant_message("read_doc", {"docId": "doc-9"}), 100),
            ]
        )
        episode = run_episode(
            task,
            self.variants["B"],
            client,
            scheme="B",
            repeat=1,
            run_id="test",
        )
        self.assertTrue(episode["completed"])
        self.assertTrue(episode["one_shot"])
        self.assertEqual(len(episode["steps"]), 3)  # two tool steps + final step
        second_request_messages = client.requests[1][0]
        tool_messages = [m for m in second_request_messages if m["role"] == "tool"]
        self.assertIn("docId=doc-9", tool_messages[0]["content"])

    def test_retry_recovery_is_not_one_shot(self):
        task = task_by_id(self.tasks, "t01")
        client = FakeClient(
            [
                api_response(assistant_message("query_db", {"table": "users"}), 100),
                api_response(assistant_message("search_docs", {"query": "重排权重"}), 100),
            ]
        )
        episode = run_episode(
            task,
            self.variants["B"],
            client,
            scheme="B",
            repeat=1,
            run_id="test",
        )
        self.assertTrue(episode["completed"])
        self.assertFalse(episode["one_shot"])
        self.assertEqual(episode["first_failure_mode"], "TOOL_MISSELECTED")
        self.assertEqual(len(episode["steps"]), 3)  # two tool steps + final step

    def test_free_text_query_accepts_reasonable_expansion(self):
        task = task_by_id(self.tasks, "t01")
        client = FakeClient(
            [
                api_response(
                    assistant_message("search_docs", {"query": "重排权重 配置说明"}),
                    100,
                )
            ]
        )
        episode = run_episode(
            task,
            self.variants["B"],
            client,
            scheme="B",
            repeat=1,
            run_id="test",
        )
        self.assertTrue(episode["completed"])
        self.assertTrue(episode["one_shot"])
        self.assertEqual(episode["argument_hits"], 1)

    def test_argument_matching_rules(self):
        self.assertTrue(_argument_matches("query", "重排权重", "重排权重 配置说明"))
        self.assertTrue(_argument_matches("query", "重排权重", "重排"))
        self.assertFalse(_argument_matches("query", "重排权重", "rerank weight"))
        self.assertTrue(_argument_matches("priority", "high", "HIGH"))
        self.assertFalse(_argument_matches("table", "users", "user"))
        self.assertTrue(_argument_matches("title", "登录失败", "登录失败工单"))
        self.assertTrue(_argument_matches("subject", "通知邮件", "系统通知"))
        self.assertFalse(_argument_matches("subject", "通知邮件", "系统提示"))

    def test_search_then_email_with_paraphrased_subject(self):
        task = task_by_id(self.tasks, "t09")
        client = FakeClient(
            [
                api_response(
                    assistant_message("search_docs", {"query": "接口约定"}), 100
                ),
                api_response(
                    assistant_message(
                        "send_email",
                        {"to": "zhang@example.com", "subject": "接口约定说明"},
                    ),
                    100,
                ),
            ]
        )
        episode = run_episode(
            task,
            self.variants["B"],
            client,
            scheme="B",
            repeat=1,
            run_id="test",
        )
        self.assertTrue(episode["completed"])
        self.assertTrue(episode["one_shot"])

    def test_undeclared_arguments_are_filtered(self):
        task = task_by_id(self.tasks, "t01")
        client = FakeClient(
            [
                api_response(assistant_message("search_docs", {"query": "重排权重"}), 100),
                api_response(assistant_message(content="任务完成"), 50),
            ]
        )
        episode = run_episode(
            task,
            self.variants["A"],
            client,
            scheme="A",
            repeat=1,
            run_id="test",
        )
        self.assertFalse(episode["completed"])
        self.assertFalse(episode["one_shot"])
        first_step = episode["steps"][0]
        self.assertEqual(first_step["arguments"], {})
        self.assertEqual(first_step["filtered_arguments"], ["query"])
        self.assertEqual(first_step["failure_mode"], "ARGUMENT_MISSING")
        self.assertEqual(episode["argument_hits"], 0)

    def test_summary_aggregates_repeats(self):
        task = task_by_id(self.tasks, "t01")
        episodes = []
        for repeat in (1, 2):
            client = FakeClient(
                [api_response(assistant_message("search_docs", {"query": "重排权重"}), 100)]
            )
            episodes.append(
                run_episode(
                    task,
                    self.variants["B"],
                    client,
                    scheme="B",
                    repeat=repeat,
                    run_id="test",
                )
            )
        summary = summarise(
            episodes,
            {
                "run_id": "test",
                "model": "fake-model",
                "api_base": "http://localhost",
                "created_at": "2026-01-01T00:00:00Z",
                "repeats": 2,
                "max_steps": 6,
                "temperature": 0.0,
                "task_ids": ["t01"],
            },
        )
        data = summary["schemes"]["B"]
        self.assertEqual(data["episodes"], 2)
        self.assertEqual(data["mean"]["completion_rate"], 1.0)
        self.assertEqual(data["stdev"]["completion_rate"], 0.0)
        self.assertEqual(len(data["per_repeat"]), 2)


class _FakeHandler(BaseHTTPRequestHandler):
    def log_message(self, format, *args):  # noqa: A002 - silence test server
        pass

    def do_POST(self):  # noqa: N802 - BaseHTTPRequestHandler API
        length = int(self.headers.get("Content-Length", "0"))
        body = self.rfile.read(length).decode("utf-8")
        self.server.seen.append((self.path, dict(self.headers), json.loads(body)))
        response = api_response(assistant_message(content="hello"), 42)
        payload = json.dumps(response).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)


class HttpClientTests(unittest.TestCase):
    def test_posts_tool_schema_request(self):
        server = ThreadingHTTPServer(("127.0.0.1", 0), _FakeHandler)
        server.seen = []
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            client = OpenAiCompatibleClient(
                base_url=f"http://127.0.0.1:{server.server_port}",
                api_key="test-key",
                model="fake-model",
                timeout=10,
                retries=0,
                temperature=0.0,
                max_tokens=64,
            )
            result = client.chat(
                [{"role": "user", "content": "hi"}],
                [{"type": "function", "function": {"name": "noop", "description": "x", "parameters": {"type": "object"}}}],
            )
            self.assertEqual(result["choices"][0]["message"]["content"], "hello")
            self.assertEqual(len(server.seen), 1)
            path, headers, body = server.seen[0]
            self.assertEqual(path, "/chat/completions")
            self.assertEqual(headers.get("Authorization"), "Bearer test-key")
            self.assertEqual(body["model"], "fake-model")
            self.assertEqual(body["messages"][0]["content"], "hi")
            self.assertEqual(body["max_tokens"], 64)
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    unittest.main()
