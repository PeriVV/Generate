# UnitMind 1.0.83 的回调与查询 Mock

[插件安装包](../build/distributions/UnitMind-1.0.83.zip) · [代码与运行示例](../build/distributions/UnitMind-1.0.83-examples.zip) · [从 1.0.82 工作区基线生成的补丁](../build/distributions/UnitMind-1.0.83.patch)

安装包 SHA-256 为 `447a815429debeb66834a61fc089864213d9f41048f7ba7f66f3dc5eab3f5f6a`。解包核对了插件标识、版本和 575 个插件类，打包代码与四组回归使用的字节码一致。

## 在 IDE 中检查打桩

1. 在 Java 方法中运行「UnitMind：生成单元测试」。有权限检查、提前退出或多个查询结果时，保留「分支覆盖」。
2. 打开「Mock 策略 → 静态分析 Mock 策略 → 装配与场景打桩」。先核对构造参数，再按场景核对业务代码实际传给依赖的值。回调参数可能是从输入中提取的子串。
3. 在「依赖与策略」里修改勾选，重新打开预览。编辑分隔符场景的输入后，如果旧打桩不再匹配，请重新规划场景。查询键改为与所选路径冲突的值时，也会提示核对。
4. 运行生成的测试。优先确认断言能区分正确结果与错误结果。示例值和依据源码推导的预期仍需按业务契约审阅。

## MyBatis 的回调实参

对 `GenericTokenParser.parse`，以下是从生成测试中摘出的关键语句。构造器的前两个参数决定输入长什么样。回调收到的是去掉分隔符后的内容。

```java
genericTokenParser = new GenericTokenParser("value1", "value2", handler);
String text = "value1alphavalue2value1betavalue2";
when(handler.handleToken("alpha")).thenReturn("resolvedA");
when(handler.handleToken("beta")).thenReturn("resolvedB");
String result = assertDoesNotThrow(() -> genericTokenParser.parse(text));
assertEquals("resolvedAresolvedB", result);
```

| 输入（Java 字面量） | 回调实参 | 预期返回 |
| --- | --- | --- |
| `"value1alphavalue2"` | `"alpha"` | `"resolvedA"` |
| `"value1value2"` | `""` | `"resolvedEmpty"` |
| `"value1alpha\\value2betavalue2"` | `"alphavalue2beta"` | `"resolvedA"` |
| `"\\value1alphavalue2"` | 此路径不打桩 | `"value1alphavalue2"` |
| `"value1alpha"` | 此路径不打桩 | `"value1alpha"` |
| `"text"` | 此路径不打桩 | `"text"` |

在同一份 MyBatis 源码、编译产物和回调签名下分别运行两个版本。采用默认规则，未调用模型或失败修复。每个目标方法的 JaCoCo 统计均来自实际生成的 JUnit 测试。

| 版本 | JUnit 通过 | 返回值相等断言 | 精确打桩 | 行覆盖 | 分支覆盖 |
| --- | ---: | ---: | ---: | ---: | ---: |
| [1.0.82](../build/mock83-verify/v82/result.log) | 4/4 | 2 | 0 | 5/35 | 5/24 |
| [1.0.83](../build/mock83-verify/v83/result.log) | 10/10 | 10 | 5 | 35/35 | 24/24 |

可对照[旧版生成测试](../build/mock83-verify/v82/GenericTokenParserTest.java)、[新版生成测试](../build/mock83-verify/v83/GenericTokenParserTest.java)、[新版打桩预览](../build/mock83-verify/v83/preview.txt)和[集成测试](../src/test/java/com/casc/unittestagent/coverage/DelimitedCallbackIntegrationTest.java)。在此次对照中，两个版本都向本地测试 JVM 显式提供了同版本的 Byte Buddy 代理。

### 能发现哪些错误

保持两套测试不变，每次只在被测类的临时副本中引入一处变化。原始实现通过两套测试。下表是[对照实验](../build/mock83-verify/mutation/results.csv)的实际断言失败数，已排除编译错误和环境失败。

