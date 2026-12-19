# 拉取多样化 Java 项目实测报告（2026-09-24）

## 目标

拉取各种类型的 Java 项目，用插件真实链路（静态分析 → 场景规划 → Mock 策略 → 规则生成 →
沙箱编译 → 隔离 JVM + JaCoCo 执行）实测，发现问题并修复。

## 项目矩阵（10 → 13，新增 3 种类型）

| 项目 | 构建类型 | 特征 |
|---|---|---|
| commons-codec/io/lang/text、jackson-databind/core、HikariCP、mybatis-3、spring-petclinic | Maven root | 既有矩阵 |
| guava | Maven standalone 子模块 | 既有矩阵 |
| **joda-time** v2.12.7 | Maven（pom 默认 target 1.5，需 `-Dmaven.compiler.source/target=8`） | JDK8 世代时间库，时区/溢出守卫密集 |
| **gson** main | Maven standalone 子模块 `gson` | 多模块仓库、时区敏感格式化 |
| **junit-pioneer** main | **Gradle**（wrapper + init 脚本导出 classpath） | **JUnit 6.1.0 运行时**，与插件自带 JUnit 5 共存实测 |

基础设施扩展：`prepare-oss-matrix.sh` 新增 `gradle` 构建模式与 per-project mvn 参数列；
矩阵用例支持 Gradle 布局（`build/classes/java/main` + `build/unitmind.classpath`）。

## 发现并修复的问题

| # | 问题 | 根因 | 修复 |
|---|---|---|---|
| 1 | mybatis-3 整类崩溃 `MockitoException: Failed to release mocks`（误导性报文，真实原因藏 cause 链） | 生成器对 **String 字段依赖**生成 `@Mock`——任何 Mockito/mock maker 都禁止 mock String；`initMocks` 的 try-with-resources 把 `Cannot mock/spy class java.lang.String` 包成 release 失败。A/B 复现否定版本混装/JDK/classpath 顺序假设 | `JUnitMockitoTestGenerator.isUnmockableValueType` 守卫：String/包装类型/Class/Object 一律不 @Mock，改为普通字段+字面量；`mock(...)` 兜底路径共用同一拦截 |
| 2 | jackson-databind 对包私有内部类参数（`TypeParser.MyTokenizer`）生成 null → NPE | 不可构造类型直接退 null，方法体解引用必 NPE | 退 `mock(<声明的限定类型>.class)`（用声明文本避免简单名解析不到内部类） |
| 3 | gson `format(Date)` 参数为 null | classpath 探针只看项目依赖，`java.util.Date` 等 JDK 类型被误判不可构造 | JDK 值类型白名单（Date/Object/Locale/TimeZone/UUID/BigInteger/BigDecimal/Currency/Class）不查探针 |
| 4 | guava valid 场景 `count=-69` 抛 IAE（"有效输入"随机命中负数守卫） | 默认数值域 -100..100 含负数，valid/exception 共用同一取值入口 | `generateValidValueExpression`：NORMAL/BOUNDARY 场景钳非负，EXCEPTION 保留全域 |
| 5 | `boundaryScenarioNotGeneratedForXxx` 等占位场景被生成为真实测试（误导性失败噪音） | `_REASON` 类型占位场景未在生成器过滤 | 生成器跳过 `*_REASON` 场景 |
| 6 | petclinic `Pet` 等项目内类被误判不可构造 | 探针 classpath 未含项目自身 classes（Maven 导出的依赖 classpath 不含项目产物） | 流水线探针加入项目 classes 目录 |
| 7 | 环境类：joda-time pom target 1.5 被 JDK17 拒绝、gson 多模块 classpath 导出错位 | 准备脚本假设单模块/新 target | 脚本加 mvn 参数列；gson 用 standalone 子模块模式 |
| 8 | 流水线报告只记通过率，失败测试无从定位 | — | 报告补每个失败测试的名称+异常摘要 |

效果：规则生成流水线 **13/13 契约通过**（编译/发现/执行全过）；运行期质量失败 **16 → 5 条**，
且全部归类为结构性边界（见下）。

## 遗留（规则生成器结构性边界，属 LLM 闭环的修复对象）

1. **谓词求解**：异常场景需要触发特定 throw 分支（guava 溢出需 `len*count>MAX_INT`；
   codec 需非 hex 字符）——全域随机值不保证命中，且先命中的可能是别的守卫（IAE vs AIOOBE）。
2. **值域语义**：HikariCP `getTransactionIsolation` 需要枚举名字面量（域在枚举常量里）。
3. **方法体类型知识**：petclinic `validate(Object,Errors)` 内部强转 `(Pet) obj`，签名层不可知。
4. 这些失败在真实插件流程中会被运行修复闭环处理，且经上一轮修复后分类正确
   （DOMAIN_PRECONDITION/NULL_FIXTURE → REPAIR_TEST 路径，不再归咎 Oracle）。

## 复验

`./gradlew test` **358 用例全绿**；闭环矩阵 13/13（joda-time 75%→100% 行覆盖、
gson 三参 format 71%→77.4% 行 / 40%→60% 分支、junit-pioneer JUnit 6 共存执行通过）。
