# UnitMind 1.0.84 的有状态输入与下游 Mock

[插件安装包](../build/distributions/UnitMind-1.0.84.zip) · [离线示例](../build/distributions/UnitMind-1.0.84-examples.zip) · [从 1.0.83 工作区生成的增量补丁](../build/distributions/UnitMind-1.0.84.patch) · [SHA-256 校验文件](../build/distributions/UnitMind-1.0.84.zip.sha256)

## 在自己的方法上试用

1. 在 Java 方法中执行「UnitMind：生成单元测试」，保留「分支覆盖」。先检查场景页上的输入能否真正走到目标依赖。
2. 打开「Mock 策略 → 静态分析 Mock 策略 → 装配与场景打桩」。对照每个场景的构造语句、传给依赖的实参、预期结果和读取位置。空输入在调用依赖之前退出时，这里会注明「此路径不打桩」。
3. 改动依赖勾选或输入后，重新打开预览。旧场景与当前输入、方法签名或工厂配置不匹配时，重新规划再生成。表格现在按 Java 词法识别顶层分号，能保留 `"alpha;beta"`、字符、注释和代码块中的分号。原样回车会保留此前的场景证据和生成结果。
4. 在项目中编译并运行。按业务契约审阅预期值，特别留意方法应当消耗几项、空输入应当返回还是抛错，以及哪些参数必须精确匹配。

## 例一 · 商品编码只取一次

业务代码执行 `return catalog.lookup(codes.next());`。若在 `when` 中照抄这个调用，测试准备就会取走第一个编码。下面是插件为两项输入生成的关键代码。

```java
Iterator<String> codes = java.util.Arrays.asList("alpha", "beta").iterator();
when(catalog.lookup("alpha")).thenReturn("stubResult");

String result = assertDoesNotThrow(() -> productService.nextLabel(codes));
assertEquals("stubResult", result);
assertEquals("beta", codes.next());
```

另两条场景处理单项耗尽和空输入。空输入使用空迭代器，断言抛出 `IllegalArgumentException`。这个例子只 Mock 商品目录。解压示例包后，在含 `run-catalog.py` 的目录执行以下命令。使用 Python 3 和 JDK 17，本地读取安装包中的 JUnit 和两套 Mockito 依赖，临时目录在运行后自动清理。

```sh
python3 run-catalog.py /path/to/UnitMind-1.0.84.zip
```

## 例二 · Jackson 的分词器和类型工厂

在 `TypeParser.parseType` 上，旧版把 `MyTokenizer` 整体 Mock 掉。三个测试只通过一个。单独记录该测试捕获的对象，确认 `assertThrows(RuntimeException.class, ...)` 接受了一个意外的 `NullPointerException`。

新版读取真实分词器，依据可见的工厂签名和辅助方法生成下列两次打桩。泛型返回值 `Class<?>` 采用 `doReturn`。末次调用的前两个参数必须分别为 `null` 和解析出的类。第三个参数由业务代码内部构造，使用可匹配空值的 `any()`，这条断言不验证绑定对象的内部内容。

```java
TypeParser.MyTokenizer tokens = new TypeParser.MyTokenizer("java.lang.Integer,java.lang.String");
com.fasterxml.jackson.databind.JavaType expectedType = mock(com.fasterxml.jackson.databind.JavaType.class);
doReturn(Integer.class).when(_factory).findClass("java.lang.Integer");
when(_factory._fromClass(isNull(), eq(Integer.class), any())).thenReturn(expectedType);

JavaType result = assertDoesNotThrow(() -> typeParser.parseType(tokens, 1));
assertSame(expectedType, result);
assertEquals(",", tokens.nextToken());
assertEquals("java.lang.String", tokens.nextToken());
```

单项输入还会验证 `hasMoreTokens()` 为假。空输入使用真实空分词器，断言 `IllegalArgumentException`。在三个独立临时副本上改动业务逻辑，使用发布版原样生成的测试复测，结果如下。

