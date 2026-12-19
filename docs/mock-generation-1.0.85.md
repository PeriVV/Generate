# UnitMind 1.0.85 的 void 方法与 Mock 交互验证

[插件安装包](../build/distributions/UnitMind-1.0.85.zip) · [离线示例与对照报告](../build/distributions/UnitMind-1.0.85-examples.zip) · [从 1.0.84 工作区生成的补丁](../build/distributions/UnitMind-1.0.85.patch) · [SHA-256](../build/distributions/UnitMind-1.0.85.zip.sha256)

## 使用入口

1. 在 Java 方法中执行「UnitMind：生成单元测试」，保留「分支覆盖」。检查场景页能否区分正常执行、提前返回、异常和校验错误。
2. 打开「Mock 策略 → 静态分析 Mock 策略 → 装配与场景打桩」。先看调用前准备哪些值，再看调用后会核对哪些交互。请按实际业务确认字段、错误码、消息和调用次数是否属于契约。
3. 取消勾选依赖或修改场景条件后，再打开预览检查。证据不足时，代码页会说明需要核对的原因。恢复所需的 Mock 或重新规划后再生成。
4. 在项目中编译并运行。若某条路径应当允许额外交互，按业务要求修改检查范围。单次转发和校验器的交互次数是从当前源码推导的回归预期。

## 例一 · 通知有没有发给正确的租户

示例中的通知方法接收租户、事件 ID 和通知客户端。事件 ID 为空会直接返回。权限检查失败会抛异常。普通 Mockito 布尔方法默认返回 false，旧版没有准备放行条件，导致两个本应通过的测试抛出权限异常。

新版为不同参数提供不同值，放行时检查调用，拒绝时检查没有误发。下面两段来自不同的生成用例。

```java
when(permissions.allowed(eventId)).thenReturn(true);

notificationService.send(notifications, tenant, eventId);
verify(notifications).push(tenant, eventId);
```

```java
when(permissions.allowed(eventId)).thenReturn(false);

assertThrows(SecurityException.class, () -> notificationService.send(notifications, tenant, eventId));
verify(notifications, never()).push(tenant, eventId);
verifyNoMoreInteractions(notifications);
```

`never()` 只判断匹配指定实参的调用。独立的通知参数没有其他合法用途时，最后一行还能发现改用其他实参误发的情况。空 ID 路径在权限检查前返回，生成的测试不会给权限服务打桩。

同一示例用 1.0.84 生成的 5 条测试中通过 3 条，4 条仅检查没有异常。1.0.85 生成 3 条并全部通过，三条均有行为检查。将通知删除、交换两个实参、拒绝后误发、拒绝后换实参误发、空 ID 时误发，均被对应测试检出。

**本地复现**　使用 JDK 17 和 Python 3，解压示例，在含脚本的目录执行下面的命令，将路径替换为本机安装包路径。

```sh
python3 run-notification.py /path/to/UnitMind-1.0.85.zip --controls
```

脚本先核对安装包，再从包内提取 JUnit 与 Mockito 4.11.0、5.18.0。每次只改临时目录中的一个业务行为，保持已编译的测试不变。省略 `--controls` 可只跑原始示例。

## 例二 · Spring PetClinic 校验器有没有漏报和多报

`PetValidator.validate(Object obj, Errors errors)` 先把参数转为 `Pet`。插件解析具体类型及继承的 getter，读取有字面量证据的类常量，按分支准备属性。下面是缺少类型的用例片段。

```java
Pet validatedBean = mock(Pet.class);
Object obj = validatedBean;
Errors errors = mock(Errors.class);
when(validatedBean.getName()).thenReturn("A");
when(validatedBean.isNew()).thenReturn(true);
when(validatedBean.getType()).thenReturn(null);
when(validatedBean.getBirthDate()).thenReturn(java.time.LocalDate.of(2000, 1, 1));

petValidator.validate(obj, errors);
verify(errors).rejectValue("type", "required", "required");
verifyNoMoreInteractions(errors);
```

