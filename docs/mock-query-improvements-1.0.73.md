# UnitMind 1.0.73：Mock 装配、查询与状态断言优化

本轮已实施并验证 Mock 装配与无用 stub 清理、真实查询条件执行、状态观察和按类交付的改进。最终组合交付 **42 个目标、11 个测试文件、180 次原生执行，失败/错误/跳过均为 0**；6 个预设行为错误均被断言或 Mockito 验证检出。原项目未改动，插件包已构建，未安装或发布。

这里的 42 是多轮迭代中通过的新候选组合交付数，**不是一次全新生成的成功率**。两个 45 方法的独立全新生成轮次分别通过 41 项和 38 项，说明模型输出仍存在波动；我们保留真实失败，继续定向修复，而没有修改断言或剔除失败后宣称全量成功。

**实施内容与依据。**

- 保存装配：识别忽略 save 返回对象的路径，区分传入实体、返回实体和原位回填；提示在回填前记录不可变字段快照，避免对已被 Answer 修改的 Captor 引用断言旧值。
- 无用 stub：按当前 Mockito 报错的类、方法、源码行，一次处理多个失败测试中可证明的简单 stub。只删除安全表达式，支持已确认的 JDK List 工厂和 TempDir 字面子路径；不删任意工厂/副作用表达式、Spy 或调用真实方法的 Mock。最多 6 次有界自动清理，不占用模型修复轮次；每次编译并运行完整类，保留全部断言、测试集合和已通过的逐次调用，发生回归则回滚，不能把测试清空。
- 严格检查：新生成代码中已识别的 lenient 配置恢复严格检查，保留 stub 值和原断言；修复不能新增 lenient。原始基线中既有的配置在修复路径保留。界面区分模型修复与自动清理，避免把清理后通过显示为首次通过。
- 查询行为：新增独立的查询谓词场景，修复它被普通正常场景去重丢弃的问题。要求捕获并执行真实 Specification，核验字段、运算和值；对确认的 JPA Root.get(String)/Path<T> stub 添加编译期类型实参，保持实际调用不变，避免添加源码没有的 as 转换。
- 状态与路径：为循环处理、父子数据列表、ZIP 路径前缀、文件删除/目录创建前提和外层异常包装提供源码事实。状态检查读取实际受影响对象，避免共享一个可变子列表后猜测保存次数；生命周期反射 helper 仅在目标类、目标方法和接收者均可确认时关联实际状态，并排除 Act 前快照和未执行回调。
- 类交付：本轮真实发现 JPA Path 与 java.nio.file.Path 的显式 import 冲突会阻断整个服务类交付。现在仅在新候选内限定已知冲突类型；局部遮蔽无法安全判断时保留阻断。已有用户文件的 import 冲突门禁继续保留，组合后的完整文件重新编译、运行。

核心实现：[无用 stub 清理](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/coverage/UnusedStubCleanup.java)、[行为与装配事实](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/coverage/BehaviorObservationAnalyzer.java)、[Criteria 泛型处理](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/generator/JpaCriteriaGenericNormalizer.java)、[新候选 import 限定](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/service/batch/FreshCandidateImportQualifier.java)。

**真实项目迭代记录。** 项目为 `/Users/wangleping/Desktop/c3i_project_backend` 的 data-visual-service，真实模型配置为 DeepSeek / deepseek-flash，温度 0.1。并发仍为 2，编译/运行模型修复预算仍为 2；覆盖率按行 90%、分支 80% 测量，自动补测保持关闭。

| 轮次 | 真实全新生成目标 | 完整运行通过 | 逻辑模型调用 | 说明 |
|---|---:|---:|---:|---|
| 1.0.72 同组基线 | 45 | 37 | 57 | 本任务前的独立评估 |
| 第一轮改进 | 45 | 41 | 49 | 创建、导入/导出恢复；发现查询场景被去重 |
| 第二轮改进 | 45 | 38 | 58 | 上传恢复；实际执行查询后暴露泛型 stub，删除/归档新生成断言仍有错误 |
| 第三轮定向 | 4 | 3 | 6 | 查询、删除通过，导出可运行但覆盖不足；导入仍有外层消息与无用 stub 问题；按类合并暴露 Path 冲突 |
| 第四轮定向 | 1 | 1 | 1 | 导入恢复；2 次自动清理，0 次模型修复 |