| 临时改动 | 失败数 | 触发的检查 |
| --- | ---: | --- |
| 删除分隔符回退 | 1/3 | 预期逗号，实际读到下一个类名 |
| 给工厂传错类型 | 2/3 | 工厂返回值与预期对象不一致 |
| 空输入改抛空指针异常 | 1/3 | 与解析异常类型不符 |

## 回归范围

同一组 13 个开源项目，每个项目抽取一个固定方法。默认规则首轮生成，使用本地已编译类和 classpath，未调用模型或自动修复。测试全部通过的样本方法由 9/13 增至 13/13，JUnit 通过数由 44/51 增至 55/55。以下列出变化的四个方法，覆盖率只计算各自目标方法。

| 目标 | 1.0.83 通过数 | 1.0.84 通过数 | 覆盖行 | 覆盖分支 |
| --- | ---: | ---: | ---: | ---: |
| Jackson Databind `TypeParser.parseType` | 1/3 | 3/3 | 8/11 | 5/6 |
| HikariCP `UtilityElf.getTransactionIsolation` | 2/4 | 5/5 | 12/12 | 6/6 |
| Guava `Strings.repeat` | 6/8 | 8/8 | 15/15 | 10/10 |
| Joda-Time `FieldUtils.safeMultiply(int,int)` | 2/3 | 6/6 | 4/4 | 4/4 |

- 在 JDK 17 上，Jackson 的默认生成版 3 条与替换成 `MockitoExtension` 的严格模式对照 3 条，在 Mockito 4.11.0 和 5.18.0 下分别 6/6 通过。商品目录示例分别通过 3/3。默认版沿用项目现有的 `MockitoAnnotations.initMocks`，编译器会提示此接口已弃用。
- 本地常规回归共 188 个测试类、1370 个测试，失败、错误和跳过均为 0。按项目默认配置排除实时 API、开源扩展扫描、批量真实项目评测和单独运行的定向修复评测。定向修复另跑一轮，9 个正例全部修复，9 个阴性对照均保留。
- 安装包插件 ID 为 `com.casc.unittestagent`，声明兼容范围为 `222` 至 `262.*`。在 IntelliJ IDEA Community 2022.2.5 依赖下构建，核对了 586 个插件类与四组回归使用的字节码。没有逐版本安装验证或连接外部模型。

## 哪些情况仍需人工核对

- 新规则识别直接取首项、简单依赖委托和可核实的类型工厂路径。限于 `Iterator<String>`、`StringTokenizer` 和部分可访问且构造逻辑可追踪的静态嵌套分词器。复杂循环、泛型递归解析和任意多层工厂仍需补充测试。Jackson 的泛型解析仍有一个分支未覆盖。
- 类型从源码和项目符号解析。显式导入优先，其次检查同包和唯一可见的通配导入。缺少必要签名、存在重载歧义或类型不可模拟时，可能回到普通规划。请在预览里检查是否仍需手动提供真实输入。
- 异常工厂仅在能确定返回类型且测试可以引用时使用。源码明确抛出宽泛异常时补充精确类型比较。类型未确定的异常场景保留待核对，避免空指针等其他错误被误判为通过。
- 枚举代码从可验证的常量和访问器获得，最多采样 64 个，达到上限时跳过无法证明缺席的数值。乘积溢出场景要求先验证扩大精度计算和分配前的保护条件，生成前复核两个输入。不要将大数用例直接移植到缺少相同保护的实现。

相关回归包括 [游标与工厂](../src/test/java/com/casc/unittestagent/generator/CursorInputPlanTest.java)、[真实 Jackson](../src/test/java/com/casc/unittestagent/coverage/StatefulParameterIntegrationTest.java)、[触发条件编辑](../src/test/java/com/casc/unittestagent/ui/step/ScenarioStepPanelTest.java) 和 [开源样本](../src/test/java/com/casc/unittestagent/coverage/OpenSourceRuleGenerationPipelineTest.java)。
