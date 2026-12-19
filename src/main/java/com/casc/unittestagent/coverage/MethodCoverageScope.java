package com.casc.unittestagent.coverage;

import com.casc.unittestagent.model.MethodModel;
import org.jacoco.core.analysis.CoverageBuilder;
import org.jacoco.core.analysis.IClassCoverage;
import org.jacoco.core.analysis.IMethodCoverage;
import org.objectweb.asm.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Resolves executable ownership, rather than treating every bytecode method on nearby lines as the target. */
final class MethodCoverageScope {
    record Executable(IClassCoverage owner, IMethodCoverage method) {
        String identity() { return owner.getName() + "#" + method.getName() + method.getDesc(); }
    }
    record Scope(IClassCoverage owner, List<Executable> methods) {}
    private record Key(String owner, String name, String descriptor) {}

    static Scope resolve(CoverageBuilder coverage, String binaryName, MethodModel model, Path classes) throws IOException {
        IClassCoverage owner = coverage.getClasses().stream().filter(c -> c.getName().equals(binaryName))
                .findFirst().orElseThrow(() -> new IOException("编译产物中未找到被测类：" + binaryName));
        IMethodCoverage target = select(owner, model);
        if (target == null) {
            // Older symbol snapshots sometimes name the outer owner for a concrete nested method.
            // Recover only a unique concrete declaration; never fall back to all class lines.
            Scope recovered = null;
            for (IClassCoverage nested : coverage.getClasses()) {
                if (!nested.getName().startsWith(binaryName + "$")
                        || !Objects.equals(owner.getSourceFileName(), nested.getSourceFileName())) continue;
                IMethodCoverage candidate = select(nested, model);
                if (candidate == null) continue;
                if (recovered != null) throw new IOException("被测方法对应多个嵌套实现，无法唯一确定覆盖率范围。");
                recovered = new Scope(nested, List.of(new Executable(nested, candidate)));
            }
            if (recovered == null) throw new IOException("无法唯一定位所选方法的可执行字节码；请选择具体实现方法重新分析。");
            owner = recovered.owner(); target = recovered.methods().get(0).method();
        }

        Map<Key, List<Key>> lambdas = new LinkedHashMap<>();
        Set<Key> synthetic = new HashSet<>();
        Map<Key, List<Key>> enclosed = new LinkedHashMap<>();
        Map<String, List<Key>> initializerCallbacks = new LinkedHashMap<>();
        Map<Key, Executable> byKey = new LinkedHashMap<>();
        for (IClassCoverage candidateOwner : coverage.getClasses()) {
            String ownerName = candidateOwner.getName();
            if (!ownerName.equals(owner.getName()) && (!ownerName.startsWith(owner.getName() + "$")
                    || !Objects.equals(owner.getSourceFileName(), candidateOwner.getSourceFileName()))) continue;
            List<Key> members = new ArrayList<>();
            for (IMethodCoverage method : candidateOwner.getMethods()) {
                if (method.getInstructionCounter().getTotalCount() == 0) continue;
                Key key = new Key(ownerName, method.getName(), method.getDesc());
                members.add(key); byKey.put(key, new Executable(candidateOwner, method));
            }
            byte[] bytes = Files.readAllBytes(classes.resolve(ownerName + ".class"));
            Key[] enclosingMethod = {null};
            String[] enclosingOwner = {null};
            boolean[] anonymous = {false};
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override public void visitOuterClass(String outerOwner, String name, String descriptor) {
                    // EnclosingMethod binds anonymous classes to an exact executable, including
                    // overloads and lambda bodies. A name prefix or overlapping lines alone is insufficient.
                    enclosingOwner[0] = outerOwner;
                    if (name != null && descriptor != null) enclosingMethod[0] = new Key(outerOwner, name, descriptor);
                }
                @Override public void visitInnerClass(String name, String outerName, String innerName, int access) {
                    if (ownerName.equals(name)) anonymous[0] = innerName == null;
                }
                @Override public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                          String signature, String[] exceptions) {
                    Key key = new Key(ownerName, name, descriptor);
                    if ((access & Opcodes.ACC_SYNTHETIC) != 0) synthetic.add(key);
                    List<Key> edges = new ArrayList<>(); lambdas.put(key, edges);
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override public void visitInvokeDynamicInsn(String name, String descriptor,
                                                                    Handle bootstrap, Object... arguments) {
                            if (!bootstrap.getOwner().equals("java/lang/invoke/LambdaMetafactory")) return;
                            for (Object argument : arguments) {
                                if (argument instanceof Handle implementation && implementation.getOwner().equals(ownerName)) {
                                    edges.add(new Key(ownerName, implementation.getName(), implementation.getDesc()));
                                }
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            // Named local/member classes, like ordinary helpers and method references, keep their own scope.
            if (anonymous[0] && enclosingMethod[0] != null)
                enclosed.computeIfAbsent(enclosingMethod[0], ignored -> new ArrayList<>()).addAll(members);
            else if (anonymous[0] && enclosingOwner[0] != null)
                initializerCallbacks.computeIfAbsent(enclosingOwner[0], ignored -> new ArrayList<>()).addAll(members);
        }
        // Anonymous callbacks declared in a field/initializer have no EnclosingMethod name.
        // Attach them to initialization, so they follow an owned anonymous body without pulling
        // unrelated initializers of the selected business class into the selected method.
        for (Key key : byKey.keySet()) {
            if (key.name().equals("<init>") || key.name().equals("<clinit>"))
                enclosed.computeIfAbsent(key, ignored -> new ArrayList<>())
                        .addAll(initializerCallbacks.getOrDefault(key.owner(), List.of()));
        }
        Set<Key> included = new LinkedHashSet<>();
        Deque<Key> pending = new ArrayDeque<>(); pending.add(new Key(owner.getName(), target.getName(), target.getDesc()));
        while (!pending.isEmpty()) {
            Key key = pending.removeFirst();
            if (!included.add(key)) continue;
            pending.addAll(enclosed.getOrDefault(key, List.of()));
            for (Key lambda : lambdas.getOrDefault(key, List.of())) {
                // Method references to ordinary helpers keep their own scope. Synthetic lambda bodies,
                // including serializable and nested lambdas, belong to the declaring executable.
                if (synthetic.contains(lambda) && lambda.name().startsWith("lambda$")) pending.add(lambda);
            }
        }
        List<Executable> methods = new ArrayList<>();
        for (Key key : included) {
            Executable method = byKey.get(key);
            if (method == null) throw new IOException("回调覆盖率字节码不完整，不能报告部分范围。");
            methods.add(method);
        }
        return new Scope(owner, List.copyOf(methods));
    }

    private static IMethodCoverage select(IClassCoverage owner, MethodModel model) throws IOException {
        IMethodCoverage best = null;
        String descriptor = model.getJvmDescriptor();
        int distance = Integer.MAX_VALUE;
        boolean ambiguous = false;
        for (IMethodCoverage candidate : owner.getMethods()) {
            if (!Objects.equals(model.getMethodName(), candidate.getName()) || candidate.getInstructionCounter().getTotalCount() == 0) continue;
            // A stable source signature supplies arity even when overloads share the same physical line.
            String identity = model.getMethodId();
            if (identity != null && identity.contains("(") && identity.endsWith(")")) {
                String parameters = identity.substring(identity.lastIndexOf('(') + 1, identity.length() - 1);
                int arity = parameters.isBlank() ? 0 : parameters.split(",", -1).length;
                if (Type.getArgumentTypes(candidate.getDesc()).length != arity) continue;
            }
            int first = candidate.getFirstLine(), last = candidate.getLastLine();
            if (first < 0 || last < model.getSourceStartLine() || first > model.getSourceEndLine()) continue;
            if (descriptor != null && !descriptor.isBlank()) {
                if (candidate.getDesc().equals(descriptor)) return candidate;
                continue;
            }
            int next = Math.abs(first - model.getSourceStartLine()) + Math.abs(last - model.getSourceEndLine());
            if (next == distance) ambiguous = true;
            if (next < distance) { best = candidate; distance = next; ambiguous = false; }
        }
        if (ambiguous) throw new IOException("所选源码范围包含多个同名方法，无法唯一确定覆盖率范围。");
        return best;
    }
}