本任务合计 **95 次初始全新生成、114 次逻辑模型调用**。前两轮各有一次模型响应协议错误，均涉及未给独立契约却返回 SUSPECTED_SUT_BUG，不能解释为余额或鉴权错误。逻辑调用来自客户端遥测，不单独计量内部 HTTP 重试。

模型未读取原有测试：各轮初始已有代码、项目测试示例、初始化示例和测试源码根均为 0，初始请求逐条审计通过，未回放候选。后续组合回归复用的是**本次任务中已新生成并通过验证的候选**；这些测试未作为后续初始生成的上下文。最终组合保留第二轮的 38 项、第三轮的 3 项和第四轮的 1 项。三个未通过目标保留诊断，未加入通过交付。

**最终实际效果。**

| 目标 | 结果 | 方法行/分支覆盖率 |
|---|---|---|
| DisplayConfigServiceImpl.create | 运行通过 | 100% / 不适用 |
| ProjectServiceImpl.createProject | 运行通过 | 100% / 100% |
| ProjectServiceImpl.uploadCover | 运行通过 | 93.10% / 90.91% |
| ProjectServiceImpl.getProjectPageList | 真实执行查询谓词，运行通过 | 100% / 92.31% |
| DisplayConfigServiceImpl.delete | 运行通过，核验父子记录状态 | 100% / 100% |
| ProjectServiceImpl.exportProject | 运行通过，分支覆盖不足 | 100% / 78.57% |
| ProjectServiceImpl.importProject | 运行通过 | 96.30% / 95% |

最终 45 目标清单中，42 项有可运行交付，40 项达到方法覆盖目标，2 项覆盖不足（exportProject、SystemConfigCache.loadConfig），3 项待审阅。五个选定完整类的 36 个可采集目标均有可运行测试。以下是独立 Maven + JaCoCo 对最终组合文件测得的**整类**覆盖率，包含私有辅助方法、构造器和 lambda 等可执行代码：

| 选定完整类 | 可运行目标 | 类行覆盖率 | 类分支覆盖率 |
|---|---:|---:|---:|
| DisplayConfigServiceImpl | 5/5 | 84.69% | 58.06% |
| PageTemplateServiceImpl | 4/4 | 86.36% | 71.43% |
| ProjectServiceImpl | 15/15 | 97.83% | 90.85% |
| SystemConfigCache | 9/9 | 92.86% | 不适用 |
| XmlConfigLoader | 3/3 | 100.00% | 100.00% |

相对于 1.0.72 同组基线，项目服务类行/分支覆盖率从 40.07%/35.92% 升至 97.83%/90.85%；显示配置类从 51.53%/29.03% 升至 84.69%/58.06%。这是最终新测试组合的实际效果；多轮模型输出不同，不能将每一点增益都归因为单独某个代码修改。

显示配置和页面模板仍有整类分支缺口，不能因为目标方法全部可运行就宣称完整业务覆盖。私有辅助方法不单独作为生成目标，应通过公开入口按需补测。本轮不是整个模块或全项目的生成/覆盖评估，也没有沿用此前 315 方法评估的覆盖数字。

**定向错误检出。** 每项均先运行同一交付类的未改动对照，再在单独目录编译单一生产行为变更并覆盖 classpath；6 个对照全部通过。枚举始终返回 null、默认删除标志设错、更新时间不刷新、阶段计数固定为 0、宽度误取高度、过滤字段 deleted 误取 enabled，6 项均触发 AssertionError 类断言/验证失败。最后一项包含 Mockito WantedButNotInvoked 验证失败，并伴随其他严格 stub 失败，不能仅归功于运行时异常。异常类别通过实际类继承关系确认，未按名称猜测。

