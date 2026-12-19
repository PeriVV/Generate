# 第二轮设计与架构审计（1.0.44）

本轮检查验证策略的职责边界、运行证据的真实性、后台任务的数据所有权，以及独立回归与覆盖率测量的一致性。修复使用通用测试结构和真实 JVM 复现，不包含内网业务代码，不调用真实模型服务。

## 发现与修复

| 设计问题 | 统一约束与修复 | 回归证据 |
| --- | --- | --- |
| 运行通过判断散落在服务、筛选与写入层；证据不足时伪造 exitCode=1，混淆进程故障与验证失败 | `TestExecutionSummary.isSuccessful` 保留原始进程/汇总结果；`isFullySuccessful` 核对每条执行记录、数量、跳过及独立证据失败。`JUnitExecutionEvidence` 统一验证声明与执行记录，写入层不再依赖筛选算法。正常执行、修复、覆盖率检查点及最终提交均使用完整证据。修复候选证据不足时保留原失败版本并停止，不进入下一轮盲修 | `JUnitExecutionEvidenceTest`、`RuntimeWriteGateIntegrationTest`（含真实修复成功但记录丢失时的回滚）、`CoverageCandidatePolicyTest`、`TestFileWriterGateTest` |
| 独立回归与代理运行只比较 found 总数，同样数量可能来自不同的参数化调用 | 比较真实 JUnit ID 的多重集合，保留重复执行次数，允许顺序变化。筛选或最终文件测量发现清单不一致即阻止交付，不通过删除更多测试来掩盖该差异 | `RunnableTestSelectorTest`，`RunnableTestSelectionIntegrationTest.testFinalMeasurementRejectsSameTotalWithDifferentParameterizedInvocations` 使用真实 JVM，使两个测试方法的参数数量在 2+1 与 1+2 之间变化，两次退出码均为 0，门禁仍拒绝 |
| 部分 XML 无法解析时只记日志，其他报告可能伪装为完整通过 | 读取失败显式污染本轮证据；汇总必须与 testcase 逐条对应。证据缺失不能触发业务 Oracle 修复 | `JacocoReportIntegrityTest`：混合完整/损坏报告，及汇总声称 2 条但只有 1 条 testcase |
| 覆盖率后台任务直接修改 UI 持有的 GenerationResult；过期回调检查无法撤销已经发生的共享状态写入 | 覆盖率、证据续修改为任务独有结果；复制可编辑场景与 Mock 策略，保留筛选约束和续修计数。取消、编辑或切换上下文撤销任务所有权，任务开始、取消供应器及 UI 回调共同核对所有权，跨线程令牌可见。指示器绑定与撤销统一在 EDT，启动前停止同样有效 | `TestCodeStateTest`：后台副本改变输入、状态、排除意图均不影响当前结果；指示器尚未分配时编辑、停止均能撤销任务；迟到任务不能覆盖新任务的取消句柄。既有筛选/编辑器/写入状态回归继续执行 |
| JaCoCo 有执行数据不等于数据对应当前分析的 class；字节码发生变化可能得到错误的 0% | 分析所选业务类前核对 JaCoCo class ID 匹配标记；版本不一致时测量不可用，保留真实运行摘要 | `CoverageMeasurementIntegrityTest.testChangedBytecodeAfterExecutionCannotProduceCoverageForAnotherVersion`：测试执行旧 class 后替换磁盘 class，再分析时拒绝两版混用 |

## 架构边界

- `validation/JUnitTestInventory` 只负责 AST 测试清单与 JUnit 身份绑定；筛选算法继续负责移除范围、隔离运行及终止策略。
- `model/TestExecutionSummary` 区分原始结果与证据完整性；`validation/JUnitExecutionEvidence` 负责跨阶段清单一致性，保留原始退出码用于诊断。
- 覆盖率不足与运行失败继续独立；缺少代理时不捏造覆盖率，也不抹掉已取得的独立运行证明。
- 最终写入仍以精确合并文本、源码与目标文件快照、累计排除约束和完整运行证明为准。取消或编辑后的旧任务没有权利替换当前结果。
- 测试声明识别范围沿用受支持的标准 JUnit 注解。JUnit ID 与次数一致并不证明随机输入值、外部系统或业务 Oracle 的正确性；不将其描述为全项目、全场景正确性证明。
- 本轮审计没有向业务项目写入测试，也没有重新声称其覆盖率为 100%。本机真实 IDE 日志最后加载的是 1.0.42；本轮测试日志属于隔离测试 IDE，发行包需安装并重启后才在真实 IDE 生效。

## 生成质量与回归测试的区别

本轮规则初稿扫描实际执行 14 个仓库的 129 个目标：全部完成编译并进入运行，77 个目标的全部生成测试通过，52 个目标仍有生成测试运行失败。典型情况包括参数间约束、构造后对象状态和异常预期。扫描仅用于暴露质量问题，不启用真实模型服务，也不等同于最终筛选、修复和写入流程。

因此，插件回归测试通过不能解读成“所有生成初稿都可运行”，这些失败初稿不能视为通过门禁的可交付结果。扫描明细保存在 `build/reports/unitmind/oss-rule-sweep.md`；本轮未通过改断言或逐业务类硬编码来制造扫描全绿。

## 验证记录

首批定向回归 60 项通过；完整回归检查点 597 项通过，失败/错误/跳过均为 0。报告完整性及真实跨阶段参数化调用回归已纳入该全量检查点。随后对取消注册、证据失败诊断归并及修复候选回滚收尾修改做最终定向回归。两个检查点分开记录，不能把计数相加当作独立用例总数。最终结果和发行包指纹记录于 `build/reports/verification-1.0.44/summary.json`。

最终源码定向回归：97 项通过，失败/错误/跳过均为 0，随后成功执行 `buildPlugin`。首次收尾复核的一条旧中文文案断言已改为结构化诊断与缺失方法名断言，并重跑同一组 97 项。

发行包：`build/distributions/UnitMind-1.0.44.zip`（23,893,893 字节）。SHA-256：`f9e1ecaf4a262a2b2fad15debe268fd1b97062343a93d719767dc62c33598184`。已检查包内插件版本、验证模块、任务绑定方法与引擎版本；没有额外携带 Kotlin stdlib。
