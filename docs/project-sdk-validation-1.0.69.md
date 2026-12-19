# UnitMind 1.0.69：真实项目生成、断言与交付验证

本轮针对用户新指定的 `/Users/wangleping/Desktop/c3i_project_backend`，与此前项目分开验证。原目录仅读取；编译、测试和交付在 `/private/tmp/unitmind-civil-project-bk39fe4l` 副本完成。范围为 common 模块的 6 个通用工具/快照注册类、8 个方法。

## 发现并修复的问题

1. **编译器与项目 JDK 不一致。** 旧 `CompilerManager` 自行选择构建 SDK，实际拒绝了所选 JDK 23 支持的 `-proc:full`，尚未调用模型便阻塞。候选编译现在直接使用模块 JDK 的 `javac`，沿用真实依赖、注解处理器与模块参数，并校验被测类和测试类的新字节码。保留逐条诊断、错误归因和独立生产源码基线。
2. **被测类的公开 API 快照不完整。** 旧快照只收集目标方法可达的成员，漏掉未被它直接调用的初始化、查询方法，模型因而编造 `peers()`、`onSnapshot()`。现在在原有预算内补充本类及可供同包测试使用的继承 API，保留真实签名、可见性和源码；不把 `Object` 方法当作状态观察入口。
3. **内部状态被误当成可注入依赖。** 原策略为自行初始化的 `final Map` 创建同名 Mock，实际 SUT 从未使用它，导致 Mockito 验证失败。解析器与 PSI 降级路径现在标记这类内部持有字段；默认真实执行并通过公开查询观察。没有声明处初始化的构造注入依赖仍可按已选策略 Mock。
4. **编译修复靠删除断言获得通过。** 新门禁逐测试检查行为断言数量，拒绝删除测试、删除行为断言或退化为仅 `assertDoesNotThrow`，保留原候选并在预算内反馈重试。允许修正真实 API 调用；原有严格 Oracle 保护继续生效。数量保护不等于完整语义证明，仍保留审阅要求。
5. **质量提示把无关断言计作行为检查。** 期望值引用输入对象，不再证明断言的实际值来自 SUT；单独新建 Map、局部期望对象的断言不能据此获得行为检查标记。普通 Arrange helper 不再掩盖“仅不抛异常”；只观察 void 入参的检查保守标为待确认。
6. **评测夹具无法读取同项目构建元数据。** 将 VFS 允许范围限定到显式选定的项目根目录，允许解析其 `pom.xml`；授权随夹具销毁。

保留后台并发、完成一项即可审阅、默认纯覆盖率测量及按需补测。没有调整生产项目源码来迎合测试，也没有静默把实际值改成期望值。

## 关键复验

首轮 `PeerSnapshotRegistry.update` 虽然运行通过，但只断言测试自行构造的 Map 和输入值。新版分析器将原候选重新识别为 0 组行为检查、4 组弱检查、1 组待确认。

在补齐真实 API 并修正 Mock 策略后，模型生成的 7 组 `update` 测试实际调用 `live()`、`liveNodeIds()`，验证新增、同节点覆盖、null 输入和 null 节点 ID；全部运行通过，方法行/分支覆盖均为 100%，弱检查 0。`live()` 的 6 组测试也通过。

编译器重点回归含 Java 11 的真实负例：较新 API `String.stripIndent()` 必须被所选 Java 11 编译器拒绝；移除该调用后产生 Java 11 字节码。原有连续修复回归仍要求 7 个缺失导入和 8 个未声明异常逐条保留。

## 验收边界

零模型预检的 8 个方法全部通过；Maven 原有 10 项测试也通过。主机未发现 JDK 21，实际使用 JDK 23。固定 IDEA 2022.2.5 评测夹具不能表示 Java 21，故保留失败证据后，对本次 Java 17 语法兼容的原始源码子集进行插件流程验证。

随后使用生产 `ClassDeliveryService` / `TestClassMerger` 合并真实候选，在项目副本用原生 Maven、项目依赖、Java 21 编译目标重新验证，测试字节码主版本为 65。此结果不是原生 JDK 21 运行验收，也不代表多模块工程或全部业务类覆盖达标。

## 最终结果与完整尝试记录

真实模型运行于 2026-11-06，最终核对完成于 2026-11-07。实际项目原目录仅读取，测试和生成文件均在副本中处理。