| 被测代码的变化 | 1.0.82 的 4 个测试 | 1.0.83 的 10 个测试 |
| --- | ---: | ---: |
| 把所有回调实参写死为 `"alpha"` | 0 | 3 |
| 跳过回调，直接拼接原内容 | 0 | 4 |
| 给不含标记的原文追加额外字符 | 0 | 2 |

三个例子仅验证该方法对这些错误的检测能力。未闭合和转义开始标记的用例核对输出，未额外约束调用次数。若业务明确要求完全不调用依赖，需单独审阅交互断言。

另将一份生成测试的初始化替换成 [MockitoExtension 严格模式](../build/mock83-verify/GenericTokenParserStrictTest.java)，与原模板一起执行。[Mockito 4.11](../build/mock83-verify/java8.log) 和 [Mockito 5.18](../build/mock83-verify/java11.log) 各通过 20/20。使用 JDK 17 和 `javac --release 8`，未在 JDK 8 虚拟机运行。Mockito 5 首次在受限沙箱内因 Byte Buddy 无法附加而失败，移到沙箱外用同样的本地依赖通过。未调整项目的严格度或全局 JVM 配置。

## 仓储查询和提前返回

| 业务代码形态 | 对应的准备与验证 |
| --- | --- |
| `if (!permissions.allowed(id)) return "denied"; return repo.find(id);` | 拒绝时只准备权限返回值。通过时才准备查询结果并检查返回内容 |
| `Order row = repo.find(id); if (row == null) throw ...; return row;` | 查询失败时返回 `null` 并断言异常。确认类型可用时，在打桩前独立创建领域对象，正常路径用 `assertSame` |
| `if (id == null) return null; var found = store.find(id); return found.orElseThrow(...);` | 分别准备命中、未命中和空键。空键不打桩。更改非空键后，打桩和真实调用共用同一个变量 |
| `orElseThrow(Missing::new)` 中的异常是被测类直接声明的成员类 | 同包可访问时生成 `Fixture.Missing.class` 形式的引用。私有类型只跳过无法精确断言的未命中路径 |

见[权限与仓储回归](../src/test/java/com/casc/unittestagent/generator/BranchMockPlanTest.java)、[局部变量与嵌套异常回归](../src/test/java/com/casc/unittestagent/generator/OptionalLookupLocalTest.java)和 [Spring PetClinic 实例](../src/test/java/com/casc/unittestagent/coverage/OwnerLookupMockIntegrationTest.java)。

另用[订单服务样例](../build/mock83-verify/orders/OrderService.java)将三个方法合并到[同一个测试类](../build/mock83-verify/orders/OrderServiceTest.java)。为首个方法启用 MockitoExtension 后，合并器移除了重复初始化。权限拒绝、查无记录、查到对象、标签命中、标签缺失、空键和计数委托共七条路径，在 [Mockito 4.11](../build/mock83-verify/orders/java8.log) 和 [Mockito 5.18](../build/mock83-verify/orders/java11.log) 下均为 7/7 通过。可对照[查询打桩预览](../build/mock83-verify/orders/get.txt)。这是合成的服务层样例，真实项目验证单独统计。

### 规则边界

- 分隔符回调限于可确认构造绑定、单字符串输入输出、可追踪的字符串切片或字符数组拼接、签名已确认的字符串回调。额外转换、位置自增、参数不明确或签名缺失时，不生成依赖这些推断的精准打桩。其他文本解析逻辑仍需审阅。
- 直接委托支持输入参数和字面量实参。对有类型证据的字符串、布尔值、整数、长整数及可模拟领域对象使用可观察的返回值。存在副作用、重载不明确、变量改写或无法确认可用类型时，保留通用生成方式或提示补充准备。
- 查询规则覆盖单次查询、简单空键判断和直接解包。多级链式调用、跨方法的数据变换和自定义异常工厂仍可能需要手工安排。
- 另补充了 `Character.digit` 的字符边界规则。真实 Commons Codec `Hex.toDigit` 的 4 个用例全部通过，覆盖 4/4 行、2/2 分支。[专项测试](../src/test/java/com/casc/unittestagent/coverage/CharacterDigitCommonsCodecTest.java)特意向通用生成器提供了与预期相反的随机候选。

