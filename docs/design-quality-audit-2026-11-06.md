# UnitMind 设计与测试有效性排查（2026-11-06）

本轮结论：当前系统对“能运行”的保障明显强于对“测得充分、断言有用、用户可顺畅交付”的保障。用户反馈的返回入口缺失、批量生成少和覆盖率不可知，都能在当前代码中找到原因。1.0.67 的逐批试用流程还产生了实测覆盖率退化，应优先修正产品完成标准与场景规划，保留已有的执行证据、断言保护和后台并发能力。

本报告审查当前 1.0.67 工作区，复用上一轮真实模型生成的归档候选做新的本地执行。逐批模式默认关闭，上轮 after 评测显式开启；不能据此认定用户日常 IDE 已开启该模式。本轮未启动新的模型生成；导航问题根据代码调用链确认，尚未在用户当前 IDE 布局下进行点击验收。原有发布记录保留为历史证据。

## 一、这次补做的实测

### 1. 对真实项目归档测试重新测量覆盖率

选择上轮 jsoup/Gson 的 6 个方法，每版本两次生成中已经通过的候选，共 21 份。重新执行 **133 条 JUnit 测试记录，全部通过**，同时用 JaCoCo 采集精确目标方法的行/分支覆盖率。直接运行归档中的测试和目标字节码，校验归档源码、代码哈希和 JaCoCo 类标识；依赖使用当前固定本地路径，运行前后校验全部输入哈希。

下表为第一次生成的成对候选，百分比均为**所列方法**的分支覆盖率：

| 目标方法 | 1.0.66 测试数 | 1.0.67 逐批试用测试数 | 1.0.66 分支覆盖 | 1.0.67 分支覆盖 |
| --- | ---: | ---: | ---: | ---: |
| jsoup `padding(int,int)` | 11 | 7 | 100% | 100% |
| jsoup `appendNormalisedWhitespace(...)` | 11 | 1 | 100% | 33.3% |
| jsoup `chompBalanced(char,char)` | 9 | 1 | 90.5% | 42.9% |
| Gson `format(Date,boolean,TimeZone)` | 8 | 3 | 100% | 60.0% |
| Gson `parse(String,ParsePosition)` | 19 | 1 | 81.8% | 25.5% |

第二次生成也出现相同方向的退化：空白规范化 100%→33.3%，日期格式化 100%→60%；日期解析 72.7%→45.5%。`getAsNumber()` 的两个新候选都只有 25% 分支覆盖；旧候选均失败，不能构造成“通过候选”的覆盖率对照。

`padding` 证明数量下降不必然降低效果，不能把“多写几个测试”作为唯一目标。但其余样本已经证实，通过率提升同时出现了路径覆盖损失。上述是小样本归档复测，不是新一轮模型生成或所有业务项目的质量统计；失败候选没有纳入通过率覆盖对照，不能直接比较两个不等样本总体的平均百分比。

最直接的例子是空白规范化的新测试：只向空 `StringBuilder` 追加普通字符串 `ztPrrBqj5`，断言原样返回。空白折叠、前导空白和不可见字符路径均未因此得到充分验证。归档却显示“场景已映射 1/1；未完成 0，待确认 0”。该归档已开启全部四种策略，说明仅勾选“分支覆盖”不足以解决复杂条件的规划缺口。

证据：[完整复测结果](/Users/wangleping/Desktop/calt/Generate/build/reports/design-audit-2026-11-06/coverage-remeasurement.json)、[复测脚本](/Users/wangleping/Desktop/calt/Generate/build/reports/design-audit-2026-11-06/remeasure_archived.py)。每项保留命令、JUnit XML、执行数据、覆盖计数、输入摘要和源归档路径。计数是测试执行记录，不代表唯一业务需求数；覆盖率也不证明断言正确。

### 2. 断言有效性的独立复现

用当前规则生成器对一个中性示例生成测试：`score(premium)` 应分别返回 2 和 1。

| 生成策略 | 测试数 | 分支覆盖 | 正常实现 | 改为错误返回值 99 / -99 |
| --- | ---: | ---: | --- | --- |
| 默认策略 | 1 | 50% | 通过 | 仍通过 |
| 全部策略 | 3 | 100% | 通过 | 仍通过 |