| 轮次 | 方法任务 | 可运行 | 模型请求 | 最终状态计数 |
| --- | ---: | ---: | ---: | --- |
| generation-initial | 8 | 8 | 9 | {'VERIFIED': 7, 'BELOW_TARGET': 1} |
| generation-quality-fixed | 8 | 6 | 12 | {'VERIFIED': 5, 'NEEDS_REVIEW': 2, 'BELOW_TARGET': 1} |
| generation-api-fixed | 8 | 7 | 9 | {'VERIFIED': 6, 'BELOW_TARGET': 1, 'NEEDS_REVIEW': 1} |
| generation-owned-fixed | 2 | 2 | 2 | {'VERIFIED': 2} |

四轮共 26 个任务、23 个可运行结果、32 次真实请求，供应商错误 0。其中生成 26 次、编译修复 4 次、类运行修复 2 次；纯覆盖测量的模型请求为 0。失败尝试均保留，不把不同轮次当作同一版本的成功率。

最终采用 API 修复轮的六个工具方法，以及内部状态 Mock 修复轮的两个注册表方法。8 个候选共 44 个生成用例均完整运行通过；7 个方法达到所设行 90% / 分支 80% 目标，缓存方法仍低于行覆盖目标。

| 所选方法 | 生成用例 | 行覆盖 | 分支覆盖 | 行为检查 / 弱检查 / 待确认 |
| --- | ---: | ---: | ---: | --- |
| Base64Utils#encode(String) | 6 | 100% | 100% | 6 / 0 / 0 |
| Base64Utils#decode(String) | 6 | 100% | 100% | 6 / 0 / 0 |
| HexUtils#u16(int) | 2 | 100% | 不适用 | 2 / 0 / 0 |
| CacheKeyGenerator#generateKeyForMap(Map) | 7 | 62.5% | 100% | 7 / 0 / 0 |
| DateTimeUtils#parseDateTime(String) | 7 | 100% | 100% | 7 / 0 / 0 |
| BeanCopyUtils#copyNonNullProperties(Object,Object) | 3 | 100% | 87.5% | 0 / 0 / 3 |
| PeerSnapshotRegistry#live() | 6 | 100% | 100% | 6 / 0 / 0 |
| PeerSnapshotRegistry#update(T) | 7 | 100% | 100% | 7 / 0 / 0 |

缓存方法的缺口集中在 JSON 序列化异常兜底，保留 62.5% 的实际方法行覆盖。BeanCopy 的输入/输出参数效果检查有 3 组静态待确认；这不是执行失败，也不代表独立业务契约已获证明。

使用生产 ClassDeliveryService 和 TestClassMerger 合并为 6 个类，并保留原有测试。真实项目副本原生 Maven/JUnit/JaCoCo 共运行 54 个用例（44 个生成、10 个原有），0 失败/错误/跳过。编译目标 Java 21，测试 class 主版本 65，实际运行 JDK 23。

下表是原生 Maven 的整个业务类覆盖，包含未选择的方法，不能用所选方法的百分比替代：

| 业务类 | 整类行覆盖 | 整类分支覆盖 |
| --- | ---: | ---: |
| Base64Utils | 66.7% | 62.5% |
| HexUtils | 86.7% | 100% |
| CacheKeyGenerator | 38.9% | 66.7% |
| DateTimeUtils | 11.5% | 7.4% |
| BeanCopyUtils | 50% | 58.3% |
| PeerSnapshotRegistry | 100% | 100% |

插件最终全量回归：1064 项全部通过。安装包 SHA-256：`b9998188a16605f2086d1836281cefb4ca3bc7af4f3f00f0373ecf4b69ae13c7`，24,464,497 字节；包内 431 个插件类与受测构建一致。

原项目 2,196 个记录文件无改动、无新增；没有安装到日常 IDE 或发布。评测夹具仍为 IDEA 2022.2.5，只接受本次 Java 17 语法兼容子集；原生 Maven 的 Java 21 目标验证不能代替新版 IDE 下完整 Java 21 工程验收。

证据：final-summary.json、final-local-verification.json、native-maven-verification.json、native-jacoco/、native-surefire/、native-delivery/、各轮 evaluation.json。专用凭据进程已退出，报告中凭据字面量检查均为 0；2026-11-07 收尾没有新增 API 调用。