当 `isNew()` 为假时，短路条件不会访问 `getType()`，对应测试省略这个桩。九条测试涵盖有效输入、空名称、全空格名称、长度 30、长度 31、缺少类型、跳过类型校验、缺少出生日期和多个字段同时缺失。有效输入会核对错误收集器没有记录错误。

| 对 PetValidator 的独立改动 | 旧版检出 | 新版失败测试数 |
| --- | ---: | ---: |
| 删除出生日期错误登记 | 0/1 | 2/9 |
| 长度限制从 `> 30` 改为 `>= 30` | 0/1 | 1/9 |
| 类型缺失时使用错误的错误码 | 0/1 | 2/9 |
| 重复登记缺失名称 | 0/1 | 3/9 |

未经改动的业务代码上，目标方法覆盖率从 9/11 行、4/10 个分支提升到 11/11 行、10/10 个分支。9 条默认生成测试和 9 条开启 `MockitoExtension` 的严格模式对照，在两套 Mockito 中分别 18/18 通过。针对四项业务改动的独立对照使用 Mockito 5.18.0。

## 规则边界与回归

- 只对可证明的单次直接转发、支持的空值和布尔守卫生成精确交互。没有签名证据、分支不完整、接收方无法可靠模拟、参数经过复杂转换等情形可能回到普通规划。多次调用、重试顺序、异步通知和任意副作用仍需人工确认。
- Spring 规则支持两个参数、已确认的 `Errors` 或 `BindingResult`、简单属性读取、`StringUtils.hasText`、有限的字符串长度上界和可选布尔短路条件。只识别含 2 或 3 个字符串字面量或已解析常量的 `rejectValue`。其他写入、动态消息、构造器副作用和自定义校验框架需要单独准备。
- 质量分析只在能确认真实调用、参数身份和先后顺序时，将局部 Mock 的无交互检查计入行为证据。依赖名碰巧相同、验证发生在调用之前、缺少触发该交互的源码证据，都不足以认定行为已验证。
- 本地以 JDK 17 和 IntelliJ IDEA Community 2022.2.5 依赖构建，已核对安装包 598 个插件类与四组回归使用的字节码一致。常规回归 191 个测试类、1387 条测试，失败、错误和跳过均为 0。沿用项目对实时 API、开源扩展扫描、批量真实项目评测和定向修复评测的默认排除。定向修复另跑一轮，9 个正例修复、9 个阴性对照均无误改。
- 在 13 个开源项目各抽取 1 个固定方法，使用本地已编译类和依赖，默认规则首轮生成从 55/55 增至 63/63。两次 1.0.85 运行均通过 63 条。其他规则仍会选取随机输入，Commons Lang 和 Commons Text 样本在两次运行中的覆盖率有变化。两份报告均在示例包内。
- 用安装包对应的插件类调用场景规划和 Mock 策略服务，经后台快照复制、源码生成和后处理，PetClinic 在启用和不启用可实例化类型探针时均为 9 条行为检查，未产生未打桩警告。两种设置的处理后代码在两套 Mockito 下分别通过 9/9。在快照中关闭错误收集器后，不再生成对应验证，原始场景不受影响。
- 没有调用外部模型或安装到个人日常 IDE。默认注解初始化仍使用现有的 `MockitoAnnotations.initMocks`，编译器可能提示已弃用。

对应测试可见 [通知转发](../src/test/java/com/casc/unittestagent/generator/VoidDelegationPlanTest.java)、[校验规则](../src/test/java/com/casc/unittestagent/generator/SpringValidationPlanTest.java)、[真实 Spring 项目](../src/test/java/com/casc/unittestagent/coverage/ValidatorInteractionIntegrationTest.java) 和 [行为证据判断](../src/test/java/com/casc/unittestagent/validation/TestQualityAnalyzerTest.java)。
