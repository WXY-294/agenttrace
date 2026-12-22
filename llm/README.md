# Real-model A/B

This directory checks one question the deterministic simulator cannot answer:

> The simulator says description quality changes agent success. Does that hold
> when a real LLM reads the same tool schemas?

It reuses `corpus/tools.tsv` and `corpus/tasks.tsv`. Tools, task set, system
prompt and judging rules are identical across variants; the only variable is
the description variant (A/B/C). The Java simulator remains the offline,
fully reproducible baseline.

## What is real and what is stubbed

- **Real:** the tool-selection and argument-filling decisions are made by an
  actual tool-calling LLM through an OpenAI-compatible API.
- **Stubbed:** the six tools themselves. There is no real document store or
  database; a successful call returns a synthetic observation. For multi-step
  tasks the observation is phrased like a plausible tool result and carries
  the information the next call naturally needs (`docId=doc-9` from a search,
  `email=...` from a database query, a config key from `get_config`). Values
  that are already in the user's task (recipient, topic) stay in the task.
- **Derived from the variant:** types, required flags, defaults and allowed
  values in the TSV are projected into the function schema the model sees.
  Undeclared arguments are filtered out, because an API only exposes its
  declared parameters. The simulator makes the same assumption.
- **Judging follows the simulator:** success is based on the task's intrinsic
  parameter contract, not on what a bad description claims is required. That
  is deliberate: in variant C the description wrongly marks optional
  parameters as required, and those errors are part of what is being tested.
- **Free-text vs identifiers:** identifier-like fields (`docId`, `table`,
  `to`, `key`, `priority`) must match exactly (case-insensitive). Natural
  language fields (`query`, `title`, `subject`) are matched by containment or
  a shared CJK bigram / ASCII word, because a real model reasonably paraphrases
  ("通知邮件" -> "系统通知"). The rule is fixed in advance and identical for
  all variants.
- **Fixed prompt:** every variant uses the same system prompt, with one clear
  instruction to call only necessary tools and not repeat successful calls.
  The prompt does not mention the expected sequence.

This is an experiment harness, not a production agent benchmark. Twelve
hand-written tasks can show whether a direction survives contact with a real
model; they cannot estimate production success rates.

The corpus assumes a canonical plan. Extra tool calls count as failed steps;
if the model recovers and later completes the sequence, completion can still be
1, but one-shot is 0. A longer but reasonable plan (for example, reading a
document before sending its contents) can be judged a failure. "Completion"
here means the canonical sequence was completed, not that the task would be
considered solved in an open-ended deployment.

## Run

Requires Python 3.10+ and no third-party packages. An OpenAI-compatible
endpoint with tool calling is required; the defaults target DeepSeek.

```bash
# recommended: keep the key out of shell history and out of the repo
python llm/run_ab.py --key-file /path/to/deepseek_api_key.txt

# a cheap smoke test first
python llm/run_ab.py --key-file /path/to/deepseek_api_key.txt \
    --schemes B --task-ids t01 --repeats 1

# the full experiment the README reports (default model: deepseek-flash)
python llm/run_ab.py --key-file /path/to/deepseek_api_key.txt \
    --schemes A,B,C --repeats 3
```

`--list-models` prints the models exposed by the endpoint, which is useful
when a provider renames models. Pass `--model` to pick another one.

## Results (2026-12-22 UTC)

Run `deepseek-flash-20261223`: DeepSeek-flash, temperature 0, 3 repeats,
12 tasks per variant (36 episodes per variant, 108 total).

| Variant | Completion | One-shot | Tool selection | Argument | Steps | Tokens |
|---|---:|---:|---:|---:|---:|---:|
| A | 0.0% ± 0.0 | 0.0% ± 0.0 | 58.0% ± 3.5 | 0.0% ± 0.0 | 5.94 ± 0.68 | 4628 ± 682 |
| B | 97.2% ± 4.8 | 91.7% ± 0.0 | 94.3% ± 0.2 | 94.3% ± 0.2 | 2.47 ± 0.05 | 1388 ± 103 |
| C | 100.0% ± 0.0 | 91.7% ± 0.0 | 100.0% ± 0.0 | 94.1% ± 0.0 | 2.42 ± 0.00 | 1426 ± 15 |

The deterministic simulator, for comparison, predicts A 0% / B 100% / C 50%
success. The real-model run reproduces only the first of those three numbers.

- **A fails because no parameter schema is exposed** (35/36 episodes fail first
  on missing required arguments). This matches the simulator and is the
  strongest transferable finding.
- **B and C are not meaningfully different in success**: 35/36 vs 36/36
  completed, and both reach 33/36 one-shot. The simulator's C=50% prediction
  does not survive contact with a real model; its literal keyword-matching rule
  overstates the damage of verbose descriptions.
- **C's longer descriptions have a measurable cost in tokens, but not in
  completion**: on one-shot successful episodes, C averages 1249.4 tokens
  versus 1098.5 for B (+13.7%). Its overall mean is close to B's because B has
  t09 retries that raise its average; C also has three t10 retries, all recovered.
- **C's missing default/enum still has a concrete effect**: all three C t10
  episodes first pass `priority="中"` (the goal does not state a priority) and
  then retry with `medium`; B's schema declares the allowed values and a
  `medium` default, and all three B t10 episodes pass `medium` directly. With
  three episodes this is suggestive, not causal proof.
- **Canonical-sequence limitation shows up in B t09**: the model sometimes
  calls `read_doc` after a successful search before sending the email. It is a
  reasonable longer plan, but this harness counts it as a failed extra call;
  one B repeat did not recover. Completion is therefore not a pure measure of
  agent capability.

Raw messages, tool calls and usage for every episode:
[`results/deepseek-flash-20261223.jsonl`](results/deepseek-flash-20261223.jsonl);
aggregates: [`results/deepseek-flash-20261223.summary.json`](results/deepseek-flash-20261223.summary.json).

This is one model, one fixed prompt and three repeats on 12 tasks. Treat the
numbers as a directional replication check, not a benchmark leaderboard.

Equivalent environment variable: `DEEPSEEK_API_KEY`. Other options:
`--api-base`, `--model`, `--proxy`, `--max-steps`, `--temperature`,
`--max-tokens`, `--run-id`, `--out-dir`.

Outputs (under `llm/results/` by default):

- `<run-id>.jsonl` — one episode per line, including the full message
  trace, tool calls, observations, usage and latency;
- `<run-id>.summary.json` — per-repeat and pooled metrics;
- `<run-id>.summary.md` — the table printed at the end.

The runner stops an episode as soon as every required tool call has been made
with the expected arguments. It does not ask the model for a separate final
answer, so token counts reflect the tool-use loop only. Token counts are the
provider's actual `usage` values (system prompt, tool schemas and tool
results included), not estimates from character counts.

API keys are never written to the result files. `.secrets/` is gitignored.

## Metrics

| Metric | Meaning |
|---|---|
| Completion | all required tool calls were made with the expected arguments, allowing recovery after an earlier failed call |
| One-shot | completed without any failed tool call |
| Tool selection | share of tool calls whose tool name is in the task's required sequence (same definition as the Java evaluator) |
| Argument | share of tool calls carrying every expected parameter for that tool |
| Steps | tool-call steps plus a final completion/stop step |
| Tokens / latency | actual API usage and wall-clock time |

Each table row in the summary is the mean ± sample standard deviation over
repeats. With one repeat only the mean is shown.

## Tests

The tests use a fake client and a local HTTP server; they never call a paid
API.

```bash
python -m unittest llm.test_run_ab -v
```

CI runs the same command on every push.
