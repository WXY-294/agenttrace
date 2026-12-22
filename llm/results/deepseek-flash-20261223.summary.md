# AgentTrace real-model A/B

- run: `deepseek-flash-20261223`
- model: `deepseek-flash`
- base: `https://api.deepseek.com`
- date (UTC): 2026-12-22T17:23:22Z
- repeats: 3, max steps: 6, temperature: 0.0
- tasks: ['t01', 't02', 't03', 't04', 't05', 't06', 't07', 't08', 't09', 't10', 't11', 't12']

| Variant | Completion | One-shot | Tool selection | Argument | Steps | Tokens | Latency (s) |
|---|---:|---:|---:|---:|---:|---:|---:|
| A | 0.0% ± 0.0 | 0.0% ± 0.0 | 58.0% ± 3.5 | 0.0% ± 0.0 | 5.94 ± 0.68 | 4628 ± 682 | 4.75 ± 0.72 |
| B | 97.2% ± 4.8 | 91.7% ± 0.0 | 94.3% ± 0.2 | 94.3% ± 0.2 | 2.47 ± 0.05 | 1388 ± 103 | 1.24 ± 0.21 |
| C | 100.0% ± 0.0 | 91.7% ± 0.0 | 100.0% ± 0.0 | 94.1% ± 0.0 | 2.42 ± 0.00 | 1426 ± 15 | 1.14 ± 0.09 |

Definitions:

- Completion: all required tool calls were made with the expected arguments, after allowing recovery from earlier failed calls.
- One-shot: completed without any failed tool call.
- Tool selection: share of tool calls whose tool name is in the task's required sequence.
- Argument: share of tool calls that carried every expected parameter for that tool.
- Steps include tool-call steps and a final completion/stop step.
- Tokens are actual API usage reported by the provider (system prompt, tool schemas and tool results included).
- Each row is the mean ± sample standard deviation over repeats; with one repeat only the mean is shown.

- A first-failure modes: 缺少必填参数 35, 选错工具 1
- B first-failure modes: 无 33, 选错工具 3
- C first-failure modes: 无 33, 参数非法 3