原因是生成的普通场景只有 `result = assertDoesNotThrow(...)`，没有检查 `result`。这不意味着每份模型生成测试都弱，而是证明当前规则路径和统一完成判定没有排除此类低价值结果。本实验只修改隔离的示例副本。

证据：[断言复现结果](/Users/wangleping/Desktop/calt/Generate/build/reports/design-audit-2026-11-06/assertion-probe.json)、[复现脚本](/Users/wangleping/Desktop/calt/Generate/build/reports/design-audit-2026-11-06/probe_assertions.py)。共 4 次独立执行、8 条测试记录全部通过。

## 二、确认的设计问题

### P1：审阅缺少明确的返回路径

`UnitMindToolWindowFactory` 创建“单方法”“批量生成”和动态“审阅”三个种类的 IDE Content；进入审阅只是选择了新 Content。审阅面板内只有“上一步/下一步”，它们切换的是单方法向导步骤。Header 和底部都没有回到批量 Content 的动作。

IDE 的内容选择器仍然可能提供返回路径，因此不能说队列被销毁或完全无法返回。但产品没有保证该入口可见；页签折叠时用户无法凭页面完成往返。“上一步”又容易让人误以为能返回批量。

修改：固定“批量任务”入口；从批量打开的审阅显示“← 返回批量”和批次/类/方法面包屑。返回保留筛选、滚动位置、勾选项和当前草稿，不关闭后台任务。审阅页应直接围绕代码、质量和缺口展示；静态分析/Mock 配置变为详情，不再把审阅强行呈现为重新生成向导。

位置：[Factory:45](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/toolwindow/UnitMindToolWindowFactory.java:45)、[审阅入口与底栏:378](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/toolwindow/UnitMindToolWindowPanel.java:378)。

### P1：批量、审阅、交付各自保存状态，当前版本不明确

审阅持有独立候选是保护后台结果的正确措施，但缺少共享的“用户选定版本”。批量表和归档继续从 `BatchSession` 读取原结果；审阅修改、修复、测量后的结果只在交付时通过 `snapshotForDelivery()` 临时读取。

`reviewed` 映射按目标保存“最后新建的审阅面板”，而审阅页签按代码哈希区分。打开 v1、再打开 v2、切回 v1 时，交付仍会取 v2；关闭 v2 后也不会自动回到 v1，而会回退到队列结果。这个行为由当前映射代码决定，不能让用户靠页签选择推断交付版本。关闭审阅还会移除其内存草稿，现有批次归档不包含这些最新编辑。单方法写入不会通知批量交付标记；交付经编辑版本时，批量仍以原始候选哈希判断状态，也可能显示“当前待交付”。

修改：增加项目级 `BatchReviewStore`，明确记录 `batchId + targetId + sourceHash + attempt + revisionId`、当前审阅版本、用户选定交付版本、代码/环境哈希及脏状态。生成历史不可变，编辑产生新草稿；页面仅订阅此状态。版本切换和采用必须显式，交付预览显示实际采用的版本。草稿随编辑检查点保存，关闭视图不删除结果；恢复只恢复展示状态，运行证明重新核验。

位置：[Factory:36](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/toolwindow/UnitMindToolWindowFactory.java:36)、[交付取稿:338](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/toolwindow/BatchToolWindowPanel.java:338)、[批次归档:444](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/toolwindow/BatchToolWindowPanel.java:444)。

### P1：覆盖率测量与自动补测的产品开关仍然绑在一起

普通批量在完整 JUnit 通过后，将覆盖状态设为 `NOT_RUN` 并返回。另一个 `automaticCoverage` 分支直接进入自动测量及补测闭环。服务虽然已经支持纯测量，批量却没有默认测量和批量测量操作；用户必须逐个进入审阅。类级交付也只验证编译/JUnit。

之前将“补测按需”落成了“测量也按需”，造成批量结果长期无法说明实际效果。设置中的 90% 行/80% 分支目标也不会成为默认批量的完成条件。表格用同一个“未测 / 不适用”表示两种完全不同的含义。

修改：拆分 `measurementPolicy` 和 `supplementPolicy`。默认稳定候选自动在后台测量，审阅无需等待；补测仍由用户选择缺口发起。优先让必要的 JUnit 执行同时带 JaCoCo，避免无条件重复编译/运行；首批或中间版本可只发布可运行状态，对同一方法合并测量请求，只测稳定的新版本。测量超时/不支持/过期必须保留明确状态与重试入口，不伪装成 0% 或 N/A，也不取消现有草稿。

