# UnitMind 1.0.81 生成与验证记录

2026 年 12 月 12 日在 macOS 上使用 JDK 17、Gradle 8.1.1 和本地 IDEA Community 2022.2.5 依赖。对照版本为本轮修改前的根项目 1.0.80 工作树。模型异常和空响应由受控客户端复现，Java 编译、JUnit 执行和 JaCoCo 计数使用真实工具。

## 生成的测试能验证什么

| 样例 | 原有表现 | 本次验证 |
| --- | --- | --- |
| 字符串短路判断 `Range.choose` | 1 个用例通过，覆盖 2/3 行、3/6 分支 | 5 个用例全部通过，覆盖 3/3 行、6/6 分支。检查了三个返回值的断言 |
| 先对 `null` 返回，再对空白字符串抛异常 | 异常场景可能使用普通非空字符串 | 同时满足提前返回和异常条件，生成的 `assertThrows` 实际通过 |
| 常量在左的 `5L >= (n)` | 通用边界输入有时在错误一侧 | 按方向选择 4、5、6，编译并运行生成的用例 |
| `return this.records.findById(id)` | 未识别显式字段委托 | 分别让 Mock 返回有值和空值，检查对象身份和空值结果 |
| 两个可达缺口，模型连续返回空方法列表，上限 5 轮 | 同样的输入重复请求 5 次 | 每个主缺口请求一次，共 2 次，保留原代码与覆盖结果 |

字符串回归样例可在 [RuleGeneratedCoverageClosureTest](../src/test/java/com/casc/unittestagent/coverage/RuleGeneratedCoverageClosureTest.java) 中复现。普通值仍会随机生成。单个样例的覆盖率变化不能推算到整个项目。

对于 `Optional`，规则要求返回语句、接收者和可用的 Mock 一致。仅位于 Lambda 或条件分支中的调用、需要执行生产代码辅助方法才能构造的入参，不会直接推导为透传契约。缺少可用 Mock 时，生成器给出准备提示，此类场景需要补充装配。对无法仅凭实参数量区分的重载，静态分析不再任取一份方法体当作调用依据。

## 开源项目首轮生成

[规则生成评测](../src/test/java/com/casc/unittestagent/coverage/OpenSourceRuleGenerationPipelineTest.java)在每个已准备的仓库中选择一个目标方法，按插件默认策略填充测试数据、规划场景、选择 Mock，再编译和执行。未调用模型，也没有自动修复或移除失败用例。评测将「能编译且 JUnit 找到测试」和「找到的测试全部通过」分开统计。

| 运行 | 编译且 JUnit 发现 | 全部用例通过的目标 | 已通过 / 已发现用例 |
| --- | ---: | ---: | ---: |
| [1.0.80 工作树对照](../build/dec12-bench/matched-before/build/reports/unitmind/oss-rule-pipeline.md) | 12/13 | 6/13 | 32/41 |
| [1.0.81 同环境对照](../build/dec12-bench/matched-after/build/reports/unitmind/oss-rule-pipeline.md) | 13/13 | 7/13 | 34/44 |
| [1.0.81 打包验证](../build/dec12-bench/default-run-1.md) | 13/13 | 7/13 | 33/44 |
| [1.0.81 常规回归](../build/dec12-bench/default-run-2.md) | 13/13 | 7/13 | 32/44 |

前两行使用同一份评测代码和依赖。独立运行时，受限环境曾导致 Mockito 无法自动加载代理。表中对照在两版 JVM 启动时都预加载了插件自带的 Byte Buddy，另两行由 Gradle 运行。旧版编译失败的目标没有计入用例分母。普通输入随机生成，例如字符是否属于十六进制字符会影响 Commons Codec 的结果。每个项目只选一个方法，这些数字不能代表项目的整体通过率，也无法据此认定用例通过率提升。

Spring PetClinic 的 `PetValidator.validate(Object, Errors)` 暴露了预填构造表达式绕过项目类路径检查的问题。新版本会复核构造方式，并利用方法开头的直接类型转换为 `Object` 参数选择可构造的数据。该样例生成的测试编译并通过，覆盖 11 行中的 9 行。

剩余失败包括 Guava 的负数重复次数、Joda-Time 未触发的乘法溢出、HikariCP 的非法隔离级别，以及 Jackson 和 MyBatis 缺少有效的分词器或构造参数。逐项诊断见本地运行生成的[首轮报告](../build/reports/unitmind/oss-rule-pipeline.md)。另一个[覆盖率矩阵](../build/reports/unitmind/oss-coverage-matrix.md)使用预先准备的候选测试，只验证覆盖率测量和候选比较。

## 批量分析

