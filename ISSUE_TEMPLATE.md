# 提问与反馈

欢迎提问！尤其是这两类：

- **Agent 排查上的真实问题**：你在实际项目里遇到过的失败，AgentTrace 的失败模式分类能覆盖吗？
- **设计上的质疑**：为什么用模拟器而不用真实模型？（理由在 [DESIGN.md](DESIGN.md) 第 3 节，但很可能有更好的答案）

## 提问时附上信息

排查问题时请附上：

```bash
java -version
java -jar build/agenttrace.jar harness --tools ./corpus/tools.tsv --tasks ./corpus/tasks.tsv
java -jar build/agenttrace.jar ab --tools ./corpus/tools.tsv --tasks ./corpus/tasks.tsv
java -jar build/agenttrace.jar trace --tools ./corpus/tools.tsv --tasks ./corpus/tasks.tsv --task <任务id>
```

`trace` 的输出会列出每一步的思考、调用、观察与失败模式，对定位问题帮助最大。

## 反馈 Bug

请附上：

1. 复现命令
2. 实际输出与期望输出
3. 语料规模（任务数、工具数、描述方案数）
4. JDK 版本

## 功能建议

描述你希望解决的问题比描述你希望的解决方案更有帮助。比如「我的 Agent 经常在两个功能重叠的工具之间选错」比「请加个工具选择算法」能提供更多信息。