## 本地复测

### 插件回归与生成结果

常规回归共 179 个测试类、1,338 个用例，全部通过，无错误或跳过。相对 1.0.82 增加 27 个用例。按测试类清单核对了[第一组](../build/mock83-1/reports/tests/test/index.html)、[第二组](../build/mock83-2/reports/tests/test/index.html)、[第三组](../build/mock83-3/reports/tests/test/index.html)和[第四组](../build/mock83-4/reports/tests/test/index.html)，同一测试类只计一次。Spring PetClinic 的 `OwnerController.findOwner` 专项仍为 3/3，行覆盖 3/3、分支覆盖 2/2。

[定向修复评测](../build/mock83-release/reports/unitmind-repair-eval/latest.md)覆盖 Mockito 注解导入、匹配器参数和反射异常包装。9 个错误样例修复成功，9 个阴性对照没有误改。

[开源矩阵](../build/mock83-verify/full-run.md)每个仓库选取一个方法，13/13 个目标编译通过并由 JUnit 发现，9 个目标的测试全部通过，合计通过 44/51 个生成用例。[另一次运行](../build/mock83-verify/iteration2.md)通过 43/51，差异来自 Guava 的随机计数输入。未完全通过的目标为 Guava 的重复次数与溢出、Jackson Databind 的分词器参数、HikariCP 的事务隔离级别和 Joda-Time 的乘法溢出。开源矩阵的插件回归检查编译和测试发现，生成用例的通过数另行统计。

本版矩阵补充读取了可以映射回项目源文件的协作者编译签名，令回调规则能像在 IDE 中一样使用签名证据。旧版矩阵未提供这些信息。上面的 MyBatis 单方法对照给两个版本提供了相同的证据。

### 仍需人工处理的有状态参数

Jackson Databind 的 `TypeParser.parseType` 有一个会移动读取位置的分词器参数。[当前生成代码](../build/mock83-verify/jackson/TypeParserTest.java)直接模拟该对象，初始读取和错误信息都缺少真实状态。默认统计中唯一通过的异常用例只要求 `RuntimeException`。在副本中将期望收紧到 `IllegalArgumentException` 后，[实际抛出的异常](../build/mock83-verify/jackson/narrowed.log)是 `NullPointerException`。因此，44/51 是 JUnit 执行结果，其中至少一个通过的用例未验证目标行为。

[手工对照样例](../build/mock83-verify/jackson/TypeParserExampleTest.java)保留真实的分词器，仅模拟类型工厂及其返回值。三个场景分别核对返回实例、空输入对应的异常类型和消息、分隔符是否留给上层读取。[Mockito 4.11](../build/mock83-verify/jackson/java8.log) 和 [Mockito 5.18](../build/mock83-verify/jackson/java11.log) 均通过 3/3。此处使用 JDK 17。这个对照样例未计入生成结果，1.0.83 尚不能自动完成这类有状态参数的构造和后续工厂调用。

### 复测命令

验证环境为 macOS、JDK 17、Gradle 8.1.1 和 IntelliJ IDEA Community 2022.2.5 的测试环境。离线复测需要缓存依赖并准备[开源项目矩阵](../evaluation/opensource/README.md)。缺少对应项目时，专门的真实仓库测试会标为跳过。

```bash
export UNITMIND_REAL_API_TEST=false
./gradlew --offline test --tests '*Delimited*Test' --tests '*BranchMockPlanTest' \
  --tests '*OptionalLookupLocalTest' --tests '*OwnerLookupMockIntegrationTest' \
  --tests '*CharacterDigit*Test' --tests '*MockSetupIntegrationTest'
./gradlew --offline test buildPlugin
./gradlew --offline -PrepairEvalRounds=1 repairEval
```

本文中 `build/` 链接指向本机验证记录，清理构建目录后将移除。本次未调用真实模型，未在图形界面中安装插件或测试其他 IDE 版本。