这只证明 6 个预设错误，**不是通用变异分数或独立业务正确性证明**。静态质量提示为 174 个行为检查、1 个弱检查、5 个待确认检查，也不能替代运行、覆盖率与人工审阅。先前生命周期 helper 的状态关联误报已有改善。

**保留的问题。** CryptoController.getPublicKey 和 DebugController.getPublicKeyRaw 的源码实际选中 success(String message)，测试却期望 data 中有公钥，需要接口契约确认；RealtimeParamWebSocketHandler.broadcastRawJson 的手写会话场景仍存在注册/scope 协议不一致。它们没有被自动改断言或吞异常来获得通过，也不直接定性为已确认生产缺陷。

**最终验证与交付。** 最终源码完整插件回归 **1121 项，0 失败/错误/跳过**，并构建安装包。专项 108 项与完整回归有重叠，不相加。完整集首跑发现一处旧界面标题断言未同步；仅更新该测试期望，生产实现未变化，随后重新执行完整集与打包。模型阶段与最终回归阶段的输入快照均保留。实际 JPA/Mockito 探针确认原泛型编译失败可复现、补充类型实参后编译运行通过；先前通过候选在该规范化下保持不变。归档探针验证实际路径筛选与保存状态，探针不计入模型生成测试数量。

原项目 **5,829 个文件无修改、新增或删除**；最终冻结的 **457 个插件源码/配置输入**未变化，模型副本 **412 个 Java 输入**未变。各轮凭据字面量扫描为 0，凭据进程均退出。测试只在副本运行；生成测试 JVM 禁止直接 TCP 和凭据读取。原生 Maven 在 JDK23 上编译 Java21 目标，未做原生 JDK21 验收，未验证真实数据库、WebSocket 服务器或线上集成。

- [插件安装包](/Users/wangleping/Desktop/calt/Generate/build/distributions/UnitMind-1.0.73.zip)，SHA-256：`e833ed13a032f696ce2e9be05721a0e88c3eab00cbdd6569c7b4601b47931dea`。
- [最终已验证的新测试 ZIP](/Users/wangleping/Desktop/calt/Generate/build/reports/mock-query-improvements-1.0.73-2026-11-09-round4/verified-generated-tests.zip)，SHA-256：`65f422a64465b86f7645615f55b772b4f8b2ea9b09bf1d29e2985b9e048c726b`。包含 11 个 Java 文件和 manifest，仍需审阅，含 2 个覆盖不足目标。
- [组合方法清单与来源](/Users/wangleping/Desktop/calt/Generate/build/reports/mock-query-improvements-1.0.73-2026-11-09-round4/summary.json)、[类覆盖率](/Users/wangleping/Desktop/calt/Generate/build/reports/mock-query-improvements-1.0.73-2026-11-09-round4/class-metrics.json)、[六项错误与对照结果](/Users/wangleping/Desktop/calt/Generate/build/reports/mock-query-improvements-1.0.73-2026-11-09-round4/fault-probe-results.json)、[原项目与导出完整性核验](/Users/wangleping/Desktop/calt/Generate/build/reports/mock-query-improvements-1.0.73-2026-11-09-round4/final-verification.json)。
- 两轮完整生成证据：[第一轮](/Users/wangleping/Desktop/calt/Generate/build/reports/mock-query-improvements-1.0.73-2026-11-09-round1/comparison.json)、[第二轮](/Users/wangleping/Desktop/calt/Generate/build/reports/mock-query-improvements-1.0.73-2026-11-09-round2/comparison.json)；[第三轮及合并阻断记录](/Users/wangleping/Desktop/calt/Generate/build/reports/mock-query-improvements-1.0.73-2026-11-09-round3/native-progress-before-import-fix.json)。
