# UnitMind 1.0.82 的 Mock 生成与排查

## 在 IDE 里使用

1. 选择被测方法，确认要保留的测试场景。需要覆盖提前退出路径时，勾选「分支覆盖」。
2. 打开「Mock 策略 → 静态分析 Mock 策略 → 依赖与策略」。保留需要隔离的外部协作者，检查由被测类自行维护的状态和构造参数。
3. 切换到「装配与场景打桩」。核对构造顺序、每条路径的调用参数与返回值。修改勾选后重新打开预览。预览本身不调用模型。
4. 生成并执行测试。在失败诊断中同时核对测试打桩位置和生产代码实际调用位置。若有业务规定的交互次数，再补充对应的 `verify`。

静态预览展示当前单方法的规则推导。生成时还会检查项目的 Mockito 环境。用户已启用模型、选用静态策略且允许 Mockito 时，同一次生成请求会附带有依据的场景准备说明。选择大模型策略时继续使用该策略及用户的业务要求。

## 实例一　仓储查询

用同一份 Spring PetClinic 源码、依赖和编译产物，分别执行 1.0.81、1.0.82 的默认规则。目标是 `OwnerController.findOwner(Integer)`。仓储签名从真实 `OwnerRepository` 字节码读取。未调用模型，未执行失败修复。

| 输入与仓储行为 | 生成的验证 |
| --- | --- |
| 已知 ID，查询返回 `Optional.of(expectedValue)` | 用 `assertSame` 确认返回同一个对象 |
| 同一 ID，查询返回 `Optional.empty()` | 用 `assertThrows` 确认对外抛出 `IllegalArgumentException` |
| ID 为 `null`，方法直接创建对象 | 用 `assertNotNull` 检查结果，不给未执行的查询打桩 |

[旧版生成代码](../build/mock82-verify/before/OwnerControllerTest.java)只有两个普通输入，仓储没有打桩。两个用例均因找不到对应记录而失败。[新版生成代码](../build/mock82-verify/after/OwnerControllerTest.java)通过 3/3 个用例，JaCoCo 记录目标方法行覆盖 3/3、分支覆盖 2/2。可查看[实际预览](../build/mock82-verify/after/preview.txt)和[可重复运行的集成测试](../src/test/java/com/casc/unittestagent/coverage/OwnerLookupMockIntegrationTest.java)。这次验证针对一个方法，空键用例只验证结果非空。

## 实例二　同类型依赖与普通配置

两个构造参数即使类型相同，也可能分别代表主库和缓存。生成器检查构造参数赋给哪个字段，先初始化两个 Mock，再按构造参数顺序创建被测对象。方法合并为一个类后只保留一份经核对的共享装配。若某个候选采用 `MockitoExtension`，共享装配在扩展初始化后执行，避免重复初始化换掉原有 Mock。

MyBatis 的 `GenericTokenParser` 需要两个字符串和一个 `TokenHandler`。用 `@InjectMocks` 时字符串可能为 `null`。显式传入两个不同的非空字符串后，`parse` 由 [2/4 通过](../build/dec12-bench/default-run-2.md)变为 [4/4 通过](../build/mock82-verify/full-run.md)。实际覆盖只有 5/35 行、5/24 个分支。默认输入没有覆盖标记替换流程。验证替换行为时需要提供包含开始和结束标记的输入，并为处理器设置对应的返回值。

## 实例三　连续条件与提前退出

[实际编译执行的权限样例](../src/test/java/com/casc/unittestagent/generator/BranchMockPlanTest.java)在第一个条件检查权限，第二个条件检查仓储结果。三条路径共享测试入口，各自只准备能到达的调用。

| 路径 | 准备的调用 | 可观察结果 |
| --- | --- | --- |
| 无权限 | `permissions.allowed(userId)` 返回 `false` | 抛出 `IllegalStateException` |
| 有权限，记录不存在 | 权限返回 `true`，`repo.find(userId)` 返回 `null` | 返回 `-1` |
| 有权限，查询成功 | 权限返回 `true`，查询返回非空字符串 | 返回 `2` |

