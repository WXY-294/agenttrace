# AgentTrace

**Agent 轨迹诊断与工具调用评测工具** · 根因归因 · 描述消融 · 模拟器 + 真实模型双后端

> Agent 失败了，你知道是**哪一步、哪一种失败**吗？
> AgentTrace 把轨迹拆成可归因的失败模式，并用对照实验量化「工具描述写得好不好」。

[![CI](https://github.com/WXY-294/agenttrace/actions/workflows/ci.yml/badge.svg)](https://github.com/WXY-294/agenttrace/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/license-MIT-green?style=flat-square)](LICENSE)

**English:** a tool-use evaluation harness that attributes failed agent steps to root causes and runs a controlled tool-description A/B with both a deterministic simulator and a real tool-calling LLM.

![AgentTrace 实际运行输出](docs/demo.png)

[在线报告（模拟器基线）](https://wxy-294.github.io/agenttrace/)

---

## 结论先看

同一套 12 个任务、6 个工具、3 套工具描述（A 精简 / B 完整 / C 冗长同义），用两个 Agent 后端跑：

**确定性模拟器（离线基线，不调用模型）**

| 方案 | 描述风格 | 成功率 | 工具选择 | 参数准确 | 平均步数 | 平均 token | 症状/根因 |
|---|---|---:|---:|---:|---:|---:|---:|
| **A** | 只说做什么，不声明参数 | **0.0%** | 100.0% | **0.0%** | 5.3 | 63 | 4.3 |
| **B** | 含关键词 + 参数类型/默认值 | **100.0%** | 100.0% | 100.0% | 2.3 | 75 | 0.0 |
| **C** | 篇幅长、同义改写、缺默认值 | 50.0% | **35.5%** | 25.8% | 3.6 | 154 | 3.8 |

**真实模型（DeepSeek-flash，temperature 0，3 次重复，n=36/方案）**

| 方案 | 完成率 | 一次通过 | 工具选择 | 参数准确 | 平均步数 | 平均 tokens |
|---|---:|---:|---:|---:|---:|---:|
| **A** | 0.0% ± 0.0 | 0.0% ± 0.0 | 58.0% ± 3.5 | 0.0% ± 0.0 | 5.94 ± 0.68 | 4628 ± 682 |
| **B** | 97.2% ± 4.8 | 91.7% ± 0.0 | 94.3% ± 0.2 | 94.3% ± 0.2 | 2.47 ± 0.05 | 1388 ± 103 |
| **C** | **100.0% ± 0.0** | 91.7% ± 0.0 | 100.0% ± 0.0 | 94.1% ± 0.0 | 2.42 ± 0.00 | 1426 ± 15 |

> 完成率允许失败后恢复；一次通过指没有任何失败工具调用。模拟器的「成功率」相当于一次通过。
> Prompt、判分规则、原始轨迹与复现命令见 [llm/README.md](llm/README.md)。

**关键观察：**

- **缺失参数契约是致命的**：A 在模拟器和真实模型下都是 0%。真实模型的 36 次里 35 次首错是「缺少必填参数」。
- **模拟器高估了冗长描述的危害**：它预测 C 只有 50% 成功；真实模型 C 完成 36/36，工具选择 100%。
  真实模型能处理「检索/查找/搜寻」这类同义改写，而模拟器只做字面关键词匹配。
- **真实模型下 B 和 C 的成功率没有有意义的差距**：B 35/36、C 36/36，一次通过率都是 33/36；
  差 1 个 episode，在 n=36 下不能算差异。C 只在「一次成功的 token 成本」上更高
  （B 1098.5 vs C 1249.4，约 **+14%**），因为它每轮都把更长的描述送给模型。
- **模拟器仍有用，但只用于离线回归与产生假设**；它不能预测真实 LLM 的成功率。
  真实模型复核是这个项目最重要的工程决定，也是上面这张表存在的原因。

> 边界：12 个手写任务、6 个 stub 工具、单 Agent；真实模型只测了 1 个模型、3 次重复。
> 真实模型 harness 要求完成任务规定的工具序列，可能低估「先读文档再发送」这类合理的额外步骤
> （B 的 t09 就出现了这种情况）。详细限制见 [llm/README.md](llm/README.md) 与 [DESIGN.md](DESIGN.md)。

---

## 它做什么

Agent 的失败很少是「模型不聪明」，而是**流程设计有漏洞**：工具没提供、描述没写清、
参数没默认值、Agent 循环不收敛。但往往只知道「失败了」，不知道是哪一步、因为什么。

AgentTrace 做三件事：

1. **归因到步** —— 把一条失败轨迹拆成根因与症状，定位到最早那个未被自愈的失败
2. **量化描述质量** —— 同一套工具、同一批任务，只改描述写法，对照成功率、工具选择与 token 成本
3. **验证指标本身** —— 内置评测框架自校验；并用真实模型对照模拟器，暴露模拟器何时会给出误导性结论

---

## 快速开始

需要 JDK 17 或更高版本。

```bash
git clone https://github.com/WXY-294/agenttrace.git
cd agenttrace
```

Windows 用 `build.bat`，macOS / Linux 用：

```bash
chmod +x build.sh && ./build.sh
```

构建脚本会编译、打包、运行 49 项 Java 自测，并在真实语料上执行评测框架自校验（12/12）。

```bash
# 工具描述方案对照（确定性模拟器）
java -jar build/agenttrace.jar ab --tools ./corpus/tools.tsv --tasks ./corpus/tasks.tsv

# 看单个任务的完整轨迹与根因归因
java -jar build/agenttrace.jar trace --tools ./corpus/tools.tsv --tasks ./corpus/tasks.tsv --task t07

# 评测框架自校验
java -jar build/agenttrace.jar harness --tools ./corpus/tools.tsv --tasks ./corpus/tasks.tsv
```

### 真实模型复核

需要 Python 3.10+，只使用标准库，不需要安装依赖；需要一个支持工具调用的 OpenAI 兼容端点和 API key。
默认模型是 `deepseek-flash`。

```bash
export DEEPSEEK_API_KEY=sk-...
python llm/run_ab.py --schemes A,B,C --repeats 3
# 或者：python llm/run_ab.py --key-file /path/to/key.txt --repeats 3
```

结果会写入 `llm/results/`：逐 episode 的完整消息轨迹、指标汇总 JSON 和 Markdown。
本仓库已提交上述实验的原始结果：[`llm/results/deepseek-flash-20261223.jsonl`](llm/results/deepseek-flash-20261223.jsonl)
与 [汇总](llm/results/deepseek-flash-20261223.summary.md)。

Python harness 的 11 项离线测试（不调用付费 API）：

```bash
python -m unittest llm.test_run_ab -v
```

---

## 实现要点

| 部分 | 做法 |
|---|---|
| 轨迹模型 | `Task` → 若干 `Step` → `Trace`，失败步骤记录局部失败模式 |
| 根因归因 | 最早的「之后没有成功步骤」的失败 = 根因；其余失败是症状；失败被自愈后不污染后续统计 |
| 失败模式 | 模拟器可产生：`TOOL_UNAVAILABLE`、`TOOL_MISSELECTED`、`ARGUMENT_MISSING`、`ARGUMENT_INVALID`、`LOOP`、`EARLY_STOP`、`CONTEXT_LOST`；`OBSERVATION_IGNORED` 与 `UNKNOWN` 是给外部轨迹回放/人工标注预留的。真实模型 harness 使用同一组工具调用失败语义 |
| 指标 | 成功率、工具选择准确率、参数准确率、步数、token、根因分布、症状/根因比 |
| 评测框架自校验 | 空工具表 → 成功率为 0；完整描述 → 成功率为 1；三种策略必须不同；数据错配必须抛异常；语料期望值必须在任务描述里有出处 |
| 真实模型 harness | 同一份 TSV 语料；真实 tool calling；stub 工具执行；实际 API token；用与模拟器相同的核心口径；见 [llm/README.md](llm/README.md) |

设计取舍、失败模式定义和模拟器的边界见 [DESIGN.md](DESIGN.md)。

---

## 项目结构

```text
agenttrace/
├── corpus/                    tools.tsv（3 套描述） / tasks.tsv（12 个任务）
├── src/main/java/io/github/agenttrace/
│   ├── core/                   Trace、Step、Task、ToolSpec、SimulatorAgent
│   ├── diag/                   FailureClassifier（根因归因）
│   ├── eval/                   指标、评测器、对照实验、harness 自校验
│   ├── io/ render/ cli/        TSV、CJK 对齐、HTML 报告、命令行
├── src/test/java/              SelfTest（49 项）
├── llm/                        run_ab.py（真实模型）、test_run_ab.py（11 项）、results/
├── docs/                       demo.png / report.html
├── build.sh / build.bat
└── DESIGN.md
```

---

## 下一步

- **真实工具后端**：把 stub 换成真实搜索/数据库/发信 API，验证工具调用在端到端环境里的行为
- **更大的任务集**：扩展到多 Agent、长流程和公开的 agent benchmark
- **模型对照**：至少再测一个模型，报告不同模型下描述敏感性的差异
- **描述自动优化**：把对照实验反过来，用搜索自动生成更好的工具描述

相关项目：[DocLens](https://github.com/WXY-294/doclens) · [MemoryLayer](https://github.com/WXY-294/memorylayer) · [ServeBench](https://github.com/WXY-294/servebench)

## License 与联系

MIT · 联系：[2949719173@qq.com](mailto:2949719173@qq.com)
