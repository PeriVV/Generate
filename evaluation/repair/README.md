# 特定错误修复评测

该评测用于为一类已知错误建立可重复验收的修复机制。入口 `TargetedRepairCatalog` 调用插件生成后处理和反射预检使用的同一组确定性修复器；当前不评测大模型。

## 运行

使用完整 JDK 17 运行 Gradle：

```bash
./gradlew repairEval --offline
./gradlew repairEval -PrepairEvalFamily=MOCKITO_MATCHER_ARGUMENTS -PrepairEvalRounds=3 --offline
./gradlew repairEval -PrepairEvalCorpus=/absolute/path/to/manifest.json --offline
```

默认每例重复 3 轮，可设置 1–10 轮。`--offline` 要求开发依赖已在 Gradle 缓存中。IntelliJ 测试工作进程可能只带 JRE，评测使用 Gradle 所在 JDK 的 `javac`；也可用 `-PunitmindTestCompilerHome=/path/to/jdk17` 指定。评测不会请求模型或联网拉取业务项目。外部语料的 Java 源码会作为测试在本机运行，应只使用可信的评测语料。

## 初始语料

| 修复器 | 错误正例 | 原本正确的阴性对照 |
|---|---|---|
| `MOCKITO_ANNOTATION_IMPORT` | `@Mock`、`@Captor`、`@InjectMocks` 缺 import | 已 import、全限定注解、自定义同名注解 |
| `MOCKITO_MATCHER_ARGUMENTS` | when、verify、doReturn 中 matcher 与普通参数混用 | 全 matcher、全普通参数、自定义同名方法 |
| `REFLECTION_ASSERT_THROWS_WRAPS_CAUSE` | 对 `Method.invoke` 直接断言目标异常，覆盖变量更名和代码块 lambda | 正确断言包装异常、直接调用、自定义非反射 invoke |

总计 18 个手工固定回归样本：9 个正例、9 个阴性对照。每个样本另有一个应始终通过的 `regressionAnchor` 测试。语料用于复现明确错误和边界，不能作为独立业务项目留出集。

## 验收流程

1. 从冻结源码编译、执行基线。正例必须实际失败且包含预期诊断；对照必须原本通过。
2. 每轮从原始源码独立调用修复器，保存生成源码、编译日志、JUnit XML 和进程日志。
3. 正例要求识别到对应规则，所有测试编译、执行通过，测试清单和断言契约保留。除明确的反射解包外，对断言、verify、assume 和目标 invoke 的 AST 签名进行保护。该保护是本语料的自动检查，不是任意源码等价性的形式化证明。
4. 对照要求逐字保留且仍通过。原有通过的测试丢失、跳过或失败，或断言/清单改变，记为回归。修复后的目标测试仍失败时记录修复失败，不把它重复计算成已有通过测试的回归。
5. 任一错误、误改、回归或基础设施中断均使任务失败。每例必须每轮通过才计为成功；重复次数不增加独立样本量。

结果位于 `build/reports/unitmind-repair-eval/latest.md` 和 `latest.json`；每次独立 `run-*` 目录保留过程证据。中断后的报告标记 `INCOMPLETE`，不会沿用上次成功结论。报告保存语料和修复器指纹、依赖版本、JDK、每条 JUnit 结果、独立样本数量及 Wilson 95% 区间。

现有 Windows 兼容性工作流已加入 `repairEval`，未通过会阻止后续安装包验收，并在失败时归档专项证据；本次只完成本机 macOS 验证，尚未运行该远端工作流。

三例全成功时单类成功率区间仍约为 43.9%–100%，不能据此声称未知业务项目具有“高可靠性”。后续应加入经过脱敏、人工确认来源的真实错误、独立留出项目及更多阴性对照，并在固定版本和环境下重复验收。

## 扩展

`manifest.json` 使用 `schemaVersion: 1`，包含 `datasetVersion` 及 `cases`。每例字段如下：

```json
{
  "id": "unique-case-id",
  "family": "MOCKITO_MATCHER_ARGUMENTS",
  "expectation": "REPAIR",
  "source": "cases/unique-case-id/FixtureTest.java",
  "baselineEvidence": "InvalidUseOfMatchersException",
  "sourceKind": "HAND_AUTHORED_REGRESSION"
}
```

`id` 只能包含小写字母、数字和短横线且必须唯一。`expectation` 为 `REPAIR` 或 `PRESERVE`，`source` 必须在 manifest 所在目录下。源码定义默认包下的 `FixtureTest`，使用 JUnit 5 `@Test`，依赖限于 JDK 与评测固定的 JUnit/Mockito 库。当前清单检查不支持参数化或动态测试。`sourceKind` 应如实记录样本来源；修改语料时更新 `datasetVersion`。

每个被选错误类别必须包含正例和对照。新增错误类型应同时扩展修复器、`supportedRules()`、正例与对照，不能仅增加分类名称或失败描述。