将[权限样例](../build/mock82-verify/access/Access.java)的[生成测试](../build/mock82-verify/access/AccessTest.java)复制一份，仅将手工初始化改为 [MockitoExtension 严格模式](../build/mock82-verify/access/AccessStrictTest.java)。用 JDK 17 的 `javac --release 8` 编译，在 JDK 17 上分别运行 [Mockito 4.11](../build/mock82-verify/access/java8.log) 和 [Mockito 5.18](../build/mock82-verify/access/java11.log)，两次均为 6/6 通过。原模板的 `MockitoAnnotations.initMocks` 会出现弃用提示。本次未在 JDK 8 虚拟机上运行。

局部变量、带副作用的实参、复杂嵌套条件和无法确认的重载可能需要手工准备。需要以领域对象充当非空返回值时，先检查类型证据，再在 `when` 外建立独立对象，避免嵌套打桩。用户关闭依赖或返回类型证据不足时，依赖该打桩的专用场景会提示补充准备。构造映射不确定时不会猜测参数顺序。生成的配置值和依据实现推导的断言仍需按业务契约审阅。

## 失败诊断

| 现象 | 优先检查 |
| --- | --- |
| 严格打桩与实际参数不一致 | 对照生产端实际调用和测试中的候选打桩行。Mockito 打印的 `null` 可能是匹配器占位值 |
| `verify` 参数不同 | 查看报告明确提供的参数索引和调用位置。索引从 0 开始，旧版没有报告索引时只显示已有证据 |
| 期望调用未发生 | 对照同一 Mock 上发生的其他调用。若完全没有交互，再核对实例注入和提前返回条件 |
| MockMaker 或 Byte Buddy 初始化失败 | 检查测试 JVM、代理加载方式和依赖版本，保留原业务输入和断言 |

上述诊断用 Mockito 4.11、5.18 的本地报告核对。见[诊断回归测试](../src/test/java/com/casc/unittestagent/coverage/MockitoRuntimeDiagnosticEnricherTest.java)。本轮没有自动关闭严格模式、删除业务断言或添加全局 JVM 参数。

## 本地复测

常规回归共 174 个测试类、1,311 个用例，本轮新增 28 个，全部通过，无错误或跳过。按类清单核对了[第一组](../build/mock82-1/reports/tests/test/index.html)、[第二组](../build/mock82-2/reports/tests/test/index.html)、[第三组](../build/mock82-3/reports/tests/test/index.html)、[第四组](../build/mock82-4/reports/tests/test/index.html)和单独补跑的预览界面测试。重复执行的测试只计一次。

针对 Mock 的 [6 个测试类](../build/mock82-oss/reports/tests/test/index.html)共 44 个测试全部通过，包括预览页签切换、用户关闭 Mock、同类型构造器、整类合并、真实源码生成和失败诊断。另行执行[定向修复评测](../build/mock82-release/reports/unitmind-repair-eval/latest.md)一轮，9 个错误样例修复成功，9 个正确对照均保持原样。

开源项目矩阵每个仓库选取一个方法。两次本地评测中均有 13/13 个目标通过编译并被 JUnit 发现，8/13 个目标的用例全部通过。[首轮验证](../build/mock82-verify/first.md)通过 36/44 个用例，[常规回归](../build/mock82-verify/full-run.md)通过 35/44 个。普通输入含随机值。单独运行的 `findOwner` 专项未计入矩阵。插件回归与生成用例通过率分开统计。

验证环境为 macOS、JDK 17、Gradle 8.1.1 和 IntelliJ IDEA Community 2022.2.5。复测前需要已缓存的依赖及[开源评测项目](../evaluation/opensource/README.md)。未准备 PetClinic 仓库时，其专项测试会标为跳过。

```bash
export UNITMIND_REAL_API_TEST=false
./gradlew --offline test --tests '*MockSetupIntegrationTest' --tests '*ExplicitMockConstructionTest' \
  --tests '*BranchMockPlanTest' --tests '*OwnerLookupMockIntegrationTest' \
  --tests '*MockitoRuntimeDiagnosticEnricherTest' --tests '*MockStrategyPreviewTest'
./gradlew --offline test buildPlugin
```

本文中 `build/` 下的链接指向本次运行的本机记录，清理构建目录后会移除。未验证付费模型、Windows 原生运行以及所有兼容版本 IDE 的交互表现。

[本地安装包](../build/distributions/UnitMind-1.0.82.zip)的 SHA-256 为 `7865a33ec4ef6630f66aafcfcc9dc788ebe3fe6b60f426f0f4f89f3a9d9ef73c`。解包核对了 567 个插件类，与测试构建产物一致。
