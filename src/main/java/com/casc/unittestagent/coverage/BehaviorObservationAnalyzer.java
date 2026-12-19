package com.casc.unittestagent.coverage;

import com.casc.unittestagent.model.MethodModel;
import com.casc.unittestagent.util.JavaSourceParsing;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import java.util.*;

/** Source facts for test arrangement and observable effects, never independent business Oracles. */
public final class BehaviorObservationAnalyzer {
    private BehaviorObservationAnalyzer() { }
    private static Optional<MethodDeclaration> body(MethodModel method) {
        if (method == null || method.getMethodBodyText() == null || method.getMethodBodyText().isBlank()) return Optional.empty();
        try { return JavaSourceParsing.parse("class Observation { void target() " + method.getMethodBodyText() + " }")
                .findFirst(MethodDeclaration.class); }
        catch (RuntimeException unsupported) { return Optional.empty(); }
    }

    public static List<String> describe(MethodModel method) {
        return describe(method,List.of());
    }
    public static List<String> describe(MethodModel method,List<String> sources) {
        var parsed = body(method); if (parsed.isEmpty()) return List.of();
        var target = parsed.get(); var facts = new LinkedHashSet<String>();
        for (var call : target.findAll(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals("save") || call.getArguments().size() != 1
                    || !call.getParentNode().map(n -> n instanceof com.github.javaparser.ast.stmt.ExpressionStmt).orElse(false)) continue;
            String entity = call.getArgument(0).toString();
            facts.add("SAVE_RETURN_IGNORED: 当前源码执行 " + call + " 并忽略返回对象。若断言保存后 " + entity
                    + " 的 ID/状态，Mock 不能仅返回另一个实体来假装修改此对象；按该路径实际需要在 Answer 中对传入对象回填已约定值，并返回同一对象。"
                    + "需要验证保存前字段时，在 Answer 的回填操作之前记录不可变字段快照；ArgumentCaptor 事后得到的是同一可变引用，不能把它当调用时快照。回填约定必须显式写在测试 Arrange 中，不假定任何数据库自动执行。");
        }
        for (var variable : target.findAll(VariableDeclarator.class)) {
            if (!variable.getTypeAsString().matches("(?:[\\w.]+\\.)?Specification(?:<.*>)?")
                    || !(variable.getInitializer().orElse(null) instanceof LambdaExpr lambda)) continue;
            var fields = lambda.findAll(MethodCallExpr.class).stream().filter(c -> c.getNameAsString().equals("get")
                    && c.getArguments().size() == 1 && c.getArgument(0).isStringLiteralExpr())
                    .map(c -> c.getArgument(0).asStringLiteralExpr().asString()).distinct().toList();
            facts.add("DEFERRED_QUERY_PREDICATE: " + variable.getNameAsString() + " 是传递给仓储的 Specification 回调，字段=" + fields
                    + "。仅 stub findAll 返回 Page 不会执行查询条件。至少一个非空筛选场景必须捕获真实传入的 Specification，调用其真实 toPredicate(root,query,criteriaBuilder)，"
                    + "为每个字段使用独立 Path/Predicate，并核验源码中字段、运算和值及最终组合；禁止 stub toPredicate 本身或仅 any(Specification.class)。"
                    + "JPA 泛型的正确写法为 Path<String> namePath=mock(Path.class); when(root.<String>get(字段名)).thenReturn(namePath)，或 doReturn(namePath).when(root).get(字段名)。"
                    + "泛型只影响编译，生产谓词没有 as(String.class) 时，不得为编译而在 stub/verify 中插入 as 转换。"
                    + "若用通用 Criteria stub 支持真实回调，应让 root.get(anyString()) 按字段名返回不同 Path，再精确 verify 字段和值；"
                    + "cb.equal 的 Object 重载用 any(Expression.class), any(Object.class)，不能用无类型 any() 误选 Expression 重载；like 的字符串重载用 anyString()。"
                    + "把精确业务检查放在 Act 后的断言/verify，不要在错误字段进入时先被过窄的 stub 拦截而掩盖检查。"
                    + "再覆盖筛选为空和非空的分支；mock Criteria API 必须服从所选策略及真实 jakarta/javax API，未执行的回调不能声称已覆盖。源码谓词=" + bounded(lambda.toString(), 3500));
        }
        var calls=target.findAll(MethodCallExpr.class);
        if(calls.stream().anyMatch(c->c.getNameAsString().equals("delete")))
            facts.add("FILE_DELETE_FAILURE: 若测试 exists() && !delete() 分支，文件的只读位不能证明删除失败（删除还受父目录权限等影响）。"
                    +"在 @TempDir 内创建含子文件的非空目录，令被删除路径指向该目录，可稳定满足 exists=true、delete=false；先在测试中核验该前提，保留期望异常/状态断言。");
        if(calls.stream().anyMatch(c->c.getNameAsString().equals("mkdirs")))
            facts.add("DIRECTORY_CREATE_FAILURE: 对 !exists() && !mkdirs()，已存在的普通文件会使 exists=true，根本不会调用 mkdirs。"
                    +"在 @TempDir 内创建普通文件作为父路径，并令待创建目录为该文件下尚不存在的子路径，核验目标不存在且父路径为普通文件；不要依赖 chmod 或平台权限猜测失败。");
        if(method.getParameters().stream().anyMatch(p->p.getType()!=null&&p.getType().endsWith("MultipartFile")))
            facts.add("MULTIPART_PATH_FIXTURE: 不创建无条件 stub 大小和文件名的 mockFile helper，也不使用 lenient。每个测试独立创建输入："
                    +"空参数早退只用裸 mock，大小拒绝只 stub size，后续合法文件路径才设置实际需要的 size/name。Mockito 的 void transferTo 默认不写文件、不抛 IOException；"
                    +"要验证写入失败需明确 doThrow(IOException)，正常文件内容需要实际写入临时目录的 Answer 或已核验的真实框架测试替身。Mock 配置 getter 不执行生产 getter 的默认值逻辑，走到返回路径时仍需准备非空的公开路径配置。");
        var related=relatedMethods(method,target,sources);
        for(var handler:target.findAll(com.github.javaparser.ast.stmt.CatchClause.class))
            if(!handler.getBody().findAll(com.github.javaparser.ast.stmt.ThrowStmt.class).isEmpty())
                facts.add("OBSERVABLE_EXCEPTION_WRAPPER: try 内部 throw 不一定是最终对外异常；该 catch 会重新抛出包装异常："+bounded(handler.toString(),2400)
                        +"。异常场景必须按实际捕获类型核对最终逸出方法的外层异常类型及完整消息前缀，不能把内部 throw 的消息直接当作对外期望。此事实用于生成前推导，不授权改写已失败的业务断言。");
        if(related.stream().anyMatch(m->!m.findAll(com.github.javaparser.ast.stmt.ForEachStmt.class).isEmpty()
                ||m.findAll(MethodCallExpr.class).stream().anyMatch(c->c.getNameAsString().equals("forEach"))))
            facts.add("COLLECTION_PATH: 当前方法或可达 helper 包含逐项处理。输入集合非空不代表协作者返回集合非空；进入循环分支前准备实际非空依赖数据。"
                    +"按父 ID 为每个父记录返回独立的子对象/列表，不用 anyLong 对所有父记录返回同一可变列表。saveAll 在循环内可能多次调用，不能猜默认 verify 一次；优先核验每个实际对象的状态，交互次数需另有明确依据。");
        boolean zipInput=related.stream().flatMap(m->m.findAll(ObjectCreationExpr.class).stream()).anyMatch(c->c.getType().getNameAsString().equals("ZipInputStream"));
        boolean zipOutput=related.stream().flatMap(m->m.findAll(ObjectCreationExpr.class).stream()).anyMatch(c->c.getType().getNameAsString().equals("ZipOutputStream"));
        if(zipInput) {
            var predicates=target.findAll(MethodCallExpr.class).stream().filter(c->c.getNameAsString().equals("contains")).map(Object::toString).toList();
            var names=target.findAll(VariableDeclarator.class).stream().filter(v->v.getInitializer().map(Object::toString).orElse("").contains("getName()"))
                    .map(Object::toString).toList();
            facts.add("ZIP_ENTRY_SELECTION: 归档条目必须满足真实路径筛选；条目名称构造="+names+"，筛选="+predicates
                    +"。构造 ZIP 时先核验规范化条目名确实包含配置的资源路径前缀；仅放 basename 往往不会进入资源分支。"
                    +"只含项目描述文件时不建立资源写入路径或资源查询 stub；资源场景需真实匹配的条目、依赖字段和临时输出目录，检查实际文件与保存对象。");
        }
        if(zipOutput)for(var helper:related) {
            var paths=helper.findAll(MethodCallExpr.class).stream().filter(c->Set.of("normalizePath","removeBeginSeparator").contains(c.getNameAsString()))
                    .map(Object::toString).toList();
            var joins=helper.findAll(VariableDeclarator.class).stream().filter(v->v.getInitializer().map(Object::toString).orElse("").contains("Path.of("))
                    .map(Object::toString).toList();
            if(!paths.isEmpty())facts.add("DERIVED_ARCHIVE_PATH: 可达 helper "+helper.getNameAsString()+" 路径构造="+joins+"，规范化="+paths
                    +"。ZIP 条目及缺失资源日志使用变换后的完整归档相对路径，可能含配置前缀，不能只按 basename 编造断言。准备非空依赖返回值以实际进入资源循环。");
        }
        if ("void".equals(method.getReturnType()) && (!target.findAll(AssignExpr.class).isEmpty()
                ||related.stream().flatMap(m->m.findAll(MethodCallExpr.class).stream()).anyMatch(c->c.getNameAsString().startsWith("set")&&c.getArguments().size()==1)))
            facts.add("STATE_EFFECT: void 方法包含状态写入。以实际被测实例/实际受影响对象的真实 getter 或公开查询核验 Act 前后差异；"
                    + "覆盖空初始值和已有值，保留无关字段。若通过允许的生命周期反射 helper 调用，断言仍必须读取该实际实例，不能断言另建的对象或只检查不抛异常。");
        return facts.stream().limit(24).map(f->bounded(f,6500)).toList();
    }
    private static List<MethodDeclaration> relatedMethods(MethodModel model,MethodDeclaration target,List<String> sources) {
        var result=new ArrayList<MethodDeclaration>();result.add(target);var declarations=new ArrayList<MethodDeclaration>();
        if(sources==null)return result;
        for(String source:sources)try{JavaSourceParsing.parse(source).getClassByName(Objects.requireNonNullElse(model.getClassName(),""))
                .filter(c->model.getPackageName()==null||model.getPackageName().isBlank()
                    ||c.getFullyQualifiedName().orElse("").equals(model.getPackageName()+"."+model.getClassName()))
                .ifPresent(c->declarations.addAll(c.getMethods()));}catch(RuntimeException unsupported){}
        var seen=new HashSet<String>();
        for(int index=0;index<result.size()&&result.size()<12;index++)for(var call:result.get(index).findAll(MethodCallExpr.class)) {
            if(call.getScope().isPresent()&&!call.getScope().get().isThisExpr())continue;
            for(var method:declarations)if(method.getNameAsString().equals(call.getNameAsString())&&method.getParameters().size()==call.getArguments().size()
                    &&method.getBody().isPresent()&&seen.add(method.getSignature().toString())&&result.size()<12)result.add(method);
        }
        return result;
    }
    public static boolean hasDeferredQuery(MethodModel method) {
        return describe(method).stream().anyMatch(f -> f.startsWith("DEFERRED_QUERY_PREDICATE:"));
    }
    private static String bounded(String value, int max) { return value.length() <= max ? value : value.substring(0, max) + "…"; }
}