位置：[批量停止点:133](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/service/batch/BatchGenerationProcessor.java:133)、[纯测量能力:1277](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/service/UnitTestGenerationService.java:1277)、[覆盖显示:511](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/toolwindow/BatchToolWindowPanel.java:511)。

### P1：场景规划的不足被当成了测试范围已经完整

默认等价类场景通常只生成一条泛化的正常路径；数值边界支持以参数和整数字面量为主；字符串调用、复合条件、对象状态等难以求解的分支被写成 `_REASON` 说明。默认策略不含分支策略，即使开启也仍受上述求解能力限制。

`IncrementalGenerationService.selected()` 排除 `_REASON`。因此未规划的复杂分支不进入 requested/pending/deferred 分母，界面会显示“1/1 已完成、待确认 0”。这只表示小范围的名称映射完成，无法表达业务方法仍有大量未覆盖路径。

修改：将“识别到的测试义务”“已规划用例”“已执行用例”“实测覆盖”分别记录。不可静态求解的分支应成为有稳定标识的缺口，保留源码位置、前置条件、输入约束、期望依据和阻塞原因。优先利用现有测试/契约，再由模型提出可验证的具体输入；不要直接把说明项当作完成或不适用。简单方法允许少量强断言用例，复杂方法根据风险和路径规划，避免机械规定每个方法必须 N 条。

位置：[默认策略](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/model/TestStrategySelection.java:12)、[基线规划:55](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/generator/TestScenarioPlanner.java:55)、[条件支持范围:79](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/generator/StrategyScenarioPlanner.java:79)、[范围计数:201](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/service/IncrementalGenerationService.java:201)。

### P1：逐批模式的严格一对一限制会主动削减测试

首批只选择一个正常场景，随后每批最多 3 个。代码要求一个场景恰好对应一个同名 JUnit 方法组，额外测试触发一次模型重试，明确要求删除额外用例。映射最终只检查方法名，无法判断测试是否命中了对应路径或验证了对应行为。

该保护原意是限制未经选择的范围，防止首批被附加用例拖住；但上游规划过粗时，它会删除同一业务目标下有价值的细分输入。上轮 24 个试用任务中有 16 次范围校正，总请求从 28 增到 64。后续一个扩展批次失败会直接停止整个扩展循环，其他独立待做场景也没有继续机会。

修改：引入明确的 `caseId` 与 `parentScenarioId`，允许一个业务场景对应多个具体用例或参数化调用。受控范围约束到目标方法、行为范围、输入域、数量预算和候选身份；场景名称不再作为唯一质量证据。模型提出额外行为先进入计划/待审阅区，不能偷偷扩大用户范围。正常计划内场景在后台继续；一项阻塞单独列出原因，在预算内继续其他独立项，不将失败测试从同一个候选中删掉冒充通过。保留通过版本、源码/环境校验、Mock 策略及断言保护。

位置：[首批选择:142](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/service/IncrementalGenerationService.java:142)、[范围重试:148](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/service/IncrementalGenerationService.java:148)、[名称映射:180](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/service/IncrementalGenerationService.java:180)。

### P1：首次通过缺少断言有效性评估

完整 JUnit 的执行清单、非零发现数、零跳过及代码身份校验有价值；当前修复门禁也能防止已有断言被随意修改。但首次执行全部通过即可返回 `PASSED`，没有独立的行为检查。规则生成普通场景可能只断言“不抛异常”，模型初稿中的弱断言也没有统一质量报告。

修改：新增独立 `TestQualityReport`，至少区分：真实调用被测方法、对返回值/状态变化/必要依赖交互的检查、只检查不抛异常、无有效检查、期望需要确认。对明显恒真断言、未使用的返回值等给出定位提示；无法静态追踪的辅助方法/自定义断言标为待确认，不误判为无效。没有异常本身确实是契约时可以是合法检查，判断应依据场景目标。

该报告表示证据与风险，不宣称自动证明业务正确。源码推导的回归草稿仍可有价值，但应显示其依据，不伪装成独立需求验收。对少量稳定核心方法增加可选变异测试/已知缺陷样本，用于验证断言能抓住错误；不放进每次批量默认重任务。保留禁止“用实际输出替换期望来变绿”的门禁。