收集目标时只解析声明并检查方法范围，扫描每个方法时都响应取消。工作任务仍读取当前文件，用完整类名和擦除后的参数签名精确匹配，只为目标方法构造完整分析结果。没有跨任务共享可变的语法树或方法模型。类级分析仍一次构造所有合格方法，并复用同一份源码指纹。

[本地基准程序](../evaluation/performance/BatchAnalysisBenchmark.java) 在同一构建中交替运行两种路径。每个方法任务都重新解析源码，分别比较整类分析后筛选和直接精确分析。每组预热两轮，再测量七轮，取中位数。逐方法核对标识、名称位置、源码指纹、方法正文、分支条件、调用表达式和依赖名称。

| 样例 | 目标方法 | 每个任务分析整类 | 只分析目标方法 | 耗时降幅 | 当前线程累计分配量 |
| --- | ---: | ---: | ---: | ---: | ---: |
| Apache Commons Lang 3.14.0 的 `Fraction` | 22 | 589.2 ms | 165.0 ms | 72.0% | 688.6 → 189.3 MiB |
| 合成样例 `Billing` | 60 | 703.4 ms | 137.4 ms | 80.5% | 725.7 → 186.7 MiB |

计时只覆盖一批任务的 JavaParser 静态分析和结果核对，不含模型请求、编译、测试运行或 IDE 界面。分配量表示执行线程在整批任务期间累计分配的字节数，无法据此推算峰值内存。数值会随机器和并发负载变化。

在项目根目录使用 JDK 17 和默认构建目录运行以下命令。若改过构建目录，请同步替换类路径。

```bash
./gradlew --offline prepareSandbox
java -Xms256m -Xmx512m -cp "build/idea-sandbox/plugins/UnitMind/lib/*" evaluation/performance/BatchAnalysisBenchmark.java
```

## 补测与执行

- 方法与类补测都要求保留已有测试、完整运行成功，测量范围及分母相同，且行或分支覆盖有净增益。新增未覆盖行或某行未覆盖分支数上升都会拒绝候选。JaCoCo 逐行计数无法识别同一行内数量相等的分支互换。
- 已明确返回空列表的主缺口在当前类级候选不变时不再重复请求。接纳新候选后重新评估缺口。任务预算耗尽和认证终止单独报告。可选的缺陷归因被中断时，保留触发归因的失败用例和诊断。
- JUnit 子进程同时遵守本次运行超时、工作流总时限和 IDE 取消。标准输入关闭后，等待输入的代码可读到 EOF。超时进程遗留的不完整 XML 只用于排查。若系统禁止枚举后代进程，清理逻辑只能保证处理直接启动的进程。

## 回归与离线复现

常规回归共 169 个测试类，1,283 个用例全部通过，其中 27 个为本次新增。JUnit 报告中没有失败、错误或跳过。开源首轮生成评测要求目标能编译并被 JUnit 发现，生成用例的运行结果另见上表。

三组测试使用独立的 Gradle 构建目录和 IDE 沙箱。[第一组](../build/dec12-1/reports/tests/test/index.html)执行 394 个用例，[第二组](../build/dec12-2/reports/tests/test/index.html)执行 443 个，[第三组](../build/dec12-3/reports/tests/test/index.html)执行 446 个。按源码清单核对后，常规测试类没有重复或遗漏。三组的生产和测试字节码均与打包构建一致。解压后逐一比对了安装包中的 555 个插件类，插件 ID 为 `com.casc.unittestagent`，版本为 `1.0.81`。

另行运行了[定向修复专项](../build/dec12-release/reports/unitmind-repair-eval/latest.md)，每个样例执行一轮。Mockito 注解导入、参数匹配器和反射调用异常包装三类问题各有 3 个错误样例和 3 个正确对照。9 个错误样例全部修复，9 个正确对照均保留原代码，没有发现断言被破坏或已通过的测试回退。

以下命令在默认构建目录下运行同一批常规测试和专项评测。重新打包时 ZIP 的时间戳等元数据可能变化。

```bash
export UNITMIND_REAL_API_TEST=false
./gradlew --offline test buildPlugin
./gradlew --offline -PrepairEvalRounds=1 repairEval
```

这些命令需要提前缓存构建依赖和准备[开源评测项目](../evaluation/opensource/README.md)。本文链接到 `build/` 的报告是本机本次运行记录，清理构建目录后会移除。常规回归与定向修复专项分别统计。本次没有运行付费模型评测、扩展开源扫描或真实项目批量专项，也没有验证 Windows 原生环境或全部兼容 IDE 的交互操作。

本次[安装包](../build/distributions/UnitMind-1.0.81.zip)的 SHA-256 校验值为 `9226492db29c511f030f1c8a3084ef1346ffc322f05abc9a989283f789ef0b36`。