位置：[规则正常场景:440](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/generator/JUnitMockitoTestGenerator.java:440)、[首次通过返回:1556](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/service/UnitTestGenerationService.java:1556)。

### P1：按类交付只有文件合并，还没有类级质量视图

当前批量主列表仍按方法铺平，类下拉框只是筛选。交付能隔离各方法 fixture 并验证合并后的完整测试类，这一安全边界应保留。但预览没有本类哪些方法未测、哪些路径不足、哪些断言弱的汇总；验证成功就可写入。组装上下文继承第一个方法，未来不能直接在这里调用单方法测量，然后把结果冠以“类覆盖率”。

修改：类作为主分组，显示收集范围、已纳入/已跳过方法、通过/缺口/待确认数量。方法覆盖与完整业务类覆盖分别标注分母；覆盖率取同一字节码版本的真实计数/探针合并，不平均百分比。类级交付对**最终合并文本**重新验证并测量，展示本次纳入方法和遗漏项；原有测试与新增测试的效果、联合效果在需要时分别测量，不能简单相减百分比冒充新增贡献。已有测试失败与新测试失败分别定位。

允许用户交付有明确缺口的部分结果，但标识为“部分交付”，不计为质量目标完成；完整执行证明仍为正常写入的前置条件。

位置：[交付页面:78](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/toolwindow/ClassDeliveryPanel.java:78)、[组装上下文:45](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/service/batch/ClassDeliveryService.java:45)。

### P2：批量入口、选择语义与窄窗口布局影响可控性

扫描完成后立即启动整个范围，初始策略重置为 defaults；策略和自然语言指导只用于后续重跑。用户无法在首次花费模型请求前检查按类范围、初始测试目标和预计任务数。

表格固定列宽合计 1484 像素并关闭自动缩放，测试数量、待补场景、有效断言数量又没有明确列。同一个“纳入/重跑”复选框同时承担交付与重跑选择；交付遍历所有已勾选项，重跑却只遍历当前可见行，筛选后操作对象可能不直观。

修改：将“选择范围/目标→开始”作为一个简短的批量准备区，保留上次配置；开始后按类折叠展示。主行只保留方法、运行、用例/缺口、覆盖、质量提示，诊断/轮次/路径进入详情。交付选择和重跑动作分开，跨筛选保留选择时始终显示范围和数量。这里是操作配置，不增加每个方法一次的确认弹窗。

位置：[扫描自动开始:217](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/toolwindow/BatchToolWindowPanel.java:217)、[表格与布局:58](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/toolwindow/BatchToolWindowPanel.java:58)、[重跑可见行:367](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/toolwindow/BatchToolWindowPanel.java:367)。

### P2：状态、恢复和验收标准还偏向执行过程

队列 `COMPLETED` 表示没有排队/运行任务，不代表测试目标完成；当前已有“JUnit 通过”“覆盖率未测量”的说明，不能把它描述为伪造覆盖率。但缺少醒目的业务完成维度，容易产生“全部绿了但没测到什么”的体验。归档明确 `queueRestorable=false`，只能保存结果，不能恢复活动审阅/队列。上轮全量回归虽然通过，也没有覆盖工厂创建的多页签导航、多个审阅版本与实际交付的一致性，以及生成测试的缺陷检出能力。

修改：执行状态、测试目标完成度、覆盖证据状态、审阅/交付状态分别建模。将纯测量与质量汇总从 4500 行的生成服务中逐步抽出，让页面通过共享状态协调；避免继续在 2000 行审阅面板中叠加局部布尔量。恢复检查点要校验源码、环境和版本，只恢复可审阅草稿，不自动恢复有副作用的运行。增加完整用户路径验收与质量不退化的真实模型评测。

位置：[队列完成定义:337](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/batch/BatchSession.java:337)、[归档恢复声明:49](/Users/wangleping/Desktop/calt/Generate/src/main/java/com/casc/unittestagent/service/batch/BatchReportArchive.java:49)。

## 三、建议的目标流程

```mermaid
flowchart LR
    A[选择类/方法与测试目标] --> B[后台生成并验证]
    B --> C[首份通过版本可审阅]
    B --> D[继续完成已选场景]
    D --> E[稳定版本自动测量与质量汇总]
    C --> F[按类审阅工作区]
    E --> F
    F --> G[用户选择缺口补测]
    G --> B
    F --> H[合并预览与完整验证/测量]
    H --> I[完整或部分交付]
    F --> J[返回批量，保留草稿与位置]
    J --> F
```

页面顶部固定“批量任务 / 单方法”；批量审阅内部显示返回和面包屑。批量摘要示例应表达“8 个方法可运行，3 个有覆盖缺口，2 个期望待确认，1 个运行失败”，而非只突出“8 个成功”。方法详情同时展示用例清单、结果、行/分支覆盖和断言依据，未测、测量中、不适用、失效、测量失败分别呈现。

首份可审阅是一项交互能力，不能用它替代任务完成标准。后台并发继续服务于不同方法的分析和模型请求；本地编译/JUnit/JaCoCo 继续受项目级执行槽约束，主动审阅优先。补齐已选计划与根据新覆盖缺口继续扩展，应在状态和资源预算上分别表达。

## 四、分三步实施

### 第一步：修复导航和版本归属

交付范围：显式返回批量、固定工作区入口、恢复筛选/滚动位置；建立共享审阅版本存储；关闭审阅保存草稿；批量实时显示当前选定版本的验证/测量状态；交付明确采用版本。先保留现有生成和写入算法，控制改动面。

必须通过的验收：

- 后台有任务运行时，批量→审阅→返回→再次审阅，队列、选中行和草稿均保留。
- 同一方法出现 v1/v2、用户编辑并切换/关闭页签，预览交付内容始终对应明确选定版本。
- 单方法审阅中验证、测量、写入后，批量摘要更新到同一个代码哈希；编辑后旧证明失效。
- 窄工具窗口和隐藏 IDE 内容页签时，返回入口仍可见；覆盖排队期间也可返回。

### 第二步：让覆盖情况默认可见，明确质量缺口

交付范围：将自动测量从自动补测中拆出；稳定候选后台测量；批量增加“测量所选/本类”和缺口入口；统一覆盖状态；类级精确范围与最终合并文本测量；区分可运行、待完善和质量目标达到。加入规则测试弱断言的第一批明确检测，不冒进推断复杂语义。

必须通过的验收：

- 每份稳定通过候选最终有数值、明确不适用、失败或超时原因；不存在长期无说明的未知覆盖率。
- 测量不调用模型、不修改测试；补测仍由用户按需触发。测量期间草稿可审阅，重复更新只执行最新所选版本。
- 覆盖与源码、测试代码、目标范围、执行环境绑定；后台旧结果不能覆盖新草稿。
- 类级结果来自最终合并后的真实测量，不能复用第一个方法的数值或平均方法百分比。
- 普通返回值方法只有不抛异常检查时显示质量缺口，即使 JUnit 和覆盖率均为通过。

### 第三步：修正场景规划、逐批范围和生成效果

交付范围：测试义务/用例/执行/覆盖四层关联；复杂分支保留缺口；按行为拆分具体输入与可检查期望；允许场景一对多和参数化；扩展阻塞局部化；复用类装配描述，以受控方法片段追加逐步替代每轮返回整个类。逐批默认值保持试用策略，待质量评测通过再决定切换。

必须通过的验收：

- 空白规范化必须纳入折叠、前导空白、不可见字符等适用行为；括号解析覆盖嵌套/转义/不平衡等适用路径；日期处理覆盖已知格式与时区路径。具体断言以项目契约/已有可靠测试为依据，不能只为达到数字编造异常或期望。
- 对同一真实项目、源码、策略和预算，分别比较可运行率、有效用例、方法/类分支覆盖、已知错误检出、待确认项、耗时和请求量；保留失败/未知样本，不能只报告通过版本。
- 成对已有通过样本的覆盖不得出现本轮这种显著退化；指标不适用、项目环境阻塞或契约不足时明确解释，不以增加测试名数量代替改进。
- 弱断言示例中的返回值错误能被新的有依据断言捕获；测试名映射成功不再自动解释为行为验证完成。
- 已通过版本和原始断言继续受保护，不删除失败用例、放松断言或缩小覆盖分母来提高指标。

若安排周末集中优化，优先完成第一步和第二步的最小闭环。第三步涉及规划协议与生成验证，适合在覆盖数据可见后迭代，不宜一次重写全部流程。先解决可达性与效果可见，再用质量数据约束生成量和成本。
